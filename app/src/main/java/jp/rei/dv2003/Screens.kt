package jp.rei.dv2003

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.VideoView
import java.util.Date

/* Palette (SPEC anti-slop): only these on screen, plus physical-body greys for the hardware buttons. */
const val C_BLACK = 0xFF000000.toInt()
const val C_BEZEL = 0xFF111111.toInt()
const val C_OSD = 0xFFF2F2F2.toInt()
const val C_REC = 0xFFE60012.toInt()
const val C_AMBER = 0xFFFFB000.toInt()
const val C_NIGHT = 0xFF39FF6A.toInt()
const val C_BODY = 0xFF2A2A2A.toInt()      // camcorder body plastic (physical control only)
const val C_SILVER = 0xFFA8A8A8.toInt()    // photo button (physical control only)
const val C_DIM = 0x73F2F2F2               // OSD white at 45 % for inactive labels

fun Context.dp(v: Float) = v * resources.displayMetrics.density
val MONO: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)

/** Text with the OSD's hard 1px-style black shadow. */
fun osdText(ctx: Context, s: String, sizeSp: Float = 16f, color: Int = C_OSD): TextView = TextView(ctx).apply {
    text = s; typeface = MONO; setTextColor(color)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setShadowLayer(0.01f, ctx.dp(1.5f), ctx.dp(1.5f), C_BLACK)
    includeFontPadding = false
}

/** Plain rectangular hardware-label button: 1dp OSD-white frame, no radius. */
@SuppressLint("ViewConstructor")
class TextBtn(ctx: Context, label: String, onClick: () -> Unit) : TextView(ctx) {
    private val frame = Paint().apply { style = Paint.Style.STROKE; color = C_OSD; strokeWidth = ctx.dp(1f) }
    init {
        text = label; typeface = MONO; setTextColor(C_OSD); gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        val p = ctx.dp(10f).toInt(); setPadding(p, p / 2 + 2, p, p / 2 + 2)
        minWidth = ctx.dp(84f).toInt()
        setOnClickListener { onClick() }
    }
    override fun onDraw(canvas: Canvas) {
        if (isPressed) canvas.drawColor(C_OSD)
        setTextColor(if (isPressed) C_BLACK else C_OSD)
        super.onDraw(canvas)
        val h = frame.strokeWidth / 2
        canvas.drawRect(h, h, width - h, height - h, frame)
    }
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}

// RecButton / PhotoButton / ZoomRocker / ModeSlider: moved to ThemeViews.kt (theme pass).

/* ------------------------------------------------------------------------------------------ */

/** Full-screen black menu: monochrome text list with inverted cursor row (Sony menu grammar). */
@SuppressLint("ViewConstructor")
class MenuScreen(
    ctx: Context, private val items: List<Item>,
    rowSp: Float = 17f, rowPadDp: Float = 6f,   // submenus with many rows pass smaller values (same font)
    private val onBack: () -> Unit,
) : FrameLayout(ctx) {
    class Item(val label: String, val value: () -> String, val act: () -> Unit)

    private val rows = ArrayList<TextView>()
    private val about = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = GONE }
    private val credit = osdText(ctx, "", 13f)
    var cursor = 0; private set

    init {
        setBackgroundColor(C_BLACK)
        isClickable = true
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val pad = ctx.dp(28f).toInt()
        col.setPadding(pad * 3, ctx.dp(36f).toInt() + ctx.dp(14f).toInt(), pad, pad)
        for ((i, item) in items.withIndex()) {
            val tv = osdText(ctx, "", rowSp)
            val p = ctx.dp(rowPadDp).toInt(); tv.setPadding(p, p, ctx.dp(24f).toInt(), p)
            tv.setOnClickListener { cursor = i; refresh(); item.act(); refresh() }
            rows += tv
            col.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        col.addView(osdText(ctx, "VOL+ 移動   VOL- 決定", 12f, C_DIM).apply { setPadding(0, ctx.dp(12f).toInt(), 0, 0) })
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Header band: cassette glyph + MENU
        addView(MenuHeader(ctx), LayoutParams(LayoutParams.MATCH_PARENT, ctx.dp(36f).toInt(), Gravity.TOP))
        // ABOUT: model plate, research credit under it (right side, beside the list)
        about.addView(ModelPlate(ctx))
        credit.maxWidth = ctx.dp(300f).toInt()
        credit.setPadding(0, ctx.dp(12f).toInt(), 0, 0)
        about.addView(credit)
        addView(about, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.TOP).apply {
            setMargins(0, ctx.dp(56f).toInt(), ctx.dp(28f).toInt(), 0)
        })
        addView(TextBtn(ctx, "BACK") { onBack() }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.BOTTOM).apply { setMargins(ctx.dp(16f).toInt(), 0, 0, ctx.dp(16f).toInt()) })
        refresh()
    }

    fun setAbout(s: String) { credit.text = s; about.visibility = VISIBLE }

    fun refresh() {
        for ((i, tv) in rows.withIndex()) {
            val it = items[i]
            val v = it.value()
            tv.text = if (v.isEmpty()) it.label else String.format("%-16s%s", it.label, v)
            if (i == cursor) { tv.setBackgroundColor(C_OSD); tv.setTextColor(C_BLACK); tv.setShadowLayer(0f, 0f, 0f, 0) }
            else { tv.setBackgroundColor(Color.TRANSPARENT); tv.setTextColor(C_OSD); tv.setShadowLayer(0.01f, context.dp(1.5f), context.dp(1.5f), C_BLACK) }
        }
    }

    fun move() { cursor = (cursor + 1) % items.size; refresh() }
    fun select() { items[cursor].act(); refresh() }
}

/** Rationale shown before the runtime permission request: text only. */
@SuppressLint("ViewConstructor")
class RationaleScreen(ctx: Context, onOk: () -> Unit) : FrameLayout(ctx) {
    init {
        setBackgroundColor(C_BLACK); isClickable = true
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        col.addView(osdText(ctx, "DV2003", 20f))
        col.addView(osdText(ctx, "\n撮影にはカメラ、録音にはマイクの許可が必要です。\n" +
            "映像と音声は端末内(Movies/DV2003, Pictures/DV2003)にのみ保存されます。\n", 15f).apply { gravity = Gravity.CENTER })
        col.addView(TextBtn(ctx, "OK") { onOk() })
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }
}

/* ------------------------------------------------------------------------------------------ */

data class Clip(val uri: Uri, val dateMs: Long, val durMs: Long, val path: String?)

fun loadClips(ctx: Context): List<Clip> {
    val out = ArrayList<Clip>()
    if (Build.VERSION.SDK_INT >= 29) {
        val proj = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.DURATION)
        ctx.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj,
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?", arrayOf("Movies/DV2003%"),
            "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += Clip(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id), c.getLong(1) * 1000, c.getLong(2), null)
            }
        }
    } else {
        Recorder.legacyDir(ctx).listFiles { f -> f.name.endsWith(".mp4") }?.sortedByDescending { it.lastModified() }?.forEach {
            out += Clip(Uri.fromFile(it), it.lastModified(), 0, it.absolutePath)
        }
    }
    return out
}

/** Tape index = MiniDV cassette seen from the label side: reel window on top, ruled cream label, one line per clip. */
@SuppressLint("ViewConstructor")
class IndexScreen(ctx: Context, private val onPlay: (Clip) -> Unit, onBack: () -> Unit) : FrameLayout(ctx) {
    private val pitch = ctx.dp(44f)
    private val list = ListView(ctx)
    private val empty = TapeRow(ctx, pitch).apply { empty = true; date = "まだ録画がありません" }
    private var clips: List<Clip> = emptyList()
    private val thumbs = HashMap<Uri, Bitmap?>()
    private val main = Handler(Looper.getMainLooper())

    private val adapter: BaseAdapter by lazy { object : BaseAdapter() {
        override fun getCount() = clips.size
        override fun getItem(p: Int) = clips[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(pos: Int, convert: View?, parent: ViewGroup): View {
            val row = (convert as? TapeRow) ?: TapeRow(context, pitch)
            val c = clips[pos]
            loadThumb(c)
            row.thumb = thumbs[c.uri]
            val dur = c.durMs / 1000
            row.date = formatDate(Date(c.dateMs))
            row.dur = String.format("%d:%02d", dur / 60, dur % 60)
            return row
        }
    } }

    init {
        setBackgroundColor(C_SMOKE); isClickable = true
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val pad = ctx.dp(14f).toInt()
        col.setPadding(pad * 2, pad, pad * 2, pad)
        col.addView(CassetteWindow(ctx), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(104f).toInt()))
        val label = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        label.addView(LabelBand(ctx), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(30f).toInt()))
        val lines = FrameLayout(ctx)
        lines.addView(RuledLabel(ctx, pitch), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        list.divider = null; list.dividerHeight = 0
        list.selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> onPlay(clips[pos]) }
        lines.addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        lines.addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        label.addView(lines, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        col.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = ctx.dp(10f).toInt() })
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(TextBtn(ctx, "BACK") { onBack() }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.TOP).apply { setMargins(pad * 2, pad + ctx.dp(8f).toInt(), 0, 0) })
        empty.visibility = GONE
    }

    fun reload() {
        Thread {
            val list = try { loadClips(context) } catch (e: Exception) { emptyList() }
            main.post { clips = list; empty.visibility = if (list.isEmpty()) VISIBLE else GONE; adapter.notifyDataSetChanged() }
        }.start()
    }

    private fun loadThumb(c: Clip) {
        if (thumbs.containsKey(c.uri)) return
        thumbs[c.uri] = null
        Thread {
            val b = try {
                if (Build.VERSION.SDK_INT >= 29) context.contentResolver.loadThumbnail(c.uri, Size(320, 240), null)
                else @Suppress("DEPRECATION") ThumbnailUtils.createVideoThumbnail(c.path ?: "", MediaStore.Video.Thumbnails.MINI_KIND)
            } catch (e: Exception) { null }
            main.post { thumbs[c.uri] = b; adapter.notifyDataSetChanged() }
        }.start()
    }

}

/** VideoView forced to 4:3 (DV 720x480 is non-square-pixel 4:3 material). */
class FourThreeVideoView(ctx: Context) : VideoView(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec); val h = MeasureSpec.getSize(heightMeasureSpec)
        var vw = w; var vh = w * 3 / 4
        if (vh > h) { vh = h; vw = h * 4 / 3 }
        setMeasuredDimension(vw, vh)
    }
}

/** Player: 4:3 video (▶ PLAY OSD 3 s, tracking noise on seek) above a smoke deck strip with reels + counter + keys. */
@SuppressLint("ViewConstructor")
class PlayerScreen(ctx: Context, onBack: () -> Unit) : FrameLayout(ctx) {
    private val video = FourThreeVideoView(ctx)
    private val play = osdText(ctx, "▶ PLAY", 20f)
    private val noise = TrackingNoise(ctx)
    private val main = Handler(Looper.getMainLooper())
    private val deck: DeckStrip = DeckStrip(ctx, { video.currentPosition }, { video.duration }, { video.isPlaying }) { key ->
        when (key) {
            DeckStrip.PLAY -> { video.start(); showPlay() }
            DeckStrip.STOP -> video.pause()
            DeckStrip.REW -> seek(-10_000)
            DeckStrip.FF -> seek(10_000)
        }
        kick()
    }

    init {
        setBackgroundColor(C_BEZEL); isClickable = true
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val area = FrameLayout(ctx)
        val frame = FourThreeFrame(ctx)
        frame.addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        frame.addView(noise, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        frame.addView(play, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins(ctx.dp(28f).toInt(), ctx.dp(20f).toInt(), 0, 0)
        })
        area.addView(frame, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        col.addView(area, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val strip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(C_SMOKE) }
        strip.addView(TextBtn(ctx, "BACK") { onBack() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = ctx.dp(16f).toInt() })
        strip.addView(deck, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        col.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(76f).toInt()))
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun kick() { deck.invalidate() }

    private fun showPlay() {
        play.visibility = VISIBLE
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ play.visibility = GONE }, 3000)
    }

    private fun seek(deltaMs: Int) {
        val d = video.duration
        val t = (video.currentPosition + deltaMs).coerceIn(0, if (d > 0) d else Int.MAX_VALUE)
        video.seekTo(t)
        noise.burst(); deck.burst()
    }

    fun play(c: Clip) {
        video.setVideoURI(c.uri)
        video.setOnPreparedListener { it.isLooping = false; video.start(); kick() }
        video.setOnCompletionListener { kick() }
        showPlay()
    }

    fun stop() { video.stopPlayback(); main.removeCallbacksAndMessages(null) }
}
