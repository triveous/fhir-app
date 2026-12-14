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

package org.smartregister.fhircore.quest.ml

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.pytorch.Module
import org.smartregister.fhircore.quest.BuildConfig
import timber.log.Timber

/**
 * Extracts and runs the PyTorch screening modules (`model6.pt`, `model8.pt`, `model82.pt`) one at a
 * time so native memory returns immediately after inference and never pins all three models (~92 MB)
 * in RAM across form editing, submission, result display, or home navigation.
 *
 * Disk extraction to `filesDir` is version-stamped per `VERSION_CODE` and guarded by
 * [extractionLock] on background IO threads (never on Main). Native execution via [withModule] is
 * guarded by [inferenceLock] and explicitly calls [Module.destroy] in `finally`, capping peak
 * native model memory at a single model (~31 MB) instead of all three simultaneously.
 */
@Singleton
class PyTorchModuleCache internal constructor(
  private val filesDir: File,
  private val appVersionStamp: String = BuildConfig.VERSION_CODE.toString(),
  private val openAsset: (String) -> InputStream,
  private val loadModule: (String) -> Module,
  private val destroyModule: (Module) -> Unit = { it.destroy() },
) {

  @Inject
  constructor(@ApplicationContext context: Context) : this(
    filesDir = context.filesDir,
    appVersionStamp = BuildConfig.VERSION_CODE.toString(),
    openAsset = { assetName -> context.assets.open(assetName) },
    loadModule = { path -> Module.load(path) },
    destroyModule = { module -> module.destroy() },
  )

  private val extractionLock = Any()
  private val inferenceLock = Any()

  internal fun ensureAssetExtracted(assetName: String): String? {
    synchronized(extractionLock) {
      val target = File(filesDir, assetName)
      val versionFile = File(filesDir, "$assetName.ver")
      if (
        target.isFile &&
          target.length() > 0L &&
          versionFile.isFile &&
          runCatching { versionFile.readText().trim() == appVersionStamp }.getOrDefault(false)
      ) {
        return target.absolutePath
      }

      val tempFile = File(filesDir, "$assetName.tmp")
      return try {
        if (!filesDir.exists()) {
          filesDir.mkdirs()
        }
        openAsset(assetName).use { input ->
          FileOutputStream(tempFile).use { output ->
            val buffer = ByteArray(COPY_BUFFER_SIZE_BYTES)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } > 0) {
              output.write(buffer, 0, bytesRead)
            }
            output.flush()
          }
        }
        if (target.exists() && !target.delete()) {
          Timber.w("Could not delete existing asset file %s before replacing", target.absolutePath)
        }
        if (!tempFile.renameTo(target)) {
          tempFile.copyTo(target, overwrite = true)
          tempFile.delete()
        }
        versionFile.writeText(appVersionStamp)
        target.absolutePath
      } catch (e: Exception) {
        runCatching { tempFile.delete() }
        Timber.e(e, "Failed to extract PyTorch asset %s", assetName)
        null
      }
    }
  }

  /**
   * Ensures all three `.pt` model assets are extracted to `filesDir` for the current app version.
   * Performs disk IO only and retains 0 MB of native PyTorch memory.
   */
  suspend fun ensureAllAssetsExtracted() {
    withContext(Dispatchers.IO) {
      ensureAssetExtracted(MODEL6_ASSET)
      ensureAssetExtracted(MODEL8_ASSET)
      ensureAssetExtracted(MODEL82_ASSET)
    }
  }

  /**
   * Loads [assetName] from disk, executes [block] under [inferenceLock], and immediately destroys
   * the native [Module] in `finally` so at most one PyTorch model resides in native RAM at a time.
   */
  fun <T> withModule(assetName: String, block: (Module) -> T): T {
    val path =
      ensureAssetExtracted(assetName)
        ?: throw IllegalStateException("Failed to extract PyTorch asset $assetName")
    return synchronized(inferenceLock) {
      val module = loadModule(path)
      try {
        block(module)
      } finally {
        runCatching { destroyModule(module) }
          .onFailure { Timber.w(it, "Failed to destroy PyTorch module %s", assetName) }
      }
    }
  }

  companion object {
    const val MODEL6_ASSET = "model6.pt"
    const val MODEL8_ASSET = "model8.pt"
    const val MODEL82_ASSET = "model82.pt"
    private const val COPY_BUFFER_SIZE_BYTES = 64 * 1024
  }
}
