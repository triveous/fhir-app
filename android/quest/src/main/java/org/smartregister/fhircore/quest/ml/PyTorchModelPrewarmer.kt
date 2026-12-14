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

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import timber.log.Timber

/**
 * Ensures the PyTorch screening `.pt` assets are extracted to `filesDir` when a case form opens,
 * so the camera does not block on copying ~54 MB of assets on first run.
 *
 * This performs disk extraction only (0 MB of native RAM) so form, draft, submission, and home
 * screens never hold native PyTorch weights in memory.
 *
 * Reads only what is stored on the device (never the network), and does nothing unless AI is on and
 * the selected model runs on PyTorch.
 */
@Singleton
class PyTorchModelPrewarmer
@Inject
constructor(
  private val featureFlagUtil: FeatureFlagUtil,
  private val aiModelSelector: AiModelSelector,
  private val onnxScreeningPipeline: OnnxScreeningPipeline,
  private val pyTorchModuleCache: PyTorchModuleCache,
) {

  suspend fun prewarmIfPyTorchSelected() {
    try {
      if (!featureFlagUtil.isAiInferenceEnabledLocally()) return
      val active = (aiModelSelector.currentLocally() as? AiModelSelection.Ready)?.active ?: return
      if (onnxScreeningPipeline.canRun(active.model) || !active.model.pyTorchFallback) return
      pyTorchModuleCache.ensureAllAssetsExtracted()
    } catch (cancellation: CancellationException) {
      throw cancellation
    } catch (exception: Exception) {
      // The camera extracts the assets itself if needed; a failed pre-extract only costs disk time.
      Timber.w(exception, "Could not pre-extract PyTorch screening assets")
    }
  }
}
