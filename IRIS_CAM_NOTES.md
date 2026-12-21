# Iris Cam — source update notes

This project is an in-progress source update. It is not represented as a device-tested release.

## Changes in this update

- Kept the app ID as `com.iris.cam` and the visible app name as **Iris Cam**.
- Strengthened the Material 3 dark theme (amber accent, surface palette, Material alert dialogs) and updated camera chips/readouts to use a more consistent rounded surface treatment.
- Kept stabilization as one ON/OFF control. When enabled, Camera2 is asked for OIS and EIS together; each request is capability-checked by the camera controller. No custom 4K-to-1080p stabilization render is requested.
- Removed hard-coded camera ID assumptions from camera enumeration. Camera IDs now come from `CameraManager`, logical multi-camera devices are preferred, and labels are derived from lens metadata.
- Added a 60 fps lens compatibility check. When a selected camera cannot provide 60 fps, the app tries a compatible back-facing camera before falling back to 30 fps.
- Added a 480p preview option (alongside 720p and 1080p); recording resolution remains independent.
- Restricted 12.6 MP upscaling to detected auxiliary focal lengths. Main-camera captures are not upscaled.
- Added a selectable 2-frame or 3-frame HDR fusion bracket. The 2-frame path aligns two exposures and blends highlight/shadow regions; the 3-frame path uses the existing three-exposure fusion algorithm.
- Kept native Ultra HDR (`JPEG_R`) as a separate Camera2 capture mode. Multi-frame fusion currently produces a standard JPEG; selecting multi-frame HDR automatically switches to Phone JPEG so bracket frames are not silently discarded.
- Kept **Black and White**, added an independent highlight-selective **Glow filter**, and added a cool **Blue cinematic photo filter**. All are saved-photo filters with persistent toggles; Blue is a colour grade, not depth-based background blur. Glow applies a soft, highlight-oriented bloom to the saved JPEG without changing the live preview or the existing Golden Hour / Dream Glow looks.
- Improved laptop monitor capture to produce up to 1080p (falling back to 720p when the selected preview is smaller) at a 30 fps target, moved bitmap capture/compression off the UI thread, reused the working bitmap, and reduced per-frame copying. Resolution and frame rate are best-effort and depend on the phone and connection.
- While laptop monitoring is active in video mode, the phone requests its flat camera tone curve; the previous flat setting is restored when monitoring stops. LUT application remains on the laptop.
- Laptop monitoring is Wi-Fi-only. The app advertises only a `wlan*` IPv4 address and provides a browser URL plus PIN; USB/ADB reverse monitoring and its in-app instructions have been removed. When a pixel filter is enabled, the app switches from native Ultra HDR JPEG_R to standard JPEG so the filter is rendered rather than silently skipped; native gain-map files remain untouched when filters are off.
- Expanded laptop `.cube` parsing to accept standard 3D LUTs and 1D-only LUTs, and added shader/program error reporting. The laptop applies the LUT locally in WebGL; the phone does not apply it to the monitoring stream.
- Kept the laptop REC/CAPTURE control and the focus, zoom and exposure controls with their A/B marks and timed racks.
- Added a searchable in-app Settings Guide under TOOLS, with grouped explanations of capture, exposure, focus, zoom/racking, image formats, looks, preview overlays, video and utilities.
- Reworked the on-screen exposure readout into AUTO/MANUAL, ISO and shutter values. AUTO shows live values without editing; MANUAL exposes ISO and shutter editing. The three readouts stack vertically in portrait and sit horizontally in landscape.
- Added a small purple dot to identify whether the shared A/B rack currently targets ZOOM or EXPOSURE.
- Made zoom and exposure slider widths adapt to available screen width while retaining density-independent minimum and maximum sizes.
- Photos and videos are published through Android MediaStore under `Pictures/Iris Cam` and `Movies/Iris Cam`, with `IS_PENDING` cleared after writing. This makes the local folders available to media providers such as Google Photos; cloud backup remains controlled by the user's Google Photos settings.
- Removed the obsolete Good Take flagging/renaming/favourite-marking backend.
- Monitoring is stopped from the app when it leaves the foreground. The monitor server now recreates its worker pool on restart, so opening the monitor again after stopping it does not reuse a shut-down executor.

## Important limitations still requiring implementation or device validation

- The monitor transport is still MJPEG, not the planned hardware H.264/WebCodecs pipeline. Up to 1080p/30 is a target, not a guaranteed measured rate; it falls back to 720p when the chosen preview is smaller. Monitoring is intentionally Wi-Fi-only.
- Native JPEG_R files preserve the camera-generated Ultra HDR gain map. The app now opens still photos in an in-app full-screen viewer using Android ImageDecoder and reports when a JPEG_R gain map is present; actual HDR highlight rendering still depends on Android version, HWUI, display capability, and system HDR settings.
- Multi-frame HDR fusion outputs standard JPEG, not a newly-authored Ultra HDR gain-map JPEG. The two-frame fusion is an exposure-fusion implementation, not a full GCam HDR+ pipeline.
- A true depth-aware portrait blur, video VHS/Glow effects, and a dedicated H.264/WebCodecs monitor transport remain outstanding. The in-app photo viewer now uses ImageDecoder and detects native JPEG_R gain maps. A lifecycle pass now adds terminal CameraController release, shuts down Activity worker executors on destruction, and unregisters the thermal listener; broader crash and device testing remains outstanding. The Blue cinematic filter is a colour grade only and does not simulate portrait depth. The new Glow toggle is a saved-photo filter, not a live video effect. Golden Hour and Dream Glow are already available as photo looks; they are not depth-aware portrait effects. The linked zoom/focus A/B rack for Dolly Zoom is already implemented.
- Camera mode/orientation crash fixes, physical lens switching, the 0.5x–7x zoom endpoints, runtime camera recovery, and the new adaptive 1080p monitor path require physical testing across the target phone and other devices. GitHub Actions has successfully compiled the Android debug APK for the previous lifecycle update. Physical camera and media-provider behaviour still requires testing on the Edge 50 Neo and another Android device.

## Build

The GitHub Actions workflow builds `:app:assembleDebug` using JDK 17 and Gradle 8.7. The latest lifecycle, audio-teardown and Good Take cleanup changes compile successfully in run #75. The project still requires physical-device validation on the Edge 50 Neo and another Android device.

## Additions (latest changes)

- **Layout defaults**: `defaultTargets()` in `MainActivity` positions every panel from the reference portrait and
  landscape screenshots (layout schema 4 resets saved layouts once). Panels you move yourself are saved and win.
- **1.4x button** replaces the 2x chip (TOOLS > "1.4x button" turns it off, which brings the 2x chip back). Tap: 1.4x
  crop and, in photo mode, Portrait 80% + Bokeh enhancement 60%; tap again restores the previous values.
- **Looks**: Sony S-Cinetone / Panasonic / Nikon are unchanged. Added "Cinema LUT" Natural / Rich / Soft (ids 33-35,
  generated 3D LUTs in `CineLut.kt`) and an imported .cube option (id 32, LOOKS > Import .cube LUT).
- **Image menu**: "Edge enhancement" (Off / Standard / High; video default Off as before, photo default Standard) and
  "Sensor output (no processing)": no looks, contrast, RGB trim, flat profile, noise reduction, edge enhancement, EIS
  or chromatic-aberration correction, sRGB tone curve; Portrait and Bokeh enhancement stay on.
- **Red chroma cut removed** everywhere (looks, recorder shader, preview).
- **Natural is untouched**: config v16 drops the hidden 10% default video/photo contrast that forced the GL renderer.
- **GPU preview** (`PreviewRenderer.kt`): look, Sobel focus peaking and false colour in the shader; falls back to the
  old CPU paths for >60 fps sessions or if EGL setup fails.
- Not compiled in the authoring environment: build with the GitHub Actions workflow and fix any small errors.

## Latest additions

- **Portrait video** (Image > Portrait video): ML Kit Selfie Segmentation (`PortraitVideoSegmenter.kt`) looks at a
  256x256 picture of the recorded framing about 8 times a second; the recorder shader (`CropRenderer`) blurs the
  background lightly using a smoothed person mask. 1080p and below, 30 fps or less; applied to the recording only.
- **Resolutions**: 1080p is the minimum; 4K, 3K (3072x1728), 1440p and 1080p are offered. A size the camera does not
  list is rendered by the GPU from the next larger camera size (`Config.outH`, `CameraController.outSize()`).
- **Photo size** list also offers 2.07 MP (1920x1080) next to the 6 MP+ sizes.
- **Sensor output** is a tick-box panel (Image > Sensor output): stabilization and noise reduction are kept unless ticked.
- **Stabilization** has an "OIS only" option (value 3).
- **Portrait photo blur** runs to 200% (radius keeps growing past 100%); the 1.4x button sets Portrait 100% / Bokeh 60%.
- **Exposure** defaults to Auto (config v17 resets a saved Smart once); the flash chip shows N/A outside Auto.
- **Long menus** (Looks) open as a scrollable list.
- The GPU preview now draws into an upright-shaped buffer (width/height swapped) so the TextureView transform is right,
  and the look is re-applied whenever the preview switches between the GPU renderer and the plain preview (prevents the
  look being applied twice after a resolution change).

## Portrait video update

- Segmentation rate is 6 masks per second, analysed by a pool of two workers (`PortraitVideoSegmenter`). People mode =
  Selfie Segmentation (fast); "Also detect objects and pets" = Subject Segmentation (heavier). Default blur 15%.
- The blur is computed once per frame in a half-resolution pre-pass (6 / 8 / 12 taps by blur amount) and the main pass
  does a single lookup.
- Turning portrait video on switches to 1080p 30 fps and records without a look; the preview shows no look either.
- GPU preview draws into the surface's current size every frame (the TextureView resizes it on layout).
- Fixed: saved look ids 32-35 (imported LUT and Cinema LUT looks) were reset to Sony at app start.
- Sensor output and Portrait video dialogs use custom views (a dialog message hides list items); the Looks dialog scrolls.

## Eye autofocus, portrait video peaking, fixes (latest)

- **Build fix**: `PreviewGrade.setLut()` clashed with the generated setter of `var lut` (JVM signature clash); the method is
  now `useLut()`. Mask helpers are `publishMask()`/`clearMask()` for the same reason.
- **Eye autofocus** replaces face-box autofocus (TOOLS > Eye autofocus): `EyeTracker.kt` runs ML Kit Face Detection (bundled model, works offline) on a
  small copy of the preview (about 5 times a second), picks the eye nearer the camera, draws a small green box
  (`EyeBoxView`) and points AF at it (`CameraController.setEyeFocus()`). The focus slider follows the live AF distance
  as before. Paused while focus is manual or tapped.
- **Portrait video**: segmentation runs only while recording, or in standby only when PEAK is on (peaking preview). With PEAK on,
  the preview shows sharp edges only where the picture stays unblurred plus a yellow line along the cut-out edge. The mask is
  stored in upright camera-frame coordinates (`vUp`), shared by the recorder and the preview. Up to 1440p at 30 fps, or 1080p at
  60 fps with stabilization and noise reduction off. Turning it on switches looks off and restores the previous look afterwards.
- **Looks**: default Natural; the last look is saved immediately and remembered (the saved id was previously clamped to 31).
- **Sensor output**: tapping the item toggles it; "Sensor output settings" has the two tick boxes.
- Readouts panel is scaled to 68% so it stays clear of the AF button.
- GPU preview puts its surface back to the camera-frame size when the TextureView resizes it.

## Eye autofocus for animals, menus

- `EyeTracker`: people first (face landmarks -> nearer eye). With no face and "Eye autofocus for animals" on (TOOLS), ML Kit
  Image Labeling (about twice a second) checks for an animal and ML Kit Object Detection finds the main object; AF aims at the
  upper part of it (head area). ML Kit has no animal-eye model, so this is approximate. A real animal-eye TFLite model could
  replace `findAnimal()`.
- No face or animal for about 0.6 s -> the AF region is cleared and normal continuous AF resumes.
- The green box glides to each new position (`EyeBoxView`).
- Menus with more than 8 items (Image, Tools, Looks list) open as scrollable dialogs; the IMAGE chip lights up when Sensor
  output or Portrait video is on.

- Portrait video is allowed up to 4K at 30 fps (and 1080p at 60 fps). Above 1440p, or at 60 fps, stabilization and noise
  reduction are forced off and looks are off (`CameraController.portraitLean()`). 4K is the heaviest case for the GPU/encoder.

## Portrait cut-out quality

- Segmentation alternates between the whole frame (every 3rd pass) and a zoomed square crop around the subject, so the person
  fills the model's 256x256 input. Results are merged (`CropRenderer.composite()`) into one 512x512 mask in upright-frame
  coordinates, smoothed over time (EMA 0.4/0.6), and the crop for the next passes is derived from the mask's bounding box
  (25% margin). Edge transition in the shader is a little crisper (0.36-0.64).
- `PortraitVideoSegmenter` now returns raw masks plus the crop used (tag); smoothing moved to the compositor.
- Next step if more quality is wanted: a dedicated video-matting TFLite model instead of Selfie Segmentation.

## 1.4x mode, eye AF Kalman, highlight metering, frame-drop warning

- **1.4x mode** (`MainActivity.toggleQuick14()`): photo = 1.4x + Portrait 100% + Bokeh 60%. Video = 1.4x + Portrait video 10% blur at
  1440p 30 fps with looks off (stabilization stays on at 1440p30; it is forced off only above 1440p or at 60 fps). Panel positions are
  saved per orientation and separately for 1.4x mode (`layoutPrefs()` adds `_14`); TOOLS > Edit layout while 1.4x is on edits the 1.4x
  layout. Tapping the button again restores zoom, settings and the normal layout. 1.4x mode ends when the app restarts.
- **Eye AF**: `EyeKalman` (constant-velocity Kalman filter) smooths the eye position and predicts it between detections. Two stages:
  face box as the AF target first, then a small box on the eye once the eye has settled (3 steady detections); the AF region only
  moves when the target moves by half a box (`CameraController.setEyeFocus(nx, ny, sizeFrac)`).
- **Highlight-weighted metering** (Image menu): `PreviewRenderer.clipStats()` measures the share of white pixels on a 64x36 copy of the
  camera frame (`PreviewGrade.clipFraction`); `CameraController.adjustHighlights()` lowers AE compensation (up to 9 steps) when more
  than 2% clips and relaxes it slowly. Needs the GPU preview (not available above 60 fps).
- **Frame drops**: the GPU recorder compares frame timestamps (`CropRenderer`), otherwise the camera's sensor timestamps are used;
  `Callbacks.onFrameDrop()` shows a red "FRAMES DROPPED" label for 4 s and a count when the clip ends.
- The portrait cut-out analysis now also runs in standby when PEAK is on in portrait video (before, the renderer returned early).

## Portrait video optimisation, face-gated ramp, saturation

- Portrait video only starts when a face is present (Camera2 face statistics) and eases in over 3 s (eases out over 1.5 s once the face
  is gone for 1 s): `CameraController.tickPortraitRamp()` -> `CropRenderer.portraitStrength`. The cut-out analysis stops without a face.
- Objects/pets are no longer part of portrait video (selfie model only).
- Optimisation: the 256x256 read-back is deferred one frame (no GPU stall); the 512x512 mask merge runs as four parallel bands with
  precomputed sampling tables and rotating buffers; three segmenter workers; mask upload buffers reused; blur pre-pass and analysis
  skipped at strength 0; clip statistics measured only when highlight metering is on; preview look cache.
- Eye AF: stage 2 cuts the face box out of a 640 px copy and searches it again (accurate mode = recording or photo; relaxed 700 ms in video standby).
- 1.4x in video is a zoom button only (the 1.4x layout still switches); photo keeps portrait 100% / bokeh 60%.
- Video saturation (Image menu, video): 100% = untouched; other values go through the GPU renderer and also show in the preview.

## Change set v19 (video quality, exposure, AF gating, portrait, UI)
- Video: H.264 High / H.265 Main profile requested from the hardware encoder (falls back to the phone default if refused);
  video edge enhancement defaults to Standard (camera default) instead of Off; lens-ID-5 lens switching no longer
  re-applies a look when the recorder was built without one.
- Exposure: shutter floor for moving subjects 1/250; auto exposure locks when recording starts (moving the EV slider
  releases the lock briefly); optional Gentle exposure shift (Tools) ramps EV / manual ISO+shutter over 3 s.
- AF: Face AF first, Eye AF after 3 consecutive face frames; Eye AF off with no face, >2 faces, face width outside
  15-60%, or on the 0.5x ultrawide; Face+Eye AF off when the phone points straight up/down (gravity sensor);
  smoothed/rate-limited AF region while recording and sticky eye selection.
- Portrait video: blur follows the focus slider (0% <50%, 0->12% across 50-85%, 0% >85%), per-lens caps, 7% selfie,
  0% with >2 faces, 2 s roll-in/out, no segmentation at 0%; Looks allowed at 1080p30; preview default 480p.
- Photo: 2 s gap between shots only while ML Kit work is active; LUT is applied over Flat as-is.
- ID 5: 0.5x-10x zoom slider, blur ramps in from 0 at 0.5x to full by 1x.
- UI: PORTRAIT button above 1.4x (1.4x no longer switches portrait on); Focus peaking / False colour moved to GRID;
  A->B zoom rack moved to Tools > Dolly Zoom; small live histogram (Tools > Histogram to hide).
- Portrait photo blur follows the same focus/lens/face rules, scaled 30-100% (video: 0-12%). Segmentation runs at 8 fps when blur < 3%.

## v20 changes

- Focus slider is distance based: infinity at the top, 1.5 m at the near end (`CameraController.FOCUS_NEAR_M`), ticks labelled in metres, thumb shows the distance.
- Portrait blur: Smart (distance based, video 0-12%: none at 5 m+, full from 2 m to 1.5 m) or Manual (fixed amount). Long-press PORTRAIT.
- Photo shot spacing: none with eye AF alone; 1.25 s with portrait / colour shift / bokeh; 0.75 s when a standby cut-out was ready.
- Photo standby cut-outs (`Cutouts.kt`): ~20/s, only while a face is found; one shared mask for blur, colour shift and bokeh.
- A/B exposure rack and EXPOSURE label removed. TOOLS > Dolly zoom box: small zoom-only on-screen box.
- LUT button (video): preview shows the look only while on; recording always has it.
- Portrait video: looks/LUT up to 1440p30 with stabilization; 1080p60 keeps stabilization, no look.
- Fibonacci grid fits any ratio, landscape only.
- White balance locked from record start. Gentle exposure shift now follows scene brightness smoothly (3 s glide) in auto.
- Master portrait (IMAGE menu, or long-press 1.4x): Teal and Orange LUT 35%, portrait, bokeh 80% (photo), 1.4x, video 1440p30.
- Stop recording: recorder stops first, saving runs off the UI thread (fixes the lag and frozen ending).
- Layout schema 5: default positions reset once to the new screenshot layout.
- Not compiled here: build with GitHub Actions and fix small errors.

## v21

- Portrait blur gate: blur only while focus distance is 0.5 m to 1.8 m (slider unchanged).
- Master portrait moved to the IMAGE menu; long-press 1.4x unchanged.
- Standby cut-out every 15th preview frame, only with Portrait on and a face found.

## v22

- Removed animal eye AF and its ML Kit object-detection / image-labeling dependencies (the files that caused the build error). Eye AF is off when more than one face is visible.
- Smart/Manual blur gate: artificial blur only while the ORIGINAL focus slider (fraction of the lens's full focus range) is 40-90% of the way from the near end towards infinity; Smart = 12% at 40%, falling to 0% at 90%. The on-screen slider stays distance based (1.5 m near end).
- Face scanning is off while the original slider is 30-95% (0 = infinity, 1 = closest focus), and in 1080p60 portrait video (which also has noise reduction, face AF and eye AF off).
- FOCUS LOCK button under AF/MF. Looks on/off switch at the top of LOOKS. Master portrait is off at every launch; the app always opens in photo mode; video edge enhancement defaults to Off.
- Exposure wheel -5..+5 EV (camera EV range first, remaining stops added digitally: preview, video GL path, photo).
- TOOLS: Performance (Auto or N cores; Perf.kt), Live CPU/GPU/RAM (SysStats.kt; GPU is an estimate when the phone's counter can't be read, shown as GPU~), Palm gesture shutter (PalmShutter.kt, ML Kit pose detection), Location tag.
- Camera-app intent filters (STILL_IMAGE_CAMERA, IMAGE_CAPTURE, VIDEO_CAMERA...) so Iris Cam appears in the gesture / camera picker.
- Upside-down (reverse portrait) orientation handled.
- EXIF written on every photo (make, model, software, dates, exposure, ISO, f-number, focal length, lens, WB, flash, bias, GPS if enabled); video gets title/description/GPS.
- Not compiled here: build with GitHub Actions and send errors.

## v23

- Focus slider runs macro (bottom) to infinity (top) over the lens's whole range again; ticks and thumb show real distances (cm / m).
- Palm shutter and the pose-detection dependency removed.
- Artificial blur only between 30% and 95% of the slider measured from macro towards infinity (Smart: 12% at 30%, falling to 0% at 95%; Manual: the fixed amount inside the same range).
- Faster photos: the person cut-out is now made on a second thread while the look / detail passes run (it used to run after them); standby cut-outs and eye scanning pause while a photo is processing.

## v24

- Blur gate 50-90% of the slider from macro (Smart: 12% at 50% falling to 0% at 90%).
- Face / eye AF only while the slider is 40-90% from macro (none for macro or landscapes), none while LOCK holds, none in 1080p60 portrait or Super steady.
- LOCK button (own panel below the focus slider) now parks the lens with AF off at the locked distance; eye / face AF can't move it.
- Highlight-weighted metering is on by default and rewritten: waits for the camera to settle after each step, steps in ~1/3 EV, relaxes only after 5 s of clean highlights, max -3 EV.
- Gentle exposure shift: each change is one 3 s ease-in/out move (like the racks), triggered by the exposure wheel or a half-stop scene change.
- LUT strength follows the scene: outdoors 25%, indoors 35% (EV100 from the camera's own exposure, hysteresis 9.5 / 11). Master portrait (photo + video) and every LUT in video (Tools > Auto LUT strength).
- Timer removed from TOOLS (the on-screen TIMER button stays). Preview quality now has 240p and 360p. 1080p60 portrait: 240p preview, no histogram, NR off, CA correction off, face/eye AF off.
- Exposure wheel has -5..+5 labels on every stop, no icons, narrower panel. Layout schema 6 resets panel positions.
- Super steady (TOOLS): records 4K, gyro stabilizes (GyroStabilizer.kt, mesh warp in CropRenderer), saves 1080p. Portrait video, looks / LUT and eye tracking are off, OIS and EIS are off. "Super steady direction" is a debug switch.

## v25

- Super steady: Subtle (1440p from the camera's EIS + OIS, centre-cropped to 1080p) and Heavy (3K, gyro stabilization with per-row rolling shutter correction, camera EIS / OIS off, 1080p window, 0.8 s smoothing).
- LOOKS dialog has a Looks & LUT switch (off remembers the look and turns everything to no look; on restores it).
- TOOLS menu: explanations removed; CPU/GPU/RAM always shown (no toggle); eye AF always on (no toggle) and obeys its gates.
- Gentle exposure: 2 s moves; works without preview statistics; ISO sent on a 1/6 EV grid with a matching tiny digital gain so the glide is continuous.
- Face / eye AF, segmentation, standby cut-outs and the LUT preview rest while a settings panel / dialog has the window focus.
- LOCK button text smaller.

## Lighting conditions + monitor update (v36)

- **TOOLS > Lighting conditions…** (right under Screen Light, which is unchanged) opens a list of 15 live lights, each
  with its photo next to it (`assets/lighting/lt01.jpg` … `lt15.jpg`, cropped from the reference sheet). The chosen light
  fills the whole screen at full brightness (`LightActivity`, `LightingView`, `LightingEngine`). Inside the screen
  light, tap the screen for ◀ / ▶ / "Lighting conditions…" / "Static light".
- Every mode is a dark base plus several coloured lights in different zones that move, flicker or flash: thunder (random
  multi-pulse strikes), campfire, TV glow (cuts between cyan/teal scenes), siren (split red/blue double flashes), golden
  hour, neon cyberpunk (pink/cyan/violet lights orbiting plus a flickering sign), bioluminescence, welding (arc bursts
  with sparks), passing headlights (cars sweep past), club (beat-synced coloured beams + strobe bursts), tactical red,
  aurora, fireworks (bursts with sparks), sci-fi alien glow, moonlit fog.
- **Monitor page** has the same lighting conditions (button "Lighting conditions" in the top bar and inside its Screen
  light panel); the photos are served by the phone from `/lighting?f=ltNN.jpg`. A browser cannot set the screen
  brightness, so turn the monitor device's brightness up yourself.
- **Monitor no longer forces the flat profile**: nothing in the camera settings is changed while monitoring, so the
  recording is exactly the camera's normal output (the monitor shows the phone preview, with the look applied).
- **External LUT box removed** from the monitor page.
- **Monitor port is always 8080** (`MonitorServer.PORT`); the old 8080-8090 fallback is gone. The socket allows address
  reuse and retries a few times if the port is still closing, so the link stays `http://<phone-ip>:8080/`.
- The Kotlin engine (`LightingEngine.kt`) was compile-checked with kotlinc 1.9.24 and run for all 15 modes; the rest was
  not compiled here, so build with GitHub Actions as usual.

## v37 update

- **Lighting conditions: 30 modes** (removed Fireworks, Club/Party and Moonlit Fog; added Moonlight, Concert Wash, Festival Diya Glow,
  Rainy Window, Sunrise Dawn, Night Drive, Pool Caustics, Magenta Sunset and 10 shooting lights: daylight key, tungsten, window,
  softbox, beauty glow, teal & orange, dual rim, candle, blue hour, colour cycle). Photos for 1-12 are your pictures; 13-30 use
  rendered previews (`assets/lighting/ltNN.jpg`, replace them with generated photos any time, same file names).
- Lights are a pure function of time inside a **15 s loop**, drawn at 240p and 24 fps (phone and monitor page), and fill
  the screen (every mode keeps the whole screen lit, with the colour in zones).
- **LUT button** (left tools) is in photo and video: tap = looks on/off for photo and video; in video, long-press = LUT preview
  on/off (recording unchanged).
- **Preview quality**: video 540p, photo 720p by default (separate settings, the PREVIEW QUALITY menu edits the current mode's).
- **Vintage film looks** (Cinema LUT group): Faded Rose, Teal Cross-Process, Sea Mist, Lavender Haze (`CineLut` curves fitted to the
  reference stills + `FilmFx`: animated grain, vignette; video also flicker, scratches and dust). Same in preview, recording, photo.
- **Infrared** looks: False Colour (pink foliage, cyan sky) and Black and White (bright foliage, dark sky). **RAW Monochrome**: photo
  built straight from the raw Bayer data (no white balance, colour matrix or demosaic); needs a RAW-capable lens, video uses plain B&W.
- **Portrait video**: Smart blur max 16% (rear) / 11% (selfie); cut-out runs 5x/s below 3% blur, 7x/s otherwise. 
- **Portrait photo**: no denoise on portraits (it softened faces), firmer detail pass, small mask feather plus edge-refined mask.

## v39 update

- Heavy portrait model removed (Basic only, behaviour as before). New: above 6% blur (back off below 5.5%) portrait video uses better edge
  refinement: 512 px cut-out pass + two-scale hair-aware matte (`MatteRefiner.refineScaled`).
- RAW Monochrome fix: the raw plane is now copied out of the camera buffer before processing (reading it lazily from several threads could
  produce horizontal-line pictures) and the working plane is 16-bit instead of float (half the memory).
- Looks panel: "Film grain" slider (0-100%) for the four vintage looks (`Config.filmGrainPct`, `FilmFx.userScale`), used by preview, recording and photos.
- Animations (`Anim.kt`): toggle squash (every chip that toggles), hold to confirm (layout Reset), tap pill glide (Smart/Manual blur selector),
  velocity tilt (focus slider, zoom/exposure slider, lighting list while scrolling).
- Settings guide: new entries for lighting conditions, monitor link, LUT button, vintage looks, film grain, infrared, RAW mono, portrait edge refinement, preview quality.

## v40 update

- Animation changes from v39 removed (old animations restored: sliders, Reset button, blur radio buttons, lists, `Anim.kt` deleted).
- Video resolution list now includes 720p. Picking a vintage look (incl. VHS) in video switches to 1080p if higher.
- New **VHS Tape** look (Cinema LUT group): faded blue-lifted colour curve, tape noise, scanlines, line jitter, tracking band and head-switching noise
  (video and preview); photos get grain, scanlines and line jitter. Film grain slider applies to it too.
- Optimised: film shader uses one hash per pixel for grain, matte refiner reuses its buffers instead of allocating per frame, lighting view
  draws without anti-aliasing.

## Mertens exposure fusion (4-frame HDR)

The 4-frame HDR mode (-3, 0, +1, +3 EV) now fuses the frames with real Mertens-Kautz-Van Reeth exposure fusion instead of
saving the 0 EV frame untouched. Files: `MertensCore.kt` (pure Kotlin maths, no Android classes), `MertensHdr.kt` (Android glue),
`UltraHdr.assemble()` (wraps the fused JPEG + gain map), and `fuseShot()` / `fuseAndSave()` in `CameraController.kt`.
`HdrFusion.kt` (the old single-scale blend) is no longer used.

- Weights per pixel = local contrast x saturation x well-exposedness; Gaussian pyramid of the weights, Laplacian pyramid of
  each exposure, blended per level and collapsed. Identical frames give back the original frame exactly.
- Pyramid depth stops when the coarsest level is ~8 px (`minTopSize`). The textbook "all levels" version averages the weights
  over the whole picture, which washes skies out and gives the flat "HDR look"; stopping there keeps colours local without halos.
- Sub-pixel alignment (median-threshold bitmaps, then Lucas-Kanade). Ghost detection compares each frame with the 0 EV frame
  after a measured brightness transfer function (plus an exposure-invariant colour check, and a "clipped reference" rule for
  frames darker than the reference). Differences a half-pixel misalignment could explain on steep edges are forgiven, lone noisy
  pixels are ignored, and weaker evidence only counts next to a clear mover. The detected core is then dilated by
  `ghostMargin` (9 px at working size) before it is softened, so no faint rim of the moved object is left blended in.
  Moved pixels are replaced by brightness-matched reference content. A mask covering more than half the frame is treated as a
  failed match and dropped.
- Natural look: the 0 EV frame gets extra weight wherever it is well exposed (`refBias`), so the picture keeps the mood and
  contrast you framed and the other frames only repair clipped highlights and buried shadows. Saturation weighting is softened
  (`saturationExp` 0.6) and chroma restoration lowered (0.6), the finish adds no extra saturation, and the S-curve is slightly
  stronger (0.2).
- Colour restoration: chromaticity (channel/luma) is exposure-invariant, so where frames are not clipped the fused picture gets
  the colour they agree on (stops clipped frames tinting skies and highlights).
- Finish: black/white point (stretch only), soft S-curve, 1 LSB dither.
- Memory: the pyramid runs on ~1.7 MP copies; the full-size picture is written in strips straight from the JPEGs via
  `BitmapRegionDecoder`, rotated while writing: `out = sum Wk*Ik + upsample(F - sum Wk*Ik_work)`.
- The Ultra HDR gain map is derived from scene radiance estimated from the bracket, relative to the finished SDR picture
  (shadows keep the lifted SDR look; only genuinely bright areas get the HDR boost, up to 3 stops).
- If fusion throws (e.g. out of memory) the previous behaviour (0 EV frame + gain map) is used and a message is shown.
- Tunables are in `MertensParams` (`minTopSize`, `refBias`, `ghostMargin`, `sCurve`, `saturation`, `saturationExp`, `chromaRestore`, `contrastFloor`, ...).
- Not compiled with the Android toolchain in the authoring environment (the core was compiled and tested on a JVM; the Android
  glue was compiled against stubs). Build with the GitHub Actions workflow and check on a device: speed with 50 MP frames and
  how the gain map looks on an HDR display are the two things only the phone can tell.

## Removed: RVM (ONNX) and Depth Anything

The ONNX Runtime RVM portrait models and the Depth Anything V2 photo depth / Refocus feature were removed together with their
model files: `DepthAnything.kt`, `DepthRefocus.kt`, `OnnxRvmEngine`, `OnnxMatte`, the "Depth photo" and "Refocus last photo"
tools, the `depthPhoto` setting, and the `onnxruntime-android` dependency. Portrait models are now Basic (ML Kit) or MODNet
(LiteRT). Saved settings that still say "ONNX RVM" (value 2) load as MODNet. `GuidedMatte.kt` stays: the portrait photo blur
uses it to refine its matte.

## Photo processing, HDR button, PREVIEW button (this round)

- HDR is a 3-frame bracket (-0.8, 0, +0.8 EV; `HDR_LOW` / `HDR_HIGH` in CameraController). It is no longer dropped when looks /
  portrait / colour shift / bokeh are on: `processHdr` fuses, then runs the normal `finishLook` on the fused picture. With no
  effects the fused picture gets an Ultra HDR gain map (range 2x); with effects a plain JPEG is saved. Native Ultra HDR
  (JPEG_R) shots also go through `finishLook` now when any look or portrait effect is on (`needsPixelWork`).
- Speed: the full-size blend of the original frames runs on the GPU (`MertensGpu`, GLES2, 16-bit packed weights, strips of rows);
  the CPU loop in `Mertens.render` is the fallback if EGL / shader / texture sizes are not available. JPEG strips are decoded on
  separate threads. The CPU parts (alignment, ghost masks, pyramid at ~1.2 MP) now follow TOOLS > Performance (`MPar` reads
  `Perf.workers()`; before it always used every core). Logcat tag `IrisCam` prints prepare / blend times and GPU or CPU.
- Performance slider = CPU worker threads only (photo colour pipeline, portrait mask merge, portrait video analysis, HDR fusion).
  It has no GPU setting; the GPU work is not throttled by it.
- Buttons: second column left of the strip = Fast moving objects (it used to sit exactly on top of the LUT button in photo mode),
  HDR (photo only), PREVIEW. LUT: tap on/off, long press video = LUT preview, photo = looks / LUT list.
- PREVIEW (`cfg.exactPreview`, `PreviewGrade.exact`): preview stream is 1080p, the look is drawn in video too, and the preview shader
  blurs the background through the same mask the recorder uses (video: `CropRenderer` mask via `maskSink`, kept running by
  `segmentWhen`; photo: the standby cut-out). Strength / blur size / matte style / background tone come from `tickPortraitRamp`.

## v41

- HDR bracket is now -1, 0, +1 EV. Bracket frames use minimal camera noise reduction; the fusion denoises instead.
- Mertens: contrast weights ignore each frame's own noise level, shadows favour the cleaner brighter frame (`snrExp`), the GPU blend adds an
  edge-preserving 3x3 denoise (gentler on faces, stronger in shadows) and a light cored sharpen. Face/person mask (`HdrMasks.kt`: ML Kit faces + portrait
  cut-out) keeps brighter frames out of faces (`faceLiftCap`); a sky mask (colour/position) keeps sky colour (`skyHold`).
- Portrait video: the 0.8 s hold after Record is gone; face/focus gates unchanged, blur rolls in over 0.35 s during the first 2 s of a recording.
- MODNet/LiteRT engine, model menus, fps dialog, GuidedMatte and the litert dependency removed.
- Layout schema 9 (reference screenshots); no PREVIEW button in photo mode; thinner Fibonacci grid.
- Release: `isDebuggable=false`; debug builds get the `.debug` suffix. Build with `gradle :app:assembleRelease`.
- Not compiled here: build and send any errors.

## v42

- `HdrMasks` is public (fixes the internal/public exposure error).
- Eye radial blur removed from video; it is now a photo-only option (TOOLS > Eye radial blur (photo)) that blends two blur strengths through smooth radial masks around the eye (`PhotoEyeBlur.kt`, GPU).
- MODNet is back for photos only (TOOLS > Portrait photo model: Basic / MODNet). Video is Basic only. RVM and Depth Anything stay removed.
- TOOLS > App UI: tick boxes for every main-screen button (`Config.hiddenUi`).
- Fibonacci grid is on by default (landscape only, as before).
- Heat: eye/face scanning runs slowly when no face is in view, HDR fusion uses at most 4 threads and a 1024 px working size.

## v43

- HDR frames (TOOLS > HDR frames): 2 (-0.6, 0), 3 (-0.8, 0, +0.6), 4 (-1.6, -0.7, 0, +0.7), 5 (-1.8, -0.9, 0, +0.8, +1.5 EV). The 0 EV frame is the reference.
- `MertensGpuPyr`: full-resolution Laplacian-pyramid fusion on the GPU (ES 3, half-float targets). Weights are computed at ~1024 px in `Mertens.prepare`
  and sampled bilinearly at every pyramid level. Frames are processed one at a time. A half-size plain weighted average keeps the chromaticity
  (`chromaKeep`). Falls back to the strip blend (`MertensGpu`), then the CPU, for pictures over 20 MP or phones without float render targets.
- Extra sky saturation removed. Eye radial blur is listed in photo mode only. App UI dialog uses visible amber tick boxes.
- Not compiled here: build and send any errors.

## v44

- 6-frame HDR option (-2.2, -1.4, -0.7, 0, +0.8, +1.6 EV); HDR default is now 4 frames (existing installs switched once).
- Smoother transitions between bright areas: weight maps blurred more (weightBlur 7) and a wider exposure sigma (0.23). Detail still comes from the pyramid.
- Noise reduction for HDR is applied once to the fused image (GPU finish; strength from Noise reduction settings), not per frame.

## v45

- TOOLS > Denoise: Off / Basic / Heavy (`Config.denoiseMode`).
  - HDR Heavy: chroma-only bilateral (Cb/Cr) in the final GPU pass, luminance untouched, strength by ISO of the 0 EV frame (0 below 400, 0.3 at 500, 0.5 at high ISO).
  - Photo Heavy: `DenoiseNet` = Qualcomm DnCNN (dncnn_25) on Y only, 256 px tiles, 16 px trimmed overlap, skipped below ISO 350, opacity 35-50% (ISO 350-750) / 65-80% (above),
    mostly in shadows; chroma noise by a one-pass GLSL Cb/Cr bilateral (`PhotoGpuProcessor.chromaDenoise`, mode 11). Session created once (`DenoiseNet.warmUp()`).
    The .tflite is not bundled: put `dncnn_25.tflite` (float) in assets/models or files/models. `OUTPUT_IS_NOISE` is false (the export returns the clean image).

## v46

- DnCNN now runs on the TFLite Interpreter (`org.tensorflow:tensorflow-lite(-gpu):2.16.1`) with
  `GpuDelegateFactory.Options().setSerializationParams(codeCacheDir, "dncnn_25_v1")`: GPU programs are cached across launches. One direct ByteBuffer in/out is reused for all tiles.
  Bump `CACHE_TOKEN` when the model file changes. CPU fallback if the GPU delegate fails. Confirmed from the ONNX export: output is the denoised image (`Sub` + `Clip`), input 0..1, so `OUTPUT_IS_NOISE = false`.

## v47

- DnCNN float model bundled: `app/src/main/assets/models/dncnn.tflite` (2.2 MB, [1,256,256,1] float 0..1 in/out, output = denoised image). Checked with a TFLite runtime on synthetic noise (sigma 10 and 25): output PSNR 43.0 / 38.8 dB vs 28.2 / 20.3 dB noisy.

## v48

- Build fix: `org.tensorflow:tensorflow-lite(-gpu)` removed (LiteRT 2.1.0 already bundles org.tensorflow.lite.Interpreter/DataType/Tensor, so both together fail the duplicate-class check).
  DnCNN is back on LiteRT's `CompiledModel` with `GpuOptions(serializationDir = codeCacheDir, modelCacheKey = "dncnn_25_v1", serializeProgramCache = true)` (checked against the v2.1.0 sources).

## v49

- Heavy denoise: DnCNN opacity raised (55-75% ISO 350-750, 85-100% above), HDR Heavy now also runs DnCNN on the fused picture (min 55%) plus the GPU edge-preserving denoise
  (before, HDR Heavy only had the chroma filter, ISO-gated from 400). Errors are shown ("Heavy denoise could not run (...)"). ISO falls back to the capture result, then 800.
- HDR colour: each frame's tint (3 channel gains) and saturation are matched to the 0 EV frame (work size in `Mertens.matchColours`, full size in the pyramid shader);
  chromaKeep rises with the frame count (0.6 at 3 frames, 0.75 at 6).
- Processing pills ("Processing...27%") replace the saved messages; more than 3 photos pending blocks the shutter (`jobCount`).
- Photo/video pill switch (`ModeSwitch`); the exposure panel is shorter (wheel 150 dp portrait); layout schema 10.

## v50 (halos / artificial HDR look)

- Cause of the halos: weights are computed at ~1024 px and were blurred more (weightBlur 7) and sampled bilinearly at the full-size pyramid levels, so a weight transition could cross a real edge (bright sky vs. dark object).
  Now: fine levels (>= half working width) upsample the weights EDGE-AWARE (joint bilateral guided by the reference frame's luminance pyramid; same guide for all frames, so the weights still sum to 1). Coarse levels stay plain bilinear.
- weightBlur back to 3, exposure sigma back to 0.2, sharpen 0.5 -> 0.25, chromaKeep 0.6..0.85 -> 0.30..0.50 (the half-size colour reference could bleed colour across edges).
- The reference frame is processed first in the GPU pass (it builds the guide pyramid).

## Hair detection round (photo native resolution + 1080p video)

- Photo: a second model pass on a crop of the subject (`CutoutCache.cropPass`, square box + 25% margin cut from the FULL-size photo, 1024 px for ML Kit, 512 px for MODNet) replaces the whole-picture mask inside the box. Hair gets several times more model pixels.
- Photo: `HairMatte` still does the outline / colour-model work at the 1080p-class working size, then `fullRes()` re-runs the strand-scale guided filter on the photo's own full-size luminance in 1024 px tiles (only tiles touching the matte edge). Result is an 8-bit alpha at the photo's exact size (`Cutout.hi`), uploaded straight to the GPU (`PhotoGpuProcessor.uploadBytesMask`) for the portrait blur and blend. No resolution cap: memory is 1 byte per photo pixel + one tile.
- Video (1080p and below, 30 fps or less): the shared cut-out grid is now aspect-correct (768 px on the long side, e.g. 768x432 instead of 512x512 stretched), and the hair-aware matte (`MatteRefiner.refineScaled`, 512 px crop) starts at 2.5% blur (off below 2%) instead of 6.5% / 5.5%. Other resolutions / 60 fps keep the old thresholds.
- Not compiled here: build and send any errors. Tunables: `CropRenderer.gridLong`, tile size and window radius in `HairMatte.fullRes`.

## Video quality pass (recorder shader)
- Downscale (camera size -> 1440p/1080p): 4 taps (ratio < 2.2) or 9 taps instead of one bilinear tap (`srcTap`, `uDs`).
- 1 LSB triangular dither on the recorder output (banding in skies / shadows / LUT looks).
- Digital EV gain is applied before contrast / roll-off / LUT (was after the LUT: clipped highlights).
- Portrait blur pre-pass runs in highp. Not compiled here.

## Quality + heat pass 2 (not compiled here: build and send any errors)
Done:
- `PreviewGrab`: one shared small GL readback replaces 7 `tv.getBitmap` calls (monitor excluded).
- Preview blur now a half/quarter-res pre-pass; blur targets RGBA16F when supported (`GlUtil`).
- Super steady: Catmull-Rom tap (`bicubicTap`) when the gyro mesh is active and no downscale applies.
- Preview EV gain before roll-off/LUT (matches recorder). Preview capped to 30 fps (`PreviewGrade.maxFps`).
- LUT texture is RGBA16F (`CineLut.Data.half`, `GlUtil.uploadLutTexture`) when `OES_texture_half_float(_linear)` exist, else RGBA8.
- Photo: JPEG decode forced to sRGB (`ImgDecode`), so Display P3 sources no longer shift; `HairMatte` scratch arrays pooled per job (`tmpF`, cleared at the end of `refineMask`).
- Encoder: `GlVideoRecorder` (MediaCodec + MediaMuxer) replaces MediaRecorder. VBR/CBR/CQ (`cfg.encMode`, asked after the codec picker), BT.709 / limited range / SDR transfer tags, realtime priority,
  AAC audio from AudioRecord anchored to the monotonic clock, key-frame file split at `SPLIT_BYTES`, peak level for the meter. Video is written relative to the first frame; audio before it is dropped.
Left:
- 10-bit HEVC (needs a 10-bit EGL config in CropRenderer + Main10 profile).
- Preview and recorder still use two GL contexts / two draws (sharing one context needs a rewrite of the camera surface plumbing).
- Photo: remaining 8-bit GPU passes between decode and encode (PhotoGpuProcessor FBOs are RGBA8); JPEG re-encode at q97+.
- Monitor left as is (per-frame JPEG).

## v1.1 (UI + release pass; not compiled here)
- Layout: `computePlan().put()` now moves a panel to the next free column instead of clamping it on top of another one (this put the HDR / preview tools under the zoom panel in landscape). Hidden panels (INVISIBLE / alpha 0) take no room (`planSize`); `DragFrame` re-plans when its visibility changes.
  `resolveOverlaps()` runs after the saved layout is applied: of two overlapping panels the less important one (`PANEL_PRIORITY`) returns to its default slot. Layout schema 11 clears older saved layouts once.
- The CPU/GPU/RAM readout is off by default (TOOLS > Load readout); it made release builds look like debug builds.
- Release: R8 + resource shrinking on (`app/proguard-rules.pro` keeps ML Kit / LiteRT), version 1.1 (code 2). Without IRIS_KEYSTORE the release is still signed with the debug key; CI (`assembleRelease`) already builds release. Install `IrisCam-release.apk`, not the `.debug` package.

## v1.2 photo fixes (not compiled here)
- Portrait photo blur radius now scales with the picture (`PhotoPortraitBlur`: 0.2% + 1.0% x amount of the long side, 2..96 px; `PhotoGpuProcessor.gaussianBlur` cap 96 px, up to 32x downsample). It was 1-4 px on a 12 MP photo, i.e. invisible. Blur only runs when `autoPortraitConfirmed` and 1-2 faces are found (CameraController.portraitBlurSubject).
- DnCNN denoise disabled (`DenoiseNet.ENABLED = false`, model removed from assets). Heavy now = ISO-scaled GPU chroma denoise + stronger luminance edge-preserving pass (`heavyGpuDenoise`).
- HDR specks: (1) `MertensCore.prepare` clamps the fused pixel to [min, max] of the aligned frames (+-3%) before the tone/correction stages; (2) `MertensGpuPyr` final shader limits the pyramid luminance to +-0.16 around the plain weighted average (`uN1`).
- `PreviewGrab.fill` only uses the shared readback when its aspect matches the destination (falls back to `getBitmap` otherwise).

## v1.3 (not compiled here)
- Photo portrait manual blur slider is 0-100% (stored x2 internally, 0-200); 100% = radius 1.9% of the long side (up to 160 px). Video smart blur max 25% (selfie 17%); photo smart scale follows (/25).
- Panels re-plan whenever one changes size (`DragFrame.onSizeChanged`), so tools that appear later (HDR, PREVIEW, torch) no longer keep a stale, scattered position.
- Portrait video: ML Kit subject model (Play Services) failure -> automatic fallback to the bundled selfie model; blur pre-pass shader falls back to mediump where highp fragments are unsupported.

## v1.4 tool drawer
- New MORE / LESS pill (`toolMore`, first in `toolOrder`) opens or closes all tool buttons (LUT, portrait, 1.4x, flash, timer, fast, HDR, preview). Closed by default; state saved in iris_ui `tools_open`. Hidden through `applyHiddenUi()` (GONE), so the planner re-lays the remaining panels.

## v1.5
- `ImgDecode.decode` returns a non-null Bitmap (throws on a bad JPEG): fixes the nullable-type error at CameraController.kt:3201.
- The tool-drawer pill is now a gear (`ic_settings.xml`); it is filled when open and shows a small amber dot when a tool (look, portrait, fast-moving) is on while closed. Tool column spacing 6 dp.

## v1.6
- Bug: closing the tool drawer set the always-on tools (LUT, portrait, 1.4x, flash, timer) to GONE and nothing brought them back when it was reopened. `applyHiddenUi` now remembers what the drawer hid (`drawerHid`) and restores `ALWAYS_TOOLS`.
- `toggleToolsDrawer()`: staggered fade + scale in / out, pop on the gear. Gear is a 52 dp pill. `planSize` no longer treats alpha as hidden.
- Landscape histogram is right-aligned against the focus slider (it overlapped the slider track).
