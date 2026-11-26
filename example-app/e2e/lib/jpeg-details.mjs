// Two facts about a JPEG that the format-and-size reader in image-info.mjs does not need: the
// luminance quantisation table (which changes with the encoder's quality) and the pixel dimensions
// recorded in its EXIF block. Read straight from the bytes; nothing is decoded.

/** Walks the segments before the scan data. */
function* segments(bytes) {
  let offset = 2;
  while (offset + 4 <= bytes.length && bytes[offset] === 0xff) {
    const marker = bytes[offset + 1];
    if (marker === 0xff) {
      offset += 1;
      continue;
    }
    if (marker === 0xda || marker === 0xd9) {
      return;
    }
    const length = bytes.readUInt16BE(offset + 2);
    yield { marker, start: offset + 4, end: offset + 2 + length };
    offset += 2 + length;
  }
}

/** The 64 entries of quantisation table 0 in file order, or null when the file has none. */
function luminanceTable(bytes) {
  for (const segment of segments(bytes)) {
    if (segment.marker !== 0xdb) {
      continue;
    }
    let offset = segment.start;
    while (offset < segment.end) {
      const precision = bytes[offset] >> 4;
      const id = bytes[offset] & 0x0f;
      const width = precision === 0 ? 1 : 2;
      if (id === 0) {
        const table = [];
        for (let index = 0; index < 64; index++) {
          table.push(width === 1 ? bytes[offset + 1 + index] : bytes.readUInt16BE(offset + 1 + index * 2));
        }
        return table;
      }
      offset += 1 + 64 * width;
    }
  }
  return null;
}

/** PixelXDimension and PixelYDimension of the EXIF sub-directory, or nulls. */
function exifPixelDimensions(bytes) {
  for (const segment of segments(bytes)) {
    if (segment.marker !== 0xe1 || bytes.toString('latin1', segment.start, segment.start + 6) !== 'Exif\0\0') {
      continue;
    }
    const tiff = segment.start + 6;
    const little = bytes.toString('latin1', tiff, tiff + 2) === 'II';
    const u16 = (offset) => (little ? bytes.readUInt16LE(offset) : bytes.readUInt16BE(offset));
    const u32 = (offset) => (little ? bytes.readUInt32LE(offset) : bytes.readUInt32BE(offset));
    const entries = (directory) => {
      const result = new Map();
      if (directory + 2 > segment.end) {
        return result;
      }
      const count = u16(directory);
      for (let index = 0; index < count; index++) {
        const entry = directory + 2 + index * 12;
        if (entry + 12 > segment.end) {
          break;
        }
        const type = u16(entry + 2);
        // SHORT values sit in the first two bytes of the value field, LONG values fill it.
        result.set(u16(entry), type === 3 ? u16(entry + 8) : u32(entry + 8));
      }
      return result;
    };
    const exifPointer = entries(tiff + u32(tiff + 4)).get(0x8769);
    if (exifPointer === undefined) {
      return { pixelXDimension: null, pixelYDimension: null };
    }
    const exif = entries(tiff + exifPointer);
    return { pixelXDimension: exif.get(0xa002) ?? null, pixelYDimension: exif.get(0xa003) ?? null };
  }
  return { pixelXDimension: null, pixelYDimension: null };
}

export function jpegDetails(bytes) {
  return { luminanceTable: luminanceTable(bytes), ...exifPixelDimensions(bytes) };
}
