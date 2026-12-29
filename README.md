<p align="center"><br><img src="https://user-images.githubusercontent.com/236501/85893648-1c92e880-b7a8-11ea-926d-95355b8175c7.png" width="128" height="128" /></p>
<h3 align="center">Capacitor Camera Preview</h3>
<p align="center"><strong><code>@capacitor-community/camera-preview</code></strong></p>
<br>
<p align="center"><strong>CAPACITOR 8</strong></p><br>

<p align="center">
  Capacitor plugin that allows camera interaction from Javascript and HTML<br>(based on cordova-plugin-camera-preview).
</p>
<br>
Version 8 of this plugin requires Capacitor 8.

If you are using Capacitor 7, use [version 7.0.5](https://github.com/capacitor-community/camera-preview/releases/tag/v7.0.5)

If you are using Capacitor 6, use [version 6.0.1](https://github.com/capacitor-community/camera-preview/releases/tag/v6.0.1)

If you are using Capacitor 5, use [version 5](https://github.com/capacitor-community/camera-preview/releases/tag/v5.0.0)

If you are using Capacitor 4, use [version 4](https://github.com/capacitor-community/camera-preview/releases/tag/v4.0.0)

If you are using Capacitor 3, use [version 3](https://github.com/capacitor-community/camera-preview/releases/tag/v3.1.2)

If you are using Capacitor 2, use [version 1](https://github.com/capacitor-community/camera-preview/releases/tag/v1.2.1)

**PR's are greatly appreciated.**

-- [@arielhernandezmusa](https://github.com/arielhernandezmusa) and [@pbowyer](https://github.com/pbowyer), current maintainers

<!-- # Features

<ul>
  <li>Start a camera preview from HTML code.</li>
  <li>Maintain HTML interactivity.</li>
  <li>Drag the preview box.</li>
  <li>Set camera color effect.</li>
  <li>Send the preview box to back of the HTML content.</li>
  <li>Set a custom position for the camera preview box.</li>
  <li>Set a custom size for the preview box.</li>
  <li>Set a custom alpha for the preview box.</li>
  <li>Set the focus mode, zoom, color effects, exposure mode, white balance mode and exposure compensation</li>
  <li>Tap to focus</li>
</ul> -->

# Installation

```
yarn add @capacitor-community/camera-preview

or

npm install @capacitor-community/camera-preview
```

Then run

```
npx cap sync
```

## Extra Android installation steps

**Important** this version of `camera-preview` needs the build setup listed under [Requirements](#requirements): Android Gradle Plugin 8.9.1 or newer, with a Gradle version that it supports. If you are using Gradle 4, please use [version 2](https://github.com/capacitor-community/camera-preview/tree/v2.1.0) of this plugin.

Open `android/app/src/main/AndroidManifest.xml` and above the closing `</manifest>` tag add this line to request the CAMERA permission:

```xml
<uses-permission android:name="android.permission.CAMERA" />
```

To record video with audio, also add the RECORD_AUDIO permission. The plugin asks the user for it when a recording with audio starts, not when the preview starts. An app that does not record video, or that starts the preview with `disableAudio: true`, does not need it:

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO" />
```

For more help consult the [Capacitor docs](https://capacitorjs.com/docs/android/configuration#configuring-androidmanifestxml).

### Requirements

The Android implementation uses [CameraX](https://developer.android.com/media/camera/camerax) 1.6.2.

- The minimum SDK version of the plugin is 24 (Android 7.0).
- CameraX 1.6.2 declares a minimum `compileSdk` of 36 and a minimum Android Gradle Plugin version of 8.9.1 for the app that includes it.
- The CameraX video library depends on `androidx.media3:media3-common`, whose manifest adds the `android.permission.ACCESS_NETWORK_STATE` permission to the merged manifest of your app. The plugin itself makes no network requests.

If you upgrade from a version of the plugin whose Android implementation used the `android.hardware.Camera` API, read [Android: changes with the CameraX implementation](#android-changes-with-the-camerax-implementation).

### Variables

This plugin will use the following project variables (defined in your app's `variables.gradle` file):

- `androidxExifInterfaceVersion`: version of `androidx.exifinterface:exifinterface` (default: `1.4.2`)
- `androidxCameraVersion`: version of the `androidx.camera` libraries (default: `1.6.2`, the only version the plugin has been tested with)
- `androidxLifecycleVersion`: version of `androidx.lifecycle:lifecycle-runtime` (default: `2.6.2`)

## Extra iOS installation steps

You will need to add two permissions to `Info.plist`. Follow the [Capacitor docs](https://capacitorjs.com/docs/ios/configuration#configuring-infoplist) and add permissions with the raw keys `NSCameraUsageDescription` and `NSMicrophoneUsageDescription`. `NSMicrophoneUsageDescription` is only required, if audio will be used. Otherwise set the `disableAudio` option to `true`, which also disables the microphone permission request.

## Extra Web installation steps

Add `import { CameraPreview } from '@capacitor-community/camera-preview';` in the file where you want to use the plugin.

then in html add `<div id="cameraPreview"></div>`

and `CameraPreview.start({ parent: "cameraPreview"});` will work.

# Methods

### start(options)

Starts the camera preview instance.

**Android:** the returned promise resolves only after the native preview has delivered its first
frame and is ready for capture. It rejects if the camera or preview cannot be started, or if no
first frame arrives within 10 seconds. Calling `start()` while the camera is already running or
starting also rejects. After a `start()` that rejected because the camera or the preview could not
be started, call `stop()` before you call `start()` again; until then `start()` rejects with
`camera already started`.

<br>

| Option                       | values        | descriptions                                                                                                                                                             |
| ---------------------------- | ------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| position                     | front \| rear | Show front or rear camera when start the preview. Defaults to rear on Android and iOS, and to front on the web                                                           |
| width                        | number (integer !)       | (optional) The preview width in pixels, default window.screen.width (applicable to the android and ios platforms only)                                                   |
| height                       | number (integer !)       | (optional) The preview height in pixels, default window.screen.height (applicable to the android and ios platforms only)                                                 |
| x                            | number    (integer !)    | (optional) The x origin, default 0 (applicable to the android and ios platforms only)                                                                                    |
| y                            | number    (integer !)    | (optional) The y origin, default 0 (applicable to the android and ios platforms only)                                                                                    |
| toBack                       | boolean       | (optional) Brings your html in front of your preview, default false (applicable to the android and ios platforms only)                                                   |
| paddingBottom                | number        | (optional) The preview bottom padding in pixels. Useful to keep the appropriate preview sizes when orientation changes (applicable to the android and ios platforms only) |
| rotateWhenOrientationChanged | boolean       | (optional) Rotate preview when orientation changes (applicable to the ios platforms only; default value is true)                                                         |
| storeToFile                  | boolean       | (optional) Capture images to a file and return back the file path instead of returning base64 encoded data, default false.                                               |
| disableExifHeaderStripping   | boolean       | (optional) Disable automatic rotation of the image, and let the browser deal with it, default true (applicable to the android platform only)                             |
| enableHighResolution         | boolean       | (optional) Defaults to false - iOS only - Activate high resolution image capture so that output images are from the highest resolution possible on the device            |
| disableAudio                 | boolean       | (optional) Disables audio stream to prevent permission requests, default false. On Android it applies to video recording: no audio track and no microphone request       |
| lockAndroidOrientation       | boolean       | (optional) Locks device orientation when camera is showing, default false. (applicable to Android only)                                                                  |
| enableOpacity                | boolean       | (optional) Make the camera preview see-through. Ideal for augmented reality uses. Default false (applicable to Android and web only)                                     |
| enableZoom                   | boolean       | (optional) Set if you can pinch to zoom. Default false (applicable to the android and ios platforms only)                                                                |

**Android:** how the options above are read.

- `x`, `y`, `width`, `height` and `paddingBottom` are integers in density-independent pixels, which equal CSS pixels of the WebView. They are measured from the top-left corner of the view that holds the WebView. A value that is not an integer is treated as omitted.
- An omitted or zero `width` extends the preview to the right edge of that view. An omitted or zero `height` extends it to the bottom edge.
- `paddingBottom` is subtracted from the height of the preview, whether `height` is given or not. When `height` is given, `paddingBottom` has to be smaller than `height`.
- `storeToFile` applies to `capture()` only. `captureSample()` always returns base64 encoded data.
- `enableZoom` enables pinch to zoom and tap to focus, inside the preview rectangle.
- `enableOpacity` is required for `setOpacity()` to change the preview.
- `lockAndroidOrientation` locks the orientation of the activity while the preview runs. `stop()` restores the orientation the activity had requested before, unless the app has changed the requested orientation in the meantime.
- When the device is rotated, the preview rectangle keeps its origin. Its width and height are exchanged when its shape (taller than wide, or not) no longer matches the orientation of the display. See [the known limitation](#known-limitations) for rectangles that are wider than tall.
- `parent`, `className`, `rotateWhenOrientationChanged` and `enableHighResolution` are not used on Android.

<!-- <strong>Options:</strong>
All options stated are optional and will default to values here

* `x` - Defaults to 0
* `y` - Defaults to 0
* `width` - Defaults to window.screen.width
* `height` - Defaults to window.screen.height
* `camera` - See <code>[CAMERA_DIRECTION](#camera_Settings.CameraDirection)</code> - Defaults to front camera
* `toBack` - Defaults to false - Set to true if you want your html in front of your preview
* `tapPhoto` - Defaults to true - Does not work if toBack is set to false in which case you use the takePicture method
* `tapFocus` - Defaults to false - Allows the user to tap to focus, when the view is in the foreground
* `previewDrag` - Defaults to false - Does not work if toBack is set to false
* `storeToFile` - Defaults to false - Capture images to a file and return back the file path instead of returning base64 encoded data.
* `disableExifHeaderStripping` - Defaults to false - **Android Only** - Disable automatic rotation of the image, and let the browser deal with it (keep reading on how to achieve it) -->

```javascript
import { CameraPreview, CameraPreviewOptions } from '@capacitor-community/camera-preview';

const cameraPreviewOptions: CameraPreviewOptions = {
  position: 'rear',
  height: 1920,
  width: 1080
};
CameraPreview.start(cameraPreviewOptions);
```

Remember to add the style below on your app's HTML or body element:

```css
ion-content {
  --background: transparent;
}
```

Take into account that this will make transparent all ion-content on application, if you want to show camera preview only in one page, just add a custom class to your ion-content and make it transparent:

```css
.my-custom-camera-preview-content {
  --background: transparent;
}
```

If the camera preview is not displaying after applying the above styles, apply transparent background color to the root div element of the parent component
Ex: VueJS >> App.vue component

```html
<template>
  <ion-app id="app">
    <ion-router-outlet />
  </ion-app>
</template>

<style>
#app {
  background-color: transparent !important;
}
</style>
```

### stop()

<info>Stops the camera preview instance.</info>
<br />

```javascript
CameraPreview.stop();
```

**Android:** `stop()` rejects with `camera already stopped` when no preview is running. Calls that are
still pending (`start()`, `flip()`, `capture()`, `captureSample()`, `setFlashMode()`) are rejected. A
video recording in progress is ended. Its outcome, the file path or a failure, is kept for one
`stopRecordVideo()` call, which can be made after the preview has stopped.

### flip()

<info>Switch between rear and front camera only for android and ios, web is not supported</info>
```javascript CameraPreview.flip() ```

**Android:** the returned promise resolves only after the switched-in camera has delivered its
first preview frame. It rejects if the current preview is not ready, a capture or another flip is
in progress, a video recording is in progress, or the switched-in camera fails to start or times
out. On a device with only one camera, it resolves without switching, preserving the existing
behavior. The flash mode and the zoom return to their defaults after a switch.

<!-- ### switchCamera([successCallback, errorCallback])

<info>Switch between the rear camera and front camera, if available.</info><br/>

```javascript
CameraPreview.switchCamera();
```

### show([successCallback, errorCallback])

<info>Show the camera preview box.</info><br/>

```javascript
CameraPreview.show();
```

### hide([successCallback, errorCallback])

<info>Hide the camera preview box.</info><br/>

```javascript
CameraPreview.hide();
``` -->

### capture(options)

**Android:** `capture()` requires a camera preview that has delivered its first frame. It rejects
if there is no active camera, the preview is not ready, or another capture is already in progress.
Native capture and image-processing failures are returned as promise rejections instead of
terminating the Android process.

An accepted capture is also rejected rather than left pending if the preview is paused or stopped,
or if the camera fails, before the picture is delivered. A `flip()` request made during capture is
rejected without interrupting the capture.

| Option  | values | descriptions                                              |
| ------- | ------ | --------------------------------------------------------- |
| quality | number | (optional) The picture quality, 0 - 100, default 85       |
| width   | number | (optional) The picture width, default 0 (Device default)  |
| height  | number | (optional) The picture height, default 0 (Device default) |

<!-- <info>Take the picture. If width and height are not specified or are 0 it will use the defaults. If width and height are specified, it will choose a supported photo size that is closest to width and height specified and has closest aspect ratio to the preview. The argument `quality` defaults to `85` and specifies the quality/compression value: `0=max compression`, `100=max quality`.</info><br/> -->

```javascript
import { CameraPreviewPictureOptions } from '@capacitor-community/camera-preview';

const cameraPreviewPictureOptions: CameraPreviewPictureOptions = {
  quality: 50
};

const result = await CameraPreview.capture(cameraPreviewPictureOptions);
const base64PictureData = result.value;

// do sometime with base64PictureData

```

#### Android: what the picture contains

The picture shows the part of the camera image that is visible in the preview rectangle, and it has
the aspect ratio of that rectangle. The preview fills its rectangle, so when the camera image and
the rectangle have different shapes, the parts of the camera image that lie outside the rectangle
are in neither the preview nor the picture.

`result.value` is a base64 encoded JPEG. When the preview was started with `storeToFile: true`, it
is the absolute path of a JPEG file in the cache directory of the app instead. The plugin does not
delete these files.

#### Android: picture size

| Call                                    | Size of the picture, as displayed                                                                                       |
| --------------------------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| `capture({})`, or only one of the two   | Fewer than 2,097,152 pixels (2048 × 1024), in the aspect ratio of the preview rectangle                                 |
| `capture({ width, height })`, both > 0  | The largest picture in the aspect ratio of the preview rectangle that fits inside `width` × `height`, never enlarged    |

- **Sizes are given as displayed.** The dimensions in this section are those of the picture as a
  viewer shows it after it has applied the EXIF `Orientation` tag. With the default
  `disableExifHeaderStripping: true` the encoded JPEG can have its width and height exchanged: a
  picture that is displayed as 360 × 640 can be encoded as 640 × 360 with `Orientation` 6. See
  [orientation and metadata](#android-orientation-and-metadata).
- **Default size.** The guarantee is the pixel count: fewer than 2,097,152 pixels, whichever camera
  stream is in use. The exact dimensions depend on the camera and on the shape of the preview. For
  example, a full-screen portrait preview of 1080 × 2053 pixels on a 1920 × 1080 camera stream gives
  a 1010 × 1920 picture, and a square preview on a 1600 × 1200 stream gives 1200 × 1200. Dimensions,
  file size, capture time and memory use can differ from those of the previous Android
  implementation.
- **`width` and `height` are a bounding box.** Both must be greater than 0; one of them alone, zero
  and negative values are ignored. The box is used in either orientation: the longer side of the
  picture is at most the larger value and the shorter side at most the smaller value. The picture
  is never stretched or padded.
- **The picture is never enlarged, and exact dimensions are not guaranteed.** The picture is a
  scaled-down copy of the part of the camera image that is visible in the preview rectangle. It
  never has more pixels than that part, so a request above what the camera stream holds returns a
  smaller picture. Its aspect ratio is that of the visible part in whole camera pixels, and its
  sides are whole pixels. A preview rectangle with the aspect ratio of the request therefore fills
  the box as far as the camera image allows, but the dimensions can still differ from the request.
- **A request larger than the current camera stream.** The plugin remembers such a request as a
  requirement of the session until `stop()`. If the camera offers a still stream that gives more
  pixels for this preview rectangle, the plugin switches the session to it before it takes the
  picture; during the switch `isCameraStarted()` is `false` until the preview shows frames again.
  If the camera offers none, nothing is switched and the picture is as large as the current stream
  allows. The remembered requirement is applied again whenever the camera is set up during the
  session, for example after `flip()` or a rotation. A later `capture({})` still has fewer than
  2,097,152 pixels, but its dimensions can differ from those before a switch. During a video
  recording nothing is switched and nothing is remembered.
- **Field of view after a switch.** All camera streams of a session share one field of view.
  When the larger still size has a different aspect ratio than the preview stream, the shared field
  of view can become narrower, for the preview and for every later picture of that session. In a
  controlled test that combined a 4:3 preview with a 16:9 still size, the preview and the pictures
  showed the middle 75 % of the earlier view in each direction. Whether this happens, and by how
  much, depends on the sizes the camera offers; it has not been measured on physical devices.

Displayed sizes with a 9:16 preview whose visible part of the camera image is 1080 × 1920 pixels:

| Call                                     | Previous implementation                                                                         | Now, as displayed |
| ---------------------------------------- | ----------------------------------------------------------------------------------------------- | ----------------- |
| `capture({ width: 640, height: 480 })`   | 480 × 640 where the camera offers that size: a 4:3 picture that shows more than the 9:16 preview | 360 × 640         |
| `capture({ width: 480, height: 640 })`   | The same 480 × 640 picture                                                                       | 360 × 640         |
| `capture({ width: 1000, height: 1000 })` | A picture size of the camera near the request, which depends on the device                       | 563 × 1000        |
| `capture({ width: 1920, height: 1080 })` | A picture size of the camera near the request, which depends on the device                       | 1080 × 1920       |

The previous Android implementation used `width` and `height` to choose one of the picture sizes of
the camera, which could change the aspect ratio and the field of view of the picture. To get as
close as possible to a requested size now, give the preview rectangle the aspect ratio of the
request.

#### Android: quality

`quality` is the JPEG quality of the returned picture, an integer from 0 to 100, default 85. An
integer outside that range rejects with `quality must be between 0 and 100`. The same applies to
`captureSample()`.

#### Android: orientation and metadata

Every picture is cropped to the preview rectangle and encoded again by the plugin, so it is never
the unchanged output of the camera. What it carries depends on `disableExifHeaderStripping`:

| | `disableExifHeaderStripping: true` (default) | `disableExifHeaderStripping: false` |
| --- | --- | --- |
| Pixels | As the camera delivered them. Most cameras deliver them in the orientation of the camera sensor; a camera can also deliver them already rotated. The plugin does not rotate them | Rotated to the orientation of the preview |
| EXIF `Orientation` | Written by the plugin: the rotation that the pixels still need (1, 6, 3 or 8), so that a viewer that applies it shows the picture in the orientation of the preview. For pixels that the camera has already rotated this is usually 1 | No EXIF data |
| Front camera | Not mirrored | Mirrored, like the preview |
| Other EXIF data | See below | None |

With `disableExifHeaderStripping: true` the guarantee is the picture as displayed, pixels and tag
together, not the order of the encoded pixels. The plugin writes these tags:

- Copied from the camera's picture when the camera supplied them: `Make`, `Model`, the date and
  time tags, exposure time, aperture, ISO, exposure bias, metering mode, flash, focal length, white
  balance, exposure mode, scene type and digital zoom ratio, and the GPS tags. The plugin never adds
  location data itself.
- Written for the returned picture: `Orientation`, and the dimensions of the encoded pixels in
  `PixelXDimension` and `PixelYDimension` (and in `ImageWidth` and `ImageLength` when the camera's
  picture had them).
- Not carried over: the embedded thumbnail, `MakerNote`, tags that describe the uncropped camera
  image, and XMP, ICC and MPF data.

With `disableExifHeaderStripping: false` the picture carries no EXIF data in any case. The previous
Android implementation kept the camera's EXIF data in this mode when the picture needed neither
rotation nor mirroring (for example a rear-camera picture taken in landscape), and returned the
camera's unchanged bytes, with every tag, when `disableExifHeaderStripping` was `true`.

#### Android: pictures during a video recording

`capture()` works during a recording on cameras that can provide a still stream next to the video
stream. On other cameras it rejects with `capture is not available while recording on this device`.

The camera streams of a recording are set up when it starts and are not changed while it runs. Each
`capture()` call compares the current aspect ratio of the preview rectangle and the current display
rotation with those the recording started with. If either differs, the call rejects with
`capture is not available until the recording stops: the preview geometry changed`. A change of the
size of the rectangle that keeps its aspect ratio does not block `capture()`, and `capture()` works
again as soon as the rectangle and the display are back in the geometry of the start. A request for
a larger picture size does not switch the camera stream during a recording: the picture comes from
the still stream in use.

### captureSample(options)

| Option  | values | descriptions                                        |
| ------- | ------ | --------------------------------------------------- |
| quality | number | (optional) The picture quality, 0 - 100, default 85 |

<info>
  Captures a sample image from the video stream. Only for Android and iOS, web implementation falls back to `capture`
  method. This can be used to perform real-time analysis on the current frame in the video. The argument `quality`
  defaults to `85` and specifies the quality/compression value: `0=max compression`, `100=max quality`.
</info>
<br />

```javascript
import { CameraSampleOptions } from '@capacitor-community/camera-preview';

const cameraSampleOptions: CameraSampleOptions = {
  quality: 50
};

const result = await CameraPreview.captureSample(cameraSampleOptions);
const base64PictureData = result.value;

// do something with base64PictureData

```

**Android:**

- The sample is one frame of a low-resolution camera stream (the plugin asks the camera for about
  1280 × 720 or 1280 × 960), cropped to the preview rectangle and in the orientation of the preview.
  It is never mirrored, also with the front camera.
- `result.value` is always a base64 encoded JPEG, also when the preview was started with
  `storeToFile: true`.
- A second call while a sample is in progress rejects with `A capture sample is already in progress`.
- The call rejects with `captureSample did not receive a frame within 2000ms` when the camera
  delivers no frame in time, and with `captureSample is not available while recording` during a
  video recording.
- On a camera that cannot provide the extra stream for samples, the sample is taken from the image
  that the preview shows.

### getSupportedFlashModes()

<info>
  Get the flash modes supported by the camera device currently started. Returns an array containing supported flash
  modes. See <code>[FLASH_MODE](#camera_Settings.FlashMode)</code> for possible values that can be returned
</info>
<br />

```javascript
import { CameraPreviewFlashMode } from '@capacitor-community/camera-preview';

const flashModes = await CameraPreview.getSupportedFlashModes();
const supportedFlashModes: CameraPreviewFlashMode[] = flashModes.result;
```

**Android:** the result is `['off', 'auto', 'on', 'torch']` for a camera with a flash unit and `[]`
for a camera without one. It describes the camera in use, so it can change after `flip()`. `red-eye`
is never reported.

### setFlashMode(options)

<info>
  Set the flash mode. See <code>[FLASH_MODE](#camera_Settings.FlashMode)</code> for details about the possible values
  for flashMode.
</info>
<br />

```javascript
const cameraPreviewFlashMode: CameraPreviewFlashMode = 'torch';

CameraPreview.setFlashMode({ flashMode: cameraPreviewFlashMode });
```

**Android:** the promise resolves when the mode is in force; for `torch` that is when the camera has
confirmed that the light is on. A value that `getSupportedFlashModes()` does not report for the
camera in use, including `red-eye`, rejects with `Flash mode not recognised: <mode>`. A call made
while another flash mode change or a capture is in progress is rejected. The flash mode of a new
preview is `off`.

### startRecordVideo(options) ---- ANDROID and iOS only

<info>Start capturing video</info>
<br />

```javascript
const cameraPreviewOptions: CameraPreviewOptions = {
  position: 'front',
  width: window.screen.width,
  height: window.screen.height,
};

CameraPreview.startRecordVideo(cameraPreviewOptions);
```

**Android:** a recording needs a running preview. The promise resolves when the recorder has
started and rejects when it cannot start.

| Option      | values  | descriptions                                                                                                                             |
| ----------- | ------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| maxDuration | number  | (optional) Longest duration in milliseconds. The recording ends by itself when it is reached. Default 0, no limit                        |
| withFlash   | boolean | (optional) Asks for the torch as a light for the recording, once the recording has started. Best effort, see below. Default false        |

`position`, `width` and `height` are accepted and ignored: a video is recorded with the camera of the
running preview. `maxDuration` and `withFlash` are not declared in `CameraPreviewOptions`, so
TypeScript code passes them with a type assertion:

```typescript
await CameraPreview.startRecordVideo({ maxDuration: 30000, withFlash: false } as CameraPreviewOptions);
```

- **One recording at a time.** A second `startRecordVideo()` rejects with
  `a video recording is already in progress`. While a recording is in progress, `flip()` and
  `captureSample()` reject.
- **Audio.** Audio is recorded unless the preview was started with `disableAudio: true`. Recording
  with audio needs the RECORD_AUDIO permission in `AndroidManifest.xml`; without it the call rejects
  with a message that names the missing permission. The user is asked for the permission when a
  recording starts and it has not been granted; if the user denies it, the call rejects with
  `Permission failed: user denied access to microphone.` With `disableAudio: true` the video has no
  audio track and the user is not asked.
- **Torch.** `withFlash: true` is a request, not a guarantee. The torch is asked for after the
  recorder has started, on a camera with a flash unit. The recording does not wait for the light
  and does not fail without it: nothing is lit when the camera has no flash unit, when a
  `setFlashMode()` change is in progress at that moment, or when the camera does not switch the
  light on, and the call does not report it. A light that the recording switched on is put out when
  the recording ends. A torch that the app had selected before with
  `setFlashMode({ flashMode: 'torch' })` is not the recording's light: it is already on and stays
  on afterwards, and so does a torch that the app selects during the recording.
- **Framing.** The video has the aspect ratio of the preview rectangle and shows the region that is
  visible in it when the recording starts. Framing and orientation are fixed at that moment for the
  whole recording: if the device is rotated or the preview rectangle changes while it runs, the
  recording continues, the file keeps the framing and the orientation it started with, and the
  preview stays upright. The next recording takes the framing and the orientation of the moment it
  starts. For `capture()` during a recording see
  [pictures during a video recording](#android-pictures-during-a-video-recording).
- **Video size.** The plugin asks the camera for the highest of the UHD, FHD, HD and SD qualities
  that it can provide next to the other streams of the session. The dimensions of the file follow
  from that stream and from the shape of the preview rectangle.

### stopRecordVideo() ---- ANDROID and iOS only

<info>Finish capturing a video. The captured video will be returned as a file path and the video format is .mp4</info>
<br />

```javascript
const resultRecordVideo = await CameraPreview.stopRecordVideo();
```

**Android:** the promise resolves with `{ videoFilePath }`, the absolute path of an MP4 file in the
cache directory of the app (`videoTmp.mp4`, `videoTmp_1.mp4`, …). The plugin does not delete the
file and does not write over a file of an earlier recording. The TypeScript declaration of this
method returns `Promise<void>`, so TypeScript code reads the result with a type assertion:

```typescript
const result = (await CameraPreview.stopRecordVideo()) as unknown as { videoFilePath: string };
```

- **The result is about the file only.** After the file is finished the call waits up to 5 seconds
  for the preview to show frames again. It settles with the same result when the preview does not
  come back: when the app is paused, the preview is stopped or fails, or the 5 seconds have passed.
  A resolved call therefore does not mean that the preview is running, and it is no sign that the
  device has released its video encoder. An app that uses the preview next checks it separately,
  with a bounded wait if it needs one:

  ```typescript
  const deadline = Date.now() + 5000;
  while (!(await CameraPreview.isCameraStarted()).value && Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  ```

- **A recording that ended without `stopRecordVideo()`.** A recording also ends when its
  `maxDuration` is reached, when the app is paused (for example with the Home button) and when
  `stop()` is called. Its outcome, the file path or a failure, is kept for one `stopRecordVideo()`
  call, which needs no running camera. The outcome is handed out once. It is lost when another
  recording is accepted before it was collected: a finished file is not deleted, but its path is no
  longer reported. A `startRecordVideo()` that is rejected at once does not affect it. Collect the
  outcome before recording again.
- **Failures.** When the recording failed, the call rejects with the reason, for example
  `video recording did not finalise within 5000ms` or a message that starts with
  `video recording failed: `. A recording whose requested audio could not be recorded counts as
  failed. After a failure there may be no usable file.
- **Nothing to stop.** With no recording, no pending stop and no outcome to collect, the call
  rejects with `no video recording in progress` when a camera is running and with
  `Camera is not running` when none is.
- **A stop that is already pending.** A second `stopRecordVideo()` before the first has settled
  rejects with `a video recording stop is already in progress`. The first call is not affected.
- **A start that is still pending.** `stopRecordVideo()` cancels a `startRecordVideo()` that has not
  settled yet: the start rejects with `video recording was stopped before it started`, and the stop
  rejects with `no video recording in progress`.

### setOpacity(options: CameraOpacityOptions): Promise<{}>; ---- ANDROID and web only

<info>Set the opacity for the camera preview</info>
<br />

```javascript
await CameraPreview.start({ enableOpacity: true });
await CameraPreview.setOpacity({ opacity: 0.4 });
```

**Android:** the opacity is a number from 0 (transparent) to 1 (opaque); a value outside that range
is limited to it, and a missing value counts as 1. It applies to the camera preview only, and it is
kept when the plugin sets the camera up again, for example after `flip()` or a rotation. When the
preview was started without `enableOpacity: true` the call resolves and changes nothing. Without a
running preview it rejects with `Camera is not running`.

### isCameraStarted() ---- ANDROID and iOS only

<info>Check or detect if the camera has been started</info>
<br />

**Android:** this reports camera preview readiness, that is, whether the native preview has
produced a first frame and is usable. It is `false` while the preview is still starting up, and
`false` again after the preview has been paused, stopped, or has lost its output surface.
It is also `false` for the short time the plugin needs to set the camera up again: after `flip()`,
when the preview rectangle or the display rotation changes, when `capture()` switches to a larger
still stream, and when a video recording starts or ends. A resolved `stopRecordVideo()` does not
mean that the preview is running again; see [stopRecordVideo](#stoprecordvideo------android-and-ios-only).

```javascript
const { value } = await CameraPreview.isCameraStarted();
```

# Settings

<a name="camera_Settings.FlashMode"></a>

### FLASH_MODE

<info>Flash mode settings:</info>
<br />

| Name    | Type   | Default | Note         |
| ------- | ------ | ------- | ------------ |
| OFF     | string | off     |              |
| ON      | string | on      |              |
| AUTO    | string | auto    |              |
| RED_EYE | string | red-eye | Unsupported  |
| TORCH   | string | torch   |              |

`red-eye` is not supported by the current Android, iOS and web implementations. The previous
Android implementation reported and accepted it on cameras that offered it.

<!--

# Settings

<a name="camera_Settings.FocusMode"></a>

### FOCUS_MODE

<info>Focus mode settings:</info><br/>

| Name | Type | Default | Note |
| --- | --- | --- | --- |
| FIXED | string | fixed |  |
| AUTO | string | auto |  |
| CONTINUOUS | string | continuous | IOS Only |
| CONTINUOUS_PICTURE | string | continuous-picture | Android Only |
| CONTINUOUS_VIDEO | string | continuous-video | Android Only |
| EDOF | string | edof | Android Only |
| INFINITY | string | infinity | Android Only |
| MACRO | string | macro | Android Only |

<a name="camera_Settings.FlashMode"></a>

### FLASH_MODE

<info>Flash mode settings:</info><br/>

| Name | Type | Default | Note |
| --- | --- | --- | --- |
| OFF | string | off |  |
| ON | string | on |  |
| AUTO | string | auto |  |
| RED_EYE | string | red-eye | Android Only |
| TORCH | string | torch |  |

<a name="camera_Settings.CameraDirection"></a>

### CAMERA_DIRECTION

<info>Camera direction settings:</info><br/>

| Name | Type | Default |
| --- | --- | --- |
| BACK | string | back |
| FRONT | string | front |

<a name="camera_Settings.ColorEffect"></a>

### COLOR_EFFECT

<info>Color effect settings:</info><br/>

| Name | Type | Default | Note |
| --- | --- | --- | --- |
| AQUA | string | aqua | Android Only |
| BLACKBOARD | string | blackboard | Android Only |
| MONO | string | mono | |
| NEGATIVE | string | negative | |
| NONE | string | none | |
| POSTERIZE | string | posterize | |
| SEPIA | string | sepia | |
| SOLARIZE | string | solarize | Android Only |
| WHITEBOARD | string | whiteboard | Android Only |

<a name="camera_Settings.ExposureMode"></a>

### EXPOSURE_MODE

<info>Exposure mode settings:</info><br/>

| Name | Type | Default | Note |
| --- | --- | --- | --- |
| AUTO | string | auto | IOS Only |
| CONTINUOUS | string | continuous | |
| CUSTOM | string | custom | |
| LOCK | string | lock | IOS Only |

Note: Use AUTO to allow the device automatically adjusts the exposure once and then changes the exposure mode to LOCK.

<a name="camera_Settings.WhiteBalanceMode"></a>

### WHITE_BALANCE_MODE

<info>White balance mode settings:</info><br/>

| Name | Type | Default | Note |
| --- | --- | --- | --- |
| LOCK | string | lock | |
| AUTO | string | auto | |
| CONTINUOUS | string | continuous | IOS Only |
| INCANDESCENT | string | incandescent | |
| CLOUDY_DAYLIGHT | string | cloudy-daylight | |
| DAYLIGHT | string | daylight | |
| FLUORESCENT | string | fluorescent | |
| SHADE | string | shade | |
| TWILIGHT | string | twilight | |
| WARM_FLUORESCENT | string | warm-fluorescent | |

# IOS Quirks
It is not possible to use your computers webcam during testing in the simulator, you must device test.

# Customize Android Support Library versions (Android only)
The default `ANDROID_SUPPORT_LIBRARY_VERSION` is set to `26+`.
If you need a different version, add argument `--variable ANDROID_SUPPORT_LIBRARY_VERSION="{version}"`.

Or edit `config.xml` with following,

```xml
<plugin name="cordova-plugin-camera-preview" spec="X.X.X">
  <variable name="ANDROID_SUPPORT_LIBRARY_VERSION" value="26+" />
</plugin>
```

# Sample App

<a href="https://github.com/cordova-plugin-camera-preview/cordova-plugin-camera-preview-sample-app">cordova-plugin-camera-preview-sample-app</a> for a complete working Cordova example for Android and iOS platforms.

# Screenshots

<img src="https://raw.githubusercontent.com/cordova-plugin-camera-preview/cordova-plugin-camera-preview/master/img/android-1.png"/> <img hspace="20" src="https://raw.githubusercontent.com/cordova-plugin-camera-preview/cordova-plugin-camera-preview/master/img/android-2.png"/>

# Credits

Maintained by [Weston Ganger](https://westonganger.com) - [@westonganger](https://github.com/westonganger)

Created by Marcel Barbosa Pinto [@mbppower](https://github.com/mbppower)
Â -->

# Android: changes with the CameraX implementation

The Android implementation uses [CameraX](https://developer.android.com/media/camera/camerax) in
place of the deprecated `android.hardware.Camera` API. The methods and their options are the same.
The behavior listed here differs from the previous Android implementation, which used that API;
the tables call it "before". Nothing in this section applies to iOS or to the web.

## Pictures

| | Before | Now |
| --- | --- | --- |
| What `capture()` and `captureSample()` show | The picture could show more of the scene than the preview when the camera image and the preview rectangle had different shapes | The part of the camera image that is visible in the preview rectangle, in the aspect ratio of that rectangle |
| `capture({ width, height })` | Chose one of the picture sizes of the camera, which could change the aspect ratio and the field of view | A bounding box: the largest picture in the aspect ratio of the preview rectangle that fits inside it. Never enlarged; exact dimensions are not guaranteed |
| `capture({})` | A picture size of the camera below about 2.1 megapixels | Fewer than 2,097,152 pixels, in the aspect ratio of the preview rectangle. The dimensions can differ from before |
| `quality` outside 0 - 100 | `capture()` rejected with a message of the camera driver | `capture()` and `captureSample()` reject with `quality must be between 0 and 100` |
| `disableExifHeaderStripping: true` (default) | The unchanged JPEG of the camera with all of its metadata. With the front camera the `Orientation` tag did not describe the picture, which then appeared sideways in portrait | A cropped picture, encoded by the plugin. The pixels are as the camera delivered them, and the `Orientation` tag, written by the plugin for both cameras, says how to display them. It carries the tags listed under [orientation and metadata](#android-orientation-and-metadata) |
| `disableExifHeaderStripping: false` | The EXIF data of the camera was kept when the picture needed neither rotation nor mirroring | No EXIF data in any case |

For example, with a 9:16 preview whose visible part of the camera image is 1080 × 1920 pixels (sizes
as displayed after the EXIF `Orientation` tag is applied):

```typescript
// Before: 480 × 640 where the camera offers that size, a 4:3 picture that shows more than the preview.
// Now: 360 × 640, the largest 9:16 picture inside the 640 × 480 box.
const small = await CameraPreview.capture({ width: 640, height: 480 });

// Now: 1080 × 1920, every pixel of the visible part. A larger request would not enlarge it.
const large = await CameraPreview.capture({ width: 1920, height: 1080 });
```

An app that displays pictures taken with the default `disableExifHeaderStripping: true` has to apply
the EXIF `Orientation` tag, as before. An app that needs upright pixels without metadata starts the
preview with `disableExifHeaderStripping: false`. See [picture size](#android-picture-size) and
[orientation and metadata](#android-orientation-and-metadata) for the details.

## Video recording

| | Before | Now |
| --- | --- | --- |
| `startRecordVideo()` | Resolved before the recording had started. Failures were not reported | Resolves when the recorder has started and rejects when it cannot start |
| Microphone | The plugin did not ask for the RECORD_AUDIO permission, and `disableAudio` was not used on Android. Recording without the permission could terminate the app | The permission is requested when a recording with audio starts. A denial, or a manifest without the permission, rejects the call. `disableAudio: true` records without audio |
| A second `startRecordVideo()` | Could terminate the app | Rejects with `a video recording is already in progress` |
| `stopRecordVideo()` with nothing to stop or to collect | Rejected with the text of an internal exception | Rejects with `no video recording in progress` when a camera is running, and with `Camera is not running` when none is |
| `captureSample()` during a recording | The promise never settled | Rejects with `captureSample is not available while recording` |
| `flip()` during a recording | Resolved | Rejects with `a video recording is in progress` |
| `stop()` during a recording | The file could no longer be obtained | The recording is ended. One later `stopRecordVideo()` returns its file path or its failure, also without a running preview |
| What the video shows | The whole camera image of the recording profile | The region that is visible in the preview rectangle when the recording starts, in the aspect ratio of that rectangle |
| `withFlash` | The flash was switched off after the recording | A best-effort torch request after the recording has started; the recording succeeds without the light. A light that the recording switched on is put out when it ends; a torch that the app selected with `setFlashMode()` stays on |

## Other methods and options

| | Before | Now |
| --- | --- | --- |
| `paddingBottom` without `height` | Ignored | Subtracted from the height of the preview |
| `setOpacity()` | The promise never settled | Resolves |
| `red-eye` flash mode | Reported and accepted on cameras that offered it | Never reported; `setFlashMode()` rejects it |
| `setFlashMode()` with a camera that has no flash | Could terminate the app | Rejects with `Flash mode not recognised: <mode>`; `getSupportedFlashModes()` returns `[]` |
| Rotation with a preview rectangle that is wider than tall | The camera kept its portrait orientation after a turn to landscape | The camera orientation follows the display for every rectangle |
| WebView background after `stop()` | White | The `backgroundColor` of the Capacitor configuration when one is set, otherwise white |
| BACK key with `enableZoom: true` | Consumed by the preview | Reaches the app |

`isCameraStarted()` is `false` for a short time whenever the plugin sets the camera up again, which
now also happens when `capture()` switches to a larger still stream and when a video recording
starts or ends. An app that waits for the preview can poll `isCameraStarted()`, also after
`stopRecordVideo()` has resolved.

## Known limitations

- **A preview rectangle that is wider than tall, after a rotation.** After a turn from portrait to
  landscape and back, its width and height are exchanged: a 300 × 200 rectangle becomes 200 × 300.
  This is unchanged from the previous implementation. Call `stop()` and `start()` to set the
  rectangle again.
- **Rotation during a recording.** The file keeps the framing and the orientation of the moment the
  recording started. `capture()` rejects while the aspect ratio of the preview rectangle or the
  display rotation differs from that moment; see
  [pictures during a video recording](#android-pictures-during-a-video-recording).
- **`stopRecordVideo()` and the preview.** The result reports the file. It does not say that the
  preview is running; check `isCameraStarted()`.
- **Field of view after a large picture request.** See [picture size](#android-picture-size).
- **`stopRecordVideo()` and the recording options in TypeScript.** The declarations do not describe
  the `{ videoFilePath }` result or the `maxDuration` and `withFlash` options yet, see
  [startRecordVideo](#startrecordvideooptions------android-and-ios-only).

# Demo/Example App

A working example can be found at [Example App](https://github.com/capacitor-community/camera-preview/tree/master/example-app)
