package jp.rei.dv2003

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

private const val TAG = "DV2003.Audio"

/**
 * Built-in camcorder mic chain (RESEARCH §4): omni capsule picks up the body's own mechanics
 * (zoom motor, handling), a fixed tape/mic noise floor, then AGC pulls everything toward a
 * target level — so silence "pumps" the hiss up. Runs continuously (meters in STBY too).
 */
class AudioEngine {
    @Volatile var recorder: Recorder? = null
    @Volatile var zoomHeld = false
    @Volatile private var thumpPending = false
    @Volatile private var running = false
    private var thread: Thread? = null
    var rate = 48000; private set
    val isRunning get() = running

    fun thump() { thumpPending = true }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "dv-audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun open(): Pair<AudioRecord, Int>? {
        for (r in intArrayOf(48000, 44100)) for (ch in intArrayOf(2, 1)) {
            val cfg = if (ch == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val min = AudioRecord.getMinBufferSize(r, cfg, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            try {
                val ar = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, r, cfg, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, 8192))
                if (ar.state == AudioRecord.STATE_INITIALIZED) { rate = r; return ar to ch }
                ar.release()
            } catch (e: Exception) { Log.w(TAG, "AudioRecord $r/$ch", e) }
        }
        return null
    }

    private fun loop() {
        val (ar, inCh) = open() ?: run { running = false; return }
        val fs = rate.toFloat()
        val block = 1024
        val inBuf = ShortArray(block * inCh)
        val l = FloatArray(block); val r = FloatArray(block)
        val out = ShortArray(block * 4 + 16)
        val chain = arrayOf(Chain(fs), Chain(fs))
        val rnd = java.util.Random()
        // AGC envelope (shared L/R like a stereo-linked camcorder AGC)
        val atk = 1f - exp(-1f / (0.005f * fs))
        val rel = 1f - exp(-1f / (0.400f * fs))
        var env = 1e-4f
        val target = 0.1259f                 // -18 dBFS
        val maxGain = 15.85f                 // +24 dB
        val hissAmp = 0.00251f * sqrt(3f)    // -52 dBFS RMS, uniform white
        val zoomAmp = 0.01f                  // -40 dBFS
        val thumpAmp = 0.1f                  // -20 dBFS
        var zoomPhase = 0
        var thumpPos = -1
        var t = 0L
        val period120 = (0.120f * fs).toInt()
        val blip = (0.018f * fs).toInt()
        val thumpLen = (0.080f * fs).toInt()
        var mL = 0f; var mR = 0f
        var resamplePos = 0.0
        var lastMono = 0f
        var lastL = 0f; var lastR = 0f
        var aa: Array<Biquad>? = null; var aaRate = 0

        try {
            ar.startRecording()
            while (running) {
                val n = ar.read(inBuf, 0, inBuf.size)
                if (n <= 0) continue
                val frames = n / inCh
                if (thumpPending) { thumpPending = false; thumpPos = 0 }
                val zoom = zoomHeld
                var sL = 0f; var sR = 0f
                for (i in 0 until frames) {
                    var xl = inBuf[i * inCh] / 32768f
                    var xr = if (inCh == 2) inBuf[i * inCh + 1] / 32768f else xl
                    xl = chain[0].filter(xl, DvState.windNr)
                    xr = chain[1].filter(xr, DvState.windNr)
                    // Body-borne noise reaching the omni mic (before AGC, so AGC lifts it too).
                    var mech = (rnd.nextFloat() * 2f - 1f) * hissAmp
                    if (zoom) {
                        // Zoom motor: 90 Hz square blips every 120 ms.
                        if (zoomPhase < blip) mech += zoomAmp * sign(sin(2f * PI.toFloat() * 90f * zoomPhase / fs))
                        zoomPhase = (zoomPhase + 1) % period120
                    } else zoomPhase = 0
                    if (thumpPos in 0 until thumpLen) {
                        // REC-button handling thump: 70 Hz decaying burst, 80 ms.
                        mech += thumpAmp * sin(2f * PI.toFloat() * 70f * thumpPos / fs) * exp(-thumpPos / (0.025f * fs))
                        thumpPos++
                    }
                    xl += mech; xr += mech
                    // AGC: RMS envelope, attack 5 ms / release 400 ms, target -18 dBFS, max +24 dB.
                    val p = maxOf(xl * xl, xr * xr)
                    env += (p - env) * (if (p > env) atk else rel)
                    val g = min(maxGain, target / sqrt(env).coerceAtLeast(1e-6f))
                    l[i] = softClip(xl * g); r[i] = softClip(xr * g)
                    sL += l[i] * l[i]; sR += r[i] * r[i]
                    t++
                }
                // Meters (also in STBY, like the hardware)
                mL = maxOf(dbfs(sqrt(sL / frames)), mL - 3f); mR = maxOf(dbfs(sqrt(sR / frames)), mR - 3f)
                DvState.levelL = mL; DvState.levelR = mR

                val rec = recorder ?: continue
                if (rec.stopping) { rec.finishAudio(); recorder = null; continue }
                var cnt = 0
                if (rec.audioCh == 2 && rec.audioRate == rate) {
                    for (i in 0 until frames) { out[cnt++] = toS(l[i]); out[cnt++] = toS(r[i]) }
                } else if (rec.lp12) {
                    // I5 LP: DV 32 kHz / 12-bit audio. Anti-alias (2-pole Butterworth 14 kHz) -> linear-interp
                    // resample to 32 kHz, stereo kept -> 16-bit values masked to 12-bit steps (low 4 bits cleared).
                    val f = aa?.takeIf { aaRate == rate }
                        ?: arrayOf(Biquad.lowpass(14000f, rate.toFloat()), Biquad.lowpass(14000f, rate.toFloat())).also { aa = it; aaRate = rate }
                    for (i in 0 until frames) { l[i] = f[0].process(l[i]); r[i] = f[1].process(r[i]) }
                    val step = rate.toDouble() / rec.audioRate
                    while (resamplePos < frames) {
                        val i0 = resamplePos.toInt()
                        val fr = (resamplePos - i0).toFloat()
                        val al = if (i0 == 0) lastL else l[i0 - 1]
                        val ar2 = if (i0 == 0) lastR else r[i0 - 1]
                        out[cnt++] = q12(al + (l[i0] - al) * fr)
                        out[cnt++] = q12(ar2 + (r[i0] - ar2) * fr)
                        resamplePos += step
                    }
                    resamplePos -= frames
                    lastL = l[frames - 1]; lastR = r[frames - 1]
                } else {
                    // WEB: mono, resampled to 22.05 kHz (linear interpolation).
                    val step = rate.toDouble() / rec.audioRate
                    while (resamplePos < frames) {
                        val i0 = resamplePos.toInt()
                        val fr = (resamplePos - i0).toFloat()
                        val a = if (i0 == 0) lastMono else (l[i0 - 1] + r[i0 - 1]) * 0.5f
                        val b = (l[i0] + r[i0]) * 0.5f
                        val v = a + (b - a) * fr
                        if (rec.audioCh == 2) { out[cnt++] = toS(v); out[cnt++] = toS(v) } else out[cnt++] = toS(v)
                        resamplePos += step
                    }
                    resamplePos -= frames
                    lastMono = (l[frames - 1] + r[frames - 1]) * 0.5f
                }
                try { rec.writeAudio(out, cnt) } catch (e: Exception) { Log.e(TAG, "writeAudio", e) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio loop", e)
        } finally {
            recorder?.let { if (it.stopping) it.finishAudio() }
            try { ar.stop() } catch (_: Exception) {}
            ar.release()
        }
    }

    private fun toS(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()

    /** 12-bit word length on a 16-bit carrier: mask off the low 4 bits (linear; real DV 12-bit is companded). */
    private fun q12(v: Float): Short = (toS(v).toInt() and -16).toShort()   // -16 = 0x...FFF0

    /** Soft clip: tanh above -3 dBFS. */
    private fun softClip(x: Float): Float {
        val th = 0.708f
        val a = abs(x)
        if (a <= th) return x
        return sign(x) * (th + (1f - th) * tanh((a - th) / (1f - th)))
    }

    /** WIND NR ON: one-pole LP 6 kHz + HP 120 Hz. OFF: HP 60 Hz only. */
    private class Chain(fs: Float) {
        private val hp60 = OnePoleHp(60f, fs)
        private val hp120 = OnePoleHp(120f, fs)
        private val lp = (1f - exp(-2f * PI.toFloat() * 6000f / fs))
        private var lpState = 0f
        fun filter(x: Float, wind: Boolean): Float {
            return if (wind) {
                lpState += (x - lpState) * lp
                hp120.process(lpState)
            } else hp60.process(x)
        }
    }

    /** RBJ biquad (direct form I). */
    private class Biquad(private val b0: Float, private val b1: Float, private val b2: Float, private val a1: Float, private val a2: Float) {
        private var x1 = 0f; private var x2 = 0f; private var y1 = 0f; private var y2 = 0f
        fun process(x: Float): Float {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
        companion object {
            fun lowpass(fc: Float, fs: Float, q: Float = 0.7071f): Biquad {
                val w = 2.0 * PI * fc / fs
                val alpha = sin(w) / (2.0 * q)
                val c = kotlin.math.cos(w)
                val a0 = 1.0 + alpha
                return Biquad(((1 - c) / 2 / a0).toFloat(), ((1 - c) / a0).toFloat(), ((1 - c) / 2 / a0).toFloat(),
                    (-2 * c / a0).toFloat(), ((1 - alpha) / a0).toFloat())
            }
        }
    }

    private class OnePoleHp(fc: Float, fs: Float) {
        private val a: Float
        private var x1 = 0f
        private var y1 = 0f
        init { val rc = 1f / (2f * PI.toFloat() * fc); val dt = 1f / fs; a = rc / (rc + dt) }
        fun process(x: Float): Float { val y = a * (y1 + x - x1); x1 = x; y1 = y; return y }
    }
}

/** UI sounds synthesised as PCM (no assets). */
class Beeper {
    private val rate = 44100
    private val recStart by lazy { tone(listOf(Triple(1568f, 0.060f, 0f))) }
    private val recStop by lazy { tone(listOf(Triple(1568f, 0.050f, 0f), Triple(1568f, 0.050f, 0.050f))) }
    private val shutter by lazy { shutterClick() }
    private val tick by lazy { tone(listOf(Triple(3000f, 0.002f, 0f))) }

    fun recStart() = play(recStart)
    fun recStop() = play(recStop)
    fun shutter() = play(shutter)
    fun tick() = play(tick)
    fun tapeInsert() = play(tapeIn)
    fun tapeEject() = play(tapeOut)

    private val tapeIn by lazy { tapeMech(eject = false) }
    private val tapeOut by lazy { tapeMech(eject = true) }

    /**
     * Cassette mechanism. Insert: low thump (90 Hz + weaker 180 Hz so phone speakers render it, exp decay 45 ms)
     * then the latch click 110 ms later. Eject: the reverse order (click, then thump 50 ms later), ×0.6 quieter.
     */
    private fun tapeMech(eject: Boolean): ShortArray {
        val g = if (eject) 0.6f else 1f
        val buf = FloatArray((0.26f * rate).toInt())
        val thumpAt = if (eject) 0.050f else 0f
        val clickAt = if (eject) 0f else 0.110f
        val t0 = (thumpAt * rate).toInt()
        for (i in 0 until (0.18f * rate).toInt()) {
            val t = i / rate.toFloat()
            val e = exp(-t / 0.045f) * min(1f, i / (0.003f * rate))
            buf[t0 + i] += ((sin(2 * PI * 90 * t) * 0.55 + sin(2 * PI * 180 * t) * 0.25) * e * g).toFloat()
        }
        val rnd = java.util.Random(11)
        val c0 = (clickAt * rate).toInt()
        for (i in 0 until (0.010f * rate).toInt()) {
            val e = exp(-i / (0.0015f * rate))
            buf[c0 + i] += ((rnd.nextFloat() * 2 - 1) * 0.45f * e + sin(2 * PI * 2600 * i / rate).toFloat() * 0.25f * e) * g
        }
        return ShortArray(buf.size) { (buf[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
    }

    private fun tone(parts: List<Triple<Float, Float, Float>>): ShortArray {
        val total = parts.maxOf { it.second + it.third } + 0.01f
        val buf = ShortArray((total * rate).toInt())
        for ((f, dur, start) in parts) {
            val s0 = (start * rate).toInt(); val n = (dur * rate).toInt()
            for (i in 0 until n) {
                val env = min(1f, min(i, n - i) / (0.002f * rate))
                buf[s0 + i] = (sin(2 * PI * f * i / rate) * 0.35 * env * 32767).toInt().toShort()
            }
        }
        return buf
    }

    /** Two-tone mechanical click: short high noise burst, then a lower tonal tick 40 ms later. */
    private fun shutterClick(): ShortArray {
        val buf = ShortArray((0.09f * rate).toInt())
        val rnd = java.util.Random(7)
        for (i in 0 until (0.008f * rate).toInt()) {
            val e = exp(-i / (0.002f * rate))
            buf[i] = ((rnd.nextFloat() * 2 - 1) * 0.5f * e * 32767 + sin(2 * PI * 2200 * i / rate) * 0.2 * e * 32767).toInt().toShort()
        }
        val s1 = (0.040f * rate).toInt()
        for (i in 0 until (0.012f * rate).toInt()) {
            val e = exp(-i / (0.003f * rate))
            buf[s1 + i] = (sin(2 * PI * 1200 * i / rate) * 0.45 * e * 32767).toInt().toShort()
        }
        return buf
    }

    private fun play(pcm: ShortArray) {
        if (!DvState.beep) return
        Thread {
            try {
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()
                t.write(pcm, 0, pcm.size)
                t.play()
                Thread.sleep((pcm.size * 1000L / rate) + 80)
                t.stop(); t.release()
            } catch (e: Exception) { Log.w(TAG, "beep", e) }
        }.start()
    }
}
