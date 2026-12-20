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

package org.smartregister.fhircore.engine.util

import com.google.android.fhir.FhirEngine
import com.google.android.fhir.db.ResourceNotFoundException
import com.google.android.fhir.get
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.hl7.fhir.r4.model.Basic
import org.hl7.fhir.r4.model.BooleanType
import org.hl7.fhir.r4.model.IntegerType
import org.hl7.fhir.r4.model.StringType
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import org.smartregister.fhircore.engine.data.remote.fhir.resource.FhirResourceDataSource

class FeatureFlagUtilTest {

  private val featureFlagsResourceId = SharedPreferencesHelper.FEATURE_FLAGS_RESOURCE_ID
  private val fhirEngine = mockk<FhirEngine>()
  private val fhirResourceDataSource = mockk<FhirResourceDataSource>()
  private val sharedPreferencesHelper = mockk<SharedPreferencesHelper>(relaxUnitFun = true)
  private lateinit var featureFlagUtil: FeatureFlagUtil

  @Before
  fun setUp() {
    every { sharedPreferencesHelper.getFeatureFlagsResourceId() } returns featureFlagsResourceId
    every { sharedPreferencesHelper.getLastKnownFeatureFlags(any()) } returns emptyMap()
    every { sharedPreferencesHelper.getLastKnownAppUpdateConfig(any()) } returns AppUpdateConfig.NONE
    every { sharedPreferencesHelper.getLastKnownAiModelConfig(any()) } returns AiModelConfig.NONE
    featureFlagUtil =
      FeatureFlagUtil(
        fhirEngine = fhirEngine,
        fhirResourceDataSource = fhirResourceDataSource,
        sharedPreferencesHelper = sharedPreferencesHelper,
      )
  }

  @Test
  fun testIsAiInferenceEnabledRereadsSyncedBasicOnEachCall() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returnsMany
      listOf(featureFlagsBasic(false), featureFlagsBasic(true))

    Assert.assertFalse(featureFlagUtil.isAiInferenceEnabled())
    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())

    coVerify(exactly = 2) { fhirEngine.get<Basic>(featureFlagsResourceId) }
    coVerify(exactly = 0) { fhirResourceDataSource.getBasic(any()) }
  }


  @Test
  fun testMissingAiFlagCountsAsEnabledForPhase() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      Basic().apply { id = featureFlagsResourceId }

    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabledOrMissing())
  }

  @Test
  fun testReadsCurrentScreeningPhase() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      Basic().apply {
        id = featureFlagsResourceId
        addExtension().apply {
          url = FeatureFlagUtil.CURRENT_SCREENING_PHASE_URL
          setValue(StringType("phase-3"))
        }
      }

    Assert.assertEquals("phase-3", featureFlagUtil.getCurrentScreeningPhase())
  }

  @Test
  fun testReadsUseTenantPrefixedResourceIdFromPreferences() = runTest {
    val tenantResourceId = "staging-2-feature-flags"
    every { sharedPreferencesHelper.getFeatureFlagsResourceId() } returns tenantResourceId
    coEvery { fhirEngine.get<Basic>(tenantResourceId) } throws
      ResourceNotFoundException("Basic", tenantResourceId)
    coEvery { fhirResourceDataSource.getBasic(tenantResourceId) } returns
      featureFlagsBasic(true)
    coEvery { fhirEngine.create(any<Basic>(), isLocalOnly = true) } returns
      listOf(tenantResourceId)

    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())

    coVerify { fhirEngine.get<Basic>(tenantResourceId) }
    coVerify { fhirResourceDataSource.getBasic(tenantResourceId) }
    verify { sharedPreferencesHelper.saveLastKnownFeatureFlags(tenantResourceId, any()) }
  }

  @Test
  fun testFailedNetworkReadFallsBackToLastKnownFeatureFlags() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } throws
      ResourceNotFoundException("Basic", featureFlagsResourceId)
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } throws
      RuntimeException("HTTP 404")
    every { sharedPreferencesHelper.getLastKnownFeatureFlags(featureFlagsResourceId) } returns
      mapOf(FeatureFlagUtil.AI_INFERENCE_ENABLED_URL to true)

    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())

    verify { sharedPreferencesHelper.getLastKnownFeatureFlags(featureFlagsResourceId) }
  }

  @Test
  fun testNetworkFallbackWritesThroughToEngine() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } throws
      ResourceNotFoundException("Basic", featureFlagsResourceId)
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } returns
      featureFlagsBasic(true)
    val created = slot<Basic>()
    coEvery { fhirEngine.create(capture(created), isLocalOnly = true) } returns
      listOf(featureFlagsResourceId)

    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())

    Assert.assertEquals(featureFlagsResourceId, created.captured.idElement.idPart)
    verify {
      sharedPreferencesHelper.saveLastKnownFeatureFlags(
        featureFlagsResourceId,
        mapOf(FeatureFlagUtil.AI_INFERENCE_ENABLED_URL to true),
      )
    }
  }

  @Test
  fun testRefreshFromServerFetchesDirectlyAndStoresLocally() = runTest {
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } returns
      featureFlagsBasic(true)
    coEvery { fhirEngine.create(any<Basic>(), isLocalOnly = true) } returns
      listOf(featureFlagsResourceId)

    Assert.assertTrue(featureFlagUtil.refreshFromServer())

    Assert.assertFalse(featureFlagUtil.lastServerRefreshFailed)
    coVerify { fhirResourceDataSource.getBasic(featureFlagsResourceId) }
    coVerify { fhirEngine.create(any<Basic>(), isLocalOnly = true) }
    verify {
      sharedPreferencesHelper.saveLastKnownFeatureFlags(
        featureFlagsResourceId,
        mapOf(FeatureFlagUtil.AI_INFERENCE_ENABLED_URL to true),
      )
    }
  }

  @Test
  fun testRefreshFromServerKeepsLastKnownValuesOnNetworkFailure() = runTest {
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } throws
      RuntimeException("timeout")

    Assert.assertFalse(featureFlagUtil.refreshFromServer())

    Assert.assertTrue(featureFlagUtil.lastServerRefreshFailed)
    coVerify(exactly = 0) { fhirEngine.create(any<Basic>(), isLocalOnly = any()) }
    verify(exactly = 0) { sharedPreferencesHelper.saveLastKnownFeatureFlags(any(), any()) }
  }

  /**
   * Regression: a server that never answers (site server down) used to hold the flag lock for the
   * whole 600 s OkHttp timeout. Every flag read waited behind it, so the add-case check timed out
   * and showed "Failed to enable AI" on a phone where AI was fully enabled.
   */
  @Test
  fun testFlagReadIsNotBlockedWhileServerRefreshHangs() = runTest {
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } coAnswers { awaitCancellation() }
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns featureFlagsBasic(true)

    val refresh = async { featureFlagUtil.refreshFromServer() }
    runCurrent() // the refresh is now waiting on the server

    // Answers straight from the device copy; would time out if it waited behind the refresh.
    Assert.assertTrue(withTimeout(1_000) { featureFlagUtil.isAiInferenceEnabled() })
    Assert.assertTrue(withTimeout(1_000) { featureFlagUtil.isAiInferenceEnabledLocally() })

    // The hung server call gives up after its own cap instead of OkHttp's 600 s.
    Assert.assertFalse(refresh.await())
    Assert.assertEquals(FeatureFlagUtil.NETWORK_FETCH_TIMEOUT_MS, currentTime)
    Assert.assertTrue(featureFlagUtil.lastServerRefreshFailed)
    coVerify(exactly = 0) { fhirEngine.create(any<Basic>(), isLocalOnly = any()) }
  }

  @Test
  fun testIsAiInferenceEnabledLocallyUsesLastKnownAndNeverCallsServer() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } throws
      ResourceNotFoundException("Basic", featureFlagsResourceId)
    every { sharedPreferencesHelper.getLastKnownFeatureFlags(featureFlagsResourceId) } returns
      mapOf(FeatureFlagUtil.AI_INFERENCE_ENABLED_URL to true)

    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabledLocally())

    coVerify(exactly = 0) { fhirResourceDataSource.getBasic(any()) }
  }

  @Test
  fun testIsAiInferenceEnabledLocallyPrefersDeviceEngineCopy() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns featureFlagsBasic(false)
    every { sharedPreferencesHelper.getLastKnownFeatureFlags(featureFlagsResourceId) } returns
      mapOf(FeatureFlagUtil.AI_INFERENCE_ENABLED_URL to true)

    Assert.assertFalse(featureFlagUtil.isAiInferenceEnabledLocally())

    coVerify(exactly = 0) { fhirResourceDataSource.getBasic(any()) }
  }

  @Test
  fun testGetAppUpdateConfigParsesNestedExtensionFromEngineBasic() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      appUpdateBasic(minSupported = 50, latest = 55, versionName = "AA_v1.7.8")

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertEquals(50, config.minSupportedVersionCode)
    Assert.assertEquals(55, config.latestVersionCode)
    Assert.assertEquals("AA_v1.7.8", config.latestVersionName)
    verify {
      sharedPreferencesHelper.saveLastKnownAppUpdateConfig(featureFlagsResourceId, config)
    }
  }

  @Test
  fun testGetAppUpdateConfigParsesSoftAndForcedMessagesIndependently() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      appUpdateBasic(
        minSupported = 50,
        latest = 55,
        versionName = "AA_v1.7.8",
        softMessage = "New in this release: faster case sync.",
        forcedMessage = "App is 6 months out of date",
      )

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertEquals("New in this release: faster case sync.", config.softMessage)
    Assert.assertEquals("App is 6 months out of date", config.forcedMessage)
  }

  /** Servers configured before the split carry one shared `message`; it must back both prompts. */
  @Test
  fun testGetAppUpdateConfigFallsBackToLegacySharedMessageForBothPrompts() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      appUpdateBasic(
        minSupported = 50,
        latest = 55,
        versionName = "AA_v1.7.8",
        message = "A new version is available. Please update.",
      )

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertEquals("A new version is available. Please update.", config.softMessage)
    Assert.assertEquals("A new version is available. Please update.", config.forcedMessage)
  }

  /** A prompt-specific message wins over the legacy shared one for that prompt only. */
  @Test
  fun testGetAppUpdateConfigPrefersPromptSpecificMessageOverLegacyShared() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      appUpdateBasic(
        minSupported = 50,
        latest = 55,
        versionName = "AA_v1.7.8",
        message = "Shared legacy copy",
        forcedMessage = "App is 6 months out of date",
      )

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertEquals("Shared legacy copy", config.softMessage)
    Assert.assertEquals("App is 6 months out of date", config.forcedMessage)
  }

  @Test
  fun testGetAppUpdateConfigMessagesDefaultToNullWhenAbsent() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      appUpdateBasic(minSupported = 50, latest = 55, versionName = "AA_v1.7.8")

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertNull(config.softMessage)
    Assert.assertNull(config.forcedMessage)
  }

  @Test
  fun testGetAppUpdateConfigDefaultsToNoneWhenNoUpdateExtension() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns featureFlagsBasic(true)

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertEquals(AppUpdateConfig.NONE, config)
  }

  @Test
  fun testGetAppUpdateConfigFallsBackToLastKnownWhenUnavailable() = runTest {
    val lastKnown =
      AppUpdateConfig(50, 55, "AA_v1.8.0", "Please update to the latest version.", "Unsupported build")
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } throws
      ResourceNotFoundException("Basic", featureFlagsResourceId)
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } throws
      RuntimeException("offline")
    every { sharedPreferencesHelper.getLastKnownAppUpdateConfig(featureFlagsResourceId) } returns
      lastKnown

    val config = featureFlagUtil.getAppUpdateConfig()

    Assert.assertEquals(lastKnown, config)
  }

  @Test
  fun testAiModelConfigIsReadFromTheNestedAiModelExtension() = runTest {
    val rule = """{"schema":1,"id":"r","version":1,"modelId":"oral-3class-v1","photo":{"votesNeeded":"all"}}"""
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns
      aiModelBasic(modelId = "oral-3class-v1", rule = rule)

    Assert.assertEquals(AiModelConfig("oral-3class-v1", rule), featureFlagUtil.getAiModelConfig())
    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())
    verify(exactly = 1) {
      sharedPreferencesHelper.saveLastKnownAiModelConfig(featureFlagsResourceId, AiModelConfig("oral-3class-v1", rule))
    }
  }

  @Test
  fun testMissingOrBlankAiModelMeansTheDefaultModel() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returnsMany
      listOf(featureFlagsBasic(true), aiModelBasic(modelId = "  ", rule = ""))

    Assert.assertEquals(AiModelConfig.NONE, featureFlagUtil.getAiModelConfig())
    Assert.assertEquals(AiModelConfig.NONE, featureFlagUtil.getAiModelConfig())
  }

  @Test
  fun testAiModelExtensionIsNotTurnedIntoABooleanFlag() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returns aiModelBasic(modelId = "oral-3class-v1")
    val saved = slot<Map<String, Boolean>>()
    every { sharedPreferencesHelper.saveLastKnownFeatureFlags(any(), capture(saved)) } returns Unit

    featureFlagUtil.isAiInferenceEnabled()

    Assert.assertEquals(setOf(FeatureFlagUtil.AI_INFERENCE_ENABLED_URL), saved.captured.keys)
  }

  @Test
  fun testAiModelConfigFallsBackToLastKnownWhenNothingIsReachable() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } throws ResourceNotFoundException("Basic", featureFlagsResourceId)
    coEvery { fhirResourceDataSource.getBasic(featureFlagsResourceId) } throws RuntimeException("offline")
    every { sharedPreferencesHelper.getLastKnownAiModelConfig(featureFlagsResourceId) } returns
      AiModelConfig("oral-3class-v1")

    Assert.assertEquals(AiModelConfig("oral-3class-v1"), featureFlagUtil.getAiModelConfig())
  }

  @Test
  fun testAiModelConfigLocallyNeverCallsTheNetwork() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } throws ResourceNotFoundException("Basic", featureFlagsResourceId)
    every { sharedPreferencesHelper.getLastKnownAiModelConfig(featureFlagsResourceId) } returns
      AiModelConfig("oral-3class-v1")

    Assert.assertEquals(AiModelConfig("oral-3class-v1"), featureFlagUtil.getAiModelConfigLocally())
    coVerify(exactly = 0) { fhirResourceDataSource.getBasic(any()) }
  }

  @Test
  fun testAiModelMembersIsReadAndBlankMeansAbsent() = runTest {
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returnsMany
      listOf(
        aiModelBasic(modelId = "oral-3class-v1", members = " m1 "),
        aiModelBasic(modelId = "oral-3class-v1", members = " "),
      )

    Assert.assertEquals(
      AiModelConfig("oral-3class-v1", members = "m1"),
      featureFlagUtil.getAiModelConfig(),
    )
    Assert.assertEquals(AiModelConfig("oral-3class-v1"), featureFlagUtil.getAiModelConfig())
  }

  @Test
  fun testApplyAndPersistSkipsRedundantPreferenceWritesWhenUnchanged() = runTest {
    val firstBasic = featureFlagsBasic(true)
    val updatedBasic =
      appUpdateBasic(minSupported = 60, latest = 64, versionName = "AA_v1.8.1").apply {
        addExtension().apply {
          url = FeatureFlagUtil.AI_INFERENCE_ENABLED_URL
          setValue(BooleanType(false))
        }
      }
    coEvery { fhirEngine.get<Basic>(featureFlagsResourceId) } returnsMany
      listOf(firstBasic, firstBasic, updatedBasic)

    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())
    Assert.assertTrue(featureFlagUtil.isAiInferenceEnabled())
    verify(exactly = 1) {
      sharedPreferencesHelper.saveLastKnownFeatureFlags(featureFlagsResourceId, any())
    }
    verify(exactly = 1) {
      sharedPreferencesHelper.saveLastKnownAppUpdateConfig(featureFlagsResourceId, any())
    }

    Assert.assertFalse(featureFlagUtil.isAiInferenceEnabled())
    verify(exactly = 2) {
      sharedPreferencesHelper.saveLastKnownFeatureFlags(featureFlagsResourceId, any())
    }
    verify(exactly = 2) {
      sharedPreferencesHelper.saveLastKnownAppUpdateConfig(featureFlagsResourceId, any())
    }
  }

  private fun aiModelBasic(modelId: String, rule: String? = null, members: String? = null): Basic =
    featureFlagsBasic(true).apply {
      addExtension().apply {
        url = FeatureFlagUtil.AI_MODEL_URL
        addExtension(FeatureFlagUtil.AI_MODEL_ID, StringType(modelId))
        rule?.let { addExtension(FeatureFlagUtil.AI_MODEL_RULE, StringType(it)) }
        members?.let { addExtension(FeatureFlagUtil.AI_MODEL_MEMBERS, StringType(it)) }
      }
    }

  private fun featureFlagsBasic(aiInferenceEnabled: Boolean): Basic =
    Basic().apply {
      id = featureFlagsResourceId
      addExtension().apply {
        url = FeatureFlagUtil.AI_INFERENCE_ENABLED_URL
        setValue(BooleanType(aiInferenceEnabled))
      }
    }

  private fun appUpdateBasic(
    minSupported: Int,
    latest: Int,
    versionName: String,
    message: String? = null,
    softMessage: String? = null,
    forcedMessage: String? = null,
  ): Basic =
    Basic().apply {
      id = featureFlagsResourceId
      addExtension().apply {
        url = FeatureFlagUtil.APP_UPDATE_URL
        addExtension().apply {
          url = FeatureFlagUtil.APP_UPDATE_MIN_SUPPORTED_VERSION_CODE
          setValue(IntegerType(minSupported))
        }
        addExtension().apply {
          url = FeatureFlagUtil.APP_UPDATE_LATEST_VERSION_CODE
          setValue(IntegerType(latest))
        }
        addExtension().apply {
          url = FeatureFlagUtil.APP_UPDATE_LATEST_VERSION_NAME
          setValue(StringType(versionName))
        }
        message?.let {
          addExtension().apply {
            url = FeatureFlagUtil.APP_UPDATE_MESSAGE
            setValue(StringType(it))
          }
        }
        softMessage?.let {
          addExtension().apply {
            url = FeatureFlagUtil.APP_UPDATE_SOFT_MESSAGE
            setValue(StringType(it))
          }
        }
        forcedMessage?.let {
          addExtension().apply {
            url = FeatureFlagUtil.APP_UPDATE_FORCED_MESSAGE
            setValue(StringType(it))
          }
        }
      }
    }
}
