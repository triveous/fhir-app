package org.smartregister.fhircore.quest.ui.register

import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.smartregister.fhircore.engine.sync.AppSyncWorker

/** One read on resume (including edits made while away), then only relevant invalidations. */
internal fun Fragment.observeRegister(
  revision: StateFlow<Long>,
  refreshBadges: (() -> Unit)? = null,
  refresh: () -> Unit,
) {
  val owner = viewLifecycleOwner
  owner.lifecycleScope.launch {
    owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      if (refreshBadges != null) {
        launch {
          // The later image-upload phase only affects badges and pending counts.
          AppSyncWorker.isSyncRunning.drop(1).collect { running ->
            if (!running) refreshBadges()
          }
        }
      }
      revision.collect { refresh() }
    }
  }
}
