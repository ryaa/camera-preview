# Example-app end-to-end runs

Four scripts drive the example app through its automation entry point,
`window.__cameraPreviewHarness`, so an automated run executes the same code a manual tap does.
They need Node 22 or newer and nothing else: no test framework and no extra packages.

| Script | Target | What it is evidence of |
|---|---|---|
| `android-baseline.mjs` | Android emulator or device, over `adb` and the WebView's DevTools socket | What the plugin's Android backend does: every method and option, geometry measured from screenshots, concurrency, lifecycle, permissions, recording |
| `android-camerax.mjs` | The same | What the CameraX backend promises beyond the recorded baseline: capture shape, size and quality arguments, EXIF, rotation, the selected streams, a burst |
| `web-smoke.mjs` | Headless Chrome with a fake camera | The shared example app and the web implementation |
| `ios-smoke.mjs` | iOS simulator (no camera) | The example app builds, launches and renders on iOS, and every call settles or is reported as unsettled |

A build that compiles, or a screenshot nobody measured, is not camera evidence. The simulator and
web runs say nothing about a native camera, and nothing here replaces a physical device for flash,
focus, image quality or vendor behaviour.

## Results

Every run writes `results.json`, `summary.md` and its artefacts (untouched image bytes, screenshots,
logs) to `e2e/out/<run>/`, or to the folder given with `--out`. Each check has a status
(`passed`, `failed`, `blocked`, `not run`, `unsupported`) and a type:

- **baseline** — behaviour of the current implementation that a replacement has to reproduce, or
  change only by a recorded decision.
- **known-defect** — an existing defect the run is expected to reproduce. `passed` means it was
  observed as recorded; `failed` means the behaviour changed.
- **harness** — a check of the harness itself, for example that the in-app image reader and the
  host's independent reader agree.

The exit code is 0 only when no check failed. A complete Android run additionally needs a snapshot
to compare with: without one it ends with a `blocked` snapshot check and a non-zero exit code.

What the checks do not show:

- A lab check passes when no call is left unsettled within its deadline. JavaScript cannot see
  whether the native side tried to settle a call twice; the plugin's coordinator and router unit
  tests are the evidence for that.
- The readiness samples taken while `start()` is pending are logged, not asserted. They are not
  evidence of when the first frame arrived.
- The coverage check says that every method and option was *sent* at least once. It does not say
  that the effect of every option was verified.

## Android baseline

```sh
npm run build:dev:android:sync                # web bundle + cap sync
(cd android && ./gradlew assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
node e2e/android-baseline.mjs                 # or: npm run e2e:android
```

The device is selected the way `adb` does it (`ANDROID_SERIAL`, or the only one connected). An
emulator must have cameras: start it with `-camera-back emulated -camera-front emulated`. Adding
`-read-only` leaves the AVD untouched, and `-no-audio` keeps the host microphone out of it.

| Option | Meaning |
|---|---|
| `--out <dir>` | Where to write the results |
| `--only A,F1` / `--skip T,U` | Run or skip cases by id. A partial run neither compares nor records the snapshot |
| `--record` | Create or replace the snapshot for this device configuration from this run |
| `--extend V,R4` | Add the named cases to an existing snapshot if it does not have them yet; compare everything else |
| `--accept <check ids>` | Checks that may be failed or blocked in a run that is recorded or used to extend |
| `--port <n>` | Local port forwarded to the WebView (default 9222) |
| `--expected-changes <file>` | Judge a backend other than the recorded one: see "Judging another Android backend" below |

Besides the checks, the run produces a **snapshot**: every outcome, rejection message, image format,
encoded size and EXIF orientation it saw, without timings or payload sizes. It is compared with
`e2e/baseline/android-<device key>.json`, where the key is the API level, the display size and the
density. A difference means the behaviour of the backend changed on that configuration; whether that
is a regression or an intended change is a decision, and the snapshot is re-recorded only after it
has been made.

A snapshot is written only on request:

- Without `--record` or `--extend` the run compares and never writes. If there is no snapshot for
  the device configuration, the snapshot check is `blocked` and the run fails; the behaviour it saw
  is not accepted as a reference by default.
- `--record` creates or replaces the snapshot. Use it on the backend that is to be the reference
  (today: Camera1), not on the one being judged.
- `--extend <cases>` is for a case that was added to the runner after the snapshot was recorded. It
  appends the named cases and compares every other case as usual; a case the snapshot already has is
  never replaced, and nothing is written if a recorded case differs.
- Neither writes when the run has failed or blocked checks, because such a run must not become the
  reference. A check that is expected to be blocked on a device (for example `I/default-is-rear`
  where both cameras look alike) can be named with `--accept`.

Cases `T` and `U` revoke permissions, which restarts the app; `R3` and `U` are expected to end the app
process with the current backend, and the run relaunches it. Cases `S` and `V` turn the display with
`settings put system user_rotation` and turn it back.

Case `R2` asserts that a recording limited with `maxDuration: 1500` lasts between 1.0 and 2.5 s
although `stopRecordVideo()` is called only after 4 s: half a second under the limit for frames lost
while the encoder starts, one second over it for the recorder to notice the limit and finalise the
file. The duration itself is not part of the snapshot. Case `R4` records what `captureSample()` and
`capture()` answer once a recording has passed its `maxDuration` and before `stopRecordVideo()`.
Case `V` measures the native preview after each turn of the device and compares it with the
rectangle the harness expects. For its wide rectangle it also allows the automatic stop for one
turn: that turn leaves the rectangle as it is but takes away the room for the controls, and the
check is that the countdown is armed all the same.

The run turns off the harness's automatic stop (it needs no controls), and after each case it notes
when the app was paused by something outside the run — a system dialog shortly after an emulator
has booted, for example — because such a pause can change what a call answers. Let a freshly booted
emulator settle for a minute before starting a run.

## Judging another Android backend against the recorded baseline

The snapshots under `e2e/baseline/` describe the Camera1 backend. A replacement backend is not made
to pass by re-recording them. It is run with an expected-change manifest:

```sh
node e2e/android-baseline.mjs --expected-changes e2e/expected-changes/android-camerax-stage3a.json
```

The manifest lists every difference the backend is meant to show, each under the decision or
correction it implements: pattern rules for what is the same on every device (for example the fixed
rejection of a method the migration has not reached yet) and, per device configuration, the exact old
and new value of each path that changes (picture sizes, mostly). A rule names the case or the call it
is about and the exact new value: an error is accepted only on the path of the method that was called
and only with that method's own message. A rule whose path begins with a wildcard is refused, because
"any error anywhere with this text" would turn a failure of a working call into an expected change.
The run then sorts what it saw:

- a difference or a failed check the manifest names is reported as `changed`, with its decision;
- one the manifest does not name fails the run — it is a regression until someone decides otherwise;
- a named change that did not happen fails the run as well;
- a blocked or skipped check is never counted as changed or passed.

`expected-changes.md` in the output folder shows the totals per decision first and then every single
item. Decisions listed as `temporary` in the manifest are limitations of an intermediate migration
stage; the stage that removes a limitation removes its entries. A run with a manifest never writes a
snapshot, and `--record` / `--extend` are refused together with it. If the manifest names a
`backendMarker`, the run also checks that the device log contains it, so that a run cannot be judged
with the manifest of a backend that was not the one installed.

A new device configuration needs its own block of exact values. Take them from a run you have looked
at, and check each new picture size against the stream and the rectangle the backend logged — do not
copy a run's output into the manifest unread.

## Android CameraX checks

```sh
node e2e/android-camerax.mjs                  # or: npm run e2e:android:camerax
```

Checks that only the CameraX backend can meet, through the same automation entry point: the picture
of a capture has the shape of the preview rectangle measured in a screenshot and stays under the
default pixel ceiling, in both EXIF modes, as base64 and as a file, for both lenses; what `width`
and `height` mean; `quality` (the quantisation table read from the bytes changes with it); the EXIF
orientation at several display rotations and the absence of EXIF in normalised output; a fixed-size
rectangle while the device is turned, for both lenses, with a capture and a sample after each turn;
the footer preset (`paddingBottom` with the height omitted, in front of the page and behind it);
which preview stream was selected; and a burst of captures with memory samples. `--only` and `--skip`
take case ids, `--burst <n>` sets the length of the burst. `measurements.json` holds the sizes,
timings and memory samples.

Samples have cases of their own. `sample`: for both lenses, with and without `storeToFile`, a sample
is base64 JPEG without EXIF, is the visible region of an analysis frame turned upright, and shows
what the preview shows; the first sample of a session and the first after the stream was idle for
more than three seconds each resolve within 500 ms as the page sees it, and the device log shows the
analyzer being installed, kept, released and installed again. `sample-quality`: 20, 100, 20, omitted
and 0 in one session, and the rejection of a value outside 0–100. `sample-rate`: five samples a
second for a minute (`--sample-seconds <n>`), all resolved, with no image-queue warning in the device
log.

`large-request` asks for 8000 x 6000 from four rectangles (the whole screen, a square, one a little
less elongated than 16:9, and an upright one of exactly 3:4, which a 4:3 stream fills whole). What has to happen depends on the camera, so the run works it out
first, on the host, from the still sizes the session logged when it bound (`lib/still-streams.mjs`):
when a size on offer can be counted on for more of the rectangle than the bound one shows, the first
request has to bind that size once - the call is held until the new stream shows a frame - and the repeat must not bind
anything; when none does, nothing may be rebound and the backend has to log the visible part and the
picture size it returned instead. Either way the picture is the whole visible part of the stream
that is bound afterwards, inside the box, with the rectangle's aspect, and a capture without both
dimensions afterwards is under the default ceiling. On a device where a rebind happens the run also
calls `stop()` while a capture waits for the larger stream.

Both Android runs turn the display by switching automatic rotation off and setting the rotation.
They read the two settings first and put them back when they end — also when they fail or are
interrupted (`lib/rotation.mjs`) — so a device is left as it was found.

### Picture content: the test scene

A photo can have exactly the right dimensions and still show the wrong part of the frame, or show it
turned or mirrored. To check that, the camera has to look at something that does not move and has no
symmetry. `camera-scene.mjs` writes such a picture, and an emulator can use it as its camera:

```sh
node e2e/camera-scene.mjs /tmp/camera-scene.png
emulator -avd <name> -camera-back imagefile:/tmp/camera-scene.png -camera-front imagefile:/tmp/camera-scene.png
node e2e/android-camerax.mjs --require-scene
```

The scene (`lib/scene.mjs`) is a red-to-the-right, green-to-the-bottom background with marks that are
the only blue in it: dots at places that follow no pattern, a different bar near each edge, a cross in
the centre and a letter F. For each compared capture the run cuts the preview rectangle out of a
screenshot, lets the WebView decode the photo (without its EXIF segment, so that nothing is turned on
the way), turns the pixels as the photo's Orientation tag says, and finds the marks in both
(`lib/landmarks.mjs`). Every mark clear of the border must be at the same place in both — the same
fraction of the width and of the height, within 1 % — and have a similar size. The same photo
mirrored, upside down, shifted by 5 % and enlarged by 8 % must each be rejected, or the comparison
could not have told a wrong photo from a right one in that view.

The front camera's preview is a mirror image. Its normalised photo is mirrored the same way and is
compared as it is; its EXIF-preserving photo holds the sensor's pixels, which are not mirrored, and
is compared after mirroring it. A sample is never mirrored and has no EXIF: the rear camera's is
compared as it is, the front camera's after mirroring it.

The whole photo is compared with the whole preview on screen. The photo is of the rectangle the
plugin laid out, and the run checks that this rectangle is what is visible: it reads the rectangle
the backend logged, places it on screen from the calibration and the `x`/`y` of the call, and
compares it with the preview measured in the screenshot, edge by edge, with two pixels of rounding.

The preview is measured against a one-colour page. Before each such screenshot the run asks the page
whether it has rendered that colour (`lib/backdrop.mjs`): on a busy device the page can take longer
than a fixed pause, and a screenshot taken before then shows the page's controls and measures the
whole window. A page that does not render it in time stops the case with that reason.

Two runners side by side need a host port each (`--port`): both default to 9222, and `adb forward`
hands a port to the device that asked last.

A rectangle that reaches beyond the visible preview — a preview that is partly off screen — **fails**
the check, on any device and in any case, unless it is a recorded exception. The exceptions are in
`expected-changes/android-camerax-framing-exceptions.json`; each names a device configuration, a
case, the captures, both sizes, and the overflow at each edge with a rounding tolerance (at most
4 px). For a clipping that matches an entry exactly, the run reports two things:

- the whole-photo check, which does not pass there, as `changed` under the decision the entry names,
  with the size of the difference;
- a second check, `…-visible-region`: the preview matches the part of the photo that corresponds to
  it, and does not match that part taken at the opposite edge or for twice the overflow.

A clipping on another device or in another case, at another edge, or larger or smaller than
recorded, is not an exception and fails (`lib/framing.mjs`, `test/framing.test.mjs`).

There is one entry: on the API 34 emulator's Pixel 6 profile, a preview started upright without a
size is 2400 x 1080 after a turn to landscape (the rule recorded for the old backend exchanges the
measured sides and fixes them), while the landscape window is 2272 px wide because it stays clear of
the camera cutout. 128 px, 5.33 % of the rectangle, are off screen at its right edge, and the photo
contains that strip. The entry goes away when the deferred geometry decision (D19) changes the rule.

Each compared pair is kept in the output folder: `<case>-<name>-preview.png` (the preview rectangle
as it was on screen), `<case>-<name>.jpg` (the photo, untouched) and `<case>-<name>-landmarks.json`
(the rectangle's bounds in the screenshot, the bands the system draws on, and every pair of marks).

With any other camera picture — the emulator's default moving scene, a webcam — these checks are
reported as not run. `--require-scene` makes a missing scene a failure instead, so that a run that
was meant to compare content cannot pass without doing so. The recorded Camera1 snapshots were taken
with the emulator's default cameras; run `android-baseline.mjs` with those, not with the scene.

An emulator shows the image file upright for the device's orientation and, held upright, only a part
of it. Physical cameras are not covered by this: lens distortion, autofocus and exposure need a device
and a printed chart.

### The Orientation tag

In EXIF-preserving mode the plugin returns the pixels in the order the camera delivered them and
tags the rotation they still need. What is promised is the picture as displayed, not the order of the
encoded pixels: for pixels in the sensor's order the tag is the code of the frame's rotation (1, 6, 3
or 8); for a JPEG the camera had already turned it is the code of what is left, usually 1. The checks
therefore require the tag to be the code of the rotation the backend logged as left to do, and show
by the scene's marks that the displayed picture is the right way up — at a display rotation of 270°
this is a frame that needs a half turn, whose size cannot show a mistake. A display that is itself
upside down (180°) is a different case; the emulator does not take that rotation, and it is listed as
not run here.

### Memory

The burst case reads `dumpsys meminfo` before the preview exists, while it runs, every five captures,
after the burst and after `stop()`. A reading that is missing makes the checks built on the series
inconclusive (`blocked`); it is never counted as zero. What the processing holds at its largest is
read inside the process and logged with every capture (`mem[…]`): the bytes of the bitmaps, and the
used Java heap and allocated native heap at that moment and at the start of the same capture. The
process-wide peak inside that window of some tens of milliseconds is not measured.

## Web smoke

```sh
npx ng build --configuration development
node e2e/web-smoke.mjs                        # or: npm run e2e:web
```

Chrome is taken from `CHROME_BIN`, or from its default location. The script serves `www/browser`
itself and removes its temporary browser profile afterwards.

## iOS simulator smoke

```sh
npx ng build --configuration development && npx cap sync --inline ios
xcodebuild -project ios/App/App.xcodeproj -scheme App -configuration Debug -sdk iphonesimulator \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath <dir> CODE_SIGNING_ALLOWED=NO build
node e2e/ios-smoke.mjs --app <dir>/Build/Products/Debug-iphonesimulator/App.app --runtime 26.5
```

No debugger can be attached to the simulator's WebView from a script, so this run uses the app's
autorun file instead. The script copies the built app, writes a plan into the copy's
`public/assets/harness-autorun.json`, installs and launches it on a temporary simulator, and reads
the results from the app's console. The file committed in `src/assets/` has `"enabled": false`, so a
normal build runs nothing on launch.

Without `--device <udid>` the script creates a simulator and deletes it at the end. `--runtime`
selects the iOS version; without it the newest installed runtime is used.

Only screenshots taken by the run itself count for its checks. Each capture first removes the file
it is about to write, so in a reused output folder a screenshot of an earlier run can neither satisfy
a check nor be mistaken for a new one.

## Unit tests

```sh
npm run test:ci        # ng test --watch=false --browsers=ChromeHeadless
npm run test:e2e       # node --test "e2e/test/*.test.mjs"
```

The first covers the pure harness modules (option model, presets and rotation geometry, capability
table, image inspector, result classifier, event log), the service that wraps every plugin call
(including which results may still be published, and which calls may still change the recording
state, after a reset or a restart), the control-recovery rules of the page, the automation entry
point, and the page. The second covers the runners' own helpers: the snapshot comparison and the
screenshot tracker.
