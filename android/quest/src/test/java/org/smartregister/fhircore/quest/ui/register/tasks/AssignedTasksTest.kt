package org.smartregister.fhircore.quest.ui.register.tasks

import com.google.android.fhir.FhirEngine
import com.google.android.fhir.SearchResult
import com.google.android.fhir.search.Search
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.Reference
import org.hl7.fhir.r4.model.Resource
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.Task
import org.junit.Assert.assertEquals
import org.junit.Test

class AssignedTasksTest {
  private val engine = mockk<FhirEngine>()
  private val queries = mutableListOf<ResourceType>()

  private fun task(id: String, patient: String, practitioner: String = "p") =
    Task().apply {
      this.id = id
      owner = Reference("Practitioner/$practitioner")
      `for` = Reference("Patient/$patient")
      status = Task.TaskStatus.REQUESTED
    }

  private fun seed(vararg tasks: Task) {
    coEvery { engine.get(ResourceType.Patient, any()) } coAnswers {
      Patient().apply {
        id = secondArg<String>()
        addGeneralPractitioner(Reference(if (id == "gone") "Practitioner/other" else "Practitioner/p"))
      }
    }
    coEvery { engine.search<Resource>(any()) } coAnswers {
      val type = firstArg<Search>().type
      queries += type
      val rows = when (type) {
        ResourceType.Task -> tasks.toList()
        ResourceType.Patient -> listOf("a", "b", "unused").map { Patient().apply { id = it } }
        else -> error("Unexpected query")
      }
      rows.map { SearchResult(resource = it, included = null, revIncluded = null) }
    }
  }

  @Test
  fun noAssignedTasksSkipsThePatientRegister() = runTest {
    seed(task("other", "b", "someone-else"), task("rejected", "a").apply { status = Task.TaskStatus.REJECTED })
    assertEquals(emptyList<String>(), engine.loadAssignedTasks("p") { task, _ -> task.id })
    assertEquals(listOf(ResourceType.Task), queries)
  }

  @Test
  fun smallQueuePreservesOrderAndSkipsOtherPractitionersAndDuplicateTasks() = runTest {
    seed(task("1", "b"), task("missing", "gone"), task("1", "a"), task("2", "a"))
    val items = engine.loadAssignedTasks("p", "p") { task, patient -> task.id to patient.id }
    assertEquals(listOf("1" to "b", "2" to "a"), items)
    assertEquals(listOf(ResourceType.Task), queries)
  }

  @Test
  fun missingPatientDoesNotHideOtherRecommendations() = runTest {
    seed(task("missing", "deleted"), task("1", "a"))
    coEvery { engine.get(ResourceType.Patient, "deleted") } throws
      com.google.android.fhir.db.ResourceNotFoundException("Patient", "deleted")
    assertEquals(listOf("1"), engine.loadAssignedTasks("p", "p") { task, _ -> task.id })
  }

  @Test
  fun largerQueueUsesOneBulkPatientQuery() = runTest {
    seed(task("1", "a"), *(1..13).map { task("missing$it", "unknown$it") }.toTypedArray())
    assertEquals(listOf("1"), engine.loadAssignedTasks("p", "p") { task, _ -> task.id })
    assertEquals(listOf(ResourceType.Task, ResourceType.Patient), queries)
  }
}
