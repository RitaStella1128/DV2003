package jp.rei.dv2003

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow

private const val TAG = "DV2003"

class MainActivity : Activity(), DvRenderer.Callbacks {
    private lateinit var root: FrameLayout
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: DvRenderer
    private lateinit var recBtn: RecButton
    private lateinit var body: BodyView
    private lateinit var slider: ModeSlider
    private var menu: MenuScreen? = null
    private var osdMenu: MenuScreen? = null   // MENU > OSD submenu, stacked above `menu`
    private var index: IndexScreen? = null
    private var player: PlayerScreen? = null
    private var rationale: View? = null

    private val audio = AudioEngine()
    private val beeper = Beeper()
    private var cam: CameraCtl? = null
    private var camSurface: SurfaceTexture? = null
    private var rec: Recorder? = null
    private var resumed = false
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("dv2003", MODE_PRIVATE) }
    private val vibrator by lazy { getSystemService(VIBRATOR_SERVICE) as Vibrator }

    /* ---------------- lifecycle ---------------- */

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (Build.VERSION.SDK_INT >= 28) window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        loadPrefs()
        PowerOn.bootMs = SystemClock.elapsedRealtime()   // power-on sequence: once per Activity create
        buildUi()
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, main)
        updateRotation()
        if (!hasPerm(Manifest.permission.CAMERA) || !hasPerm(Manifest.permission.RECORD_AUDIO)) showRationale()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        immersive()
        glView.onResume()
        registerReceiver(batteryRx, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (hasPerm(Manifest.permission.RECORD_AUDIO)) audio.start()
        maybeOpenCamera()
    }

    override fun onPause() {
        resumed = false
        stopRecording(sync = true)
        stopZoom()
        player?.stop()
        cam?.close(); cam = null
        camSurface = null
        audio.stop()
        try { unregisterReceiver(batteryRx) } catch (_: Exception) {}
        glView.onPause()
        savePrefs()
        super.onPause()
    }

    override fun onDestroy() {
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) immersive() }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
    }

    private fun loadPrefs() {
        DvState.mode = Mode.values()[prefs.getInt("mode", 0).coerceIn(0, 2)]
        val o = DvState.osd
        o.date = prefs.getBoolean("date", true)   // same key as the old top-level DATE STAMP
        o.rec = prefs.getBoolean("osd_rec", true)
        o.timecode = prefs.getBoolean("osd_tc", true)
        o.battery = prefs.getBoolean("osd_batt", true)
        o.tape = prefs.getBoolean("osd_tape", true)
        o.meter = prefs.getBoolean("osd_meter", true)
        o.zoom = prefs.getBoolean("osd_zoom", true)
        o.focus = prefs.getBoolean("osd_focus", true)
        o.modeLabel = prefs.getBoolean("osd_mode", true)
        DvState.lp = prefs.getBoolean("lp", false)
        DvState.steady = prefs.getBoolean("steady", false)
        DvState.windNr = prefs.getBoolean("wind", false)
        DvState.beep = prefs.getBoolean("beep", true)
        DvState.tapeUsedSec = prefs.getFloat("tape", 0f)
    }

    private fun savePrefs() {
        val o = DvState.osd
        prefs.edit().putInt("mode", DvState.mode.ordinal).putBoolean("date", o.date).putBoolean("lp", DvState.lp)
            .putBoolean("steady", DvState.steady).putBoolean("wind", DvState.windNr).putBoolean("beep", DvState.beep)
            .putBoolean("osd_rec", o.rec).putBoolean("osd_tc", o.timecode).putBoolean("osd_batt", o.battery)
            .putBoolean("osd_tape", o.tape).putBoolean("osd_meter", o.meter).putBoolean("osd_zoom", o.zoom)
            .putBoolean("osd_focus", o.focus).putBoolean("osd_mode", o.modeLabel)
            .putFloat("tape", DvState.tapeUsedSec).apply()
    }

    private val batteryRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            i ?: return
            val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (lvl >= 0) DvState.battery = lvl * 100 / sc.coerceAtLeast(1)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) = updateRotation()
    }

    @Suppress("DEPRECATION")
    private fun updateRotation() { if (::renderer.isInitialized) renderer.rotation = windowManager.defaultDisplay.rotation }

    /* ---------------- UI ---------------- */

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(C_BEZEL) }
        glView = GLSurfaceView(this)
        glView.setEGLContextClientVersion(2)
        glView.setEGLConfigChooser(recordableConfigChooser)
        renderer = DvRenderer(glView, this)
        renderer.density = resources.displayMetrics.density
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        root.addView(glView, FrameLayout.LayoutParams(-1, -1))
        // Camera body (bezel, hinge panel, tally, power-on overlay): one cached bitmap, LCD window cut out.
        body = BodyView(this)
        root.addView(body, FrameLayout.LayoutParams(-1, -1))

        // Tap the viewfinder: AF/AE point.
        var downX = 0f; var downY = 0f
        glView.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
                MotionEvent.ACTION_UP -> if (abs(e.x - downX) < dp(12f) && abs(e.y - downY) < dp(12f)) tapFocus(e.x, e.y)
            }
            true
        }

        // LEFT edge: mode slide switch, MENU, 再生 (index)
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        slider = ModeSlider(this) { setMode(it) }.apply { mode = DvState.mode }
        left.addView(slider, LinearLayout.LayoutParams(dp(96f).toInt(), dp(170f).toInt()))
        left.addView(TextBtn(this, "MENU") { openMenu() }, lp(top = 18f))
        left.addView(TextBtn(this, "再生") { openIndex() }, lp(top = 10f))
        root.addView(left, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(18f).toInt()
        })

        // RIGHT edge (thumb zone): zoom rocker, photo, REC at bottom-right.
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        right.addView(ZoomRocker(this) { onZoom(it) }, LinearLayout.LayoutParams(dp(58f).toInt(), dp(150f).toInt()))
        right.addView(PhotoButton(this) { takePhoto() }, LinearLayout.LayoutParams(dp(48f).toInt(), dp(58f).toInt()).apply { topMargin = dp(16f).toInt() })
        recBtn = RecButton(this) { toggleRec() }
        right.addView(recBtn, LinearLayout.LayoutParams(dp(64f).toInt(), dp(64f).toInt()).apply { topMargin = dp(18f).toInt() })
        root.addView(right, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply {
            rightMargin = dp(20f).toInt(); bottomMargin = dp(20f).toInt()
        })
        setContentView(root)
    }

    private fun lp(top: Float) = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(top).toInt() }

    private fun overlay(v: View) = root.addView(v, FrameLayout.LayoutParams(-1, -1))

    private fun openMenu() {
        if (menu != null) return
        beeper.tick()
        val items = listOf(
            MenuScreen.Item("OSD", { "" }) { openOsdMenu() },
            MenuScreen.Item("REC MODE", { if (DvState.lp) "LP" else "SP" }) {
                if (rec == null) { DvState.lp = !DvState.lp; beeper.tick() }   // format change only in STBY
            },
            MenuScreen.Item("STEADY (OIS)", {
                if (cam?.oisAvailable == false) "N/A" else if (DvState.steady) "ON" else "OFF"
            }) { DvState.steady = !DvState.steady; cam?.applyOis(); beeper.tick() },
            MenuScreen.Item("WIND NR", { if (DvState.windNr) "ON" else "OFF" }) { DvState.windNr = !DvState.windNr; beeper.tick() },
            MenuScreen.Item("BEEP", { if (DvState.beep) "ON" else "OFF" }) { DvState.beep = !DvState.beep; beeper.tick() },
            MenuScreen.Item("ABOUT", { "" }) {
                menu?.setAbout("構造研究に基づく再現: 光学 / CCD撮像 / 信号処理 / DV記録 / OSD / 再流通\n" +
                    "出典: DV規格 (IEC 61834), Sony DCR-TRV系マニュアル, JVC GY-DV300マニュアル, 初期YouTube技術史")
            },
            MenuScreen.Item("RETURN", { "" }) { closeMenu() },
        )
        menu = MenuScreen(this, items) { closeMenu() }.also { overlay(it) }
        syncBack()
    }

    private fun closeMenu() { closeOsdMenu(); menu?.let { root.removeView(it) }; menu = null; savePrefs(); syncBack() }

    /** MENU > OSD: one ON/OFF row per OSD element (DvState.osd). All rows are DISPLAY-only except DATE STAMP,
     *  the date superimpose: it alone is burned into video + photo (and also shown/hidden on the display). */
    private fun openOsdMenu() {
        if (osdMenu != null) return
        beeper.tick()
        val o = DvState.osd
        fun row(label: String, get: () -> Boolean, set: (Boolean) -> Unit) =
            MenuScreen.Item(label, { if (get()) "ON" else "OFF" }) { set(!get()); beeper.tick() }
        val items = listOf(
            row("REC INDICATOR", { o.rec }) { o.rec = it },
            row("TIMECODE", { o.timecode }) { o.timecode = it },
            row("BATTERY", { o.battery }) { o.battery = it },
            row("TAPE REMAIN", { o.tape }) { o.tape = it },
            row("AUDIO METER", { o.meter }) { o.meter = it },
            row("ZOOM BAR", { o.zoom }) { o.zoom = it },
            row("FOCUS FRAME", { o.focus }) { o.focus = it },
            row("MODE LABEL", { o.modeLabel }) { o.modeLabel = it },
            row("DATE STAMP", { o.date }) { o.date = it },
            MenuScreen.Item("RETURN", { "" }) { closeOsdMenu(); beeper.tick() },
        )
        // 10 rows: slightly smaller rows than the main menu so the list clears the BACK button at 800x480 dp.
        osdMenu = MenuScreen(this, items, rowSp = 15f, rowPadDp = 4.5f) { closeOsdMenu(); beeper.tick() }.also { overlay(it) }
    }

    private fun closeOsdMenu() { osdMenu?.let { root.removeView(it); osdMenu = null; savePrefs() } }

    private fun openIndex() {
        stopRecording(sync = false)
        beeper.tapeInsert()
        val ix = index ?: IndexScreen(this, { openPlayer(it) }) { closeIndex() }.also { index = it }
        if (ix.parent == null) overlay(ix)
        ix.reload()
        syncBack()
    }

    private fun closeIndex() { index?.let { if (it.parent != null) beeper.tapeEject(); root.removeView(it) }; syncBack() }

    private fun openPlayer(c: Clip) {
        val p = player ?: PlayerScreen(this) { closePlayer() }.also { player = it }
        if (p.parent == null) overlay(p)
        p.play(c)
        syncBack()
    }

    private fun closePlayer() { player?.let { it.stop(); root.removeView(it) }; syncBack() }

    private fun showRationale() {
        rationale = RationaleScreen(this) {
            rationale?.let { root.removeView(it) }; rationale = null
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
        }.also { overlay(it) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasPerm(Manifest.permission.RECORD_AUDIO) && resumed) audio.start()
        maybeOpenCamera()
        if (!hasPerm(Manifest.permission.CAMERA)) warn("CAMERA 許可なし")
    }

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /* Back: API ≤32 → onBackPressed. API 33+ (enableOnBackInvokedCallback=true, default for targetSdk 36) →
       an OnBackInvokedCallback registered only while MENU / index / player is open; otherwise the system default
       back (same as super.onBackPressed) runs, so predictive back-to-home works. */
    private fun overlayOpen() = player?.parent != null || index?.parent != null || menu != null

    private fun backOverlay() {
        when {
            player?.parent != null -> closePlayer()
            index?.parent != null -> closeIndex()
            osdMenu != null -> closeOsdMenu()
            menu != null -> closeMenu()
        }
    }

    private var backCb: OnBackInvokedCallback? = null
    private var backCbOn = false

    private fun syncBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val want = overlayOpen()
        if (want == backCbOn) return
        val cb = backCb ?: OnBackInvokedCallback { backOverlay() }.also { backCb = it }
        if (want) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
        backCbOn = want
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (overlayOpen()) backOverlay() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** Volume keys = hardware REC button; inside MENU they move / execute. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) {
                val m = osdMenu ?: menu
                when {
                    m != null -> { if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { m.move(); beeper.tick() } else m.select() }
                    index?.parent == null && player?.parent == null && rationale == null -> toggleRec()
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) true else super.onKeyUp(keyCode, event)

    private fun warn(s: String) { DvState.warning = s; DvState.warningUntil = SystemClock.elapsedRealtime() + 2500; glView.requestRender() }

    private fun vibrate(vararg pattern: Long) {
        try {
            if (pattern.size == 1) vibrator.vibrate(VibrationEffect.createOneShot(pattern[0], VibrationEffect.DEFAULT_AMPLITUDE))
            else vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) {}
    }

    /* ---------------- mode / rec / photo ---------------- */

    private fun setMode(m: Mode) {
        if (m == DvState.mode) return
        // Format switch on hardware finalises the current recording first.
        stopRecording(sync = false)
        DvState.mode = m
        slider.mode = m
        cam?.applyMode()   // capture rate (DV 60 fps) + fixed shutter follow the format
        beeper.tick()
        vibrate(8)
        savePrefs()
    }

    private fun toggleRec() { if (rec == null) startRecording() else stopRecording(sync = false) }

    private fun startRecording() {
        if (rec != null || cam == null) return
        val withAudio = hasPerm(Manifest.permission.RECORD_AUDIO) && audio.isRunning
        val r = try {
            Recorder(this, DvState.mode, DvState.lp, withAudio).also { it.prepare() }
        } catch (e: Exception) {
            Log.e(TAG, "recorder", e); warn("REC ERROR"); return
        }
        beeper.recStart()
        vibrate(30)
        audio.thump()
        rec = r
        glView.queueEvent { renderer.attachEncoder(r) }
        if (withAudio) audio.recorder = r
        DvState.recStartMs = SystemClock.elapsedRealtime()
        DvState.recording = true
        recBtn.recording = true
        body.recording = true
        glView.requestRender()
    }

    private fun stopRecording(sync: Boolean) {
        val r = rec ?: return
        rec = null
        DvState.tapeUsedSec += (SystemClock.elapsedRealtime() - DvState.recStartMs) / 1000f
        DvState.recording = false
        recBtn.recording = false
        body.recording = false
        r.stopping = true
        if (!audio.isRunning) audio.recorder = null
        glView.queueEvent { renderer.detachEncoder() }
        beeper.recStop()
        vibrate(0, 20, 60, 20)
        savePrefs()
        val t = Thread {
            val ok = try { r.finish() } catch (e: Exception) { Log.e(TAG, "finish", e); false }
            if (!ok) main.post { warn("REC ERROR") }
        }
        t.start()
        if (sync) t.join(6000)
    }

    private fun takePhoto() {
        if (cam == null) return
        beeper.shutter()
        vibrate(15)
        renderer.photoRequested = true
        glView.requestRender()
    }

    /** GL thread, each sim-AE tick while manual exposure is live: drive the real sensor gain. */
    override fun onSensorIso(iso: Int) { cam?.setIso(iso) }

    /** GL thread: bottom-up mode-res frame (no OSD). Save as 640x480 JPEG with burned date (DATE STAMP). */
    override fun onPhoto(frame: Bitmap) {
        val dateOn = DvState.osd.date   // photo: no OSD except the date stamp (DATE STAMP flag)
        Thread {
            try {
                val m = Matrix().apply { postScale(640f / frame.width, -480f / frame.height) }
                val img = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, m, true)
                    .copy(Bitmap.Config.ARGB_8888, true)
                frame.recycle()
                if (dateOn) {
                    // Date superimpose burned in the same CG style (no AA, 1px shadow).
                    val c = Canvas(img)
                    val p = Paint().apply { isAntiAlias = false; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); textSize = 22f; textAlign = Paint.Align.RIGHT }
                    val s = formatDate(Date())
                    p.color = C_BLACK; c.drawText(s, 640f - 38f + 1, 480f - 32f + 1, p)
                    p.color = C_OSD; c.drawText(s, 640f - 38f, 480f - 32f, p)
                }
                saveJpeg(img)
            } catch (e: Exception) { Log.e(TAG, "photo", e); main.post { warn("PHOTO ERROR") } }
        }.start()
    }

    private fun saveJpeg(img: Bitmap) {
        val name = "DV_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DV2003")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val u = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv) ?: return
            contentResolver.openOutputStream(u)?.use { img.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            contentResolver.update(u, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "DV2003"); dir.mkdirs()
            FileOutputStream(File(dir, name)).use { img.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        }
    }

    /* ---------------- zoom ---------------- */

    private var zoomDir = 0
    private var zoomStart = 0L
    private var zoomLast = 0L

    private fun onZoom(dir: Int) {
        if (dir == 0) { stopZoom(); return }
        zoomDir = dir
        zoomStart = SystemClock.uptimeMillis(); zoomLast = zoomStart
        main.removeCallbacks(zoomTick)
        main.post(zoomTick)
    }

    private fun stopZoom() {
        zoomDir = 0
        audio.zoomHeld = false
        main.removeCallbacks(zoomTick)
    }

    /** Accelerating zoom: p(t) = 0.1 t + 0.053 t^2  -> 1x..10x in 3.5 s; detent haptic every 1x. */
    private val zoomTick = object : Runnable {
        override fun run() {
            if (zoomDir == 0) return
            val now = SystemClock.uptimeMillis()
            val t = (now - zoomStart) / 1000f
            val dt = (now - zoomLast) / 1000f
            zoomLast = now
            val before = DvState.zoomPos
            val p = (before + zoomDir * (0.1f + 0.1061f * t) * dt).coerceIn(0f, 1f)
            DvState.zoomPos = p
            DvState.zoomShowUntil = SystemClock.elapsedRealtime() + 1000
            audio.zoomHeld = p != before
            if (floor(1 + 9 * p) != floor(1 + 9 * before)) vibrate(10)
            cam?.setZoom(1f + 9f * p)
            renderer.zoomK = 0.08f * (1f - p)       // barrel strongest at the wide end
            glView.requestRender()
            main.postDelayed(this, 33)
        }
    }

    /* ---------------- focus ---------------- */

    private fun tapFocus(x: Float, y: Float) {
        val vs = renderer.viewSize(); val vp = renderer.viewport()
        val left = vp[0].toFloat(); val top = (vs[1] - vp[1] - vp[3]).toFloat()
        val u = (x - left) / vp[2]; val vd = (y - top) / vp[3]
        if (u !in 0f..1f || vd !in 0f..1f) return
        DvState.bracketX = u; DvState.bracketY = vd
        DvState.afHunting = true
        DvState.afHuntStart = SystemClock.elapsedRealtime()
        DvState.bracketUntil = SystemClock.elapsedRealtime() + 1000
        // screen (u, v-up) -> device-natural (s, t-up), same mapping as the optics shader
        val v = 1f - vd
        val (s, t) = when (renderer.rotation) {
            Surface.ROTATION_90 -> v to 1f - u
            Surface.ROTATION_270 -> 1f - v to u
            Surface.ROTATION_180 -> 1f - u to 1f - v
            else -> u to v
        }
        cam?.focusAt(s, 1f - t)
        glView.requestRender()
    }

    /* ---------------- camera ---------------- */

    override fun onCameraSurface(st: SurfaceTexture) {
        main.post { camSurface = st; cam?.close(); cam = null; maybeOpenCamera() }
    }

    private fun maybeOpenCamera() {
        val st = camSurface ?: return
        if (!resumed || cam != null || !hasPerm(Manifest.permission.CAMERA)) return
        cam = CameraCtl(this, st) { msg -> main.post { warn(msg) } }.also { it.open() }
    }
}

/**
 * Camera2 control: TEMPLATE_RECORD preview into the GL SurfaceTexture, zoom by
 * SCALER_CROP_REGION (real sensor crop -> real pixelation), AWB fixed to daylight so the
 * simulated slow AWB does the colour work, tap-AF with an intentional overshoot.
 */
class CameraCtl(private val ctx: Context, private val st: SurfaceTexture, private val onError: (String) -> Unit) {
    private val thread = HandlerThread("dv-cam").apply { start() }
    private val h = Handler(thread.looper)
    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var surface: Surface? = null
    private lateinit var chars: CameraCharacteristics
    private var active = Rect(0, 0, 4000, 3000)
    private var maxZoom = 1f
    private var minFocus = 0f
    private var manual = false
    private var sensorOrientation = 90
    private var crop = Rect(active)
    var oisAvailable = false; private set
    @Volatile private var closed = false
    private var huntPhase = 0   // 0 idle, 1 overshoot, 2 searching
    private var streamSize = Size(1280, 960)
    private var minFrameNs60 = Long.MAX_VALUE
    // I3 manual exposure drive
    private var manualExpCap = false
    private var manualOn = false
    private var expRange: Range<Long>? = null
    private var isoLo = 100
    private var isoHi = 1600
    private var maxFrameNs = 0L
    private var curIso = 0
    private var curExpNs = 0L
    private var lastAeIso = 0          // phone-AE result (warm-up), used to seed the manual ISO
    private var lastAeExpNs = 0L

    @SuppressLint("MissingPermission")
    fun open() {
        try {
            val id = mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: mgr.cameraIdList.first()
            chars = mgr.getCameraCharacteristics(id)
            active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: active
            crop = Rect(active)
            maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            manual = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true && minFocus > 0f
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            oisAvailable = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 960))
            streamSize = pickSize(sizes)
            st.setDefaultBufferSize(streamSize.width, streamSize.height)
            minFrameNs60 = map?.let { m -> try { m.getOutputMinFrameDuration(SurfaceTexture::class.java, streamSize) } catch (_: Exception) { Long.MAX_VALUE } } ?: Long.MAX_VALUE
            manualExpCap = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
            expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { r ->
                isoLo = r.lower.coerceIn(64, 3200); isoHi = r.upper.coerceIn(isoLo, 3200)
            }
            maxFrameNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L
            if (expRange == null || maxFrameNs <= 0L) manualExpCap = false
            surface = Surface(st)
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { if (closed) { d.close(); return }; device = d; createSession(d) }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                override fun onError(d: CameraDevice, error: Int) { d.close(); device = null; onError("CAMERA ERROR $error") }
            }, h)
        } catch (e: Exception) {
            Log.e(TAG, "camera open", e); onError("CAMERA ERROR")
        }
    }

    /** Smallest 4:3 stream >= 720 px wide: we resample to 720x480 anyway, less is more. */
    private fun pickSize(sizes: Array<Size>): Size {
        val four3 = sizes.filter { it.width * 3 == it.height * 4 && it.width >= 720 }.sortedBy { it.width }
        return four3.firstOrNull() ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height } ?: sizes[0]
    }

    @Suppress("DEPRECATION")
    private fun createSession(d: CameraDevice) {
        val s = surface ?: return
        try {
            d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) {
                    if (closed) { cs.close(); return }
                    session = cs
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    b.addTarget(s)
                    b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    val awb = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
                    if (awb?.contains(CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT) == true)
                        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                    // No electronic stabilisation: no fake or real EIS cropping; STEADY = OIS only.
                    b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    purify(b)
                    applyFps(b)
                    b.set(CaptureRequest.SCALER_CROP_REGION, crop)
                    builder = b
                    setOisOn(b)
                    repeat()
                    // I3: let the phone AE converge once (its result seeds the starting ISO), then take over.
                    if (manualExpCap) h.postDelayed({ enableManual() }, 700)
                    else Log.i(TAG, "MANUAL_SENSOR absent -> phone AE + post-gain sim AE (fallback)")
                }
                override fun onConfigureFailed(cs: CameraCaptureSession) { onError("CAMERA CONFIG ERROR") }
            }, h)
        } catch (e: Exception) { Log.e(TAG, "session", e); onError("CAMERA ERROR") }
    }

    private fun has(key: CameraCharacteristics.Key<IntArray>, v: Int) = chars.get(key)?.contains(v) == true

    /**
     * I1 input purification: strip the phone ISP's modern clean-up (NR, sharpening, HDR/S-curve tone map,
     * CA correction, scene/face logic, hot-pixel repair) so Pass A sees something closer to a plain CCD
     * signal chain. Every key is guarded by its available-modes list; unsupported keys are left at default.
     */
    private fun purify(b: CaptureRequest.Builder) {
        if (has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CameraMetadata.NOISE_REDUCTION_MODE_OFF))
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        if (has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_OFF))
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        var linear = false
        if (has(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)) {
            val c = floatArrayOf(0f, 0f, 1f, 1f)   // (0,0)-(1,1): linear light out; the renderer re-encodes it
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(c, c, c))
            linear = true
        } else if (has(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CameraMetadata.TONEMAP_MODE_FAST)) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_FAST)
        }
        DvState.linearIn = linear
        if (has(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF))
            b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        if (has(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES, CameraMetadata.CONTROL_SCENE_MODE_DISABLED))
            b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
        if (has(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF))
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF)
        if (has(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CameraMetadata.HOT_PIXEL_MODE_OFF))
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_OFF)
        Log.i(TAG, "purify: linearTonemap=$linear")
    }

    /** I2: DV captures at 60 fps (two real fields per output frame) when a 60-upper range exists and the stream size can do 1/60 s. */
    private fun applyFps(b: CaptureRequest.Builder) {
        val rs = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        var fps = 30
        if (DvState.mode == Mode.DV && rs != null && minFrameNs60 <= 16_700_000L) {
            val r60 = rs.firstOrNull { it.lower == 60 && it.upper == 60 } ?: rs.filter { it.upper == 60 }.maxByOrNull { it.lower }
            if (r60 != null) { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(r60.lower, r60.upper)); fps = 60 }
        }
        if (fps == 30 && rs != null) {
            val r = rs.firstOrNull { it.lower == 30 && it.upper == 30 } ?: rs.filter { it.upper == 30 }.minByOrNull { it.lower }
            if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(r.lower, r.upper))
        }
        DvState.capFps = fps
    }

    /** Fixed shutter = frame duration (I3): 1/60 s for DV at 60 fps, else 1/30 s (DV fallback, WEB, NIGHT). */
    private fun frameNs(): Long = if (DvState.capFps == 60) 16_666_667L else 33_333_333L

    private fun q3(iso: Double): Int {
        val st = kotlin.math.round(ln(iso / 100.0) / ln(2.0) * 3.0) / 3.0
        return (100.0 * 2.0.pow(st)).toInt().coerceIn(isoLo, isoHi)
    }

    private fun setManual(b: CaptureRequest.Builder, iso: Int) {
        val fd = frameNs()
        val er = expRange!!
        val exp = fd.coerceIn(er.lower, er.upper)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, fd.coerceAtMost(maxFrameNs))
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        curIso = iso; curExpNs = exp
    }

    /**
     * I3: AE OFF, frame duration + exposure fixed, sensitivity driven by the renderer's sim AE.
     * Start ISO = phone-AE exposure (ISO x t) re-expressed at our fixed t, times the sim AE's current
     * post gain -> picture brightness ~unchanged at hand-over. Any failure -> phone AE + post gain.
     */
    private fun enableManual() {
        val b = builder ?: return
        if (closed || manualOn) return
        try {
            val t = frameNs().coerceIn(expRange!!.lower, expRange!!.upper)
            val ev = if (lastAeIso > 0 && lastAeExpNs > 0) lastAeIso.toDouble() * lastAeExpNs / t else 400.0
            val iso = q3(ev * 2.0.pow(DvState.simEv.toDouble()))
            setManual(b, iso)
            val s = session ?: throw IllegalStateException("no session")
            s.setRepeatingRequest(b.build(), result, h)
            manualOn = true
            DvState.isoMin = isoLo; DvState.isoMax = isoHi
            DvState.aeResetIso = iso
            DvState.manualExp = true
            Log.i(TAG, "manual exposure ON: iso=$iso exp=${t}ns range=$isoLo..$isoHi")
        } catch (e: Exception) {
            Log.w(TAG, "manual exposure failed -> fallback phone AE + post gain", e)
            disableManual(b)
        }
    }

    private fun disableManual(b: CaptureRequest.Builder) {
        manualOn = false; manualExpCap = false
        DvState.manualExp = false
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, null)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, null)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, null)
        repeat()
    }

    /** Renderer AE tick (via MainActivity): new 1/3-stop ISO. Only re-issues the request on change. */
    fun setIso(iso: Int) = h.post {
        val b = builder ?: return@post
        if (!manualOn) return@post
        val v = iso.coerceIn(isoLo, isoHi)
        if (v == curIso) return@post
        try {
            b.set(CaptureRequest.SENSOR_SENSITIVITY, v); curIso = v
            session?.setRepeatingRequest(b.build(), result, h)
        } catch (e: Exception) {
            Log.w(TAG, "setIso failed -> fallback phone AE + post gain", e)
            disableManual(b)
        }
    }

    /** Mode switch: capture rate (60/30) and, with manual drive, shutter. ISO rescaled so brightness holds. */
    fun applyMode() = h.post {
        val b = builder ?: return@post
        val oldExp = curExpNs
        applyFps(b)
        if (manualOn) {
            try {
                val newExp = frameNs().coerceIn(expRange!!.lower, expRange!!.upper)
                val iso = q3(curIso.toDouble() * oldExp / newExp)
                setManual(b, iso)
                session?.setRepeatingRequest(b.build(), result, h)
                DvState.aeResetIso = iso
            } catch (e: Exception) {
                Log.w(TAG, "applyMode manual failed -> fallback", e); disableManual(b)
            }
        } else repeat()
    }

    private fun setOisOn(b: CaptureRequest.Builder) {
        if (!oisAvailable) return
        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (DvState.steady) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
    }

    private val result = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { DvState.iso = it; if (!manualOn) lastAeIso = it }
            if (!manualOn) res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastAeExpNs = it }
            if (huntPhase == 2) {
                val af = res.get(CaptureResult.CONTROL_AF_STATE)
                if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                    huntPhase = 0
                    DvState.afHunting = false
                    DvState.bracketUntil = SystemClock.elapsedRealtime() + 1000
                }
            }
        }
    }

    private fun repeat() {
        val s = session ?: return; val b = builder ?: return
        try { s.setRepeatingRequest(b.build(), result, h) } catch (e: Exception) { Log.w(TAG, "repeat", e) }
    }

    fun applyOis() = h.post { builder?.let { setOisOn(it); repeat() } }

    /** Digital zoom by sensor crop; beyond the device max it clamps (OSD bar still moves). */
    fun setZoom(z: Float) = h.post {
        val zz = z.coerceIn(1f, maxOf(1f, maxZoom))
        val w = (active.width() / zz).toInt(); val hh = (active.height() / zz).toInt()
        val cx = active.centerX(); val cy = active.centerY()
        crop = Rect(cx - w / 2, cy - hh / 2, cx + w / 2, cy + hh / 2)
        builder?.set(CaptureRequest.SCALER_CROP_REGION, crop)
        repeat()
    }

    /**
     * Tap AF with contrast-detect "hunting": first drive the lens to its near limit (overshoot),
     * hold 250 ms, then run an AUTO AF scan on the region. Reverts to continuous AF after 6 s.
     * (nx, ny): device-natural coordinates, y down.
     */
    fun focusAt(nx: Float, ny: Float) = h.post {
        val b = builder ?: return@post
        val (sx, sy) = when (sensorOrientation) {
            90 -> ny to 1f - nx
            270 -> 1f - ny to nx
            180 -> 1f - nx to 1f - ny
            else -> nx to ny
        }
        val cx = crop.left + (sx * crop.width()).toInt(); val cy = crop.top + (sy * crop.height()).toInt()
        val half = (crop.width() * 0.08f).toInt()
        val rect = Rect(cx - half, cy - half, cx + half, cy + half).apply { intersect(crop) }
        val region = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))
        h.removeCallbacksAndMessages(TOKEN)
        if (manual) {
            huntPhase = 1
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, minFocus)
            repeat()
        }
        h.postAtTime({ startAf(region) }, TOKEN, SystemClock.uptimeMillis() + if (manual) 250 else 0)
        h.postAtTime({
            builder?.let {
                it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                try { session?.capture(it.build(), result, h) } catch (_: Exception) {}
                it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                it.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                huntPhase = 0; DvState.afHunting = false
                repeat()
            }
        }, TOKEN, SystemClock.uptimeMillis() + 6000)
    }

    private fun startAf(region: Array<MeteringRectangle>) {
        val b = builder ?: return
        val s = session ?: return
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, region)
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, region)
        repeat()
        huntPhase = 2
        try {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), result, h)
        } catch (e: Exception) { Log.w(TAG, "af", e) }
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
    }

    fun close() {
        closed = true
        DvState.manualExp = false; manualOn = false
        h.removeCallbacksAndMessages(null)
        val latch = java.util.concurrent.CountDownLatch(1)
        h.post {
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            session = null; device = null
            surface?.release(); surface = null
            latch.countDown()
        }
        latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    companion object { private val TOKEN = Any() }
}
