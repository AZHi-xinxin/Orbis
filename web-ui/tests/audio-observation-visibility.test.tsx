import test from "node:test";
import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createInstance } from "i18next";
import { I18nextProvider } from "react-i18next";
import type { UIMessagePart } from "../app/types";
import { humanVisibleAudioParts, isHiddenAudioObservation } from "../app/lib/audio-observation-visibility";

// Node SSR has no Vite asset loader. Style/icon imports are inert; all message renderers stay real.
const styles = registerHooks({
  load(url, context, nextLoad) {
    if (new URL(url).pathname.endsWith(".css")) {
      return { format: "module", source: "export default '';", shortCircuit: true };
    }
    if (new URL(url).pathname.endsWith(".svg")) {
      return { format: "module", source: "export default function Icon() { return null; }", shortCircuit: true };
    }
    return nextLoad(url, context);
  },
});
const { groupMessageParts, MessageParts } = await import("../app/components/message/message-part");
styles.deregister();

const observedAudio = (marker?: unknown): UIMessagePart => ({
  type: "audio", url: "/synthetic-call-audio.wav",
  metadata: {
    ...(marker === undefined ? {} : { orbis_audio_observation_only: marker }),
    orbis_audio_observation_v1: {
      schema: 1, status: "completed", model_name: "合成原声模型", observation: "不可展示的声音观察",
      transcript: "模型另行转写",
    },
  },
});

test("only strict true on audio is hidden, never keywords or other attachment types", () => {
  assert.equal(isHiddenAudioObservation(observedAudio(true)), true);
  for (const marker of [undefined, null, false, 0, 1, "true", { orbis_audio_observation_only: true }]) {
    assert.equal(isHiddenAudioObservation(observedAudio(marker)), false);
  }
  assert.equal(isHiddenAudioObservation({ type: "text", text: "原声观察", metadata: { orbis_audio_observation_only: true } }), false);
  assert.equal(isHiddenAudioObservation({ type: "image", url: "/picture.png", metadata: { orbis_audio_observation_only: true } }), false);
});

test("real grouping excludes hidden audio and retains original indexes and immutable source", () => {
  const text: UIMessagePart = { type: "text", text: "  原文\r\n  " };
  const hidden = observedAudio(true);
  const ordinary = { ...observedAudio(), url: "/ordinary.wav" };
  const parts = [text, hidden, ordinary];
  const before = JSON.stringify(parts);
  const groups = groupMessageParts(parts);
  assert.deepEqual(groups, [{ type: "content", part: text, index: 0 }, { type: "content", part: ordinary, index: 2 }]);
  assert.equal(groups[0].type === "content" && groups[0].part, text);
  assert.deepEqual(humanVisibleAudioParts(parts), [text, ordinary]);
  assert.equal(JSON.stringify(parts), before);
});

const i18n = createInstance();
await i18n.init({ lng: "zh-CN", resources: { "zh-CN": { message: {} } } });
function markup(parts: UIMessagePart[]) {
  return renderToStaticMarkup(createElement(I18nextProvider, { i18n }, createElement(MessageParts, { parts })));
}

test("actual web renderer keeps ordinary audio but has no observation, model or hidden URL", () => {
  const ordinary = { ...observedAudio(), url: "/ordinary-visible.wav" };
  const html = markup([ordinary, observedAudio(true)]);
  assert.match(html, /<audio/);
  assert.match(html, /ordinary-visible\.wav/);
  assert.doesNotMatch(html, /synthetic-call-audio|合成原声模型|不可展示的声音观察|模型另行转写/);
  assert.equal(markup([observedAudio(true)]), "");
});
