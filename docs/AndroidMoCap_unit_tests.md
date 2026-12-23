# AndroidMoCap — Unit test tracking

*🇫🇷 Version française : [AndroidMoCap_unit_tests_FR.md](AndroidMoCap_unit_tests_FR.md)*

Reference document on the current state of test coverage -- not a changelog, not a history of
fixes. Lists, module by module, what's covered by pure JVM unit tests (`app/src/test/`, run via
`./gradlew testDebugUnitTest`, no device/emulator required), and why the rest isn't.

Two broad categories recur throughout. **Pure logic** code (math, tier selection, message
formatting, static catalog...) doesn't depend on any Android class and is tested directly in the
JVM -- this is the core of the current coverage, and the priority for any new function of this
kind. **Android-framework-bound** code (sensors, camera, native MediaPipe, DataStore, Compose)
needs a device/emulator (instrumented test) or Robolectric to simulate the Android environment --
not covered, the precise reason is given each time rather than a plain "not tested".

## tracking/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `RotationMath.kt` | `multiply`, `transpose`, `rotation3x3FromColumnMajor4x4`, `toEulerDegrees`, `mirrorEulerDegrees`, `composeCalibratedEuler` | `RotationMathTest.kt` | ✅ Covered (13 tests) -- the app's trickiest class (a known axis-inversion risk), top priority. `toEulerDegrees` doesn't mirror yaw (native/anatomical behavior) -- `mirrorEulerDegrees` carries mirror mode explicitly, tested in isolation. |
| `RotationMath.kt` | `screenRollDegrees()`, `uprightQuarterTurns()` -- phone rotation to cancel out of the head pose, and direction of the top of the image given to MediaPipe | `DeviceMotionCompensationTest.kt` | ✅ Covered (9 tests, built from physical orientations of the phone and head rather than from the formulas under test -- phone turned like a steering wheel, the head doesn't move; phone tilted or panned, nothing is cancelled (MediaPipe only sees part of it); sensor that forgets its heading on returning to the app, no effect; mount slipping in every direction at once, only the steering-wheel part counts; phone lying flat, its rotation on the table is followed; shortest path between two angles; the direction given always puts the face upright, however the phone is held; no hesitation between two holds; direction kept when the phone is almost flat). Also exercises `composeCalibratedEuler` end to end. |
| `TrackingTier.kt` | `TrackingTierSelector.select()` (including the `override` parameter), `fromSavedName()`, `isMoreDemandingThanAutomatic()` | `TrackingTierSelectorTest.kt` | ✅ Covered (pure `DeviceCapabilities -> TierConfig` function; a non-null `override` short-circuits automatic selection, a null `override` behaves like its absence -- manual tier forcing from Diagnostics). `fromSavedName()` reads a saved forced tier back: `OPTIMAL`, saved by an older version, becomes `STANDARD`, an unknown name gives `null`. `isMoreDemandingThanAutomatic()` is only true for a tier more demanding than the automatic choice, which the manual picker flags. |
| `BlendshapeCatalog.kt` | `all`, `byCategory`, `unreliable` | `BlendshapeCatalogTest.kt` | ✅ Covered (structural consistency: 52 entries, no duplicates, category/full-list overlap, `unreliable` names all present in `all`). |
| `FaceLandmarkerHelper.kt` | `computeEyeGazeDegrees()` (extracted `internal`, pure) | `FaceLandmarkerHelperTest.kt` | ✅ Covered. |
| `FaceLandmarkerHelper.kt` | `setup()`, `tryCreateLandmarker()`, `detectAsync()`, `detect()`, `publish()` (including extracting `faceLandmarks()`), `close()` | -- | ❌ Not testable in pure JUnit: wraps the native MediaPipe engine (`FaceLandmarker.createFromOptions`, real GPU/CPU delegate) -- needs a device/emulator. `FaceLandmarkerResult` also has no public factory (its `create()` is package-private on the MediaPipe side): a test would have to subclass it. The way frames follow one another is isolated and tested in `LatestFrameWorker.kt` below. |
| `LatestFrameWorker.kt` | `submit()`, `close()` -- analyzes frames one at a time on a single thread, keeping only the most recent one waiting | `LatestFrameWorkerTest.kt` | ✅ Covered (7 tests, with real threads -- processing on a thread other than the caller's, only the most recent frame kept while busy and the others given back right away, `close()` waits for the frame in progress and gives back the one waiting, nothing processed after closing, `close()` reports a computation still running, every frame ends exactly once, analyzed or given back, even with several threads and a close in the middle). The camera's bitmap pool relies on that last point (see `CameraController.kt` below). |
| `FramePacing.kt` | `isFrameDue()`, `steadyFrameRate()` -- which frames to analyze to hold the target rate, and which rate to request from the camera | `FramePacingTest.kt` | ✅ Covered (7 tests -- a camera running at the target rate loses no frame despite its jitter, a camera twice as fast is brought back to the target rate, the rate reduced by heat is held and does skip frames on every tier, a zero target rate doesn't divide by zero, fixed 30 fps is preferred over a range that goes lower, the choice is left to CameraX if no range tops out at 30). |
| `GpuKernelCache.kt` | `gpuOptionsWithKernelCache()` -- compiled GPU programs kept from one launch to the next | -- | ❌ Depends on `Context` and MediaPipe's GPU options, no logic of its own to isolate. Its effect (a faster launch) can only be measured on device. |
| `FaceTrackingResult.kt` | Data class (`FaceTrackingResult`, `BlendshapeScore`) | -- | ➖ No logic of its own, serves as a fixture for other tests (see `IFacialMocapSenderTest`, `FaceLandmarkerHelperTest`). |
| `ThermalThrottle.kt` | `ThermalThrottleState.next()` | `ThermalThrottleTest.kt` | ✅ Covered (pure function, no real-timing dependency -- rate reduction/ramp-up, floor, consecutive-poll threshold for `downgradeSuggested`, sticky behavior, short bursts that don't trigger the suggestion). |
| `CalibrationAnomaly.kt` | `CalibrationAnomalyState.next()`, `maxAbsEulerDegrees()` | `CalibrationAnomalyTest.kt` | ✅ Covered (pure function, no real-timing dependency -- sticky behavior, both signals (rest+drift, face redetection), rest/pose gating, short bursts that don't trigger the anomaly, active expression vs. genuine stillness, redetection independent of rest). |
| `BlendshapeStability.kt` | `meanAbsoluteBlendshapeDelta()` | `BlendshapeStabilityTest.kt` | ✅ Covered (pure function -- sentinel value when comparison is impossible, correct delta, pairing by name rather than position, robust to a different order between the two lists). |
| `EyeAspectRatio.kt` | `eyeAspectRatio()`, `eyeAspectRatioFromLandmarks()` | `EyeAspectRatioTest.kt` | ✅ Covered (pure function -- open eye within the expected range, closed eye near zero, division-by-zero guard for coincident corners, reading the right indices from a landmark list, too-short list -> 0). Used by `EyeBlinkCorrection.kt`. |
| `EyeBlinkCorrection.kt` | `earOpenness()`, `correctBlinkScore()`, `correctEyeBlinkScores()` | `EyeBlinkCorrectionTest.kt` | ✅ Covered (10 tests -- damping a left/right leak vs. an unchanged pass-through of a genuine closure, end-to-end orchestration including a hold under realistic drift, and a real blink at an unusual camera angle that improves after a few episodes). Corrects the `eyeBlinkLeft/Right` blendshape before any network sending. Temporal smoothing relies on `OneEuroFilter.kt` below. The "closed" reference is self-adaptive (`AdaptiveEarFloor`, next row). |
| `EyeBlinkCorrection.kt` | `AdaptiveEarFloor.next()` -- self-adaptive per-eye "closed" EAR reference | `AdaptiveEarFloorTest.kt` | ✅ Covered (6 tests -- initial value, no change below the activity threshold with no episode in progress, minimum retained across the whole episode even if EAR rises mid-way, partial blending at the end of the episode, convergence across several episodes toward the true minimum, an isolated polluted episode that doesn't redefine the reference on its own). Corrects a real wink crushed at a low-angle camera position. |
| `BrowRaise.kt` | `browRaiseRatio()`, `browRaiseRatioFromLandmarks()` -- same principle as EAR applied to eyebrows | `BrowRaiseTest.kt` | ✅ Covered (5 tests -- raised brow > lowered brow, computation on known geometry, coincident eye corners -> zero, reading the right indices, too-short list -> zero). Left/right index correspondence (`BrowLandmarkIndices`) inferred by analogy, **not yet device-confirmed** -- a temporary diagnostic is in place (`BrowDiag`). |
| `Mirroring.kt` | `mirrorBlendshapeName()`, `mirrorBlendshapes()`, `mirrorFaceTrackingResult()` -- mirror mode (head + left/right blendshapes + per-eye gaze) | `MirroringTest.kt` | ✅ Covered (8 tests -- name and score swapping, unpaired blendshapes left unchanged, blendshapes + head + gaze mirrored together in a `FaceTrackingResult`, systematic coverage of the real catalog, involution). Guarantees mirror mode applies to head and left/right blendshapes consistently with each other. |
| `BlendshapeWeighting.kt` | `applyBlendshapeWeights()` -- adjustable per-blendshape weight | `BlendshapeWeightingTest.kt` | ✅ Covered (8 tests -- neutral or missing weight has no effect, amplification and attenuation, result bounded to [0,1], only the adjusted blendshapes modified, empty list). Applied right after mirror mode: the local panel and the network senders share the same value. |
| `OneEuroFilter.kt` | Adaptive-cutoff low-pass filter (`minCutoff`, `beta`, `dCutoff`) | `OneEuroFilterTest.kt` | ✅ Covered (8 tests -- first sample unsmoothed, stable constant signal, damped isolated jump, high `beta` reduces lag on a sustained movement, low `minCutoff` smooths a noisy signal more, convergence on a held target). Integrated into `EyeBlinkCorrection.kt`. |
| `TongueOutGate.kt` | `jawOpenGateOpen()`, `mouthGeometricGateOpen()` -- stage 1 of the tongue-out cascade | `TongueOutGateTest.kt` | ✅ Covered (9 tests -- under/at/above the threshold, 0f/1f bounds, for both gates). `jawOpenGateOpen()` is the only gate that actually blocks stage 1. `mouthGeometricGateOpen()` exists and stays tested but is diagnostic-only: a genuine "tongue out" hold can produce the same geometric signature as a pressed mouth (near-total overlap), that case is resolved by stage 3 rather than by this gate. Both this overlap and this gate's threshold were measured with an earlier, incorrect version of `mouthOpennessRatio()`: to be measured again before any new use. |
| `LipLandmarks.kt` | `mouthOpennessRatio()`, `mouthCrop()` | `LipLandmarksTest.kt` | ✅ Covered (11 tests -- crop framed from nose to chin in portrait, in landscape (face lying on its side in the image), with the head tilted or the phone upside down, same size when the mouth opens or the head turns, `null` if the mouth or the tongue area leaves the image, if the face is too far away (`MIN_MOUTH_CROP_SIZE_PX`) or if the points or image size are unusable; openness ratio relative to mouth width, identical in portrait and landscape, 0 when it can't be measured). The cropped square is aligned with the face, not with the image. The test points come from MediaPipe's reference face (`canonical_face_model.obj`), like `LipLandmarkIndices`, and not from the constants under test: swapped indices don't go unnoticed. |
| `MouthCropBitmap.kt` | `renderMouthBitmap()` -- cuts out the `mouthCrop()` square and straightens it, nose up | -- | ❌ Direct access to `android.graphics.Bitmap/Canvas/Matrix` -- same limitation as `CameraController.kt` below. All the geometry is in `mouthCrop()`, pure and tested. |
| `MouthColorAnalysis.kt` | `rgbToHsv()`, `isTongueColoredPixel()`, `tonguePixelRatio()`, `colorGateOpen()` -- stage 2 | `MouthColorAnalysisTest.kt` | ✅ Covered (18 tests, hand-derived HSV values). Mechanically functional on device but the color classifier itself is **not reliable** in practice (the threshold drifts too much session to session) -- see `TongueColorBaseline.kt` below. Functions stay pure/tested/logged, but `colorGateOpen()`/`adaptiveFired` no longer gate stage 3's triggering -- diagnostics only, computed when `TONGUE_DIAGNOSTIC_LOGGING` is on. Stage 2's thresholds were set on an earlier mouth crop and no longer hold for the current one. |
| `TongueColorBaseline.kt` | `TongueColorBaseline.next()`, `isElevated()` -- adaptive "no tongue" reference (same principle as `AdaptiveEarFloor`) | `TongueColorBaselineTest.kt` | ✅ Covered (6 tests -- first sample, EMA drift in the normal zone, no drift in the elevated zone, `isElevated` below/above the margin). Improves discrimination over a fixed threshold without making it reliable. Same as `MouthColorAnalysis.kt` above: no longer used as a blocking filter, diagnostics only. |
| `InferenceLoadMonitor.kt` | `InferenceLoadState.next()` (EMA), `isRunningHigh()` | `InferenceLoadMonitorTest.kt` | ✅ Covered (6 tests -- raw first sample, EMA convergence, `isRunningHigh` below/above the margin, false before the first sample). Feeds the tongue-out detection load warning. |
| `TongueEmbeddingClassifier.kt` | `trainTongueClassifier()`, `TongueClassifier.score()`, `classifyTongueScore()` -- stage 3, a small linear model learned from the calibration samples | `TongueEmbeddingClassifierTest.kt` | ✅ Covered (9 tests, on synthetic embeddings -- mouth wide open with the tongue in not taken for a tongue, tongue out recognized with the mouth slightly or wide open, a phase with more samples doesn't weigh more, training refused if a phase has too few samples, if sizes differ, if a value isn't finite or if all samples are identical, `null` score if the size doesn't match, `UNDECIDED` within the margin or without a score). The risk of a false `TONGUE_OUT` with the mouth open and the tongue in is mitigated by a dedicated calibration pose (`TongueCalibrationRecordingState.kt`), the remaining residual is filtered by the injection debounce (`TongueOutInjectionGate.kt`) -- network injection active. |
| `TongueEmbeddingHelper.kt` | `setup()`, `embed()` (GPU/CPU, `RunningMode.IMAGE`) | -- | ❌ Not testable in pure JUnit: wraps MediaPipe's native `ImageEmbedder`, same reason as `FaceLandmarkerHelper.setup()` above. |
| `TongueCalibrationRecordingState.kt` | `tick()`, `result()` -- calibration state machine (`PREPARE_TONGUE_OUT` → `RECORDING_TONGUE_OUT` → `PREPARE_TONGUE_IN` → `RECORDING_TONGUE_IN` → `PREPARE_MOUTH_OPEN` → `RECORDING_MOUTH_OPEN` → `DONE`) | `TongueCalibrationRecordingStateTest.kt` | ✅ Covered (9 tests -- phase sequence, exact boundaries of a pause and of a recording, samples kept separately for each pose, nothing recorded during a pause or at the start of a pose (`CALIBRATION_SETTLING_FRACTION`), last sample of a pose counted, time advancing even without an embedding, no-op after `DONE`/on `IDLE`, `result()` null before `DONE` or if a pose has too few usable frames). The three poses (tongue out, tongue in, mouth wide open with the tongue in) are each preceded by a preparation pause (`DEFAULT_CALIBRATION_PREPARE_DURATION_MS`, 3000ms) to give time to get into position before recording starts. All three recordings share the same duration multiplier (`CALIBRATION_RECORDING_MULTIPLIER`), to leave time to vary the gesture. |
| `TongueCalibrationSession.kt` | `start()`, `cancel()`, `tick()`, `finish()` -- the running calibration, started and cancelled on the main thread, advanced on the analysis thread | `TongueCalibrationSessionTest.kt` | ✅ Covered (7 tests -- a full calibration gives a model then goes back to idle; end reported without a model if no frame is usable; a cancel or a new start during a frame's computation, or a cancel during training, discards that computation; time elapsed since the previous calibration ignored; nothing runs before the start). Races between threads are replayed on a single one, at the exact moment they would hurt. |
| `TongueOutInjectionGate.kt` | `TongueOutInjectionState.next()`, `.confirmed()`, `.aged()`, `tongueOutInjectionShouldUpdate()` -- debounce before network injection (requires several consecutive `TONGUE_OUT` classifications, releases after one second without a new one) | `TongueOutInjectionGateTest.kt` | ✅ Covered (19 tests -- initial state, increment/reset per classification type, default and custom thresholds, an isolated frame isn't enough to confirm, a consecutive pair is (accepted trade-off), a sustained hold stays confirmed continuously, `UNDECIDED` doesn't switch off a confirmed tongue, release once `TONGUE_OUT_MAX_HOLD_MS` has passed without a new `TONGUE_OUT`, two `TONGUE_OUT` too far apart confirm nothing). Allows enabling network injection despite a residual of isolated false positives. `tongueOutInjectionShouldUpdate()` (5 of the 19 tests) ensures the counter only advances on frames where a classification actually happened -- the `embed()` throttle can skip a camera frame without classifying it. |
| `TongueOutDisplaySmoothing.kt` | `TongueOutDisplayState.next()` -- smoothing of the value displayed locally AND actually injected over the network (a hold countdown after the last positive detection, fed by the signal already debounced by `TongueOutInjectionGate.kt`, not the raw classification) | `TongueOutDisplaySmoothingTest.kt` | ✅ Covered (9 tests -- initial state, hold while the delay hasn't elapsed, expiry, accumulation over several non-positive frames, reset by a new positive, `TONGUE_IN`/`UNDECIDED`/`null` all treated identically as non-positive). Avoids a fast 1/0 flicker during a hold -- doesn't touch any decision of the cascade itself (the pure function is unchanged), only what's passed into it. |

## logging/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `LogFormatting.kt` | `formatLogLine()`, `maskIpAddresses()`, `appendWithRotation()`, `shouldPersist()` | `LogFormattingTest.kt` | ✅ Covered (13 tests -- line format with/without a call stack, IPv4 masking standalone/embedded in a message/multiple/absent, rotation under and beyond the size limit (keeps recent entries, never a partial leading line), level-threshold filtering). |
| `LogLevel.kt` | Enum (`VERBOSE`...`ERROR`, ordinal) | Exercised indirectly by `LogFormattingTest.kt` (`shouldPersist`) | ➖ No logic of its own to isolate, no invalid value possible for a Kotlin enum. |
| `AppLog.kt` | `v()`/`d()`/`i()`/`w()`/`e()` (real sink: `android.util.Log` + file) | -- | ❌ Depends on `BuildConfig.DEBUG`, `android.util.Log` and real disk access -- same category as the rest of this project's Android glue code. All the at-risk logic (formatting, masking, rotation, level filtering) is already covered separately in `LogFormatting.kt`; `AppLog` only orchestrates these pure functions before writing. |

## network/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `IFacialMocapSender.kt` | `toIFacialMocapName()`, `buildMessage()` (extracted `internal`, pure) | `IFacialMocapSenderTest.kt` | ✅ Covered -- this format is at risk of a silent bug if naming disagrees with the receiver's expected protocol (e.g. `eyeSquint`). |
| `IFacialMocapSender.kt` | `startListening()`, `send()`/`openSendSocket()` (socket part), `stopListening()` | -- | ❌ Depends on a real `DatagramSocket`/network thread -- needs an instrumented test or a fake socket. Not a priority, the at-risk part (the message format) is already covered separately. Includes disconnection detection (`connect()`/`startUdpLivenessProbe`), best-effort and not reliable depending on the network (see `NetworkUtils.kt` below), which never affects sending itself. |
| `VmcOscSender.kt` | `buildBundle()`, `serializeToBytes()` (extracted `internal`, pure), `newSendExecutor()` | `VmcOscSenderTest.kt` | ✅ Covered -- `buildBundle()` groups the `/Val` + `/Apply` messages into a single `OSCBundle`. `serializeToBytes()` works around a `NoSuchMethodError` on `OSCPortOut` under Android 11/API 30: tested with a full round trip, serializes a bundle then reparses it with `OSCParser` and compares the content -- JVM-level proof that the replacement produces valid bytes, not just that it compiles. `newSendExecutor()` ignores a frame arriving just after a disconnection, instead of throwing an exception that would close the app. |
| `VmcOscSender.kt` | `send()` (socket part), `connect()` | -- | ❌ Depends on a real `DatagramSocket`/UDP -- needs an instrumented test or a fake socket. The at-risk part (the bundle content AND its byte serialization) is already covered separately via `serializeToBytes()`. Same disconnection-detection note as `IFacialMocapSender.kt` above. |
| `NetworkUtils.kt` | `getLocalIpAddress()` | -- | ❌ Depends on the device's real network interfaces (`NetworkInterface.getNetworkInterfaces()`) -- environment-dependent, low value to mock for a simple local-IP read. |
| `NetworkUtils.kt` | `startUdpLivenessProbe()` (disconnection-detection `receive()` probe, shared by `VmcOscSender`/`IFacialMocapSender`) | -- | ❌ Depends on a real `DatagramSocket`/thread -- same limitation as the rest of this module. Its effect (detecting an unreachable target) doesn't trigger reliably depending on the network -- two surfacing mechanisms are in place (`send()`, then this `receive()` probe), neither reliably sees the ICMP error. Assumed best-effort, never blocks actual sending. |
| `VTubeStudioProtocol.kt` | JSON encoding/decoding of every VTube Studio Plugin API message (auth, parameter creation, injection) -- pure, kotlinx.serialization | `VTubeStudioProtocolTest.kt` | ✅ Covered. Includes decoding real server payloads (copied from the official docs) and tolerance to unknown fields (`ignoreUnknownKeys`). |
| `VTubeStudioConnectionState.kt` | `nextVTubeStudioConnectionState()` (pure state machine) | `VTubeStudioConnectionStateTest.kt` | ✅ Covered. All valid transitions, plus out-of-sequence events (ignored without crashing) and `Disconnect`/`SocketFailed` valid from any state. |
| `VTubeStudioSender.kt` | Real WebSocket socket (nv-websocket-client), driving the state machine in response to incoming messages | -- | ❌ Depends on a real `WebSocket`/VTube Studio server -- same limitation as `VmcOscSender.send()`/`connect()`. The at-risk part (JSON protocol, state transitions) is already covered separately. |
| `VBridgerFormulas.kt` | `rawArkitFormulas`, `vbridgerCompositeFormulas`, `activeFormulas()`, `evaluate()`, and every composite formula (`faceAngleX/Y/Z`, `eyeOpen`, `eyeGazeX/Y`, `mouthOpen`, `mouthSmile`, `mouthPuckerOut`, `mouthX`, `mouthShrug`, `mouthPressLipOpen`, `browY`, `brows`, `bodyAngleX/Y/Z`) -- ARKit-to-VBridger translation for VTube Studio, pure | `VBridgerFormulasTest.kt` | ✅ Covered -- registry structure (`rawArkitFormulas` size/creation-flag/`tongueOut` presence, `activeFormulas(false/true)` exclusive not additive, `evaluate()` ordering), neutral-face rest values matching VBridger's own documented defaults, non-neutral cases for the more elaborate formulas (`MouthSmile`, `MouthPressLipOpen`, `MouthX`), the `mouthDimpleLeft/Right` damping weight, direct-yaw-tracking (no redundant mirror-canceling negation) for `FaceAngleX`/`BodyAngleX`, and the VTS-axis-convention inversions for `FaceAngleZ`/`BodyAngleZ`/`EyeRightX`/`EyeLeftX`. |
| `GitHubReleaseCheck.kt` | `parseLatestReleaseJson()`, `parseVersionParts()`, `isNewerVersion()` -- update check, pure | `GitHubReleaseCheckTest.kt` | ✅ Covered (9 tests -- decoding a real GitHub payload, unknown fields ignored, invalid or incomplete JSON -> `null`, `v` prefix, missing segments read as zero, unreadable version -> no update reported). |
| `UpdateChecker.kt` | `fetchLatestRelease()` | -- | ❌ Real HTTP request to the GitHub API (`HttpURLConnection`) -- same limitation as the rest of this module. The at-risk part (parsing the response, comparing versions) is already covered separately in `GitHubReleaseCheck.kt`. |
| `LocalNetworkPermission.kt` | `isEnforcedOn()`, `NAME` -- local-network access permission, enforced from Android 17 on | `LocalNetworkPermissionTest.kt` | ✅ Covered (4 tests -- not enforced before Android 17, enforced from that version on, exact permission name). `isGranted()` depends on a real `Context` and stays untested. |

## camera/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `CameraController.kt` | `bindImageAnalysis()`, `requestSteadyFrameRate()`, `bindPreview()`, `processFrame()`, `copyImage()`, `acquirePooledBitmap()`, `releaseFrame()`, `peekPooledBitmap()`, `stop()` | -- | ❌ Depends on CameraX (`ProcessCameraProvider`, `ImageProxy`) and `android.graphics.Bitmap/Canvas` -- needs an instrumented test (CameraX ships a test `CameraXConfig`, but it's still a device/emulator test) or Robolectric with its graphics shadows. The bitmap pool is a sensitive spot (tracked by frame timestamp, never by `MPImage` identity; a frame never given back is a slot lost for good, and tracking freezes once all three are lost): a good instrumented-test candidate if the app grows further here. The pure parts are covered separately in `tracking/`: every frame given back exactly once (`LatestFrameWorker.kt`), choice of the frames to analyze and of the rate requested from the camera (`FramePacing.kt`). `peekPooledBitmap()` feeds the mouth crop of the tongue-out cascade. |

## capabilities/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `DeviceCapabilities.kt` | `DeviceCapabilities.looksHighEnd` | Exercised by `TrackingTierSelectorTest.kt` | ⚠️ Covered in practice (the tier-selection tests build `DeviceCapabilities` and check the resulting tier), but no dedicated test isolating `looksHighEnd` on its own. Worth adding if this heuristic grows more complex. |
| `DeviceCapabilities.kt` | `DeviceCapabilityDetector.detect()`, `isThermalThrottling()` | -- | ❌ Depends on `ActivityManager`, `PowerManager` -- needs Robolectric or an instrumented test. Polled continuously (`MainViewModel.startThermalPolling()`); the logic that consumes its result (rate reduction/ramp-up) is extracted into a pure function and tested separately, see `ThermalThrottle.kt` above. |

## sensors/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `DeviceOrientationTracker.kt` | `screenRollDegreesSince()`, `snapshotRotationMatrix()`, `uprightQuarterTurns`, `start()`/`stop()` | -- | ❌ Depends on real `SensorManager`/`SensorEvent` to be exercised end-to-end. The math part (phone roll since calibration, direction of the top of the image) they delegate to `RotationMath` is already covered by `DeviceMotionCompensationTest`. Low value to mock `SensorManager` just for this glue code. `start()`/`stop()` are called by `MainViewModel` on the lifecycle's `ON_START`/`ON_STOP` rather than once at init -- same note, non-testable glue code without Robolectric. |
| `IconOrientationTracker.kt` | `onOrientationChanged()` | -- | ❌ Direct wrapper around Android's `OrientationEventListener`, no logic of its own to isolate. |
| `BatteryMonitor.kt` | `onReceive()` | -- | ❌ Direct wrapper around `BroadcastReceiver`/`ACTION_BATTERY_CHANGED`, needs an instrumented test to simulate a real broadcast. |

## settings/

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `AppSettingsStore.kt`, `ConnectionSettingsStore.kt` | DataStore getters/setters (including `faceMeshOverlayEnabled`, `persistBlendshapeSelectionEnabled`, `persistedBlendshapeSelectionNames`, `debugForceGpuUnavailable`, `tongueOutDetectionEnabled`, `tongueReferencesCalibrated`, `tongueCalibrationRecordingDurationMs`, `tongueClassificationMargin`) | -- | ❌ Depend on `Context`/DataStore Preferences -- need Robolectric (with an in-memory `PreferenceDataStore`) or an instrumented test. A good candidate for a future pass: the logic (read a key, default value if absent, write) is simple but entirely uncovered today. |
| `TongueCalibrationStore.kt` | `load()`, `save()`, `clear()` -- CSV persistence of the model learned during calibration, stage 3 | `TongueCalibrationStoreTest.kt` | ✅ Covered (7 tests -- depends only on `java.io.File`, testable in pure JVM despite living in the `settings/` package, unlike `AppSettingsStore`/DataStore). A missing, truncated or older-format file reads back as "never calibrated", and a calibration made with the earlier mouth crop is deleted. `save()` formats floats with an explicit `Locale.ROOT` -- without it, under French locale, the decimal comma collides with the CSV separator and the calibration can no longer be read back after an app restart. A regression test under French locale is included. |
| `AppLanguage.kt` | `appLanguageFromTag()` (pure tag/enum mapping) | `AppLanguageTest.kt` | ✅ Covered. Building the real `LocaleListCompat` and calling `AppCompatDelegate.setApplicationLocales()` (in `MainViewModel.setAppLanguage()`) remain untested, same limitation as the other Android-framework touch points listed in this document. |

## ui/ (Compose)

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `MainViewModel.kt` | Orchestration (camera, sensors, network, DataStore, power-save timer...) | -- | ❌ Depends on `AndroidViewModel`/`Application` and every component above. Deliberately kept "thin": its trickiest logic (calibration composition) has been extracted into `RotationMath.composeCalibratedEuler`, tested separately -- a strategy to keep following for any new logic added to the ViewModel. |
| `MainViewModel.kt` | `initializeTracking()` idempotency (`trackingInitJob` guard) | -- | ❌ A meaningful test would require instantiating a real `MainViewModel` (Application, ActivityManager...) and calling `initializeTracking()` twice -- needs Robolectric. A short guard (a single loading job, awaited by every caller), low regression risk; worth covering if Robolectric is introduced for other needs (e.g. `AppSettingsStore`). |
| `MainScreen.kt` | Attaching `IconOrientationTracker`/`BatteryMonitor` to the lifecycle (`ON_START`/`ON_STOP`) | -- | ❌ A Compose composable observing a real `Lifecycle` -- needs a Compose UI test or Robolectric to simulate lifecycle transitions. Verified manually. |
| `MainScreen.kt`, `MainHud.kt`, `SettingsScreen.kt`, `AdvancedSettingsScreen.kt`, `ConnectionSettingsScreen.kt`, `DisplaySettingsScreen.kt`, `ComfortSettingsScreen.kt`, `ExperimentalFeaturesScreen.kt`, `BlendshapesScreen.kt`, `BlendshapePanel.kt`, `VtsFormulasScreen.kt`, `TongueCalibrationScreen.kt`, `LoadingScreen.kt`, `ConfirmationDialog.kt`, `ClickBlocking.kt`, `PowerSaveOverlay.kt`, `LowBatteryAlert.kt`, `FaceMeshOverlay.kt`, `Theme.kt` | Composables | -- | ❌ Out of scope for JVM unit tests: need either Compose UI tests (`androidx.compose.ui.test`, instrumented or Robolectric) or manual verification. `AdvancedSettingsScreen.kt` merges the former `DiagnosticsScreen.kt`/`LoggingSettingsScreen.kt`; `BlendshapesScreen.kt` is the former `BlendshapeSelectionScreen.kt`, promoted to a top-level settings category. `ClickBlocking.kt`/`ConfirmationDialog.kt` have no logic of their own to isolate (a `clickable {}` no-op consumer, a generic Material `AlertDialog` wrapper). |
| `LandmarkProjection.kt` | `toScreenPoint()` (normalized -> screen projection, `PreviewView`-style centered crop when the image/canvas ratio differs, with/without mirroring, fallback if image dimensions are unknown) | `LandmarkProjectionTest.kt` | ✅ Covered -- the only math part of the mesh overlay (see `FaceMeshOverlay.kt` above, which uses it but stays itself out of JUnit scope). Handles a screen/camera-image ratio mismatch (e.g. phones with an unusual screen aspect ratio) so the mesh doesn't drift/squash on screen. |
| `MeshOverlayVisibility.kt` | `computeMeshOverlayVisible()` | `MeshOverlayVisibilityTest.kt` | ✅ Covered (8 tests -- full truth table of the 3 boolean inputs: overlay setting, power-save mode, keep-in-power-save). |
| `DebugPanelUnlock.kt` | `DebugPanelUnlockState.registerTap()` | `DebugPanelUnlockTest.kt` | ✅ Covered (pure function, no Android dependency -- consecutive-tap counting within a time window, reset outside the window, inclusive bound, no-op once unlocked). |
| `RotationBucket.kt` | `snapToRotationBucket()` | `RotationBucketTest.kt` | ✅ Covered (6 tests -- the 4 tier boundaries {0,90,180,270} and normalizing out-of-[0,360) values). Used for the cosmetic rotation of the blendshape panel (`MainScreen.kt`) and of the tongue calibration screen (`TongueCalibrationScreen.kt`). |

## Root

| File | Covered element | Test(s) | Status |
|---|---|---|---|
| `MainActivity.kt`, `MoCapApplication.kt` | Android lifecycle (`MoCapApplication.onCreate()` also initializes `AppLog` -- a direct call with no logic of its own to isolate) | -- | ❌ Pure Android entry points, testable only via an instrumented test. |

## Current state

41 test files, all pure JVM (no device/emulator required): `RotationMathTest`,
`DeviceMotionCompensationTest`, `TrackingTierSelectorTest`, `BlendshapeCatalogTest`,
`FaceLandmarkerHelperTest`, `LatestFrameWorkerTest`, `FramePacingTest`, `IFacialMocapSenderTest`,
`VmcOscSenderTest`, `LandmarkProjectionTest`, `MeshOverlayVisibilityTest`, `ThermalThrottleTest`,
`DebugPanelUnlockTest`, `CalibrationAnomalyTest`, `BlendshapeStabilityTest`,
`VTubeStudioProtocolTest`, `VTubeStudioConnectionStateTest`, `AppLanguageTest`,
`EyeAspectRatioTest`, `EyeBlinkCorrectionTest`, `OneEuroFilterTest`, `AdaptiveEarFloorTest`,
`LogFormattingTest`, `BrowRaiseTest`, `MirroringTest`, `BlendshapeWeightingTest`,
`TongueOutGateTest`, `LipLandmarksTest`, `MouthColorAnalysisTest`, `TongueColorBaselineTest`,
`InferenceLoadMonitorTest`, `TongueEmbeddingClassifierTest`, `TongueCalibrationRecordingStateTest`,
`TongueCalibrationSessionTest`, `TongueCalibrationStoreTest`, `TongueOutDisplaySmoothingTest`,
`TongueOutInjectionGateTest`, `RotationBucketTest`, `VBridgerFormulasTest`,
`GitHubReleaseCheckTest`, `LocalNetworkPermissionTest`. They cover the entirety of the logic
identified as the most fragile math/formatting (rotation/calibration -- including mirror mode and
phone rotation, direction of the top of the image given to MediaPipe, blendshape name mapping, eye
gaze, tier selection (including its manual override), frames to analyze and rate requested from the
camera, frame hand-off to the analysis thread, OSC message grouping, mesh screen projection, overlay
visibility, thermal-throttling response, debug-mock-panel unlock, calibration-anomaly detection,
VTube Studio Plugin API protocol and state machine, its ARKit-to-VBridger formula translation,
in-app language mapping, Eye Aspect Ratio and its anti-leak/smoothing correction for blink
reliability, generic adaptive-cutoff filter, self-adaptive per-eye "closed" EAR reference, log
formatting/masking/rotation, geometric brow height, per-blendshape weights, the blendshape panel's
cosmetic rotation bucketing, update check, Android 17 local-network permission, the tongue-out
detection cascade -- jawOpen gate, mouth crop, color analysis, adaptive color reference,
inference-load monitor, stage-3 classification learned from a personal three-pose calibration,
debounce before network injection), relying on a few pure-function extractions (`internal`
visibility) that change no behavior.

## Tracking mesh overlay (toggleable option)

Optional overlay of MediaPipe's 478-point facial mesh onto the camera preview, toggleable from
settings (persisted). Follows the same principle as the rest of the app: the only math part -- the
projection of a normalized point into screen space, with a mirror effect to match the preview -- was
written TDD-first (`LandmarkProjectionTest.kt` before `LandmarkProjection.kt`) and isolated from the
composable that uses it (`FaceMeshOverlay.kt`, not testable in pure JUnit).

Manual on-device verification note: the projection assumes the layer fills the whole screen, like
the preview, and reproduces `PreviewView`'s default centered crop from the dimensions of the image
analyzed by MediaPipe -- if the points don't line up exactly with the on-screen face (a slight
offset or scale mismatch), this is the first place to look.

## Lifecycle and double-init-call -- no dedicated test, reason documented

Two topics -- sensors/battery not tied to the lifecycle, and `initializeTracking()` not guarded
against a double call -- contained no pure logic to extract, only Android glue code (`Lifecycle`
observation, a guard on a shared loading job). Implemented directly, without a red/green JUnit step
beforehand, with the reason documented here instead of silence. Manual verification recommended
after relaunching the app: background the app for a few seconds then return to it, and confirm
tracking resumes normally (sensors properly restarted) without a full restart.

## Rule going forward (TDD)

For any new feature or fix: 1) write the test describing the expected behavior first (it must fail),
2) write the minimal code to make it pass, 3) update this document (a new row in the relevant
module's table, or a new section). If a function contains non-trivial logic mixed with Android code
(as was the case for calibration or eye gaze), extract it into a pure function first (`internal` if
it's not part of the public API) before writing it -- this is what made it possible to cover almost
all of this app's at-risk logic without Robolectric or an instrumented test.
