// Tests of the scene, the PNG writer and the landmark comparison (e2e/lib/scene.mjs, png.mjs,
// landmarks.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { compareMarks, compareWithControls, CONTROLS, findMarks, isMarkColor, marksInPart, mirrored, movedMarks, oriented, withoutExif } from '../lib/landmarks.mjs';
import { cropImage, decodePng, encodePng } from '../lib/png.mjs';
import { BARS, DOTS, scene } from '../lib/scene.mjs';

/** A view of `image`: the region `box` (fractions), resampled to `width` x `height`. */
function view(image, box, width, height) {
  return {
    width,
    height,
    at(x, y) {
      const u = box.left + ((x + 0.5) / width) * (box.right - box.left);
      const v = box.top + ((y + 0.5) / height) * (box.bottom - box.top);
      return image.at(Math.min(image.width - 1, Math.floor(u * image.width)), Math.min(image.height - 1, Math.floor(v * image.height)));
    },
  };
}

const SCENE = scene();
/** What a tall preview shows: a part of the scene, as on a phone held upright. */
const TALL = { left: 0.02, top: 0.03, right: 0.4, bottom: 0.97 };
const WIDE = { left: 0.05, top: 0.2, right: 0.95, bottom: 0.8 };

describe('the test scene', () => {
  it('has marks that are the only blue in it, and no magenta that a measuring backdrop could be taken for', () => {
    let marks = 0;
    for (let y = 0; y < SCENE.height; y += 7) {
      for (let x = 0; x < SCENE.width; x += 7) {
        const [r, g, b] = SCENE.at(x, y);
        assert.ok(b === 0 || b === 255);
        marks += isMarkColor([r, g, b]) ? 1 : 0;
        assert.ok(!(Math.abs(r - 255) <= 40 && g <= 40 && b >= 215), `magenta at ${x},${y}`);
      }
    }
    assert.ok(marks > 500);
  });

  it('is found again mark by mark: every dot and every separate bar', () => {
    const marks = findMarks(SCENE);
    // The cross is one mark made of two bars, and each letter F is one mark made of three.
    const separateBars = Object.keys(BARS).filter((name) => !/^(cross|f)/.test(name)).length;
    const letters = new Set(Object.keys(BARS).filter((name) => /^f/.test(name)).map((name) => name.replace(/(Stem|Top|Middle)$/, ''))).size;
    assert.equal(marks.length, DOTS.length + separateBars + 1 + letters);
    for (const [x, y] of DOTS) {
      assert.ok(marks.some((mark) => Math.abs(mark.x - x) < 0.002 && Math.abs(mark.y - y) < 0.002), `dot at ${x},${y}`);
    }
  });

  it('looks different after every turn and every mirroring', () => {
    const marks = findMarks(view(SCENE, { left: 0, top: 0, right: 1, bottom: 1 }, 640, 480));
    assert.equal(compareMarks(marks, marks).pass, true);
    assert.equal(compareMarks(marks, movedMarks(marks, 'mirrored')).pass, false);
    assert.equal(compareMarks(marks, movedMarks(marks, 'upside-down')).pass, false);
    assert.equal(compareMarks(marks, findMarks(oriented(view(SCENE, { left: 0, top: 0, right: 1, bottom: 1 }, 640, 480), 4))).pass, false);
  });
});

describe('encodePng', () => {
  it('writes a PNG that reads back pixel for pixel', () => {
    const part = cropImage(SCENE, { left: 300, top: 200, width: 97, height: 61 });

    const decoded = decodePng(encodePng(part));

    assert.equal(decoded.width, 97);
    assert.equal(decoded.height, 61);
    for (const [x, y] of [[0, 0], [96, 60], [40, 30], [96, 0], [0, 60]]) {
      assert.deepEqual(decoded.at(x, y), SCENE.at(300 + x, 200 + y));
    }
  });
});

describe('oriented', () => {
  // 3 x 2, every pixel different: the red channel is the index.
  const image = { width: 3, height: 2, at: (x, y) => [y * 3 + x, 0, 0] };
  const rows = (shown) => Array.from({ length: shown.height }, (_, y) => Array.from({ length: shown.width }, (_, x) => shown.at(x, y)[0]));

  it('shows a picture the way its EXIF orientation says', () => {
    assert.deepEqual(rows(oriented(image, 1)), [[0, 1, 2], [3, 4, 5]]);
    assert.deepEqual(rows(oriented(image, 3)), [[5, 4, 3], [2, 1, 0]], 'half a turn');
    assert.deepEqual(rows(oriented(image, 6)), [[3, 0], [4, 1], [5, 2]], 'a quarter clockwise: the left column becomes the top row');
    assert.deepEqual(rows(oriented(image, 8)), [[2, 5], [1, 4], [0, 3]], 'a quarter anticlockwise');
    assert.deepEqual(rows(mirrored(image)), [[2, 1, 0], [5, 4, 3]]);
  });

  it('turns back with the opposite code', () => {
    assert.deepEqual(rows(oriented(oriented(image, 6), 8)), rows(image));
    assert.deepEqual(rows(oriented(oriented(image, 3), 3)), rows(image));
  });
});

describe('compareMarks', () => {
  for (const [name, box, previewSize, pictureSize] of [
    ['a tall view', TALL, [430, 950], [574, 1280]],
    ['a wide view', WIDE, [900, 600], [768, 512]],
  ]) {
    it(`finds every mark of ${name} at the same place in a photo of another resolution`, () => {
      const preview = findMarks(view(SCENE, box, ...previewSize));
      const picture = findMarks(view(SCENE, box, ...pictureSize));

      const result = compareWithControls(preview, picture);

      assert.equal(result.pass, true, JSON.stringify(result.unmatched));
      assert.ok(result.compared >= 8, `${result.compared} marks compared`);
      assert.ok(result.worst < 0.004, `worst ${result.worst}`);
      assert.equal(result.controlsRejected, true, JSON.stringify(result.controls));
    });

    it(`rejects a photo of ${name} that was cut from another place, zoomed, turned or mirrored`, () => {
      const preview = findMarks(view(SCENE, box, ...previewSize));
      const width = box.right - box.left;
      const height = box.bottom - box.top;
      const shifted = { ...box, left: box.left + 0.04 * width, right: box.right + 0.04 * width };
      const zoomed = { left: box.left + 0.05 * width, right: box.right - 0.05 * width, top: box.top + 0.05 * height, bottom: box.bottom - 0.05 * height };
      const good = view(SCENE, box, ...pictureSize);

      assert.equal(compareMarks(preview, findMarks(view(SCENE, shifted, ...pictureSize))).pass, false, 'shifted by 4 %');
      assert.equal(compareMarks(preview, findMarks(view(SCENE, zoomed, ...pictureSize))).pass, false, 'zoomed by 10 %');
      assert.equal(compareMarks(preview, findMarks(mirrored(good))).pass, false, 'mirrored');
      assert.equal(compareMarks(preview, findMarks(oriented(good, 3))).pass, false, 'upside down');
    });
  }

  it('accepts a difference inside the tolerance and reports its size', () => {
    const preview = findMarks(view(SCENE, TALL, 430, 950));
    const width = TALL.right - TALL.left;
    const slightly = { ...TALL, left: TALL.left + 0.008 * width, right: TALL.right + 0.008 * width };

    const result = compareMarks(preview, findMarks(view(SCENE, slightly, 574, 1280)));

    assert.equal(result.pass, true, JSON.stringify(result.unmatched));
    assert.ok(result.worst > 0.006 && result.worst < 0.011, `worst ${result.worst}`);
  });

  it('leaves out marks at the border and marks under something the system draws', () => {
    const preview = findMarks(view(SCENE, TALL, 430, 950));
    const picture = findMarks(view(SCENE, TALL, 574, 1280));
    const all = compareMarks(preview, picture);
    const withBand = compareMarks(preview, picture, { bands: [{ top: 0, bottom: 0.2 }] });

    assert.ok(withBand.compared < all.compared);
    assert.equal(withBand.pass, true);
    assert.ok(all.compared < preview.length, 'marks cut off by the border are not compared');
  });

  it('does not pass on too few marks, and says what it could not match', () => {
    const preview = findMarks(view(SCENE, TALL, 430, 950));
    assert.equal(compareMarks(preview.slice(0, 2), preview.slice(0, 2)).pass, false, 'two marks are not evidence');

    const missing = compareMarks(preview, preview.slice(3));
    assert.equal(missing.pass, false);
    assert.ok(missing.unmatched.every((entry) => entry.in === 'preview'));
  });

  it('has controls that a correct photo fails, each of them', () => {
    const preview = findMarks(view(SCENE, WIDE, 900, 600));
    const picture = findMarks(view(SCENE, WIDE, 768, 512));
    for (const kind of CONTROLS) {
      assert.equal(compareMarks(preview, movedMarks(picture, kind)).pass, false, kind);
    }
  });
});

describe('marksInPart', () => {
  // The rectangle is 2400 wide, the window shows its left 2272: the photo is of all of it.
  const whole = { left: 0.05, top: 0.2, right: 0.95, bottom: 0.8 };
  const fraction = 2272 / 2400;
  const visible = { ...whole, right: whole.left + (whole.right - whole.left) * fraction };
  const leftPart = { left: 0, top: 0, right: fraction, bottom: 1 };

  it('finds the marks of what is on screen in the matching part of a photo of the whole rectangle', () => {
    const preview = findMarks(view(SCENE, visible, 1136, 540));
    const photo = findMarks(view(SCENE, whole, 1280, 576));

    assert.equal(compareMarks(preview, photo).pass, false, 'the whole photo does not match the visible part');
    const result = compareWithControls(preview, marksInPart(photo, leftPart));

    assert.equal(result.pass, true, JSON.stringify(result.unmatched));
    assert.ok(result.compared >= 8);
    assert.ok(result.worst < 0.004, `worst ${result.worst}`);
    assert.equal(result.controlsRejected, true);
  });

  it('does not match when the strip is taken from the wrong edge or is twice as wide', () => {
    const preview = findMarks(view(SCENE, visible, 1136, 540));
    const photo = findMarks(view(SCENE, whole, 1280, 576));

    assert.equal(compareMarks(preview, marksInPart(photo, { left: 1 - fraction, top: 0, right: 1, bottom: 1 })).pass, false, 'the right part instead of the left');
    assert.equal(compareMarks(preview, marksInPart(photo, { left: 0, top: 0, right: 1 - 2 * (1 - fraction), bottom: 1 })).pass, false, 'twice the overflow');
    assert.equal(compareMarks(preview, marksInPart(photo, { left: 0, top: 0, right: 1, bottom: fraction })).pass, false, 'the strip at the bottom instead');
  });

  it('drops what lies outside the part and still rejects a photo that is shifted', () => {
    const photo = findMarks(view(SCENE, whole, 1280, 576));
    const inPart = marksInPart(photo, leftPart);
    assert.ok(inPart.length <= photo.length);
    assert.ok(inPart.every((mark) => mark.left < 1 && mark.right > 0));

    const preview = findMarks(view(SCENE, visible, 1136, 540));
    const shifted = { ...whole, left: whole.left + 0.03, right: whole.right + 0.03 };
    assert.equal(compareMarks(preview, marksInPart(findMarks(view(SCENE, shifted, 1280, 576)), leftPart)).pass, false);
  });

  it('is the identity for the whole picture', () => {
    const photo = findMarks(view(SCENE, whole, 640, 288));
    assert.deepEqual(marksInPart(photo, { left: 0, top: 0, right: 1, bottom: 1 }), photo);
  });
});

describe('withoutExif', () => {
  it('removes the EXIF segment and nothing else', () => {
    const exif = Buffer.concat([Buffer.from([0xff, 0xe1, 0x00, 0x0c]), Buffer.from('Exif\0\0', 'latin1'), Buffer.from([1, 2, 3, 4])]);
    const jfif = Buffer.concat([Buffer.from([0xff, 0xe0, 0x00, 0x06]), Buffer.from([9, 9, 9, 9])]);
    const rest = Buffer.from([0xff, 0xda, 0x00, 0x02, 0x11, 0x22, 0xff, 0xd9]);
    const jpeg = Buffer.concat([Buffer.from([0xff, 0xd8]), jfif, exif, rest]);

    assert.deepEqual(withoutExif(jpeg), Buffer.concat([Buffer.from([0xff, 0xd8]), jfif, rest]));
    assert.deepEqual(withoutExif(Buffer.concat([Buffer.from([0xff, 0xd8]), jfif, rest])), Buffer.concat([Buffer.from([0xff, 0xd8]), jfif, rest]));
  });
});
