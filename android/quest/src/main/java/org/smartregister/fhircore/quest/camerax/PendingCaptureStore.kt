package org.smartregister.fhircore.quest.camerax

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A photo being reviewed must survive memory pressure, but it is not an attachment yet. Keep it
 * separate from files backing drafts and pending uploads. After process death there is no camera
 * dialog to discard it, so clean this directory once on the next cold start.
 */
@Singleton
class PendingCaptureStore internal constructor(private val files: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.filesDir)

    private val pending = File(files, "pending-captures")
    private var prepared = false

    // Also called by create in case the camera opens before background startup work finishes.
    @Synchronized
    fun prepare() {
        if (prepared) return
        pending.listFiles()?.forEach { if (owns(it)) it.delete() }
        prepared = true
    }

    fun create(): File {
        prepare()
        if (!pending.isDirectory && !pending.mkdirs() && !pending.isDirectory) {
            throw IOException("Could not create camera staging directory")
        }
        return File.createTempFile("IMG_", ".jpeg", pending)
    }

    /** Same filesystem, so this moves the original JPEG without copying or re-encoding it. */
    fun accept(file: File): File {
        require(owns(file))
        val destination = File(files, file.name)
        if (destination.exists() || !file.renameTo(destination)) {
            throw IOException("Could not save the reviewed photo")
        }
        return destination
    }

    fun discard(file: File) {
        if (owns(file)) file.delete()
    }

    private fun owns(file: File) =
        file.parentFile == pending && file.name.startsWith("IMG_") && file.name.endsWith(".jpeg")
}
