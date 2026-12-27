import {
  COVERAGE_ITEMS,
  METHOD_NAMES,
  coverageIdsForCall,
  coverageItem,
  isExpectedUnsupported,
  normalizePlatform,
  supportFor,
  supportSymbol,
} from './capabilities';
import { START_OPTION_KEYS } from './option-model';

describe('capabilities', () => {
  it('lists the 11 public methods', () => {
    expect(METHOD_NAMES.length).toBe(11);
    expect(new Set(METHOD_NAMES).size).toBe(11);
  });

  it('has a coverage row for every method', () => {
    for (const method of METHOD_NAMES) {
      expect(coverageItem(method)?.kind).withContext(method).toBe('method');
    }
  });

  it('has a coverage row for every start() option', () => {
    for (const key of START_OPTION_KEYS) {
      expect(coverageItem(`start.${key}`)?.kind).withContext(key).toBe('start-option');
    }
    expect(COVERAGE_ITEMS.filter((item) => item.kind === 'start-option').length).toBe(START_OPTION_KEYS.length);
  });

  it('has a coverage row for every option of the other calls, including the undeclared recording keys', () => {
    const ids = COVERAGE_ITEMS.filter((item) => item.kind === 'call-option').map((item) => item.id);

    expect(ids.sort()).toEqual(
      [
        'capture.quality',
        'capture.width',
        'capture.height',
        'captureSample.quality',
        'setOpacity.opacity',
        'setFlashMode.flashMode',
        'startRecordVideo.position',
        'startRecordVideo.width',
        'startRecordVideo.height',
        'startRecordVideo.withFlash',
        'startRecordVideo.maxDuration',
      ].sort(),
    );
    expect(coverageItem('startRecordVideo.withFlash')?.undeclared).toBeTrue();
    expect(coverageItem('startRecordVideo.maxDuration')?.undeclared).toBeTrue();
  });

  it('uses each id once and states support for all three platforms', () => {
    expect(new Set(COVERAGE_ITEMS.map((item) => item.id)).size).toBe(COVERAGE_ITEMS.length);
    for (const item of COVERAGE_ITEMS) {
      for (const platform of ['android', 'ios', 'web'] as const) {
        expect(['supported', 'partial', 'unsupported'])
          .withContext(`${item.id} on ${platform}`)
          .toContain(item.support[platform].level);
      }
    }
  });

  it('explains every partial or unsupported entry', () => {
    for (const item of COVERAGE_ITEMS) {
      for (const platform of ['android', 'ios', 'web'] as const) {
        const support = item.support[platform];
        if (support.level !== 'supported') {
          expect(support.note).withContext(`${item.id} on ${platform}`).toBeTruthy();
        }
      }
    }
  });

  it('treats a rejection as expected only where the method is unsupported', () => {
    expect(isExpectedUnsupported('isCameraStarted', 'web')).toBeTrue();
    expect(isExpectedUnsupported('flip', 'web')).toBeTrue();
    expect(isExpectedUnsupported('setOpacity', 'ios')).toBeTrue();
    expect(isExpectedUnsupported('startRecordVideo', 'web')).toBeTrue();

    expect(isExpectedUnsupported('isCameraStarted', 'android')).toBeFalse();
    expect(isExpectedUnsupported('capture', 'web')).toBeFalse();
    // Partial support is not "unsupported": a rejection there is a real failure.
    expect(isExpectedUnsupported('captureSample', 'web')).toBeFalse();
    expect(isExpectedUnsupported('stopRecordVideo', 'ios')).toBeFalse();
  });

  it('describes Android at migration stage 3C: all eleven methods work, recording included', () => {
    for (const method of METHOD_NAMES) {
      expect(supportFor(method, 'android').level).withContext(method).toBe('supported');
      // Nothing is the build's limitation any more: a rejection of any method is a failure of the run.
      expect(isExpectedUnsupported(method, 'android')).withContext(method).toBeFalse();
    }
    // No entry names a migration stage or a method that is not available yet.
    for (const item of COVERAGE_ITEMS) {
      expect(item.support.android.note ?? '')
        .withContext(item.id)
        .not.toMatch(/not available in this build|migration stage/i);
    }

    // Recording: when the start resolves, what the stop hands out, and who asks for the microphone.
    expect(supportFor('startRecordVideo', 'android').note).toContain('resolves once the recorder has started');
    expect(supportFor('startRecordVideo', 'android').note).toContain('asks for the microphone itself');
    expect(supportFor('stopRecordVideo', 'android').note).toContain('{ videoFilePath }');
    expect(supportFor('stopRecordVideo', 'android').note).toContain('with or without a preview running');
    expect(supportFor('start.disableAudio', 'android')).toEqual({
      level: 'supported',
      note: 'recordings of this preview have no audio track, and the microphone is not asked for',
    });
    // The two keys the typings do not declare are the two recording options Android uses.
    expect(supportFor('startRecordVideo.withFlash', 'android').level).toBe('supported');
    expect(supportFor('startRecordVideo.withFlash', 'android').note).toContain('torch');
    expect(supportFor('startRecordVideo.maxDuration', 'android').level).toBe('supported');
    expect(supportFor('startRecordVideo.maxDuration', 'android').note).toContain('milliseconds');
    expect(supportFor('startRecordVideo.maxDuration', 'android').note).toContain('0 or omitted means no limit');
    // The declared ones are accepted and not used: a recording is of the lens and rectangle of the preview.
    for (const key of ['position', 'width', 'height']) {
      expect(supportFor(`startRecordVideo.${key}`, 'android'))
        .withContext(key)
        .toEqual({
          level: 'partial',
          note: 'accepted and ignored: the lens in use and the preview rectangle are recorded',
        });
    }
    // Those three are the only options of any call that Android does not act on.
    const notActedOn = COVERAGE_ITEMS.filter(
      (item) => item.kind === 'call-option' && item.support.android.level !== 'supported',
    ).map((item) => item.id);
    expect(notActedOn.sort()).toEqual(['startRecordVideo.height', 'startRecordVideo.position', 'startRecordVideo.width']);

    // A sample is base64 whatever storeToFile says, and its quality is checked like a capture's.
    expect(supportFor('captureSample', 'android').note).toContain('always base64');
    expect(supportFor('captureSample.quality', 'android').level).toBe('supported');
    expect(supportFor('start.storeToFile', 'android').note).toContain('capture() only');
    // Flash, opacity and the gestures are implemented: what they need is said where it is asked for.
    expect(supportFor('getSupportedFlashModes', 'android').note).toContain('an empty list when it has none');
    expect(supportFor('setFlashMode.flashMode', 'android').level).toBe('supported');
    expect(supportFor('setOpacity', 'android').note).toContain('needs enableOpacity');
    expect(supportFor('setOpacity.opacity', 'android').level).toBe('supported');
    expect(supportFor('start.enableOpacity', 'android').level).toBe('supported');
    expect(supportFor('start.enableZoom', 'android').level).toBe('supported');
    expect(supportFor('start.enableZoom', 'android').note).toContain('inside the preview rectangle');
    // The footer option now applies without a height as well.
    expect(supportFor('start.paddingBottom', 'android').level).toBe('supported');
  });

  it('keeps recording as it was on iOS and the web', () => {
    expect(supportFor('startRecordVideo', 'ios').level).toBe('partial');
    expect(supportFor('stopRecordVideo', 'ios').level).toBe('partial');
    expect(supportFor('startRecordVideo', 'web').level).toBe('unsupported');
    expect(supportFor('stopRecordVideo', 'web').level).toBe('unsupported');
    for (const key of ['position', 'width', 'height', 'withFlash', 'maxDuration']) {
      expect(supportFor(`startRecordVideo.${key}`, 'ios')).withContext(key).toEqual({ level: 'unsupported', note: 'ignored' });
      expect(supportFor(`startRecordVideo.${key}`, 'web'))
        .withContext(key)
        .toEqual({ level: 'unsupported', note: 'method rejects' });
    }
    expect(supportFor('start.disableAudio', 'ios').level).toBe('supported');
    expect(supportFor('start.disableAudio', 'web')).toEqual({ level: 'supported', note: 'omitting it asks for the microphone' });
  });

  it('marks the method and each option key that was sent as exercised', () => {
    expect(coverageIdsForCall('start', { position: 'rear', toBack: true, unknownKey: 1 })).toEqual([
      'start',
      'start.position',
      'start.toBack',
    ]);
    expect(coverageIdsForCall('capture', {})).toEqual(['capture']);
    expect(coverageIdsForCall('stop', undefined)).toEqual(['stop']);
    expect(coverageIdsForCall('startRecordVideo', { withFlash: true, maxDuration: 1000 })).toEqual([
      'startRecordVideo',
      'startRecordVideo.withFlash',
      'startRecordVideo.maxDuration',
    ]);
  });

  it('falls back to "supported" for an unknown id and maps platform names', () => {
    expect(supportFor('nothing', 'android').level).toBe('supported');
    expect(normalizePlatform('android')).toBe('android');
    expect(normalizePlatform('ios')).toBe('ios');
    expect(normalizePlatform('web')).toBe('web');
    expect(normalizePlatform('electron')).toBe('web');
    expect([supportSymbol('supported'), supportSymbol('partial'), supportSymbol('unsupported')]).toEqual(['✓', '◐', '✗']);
  });
});
