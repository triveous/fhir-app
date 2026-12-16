package org.smartregister.fhircore.engine.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hl7.fhir.r4.model.ResourceType

/** Invalidation counters only. The local FHIR store remains the source of register data. */
class RegisterUpdates {
  private val patientRevision = MutableStateFlow(0L)
  private val recommendationRevision = MutableStateFlow(0L)
  val patients = patientRevision.asStateFlow()
  val recommendations = recommendationRevision.asStateFlow()

  @Synchronized
  fun changed(patientsChanged: Boolean, tasksChanged: Boolean) {
    if (patientsChanged) patientRevision.value++
    // Recommendations join tasks to patient details, including the practitioner filter.
    if (tasksChanged || patientsChanged) recommendationRevision.value++
  }

  /** Collect resource types across pages, publishing once after the SDK finishes storing them. */
  class Download(private val updates: RegisterUpdates) {
    @Volatile private var patients = false
    @Volatile private var tasks = false

    fun record(type: ResourceType) {
      when (type) {
        ResourceType.Patient -> patients = true
        ResourceType.Task -> tasks = true
        else -> Unit
      }
    }

    fun publish() = updates.changed(patients, tasks)
  }

  companion object {
    val current = RegisterUpdates()
  }
}
