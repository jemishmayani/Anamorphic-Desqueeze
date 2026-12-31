# Changelog

All notable changes to Anamorphic De-Squeeze. Newest first.

## v1.48 — 2026-12-31

### Fixed
- **A LUT or colour change on an HDR clip no longer stops the export.** Dolby Vision clips, and HLG / HDR10 clips on phones without the 10-bit route, failed every time a look was on them. They now export as HDR with the look, and the look shows live in the preview (it used to say "tap Before / After" instead).
- **Editing one photo no longer changes the others.** Photos you hadn't edited yet silently took over the squeeze, crop, LUT and colour of the one you were working on.
- **LUTs with their own input range (`DOMAIN_MIN` / `DOMAIN_MAX`, `LUT_3D_INPUT_RANGE`) give the right colours.** The range was applied to the result instead of the picture. LUT files that start with a byte order mark import too.
- **Lossless works in QuickTime for clips that carry QuickTime's own display size** (iPhone, Atomos, Final Cut): they still showed squeezed there. Clips turned on their side are also placed correctly.
- **Lossless copies of clips recorded in fragments keep playing.** The header grew by a few bytes, and the fragments' positions weren't moved along.
- **Colour labels that only the video stream carries are read.** Such BT.2020 or HLG clips were taken for ordinary BT.709, and a 10-bit export labelled them so.
- **Back goes to the previous step** (and closes Before / After) instead of leaving the app.
- **"Change clips" with a file that can't be read keeps your batch** instead of emptying it. The same clip shared twice is added once.
- **Re-encoding a format the phone can't read (ProRes on most phones) no longer ends in a file with sound and no picture** that was called done. The app says so and points to Lossless, which works.
- **Exports scaled down to fit the phone's encoder keep their shape.** They were rounded to steps of 16 pixels, which made them slightly too wide or narrow: up to about 1% on large clips, more on small ones.
- **Re-encoded clips keep every frame on Android 10.** Up to four frames just after the first were missing; on every Android version the finished file is now counted against the clip before it's saved.
- **10-bit exports wait for every picture to be finished** before the encoder may take it. On one kind of phone graphics the encoder took in old or half-drawn pictures.
- **Cancel can't crash the app any more** when it's tapped before the export has written anything (seen on Android 10).
- **A paused preview no longer stays black** until you press Play.
- **Portrait RAW photos are saved upright and stretched the right way** when they go through JPEG or PNG on phones that ignore a RAW file's own orientation.
- **A full phone is called a full phone.** The export stopped with "Muxer error"; now it says the storage is full, and stops instead of trying smaller sizes.
- **Clips with sound the phone has no decoder for (AC-3, for one) export with the picture and a note,** instead of failing with "can't decode this video".
- **HDR clips can still be saved as SDR on phones whose graphics can't read HDR frames** (Android 12 and later): the phone's decoder converts them.
- If a phone's encoder labels a kept-HDR export as normal video, the result says so.
- Lossless copies in a format your gallery doesn't list say where the file is, and can be opened and shared.
- A Lossless copy of a file that ends before it should says so.
- ProRes, MKV, TS and fragmented clips show their real frame rate, and Lossless explains why it can't take an MKV or TS file.
- Progress no longer steps backwards during a Lossless trim.
- **Trimmed Lossless copies have a steady frame rate again.** Clips with B-frames came out with uneven frame times that editors can read as a changing or wrong frame rate; every frame still showed at the right moment.
- **The live LUT preview no longer turns black on some phones' graphics.**
- RAW previews of cameras whose active area starts on an odd row or column had their colours swapped.
- A trimmed 10-bit export was one frame longer than the same trim in 8-bit.
- The format preview follows a changed orientation.

### Improved
- The preview is larger while you edit several clips, and its labels no longer overlap when it's small.
- Photos from apps that provide no thumbnail show a small picture instead of a black box.
- **Sharper de-squeezed pictures.** Re-encode, Tagged with a crop, 10-bit and photos now stretch with a four-pixel (Catmull-Rom) filter instead of blending two pixels, which keeps clearly more fine detail.

## v1.47 — 2026-12-27

### Changed
- **A more native Android look.** The app now follows Material 3 the way built-in Android apps do, instead of looking like a web page:
  - **Your phone's own font** (Roboto, or your phone maker's) and Material's text sizes, instead of the bundled Space Grotesk / Space Mono. Numbers keep equal-width digits so values don't jump around.
  - **Solid tonal colours** instead of see-through glass, the blurred clip behind everything, and the coloured glows. Ice blue stays the accent; the other accents and Wallpaper colours are still in Settings → Appearance.
  - **A standard top bar:** the title on the left and a plain Settings icon on the right. The round outlined buttons and the app-mark disc are gone from the header.
  - **The steps are Material tabs** with an underline (Clips · Frame · Look · Export, and Photos · Edit · Save), instead of a sliding pill.
  - **Tools are Material filter chips** with an icon and a name.
  - **The tool panel spans the full width** like an Android bottom sheet, with no outline.
  - **Material's standard corner sizes** on cards and the preview, and standard-height buttons.
- The app is smaller, as it no longer bundles its own fonts.

## v1.46 — 2026-12-24

### Fixed
- **Clips with PCM sound now export in 10-bit with their sound.** Many Sony, Panasonic, Fuji and Nikon clips record uncompressed (PCM) audio, which an MP4 can't hold, so v1.45 saved them in 8-bit to keep the sound. The sound is now converted to AAC while the picture stays 10-bit, and the two stay in step.
- **24-bit, 32-bit and floating-point PCM is recognised.** Android hides several kinds of PCM, so the app showed "No audio" for those clips and exported them without sound. The app now reads PCM itself.
- **A trimmed Lossless copy keeps PCM sound too**, as AAC; before, it came out silent. The picture is still copied untouched, and an untrimmed Lossless copy still keeps the original sound.
- If a clip's sound is in a format the phone doesn't know, the result says so.

### Changed
- Updated the video library (Media3) from 1.4.1 to 1.10.1.

## v1.45 — 2026-12-22

### Fixed
- **Cancel really stops the export now.** A Lossless copy or trim kept running after Cancel and still appeared in the gallery, and a new export could start alongside it. The copy stops within moments, the half-written file is removed, and the panel shows "Cancelling…" until it has. The notification's Cancel keeps the app awake until the work has stopped.
- **Your clips and edits come back after Android closes the app.** On phones short of memory, switching apps could empty the clip list and lose every trim, LUT, crop and squeeze. The session is saved as you work and restored on the next start; clips that were deleted meanwhile are skipped.
- **No more silent exports from cameras that record PCM audio** (many Sony, Panasonic and Fuji clips). The 10-bit route couldn't carry that audio and dropped it without a word; such clips now go through the route that converts the audio to AAC, and the result says so. A Lossless trim that can't keep the audio, or drops extra tracks, says so too.
- **Trim no longer crashes** on clips under a second long or with no recorded length; trimming is turned off for them with a short note.
- **Changing Settings or deleting a LUT during a batch** no longer changes clips still waiting: everything is read when you tap Export. These settings are locked while exporting, and deleting a LUT asks first.
- A clip that failed the same way every time was retried three times as if another app had interrupted it. Only real interruptions are retried now.
- The first export with a large LUT could freeze the screen; LUT loading and encoder checks run in the background.
- Running out of storage while saving no longer re-encodes the whole clip in 8-bit with a misleading "10-bit didn't work" note.
- 240 fps slow-motion clips were shrunk because the phone was asked whether it could encode them in real time; the size check no longer depends on frame rate.
- The size and time estimate on the Export step now updates when the recommended method arrives.
- The custom squeeze box no longer jumps while you type, and accepts a comma as the decimal point.
- A LUT that can't be loaded shows why instead of "Preparing the LUT…" forever.
- After an ordinary background close for memory, the app no longer says it "closed unexpectedly".
- File names no longer contain a comma (2,X) on phones set to languages that use one, and the name shown after saving matches the gallery's when it adds "(1)".
- "Change clips" asks before replacing a batch, and can add clips instead.
- "Export failed clips again" now asks for the notification permission and shows the same checks as Export.
- Photos with the same file name from different folders no longer show each other's results; PNG photos keep their EXIF on Android 10.
- LUTs written with LUT_3D_INPUT_RANGE (DaVinci Resolve) are read correctly, and broken DOMAIN values are refused with a clear message.

### Changed
- **Settings keep their scroll position** when you flip a switch.
- **Smoother previews:** HDR clips no longer flash black while you drag a colour slider; the photo editor decodes each photo once instead of on every slider move; the preview redraws less during playback.
- **Sharper 10-bit downscales** (4K to 1080p and social formats) with less shimmer on fine detail.
- **Photo saves use less memory**, scaling very large outputs to what the phone can hold (the result says when).
- Temporary files left by an interrupted export are cleaned up on the next start.
- **TalkBack:** the timeline can be scrubbed, the export list grip has its own label, remove buttons name the clip, and small controls have larger touch areas.
- Releases can no longer be published with a temporary signing key, test and lint reports are kept for every build, and builds of other branches no longer replace the downloadable APK.

## v1.44 — 2026-12-19

### Changed
- **The export list can be made taller.** While exporting (or saving photos), drag the grip at the top of the panel, or its title row, upwards to see more clips at once, up to every clip when the screen has room; drag down to make it small again. Tap to switch between small and full. The size you pick is kept for the next export, and the list follows the clip being exported. With four clips or fewer, which all fit already, nothing changes.
- **More detailed, faster scopes.** Each scope now reads a sharper copy of the picture (about 150 000 pixels instead of about 80 000, shaped like the preview) and updates about 8 times a second while playing instead of 4, while doing less work per update:
  - Waveform and RGB parade have finer levels (192 instead of 128), with faint lines every 10 IRE.
  - The vectorscope is finer (256 × 256) and shows each colour in its own hue, warm white near the centre.
  - The histogram has faint lines every 10% and edge bars that show how much of the picture is crushed (left) or clipped (right).
  - False color is drawn at a higher resolution over the picture.
  - The work is kept to about a fifth of one processor core: phones that need longer per update get fewer updates, and a paused picture isn't analysed again until it changes. The arrays and images are reused instead of being made new several times a second.

### Fixed
- **Lossless exports with a trim flooded the app with progress updates** (one per video frame, thousands a second), which could make the app stutter during the export. Only a new whole percent is passed on now.
- **Cancelling a video export could post a "Photos saved" notification** when photos had been saved earlier in the same session.
- The export notification is only updated when its percent or text changes, instead of every second.

## v1.43 — 2026-11-23

### Fixed
- **Edge crop and orientation overrides didn't show in the live preview** (since v1.39). The preview's GPU view was drawn without the crop zoom and the rotation, so a cropped or rotated clip looked uncropped or sideways in Frame and Look. The export itself was always right.
- **Preview after a retry or fallback:** a new video player could try to draw into the preview's surface before the old player had let go, which could leave the picture frozen or black. The old player is now detached first.
- **Removing a clip or photo above the selected one changed the selection** to a different item. It now stays on the item you had selected.
- **Clips shared to the app during an export** replaced the list being exported. They're now added to it instead.
- **Saving photos is kept running in the background** like video exports, with a progress notification and a "Photos saved" notification at the end. Before, Android could stop a long save (DNG previews) when you switched apps or the screen went off. Failed photos now show their reason in the list instead of just "Failed".
- **Slight squash when the phone's encoder needed a smaller size:** shrunk sizes were rounded down to multiples of 16 (e.g. 1920×1072 instead of 1920×1080). The exact size is now tried first.
- **LUT copies could get corrupted** when the thumbnail warm-up and the preview saved the same LUT at the same moment. Each now writes its own temp file, and any copy whose length isn't exactly right is ignored and rebuilt.
- **DNG previews:** black levels that repeat in a pattern are now read from the sensor's active area, as the DNG spec defines, which matters for sensors with an odd-sized masked border.

## v1.42 — 2026-11-17

### Changed
- **Normal 10-bit clips (HLG / HDR10) now export in 10-bit too.** Before, the app's own 10-bit pipeline only took 10-bit SDR clips such as D-Log. HDR clips went through a different export path that didn't reliably keep them 10-bit.
  - Now every 10-bit clip goes through the same pipeline when Keep HDR is on: D-Log, normal 10-bit SDR, and DJI's 10-bit Normal colour (HLG).
  - HDR signal values pass through unchanged, and the file is tagged with the source's HLG / HDR10 transfer and BT.2020 colours. HDR10 also gets the Main 10 HDR10 profile and its brightness metadata when the encoder supports them.
  - If the phone can't read HDR frames unaltered on the GPU, the app uses the previous HDR export instead.
  - Dolby Vision clips keep the previous path.
- The setting **"10-bit for log clips"** is renamed **"Keep 10-bit clips 10-bit"**. The export check now shows "10-bit HEVC (Main 10), kept as HLG" for HDR clips.

## v1.41 — 2026-11-09

### Fixed
- **Press-and-hold in the Look step is Before / After again:** hold the video to see it without the LUT and colour changes, and let go to see the look. This works in every Look tool (LUT, Colour, Exposure) and keeps the de-squeezed shape. v1.39–1.40 made the LUT tool's hold show the clip squeezed, which looks like nothing happened on a 1.00× clip. With no look applied, hold still shows the clip squeezed, and the Frame step's hold is unchanged.
- **The Look off / Look on toggle and "Before / After at full quality" are back in the LUT tool.** v1.39 had moved them to Colour only; they're now in both.
- **Photos:** in the LUT and Colour tools, press-and-hold shows the photo without the look. In Squeeze and Crop, it shows the photo as shot.

## v1.40 — 2026-11-09

### Fixed
- **Press-and-hold in the Colour tool now shows Before / After:** hold the video (or photo) to see it without the LUT and colour changes, and let go to see the look again. The shape stays de-squeezed, and the switch is instant on the live preview. In every other tool, press-and-hold still only shows the picture squeezed, with the look kept on.

## v1.39 — 2026-11-09

### Changed
- **New look: Ice liquid glass.** The app floats on a softly blurred, dimmed copy of the clip you're editing (Android 12+; older phones get the coloured glow alone), with ice-blue light behind it.
  - Panels, the tool sheet, the step pill, cards and buttons are translucent glass with fine light edges, so the backdrop glows through.
  - Menus and dialogs stay solid so they're easy to read.
  - Ice blue is the new default accent. Amber, Mint, Cyan, Violet, Rose, Mono and Wallpaper are still in **Settings → Appearance**, and light theme is frosted white.
- **Much smoother live preview with a LUT or colour changes.** The look is now drawn by the app's own GPU shader between the player and the screen, instead of rebuilding the video player for every change:
  - A new LUT, strength or colour setting shows at once, even while paused.
  - No black flash and no reloading the clip.
  - It also avoids the live-preview failures some phones had with D-Log footage.
  - HDR clips keep the previous path, so the phone's HDR handling stays as it was.
- **Live scrubbing:** dragging along the timeline now shows the picture under your finger, then lands on the exact frame when you let go. Before, the picture only moved when you released. The playhead also moves more smoothly while playing.
- **Press-and-hold only switches between squeezed and de-squeezed.** The look stays on, for videos and photos alike.
- **Before / After moved to the Colour tool:** Before / After switches, the full-quality comparison, and the Before / After button on the video (shown while Colour is open). The LUT tool keeps just the LUT picker and strength.

### Fixed
- **LUT thumbnails colour in almost at once.** Each LUT now has a tiny 17-point copy for the small tiles, made once in the background and saved next to it. Before, every tile loaded the full LUT (up to 3 MB each). Up to 160 tiles stay in memory.

### Added
- **Full-size de-squeezed previews inside exported DNGs.** The app now develops the RAW sensor data itself instead of relying on the phone's decoder, which only gave a small preview (often 720 px):
  - Uncompressed and lossless-JPEG DNGs, in strips or tiles.
  - Uses the camera's black/white levels, as-shot white balance and colour matrix, with a gentle tone curve.
  - The embedded preview has the DNG's crop and de-squeeze, so galleries show the real shape at full sharpness.
  - Sensors over 14 MP are developed at half resolution to fit in memory.
  - If a DNG can't be developed, the app falls back to the previous preview.

## v1.38 — 2026-11-09

### Fixed
- **Before / After for LUTs and colour:**
  - Dragging the divider counted as press-and-hold, which squeezed the picture underneath (videos) or hid the comparison (photos). Touches on the comparison now stay on it.
  - It no longer keeps showing a still from the previous clip or the previous look after you switch.
  - **Before / After at full quality** now works for colour-only looks too. A tap while the look is still being prepared is no longer ignored: it opens as soon as the look is ready.
  - If the phone can't open a second decoder to read the frame (common with 4K 10-bit), it uses the paused preview frame instead of failing.
- **The live LUT preview no longer keeps restarting on phones where it fails.** After two failures it turns off for that clip, plays the plain preview, and a badge points to **Before / After**, which still shows the look.
- **Switching to another clip with the same LUT showed it without the look** in the Look step.
- **Exports interrupted by another app** (for example a video playing in a Google Photos floating window, which takes the phone's video hardware) no longer fail or quietly drop to 8-bit or a smaller size. The clip waits a few seconds and starts again with the same settings, up to three tries. The export list shows "Retrying" meanwhile.
- When every clip fails, the summary now says "Nothing was saved" instead of "Saved to Movies/…".
- The clip details said "The same settings apply to all" even though each clip has its own settings.

### Added
- **Export the failed clips again:** after an export with failures, one button re-runs only the clips that failed.
- **Clip numbers in batches:** clips are numbered in the clip list, the clip chips, the export list (#1, #2 …), the results, the notification ("Exporting 2 of 5 · clip 4") and the crash report. Photos are numbered too.

## v1.37 — 2026-11-05

### Fixed
- **Crash when tapping Before / After on a clip with a LUT.** The app read the playback position from a background thread, which the video player doesn't allow. It now reads the position first and only grabs the frame in the background. If the frame can't be grabbed, it shows a message instead of closing.
- **Clearer crash reports when the live LUT preview fails.** Reports now include the underlying reason, not just the error type.

## v1.36 — 2026-10-18

### Changed
- **New look: Cinema Amber.** Warm, near-black "screening room" backgrounds with a projector-amber accent, in a softer, rounder layout:
  - The steps (Clips · Frame · Look · Export, and Photos · Edit · Save) are one segmented pill; the current step is a filled amber pill that glides to the next step.
  - Tools are pills: the selected tool shows its name, the others are round icon buttons. The tools sit on a rounded sheet below the preview.
  - Buttons are full pills, cards and the preview have larger rounded corners, and the Settings and Back buttons are round.
  - New typeface: **Space Grotesk**, with **Space Mono** for numbers.
  - A new amber app mark. The preview badges are smoked glass with an amber ring.
  - Amber is the new default accent. The other accents (Flare blue, Cyan, Mint, Violet, Rose, Mono, Wallpaper) are still in **Settings → Appearance**, and light theme uses warm paper tones.
- **Settings are organised into groups:** Workflow, Video quality, Colour & bit depth, Files, Appearance, This phone, Support & updates, About.
- **Smoother animations.** Switching tools crossfades and slides the panel in the tool's direction instead of snapping. Tool, step and drag-handle colours fade, and the step pill moves on a spring.

### Added
- **1.00× squeeze preset** in the suggestions. Use it for spherical clips or photos that only need a LUT, colour or crop.

### Fixed
- **LUT previews are much quicker.** LUT files are parsed about 10× faster. Each LUT is also saved in a ready-to-use binary form the first time it's used, and recently used LUTs stay in memory, so the LUT thumbnails and the preview appear almost instantly when you switch LUTs.

## v1.35 — 2026-10-17

### Changed
- **Photos have pages, like the video steps:** **Photos → Edit → Save**, with Back / Next at the bottom, instead of every tool on one long page.
  - **Edit** keeps the preview pinned on top with tool tabs for **Squeeze**, **Crop**, **LUT** and **Colour** (and the same resizable split as the video editor). A strip of thumbnails switches photos.
- **Each photo has its own settings.** Squeeze and direction, edge crop, LUT and strength, and colour are per photo, so one photo can be 1.2× and another 1.33×. Every tool has **Apply to all photos**, and new photos start with the last settings you used. The Photos and Save lists show each photo's settings.
- **Save one photo or all of them.** The Save page lists every photo with **Edit** and **Save** buttons; the bottom button saves all.

### Added
- **Progress bars like the video export:** reading photos shows "Reading photo 3 of 8" with a bar; saving shows an overall bar with percentage, a line per photo (waiting / saving / saved / failed) and **Cancel**. The preview shows a thin bar while it updates.
- **Stretch direction on the photo preview:** a dashed outline of the original shape with arrows on the stretch axis, a "De-squeezed 1.20× ↔/↕" badge, and press-and-hold changes the frame only along that axis (like the video preview). The direction buttons now read "Stretch horizontally ↔" / "Stretch vertically ↕".

## v1.34 — 2026-10-17

### Fixed
- **DNG files weren't recognised and came out as 720 × 720 (or 864 × 720) JPEG/PNG.** The app read a DNG's header by reopening the file through a system path, which Android refuses without photo permission, so it silently fell back to the small preview inside the file. It now reads the header from the file the picker opened, so DNGs show their real RAW size (e.g. "4000 × 3000 RAW") and the DNG path is used.

### Added
- **DNG (RAW) output.** **Output** now offers **DNG (RAW)**, **JPEG** and **PNG (lossless)**, and picks DNG when you add RAW files. DNG keeps the RAW data untouched: the de-squeeze is written as the DNG *DefaultScale* tag and the **edge crop as the DNG default crop** (both lossless), so Lightroom, Camera Raw and Photoshop open the file de-squeezed and cropped at full resolution. LUT and colour aren't applied to RAW (the screen says so); non-RAW photos in the batch are saved as JPEG.
- **De-squeezed preview inside exported DNGs.** The small preview galleries show is replaced with a new de-squeezed, cropped JPEG preview, so the gallery shows the right shape. It's as sharp as the phone can decode the RAW file: on phones whose decoder only returns the camera's small preview, the embedded preview is that size, de-squeezed (the result says which).
- **Before / after for photos**, like the video preview: **hold** the photo to see it as shot (the frame springs back to the original shape), and **Before / After** shows a draggable wipe between the photo with and without your LUT and colour.

### Changed
- **Smoother animations.** Screen and step changes use matched Material easing with the old screen sliding out as the new one slides in (new content fades in a moment later, so its first frame is ready), and nothing is clipped mid-transition. The photo preview keeps the current image on screen while a new one is made (no more spinner flashes while dragging sliders), and the video preview keeps the current LUT/colour while a new one is built, instead of dropping the look and rebuilding the player twice.

## v1.33 — 2026-10-17

### Fixed
- **DNG photos were turned into small, compressed JPEGs.** Android's decoder often returns only the small preview embedded in a RAW file, so a DNG could come out as e.g. 864 × 720 JPEG.
  - **DNG files now stay RAW.** Without a LUT, colour changes or crop, a DNG is copied byte for byte and its RAW image gets the DNG *DefaultScale* tag (non-square pixels), the photo equivalent of Lossless for video. Lightroom, Adobe Camera Raw and Photoshop open it de-squeezed with every bit of RAW data; the gallery and most phone apps show the built-in preview, still squeezed. The squeeze is put on the right RAW axis even for portrait (rotated) shots.
  - **With edits, DNGs are rendered**, and the Photos screen says so before you save: the RAW data isn't kept, and if the phone could only decode a small preview, the result tells you the size it got and the full RAW size.
- **Higher-quality rendered photos:** JPEG is now saved at quality 100 (was 95), and there's a new **PNG (lossless)** option under **Output**.

## v1.32 — 2026-10-17

### Fixed
- **Black bars beside vertical clips after de-squeezing.** The preview's black frame never went narrower than 9:16, so a vertical clip stretched vertically (e.g. 1:1.78 → 1:2.13) sat inside a wider box with bars on both sides. The frame now hugs the picture at any shape.
- **De-squeeze looked like it went the wrong way when comparing.** The preview fitted each shape on its own into the available height, so a vertical de-squeeze (a taller picture) was drawn *narrower* at the same height, and switching or press-and-hold looked like a horizontal squeeze. The preview is now sized for both shapes at once: a vertical de-squeeze keeps the width and grows taller, a horizontal one keeps the height and grows wider, so Squeezed ↔ De-squeezed changes the picture only along the real stretch axis. The filmstrip keeps one width while you switch.

## v1.31 — 2026-10-17

### Added
- **Anamorphic photos.** Open **De-squeeze photos** from the Clips step, or share photos to De-Squeeze from your gallery. Pick any number of JPEG, HEIC, PNG or WebP photos, then set once for the batch:
  - **Squeeze** (presets or any value 1–3×) and **direction** (stretch horizontally, or vertically for a turned adapter);
  - **Edge crop** for adapter vignetting;
  - a **LUT** from your library with its strength, and the **colour** controls.

  A live preview shows the selected photo with everything applied. **Save** writes new JPEGs (quality 95) to Pictures/AnamorphicDesqueeze; originals are untouched. Photos have no pixel-aspect tag that viewers respect, so they're always stretched to their real shape: more pixels, nothing thrown away (results above 100 MP are scaled down evenly). The camera's EXIF (make, model, lens, exposure, ISO, focal length) is copied; the date taken and GPS location are copied when **Keep recording date & location** is on, and the gallery's "date taken" is set to match.

## v1.30 — 2026-10-17

### Added
- **Colour controls** (Look step → Colour, per clip): exposure (±2 EV), contrast, saturation, temperature (cool/warm) and tint (green/magenta). They apply after the LUT, on the picture as you see it, and are baked into the same 3D cube as the LUT, so the live preview, Before / After, Re-encode, Tagged and 10-bit exports all match. Tap a value to reset it; **Reset all** and **Apply to all clips** are below the sliders. The preview badge reads e.g. "LUT 80% · Colour".
- **Edge crop for adapter vignetting** (Frame step → Crop, per clip): cuts the same share from every edge (0–15%) and scales the picture back to full size, so dark or soft corners from an anamorphic adapter disappear without changing the frame's shape. The preview zooms in to match, and Before / After stills are cropped the same way.

### Changed
- The tag method is named for all edits that need new pixels, not just a LUT: **Tagged + LUT**, **Tagged + colour**, **Tagged + crop**, or **Tagged + edits** for several. Recommendations, checks and descriptions say which edits will be baked in, and the Compatibility card lists them.
- "LUT off / LUT on" is now **Look off / Look on** and switches the LUT and colour controls together in the preview.

## v1.29 — 2026-10-17

### Added
- **Re-encoded files keep the recording date and location.** Re-encode, Tagged + LUT and trimmed Lossless exports used to be dated when you exported them, with no GPS, so galleries showed them under the export day. They now carry the original clip's recording time (shifted by the trim start, if trimmed) and its location, and the gallery's "date taken" is set to match. Untrimmed Lossless copies already kept everything, since the file is copied as is.
- **Settings → Re-encode → Keep recording date & location** (on by default) replaces the old "Preserve metadata" switch, which didn't do anything. Turn it off to leave the location out, e.g. for files you'll share; re-encoded files are then dated at export time.

## v1.28 — 2026-10-13

### Changed
- **Lossless and Tagged are one method again, named for what it does.** v1.27 added Tagged as a third choice, but Tagged and Lossless make the same kind of file (original pixel grid plus a pixel-aspect tag, shown wide by editors and VLC); the only difference is whether a LUT has to be baked in. Picking Lossless with a LUT also silently dropped the LUT. Now the Export method toggle has two choices:
  - **Lossless** when the clip has no LUT: the file is copied untouched and tagged, as before.
  - **Tagged + LUT** when the clip has a LUT: re-encoded in its own pixel grid with the LUT baked in (10-bit where possible), then tagged.
  - **Re-encode**: de-squeezed pixels that every app shows wide.

  The name, description, checks and estimates follow each clip's LUT, so with per-clip LUTs one batch can mix Lossless and Tagged + LUT clips under the same choice. A LUT at 0% strength counts as no LUT. To get an untouched original from a clip with a LUT, remove the LUT. The "LUT isn't applied in Lossless" warning is gone, because that can no longer happen.

## v1.27 — 2026-10-13

### Added
- **Tagged, a third export method.** Phone video encoders have a maximum width (4096 px on many phones), so Re-encode has to scale de-squeezed 4K down, e.g. 4K at 1.2× becomes 4096 × 1920 instead of 4608 × 2160. **Tagged** re-encodes the picture in the clip's own pixel grid (3840 × 2160 for 4K UHD), with your LUT, trim, orientation and 10-bit applied, and then adds the same pixel-aspect tag as Lossless. Nothing is scaled away, and the file is still shown de-squeezed by editors and players that read the tag (DaVinci Resolve, Premiere Pro, Final Cut Pro, VLC). Files are named `…_TAGGED.mp4`.
  - **Recommended automatically** when a clip has a LUT and Re-encode would be scaled below 95%, with Re-encode offered as the alternative "for sharing".
  - **Clear warnings:** the method description, the compatibility check and the pre-export check say that phone galleries, WhatsApp, Instagram, YouTube and other social apps may ignore the tag and show the picture squeezed, and suggest Re-encode for files you'll share.
  - **Original frame only.** Formats (16:9, 2.39:1, 9:16 …) need the picture stretched into a new frame, so they stay Re-encode only; picking a format on a Tagged clip switches it to Re-encode (with Undo), and a red notice explains any conflict.
  - Re-encode's "scaled to fit this phone's encoder" warnings now point to Tagged as the way to keep full resolution with a LUT.

## v1.26 — 2026-10-13

### Added
- **10-bit Re-encode for log footage.** 10-bit clips tagged as standard video (D-Log, D-Log M and most other log profiles) used to come out of Re-encode in 8-bit, because Android's video pipeline (Media3) only keeps 10-bit for clips tagged HDR. Re-encode now sends these clips through the app's own 10-bit pipeline:
  - the hardware decoder's 10-bit picture is read as raw YUV (so the graphics driver can't round it to 8-bit) and converted at 16-bit precision;
  - the de-squeeze stretch, rotation, format framing (fit or fill) and your LUT are applied on the GPU;
  - frames go to the phone's HEVC encoder in the **Main 10** profile; audio is copied untouched.

  It's used for HEVC exports on phones with a 10-bit HEVC encoder, and can be turned off with **10-bit for log clips** in Settings. If the phone refuses any step, that clip is exported in 8-bit as before, and the result says why. The export result says "10-bit HEVC (Main 10)" when it worked. Export checks, the Settings screen and Device limits explain which path a clip will take.

## v1.25 — 2026-10-08

### Changed
- **Each clip in a batch has its own LUT.** Picking a LUT, or changing its strength, used to change it for every clip. Now it applies only to the clip shown in the preview, the same way squeeze and trim work. Switch clips with the strip above the preview to grade another one; under each clip you can see which LUT it uses. **Apply to all** copies the current clip's LUT and strength to the whole batch. The export, the Re-encode recommendation and the Lossless warnings follow each clip's own LUT. Newly added clips start without a LUT, and deleting a LUT from the library removes it from the clips that used it.

## v1.24 — 2026-10-07

### Added
- **Resizable editor.** In the Frame and Look steps on phones, a handle sits between the preview and the tools. Drag it down for a bigger preview, or up for more room for the controls; the preview, filmstrip and toggle scale to fit. Double-tap the handle to go back to an even split. Your split is remembered.

### Fixed
- **The app still closed on "Before / After at full quality"** (and could when a LUT finished loading). v1.21 and v1.23 changed things inside the preview, but the crash kept coming from the layouts wrapped around it: the editor and the preview each used a layout that composes its content while measuring (`BoxWithConstraints`), nested two deep around the video view, and that is where Compose's `LayoutNode.insertAt` error was thrown. Both are now plain layouts that just measure and place, so the video view is no longer inside a nested measure-time composition.

## v1.23 — 2026-10-07

### Fixed
- **The app could crash on "Before / After at full quality".** Pressing it shows a spinner, hides it and slides in the comparison view, all in the same preview box, which is the same pattern that crashed when a LUT finished loading. The preview is now built from a fixed set of layers (video, false color, outline, guides, labels, hint, spinner, error, controls, scopes, compare) that are always there; only what's inside each layer comes and goes.

## v1.22 — 2026-10-07

### Fixed
- **LUT previews of vertical clips were horizontal.** The tiles in the Look step were always 16:9, so a vertical clip was cropped to a landscape strip, and the tiles didn't show the de-squeeze. Tiles now take the clip's shape as it will be exported: tall for vertical clips, wide for landscape ones, de-squeezed, and turned if you changed the clip's orientation. Very wide or very tall shapes are kept between 9:16 and 16:9 so the tiles stay a usable size.

## v1.21 — 2026-10-07

### Fixed
- **With a LUT on, the preview lost its de-squeeze.** The picture went back to its squeezed shape with black bars at the sides, while the badge still said "De-squeezed" and the dashed outline showed the wider frame. With live effects, Media3 fits each processed frame into the video view keeping the frame's own shape, and the view was already the stretched shape. The video view is now laid out at the squeezed shape and stretched on screen, so the LUT preview is de-squeezed like the normal one, including press-and-hold and the Squeezed / De-squeezed toggle. The LUT preview also keeps the clip's own proportions (it used to be forced to the displayed shape).
- **Another crash when applying a LUT.** The crash happens inside Jetpack Compose's layout code (the same `LayoutNode.insertAt` error). Compose is updated from 1.7.0 to 1.7.6, which includes fixes in that area.

## v1.20 — 2026-10-07

### Fixed
- **The app could crash right after a LUT finished loading** (`ArrayIndexOutOfBoundsException` in `LayoutNode.insertAt`). When the LUT was ready, the preview rebuilt its video player, swapped its video view and added the "LUT 100%" badge, while the loading message disappeared, all in the same frame. Several preview overlays also added or removed themselves depending on their state. That combination could leave the screen's layout tree inconsistent. Now the preview keeps one video view for its whole life and just moves the player onto it. The guides, stretch outline and scope overlays always stay in place (drawing nothing when off), and the step bar and clip list no longer return early part-way through.
- **Importing several LUTs in quick succession could overwrite one with another,** because two imports in the same millisecond got the same internal id. Ids are now always unique.

### Added
- **LUT previews in the Look step.** The LUT list is now a strip of small tiles, each showing your current clip through that LUT, so you can see what a LUT does before picking it. **No LUT** shows the original frame, the selected tile has a check mark, and the strip scrolls to the LUT you just picked or imported. Previews are made in the background and cached. **Manage** opens the LUT library, and Back returns you to Look.
- **Batch LUT import.** Select several `.cube` files at once, from the **Import .cube files** tile in Look or from the LUT library. Every file is checked; LUTs already in your library (same data, even under a different name or title) are skipped. A one-line summary says what happened, e.g. "Imported 3 LUTs. Skipped “Rec709”: already in your library." If you import exactly one new LUT, it's selected straight away.

### Changed
- The LUT status line under the picker (importing, preparing the preview, import result) now uses one fixed spot, so the controls below it no longer jump.

## v1.19 — 2026-10-05

### Fixed
- **Switching clips in a batch kept the previous clip's playhead.** If clip 1 was playing at 0:10, choosing clip 2 started it at 0:10 too, because the remembered playhead didn't record which clip it belonged to. A newly selected clip now starts from its beginning, or from its trim start if it's trimmed. Moving between the Frame and Look steps on the same clip still continues where you were.
- **Press-and-hold showed the original, but the controls still said "De-squeezed".** While you hold the preview, the Squeezed / De-squeezed toggle now switches to **Squeezed (holding)** and the badge on the video reads **Squeezed (holding)**; both return when you let go. The badge also says **Squeezed** instead of "Original" when the toggle is set to Squeezed, so the labels always match.

## v1.18 — 2026-10-05

### Fixed
- **Rotated + stretched Lossless exports showed the wrong shape in phone galleries** (e.g. 1 : 1.48 instead of 1 : 2.13). Lossless stores the rotation and the pixel stretch as two separate tags. Editors and players like Resolve and VLC apply the stretch to the pixels as recorded and then rotate, which is correct. Some galleries rotate first and then stretch, which widens the wrong side. For a clip shown turned 90° with a stretch:
  - The recommendation is now **Re-encode (rotated clip)**, which bakes the correct shape into the pixels, with Lossless offered as the "for editors" alternative.
  - The compatibility check warns in Lossless and shows the shape some galleries will display.
  - This also covers portrait phone clips, which are stored sideways and rotated by metadata.

### Changed
- **Orientation is clearer.** Its options are now **Auto / Landscape / Portrait**; they used to share the "Horizontal / Vertical" labels with Desqueeze direction, which made it easy to rotate a clip when you only meant to stretch it vertically. The panel explains that it turns the whole picture and is only needed when a clip plays sideways. Rotating a clip shows an amber notice with **Reset to Auto**.

## v1.17 — 2026-10-05

### Fixed
- **Frame step settings couldn't be reached with tall (vertical desqueeze) clips.** v1.16 let tall previews grow so the stretch was easier to see, but on phones the preview, filmstrip and toggle then filled the whole screen. The tool bar was pushed off the bottom, and its settings panel had no room and couldn't be scrolled to. The preview area now takes at most 60% of the screen height, so the tool bar and its panel always stay visible; if the preview area needs more room, it scrolls by itself. Tall previews get a smaller boost (1.3× instead of 1.5×), so they usually fit without scrolling.

## v1.16 — 2026-10-05

### Fixed
- **Exports looked as if nothing happened, so they were easily repeated.** A Lossless export of two clips takes about a second; the progress bar then disappeared and the bottom bar went straight back to "Export 2 videos", with the results far down the page. In the screen recording this led to three exports in a row (and three copies of each file). Now:
  - A **"✓ Exported 2 videos"** panel stays until you tap **Done**. It lists each clip with its output size, shows the save folder, and has **Play** to open the result.
  - Tapping Export again while an export runs does nothing.
- **Export progress went backwards and showed the wrong clip** (e.g. 91% → 75%, "Copying 1 of 2" while on clip 2). Each export started from the previous run's percentage, and late progress updates from one clip could arrive after the next had started. Progress now starts at 0 for every export, only moves forward, and ignores updates from earlier runs. The panel shows the overall percentage plus one line per clip: waiting, its own %, ✓ with size, or ✗ with the reason.
- **Orientation and desqueeze direction applied to every clip.** They're now per clip, like squeeze, format and export method, with **Use … for all clips**.
- **The stretch badge said "0.83× ↕" for a 1.20× vertical stretch** (it divided the output shape by the input shape). It now shows the real factor and axis, e.g. "1.20× ↕" or "1.33× ↔".

### Changed
- **The stretch is easy to see.** When de-squeezed, the preview shows a dashed outline of the original (squeezed) frame with arrows to the stretched edges, fading out when you switch to Squeezed or hold to compare. Tall results (e.g. vertical desqueeze) get a taller preview that hugs the picture, instead of a thin strip in a black box.
- **Smooth orientation changes.** Changing orientation used to rebuild the player (black screen and spinner); the video view is now rotated directly, so it's instant. Filmstrip, before/after still and scopes follow the same rotation.
- **More formats, in two rows.**
  - **Cinema:** Original wide, **2.39 : 1 Scope**, **2.00 : 1** and **1.85 : 1 Flat**.
  - **Social:** 16:9 (YouTube), 4:5, 9:16 and 1:1.

### Added
- **High-resolution export: a resolution per clip** for every format: **Auto, 1080p, 1440p or 4K**.
  - **Auto** shows what it means, e.g. "Auto (4K)": 4K for cinema frames and YouTube, 1080p for social apps.
  - Cinema frames use the standard widths, so 4K 2.39 is the UHD scope size 3840 × 1606, and 9:16 at 4K is 2160 × 3840.
  - Nothing is upscaled past the clip's own resolution; the panel says when that limit applies.
  - Tips: YouTube streams 4K uploads at higher quality; Instagram and TikTok show up to 1080p.

## v1.15 — 2026-10-05

### Fixed
- **A format picked for one clip applied to every clip.** The output format (16:9, 4:5, 9:16, 1:1) was one setting for the whole batch, so choosing 9:16 on clip 2 also gave clip 1 a 9:16 format. That's why a Lossless clip with no format chosen still showed "9:16 framing only applies in Re-encode" in its compatibility check and in the pre-export warning. Each clip now has its own format and Fit/Fill, like its own squeeze and export method; clips you don't touch keep their original wide frame and get no warning. **Use … for all clips** applies one format to the whole batch.

### Changed
- **Picking a format switches the clip to Re-encode.** Only Re-encode can reframe into 16:9, 4:5, 9:16 or 1:1, so choosing one on a Lossless clip now moves that clip to Re-encode, with an amber notice that says why (and that 10-bit log becomes 8-bit) and an **Undo**.
- **Lossless with a format is shown as a conflict, in red.** If a clip ends up in Lossless with a format set (for example after **Use Lossless for all**), a red card says the format can't be made in Lossless, with **Switch to Re-encode** and **Use Wide**. The compatibility check and the pre-export warning mark it with a red ✗ instead of the amber ⚠ used for advice.
- Choosing the recommendation card's **Lossless, original wide frame** alternative now also sets that clip back to Wide, as its title says.
- Clip labels in the Export step show each clip's own method and format, e.g. "Re-encode 9:16", "Lossless", or "Lossless ✗ 9:16" for a conflict.

## v1.14 — 2026-10-05

### Changed
- **Sharper, more readable scopes.**
  - Frames are read at 384 px instead of 192.
  - Finer grids: the waveform has 192 × 128 cells (was 96 × 64), the parade 96 × 128 per colour (was 48 × 64), the vectorscope 192 × 192 (was 96 × 96), and the histogram 256 levels per channel (was 64), lightly smoothed.
  - Waveform, parade and vectorscope are drawn like a monitor's phosphor trace: brightness follows the log of the density, so bright, busy areas no longer wash out and sparse detail stays visible. They're rendered as images and scaled smoothly, with a crisp graticule (labelled 25/50/75/100 IRE) on top.
  - The number of columns always divides the frame width evenly, which avoids striping. A side-by-side comparison is in `docs/waveform-v1.14.png`.
- **Export formats have icons.** Wide, 16:9, 4:5, 9:16 and 1:1 are equal tiles, each icon drawn in that format's shape (play button for YouTube, photo for Feed, phone for Reels) with the platform underneath. **Fit** and **Fill** are icon tiles too: the picture inside bars, or overflowing the frame with crop marks.

### Added
- **Move the scope anywhere:** drag it over the video. A grip bar shows it can be moved, and the border brightens while dragging. Its position is kept when it changes size or you switch scopes. **Reset position** in the Exposure panel puts it back top-right; tap still toggles Small/Large.
- **Progress indicators wherever you wait:**
  - Reading clips: "Reading clip 2 of 5…" with a progress bar.
  - The preview, while it waits for a decoder, prepares or rebuffers.
  - The filmstrip, while thumbnails load.
  - The scope, while it warms up.
  - LUTs, while being read or prepared for the preview.
  - Size and time estimates.

### Fixed
- Importing a large `.cube` LUT no longer freezes the screen for a moment: it's now read in the background, both in the Look step and in Settings.

## v1.13 — 2026-10-04

### Fixed
- **"This phone can't play HEVC for preview" appearing at random** on clips and phones that play them fine. Three causes, all fixed:
  - **Two previews at once.** Moving between Frame and Look (the slide animation briefly shows both screens), switching clips, or changing a LUT or orientation setting started a new preview player before the old one had released its 4K 10-bit decoder. Phones have only a few of those, so the new one sometimes got none. Previews now take turns: a new one waits (normally a fraction of a second) until the previous one has let go before claiming a decoder.
  - **The filmstrip opened eight decoders.** Each of its eight thumbnails used its own frame reader, started at the same moment as the player, and re-ran every time you entered Frame or Look. Now one reader extracts all eight, it starts after the player, and thumbnails are cached per clip.
  - **Every error was reported as "can't play".** The message now appears only when the phone really has no decoder for the clip's codec and bit depth. A busy decoder is retried automatically (three times, waiting a little longer each time), then a **Retry** button appears with a message that the decoder is busy (another app or a running export may be using it).
- Preview errors are written to the diagnostics log, so a copied crash or diagnostics report shows exactly what the decoder said.

## v1.12 — 2026-10-04

### Changed
- **Guides have icons.** The Guides tool is now a grid of equal icon tiles instead of a scrolling row of text chips, so every option is visible and one tap away:
  - **Frame lines:** None, 1.85, 2.00, 2.20, 2.35, 2.39, 2.40 and 2.76, as two rows of four. Each icon draws that ratio's letterbox bars to scale.
  - **Overlays:** Action 93%, Title 90%, Thirds, Center, Crosshair and Mask, as two rows of three. Each icon shows what it draws. They switch on and off independently; Mask is greyed out until a frame-line ratio is picked.
- The **Guides** toolbar button gets the same small dot as the other tools when any guide is on, and long-pressing it shows which ones (e.g. "2.39 + thirds").

## v1.11 — 2026-10-04

### Fixed
- **Scopes could take over the screen and couldn't be turned off.** The scope panel sat inside the pinned preview, making it about 250 dp taller and pushing the tool panel (with the Off switch) off the screen. Scopes now float over the video instead, so the preview never changes size.

### Changed
- **Scopes overlay the video**, like on a camera monitor: a compact see-through scope in the top-right corner. **Tap** it to switch between small and large; **×** turns it off. False color colours the picture itself and shows a small label with ×.
- **Better scopes:**
  - **Histogram** in RGB: red, green and blue as soft overlapping fills, overall brightness as a white outline, grid lines at 0/25/50/75/100 IRE. It's scaled so a clipped sky or black border doesn't flatten everything else.
  - **Waveform** with IRE grid lines at 0, 25, 50, 75 and 100.
  - New **RGB parade**: red, green and blue waveforms side by side, for checking white balance.
  - New **Vectorscope** (BT.709): hue as angle, saturation as distance from the centre, 75% colour-bar targets and a skin-tone line.
  - **False color** as before, with a clearer legend.
- **Exposure panel:** a 3 × 2 grid of equal tiles (Off, Histogram, Waveform, Parade, Vector, False color), a Small / Large switch, live readings (shadows, median, highlights, clipped %, crushed %) and a one-line explanation of each scope. For log footage it reminds you that readings are of the flat picture.
- **Tool bar is icon-only:** equal square buttons spread evenly across the width. A small dot marks a tool that's been changed from its default (trim set, a scope on, orientation overridden, LUT chosen). Long-press an icon to see its name and value.
- **Theme:**
  - Backgrounds are neutral graphite instead of blue-tinted, so the footage is the most colourful thing on screen.
  - New **Accent colour** setting: Flare blue (default), Cyan, Mint, Violet, Rose, Mono, or **Wallpaper**, which follows your phone's Material You colours on Android 12+.
  - Every accent passes WCAG AA contrast (4.5:1) in both dark and light themes; light mode darkens each accent just enough.

### Added
- **Automated tests for the scopes** (7 cases): histogram statistics on a ramp, black and white frames, false-color zones, RGB histogram channels, the waveform's slope, the parade's channels, and the vectorscope's geometry (neutral at the centre, BT.709 red at 103°).

## v1.10 — 2026-10-04

### Fixed
- **False "Looks like log" on normal videos.** The app judged log from a single frame near the start (in practice usually the very first frame), so a normal video opening on a flat grey intro, a black screen or a title card could be labelled log. Log is now decided from metadata first; pixels are only a hint, taken from several frames through the clip.
- **"V-Log" detected in YouTube videos titled "vlog".** Free text such as a title or comment no longer counts as camera data; compact spellings like `vlog` / `dlog` are only accepted in structured camera fields.

### Changed
- **Gamma classification with confidence and reasons.** Each clip is now one of **Log, SDR / Rec.709, HLG, PQ / HDR10** or **Unknown**, with a confidence of **Confirmed, Likely, Possible** or **Unknown**, decided in this order:
  1. **HDR from the video track:** a Dolby Vision box, or transfer metadata PQ (ST 2084) / HLG (ARIB STD-B67). Confirmed.
  2. **Log named by the camera in a structured field** (for example a gamma metadata key or the camera's XML). Confirmed, with the profile, e.g. D-Log, D-Log M, S-Log3.
  3. **Picture analysis:** five frames spread through the clip, skipping the first max(3 s, 10%) and the last 5%. Black, near-uniform (grey/black cards, fades) and flat-graphic frames (title cards, animation, screen recordings) are excluded. At least three usable frames are needed, and 70% must look flat. The result is only ever **Possible** log, or **Likely** when backed by a hint (10-bit footage from a log-capable camera brand, or log mentioned in the file's text). Never Confirmed.
  4. Otherwise **SDR** (Likely when tagged BT.709/sRGB) or **Unknown**.
- **Why it was classified:** the clip's details show a "Why" list, e.g. *"Confirmed by transfer metadata: ARIB STD-B67 (HLG)."* or *"Heuristic pixel analysis; no log metadata found. Picture: 5 of 5 usable frames look flat like log (intro and ending excluded)."*
- **Badges:** confirmed log shows its profile in a solid badge; Likely/Possible log uses a dashed badge ("Likely log", "Possible log"), so a guess never looks like a fact. Uncertain SDR shows "SDR?"; no information shows "Gamma unknown".
- **LUT advice only for confirmed log.** The suggestion to import your camera's official log-to-Rec.709 LUT, and the "stays flat unless you add a LUT" note, appear only when log is confirmed by metadata. A LUT is never applied automatically.
- **Recommendations** treat 10-bit footage as worth keeping in Lossless whatever its gamma, but mention a log profile only when it's confirmed.
- **Frame and Look steps: pinned preview with tool tabs.** The preview stays fixed at the top, and the tools sit in a tab row underneath (Frame: Squeeze, Trim, Guides, Orientation, Exposure; Look: LUT, Exposure). Each tab shows its current value, and only the selected tool's panel scrolls, so you can change a setting and see the result without scrolling up and down. On tablets and in landscape, the preview stays on the left and the tabs sit on the right.

### Added
- **Automated tests** for gamma classification (19 cases), run on every build: normal Rec.709; Rec.709 with a grey intro; black and title-card intros; DJI D-Log and D-Log M named in metadata; a DJI 10-bit file without a profile name (Likely, never Confirmed); HLG; PQ / HDR10; Dolby Vision; a YouTube-style download titled "vlog"; a graded upload whose title mentions S-Log3; animation and screen recordings; a dark night scene; and that LUT advice appears only for confirmed log. The D-Log / D-Log M fixtures are synthetic; real DJI files checked so far don't record the profile name.

## v1.9 — 2026-10-04

### Added
- **Share to De-Squeeze.** In Google Photos, your gallery or a file manager, select one or more videos, tap **Share**, and choose **De-Squeeze**. They open straight in the Clips step; sharing more while the app is open adds them to the list.
- **Social formats** (Re-encode), in the Export step: **16:9** (YouTube, TVs; up to 3840 × 2160), **4:5** (Instagram/Facebook feed, 1080 × 1350), **9:16** (Reels, Shorts, TikTok, Stories, 1080 × 1920) and **1:1** (1080 × 1080), each with:
  - **Fit:** the whole wide picture with black bars.
  - **Fill:** cropped to fill the frame, with how much of the picture is kept.
  - A live preview of the result.

  Files get a suffix such as `_9x16`. These formats also stay within the phone's encoder limits, so 4K exports at large squeezes no longer need scaling. The recommendation switches to Re-encode for these formats and explains why.
- **Background export.** Exports keep running when you switch apps or lock the phone, with a progress notification (and **Cancel**), then a "finished" notification you can tap to return. Android asks once for permission to show notifications; exports work either way.
- **Trim before export** (Frame step): a range slider plus **Start here / End here** at the playhead, and **Reset**. Re-encode cuts exactly. **Lossless trims too**: it starts on the nearest keyframe at or before your in-point (usually under a second earlier) and still never re-encodes, so 10-bit log/HDR stays bit-identical. File names get `_TRIM`; size and time estimates use the trimmed length.
- **Exposure tools for log** (Frame and Look steps):
  - **Histogram** with the percentage of crushed (≤ 2 IRE) and clipped (≥ 98 IRE) pixels, and where the shadows, midtones and highlights sit.
  - **Waveform** in IRE.
  - **False color** with a legend: crushed, near black, mid grey, skin, bright, clipped.

  With a LUT on in the Look step, the tools show the graded picture. The math is tested against known images.
- **Tablet and landscape layout:** on tablets, foldables and phones in landscape, the preview sits beside the controls, and steps without video use two columns.

### Changed
- "Keep the app open while exporting" is no longer needed (see Background export).
- The compatibility check and pre-export warning also cover trims and social formats (for example "Filling 9:16 crops away 76% of the wide picture" for a 1.33× 4K clip).

## v1.8 — 2026-10-03

### Added
- **Per-clip squeeze factor.** Each clip in a batch keeps its own factor, for people who own several anamorphic adapters (e.g. clips 1–2 at 1.33×, clip 3 at 1.20×, clip 4 at 1.50×). The clip strip shows each clip's factor, and **Apply to all** copies one factor to every clip. New clips start with your default or the last factor you picked.
- **Double Desqueeze Protection.** When a clip is already tagged (for example 1.33×), the Frame step warns: "This video already contains a 1.33× desqueeze tag", shows what applying your factor on top would produce, and offers:
  - **Keep existing:** use the file's own factor.
  - **Replace tag:** use the factor picked in the app.
  - **Force anyway:** multiply the factors.
  The choice is per clip and is honoured by Lossless, Re-encode, the preview and the estimates.
- **Framing guides** in the preview (Frame and Look steps):
  - frame lines for 1.85, 2.00, 2.20, 2.35, 2.39, 2.40 and 2.76 : 1, with an optional mask outside
  - action safe (93%) and title safe (90%), following SMPTE ST 2046-1
  - rule of thirds, center marker and crosshair
  Guides are remembered between sessions and never crop the export.
- **Compatibility check** in the Export step, per clip: input (e.g. "4K 10-bit D-Log HEVC"), desqueeze, output size, your phone's encoder limit at that height, and a ✓ / ⚠ / ✗ result with plain explanations:
  - output will be scaled
  - 10-bit becomes 8-bit
  - this codec can't be decoded
  - the LUT is ignored in Lossless
  - an existing tag isn't resolved
  - HDR will be converted to SDR
- **Pre-export warning.** Pressing Export runs the check on every clip. If anything needs attention, a dialog lists it, with **Export anyway** or **Review**.
- **LUT strength marks** at 0%, 50% and 100% (tap to jump), a larger strength readout, and a **Before / After at full quality** button under the LUT controls (in addition to Compare on the video).

## v1.7 — 2026-10-03

### Fixed
- **"App not installed as package conflicts with an existing package."** Every build used to be signed with a new temporary key, so each update needed an uninstall. Releases are now signed with one permanent key, so future versions install straight over the old one. *Uninstall v1.6 or older one last time before installing v1.7.*
- The Frame and Look steps only showed the clip picked on the Clips step. A clip switcher now appears on Frame, Look and Export.

### Added
- **Per-clip recommendations and methods:** each clip gets its own recommendation on the Export step and is exported with its own method (Lossless or Re-encode). "Use … for all" and "Reset to recommended" buttons; estimates per clip plus totals.
- **About & support** in Settings:
  - Support the development (Buy Me a Coffee)
  - Check for updates (GitHub version)
  - What's new, Source code, Privacy, Open-source licenses
- **Default export method** setting: Recommended per clip, Always Lossless, or Always Re-encode.
- **Device diagnostics, more informative:**
  - a "What this means for you" summary: largest full-size squeeze for 4K and 1080p Re-encode, 10-bit preview, HDR re-encoding, live LUT preview
  - a phone card: chipset, Android version and security patch, CPU, memory, free storage, display resolution / refresh / HDR support, graphics version
  - speeds: your measured Re-encode and Lossless speeds, plus the manufacturer's rated 4K encode speed
  - Dolby Vision and VP9 decode checks
  - **Copy diagnostics** for support requests
- **Google Play ready:** targets Android 16 (API 36), Play's requirement for new apps and updates. Also:
  - an Android App Bundle (`-play.aab`) attached to each release
  - a Play version without network access
  - a privacy policy, store listing text, data-safety answers, a 512 px icon and a feature graphic (`docs/play/`)

### Changed
- **Settings redesigned:** an app header with version, then grouped cards with icons (Defaults, Re-encode, Output & looks, This phone, About & support). The LUT library has its own page.
- Smaller app: release builds are now shrunk with R8 (class names are kept so crash reports stay readable).
- Removed an unused permission (foreground service).
- Choosing a LUT no longer silently switches the export method; clips with a LUT are recommended for Re-encode instead.
- Build tools updated (Android Gradle Plugin 8.9, Gradle 8.11).

## v1.6 — 2026-10-03

### Added
- **Four-step flow:** Clips → Frame → Look → Export, with a step header you can tap and Back/Next buttons. Clips and choices carry across steps.
- **Vertical anamorphic support:**
  - **Orientation** (Auto / Horizontal / Vertical). Auto uses the file's rotation metadata; the others fix files with missing or wrong rotation.
  - **Desqueeze direction** (Auto / Horizontal / Vertical). Auto follows the lens's squeeze axis, so a clip rotated 90° is stretched vertically.
  - Lossless writes vertical pixel aspect (e.g. `100:133`) and, when orientation is overridden, a corrected rotation matrix, still without touching the media. Re-encode rotates and stretches on the GPU. Tested against ffmpeg: media bit-identical, and the rotation matrix matches ffmpeg's own.
- **LUT preview** in the new Look step:
  - LUT off / on while the video plays, using a lighter ~720p proxy.
  - Live strength.
  - **Compare:** a full-quality still with a draggable before/after divider. Its LUT math matches ffmpeg's to within 1 level out of 255.
- **Smart export recommendations:** a summary of the clip (camera, resolution, log/HDR, bit depth, codec, squeeze), a recommended method with the reason, and the alternative. Covers log/HDR/10-bit footage, 8-bit footage, clips with a LUT, and codecs this phone can't decode.
- **Size and time estimates** before export, labelled as estimates. They learn this phone's real speed from your exports.
- **Clip list with thumbnails:** duration, resolution, bit depth and log/HDR at a glance; add or remove clips.
- **Filmstrip timeline** under the preview: thumbnails with a playhead, tap or drag to seek, current and total time.
- **Device diagnostics** (replaces Export limits):
  - a ✓ / ⚠ / ✗ checklist of decode/encode support (HEVC, 10-bit HEVC, H.264, AV1, 10-bit encode), maximum frame width, 4K frame rate and bitrate, each explained in plain words
  - a squeeze check for 4K and 1080p at 1.33×–2.0× that says which squeezes Re-encode can make at full size
- Quality and codec can be changed directly in the Export step.

### Changed
- **Lossless** now also updates the track's display size, which some players (such as QuickTime) use to size the picture, so more apps show the de-squeezed shape.
- Choosing a LUT switches the export method to Re-encode, since only Re-encode can apply it.
- The preview keeps its position and play state when moving between the Frame and Look steps.

## v1.5 — 2026-10-03

### Added
- **Works with any camera.** The app is no longer DJI-specific. Clips from phones, action cams, gimbals, mirrorless and cinema cameras are analyzed the same way.
- **Automatic footage detection**, shown as badges with custom icons:
  - Log profiles: D-Log / D-Log M, S-Log2/3, V-Log, Canon Log 2/3, F-Log/F-Log2, N-Log, Apple Log, L-Log, I-Log, Samsung Log, GoPro Log, Z-Log2, Blackmagic Film, ARRI LogC and RED Log3G10, read from the file's metadata.
  - For cameras that don't record their log profile, a frame is checked for the flat log look and shown as "Looks like log" (marked as an estimate; dark night scenes aren't mistaken for log).
  - HDR (HLG, HDR10, Dolby Vision) or SDR; 8/10/12-bit; 4:2:0 / 4:2:2 / 4:4:4; color primaries; camera make and model; an existing pixel-aspect tag; audio format.
- **All details** panel: codec and profile, transfer and matrix tags, range, HDR metadata, pixel aspect, duration, file size and average bitrate.
- **New preview:**
  - the frame springs between squeezed and de-squeezed widths
  - press and hold to compare with the original
  - play/pause, mute and a scrub bar
  - live aspect-ratio readout and mode label
- **Custom default squeeze:** Settings → Default squeeze → "Custom value…" accepts any factor from 1.00× to 3.00×.
- Lossless mode now also tags ProRes, AV1, VP9, Dolby Vision, MPEG-4 and Motion JPEG video tracks.
- Brand mark next to the app title.

### Changed
- The clip card is redesigned with grouped badges and camera info; batch clips are listed inside it.
- Wording throughout is camera-neutral (LUT hint, export method description, Export limits).
- Re-encode decides whether to keep HDR from the detected HDR type rather than from a text label.

## v1.4 — 2026-10-03

### Fixed
- **Lossless export:** the source video's file handle could be closed twice. Android 10+ kills the app instantly when this happens, which may have caused crashes during export.
- **Re-encode export:** the preview player is now paused while exporting. Decoding a 4K 10-bit clip for preview and export at the same time could exhaust the phone's hardware decoders.
- Out-of-memory and other serious errors during export now show an error message instead of closing the app.
- Progress updates now always run on the UI thread.

### Added
- Crash reports now also cover native (system/codec-level) crashes, freezes (ANR) and low-memory kills, using Android's own exit records.
- Reports include the export steps that ran before the problem, plus device model and chipset, so issues can be fixed from one copied report.

## v1.3 — 2026-10-02

### Added
- **Lossless export method (new default).** It copies the video byte-for-byte and adds a pixel-aspect-ratio tag, like setting pixel aspect in DaVinci Resolve. It's instant, bit-identical (10-bit D-Log, audio, frame rate and metadata untouched), and has no resolution limit, so any squeeze works at full 4K.
- Export method switch: **Lossless** or **Re-encode**. The LUT section only appears in Re-encode mode.
- Lossless keeps MOV sources as `.mov`.
- Crash report dialog with **Copy report**, shown after an unexpected close.

### Fixed
- The app could freeze or crash during Re-encode export and while changing the squeeze factor. Encoder size checks were repeatedly building the phone's full codec list on the main thread; it's now read once and the checks run in the background.
- A failed save no longer leaves a broken half-written file in the gallery.

## v1.2 — 2026-10-02

### Fixed
- Re-encode export failed with "encoder can't handle this resolution" for 4K footage at larger squeezes. The app guessed a size the encoder didn't accept; it now asks the encoder itself, checking dimension alignment and the clip's frame rate.
- The result card said "Saved to Movies" even when the export failed.

### Added
- The requested bitrate is capped at the encoder's maximum.
- Automatic retries with safer settings if the encoder refuses: a smaller size, then the other codec, then a 1920-wide H.264 export.
- Errors now include technical details: the size, codec and bitrate attempted, and the phone's own error.
- Failed clips are shown in red; "Nothing was saved" when no clip succeeded.

## v1.1 — 2026-10-02

### Added
- App icon: an anamorphic oval bokeh with a horizontal lens-flare streak. Supports themed (monochrome) icons on Android 13+.
- **Export limits** screen (Settings → This phone): 10-bit HEVC decode support, widest frame, maximum squeeze for 4K and 1080p, maximum frame rate and bitrate, and the full codec list.
- The output size is shown before exporting, e.g. "3840 × 2160 becomes 4096 × 1732".

### Changed
- Redesigned interface: one-tap squeeze preset chips, an animated preview width when switching Squeezed/De-squeezed, a pinned Export button with live percentage, grouped settings, and refined dark and light themes.
- The home-screen label is shortened to "De-Squeeze".

### Fixed
- Choosing a squeeze factor and then selecting a video reset the squeeze factor to the default.
- Leaving and returning from Settings no longer loses the selected clips.

## v1.0 — 2026-10-02

### Added
- First release.
- Import MP4/MOV video (HEVC/H.264, including 4K and 10-bit HEVC).
- Squeeze presets 1.2×, 1.33×, 1.5×, 1.55×, 1.6×, 1.8×, 2.0×, plus custom.
- Squeezed / De-squeezed preview.
- Hardware-accelerated export with Media3 Transformer: HEVC preferred with H.264 fallback, four quality presets, original frame rate, and audio passthrough.
- LUT library: import, select, rename and delete `.cube` LUTs, with 0–100% strength.
- Batch export, default squeeze factor setting, output folder setting, and theme setting.
- The original file is never modified.
