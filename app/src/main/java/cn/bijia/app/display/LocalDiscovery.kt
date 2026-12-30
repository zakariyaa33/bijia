package cn.bijia.app.display

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** One user-initiated lookup. No socket probes, host lookups or cached ports. */
internal class LocalDiscovery(context: Context) {
    private val app = context.applicationContext

    suspend fun find(pairing: Boolean, timeoutMs: Long): InetSocketAddress? {
        if (Build.VERSION.SDK_INT < 34 || timeoutMs <= 0) return null
        return withContext(Dispatchers.IO) {
            val manager = checkNotNull(app.getSystemService(NsdManager::class.java))
            LocalLookup(AndroidNsd(manager), pairing).find(timeoutMs)
        }
    }
}

private fun assignedAddresses(): List<InetAddress> = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }
} catch (_: Exception) { emptyList() }

// Match the actual address, never a service name, subnet or RFC1918 range. Inet6Address.equals
// ignores the zone, so restore the local zone for a link-local address and reject conflicting ones.
internal fun localEndpoint(port: Int, advertised: List<InetAddress>, assigned: List<InetAddress>): InetSocketAddress? {
    if (port !in 1..65535) return null
    val address = advertised.mapNotNull { candidate ->
        if (candidate.isAnyLocalAddress || candidate.isMulticastAddress) return@mapNotNull null
        val local = if (candidate.isLoopbackAddress) candidate else assigned.firstOrNull {
            it == candidate && (candidate !is Inet6Address || candidate.scopeId == 0 ||
                it is Inet6Address && it.scopeId == candidate.scopeId)
        } ?: return@mapNotNull null
        // Rebuild from the literal bytes so a name attached to an NSD response cannot be resolved later.
        when {
            local is Inet6Address && local.isLinkLocalAddress && local.scopeId == 0 -> null
            local is Inet6Address && local.scopeId > 0 -> Inet6Address.getByAddress(null, local.address, local.scopeId)
            else -> InetAddress.getByAddress(local.address)
        }
    }.minByOrNull { if (it.isLoopbackAddress) 2 else if (it is Inet4Address) 0 else 1 } ?: return null
    return InetSocketAddress(address, port)
}

@RequiresApi(34)
internal interface LocalNsd {
    fun start(type: String, listener: NsdManager.DiscoveryListener)
    fun stop(listener: NsdManager.DiscoveryListener)
    fun watch(service: NsdServiceInfo, callback: NsdManager.ServiceInfoCallback)
    fun unwatch(callback: NsdManager.ServiceInfoCallback)
    fun resolve(service: NsdServiceInfo, listener: NsdManager.ResolveListener)
    fun cancelResolution(listener: NsdManager.ResolveListener)
}

@RequiresApi(34)
private class AndroidNsd(private val manager: NsdManager) : LocalNsd {
    override fun start(type: String, listener: NsdManager.DiscoveryListener) =
        manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
    override fun stop(listener: NsdManager.DiscoveryListener) = manager.stopServiceDiscovery(listener)
    override fun watch(service: NsdServiceInfo, callback: NsdManager.ServiceInfoCallback) =
        manager.registerServiceInfoCallback(service, Runnable::run, callback)
    override fun unwatch(callback: NsdManager.ServiceInfoCallback) = manager.unregisterServiceInfoCallback(callback)
    // Only for systems that failed to register live updates for this discovered instance.
    @Suppress("DEPRECATION")
    override fun resolve(service: NsdServiceInfo, listener: NsdManager.ResolveListener) =
        manager.resolveService(service, Runnable::run, listener)
    override fun cancelResolution(listener: NsdManager.ResolveListener) = manager.stopServiceResolution(listener)
}

@RequiresApi(34)
internal class LocalLookup(
    private val nsd: LocalNsd, pairing: Boolean,
    private val assigned: () -> List<InetAddress> = ::assignedAddresses
) : NsdManager.DiscoveryListener {
    private val type = if (pairing) "_adb-tls-pairing._tcp" else "_adb-tls-connect._tcp"
    private data class Key(val name: String, val network: Network?)
    private val watches = mutableMapOf<Key, Watch>()
    // NSD callbacks only enqueue metadata. Registration, address checks and cleanup run in order
    // in the caller's coroutine, including when cancellation races a service-found callback.
    private val events = Channel<() -> InetSocketAddress?>(Channel.BUFFERED)

    suspend fun find(timeoutMs: Long): InetSocketAddress? = withTimeoutOrNull(timeoutMs) {
        try {
            nsd.start(type, this@LocalLookup)
            for (event in events) {
                currentCoroutineContext().ensureActive()
                event()?.let { return@withTimeoutOrNull it }
            }
        } finally {
            events.cancel()
            runCatching { nsd.stop(this@LocalLookup) }
            watches.values.toList().forEach { it.remove() }
        }
        null
    }

    private fun post(event: () -> InetSocketAddress?) {
        if (events.trySend(event).isFailure) events.close()
    }

    private fun key(info: NsdServiceInfo): Key? {
        val kind = info.serviceType?.lowercase()?.trim('.')?.removeSuffix(".local")
        val name = info.serviceName
        return if (kind == type && !name.isNullOrBlank()) Key(name.lowercase(), info.network) else null
    }

    private fun endpoint(info: NsdServiceInfo): InetSocketAddress? =
        if (info.port in 1..65535 && info.hostAddresses.isNotEmpty())
            localEndpoint(info.port, info.hostAddresses, assigned()) else null

    override fun onServiceFound(info: NsdServiceInfo) = post {
        val key = key(info) ?: return@post null
        endpoint(info)?.let { return@post it }
        if (key !in watches) {
            val watch = Watch(key, info)
            watches[key] = watch
            try { nsd.watch(info, watch) }
            catch (e: CancellationException) { throw e }
            catch (e: SecurityException) { throw e }
            catch (_: RuntimeException) { watch.resolveOnce() }
        }
        null
    }

    override fun onServiceLost(info: NsdServiceInfo) = post {
        key(info)?.let { watches[it]?.remove() }
        null
    }

    override fun onDiscoveryStarted(serviceType: String) = Unit
    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        events.close(IllegalStateException("Service discovery unavailable"))
    }
    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { events.close() }
    override fun onDiscoveryStopped(serviceType: String) { events.close() }

    private inner class Watch(private val id: Key, private val found: NsdServiceInfo) :
        NsdManager.ServiceInfoCallback, NsdManager.ResolveListener {
        private var resolving = false

        fun resolveOnce() {
            if (watches[id] !== this || resolving) return
            resolving = true
            try { nsd.resolve(found, this) }
            catch (e: CancellationException) { throw e }
            catch (e: SecurityException) { throw e }
            catch (_: RuntimeException) { remove(false) }
        }

        fun remove(stop: Boolean = true) {
            if (watches[id] !== this) return
            watches.remove(id)
            if (stop) runCatching {
                if (resolving) nsd.cancelResolution(this) else nsd.unwatch(this)
            }
        }

        private fun current(info: NsdServiceInfo): InetSocketAddress? {
            val updated = key(info) ?: return null
            if (watches[id] !== this || updated.name != id.name ||
                id.network != null && updated.network != id.network) return null
            return endpoint(info)
        }

        // Addresses may arrive in several updates. Never accept a remote address, but do
        // not discard a subsequent local IPv4/IPv6 record on the same registration.
        override fun onServiceUpdated(info: NsdServiceInfo) = post {
            if (!resolving) current(info) else null
        }
        // ServiceInfoCallback can report a temporary loss followed by another update.
        // DiscoveryListener.onServiceLost is authoritative for retiring the instance.
        override fun onServiceLost() = Unit
        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = post {
            // Only compatibility failures are eligible. Respect any permission denial.
            if (errorCode == NsdManager.FAILURE_INTERNAL_ERROR || errorCode == NsdManager.FAILURE_BAD_PARAMETERS)
                resolveOnce() else remove(false)
            null
        }
        override fun onServiceInfoCallbackUnregistered() = post { if (!resolving) remove(false); null }
        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = post { remove(false); null }
        override fun onServiceResolved(info: NsdServiceInfo) = post {
            val address = current(info)
            remove(false)
            address
        }
    }
}
