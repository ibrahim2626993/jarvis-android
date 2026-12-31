package com.jarvis.assistant

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

object MdnsDiscovery {
    data class Found(val name: String, val host: String, val ip: String, val port: Int, val type: String)

    private val ui = Handler(Looper.getMainLooper())
    private val types = listOf("_ssh._tcp.", "_workstation._tcp.")
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val listeners = ArrayList<NsdManager.DiscoveryListener>()
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var nsd: NsdManager? = null
    @Volatile private var resolving = false
    @Volatile var lastFound: List<Found> = emptyList()
    private val stopTask = Runnable { stop() }

    fun scan(ctx: Context, durationMs: Long = 8000L, onUpdate: (List<Found>) -> Unit = {}) {
        stop()
        val app = ctx.applicationContext
        val mgr = app.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsd = mgr
        val found = ArrayList<Found>()
        lastFound = emptyList()
        try {
            val wm = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            lock = wm?.createMulticastLock("jarvis_mdns")?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}

        fun pump() {
            if (resolving) return
            val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return
            resolving = true
            @Suppress("DEPRECATION")
            try {
                mgr.resolveService(next, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        resolving = false; pump()
                    }
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val ip = info.host?.let { if (it is Inet4Address) it.hostAddress.orEmpty() else it.hostAddress.orEmpty() }.orEmpty()
                        val rawName = info.serviceName.orEmpty().substringBefore(" [").trim()
                        val hostLocal = if (rawName.isNotBlank()) "${rawName.replace(' ', '-')}.local" else ""
                        if (ip.isNotBlank()) {
                            PairedDeviceStore.updateIp(app, hostLocal, ip)
                            val item = Found(rawName.ifBlank { ip }, hostLocal, ip, info.port, info.serviceType.orEmpty())
                            synchronized(found) {
                                if (found.none { it.ip == item.ip && it.port == item.port }) {
                                    found.add(item)
                                    val snap = found.toList()
                                    lastFound = snap
                                    ui.post { onUpdate(snap) }
                                }
                            }
                        }
                        resolving = false; pump()
                    }
                })
            } catch (_: Exception) { resolving = false; pump() }
        }

        for (t in types) {
            val dl = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    synchronized(queue) { queue.addLast(service) }
                    pump()
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            listeners.add(dl)
            try { mgr.discoverServices(t, NsdManager.PROTOCOL_DNS_SD, dl) } catch (_: Exception) {}
        }
        ui.postDelayed(stopTask, durationMs)
    }

    fun stop() {
        ui.removeCallbacks(stopTask)
        val mgr = nsd
        synchronized(listeners) {
            listeners.forEach { try { mgr?.stopServiceDiscovery(it) } catch (_: Exception) {} }
            listeners.clear()
        }
        synchronized(queue) { queue.clear() }
        resolving = false
        try { lock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        lock = null
    }
}
