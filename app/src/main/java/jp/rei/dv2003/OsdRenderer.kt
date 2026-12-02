package jp.rei.dv2003

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

/**
 * Recording format switch. Each entry is a hardware/format preset, not a filter:
 * internal render size, frame cadence, chroma layout and encoder settings all change together.
 */
enum class Mode(
    val label: String, val w: Int, val h: Int, val fps: Int,
    val videoBps: Int, val videoBpsLp: Int, val audioRate: Int, val audioCh: Int, val audioBps: Int,
    val interlaced: Boolean,
) {
    // DV (2001): 720x480 NTSC, interlaced, 4:1:1. Real DV25 is 25 Mbps intra-only DCT. Fidelity pass:
    // H.264 all-intra (Recorder, KEY_I_FRAME_INTERVAL 0) at 15 Mbps SP / 8 Mbps LP -> every frame is
    // coded independently like DV25; the DCT basis/quant tables differ (COMPARISON.md).
    DV("DV", 720, 480, 30, 15_000_000, 8_000_000, 48000, 2, 128_000, true),

    // WEB (2005): early video-site re-encode: 320x240, 15 fps, very low bitrate, mono audio. LP keeps the old x0.55.
    WEB("WEB", 320, 240, 15, 384_000, (384_000 * 0.55).toInt(), 22050, 1, 48_000, false),

    // NIGHT: NightShot IR mode on the DV body: 720x480, progressive, frame hold to 15 fps. Same tape format as DV.
    NIGHT("NIGHT", 720, 480, 30, 15_000_000, 8_000_000, 48000, 2, 128_000, false),
}

/**
 * OSD element visibility, written on the UI thread (MENU > OSD, prefs), read on the GL thread by [OsdRenderer]
 * and by the photo path. Handycam model: every element except [date] is viewfinder/LCD information = DISPLAY ONLY,
 * never recorded. [date] is the date/time superimpose: the only element burned into video and photos, and it also
 * controls its own visibility on the display. Defaults = all ON. Amber warnings are display-only and not switchable.
 */
class OsdSettings {
    @Volatile var rec = true      // ●REC + mm:ss / STBY
    @Volatile var timecode = true // bottom-left h:mm:ss:ff
    @Volatile var battery = true  // top-right battery icon
    @Volatile var tape = true     // SP/LP + remaining minutes
    @Volatile var meter = true    // L/R audio meters
    @Volatile var zoom = true     // W■■■T bar
    @Volatile var focus = true    // [ ] bracket incl. hunting pulse
    @Volatile var modeLabel = true // NIGHTSHOT / WEB "320" labels
    @Volatile var date = true     // DATE STAMP: video + photo burn-in and display; was DvState.dateOn, pref key "date"

    /** Bitmask for the OsdRenderer redraw key. */
    fun bits(): Int = listOf(rec, timecode, battery, tape, meter, zoom, focus, modeLabel, date)
        .foldIndexed(0) { i, a, b -> if (b) a or (1 shl i) else a }
}

/** Cross-thread state shared by UI, camera, GL and audio threads. Plain volatile fields. */
object DvState {
    @Volatile var mode = Mode.DV
    @Volatile var recording = false
    @Volatile var recStartMs = 0L
    @Volatile var zoomPos = 0f           // 0..1  (1x..10x)
    @Volatile var zoomShowUntil = 0L
    @Volatile var afHunting = false
    @Volatile var afHuntStart = 0L
    @Volatile var bracketUntil = 0L
    @Volatile var bracketX = 0.5f        // OSD-space 0..1, y down
    @Volatile var bracketY = 0.5f
    @Volatile var battery = 100
    @Volatile var levelL = -90f          // dBFS
    @Volatile var levelR = -90f
    /** Per-element OSD switches (MENU > OSD). Display-only except `date` (superimpose, see [OsdSettings]). */
    val osd = OsdSettings()
    @Volatile var lp = false
    @Volatile var steady = false
    @Volatile var windNr = false
    @Volatile var beep = true
    @Volatile var tapeUsedSec = 0f
    @Volatile var iso = 100
    // --- Fidelity pass: camera -> renderer facts (written by CameraCtl, read on the GL thread) ---
    @Volatile var capFps = 30            // requested capture rate (60 only for DV when the camera offers it)
    @Volatile var linearIn = false       // TONEMAP_MODE_CONTRAST_CURVE linear active -> camera output is linear light
    @Volatile var manualExp = false      // I3: AE OFF, sim AE drives SENSOR_SENSITIVITY
    @Volatile var isoMin = 100
    @Volatile var isoMax = 1600
    @Volatile var aeResetIso = 0         // >0: renderer re-seeds its AE state at this ISO (manual start / shutter change)
    @Volatile var simEv = 0f             // renderer's applied post-gain step (stops), used to seed the manual ISO
    @Volatile var warning: String? = null
    @Volatile var warningUntil = 0L

    fun tapeMinutes() = if (lp) 90 else 60
}

/**
 * OSD = character-generator overlay. Drawn into a Bitmap at exactly the mode's native
 * resolution with antialiasing OFF, then sampled NEAREST in GL -> genuine pixel staircases
 * (RESEARCH §5: low-res CG text scaled up on the LCD).
 * Two layers, same size/style: [texFull] = everything the viewfinder shows (display present only);
 * [texDate] = the date/time superimpose alone, transparent elsewhere (encoder present). On a real DV Handycam
 * only the date superimpose can be recorded; REC/timecode/battery/tape/meters/zoom/focus/labels are display-only.
 */
class OsdRenderer(private val f: OsdSettings) {
    /** One bitmap + GL texture, uploaded only when its content key changes. */
    private class Layer {
        var tex = 0
        var bmp: Bitmap? = null
        var canvas: Canvas? = null
        var key = ""
        var uploaded = false

        fun alloc(w: Int, h: Int) {
            if (tex == 0) { val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tex = t[0] }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            // NEAREST: pixel staircases of the character generator survive the upscale.
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val b = bmp
            if (b == null || b.width != w || b.height != h) {
                b?.recycle()
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                canvas = Canvas(bmp!!)
            }
            uploaded = false; key = ""
        }

        /** Redraws via [draw] + uploads only if [k] differs from the last uploaded key. */
        fun refresh(k: String, draw: (Canvas) -> Unit) {
            val b = bmp ?: return
            if (k == key && uploaded) return
            key = k
            draw(canvas!!)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            if (!uploaded) { GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0); uploaded = true }
            else GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, b)
        }

        fun lost() { tex = 0; uploaded = false; key = "" }
    }

    private val full = Layer()
    private val dateOnly = Layer()
    /** Full viewfinder OSD. Bind ONLY in the display present. */
    val texFull get() = full.tex
    /** Date superimpose only (or fully transparent when DATE STAMP = OFF). The only OSD the encoder ever sees. */
    val texDate get() = dateOnly.tex
    private var w = 0
    private var h = 0

    private val text = Paint().apply {
        isAntiAlias = false; isFilterBitmap = false
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val fill = Paint().apply { isAntiAlias = false; style = Paint.Style.FILL }
    private val dateFmt = SimpleDateFormat("MMM", Locale.US)

    companion object {
        const val OSD = 0xFFF2F2F2.toInt()
        const val REC = 0xFFE60012.toInt()
        const val AMBER = 0xFFFFB000.toInt()
        const val NIGHT = 0xFF39FF6A.toInt()
        const val SHADOW = 0xFF000000.toInt()
    }

    /** GL thread. (Re)creates bitmap + texture for a new mode resolution. */
    fun resize(nw: Int, nh: Int) {
        w = nw; h = nh
        full.alloc(w, h)
        dateOnly.alloc(w, h)
    }

    /** Invalidate after GL context loss. */
    fun contextLost() { full.lost(); dateOnly.lost() }

    /** GL thread. Each layer redraws + uploads only when its visible content changed. */
    fun update(fps: Int) {
        val now = SystemClock.elapsedRealtime()
        // Key holds every visible value (blink phase, timecode, levels...), so an unchanged key
        // means an identical bitmap; the blink/minute terms bound the idle cadence.
        full.refresh(buildKey(now, fps)) { draw(it, now, fps) }
        // Date layer: changes at most once per minute (or on DATE STAMP toggle).
        val d = Date()
        dateOnly.refresh(if (f.date) dateStamp(d) else "-") { c ->
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            if (f.date) drawDate(c, d)
        }
    }

    private fun recElapsed(now: Long) = if (DvState.recording) now - DvState.recStartMs else 0L

    private fun buildKey(now: Long, fps: Int): String {
        val s = DvState
        val e = recElapsed(now)
        val tc = if (s.recording) e * fps / 1000 else 0
        val blink = (now % 1000) < 500
        val pulse = if (s.afHunting || now < s.bracketUntil) (bracketScale(now) * 50).toInt() else -1
        val zoom = if (now < s.zoomShowUntil) (s.zoomPos * 9).toInt() else -1
        val minute = now / 20000
        val boot = (0..2).count { PowerOn.revealed(it, now) }
        return "$boot|${s.mode}|${s.recording}|$tc|$blink|$pulse|${s.bracketX}|$zoom|${s.battery}|" +
            "${(s.levelL / 3).toInt()}|${(s.levelR / 3).toInt()}|${f.bits()}|${s.lp}|" +
            "${tapeRemain(now)}|$minute|${if (now < s.warningUntil) s.warning else ""}"
    }

    private fun tapeRemain(now: Long): Int {
        val used = DvState.tapeUsedSec + recElapsed(now) / 1000f
        val total = DvState.tapeMinutes() * 60f
        return ((total - used % total) / 60f).toInt().coerceAtLeast(0)
    }

    private fun bracketScale(now: Long): Float {
        // AF hunting: bracket pulses 1.0 -> 1.15 -> 1.0 twice (contrast-detect search feel).
        if (!DvState.afHunting) return 1f
        val t = (now - DvState.afHuntStart) / 1000f
        if (t > 1f) return 1f
        return 1f + 0.15f * abs(sin(t * 2f * PI.toFloat()))
    }

    private fun txt(c: Canvas, s: String, x: Float, y: Float, color: Int = OSD, align: Paint.Align = Paint.Align.LEFT) {
        text.textAlign = align
        text.color = SHADOW; c.drawText(s, x + 1, y + 1, text)   // 1px hard drop shadow
        text.color = color; c.drawText(s, x, y, text)
    }

    private fun rect(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int, shadow: Boolean = true) {
        if (shadow) { fill.color = SHADOW; c.drawRect(l + 1, t + 1, r + 1, b + 1, fill) }
        fill.color = color; c.drawRect(l, t, r, b, fill)
    }

    private fun draw(c: Canvas, now: Long, fps: Int) {
        val s = DvState
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val k = h / 480f
        val ts = (if (h <= 240) 11f else 22f)          // CG cell height in mode pixels
        text.textSize = ts
        val mx = 44f * k
        val top = 40f * k + ts * 0.8f
        val bottom = h - 34f * k
        val line = ts * 1.15f
        val e = recElapsed(now)

        // Power-on stagger (theme pass): battery -> SP/tape -> STBY + the rest, 150 ms apart.
        val showBatt = PowerOn.revealed(0, now)
        val showTape = PowerOn.revealed(1, now)
        if (!PowerOn.revealed(2, now)) {
            if (showBatt && f.battery) drawBattery(c, k, mx, top)
            if (showTape && f.tape) drawTape(c, now, mx, top, line)
            return
        }

        // Top-left: ●REC mm:ss (blinking 1 s period) / STBY
        // (REC INDICATOR OFF hides only this OSD text; tally lamp + REC button are hardware UI and stay live.)
        if (f.rec) {
            if (s.recording) {
                val blink = (now % 1000) < 500
                val mmss = String.format(Locale.US, "%02d:%02d", e / 60000, (e / 1000) % 60)
                if (blink) { txt(c, "●", mx, top, REC); txt(c, "REC", mx + ts * 0.9f, top) }
                txt(c, mmss, mx + ts * 3.2f, top)
            } else {
                txt(c, "STBY", mx, top)
            }
        }
        if (f.modeLabel && s.mode == Mode.NIGHT) txt(c, "NIGHTSHOT", mx, top + line, NIGHT)
        if (f.modeLabel && s.mode == Mode.WEB) txt(c, "320", mx, top + line)

        if (f.battery) drawBattery(c, k, mx, top)
        if (f.tape) drawTape(c, now, mx, top, line)
        val lw = maxOf(1f, 2f * k)
        val gap = maxOf(1f, 2f * k)

        // Zoom bar W ■■■□□ T (shown while zooming)
        if (f.zoom && now < s.zoomShowUntil) {
            val n = 10
            val filled = 1 + (s.zoomPos * (n - 1) + 0.001f).toInt()
            val segPx = 9f * k * (if (h <= 240) 1.5f else 1f)
            val total = n * segPx
            val x0 = w / 2f - total / 2f
            val y0 = top - ts * 0.75f
            txt(c, "W", x0 - ts * 0.9f, top)
            txt(c, "T", x0 + total + ts * 0.25f, top)
            for (i in 0 until n) {
                val l = x0 + i * segPx
                if (i < filled) rect(c, l, y0, l + segPx - gap, y0 + ts * 0.7f, OSD)
                else {
                    rect(c, l, y0, l + segPx - gap, y0 + lw, OSD)
                    rect(c, l, y0 + ts * 0.7f - lw, l + segPx - gap, y0 + ts * 0.7f, OSD)
                }
            }
        }

        // Focus bracket [ ] while AF hunting / 1 s after tap
        if (f.focus && (s.afHunting || now < s.bracketUntil)) {
            val sc = bracketScale(now)
            val hw = 46f * k * sc
            val hh = 34f * k * sc
            val cx = s.bracketX * w
            val cy = s.bracketY * h
            val stub = 10f * k * sc
            for (side in intArrayOf(-1, 1)) {
                val x = cx + side * hw
                rect(c, x - lw / 2, cy - hh, x + lw / 2, cy + hh, OSD)
                val x2 = x - side * stub
                rect(c, minOf(x, x2), cy - hh, maxOf(x, x2), cy - hh + lw, OSD)
                rect(c, minOf(x, x2), cy + hh - lw, maxOf(x, x2), cy + hh, OSD)
            }
        }

        // Bottom-left: timecode h:mm:ss:ff (frames at the mode's frame rate)
        val sec = e / 1000
        val ff = ((e % 1000) * fps / 1000).toInt()
        if (f.timecode) txt(c, String.format(Locale.US, "%d:%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60, ff), mx, bottom)

        // Bottom-right: date superimpose (same drawing as the encoder's date-only layer)
        if (f.date) drawDate(c, Date())

        // Bottom-centre: L/R audio level meter driven by real mic RMS
        val nSeg = 12
        val segPx = 7f * k * (if (h <= 240) 1.6f else 1f)
        val rowH = maxOf(2f, 5f * k)
        val mw = nSeg * segPx
        val mx0 = w / 2f - mw / 2f
        val my0 = bottom - line * 1.5f
        if (f.meter) for ((row, lvl) in listOf(s.levelL, s.levelR).withIndex()) {
            val lit = (((lvl + 48f) / 48f) * nSeg).toInt().coerceIn(0, nSeg)
            val y = my0 + row * (rowH + gap * 2)
            for (i in 0 until nSeg) {
                val l = mx0 + i * segPx
                val col = if (i >= nSeg - 2) AMBER else OSD
                if (i < lit) rect(c, l, y, l + segPx - gap, y + rowH, col)
                else rect(c, l, y + rowH - lw, l + segPx - gap, y + rowH, col)
            }
        }

        // Transient warning line (amber), e.g. encoder failure. Not switchable: warnings always show.
        val warn = s.warning
        if (warn != null && now < s.warningUntil) txt(c, warn, w / 2f, h / 2f + line * 2, AMBER, Paint.Align.CENTER)
    }

    /** Bottom-right date superimpose, Handycam style "PM 9:41  OCT.  3 '26" (real clock). Shared by both layers. */
    private fun drawDate(c: Canvas, d: Date) {
        val k = h / 480f
        text.textSize = if (h <= 240) 11f else 22f
        txt(c, dateStamp(d), w - 44f * k, h - 34f * k, OSD, Paint.Align.RIGHT)
    }

    /** Top-right: battery icon (4 segments, drawn rects). */
    private fun drawBattery(c: Canvas, k: Float, mx: Float, top: Float) {
        val s = DvState
        val bw = 34f * k * (if (h <= 240) 1.4f else 1f)
        val bh = 14f * k * (if (h <= 240) 1.4f else 1f)
        val br = w - mx
        val bt = top - bh
        val battColor = if (s.battery <= 15) AMBER else OSD
        val lw = maxOf(1f, 2f * k)
        rect(c, br - bw, bt, br, bt + lw, battColor)
        rect(c, br - bw, bt + bh - lw, br, bt + bh, battColor)
        rect(c, br - bw, bt, br - bw + lw, bt + bh, battColor)
        rect(c, br - lw, bt, br, bt + bh, battColor)
        rect(c, br, bt + bh * 0.3f, br + lw * 1.5f, bt + bh * 0.7f, battColor)
        val segs = ((s.battery + 24) / 25).coerceIn(0, 4)
        val gap = maxOf(1f, 2f * k)
        val segW = (bw - 2 * lw - 5 * gap) / 4f
        for (i in 0 until segs) {
            val l = br - bw + lw + gap + i * (segW + gap)
            rect(c, l, bt + lw + gap, l + segW, bt + bh - lw - gap, battColor, false)
        }
    }

    /** Tape remaining with SP/LP under the battery. */
    private fun drawTape(c: Canvas, now: Long, mx: Float, top: Float, line: Float) {
        val s = DvState
        val br = w - mx
        val remain = tapeRemain(now)
        val tapeColor = if (remain < 5) AMBER else OSD
        txt(c, "${if (s.lp) "LP" else "SP"} ${remain}min", br, top + line, tapeColor, Paint.Align.RIGHT)
    }

    fun dateStamp(d: Date): String = formatDate(d, dateFmt)
}

/** "PM 9:41  OCT.  3 '26" — 12h clock + month abbrev + 2-digit year. */
fun formatDate(d: Date, monFmt: SimpleDateFormat = SimpleDateFormat("MMM", Locale.US)): String {
    val cal = java.util.Calendar.getInstance().apply { time = d }
    val h24 = cal.get(java.util.Calendar.HOUR_OF_DAY)
    val ampm = if (h24 < 12) "AM" else "PM"
    val h12 = if (h24 % 12 == 0) 12 else h24 % 12
    val min = cal.get(java.util.Calendar.MINUTE)
    val mon = monFmt.format(d).uppercase(Locale.US)
    val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
    val yy = cal.get(java.util.Calendar.YEAR) % 100
    return String.format(Locale.US, "%s %d:%02d  %s. %2d '%02d", ampm, h12, min, mon, day, yy)
}

fun dbfs(rms: Float): Float = if (rms <= 1e-9f) -90f else 20f * log10(rms)
