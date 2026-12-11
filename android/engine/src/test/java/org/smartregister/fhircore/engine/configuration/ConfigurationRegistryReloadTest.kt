/*
 * Copyright 2026 Indian Institute of Science (IISc)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.smartregister.fhircore.engine.configuration

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.SearchResult
import com.google.android.fhir.get
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import org.hl7.fhir.r4.model.Binary
import org.hl7.fhir.r4.model.Composition
import org.hl7.fhir.r4.model.Identifier
import org.hl7.fhir.r4.model.Reference
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.smartregister.fhircore.engine.OpenSrpApplication
import org.smartregister.fhircore.engine.app.fakes.FakeKeyStore
import org.smartregister.fhircore.engine.configuration.app.ConfigService
import org.smartregister.fhircore.engine.data.remote.fhir.resource.FhirResourceDataSource
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.SecureSharedPreference
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [Build.VERSION_CODES.Q])
class ConfigurationRegistryReloadTest {

  private val context: Context = ApplicationProvider.getApplicationContext()
  private val fhirEngine: FhirEngine = mockk(relaxed = true)
  private val fhirResourceDataSource: FhirResourceDataSource = mockk(relaxed = true)
  private val sharedPreferencesHelper: SharedPreferencesHelper = mockk(relaxed = true)
  private val configService: ConfigService = mockk(relaxed = true)
  private lateinit var configurationRegistry: ConfigurationRegistry
  private lateinit var secureSharedPreference: SecureSharedPreference

  private val dispatcherProvider =
    object : DispatcherProvider {
      override fun io() = Dispatchers.IO

      override fun main() = Dispatchers.Main

      override fun default() = Dispatchers.Default
    }

  private val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    isLenient = true
    useAlternativeNames = true
  }

  @Before
  fun setUp() {
    FakeKeyStore.setup
    every { sharedPreferencesHelper.read(SharedPreferenceKey.APP_ID.name, null) } returns null
    configurationRegistry =
      ConfigurationRegistry(
        fhirEngine = fhirEngine,
        fhirResourceDataSource = fhirResourceDataSource,
        sharedPreferencesHelper = sharedPreferencesHelper,
        dispatcherProvider = dispatcherProvider,
        configService = configService,
        json = json,
        context = context,
        openSrpApplication =
          object : OpenSrpApplication() {
            override fun getFhirServerHost(): URL = URL("https://example.org/fhir/")
          },
      )
    secureSharedPreference = SecureSharedPreference(context)
    secureSharedPreference.resetSharedPrefs()
  }

  @After
  fun tearDown() {
    secureSharedPreference.resetSharedPrefs()
  }

  @Test
  fun `ensureConfigurationsLoadedBlocking reloads Application and Navigation from local FhirEngine without network`() {
    every { sharedPreferencesHelper.read(SharedPreferenceKey.APP_ID.name, null) } returns "my-app"
    val composition =
      Composition().apply {
        addSection().apply {
          focus =
            Reference("Binary/app-cfg").apply {
              identifier = Identifier().apply { value = ConfigType.Application.name }
            }
        }
        addSection().apply {
          focus =
            Reference("Binary/nav-cfg").apply {
              identifier = Identifier().apply { value = ConfigType.Navigation.name }
            }
        }
      }
    coEvery { fhirEngine.search<Composition>(any()) } returns
      listOf(SearchResult(resource = composition, included = null, revIncluded = null))
    coEvery { fhirEngine.get<Binary>("app-cfg") } returns
      Binary().apply {
        data = """{"appId":"my-app","configType":"application"}""".toByteArray(StandardCharsets.UTF_8)
      }
    coEvery { fhirEngine.get<Binary>("nav-cfg") } returns
      Binary().apply {
        data = """{"appId":"my-app","configType":"navigation"}""".toByteArray(StandardCharsets.UTF_8)
      }

    val loaded = configurationRegistry.ensureConfigurationsLoadedBlocking(context, requireNavigation = true)

    assertTrue(loaded)
    assertTrue(configurationRegistry.isCoreConfigurationLoaded(requireNavigation = true))
    coVerify(exactly = 0) { fhirResourceDataSource.getResource(any()) }
  }

  @Test
  fun `ensureConfigurationsLoadedBlocking returns false when appId or local Composition is missing`() {
    assertFalse(configurationRegistry.ensureConfigurationsLoadedBlocking(context))

    every { sharedPreferencesHelper.read(SharedPreferenceKey.APP_ID.name, null) } returns "my-app"
    coEvery { fhirEngine.search<Composition>(any()) } returns emptyList()
    assertFalse(configurationRegistry.ensureConfigurationsLoadedBlocking(context))
  }

  @Test
  fun `ensureConfigurationsLoadedBlocking short-circuits when configs are already in memory`() {
    configurationRegistry.configsJsonMap[ConfigType.Application.name] = "{}"
    configurationRegistry.configsJsonMap[ConfigType.Navigation.name] = "{}"

    assertTrue(configurationRegistry.ensureConfigurationsLoadedBlocking(context, requireNavigation = true))
    coVerify(exactly = 0) { fhirEngine.search<Composition>(any()) }
  }

  @Test
  fun `hasActiveSessionForResume checks username and honors PIN clearing on logout or token invalidation`() {
    assertFalse(secureSharedPreference.hasActiveSessionForResume(pinEnabled = true))
    assertFalse(secureSharedPreference.hasActiveSessionForResume(pinEnabled = false))

    secureSharedPreference.saveCredentials("flw1", "secret".toCharArray())
    assertTrue(secureSharedPreference.hasActiveSessionForResume(pinEnabled = false))
    assertFalse(secureSharedPreference.hasActiveSessionForResume(pinEnabled = true))

    secureSharedPreference.saveSessionPin("1234".toCharArray())
    assertTrue(secureSharedPreference.hasActiveSessionForResume(pinEnabled = true))

    // Simulates UserSwitchManager.onLogout() or TokenAuthenticator invalidation
    secureSharedPreference.deleteSessionPin()
    assertFalse(secureSharedPreference.hasActiveSessionForResume(pinEnabled = true))
  }
}
