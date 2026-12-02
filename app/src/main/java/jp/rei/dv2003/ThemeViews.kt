package jp.rei.dv2003

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import java.util.Locale
import java.util.Random
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/*
 * Theme pass: "the phone IS a 2003 Handycam body" + MiniDV cassette for index/playback.
 * Materials are procedural Canvas only: flat tones, 1px bevel highlight/shadow lines, fine low-alpha speckle.
 * No gradients, no drop shadows. Hues: body silvers, charcoal panel, engraving grey, the existing screen palette,
 * and (cassette screens + icon only) smoke / cream / red band / ruled blue / ballpoint ink.
 */
const val C_SILVER_HI = 0xFFB9BCC0.toInt()   // bezel / buttons
const val C_SILVER_LO = 0xFF9EA2A7.toInt()   // body
const val C_CHARCOAL = 0xFF232527.toInt()    // hinge-side panel
const val C_ENGRAVE = 0xFF3A3D40.toInt()     // engraved / silkscreened print
const val C_TALLY_IDLE = 0xFF3A0D0D.toInt()
const val C_HILITE = 0x80F2F2F2.toInt()      // 1px bevel highlight (OSD white, 50 %)
const val C_SHADE = 0x59000000               // 1px bevel shadow (black, 35 %)
// Cassette screens only
const val C_SMOKE = 0xFF22252A.toInt()
const val C_CREAM = 0xFFF2EDDC.toInt()
const val C_LABEL_RED = 0xFFD23B2E.toInt()
const val C_RULE = 0xFF8FA3C8.toInt()
const val C_INK = 0xFF1B2A6B.toInt()

fun Context.sp(v: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

private val SANS_BOLD: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
private val MONO_PLAIN: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)

/** Shared layout of the camera body: where the 4:3 LCD sits. Used by the bezel view AND the GL viewport. */
object BodyGeom {
    const val TOP_BAR = 24f      // dp, bezel bar above the LCD
    const val BOT_BAR = 28f      // dp, bezel bar below the LCD
    const val FRAME = 10f        // dp, bezel side frame
    const val MARGIN = 8f        // dp, body visible above/below the bezel
    const val SIDE_RESERVE = 136f // dp, kept free left (hinge panel) and right (controls), symmetric
    const val BAND = 132f        // dp, charcoal hinge-panel width

    /** LCD rect in view coordinates (y down). */
    fun lcd(w: Int, h: Int, d: Float): Rect {
        val availH = h - d * (2 * MARGIN + TOP_BAR + BOT_BAR)
        val availW = w - 2 * d * (SIDE_RESERVE + FRAME)
        val lh = min(availH, availW * 3f / 4f).coerceAtLeast(30f)
        val lw = lh * 4f / 3f
        val l = ((w - lw) / 2f).toInt()
        val t = (d * (MARGIN + TOP_BAR) + (availH - lh) / 2f).toInt()
        return Rect(l, t, l + lw.toInt(), t + lh.toInt())
    }
}

/** Power-on timeline (ms after Activity create). Read by OsdRenderer (GL thread) and BodyView. */
object PowerOn {
    const val BLACK = 300L
    const val RAMP = 150L
    const val STEP = 150L
    @Volatile var bootMs = 0L
    /** stage 0 = battery, 1 = SP/tape, 2 = STBY + everything else. */
    fun revealed(stage: Int, now: Long): Boolean =
        bootMs == 0L || DvState.recording || now - bootMs >= BLACK + RAMP + stage * STEP
}

private fun engrave(c: Canvas, s: String, x: Float, y: Float, p: Paint, ink: Int = C_ENGRAVE) {
    p.color = C_HILITE; c.drawText(s, x, y + 1, p)      // light lip under the cut
    p.color = ink; c.drawText(s, x, y, p)
}

/** Raised 1px bevel: highlight top/left, shadow bottom/right. inverted = recessed. */
private fun bevel(c: Canvas, r: RectF, p: Paint, inverted: Boolean = false) {
    p.style = Paint.Style.FILL
    p.color = if (inverted) C_SHADE else C_HILITE
    c.drawRect(r.left, r.top, r.right, r.top + 1, p); c.drawRect(r.left, r.top, r.left + 1, r.bottom, p)
    p.color = if (inverted) C_HILITE else C_SHADE
    c.drawRect(r.left, r.bottom - 1, r.right, r.bottom, p); c.drawRect(r.right - 1, r.top, r.right, r.bottom, p)
}

/* ============================== A. camera body ============================== */

/**
 * Full-screen body: silver body, charcoal hinge panel, LCD bezel (bars, print, screws, grille) — rendered ONCE per
 * size into a cached bitmap with the LCD area cleared (the GLSurfaceView shows through). Per frame only the tally
 * lamp and the power-on backlight overlay are drawn on top.
 */
@SuppressLint("ViewConstructor")
class BodyView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private var cache: Bitmap? = null
    private var lcd = Rect()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var recording = false; set(v) { if (field != v) { field = v; invalidate() } }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (w <= 0 || h <= 0) return
        if (cache?.width == w && cache?.height == h) return
        cache?.recycle()
        lcd = BodyGeom.lcd(w, h, d)
        cache = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { render(Canvas(it), w, h) }
    }

    private fun bezelRect() = RectF(lcd.left - BodyGeom.FRAME * d, lcd.top - BodyGeom.TOP_BAR * d,
        lcd.right + BodyGeom.FRAME * d, lcd.bottom + BodyGeom.BOT_BAR * d)

    private fun render(c: Canvas, w: Int, h: Int) {
        val q = Paint().apply { isAntiAlias = false }
        // Body
        c.drawColor(C_SILVER_LO)
        // Hinge-side charcoal panel + hinge lines at its ends
        val band = BodyGeom.BAND * d
        q.color = C_CHARCOAL; c.drawRect(0f, 0f, band, h.toFloat(), q)
        q.color = C_SHADE; c.drawRect(band - 1, 0f, band, h.toFloat(), q)
        q.color = C_HILITE; c.drawRect(band, 0f, band + 1, h.toFloat(), q)
        for (y in floatArrayOf(h * 0.1f, h * 0.9f)) {
            q.color = 0xFF000000.toInt(); c.drawRect(0f, y, band, y + 2, q)
            q.color = 0x26F2F2F2; c.drawRect(0f, y + 2, band, y + 3, q)
        }
        // Bezel
        val b = bezelRect()
        q.color = C_SILVER_HI; c.drawRect(b, q)
        bevel(c, b, q)
        // LCD rim: recessed black lip, then the cleared window
        val rim = RectF(lcd.left - 2f, lcd.top - 2f, lcd.right + 2f, lcd.bottom + 2f)
        q.color = 0xFF000000.toInt(); c.drawRect(rim, q)
        bevel(c, RectF(rim.left - 1, rim.top - 1, rim.right + 1, rim.bottom + 1), q, inverted = true)

        // Speckle (anodised metal): fine 1px low-alpha dots over body + panel + bezel, seeded = static.
        val rnd = Random(2003)
        val n = (w.toLong() * h / 22).toInt()
        val pts = FloatArray(4096)
        for (pass in 0..1) {
            q.color = if (pass == 0) 0x14F2F2F2 else 0x1A000000
            q.strokeWidth = 1f
            var k = 0
            for (i in 0 until n / 2) {
                pts[k++] = rnd.nextInt(w).toFloat(); pts[k++] = rnd.nextInt(h).toFloat()
                if (k == pts.size) { c.drawPoints(pts, 0, k, q); k = 0 }
            }
            if (k > 0) c.drawPoints(pts, 0, k, q)
        }

        // Top bar: engraved DV2003 (left), micro caps (centre). Tally socket (right).
        val tb = b.top + BodyGeom.TOP_BAR * d / 2f
        p.typeface = SANS_BOLD; p.textAlign = Paint.Align.LEFT
        p.textSize = 12.5f * d; p.letterSpacing = 0.28f
        engrave(c, "DV2003", b.left + 22f * d, tb + p.textSize * 0.36f, p)
        p.textSize = 6.5f * d; p.letterSpacing = 0.14f; p.textAlign = Paint.Align.CENTER
        engrave(c, "DIGITAL VIDEO CAMERA RECORDER", b.centerX(), tb + p.textSize * 0.36f, p)
        p.letterSpacing = 0f
        val (tx, ty) = tallyPos(b)
        p.style = Paint.Style.FILL; p.color = C_ENGRAVE; c.drawCircle(tx, ty, 4.6f * d, p)
        p.color = C_HILITE; p.style = Paint.Style.STROKE; p.strokeWidth = 1f
        c.drawArc(tx - 4.6f * d, ty - 4.6f * d, tx + 4.6f * d, ty + 4.6f * d, 0f, 180f, false, p)
        p.style = Paint.Style.FILL

        // Bottom bar: silkscreen small print (left), speaker grille 5x8 (right)
        val bb = lcd.bottom + BodyGeom.BOT_BAR * d / 2f
        val gStep = 3.6f * d
        val gW = 7 * gStep
        val gx0 = b.right - 22f * d - gW
        val print = "68万画素 CCD   光学10倍ズーム   NIGHTSHOT"
        p.typeface = Typeface.DEFAULT; p.textAlign = Paint.Align.LEFT; p.textSize = 7.5f * d
        val room = gx0 - 12f * d - (b.left + 22f * d)
        val tw = p.measureText(print)
        if (tw > room) p.textSize *= room / tw
        p.color = C_ENGRAVE; c.drawText(print, b.left + 22f * d, bb + p.textSize * 0.36f, p)
        val gy0 = bb - 2 * gStep
        for (r in 0 until 5) for (col in 0 until 8) {
            val x = gx0 + col * gStep; val y = gy0 + r * gStep
            p.color = C_HILITE; c.drawCircle(x, y + 1, 1.1f * d, p)
            p.color = C_ENGRAVE; c.drawCircle(x, y, 1.1f * d, p)
        }

        // Four corner screws, each slot at its own angle
        val inset = 9f * d
        val angles = floatArrayOf(22f, 118f, 71f, 154f)
        val corners = arrayOf(b.left + inset to b.top + inset, b.right - inset to b.top + inset,
            b.left + inset to b.bottom - inset, b.right - inset to b.bottom - inset)
        for ((i, xy) in corners.withIndex()) screw(c, xy.first, xy.second, 3.6f * d, angles[i])

        // Cut out the LCD window last (GL preview shows through)
        q.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR); c.drawRect(lcd, q); q.xfermode = null
    }

    private fun screw(c: Canvas, x: Float, y: Float, r: Float, deg: Float) {
        p.style = Paint.Style.FILL; p.color = C_SILVER_LO; c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f
        p.color = C_SHADE; c.drawCircle(x, y, r, p)
        p.color = C_HILITE; c.drawArc(x - r + 1, y - r + 1, x + r - 1, y + r - 1, 180f, 90f, false, p)
        val a = Math.toRadians(deg.toDouble()); val dx = (cos(a) * r * 0.8).toFloat(); val dy = (sin(a) * r * 0.8).toFloat()
        p.strokeWidth = 1.2f * d
        p.color = C_HILITE; c.drawLine(x - dx, y - dy + 1, x + dx, y + dy + 1, p)
        p.color = C_ENGRAVE; c.drawLine(x - dx, y - dy, x + dx, y + dy, p)
        p.style = Paint.Style.FILL
    }

    private fun tallyPos(b: RectF) = (b.right - 24f * d) to (b.top + BodyGeom.TOP_BAR * d / 2f)

    override fun onDraw(c: Canvas) {
        val bmp = cache ?: return
        c.drawBitmap(bmp, 0f, 0f, null)
        // Tally lamp (state-synced)
        val (tx, ty) = tallyPos(bezelRect())
        p.style = Paint.Style.FILL
        if (recording) {
            p.color = 0x40E60012; c.drawCircle(tx, ty, 8f * d, p)   // faint glow = larger translucent circle
            p.color = C_REC; c.drawCircle(tx, ty, 3.2f * d, p)
        } else { p.color = C_TALLY_IDLE; c.drawCircle(tx, ty, 3.2f * d, p) }
        // Power-on: LCD black 300 ms, backlight ramp 150 ms (display-only overlay; camera start is not blocked)
        val boot = PowerOn.bootMs
        if (boot > 0) {
            val t = SystemClock.elapsedRealtime() - boot
            if (t < PowerOn.BLACK + PowerOn.RAMP) {
                val a = if (t < PowerOn.BLACK) 255 else (255 * (1f - (t - PowerOn.BLACK).toFloat() / PowerOn.RAMP)).toInt()
                p.color = Color.argb(a.coerceIn(0, 255), 0, 0, 0); c.drawRect(lcd, p)
                postInvalidateOnAnimation()
            }
        }
    }
}

/** REC: machined outer ring (concentric lines, 30° ticks) + black gap + red centre. Pressed: 0.95 + bevel flips. */
@SuppressLint("ViewConstructor")
class RecButton(ctx: Context, private val onPress: () -> Unit) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var recording = false; set(v) { field = v; invalidate() }
    init { isClickable = true; setOnClickListener { onPress() } }
    override fun onDraw(c: Canvas) {
        val r = minOf(width, height) / 2f - 1f
        val cx = width / 2f; val cy = height / 2f
        val dn = isPressed
        c.save(); if (dn) c.scale(0.95f, 0.95f, cx, cy)
        p.style = Paint.Style.FILL; p.color = C_SILVER_HI; c.drawCircle(cx, cy, r, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f
        p.color = 0x403A3D40; for (k in floatArrayOf(0.95f, 0.91f, 0.87f, 0.83f)) c.drawCircle(cx, cy, r * k, p)
        p.color = C_ENGRAVE; p.strokeWidth = context.dp(1f)
        for (i in 0 until 12) {
            val a = Math.toRadians(i * 30.0)
            c.drawLine(cx + (cos(a) * r * 0.86).toFloat(), cy + (sin(a) * r * 0.86).toFloat(),
                cx + (cos(a) * r * 0.97).toFloat(), cy + (sin(a) * r * 0.97).toFloat(), p)
        }
        p.strokeWidth = 1f
        val o = RectF(cx - r + 0.5f, cy - r + 0.5f, cx + r - 0.5f, cy + r - 0.5f)
        p.color = if (dn) C_SHADE else C_HILITE; c.drawArc(o, 180f, 90f, false, p)
        p.color = if (dn) C_HILITE else C_SHADE; c.drawArc(o, 0f, 90f, false, p)
        p.style = Paint.Style.FILL
        p.color = C_BLACK; c.drawCircle(cx, cy, r * 0.78f, p)
        p.color = C_REC; c.drawCircle(cx, cy, r * 0.62f, p)
        if (recording) { p.style = Paint.Style.STROKE; p.strokeWidth = context.dp(2f); p.color = C_REC; c.drawCircle(cx, cy, r * 0.70f, p) }
        p.style = Paint.Style.FILL
        c.restore()
    }
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}

/** PHOTO: silver button, bevel, "PHOTO" micro engraving underneath. */
@SuppressLint("ViewConstructor")
class PhotoButton(ctx: Context, private val onPress: () -> Unit) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = SANS_BOLD; textAlign = Paint.Align.CENTER; letterSpacing = 0.16f }
    init { isClickable = true; setOnClickListener { onPress() } }
    override fun onDraw(c: Canvas) {
        val txtH = context.dp(12f)
        val r0 = minOf(width.toFloat(), height - txtH) / 2f - 1f
        val r = r0 * (if (isPressed) 0.92f else 1f)
        val cx = width / 2f; val cy = r0 + 1f
        p.style = Paint.Style.FILL; p.color = C_SILVER_HI; c.drawCircle(cx, cy, r, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f
        val o = RectF(cx - r + 0.5f, cy - r + 0.5f, cx + r - 0.5f, cy + r - 0.5f)
        p.color = if (isPressed) C_SHADE else C_HILITE; c.drawArc(o, 180f, 90f, false, p)
        p.color = if (isPressed) C_HILITE else C_SHADE; c.drawArc(o, 0f, 90f, false, p)
        p.color = C_ENGRAVE; c.drawCircle(cx, cy, r * 0.7f, p)
        p.style = Paint.Style.FILL
        p.textSize = context.dp(7f)
        engrave(c, "PHOTO", cx, height - context.dp(2f), p)
    }
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}

/** Vertical W/T zoom rocker: press-and-hold. dir: -1 = W (top), +1 = T (bottom), 0 = released. Tilts ±6°. */
@SuppressLint("ViewConstructor")
class ZoomRocker(ctx: Context, private val onZoom: (Int) -> Unit) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = SANS_BOLD; textAlign = Paint.Align.CENTER }
    private var dir = 0
    private var tilt = 0f
    private var anim: ValueAnimator? = null

    private fun tiltTo(target: Float, spring: Boolean) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(tilt, target).apply {
            duration = 80
            interpolator = if (spring) OvershootInterpolator(2.5f) else LinearInterpolator()
            addUpdateListener { tilt = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        val bw = context.dp(40f); val bh = height - context.dp(14f)
        val cx = width / 2f; val cy = height / 2f
        val r = RectF(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2)
        c.save(); c.rotate(tilt, cx, cy)
        p.style = Paint.Style.FILL; p.color = C_SILVER_HI; c.drawRect(r, p)
        if (dir != 0) { p.color = 0x333A3D40; if (dir < 0) c.drawRect(r.left, r.top, r.right, cy, p) else c.drawRect(r.left, cy, r.right, r.bottom, p) }
        bevel(c, r, p)
        // centre ribs
        for (i in -2..2) {
            val y = cy + i * context.dp(3f)
            p.color = C_ENGRAVE; c.drawRect(r.left + context.dp(9f), y, r.right - context.dp(9f), y + 1, p)
            p.color = C_HILITE; c.drawRect(r.left + context.dp(9f), y + 1, r.right - context.dp(9f), y + 2, p)
        }
        p.textSize = context.dp(16f)
        engrave(c, "W", cx, r.top + bh * 0.2f + p.textSize / 3, p)
        engrave(c, "T", cx, r.bottom - bh * 0.2f + p.textSize / 3, p)
        c.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val d = if (e.y < height / 2f) -1 else 1
                if (d != dir) { dir = d; onZoom(d); tiltTo(-6f * d, false) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { dir = 0; onZoom(0); tiltTo(0f, true) }
        }
        return true
    }
}

/** 3-position mode slide switch DV / WEB / NIGHT on the charcoal panel: etched labels, ribbed silver thumb. */
@SuppressLint("ViewConstructor")
class ModeSlider(ctx: Context, private val onMode: (Mode) -> Unit) : View(ctx) {
    private val p = Paint().apply { typeface = MONO; textSize = ctx.dp(15f) }
    var mode = Mode.DV; set(v) { field = v; knobY = -1f; invalidate() }
    private var knobY = -1f
    private fun detentY(i: Int) = paddingTop + context.dp(16f) + i * (height - 2 * context.dp(16f) - paddingTop - paddingBottom) / 2f
    override fun onDraw(c: Canvas) {
        val tx = context.dp(16f)
        val track = RectF(tx - context.dp(5f), detentY(0) - context.dp(10f), tx + context.dp(5f), detentY(2) + context.dp(10f))
        p.color = C_BLACK; c.drawRect(track, p)
        bevel(c, RectF(track.left - 1, track.top - 1, track.right + 1, track.bottom + 1), p, inverted = true)
        for ((i, m) in Mode.values().withIndex()) {
            val y = detentY(i)
            p.color = C_DIM; c.drawRect(tx + context.dp(8f), y - 1, tx + context.dp(14f), y + 1, p)
            val x = tx + context.dp(20f); val by = y + p.textSize / 3
            p.color = C_BLACK; c.drawText(m.label, x, by - 1, p)            // etched: 1px darker offset
            p.color = if (m == mode) (if (m == Mode.NIGHT) C_NIGHT else C_OSD) else C_DIM
            c.drawText(m.label, x, by, p)
        }
        val ky = if (knobY >= 0) knobY else detentY(mode.ordinal)
        val k = RectF(tx - context.dp(11f), ky - context.dp(7f), tx + context.dp(11f), ky + context.dp(7f))
        p.color = C_SILVER_HI; c.drawRect(k, p)
        bevel(c, k, p)
        for (i in -1..1) {                                                    // 3 grip ribs
            val y = ky + i * context.dp(3.5f)
            p.color = C_ENGRAVE; c.drawRect(k.left + context.dp(4f), y - 1, k.right - context.dp(4f), y, p)
            p.color = C_HILITE; c.drawRect(k.left + context.dp(4f), y, k.right - context.dp(4f), y + 1, p)
        }
    }
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                knobY = e.y.coerceIn(detentY(0), detentY(2)); invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val i = Mode.values().indices.minByOrNull { kotlin.math.abs(detentY(it) - e.y) } ?: 0
                knobY = -1f
                val m = Mode.values()[i]
                if (m != mode) { mode = m; onMode(m) }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { knobY = -1f; invalidate() }
        }
        return true
    }
}

/** MENU header: thin charcoal band with a drawn cassette glyph (rect + 2 circles) and "MENU". */
class MenuHeader(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = MONO }
    override fun onDraw(c: Canvas) {
        val d = context.dp(1f); val h = height.toFloat()
        p.style = Paint.Style.FILL; p.color = C_CHARCOAL; c.drawRect(0f, 0f, width.toFloat(), h, p)
        p.color = C_SHADE; c.drawRect(0f, h - 1, width.toFloat(), h, p)
        val x0 = 84f * d; val gw = 26f * d; val gh = 15f * d; val y0 = (h - gh) / 2
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * d; p.color = C_OSD
        c.drawRect(x0, y0, x0 + gw, y0 + gh, p)
        c.drawCircle(x0 + gw * 0.3f, y0 + gh * 0.45f, gh * 0.2f, p)
        c.drawCircle(x0 + gw * 0.7f, y0 + gh * 0.45f, gh * 0.2f, p)
        p.style = Paint.Style.FILL; p.textSize = context.sp(18f)
        p.color = C_BLACK; c.drawText("MENU", x0 + gw + 12f * d + 1.5f * d, h / 2 + p.textSize / 3 + 1.5f * d, p)
        p.color = C_OSD; c.drawText("MENU", x0 + gw + 12f * d, h / 2 + p.textSize / 3, p)
    }
}

/** ABOUT = model plate: silver sticker, black monospace print, ruled line under the title, drawn DC symbol. */
class ModelPlate(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = MONO }
    override fun onMeasure(ws: Int, hs: Int) = setMeasuredDimension(context.dp(300f).toInt(), context.dp(118f).toInt())
    override fun onDraw(c: Canvas) {
        val d = context.dp(1f)
        val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
        p.style = Paint.Style.FILL; p.color = C_SILVER_HI; c.drawRect(r, p)
        bevel(c, r, p)
        val x = 12f * d; var y = 22f * d
        p.color = C_BLACK; p.textSize = 13f * d; p.typeface = MONO
        c.drawText("DIGITAL VIDEO CAMERA RECORDER", x, y, p)
        c.drawRect(x, y + 5f * d, width - x, y + 5f * d + 1.2f * d, p)
        p.typeface = MONO_PLAIN; p.textSize = 12f * d
        y += 24f * d; c.drawText("MODEL NO. DV2003", x, y, p)
        y += 17f * d; c.drawText("DC 7.2V", x, y, p)
        // DC symbol ⎓ drawn (font coverage for U+2393 is not guaranteed): solid bar over dashed bar
        val sx = x + p.measureText("DC 7.2V ") ; val sy = y - 7f * d; val sw = 14f * d
        c.drawRect(sx, sy, sx + sw, sy + 1.4f * d, p)
        for (i in 0 until 3) { val dx = sx + i * sw / 3f; c.drawRect(dx, sy + 3.5f * d, dx + sw / 3f - 2f * d, sy + 4.9f * d, p) }
        y += 17f * d; c.drawText("SER. NO. 20020128", x, y, p)
        y += 17f * d; c.drawText("REBUILT 2026 — TOKYO", x, y, p)
    }
}

/* ============================== B. cassette ============================== */

/** MiniDV reel: dark tape pack, faint flange, cream hub with 6 spokes (rotates via [angle]). */
fun drawReel(c: Canvas, p: Paint, cx: Float, cy: Float, r: Float, pack: Float, angle: Float) {
    p.style = Paint.Style.FILL
    p.color = 0xFF000000.toInt(); c.drawCircle(cx, cy, r * pack.coerceIn(0.45f, 1f), p)   // tape pack
    p.style = Paint.Style.STROKE; p.strokeWidth = 1f; p.color = 0x33F2F2F2; c.drawCircle(cx, cy, r, p)
    p.style = Paint.Style.FILL
    val hub = r * 0.42f
    p.color = C_CREAM; c.drawCircle(cx, cy, hub, p)
    p.color = C_SMOKE; c.drawCircle(cx, cy, hub * 0.62f, p)
    c.save(); c.rotate(angle, cx, cy)
    p.color = C_CREAM
    val sw = hub * 0.14f
    for (i in 0 until 6) {
        c.drawRect(cx - sw, cy - hub * 0.64f, cx + sw, cy - hub * 0.30f, p)
        c.rotate(60f, cx, cy)
    }
    c.restore()
}

/** Index top: smoke shell with a rect window showing both reels. */
class CassetteWindow(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = h * 0.36f
        val win = RectF(w * 0.27f - r * 1.25f, h / 2 - r * 1.2f, w * 0.73f + r * 1.25f, h / 2 + r * 1.2f)
        p.style = Paint.Style.FILL; p.color = 0x99000000.toInt(); c.drawRect(win, p)
        bevel(c, win, p, inverted = true)
        drawReel(c, p, w * 0.27f, h / 2, r, 0.95f, 0f)
        drawReel(c, p, w * 0.73f, h / 2, r, 0.55f, 30f)
        // tape path between the reels (thin dark band at the window bottom)
        p.color = 0xFF000000.toInt(); c.drawRect(w * 0.27f, win.bottom - h * 0.06f, w * 0.73f, win.bottom - h * 0.06f + 2f, p)
    }
}

/** Ruled cream label background (static lines, same pitch/origin as [TapeRow] rows). */
class RuledLabel(ctx: Context, private val pitch: Float) : View(ctx) {
    private val p = Paint()
    override fun onDraw(c: Canvas) {
        c.drawColor(C_CREAM)
        p.color = C_RULE
        var y = pitch - 1
        while (y < height) { c.drawRect(0f, y, width.toFloat(), y + 1, p); y += pitch }
    }
}

/** One recording = one ruled line: thumbnail sitting ON the line, ballpoint-ink date code, duration right. */
class TapeRow(ctx: Context, private val pitch: Float) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = MONO_PLAIN }
    private val dst = RectF()
    var thumb: Bitmap? = null; set(v) { field = v; invalidate() }
    var date = ""; set(v) { field = v; invalidate() }
    var dur = ""; set(v) { field = v; invalidate() }
    var empty = false
    override fun onMeasure(ws: Int, hs: Int) = setMeasuredDimension(MeasureSpec.getSize(ws), pitch.toInt())
    override fun onDraw(c: Canvas) {
        val d = context.dp(1f)
        val line = height - 1f
        c.drawColor(C_CREAM)
        p.style = Paint.Style.FILL; p.color = C_RULE; c.drawRect(0f, line, width.toFloat(), line + 1, p)
        p.textSize = context.sp(15f)
        p.color = C_INK
        val base = line - 4f * d
        if (empty) { p.textAlign = Paint.Align.LEFT; c.drawText(date, 16f * d, base, p); return }
        val th = height - 8f * d; val tw = th * 4f / 3f
        dst.set(16f * d, line - th, 16f * d + tw, line)
        p.color = 0xFF000000.toInt(); c.drawRect(dst, p)
        thumb?.let { c.drawBitmap(it, null, dst, p) }
        p.color = C_INK
        p.textAlign = Paint.Align.LEFT; c.drawText(date, dst.right + 14f * d, base, p)
        p.textAlign = Paint.Align.RIGHT; c.drawText(dur, width - 16f * d, base, p)
    }
}

/** Label header: red top band with "DV2003  60" in white bold. */
class LabelBand(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = SANS_BOLD; color = C_OSD; letterSpacing = 0.08f }
    override fun onDraw(c: Canvas) {
        c.drawColor(C_LABEL_RED)
        p.textSize = height * 0.55f
        c.drawText("DV2003  60", context.dp(16f), height / 2f + p.textSize * 0.36f, p)
    }
}

/** FrameLayout constrained to 4:3 (holds the VideoView + overlays so they share one rect). */
class FourThreeFrame(ctx: Context) : FrameLayout(ctx) {
    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        var vw = w; var vh = w * 3 / 4
        if (vh > h) { vh = h; vw = h * 4 / 3 }
        super.onMeasure(MeasureSpec.makeMeasureSpec(vw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(vh, MeasureSpec.EXACTLY))
    }
}

/** 300 ms tracking-noise band near the bottom of the video: random white dots on a small bitmap, stretched. */
class TrackingNoise(ctx: Context) : View(ctx) {
    private val bmp = Bitmap.createBitmap(160, 10, Bitmap.Config.ARGB_8888)
    private val px = IntArray(160 * 10)
    private val rnd = Random()
    private val p = Paint().apply { isFilterBitmap = false }
    private var until = 0L
    fun burst() { until = SystemClock.elapsedRealtime() + 300; invalidate() }
    override fun onDraw(c: Canvas) {
        if (SystemClock.elapsedRealtime() >= until) return
        for (i in px.indices) px[i] = if (rnd.nextInt(3) == 0) Color.argb(110 + rnd.nextInt(120), 255, 255, 255) else 0x18FFFFFF
        bmp.setPixels(px, 0, 160, 0, 0, 160, 10)
        val top = height * 0.80f; val bot = height * 0.89f
        c.drawBitmap(bmp, null, RectF(0f, top, width.toFloat(), bot), p)
        postInvalidateOnAnimation()
    }
}

/**
 * Deck strip under the player: rotating reels (1x while playing, fast 400 ms burst on seek), counter h:mm:ss from the
 * player position, flat deck buttons REW −10 / ▶ / ■ / FF +10.
 */
@SuppressLint("ViewConstructor")
class DeckStrip(ctx: Context, private val pos: () -> Int, private val durMs: () -> Int, private val playing: () -> Boolean,
                private val onKey: (Int) -> Unit) : View(ctx) {
    companion object { const val REW = 0; const val PLAY = 1; const val STOP = 2; const val FF = 3 }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labels = arrayOf("REW −10", "▶", "■", "FF +10")
    private val keys = Array(4) { RectF() }
    private var down = -1
    private var angle = 0f
    private var last = 0L
    private var burstUntil = 0L

    fun burst() { burstUntil = SystemClock.elapsedRealtime() + 400; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val d = context.dp(1f)
        c.drawColor(C_SMOKE)
        p.style = Paint.Style.FILL; p.color = C_HILITE; c.drawRect(0f, 0f, w, 1f, p)
        val now = SystemClock.elapsedRealtime()
        val dt = if (last == 0L) 0f else ((now - last) / 1000f).coerceAtMost(0.1f)
        last = now
        val fast = now < burstUntil
        val speed = when { fast -> 1440f; playing() -> 180f; else -> 0f }   // deg/s: 1x play, burst on seek
        angle = (angle + speed * dt) % 360f
        val r = h * 0.36f
        val dur = durMs().coerceAtLeast(1); val frac = (pos().toFloat() / dur).coerceIn(0f, 1f)
        drawReel(c, p, 14f * d + r, h / 2, r, 1f - 0.5f * frac, angle)
        drawReel(c, p, w - 14f * d - r, h / 2, r, 0.5f + 0.5f * frac, angle)
        // counter
        val s = pos() / 1000
        p.typeface = MONO; p.textSize = context.sp(20f); p.textAlign = Paint.Align.RIGHT
        val ctr = String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        val cx = w - 28f * d - 2 * r
        p.color = C_BLACK; c.drawText(ctr, cx + 1.5f * d, h / 2 + p.textSize / 3 + 1.5f * d, p)
        p.color = C_OSD; c.drawText(ctr, cx, h / 2 + p.textSize / 3, p)
        // keys
        p.textSize = context.sp(20f)
        val ctrW = p.measureText("0:00:00")
        p.textSize = context.sp(14f); p.textAlign = Paint.Align.CENTER
        val kh = h * 0.52f; val gap = 10f * d
        var x = 14f * d + 2 * r + 24f * d
        val room = cx - ctrW - 16f * d - x
        val sc = (room / (280f * d + 3 * gap)).coerceAtMost(1f)
        val kw = floatArrayOf(84f * d * sc, 56f * d * sc, 56f * d * sc, 84f * d * sc)
        for (i in 0 until 4) {
            keys[i].set(x, (h - kh) / 2, x + kw[i], (h + kh) / 2); x += kw[i] + gap
            val k = keys[i]
            p.style = Paint.Style.FILL; p.color = if (down == i) C_OSD else 0x66000000; c.drawRect(k, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = d; p.color = C_OSD
            c.drawRect(k.left + d / 2, k.top + d / 2, k.right - d / 2, k.bottom - d / 2, p)
            p.style = Paint.Style.FILL; p.color = if (down == i) C_BLACK else C_OSD
            c.drawText(labels[i], k.centerX(), k.centerY() + p.textSize / 3, p)
        }
        if (playing() || fast) postInvalidateOnAnimation()   // counter + reels follow the player while it runs
        else last = 0L
    }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); last = 0L }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val hit = keys.indexOfFirst { it.contains(e.x, e.y) }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { down = hit; invalidate(); return hit >= 0 }
            MotionEvent.ACTION_MOVE -> if (hit != down) { down = -1; invalidate() }
            MotionEvent.ACTION_UP -> { if (down >= 0 && hit == down) onKey(down); down = -1; invalidate() }
            MotionEvent.ACTION_CANCEL -> { down = -1; invalidate() }
        }
        return true
    }
}
