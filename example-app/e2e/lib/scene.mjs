// The stationary test scene for content checks: a picture with no symmetry, in which every place
// looks different, so that a photo that is shifted, zoomed, turned or mirrored relative to the
// preview cannot be mistaken for a correct one.
//
// It is given to the emulator as the camera's picture:
//
//   node e2e/camera-scene.mjs /tmp/camera-scene.png
//   emulator -avd <name> -camera-back imagefile:/tmp/camera-scene.png -camera-front imagefile:/tmp/camera-scene.png
//
// What is in it:
//   - a background whose red grows from left to right and whose green grows from top to bottom, with
//     no blue: the four corners are dark, red, green and yellow, which shows at a glance which way up
//     a picture is and whether it is mirrored;
//   - marks, which are the only things with blue in them and therefore easy to find in any copy:
//       * dots of several sizes at places that follow no pattern (a regular grid would look the same
//         after a shift by one step);
//       * a bar near each edge, each of a different length and place: one long bar at the top, two
//         short ones at the bottom, a tall one at the left, a small square at the right;
//       * a cross in the centre;
//       * a letter F - twice, once near the centre and once in the left third - which no turn and no
//         mirror maps onto itself.
//
// The marks' places are fixed numbers, not random: the same scene is produced every time.

export const SCENE_WIDTH = 1280;
export const SCENE_HEIGHT = 960;

/** Red and green stay inside these ranges so that no part of the scene is close to pure magenta. */
const RED = [40, 200];
const GREEN = [60, 200];
const MARK_BLUE = 255;

/** Dots: [x, y, radius] as fractions of the scene's width (x, radius) and height (y). */
export const DOTS = [
  [0.062, 0.118, 0.016], [0.171, 0.071, 0.022], [0.262, 0.142, 0.013], [0.355, 0.083, 0.018], [0.447, 0.131, 0.024],
  [0.561, 0.094, 0.014], [0.648, 0.152, 0.02], [0.741, 0.079, 0.016], [0.838, 0.137, 0.023], [0.931, 0.098, 0.013],
  [0.094, 0.283, 0.021], [0.203, 0.246, 0.014], [0.297, 0.312, 0.019], [0.398, 0.262, 0.012], [0.607, 0.291, 0.022],
  [0.702, 0.249, 0.015], [0.793, 0.318, 0.018], [0.902, 0.271, 0.02], [0.131, 0.452, 0.013], [0.226, 0.518, 0.023],
  [0.318, 0.441, 0.017], [0.672, 0.462, 0.014], [0.768, 0.531, 0.021], [0.861, 0.447, 0.016], [0.944, 0.522, 0.019],
  [0.078, 0.631, 0.02], [0.182, 0.702, 0.015], [0.283, 0.648, 0.022], [0.381, 0.713, 0.013], [0.472, 0.662, 0.018],
  [0.571, 0.722, 0.02], [0.663, 0.651, 0.012], [0.752, 0.708, 0.023], [0.853, 0.642, 0.014], [0.936, 0.717, 0.017],
  [0.112, 0.862, 0.018], [0.218, 0.821, 0.013], [0.322, 0.878, 0.021], [0.424, 0.829, 0.015], [0.528, 0.871, 0.023],
  [0.626, 0.818, 0.016], [0.721, 0.869, 0.012], [0.823, 0.826, 0.02], [0.917, 0.874, 0.015],
];

/** Rectangles: [left, top, right, bottom] as fractions; named for what they are. */
export const BARS = {
  top: [0.36, 0.018, 0.64, 0.036],
  bottomLeft: [0.3, 0.955, 0.4, 0.975],
  bottomRight: [0.6, 0.955, 0.7, 0.975],
  left: [0.012, 0.36, 0.026, 0.6],
  right: [0.972, 0.47, 0.99, 0.5],
  crossHorizontal: [0.46, 0.488, 0.54, 0.512],
  crossVertical: [0.491, 0.446, 0.509, 0.554],
  fStem: [0.4, 0.345, 0.415, 0.455],
  fTop: [0.415, 0.345, 0.46, 0.365],
  fMiddle: [0.415, 0.39, 0.445, 0.408],
  // A second F in the left third: an emulator held upright shows only that part of the scene.
  fLeftStem: [0.165, 0.335, 0.18, 0.445],
  fLeftTop: [0.18, 0.335, 0.225, 0.355],
  fLeftMiddle: [0.18, 0.38, 0.21, 0.398],
};

function isMark(u, v, aspect) {
  for (const [left, top, right, bottom] of Object.values(BARS)) {
    if (u >= left && u < right && v >= top && v < bottom) {
      return true;
    }
  }
  for (const [x, y, radius] of DOTS) {
    const dx = u - x;
    const dy = (v - y) / aspect;
    if (dx * dx + dy * dy <= radius * radius) {
      return true;
    }
  }
  return false;
}

/** The scene as an image: `{ width, height, at(x, y) -> [r, g, b] }`. */
export function scene(width = SCENE_WIDTH, height = SCENE_HEIGHT) {
  const aspect = width / height;
  return {
    width,
    height,
    at(x, y) {
      const u = (x + 0.5) / width;
      const v = (y + 0.5) / height;
      const red = Math.round(RED[0] + (RED[1] - RED[0]) * u);
      const green = Math.round(GREEN[0] + (GREEN[1] - GREEN[0]) * v);
      return [red, green, isMark(u, v, aspect) ? MARK_BLUE : 0];
    },
  };
}
