package dev.audiolink

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Process
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.max

/** Subscribes, opens an open NDP to the first transmitter found, and plays its stream. */
class AwareReceiver(ctx: Context, private val bufferMs: Int) : AwareRole(ctx) {
    private var sub: SubscribeDiscoverySession? = null
    private var peer: PeerHandle? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var network: Network? = null
    private var caps: NetworkCapabilities? = null
    private var ifName: String? = null
    private var player: RxLink? = null

    private var msgId = 0
    private var discoveredAt = 0L
    private var connectMs = -1L
    private var reconnects = -1

    override fun onSessionReady(s: WifiAwareSession) {
        s.subscribe(SubscribeConfig.Builder().setServiceName(Proto.SERVICE).build(),
            object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                    sub = session
                    status("Searching for a transmitter…")
                }
                override fun onServiceDiscovered(p: PeerHandle, ssi: ByteArray, filter: List<ByteArray>) {
                    if (peer == null) connect(p)
                }
                override fun onSessionConfigFailed() = restart("Subscribe failed")
                override fun onSessionTerminated() = restart("Subscribe terminated")
            }, handler)
    }

    private fun connect(p: PeerHandle) {
        val s = sub ?: return
        peer = p
        discoveredAt = System.nanoTime()
        status("Transmitter found, opening data path…")

        // Ask the publisher to request its side of the NDP; repeat until the link is up.
        val join = "join:${UUID.randomUUID()}".toByteArray()
        val sendJoin = object : Runnable {
            override fun run() {
                if (peer !== p || network != null) return
                s.sendMessage(p, msgId++, join)
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(sendJoin)

        val spec = WifiAwareNetworkSpecifier.Builder(s, p).build()   // open, no passphrase
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { if (netCb === this) { network = n; maybeStartPlayer() } }
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                if (netCb === this) { caps = c; maybeStartPlayer() }
            }
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                if (netCb === this) { ifName = lp.interfaceName; maybeStartPlayer() }
            }
            override fun onLost(n: Network) { if (netCb === this) restart("Data path lost") }
            override fun onUnavailable() { if (netCb === this) restart("Data path timed out") }
        }
        netCb = cb
        cm.requestNetwork(req, cb, handler, 20_000)
    }

    private fun maybeStartPlayer() {
        val n = network ?: return
        val c = caps ?: return
        val iface = ifName ?: return
        if (player != null) return
        connectMs = (System.nanoTime() - discoveredAt) / 1_000_000
        player = try {
            val peerIp: InetAddress = (c.transportInfo as? WifiAwareNetworkInfo)?.peerIpv6Addr
                ?: Inet6Address.getByAddress("ff02::1", InetAddress.getByName("ff02::1").address,
                    NetworkInterface.getByName(iface))      // fallback: link-local all-nodes, learn real addr from replies
            Log.i(Proto.TAG, "NDP up on $iface, transmitter $peerIp")
            reconnects++
            status("Connected in $connectMs ms, buffering…")
            RxLink(n, peerIp, Proto.PORT, bufferMs,
                header = { linkHeader() },
                onFirstAudio = { status("Playing (data path up in $connectMs ms)") },
                onDead = { why -> handler.post { restart(why) } })
        } catch (e: IOException) {
            Log.e(Proto.TAG, "socket", e); null
        }
    }

    private fun linkHeader(): String {
        val c = caps
        val sig = c?.signalStrength?.takeIf { it != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED }
        return "Link: ${c?.linkDownstreamBandwidthKbps?.let { "${it / 1000} Mbps" } ?: "?"}" +
            ", signal ${sig?.let { "$it dBm" } ?: "n/a"}, connect $connectMs ms, reconnects $reconnects"
    }

    override fun onTeardown() {
        player?.close(); player = null
        netCb?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        netCb = null; network = null; caps = null; ifName = null
        sub?.close(); sub = null
        peer = null
    }
}

/** UDP receive + jitter buffer + low-latency AudioTrack + RTT probes. */
internal class RxLink(
    network: Network?,            // Aware: bind to the NDP network; Wi-Fi Direct: null (p2p iface is routable)
    txAddr: InetAddress,
    private val port: Int,
    bufferMs: Int,
    private val header: () -> String,
    private val onFirstAudio: () -> Unit,
    private val onDead: (String) -> Unit,
) {
    private val sock = DatagramSocket().also { network?.bindSocket(it); it.soTimeout = 300 }
    @Volatile private var tx = InetSocketAddress(txAddr, port)
    @Volatile private var running = true
    @Volatile private var lastRx = System.nanoTime()
    private var gotAudio = false

    private val target = max(1, bufferMs / Proto.FRAME_MS)
    private val jb = JitterBuffer(target)
    private val rtts = ArrayList<Double>()
    private var lastSeq = -1L
    private var gapPkts = 0

    private val track: AudioTrack = run {
        val min = AudioTrack.getMinBufferSize(Proto.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(Proto.RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(max(min, Proto.FRAME_BYTES * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    init {
        thread(name = "rx-net") { netLoop() }
        thread(name = "rx-play") { playLoop() }
        thread(name = "rx-ctl") { ctlLoop() }
    }

    private fun netLoop() {
        val buf = ByteArray(2048)
        val p = DatagramPacket(buf, buf.size)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        while (running) {
            try {
                p.length = buf.size
                sock.receive(p)
            } catch (e: SocketTimeoutException) { continue } catch (e: IOException) { continue }
            lastRx = System.nanoTime()
            if (p.address != tx.address) tx = InetSocketAddress(p.address, port)  // learn real addr
            bb.clear(); bb.limit(p.length)
            when (bb.get()) {
                Proto.T_AUDIO -> if (p.length == Proto.AUDIO_PKT) {
                    val seq = bb.int.toLong() and 0xffffffffL
                    if (lastSeq >= 0 && seq > lastSeq + 1) gapPkts += (seq - lastSeq - 1).toInt().coerceAtMost(1000)
                    if (seq > lastSeq || seq < lastSeq - 3000) lastSeq = seq
                    val f = ShortArray(Proto.FRAME_SAMPLES)
                    bb.asShortBuffer().get(f)
                    jb.put(seq, f)
                    if (!gotAudio) { gotAudio = true; onFirstAudio() }
                }
                Proto.T_PONG -> if (p.length >= 13) {
                    bb.int
                    val rtt = (System.nanoTime() - bb.long) / 1e6
                    synchronized(rtts) { rtts += rtt }
                }
            }
        }
    }

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val silence = ShortArray(Proto.FRAME_SAMPLES)
        val faded = ShortArray(Proto.FRAME_SAMPLES)
        var last: ShortArray? = null
        track.play()
        while (running) {
            val f = jb.take()
            val out = when {
                f != null -> { last = f; f }
                last != null -> {   // one frame of simple concealment: repeat at half volume, then silence
                    for (i in faded.indices) faded[i] = (last!![i] / 2).toShort()
                    last = null; faded
                }
                else -> silence
            }
            track.write(out, 0, out.size)   // blocking: paces this loop at the DAC rate
        }
        track.stop(); track.release()
    }

    private fun ctlLoop() {
        val ping = ByteArray(13)
        val pb = ByteBuffer.wrap(ping).order(ByteOrder.LITTLE_ENDIAN)
        var id = 0
        var tick = 0
        while (running) {
            if (tick % 5 == 0) send(byteArrayOf(Proto.T_HELLO))
            pb.clear(); pb.put(Proto.T_PING).putInt(id++).putLong(System.nanoTime())
            send(ping)
            if (tick % 5 == 4) emitStats()
            if (System.nanoTime() - lastRx > 5_000_000_000L) {
                running = false; onDead("No packets for 5 s"); break
            }
            tick++
            Thread.sleep(200)
        }
    }

    private fun send(b: ByteArray) {
        try { sock.send(DatagramPacket(b, b.size, tx)) } catch (e: IOException) { /* link flapping */ }
    }

    private fun emitStats() {
        val s = jb.snapshotAndReset()
        val r = synchronized(rtts) { rtts.toList().also { rtts.clear() } }
        val gaps = gapPkts; gapPkts = 0
        val rttAvg = if (r.isEmpty()) Double.NaN else r.average()
        val trackMs = track.bufferSizeInFrames * 1000.0 / Proto.RATE
        // Network one-way (≈RTT/2) + jitter buffer + AudioTrack buffer + one capture frame
        val est = rttAvg / 2 + s.depthFrames * Proto.FRAME_MS + trackMs + Proto.FRAME_MS
        Hub.stats(header() + "\n" + String.format(
            "RTT  avg %.1f  min %.1f  max %.1f ms  (pings %d/5)\n" +
            "Audio %d pkt/s  lost %d  late %d  concealed %d  silent %d\n" +
            "Buffer %d ms (target %d)  dropped %d  rebuffers %d  underruns %d\n" +
            "Est. latency ≈ %.0f ms  (rtt/2 + buffer + %.0f ms output)",
            rttAvg, r.minOrNull() ?: Double.NaN, r.maxOrNull() ?: Double.NaN, r.size,
            s.received, gaps, s.late, s.concealed, s.silent,
            s.depthFrames * Proto.FRAME_MS, target * Proto.FRAME_MS, s.dropped, s.rebuffers, track.underrunCount,
            est, trackMs))
    }

    fun close() { running = false; sock.close() }
}
