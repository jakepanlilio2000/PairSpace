// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.pairspace.app.core.Logx
import com.pairspace.app.pairing.DiscoveryRecord
import com.pairspace.app.pairing.PairingCode
import java.net.Inet4Address
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `NsdManager` wrapper for `_pairspace._tcp.` discovery
 * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §2).
 *
 * Android's NSD service rejects overlapping calls with `FAILURE_ALREADY_ACTIVE`, so every
 * `registerService`/`discoverServices`/`unregisterService`/`stopServiceDiscovery` runs on one
 * serialised executor, exactly one resolve is in flight at a time, and a generation counter drops
 * late callbacks from a previous start. Discovery is a convenience only: the 8-character code and
 * the QR payload remain the guaranteed paths, and nothing here pairs anything by itself.
 */
class NsdDiscovery(
    context: Context,
    private val listener: Listener,
) {

    interface Listener {
        fun onPeers(peers: List<DiscoveryRecord.DiscoveredPeer>)
        fun onDiscoveryState(state: DiscoveryRecord.DiscoveryState)
    }

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pairspace-nsd").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val queue = DiscoveryRecord.ResolveQueue()
    private val peers = LinkedHashMap<String, DiscoveryRecord.DiscoveredPeer>()
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)
    private val discovering = AtomicBoolean(false)
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registered = false
    private var ownPrefix: String? = null
    private var discoveryWindow: Runnable? = null

    /** Registers this phone and starts discovery. Idempotent. */
    fun start(port: Int, ownFingerprintPrefix: String?, inviteCode: String?, label: String) {
        val manager = nsdManager ?: return
        if (discovering.getAndSet(true)) return
        ownPrefix = ownFingerprintPrefix
        val current = generation.incrementAndGet()
        val serviceName = "PairSpace-${(ownFingerprintPrefix ?: "local").take(8)}"
        executor.execute {
            runCatching { register(manager, port, ownFingerprintPrefix, inviteCode, label, serviceName, current) }
                .onFailure { Logx.w("NSD: register failed", it) }
            runCatching { discover(manager, current) }
                .onFailure { Logx.w("NSD: discover failed", it) }
        }
        val window = Runnable {
            if (current != generation.get()) return@Runnable
            stopDiscoveryOnly()
            publish(DiscoveryRecord.DiscoveryState.WINDOW_CLOSED)
        }
        discoveryWindow = window
        main.postDelayed(window, DiscoveryRecord.DISCOVERY_WINDOW_MS)
    }

    /** Stops discovery and unregisters; safe from any lifecycle callback and idempotent. */
    fun stop() {
        generation.incrementAndGet()
        discovering.set(false)
        discoveryWindow?.let { main.removeCallbacks(it) }
        discoveryWindow = null
        queue.clear()
        peers.clear()
        publishPeers()
        val manager = nsdManager ?: return
        val currentDiscovery = discoveryListener
        val currentRegistration = registrationListener
        discoveryListener = null
        registrationListener = null
        executor.execute {
            currentDiscovery?.let { runCatching { manager.stopServiceDiscovery(it) } }
            if (registered) currentRegistration?.let { runCatching { manager.unregisterService(it) } }
            registered = false
        }
    }

    // ------------------------------------------------------------------- register

    private fun register(
        manager: NsdManager,
        port: Int,
        ownFingerprintPrefix: String?,
        inviteCode: String?,
        label: String,
        serviceName: String,
        current: Int,
    ) {
        val info = NsdServiceInfo().apply {
            serviceType = DiscoveryRecord.SERVICE_TYPE
            this.serviceName = serviceName
            this.port = port
            setAttribute("v", PairingCode.VERSION.toString())
            ownFingerprintPrefix?.let { setAttribute("d", it.take(8)) }
            setAttribute("s", "open")
            setAttribute("n", label.take(30))
            inviteCode?.let { setAttribute("c", it) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                if (current != generation.get()) return
                registered = true
                Logx.d("NSD: registered as ${serviceInfo?.serviceName ?: serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                if (current != generation.get()) return
                registered = false
                if (errorCode == NsdManager.FAILURE_INTERNAL_ERROR) {
                    // One retry after 500 ms; a failure then only costs us the advertisement.
                    main.postDelayed({
                        if (current == generation.get()) {
                            executor.execute { runCatching { register(manager, port, ownFingerprintPrefix, inviteCode, label, serviceName, current) } }
                        }
                    }, 500)
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {
                registered = false
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                registered = false
            }
        }
        registrationListener = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Logx.w("NSD: could not register the service", it) }
    }

    // ------------------------------------------------------------------- discover

    private fun discover(manager: NsdManager, current: Int) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) {
                if (current != generation.get()) return
                publish(DiscoveryRecord.DiscoveryState.DISCOVERING)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                val info = serviceInfo ?: return
                if (current != generation.get()) return
                val attributes = info.attributes.mapValues { (_, value) -> String(value, Charsets.UTF_8) }
                val parsed = DiscoveryRecord.parseTxt(info.serviceName ?: "unknown", attributes, ownPrefix)
                if (parsed.status == DiscoveryRecord.PeerStatus.SELF) return
                peers[parsed.key] = parsed
                publishPeers()
                if (queue.offer(parsed.key, info.serviceName ?: parsed.key)) resolveNext(manager, current)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                val name = serviceInfo?.serviceName ?: return
                if (current != generation.get()) return
                val key = peers.keys.firstOrNull { it == name } ?: name
                peers.remove(key)
                queue.remove(key)
                publishPeers()
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                if (current != generation.get()) return
                publish(DiscoveryRecord.DiscoveryState.WINDOW_CLOSED)
            }

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                if (current != generation.get()) return
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                    publish(DiscoveryRecord.DiscoveryState.THROTTLED)
                } else {
                    publish(DiscoveryRecord.DiscoveryState.IDLE)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                if (current != generation.get()) return
                publish(DiscoveryRecord.DiscoveryState.IDLE)
            }
        }
        discoveryListener = listener
        runCatching { manager.discoverServices(DiscoveryRecord.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Logx.w("NSD: could not start discovery", it) }
    }

    private fun resolveNext(manager: NsdManager, current: Int) {
        val next = queue.next() ?: return
        main.postDelayed({
            if (current != generation.get()) return@postDelayed
            runCatching {
                manager.resolveService(buildServiceInfo(next.serviceName), object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                        if (current != generation.get()) return
                        queue.finish(success = false)
                        markUnresolved(next.key)
                        resolveNext(manager, current)
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                        if (current != generation.get()) return
                        val info = serviceInfo ?: return
                        val host = addressOf(info)
                        val peer = peers[next.key] ?: return
                        val resolved = DiscoveryRecord.resolved(peer, host, info.port)
                        peers[next.key] = resolved
                        publishPeers()
                        queue.finish(success = resolved.status == DiscoveryRecord.PeerStatus.READY)
                        resolveNext(manager, current)
                    }
                })
            }.onFailure {
                queue.finish(success = false)
                markUnresolved(next.key)
            }
        }, DiscoveryRecord.RESOLVE_GAP_MS)
    }

    @Suppress("DEPRECATION")
    private fun buildServiceInfo(name: String): NsdServiceInfo = NsdServiceInfo().apply {
        serviceType = DiscoveryRecord.SERVICE_TYPE
        serviceName = name
    }

    @Suppress("DEPRECATION")
    private fun addressOf(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= 34) {
            val addresses = info.hostAddresses
            val first = addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            return first?.hostAddress
        }
        return info.host?.hostAddress
    }

    private fun markUnresolved(key: String) {
        peers[key]?.let { peers[key] = it.copy(status = DiscoveryRecord.PeerStatus.UNRESOLVED, selectable = false) }
        publishPeers()
    }

    private fun stopDiscoveryOnly() {
        val manager = nsdManager ?: return
        val current = discoveryListener ?: return
        discoveryListener = null
        executor.execute { runCatching { manager.stopServiceDiscovery(current) } }
    }

    private fun publish(state: DiscoveryRecord.DiscoveryState) = main.post { listener.onDiscoveryState(state) }

    private fun publishPeers() {
        val snapshot = peers.values.toList()
        main.post { listener.onPeers(snapshot) }
    }
}
