package org.smartregister.fhircore.engine.util

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [Build.VERSION_CODES.Q])
class SharedPreferencesHelperCheckedWriteTest {

  private val context: Application = ApplicationProvider.getApplicationContext()

  @Test
  fun writeStringJsonCheckedPersistsAndMatchesGenericReadEncoding() {
    val helper = SharedPreferencesHelper(context, Gson())
    helper.prefs.edit().clear().commit()

    val payload = """{"resourceType":"Bundle","entry":[]}"""
    assertTrue(helper.writeStringJsonChecked(SharedPreferenceKey.DRAFTS.name, payload))
    assertEquals(payload, helper.read<String>(SharedPreferenceKey.DRAFTS.name, decodeWithGson = true))
  }

  @Test
  fun writeStringJsonCheckedReturnsFalseWhenCommitReturnsFalse() {
    val failingEditor =
      mockk<SharedPreferences.Editor>(relaxed = true) {
        every { putString(any(), any()) } returns this
        every { commit() } returns false
      }
    val mockPrefs =
      mockk<SharedPreferences>(relaxed = true) {
        every { edit() } returns failingEditor
      }
    val mockContext =
      spyk(context) {
        every { getSharedPreferences(SharedPreferencesHelper.PREFS_NAME, Context.MODE_PRIVATE) } returns mockPrefs
      }

    val helper = SharedPreferencesHelper(mockContext, Gson())
    assertFalse(helper.writeStringJsonChecked(SharedPreferenceKey.DRAFTS.name, "payload"))
  }

  @Test
  fun writeStringJsonCheckedReturnsFalseWhenCommitThrows() {
    val throwingEditor =
      mockk<SharedPreferences.Editor>(relaxed = true) {
        every { putString(any(), any()) } returns this
        every { commit() } throws RuntimeException("disk full")
      }
    val mockPrefs =
      mockk<SharedPreferences>(relaxed = true) {
        every { edit() } returns throwingEditor
      }
    val mockContext =
      spyk(context) {
        every { getSharedPreferences(SharedPreferencesHelper.PREFS_NAME, Context.MODE_PRIVATE) } returns mockPrefs
      }

    val helper = SharedPreferencesHelper(mockContext, Gson())
    assertFalse(helper.writeStringJsonChecked(SharedPreferenceKey.DRAFTS.name, "payload"))
  }
}
