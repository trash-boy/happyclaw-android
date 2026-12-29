package io.happyclaw.android

import android.content.ActivityNotFoundException
import io.happyclaw.domain.CarDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class CarNavigationTest {
    private val station = CarDestination("东站", "30.2,120.1")

    @Test fun installedReceiverGetsOneGeoUriAndLeavesClipboardAlone() {
        val opened = mutableListOf<String>()
        launchCarNavigation(station, { opened += it }, { fail("Unexpected copy") }, { fail("Unexpected toast") })
        assertEquals(listOf("geo:0,0?q=30.2%2C120.1"), opened)
    }

    @Test fun missingReceiverCopiesTheUnencodedAddressBeforeShowingTheMessage() {
        val address = "滨江路 8 号 A+B 座 #1"
        val events = mutableListOf<String>()
        launchCarNavigation(CarDestination(address, address),
            launch = { throw ActivityNotFoundException() },
            copy = { events += it },
            showToast = { events += "toast:$it" },
        )
        assertEquals(listOf(address, "toast:${R.string.car_navigation_copied}"), events)
    }

    @Test fun deniedLaunchCopiesCoordinatesAndDoesNotPreventRetry() {
        val copies = mutableListOf<String>()
        val notices = mutableListOf<Int>()
        var attempts = 0
        repeat(2) {
            launchCarNavigation(station,
                launch = { if (++attempts == 1) throw SecurityException() },
                copy = { copies += it }, showToast = { notices += it })
        }
        assertEquals(2, attempts)
        assertEquals(listOf(station.query), copies)
        assertEquals(listOf(R.string.car_navigation_copied), notices)
    }

    @Test fun restrictedClipboardAndUnavailableToastDoNotCrashOrClaimSuccess() {
        val notices = mutableListOf<Int>()
        launchCarNavigation(station,
            launch = { throw IllegalStateException() },
            copy = { throw SecurityException() },
            showToast = { notices += it; throw IllegalStateException() },
        )
        assertEquals(listOf(R.string.car_navigation_copy_failed), notices)
    }
}
