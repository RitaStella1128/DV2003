package jp.rei.dv2003

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "DV2003.Rec"

/**
 * H.264 (surface input) + AAC -> MP4. The real DCT/motion blocking of the "recording layer"
 * comes from this encoder at the mode's low bitrate, never from a shader (SPEC step 7).
 */
class Recorder(private val ctx: Context, val mode: Mode, lp: Boolean, val hasAudio: Boolean) {
    // LP: narrower tracks / longer play -> less data per frame (DV/NIGHT 15 -> 8 Mbps, WEB x0.55).
    private val videoBps = if (lp) mode.videoBpsLp else mode.videoBps
    // Intra independence mirrors the DV25 structure (every frame its own DCT-coded unit, no motion
    // prediction -> no temporal smearing between frames). The DCT basis/quantiser is H.264's, not
    // DV's 8x8 / 2-4-8 DCT with class-based quant tables (see COMPARISON.md). WEB keeps a 1 s GOP.
    private val intraOnly = mode != Mode.WEB

    /** I5: DV LP audio = 32 kHz / 12-bit (IEC 61834). AudioEngine resamples + quantises; AAC 32 kHz stereo 64k. */
    val lp12 = lp && mode != Mode.WEB
    val audioRate = if (lp12) 32000 else mode.audioRate
    val audioCh = mode.audioCh
    private val audioBps = if (lp12) 64_000 else mode.audioBps
    lateinit var inputSurface: Surface
    private val video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val audio: MediaCodec? = if (hasAudio) MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) else null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    var uri: Uri? = null; private set
    var file: File? = null; private set

    private val lock = Any()
    private var vTrack = -1
    private var aTrack = -1
    private var started = false
    private val pending = ArrayList<Triple<Boolean, ByteBuffer, MediaCodec.BufferInfo>>()
    private var lastPts = longArrayOf(-1, -1)
    private val startUs = System.nanoTime() / 1000
    private var audioBaseUs = -1L
    private var audioFrames = 0L
    private val vInfo = MediaCodec.BufferInfo()
    private val aInfo = MediaCodec.BufferInfo()

    @Volatile var stopping = false
    @Volatile var failed = false
    val done = CountDownLatch(if (hasAudio) 2 else 1)

    fun prepare() {
        val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, mode.w, mode.h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, videoBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (intraOnly) 0 else 1)
        }
        try {
            video.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            if (!intraOnly) throw e
            // Encoder rejected all-intra: fall back to the shortest GOP it takes (1 s) at the same bitrate.
            Log.w(TAG, "all-intra rejected, falling back to 1 s GOP", e)
            video.reset()
            vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            video.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = video.createInputSurface()
        video.start()
        audio?.let {
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, audioRate, audioCh).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, audioBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            it.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            it.start()
        }
        val name = "DV_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DV2003")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)
                ?: throw RuntimeException("MediaStore insert failed")
            uri = u
            pfd = ctx.contentResolver.openFileDescriptor(u, "rw")
            muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val dir = legacyDir(ctx); dir.mkdirs()
            val f = File(dir, name); file = f
            muxer = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
    }

    /* ---------------- video (GL thread) ---------------- */

    fun drainVideo(eos: Boolean) { drain(video, vInfo, true, eos) }

    fun finishVideo() {
        try {
            video.signalEndOfInputStream()
            drain(video, vInfo, true, true)
        } finally { done.countDown() }
    }

    /* ---------------- audio (audio thread) ---------------- */

    /** Interleaved 16-bit PCM already at [audioRate]/[audioCh]. */
    fun writeAudio(pcm: ShortArray, count: Int) {
        val a = audio ?: return
        if (audioBaseUs < 0) audioBaseUs = System.nanoTime() / 1000 - count.toLong() / audioCh * 1_000_000L / audioRate
        var off = 0
        var spins = 0
        while (off < count && spins < 50) {
            val idx = a.dequeueInputBuffer(5_000)
            if (idx < 0) { drain(a, aInfo, false, false); spins++; continue }
            val ib = a.getInputBuffer(idx)!!
            ib.clear(); ib.order(ByteOrder.LITTLE_ENDIAN)
            var n = minOf(count - off, ib.remaining() / 2)
            n -= n % audioCh
            ib.asShortBuffer().put(pcm, off, n)
            val pts = audioBaseUs + audioFrames * 1_000_000L / audioRate
            a.queueInputBuffer(idx, 0, n * 2, pts, 0)
            audioFrames += n / audioCh
            off += n
            drain(a, aInfo, false, false)
        }
    }

    fun finishAudio() {
        val a = audio ?: return
        try {
            for (i in 0 until 50) {
                val idx = a.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val pts = maxOf(audioBaseUs, 0) + audioFrames * 1_000_000L / audioRate
                    a.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drain(a, aInfo, false, false)
            }
            drain(a, aInfo, false, true)
        } catch (e: Exception) {
            Log.e(TAG, "finishAudio", e)
        } finally { done.countDown() }
    }

    /* ---------------- shared ---------------- */

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, isVideo: Boolean, eos: Boolean) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos || System.nanoTime() > deadline) return
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(isVideo, codec.outputFormat)
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && buf != null) write(isVideo, buf, info)
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun addTrack(isVideo: Boolean, fmt: MediaFormat) { synchronized(lock) {
        val m = muxer ?: return
        if (started) return
        if (isVideo) vTrack = m.addTrack(fmt) else aTrack = m.addTrack(fmt)
        if (vTrack >= 0 && (aTrack >= 0 || !hasAudio)) {
            m.start(); started = true
            for ((v, b, i) in pending) m.writeSampleData(if (v) vTrack else aTrack, b, i)
            pending.clear()
        }
    } }

    private fun write(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) { synchronized(lock) {
        val pts = info.presentationTimeUs - startUs
        val t = if (isVideo) 0 else 1
        if (pts < 0 || pts <= lastPts[t]) return
        lastPts[t] = pts
        buf.position(info.offset); buf.limit(info.offset + info.size)
        val out = MediaCodec.BufferInfo().apply { set(0, info.size, pts, info.flags) }
        if (!started) {
            if (pending.size > 300) return
            val copy = ByteBuffer.allocate(info.size); copy.put(buf); copy.flip()
            pending.add(Triple(isVideo, copy, out))
        } else {
            muxer?.writeSampleData(if (isVideo) vTrack else aTrack, buf, out)
        }
    } }

    /** Blocks until both encoders reached EOS (or timeout), then finalises the file. Returns true if saved. */
    fun finish(): Boolean {
        done.await(4, TimeUnit.SECONDS)
        var ok = false
        synchronized(lock) {
            try { if (started) { muxer?.stop(); ok = true } } catch (e: Exception) { Log.e(TAG, "muxer stop", e) }
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
        }
        try { video.stop() } catch (_: Exception) {}
        try { video.release() } catch (_: Exception) {}
        try { audio?.stop() } catch (_: Exception) {}
        try { audio?.release() } catch (_: Exception) {}
        try { inputSurface.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        val u = uri
        if (u != null) {
            if (ok) ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            else ctx.contentResolver.delete(u, null, null)
        }
        file?.let { f ->
            if (ok) MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf("video/mp4"), null)
            else f.delete()
        }
        return ok
    }

    /** Abort before any frames: release everything. */
    fun abort() {
        while (done.count > 0) done.countDown()
        finish()
    }

    companion object {
        fun legacyDir(ctx: Context) = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "DV2003")
    }
}
