Implement the Android app specified in SPEC.md (same dir). RESEARCH.md is the rationale source.

Working dir: ~/workspace/dvcam2003 (project root; app code under app/ module, standard Gradle layout).
Build env (export before gradle):
  JAVA_HOME=$HOME/workspace/dvcam2003/tools/jdk17
  ANDROID_HOME=$HOME/workspace/dvcam2003/tools/android-sdk
  ANDROID_SDK_ROOT=$ANDROID_HOME
  Gradle: ~/workspace/dvcam2003/tools/gradle-8.7/bin/gradle (use it to generate the wrapper, then ./gradlew)
SDK present: platform android-34, build-tools 34.0.0, platform-tools. local.properties: sdk.dir must point to ANDROID_HOME.

Rules:
- Follow SPEC.md exactly: architecture (Camera2+GLSurfaceView+MediaCodec grafika pattern), pipeline order, modes, OSD, controls, anti-slop constraints. Where SPEC allows approximation, choose the simpler working option and record it in BUILD_NOTES.md.
- Priority order if time/complexity conflicts: (1) builds & installs, (2) live preview with Pass A+B effects, (3) recording MP4 with effects+OSD+processed audio, (4) photo capture, (5) index/playback screens, (6) menu items. Never sacrifice (1)-(3) for (5)-(6).
- Iterate: run assembleDebug, read errors, fix, repeat until SUCCESS. Then copy APK to ~/workspace/dvcam2003/DV2003.apk and run `tools/android-sdk/build-tools/34.0.0/aapt dump badging` on it.
- Write BUILD_NOTES.md per SPEC (implemented vs approximated vs limits).
- Do not add dependencies beyond: androidx core-ktx, appcompat (only if needed), Camera2 is framework — prefer ZERO androidx camera libs. Keep the dependency list minimal to avoid resolution failures.
- No network access needed during build except Gradle plugin/dependency download from google()/mavenCentral() on first run.

Final message: build result, APK path+size, aapt badging summary, BUILD_NOTES highlights, any SPEC deviations with reasons.
