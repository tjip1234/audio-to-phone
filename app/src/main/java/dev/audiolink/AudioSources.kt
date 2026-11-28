package dev.audiolink

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/** Produces one 10 ms mono 48 kHz frame per read(), blocking at real-time pace. */
interface AudioSource {
    fun start() {}
    fun read(frame: ShortArray)
    fun stop() {}

    companion object {
        fun create(name: String, ctx: Context, song: Uri?): AudioSource = when (name) {
            "mic" -> MicSource()
            "laptop" -> LaptopSource()
            "song" -> song?.let { SongSource(ctx, it) } ?: ToneSource()
            else -> ToneSource()
        }
    }
}

/** Sleeps so that frames come out every 10 ms on average (absolute schedule, no drift). */
class Pacer {
    private var next = 0L
    fun await() {
        val now = System.nanoTime()
        if (next == 0L || now - next > 100_000_000L) next = now   // first call or we stalled: resync
        val d = next - now
        if (d > 0) Thread.sleep(d / 1_000_000, (d % 1_000_000).toInt())
        next += Proto.FRAME_MS * 1_000_000L
    }
}

/**
 * Quiet 440 Hz tone with a loud 50 ms 1 kHz beep at the start of every second.
 * Record both phones with a third device and measure beep offset = true mouth-to-ear latency.
 */
class ToneSource : AudioSource {
    private val pacer = Pacer()
    private var n = 0L
    override fun read(frame: ShortArray) {
        pacer.await()
        for (i in frame.indices) {
            val inSecond = (n % Proto.RATE).toInt()
            val t = n.toDouble() / Proto.RATE
            frame[i] = if (inSecond < Proto.RATE / 20)
                (sin(2 * PI * 1000 * t) * 16000).toInt().toShort()
            else
                (sin(2 * PI * 440 * t) * 3000).toInt().toShort()
            n++
        }
    }
}

@SuppressLint("MissingPermission") // RECORD_AUDIO is requested by MainActivity before starting
class MicSource : AudioSource {
    private var rec: AudioRecord? = null
    override fun start() {
        val min = AudioRecord.getMinBufferSize(Proto.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, Proto.RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(min, Proto.FRAME_BYTES * 4)
        ).also { it.startRecording() }
    }
    override fun read(frame: ShortArray) {
        var off = 0
        while (off < frame.size) {
            val r = rec?.read(frame, off, frame.size - off) ?: -1
            if (r <= 0) { frame.fill(0, off); Thread.sleep(Proto.FRAME_MS.toLong()); return }
            off += r
        }
    }
    override fun stop() { rec?.run { stop(); release() }; rec = null }
}

/**
 * Raw s16le mono 48 kHz PCM from the laptop over USB: `adb reverse tcp:50010 tcp:50010`
 * makes 127.0.0.1:50010 on the phone reach laptop/feed.py. Silence while disconnected.
 */
class LaptopSource : AudioSource {
    private var sock: Socket? = null
    private var input: DataInputStream? = null
    private var lastAttempt = 0L
    private val pacer = Pacer()
    private val bytes = ByteArray(Proto.FRAME_BYTES)
    private val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    override fun read(frame: ShortArray) {
        val inp = input ?: connect()
        if (inp == null) { pacer.await(); frame.fill(0); return }
        try {
            // Drop backlog so latency can't creep up if the phone stalled.
            while (inp.available() >= Proto.FRAME_BYTES * 3) inp.skipBytes(Proto.FRAME_BYTES)
            inp.readFully(bytes)
            bb.rewind(); bb.asShortBuffer().get(frame)
        } catch (e: IOException) {
            Log.w(Proto.TAG, "laptop feed lost: $e"); close(); frame.fill(0)
        }
    }

    private fun connect(): DataInputStream? {
        val now = System.currentTimeMillis()
        if (now - lastAttempt < 1000) return null
        lastAttempt = now
        return try {
            val s = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress("127.0.0.1", Proto.LAPTOP_PORT), 300) }
            sock = s
            DataInputStream(s.getInputStream().buffered(Proto.FRAME_BYTES * 8)).also {
                input = it; Hub.status("laptop feed connected", "Source")
            }
        } catch (e: IOException) { null }
    }

    private fun close() { runCatching { sock?.close() }; sock = null; input = null }
    override fun stop() = close()
}

/**
 * Decodes an audio file (any format MediaCodec supports), downmixes to mono,
 * resamples to 48 kHz (linear) and loops it forever at real-time pace.
 */
class SongSource(private val ctx: Context, private val uri: Uri) : AudioSource {
    private val pacer = Pacer()
    private val info = MediaCodec.BufferInfo()
    private lateinit var ex: MediaExtractor
    private lateinit var codec: MediaCodec
    private var srcRate = Proto.RATE
    private var channels = 2
    private var inputDone = false

    private var mono = FloatArray(16384); private var monoLen = 0; private var pos = 0.0
    private var out = ShortArray(16384); private var outLen = 0

    override fun start() {
        ex = MediaExtractor().apply { setDataSource(ctx, uri, null) }
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IOException("No audio track in $uri")
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            .apply { configure(fmt, null, null, 0); start() }
        Hub.status("song ${fmt.getString(MediaFormat.KEY_MIME)}, $srcRate Hz, $channels ch", "Source")
    }

    override fun read(frame: ShortArray) {
        pacer.await()
        while (outLen < frame.size) decodeStep()
        System.arraycopy(out, 0, frame, 0, frame.size)
        System.arraycopy(out, frame.size, out, 0, outLen - frame.size)
        outLen -= frame.size
    }

    private fun decodeStep() {
        if (!inputDone) {
            val i = codec.dequeueInputBuffer(5000)
            if (i >= 0) {
                val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                if (n < 0) {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                } else {
                    codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance()
                }
            }
        }
        val o = codec.dequeueOutputBuffer(info, 5000)
        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            srcRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else if (o >= 0) {
            val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
            buf.position(info.offset); buf.limit(info.offset + info.size)
            val sb = buf.asShortBuffer()
            val frames = sb.remaining() / channels
            if (monoLen + frames > mono.size) mono = mono.copyOf(max(mono.size * 2, monoLen + frames))
            repeat(frames) {
                var acc = 0
                repeat(channels) { acc += sb.get() }
                mono[monoLen++] = acc.toFloat() / channels
            }
            codec.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {   // loop the song
                ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                codec.flush(); inputDone = false
            }
            resample()
        }
    }

    private fun resample() {
        val step = srcRate.toDouble() / Proto.RATE
        while (pos + 1 < monoLen) {
            val i = pos.toInt(); val fr = (pos - i).toFloat()
            if (outLen == out.size) out = out.copyOf(out.size * 2)
            out[outLen++] = (mono[i] * (1 - fr) + mono[i + 1] * fr).toInt().coerceIn(-32768, 32767).toShort()
            pos += step
        }
        val used = pos.toInt()
        System.arraycopy(mono, used, mono, 0, monoLen - used)
        monoLen -= used; pos -= used
    }

    override fun stop() {
        runCatching { codec.stop(); codec.release() }
        runCatching { ex.release() }
    }
}
