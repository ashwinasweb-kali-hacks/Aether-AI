package com.aether.ai.automation

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class TvEndpoint(val host: String, val port: Int = 5555, val serviceName: String = "") {
    val address: String get() = "$host:$port"
}

/** Discover legacy ADB endpoints only on the user's current local Wi-Fi network. */
class TvDiscovery(private val context: Context) {
    suspend fun discover(): List<TvEndpoint> {
        val advertised = discoverMdns()
        if (advertised.isNotEmpty()) return advertised
        // Some TVs or routers suppress multicast. Probe only the current private
        // Wi-Fi/Ethernet subnet, only the standard legacy ADB port, on demand.
        return scanLocalAdb()
    }

    private suspend fun discoverMdns(): List<TvEndpoint> {
        val manager = context.getSystemService(NsdManager::class.java)
        val wifi = context.getSystemService(WifiManager::class.java)
        val lock = runCatching { wifi.createMulticastLock("aether-tv-discovery").apply {
            setReferenceCounted(false)
            acquire()
        } }.getOrNull()
        val services = java.util.concurrent.ConcurrentHashMap<String, NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.trimEnd('.').equals("_adb._tcp", true)) {
                    services[service.serviceName] = service
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) { services.remove(service.serviceName) }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        var started = false
        try {
            val ownAddresses = withContext(Dispatchers.IO) {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .flatMap { it.inetAddresses.toList() }.mapNotNull { it.hostAddress }.toSet()
            }
            manager.discoverServices("_adb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            started = true
            // Short collection window; resolve each advertisement separately.
            delay(3500)
            val endpoints = mutableListOf<TvEndpoint>()
            for (service in services.values.take(8)) {
                val resolved = withTimeoutOrNull(3000) { resolve(manager, service) } ?: continue
                val hosts = if (Build.VERSION.SDK_INT >= 34) resolved.hostAddresses else listOfNotNull(resolved.host)
                for (host in hosts) {
                    if (host is Inet4Address && host.isSiteLocalAddress && host.hostAddress !in ownAddresses && resolved.port in 1..65535) {
                        endpoints.add(TvEndpoint(host.hostAddress.orEmpty(), resolved.port, service.serviceName))
                    }
                }
            }
            return endpoints.distinctBy(TvEndpoint::address)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return emptyList() }
        finally {
            if (started) runCatching { manager.stopServiceDiscovery(listener) }
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(manager: NsdManager, service: NsdServiceInfo): NsdServiceInfo? = suspendCancellableCoroutine { continuation ->
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                if (continuation.isActive) continuation.resume(null)
            }
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                if (continuation.isActive) continuation.resume(serviceInfo)
            }
        }
        try { manager.resolveService(service, listener) }
        catch (_: Exception) { if (continuation.isActive) continuation.resume(null) }
    }

    private suspend fun scanLocalAdb(): List<TvEndpoint> = withContext(Dispatchers.IO) {
        val localHosts = mutableSetOf<String>()
        val candidates = linkedSetOf<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (network in interfaces) {
            if (!network.isUp || network.isLoopback || !(network.name.startsWith("wlan") || network.name.startsWith("eth"))) continue
            for (entry in network.interfaceAddresses) {
                val ip = entry.address as? Inet4Address ?: continue
                if (!ip.isSiteLocalAddress) continue
                val address = ip.hostAddress ?: continue
                localHosts.add(address)
                candidates.addAll(localSubnetHosts(address, entry.networkPrefixLength.toInt()))
            }
        }
        val permits = Semaphore(32)
        coroutineScope {
            (candidates - localHosts).take(508).map { host ->
                async {
                    permits.withPermit {
                        try {
                            Socket().use { it.connect(InetSocketAddress(host, 5555), 450) }
                            TvEndpoint(host)
                        } catch (_: java.io.IOException) { null }
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }
}

/** Bound fallback discovery to at most the local /24, excluding network/broadcast. */
fun localSubnetHosts(address: String, prefixLength: Int): List<String> {
    val pieces = address.split('.')
    if (pieces.size != 4) return emptyList()
    val parts = pieces.map { it.toIntOrNull() ?: return emptyList() }
    if (parts.size != 4 || parts.any { it !in 0..255 } || prefixLength !in 1..30) return emptyList()
    val private = parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) || (parts[0] == 192 && parts[1] == 168)
    if (!private) return emptyList()
    val prefix = prefixLength.coerceAtLeast(24)
    val size = 1 shl (32 - prefix)
    val start = parts[3] / size * size
    return (start + 1 until start + size - 1).filter { it != parts[3] }.map { "${parts[0]}.${parts[1]}.${parts[2]}.$it" }
}
