export type CameraPosition = 'rear' | 'front';
export interface CameraPreviewOptions {
  /** Parent element to attach the video preview element to (applicable to the web platform only) */
  parent?: string;
  /** Class name to add to the video preview element (applicable to the web platform only) */
  className?: string;
  /**
   * The preview width in pixels, default window.screen.width
   *
   * Android: the unit is the density-independent pixel, which equals a CSS pixel of the WebView. When the value is
   * omitted or 0, the preview extends from `x` to the right edge of the view that holds the WebView. A non-integer
   * value is treated as omitted.
   */
  width?: number;
  /**
   * The preview height in pixels, default window.screen.height
   *
   * Android: the unit is the density-independent pixel, which equals a CSS pixel of the WebView. When the value is
   * omitted or 0, the preview extends from `y` to the bottom edge of the view that holds the WebView. `paddingBottom`
   * is subtracted in both cases. A non-integer value is treated as omitted.
   */
  height?: number;
  /**
   * The x origin, default 0 (applicable to the android and ios platforms only)
   *
   * Android: in density-independent pixels, from the left edge of the view that holds the WebView.
   */
  x?: number;
  /**
   * The y origin, default 0 (applicable to the android and ios platforms only)
   *
   * Android: in density-independent pixels, from the top edge of the view that holds the WebView.
   */
  y?: number;
  /**  Brings your html in front of your preview, default false (applicable to the android and ios platforms only) */
  toBack?: boolean;
  /**
   * The preview bottom padding in pixels. Useful to keep the appropriate preview sizes when orientation changes (applicable to the android and ios platforms only)
   *
   * Android: in density-independent pixels. It is subtracted from the height of the preview, also when `height` is
   * omitted (the previous Android implementation ignored it in that case).
   */
  paddingBottom?: number;
  /** Rotate preview when orientation changes (applicable to the ios platforms only; default value is true) */
  rotateWhenOrientationChanged?: boolean;
  /**
   * Choose the camera to use 'front' or 'rear'. When omitted, Android and iOS use the rear camera and the web
   * platform uses the front camera.
   */
  position?: CameraPosition | string;
  /**
   * Defaults to false - Capture images to a file and return the file path instead of returning base64 encoded data
   *
   * Android: applies to `capture()` only. The file is a JPEG in the cache directory of the app and the returned value
   * is its absolute path. `captureSample()` always returns base64 encoded data.
   */
  storeToFile?: boolean;
  /**
   * Android only. Defaults to true.
   *
   * `true`: the picture of `capture()` keeps its pixels as the camera delivered them - usually in the orientation of
   * the camera sensor, on some cameras already rotated - and carries an EXIF `Orientation` tag with the rotation they
   * still need, so the viewer rotates it. A picture of the front camera is not mirrored.
   *
   * `false`: the picture is rotated to the orientation of the preview, a picture of the front camera is mirrored
   * like the preview, and the JPEG carries no EXIF data at all.
   */
  disableExifHeaderStripping?: boolean;
  /** Defaults to false - iOS only - Activate high resolution image capture so that output images are from the highest resolution possible on the device **/
  enableHighResolution?: boolean;
  /**
   * Defaults to false. On the web and iOS, `true` disables the audio stream to prevent permission requests and output
   * switching.
   *
   * Android: with `true`, video recordings of this preview have no audio track, and the user is never asked for the
   * microphone permission. With `false` or without the option, recordings include audio, which needs the
   * `RECORD_AUDIO` permission. The option has no effect on the preview or on pictures.
   */
  disableAudio?: boolean;
  /**  Android Only - Locks device orientation when camera is showing. Defaults to false. */
  lockAndroidOrientation?: boolean;
  /** Defaults to false - Android and Web only.  Set if camera preview can change opacity. */
  enableOpacity?: boolean;
  /**
   * Defaults to false - Android and iOS only.  Set if camera preview will support pinch to zoom.
   *
   * Android: also enables tap to focus.
   */
  enableZoom?: boolean;
}
export interface CameraPreviewPictureOptions {
  /**
   * The picture height, optional, default 0 (Device default)
   *
   * Android: `width` and `height` are used only when both are greater than 0, and then as a bounding box: the
   * picture keeps the aspect ratio and the framing of the preview, its longer side is not longer than the larger
   * of the two values and its shorter side not longer than the smaller one. It is never enlarged, so it can be
   * smaller than the box, and exact dimensions are not guaranteed. Without them the picture has fewer than
   * 2,097,152 pixels (2048 x 1024). All of these are dimensions of the picture as displayed, after its EXIF
   * `Orientation` tag is applied; the encoded JPEG can have width and height exchanged.
   */
  height?: number;
  /**
   * The picture width, optional, default 0 (Device default)
   *
   * Android: see `height`.
   */
  width?: number;
  /** The picture quality, 0 - 100, default 85 on `iOS/Android`.
   *
   * If left undefined, the `web` implementation will export a PNG, otherwise a JPEG will be generated
   *
   * Android: an integer outside 0 - 100 rejects with `quality must be between 0 and 100`. */
  quality?: number;
}

export interface CameraSampleOptions {
  /**
   * The picture quality, 0 - 100, default 85
   *
   * Android: an integer outside 0 - 100 rejects with `quality must be between 0 and 100`.
   */
  quality?: number;
}

/**
 * Android reports and accepts `off`, `on`, `auto` and `torch`. `red-eye` is not supported by the Android
 * implementation: it is never reported, and setting it rejects.
 */
export type CameraPreviewFlashMode = 'off' | 'on' | 'auto' | 'red-eye' | 'torch';

export interface CameraOpacityOptions {
  /** The percent opacity to set for camera view, default 1 */
  opacity?: number;
}

export interface CameraPreviewPlugin {
  /**
   * Starts the camera preview.
   *
   * Android: resolves once the preview has shown its first frame. Rejects when the camera cannot be started, when
   * no frame arrives within 10 seconds, and while a preview is already running or starting.
   */
  start(options: CameraPreviewOptions): Promise<void>;
  /**
   * Starts recording a video (Android and iOS only).
   *
   * Android: resolves when the recorder has started and rejects when it cannot start. One recording can run at a
   * time. The video is recorded with the camera and the preview rectangle as they are when the recording starts.
   * Audio is recorded unless the preview was started with `disableAudio: true`; this needs the `RECORD_AUDIO`
   * permission in the manifest of the app, and the user is asked for it when the recording starts.
   *
   * Android reads two options that this type does not declare: `withFlash` (boolean: asks for the torch once the
   * recording has started; best effort, the recording does not wait for the light and succeeds without it; a torch
   * that the app selected with `setFlashMode()` is left as it is) and `maxDuration` (milliseconds: the recording ends
   * by itself; 0 or omitted is no limit). `position`, `width` and `height` are accepted and ignored.
   */
  startRecordVideo(options: CameraPreviewOptions): Promise<void>;
  /**
   * Stops the camera preview.
   *
   * Android: rejects with `camera already stopped` when no preview is running. A video recording in progress is
   * ended as well; its outcome, the file path or a failure, is kept for one `stopRecordVideo()` call, which needs no
   * running preview.
   */
  stop(): Promise<void>;
  /**
   * Stops recording the video (Android and iOS only).
   *
   * Android: the promise resolves with `{ videoFilePath: string }`, the absolute path of an MP4 file in the cache
   * directory of the app, although this type declares `void`. The result is about the file only: the call can resolve
   * while the preview is not running (after a pause, a stop or a failure of the preview, or 5 seconds after the file
   * was finished), so check `(await isCameraStarted()).value` before using the preview.
   *
   * A recording that has ended already - by `maxDuration`, or because the app was paused or the preview stopped -
   * leaves its outcome, the path or a failure, for one call of this method, with or without a running camera. The
   * outcome is lost when another recording is accepted first. After a failure there may be no usable file.
   *
   * With nothing to stop or to collect it rejects with `no video recording in progress` when a camera is running and
   * with `Camera is not running` when none is. While an earlier call of this method is pending it rejects with
   * `a video recording stop is already in progress`.
   */
  stopRecordVideo(): Promise<void>;
  /**
   * Takes a picture.
   *
   * Android: the picture shows the part of the camera image that is visible in the preview rectangle and has the
   * aspect ratio of that rectangle. `value` is the base64 encoded JPEG, or the absolute path of the file when the
   * preview was started with `storeToFile: true`.
   */
  capture(options: CameraPreviewPictureOptions): Promise<{ value: string }>;
  /**
   * Captures a sample image from the video stream (Android and iOS; the web implementation falls back to `capture`).
   *
   * Android: one frame of the preview, cropped to the preview rectangle and usually smaller than a picture of
   * `capture()`. It is never mirrored and always returned as a base64 encoded JPEG. Rejects while a video is
   * being recorded.
   */
  captureSample(options: CameraSampleOptions): Promise<{ value: string }>;
  /**
   * Gets the flash modes supported by the camera in use.
   *
   * Android: `off`, `auto`, `on` and `torch` for a camera with a flash unit, and an empty list for a camera
   * without one.
   */
  getSupportedFlashModes(): Promise<{
    result: CameraPreviewFlashMode[];
  }>;
  /**
   * Sets the flash mode.
   *
   * Android: a value that `getSupportedFlashModes()` does not report for the camera in use rejects with
   * `Flash mode not recognised: <value>`.
   */
  setFlashMode(options: { flashMode: CameraPreviewFlashMode | string }): Promise<void>;
  /**
   * Switches between the rear and the front camera (Android and iOS only).
   *
   * Android: resolves once the other camera has shown its first preview frame, and without switching on a device
   * with one camera. Rejects while a picture is being taken, another switch is in progress or a video is being
   * recorded.
   */
  flip(): Promise<void>;
  /**
   * Sets the opacity of the camera preview (Android and web only).
   *
   * Android: changes the preview only when it was started with `enableOpacity: true`; the value is kept between
   * 0 and 1. The promise resolves in both cases, and rejects when no preview is running.
   */
  setOpacity(options: CameraOpacityOptions): Promise<void>;
  /**
   * Checks whether the camera preview is running (Android and iOS only).
   *
   * Android: `true` only while the preview shows frames and can be used. `false` while it is starting, paused,
   * being set up again (after a camera switch, a rotation, a switch to a larger still stream, or the start or end of
   * a video recording) or stopped.
   */
  isCameraStarted(): Promise<{ value: boolean }>;
}
