package io.happyclaw.android

import android.content.ActivityNotFoundException
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SafePickerLauncherTest {
    @Test
    fun missingPickerClearsTargetBeforeNotifyingAndAllowsRetry() {
        val imageTarget = mutableStateOf<String?>(null)
        var notifications = 0
        imageTarget.launchPickerSafely("first", onUnavailable = {
            assertNull(imageTarget.value)
            notifications++
        }) {
            assertEquals("first", imageTarget.value)
            throw ActivityNotFoundException()
        }
        assertEquals(1, notifications)
        assertNull(imageTarget.consumePickerTarget())

        imageTarget.launchPickerSafely("second", onUnavailable = { fail() }) {}
        assertEquals("second", imageTarget.consumePickerTarget())
    }

    @Test
    fun deniedFilePickerCanFailRepeatedlyWithoutRetainingAnUploadPath() {
        val path = mutableStateOf<String?>(null)
        var notifications = 0
        for (directory in listOf("src", "")) {
            path.launchPickerSafely(directory, onUnavailable = { notifications++ }) {
                assertEquals(directory, path.value)
                throw SecurityException()
            }
            assertNull(path.value)
        }
        assertEquals(2, notifications)
    }

    @Test
    fun successfulPhotoLaunchPreservesOriginalSessionUntilOneResultEvenOnDoubleTap() {
        val imageTarget = mutableStateOf<Triple<String?, Any, Long>?>(null)
        val original = Triple<String?, Any, Long>("chat", Any(), 1L)
        var launches = 0
        imageTarget.launchPickerSafely(original, onUnavailable = { fail() }) { launches++ }
        imageTarget.launchPickerSafely(Triple("other", Any(), 2L), onUnavailable = { fail() }) { launches++ }
        assertEquals(1, launches)
        assertSame(original, imageTarget.consumePickerTarget())
        assertNull(imageTarget.consumePickerTarget())
    }

    @Test
    fun cancelledDocumentSelectionReleasesTargetAndRootIsAValidUploadPath() {
        val path = mutableStateOf<String?>(null)
        val launches = mutableListOf<String>()
        path.launchPickerSafely("src", onUnavailable = { fail() }) { launches += "src" }
        // The result callback consumes the target even for a null document URI.
        assertEquals("src", path.consumePickerTarget())
        path.launchPickerSafely("", onUnavailable = { fail() }) { launches += "" }
        assertEquals(listOf("src", ""), launches)
        assertEquals("", path.consumePickerTarget())
        assertNull(path.consumePickerTarget())
    }

    @Test
    fun cancellationAndUnexpectedErrorsPropagateWithoutUnavailableMessage() {
        val target = mutableStateOf<String?>(null)
        for (error in listOf(CancellationException(), IllegalStateException())) {
            val thrown = assertThrows(RuntimeException::class.java) {
                target.launchPickerSafely("chat", onUnavailable = { fail() }) { throw error }
            }
            assertSame(error, thrown)
            assertNull(target.value)
        }
    }
}
