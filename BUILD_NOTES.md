# DV2003 — BUILD NOTES

Package `jp.rei.dv2003`, label `DV2003`, minSdk 26 / targetSdk 36 (was 34; see "SDK 36 update" at the end), Kotlin, single Activity, Views only.
Dependencies: **none** besides AGP 8.13.2 + Kotlin 1.9.24 plugins (framework Camera2 / GLES20 / MediaCodec / AudioRecord only; no androidx).

Source: `app/src/main/java/jp/rei/dv2003/`
- `MainActivity.kt` — UI wiring, permissions, rec/photo/mode logic, `CameraCtl` (Camera2)
- `Renderer.kt` — GLSurfaceView renderer, all shaders (Pass A + Pass B), AE/AWB sim, encoder EGL surface
- `Recorder.kt` — H.264 surface encoder + AAC encoder + MediaMuxer, MediaStore output
- `AudioEngine.kt` — AudioRecord → mic-chain sim → AAC feed; `Beeper` (synth PCM UI sounds)
- `OsdRenderer.kt` — `Mode`, `DvState`, OSD bitmap at mode resolution
- `Screens.kt` — hardware-style controls, MENU, tape index, player, permission rationale

## Build result
`./gradlew assembleDebug` → BUILD SUCCESSFUL (2026-11-03). APK: `DV2003.apk` (885,440 bytes, debug-signed).
`aapt dump badging`: package `jp.rei.dv2003` v1 (1.0), label `DV2003`, sdk 26 / target 34, launchable
`jp.rei.dv2003.MainActivity`, perms CAMERA / RECORD_AUDIO / VIBRATE, features camera.any, microphone, screen.landscape.
Compiler warnings: 2 deprecations only (VIBRATOR_SERVICE, FLAG_FULLSCREEN — intentional for minSdk 26).

## Build environment (sandbox-specific)
`env.sh` is sourced before Gradle. Needed because of this sandbox, not the project:
- Raw TCP (incl. localhost) is blocked → Gradle daemon/worker can't connect. Gradle runs **in the launcher JVM**
  (`--no-daemon`, `GRADLE_OPTS` == `org.gradle.jvmargs` exactly incl. `-Xms64m`, `-Dorg.gradle.internal.instrumentation.agent=false`),
  Kotlin compiler `in-process`.
- Egress proxy needs basic auth (taken from `$https_proxy` at runtime, not written to files), resolves IPv6-only
  (`-Djava.net.preferIPv6Addresses=true`), and re-signs TLS → `tools/truststore.jks` = JDK cacerts + Hatch egress CA.
- `~/.gradle/gradle.properties` contains a `systemProp.javax.net.ssl.trustStore` pointing to `tools/egress-truststore.jks`;
  env.sh overrides it on the Gradle command line (`-Djavax.net.ssl.trustStore=tools/truststore.jks`). After a VM restart,
  rebuild the truststore from `/run/hatch/egress-tls/hatch-egress-ca.pem` (single CA); importing the whole ca-bundle breaks PKIX.
- A large non-ASCII env var (`JARVIS_TRACE_CONTEXT`) is unset.
On a normal machine: `./gradlew assembleDebug` works with only `local.properties` + JAVA_HOME.

## Architecture (as specified)
Camera2 (TEMPLATE_RECORD, smallest 4:3 stream ≥720 wide) → SurfaceTexture (OES) → GLES2 on the GLSurfaceView thread →
fixed-size FBOs at the mode's native resolution → presented (a) to the display with bilinear upscale into a centred 4:3
"LCD" area on a #111 bezel and (b) while recording, to the MediaCodec input surface via a second EGLSurface on the
**same EGL context** (EGL_RECORDABLE_ANDROID config, grafika draw-twice pattern, `eglPresentationTimeANDROID`).

## Pipeline — implemented per step
| Step | Implementation | Notes |
|---|---|---|
| A optics | barrel `r(1+k r²)` normalised, k=0.08·(1−zoom); lateral CA (R/B radial, 1.5 px at corners); corner softness = mix to 4-tap tent blur by radius; vignette 0.25 (NIGHT 0.55) | blur is a 4-tap bilinear tent ≈ 3×3 (approx.) |
| B1 AE/AWB | 32×24 FBO readback every 6 processed frames; AE toward 18 % linear grey, τ=0.45 s, applied in 1/3-stop steps (with hysteresis) → pumping; AWB grey-world, 80 % correction, τ=1.2 s, gains clamped 0.7–1.4, +3 % G when dark | phone AWB fixed to DAYLIGHT (if supported) so the slow sim AWB does the colour drift; phone AE stays ON, so sim AE acts as a lagging second loop (approx.) |
| B2 tone | Rec.601 OETF, shadow crush <0.04, soft knee 0.92–0.98, hard clip 0.98; 4-tap cross unsharp ×0.35 | |
| B3 noise | per-frame hash noise (triangular ≈ gaussian, luma + weaker chroma), amp ∝ (1.25−luma), 3/255 → 18/255 with gain-up; NIGHT ×2.2; fixed-position hot pixels visible with gain-up | gain-up = max(phone ISO from CaptureResult, positive sim-AE step) |
| B4 bloom/smear | one 1/4-res FBO: R = bloom source (luma>0.9, exact 4×4 box), G = smear: full-column scan (H/2 taps, smoothstep 0.95–0.98, exp falloff); composite: bloom 5-tap vertical ×0.35, smear ×0.5 | smear kernel is an approximation of charge-transfer overflow (column scan with falloff, not a physical model) |
| B5 chroma | BT.601 YUV; chroma FBO 180×480 (DV/NIGHT: 4:1:1), WEB 80×120 (4:1:1 + vertical half = re-encode loss) + chroma posterise 32 levels; bilinear upsample, luma full-res | NIGHT is monochrome so the chroma pass is skipped |
| B6 interlace | DV: even rows current frame, odd rows previous frame (ping-pong frame FBOs). WEB: every other camera frame dropped (15 fps). NIGHT: frame hold to 15 fps + recursive blend ×0.45 (trails), green mono, crushed blacks | |
| B7 encode | real H.264 MediaCodec: DV/NIGHT 720×480 6 Mbps, WEB 320×240 384 kbps, I-frame 1 s; LP = ×0.55 bitrate + head-switching noise band (bottom 6 rows) | no fake blocks in shader. 6 Mbps vs DV25 choice is documented in `Mode` |

## OSD
Canvas bitmaps at exactly mode resolution, antialias off, monospace bold, 1 px black shadow; GL textures sampled NEAREST.
Two layers (see "OSD model" at the end): the full viewfinder OSD goes to the **display only**; the encoder gets only the
date superimpose layer (when DATE STAMP = ON). Each layer is redrawn/uploaded only when its content key changes.
Elements: ●REC (1 s blink) + mm:ss / STBY; battery outline + 4 segments from real battery %; `SP 60min`/`LP 90min`
tape remaining counting down (persisted cumulative use, wraps to a fresh tape at 0); timecode h:mm:ss:ff at mode fps;
date `PM 9:41  OCT.  3 '26` (real clock, toggle); focus bracket pulsing 1.0→1.15 while AF hunts, 1 s after; W■■■□□T bar
while zooming; NIGHTSHOT label (green); L/R 12-segment meters from real processed-mic RMS (STBY too); amber warnings.

## Audio
AudioRecord CAMCORDER 48 kHz stereo (fallback mono / 44.1 kHz) → HP 60 Hz (WIND NR: LP 6 kHz + HP 120 Hz) →
mic-borne noise added **before** AGC: hiss −52 dBFS, zoom motor 90 Hz square blips −40 dBFS / 120 ms while zooming,
REC handling thump 70 Hz −20 dBFS 80 ms → stereo-linked AGC (attack 5 ms, release 400 ms, target −18 dBFS, max +24 dB)
→ tanh soft clip above −3 dBFS → AAC LC (DV/NIGHT 48 kHz stereo 128k; WEB resampled to 22.05 kHz mono 48k, linear interp).
Beeps synthesised (REC 1568 Hz 60 ms, stop double, two-tone shutter, 2 ms menu tick); BEEP menu toggles them.

## Controls
sensorLandscape, immersive. Right: W/T rocker (accelerating 1→10× in 3.5 s, haptic detent each 1×, Camera2
SCALER_CROP_REGION clamped to device max digital zoom), silver photo button, 64 dp REC (ring + red centre).
Left: 3-detent DV/WEB/NIGHT slide switch, MENU, 再生. Volume keys = REC (in MENU: VOL+ move, VOL− execute).
Tap = AF/AE region; with MANUAL_SENSOR the lens is first driven to near limit for 250 ms (overshoot) then AF_TRIGGER_START.
Haptics REC 30 ms / stop 20-20. Mode switch while recording stops and finalises first.
MENU: OSD (submenu, see "OSD model"), REC MODE (SP/LP, STBY only), STEADY (OIS) — toggles LENS_OPTICAL_STABILIZATION only, shows N/A if
absent, EIS forced OFF; WIND NR, BEEP, ABOUT (research credit), RETURN. Black, monochrome, inverted cursor row.

## Photo / storage / index
Photo: next display frame's final Pass-B image (no OSD) via glReadPixels → 640×480 JPEG (720×480 non-square → square
pixels) + burned date stamp in CG style → Pictures/DV2003; 200 ms white flash on the display; shutter sound.
Video → MediaStore Movies/DV2003 (IS_PENDING until finalised). Tape index: black grid of MediaStore thumbnails + date
code; tap → 4:3-forced VideoView with "▶ PLAY" for 3 s.

## Deviations / approximations (honest list)
- Left column has **再生** in addition to MENU; BACK lives on the MENU / index / player screens (and system back), since
  BACK has no function on the camera screen and the index needed an entry point.
- Photo date stamp follows the DATE STAMP setting (default ON) instead of being unconditional.
- Volume-key menu operation: VOL+ = move, VOL− = execute (SPEC didn't specify the split).
- Physical-button greys (#2A2A2A body, #A8A8A8 silver) are outside the screen palette; used only on hardware-like controls.
- Corner-softness blur, smear kernel, double-loop AE (phone AE + sim AE) are approximations as noted above.
- Tap-AF reverts to continuous video AF after 6 s.
- API 26–28: files go to the app-specific external dir (`Android/data/jp.rei.dv2003/files/Movies|Pictures/DV2003`) to avoid storage permission.
- Tape counter wraps to a new 60/90 min tape when exhausted.

## Known limits / untested
- **Not run on a device** (no emulator/device here). Verified only by compilation + aapt.
- Camera orientation assumes Camera2's SurfaceTexture transform delivers the device-natural (portrait) upright image and
  rotates by display rotation in the optics shader (Camera2Basic convention). If a device differs, the image would be rotated.
- MP4 stores 720×480 with square PAR (no PAR atom via MediaCodec) → external players show 3:2; the in-app player forces 4:3.
- Zoom beyond the phone's SCALER_AVAILABLE_MAX_DIGITAL_ZOOM clamps (OSD bar still reaches 10×).
- Full-column smear scan (240 taps at 180×120) + ~9 passes at 720×480: fine on mid-range GPUs, unprofiled.
- Video PTS = System.nanoTime at render; audio PTS = sample count from first block → small A/V offset possible (≈ one audio block).
- If AudioRecord fails, recordings are video-only.

## SDK 36 update (2026-11-03)
Versions: compileSdk **36** / targetSdk **36** (Android 16), minSdk 26 unchanged, buildToolsVersion 36.0.0,
AGP **8.13.2** (latest 8.13.x), Gradle wrapper regenerated → **8.14.3**, Kotlin plugin **1.9.24 kept** (resolves and
compiles with AGP 8.13.2; no bump needed). JDK 17 unchanged. Still no library dependencies.

Code/manifest changes for targetSdk 35/36 behaviour (features, pipeline, UI, palette unchanged):
- **Predictive back** (36: `onBackPressed()` no longer called on API 33+): manifest `android:enableOnBackInvokedCallback="true"`;
  `MainActivity` registers an `OnBackInvokedCallback` only while MENU / tape index / player is open (`syncBack()` after every
  open/close) → closes the top overlay as before. With no overlay the system default back runs (= old `super.onBackPressed()`,
  now with predictive back-to-home). API 26–32 still use `onBackPressed()` with the same logic.
- **Edge-to-edge** (enforced from 35): no change needed. The app already draws full-window (LAYOUT_FULLSCREEN /
  LAYOUT_HIDE_NAVIGATION, immersive sticky) and applies no insets anywhere, so nothing is padded twice. `SHORT_EDGES` cutout
  mode becomes `ALWAYS` on 35+, which is identical in landscape (the cutout is on a short edge).
- **Android 16 large screens** (sw≥600dp ignores orientation/resizability for targetSdk 36): added the temporary opt-out
  `<property android.window.PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY = true>` so sensorLandscape behaves as before on
  tablets/foldables. Phones are unaffected. (The opt-out goes away when targeting API 37.)
- Deprecations: unchanged, still the same 2 warnings (VIBRATOR_SERVICE, FLAG_FULLSCREEN), no errors.

Build env change: Gradle 8.14.3 is stricter about running in-process, so `env.sh` was updated. GRADLE_OPTS no longer has
`--add-opens`, the instrumentation agent stays on, and `org.gradle.jvmargs` is forced on the CLI (`~/.gradle` sets -Xmx2g).
Build with `source env.sh && eval tools/gradle-8.14.3/bin/gradle assembleDebug $GFLAGS` (the installed distribution;
`./gradlew` would download 8.14.3 first).

Result: BUILD SUCCESSFUL. `DV2003.apk` 886,462 bytes, debug-signed, apksigner verify OK (v2).
badging: `compileSdkVersion='36'`, `sdkVersion:'26'`, `targetSdkVersion:'36'`. Previous API 34 APK: `DV2003-api34.apk.bak`.
Not run on a device: the back/edge-to-edge behaviour is checked by code review only.

## Theme pass (2026-11-03): "the phone IS a 2003 Handycam body" + MiniDV cassette
Versions unchanged (compile/target 36, minSdk 26, AGP 8.13.2, Gradle 8.14.3, no deps). Recording/photo/mode/menu
behaviour, pipeline and OSD content are unchanged; only presentation changed. New file `ThemeViews.kt` holds all drawing.

Palette added: body silver #B9BCC0 / #9EA2A7, charcoal #232527, engraving #3A3D40, tally idle #3A0D0D; bevel lines use
OSD white 50 % / black 35 %. Cassette screens + icon only: smoke #22252A, cream #F2EDDC, red band #D23B2E,
rule #8FA3C8, ink #1B2A6B. No gradients, no drop shadows.

**A. Camera body**
- `BodyGeom.lcd()` is the single source of the LCD rect (top bar 24 dp, bottom bar 28 dp, frame 10 dp, 136 dp kept free
  each side). `DvRenderer.viewport()` uses it when `density` > 0, so the GL picture, the bezel cut-out and tap-to-focus
  mapping agree. Effect: the LCD is smaller than before (no longer full height) and never sits under the side controls.
- `BodyView` (full screen, above the GLSurfaceView): body, charcoal hinge panel (132 dp, hinge lines at 10 %/90 % height),
  bezel with 1px bevels, recessed black LCD rim, seeded 1px speckle, engraved "DV2003" + "DIGITAL VIDEO CAMERA RECORDER",
  silkscreen "68万画素 CCD   光学10倍ズーム   NIGHTSHOT" (auto-shrinks to fit), 5×8 grille, 4 slotted screws at different
  angles. All of it is rendered **once per view size** into an ARGB bitmap with the LCD area cleared. Per frame only the
  tally lamp (#3A0D0D idle / REC red + translucent 8 dp glow while recording, set from start/stopRecording) and the
  power-on overlay are drawn.
- ModeSlider: black recessed track, etched labels (1px black offset), silver thumb with 3 grip ribs.
  RecButton: silver machined ring (4 concentric lines, ticks every 30°), pressed = scale 0.95 + bevel arcs swap.
  PhotoButton: silver + bevel + engraved "PHOTO" (view now 48×58 dp). ZoomRocker: silver, engraved W/T, 5 centre ribs,
  tilts ±6° toward the held end (80 ms linear), springs back on release (80 ms overshoot). Touch logic unchanged.
- Power-on (`PowerOn.bootMs`, set in onCreate): View overlay over the LCD, black 300 ms, then alpha 255→0 over 150 ms.
  OSD (`OsdRenderer`) reveals battery at 450 ms, SP/tape at 600 ms, STBY + everything else at 750 ms (stage is part of the
  redraw key). Camera/GL start is not blocked. If recording starts during the sequence, everything is shown. The overlay is
  display-only, and so is the OSD stagger (it is in the full OSD layer, which is never recorded; see "OSD model"). If the camera's first frame arrives after 750 ms, the user sees the fade only (the
  stagger finishes before frames arrive). This is the fallback the spec allows, and it happens on its own.
- MENU: charcoal 36 dp header band with an outline cassette glyph + "MENU". ABOUT: `ModelPlate` (silver sticker, black
  mono print, ruled title, DC symbol drawn as solid-over-dashed bars because U+2393 font coverage isn't guaranteed),
  research credit under it in the old OSD text style, placed on the right of the list. The "DV2003 1.0" text line was
  dropped (the plate carries the model).

**B. Cassette**
- Index: smoke shell; `CassetteWindow` (rect window, two 6-spoke reels with cream hubs); cream label with red band
  "DV2003  60"; ListView of `TapeRow` (44 dp ruled pitch, 4:3 thumbnail standing on the line, ballpoint-ink mono date code,
  duration right). A static `RuledLabel` draws the same lines below the rows. Empty state: "まだ録画がありません" on a line
  (replaces "NO TAPE DATA 記録なし"). Opening plays tape-insert (replaces the menu tick); leaving the index back to the camera
  plays eject.
- Player: video in a `FourThreeFrame` (the ▶ PLAY 3 s OSD is now positioned relative to the video rect); smoke deck strip
  (BACK + `DeckStrip`): reels at 180°/s while playing, 1440°/s for 400 ms after a seek, tape pack radius follows
  position; counter h:mm:ss from `VideoView.currentPosition`; keys REW −10 / ▶ / ■ (pause) / FF +10. A seek adds a 300 ms
  `TrackingNoise` band (random dots on a 160×10 bitmap, stretched, at 80–89 % of the video height). ▶ also re-shows ▶ PLAY.
- `Beeper.tapeInsert()` (90 Hz + 180 Hz thump, 45 ms decay, latch click at 110 ms) / `tapeEject()` (click then thump,
  ×0.6). Synth PCM, gated by BEEP.

**C. Icon**: `ic_launcher.xml`: smoke rounded shell, cream label with red stripe and one ruled line, dark reel window,
two reels (pack, cream hub, dark 6-spoke cuts). No text, since vector drawables can't draw text cleanly.

Moved: RecButton / PhotoButton / ZoomRocker / ModeSlider from Screens.kt to ThemeViews.kt (same APIs).
Result: BUILD SUCCESSFUL, warnings = the same 2 deprecations. `DV2003.apk` 995,824 bytes, apksigner verify OK (v2).
badging: `compileSdkVersion='36'`, `sdkVersion:'26'`, `targetSdkVersion:'36'`.
Not verified visually: no emulator/device and no layoutlib runtime here. Layout was checked numerically only
(914×411, 640×360, 800×480 dp: bezel clears the hinge panel and the right controls).

## Fidelity pass (2026-11-03): I1–I7 from COMPARISON.md
Versions unchanged (compile/target 36, minSdk 26, AGP 8.13.2, Gradle 8.14.3, no deps). UI/theme/features unchanged.
Built with the env.sh route above. BUILD SUCCESSFUL, same 2 deprecation warnings. `DV2003.apk` **1,005,398 bytes**,
apksigner verify OK (v2), badging `compileSdkVersion='36'`, `sdkVersion:'26'`, `targetSdkVersion:'36'`.
All 11 shaders compiled and linked as GLSL ES 1.00 in headless Chromium WebGL1 (SwiftShader). FS_OPTICS was tested
with `sampler2D` in place of `samplerExternalOES`, because WebGL has no external sampler. **Not run on a device**, so camera
HAL behaviour (which keys are honoured, 60 fps, manual sensor) has not been checked.
This pass replaces these rows of the earlier tables: B1 (AE), B6 (DV interlace), B7 (bitrate/GOP), and the LP audio line.

| Item | Implemented | Fallback behaviour | Remaining gap |
|---|---|---|---|
| **I1** input purification (`CameraCtl.purify`) | NR OFF, EDGE OFF, TONEMAP_MODE_CONTRAST_CURVE with linear curve (0,0)-(1,1) for R/G/B, else TONEMAP_MODE_FAST; CA correction OFF; SCENE_MODE_DISABLED; FACE_DETECT OFF; HOT_PIXEL OFF. Each key is set only if its `*_AVAILABLE_*` list contains the value. AWB DAYLIGHT and video stabilisation OFF are unchanged. With the linear curve, `DvState.linearIn` makes Pass A re-encode to γ1/2.2 (after optics, before vignette), so Pass B's pow(2.2) and the AE metering stay correct. | A key that isn't supported keeps its template default. No CONTRAST_CURVE → FAST, and Pass A skips the re-encode. | The camera delivers 8-bit YUV, so linear-light output has few code values in the shadows. After the OETF the deep-shadow steps are ≈0.017. The shadow crush and the synthetic noise mostly hide this. A HAL may still apply processing that it doesn't expose as a key. |
| **I2** true field timing | DV: `applyFps` requests [60,60] (else the 60-upper range with the highest lower bound) if `getOutputMinFrameDuration(stream) ≤ 16.7 ms`. Then `DvState.capFps = 60`. The renderer measures the real frame interval (EMA of SurfaceTexture timestamps). It is "live 60" only if capFps == 60 **and** the interval is 5–21 ms. In live 60, every new camera frame goes through Pass A→recon into the 2-slot ring `fFrame[0/1]` with its timestamp `slotTs`. Every 2nd frame, `outPass` builds the output: even rows = newer, odd rows = older slot. The 30 Hz output feeds the encoder, the LCD update and the dropout roll. The old previous-output-frame path is not used. Redraws with no new frame (UI `requestRender`) don't enter the ring. Re-applied on mode switch (`CameraCtl.applyMode`). WEB/NIGHT unchanged. | No 60-upper range, or the stream size can't do 1/60 → the 30 fps range and the old path (odd rows = previous 1/30 s frame). If 60 is requested but the camera delivers ~30, the measured interval selects the old path automatically. In live 60, a pair whose timestamp gap is outside 8–25 ms (dropped frame) is output progressive (no combing) for that one frame, so a field interval other than 1/60 is never shown. | Each field is a full progressive CMOS frame with alternate rows taken. There is no CCD field-integration (row-pair) filtering, and rolling shutter remains. Pass A–recon run at 60 Hz, which doubles the GPU load for those passes (unprofiled). Encoder PTS is still render-time `System.nanoTime`, not the field timestamp. |
| **I3** manual exposure drive | Needs MANUAL_SENSOR + exposure range + max frame duration. The session starts in phone AE. After 700 ms `enableManual()` switches to AE OFF, `SENSOR_FRAME_DURATION` = `SENSOR_EXPOSURE_TIME` = 1/60 s (DV live 60) or 1/30 s (DV 30 fallback, WEB, NIGHT; NIGHT keeps its slow-shutter feel from the existing frame blend). Start ISO = phone-AE ISO×t ÷ our t × 2^(current sim-AE step), quantised to 1/3 stop and clamped to the sensor range ∩ 64..3200. On each AE tick (~5/s, same 32×24 readback) the renderer computes target = ISO in effect × 2^(log2(0.18/lum)), lags it with τ 0.45 s, quantises to 1/3 stop with the old 0.22 hysteresis, and calls `onSensorIso` → `CameraCtl.setIso`. The request is re-issued only when the step changes. The post-shader gain is now only a ±1/3-stop trim, and it is non-zero only where the clamped ISO range can't follow. Gain-up/noise is driven by the real reported ISO. A mode switch rescales the ISO for the new shutter (1/60↔1/30) and re-seeds the renderer (`DvState.aeResetIso`). AF unchanged. | No MANUAL_SENSOR, or anything throws (enable / setIso / applyMode) → `disableManual()`: AE ON, manual keys cleared, `DvState.manualExp=false`. The renderer goes back to the old phone AE + post-gain loop with its state reset. Logged as `DV2003` "fallback". | Antibanding is effectively off under AE OFF. At 1/60 s under 50 Hz mains (eastern Japan) this gives flicker. NTSC camcorders showed the same flicker in 50 Hz regions. Tap-AE regions have no effect in manual mode (the sim AE is average-metered). The synthetic noise is still added on top of the now-real gain noise (out of scope). Metering latency: the ISO "in effect" comes from the latest CaptureResult and may lead the measured frame by 1–2 frames, which causes a small transient after a step. |
| **I4** intra-only DV encoding | DV/NIGHT: `KEY_I_FRAME_INTERVAL = 0`, 15 Mbps SP / 8 Mbps LP (`Mode.videoBps/videoBpsLp`). The code comment states that intra independence mirrors DV25 and that the DCT basis differs. WEB unchanged (1 s GOP, 384 kbps, LP ×0.55 as before). | If `configure` rejects interval 0, the encoder is reset and reconfigured with a 1 s GOP at the same bitrate (logged). | H.264 intra (4×4/8×8 integer transform, intra prediction, CABAC/CAVLC) is not the DV 8×8/2-4-8 DCT with class quantisation. The encoder's level may cap the real bitrate. MP4 PAR is unchanged (still 3:2 in external players). |
| **I5** LP audio spec | REC MODE = LP and mode ≠ WEB: `Recorder.lp12`. AudioEngine applies a 2-pole Butterworth low-pass at 14 kHz per channel, then linear-interpolation resampling to 32 kHz, stereo kept, then masks each 16-bit sample to 12-bit steps (`and 0xFFF0`). AAC is 32 kHz stereo 64 kbps. SP stays 48 kHz/16-bit path/128 kbps. WEB unchanged. | If the input is 44.1 kHz, the same path resamples from 44.1. | DV's 12-bit mode is **non-linear** (companded, ≈16-bit range). The linear mask is harsher at low levels. The resampler is linear interpolation behind a simple AA filter. The result is still lossy AAC, not PCM. |
| **I6** LCD response (display only) | The display path only gets `fLcd[0/1]` ping-pong FBOs at mode resolution: out = mix(final, previous displayed, 0.15). They update once per output frame. The display presents the lagged video and the encoder presents the clean `fFinal`. Photos also come from `fFinal`. The comment says "LCD panel response lag (tape never saw it)". | Before the first output frame, or after a mode switch, the mix is 0 (no black ghost). | The lag applies to the video only. The OSD is composited unlagged afterwards, at panel resolution, so its NEAREST staircases stay sharp. Lagging it at mode resolution would blur them. With WEB/NIGHT frame holds, the lag steps at 15 Hz. |
| **I7** dropouts | Rolled once per output frame (CPU `Random`), DV/NIGHT only: p = 0.001 SP / 0.004 LP. On a hit, `uDrop` in FS_OUT sets a band at a random row, 2–6 rows high, shifted horizontally 6–20 px (random sign), and mixed toward white ×0.7. Lasts one frame. The comment says "tape dropout / head clog event". | — | It is rendered in the shared final pass (as specified), so dropouts also show on the live LCD and can land in a photo (≤0.4 %). On hardware they only appear on tape playback. |

## OSD model (2026-11-03): display-only viewfinder info vs date superimpose
Versions unchanged (compile/target 36, minSdk 26, AGP 8.13.2, Gradle 8.14.3, no deps). Built with the env.sh route.
BUILD SUCCESSFUL, same 2 deprecation warnings. `DV2003.apk` **921,018 bytes**, apksigner verify OK (v2), badging
`compileSdkVersion='36'`, `sdkVersion:'26'`, `targetSdkVersion:'36'`. Not run on a device.

**Model.** This follows a real DV Handycam. Everything in the viewfinder/LCD (REC/STBY + elapsed time, timecode,
battery, tape remain, audio meter, zoom bar, focus frame, NIGHTSHOT/320 mode labels, amber warnings, power-on stagger)
is display-only and is never recorded. The only element that can be burned into the footage is the date/time
superimpose, and it has its own ON/OFF switch (DATE STAMP). The encoder therefore gets the clean final frame plus the
date stamp only (same position and CG style as on the LCD). It gets nothing else, whatever the other flags are set to.
Photos already worked this way (date only, drawn on the JPEG) and still follow DATE STAMP.

**Where the split happens.** The OSD is not in any pipeline FBO. `fFinal` (FS_OUT, incl. I7 dropouts) is OSD-free.
`OsdRenderer` keeps two layers of the same size, each with its own bitmap, texture and content key: `texFull` (as before) and
`texDate` (only the date, transparent elsewhere; the key is the formatted minute string, so it uploads at most once a minute
or on toggle). Both are drawn by the same `drawDate()`. `DvRenderer.present(flash, vid, osdTex)` takes the OSD texture
explicitly. The display call passes `osd.texFull` (over the I6 LCD-lagged video). The encoder call (second EGLSurface)
passes `osd.texDate` over `fFinal`. `texFull` is not referenced anywhere in the encoder branch.

**MENU > OSD** (first row of MENU, opens a submenu; the old top-level DATE STAMP row is gone): REC INDICATOR /
TIMECODE / BATTERY / TAPE REMAIN / AUDIO METER / ZOOM BAR / FOCUS FRAME / MODE LABEL control **display presence only**.
They all default to ON. DATE STAMP is the one recording-related switch. It controls video burn-in, photo burn-in and its own
display visibility, default ON. Amber warnings are not switchable. The tally lamp and the REC button are camera-body UI, not OSD,
so they keep working with REC INDICATOR OFF.

**Persistence.** SharedPreferences `dv2003`, saved on menu/submenu close, mode change and pause, and restored in `onCreate`:
`date` (same key as the old DATE STAMP), `osd_rec/osd_tc/osd_batt/osd_tape/osd_meter/osd_zoom/osd_focus/osd_mode`, `lp`
(REC MODE), `wind`, `beep`, `steady` (saved even where it shows N/A), `mode`, and the tape counter `tape` (as before).

**Player.** It plays the file's own pixels (at most the date). "▶ PLAY" is player UI and is not in the file. No OSD is added on playback.
**Older files.** Clips recorded before this change still have the full OSD burned in. There is nothing to migrate.

