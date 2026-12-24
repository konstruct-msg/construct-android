package com.construct.messenger.recovery

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The write itself: what reaches the chosen document, and what is believed about it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SystemRecoveryPhraseFilesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val words = List(12) { "word$it" }
    private val account = PhraseAccount("0b9f3c1e-1111-4222-8333-444455556666", null)
    private val written = ByteArrayOutputStream()

    private suspend fun save(uri: String, stored: (ByteArray) -> ByteArray): PhraseFileResult {
        val place = Uri.parse(uri)
        val resolver = shadowOf(app.contentResolver)
        resolver.registerOutputStream(place, written)
        resolver.registerInputStreamSupplier(place) { ByteArrayInputStream(stored(written.toByteArray())) }
        return SystemRecoveryPhraseFiles(app).save(words, account, place)
    }

    /** Mutation: `readBack` compared with nothing — any file counts. */
    @Test
    fun aFileIsSavedOnlyWhenItReadsBackWhole() = runTest {
        val cloud = "content://com.example.cloud/document/1"
        assertEquals(PhraseFileResult.SAVED, save(cloud) { it })
        assertTrue(words.joinToString(" ") in written.toByteArray().decodeToString().lines())
        written.reset()
        assertEquals(PhraseFileResult.FAILED, save(cloud) { it.copyOf(it.size - 1) })
    }

    /** Mutation: check the place after writing — the phrase is left readable on the phone. */
    @Test
    fun nothingIsWrittenToThePhonesOwnStorage() = runTest {
        val downloads = "content://com.android.providers.downloads.documents/document/msf%3A12"
        assertEquals(PhraseFileResult.ON_THIS_PHONE, save(downloads) { it })
        assertEquals(0, written.size())
    }
}
