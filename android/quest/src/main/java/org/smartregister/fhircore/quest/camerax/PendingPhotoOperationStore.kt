package org.smartregister.fhircore.quest.camerax

import android.content.Context
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import timber.log.Timber

enum class PhotoOperationType {
  ATTACH,
  REPLACE,
  DELETE,
}

data class AttachmentSlotTarget(
  val linkId: String,
  val itemPath: List<String>,
  val occurrenceIndex: Int,
  val isAmbiguous: Boolean = occurrenceIndex < 0,
)

data class PendingPhotoOperation(
  val operationId: String,
  val operationType: PhotoOperationType,
  val draftLogicalId: String,
  val questionnaireId: String,
  val practitionerUserId: String,
  val tenantCode: String? = null,
  val siteUrl: String? = null,
  val linkId: String,
  val itemPath: List<String> = listOf(linkId),
  val occurrenceIndex: Int = 0,
  val slotAmbiguous: Boolean = false,
  val intendedDocumentId: String? = null,
  val stagedRelativeName: String? = null,
  val finalRelativeName: String? = null,
  val contentType: String? = null,
  val previousDocumentId: String? = null,
  val previousAttachmentUrl: String? = null,
  val aiPrediction: String? = null,
  val aiConfidence: String? = null,
  val aiModelExtras: Map<String, String> = emptyMap(),
  val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * App-private atomic journal for in-flight photo attach, replace, and delete handoffs.
 * Stores only relative file names and metadata (never image bytes) under `filesDir/pending-photo-ops`.
 */
@Singleton
class PendingPhotoOperationStore
internal constructor(
  private val filesDir: File,
  private val gson: Gson = Gson(),
) {

  @Inject
  constructor(@ApplicationContext context: Context) : this(context.filesDir, Gson())

  private val opsDir = File(filesDir, OPS_DIR_NAME)

  @Synchronized
  fun writeAtomic(operation: PendingPhotoOperation): Boolean {
    if (operation.operationId.isBlank() || !isValidRelativeFileNameOrNull(operation.stagedRelativeName) ||
      !isValidRelativeFileNameOrNull(operation.finalRelativeName)
    ) {
      return false
    }
    if (!isValidOperationId(operation.operationId)) return false
    return try {
      if (!opsDir.isDirectory && !opsDir.mkdirs() && !opsDir.isDirectory) {
        return false
      }
      val targetFile = operationFile(operation.operationId)
      val tempFile = File(opsDir, "$OP_FILE_PREFIX${operation.operationId}$OP_TMP_SUFFIX")
      val jsonBytes = gson.toJson(operation).toByteArray(Charsets.UTF_8)
      FileOutputStream(tempFile).use { fos ->
        fos.write(jsonBytes)
        fos.flush()
        runCatching { fos.fd.sync() }
      }
      if (targetFile.exists()) {
        targetFile.delete()
      }
      if (!tempFile.renameTo(targetFile)) {
        tempFile.delete()
        return false
      }
      true
    } catch (exception: Exception) {
      Timber.e(exception, "Failed to atomically persist pending photo operation %s", operation.operationId)
      false
    }
  }

  @Synchronized
  fun readAll(): List<PendingPhotoOperation> {
    if (!opsDir.isDirectory) return emptyList()
    val files =
      opsDir.listFiles { file ->
        file.isFile && file.name.startsWith(OP_FILE_PREFIX) && file.name.endsWith(OP_FILE_SUFFIX)
      } ?: return emptyList()
    return files
      .mapNotNull { file ->
        try {
          gson.fromJson(file.readText(Charsets.UTF_8), PendingPhotoOperation::class.java)
        } catch (exception: Exception) {
          Timber.w(exception, "Failed to parse pending photo operation file %s", file.name)
          null
        }
      }
      .sortedBy { it.createdAtMs }
  }

  @Synchronized
  fun readForDraft(draftLogicalId: String): List<PendingPhotoOperation> {
    val targetId = draftLogicalId.extractLogicalIdUuid()
    if (targetId.isBlank()) return emptyList()
    return readAll().filter { it.draftLogicalId.extractLogicalIdUuid() == targetId }
  }

  @Synchronized
  fun protectedStagedFileNames(): Set<String> =
    readAll().mapNotNull { it.stagedRelativeName?.takeIf { name -> isValidRelativeFileName(name) } }.toSet()

  @Synchronized
  fun isDocumentReferencedByPendingOp(documentId: String): Boolean {
    if (documentId.isBlank()) return false
    return readAll().any { op ->
      op.intendedDocumentId == documentId || op.previousDocumentId == documentId
    }
  }

  @Synchronized
  fun remove(operationId: String): Boolean {
    if (!isValidOperationId(operationId)) return false
    val file = operationFile(operationId)
    return if (file.exists()) file.delete() else true
  }

  @Synchronized
  fun removeForDraft(draftLogicalId: String) {
    val targetId = draftLogicalId.extractLogicalIdUuid()
    if (targetId.isBlank()) return
    readAll()
      .filter { it.draftLogicalId.extractLogicalIdUuid() == targetId }
      .forEach { remove(it.operationId) }
  }

  @Synchronized
  fun clearAll() {
    if (!opsDir.isDirectory) return
    opsDir.listFiles()?.forEach { it.delete() }
  }

  private fun operationFile(operationId: String): File =
    File(opsDir, "$OP_FILE_PREFIX$operationId$OP_FILE_SUFFIX")

  private fun isValidOperationId(operationId: String): Boolean =
    operationId.isNotBlank() &&
      !operationId.contains("/") &&
      !operationId.contains("\\") &&
      !operationId.contains("..")

  private fun isValidRelativeFileNameOrNull(name: String?): Boolean =
    name == null || isValidRelativeFileName(name)

  private fun isValidRelativeFileName(name: String): Boolean =
    name.isNotBlank() &&
      !name.contains("/") &&
      !name.contains("\\") &&
      !name.contains("..")

  companion object {
    private const val OPS_DIR_NAME = "pending-photo-ops"
    private const val OP_FILE_PREFIX = "op_"
    private const val OP_FILE_SUFFIX = ".json"
    private const val OP_TMP_SUFFIX = ".json.tmp"
  }
}
