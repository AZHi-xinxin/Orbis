import React from "react";
import api from "~/services/api";
import type { UIMessage } from "~/types/message";

export function groupWakeMessages<T extends { message: Pick<UIMessage, "orbisVoiceCallId" | "orbisVoiceCallKind" | "parts"> }>(items: T[]): { callId?: string; items: T[] }[] {
  const groups: { callId?: string; items: T[] }[] = [];
  const byCall = new Map<string, { callId?: string; items: T[] }>();
  const wakeIds = new Set(items.filter(x => x.message.orbisVoiceCallKind === "wake").map(x => x.message.orbisVoiceCallId));
  for (const item of items) {
    const m = item.message;
    const id = m.orbisVoiceCallId && wakeIds.has(m.orbisVoiceCallId) &&
      !m.parts.some(p => p.type === "tool" && p.approvalState.type === "pending") ? m.orbisVoiceCallId : undefined;
    const existing = id ? byCall.get(id) : undefined;
    if (existing) existing.items.push(item);
    else { const group = { callId: id, items: [item] }; groups.push(group); if (id) byCall.set(id, group); }
  }
  return groups;
}

type WakeRecord = { id: string; startedAtMs: number; phrase: string; awaitingManual: boolean; autoSummarize?: boolean; archiveStatus: string;
  summary?: string; sourceUnavailable: boolean; entries: { id: string; role: string; content: string; originalTranscript?: string }[] };

export function VoiceWakeCard({ conversationId, callId, revision, children }: {
  conversationId: string; callId: string; revision: string; children: React.ReactNode;
}) {
  const [record, setRecord] = React.useState<WakeRecord | null>(null);
  const [failed, setFailed] = React.useState(false);
  const [expanded, setExpanded] = React.useState(false);
  React.useEffect(() => {
    let active = true; let timer: ReturnType<typeof setTimeout> | undefined;
    const load = async () => {
      try {
        const next = await api.get<WakeRecord>(`conversations/${encodeURIComponent(conversationId)}/voice-wakes/${encodeURIComponent(callId)}`);
        if (!active) return;
        setRecord(next); setFailed(false);
        if (expanded && (next.awaitingManual || next.archiveStatus === "GENERATING")) timer = setTimeout(load, 4000);
      } catch { if (active) setFailed(true); }
    };
    void load(); return () => { active = false; if (timer) clearTimeout(timer); };
  }, [conversationId, callId, revision, expanded]);
  return <details className="my-2 rounded-xl border bg-muted/30" data-testid="voice-wake-card" onToggle={e => setExpanded(e.currentTarget.open)}>
    <summary className="cursor-pointer px-4 py-2 text-sm font-medium">语音唤醒{record ? ` · ${new Date(record.startedAtMs).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false })}` : "记录"}</summary>
    <div className="px-4 pb-4">
    <div className="my-2 text-sm text-muted-foreground">{failed || record?.sourceUnavailable ? "部分记录暂不可读取，原始消息保留" :
      record?.autoSummarize === false ? "原文保留 · 自动总结已关闭" : record?.awaitingManual ? "完整记录已保存 · 手工发消息后后台整理" : record?.archiveStatus === "READY" ? "外部模型已整理 · 原文仍可查看" :
      record?.archiveStatus === "GENERATING" ? "正在后台整理，原文保留" : record?.archiveStatus === "FAILED" ? "整理未完成，原文保留" : "正在读取记录…"}</div>
    {record?.summary && <div className="whitespace-pre-wrap">{record.summary}</div>}
    <details className="mt-3"><summary className="cursor-pointer">查看完整语音往来</summary>
      {record?.entries.map(e => <div key={e.id} className="my-2 whitespace-pre-wrap text-sm"><b>{e.role.toUpperCase() === "USER" ? "我" : "AI"}：</b>{e.content}
        {e.originalTranscript && <div className="text-muted-foreground">原始转写：{e.originalTranscript}</div>}</div>)}
    </details>
    <details className="mt-3"><summary className="cursor-pointer">本页原始消息与工具记录</summary>{children}</details>
  </div>
  </details>;
}
