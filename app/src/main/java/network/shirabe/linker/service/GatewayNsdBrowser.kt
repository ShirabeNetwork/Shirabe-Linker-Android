package network.shirabe.linker.service

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import network.shirabe.linker.core.GatewayWakeup
import java.util.concurrent.Executors

/**
 * One process-wide browser. Serialize callback ownership, including pre-34 resolves that
 * cannot be cancelled and may finish after a network change. Never export NSD endpoints.
 */
class GatewayNsdBrowser(context: Context) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private var active: Discovery? = null
    private var resolving = false
    private val pending = linkedMapOf<String, Pair<Discovery, NsdServiceInfo>>()

    fun start(network: Network, names: Set<String>, onChange: (String, GatewayWakeup?) -> Unit) {
        executor.execute {
            stopCurrent()
            if (names.isEmpty() || manager == null) return@execute
            val listener = Discovery(names, onChange)
            active = listener
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    manager.discoverServices(GatewayWakeup.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, network, executor, listener)
                } else {
                    manager.discoverServices(GatewayWakeup.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
                }
            }.onFailure { active = null }
        }
    }

    fun stop() = executor.execute { stopCurrent() }

    private fun stopCurrent() {
        val old = active ?: return
        active = null
        pending.clear()
        old.subscriptions.values.forEach { it() }
        old.subscriptions.clear()
        runCatching { manager?.stopServiceDiscovery(old) }
    }

    private inner class Discovery(
        val names: Set<String>,
        val onChange: (String, GatewayWakeup?) -> Unit,
    ) : NsdManager.DiscoveryListener {
        val subscriptions = mutableMapOf<String, () -> Unit>()
        val found = mutableMapOf<String, NsdServiceInfo>()

        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = executor.execute {
            if (active === this) stopCurrent()
        }

        override fun onServiceFound(info: NsdServiceInfo) = executor.execute {
            val name = info.serviceName
            if (active !== this || name !in names || name in subscriptions) return@execute
            found[name] = info
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                subscribe(info)
            } else {
                enqueue(info)
            }
        }

        override fun onServiceLost(info: NsdServiceInfo) = executor.execute {
            val name = info.serviceName
            if (active !== this || found.remove(name) == null) return@execute
            pending.remove(name)
            subscriptions.remove(name)?.invoke()
            onChange(name, null)
        }

        fun deliver(original: NsdServiceInfo, resolved: NsdServiceInfo) {
            val name = original.serviceName
            if (active !== this || found[name] !== original || resolved.serviceName != name) return
            val txt = resolved.attributes.mapValues { (_, value) -> value?.toString(Charsets.US_ASCII).orEmpty() }
            GatewayWakeup.parse(txt)?.let { onChange(name, it) }
        }

        fun enqueue(info: NsdServiceInfo) {
            pending[info.serviceName] = this to info
            resolveNext()
        }

        @RequiresApi(34)
        private fun subscribe(info: NsdServiceInfo) {
            val name = info.serviceName
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) = deliver(info, serviceInfo)
                override fun onServiceLost() {
                    if (active === this@Discovery && found[name] === info) onChange(name, null)
                }
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    if (active !== this@Discovery || found[name] !== info) return
                    subscriptions.remove(name)
                    enqueue(info)
                }
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            runCatching {
                manager!!.registerServiceInfoCallback(info, executor, callback)
                subscriptions[name] = { runCatching { manager.unregisterServiceInfoCallback(callback) } }
            }.onFailure { enqueue(info) }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val name = pending.keys.firstOrNull() ?: return
        val (owner, original) = pending.remove(name) ?: return
        resolving = true
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) = finish(null)
            override fun onServiceResolved(info: NsdServiceInfo) = finish(info)
            private fun finish(result: NsdServiceInfo?) = executor.execute {
                resolving = false
                if (result != null) owner.deliver(original, result)
                resolveNext()
            }
        }
        runCatching { manager!!.resolveService(original, listener) }.onFailure {
            resolving = false
            resolveNext()
        }
    }
}
