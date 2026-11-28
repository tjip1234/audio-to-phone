package dev.audiolink

/**
 * Reorders frames by sequence number and holds [target] frames (target x 10 ms) of slack.
 * - Missing frame at play time  -> "concealed" (lost or arrived too late)
 * - Frame arriving after its slot -> "late"
 * - Buffer too deep (clock drift / burst) -> oldest frames "dropped" to keep latency bounded,
 *   at most one per 5 frames so a burst is absorbed instead of dumped (Wi-Fi Direct is bursty)
 * - Buffer empty -> rebuffer until [target] frames are queued again
 */
class JitterBuffer(private val target: Int) {
    private val frames = HashMap<Long, ShortArray>()
    private var next = -1L
    private var highest = -1L
    private var playing = false
    private var everPlayed = false

    private var received = 0; private var concealed = 0; private var late = 0
    private var dropped = 0; private var silent = 0; private var rebuffers = 0
    private var sinceDrop = 0

    @Synchronized fun put(seq: Long, f: ShortArray) {
        received++
        if (highest >= 0 && (seq < highest - 3000 || seq > highest + 3000)) {   // transmitter restarted
            frames.clear(); next = -1; highest = -1; playing = false
        }
        if (next >= 0 && seq < next) { late++; return }
        frames[seq] = f
        if (seq > highest) highest = seq
    }

    /** Called every 10 ms by the playback thread. null = play concealment/silence. */
    @Synchronized fun take(): ShortArray? {
        if (!playing) {
            if (frames.size < target) { if (everPlayed) silent++; return null }
            next = maxOf(next, frames.keys.min())
            playing = true; everPlayed = true
        }
        if (highest - next + 1 > target * 2 + 4 && ++sinceDrop >= 5) {
            sinceDrop = 0
            if (frames.remove(next) != null) dropped++
            next++
        }
        while (highest - next + 1 > target * 6 + 20) {   // hard cap: way behind, catch up now
            if (frames.remove(next) != null) dropped++
            next++
        }
        val f = frames.remove(next)
        next++
        if (f == null) {
            concealed++
            if (next > highest) { playing = false; rebuffers++ }
        }
        return f
    }

    data class Snap(val received: Int, val concealed: Int, val late: Int, val dropped: Int,
                    val silent: Int, val rebuffers: Int, val depthFrames: Int)

    @Synchronized fun snapshotAndReset(): Snap {
        val depth = if (playing) (highest - next + 1).toInt().coerceAtLeast(0) else frames.size
        return Snap(received, concealed, late, dropped, silent, rebuffers, depth).also {
            received = 0; concealed = 0; late = 0; dropped = 0; silent = 0; rebuffers = 0
        }
    }
}
