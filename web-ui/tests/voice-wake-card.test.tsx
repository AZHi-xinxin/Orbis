import test from 'node:test';
import assert from 'node:assert/strict';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { groupWakeMessages, VoiceWakeCard } from '../app/components/message/voice-wake-card';
import type { UIMessage } from '../app/types/message';
const item = (id: string, call?: string, kind?: string, parts: UIMessage['parts'] = []) => ({message: {
  id, role: 'user', parts, annotations: [], createdAt: '2026-11-20T00:00:00Z',
  orbisVoiceCallId: call, orbisVoiceCallKind: kind,
} as UIMessage});
test('continuous wake turns share a card without swallowing manual messages or another window record', () => {
  const result=groupWakeMessages([item('one','a','wake'),item('manual'),item('two','a','wake'),item('other','b','wake'),item('summary','a','summary_wake')]);
  assert.deepEqual(result.map(g=>g.items.map(i=>i.message.id)),[['one','two','summary'],['manual'],['other']]);
});
test('pending approval stays visible outside the collapsed wake card', () => {
  const pending=item('pending','a','wake',[{type:'tool',approvalState:{type:'pending'}} as UIMessage['parts'][number]]);
  const result=groupWakeMessages([item('one','a','wake'),pending]);
  assert.equal(result[1].callId,undefined);assert.equal(result[1].items[0],pending);
});
test('card starts collapsed with raw messages reachable inside, and no open attribute', () => {
  const html=renderToStaticMarkup(<VoiceWakeCard conversationId="window" callId="wake" revision="1"><p>合成完整原文</p></VoiceWakeCard>);
  assert.match(html,/^<details/);assert.doesNotMatch(html,/<details[^>]*\bopen/);
  assert.match(html,/语音唤醒记录/);assert.match(html,/合成完整原文/);
});
