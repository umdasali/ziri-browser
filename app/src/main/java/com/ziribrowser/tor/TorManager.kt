package com.ziribrowser.tor

import com.ziribrowser.R
import com.ziribrowser.ziriString
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.torproject.jni.TorService
import java.net.InetSocketAddress
import java.net.Proxy

sealed interface TorState {
    data object Off : TorState
    data object Starting : TorState
    data class Connecting(val percent: Int) : TorState
    data class Ready(val socksPort: Int) : TorState
    data class Failed(val reason: String) : TorState
}

/**
 * Runs Tor inside the app (only while a Tor tab is open) and points the web engine at it.
 *
 * Fail-closed on purpose: the moment Tor is wanted, the web engine is told to use a proxy address that goes nowhere,
 * and only switched to Tor's real port once Tor has finished connecting. If anything goes wrong, pages fail to load
 * instead of loading over your normal connection.
 *
 * Android's web engine only allows one proxy setting for the whole app, so while any Tor tab is open every tab uses Tor.
 */
class TorManager(private val app: Application, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state

    private val main = Handler(Looper.getMainLooper())
    private var service: TorService? = null
    private var bound = false
    private var job: Job? = null

    /** Bridge lines to use, as pasted; checked and written to Tor's configuration each time Tor starts. */
    @Volatile var bridges = ""
        private set

    /** Changing the bridges restarts Tor if it is running, so the new ones take effect (the first value set at launch does not). */
    fun setBridges(lines: String) {
        val changed = lines != bridges
        bridges = lines
        if (changed && wanted) retry()
    }

    /** Asks Tor for fresh circuits, so sites can no longer link new visits to earlier ones. False if Tor isn't ready or refused. */
    suspend fun newIdentity(): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (state.value !is TorState.Ready) return@withContext false
        val control = runCatching { service?.torControlConnection }.getOrNull() ?: return@withContext false
        runCatching { control.signal("NEWNYM") }.isSuccess
    }

    /** True while a Tor tab exists (Tor running or starting). */
    @Volatile var wanted = false
        private set

    val proxySupported: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) { service = (binder as TorService.LocalBinder).service }
        override fun onServiceDisconnected(name: ComponentName) {
            // Android ended the Tor service (memory pressure). It comes back through BIND_AUTO_CREATE and bootstraps again, possibly on another
            // port, so nothing may keep pointing at the old one: the loop below notices `service == null` and goes back to waiting.
            service = null
        }
    }

    /** Bumped on every start/stop so a late callback from an earlier run can't change the state of a later one. */
    @Volatile private var generation = 0
    @Volatile private var stoppedAt = 0L

    /** Turns Tor on or off; call when the first Tor tab opens and the last one closes. */
    fun setWanted(on: Boolean) {
        if (on == wanted) return
        wanted = on
        if (on) start() else stop()
    }

    fun retry() { if (wanted) { stopService(); start() } }

    private fun start() {
        if (!proxySupported) { _state.value = TorState.Failed("This device's web engine can't route pages through Tor."); return }
        val gen = ++generation
        _state.value = TorState.Starting
        // Nothing can leak while Tor is still connecting. If this can't be applied, there is no safe way to go on: fail instead of loading directly.
        setWebProxy(DEAD_PORT) { ok -> if (!ok && gen == generation) { _state.value = TorState.Failed(ziriString(R.string.tor_shield_unavailable)); job?.cancel() } }
        // A service that was just stopped is still shutting down; starting the new one on top of it lets the old one's cleanup kill the new daemon.
        val wait = (RESTART_GAP_MS - (System.currentTimeMillis() - stoppedAt)).coerceAtLeast(0)
        main.postDelayed({ if (wanted && gen == generation) launchService(gen) }, wait)
    }

    /** Writes the bridge lines into Tor's own configuration file (replacing any block written earlier) before Tor starts. */
    private fun writeBridgeConfig() {
        runCatching {
            val file = TorService.getTorrc(app)
            val old = if (file.exists()) file.readText() else ""
            val kept = old.replace(Regex("(?s)# ziri-bridges-begin.*?# ziri-bridges-end\n?"), "")
            val lines = Bridges.parse(bridges).orEmpty()
            val block = if (lines.isEmpty()) "" else "# ziri-bridges-begin\nUseBridges 1\n" + lines.joinToString("") { "Bridge $it\n" } + "# ziri-bridges-end\n"
            file.parentFile?.mkdirs()
            file.writeText(kept + block)
        }
    }

    private fun launchService(gen: Int) {
        writeBridgeConfig()
        runCatching {
            val i = Intent(app, TorService::class.java)
            app.startService(i)
            bound = app.bindService(i, connection, Context.BIND_AUTO_CREATE)
        }.onFailure { _state.value = TorState.Failed(ziriString(R.string.tor_couldn_t_start, it.message.orEmpty())); return }
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            var started = System.currentTimeMillis()
            var livePort = 0 // the port the web engine currently uses, 0 while it is on the dead one
            var noControlSince = 0L
            while (wanted && gen == generation) {
                val svc = service
                if (svc == null) {
                    if (livePort != 0) { // the service went away after Ready: park the web engine again and wait for the new one
                        livePort = 0; started = System.currentTimeMillis()
                        setWebProxy(DEAD_PORT) {}
                        _state.value = TorState.Starting
                    }
                } else {
                    // A daemon that was cut off while still connecting can't be stopped from inside the app, and the new one then never gets a control
                    // connection. Only a fresh process clears it, so after a long wait with none, reopen the app (Tor tabs are not kept anyway).
                    if (runCatching { svc.torControlConnection }.getOrNull() == null) {
                        if (noControlSince == 0L) noControlSince = System.currentTimeMillis()
                        else if (System.currentTimeMillis() - noControlSince > 30_000) { restartApp(); return@launch }
                    } else noControlSince = 0L
                    val phase = runCatching { svc.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                    val pct = Regex("PROGRESS=(\\d+)").find(phase)?.groupValues?.get(1)?.toIntOrNull()
                    if (pct != null) {
                        if (pct >= 100) {
                            val port = svc.socksPort
                            // getInfo() above can't be interrupted: if Tor was switched off meanwhile, don't point every tab at a dead proxy.
                            if (!wanted || gen != generation || !kotlin.coroutines.coroutineContext.isActive) return@launch
                            if (port > 0 && port != livePort) {
                                // Only report Ready once the web engine really accepted the proxy; otherwise the tab would load directly.
                                setWebProxy(port) { ok ->
                                    if (gen != generation || !wanted) return@setWebProxy
                                    if (ok) { livePort = port; _state.value = TorState.Ready(port) }
                                    else { _state.value = TorState.Failed(ziriString(R.string.tor_shield_unavailable)); job?.cancel() }
                                }
                            }
                        } else if (livePort == 0) _state.value = TorState.Connecting(pct)
                    }
                }
                if (livePort == 0 && System.currentTimeMillis() - started > 180_000) {
                    _state.value = TorState.Failed(ziriString(R.string.tor_couldn_t_connect_your_network_may_be)); return@launch
                }
                delay(if (livePort != 0) 4000 else 800) // once Ready, keep watching: the service can die or move to another port
            }
        }
    }

    private fun restartApp() {
        runCatching {
            val i = app.packageManager.getLaunchIntentForPackage(app.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            if (i != null) app.startActivity(i)
        }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun stop() {
        generation++
        job?.cancel()
        stopService()
        setWebProxy(null) {} // back to a normal connection
        _state.value = TorState.Off
    }

    private fun stopService() {
        job?.cancel()
        runCatching { if (bound) app.unbindService(connection) }
        bound = false
        service = null
        stoppedAt = System.currentTimeMillis()
        runCatching { app.stopService(Intent(app, TorService::class.java)) }
    }

    /** A SOCKS proxy for Ziri's own downloads while Tor is on; null when Tor isn't connected. */
    fun downloadProxy(): Proxy? = (state.value as? TorState.Ready)?.let { Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", it.socksPort)) }

    /** Applies the proxy setting and reports whether the web engine took it ([done] runs on the main thread). */
    private fun setWebProxy(port: Int?, done: (Boolean) -> Unit) {
        if (!proxySupported) { main.post { done(port == null) }; return }
        main.post {
            val exec = java.util.concurrent.Executor { it.run() }
            runCatching {
                if (port == null) ProxyController.getInstance().clearProxyOverride(exec) { done(true) }
                else ProxyController.getInstance().setProxyOverride(ProxyConfig.Builder().addProxyRule("socks5://127.0.0.1:$port").build(), exec) { done(true) }
            }.onFailure { done(false) }
        }
    }

    private companion object {
        const val DEAD_PORT = 1
        const val RESTART_GAP_MS = 1500L
    }
}
