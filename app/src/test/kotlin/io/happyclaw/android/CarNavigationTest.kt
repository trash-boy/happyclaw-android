package io.happyclaw.android

import android.content.ActivityNotFoundException
import android.content.Intent
import io.happyclaw.domain.CarDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class CarNavigationTest {
    private val station = CarDestination("东站", "30.2,120.1")

    @Test fun manifestQueriesGeoViewHandlersWithoutRegisteringOurActivityAsOne() {
        val manifest = listOf(File("src/main"), File("app/src/main"))
            .map { it.resolve("AndroidManifest.xml") }.first { it.isFile }
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val data = document.getElementsByTagName("data")
        val geo = (0 until data.length).map { data.item(it) as Element }
            .single { it.getAttribute("android:scheme") == "geo" }
        val intent = geo.parentNode as Element
        assertEquals("queries", intent.parentNode.nodeName)
        assertEquals("intent", intent.tagName)
        val actions = intent.getElementsByTagName("action")
        assertEquals(1, actions.length)
        assertEquals(Intent.ACTION_VIEW, (actions.item(0) as Element).getAttribute("android:name"))
    }

    @Test fun installedReceiverGetsOneGeoUriAndLeavesClipboardAlone() {
        val opened = mutableListOf<String>()
        launchCarNavigation(station, { opened += it }, { fail("Unexpected copy") }, { fail("Unexpected toast") })
        assertEquals(listOf("geo:30.2,120.1?q=30.2,120.1(%E4%B8%9C%E7%AB%99)"), opened)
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
