package dev.audiolink

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.IOException

/**
 * Wi-Fi Direct fallback for phones without Wi-Fi Aware.
 *
 * Zero-touch trick (Android 10+): the transmitter creates an autonomous group with a FIXED
 * network name + passphrase, and the receiver joins it with WifiP2pConfig.Builder using the same
 * credentials. No WPS/PIN negotiation happens, so neither phone shows an invitation dialog, and the
 * phone's normal Wi-Fi connection stays up (STA + P2P concurrency).
 * "Nearby" is implied: the group is only reachable within Wi-Fi range.
 */
object DirectCfg {
    const val NAME = "DIRECT-AL-AudioLink"      // must start with "DIRECT-xy"
    const val PASS = "audiolink-zero-touch-v1"  // 8..63 chars; a shared app secret, not a user PIN
    const val PORT = 50006
    /**
     * Pin the group to 2.4 GHz channel 6 (a P2P social channel). Without this the F7 picked
     * channel 9 and the Redmi's fast-join scan (≈0.5 s, social channels only) never found it.
     */
    const val FREQ = 2437
}

@SuppressLint("MissingPermission")  // NEARBY_WIFI_DEVICES (33+) / location (<33) requested by MainActivity
abstract class DirectBase(protected val ctx: Context) : Role {
    private val thread = HandlerThread("p2p").apply { start() }
    protected val handler = Handler(thread.looper)
    protected val p2p: WifiP2pManager = ctx.getSystemService(WifiP2pManager::class.java)
    protected var ch: WifiP2pManager.Channel? = null
    protected var running = false
    protected var p2pEnabled = false
    private val retry = Runnable { if (running) { ensureChannel(); onTick() } }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { handler.post { onBroadcast(i) } }
    }

    protected fun status(s: String) = Hub.status(s, "Wi-Fi Direct")

    override fun start() { handler.post {
        running = true
        ensureChannel()
        val f = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(receiver, f)
        // Both actions are sticky: we immediately get the current P2P state and connection.
    } }

    override fun stop() { handler.post {
        running = false
        handler.removeCallbacks(retry)
        runCatching { ctx.unregisterReceiver(receiver) }
        onStop()
        ch?.close(); ch = null
        thread.quitSafely()
    } }

    protected fun schedule(ms: Long) { handler.removeCallbacks(retry); handler.postDelayed(retry, ms) }

    private fun ensureChannel() {
        if (ch == null) ch = p2p.initialize(ctx, thread.looper) {
            handler.post { ch = null; if (running) { status("P2P channel lost, reinitialising…"); onDown(); schedule(2000) } }
        }
    }

    private fun onBroadcast(i: Intent) {
        if (!running) return
        when (i.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                p2pEnabled = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                if (p2pEnabled) schedule(300) else { onDown(); status("off (turn Wi-Fi on). Waiting…") }
            }
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val info: WifiP2pInfo? = if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                onConnectionChanged(info)
            }
        }
    }

    protected fun listener(ok: () -> Unit, fail: (String) -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { handler.post(ok) }
        override fun onFailure(reason: Int) {
            handler.post { fail(when (reason) {
                WifiP2pManager.P2P_UNSUPPORTED -> "P2P unsupported"
                WifiP2pManager.BUSY -> "busy"
                WifiP2pManager.ERROR -> "error"
                else -> "reason $reason"
            }) }
        }
    }

    /** mode 0 = fixed DirectCfg.FREQ, 1 = whole 2.4 GHz band, 2 = framework auto. */
    protected fun config(mode: Int, freq: Int = DirectCfg.FREQ): WifiP2pConfig = WifiP2pConfig.Builder()
        .setNetworkName(DirectCfg.NAME)
        .setPassphrase(DirectCfg.PASS)
        .apply {
            when (mode) {
                0 -> setGroupOperatingFrequency(freq)
                1 -> setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            }
        }
        .build()

    protected fun modeName(mode: Int) = when (mode) { 0 -> "${DirectCfg.FREQ} MHz"; 1 -> "2.4 GHz band"; else -> "auto" }

    /** Called (on [handler]) when it's time to (re)try creating/joining. */
    protected abstract fun onTick()
    protected abstract fun onConnectionChanged(info: WifiP2pInfo?)
    /** P2P went away: drop sockets/players. */
    protected abstract fun onDown()
    protected abstract fun onStop()
}

/** Transmitter side: keep an autonomous group up with the fixed credentials. */
class DirectGroupOwner(ctx: Context, private val links: MutableList<TxLink>) : DirectBase(ctx) {
    private var creatingSince = 0L
    private var groupUp = false
    private var failures = 0
    private var link: TxLink? = null

    override fun onTick() {
        val c = ch ?: return
        if (!p2pEnabled || groupUp) return
        if (creatingSince != 0L && System.nanoTime() - creatingSince < 10_000_000_000L) return
        creatingSince = System.nanoTime()
        // Same channel as our own Wi-Fi connection (SCC) => radio never hops channels => low jitter.
        // Measured on F7: group on ch 6 while STA on ch 9 gave 30-300 ms RTT bursts.
        @Suppress("DEPRECATION")
        val staFreq = ctx.getSystemService(WifiManager::class.java).connectionInfo?.frequency ?: -1
        val freq = if (staFreq in 2400..2500) staFreq else DirectCfg.FREQ
        val mode = if (failures < 2) 0 else 2          // fixed channel unless the chip keeps refusing it
        status("creating group \"${DirectCfg.NAME}\" ($freq MHz${if (freq == staFreq) ", same as Wi-Fi" else ""})…")
        val create = {
            p2p.createGroup(c, config(mode, freq), listener(
                ok = { status("group requested, waiting for it to come up…"); schedule(10_500) },
                fail = { why -> creatingSince = 0; failures++; status("createGroup failed ($why), retrying"); schedule(3000) }))
        }
        // Clear any stale group (e.g. after a crash) first; failure just means there was none.
        p2p.removeGroup(c, listener(ok = create, fail = { create() }))
    }

    override fun onConnectionChanged(info: WifiP2pInfo?) {
        if (info?.groupFormed == true && info.isGroupOwner) {
            creatingSince = 0
            if (!groupUp) {
                groupUp = true
                link = try { TxLink("Direct", DirectCfg.PORT, null).also { links += it } } catch (e: IOException) {
                    Log.e(Proto.TAG, "socket", e); null
                }
                failures = 0
                val addr = info.groupOwnerAddress?.hostAddress
                p2p.requestGroupInfo(ch) { g ->
                    status("group up at $addr on ${g?.frequency ?: "?"} MHz, waiting for a receiver…")
                }
            }
        } else if (groupUp) {
            onDown()
            status("group lost, recreating…")
            schedule(1000)
        }
    }

    override fun onDown() {
        groupUp = false; creatingSince = 0
        link?.let { links.remove(it); it.close() }; link = null
    }

    override fun onStop() {
        onDown()
        ch?.let { p2p.removeGroup(it, null) }
    }
}

/** Receiver side: join the fixed-credential group, then stream from the group owner. */
class DirectReceiver(ctx: Context, private val bufferMs: Int) : DirectBase(ctx) {
    private var joiningSince = 0L
    private var attempt = 0
    private var lastScan = 0L
    private var player: RxLink? = null
    private var connectMs = -1L
    private var reconnects = -1

    override fun onTick() {
        val c = ch ?: return
        if (!p2pEnabled || player != null) return
        if (joiningSince != 0L) {
            if (System.nanoTime() - joiningSince < 20_000_000_000L) return
            p2p.cancelConnect(c, null)                 // join attempt timed out: start over
            status("join timed out (transmitter out of range?), retrying…")
        }
        // While connected to normal Wi-Fi, the Redmi's P2P join only reads the *cached* STA scan
        // results (its own P2P scan returns in ~2 ms without going on air). So trigger a real scan
        // first; Android allows 4 app scans / 2 min, hence at most one per 30 s.
        val now = System.nanoTime()
        if (now - lastScan > 30_000_000_000L) {
            lastScan = now
            @Suppress("DEPRECATION")
            val ok = runCatching { ctx.getSystemService(WifiManager::class.java).startScan() }.getOrDefault(false)
            Log.i(Proto.TAG, "Wi-Fi scan requested: $ok")
            if (ok) { status("scanning for \"${DirectCfg.NAME}\"…"); schedule(3000); return }
        }
        joiningSince = System.nanoTime()
        val mode = attempt++ % 3
        status("looking for \"${DirectCfg.NAME}\" (${modeName(mode)})…")
        p2p.connect(c, config(mode), listener(
            ok = { status("joining group…"); schedule(20_500) },
            fail = { why -> joiningSince = 0; status("connect failed ($why), retrying"); schedule(3000) }))
    }

    override fun onConnectionChanged(info: WifiP2pInfo?) {
        val go = info?.groupOwnerAddress
        if (info?.groupFormed == true && !info.isGroupOwner && go != null) {
            if (player != null) return
            connectMs = if (joiningSince != 0L) (System.nanoTime() - joiningSince) / 1_000_000 else -1
            joiningSince = 0
            reconnects++
            status("joined in $connectMs ms, transmitter ${go.hostAddress}, buffering…")
            player = try {
                RxLink(null, go, DirectCfg.PORT, bufferMs,
                    header = { "Link: Wi-Fi Direct, join $connectMs ms, reconnects $reconnects" },
                    onFirstAudio = { status("playing (joined in $connectMs ms)") },
                    onDead = { why -> handler.post { relink(why) } })
            } catch (e: IOException) {
                Log.e(Proto.TAG, "socket", e); null
            }
        } else if (player != null) {
            relink("group lost")
        } else if (joiningSince != 0L && System.nanoTime() - joiningSince > 300_000_000L) {
            // FORMATION_FAILURE arrives as "not formed" within ~0.5 s: move on instead of waiting 20 s.
            joiningSince = 0
            status("join failed (${modeName((attempt - 1) % 3)}), trying next mode…")
            schedule(1500)
        }
    }

    private fun relink(why: String) {
        onDown()
        ch?.let { p2p.removeGroup(it, null) }
        status("$why, reconnecting…")
        schedule(1000)
    }

    override fun onDown() {
        player?.close(); player = null
        joiningSince = 0
    }

    override fun onStop() {
        onDown()
        ch?.let { p2p.removeGroup(it, null) }
    }
}
