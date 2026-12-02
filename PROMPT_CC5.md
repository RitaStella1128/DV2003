Task: DV2003 — per-element OSD control. Project ~/workspace/dvcam2003. Read BUILD_NOTES.md
and env.sh first; build via the documented sandbox route; keep compile/target 36, minSdk 26.
Overwrite DV2003.apk, verify badging 36/36/26 + apksigner, append an "OSD control" section
to BUILD_NOTES.md.

User request: every UI element visible in the recorded image must be individually
controllable. Current state: OSD is composited identically into display + recording;
DATE STAMP is the only existing toggle.

Implement:
1. New MENU item "OSD" (between REC MODE and STEADY) opening a submenu screen in the same
   monochrome list style (VOL+/VOL- + tap, RETURN at bottom, MENU header band kept).
   Submenu items, each ON/OFF, controlling BOTH the preview and the burned-in recording
   (WYSIWYG — display and recording stay identical, as now):
   - REC INDICATOR  (●REC + elapsed mm:ss / STBY text)
   - TIMECODE       (bottom-left h:mm:ss:ff)
   - BATTERY        (top-right battery icon)
   - TAPE REMAIN    (top-right "SP 58min" / LP line, incl. SP/LP label)
   - AUDIO METER    (bottom-centre L/R segment meters)
   - ZOOM BAR       (W■■■T bar shown while zooming)
   - FOCUS FRAME    ([ ] bracket incl. its hunting pulse)
   - MODE LABEL     (NIGHTSHOT text and other mode/warning labels drawn by OsdRenderer,
                     e.g. LP head-switch related text if any; NOT the amber low-battery
                     warning — warnings always show)
   - DATE STAMP     (moved here; same setting object as before — remove the old top-level
                     DATE STAMP row so there is exactly one place for it)
   Defaults: all ON, except DATE STAMP keeps its current default (ON) — i.e. out-of-box
   behaviour is unchanged from today.
2. OsdRenderer must consult these flags per element when drawing (single source: a settings
   object passed in, no duplicated logic between display/encoder — there is only one
   composite path, keep it that way). Photo capture keeps current behaviour (no OSD except
   date stamp, governed by the DATE STAMP flag).
3. Persistence: save ALL menu settings (the 9 OSD flags + REC MODE + WIND NR + BEEP) to
   SharedPreferences and restore on launch. Tape-remaining cumulative counter already
   persists — keep as is. STEADY is N/A on many devices; persist the choice anyway.
4. Tally lamp on the bezel and the REC button state are hardware UI, NOT OSD: they keep
   working even if REC INDICATOR is OFF (that is what a tally lamp is for). Note this in
   the BUILD_NOTES section.
5. No other behaviour changes. Menu list must fit the screen: main menu now has
   OSD/REC MODE/STEADY/WIND NR/BEEP/ABOUT/RETURN (7 rows) — fine; submenu has 10 rows —
   reduce row text size slightly in the submenu only if needed to fit 800x480dp landscape,
   keep the same font style.

Final message: implementation summary, persistence confirmation, badging, APK size.
