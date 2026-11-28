package dev.audiolink

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Wire protocol (UDP over the Wi-Fi Aware data path, all little-endian):
 *   AUDIO  [1][seq u32][480 x s16 PCM]    transmitter -> receiver, every 10 ms
 *   HELLO  [2]                            receiver -> transmitter, every 1 s (keepalive / "send to me")
 *   PING   [3][id u32][t i64 nanoTime]    receiver -> transmitter, every 200 ms
 *   PONG   [4][id u32][t i64]             transmitter echoes PING -> receiver computes RTT
 *
 * Discovery: transmitter publishes SERVICE; receiver subscribes, sends a "join:<nonce>"
 * discovery message, and both sides request an OPEN (unencrypted) NDP to each other.
 */
object Proto {
    const val TAG = "AudioLink"
    const val SERVICE = "audiolink-v1"
    const val PORT = 50005
    const val LAPTOP_PORT = 50010          // adb reverse tcp:50010 -> laptop/feed.py

    const val RATE = 48000
    const val FRAME_MS = 10
    const val FRAME_SAMPLES = RATE * FRAME_MS / 1000   // 480
    const val FRAME_BYTES = FRAME_SAMPLES * 2          // 960
    const val AUDIO_PKT = 5 + FRAME_BYTES

    const val T_AUDIO: Byte = 1
    const val T_HELLO: Byte = 2
    const val T_PING: Byte = 3
    const val T_PONG: Byte = 4
}

/** A transmitter or receiver owned by LinkService. */
interface Role {
    fun start()
    fun stop()
}

/** Tiny bridge from the service/worker threads to the UI and the notification. */
object Hub {
    private val main = Handler(Looper.getMainLooper())

    @Volatile var running = false
    @Volatile var status = "Idle"; private set
    private val statusBySource = LinkedHashMap<String, String>()   // one line per transport
    @Volatile var stats = ""; private set

    var uiListener: (() -> Unit)? = null        // main thread only
    var notifier: ((String) -> Unit)? = null    // main thread only

    fun status(s: String, source: String = "") {
        synchronized(statusBySource) {
            statusBySource[source] = s
            status = statusBySource.entries.joinToString("\n") { (k, v) -> if (k.isEmpty()) v else "$k: $v" }
        }
        Log.i(Proto.TAG, "STATUS ${if (source.isEmpty()) "" else "[$source] "}$s")
        main.post { uiListener?.invoke(); notifier?.invoke(s) }
    }

    fun clear() { synchronized(statusBySource) { statusBySource.clear() }; stats = "" }

    fun stats(s: String) {
        stats = s
        Log.i(Proto.TAG, "STATS " + s.replace("\n", " | "))
        main.post { uiListener?.invoke() }
    }
}
