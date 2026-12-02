Task: update the DV2003 Android project in ~/workspace/dvcam2003 to the latest Android.

Current state: compileSdk/targetSdk 34, AGP 8.5.2, Kotlin 1.9.24, Gradle wrapper 8.7, minSdk 26.
BUILD_NOTES.md documents the sandbox build workarounds — read it and env.sh first, they are mandatory in this VM.

Target state:
- compileSdk 36, targetSdk 36 (Android 16, latest stable). minSdk stays 26.
- Already installed for you: tools/android-sdk/platforms/android-36, tools/android-sdk/build-tools/36.0.0, tools/gradle-8.14.3. JDK stays tools/jdk17.
- Upgrade AGP to a version that officially supports compileSdk 36 (8.13.x) and regenerate the wrapper with gradle-8.14.3. Bump Kotlin plugin only if resolution/compat requires it (2.x preferred then).
- Handle targetSdk 35/36 behaviour changes that affect this app: enforced edge-to-edge (app is immersive fullscreen landscape; ensure no double inset handling breaks the layout), predictive-back defaults, any deprecated API warnings that become errors. Keep behaviour identical otherwise. Do NOT change features, pipeline, UI, or palette.
- Rebuild with the env.sh route until BUILD SUCCESSFUL. Overwrite ~/workspace/dvcam2003/DV2003.apk with the new debug APK.
- Verify: aapt dump badging must show targetSdkVersion:'36', compileSdkVersion:'36', sdkVersion:'26'. apksigner verify must pass.
- Append a short "SDK 36 update" section to BUILD_NOTES.md: versions chosen, any code changes made for 35/36 behaviour changes, build result.

Final message: versions, badging lines, APK size, deviations if any.
