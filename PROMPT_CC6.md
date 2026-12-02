Task: DV2003 — correct the OSD model to the real Handycam superimpose behaviour.
This SUPERSEDES PROMPT_CC5 (a previous run was stopped mid-implementation; its partial
edits are in the tree: SharedPreferences in MainActivity, OSD submenu rows, flag checks in
OsdRenderer — review and adapt them, do not blindly keep). Read BUILD_NOTES.md + env.sh;
build via the documented sandbox route; keep compile/target 36, minSdk 26. Overwrite
DV2003.apk, verify badging 36/36/26 + apksigner, update BUILD_NOTES.md (replace any
"OSD control" text from the partial run with the final model below).

THE MODEL (user-corrected, normative):
- On a real DV Handycam, viewfinder information (REC, timecode, battery, tape remain,
  audio meter, zoom bar, focus frame, mode labels) is DISPLAY-ONLY and is never recorded.
  The ONLY element that can be burned into the footage is the date/time superimpose,
  and it has its own ON/OFF setting.
- Therefore: the ENCODER present path must composite ONLY the date stamp (when DATE
  STAMP = ON), at its usual position/style, and NOTHING else — regardless of any other
  flag. The DISPLAY present path composites the full OSD as today.
- Photo capture already follows this (date only) — keep, governed by DATE STAMP.

IMPLEMENTATION:
1. Split the OSD composite: Renderer currently draws Pass-B final frame then composites
   the OSD texture in a shared present step used for both display and encoder. Change to:
   display present = final + full OSD texture; encoder present = final + date-only OSD
   texture. OsdRenderer produces two bitmaps/textures: full (as now) and dateOnly (only
   the date stamp element, transparent elsewhere), each uploaded only when its content
   key changes (dateOnly changes at most once per minute — cheap). If the current code
   composites OSD earlier (into fFinal), restructure minimally so encoder and display
   genuinely diverge; verify by reading your own code path end to end.
2. Keep the OSD submenu from the partial run, but its toggles now control DISPLAY
   presence only: REC INDICATOR / TIMECODE / BATTERY / TAPE REMAIN / AUDIO METER /
   ZOOM BAR / FOCUS FRAME / MODE LABEL — all display-only, defaults ON.
   DATE STAMP stays in the submenu as the single recording-related switch: it governs
   (a) burn-in on video, (b) burn-in on photo, (c) its own visibility on the display.
   Default ON (current behaviour).
3. Persistence from the partial run: keep (all menu settings incl. OSD flags, REC MODE,
   WIND NR, BEEP -> SharedPreferences, restored at launch).
4. In-app player: playing back a recorded file shows the file's own pixels (which now
   contain at most the date). The "▶ PLAY" overlay stays (it is a player UI, not part of
   the file). No change needed; do not add OSD to playback.
5. BUILD_NOTES: state the model in one paragraph (display-only vs superimpose), where the
   split happens in the render path, and that files recorded BEFORE this change still
   contain the full OSD (nothing to migrate).

Sanity checks before finishing (code-level, since no device): trace one recorded frame's
path and confirm the full-OSD texture is never bound in the encoder present; grep your
diff for accidental changes to pipeline steps I1-I7 (fidelity pass) — those must remain.

Final message: how the split was implemented, persistence status, badging, APK size.
