// Reads image facts from encoded bytes on the host. This is deliberately a second, independent
// implementation of the in-app inspector (src/app/harness/image-inspector.ts): every run compares
// the two, so a mistake in either reader shows up as a disagreement instead of as a wrong baseline.

const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);

export function detectFormat(bytes) {
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return 'jpeg';
  }
  if (bytes.length >= 8 && bytes.subarray(0, 8).equals(PNG_SIGNATURE)) {
    return 'png';
  }
  return 'unknown';
}

export function extensionFor(format) {
  return format === 'jpeg' ? 'jpg' : format === 'png' ? 'png' : 'bin';
}

/**
 * @returns {{format: string, byteLength: number, encodedWidth: number|null, encodedHeight: number|null,
 *   displayWidth: number|null, displayHeight: number|null, hasExif: boolean|null,
 *   orientation: number|null, hasThumbnail: boolean|null}}
 * `hasExif`, `orientation` and `hasThumbnail` are `null` for formats where they do not apply.
 */
export function inspectImage(bytes) {
  const format = detectFormat(bytes);
  const info = {
    format,
    byteLength: bytes.length,
    encodedWidth: null,
    encodedHeight: null,
    displayWidth: null,
    displayHeight: null,
    hasExif: null,
    orientation: null,
    hasThumbnail: null,
  };

  if (format === 'png') {
    if (bytes.length >= 24 && bytes.toString('latin1', 12, 16) === 'IHDR') {
      info.encodedWidth = bytes.readUInt32BE(16);
      info.encodedHeight = bytes.readUInt32BE(20);
      info.displayWidth = info.encodedWidth;
      info.displayHeight = info.encodedHeight;
    }
    return info;
  }
  if (format !== 'jpeg') {
    return info;
  }

  info.hasExif = false;
  info.hasThumbnail = false;
  let offset = 2;
  while (offset + 4 <= bytes.length && bytes[offset] === 0xff) {
    const marker = bytes[offset + 1];
    if (marker === 0xff) {
      offset += 1;
      continue;
    }
    if (marker === 0xd8 || marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) {
      offset += 2;
      continue;
    }
    if (marker === 0xd9 || marker === 0xda) {
      break;
    }
    const length = bytes.readUInt16BE(offset + 2);
    if (length < 2 || offset + 2 + length > bytes.length) {
      break;
    }

    if (marker === 0xe1 && bytes.toString('latin1', offset + 4, offset + 10) === 'Exif\0\0') {
      info.hasExif = true;
      readExif(bytes, offset + 10, offset + 2 + length, info);
    } else if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker)) {
      info.encodedHeight = bytes.readUInt16BE(offset + 5);
      info.encodedWidth = bytes.readUInt16BE(offset + 7);
    }
    offset += 2 + length;
  }

  if (info.encodedWidth !== null) {
    const swap = info.orientation !== null && info.orientation >= 5 && info.orientation <= 8;
    info.displayWidth = swap ? info.encodedHeight : info.encodedWidth;
    info.displayHeight = swap ? info.encodedWidth : info.encodedHeight;
  }
  return info;
}

function readExif(bytes, tiff, end, info) {
  if (tiff + 8 > end) {
    return;
  }
  const order = bytes.toString('latin1', tiff, tiff + 2);
  if (order !== 'II' && order !== 'MM') {
    return;
  }
  const little = order === 'II';
  const u16 = (at) => (little ? bytes.readUInt16LE(at) : bytes.readUInt16BE(at));
  const u32 = (at) => (little ? bytes.readUInt32LE(at) : bytes.readUInt32BE(at));
  const value = (type, at) => (type === 3 ? u16(at) : type === 4 ? u32(at) : null);

  const walk = (ifd, visit) => {
    if (ifd < tiff || ifd + 2 > end) {
      return 0;
    }
    const count = u16(ifd);
    for (let index = 0; index < count; index++) {
      const entry = ifd + 2 + index * 12;
      if (entry + 12 > end) {
        return 0;
      }
      visit(u16(entry), u16(entry + 2), entry + 8);
    }
    const next = ifd + 2 + count * 12;
    return next + 4 <= end ? u32(next) : 0;
  };

  const ifd1 = walk(tiff + u32(tiff + 4), (tag, type, at) => {
    if (tag === 0x0112) {
      info.orientation = value(type, at);
    }
  });
  if (ifd1 > 0) {
    let thumbnailOffset = 0;
    let thumbnailLength = 0;
    walk(tiff + ifd1, (tag, type, at) => {
      if (tag === 0x0201) {
        thumbnailOffset = value(type, at) ?? 0;
      } else if (tag === 0x0202) {
        thumbnailLength = value(type, at) ?? 0;
      }
    });
    info.hasThumbnail = thumbnailOffset > 0 && thumbnailLength > 0;
  }
}

/**
 * Duration and track kinds of an MP4 file, read from its `moov` box. Enough to tell whether a
 * recording is a playable container with a video track, and whether it has an audio track.
 */
export function inspectMp4(bytes) {
  const info = { isMp4: false, durationSeconds: null, tracks: [] };
  const boxes = (start, end, visit) => {
    let offset = start;
    while (offset + 8 <= end) {
      let size = bytes.readUInt32BE(offset);
      const type = bytes.toString('latin1', offset + 4, offset + 8);
      let header = 8;
      if (size === 1 && offset + 16 <= end) {
        size = Number(bytes.readBigUInt64BE(offset + 8));
        header = 16;
      } else if (size === 0) {
        size = end - offset;
      }
      if (size < header || offset + size > end) {
        return;
      }
      visit(type, offset + header, offset + size);
      offset += size;
    }
  };

  boxes(0, bytes.length, (type, start, end) => {
    if (type === 'ftyp') {
      info.isMp4 = true;
    } else if (type === 'moov') {
      boxes(start, end, (inner, innerStart, innerEnd) => {
        if (inner === 'mvhd') {
          const version = bytes[innerStart];
          const timescale = bytes.readUInt32BE(innerStart + (version === 1 ? 20 : 12));
          const duration =
            version === 1 ? Number(bytes.readBigUInt64BE(innerStart + 24)) : bytes.readUInt32BE(innerStart + 16);
          info.durationSeconds = timescale > 0 ? duration / timescale : null;
        } else if (inner === 'trak') {
          boxes(innerStart, innerEnd, (trak, trakStart, trakEnd) => {
            if (trak === 'mdia') {
              boxes(trakStart, trakEnd, (mdia, mdiaStart) => {
                if (mdia === 'hdlr') {
                  info.tracks.push(bytes.toString('latin1', mdiaStart + 8, mdiaStart + 12));
                }
              });
            }
          });
        }
      });
    }
  });
  return info;
}

/** Walks the boxes of an MP4 between two offsets; a box that does not fit ends the walk. */
function walkBoxes(bytes, start, end, visit) {
  let offset = start;
  while (offset + 8 <= end) {
    let size = bytes.readUInt32BE(offset);
    const type = bytes.toString('latin1', offset + 4, offset + 8);
    let header = 8;
    if (size === 1 && offset + 16 <= end) {
      size = Number(bytes.readBigUInt64BE(offset + 8));
      header = 16;
    } else if (size === 0) {
      size = end - offset;
    }
    if (size < header || offset + size > end) {
      return;
    }
    visit(type, offset + header, offset + size);
    offset += size;
  }
}

/** The turn a track header's matrix asks a player for, clockwise in degrees; null for any other matrix. */
function rotationOf(a, b, c, d) {
  const key = [a, b, c, d].map((value) => Math.sign(Math.round(value / 65536))).join(',');
  return { '1,0,0,1': 0, '0,1,-1,0': 90, '-1,0,0,-1': 180, '0,-1,1,0': 270 }[key] ?? null;
}

/**
 * What a recording is, track by track, read from its `moov` box: the codec, how many samples there
 * are and how long they last, the coded size of the video and the turn a player has to apply to
 * it, the channels and the rate of the audio - and how many bytes of media the file holds.
 *
 * This says what the file claims. That it plays is a different question, which only a decoder
 * answers (lib/video-playback.mjs).
 *
 * @returns {{ isMp4: boolean, durationSeconds: number|null, mediaBytes: number, video: Array<object>, audio: Array<object>, other: string[] }}
 *   `video` entries: `{ codec, width, height, rotation, displayWidth, displayHeight, samples, durationSeconds }`
 *   (`rotation` null when the matrix is not a quarter turn; `display*` are the size as it is played);
 *   `audio` entries: `{ codec, channels, sampleRate, samples, durationSeconds }`
 */
export function describeMp4(bytes) {
  const info = { isMp4: false, durationSeconds: null, mediaBytes: 0, video: [], audio: [], other: [] };
  const fits = (offset, length, end) => offset >= 0 && offset + length <= end;
  walkBoxes(bytes, 0, bytes.length, (type, start, end) => {
    if (type === 'ftyp') {
      info.isMp4 = true;
    } else if (type === 'mdat') {
      info.mediaBytes += end - start;
    } else if (type === 'moov') {
      walkBoxes(bytes, start, end, (inner, innerStart, innerEnd) => {
        if (inner === 'mvhd' && fits(innerStart, bytes[innerStart] === 1 ? 32 : 20, innerEnd)) {
          const version = bytes[innerStart];
          const timescale = bytes.readUInt32BE(innerStart + (version === 1 ? 20 : 12));
          const duration = version === 1 ? Number(bytes.readBigUInt64BE(innerStart + 24)) : bytes.readUInt32BE(innerStart + 16);
          info.durationSeconds = timescale > 0 ? duration / timescale : null;
        } else if (inner === 'trak') {
          const track = { handler: null, codec: null, samples: null, durationSeconds: null, rotation: null, headerWidth: null, headerHeight: null };
          walkBoxes(bytes, innerStart, innerEnd, (trak, trakStart, trakEnd) => {
            if (trak === 'tkhd') {
              const matrix = trakStart + (bytes[trakStart] === 1 ? 52 : 40);
              if (fits(matrix, 44, trakEnd)) {
                track.rotation = rotationOf(bytes.readInt32BE(matrix), bytes.readInt32BE(matrix + 4), bytes.readInt32BE(matrix + 12), bytes.readInt32BE(matrix + 16));
                track.headerWidth = bytes.readUInt32BE(matrix + 36) / 65536;
                track.headerHeight = bytes.readUInt32BE(matrix + 40) / 65536;
              }
            } else if (trak === 'mdia') {
              walkBoxes(bytes, trakStart, trakEnd, (mdia, mdiaStart, mdiaEnd) => {
                if (mdia === 'hdlr' && fits(mdiaStart, 12, mdiaEnd)) {
                  track.handler = bytes.toString('latin1', mdiaStart + 8, mdiaStart + 12);
                } else if (mdia === 'mdhd' && fits(mdiaStart, bytes[mdiaStart] === 1 ? 32 : 20, mdiaEnd)) {
                  const version = bytes[mdiaStart];
                  const timescale = bytes.readUInt32BE(mdiaStart + (version === 1 ? 20 : 12));
                  const duration = version === 1 ? Number(bytes.readBigUInt64BE(mdiaStart + 24)) : bytes.readUInt32BE(mdiaStart + 16);
                  track.durationSeconds = timescale > 0 ? duration / timescale : null;
                } else if (mdia === 'minf') {
                  walkBoxes(bytes, mdiaStart, mdiaEnd, (minf, minfStart, minfEnd) => {
                    if (minf !== 'stbl') {
                      return;
                    }
                    walkBoxes(bytes, minfStart, minfEnd, (stbl, stblStart, stblEnd) => {
                      if (stbl === 'stsz' && fits(stblStart, 12, stblEnd)) {
                        track.samples = bytes.readUInt32BE(stblStart + 8);
                      } else if (stbl === 'stsd' && fits(stblStart, 16, stblEnd)) {
                        // The first sample entry: its type is the codec; what follows depends on the kind of track.
                        const entry = stblStart + 8;
                        track.codec = bytes.toString('latin1', entry + 4, entry + 8);
                        track.entry = { offset: entry, end: stblEnd };
                      }
                    });
                  });
                }
              });
            }
          });
          const entry = track.entry;
          if (track.handler === 'vide') {
            const coded = entry && fits(entry.offset + 32, 4, entry.end) ? { width: bytes.readUInt16BE(entry.offset + 32), height: bytes.readUInt16BE(entry.offset + 34) } : { width: null, height: null };
            const turned = track.rotation === 90 || track.rotation === 270;
            info.video.push({
              codec: track.codec,
              width: coded.width,
              height: coded.height,
              rotation: track.rotation,
              displayWidth: turned ? coded.height : coded.width,
              displayHeight: turned ? coded.width : coded.height,
              samples: track.samples,
              durationSeconds: track.durationSeconds,
            });
          } else if (track.handler === 'soun') {
            const has = entry && fits(entry.offset + 24, 12, entry.end);
            info.audio.push({
              codec: track.codec,
              channels: has ? bytes.readUInt16BE(entry.offset + 24) : null,
              sampleRate: has ? bytes.readUInt16BE(entry.offset + 32) : null,
              samples: track.samples,
              durationSeconds: track.durationSeconds,
            });
          } else if (track.handler) {
            info.other.push(track.handler);
          }
        }
      });
    }
  });
  return info;
}
