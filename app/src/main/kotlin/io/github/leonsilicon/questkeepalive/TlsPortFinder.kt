package io.github.leonsilicon.questkeepalive

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Finds the wireless debugging (TLS) port of this headset's adbd: adbd advertises it over mDNS as
 * `_adb-tls-connect._tcp`. Other devices on the network advertise the same service, so only a service whose address
 * is one of this headset's own is taken.
 */
class TlsPortFinder(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)

    fun find(timeoutMillis: Long): Int? {
        val own = ownAddresses()
        val found = LinkedBlockingQueue<NsdServiceInfo>()
        val resolved = LinkedBlockingQueue<Int>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = logInfo("mDNS: looking for $serviceType")
            override fun onServiceFound(info: NsdServiceInfo) {
                found.add(info)
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) =
                logWarn("mDNS: discovery failed ($errorCode)")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        val deadline = System.currentTimeMillis() + timeoutMillis
        // mDNS may still hold an old advertisement (a name ending in " (2)") whose port no longer listens, e.g.
        // after wireless debugging was turned off and on: take only a port adbd is listening on, and resolve the
        // services seen so far again until one is.
        val seen = mutableListOf<NsdServiceInfo>()
        var lastRetry = 0L
        try {
            while (System.currentTimeMillis() < deadline) {
                val info = found.poll(500, TimeUnit.MILLISECONDS)
                val toResolve = when {
                    info != null -> listOf(info).also { seen += info }
                    System.currentTimeMillis() - lastRetry > RETRY_MS && seen.isNotEmpty() ->
                        seen.toList().also { lastRetry = System.currentTimeMillis() }
                    else -> continue
                }
                for (service in toResolve) {
                    resolve(service, own, resolved)
                    val port = resolved.poll(5, TimeUnit.SECONDS) ?: continue
                    if (Core.listening(port)) return port
                    logInfo("mDNS: port $port is not listening (an old advertisement); looking further")
                }
            }
            return null
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    @Suppress("DEPRECATION") // registerServiceInfoCallback needs API 34; resolveService works on every version.
    private fun resolve(info: NsdServiceInfo, own: Set<InetAddress>, out: LinkedBlockingQueue<Int>) {
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) =
                logWarn("mDNS: cannot resolve ${info.serviceName} ($errorCode)")

            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host
                if (host != null && host in own) {
                    logInfo("mDNS: this headset's wireless debugging port is ${info.port} (${info.serviceName})")
                    out.add(info.port)
                } else {
                    logInfo("mDNS: skipping ${info.serviceName} at ${host?.hostAddress}:${info.port} (another device)")
                }
            }
        })
    }

    private fun ownAddresses(): Set<InetAddress> =
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.toSet()

    companion object {
        const val SERVICE_TYPE = "_adb-tls-connect._tcp"
        private const val RETRY_MS = 3_000L
    }
}
