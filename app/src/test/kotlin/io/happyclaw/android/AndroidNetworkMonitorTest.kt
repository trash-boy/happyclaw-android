package io.happyclaw.android

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidNetworkMonitorTest {
    private val availability = mutableListOf<Boolean>()
    private var changes = 0
    private val tracker = DefaultNetworkTracker<String>(
        availability = { availability.add(it) },
        change = { changes++ },
    )
    private val ip = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
    private val other = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 3))
    private val link = LinkSnapshot(setOf(ip to 24), listOf(ip, other), setOf("local", "default"))

    @Test fun validationWakesAnAlreadyAvailableNetworkOnlyOnRisingEdges() {
        tracker.onAvailable(1)
        tracker.onValidation(1, false)
        tracker.onValidation(1, false)
        assertEquals(0, changes)
        tracker.onValidation(1, true)
        tracker.onAvailable(1)
        tracker.onValidation(1, true)
        assertEquals(1, changes)
        tracker.onValidation(1, false)
        assertEquals(1, changes)
        tracker.onValidation(1, true)
        assertEquals(2, changes)
        assertEquals(listOf(true), availability)
    }

    @Test fun firstValidatedCallbackCountsEvenWithoutAnExplicitUnvalidatedCallback() {
        tracker.onValidation(1, true)
        tracker.onLink(1, link)
        assertTrue(availability.isEmpty())
        assertEquals(0, changes)
        tracker.onAvailable(1)
        tracker.onValidation(1, true)
        tracker.onValidation(1, true)
        assertEquals(1, changes)
    }

    @Test fun firstLinkAndEquivalentSnapshotsAreSilentButIpDnsAndRouteChangesEachWakeOnce() {
        tracker.onAvailable(1)
        tracker.onLink(1, link)
        tracker.onLink(1, link.copy(routes = setOf("default", "local")))
        assertEquals(0, changes)

        val newIp = link.copy(addresses = setOf(other to 24))
        val newPrefix = newIp.copy(addresses = setOf(other to 16))
        val reorderedDns = newPrefix.copy(dnsServers = listOf(other, ip))
        val newDns = reorderedDns.copy(dnsServers = listOf(other))
        val newRoutes = newDns.copy(routes = setOf("local"))
        val empty = LinkSnapshot<String>(emptySet(), emptyList(), emptySet())
        listOf(newIp, newPrefix, reorderedDns, newDns, newRoutes, empty, link).forEachIndexed { index, snapshot ->
            tracker.onLink(1, snapshot)
            tracker.onLink(1, snapshot.copy())
            assertEquals(index + 1, changes)
        }
        assertEquals(listOf(true), availability)
    }

    @Test fun handoffResetsBothBaselinesAndIgnoresDelayedCallbacksFromOldNetwork() {
        tracker.onAvailable(1)
        tracker.onValidation(1, true)
        tracker.onLink(1, link)
        tracker.onAvailable(2)
        assertEquals(2, changes)
        tracker.onLink(2, link.copy(routes = emptySet()))
        tracker.onLost(1, stillOnline = false)
        tracker.onValidation(1, true)
        tracker.onLink(1, link)
        assertEquals(2, changes)
        assertEquals(listOf(true, true), availability)
        tracker.onValidation(2, true)
        tracker.onLink(2, link)
        assertEquals(4, changes)
    }

    @Test fun lossIgnoresLateSignalsAndPreservesHandoffOnlyWhenStillOnline() {
        tracker.onAvailable(1)
        tracker.onLink(1, link)
        tracker.onLost(1, stillOnline = true)
        tracker.onValidation(1, true)
        tracker.onLink(1, link.copy(dnsServers = emptyList()))
        assertEquals(0, changes)
        tracker.onAvailable(2)
        assertEquals(1, changes)
        tracker.onLost(2, stillOnline = false)
        tracker.onAvailable(2)
        tracker.onLink(2, link)
        assertEquals(1, changes)
        assertEquals(listOf(true, true, true, false, true), availability)
    }
}
