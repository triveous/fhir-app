package org.smartregister.fhircore.engine.util

import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.Encounter
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.StringType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreeningPhaseTest {

  @Test
  fun aiDisabledSiteIsPhase1() {
    assertEquals(
      ScreeningPhase.PHASE_1,
      ScreeningPhase.resolve(aiInferenceEnabled = false, currentPhase = null, tenantCode = "goa"),
    )
  }

  @Test
  fun aiEnabledSiteIsPhase2() {
    assertEquals(
      ScreeningPhase.PHASE_2,
      ScreeningPhase.resolve(aiInferenceEnabled = true, currentPhase = null, tenantCode = "goa"),
    )
  }

  @Test
  fun kleBangaloreStampsPhase3() {
    assertEquals(
      ScreeningPhase.PHASE_3,
      ScreeningPhase.resolve(
        aiInferenceEnabled = true,
        currentPhase = null,
        tenantCode = "kle-bangalore",
      ),
    )
  }

  @Test
  fun staging1StampsPhase3() {
    assertEquals(
      ScreeningPhase.PHASE_3,
      ScreeningPhase.resolve(
        aiInferenceEnabled = true,
        currentPhase = null,
        tenantCode = "staging-1",
      ),
    )
  }

  @Test
  fun flagPhase3WinsOverAiEnabled() {
    assertEquals(
      ScreeningPhase.PHASE_3,
      ScreeningPhase.resolve(
        aiInferenceEnabled = true,
        currentPhase = "phase-3",
        tenantCode = "staging-1",
      ),
    )
  }

  @Test
  fun stampWritesOnceAndLeavesAnExistingPhase() {
    val encounter = Encounter()
    val bundle =
      Bundle().apply {
        addEntry(Bundle.BundleEntryComponent().apply { resource = Patient() })
        addEntry(Bundle.BundleEntryComponent().apply { resource = encounter })
      }

    ScreeningPhase.stamp(bundle, ScreeningPhase.PHASE_2)
    assertEquals(
      ScreeningPhase.PHASE_2,
      encounter.getExtensionByUrl(ScreeningPhase.EXTENSION_URL)?.value?.primitiveValue(),
    )

    ScreeningPhase.stamp(bundle, ScreeningPhase.PHASE_3)
    assertEquals(
      ScreeningPhase.PHASE_2,
      encounter.getExtensionByUrl(ScreeningPhase.EXTENSION_URL)?.value?.primitiveValue(),
    )
  }

  @Test
  fun stampIgnoresUnknownPhase() {
    val encounter = Encounter()
    val bundle = Bundle().apply { addEntry(Bundle.BundleEntryComponent().apply { resource = encounter }) }
    ScreeningPhase.stamp(bundle, "phase-9")
    assertNull(encounter.getExtensionByUrl(ScreeningPhase.EXTENSION_URL))
  }

  @Test
  fun existingExtensionIsNotReplaced() {
    val encounter =
      Encounter().apply {
        addExtension(ScreeningPhase.EXTENSION_URL, StringType(ScreeningPhase.PHASE_1))
      }
    val bundle = Bundle().apply { addEntry(Bundle.BundleEntryComponent().apply { resource = encounter }) }
    ScreeningPhase.stamp(bundle, ScreeningPhase.PHASE_2)
    assertEquals(
      ScreeningPhase.PHASE_1,
      encounter.getExtensionByUrl(ScreeningPhase.EXTENSION_URL)?.value?.primitiveValue(),
    )
  }
}
