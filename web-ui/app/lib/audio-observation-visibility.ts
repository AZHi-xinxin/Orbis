import type { UIMessagePart } from "~/types";

/** Human presentation only. Keep the original DTO, audio and metadata for edits and model history. */
export function isHiddenAudioObservation(part: UIMessagePart): boolean {
  return part.type === "audio" && part.metadata?.orbis_audio_observation_only === true;
}

export function humanVisibleAudioParts(parts: UIMessagePart[]): UIMessagePart[] {
  return parts.filter((part) => !isHiddenAudioObservation(part));
}
