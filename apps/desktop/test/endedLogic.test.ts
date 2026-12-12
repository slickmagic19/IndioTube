// A video at its end must stay ended: play() on an ended element restarts
// it from zero, and several player paths resume a paused element on their
// own. These tests pin the ended state as the guard those paths consult,
// plus the ended screen replacing the centre play button.
import { describe, expect, it } from 'vitest';
import {
  canAutoResume,
  canRecoverStream,
  shouldShowEndedScreen,
  surfaceToggleAction,
} from '../src/player/endedLogic';

describe('the ended screen', () => {
  const ended = { ended: true, playing: false, loading: false };

  it('shows once the video ended and playback stopped', () => {
    expect(shouldShowEndedScreen(ended)).toBe(true);
  });

  it('never shows mid-video, while playing, or while loading', () => {
    expect(shouldShowEndedScreen({ ...ended, ended: false })).toBe(false);
    expect(shouldShowEndedScreen({ ...ended, playing: true })).toBe(false);
    expect(shouldShowEndedScreen({ ...ended, loading: true })).toBe(false);
  });

  it('stays hidden in picture-in-picture', () => {
    expect(shouldShowEndedScreen({ ...ended, pipActive: true })).toBe(false);
  });

  it('never covers a stream error or a blocked start', () => {
    expect(shouldShowEndedScreen({ ...ended, error: 'The stream failed' })).toBe(false);
    expect(shouldShowEndedScreen({ ...ended, playBlocked: true })).toBe(false);
  });
});

describe('auto-resume paths', () => {
  it('resume a mid-video pause', () => {
    expect(canAutoResume(false, true)).toBe(true);
  });

  it('never resume an ended video, however it is paused', () => {
    expect(canAutoResume(true, true)).toBe(false);
    expect(canAutoResume(true, false)).toBe(false);
  });

  it('do nothing to an element that is already running', () => {
    expect(canAutoResume(false, false)).toBe(false);
  });

  it('never let the recovery ladder rebuild an ended stream into a restart', () => {
    expect(canRecoverStream(true)).toBe(false);
    expect(canRecoverStream(false)).toBe(true);
  });
});

describe('the surface toggle', () => {
  it('plays and pauses normally mid-video', () => {
    expect(surfaceToggleAction({ ended: false, paused: true })).toBe('play');
    expect(surfaceToggleAction({ ended: false, paused: false })).toBe('pause');
  });

  it('does nothing at the end instead of silently restarting from zero', () => {
    expect(surfaceToggleAction({ ended: true, paused: true })).toBe('none');
    expect(surfaceToggleAction({ ended: true, paused: false })).toBe('none');
  });
});
