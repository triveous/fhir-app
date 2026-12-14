/*
 * Copyright 2021-2024 Ona Systems, Inc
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

package org.smartregister.fhircore.quest

import android.content.ComponentCallbacks2
import android.database.CursorWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.google.android.fhir.datacapture.DataCaptureConfig
import dagger.hilt.EntryPoint
import dagger.hilt.EntryPoints
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import com.posthog.PostHog
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig
import org.smartregister.fhircore.engine.OpenSrpApplication
import org.smartregister.fhircore.engine.data.remote.fhir.resource.ReferenceUrlResolver
import org.smartregister.fhircore.engine.di.BaseUrlsHolder
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.quest.camerax.PendingCaptureStore
import org.smartregister.fhircore.quest.data.QuestXFhirQueryResolver
import org.smartregister.fhircore.quest.ml.OnnxInferenceEngine
import org.smartregister.fhircore.quest.ui.questionnaire.QuestionnaireItemViewHolderFactoryMatchersProviderFactoryImpl
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import timber.log.Timber
import java.net.URL
import javax.inject.Inject

@HiltAndroidApp
class QuestApplication : OpenSrpApplication(), DataCaptureConfig.Provider, Configuration.Provider {
  @EntryPoint
  @InstallIn(SingletonComponent::class)
  interface HiltWorkerFactoryEntryPoint {
    fun workerFactory(): HiltWorkerFactory
  }

  @Inject lateinit var pendingCaptures: PendingCaptureStore
  @Inject lateinit var onnxInferenceEngine: OnnxInferenceEngine
  @Inject lateinit var referenceUrlResolver: ReferenceUrlResolver

  @Inject lateinit var xFhirQueryResolver: QuestXFhirQueryResolver
  @Inject lateinit var sharedPreferencesHelper: SharedPreferencesHelper
  @Inject lateinit var baseUrlsHolder: BaseUrlsHolder

  private var configuration: DataCaptureConfig? = null

  override fun onCreate() {
    super.onCreate()
    if (BuildConfig.DEBUG) {
      Timber.plant(Timber.DebugTree())
    } else {
      Timber.plant(ReleaseTree())
    }

    initPostHog()
    if (::pendingCaptures.isInitialized) {
      CoroutineScope(Dispatchers.IO).launch { pendingCaptures.prepare() }
    }

    // TODO Fix this workaround for cursor size issue. Currently size set to 10 MB
    try {
      val field = CursorWindow::class.java.getDeclaredField("sCursorWindowSize")
      field.apply {
        isAccessible = true
        set(null, 10 * 1024 * 1024) // 10MB
      }
    } catch (e: Exception) {
      Timber.e(e)
    }
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && ::onnxInferenceEngine.isInitialized) {
      CoroutineScope(Dispatchers.IO).launch { onnxInferenceEngine.releaseSessions() }
    }
  }

  @VisibleForTesting
  fun initPostHog(
    apiKey: String = BuildConfig.POSTHOG_API_KEY,
    host: String = BuildConfig.POSTHOG_HOST,
  ) {
    if (apiKey.isNotBlank() && host.isNotBlank()) {
      val config = PostHogAndroidConfig(apiKey = apiKey, host = host).apply {
        // Enable automatic crash/exception capture
        errorTrackingConfig.autoCapture = true
        errorTrackingConfig.inAppIncludes.add("org.smartregister.fhircore")
      }
      PostHogAndroid.setup(this, config)

      // Disable GeoIP processing to prevent lat/long inference from IP addresses
      PostHog.register("\$geoip_disable", true)

      // Re-attach the selected site on every cold start so events captured before login — and
      // crashes auto-captured with no user identified — are still attributable to a site.
      try {
        PostHogAnalytics.setSiteContext(
          siteUrl = sharedPreferencesHelper.getFhirBaseUrlWithoutDefaultValue(),
          siteName = sharedPreferencesHelper.getSiteName(),
          tenantCode = sharedPreferencesHelper.getTenantCode(),
        )
      } catch (e: Exception) {
        Timber.e(e, "Failed to register PostHog site context")
      }
    }
  }

  override fun getDataCaptureConfig(): DataCaptureConfig {
    configuration =
      configuration
        ?: DataCaptureConfig(
          urlResolver = referenceUrlResolver,
          xFhirQueryResolver = xFhirQueryResolver,
          questionnaireItemViewHolderFactoryMatchersProviderFactory =
            QuestionnaireItemViewHolderFactoryMatchersProviderFactoryImpl,
        )
    return configuration as DataCaptureConfig
  }

  override val workManagerConfiguration: Configuration =
    Configuration.Builder()
      .setMinimumLoggingLevel(if (BuildConfig.DEBUG) Log.VERBOSE else Log.INFO)
      .setWorkerFactory(
        EntryPoints.get(this, HiltWorkerFactoryEntryPoint::class.java).workerFactory(),
      )
      .build()

  override fun getFhirServerHost(): URL? {
    return URL(baseUrlsHolder.fhirServerBaseUrl.value)
  }
}
