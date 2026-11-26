// Tests of the JPEG detail reader (e2e/lib/jpeg-details.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { jpegDetails } from '../lib/jpeg-details.mjs';

const segment = (marker, payload) => {
  const header = Buffer.alloc(4);
  header[0] = 0xff;
  header[1] = marker;
  header.writeUInt16BE(payload.length + 2, 2);
  return Buffer.concat([header, payload]);
};
const SOI = Buffer.from([0xff, 0xd8]);
const SOS = Buffer.from([0xff, 0xda, 0x00, 0x02]);
const table = (id, first) => Buffer.from([id, ...Array.from({ length: 64 }, (_, index) => (first + index) & 0xff)]);

/** An EXIF block whose sub-directory holds PixelXDimension and PixelYDimension. */
function exif({ little, x, y, withDimensions = true }) {
  const tiff = Buffer.alloc(8 + 2 + 12 + 4 + 2 + 24 + 4);
  const w16 = (value, offset) => (little ? tiff.writeUInt16LE(value, offset) : tiff.writeUInt16BE(value, offset));
  const w32 = (value, offset) => (little ? tiff.writeUInt32LE(value, offset) : tiff.writeUInt32BE(value, offset));
  tiff.write(little ? 'II' : 'MM', 0, 'latin1');
  w16(42, 2);
  w32(8, 4);
  w16(1, 8); // IFD0: one entry
  w16(withDimensions ? 0x8769 : 0x0112, 10);
  w16(4, 12);
  w32(1, 14);
  w32(26, 18); // the sub-directory starts at 26
  w32(0, 22);
  w16(2, 26); // two entries
  w16(0xa002, 28);
  w16(4, 30); // LONG
  w32(1, 32);
  w32(x, 36);
  w16(0xa003, 40);
  w16(3, 42); // SHORT
  w32(1, 44);
  w16(y, 48);
  return segment(0xe1, Buffer.concat([Buffer.from('Exif\0\0', 'latin1'), tiff]));
}

describe('jpegDetails', () => {
  it('reads quantisation table 0 wherever it stands in the segment', () => {
    const chromaFirst = Buffer.concat([SOI, segment(0xdb, Buffer.concat([table(1, 100), table(0, 3)])), SOS]);
    const separate = Buffer.concat([SOI, segment(0xdb, table(1, 100)), segment(0xdb, table(0, 3)), SOS]);

    assert.deepEqual(jpegDetails(chromaFirst).luminanceTable.slice(0, 3), [3, 4, 5]);
    assert.equal(jpegDetails(chromaFirst).luminanceTable.length, 64);
    assert.deepEqual(jpegDetails(separate).luminanceTable, jpegDetails(chromaFirst).luminanceTable);
  });

  it('tells two qualities apart by their tables', () => {
    const low = Buffer.concat([SOI, segment(0xdb, table(0, 40)), SOS]);
    const high = Buffer.concat([SOI, segment(0xdb, table(0, 1)), SOS]);

    assert.notDeepEqual(jpegDetails(low).luminanceTable, jpegDetails(high).luminanceTable);
  });

  it('reads the EXIF pixel dimensions in either byte order, LONG and SHORT', () => {
    for (const little of [true, false]) {
      const bytes = Buffer.concat([SOI, exif({ little, x: 1920, y: 1010 }), segment(0xdb, table(0, 2)), SOS]);

      const details = jpegDetails(bytes);

      assert.equal(details.pixelXDimension, 1920);
      assert.equal(details.pixelYDimension, 1010);
      assert.equal(details.luminanceTable[0], 2);
    }
  });

  it('answers nulls for a JPEG without EXIF, without the sub-directory, or without a table', () => {
    const bare = Buffer.concat([SOI, SOS]);
    const noSubDirectory = Buffer.concat([SOI, exif({ little: true, x: 1, y: 1, withDimensions: false }), SOS]);

    assert.deepEqual(jpegDetails(bare), { luminanceTable: null, pixelXDimension: null, pixelYDimension: null });
    assert.deepEqual(jpegDetails(noSubDirectory), { luminanceTable: null, pixelXDimension: null, pixelYDimension: null });
  });

  it('stops at the scan data', () => {
    const afterScan = Buffer.concat([SOI, SOS, segment(0xdb, table(0, 9))]);

    assert.equal(jpegDetails(afterScan).luminanceTable, null);
  });
});
