package org.smartregister.fhircore.quest.ui.register.tasks

import ca.uhn.fhir.rest.gclient.ReferenceClientParam
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.search.search
import com.google.android.fhir.get
import com.google.android.fhir.db.ResourceNotFoundException
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.Task
import org.smartregister.fhircore.engine.util.extension.logicalId

/**
 * Preserve task order and the register's practitioner filter. On devices without assigned tasks
 * there is no need to deserialize the entire patient register. Otherwise index only the patients
 * referenced by a task, without building an intermediate resource wrapper for every patient.
 */
internal suspend fun <T> FhirEngine.loadAssignedTasks(
  practitionerId: String,
  patientPractitionerId: String? = null,
  toItem: (Task, Patient) -> T,
): List<T> {
  val patientIds = mutableSetOf<String>()
  val assigned = search<Task> {}.mapNotNull { row ->
    val task = row.resource
    val owner = task.owner?.reference?.substringAfterLast("/").orEmpty()
    if (owner != practitionerId || task.status == Task.TaskStatus.REJECTED) return@mapNotNull null
    val id = task.`for`?.reference?.substringAfter("/") ?: return@mapNotNull null
    patientIds.add(id)
    task to id
  }
  if (assigned.isEmpty()) return emptyList()

  val patients = mutableMapOf<String, Patient>()
  // A handful of direct reads avoids decoding hundreds of unrelated patients. Keep the
  // bulk query for larger queues so the number of round trips stays bounded.
  if (patientIds.size <= 12 && patientIds.all { it.isNotBlank() && '/' !in it }) {
    for (id in patientIds) {
      val patient = try {
        get<Patient>(id)
      } catch (_: ResourceNotFoundException) {
        continue
      }
      if (patientPractitionerId == null ||
        patient.generalPractitioner.any { it.reference == "Practitioner/$patientPractitionerId" }
      ) patients[id] = patient
    }
  } else {
    search<Patient> {
      if (patientPractitionerId != null) {
        filter(ReferenceClientParam("general-practitioner"), { value = "Practitioner/$patientPractitionerId" })
      }
    }.forEach { row ->
      val id = row.resource.logicalId
      if (id in patientIds) patients[id] = row.resource
    }
  }
  val seen = mutableSetOf<String>()
  return assigned.mapNotNull { (task, patientId) ->
    val patient = patients[patientId] ?: return@mapNotNull null
    if (seen.add(task.logicalId)) toItem(task, patient) else null
  }
}
