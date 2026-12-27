# AndroidMoCap — Functional specification

*🇫🇷 Version française : [AndroidMoCap_functional_spec_FR.md](AndroidMoCap_functional_spec_FR.md)*

*Reference document describing the current state of the functional scope. Describes what the app
does today, for a non-technical reader -- not a changelog, not a history of decisions, not a
roadmap. For architecture and implementation choices, see `AndroidMoCap_technical_spec.md`.*

## 1. Overview

AndroidMoCap turns an Android phone into a facial motion-capture tracker for VTubing: the front
camera captures the face, the app computes a set of blendshapes (facial expression coefficients)
and streams them live, over the local network, to receiving software on a PC that animates an
avatar.

**Target audience**: streamers/VTubers using an Android phone as a facial tracking solution, as an
alternative to iOS solutions (iFacialMocap, FaceMotion3D) which benefit from a dedicated depth
sensor (TrueDepth) absent from Android phones.

**What the app is not**: not an avatar display app (unlike VTube Studio Android), not a cloud
service (all processing stays on the device, and tracking data only goes to the chosen PC, over the
local Wi-Fi network), not store-first distributed (currently distributed only via GitHub Releases).

## 2. Primary use case

A streamer installs the app on an Android phone, positions it facing them (hand, stand, tripod...),
launches the app, calibrates a neutral pose, chooses the protocol and network target matching their
VTuber software, then starts streaming. The phone runs continuously for the whole session, generally
without being touched or looked at directly -- the avatar displayed on the PC side serves as the
visual feedback.

## 3. Functional scope

### 3.1 Capture and tracking

- Automatic selection of the best available pipeline based on the device, between two tiers:
  `STANDARD` for high-end devices (MediaPipe on the GPU, 30 frames per second) and `COMPATIBLE` for
  all others (on the CPU, targeting 20 frames per second -- 15 in practice with a camera running at
  a steady 30). The choice relies on the official Android performance class or, if the device
  doesn't declare one, on CPU core count and total RAM -- no manual configuration required.
  Automatic fallback from GPU delegate to CPU if GPU initialization fails.
- Computation of 52 ARKit-format blendshapes from the front camera (MediaPipe Face Landmarker). Two
  blendshapes (`tongueOut`, `cheekPuff`) aren't reliably restituted by this model -- a limitation of
  the model itself, not an app bug. Two experimental detections, off by default, make up for it (see
  below).
- **Experimental winks, cheeks and tongue detection** -- reads the eyes and the lower half of the
  face straight from the camera image, on the phone, with no calibration. It takes over from
  MediaPipe for winks and blinks (head turned included), the gaze (which glasses and reflections move),
  puffed cheeks (`cheekPuff`) and the tongue (`tongueOut`), and helps it with the pucker, the smile, the mouth pulled sideways and the lower
  lip rolled in. Toggleable under "Experimental features" (§3.4), with a five-step slider for eye
  smoothing. Classified as "Experimental" because it has learned from a single face so far:
  on a second one, winks, tongue and gaze held, puffed cheeks weren't recognized. Known weak spots:
  both eyes always look the same way, so crossing them doesn't show; a phone placed well below the face, where the tongue is seen less and a wide smile can
  close an eye.
- **Experimental tongue-out detection** (`tongueOut`), older, not used while the previous one is on
  -- a dedicated cascade (open-mouth gate → classification of the mouth image by a small model
  learned during a personal calibration), toggleable under "Experimental features" (§3.4). The
  calibration records three poses: tongue out, tongue in, then mouth wide open. It has to be redone
  whenever the phone has moved, otherwise the tongue may no longer be detected; calibrations from
  previous versions are ignored. Once the calibration is done, the value is sent to the network
  protocols (§3.3), not just displayed locally -- classified as "Experimental" due to a residual
  risk of an isolated false positive.
- Gaze direction estimation (per eye, pitch/yaw) reconstructed from directional blendshapes
  (`eyeLookUp/Down/In/OutLeft/Right`), since MediaPipe doesn't provide this natively.
  Recentering takes the gaze looking straight ahead as its center.
- Head rotation estimation from the facial transformation matrix provided by MediaPipe, with the
  phone in portrait or landscape. If the phone itself turns like a steering wheel after calibration,
  that movement is cancelled out; if it tilts or swivels, the neutral pose has to be recalibrated.
- Optional overlay (off by default) of the full tracking mesh (478 points) superimposed on the
  camera preview, for visual diagnostics.

### 3.2 Calibration

Manual calibration of the neutral pose, triggered on demand from the main bar, with a 5-second
countdown before capture -- gives the user time to return to a neutral expression facing the camera.
The relaxed face is measured during the last two seconds, then removed from the expressions sent: the
avatar is relaxed when the user is, the same on both sides, even if one eye is naturally less open.

**Calibration anomaly detection**: the calibration button turns red if the head pose appears to have
drifted since the last calibration (face at rest but pose not returning close to zero, or a loss of
face detection followed by redetection) -- purely informational, no automatic action, only resolved
by an explicit new calibration.

### 3.3 Network connectivity

Three output protocols, mutually exclusive (only one active at a time, chosen in settings):

- **VMC/OSC** -- for Blender, Unity (not VTube Studio, which doesn't accept this protocol as
  input). The app sends data to a PC IP entered manually in settings, always on port 39539.
- **iFacialMocap/UDP-compatible protocol** -- for VBridger. Shown as "UDP / VBridger" in the
  interface (the "iFacialMocap" name stays as a secondary mention to remain findable by anyone
  searching for that exact term, but the app doesn't connect to that third-party app, it only
  implements a compatible protocol). The app listens passively; it's the PC software that connects
  in, using the phone's IP shown in settings -- no manual entry needed on the phone side for this
  path.
- **VTube Studio Plugin API** -- direct integration, bypassing VMC/OSC which VTube Studio doesn't
  accept. IP and port (8001 by default) entered manually, both remembered. An authorization popup must be
  accepted in VTube Studio on first connection (the token is then remembered, with an automatic new
  request if it's revoked in the meantime, plus a "Forget token" button as a fallback). By default,
  the app sends the 52 raw ARKit blendshapes as custom parameters, which must be mapped once by the
  user in VTube Studio's parameter editor to animate a Live2D model -- the app cannot do this on the
  user's behalf. An optional setting ("Send VBridger-equivalent parameters") switches instead to
  VTube Studio's own default parameters (`FaceAngleX`, `MouthSmile`, `EyeOpenLeft`...), computed with
  the same formulas VBridger itself uses -- for a model already rigged for VBridger or for VTube
  Studio's defaults, this lets the app fully replace VBridger, without remapping anything. The two
  modes are exclusive (never combined), and a read-only screen lists exactly which parameters are
  currently being sent.

The phone and the receiving PC must be on the same local Wi-Fi network in all three cases.

When a working VMC or VTube Studio connection drops (receiving software closed, Wi-Fi cut), the app
reconnects by itself: the connection icon turns amber while it retries every 3 seconds, and tapping
it cancels. A slow PC doesn't make the avatar replay late movements: the app skips frames until
VTube Studio has caught up.

### 3.4 User interface

- **Startup loading screen**: a brief screen (app logo, "Loading" message, indeterminate progress
  bar) shown while the tracking pipeline initializes (tier selection, MediaPipe model load, camera
  setup). On the first launch after an install or an update, the model can take several seconds to
  load (about 4 on a ROG Phone II) while its programs are compiled for the GPU; they are then kept
  in a cache, and later launches are much faster (about half a second on the same phone).
- **Minimal HUD bar**, always shown over the full-screen camera preview: face-detection indicator,
  connect/disconnect button, calibration button (with countdown ring), settings access. Each icon
  rotates in place to stay readable regardless of the angle the phone is held or set down at.
- **Settings screen**, organized into a 6-category menu (each its own screen, back to the menu via a
  standard arrow or the system back button/gesture): Display (tracking mesh overlay, mirror mode),
  Displayed blendshapes (the blendshape selection screen, see below), Connection (type + network
  target, only the sub-block for the chosen type is shown), Comfort (power-save mode, low-battery
  alert threshold, app language), Experimental features (winks, cheeks and tongue detection toggle +
  eye smoothing; while it is off, tongue-out detection toggle + access to its dedicated calibration
  screen, see above), Advanced (diagnostics -- active tier, GPU/CPU delegate, face detected,
  inference latency, calibration state -- and log level / log file sharing, merged into one category
  since both mainly serve troubleshooting).
- **Mirror mode** (Display category, on by default): mirrors head orientation, gaze, and every
  left/right blendshape together, matching the always-mirrored camera preview -- turning your head
  right turns the avatar toward the right of the screen, like looking at yourself in a mirror.
  Turning it off sends your actual anatomy instead (turn your head right, the avatar turns to its
  own right).
- **Displayed-blendshapes selection screen**: full catalog of the 52 ARKit blendshapes, grouped by
  category (eyebrows, eyes, cheeks, nose, jaw, mouth, tongue), with search, plus a "Deselect all"
  button. Shows the live value of each checked blendshape on the main screen. A discreet warning
  icon next to blendshapes known to be poorly restituted by MediaPipe (`jawForward`, `jawLeft`,
  `jawRight`, `mouthDimpleLeft/Right`, `cheekPuff`, `tongueOut`) -- informational, doesn't prevent
  selection; the last two lose it while the experimental winks, cheeks and tongue detection is on.
  Not kept across sessions by default, but persistence can be enabled in the same screen. Each
  blendshape also has a weight slider (×0.5 to ×2, always remembered), applied to the displayed and
  sent values whether it's checked or not; a "Reset" button sets them all back to ×1.
- **Navigation**: every overlay screen (settings and its 6 categories, blendshape selection) closes
  via a standard back arrow, the hardware back button, or the system swipe gesture (predictive back,
  Android 13+) -- all three trigger the same action.
- **Language**: French if the system is in French, English otherwise. Two ways to change it: the
  system per-app selector (Android settings, Android 13+ only), or an **in-app** selector (Comfort >
  "App language" -- "Follow system" / "Français" / "English"), which works on every
  Android version and remembers the choice automatically across launches. Changing the language from
  this selector closes the currently open settings screen (back to the main screen) while the change
  is applied. ARKit blendshape names (`jawOpen`, `mouthSmileLeft`...) stay in technical English
  regardless of the chosen language -- they are protocol identifiers, not display text.

### 3.5 Power management

- **Power-save mode**: after a configurable idle delay (no screen touch), dims the screen to
  minimum and hides the displayed camera preview -- tracking and network sending continue normally
  in the background. Immediate exit on the slightest touch. Designed for long sessions where the
  phone sits away from the user.
- **Low-battery alert**: a visual overlay (pulsing icon) when the battery drops below a
  configurable threshold and the phone isn't charging.
- **Dynamic thermal throttling**: the target analysis rate is halved if the device heats up during
  a session (a discreet icon in the HUD bar), and ramps back up automatically once it cools down --
  no user action required.

### 3.6 Distribution

Distributed outside the Play Store, via GitHub Releases (signed APK, published automatically on
every version tag). Semi-automatic update check: at launch, once a day at most unless the last
attempt failed, the app compares its version with the latest GitHub release. If a newer one exists,
an icon in the HUD bar opens its page -- no silent install. Beta versions are never announced.

## 4. Cross-cutting functional constraints

- **Privacy / network**: no communication other than the voluntary stream to the target chosen by
  the user, on the local network, and the update check (§3.6), where GitHub sees their public IP
  address but nothing else about them -- no telemetry, no other third-party service. The absence
  of telemetry is enforced rather than merely intended: the MediaPipe dependency ships Google's
  telemetry transport, and the app unregisters its backend in the manifest so that nothing can be
  sent.
- **Required hardware**: a physical device with a front camera and an ARM processor (nearly every
  phone has one); the Android emulator doesn't provide a usable camera feed for tracking.
- **Minimum Android version**: Android 11 (API 30). From **Android 17 (API 37)**, local network
  access is a runtime permission: the app requests it the first time a connection is started, and
  no protocol can reach the PC until it is granted.
- **License**: free use of the software, including commercial use, except building a competing
  product -- see `../LICENSE`.

## 5. Quick glossary

- **Blendshape**: a coefficient (0 to 1) representing the intensity of an elementary facial
  expression (smile, blink, jaw opening...), in the standardized ARKit format (52 coefficients).
- **VMC (Virtual Motion Capture)**: an OSC-based network protocol, the de facto standard for
  streaming mocap data to VTuber software (Blender, Unity, VSeeFace... -- not VTube Studio, which
  uses its own Plugin API, see §3.3).
- **Tracking tier**: the pipeline level automatically chosen based on device capabilities
  (`COMPATIBLE` < `STANDARD`), determining the delegate (CPU/GPU) and the target rate.
- **Perfect Sync**: a convention (from VSeeFace/VBridger) describing an avatar rig able to use the
  full set of 52 ARKit blendshapes, beyond basic expressions.
