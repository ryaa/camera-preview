# Example-app end-to-end runs

Four scripts drive the example app through its automation entry point,
`window.__cameraPreviewHarness`, so an automated run executes the same code a manual tap does.
They need Node 22 or newer and nothing else: no test framework and no extra packages.

| Script | Target | What it is evidence of |
|---|---|---|
| `android-baseline.mjs` | Android emulator or device, over `adb` and the WebView's DevTools socket | What the plugin's Android backend does: every method and option, geometry measured from screenshots, concurrency, lifecycle, permissions, recording |
| `android-camerax.mjs` | The same | What the CameraX backend promises beyond the recorded baseline: capture shape, size and quality arguments, EXIF, rotation, the selected streams, a burst, and video recording — the files, how often each call was settled, the microphone dialog |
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

Cases `T` and `U` revoke permissions, which restarts the app; `R3` and `U` ended the app process
with the Camera1 backend the snapshots were recorded with, and the run relaunches it when that
happens. The `R` cases grant the microphone permission and leave it granted. Cases `S` and `V` turn the display with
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
node e2e/android-baseline.mjs --expected-changes e2e/expected-changes/android-camerax-stage3c.json
```

The manifest lists every difference the backend is meant to show, each under the decision or
correction it implements: pattern rules for what is the same on every device (for example the message
a call made during a recording is rejected with) and, per device configuration, the exact old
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
stage; the stage that removes a limitation removes its entries. The stage 3C manifest has none:
every method is implemented, and no rule accepts a method that is turned away as unavailable. A run with a manifest never writes a
snapshot, and `--record` / `--extend` are refused together with it. If the manifest names a
`backendMarker`, the run also checks that the device log contains it, so that a run cannot be judged
with the manifest of a backend that was not the one installed.

A new device configuration needs its own block of exact values. Take them from a run you have looked
at, and check each new picture size against the stream and the rectangle the backend logged — do not
copy a run's output into the manifest unread.

## Android CameraX checks

```sh
node e2e/android-camerax.mjs                  # or: npm run e2e:android:camerax
ANDROID_SERIAL=emulator-5554 node e2e/android-camerax.mjs    # with more than one device attached
```

This run works on a test emulator only, and on one device from its first command to its last
(`lib/target.mjs`). It starts and stops the app, changes two system settings and makes the system
refuse the camera, so it settles which device that is done to before it does any of it:

- The device is chosen once: `ANDROID_SERIAL` when it is set, otherwise the only device
  `adb devices` lists. With several devices and none named the run ends; it does not let adb pick.
- It has to be a verified test emulator — a serial of the form `emulator-<port>` and the four
  properties listed under "What a run changes about the device" below — and it has to say which
  boot of which device it is (`/proc/sys/kernel/random/boot_id`). A phone, a device whose
  properties cannot be read, and a device that is offline or unauthorised are refused.
- Every adb command after that names the serial (`adb -s <serial> …`): the ones that read, the
  ones that write, the ones that put something back, and the ones the signal handlers send. A
  device that is unplugged, or replaced by another one, is not followed.
- A serial is not a device: an emulator started on the port of one that was stopped answers under
  the same serial. So the run stays on one instance as well — the boot it read the boot id of —
  and one guard in `lib/adb.mjs` stands in front of every command from then on. What runs on the
  device (`shell`, `exec-out`, `logcat`) carries the check in the same shell line and is carried
  out only where the boot id is the pinned one; what adb does on the host or through the console
  (`forward`, `emu`) is preceded by one such check, and the events of a two-finger gesture by one
  check before the gesture and one after it, not one per event. The page behind the forwarded port
  is only attached to after such a check. Reads are guarded like writes, so no answer the run goes
  by comes from another instance.
- When the instance is gone, answers with another boot id, or does not say which boot it is, the
  run ends there: `android-camerax: the run stops here: … Nothing more is asked of whatever answers
  as emulator-<port>`, exit code 1. No retry, no optional read and no recovery step goes on with
  whatever answers now — it is not attached to, reset, rotated, touched, started or forwarded to.
  An app that dies on the same instance is still started again as before. What the run changed is
  put back only on the instance that is positively the one it changed; otherwise it is reported
  (`cleanup FAILED …`, `android-camerax: NOT put back: …`) and nothing is written. A port that
  was forwarded on the host is left as it is in that case; `adb forward --remove tcp:<port>`
  removes it.

When the device is refused the run ends with exit code 2 and one line that says why, before the
app is launched and before anything is written (`android-camerax: the device R58… is not a
verified test emulator (…)`). `android-baseline.mjs` is not affected: it selects its device the way
`adb` does, as described above.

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

### Flash, opacity, touches and the host activity

Six cases are about the controls of a running preview and what it does to the activity that hosts it. They read what the session logged for a
step — each step is preceded by a mark the run writes into the device log, and only the lines after
the mark count — and they look at the screen. A call that resolves is not taken as proof of anything
else: that a flash fired, a torch was lit or a lens moved cannot be seen from here and is not claimed.

`flash`: for both lenses, the list `getSupportedFlashModes()` answers against the flash unit the
session logged (four modes with one, an empty list without); every mode and a capture in it; values
that are no mode, in the wrong case, empty, missing or not a string; two changes asked for in one
turn; `flip()`, a new session and HOME-and-back. On a lens without a flash unit every mode is
rejected, `off` included, and the checks that need a mode other than `off` are listed as not run with
the reason.

`opacity`: both lenses, in front of the page and behind it, with and without `enableOpacity`. The
alpha on screen at 0.5, 0 and 1 is worked out from three screenshots (`lib/blend.mjs`): the preview
at full strength, what is behind it (the magenta backdrop in front of the page, the window's own
background behind it) and the mixture. When the two screenshots at full strength are the same
picture the pixels themselves are fitted and the limit is narrow (0.46 to 0.54); a camera whose
picture moves gets the mean colours and a wider one (0.38 to 0.62). The page around or above the
preview must stay at full strength, and at alpha 0 `isCameraStarted()`, a capture and a sample must
answer as at alpha 1. Without `enableOpacity` every call must resolve and the screen must not change.
Once, values the form of the app would not send (2, -0.5, a string, `null`, nothing) go straight to
the bridge, the alpha is followed over a `flip()`, and a new session must begin opaque.

`gestures`: real touches. A tap, a drag, a long press and BACK are sent with `adb shell input`. Two
fingers are sent through the emulator's console (`adb emu event send`, `lib/touch.mjs`) as multi-touch
reports for the virtual touch screen, because the shell may not write to the input device itself.
Whether the device is an emulator is not asked a second time for this: the touch helper is given
what the run verified when it chose its device, and a property that cannot be read later does not
turn the emulator into a phone. Since the run only works on a verified emulator, nothing here is
"not supported by the device": when no pinch can be sent — the touch screen is not found in
`getevent -lp`, or the fact was not passed on — the pinch checks are left out and that fails the
case (`gestures/pinch-input`): the device could take the pinch, the run did not manage to send it.
Without `enableZoom` a tap
and a pinch must ask the camera for nothing. With it, in front of the page: a tap asks for focus at
the point of the view that was touched, a tap beside the preview or on a button of the page does not
and the button is clicked, a text field keeps the keyboard focus, a drag and a long press are no tap,
a pinch to twice the distance doubles the ratio inside the lens's range and a pinch on the page does
nothing, and BACK reaches the app. Behind the page, with the footer preset (`paddingBottom: 56`,
height omitted, `toBack: true`) and a small panel of the run's own — a button, a text field and
something to scroll — over the preview: the page keeps its clicks, scrolling and typing, a tap in the
footer is the page's alone, and the camera is asked for focus where the page is touched over the
preview, as Camera1 did. Last, the ratio must survive a turn of the display and HOME-and-back and be
forgotten by `flip()` (`zoom-kept`). On a lens whose zoom range is 1 to 1 the pinch must end with no
request, and the checks that need a ratio are listed as not run.

What may leave a zoom check out, and what may not (`lib/zoom-reading.mjs`). The range of the lens is
read from the line the session logs when a pinch ends. A range that was read and has no room in it
is a fact about the camera, and `zoom-kept` and `zoomed-large-request` are then listed as not run
with the range. That is the only reason. Every pinch the run sends into the preview of a session
with `enableZoom` is read in the same way, wherever it is sent: the outward pinch and the pinch back
in front of the page and behind it (`in-front/pinch-zooms`, `behind/pinch-zooms`), the one
`zoom-kept` starts from, and the one before a large request. Each line the pinch logged counts, in
whatever order, and each reading goes into one history of the lens for the whole run. A measurement
that did not happen, or that cannot be relied on, is something else and fails the check it belongs
to, which names it (`problems`, `reason`):

- the preview rectangle was not found on screen, or no line was logged for the pinch;
- a number in the line is no number or makes no sense (`NaN`, a range that ends before it starts, a
  ratio outside its range);
- the camera gave the session no zoom state, which the session logs as `range=unknown` — the
  plugin goes on as with a lens from 1 to 1, and the run does not: nobody measured that range;
- two readings contradict each other: two lines for one pinch with different ranges or from
  different sessions, a range without room next to zoom requests made during the same pinch — in
  the same line or in another, the first or the last — or the rear lens measured as fixed by one
  pinch and as zooming by another in the same run, whichever came first;
- no pinch could be sent at all (above).

The two must not look the same: "range undefined..undefined, the lens does not zoom" is a
measurement that failed, not a lens. On a lens that zooms no particular number of zoom requests is
asked for, only that there was one. A pinch that must log nothing — into a session without
`enableZoom`, below the preview, in the footer — is not a measurement and is checked as before.

`zoomed-large-request`: `large-request` once more from a zoomed preview, with the flash set to `auto`
when there is a unit. The rebind must happen once, and the zoom and the flash mode must be asked of
the camera again before the shutter. The pictures are compared with the screenshots next to them: by
the scene's marks when the camera shows the scene, and otherwise by the layout of light and dark on a
coarse grid (`lib/likeness.mjs`), with the unzoomed picture as the control that has to be less alike.
It needs a lens that zooms and a rectangle that has a larger still stream to bind. Each rectangle
that is left out is left out for a measured reason — the list of still sizes the session logged holds
nothing larger for it, or the zoom range has no room — and then the case is listed as not run. A
rectangle whose facts could not be read (the list of sizes, the rectangle on screen, the pinch) is
reported as the failed check `zoomed-large-request/measurement`, whether or not another rectangle
could be checked.

`host-state`: `lockAndroidOrientation` and the WebView's background. The orientation the activity
asks for is read from `dumpsys activity` and, independently, the display is turned to see whether it
follows. Covered: a lock held and released, a second `start()` and a second `stop()` that are
rejected, a rejected `start()` that asked for a lock on top of a session without one, sessions one
after another and `stop()` right behind `start()`, HOME-and-back, and the background after `stop()`
against the background of the app as it was freshly launched. For that comparison the case restarts
the app once at its beginning.

The last part of `host-state` makes a start fail for real, four times: it has the system refuse the
camera to the app (the `CAMERA` app-op of its uid is set to `ignore` with `appops set --uid`), so
that the start is admitted, takes the lock and the page, and gets no frame; after about 10 s it
rejects with "camera preview did not deliver a first frame within 10000ms". What such a start owes
the host is written down in `lib/host-contract.mjs` and checked behind the page (`toBack: true`) and
in front of it (`toBack: false` with a rectangle), each with `enableZoom` and
`lockAndroidOrientation`. The check ids are `host-state/failed-start/<behind|in-front>/…`, and each
title begins with its letter:

| | Before any `stop()` | Check |
| --- | --- | --- |
| a | the start rejects; its session stays attached: a second `start()` rejects with "camera already started" and takes no lock, and `stop()` resolves | `rejects`, `stays-attached` |
| b | the orientation lock is released: the activity asks for what it asked for before the start, and the display follows a turn | `lock-released` |
| c | the WebView has the background of the freshly launched app | `background-restored` |
| d | one real tap on a button of the page inside the former preview rectangle clicks it | `page-gets-the-tap` |
| | **Afterwards** | |
| e | that `stop()` changes neither the orientation request nor the background | `stop-changes-nothing` |
| f | the camera is given back (the app-op is read back as it was); `start()` works and `capture()` returns a picture | `camera-given-back`, `next-start-works` |
| g | without any `stop()`: the camera is given back, the app is left by HOME and returned to, and the same session runs again — `isCameraStarted()` is true and a capture returns a picture; it is locked again; behind the page it is seen through the page, in front of it a tap inside it no longer reaches the page; `stop()` then gives everything back | `recovery/shows-frames`, `recovery/holds-the-host-again`, `recovery/stop-gives-back` |

`redundant-stop`: a `stop()` while nothing runs must reject with "camera already stopped" and leave
the host alone. The reset the run makes before every case has itself called `stop()`, so the app is
first left by HOME and brought back; then the orientation the activity asks for and the background of
the WebView are measured, `stop()` is called straight through the bridge, and both are measured again
at once. With the example app as it is this cannot show much: the activity asks for nothing and the
WebView is white, which is exactly what a `stop()` that wrongly "restored" the host would leave — the
case says so in its result (`redundant-stop/host-owned`, not run). It is meant to be run against a
host that sets its own, with the values to expect:

```sh
node e2e/android-camerax.mjs --only redundant-stop --host-owned orientation=SCREEN_ORIENTATION_USER,background=42,127,63
```

The values measured before the `stop()` then have to be the host's own. Such a host is a test variant
of the example app whose `MainActivity` sets both in `onResume()` — `setRequestedOrientation(...)` and
`getBridge().getWebView().setBackgroundColor(...)`; it is built for the purpose and is not part of
this repository. The orientation is given as `dumpsys activity activities` prints it
(`mCurrentAppOrientation`); it must not be `UNSPECIFIED` or `LOCKED`, which are what the plugin
itself goes back to or sets, and it should be one under which the display still follows
`user_rotation` (`USER`, not `PORTRAIT`), because every run turns the display once when it starts.
The background must not be white. Either part may be left out; the case then says which half it
could not show.

#### What a run changes about the device, and how it is put back

Both Android runs turn the display by switching automatic rotation off and setting the rotation.
They read the two settings first and put them back when they end — also when they fail or are
interrupted (`lib/rotation.mjs`) — so a device is left as it was found. The CameraX run changes one
more thing, the camera app-op above, and is stricter about all of it:

- **Only a verified test emulator is changed, and only the one the run chose.** The serial has to
  be `emulator-<port>` and the device's own properties have to agree: `ro.boot.qemu` or
  `ro.kernel.qemu` is 1, `ro.hardware` is `ranchu` or `goldfish`, and `ro.build.characteristics`
  names `emulator` (`lib/camera-refusal.mjs`). The run checks this when it starts and ends with
  exit code 2 on anything else — a phone above all — before it launches the app (see "Android
  CameraX checks"); the fault injection checks it once more before it reads the app-op. Every
  command carries the serial and is carried out only by the instance the run was pinned to, so
  what was read from one device is never written to another, and neither is anything else.
- **Nothing is written that could not be put back.** Both rotation settings are read before either
  is written, and each has to be a value of the setting (`accelerometer_rotation` 0 or 1,
  `user_rotation` 0 to 3) or `null`, which is what Android answers for a setting that does not
  exist — that one is removed again afterwards. No answer at all is not `null`: when either read
  fails, or answers something else, the run ends with exit code 2 and has written neither setting
  (`android-camerax: the rotation settings of the device cannot be put back after the run, so the
  run does not change them: …`). The mode of the uid is read first too, exactly as `appops get`
  prints it; "no mode of its own" is a state, restored with `default`, and a mode that cannot be
  read is not changed.
- **The way back is registered before the change.** What undoes a change goes into one registry
  (`lib/cleanup.mjs`) before the change is made.
- **The registry runs however the run ends:** at the end of the check, at the end of the run, when a
  case throws, when the set-up fails half way, on SIGINT (exit code 130) and on SIGTERM (143). Each
  entry runs once, the last registered first. A `finally` alone does not do this: a signal handler
  that calls `process.exit()` never reaches it, and the camera would stay refused.
- **What was put back is read back, and what was not is said at once.** An app-op or a rotation
  setting that is not what it was is a failure, and so is a device that no longer answers or is no
  longer the one that was changed. The registry prints it on stderr the moment it happens —
  `cleanup FAILED (the end of the check): camera app-op of <app id>: …` — and not only in the
  report at the end, which a run that is interrupted never writes. A signal prints the failures of
  the entries it runs itself (`cleanup FAILED on SIGINT: …`) and repeats every earlier one
  (`cleanup FAILED before SIGINT (the end of the check) and is still not put back: …`). A run that
  reaches its end fails the check `cleanup/restored`, prints `android-camerax: NOT put back: …` and
  ends with exit code 1. An entry that failed is not tried a second time, and the camera is not
  refused again in the same run once its app-op could not be put back: the mode read then would no
  longer be the one from before the run. To look for yourself:
  `adb -s emulator-<port> shell appops get <app id> CAMERA`.

The helper tests drive all of this without a device. `test/camera-refusal.test.mjs`,
`test/rotation.test.mjs` and `test/cleanup.test.mjs` use a simulated device, the last with child
processes that are sent real SIGINT and SIGTERM while the simulated camera is refused and after a
restoration that failed. `test/target.test.mjs`, `test/adb-routing.test.mjs` and
`test/camerax-runner-target.test.mjs` put a simulated `adb` executable in the place of the real one
(`test/fixtures/fake-adb.mjs`), so that the argument lists the wrappers of `lib/adb.mjs` really run
it with are on record: a phone that takes the emulator's place in the middle of a run, a device
that disappears, a named serial next to a second device, and a phone at the start. The last of the
three starts `android-camerax.mjs` itself against that adb and a stand-in for the page.
`test/camerax-runner-instance.test.mjs` does the same with a stand-in for the app
(`test/fixtures/fake-app.mjs`), so that the run gets into its cases, and exchanges the emulator
under the serial for another one with another boot id in the middle: while the run waits for the
WebView, in its set-up, in the rotation wait of `host-state` and before a tap and a pinch. The other
instance must not carry out a single command. Loss of a device is only ever simulated; these tests
cannot reach a real one.

### Video recording

Seventeen cases record with the real plugin calls and judge what came of it (`--only recording` runs
the first; the others are `recording-silent`, `recording-limit`, `recording-preview-stop`,
`recording-home`, `recording-rotation`, `recording-square`, `recording-cycles`,
`recording-cycles-manual-audio`, `recording-cycles-manual-silent`, `recording-cycles-limit-audio`,
`recording-cycles-limit-silent`, `recording-permission`, `recording-permission-overlap`, `recording-lost-file`,
`recording-undeclared` and `recording-ui`).

- **A path is not a recording.** The file is pulled from the device and read track by track
  (`describeMp4` in `lib/image-info.mjs`: codec, coded size, samples, duration, the rotation a
  player has to apply), and it is played where the app would play it, in the WebView
  (`lib/video-playback.mjs`): the size it plays at, frames as pixels that are a picture and not one
  colour, and a clock that moves. A recording with sound has to have an audio track with samples; a
  silent one (`disableAudio`) must have none. With the test scene (see "Picture content") a decoded
  frame is compared with a screenshot of the preview taken *during* the recording, and with a
  still taken during it, mark by mark; the front lens is compared mirrored.
- **Each call is settled once, natively.** The backend logs every settlement it makes. The run
  keeps a ledger of the calls it made and what the page saw, reads the log of the same stretch
  (`lib/recording.mjs`) and compares the two: a start resolved or rejected once and with the same
  message, one Start event, one Finalize, one end, a stop that resolved the file the recorder
  wrote, and no file handed out twice. A second settlement the page cannot see fails the case.
- **The camera is usable when the stop has answered** (`recording/capture-at-once`): a `capture()`
  made as soon as `stopRecordVideo()` has resolved is served, as with Camera1. The backend answers
  the stop call when the idle use cases show frames again, not before.
- **A recording that ends by itself** (`recording-limit`, `maxDuration: 1500`): after more than
  4 s without `stopRecordVideo()` the preview has to be ready again, with a valid sample and a
  valid still and no restart; then the file is collected once (1.0 to 2.5 s long) and the next
  `stopRecordVideo()` has to reject.
- **Stopping the preview, Home and back, turning the device** each during a recording: the file is
  still obtained afterwards, exactly once. A turn of the device does not change a recording that
  is running; `capture()` is rejected until it ends, and the preview is bound for the new geometry
  then.
- **`recording-square`** records from a rectangle for which the camera's still and preview streams
  are 4:3 and the video stream is 16:9. The still and the preview during the recording have to
  agree. Whether the file shows the same part of the scene depends on where the camera cuts its
  16:9 stream from its sensor image; the emulator's camera does not cut it from the centre, so
  that comparison is measured and reported as skipped there, with the measured offset, instead of
  being passed or failed.
- **`recording-cycles`** makes two recordings to warm up and ten more, and compares the threads,
  the open descriptors and the camera clients of the app's process before and after the ten. The
  measured differences are reported as they are; what is judged is what is left of them when the
  threads and descriptors with the names of the platform's encoder are taken out (`no-growth`): no
  growing threads, fewer than one descriptor a recording, no camera client left. A name says what a
  thing is called, not whose it is. The platform's video encoder leaves something behind in the
  process of whoever uses it, on every emulator image this was run on: one encoder thread for each
  recording (`C2OMXNode`, or `C2NodeImpl` on newer images), its `sync_file` descriptors, the shared
  memory of its buffer queues and, on some images, an emulator pipe for each thread.
  `encoder-threads` counts those by kind and reports them separately as a named change (P1), only
  on complete evidence, only on the API levels it was seen on and only when they belong together:
  exactly one such thread for each recording, and no more of the rest than those threads account
  for. Fewer threads than recordings, or descriptors or mapped queues that grow without the threads
  or beyond them, fail the check and are named. The first two recordings are reported on their
  own, and the measuring goes on until five seconds after the preview was stopped.
- **`recording-cycles-manual-audio`, `-manual-silent`, `-limit-audio`, `-limit-silent`** do the same
  from the first recording of a process that was started for them: stopped by a call or ended by
  `maxDuration`, with and without audio.
- **`…/evidence`** says whether there is enough to judge. The expected recordings are the twelve the
  case asked for: before each the run takes a snapshot of the process and writes a mark into the
  device log, and the recording is looked for behind its own mark, in the process it was made in, by
  its number and by the identity of its encoder (`caseRecorders` in `lib/recording.mjs`). The
  evidence is complete only when all of this is so: twelve attempts were made; each mark is in the
  log exactly once, in the order of the attempts, and no mark of another run lies among them; all
  attempts and the snapshot at the end are of one process, the one of the first attempt; each
  recording is in the log once from the accepted call to its Finalize, with an encoder of its own,
  and no event about a recorder belongs to nobody; and every snapshot of the series - the one
  before each attempt and the one at the end - was read in full. A dump that could not be read
  counts as not read, never as zero. On incomplete evidence the check fails and lists what is
  missing by kind (`marks`, `process`, `recorders`, `snapshots`, `resources`, the events that were
  left over); `no-growth`, `encoder-threads` and `recorders-released` do not pass; P1 is not named;
  and no recording is called `kept`. What was measured is reported all the same.
- **`…/recorders-released`** holds each of the twelve against the line in which CameraX says that the
  encoder can be released. That line is written before CameraX lets go of the encoder and proves
  nothing about what the native encoder leaves. A recording that has everything but this line is a
  missing release in complete data: it fails the check, leaves the evidence complete, and is listed
  with three measured differences - at that recording (from the snapshot before it to the next one
  of the series), from before it to the end, and the least the process held above the level before
  it in any later snapshot. It is called `kept` only when the evidence of the whole case is
  complete, the process gained at least two threads and ten descriptors at that recording (without
  the kinds counted by name), and held that much in every later snapshot; growth that is first seen
  later is not put down to it, and `kept` does not say whose the threads and descriptors are.
  Otherwise it is `no release seen`, with `retention` saying whether that was judged. A recording
  the log knows too little about is `incomplete` or `never finalised`: that is missing evidence,
  not a missing release, and the two are listed apart (`releaseNotSeen`, `evidenceMissing`). The
  recorders of the whole run are counted the same way and noted at its end (`recorders in this
  run's log: …`). A recorder without a release has been seen now and then on a busy machine
  (finding P4); it is an open risk, not an accepted difference, and no rule excuses it.
- The series is made and judged by `collectRecordingCycles()`, `judgeRecordingCycles()` and
  `reportRecordingCycles()` in `lib/recording.mjs`; the runner makes the device calls and reports
  what they return. `test/recording-log.test.mjs` runs the same three functions with simulated
  device calls.
- **`recording-lost-file`** empties a finished recording in the app's cache before it is collected,
  as the system may do to any file there: `stopRecordVideo()` has to reject once instead of
  resolving a path to nothing, and the next recording has to work.
- **`recording-permission`** takes the microphone permission away and lets the plugin ask: it
  answers the system's own dialog once with "Don't allow" and once with "While using the app",
  makes other calls while the dialog is up, and checks that a denial leaves the preview and the
  next recording usable. It grants nothing in advance and uses no WebView helper. An answer in
  the dialog marks the permission (`USER_SET`, and `USER_FIXED` after a second denial), and the
  run takes the mark back with `pm clear-permission-flags`. An image without that command - the
  API 32 image is one - could not be put back, so the case is reported as not run there, with
  that reason, and the dialog is not answered.
- **`recording-permission-overlap`** cancels a start while its microphone request is on its way and
  makes another start right behind it. The system has one permission dialog at a time, so the
  second start waits for the answer to the first request: "Don't allow" is not taken for its own
  answer - it asks again - and "While using the app" serves it without another dialog. It needs
  the same `pm` commands as `recording-permission`.

  That is what the plugin answers when the main thread runs all three calls before the dialog
  pauses the activity - the *early* order, which the case is written for. A call that Capacitor has
  received before the pause can still be run after it; the camera is retired by then, and a second
  start that is run then is answered "Camera is not running", as any start without a camera - the
  *late* order. The page cannot choose between the two, so each scenario is first told which one
  it ran in (`lib/permission-overlap.mjs`): from where the controller's line about the second start
  stands among the session's lines "host paused" and "retired g…", in the log of that scenario, one
  process and one session - never from how the promise of that start ended. The early order is
  judged as before. The late order has rules of its own - the three answers, the dialog's answer
  ignored once with no recording, request or dialog for it, an idle controller, and a start made
  when the preview is back that asks again after a denial, does not after a grant, and records - and
  with all of them it is reported as `precondition not met — late admission`: a status of its own,
  counted by itself and never as passed. With one of them broken it fails. An order the log does
  not prove (lines missing, of two processes or sessions, or contradicting each other) fails the
  early check with the reason in its observation. The same two orders are made on purpose, with
  barriers, by the instrumented `CameraPreviewMicrophoneDialogTest`.
- **`recording-undeclared`** needs a build of the app without `RECORD_AUDIO` in its manifest and
  is skipped on any other.
- **`recording-ui`** uses the page's own buttons: record, stop, play the result, collect a
  recording that ended by itself, collect one after the preview was stopped, and record again
  after a start that failed.

The run reads the app's microphone permission before it changes it (`lib/microphone.mjs`), and
puts it back at the end like the rotation settings and the camera app-op, and reads it again:
granted or not, and with exactly the marks of answered dialogs it had (`USER_SET`, `USER_FIXED`).
Taking the permission away does not touch those marks. Only the cases that need the dialog to be
shown clear them, and only where `pm` can also bring them back; anywhere else the case is reported
as not run, with the reason, before anything is changed. `pm revoke` ends the app's process, so the
cases that revoke start the app again. Emulators for these runs are started with `-no-audio`; what is
recorded as sound is the emulator's silence, never the host's microphone.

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
screenshot tracker, and the parts of the CameraX run that decide without a device — what may leave a
zoom check out (`zoom-reading`, `zoom-plan`), the verdicts on a failed start and on a redundant
`stop()` (`host-contract`), which device a run may work on and that every adb command stays on it
and on the instance it was pinned to (`target`, `adb-routing`, `camerax-runner-target`,
`camerax-runner-instance`), which device may be given a fault and how the camera app-op is put back
(`camera-refusal`), the rotation settings (`rotation`), the clean-up registry, with real
signals sent to a child process (`cleanup`), what a recorded file is and how the microphone
permission is changed and put back (`recording-files`), and the comparison of the backend's own
settlement lines with the calls of a run (`recording-log`). `camerax-runner-pinch` lets the real runner run
`gestures` and `zoomed-large-request` against a stand-in for the app and answers each pinch with
the lines a scenario gives it; its runs take about a minute, side by side. None of these tests runs
the real `adb`: those that need one bring a simulated executable and start their child processes
with an environment in which no other can be found.
