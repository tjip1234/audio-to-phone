package dev.audiolink

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Owns the audio source and fans every 10 ms frame out to all live links.
 * transport: "auto"/"direct" = Wi-Fi Direct group, "aware" = Wi-Fi Aware publish.
 * Not both at once: on the POCO F7 (SM8735) HalDeviceManager refuses to create the P2P
 * interface while a NAN session exists ("Interface resource is not available").
 */
class Transmitter(ctx: Context, private val source: AudioSource, transport: String) : Role {
    private val links = CopyOnWriteArrayList<TxLink>()
    private val hasAware = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
    private val aware = if (transport == "aware" && hasAware) AwarePublisher(ctx, links) else null
    private val direct = if (transport != "aware") DirectGroupOwner(ctx, links) else null

    @Volatile private var on = false
    @Volatile private var sent = 0
    private var audioThread: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    override fun start() {
        on = true
        audioThread = thread(name = "tx-audio") { audioLoop() }
        aware?.start()
        direct?.start()
        main.post(statsTick)
    }

    override fun stop() {
        on = false
        aware?.stop()
        direct?.stop()
        main.removeCallbacks(statsTick)
        audioThread?.join(500)
    }

    private fun audioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frame = ShortArray(Proto.FRAME_SAMPLES)
        val pkt = ByteArray(Proto.AUDIO_PKT)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        var seq = 0
        try {
            source.start()
            while (on) {
                source.read(frame)
                bb.clear(); bb.put(Proto.T_AUDIO); bb.putInt(seq++)
                for (s in frame) bb.putShort(s)
                for (l in links) if (l.sendAudio(pkt)) sent++
            }
        } catch (e: Exception) {
            Log.e(Proto.TAG, "audio loop", e); Hub.status("error: $e", "Source")
        } finally {
            source.stop()
        }
    }

    private val statsTick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val lines = links.map { l ->
                "${l.name}: " + (l.client?.let { c ->
                    "receiver $c, HELLO ${(now - l.lastHello) / 1_000_000} ms ago"
                } ?: "no receiver yet")
            }
            Hub.stats((if (lines.isEmpty()) "No link up yet" else lines.joinToString("\n")) +
                "\nSent: $sent pkt/s (expect 100 per receiver)")
            sent = 0
            main.postDelayed(this, 1000)
        }
    }
}

/** Wi-Fi Aware side of the transmitter: publish, accept an open NDP per receiver. */
class AwarePublisher(ctx: Context, private val links: MutableList<TxLink>) : AwareRole(ctx) {
    private var publish: PublishDiscoverySession? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var joinNonce: String? = null
    private var link: TxLink? = null

    override fun onSessionReady(s: WifiAwareSession) {
        val cfg = PublishConfig.Builder()
            .setServiceName(Proto.SERVICE)
            .setPublishType(PublishConfig.PUBLISH_TYPE_UNSOLICITED)
            .build()
        s.publish(cfg, object : DiscoverySessionCallback() {
            override fun onPublishStarted(session: PublishDiscoverySession) {
                publish = session
                status("publishing \"${Proto.SERVICE}\", waiting for a receiver…")
            }
            override fun onMessageReceived(peer: PeerHandle, message: ByteArray) {
                val msg = String(message)
                if (msg.startsWith("join:") && msg != joinNonce) {
                    joinNonce = msg
                    requestDataPath(peer)
                }
            }
            override fun onSessionConfigFailed() = restart("Publish failed")
            override fun onSessionTerminated() = restart("Publish terminated")
        }, handler)
    }

    private fun requestDataPath(peer: PeerHandle) {
        val pub = publish ?: return
        releaseNetwork()
        status("receiver asked to join, opening data path…")
        val spec = WifiAwareNetworkSpecifier.Builder(pub, peer).build()   // open: no passphrase/PMK
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (netCb !== this) return
                closeLink()
                link = try { TxLink("Aware", Proto.PORT, network).also { links += it } } catch (e: IOException) {
                    Log.e(Proto.TAG, "socket", e); null
                }
                status("data path up, streaming")
            }
            override fun onLost(network: Network) {
                if (netCb !== this) return
                status("data path lost, waiting for a receiver…")
                releaseNetwork()
            }
        }
        netCb = cb
        cm.requestNetwork(req, cb, handler)
    }

    private fun closeLink() { link?.let { links.remove(it); it.close() }; link = null }

    private fun releaseNetwork() {
        closeLink()
        netCb?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        netCb = null
    }

    override fun onTeardown() {
        releaseNetwork()
        joinNonce = null
        publish?.close(); publish = null
    }
}

/**
 * UDP socket for one transport. Learns the receiver's address from HELLO, echoes PINGs.
 * network != null binds to that Network (Aware NDP); null = default routing (Wi-Fi Direct p2p iface).
 */
class TxLink(val name: String, port: Int, network: Network?) {
    private val sock = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(port))
    }.also { network?.bindSocket(it) }

    @Volatile var client: SocketAddress? = null
    @Volatile var lastHello = 0L
    @Volatile private var open = true

    init {
        thread(name = "tx-net-$name") {
            val buf = ByteArray(64)
            val p = DatagramPacket(buf, buf.size)
            while (open) {
                try {
                    p.length = buf.size
                    sock.receive(p)
                } catch (e: IOException) { continue }
                when (buf[0]) {
                    Proto.T_HELLO -> {
                        if (client != p.socketAddress) Log.i(Proto.TAG, "$name: receiver at ${p.socketAddress}")
                        client = p.socketAddress
                        lastHello = System.nanoTime()
                    }
                    Proto.T_PING -> {
                        buf[0] = Proto.T_PONG
                        runCatching { sock.send(DatagramPacket(buf, p.length, p.socketAddress)) }
                    }
                }
            }
        }
    }

    /** Only stream while the receiver keeps saying HELLO (no wasted air time after it leaves). */
    fun sendAudio(pkt: ByteArray): Boolean {
        val c = client ?: return false
        if (System.nanoTime() - lastHello > 3_000_000_000L) return false
        return try { sock.send(DatagramPacket(pkt, pkt.size, c)); true } catch (e: IOException) { false }
    }

    fun close() { open = false; sock.close() }
}
