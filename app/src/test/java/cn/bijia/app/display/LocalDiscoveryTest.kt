package cn.bijia.app.display

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalDiscoveryTest {
    private val own = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))
    private val other = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 6))
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun service(name: String, type: String, vararg addresses: InetAddress) = NsdServiceInfo().apply {
        serviceName = name
        serviceType = type
        if (addresses.isNotEmpty()) {
            port = 40321
            hostAddresses = addresses.toList()
        }
    }

    private class FakeNsd : LocalNsd {
        lateinit var type: String
        lateinit var listener: NsdManager.DiscoveryListener
        val callbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
        val released = mutableListOf<NsdManager.ServiceInfoCallback>()
        val resolutions = mutableListOf<NsdManager.ResolveListener>()
        val cancelled = mutableListOf<NsdManager.ResolveListener>()
        var stops = 0
        var announce: () -> Unit = {}
        var update: (NsdServiceInfo, NsdManager.ServiceInfoCallback) -> Unit = { _, _ -> }
        var resolved: (NsdServiceInfo, NsdManager.ResolveListener) -> Unit = { _, _ -> }
        override fun start(type: String, listener: NsdManager.DiscoveryListener) {
            this.type = type
            this.listener = listener
            announce()
        }
        override fun stop(listener: NsdManager.DiscoveryListener) {
            assertSame(this.listener, listener)
            stops++
        }
        override fun watch(service: NsdServiceInfo, callback: NsdManager.ServiceInfoCallback) {
            callbacks += callback
            update(service, callback)
        }
        override fun unwatch(callback: NsdManager.ServiceInfoCallback) { released += callback }
        override fun resolve(service: NsdServiceInfo, listener: NsdManager.ResolveListener) {
            resolutions += listener
            resolved(service, listener)
        }
        override fun cancelResolution(listener: NsdManager.ResolveListener) { cancelled += listener }
    }

    @Test fun acceptsOnlyCurrentAddressesOrLoopbackAndKeepsLocalIpv6Scope() {
        val any = InetAddress.getByAddress(ByteArray(4))
        val multicast = InetAddress.getByAddress(byteArrayOf(-32, 0, 0, -5))
        val packet = listOf(other, any, multicast)
        assertNull(localEndpoint(40321, packet, listOf(own, any, multicast)))
        assertNull(localEndpoint(0, listOf(own), listOf(own)))
        assertNull(localEndpoint(65536, listOf(own), listOf(own)))
        assertEquals(loopback, localEndpoint(40321, listOf(loopback), emptyList())?.address)
        val bytes = ByteArray(16).apply { this[0] = -2; this[1] = -128; this[15] = 1 }
        fun scoped(id: Int) = Inet6Address.getByAddress(null, bytes, id)
        assertNull(localEndpoint(40321, listOf(scoped(3)), listOf(scoped(4))))
        val selected = localEndpoint(40321, listOf(scoped(0)), listOf(scoped(4)))
        assertEquals(4, (selected?.address as Inet6Address).scopeId)
    }

    @Test fun pairingDiscardsOtherServicesRemoteHostsAndDuplicateNotices() = runBlocking {
        val nsd = FakeNsd()
        nsd.announce = {
            assertEquals("_adb-tls-pairing._tcp", nsd.type)
            nsd.listener.onServiceFound(service("other-type", "_adb-tls-connect._tcp"))
            nsd.listener.onServiceFound(service("other-device", nsd.type))
            val local = service("local", nsd.type + ".")
            repeat(2) { nsd.listener.onServiceFound(local) }
        }
        nsd.update = { info, callback ->
            val addresses = if (info.serviceName == "local") arrayOf(loopback, other, own) else arrayOf(other)
            callback.onServiceUpdated(service(info.serviceName, nsd.type, *addresses))
        }
        val result = LocalLookup(nsd, true) { listOf(own) }.find(2500)
        assertEquals(InetSocketAddress(own, 40321), result)
        assertEquals(2, nsd.callbacks.size)
        assertEquals(nsd.callbacks, nsd.released)
        assertEquals(1, nsd.stops)
    }

    @Test fun pairingWaitsForCompleteRecordsAndMatchesOnlyTheAssignedIp() = runBlocking {
        val assigned = InetAddress.getByAddress(byteArrayOf(-58, 18, 0, 1))
        assertEquals("198.18.0.1", assigned.hostAddress)
        assertNull(localEndpoint(40321, listOf(assigned), listOf(own)))
        val nsd = FakeNsd()
        nsd.announce = { nsd.listener.onServiceFound(service("Local", nsd.type + ".")) }
        nsd.update = { _, callback ->
            callback.onServiceUpdated(service("Local", nsd.type, other))
            callback.onServiceLost()
            callback.onServiceUpdated(service("Local", nsd.type, assigned).apply { port = 0 })
            callback.onServiceUpdated(service("Local", "_adb-tls-connect._tcp", loopback))
            callback.onServiceUpdated(service("another", nsd.type, loopback))
            callback.onServiceUpdated(service("LOCAL", nsd.type.uppercase() + ".local.", assigned))
        }
        assertEquals(InetSocketAddress(assigned, 40321), LocalLookup(nsd, true) { listOf(assigned) }.find(2500))
        assertEquals(nsd.callbacks.single(), nsd.released.single())
        assertTrue(nsd.resolutions.isEmpty())
    }

    @Test fun alreadyResolvedDiscoveryUsesOnlyMatchingLocalAddresses() = runBlocking {
        val nsd = FakeNsd()
        nsd.announce = {
            nsd.listener.onServiceFound(service("remote", nsd.type, other))
            nsd.listener.onServiceFound(service("local", nsd.type, own))
        }
        assertEquals(InetSocketAddress(own, 40321), LocalLookup(nsd, true) { listOf(own) }.find(2500))
        assertEquals(1, nsd.callbacks.size)
        assertEquals(nsd.callbacks, nsd.released)
        assertEquals(1, nsd.stops)
    }

    @Test fun unsupportedCallbackResolvesOnlyTheDiscoveredInstanceAndDropsStaleReplies() = runBlocking {
        val nsd = FakeNsd()
        nsd.announce = { nsd.listener.onServiceFound(service("local", nsd.type + ".")) }
        nsd.update = { _, callback ->
            callback.onServiceInfoCallbackRegistrationFailed(NsdManager.FAILURE_INTERNAL_ERROR)
        }
        nsd.resolved = { info, listener ->
            assertEquals("local", info.serviceName)
            if (nsd.resolutions.size == 1) {
                nsd.listener.onServiceLost(info)
                nsd.listener.onServiceFound(info)
                listener.onServiceResolved(service("local", "." + nsd.type, loopback))
            } else listener.onServiceResolved(service("local", "." + nsd.type, own))
        }
        assertEquals(own, LocalLookup(nsd, false) { listOf(own) }.find(2500)?.address)
        assertEquals(2, nsd.resolutions.size)
        assertSame(nsd.resolutions.first(), nsd.cancelled.single())
        assertTrue(nsd.released.isEmpty())
        assertEquals(1, nsd.stops)
    }

    @Test fun systemDenialDoesNotStartAlternativeResolution() = runBlocking {
        val nsd = FakeNsd()
        nsd.announce = { nsd.listener.onServiceFound(service("local", nsd.type)) }
        nsd.update = { _, _ -> throw SecurityException() }
        val failure = runCatching { LocalLookup(nsd, true) { listOf(own) }.find(2500) }
        assertTrue(failure.exceptionOrNull() is SecurityException)
        assertTrue(nsd.resolutions.isEmpty())
        assertEquals(1, nsd.stops)
    }

    @Test fun failedDiscoveryIsDistinctFromATimeout() = runBlocking {
        val nsd = FakeNsd()
        nsd.announce = { nsd.listener.onStartDiscoveryFailed(nsd.type, NsdManager.FAILURE_INTERNAL_ERROR) }
        val failure = runCatching { LocalLookup(nsd, true) { listOf(own) }.find(2500) }
        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        assertEquals(1, nsd.stops)
    }

    @Test fun staleConnectCallbackCannotWinAfterRediscovery() = runBlocking {
        val nsd = FakeNsd()
        nsd.announce = {
            assertEquals("_adb-tls-connect._tcp", nsd.type)
            val info = service("local", nsd.type)
            nsd.listener.onServiceFound(info)
            nsd.listener.onServiceLost(info)
            nsd.listener.onServiceFound(info)
        }
        nsd.update = { _, callback ->
            callback.onServiceUpdated(service("local", nsd.type, if (nsd.callbacks.size == 1) loopback else own))
        }
        assertEquals(own, LocalLookup(nsd, false) { listOf(own) }.find(2500)?.address)
        assertEquals(2, nsd.callbacks.size)
        assertEquals(nsd.callbacks, nsd.released)
        assertEquals(1, nsd.stops)
    }

    @Test fun timeoutAndParentCancellationAlwaysStopDiscoveryAndResolution() = runBlocking {
        for (cancel in listOf(false, true)) {
            val nsd = FakeNsd()
            val started = CompletableDeferred<Unit>()
            nsd.announce = { nsd.listener.onServiceFound(service("local", nsd.type)) }
            nsd.update = { _, _ -> started.complete(Unit) }
            val job = launch {
                assertNull(LocalLookup(nsd, true) { listOf(own) }.find(if (cancel) 5000 else 150))
            }
            withTimeout(2500) { started.await() }
            if (cancel) job.cancelAndJoin() else job.join()
            assertEquals(cancel, job.isCancelled)
            nsd.listener.onServiceFound(service("late", nsd.type))
            nsd.callbacks.single().onServiceUpdated(service("local", nsd.type, own))
            assertEquals(nsd.callbacks, nsd.released)
            assertEquals(1, nsd.stops)
        }
    }
}
