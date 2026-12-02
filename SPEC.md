# TASK: DV2003 — 2000年代初頭MiniDVカムコーダ再現カメラアプリ (Android, Kotlin)

Read RESEARCH.md in this dir first. It defines WHY each effect exists. Effects must come
from simulated mechanism + pipeline ORDER, not from a generic "retro filter" overlay.

## Deliverable
- Gradle Android project in ~/workspace/dvcam2003/app/ (this dir is project root)
- `assembleDebug` succeeds with: JDK17, Android SDK 34 / build-tools 34.0.0 (in tools/android-sdk),
  Gradle 8.7 (tools/gradle-8.7). Env: JAVA_HOME=~/workspace/dvcam2003/tools/jdk17,
  ANDROID_HOME=~/workspace/dvcam2003/tools/android-sdk
  (SDK was hand-assembled from official zips: platforms/android-34, build-tools/34.0.0,
  platform-tools — verified aapt + android.jar present. ~/.gradle/gradle.properties already
  carries the egress proxy settings for dependency download.)
- Output APK copied to ~/workspace/dvcam2003/DV2003.apk
- No external network deps beyond google()/mavenCentral(). Min SDK 26, target 34.
- Single Activity, Views (no Compose — smaller, deterministic). Kotlin only.

## Architecture (fixed, do not substitute)
Camera2 -> SurfaceTexture (OES) -> OpenGL ES 2.0 renderer (GLSurfaceView, dedicated GL thread)
-> two render targets: display surface + MediaCodec input surface (shared EGL context,
grafika CameraCapture pattern). Audio: AudioRecord PCM -> software processing -> AAC
MediaCodec -> MediaMuxer (MP4). Internal render size is the MODE's native size
(720x480 etc.), displayed upscaled with bilinear, OSD rendered separately (see OSD).

## Image pipeline (order is normative)
Pass A (input FBO at mode resolution): barrel distortion (k=0.08 wide end, scales with zoom),
chromatic aberration (radial, 1.5px at corners), corner softness (mix 3x3 blur by radius),
vignette (0.25).
Pass B ( ISP + recording look, applied identically to display & encoder):
 1. Simulated AE: compute avg luma every 6 frames (glReadPixels 16x16 downsample or shader
    reduction — simple CPU readback of a 32x24 FBO is fine), exposure gain follows target with
    first-order lag (tau=0.45s) + quantised steps of 1/3 stop => visible pumping. WB gains
    follow scene avg color with slower lag (tau=1.2s), clamped, slight green bias indoors
    (approx: if avg luma low, add +3% G).
 2. Gamma Rec.601-ish curve, hard highlight clip at 0.98 with soft knee only 0.92-0.98,
    shadow crush below 0.04. Edge enhancement: unsharp via 4-tap cross, amount 0.35.
 3. CCD noise: per-frame random gaussian-ish (hash noise in shader), amplitude inversely
    proportional to luma & exposure (gain-up in dark: up to 18/255), plus sparse white-dot
    pixels in dark. Noise BEFORE steps 4-6 (so compression artifacts form around it).
 4. Bloom+smear: cheap approx — bright pass (luma>0.9) blurred vertically only (5 taps),
    added back x0.35 (bloom); smear: vertical max-stretch of pixels >0.97 downward/upward
    approximated by sampling column-wise blurred bright texture with long vertical kernel,
    add x0.5. Use one extra 1/4-res FBO for bright pass.
 5. Chroma 4:1:1 (DV/WEB modes): convert to YUV in shader; chroma sampled from texture
    downsampled horizontally to 1/4 (separate low-res chroma FBO 180x480, bilinear upsample
    on composite) => real chroma bleed on saturated edges, luma stays sharp.
 6. Interlace (DV mode): keep previous frame texture; output frame = current frame's even
    lines + previous frame's odd lines (line = mode-res rows). On display this reads as
    combing on motion. WEB/NIGHT modes are progressive (frame-drop instead).
 7. Encoder does the real DCT blocking: H.264 at mode bitrate via MediaCodec. Do NOT fake
    blocks in shader.

## Modes (hardware-like switch, not a filter list)
- DV (2001): 720x480, 29.97fps, interlaced, 4:1:1, video 6 Mbps (note: real DV is 25Mbps
  intra; 6Mbps H.264 visually approximates after our pre-degradation; document this choice
  in a code comment), audio 48kHz stereo AAC 128k with AGC sim.
- WEB (2005): 320x240, 15fps (drop every other frame), progressive, 4:2:0-equiv heavy:
  video 384 kbps H.264 (real blocking/posterisation), audio 22.05kHz mono AAC 48k, slight
  extra chroma posterise (quantise chroma to 32 levels in shader).
- NIGHT (NightShot): 720x480, effective 15fps via frame hold (Color Slow Shutter feel:
  blend current with previous frame x0.45 => trails), monochrome green IR look
  (luma -> G channel dominant, blacks crushed), noise x2.2, IR falloff vignette 0.55,
  no interlace.
Photo: shutter button captures current Pass-B frame via glReadPixels -> JPEG 640x480,
burn date stamp, save to Pictures/DV2003. With 200ms white "flash" frame + shutter sound.

## OSD (burned into recording AND shown on display; same rendering path)
- Render OSD into an Android Canvas Bitmap at exactly mode resolution (720x480 etc.),
  upload as GL texture each 250ms (or on change), composite in Pass B with nearest sampling
  => genuine pixel staircases. Font: monospace, white, 1px black shadow offset (1,1).
- Elements: top-left "●REC mm:ss" blinking 1s period (STBY when idle, green●? no: STBY text),
  top-right battery icon (real device battery %, segmented 4 bars, drawn rects) + tape
  remaining "SP 60min" counting down while recording, bottom-left timecode
  "0:00:00:00" (frames at mode fps), bottom-right date stamp when DATE=ON:
  "'03 format" NO — use current date formatted as `PM 9:41  OCT.  3 '26` style
  (12h + month abbrev + 2-digit year, Handycam superimpose style),
  centre focus bracket [ ] shown while AF hunting / 1s after tap, W/T zoom bar appears
  while zooming ( segmented bar W ■■■□□ T ), "LP"/"SP" indicator, NIGHT mode shows
  "NIGHTSHOT" text. Audio level meter: two rows of segments L/R bottom-centre, driven by
  real mic RMS during recording & standby.
- Playback/index: second screen = tape index: grid of thumbnails (from MediaStore or app
  dir scan) with date code text under each, tap -> player screen with "▶ PLAY" OSD for
  3s, VideoView. Keep it plain: black bg, text list aesthetic, no cards.

## Controls / UX (physical-body mapping — this is the design core)
Landscape-first Activity (sensorLandscape). Layout = the flipped-out LCD of a Handycam:
- Full-bleed viewfinder (4:3 area centred, black surround = LCD bezel, subtle dark grey #111).
- RIGHT edge (thumb zone): big round REC button (64dp, dark grey ring, red centre) at
  bottom-right; above it vertical ZOOM rocker: press-and-hold W (top) / T (bottom),
  zoom accelerates while held (0->10x over 3.5s), stepped detent haptics every 1x,
  beyond phone's optical range it is sensor-crop via Camera2 SCALER_CROP_REGION so
  pixelation is real. Photo button (smaller, silver) above REC.
- LEFT edge: vertical 3-position mode slider DV / WEB / NIGHT (drag or tap; detents).
  Below it MENU button + BACK.
- Tap viewfinder: set AF/AE point; bracket shows, AF hunts: implement focus as Camera2
  AF with intentional contrast-search feel = when tap occurs, run crop/focus distance sweep?
  Camera2: set AF region, and simulate hunting by first setting LENS_FOCUS_DISTANCE to
  near then letting AF trigger (CONTROL_AF_TRIGGER_START after 250ms overshoot delay).
  Keep simple but visible: bracket pulses scale 1.0->1.15->1.0 twice while AF state != FOCUSED.
- Volume keys also trigger REC start/stop (hardware feel). Haptics: REC start 30ms,
  stop double 20ms. Sounds (synthesize with AudioTrack PCM, no assets): REC start beep
  1568Hz 60ms, stop = two beeps, shutter = two-tone click, menu move = 2ms tick (optional).
- MENU overlay: full-screen black, text list with inverted (white bg black text) cursor row,
  operated by tap / volume keys: items = DATE STAMP [ON/OFF], REC MODE [SP/LP] (LP: bitrate
  x0.55 + slight vertical jitter line at frame bottom), STEADY [OFF/ON] (ON: smooth crop
  8% margin following frame-to-frame translation estimated from... too complex — implement
  as reduced micro-jitter: apply low-pass to a small random-walk offset; OFF = raw slight
  handheld drift always present? NO — do not add fake shake. STEADY toggles Camera2 OIS
  (LENS_OPTICAL_STABILIZATION) only. Label honestly.), WIND NR [ON/OFF] (audio lowpass),
  BEEP [ON/OFF], ABOUT (shows research credit line). Menu font = same OSD bitmap style
  rendered as Views with monospace + hard shadow is acceptable for menu only.

## Audio processing (PCM float, before AAC encode)
AGC: gain follows RMS with attack 5ms / release 400ms, target -18dBFS, max +24dB =>
silence pumping brings up hiss. Add hiss: white noise at -52dBFS constant (tape/mic floor).
Soft clip tanh above -3dBFS. WIND NR ON: one-pole lowpass 6kHz + highpass 120Hz;
OFF: highpass 60Hz only. Zoom motor tick: while zoom rocker held, mix 90Hz square blips
at -40dBFS every 120ms. Handling thump on REC press: 70Hz decay burst -20dBFS 80ms.

## Anti-slop rules (hard constraints)
- NO gradients, NO glassmorphism/blur cards, NO rounded-corner floating panels (radius 0
  except physical buttons: REC/photo are circles because the hardware buttons were),
  NO purple/blue accent, NO emoji, NO stock icons — all glyphs drawn as Canvas/GL rects
  or text characters (● ▶ ■).
- Palette only: #000, #111 bezel, OSD #F2F2F2, REC #E60012, amber #FFB000 (warnings),
  NIGHT green #39FF6A, menu blue is FORBIDDEN (Sony menus were monochrome).
- Every visual effect must trace to RESEARCH.md mechanism; add a code comment per shader
  step citing the mechanism (e.g. `// CCD vertical smear: charge transfer overflow`).
- No fake film grain overlay files, no LUT .cube, no "vintage" naming in UI. App name: DV2003.
  In-app language: Japanese UI labels where the originals were Japanese-market
  (撮影/再生 is fine) mixed with OSD English exactly as hardware showed (REC/STBY/SP).
- No fake camera shake. No date set in the past — stamp uses real clock (the emotion is
  in typography+placement, not lying about the date).

## Permissions & robustness
CAMERA + RECORD_AUDIO runtime perms with plain rationale dialog (text only).
Save to MediaStore Movies/DV2003 (API29+) / legacy dir below. Handle pause/resume of
GL + camera cleanly. Recording survives mode switch = forbidden: switching mode while
recording first stops & finalises the file (hardware behaved so with format switches).

## Verification (you must run)
- ./gradlew assembleDebug (with env above) — fix all errors until success.
- Install-free sanity: `aapt dump badging` on APK shows package jp.rei.dv2003, label DV2003.
- Write BUILD_NOTES.md: what was implemented per pipeline step, what was approximated
  (name them honestly: e.g. smear kernel, AE readback), known limits.
Keep the code compact but complete. Prefer one MainActivity.kt + Renderer.kt +
AudioEngine.kt + OsdRenderer.kt + Recorder.kt over many tiny files.
