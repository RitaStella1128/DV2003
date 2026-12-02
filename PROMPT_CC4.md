Task: DV2003 fidelity pass. Read COMPARISON.md (audit + rationale) and BUILD_NOTES.md first.
Implement improvements I1–I7 below. Project ~/workspace/dvcam2003, build via env.sh route
(documented), keep compile/target 36, minSdk 26. Do not change UI/theme/features beyond this.
Overwrite DV2003.apk, verify badging 36/36/26 + apksigner, extend BUILD_NOTES.md with a
"Fidelity pass" section stating per item: implemented / fallback behaviour / remaining gap.

I1 Input purification (CameraCtl builder, all guarded by available-capabilities checks):
NOISE_REDUCTION_MODE_OFF, EDGE_MODE_OFF, TONEMAP: prefer TONEMAP_MODE_CONTRAST_CURVE with a
linear curve (0,0)-(1,1) when supported else TONEMAP_MODE_FAST, COLOR_CORRECTION_ABERRATION_MODE_OFF,
CONTROL_SCENE_MODE_DISABLED, STATISTICS_FACE_DETECT_MODE_OFF, HOT_PIXEL_MODE_OFF.
Keep AWB DAYLIGHT lock and video-stabilisation OFF as now.

I2 True field timing (DV mode): request AE FPS range [60,60] when the camera offers a
60-upper range containing our stream size (guard: fall back to current 30 logic).
Renderer: keep a 2-slot ring of the last two Pass-B-pre-interlace frames WITH their
SurfaceTexture timestamps; compose the output frame as even lines = newer frame, odd lines =
the frame ~1/60s earlier. Output cadence stays 29.97. If 60fps is active, disable the old
"previous output frame" path for DV. WEB/NIGHT unchanged. Implementation detail is yours;
the invariant: field interval must be 1/60s when 60fps capture is live.

I3 Manual exposure drive: if MANUAL_SENSOR capability present: CONTROL_AE_MODE_OFF,
SENSOR_FRAME_DURATION = 1/60s (DV 60fps path; if 30fps fallback, 1/30... use frame duration
matching capture rate), SENSOR_EXPOSURE_TIME fixed = frame duration (1/60 or 1/30),
and the simulated AE loop drives SENSOR_SENSITIVITY instead of post gain: ISO range from
characteristics (clamp 64..3200 typical), start at the ISO whose gain ≈ current behaviour,
1/3-stop quantised steps, tau 0.45s lag, driven by the SAME 32x24 luma readback the sim AE
already computes (renderer -> callback to CameraCtl each AE tick). Post shader exposure gain
then limited to a ±1/3-stop trim. If manual unavailable OR anything throws: fall back to the
existing phone-AE + post-gain path and log it. NIGHT: exposure time = frame duration x2 is
NOT possible at fixed frame duration; instead frame duration 1/30 with exposure 1/30 (slow
shutter feel stays via existing frame blend). WEB: same manual drive at its capture rate.
AF stays as-is.

I4 Intra-only DV encoding: Recorder for DV & NIGHT modes: KEY_I_FRAME_INTERVAL = 0,
video bitrate 15 Mbps SP / 8 Mbps LP. WEB unchanged (1s GOP, 384kbps). Add code comment:
intra independence mirrors DV25 structure; DCT basis differs (see COMPARISON.md).

I5 LP audio spec: when REC MODE = LP (and mode != WEB): AudioEngine resamples processed PCM
to 32 kHz and quantises to 12-bit (values masked to 12-bit steps) before AAC encode;
AAC becomes 32kHz stereo 64kbps. SP stays 48kHz/16bit-path/128k. WEB unchanged.

I6 LCD response (display only): in the DISPLAY present pass only, blend previous displayed
frame x0.15 under the current one (extra FBO ping-pong on display path). Encoder present
must NOT include it. Comment: LCD panel response lag; tape never saw it.

I7 Dropouts: CPU per-output-frame random: SP p=0.001, LP p=0.004 (DV/NIGHT only). On trigger,
set uniforms for the interlace/final shader: band y (random), height 2-6 px, horizontal shift
6-20 px (sign random), and luma clip to white inside band x0.7 mix. One frame only.
Comment: tape dropout / head clog event.

Priority if conflicts: I1, I3, I2, I4, I5, I6, I7. If I2 or I3 proves unstable in code,
ship the rest with the fallback and document precisely what blocked it.

Final message: per-item status, fallbacks, badging, APK size.
