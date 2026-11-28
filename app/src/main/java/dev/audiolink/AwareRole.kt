package dev.audiolink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.HandlerThread

/**
 * Shared Wi-Fi Aware lifecycle: tracks availability, attaches, and restarts cleanly.
 * All Aware and network callbacks run on [handler] (one thread, so no locking needed).
 */
abstract class AwareRole(protected val ctx: Context) : Role {
    private val thread = HandlerThread("aware").apply { start() }
    protected val handler = Handler(thread.looper)
    private val wam = ctx.getSystemService(WifiAwareManager::class.java)
    protected val cm: ConnectivityManager = ctx.getSystemService(ConnectivityManager::class.java)

    private var session: WifiAwareSession? = null
    private var attaching = false
    protected var running = false
        private set

    private val retry = Runnable { checkAvailability() }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { handler.post { checkAvailability() } }
    }

    override fun start() { handler.post {
        running = true
        val filter = IntentFilter(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(stateReceiver, filter)
        onStart()
        checkAvailability()
    } }

    override fun stop() { handler.post {
        running = false
        handler.removeCallbacks(retry)
        runCatching { ctx.unregisterReceiver(stateReceiver) }
        teardown()
        onStop()
        thread.quitSafely()
    } }

    private fun checkAvailability() {
        if (!running) return
        if (wam.isAvailable) {
            if (session == null && !attaching) attach()
        } else {
            teardown()
            status("Wi-Fi Aware unavailable: turn Wi-Fi on, hotspot off" +
                (if (Build.VERSION.SDK_INT < 33) ", Location ON" else "") + ". Waiting…")
        }
    }

    private fun attach() {
        attaching = true
        status("Attaching to Wi-Fi Aware…")
        wam.attach(object : AttachCallback() {
            override fun onAttached(s: WifiAwareSession) {
                attaching = false
                if (!running) { s.close(); return }
                session = s
                onSessionReady(s)
            }
            override fun onAttachFailed() {
                attaching = false
                restart("Aware attach failed", 2000)
            }
        }, handler)
    }

    /** Tear everything down and start over (re-discovery gives fresh peer handles). */
    protected fun restart(reason: String, delayMs: Long = 1000) {
        if (!running) return
        status("$reason, retrying…")
        teardown()
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, delayMs)
    }

    private fun teardown() {
        onTeardown()
        session?.close()
        session = null
    }

    protected fun status(s: String) = Hub.status(s, "Wi-Fi Aware")

    protected open fun onStart() {}
    protected open fun onStop() {}
    protected abstract fun onSessionReady(s: WifiAwareSession)
    /** Release discovery sessions, network requests and sockets. */
    protected abstract fun onTeardown()
}
