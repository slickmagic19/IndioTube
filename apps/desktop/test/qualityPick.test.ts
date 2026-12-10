// The opening rendition: viewer's pick, else the saved default, else 720p.
import { describe, expect, it } from 'vitest';
import { DEFAULT_TARGET_HEIGHT, resolvePlayTarget } from '../src/player/qualityPick';

describe('the rendition a video opens with', () => {
  it('is 720p when the viewer has never chosen anything', () => {
    expect(resolvePlayTarget(null, null, null)).toEqual({ height: 720, fps: null });
    expect(resolvePlayTarget(null, null, undefined)).toEqual({ height: 720, fps: null });
    expect(resolvePlayTarget(null, null, { defaultQuality: null, defaultQualityFps: null }))
      .toEqual({ height: 720, fps: null });
    expect(DEFAULT_TARGET_HEIGHT).toBe(720);
  });

  it('honours the saved default quality and its frame rate', () => {
    expect(resolvePlayTarget(null, null, { defaultQuality: 1080, defaultQualityFps: null }))
      .toEqual({ height: 1080, fps: null });
    expect(resolvePlayTarget(null, null, { defaultQuality: 720, defaultQualityFps: 60 }))
      .toEqual({ height: 720, fps: 60 });
    expect(resolvePlayTarget(null, null, { defaultQuality: 480, defaultQualityFps: 30 }))
      .toEqual({ height: 480, fps: 30 });
  });

  it('honours an in-session pick over the saved default', () => {
    const settings = { defaultQuality: 1080, defaultQualityFps: 60 };
    expect(resolvePlayTarget(360, null, settings)).toEqual({ height: 360, fps: null });
    expect(resolvePlayTarget(720, 60, settings)).toEqual({ height: 720, fps: 60 });
    expect(resolvePlayTarget(1440, null, settings)).toEqual({ height: 1440, fps: null });
  });

  it('treats a pick back to Auto as the default again, not as no quality', () => {
    // switchQuality(null) is the menu's Auto row: with nothing saved it must
    // land on 720p, never on "whatever the ladder offers".
    expect(resolvePlayTarget(null, null, { defaultQuality: null })).toEqual({ height: 720, fps: null });
  });
});
