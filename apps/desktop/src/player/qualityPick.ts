// Which rendition the player opens with: the viewer's pick this session,
// else the saved default, else 720p.
//
// 720p is the standing default on purpose: it is the highest rung that
// starts near-instantly on ordinary connections and stays smooth, and the
// shell's own "Auto" resolves to the same rung (indio-core AUTO_HEIGHT_CAP).
// Picking a quality in the player menu saves it as the default, so a choice
// made once is honoured from then on — this only fills the gap where the
// viewer has never chosen anything.

export const DEFAULT_TARGET_HEIGHT = 720;

export interface QualitySettings {
  defaultQuality?: number | null;
  defaultQualityFps?: number | null;
}

export function resolvePlayTarget(
  picked: number | null,
  pickedFps: number | null,
  settings: QualitySettings | null | undefined,
): { height: number; fps: number | null } {
  if (picked !== null && picked !== undefined) {
    return { height: picked, fps: pickedFps ?? null };
  }
  const saved = settings?.defaultQuality;
  if (saved !== null && saved !== undefined) {
    return { height: saved, fps: settings?.defaultQualityFps ?? null };
  }
  return { height: DEFAULT_TARGET_HEIGHT, fps: null };
}
