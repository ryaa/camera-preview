// Writes the stationary test scene (see lib/scene.mjs) as a PNG, to be given to an emulator as its
// camera picture:
//
//   node e2e/camera-scene.mjs <file.png>
//   emulator -avd <name> -camera-back imagefile:<file.png> -camera-front imagefile:<file.png>
import { writeFileSync } from 'node:fs';
import { resolve } from 'node:path';

import { encodePng } from './lib/png.mjs';
import { scene, SCENE_HEIGHT, SCENE_WIDTH } from './lib/scene.mjs';

const target = process.argv[2];
if (!target) {
  console.error('usage: node e2e/camera-scene.mjs <file.png>');
  process.exit(2);
}
writeFileSync(resolve(target), encodePng(scene()));
console.log(`${resolve(target)}: ${SCENE_WIDTH}x${SCENE_HEIGHT}`);
