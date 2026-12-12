// A rejected play() promise is only half of the story: by the time it
// settles, another path may already have the video running. These tests pin
// the stale-rejection race behind "Playback was blocked" appearing over
// playing video, plus the muted fallback and superseded-attempt handling.
import { describe, expect, it } from 'vitest';
import {
  attemptPlay,
  playRejectionOutcome,
  shouldShowPlayerError,
  type PlayableMediaElement,
} from '../src/player/playStartLogic';

function namedError(name: string): Error {
  const error = new Error(name);
  error.name = name;
  return error;
}

class FakePlayable implements PlayableMediaElement {
  paused = true;
  ended = false;
  readyState = 4;
  muted = false;
  playCalls = 0;
  mutedAtPlay: boolean[] = [];

  constructor(private steps: Array<() => Promise<void>>) {}

  async play(): Promise<void> {
    this.playCalls += 1;
    this.mutedAtPlay.push(this.muted);
    const step = this.steps.shift();
    if (step) await step();
  }

  start(): void {
    this.paused = false;
  }
}

const rejects = (name: string) => async () => { throw namedError(name); };

describe('classifying a rejected play()', () => {
  const paused = { paused: true, ended: false, readyState: 4 };
  const playing = { paused: false, ended: false, readyState: 4 };

  it('treats a rejection that settles while playing as stale, whatever it says', () => {
    expect(playRejectionOutcome(namedError('NotAllowedError'), playing)).toBe('playing');
    expect(playRejectionOutcome(namedError('AbortError'), playing)).toBe('playing');
    expect(playRejectionOutcome(new Error('anything'), playing)).toBe('playing');
  });

  it('does not call an interrupted request blocked', () => {
    expect(playRejectionOutcome(namedError('AbortError'), paused)).toBe('interrupted');
    expect(playRejectionOutcome('The play() request was interrupted by a call to pause()', paused))
      .toBe('interrupted');
  });

  it('recognises policy rejections from their name or message', () => {
    expect(playRejectionOutcome(namedError('NotAllowedError'), paused)).toBe('blocked');
    expect(playRejectionOutcome(new Error('play() failed because the user did not interact'), paused))
      .toBe('failed');
    expect(playRejectionOutcome(new Error('Not allowed to start playback without a user gesture'), paused))
      .toBe('blocked');
  });

  it('keeps unknown failures distinct from blocked and interrupted', () => {
    expect(playRejectionOutcome(namedError('NotSupportedError'), paused)).toBe('failed');
    expect(playRejectionOutcome(undefined, paused)).toBe('failed');
  });
});

describe('attempting playback', () => {
  it('reports playing when play() resolves into a running element', async () => {
    const element = new FakePlayable([]);
    element.paused = false;
    await expect(attemptPlay(element)).resolves.toBe('playing');
    expect(element.playCalls).toBe(0);
  });

  it('ignores a stale rejection once another path has started the element', async () => {
    const element = new FakePlayable([
      async () => {
        element.start();
        throw namedError('AbortError');
      },
    ]);
    await expect(attemptPlay(element, { allowMutedFallback: true })).resolves.toBe('playing');
    expect(element.playCalls).toBe(1);
    expect(element.muted).toBe(false);
  });

  it('does not present an abort from a pause/load/source swap as blocked', async () => {
    const element = new FakePlayable([rejects('AbortError')]);
    await expect(attemptPlay(element, { allowMutedFallback: true })).resolves.toBe('interrupted');
    expect(element.playCalls).toBe(1);
  });

  it('falls back to a muted start and restores the viewer muted state', async () => {
    const element = new FakePlayable([
      rejects('NotAllowedError'),
      async () => { element.start(); },
    ]);
    await expect(attemptPlay(element, { allowMutedFallback: true })).resolves.toBe('playing');
    expect(element.mutedAtPlay).toEqual([false, true]);
    expect(element.muted).toBe(false);
  });

  it('reports blocked only after the muted retry is also refused', async () => {
    const element = new FakePlayable([
      rejects('NotAllowedError'),
      rejects('NotAllowedError'),
    ]);
    await expect(attemptPlay(element, { allowMutedFallback: true })).resolves.toBe('blocked');
    expect(element.playCalls).toBe(2);
    expect(element.muted).toBe(false);
  });

  it('does not hide a genuine failure behind the muted fallback', async () => {
    const element = new FakePlayable([rejects('NotSupportedError')]);
    await expect(attemptPlay(element, { allowMutedFallback: true })).resolves.toBe('failed');
    expect(element.playCalls).toBe(1);
  });

  it('treats a resolved play() that was immediately paused as interrupted', async () => {
    const element = new FakePlayable([async () => undefined]);
    await expect(attemptPlay(element)).resolves.toBe('interrupted');
  });

  it('lets a superseded attempt settle without touching the element again', async () => {
    let current = true;
    const element = new FakePlayable([async () => {
      current = false;
      throw namedError('NotAllowedError');
    }]);
    await expect(attemptPlay(element, {
      allowMutedFallback: true,
      isCurrent: () => current,
    })).resolves.toBe('stale');
    expect(element.playCalls).toBe(1);
    expect(element.muted).toBe(false);
  });
});

describe('when the player error overlay may show', () => {
  it('never covers playing video, even with a stale error around', () => {
    expect(shouldShowPlayerError({ playing: true, error: 'Playback was blocked — click to start.' }))
      .toBe(false);
    expect(shouldShowPlayerError({ playing: true, playBlocked: true })).toBe(false);
  });

  it('stays hidden in picture-in-picture', () => {
    expect(shouldShowPlayerError({ playing: false, pipActive: true, error: 'x' })).toBe(false);
  });

  it('shows for a paused player with a real error or a blocked start', () => {
    expect(shouldShowPlayerError({ playing: false, error: 'stream failed' })).toBe(true);
    expect(shouldShowPlayerError({ playing: false, playBlocked: true })).toBe(true);
    expect(shouldShowPlayerError({ playing: false, error: null, playBlocked: false })).toBe(false);
  });
});
