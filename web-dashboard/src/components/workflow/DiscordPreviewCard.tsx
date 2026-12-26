"use client";

import React from "react";
import type { PanelButtonItem, PanelModalSchema } from "@/types/workflow";

interface EmbedFieldPreview {
  name?: string;
  value?: string;
  inline?: boolean;
}

interface DiscordPreviewCardProps {
  mode: "message" | "embed" | "modal";
  channelName?: string;
  message?: string;
  title?: string;
  description?: string;
  color?: string;
  fields?: EmbedFieldPreview[];
  buttons?: PanelButtonItem[];
  modalSchema?: PanelModalSchema | null;
}

const HEX_COLOR_RE = /^#[0-9a-fA-F]{6}$/;

function safeBorderColor(raw?: string): string {
  if (raw && HEX_COLOR_RE.test(raw.trim())) return raw.trim();
  return "#d41153";
}

function buttonStyleClass(style?: string): string {
  switch ((style || "PRIMARY").toUpperCase()) {
    case "SUCCESS": return "bg-success text-success-foreground";
    case "DANGER": return "bg-destructive text-destructive-foreground";
    case "SECONDARY": return "bg-secondary text-secondary-foreground";
    default: return "bg-discord text-white";
  }
}

/**
 * 실시간 Discord 메시지·Rich Embed·버튼·모달 미리보기.
 * 모든 사용자 입력은 React 텍스트 노드로만 렌더링해 XSS를 차단함.
 */
export function DiscordPreviewCard({
  mode,
  channelName,
  message,
  title,
  description,
  color,
  fields = [],
  buttons = [],
  modalSchema,
}: DiscordPreviewCardProps) {
  return (
    <div className="rounded border border-border bg-background p-3 space-y-2">
      <div className="flex items-center justify-between text-[10px] font-mono text-muted-foreground">
        <span>실시간 Discord 미리보기</span>
        <span>{channelName ? `#${channelName}` : mode === "modal" ? "MODAL POPUP" : "#채널-미지정"}</span>
      </div>

      {mode === "modal" && modalSchema ? (
        <div className="rounded border border-border bg-card p-3 space-y-2">
          <div className="text-xs font-semibold text-foreground">{modalSchema.title || "모달 제목"}</div>
          {modalSchema.fields.map((f) => (
            <div key={f.customId} className="space-y-1">
              <div className="text-[11px] text-muted-foreground">
                {f.label || f.customId} {f.required && <span className="text-destructive">*</span>}
              </div>
              <div className="rounded border border-border bg-surface px-2 py-1.5 text-[11px] text-muted-foreground font-mono">
                {f.style === "PARAGRAPH" ? "여러 줄 입력..." : "한 줄 입력..."}
              </div>
            </div>
          ))}
        </div>
      ) : (
        <div className="space-y-2">
          <div className="flex items-center gap-1.5 text-[11px]">
            <span className="font-semibold text-foreground">Ru-Beacon</span>
            <span className="rounded bg-discord px-1 py-0.5 text-[9px] font-mono text-white leading-none">APP</span>
          </div>

          {mode === "message" ? (
            <p className="text-xs text-foreground whitespace-pre-wrap break-words">
              {message || "메시지 내용을 입력하세요."}
            </p>
          ) : (
            <div
              className="rounded border border-border bg-card p-3 space-y-2 border-l-4"
              style={{ borderLeftColor: safeBorderColor(color) }}
            >
              <div className="text-xs font-semibold text-foreground break-words">
                {title || "임베드 제목"}
              </div>
              {description && (
                <p className="text-[11px] text-muted-foreground whitespace-pre-wrap break-words leading-relaxed">
                  {description}
                </p>
              )}
              {fields.length > 0 && (
                <div className="grid grid-cols-2 gap-2 pt-1">
                  {fields.map((f, idx) => (
                    <div key={`${f.name || "field"}-${idx}`} className={f.inline ? "" : "col-span-2"}>
                      <div className="text-[10px] font-semibold text-foreground break-words">{f.name || "필드"}</div>
                      <div className="text-[11px] text-muted-foreground break-words">{f.value || "-"}</div>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}

          {buttons.length > 0 && (
            <div className="flex flex-wrap gap-1.5 pt-1">
              {buttons.slice(0, 5).map((btn) => (
                <span
                  key={btn.customId}
                  className={`inline-flex items-center rounded px-2.5 py-1 text-[11px] font-medium ${buttonStyleClass(btn.style)}`}
                >
                  {btn.label || btn.customId}
                </span>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
