Task: DV2003 theme pass — "the phone IS a 2003 Handycam body" (base) + MiniDV cassette
motif for index/playback. Project: ~/workspace/dvcam2003. Read BUILD_NOTES.md (incl. SDK 36
section) and env.sh first; build via the documented sandbox route; keep compile/target 36,
minSdk 26, AGP 8.13.2, Gradle 8.14.3. Features, imaging pipeline, OSD content and behaviour
stay identical except where this spec changes presentation. Overwrite DV2003.apk, re-verify
badging (36/36/26) + apksigner, append a "Theme pass" section to BUILD_NOTES.md.

## A. Camera body (shooting screen)
Implement the bezel/panel rendering as ONE cached bitmap per size (drawn once, not per frame).
Materials are procedural Canvas only: flat tones + 1px bevel highlight/shadow lines + fine
low-alpha speckle for anodised metal. NO decorative gradients, NO drop shadows, NO new hues
beyond: body silver #B9BCC0 / #9EA2A7, charcoal panel #232527, engraved text #3A3D40,
existing palette (black/OSD white/REC red/amber/NIGHT green), cassette cream + ink below.

1. LCD bezel: silver frame around the 4:3 viewfinder. Top bar: engraved "DV2003" (letter-
   spaced, dark) left, "DIGITAL VIDEO CAMERA RECORDER" micro-caps centre. Bottom bar:
   silkscreen small print left "68万画素 CCD   光学10倍ズーム   NIGHTSHOT", right: speaker
   grille = 5x8 dot matrix of small dark circles. Four corner screws: circle + slot line,
   each rotated differently. Tally lamp: small circle top-right of bezel, #3A0D0D idle,
   REC red #E60012 while recording (sync with state, add slight glow = larger faint circle).
2. Left panel (hinge side): charcoal vertical band behind the mode slider; two horizontal
   hinge lines at its ends; mode labels etched (light text on charcoal, 1px darker offset).
   Mode slider thumb gets 3 grip ribs.
3. REC button: outer machined ring (concentric circles, tick marks every 30° on the ring),
   pressed state: scale 0.95 + ring highlight flips. Photo button: silver, "PHOTO" micro
   engraving under it. Zoom rocker: W/T engraved ends, tilts (rotation ±6° toward the held
   side, animate 80ms, spring back on release), centre ribbed lines.
4. Power-on sequence (once per Activity create): LCD black 300ms → backlight ramp (overlay
   black alpha 255→0 over 150ms) → OSD elements appear staggered 150ms apart (battery →
   SP/tape → STBY) → preview already live underneath. Implement with state flags in the OSD
   renderer (elements have "revealedAt" times) — no blocking of camera start.
5. MENU header: thin top band with a drawn cassette glyph (rect + 2 circles) + "MENU" text.
6. ABOUT becomes the model plate: silver sticker rect, black print:
   "DIGITAL VIDEO CAMERA RECORDER / MODEL NO. DV2003 / DC 7.2V ⎓ / SER. NO. 20020128 /
   REBUILT 2026 — TOKYO" (monospace, ruled line under title). Keep the research credit line
   under the plate in the existing style.

## B. Cassette (index + player screens)
Palette additions ONLY here: cassette smoke #22252A, label cream #F2EDDC, label red band
#D23B2E, ruled line #8FA3C8, ballpoint ink #1B2A6B.
1. Index screen = cassette seen from the label side: smoke body fills screen; top: two reel
   windows (dark circles with 6-spoke reels, cream hub) inside a trapezoid-ish window area
   (keep rects, no fancy shapes); below, the cream label: red top band with "DV2003  60"
   white bold, ruled lines across; each recording = one ruled line row: small thumbnail at
   left ON the line, date/time code in ink-blue monospace (ballpoint), duration right.
   Empty state text in ink: "まだ録画がありません" on a ruled line. Opening this screen plays
   the tape-insert sound (see 3).
2. Player screen: video area keeps existing "▶ PLAY" 3s OSD. Below it a deck strip (smoke):
   two reels that ROTATE while playing (rotation speed proportional to playback; during
   seek/FF burst spin fast 400ms), a counter "0:00:00" (OSD monospace, from player position),
   and deck buttons as flat rects with glyphs: ▶ ■ and −10s / +10s (label "REW −10" "FF +10"
   is fine). Seek shows a 300ms tracking-noise band overlay (semi-transparent white noise
   rect strip near the bottom of the video area — draw random dots on a small bitmap).
3. New synth sounds in Beeper style (PCM, no assets): tape insert on index open (low thump
   90Hz decay + click), tape eject on leaving index back to camera (reverse: click + thump,
   quieter). Respect BEEP menu setting.

## C. Launcher icon
Replace ic_launcher vector: cassette front — smoke rounded rect (small radius ok for icon),
cream label band, red stripe, two reel circles with spokes, "DV2003" text if the vector
supports it cleanly, else omit text.

## Guardrails
- No behaviour changes to recording/photo/mode/menu items. No fake shake, no date lying.
- All drawing code in a new file ThemeViews.kt (bezel view, rocker, deck strip) where sensible;
  keep MainActivity/Screens diffs minimal and coherent.
- If the power-on stagger conflicts with GL startup, simplify to bezel+OSD fade only and note it.

Final message: what was implemented per item, simplifications, badging lines, APK size.
