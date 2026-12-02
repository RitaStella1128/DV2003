package jp.rei.dv2003

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

private const val TAG = "DV2003.GL"

/* ----------------------------------------------------------------------------------------- */
/* Shaders. Every step names the physical/format mechanism from RESEARCH.md it simulates.     */
/* ----------------------------------------------------------------------------------------- */

private const val PREC = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
"""

private const val VS = """
attribute vec2 aPos;
varying vec2 vUv;
void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
"""

private const val HASH = """
float hash(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}
"""

/** Pass A — optics layer (RESEARCH §1), rendered into the mode-resolution input FBO. */
private const val FS_OPTICS = "#extension GL_OES_EGL_image_external : require\n" + PREC + """
uniform samplerExternalOES uCam;
uniform mat4 uTexMat;
uniform mat3 uRot;     // display rotation -> device-natural orientation
uniform float uK;      // barrel coefficient (0.08 at wide end, falls with zoom)
uniform float uVig;    // vignette strength (0.25 lens / 0.55 NightShot IR falloff)
uniform vec2 uPx;      // 1/mode size
uniform float uLinIn;  // 1: camera tonemap is the linear contrast curve (I1) -> re-encode to the ~2.2 code space
varying vec2 vUv;
vec3 cam(vec2 uv) {
  vec2 n = (uRot * vec3(uv, 1.0)).xy;
  return texture2D(uCam, (uTexMat * vec4(n, 0.0, 1.0)).xy).rgb;
}
// Corner softness: small-aperture zoom resolves poorly off-axis -> mix a 3x3-ish tent blur by radius.
vec3 soft(vec2 uv, float s) {
  vec3 c = cam(uv);
  vec2 o = uPx * 0.75;
  vec3 b = (cam(uv + vec2(o.x, o.y)) + cam(uv + vec2(-o.x, o.y)) +
            cam(uv + vec2(o.x, -o.y)) + cam(uv + vec2(-o.x, -o.y))) * 0.25;
  return mix(c, b, s);
}
void main() {
  vec2 c = vUv - 0.5;
  vec2 a = vec2(c.x * 1.3333333, c.y);          // measure radius in 4:3 picture space
  const float RMAX2 = 0.6944444;                // corner radius^2 in that space
  float r2 = dot(a, a);
  float rn = r2 / RMAX2;                        // 0 centre .. 1 corner
  // Barrel distortion of the short wide-angle zoom: r_src = r (1 + k r^2), normalised so
  // corners stay inside the frame.
  vec2 d = c * (1.0 + uK * r2) / (1.0 + uK * RMAX2);
  // Lateral chromatic aberration: R and B image heights differ; 1.5 px at the corners.
  vec2 ca = d * (1.5 * uPx.x / 0.7071);
  float s = smoothstep(0.35, 1.0, rn);
  vec3 col;
  col.g = soft(0.5 + d, s).g;
  col.r = soft(0.5 + d + ca, s).r;
  col.b = soft(0.5 + d - ca, s).b;
  // I1: with the linear tone curve the optics above ran on linear light (physically right for blur/CA);
  // store gamma ~2.2 so Pass B's pow(2.2) linearisation and the AE metering stay valid.
  if (uLinIn > 0.5) col = pow(max(col, vec3(0.0)), vec3(1.0 / 2.2));
  // Vignetting: cos^4 falloff + small front element.
  col *= 1.0 - uVig * rn * rn;
  gl_FragColor = vec4(col, 1.0);
}
"""

private const val FS_COPY = PREC + """
uniform sampler2D uTex;
varying vec2 vUv;
void main() { gl_FragColor = texture2D(uTex, vUv); }
"""

/** Pass B steps 1-3: simulated ISP (AE/AWB gains, Rec.601 gamma + knee, aperture correction) + CCD noise. */
private const val FS_ISP = PREC + HASH + """
uniform sampler2D uTex;
uniform vec2 uPx;
uniform vec3 uWb;       // 1. AWB gains (slow first-order loop, CPU)
uniform float uGain;    // 1. AE gain (lagged, quantised to 1/3 stop, CPU)
uniform float uNoise;   // 3. noise amplitude (gain-up dependent)
uniform float uDots;    // 3. hot-pixel visibility
uniform float uSeed;
varying vec2 vUv;
vec3 isp(vec2 uv) {
  vec3 lin = pow(max(texture2D(uTex, uv).rgb, vec3(1e-5)), vec3(2.2));   // back to ~linear charge
  lin *= uWb * uGain;                                                     // 1. AE + AWB
  // 2. Rec.601 transfer (TV-display gamma of the era)
  vec3 v = mix(4.5 * lin, 1.099 * pow(lin, vec3(0.45)) - 0.099, step(0.018, lin));
  // 2. Narrow CCD dynamic range: shadows crushed below 0.04 ...
  v = max(v - 0.04, 0.0) * (1.0 / 0.96);
  // ... and highlights: soft knee only 0.92-0.98, then hard clip at 0.98 (CCD well saturation).
  vec3 knee = 0.92 + 0.06 * (1.0 - exp(-(v - 0.92) / 0.06));
  v = mix(v, knee, step(0.92, v));
  return min(v, vec3(0.98));
}
void main() {
  vec3 c = isp(vUv);
  // 2. Edge enhancement (aperture correction): 4-tap cross unsharp, amount 0.35 -> white overshoot halos.
  vec3 n = isp(vUv + vec2(uPx.x, 0.0)) + isp(vUv - vec2(uPx.x, 0.0)) +
           isp(vUv + vec2(0.0, uPx.y)) + isp(vUv - vec2(0.0, uPx.y));
  c += 0.35 * (c - 0.25 * n);
  // 3. CCD noise BEFORE bloom/chroma/interlace/encode, so compression artifacts form around it.
  //    Amplitude falls with luma (shot/read noise vs signal) and rises with gain-up in the dark.
  float l = dot(c, vec3(0.299, 0.587, 0.114));
  vec2 p = gl_FragCoord.xy;
  float g = hash(p + uSeed) + hash(p * 1.37 + uSeed * 1.71) - 1.0;      // triangular ~gaussian
  vec3 chromaN = vec3(hash(p + uSeed * 2.3), hash(p + uSeed * 3.9), hash(p + uSeed * 5.1)) - 0.5;
  float amp = uNoise * (1.25 - l);
  c += amp * (g + 0.6 * chromaN);
  // 3. Hot pixels: fixed defective photosites (position does not move), visible only with gain-up.
  float hot = step(0.99935, hash(floor(p) * 0.731 + 17.0));
  c += hot * uDots * (1.0 - l);
  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""

/** Pass B step 4 (prep, 1/4-res FBO): R = bloom source (luma>0.9), G = vertical smear column scan (luma>0.97). */
private fun fsBright(taps: Int) = PREC + """
#define TAPS $taps
uniform sampler2D uTex;
uniform vec2 uPx;      // source texel
varying vec2 vUv;
float lum(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
void main() {
  // 4 bilinear taps = exact 4x4 box of the full-res ISP image.
  vec3 a = (texture2D(uTex, vUv + vec2(-uPx.x, -uPx.y)).rgb + texture2D(uTex, vUv + vec2(uPx.x, -uPx.y)).rgb +
            texture2D(uTex, vUv + vec2(-uPx.x, uPx.y)).rgb + texture2D(uTex, vUv + vec2(uPx.x, uPx.y)).rgb) * 0.25;
  // Blooming: saturated charge overflows into neighbouring wells above ~0.9.
  float bloom = max(lum(a) - 0.9, 0.0) * 10.0;
  // CCD vertical smear: charge transfer overflow — light keeps hitting a column while it is
  // shifted through the vertical CCD registers, so a saturated source leaks up/down its column.
  // Approximation: scan the whole column (TAPS taps, 2 rows each) for saturated pixels, sum with
  // a gentle distance falloff.
  float s = 0.0;
  for (int i = 0; i < TAPS; i++) {
    float y = (float(i) + 0.5) / float(TAPS);
    float sat = smoothstep(0.95, 0.98, lum(texture2D(uTex, vec2(vUv.x, y)).rgb));
    s += sat * exp(-abs(y - vUv.y) * 2.5);
  }
  gl_FragColor = vec4(bloom, clamp(s * 0.12, 0.0, 1.0), 0.0, 1.0);
}
"""

/** Pass B step 4: add bloom (5-tap vertical blur of bright pass, x0.35) and smear (x0.5). */
private const val FS_COMPOSE = PREC + """
uniform sampler2D uTex;
uniform sampler2D uBright;
uniform vec2 uBpx;     // bright-FBO texel
varying vec2 vUv;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  float b = texture2D(uBright, vUv + vec2(0.0, -2.0 * uBpx.y)).r * 0.0625 +
            texture2D(uBright, vUv + vec2(0.0, -1.0 * uBpx.y)).r * 0.25 +
            texture2D(uBright, vUv).r * 0.375 +
            texture2D(uBright, vUv + vec2(0.0, 1.0 * uBpx.y)).r * 0.25 +
            texture2D(uBright, vUv + vec2(0.0, 2.0 * uBpx.y)).r * 0.0625;
  c += vec3(b) * 0.35;                                  // blooming halo (vertical-dominant on CCD)
  c += vec3(texture2D(uBright, vUv).g) * 0.5;           // CCD vertical smear streak
  gl_FragColor = vec4(min(c, vec3(1.0)), 1.0);
}
"""

/** Pass B step 5 (prep): chroma decimation into a low-res FBO. DV = 4:1:1 (1/4 horizontal). */
private const val FS_CHROMA = PREC + """
uniform sampler2D uTex;
uniform vec2 uPx;      // full-res texel
uniform float uYoff;   // 0 for 4:1:1, 0.5 texel for WEB (additional vertical halving)
varying vec2 vUv;
void main() {
  vec3 c = (texture2D(uTex, vUv + vec2(-uPx.x, -uYoff * uPx.y)).rgb + texture2D(uTex, vUv + vec2(uPx.x, -uYoff * uPx.y)).rgb +
            texture2D(uTex, vUv + vec2(-uPx.x, uYoff * uPx.y)).rgb + texture2D(uTex, vUv + vec2(uPx.x, uYoff * uPx.y)).rgb) * 0.25;
  // BT.601 colour difference
  float u = -0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
  float v = 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
  gl_FragColor = vec4(u + 0.5, v + 0.5, 0.0, 1.0);
}
"""

/** Pass B step 5 (composite) + mode looks. Y full-res, C from low-res FBO (bilinear) => real chroma bleed. */
private const val FS_RECON = PREC + """
uniform sampler2D uTex;
uniform sampler2D uChroma;
uniform sampler2D uPrev;
uniform float uMode;   // 0 DV, 1 WEB, 2 NIGHT
varying vec2 vUv;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  float y = dot(c, vec3(0.299, 0.587, 0.114));
  vec3 outc;
  if (uMode > 1.5) {
    // NightShot: IR-cut filter swung out; sensor sees IR only -> monochrome, shown green on
    // the LCD; blacks crushed because IR illuminator reach is ~3 m.
    float m = clamp((y - 0.10) / 0.90, 0.0, 1.0);
    outc = mix(vec3(0.30, 1.0, 0.38) * m, vec3(0.86, 1.0, 0.86), smoothstep(0.82, 1.0, m));
    // Color Slow Shutter: field accumulation -> previous frame blended x0.45 => trails.
    outc = mix(outc, texture2D(uPrev, vUv).rgb, 0.45);
  } else {
    vec2 uv = texture2D(uChroma, vUv).rg - 0.5;    // bilinear upsample of decimated chroma
    if (uMode > 0.5) {
      // WEB re-encode generation: chroma posterised to 32 levels (low-bit colour planes).
      uv = floor(uv * 32.0 + 0.5) / 32.0;
    }
    outc = vec3(y + 1.402 * uv.y, y - 0.344136 * uv.x - 0.714136 * uv.y, y + 1.772 * uv.x);
  }
  gl_FragColor = vec4(clamp(outc, 0.0, 1.0), 1.0);
}
"""

/**
 * Pass B step 6: interlace + LP head-switch line + tape dropout.
 * Even rows = newer frame, odd rows = uPrev. With 60 fps capture (I2) uPrev is the camera frame 1/60 s
 * earlier (real field interval); at 30 fps it is the previous 1/30 s frame (fallback).
 */
private const val FS_OUT = PREC + HASH + """
uniform sampler2D uCur;
uniform sampler2D uPrev;
uniform float uInterlace;
uniform float uLp;
uniform float uSeed;
uniform vec4 uDrop;    // I7: x = active, y = band start row, z = band height (rows), w = shift (texels, signed)
uniform vec2 uPx;
varying vec2 vUv;
void main() {
  vec2 uv = vUv;
  float row = floor(gl_FragCoord.y);
  // LP: narrower track pitch -> head-switching noise band at the bottom of the frame.
  bool hs = uLp > 0.5 && row < 6.0;
  if (hs) uv.x += (hash(vec2(row, uSeed)) - 0.5) * 0.03;
  // Tape dropout / head clog event: for one frame a few lines lose RF -> the line is displaced
  // horizontally and the luma clips toward white.
  bool drop = uDrop.x > 0.5 && row >= uDrop.y && row < uDrop.y + uDrop.z;
  if (drop) uv.x += uDrop.w * uPx.x;
  // Interlace: two fields 1/60 s apart. Odd lines come from the earlier field -> combing on motion.
  vec3 c = (uInterlace > 0.5 && mod(row, 2.0) >= 1.0) ? texture2D(uPrev, uv).rgb : texture2D(uCur, uv).rgb;
  if (hs) c = mix(c, vec3(hash(gl_FragCoord.xy + uSeed)), 0.35);
  if (drop) c = mix(c, vec3(1.0), 0.7);
  gl_FragColor = vec4(c, 1.0);
}
"""

/** I6 display-only: LCD panel response lag (tape never saw it). out = mix(current, previous displayed, 0.15). */
private const val FS_LCD = PREC + """
uniform sampler2D uCur;
uniform sampler2D uPrev;
uniform float uMix;
varying vec2 vUv;
void main() { gl_FragColor = vec4(mix(texture2D(uCur, vUv).rgb, texture2D(uPrev, vUv).rgb, uMix), 1.0); }
"""

/** Present: video (bilinear upscale) + OSD layer (NEAREST). Display: LCD-lagged video (I6) + full viewfinder OSD.
 *  Encoder: clean final frame + date-superimpose-only layer (display info is never recorded). */
private const val FS_PRESENT = PREC + """
uniform sampler2D uVid;
uniform sampler2D uOsd;
uniform float uFlash;
varying vec2 vUv;
void main() {
  vec3 v = texture2D(uVid, vUv).rgb;
  vec4 o = texture2D(uOsd, vec2(vUv.x, 1.0 - vUv.y));   // bitmap rows are top-down; premultiplied
  v = v * (1.0 - o.a) + o.rgb;
  v = mix(v, vec3(1.0), uFlash);
  gl_FragColor = vec4(v, 1.0);
}
"""

/* ----------------------------------------------------------------------------------------- */

private class Prog(vs: String, fs: String) {
    val id: Int
    val aPos: Int
    private val cache = HashMap<String, Int>()

    init {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, v); GLES20.glAttachShader(id, f)
        GLES20.glLinkProgram(id)
        val st = IntArray(1); GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) throw RuntimeException("link: " + GLES20.glGetProgramInfoLog(id))
        GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
        aPos = GLES20.glGetAttribLocation(id, "aPos")
    }

    fun u(name: String): Int = cache.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }
    fun release() = GLES20.glDeleteProgram(id)

    companion object {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            if (st[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s) + "\n" + src)
            return s
        }
    }
}

private class Fbo(val w: Int, val h: Int) {
    val tex: Int
    val fb: Int

    init {
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val f = IntArray(1); GLES20.glGenFramebuffers(1, f, 0); fb = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    fun bind() { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb); GLES20.glViewport(0, 0, w, h) }
    fun release() {
        GLES20.glDeleteFramebuffers(1, intArrayOf(fb), 0); GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
    }
}

/**
 * Camera2 -> SurfaceTexture(OES) -> GLES2 pipeline at the mode's native resolution, presented
 * to the GLSurfaceView and (while recording) to the MediaCodec input surface using the same
 * EGL context (grafika "draw twice" pattern).
 */
class DvRenderer(private val view: GLSurfaceView, private val cb: Callbacks) :
    GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    interface Callbacks {
        fun onCameraSurface(st: SurfaceTexture)   // called on GL thread
        fun onPhoto(frame: Bitmap)                 // called on GL thread, bitmap is bottom-up
        fun onSensorIso(iso: Int)                  // called on GL thread, I3 sim AE -> SENSOR_SENSITIVITY
    }

    @Volatile var rotation = Surface.ROTATION_90
    @Volatile var zoomK = 0.08f
    @Volatile var photoRequested = false
    @Volatile var flashUntil = 0L
    /** Display density; > 0 => the LCD sits inside the camera-body bezel (BodyGeom), else full-view 4:3 fit. */
    @Volatile var density = 0f

    private var camTex = 0
    private var st: SurfaceTexture? = null
    private val texMat = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    private var pOptics: Prog? = null
    private var pCopy: Prog? = null
    private var pIsp: Prog? = null
    private var pBright: Prog? = null
    private var pCompose: Prog? = null
    private var pChroma: Prog? = null
    private var pRecon: Prog? = null
    private var pOut: Prog? = null
    private var pPresent: Prog? = null
    private var pLcd: Prog? = null

    private var mode: Mode? = null
    private var fA: Fbo? = null
    private var fStat: Fbo? = null
    private var fIsp: Fbo? = null
    private var fBright: Fbo? = null
    private var fPre: Fbo? = null
    private var fChroma: Fbo? = null
    private val fFrame = arrayOfNulls<Fbo>(2)
    private var cur = 0
    private var fFinal: Fbo? = null
    private val fLcd = arrayOfNulls<Fbo>(2)   // I6 display-only ping-pong
    private var lcdCur = 0
    private var lcdValid = false
    private val osd = OsdRenderer(DvState.osd)

    // --- I2 field timing: fFrame[0/1] = 2-slot ring of pre-interlace frames + their SurfaceTexture timestamps ---
    private val slotTs = LongArray(2)
    private var lastTs = 0L
    private var dtEma = 0f          // measured camera frame interval (s)
    private var live60 = false
    private var field60 = 0L
    private val rnd = java.util.Random()

    private var viewW = 1
    private var viewH = 1
    private var camFrames = 0L
    private var processed = 0L

    // --- Simulated AE / AWB state (step 1) ---
    private var ev = 0f            // lagged exposure (stops)
    private var evStep = 0f        // applied, quantised to 1/3 stop
    private val wb = floatArrayOf(1f, 1f, 1f)
    private var lastAeNs = 0L
    private var gainUp = 0f
    private var postStops = 0f     // post-shader exposure gain (stops): sim AE step, or the +-1/3 trim under I3
    // --- I3 manual drive state (log2(ISO/100) units) ---
    private var wasManual = false
    private var isoLag = 0f
    private var isoStep = 0f
    private var isoCmd = 0
    private val statBuf: ByteBuffer = ByteBuffer.allocateDirect(32 * 24 * 4).order(ByteOrder.nativeOrder())

    // --- Encoder target ---
    private var encSurface: EGLSurface? = null
    private var recorder: Recorder? = null

    /* ---------------- GLSurfaceView.Renderer ---------------- */

    override fun onSurfaceCreated(gl: GL10?, config: javax.microedition.khronos.egl.EGLConfig?) {
        // New context: every old GL name is gone.
        mode = null; fA = null; fStat = null; fIsp = null; fBright = null; fPre = null; fChroma = null
        fFrame[0] = null; fFrame[1] = null; fFinal = null; fLcd[0] = null; fLcd[1] = null
        osd.contextLost()
        encSurface = null
        pOptics = Prog(VS, FS_OPTICS)
        pCopy = Prog(VS, FS_COPY)
        pIsp = Prog(VS, FS_ISP)
        pCompose = Prog(VS, FS_COMPOSE)
        pChroma = Prog(VS, FS_CHROMA)
        pRecon = Prog(VS, FS_RECON)
        pOut = Prog(VS, FS_OUT)
        pPresent = Prog(VS, FS_PRESENT)
        pLcd = Prog(VS, FS_LCD)
        pBright = null

        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); camTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        st?.release()
        val s = SurfaceTexture(camTex)
        s.setOnFrameAvailableListener(this)
        st = s
        camFrames = 0; processed = 0
        cb.onCameraSurface(s)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { viewW = width; viewH = height }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) { view.requestRender() }

    override fun onDrawFrame(gl: GL10?) {
        val m = DvState.mode
        ensureMode(m)
        val s = st ?: return
        try { s.updateTexImage() } catch (e: Exception) { return }
        s.getTransformMatrix(texMat)
        val ts = s.timestamp
        val fresh = ts != lastTs
        if (fresh) {
            if (lastTs != 0L) {
                val d = ((ts - lastTs) / 1e9f).coerceIn(0.001f, 0.2f)
                dtEma = if (dtEma == 0f) d else dtEma + (d - dtEma) * 0.1f
            }
            lastTs = ts
        }
        camFrames++
        // I2: 60 fps capture live (requested by CameraCtl AND measured) -> each output frame is built
        // from two consecutive camera frames 1/60 s apart. Otherwise the 30 fps path below.
        val was60 = live60
        live60 = m == Mode.DV && DvState.capFps == 60 && dtEma in 0.005f..0.021f
        if (live60 != was60) { field60 = 0; Log.i(TAG, "field timing: ${if (live60) "60 fps fields" else "30 fps frames"}") }
        var hold = false
        val produced: Boolean
        if (live60) {
            var out = false
            if (fresh) {
                val (newer, older) = pipelinePre(m, 12)
                slotTs[cur] = ts
                processed++
                field60++
                if (field60 % 2 == 0L) {   // 60 -> 29.97/30 output cadence
                    // Only interlace if the two slots really are adjacent fields (dropped frame -> progressive once).
                    val gap = slotTs[cur] - slotTs[1 - cur]
                    outPass(m, newer, older, gap in 8_000_000L..25_000_000L)
                    out = true
                }
            }
            produced = out
        } else {
            // WEB: drop every other frame (15 fps). NIGHT: frame hold to 15 fps (slow shutter).
            hold = (m == Mode.WEB || m == Mode.NIGHT) && (camFrames and 1L) == 1L && processed > 0
            if (!hold) {
                val (newer, older) = pipelinePre(m, 6)
                slotTs[cur] = ts
                outPass(m, newer, older, m.interlaced)   // older = previous 1/30 s frame (old path)
                processed++
            }
            produced = !hold
        }
        osd.update(m.fps)
        if (produced) updateLcd()

        // Display: #111 bezel, 4:3 LCD area centred, bilinear upscale.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0x11 / 255f, 0x11 / 255f, 0x11 / 255f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val vp = viewport()
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
        val flash = if (SystemClock.elapsedRealtime() < flashUntil) 1f else 0f
        val lcd = fLcd[lcdCur]
        present(flash, if (lcdValid && lcd != null) lcd.tex else fFinal?.tex ?: return, osd.texFull)   // display: full OSD

        if (photoRequested) {
            photoRequested = false
            grabPhoto(m)
            flashUntil = SystemClock.elapsedRealtime() + 200
        }

        // Encoder: WEB only receives the 15 fps frames; NIGHT receives held frames at 30; DV at 60 fps
        // capture receives one frame per field pair. Clean final frame: no LCD lag (I6).
        // OSD: date superimpose layer ONLY (texDate). texFull must never be bound here.
        val enc = encSurface
        val r = recorder
        val encFrame = if (live60) produced else !(m == Mode.WEB && hold)
        if (enc != null && r != null && encFrame) {
            val dpy = EGL14.eglGetCurrentDisplay()
            val ctx = EGL14.eglGetCurrentContext()
            val draw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val read = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            if (EGL14.eglMakeCurrent(dpy, enc, enc, ctx)) {
                GLES20.glViewport(0, 0, m.w, m.h)
                present(0f, fFinal!!.tex, osd.texDate)   // encoder: date stamp only
                EGLExt.eglPresentationTimeANDROID(dpy, enc, System.nanoTime())
                EGL14.eglSwapBuffers(dpy, enc)
                EGL14.eglMakeCurrent(dpy, draw, read, ctx)
                r.drainVideo(false)
            }
        }
    }

    /** Fit the 4:3 picture into the view (LCD panel area). */
    fun viewport(): IntArray {
        val d = density
        if (d > 0f) {   // GL coords (y up) of the bezel's LCD window
            val r = BodyGeom.lcd(viewW, viewH, d)
            return intArrayOf(r.left, viewH - r.bottom, r.width(), r.height())
        }
        val ar = 4f / 3f
        var w = viewW; var h = (viewW / ar).toInt()
        if (h > viewH) { h = viewH; w = (viewH * ar).toInt() }
        return intArrayOf((viewW - w) / 2, (viewH - h) / 2, w, h)
    }

    fun viewSize() = intArrayOf(viewW, viewH)

    /* ---------------- pipeline ---------------- */

    private fun ensureMode(m: Mode) {
        if (m == mode && fA != null) return
        listOf(fA, fStat, fIsp, fBright, fPre, fChroma, fFrame[0], fFrame[1], fFinal, fLcd[0], fLcd[1]).forEach { it?.release() }
        val w = m.w; val h = m.h
        fA = Fbo(w, h)
        fStat = Fbo(32, 24)
        fIsp = Fbo(w, h)
        fBright = Fbo(w / 4, h / 4)
        fPre = Fbo(w, h)
        // 4:1:1 -> chroma FBO is 1/4 width (180x480 for DV). WEB additionally halves vertically
        // (DV source re-encoded to a 4:2:0 web codec = generational chroma loss).
        fChroma = if (m == Mode.WEB) Fbo(w / 4, h / 2) else Fbo(w / 4, h)
        fFrame[0] = Fbo(w, h); fFrame[1] = Fbo(w, h)
        fFinal = Fbo(w, h)
        fLcd[0] = Fbo(w, h); fLcd[1] = Fbo(w, h); lcdValid = false
        slotTs[0] = 0L; slotTs[1] = 0L; field60 = 0
        pBright?.release()
        pBright = Prog(VS, fsBright(h / 2))   // one tap per 2 rows covers the full column
        osd.resize(w, h)
        mode = m
        processed = 0
    }

    private fun drawQuad(p: Prog) {
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun bindTex(p: Prog, unit: Int, name: String, tex: Int, target: Int = GLES20.GL_TEXTURE_2D) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(p.u(name), unit)
    }

    private fun rotMatrix(): FloatArray = when (rotation) {
        // column-major mat3 mapping screen uv -> device-natural uv
        Surface.ROTATION_90 -> floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 1f)     // (s,t) = (v, 1-u)
        Surface.ROTATION_270 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 1f, 0f, 1f)    // (s,t) = (1-v, u)
        Surface.ROTATION_180 -> floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 1f, 1f, 1f)
        else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }

    /** Pass A -> recon into the next ring slot. Returns (newer, older) slots. AE metering every [aeEvery] frames. */
    private fun pipelinePre(m: Mode, aeEvery: Long): Pair<Fbo, Fbo> {
        val w = m.w.toFloat(); val h = m.h.toFloat()
        val seed = (processed % 997).toFloat() * 1.618f

        // Pass A: optics
        val a = fA!!; a.bind()
        pOptics!!.let { p ->
            GLES20.glUseProgram(p.id)
            bindTex(p, 0, "uCam", camTex, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            GLES20.glUniformMatrix4fv(p.u("uTexMat"), 1, false, texMat, 0)
            GLES20.glUniformMatrix3fv(p.u("uRot"), 1, false, rotMatrix(), 0)
            GLES20.glUniform1f(p.u("uK"), zoomK)
            GLES20.glUniform1f(p.u("uVig"), if (m == Mode.NIGHT) 0.55f else 0.25f)
            GLES20.glUniform2f(p.u("uPx"), 1f / w, 1f / h)
            GLES20.glUniform1f(p.u("uLinIn"), if (DvState.linearIn) 1f else 0f)
            drawQuad(p)
        }

        // Step 1: AE/AWB measurement ~5x/s (CPU readback of a 32x24 downsample).
        if (processed % aeEvery == 0L) measure(m)

        // Steps 1-3: ISP + CCD noise
        val isp = fIsp!!; isp.bind()
        pIsp!!.let { p ->
            GLES20.glUseProgram(p.id)
            bindTex(p, 0, "uTex", a.tex)
            GLES20.glUniform2f(p.u("uPx"), 1f / w, 1f / h)
            if (m == Mode.NIGHT) GLES20.glUniform3f(p.u("uWb"), 1f, 1f, 1f)   // IR: no colour balance
            else GLES20.glUniform3f(p.u("uWb"), wb[0], wb[1], wb[2])
            GLES20.glUniform1f(p.u("uGain"), 2f.pow(postStops))
            val nightMul = if (m == Mode.NIGHT) 2.2f else 1f
            GLES20.glUniform1f(p.u("uNoise"), (3f + 15f * gainUp) / 255f * nightMul)
            GLES20.glUniform1f(p.u("uDots"), (gainUp * 0.8f + if (m == Mode.NIGHT) 0.3f else 0f).coerceAtMost(1f))
            GLES20.glUniform1f(p.u("uSeed"), seed)
            drawQuad(p)
        }

        // Step 4: bright pass (1/4 res) then bloom + smear composite
        val br = fBright!!; br.bind()
        pBright!!.let { p ->
            GLES20.glUseProgram(p.id)
            bindTex(p, 0, "uTex", isp.tex)
            GLES20.glUniform2f(p.u("uPx"), 1f / w, 1f / h)
            drawQuad(p)
        }
        val pre = fPre!!; pre.bind()
        pCompose!!.let { p ->
            GLES20.glUseProgram(p.id)
            bindTex(p, 0, "uTex", isp.tex)
            bindTex(p, 1, "uBright", br.tex)
            GLES20.glUniform2f(p.u("uBpx"), 1f / br.w, 1f / br.h)
            drawQuad(p)
        }

        // Step 5: chroma decimation (skipped for monochrome NightShot)
        val ch = fChroma!!
        if (m != Mode.NIGHT) {
            ch.bind()
            pChroma!!.let { p ->
                GLES20.glUseProgram(p.id)
                bindTex(p, 0, "uTex", pre.tex)
                GLES20.glUniform2f(p.u("uPx"), 1f / w, 1f / h)
                GLES20.glUniform1f(p.u("uYoff"), if (m == Mode.WEB) 0.5f else 0f)
                drawQuad(p)
            }
        }
        val prev = cur
        cur = 1 - cur
        val fc = fFrame[cur]!!; val fp = fFrame[prev]!!
        fc.bind()
        pRecon!!.let { p ->
            GLES20.glUseProgram(p.id)
            bindTex(p, 0, "uTex", pre.tex)
            bindTex(p, 1, "uChroma", ch.tex)
            bindTex(p, 2, "uPrev", fp.tex)
            GLES20.glUniform1f(p.u("uMode"), m.ordinal.toFloat())
            drawQuad(p)
        }

        return fc to fp
    }

    /** Step 6: interlace (newer/older) + LP head-switching band + dropout -> final mode-res frame. */
    private fun outPass(m: Mode, fc: Fbo, fp: Fbo, interlace: Boolean) {
        val seed = (processed % 997).toFloat() * 1.618f
        // I7: tape dropout / head clog event — per output frame, DV/NIGHT only, one frame long.
        val drop = m != Mode.WEB && rnd.nextDouble() < if (DvState.lp) 0.004 else 0.001
        val fin = fFinal!!; fin.bind()
        pOut!!.let { p ->
            GLES20.glUseProgram(p.id)
            bindTex(p, 0, "uCur", fc.tex)
            bindTex(p, 1, "uPrev", fp.tex)
            GLES20.glUniform1f(p.u("uInterlace"), if (interlace) 1f else 0f)
            GLES20.glUniform1f(p.u("uLp"), if (DvState.lp) 1f else 0f)
            GLES20.glUniform1f(p.u("uSeed"), seed)
            GLES20.glUniform2f(p.u("uPx"), 1f / m.w, 1f / m.h)
            if (drop) {
                val hgt = 2 + rnd.nextInt(5)                                        // 2-6 rows
                val y = rnd.nextInt(m.h - hgt)
                val shift = (6 + rnd.nextInt(15)) * if (rnd.nextBoolean()) 1f else -1f   // 6-20 px
                GLES20.glUniform4f(p.u("uDrop"), 1f, y.toFloat(), hgt.toFloat(), shift)
            } else GLES20.glUniform4f(p.u("uDrop"), 0f, 0f, 0f, 0f)
            drawQuad(p)
        }
        // Step 7 (DCT blocking) is done by the real H.264 encoder, not here.
    }

    /** I6: LCD panel response lag — display path only; the encoder and photos use fFinal (tape never saw it). */
    private fun updateLcd() {
        val fin = fFinal ?: return
        val p = pLcd ?: return
        val prev = lcdCur
        lcdCur = 1 - lcdCur
        val dst = fLcd[lcdCur] ?: return
        dst.bind()
        GLES20.glUseProgram(p.id)
        bindTex(p, 0, "uCur", fin.tex)
        bindTex(p, 1, "uPrev", fLcd[prev]!!.tex)
        GLES20.glUniform1f(p.u("uMix"), if (lcdValid) 0.15f else 0f)
        drawQuad(p)
        lcdValid = true
    }

    /** [osdTex] = osd.texFull (display) or osd.texDate (encoder); chosen by the caller, no default. */
    private fun present(flash: Float, vid: Int, osdTex: Int) {
        val p = pPresent ?: return
        GLES20.glUseProgram(p.id)
        bindTex(p, 0, "uVid", vid)
        bindTex(p, 1, "uOsd", osdTex)
        GLES20.glUniform1f(p.u("uFlash"), flash)
        drawQuad(p)
    }

    /** Simulated AE (tau 0.45 s, 1/3-stop steps -> pumping) and AWB (tau 1.2 s, clamped). */
    private fun measure(m: Mode) {
        val st = fStat!!; st.bind()
        pCopy!!.let { p -> GLES20.glUseProgram(p.id); bindTex(p, 0, "uTex", fA!!.tex); drawQuad(p) }
        statBuf.position(0)
        GLES20.glReadPixels(0, 0, 32, 24, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, statBuf)
        var r = 0.0; var g = 0.0; var b = 0.0
        for (i in 0 until 32 * 24) {
            // linearise each sample before averaging (average metering on charge, not code values)
            r += ((statBuf.get(i * 4).toInt() and 255) / 255.0).pow(2.2)
            g += ((statBuf.get(i * 4 + 1).toInt() and 255) / 255.0).pow(2.2)
            b += ((statBuf.get(i * 4 + 2).toInt() and 255) / 255.0).pow(2.2)
        }
        val n = 32.0 * 24.0
        r /= n; g /= n; b /= n
        val lum = (0.299 * r + 0.587 * g + 0.114 * b).toFloat()
        val now = System.nanoTime()
        val dt = if (lastAeNs == 0L) 0.2f else ((now - lastAeNs) / 1e9f).coerceIn(0.01f, 0.5f)
        lastAeNs = now

        val corr = (ln(0.18f / lum.coerceAtLeast(1e-4f)) / ln(2f))
        val kAe = 1f - exp(-dt / 0.45f)
        val manual = DvState.manualExp
        if (manual != wasManual) {
            wasManual = manual
            if (manual && DvState.aeResetIso == 0) DvState.aeResetIso = DvState.iso.coerceAtLeast(1)
            if (!manual) { ev = 0f; evStep = 0f; postStops = 0f; Log.i(TAG, "AE: phone AE + post gain (fallback)") }
        }
        if (manual) {
            // I3: the sim AE drives the real sensor gain. Shutter is fixed (= frame duration), so exposure
            // index lives in ISO only: target = ISO in effect x 2^(correction to 18 % grey), first-order lag
            // tau 0.45 s, 1/3-stop steps with hysteresis (pumping), clamped to the sensor's ISO range.
            val reset = DvState.aeResetIso
            if (reset > 0) {
                DvState.aeResetIso = 0
                isoLag = log2(reset / 100f); isoStep = (isoLag * 3f).roundToInt() / 3f; isoCmd = reset; postStops = 0f
            }
            val lo = log2(DvState.isoMin / 100f); val hi = log2(DvState.isoMax / 100f)
            val target = (log2(DvState.iso.coerceAtLeast(1) / 100f) + corr.coerceIn(-3f, 3f)).coerceIn(lo - 1f / 3f, hi + 1f / 3f)
            isoLag += (target - isoLag) * kAe
            if (abs(isoLag - isoStep) > 0.22f) isoStep = (isoLag * 3f).roundToInt() / 3f
            val iso = (100f * 2f.pow(isoStep)).roundToInt().coerceIn(DvState.isoMin, DvState.isoMax)
            if (iso != isoCmd) { isoCmd = iso; cb.onSensorIso(iso) }
            // Post gain is only a +-1/3-stop trim (what the clamped ISO range cannot reach).
            postStops = (isoStep - log2(iso / 100f)).coerceIn(-1f / 3f, 1f / 3f)
            gainUp = maxOf(((log2(DvState.iso / 100f)) / 4f).coerceIn(0f, 1f), (postStops / 3f).coerceIn(0f, 1f))
        } else {
            // AE: average metering toward 18 % grey, first-order lag, quantised 1/3-stop iris/gain steps.
            val evTarget = corr.coerceIn(-2f, 3f)
            ev += (evTarget - ev) * kAe
            if (abs(ev - evStep) > 0.22f) evStep = (ev * 3f).roundToInt() / 3f
            postStops = evStep
            DvState.simEv = evStep
            // Gain-up: the phone's real sensitivity (dark scene) or our own positive exposure step.
            val isoUp = ((ln(DvState.iso / 100f) / ln(2f)) / 4f).coerceIn(0f, 1f)
            gainUp = maxOf(isoUp, (evStep / 3f).coerceIn(0f, 1f))
        }

        // AWB: grey-world target, only 80 % corrected (period AWB rarely fully neutral),
        // slow lag; slight green bias indoors (low light, fluorescent/tungsten mix).
        if (m != Mode.NIGHT) {
            val gr = (g / r.coerceAtLeast(1e-4)).toFloat().coerceIn(0.7f, 1.4f)
            val gb = (g / b.coerceAtLeast(1e-4)).toFloat().coerceIn(0.7f, 1.4f)
            val tR = 1f + 0.8f * (gr - 1f)
            val tB = 1f + 0.8f * (gb - 1f)
            val tG = if (lum < 0.05f) 1.03f else 1f
            val k = 1f - exp(-dt / 1.2f)
            wb[0] += (tR - wb[0]) * k; wb[1] += (tG - wb[1]) * k; wb[2] += (tB - wb[2]) * k
        }
    }

    private fun grabPhoto(m: Mode) {
        val fin = fFinal ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fin.fb)
        val buf = ByteBuffer.allocateDirect(m.w * m.h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, m.w, m.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val bmp = Bitmap.createBitmap(m.w, m.h, Bitmap.Config.ARGB_8888)
        buf.position(0)
        bmp.copyPixelsFromBuffer(buf)
        cb.onPhoto(bmp)
    }

    /* ---------------- encoder surface (GL thread) ---------------- */

    fun attachEncoder(r: Recorder) {
        try {
            val dpy = EGL14.eglGetCurrentDisplay()
            val ctx = EGL14.eglGetCurrentContext()
            val id = IntArray(1)
            EGL14.eglQueryContext(dpy, ctx, EGL14.EGL_CONFIG_ID, id, 0)
            val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
            val surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], r.inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (surf == null || surf == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed")
            encSurface = surf
            recorder = r
        } catch (e: Exception) {
            Log.e(TAG, "attachEncoder", e)
            r.failed = true
        }
    }

    fun detachEncoder() {
        val r = recorder
        val s = encSurface
        recorder = null; encSurface = null
        if (r != null) {
            try { r.finishVideo() } catch (e: Exception) { Log.e(TAG, "finishVideo", e) }
        }
        if (s != null) EGL14.eglDestroySurface(EGL14.eglGetCurrentDisplay(), s)
    }

    fun releaseSurfaceTexture() { st?.release(); st = null }
}

/** EGL config with EGL_RECORDABLE_ANDROID so the same context can render into MediaCodec's surface. */
val recordableConfigChooser = GLSurfaceView.EGLConfigChooser { egl, display ->
    val recordable = 0x3142
    fun choose(attr: IntArray): javax.microedition.khronos.egl.EGLConfig? {
        val cfgs = arrayOfNulls<javax.microedition.khronos.egl.EGLConfig>(1)
        val n = IntArray(1)
        return if (egl.eglChooseConfig(display, attr, cfgs, 1, n) && n[0] > 0) cfgs[0] else null
    }
    val base = intArrayOf(EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
        EGL10.EGL_RENDERABLE_TYPE, 4)
    choose(base + intArrayOf(recordable, 1, EGL10.EGL_NONE))
        ?: choose(base + intArrayOf(EGL10.EGL_NONE))
        ?: throw IllegalArgumentException("no EGL config")
}
