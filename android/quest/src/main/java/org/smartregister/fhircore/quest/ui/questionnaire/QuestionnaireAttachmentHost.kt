package org.smartregister.fhircore.quest.ui.questionnaire

import org.smartregister.fhircore.quest.camerax.AttachmentSlotTarget
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperation

/**
 * Narrow bridge between attachment view holders and [QuestionnaireActivity] so attachment capture,
 * replacement, and deletion can coordinate pre-camera checkpoints, verified post-save commits,
 * and pending-operation journaling without leaking Activity internals.
 */
interface QuestionnaireAttachmentHost {
  fun activeScreeningId(): String?

  fun isDraftAutosaveActive(): Boolean

  fun currentDraftLogicalId(): String?

  fun currentQuestionnaireId(): String

  fun currentPractitionerUserId(): String

  fun currentTenantCode(): String?

  fun currentSiteUrl(): String?

  suspend fun flushDraftBeforeAttachmentAction()

  suspend fun resolveAttachmentSlot(
    linkId: String,
    previousAttachmentUrl: String?,
    responseItemId: String?,
  ): AttachmentSlotTarget

  fun onAttachmentHandoffStarted(operationId: String)

  fun onAttachmentHandoffSettled(operationId: String)

  fun writePendingPhotoOperation(operation: PendingPhotoOperation): Boolean

  suspend fun checkpointAttachmentAdded(
    slot: AttachmentSlotTarget,
    expectedDocumentId: String,
    operationId: String?,
    previousAttachmentUrl: String?,
  ): AttachmentCheckpointResult

  suspend fun checkpointAttachmentDeleted(
    slot: AttachmentSlotTarget,
    deletedDocumentId: String?,
    operationId: String?,
  ): AttachmentCheckpointResult

  suspend fun isDocumentStillReferenced(documentReferenceId: String?): Boolean
}

data class AttachmentCheckpointResult(
  val committed: Boolean,
  val verifiedInResponse: Boolean,
)
