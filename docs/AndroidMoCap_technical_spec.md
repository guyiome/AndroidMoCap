# AndroidMoCap — Technical specification

*🇫🇷 Version française : [AndroidMoCap_technical_spec_FR.md](AndroidMoCap_technical_spec_FR.md)*

*Reference document on the current architecture and implementation. Describes how the app is
built, at technical detail level -- not a changelog, not a decision history, not a roadmap. For
user-facing functional scope, see `AndroidMoCap_functional_spec.md`.*

## 1. Overview

Native Android application (Kotlin, Jetpack Compose), layered architecture, single screen
(full-screen camera + Compose overlays), MVVM with a central `MainViewModel`/`MainUiState`.

```
app/src/main/java/com/guyiome/androidmocap/
  MainActivity.kt      Camera permission, Compose entry point
  capabilities/         Device capability detection (performance class, CPU cores, RAM, thermal)
  tracking/             Tier selection, MediaPipe Face Landmarker wrapper, rotation math
  camera/                CameraX driving (front camera -> MPImage, bitmap pool)
  sensors/               Phone orientation, HUD icons, battery
  network/               OSC/UDP sending (VMC), UDP sending (iFacialMocap), WebSocket sending
                          (VTube Studio Plugin API) + the ARKit-to-VBridger formula registry
  settings/              Settings persistence (DataStore)
  logging/               Log file kept on the device, shareable from the settings
  ui/                    ViewModel + Compose screens (HUD, settings, mesh overlay)
```

Stack: Kotlin, AGP 9.x, Jetpack Compose, CameraX, MediaPipe Tasks Vision (Face Landmarker), JavaOSC
(VMC protocol), nv-websocket-client + kotlinx.serialization (VTube Studio Plugin API), AndroidX
DataStore (Preferences).

`minSdk = 30` (Android 11), `targetSdk = 37`, `compileSdk = 37.2` (Compose 1.13 requires at least
37.1).

## 2. Capture pipeline

`CameraController` drives CameraX with two separate use cases: `ImageAnalysis` feeds frames to
MediaPipe, `Preview` is the displayed preview. Both stay bound from startup. In power-save mode the
preview only loses its surface: the camera stops producing it without rebuilding its session, which
would freeze the avatar. Giving the surface back rebuilds part of the session, hence about 0.15 s
without a frame when leaving that mode.

CameraX converts each image to RGBA and rotates it to match the display. Per accepted frame (after
target-rate filtering, see §3): copied into a `Bitmap` from a reused pool (avoids a per-frame
allocation; through `copyImage()`, since the rows CameraX delivers can be longer than the image),
then handed to `FaceLandmarkerHelper.detectAsync`, which attaches the direction of the image's top,
read from the orientation sensor (see §6).

MediaPipe runs in `VIDEO` mode, one image at a time on a dedicated thread
(`tracking/LatestFrameWorker.kt`, pure and JVM-tested): while it computes, only the latest waiting
image is kept. The bitmap is tracked by frame timestamp and reclaimed into the pool via
`releaseFrame()` exactly once, whether its image was analyzed or dropped, even after an error. The
pool depends on it: it holds at most three bitmaps (one being analyzed, one waiting, one being
filled), and one never returned would be a slot lost for good.

`FaceLandmarkerHelper` first attempts the GPU delegate if `TierConfig.preferGpuDelegate`, falling
back to CPU on initialization failure. Compiled GPU programs are cached from one launch to the next
(`tracking/GpuKernelCache.kt`): where the graphics driver allows it, loading the model drops from
several seconds to about half a second. MediaPipe refuses the GPU if the cache file can't be
written, hence a second GPU attempt without the cache before the CPU fallback. Per-frame output
(`FaceTrackingResult`): the blendshape list (`BlendshapeScore`), head rotation matrix/angles,
per-eye gaze angles (computed by a pure function, `computeEyeGazeDegrees`, testable in the JVM), and
the 478-point mesh (also consumed by the EAR-based blink correction below).

**Blink reliability**: `tracking/EyeAspectRatio.kt` computes a geometric Eye Aspect Ratio per eye
from the mesh. MediaPipe's own `eyeBlink` blendshape leaks between eyes (a deliberate wink on one
side also raises the other eye's score) -- `tracking/EyeBlinkCorrection.kt` damps one eye's score
when its EAR indicates it's still clearly open, applied in `MainViewModel.handleTrackingResult()`
before any network sending or display. `OneEuroFilter` smooths the openness derived from the EAR
(adaptive cutoff: a slow drift is heavily smoothed, a genuine blink goes through with no noticeable
delay) so that landmark-tracking drift during a held closure isn't mistaken for a genuine reopening.
The "closed" reference (`AdaptiveEarFloor`) is self-adaptive per eye rather than a fixed constant,
since a reference measured face-on doesn't hold at other camera angles. When the experimental winks,
cheeks and tongue detection is on (§7), it replaces part of the blendshapes right after this
correction.

**Mouth opening**: MediaPipe's blendshape model only gets flat points, and loses `jawOpen` as the
head turns: with the mouth wide open, 57% face-on but 15% between 30 and 50°. It also opens a closed
mouth, with puffed cheeks or a face lying on its side in the image. `tracking/JawOpen.kt` reads it
from the gap between the lips instead, relative to the size of the face (`FaceFrame.scale`): turning
the head narrows widths, not heights. Measured on 25 Dec 2026 with four cameras filming the same
instant: 0.79 agreement with the face-on view, against 0.68. Known limit: a toothy smile counts as a
slight opening. It is applied last, before mirror mode, since both tongue detections are tuned on
MediaPipe's own `jawOpen`.

**Resting face**: a relaxed face is never zero for MediaPipe, nor the same on both sides: it always
sees the left eye more shut and more squinted, even in a mirrored picture. During the last two seconds
of the recentering countdown, `tracking/RestingFace.kt` measures every blendshape (the middle value
over 30 frames, so a blink doesn't count), then removes it from what is sent. The gaze
looking straight ahead becomes its center (`tracking/Gaze.kt`): glasses, a lamp's reflection or a
camera set to one side shift it all the time. Kept in memory only, like the neutral pose. The automatic calibration on the first pose doesn't measure it:
the user may be talking.

The calibration button (`MainHud`) turns red if a drift in the calibrated pose is detected (face at
rest but pose not returning close to zero, or a loss of face detection followed by redetection) --
purely informational, never an automatic action, only resolved by an explicit new calibration. Pure,
JVM-tested logic: `tracking/CalibrationAnomaly.kt`/`BlendshapeStability.kt`.

## 3. Tier selection (`TrackingTier`)

`DeviceCapabilityDetector.detect()` builds a snapshot of device capabilities (the official Android
performance class if available, core count, total RAM) at startup. `TrackingTierSelector` derives a
tier from it:

- **`STANDARD`** -- high-end devices (performance class 31 or above; if none is declared, at least 8
  cores and 6,000 MB of RAM), GPU delegate, 30 fps target.
- **`COMPATIBLE`** -- all other devices, CPU delegate, 20 fps target. About 15 in practice: the
  camera delivers a steady 30, and every other frame is skipped.

The target rate (`targetFps`) per tier is applied in `CameraController.processFrame()`: excess
frames are dropped before any allocation or copy, before even reaching MediaPipe. `isFrameDue()`
accepts a frame up to a quarter of an interval early: a camera running exactly at the target rate
delivers some a few milliseconds ahead, and rejecting those would cut the rate by up to half. The
camera itself is asked for 30 fps whatever the tier, as steady as it allows (`steadyFrameRate()`):
by default, CameraX lets it slow down on its own in low light. Pure, JVM-tested logic:
`tracking/FramePacing.kt`.

`DeviceCapabilityDetector.isThermalThrottling()` (watches `PowerManager.currentThermalStatus`) is
polled continuously during capture (`MainViewModel.startThermalPolling()`, every 5 seconds, active
between `ON_START`/`ON_STOP`): under heating, the target rate is halved (10 fps floor) via
`CameraController.setTargetFps`, and ramps back up automatically once heating subsides. Deliberately
limited to the target rate -- the GPU/CPU delegate never changes at runtime, only a full tier change
(never done mid-session) would touch it. Pure, JVM-tested logic: `tracking/ThermalThrottle.kt`
(`ThermalThrottleState.next()`).

Alongside the manual tier selector (`tierOverride`, diagnostics only), a hidden debug mock panel
(`AdvancedSettingsScreen`, unlocked by multi-tapping the app's version row) allows forcing two
behaviors that are hard to trigger naturally on a given device: thermal throttling (live) and GPU
delegate unavailable (on next launch, same constraint as `tierOverride` -- see §5).

## 4. Network protocols

### Local network permission (Android 17+)

Android 17 (API 37) made local network access a runtime permission, `ACCESS_LOCAL_NETWORK`,
mandatory for apps targeting API 37 -- which this one does. Apps targeting 36 or lower keep it
implicitly through `INTERNET`. The restriction covers outgoing and incoming TCP **and both sending
and receiving UDP**, so it applies to all three protocols below, not just one; only the GitHub
update check escapes it, being internet rather than LAN traffic.

`LocalNetworkPermission` holds the SDK threshold (`isEnforcedOn`, pure and unit-tested) and the
grant check. The gate lives in `MainViewModel`, at the head of the three connect functions, rather
than in the UI: each connection has several entry points, and only *connecting* may be gated --
disconnecting never needs the permission, a distinction the UI cannot make without duplicating
`toggleActiveConnection()`'s logic. A refused attempt is stored and replayed verbatim once granted.

### VMC/OSC (`VmcOscSender`)

Target: Blender, Unity -- not VTube Studio (which doesn't accept the VMC/OSC protocol as input). A
single `OSCBundle` is sent per frame, grouping one `/VMC/Ext/Blend/Val` message per blendshape
(~52) followed by an `/Apply` -- a single network call per frame rather than one UDP packet per
blendshape. Target IP/port entered manually in the app (the phone is the sender, it must know its
destination).

Best-effort disconnection detection (`connect()`-ed socket + dedicated `receive()` probe): relies on
delivery of an ICMP "port unreachable" packet, not guaranteed depending on network configuration --
the "connected" icon can therefore stay lit even without an active receiver on some networks. Never
affects sending itself (best-effort, never blocking).

When nobody is listening any more, or when the network has been failing for a second, the sender
keeps trying by itself: a fresh socket every 3 seconds, until the receiver is back or the user
cancels (`network/UdpTargetWatch.kt`, pure and tested). It has to be a fresh one: a connected socket
stays tied to the network of the moment, and after a Wi-Fi cut it fails forever, even once Wi-Fi is
back (`network/UdpSendFailures.kt`, pure and tested).

### iFacialMocap/UDP (`IFacialMocapSender`)

Target: VBridger. Inverted model: the phone listens passively and displays its own local IP in
settings; it's VBridger that initiates the connection to that IP. No network entry required on the
phone side for this path. Same best-effort disconnection detection as VMC above, same limitation.
After a Wi-Fi cut, sending resumes towards the same PC with a fresh socket.

### VTube Studio Plugin API (`VTubeStudioSender`)

Target: VTube Studio, directly, via its proprietary Plugin API (WebSocket JSON, port 8001 by
default) rather than VMC/OSC. The phone is a WebSocket client connecting to the PC's IP/port (like
VMC, unlike iFacialMocap). Multi-step asynchronous connection cycle
(`VTubeStudioConnectionState`, pure and tested): socket opening, authentication (a token persisted
after a first user-authorization popup in VTube Studio, reused on subsequent connections -- with an
automatic retry via a new popup if the stored token is rejected/revoked, plus a manual "Forget
token" button in the Connection screen), creation of one custom parameter per formula in the active
group (see below -- a name collision with another already-connected plugin, e.g. VBridger, doesn't
abort the whole connection, only that one parameter is lost), then value injection every frame
(`InjectParameterDataRequest`). Pure and tested JSON encoding/decoding (`VTubeStudioProtocol.kt`) via
kotlinx.serialization (`encodeDefaults = true` is load-bearing -- see its kdoc); WebSocket transport
via **nv-websocket-client** (`VTubeStudioSender.kt`, the only piece not testable in the JVM) -- not
OkHttp, which unconditionally proposes the `permessage-deflate` extension with no public setting to
disable it, incompatible with VTube Studio's `websocket-sharp` server. Created parameters aren't
automatically recognized by an existing Live2D model -- the user must map them once in VTube
Studio's parameter editor.

**Late frames and lost connections** -- VTube Studio answers every injected frame. Once four of them
are waiting for their answer, the app skips the next ones instead of queueing them
(`network/PendingInjections.kt`, pure and tested): the library's queue has no limit, and after 10
seconds of the PC not reading, the avatar replayed 289 old frames in fast motion. With no answer for
8 seconds, the connection counts as lost. A connection lost after having worked is retried every 3
seconds, until it comes back or the user cancels; a first connection that fails and a refused
authorization are not. The analyzed frames trigger these attempts, there is no timer: when the app
goes to the background, they stop along with the camera.

**VBridger-equivalent parameter translation** (`network/VBridgerFormulas.kt`, opt-in via
`ConnectionSettingsStore.vtsUseVBridgerTranslation`, default off). A single, unified list of named
formulas (`VtsParameterFormula`: output parameter name, whether it needs `ParameterCreationRequest`,
and a `(blendshapes, headEulerDegrees) -> Float` compute function) models both the 52 raw ARKit
blendshapes (as trivial identity formulas) and 28 composite formulas reproducing VBridger's own
`AdvancedARKitSettings` panel (`FaceAngleX/Y/Z`, `MouthSmile`, `EyeOpenLeft/Right`...) -- one shared
mechanism rather than two, so that a future formula-editing screen (not built yet) doesn't require
restructuring. `activeFormulas(useVBridgerTranslation)` is **exclusive, not additive**: either the 52
raw formulas or the 28 composite ones, never both, matching what VBridger itself sends to VTube
Studio (its own composite set only, never the raw blendshapes alongside it). Every formula in the
active group requests parameter creation uniformly, including the composite ones -- VTube Studio's
exact native-vs-plugin-added parameter split couldn't be reliably determined from available
documentation, so a creation attempt is made for all of them; a failed attempt on an already-native
parameter is tolerated the same way as a name collision (see above). The composite formulas carry no
mirror logic of their own -- `mirrorModeEnabled` (applied once, upstream, in `MainViewModel`) decides
uniformly for every field sent to every network protocol, translation mode included. A read-only
screen (`ui/VtsFormulasScreen.kt`) lists exactly which parameter names are currently being sent,
reflecting the active group.

Requires `res/xml/network_security_config.xml` (`<base-config cleartextTrafficPermitted="true">`,
referenced from `AndroidManifest.xml`): WebSocket libraries honor Android's network security policy
(unencrypted traffic blocked by default since API 28), unlike the raw `DatagramSocket` used by
VMC/iFacialMocap, which isn't subject to it.

The three protocols (VMC, iFacialMocap, VTube Studio) are mutually exclusive at runtime (only one
`ConnectionType` active), the choice persisted via `ConnectionSettingsStore`.

## 5. Settings persistence

`AppSettingsStore` and `ConnectionSettingsStore` (DataStore Preferences): low-battery threshold,
power-save mode (toggle + delay), mesh overlay, mirror mode, connection type and network target (VMC
IP, VTube Studio IP + auth token + `vtsUseVBridgerTranslation`, see §4), and -- optionally -- the
selection of blendshapes displayed on the main screen. The latter is not persisted by default (reset
on every launch), but a dedicated setting (`persistBlendshapeSelectionEnabled`) allows keeping it
across sessions.

`AppSettingsStore.blendshapeWeights` (one `floatPreferencesKey` per blendshape, default 1.0 for any
absent entry) holds the per-blendshape gain set in `BlendshapesScreen` (0.5 to 2).
`applyBlendshapeWeights()` (`tracking/BlendshapeWeighting.kt`) applies it right after mirror mode
and clamps the result to 0-1: the on-screen panel and the network protocols share the same weighted
value. `resetBlendshapeWeights()` clears the keys rather than rewriting them, so an unset entry and
a freshly-reset one are indistinguishable.

The persisted debug mock (`debugForceGpuUnavailable` -- see §3) follows exactly the same pattern as
`tierOverride`: read once at launch, a change only applies on the next restart. The other mock
(thermal throttling) is deliberately absent from this store -- it's a live active-session toggle,
not a launch-time setting. A forced tier saved as `OPTIMAL` by an older version is read as
`STANDARD` (`TrackingTierSelector.fromSavedName()`).

## 6. Non-functional constraints

**Portrait-locked** -- the app is locked to portrait orientation, and CameraX rotates the analyzed
image to match the display. Known limitation: starting with Android 16 (API 36), orientation
restrictions declared by an app are ignored by default on screens with a minimum width ≥ 600dp
(tablets); Android 17 (API 37) removes the manifest opt-out entirely -- affects the settings
screens' layout on recent tablets, confirmed to not crash or otherwise break functionally on a real
tablet (15 Aug 2026), but not visually adapted to the system's orientation yet.

**Phone held sideways** -- since the display stays in portrait, the face then lies on its side in
the image, a position in which MediaPipe finds it poorly. The app therefore tells MediaPipe where
the top of each image is (`RotationMath.uprightQuarterTurns()`, passed through
`ImageProcessingOptions`), read from the orientation sensor (`DeviceOrientationTracker`), switching
at 55° rather than 45° to avoid going back and forth. Landmarks and head pose stay in the received
image's coordinates: nothing changes downstream. Remaining limitation: blendshapes are still
computed on a face lying on its side, and one eye then reads as more closed than the other. The
experimental winks, cheeks and tongue detection (§7) evens that out.

**Phone motion** -- MediaPipe gives the head pose relative to the camera. The phone's roll since
calibration (turned like a steering wheel) is subtracted from it
(`RotationMath.composeCalibratedEuler()`), but neither its tilt (forward or back) nor its pan (left
or right): MediaPipe's pose reflects only 30 to 50% of those, and subtracting them in full would
make the avatar lean instead. A significant change of either mid-session requires a new explicit
calibration to keep head pose consistent, and so does a display that turns with the device (tablet,
split screen).

**Battery/heat budget** -- a central concern behind several implementation choices: bitmap pool,
per-tier rate throttling, a power-save mode that cuts the displayed preview without cutting
tracking. The 478-point mesh is extracted every frame whether the overlay is active or not -- deemed
negligible cost, since MediaPipe computes these points internally regardless. Any added feature
(notably the experimental detection cascades) is weighed against this budget, with a user warning if
the device shows signs of throttling.

**Lifecycle** -- sensors (orientation, battery) and thermal polling are tied to the Activity's real
lifecycle (`ON_START`/`ON_STOP`), not just Compose composition, to avoid needless listening when the
app goes to background without being destroyed. Loading the tracking pipeline (tier, MediaPipe
models) isn't tied to it: it happens only once, in `viewModelScope` and off the main thread for its
blocking steps, and survives an Activity recreation (language, tablet rotation).
`rebindTrackingPipeline()` then only reattaches the camera, the orientation sensor and thermal
polling to the new Activity. Changes that Compose follows by itself no longer cause that recreation
(`android:configChanges`: dark theme, text size, window size, keyboard), since it restarts the
camera: the avatar froze for up to 1.1 s and the open menus closed.

**Hot/cold Compose state split** -- `MainUiState` (settings, connection, calibration -- changes
rarely) is separated from the `trackingFrame` flow (blendshapes, latency, detection -- changes at
15-30 Hz) to limit Compose recomposition to only the components that actually need per-frame
updates.

**Startup loading screen** -- `MainUiState.isInitializing` (default `true`, flipped to `false` as
the last statement of `initializeTracking()`) gates `ui/LoadingScreen.kt` in `MainScreen`, shown
instead of the camera preview/HUD while the tier is chosen, the MediaPipe model loads, and the
camera source is built. Deliberately indeterminate progress bar -- no real intermediate milestones
exist to reflect in a determinate one.

**Settings-screen stacking and click-through** -- every settings screen and sub-category is kept
composed underneath the active one (booleans in `MainScreen`, never unmounted) rather than replacing
it, so returning reveals the screen below without rebuilding it. Each overlay's full-screen root
consumes touch events via `Modifier.blockClicksBehind()` (`ui/ClickBlocking.kt`) -- without it, a
tap on an empty area of a sub-screen fell through to whatever screen was stacked underneath. One
exception: the tongue-out calibration screen lets the camera image show through, so the HUD and the
screens underneath are removed while it is open.

## 7. External dependencies and known limitations

**MediaPipe telemetry, neutralized** -- `com.google.mediapipe:tasks-vision` pulls in
`com.google.android.datatransport`, which registers a "cct" backend (Google Cloud Client Telemetry)
and sends usage events to Google. The manifest removes the `meta-data` that *registers* that
backend, so the runtime cannot resolve the name and events are dropped before any network call,
while nothing disappears from the classpath. Excluding the Gradle dependency was rejected (it would
remove classes MediaPipe references, trading a network call for a `NoClassDefFoundError`), as was
removing the scheduling components (`IllegalArgumentException: No such service`). **This hangs on a
backend name: if a `tasks-vision` upgrade changes it, the removal goes silently inert.** Re-check on
every bump by grepping logcat for `CctTransportBackend` -- nothing should appear.

**MediaPipe Face Landmarker** -- `.task` model downloaded manually (not versioned, too large),
`VIDEO` mode, output of 52 ARKit blendshapes. Structural model limitation: `tongueOut` is never
reliably restituted (the tongue doesn't exist in the landmark mesh's topology, which only models the
visible face surface); `cheekPuff` is also unreliable in practice but for a different reason (the
surface deformation is well present in the mesh, a model-coverage gap rather than a structural
impossibility). The two experimental detections below, off by default, make up for it.

**Winks, cheeks and tongue detection** -- three small convolutional networks of the app's own (44,209,
62,651 and 73,821 weights) read the camera image directly. They are computed in plain Kotlin
(`tracking/SmallConvNet.kt`), with no library or GPU delegate, and their weights
(`learned_eyes.bin`, `learned_mouth.bin`, `learned_gaze.bin`) are versioned with the code. `tracking/FaceRegions.kt`
picks out one square per eye and one for the lower half of the face, aligned with the face
(`FaceFrame.kt`): they don't depend on how the phone is held. The eye network reads both eyes, the
left one mirrored, along with MediaPipe's blinks and the angle at which the camera sees the face.
The lower face's one takes more than twice the computation of both eyes: it runs on its own thread and its
answer is used on a later frame, so that tracking isn't held up. Measured on 24 Dec 2026: 7 ms more
per frame on a ROG Phone II, 3 ms on a RedMagic 11 Pro, and 20 to 32% of one CPU core, before the gaze network was added.

`tracking/LearnedGazeNet.kt` reads the same two eye squares together, along with MediaPipe's own gaze,
and answers one gaze for both eyes, trusting more the eye it is surest of. Glasses and reflections move
MediaPipe's gaze by 5 to 13°, and it follows only a quarter of a look up or down. This network learned
from the real position of a dot followed on a screen, filmed by four cameras. Without its weights, the
gaze stays MediaPipe's.

`tracking/LearnedExpressions.kt` turns these answers into blendshapes, after the blink correction
(§2) and before mirror mode. `tracking/EyeClosure.kt` decides when an eye shuts. A blink of both
eyes shows at once and lasts at least 120 ms, so that an app that smooths the lids again has time to
shut them; in a dark room, the network may only hesitate if MediaPipe sees both lids drop at once. Otherwise both lids move together until one eye shut beside one wide open has lasted long enough to be a wink. Face-on, an eye
only shuts if MediaPipe sees a sign of it too, unless the network is very sure of a wink (seen from below, MediaPipe missed half of them); from 20 to 28° of head rotation the network decides
alone, since MediaPipe misses winks there; beyond, the eye nearest the camera has to show a sign. The
further the head turns, rises or drops, the surer the network has to be: a missed blink is better than
an eye shut by mistake. Past 30° the far eye, half hidden by the nose, gradually follows the near one.
What the network and MediaPipe answer with the eyes open, which depends on the light and the camera,
is measured over the first second, then at each recentering. For the lower half of the face, the median of the last three answers
filters out isolated frames. `tracking/LearnedTongue.kt` asks for a very sure network when the lips are
closed, and for a tenth of a second of it before the tongue comes out. While an eye winks,
`tracking/WinkGaze.kt` keeps the gaze where it was, then lets it follow the open eye only: a shut eye
throws off the gaze of both. Half-closed eyes and squinting still come from MediaPipe, with the same
value on both sides. The networks learned from poses filmed by four synchronized cameras, the
eyes' one also from darkened and blurred copies of them, the lower face's one also in a dark room lit by
a screen alone (from the front, a bright one wipes out the shadows that give a puffed cheek away), on a **single face**: hence the "experimental" label. On a second one
(27 Dec 2026), winks, tongue and gaze held, puffed cheeks didn't. While this
detection is on, the one below isn't used.

**Tongue-out detection** -- application-level mitigation for `tongueOut`, built outside the mesh: a
rough gate on the existing `jawOpen` blendshape, followed by the classification of an image of the
mouth. That image, a square aligned with the face, is cropped and straightened
(`tracking/LipLandmarks.kt`, `FaceCropBitmap.kt`), described by MediaPipe `ImageEmbedder` (a second
model, `image_embedder.tflite`, also downloaded manually, loaded only when detection is enabled),
then scored by a small linear model (ridge regression, `TongueEmbeddingClassifier.kt`). That model
is learned from a personal calibration in three poses: tongue out, tongue in, mouth wide open with
the tongue in. The calibration has to be redone if the phone has moved, since the score shifts with
the camera's position; those saved by older versions are ignored (`TongueCalibrationStore`). A color
heuristic (`tracking/MouthColorAnalysis.kt`) also exists in the pipeline but stays diagnostic-only.

`tongueOut` is sent to the network protocols once calibrated, with a debounce: two consecutive
classifications to confirm it, and a release when a classification clearly says the tongue is in,
when the mouth closes, or after about one second without a new confirmation. The value sent only
drops 0.3 s later (`tracking/TongueOutDisplaySmoothing.kt`). The residual risk of an isolated false
positive is accepted.

**JavaOSC** -- OSC protocol implementation used for VMC.

**nv-websocket-client** -- WebSocket client used by `VTubeStudioSender` for VTube Studio's Plugin
API, rather than OkHttp: OkHttp unconditionally proposes the `permessage-deflate` extension, with no
public setting to disable it, incompatible with VTube Studio's `websocket-sharp` server.

**kotlinx.serialization** -- pure JSON encoding/decoding for the VTube Studio Plugin API protocol
(`VTubeStudioProtocol.kt`), preferred over `org.json` (already present in the Android SDK) because
the latter is only a stub under this project's JVM test runner (no Robolectric configured) --
would break the "pure, JVM-testable functions" convention followed everywhere else.

**androidx.appcompat** -- required only for `AppCompatActivity`/`AppCompatDelegate`, the in-app
language selector (see §11); the rest of the UI (Compose/Material3) doesn't rely on any classic
support component.

## 8. Tests

Pure JVM unit test suite (`app/src/test/`, no Android/Robolectric dependency),
`./gradlew testDebugUnitTest`. Philosophy: extract into pure, testable functions any computation
that doesn't directly depend on the Android/MediaPipe/CameraX framework -- examples: `RotationMath`
(matrix/Euler conversions, phone roll, direction of the image's top), `computeEyeGazeDegrees`,
`isFrameDue` and `steadyFrameRate` (§3), `LatestFrameWorker` (§2), `SmallConvNet` and
`trainTongueClassifier` (§7),
`VBridgerFormulas` (the ARKit-to-VBridger formula registry, §4). Function-by-function detail, with
explicit reasons for what's deliberately not covered, in `AndroidMoCap_unit_tests.md`.

## 9. Build and distribution

Release signing read from environment variables (never committed), a GitHub Actions workflow
(`.github/workflows/release.yml`) triggered by a `vX.Y.Z` tag: download of both MediaPipe models,
build, signing, publishing a GitHub Release with the APK attached. No Play Store.
`isMinifyEnabled = true` in the release build (R8 enabled): shrinking + renaming active,
`-dontoptimize` deliberately kept (see `proguard-rules.pro`) -- R8's optimizer disrupts Guava
Flogger's caller detection (a transitive MediaPipe dependency), the source of a launch crash without
this option. Without release signing environment variables, `assembleRelease` falls back to debug
signing -- only to allow testing a minified release build locally (`adb install`), the publishing
workflow always has the real variables.

The APK only carries the native libraries for ARM phones (`abiFilters`). MediaPipe's x86 ones,
useful to emulators only, made up almost half of it.

A second workflow (`.github/workflows/ci.yml`) triggers on every pull request and every push to
`main`: debug build (unsigned, no secret required) + unit tests + lint, to give an objective signal
before any merge decision -- notably on Dependabot PRs. A third one (`codeql.yml`) runs a static
security analysis on the same events, plus once a week.

Semi-automatic update check: at launch, at most once every 24 hours (a failed check is retried at
the next launch), `network/UpdateChecker.kt` asks the GitHub API for the latest release (prereleases
excluded). If it is newer than the installed version, an icon in the HUD opens its page; the app
downloads and installs nothing by itself.

License: PolyForm Shield 1.0.0 (see `../LICENSE`), a CLA in place for external contributions
(`CLA.md`, `CONTRIBUTING.md`).

## 10. Technical debt and known limitations

Known limitations are documented directly in the relevant section rather than in a separate list:
`COMPATIBLE` tier below its target rate (§3), undefined behavior on large screens/tablets (§6), one
eye reading as more closed than the other with the phone held sideways (§6), phone tilt and pan not
compensated (§6), winks, cheeks and tongue detection learned from a single face (§7), tongue-out
calibration to redo when the phone moves (§7), FR/EN translations not yet validated by a native
speaker (§11).

## 11. Localization

User-facing text externalized into resources: `res/values/strings.xml` holds English and serves as
the default fallback (any system language without a dedicated folder, including neither French nor
English, falls back to English); `res/values-fr/strings.xml` holds French, used explicitly when the
system language (or the choice made via the per-app selector) is French. `android:localeConfig`
declared in `AndroidManifest.xml` (`res/xml/locales_config.xml`, en/fr order) for the system's
native per-app language selector (system settings, Android 13+ only). On earlier versions, an
in-app selector covers the same need (`ComfortSettingsScreen`, "App language" section):
`MainActivity` extends `AppCompatActivity` (theme `Theme.AppCompat.DayNight.NoActionBar`, required
-- `android:Theme.Material.NoActionBar` alone would prevent
`AppCompatDelegate.setApplicationLocales()` from working under Compose), and the manifest declares
`AppLocalesMetadataHolderService` (`autoStoreLocales="true"`) so the choice persists automatically
across launches on every version (AppCompat's own storage under API 33, delegated to the platform
`LocaleManager` beyond that) -- no DataStore or custom persistence code needed for this project.
Changing the language recreates the Activity (documented AppCompat behavior): a settings screen open
at that moment closes and returns to the main screen, a minor cosmetic effect rather than a bug.
`MainViewModel.rebindTrackingPipeline()` rebinds the camera source and its lifecycle-driven
companions to the new Activity's `LifecycleOwner` when this happens (the ViewModel itself survives
the recreate) -- without it, the preview/mesh overlay froze for good (see revue technique point 63).
The
52 ARKit blendshape names (`jawOpen`, `mouthSmileLeft`...) and technical protocol identifiers
(`ConnectionType.IFACIALMOCAP`...) are deliberately not translated -- protocol vocabulary, not
display text. Error messages emitted outside `@Composable` code (`MainViewModel`,
`CameraController`, `FaceLandmarkerHelper`) are resolved via `Context.getString()`, each of these
classes already having access to a `Context`/`Application`. FR/EN translations not yet validated by
a native speaker.
