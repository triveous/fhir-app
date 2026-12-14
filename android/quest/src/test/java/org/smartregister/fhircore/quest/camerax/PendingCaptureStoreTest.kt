package org.smartregister.fhircore.quest.camerax

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingCaptureStoreTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun restartDiscardsOnlyUnacceptedPhotosAndInterruptedRotations() {
        val store = PendingCaptureStore(files.root)
        val photo = store.create().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val accepted = store.accept(photo)
        val inReview = store.create()
        val rotating = File(inReview.parentFile, inReview.nameWithoutExtension + ".rot.tmp.jpeg")
        rotating.createNewFile()
        val unrelated = files.newFile("IMG_existing.jpeg")

        store.prepare()
        assertTrue(inReview.exists())
        PendingCaptureStore(files.root).prepare()

        assertFalse(inReview.exists())
        assertFalse(rotating.exists())
        assertTrue(unrelated.exists())
        assertEquals(files.root, accepted.parentFile)
        assertEquals(photo.name, accepted.name)
        assertArrayEquals(byteArrayOf(1, 2, 3), accepted.readBytes())
    }

    @Test
    fun discardCanNeverRemoveAnAcceptedFile() {
        val store = PendingCaptureStore(files.root)
        val accepted = store.accept(store.create())
        val discarded = store.create()
        store.discard(discarded)
        store.discard(accepted)
        assertFalse(discarded.exists())
        assertTrue(accepted.exists())
        assertThrows(IllegalArgumentException::class.java) { store.accept(accepted) }
    }

    @Test
    fun failedHandoffKeepsThePreviewAndDoesNotOverwriteAnExistingPhoto() {
        val store = PendingCaptureStore(files.root)
        val photo = store.create()
        val existing = files.newFile(photo.name).apply { writeText("saved") }
        assertThrows(IOException::class.java) { store.accept(photo) }
        assertTrue(photo.exists())
        assertEquals("saved", existing.readText())
    }
}
