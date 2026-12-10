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
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.pytorch.Module
import org.smartregister.fhircore.quest.BuildConfig
import timber.log.Timber

/**
 * Process-scoped cache for the PyTorch screening modules (`model6.pt`, `model8.pt`, `model82.pt`).
 *
 * Loading each module once per process eliminates the native C++ memory leak across camera opens,
 * skips re-copying the `.pt` assets when already extracted for the current app version, and moves
 * both extraction and native model loading off the Main thread onto [Dispatchers.IO].
 */
@Singleton
class PyTorchModuleCache internal constructor(
  private val filesDir: File,
  private val appVersionStamp: String = BuildConfig.VERSION_CODE.toString(),
  private val openAsset: (String) -> InputStream,
  private val loadModule: (String) -> Module,
) {

  @Inject
  constructor(@ApplicationContext context: Context) : this(
    filesDir = context.filesDir,
    appVersionStamp = BuildConfig.VERSION_CODE.toString(),
    openAsset = { assetName -> context.assets.open(assetName) },
    loadModule = { path -> Module.load(path) },
  )

  private val modules = ConcurrentHashMap<String, Module>()
  private val loadLock = Any()

  data class LoadedModules(
    val module6: Module?,
    val module8: Module?,
    val module82: Module?,
  )

  internal fun ensureAssetExtracted(assetName: String): String? {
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

  fun getOrLoad(assetName: String): Module? {
    modules[assetName]?.let { return it }
    synchronized(loadLock) {
      modules[assetName]?.let { return it }
      val path = ensureAssetExtracted(assetName) ?: return null
      return try {
        loadModule(path).also { modules[assetName] = it }
      } catch (e: Exception) {
        Timber.e(e, "Failed to load PyTorch module %s from %s", assetName, path)
        null
      }
    }
  }

  suspend fun loadAll(): LoadedModules =
    withContext(Dispatchers.IO) {
      LoadedModules(
        module6 = getOrLoad(MODEL6_ASSET),
        module8 = getOrLoad(MODEL8_ASSET),
        module82 = getOrLoad(MODEL82_ASSET),
      )
    }

  companion object {
    const val MODEL6_ASSET = "model6.pt"
    const val MODEL8_ASSET = "model8.pt"
    const val MODEL82_ASSET = "model82.pt"
    private const val COPY_BUFFER_SIZE_BYTES = 64 * 1024
  }
}
