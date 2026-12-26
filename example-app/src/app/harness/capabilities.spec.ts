import {
  ANDROID_NEXT_STAGE,
  COVERAGE_ITEMS,
  METHOD_NAMES,
  type MethodName,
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

  it('describes Android at migration stage 3B: nine methods work, the two recording methods reject by design', () => {
    const working: MethodName[] = [
      'start',
      'stop',
      'isCameraStarted',
      'flip',
      'capture',
      'captureSample',
      'getSupportedFlashModes',
      'setFlashMode',
      'setOpacity',
    ];
    const rejecting: MethodName[] = ['startRecordVideo', 'stopRecordVideo'];
    expect([...working, ...rejecting].sort()).toEqual([...METHOD_NAMES].sort());
    expect(ANDROID_NEXT_STAGE).toBe('not available in this build (migration stage 3b)');

    for (const method of working) {
      expect(supportFor(method, 'android').level).withContext(method).toBe('supported');
      expect(isExpectedUnsupported(method, 'android')).withContext(method).toBeFalse();
      // A rejection of an implemented method is a failure of the run, never the build's limitation.
      expect(supportFor(method, 'android').note ?? '')
        .withContext(method)
        .not.toContain(ANDROID_NEXT_STAGE);
    }
    for (const method of rejecting) {
      // A rejection of these is the build's stated limitation, not a failure of the run.
      expect(isExpectedUnsupported(method, 'android')).withContext(method).toBeTrue();
      expect(supportFor(method, 'android').note).withContext(method).toContain(ANDROID_NEXT_STAGE);
    }
    // A sample is base64 whatever storeToFile says, and its quality is checked like a capture's.
    expect(supportFor('captureSample', 'android').note).toContain('always base64');
    expect(supportFor('captureSample.quality', 'android').level).toBe('supported');
    expect(supportFor('start.storeToFile', 'android').note).toContain('capture() only');
    // Their options are marked with the method; the options of the working methods are not.
    for (const item of COVERAGE_ITEMS.filter((entry) => entry.kind === 'call-option')) {
      const ownMethod = item.id.split('.')[0] as MethodName;
      expect(item.support.android.level === 'unsupported').withContext(item.id).toBe(rejecting.includes(ownMethod));
    }
    // The only entries that still name the next stage are the recording methods, their options and
    // the start option that only recording reads.
    const naming = COVERAGE_ITEMS.filter((item) => (item.support.android.note ?? '').includes(ANDROID_NEXT_STAGE)).map((item) => item.id);
    expect(naming.sort()).toEqual(
      [
        'startRecordVideo',
        'stopRecordVideo',
        'startRecordVideo.position',
        'startRecordVideo.width',
        'startRecordVideo.height',
        'startRecordVideo.withFlash',
        'startRecordVideo.maxDuration',
        'start.disableAudio',
      ].sort(),
    );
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
