# DV2003

An Android camera app that recreates an early-2000s MiniDV camcorder — not with a
generic "retro filter" overlay, but by simulating the mechanisms of the original
pipeline in the original order.

Package `jp.rei.dv2003`, Kotlin, single Activity, Views only. No dependencies
beyond the Android framework (Camera2 / OpenGL ES 2.0 / MediaCodec / AudioRecord).

## How it works

```
Camera2 -> SurfaceTexture (OES) -> OpenGL ES 2.0 renderer (GLSurfaceView)
  -> two render targets: display surface + MediaCodec input surface
Audio: AudioRecord PCM -> software mic-chain simulation -> AAC
Video + audio -> MediaMuxer (MP4)
```

Rendering happens at the mode's native resolution (720×480 etc.) and is
upscaled for display, like the original hardware.

- **Pass A (optics):** barrel distortion, radial chromatic aberration, corner
  softness, vignette.
- **Pass B (ISP + recording look):** simulated auto-exposure and auto white
  balance, applied identically to the display and the encoder.
- **OSD:** rendered separately at mode resolution — REC indicator, tape
  counter, and the date/time stamp burned into the picture.
- **Sound:** UI beeps are synthesised PCM, not sampled files.

## Build

- JDK 17, Android SDK 34, Gradle 8.7
- `./gradlew assembleDebug`
- minSdk 26, targetSdk 34 (later raised to 36 — see BUILD_NOTES.md)

The hand-assembled toolchain used for the original build is not part of this
repository.

## Status

Final build confirmed on a real device on 2026-11-09. The date stamp is the
only overlay that is purely presentational; everything else comes from the
simulated pipeline.

See `SPEC.md` for the normative pipeline definition, `RESEARCH.md` for why each
effect exists, and `BUILD_NOTES.md` for the build record.
