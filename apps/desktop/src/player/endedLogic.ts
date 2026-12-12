// What happens when a video reaches its end is decided here, in one place.
//
// The browser treats play() on an element that reached its end as "start
// again from zero", and the player keeps several independent paths that
// resume playback whenever the element is paused: the picture-in-picture
// return, the audio-first seek finishing, the split-stream starter and the
// stream-recovery ladder. At a natural end every one of those looks exactly
// like "paused mid-video", so without an explicit ended state the video
// either restarted on the next stray resume or sat frozen behind a plain
// play button whose click silently replayed it.
//
// The rules:
// - ended media is never auto-resumed and never stream-recovered;
// - the surface toggle does nothing at the end (play() would restart the
//   video from zero); the ended screen's own Replay button is the only way
//   back to the start, on purpose;
// - the ended screen replaces the centre play button, but never covers a
//   stream error's Retry affordance.
export interface EndedScreenInput {
  ended: boolean;
  playing: boolean;
  loading: boolean;
  pipActive?: boolean;
  error?: string | null;
  playBlocked?: boolean;
}

export function shouldShowEndedScreen(input: EndedScreenInput): boolean {
  if (!input.ended || input.playing || input.loading || input.pipActive) return false;
  return !input.error && !input.playBlocked;
}

/** A paused element may be resumed on its own only when the video has not ended. */
export function canAutoResume(ended: boolean, elementPaused: boolean): boolean {
  return !ended && elementPaused;
}

/** The recovery ladder rebuilds the stream from the current position, which at the end is a restart. */
export function canRecoverStream(ended: boolean): boolean {
  return !ended;
}

export type SurfaceToggleAction = 'play' | 'pause' | 'none';

export function surfaceToggleAction(input: { ended: boolean; paused: boolean }): SurfaceToggleAction {
  if (input.ended) return 'none';
  return input.paused ? 'play' : 'pause';
}
