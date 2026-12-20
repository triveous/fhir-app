package org.smartregister.fhircore.engine.util

import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.Encounter
import org.hl7.fhir.r4.model.StringType

object ScreeningPhase {
    const val EXTENSION_URL =
        "https://midas.iisc.ac.in/fhir/StructureDefinition/screening-phase"
    const val PHASE_1 = "phase-1"
    const val PHASE_2 = "phase-2"
    const val PHASE_3 = "phase-3"
    const val PRODUCTION_PHASE3_TENANT = "kle-bangalore"
    private val STAGE_PHASE3_TENANTS = setOf("staging-1")

    private val LEGAL = setOf(PHASE_1, PHASE_2, PHASE_3)

    fun resolve(
        aiInferenceEnabled: Boolean,
        currentPhase: String?,
        tenantCode: String?,
    ): String {
        val flagged = currentPhase?.trim()?.takeIf { it in LEGAL }
        if (flagged == PHASE_3) return PHASE_3
        if (!aiInferenceEnabled) return PHASE_1
        if (flagged != null) return flagged
        if (tenantCode == PRODUCTION_PHASE3_TENANT) return PHASE_3
        if (tenantCode != null && tenantCode in STAGE_PHASE3_TENANTS) return PHASE_3
        return PHASE_2
    }

    fun stamp(bundle: Bundle, phase: String) {
        if (phase !in LEGAL) return
        bundle.entry.orEmpty().forEach { entry ->
            val encounter = entry.resource as? Encounter ?: return@forEach
            if (encounter.getExtensionByUrl(EXTENSION_URL) != null) return@forEach
            encounter.addExtension(EXTENSION_URL, StringType(phase))
        }
    }
}
