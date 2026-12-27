// Plays a recorded file where the app itself would play it: in the app's WebView, from the URL
// Capacitor gives the file. A container can list a video track and still not decode; this is the
// decoder's answer - the size it plays at, frames as pixels, and a clock that moves when it plays.

import { decodePng } from './png.mjs';

/**
 * @param {{ evaluate: Function }} page the app's page (lib/cdp.mjs)
 * @param {string} path the absolute path the plugin resolved with
 * @param {{ fractions?: number[], playMs?: number }} [options] where in the recording frames are
 *   taken (fractions of its duration), and for how long it is played from its start
 * @returns {Promise<{ ok: boolean, error?: string, width?: number, height?: number, durationSeconds?: number,
 *   frames?: Array<{ fraction: number, timeSeconds: number, image: object, pngBytes: Buffer }>,
 *   played?: { fromSeconds: number, toSeconds: number, advancedSeconds: number, decodedVideoFrames: number|null, audioBytesDecoded: number|null, ended: boolean } }>}
 *   `ok` false with `error` when the WebView could not load, seek or play the file. `image` is a
 *   decoded frame (lib/png.mjs), as it is shown: the file's rotation is already applied.
 */
export async function playInWebView(page, path, { fractions = [0.5], playMs = 700 } = {}) {
  const result = await page.evaluate(
    `(async () => {
      const video = document.createElement('video');
      const wait = (name, ms) =>
        new Promise((resolve, reject) => {
          const timer = setTimeout(() => done(new Error(name + ' did not come within ' + ms + ' ms (readyState ' + video.readyState + ')')), ms);
          const onEvent = () => done(null);
          const onError = () => done(new Error('media error ' + (video.error ? video.error.code + ' ' + video.error.message : 'unknown')));
          function done(error) {
            clearTimeout(timer);
            video.removeEventListener(name, onEvent);
            video.removeEventListener('error', onError);
            error ? reject(error) : resolve();
          }
          video.addEventListener(name, onEvent);
          video.addEventListener('error', onError);
        });
      video.muted = true;
      video.playsInline = true;
      video.preload = 'auto';
      video.style.cssText = 'position:fixed;left:0;top:0;width:2px;height:2px;opacity:0.01;pointer-events:none';
      document.body.appendChild(video);
      try {
        const loaded = wait('loadeddata', 10000);
        video.src = window.Capacitor.convertFileSrc(${JSON.stringify(path)});
        await loaded;
        const out = { ok: true, width: video.videoWidth, height: video.videoHeight, durationSeconds: video.duration, frames: [] };
        const canvas = document.createElement('canvas');
        canvas.width = video.videoWidth;
        canvas.height = video.videoHeight;
        const context = canvas.getContext('2d');
        for (const fraction of ${JSON.stringify(fractions)}) {
          const time = Math.max(0, Math.min(video.duration * fraction, video.duration - 0.05));
          const seeked = wait('seeked', 10000);
          video.currentTime = time;
          await seeked;
          context.drawImage(video, 0, 0);
          const url = canvas.toDataURL('image/png');
          out.frames.push({ fraction, timeSeconds: video.currentTime, png: url.slice(url.indexOf(',') + 1) });
        }
        const rewound = wait('seeked', 10000);
        video.currentTime = 0;
        await rewound;
        const from = video.currentTime;
        await video.play();
        await new Promise((resolve) => setTimeout(resolve, ${Number(playMs)}));
        video.pause();
        const quality = typeof video.getVideoPlaybackQuality === 'function' ? video.getVideoPlaybackQuality() : null;
        out.played = {
          fromSeconds: from,
          toSeconds: video.currentTime,
          advancedSeconds: video.currentTime - from,
          decodedVideoFrames: quality ? quality.totalVideoFrames : (video.webkitDecodedFrameCount ?? null),
          audioBytesDecoded: video.webkitAudioDecodedByteCount ?? null,
          ended: video.ended,
        };
        return out;
      } catch (error) {
        return { ok: false, error: String(error && error.message ? error.message : error) };
      } finally {
        video.pause();
        video.removeAttribute('src');
        video.load();
        video.remove();
      }
    })()`,
    { timeoutMs: 60_000 },
  );
  if (!result?.ok) {
    return { ok: false, error: result?.error ?? 'the page gave no answer' };
  }
  return {
    ...result,
    frames: result.frames.map((frame) => {
      const pngBytes = Buffer.from(frame.png, 'base64');
      return { fraction: frame.fraction, timeSeconds: frame.timeSeconds, image: decodePng(pngBytes), pngBytes };
    }),
  };
}

/**
 * Whether a decoded frame shows a picture at all: a frame of one colour - black, green, grey - is
 * what a recording with no usable data decodes to.
 *
 * @returns {{ distinct: number, mean: number[], isPicture: boolean }} how many coarse colours a
 *   grid of samples holds, and their mean
 */
export function frameContent(image, { columns = 24, rows = 24 } = {}) {
  const seen = new Set();
  const sum = [0, 0, 0];
  let count = 0;
  for (let row = 0; row < rows; row++) {
    for (let column = 0; column < columns; column++) {
      const x = Math.min(image.width - 1, Math.floor(((column + 0.5) * image.width) / columns));
      const y = Math.min(image.height - 1, Math.floor(((row + 0.5) * image.height) / rows));
      const [r, g, b] = image.at(x, y);
      seen.add(`${r >> 4},${g >> 4},${b >> 4}`);
      sum[0] += r;
      sum[1] += g;
      sum[2] += b;
      count++;
    }
  }
  return { distinct: seen.size, mean: sum.map((value) => Math.round(value / count)), isPicture: seen.size >= 8 };
}
