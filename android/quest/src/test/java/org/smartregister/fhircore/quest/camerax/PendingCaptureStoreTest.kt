package org.smartregister.fhircore.quest.camerax

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun prepareProtectsJournaledStagedFilesAndAcceptIdempotentHandlesBothStates() {
        val opsStore = PendingPhotoOperationStore(files.root)
        val store = PendingCaptureStore(files.root, opsStore)
        val journaled = store.create().apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val orphan = store.create().apply { writeBytes(byteArrayOf(7, 8, 9)) }

        assertTrue(
            opsStore.writeAtomic(
                PendingPhotoOperation(
                    operationId = "op-protect-1",
                    operationType = PhotoOperationType.ATTACH,
                    draftLogicalId = "draft-1",
                    questionnaireId = "q-reg",
                    practitionerUserId = "prac-1",
                    linkId = "patient-screening-image-1",
                    intendedDocumentId = "doc-1",
                    stagedRelativeName = journaled.name,
                    finalRelativeName = journaled.name,
                ),
            ),
        )

        PendingCaptureStore(files.root, opsStore).prepare()

        assertTrue(journaled.exists())
        assertFalse(orphan.exists())

        // First acceptIdempotent moves staged -> files; second returns existing files copy.
        val firstResolved = store.acceptIdempotent(journaled.name)
        assertNotNull(firstResolved)
        assertEquals(files.root, firstResolved!!.parentFile)
        assertFalse(journaled.exists())
        assertArrayEquals(byteArrayOf(4, 5, 6), firstResolved.readBytes())

        val secondResolved = store.acceptIdempotent(journaled.name)
        assertEquals(firstResolved, secondResolved)
        assertNull(store.acceptIdempotent("../escape.jpeg"))
        assertNull(store.acceptIdempotent("IMG_nonexistent.jpeg"))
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
