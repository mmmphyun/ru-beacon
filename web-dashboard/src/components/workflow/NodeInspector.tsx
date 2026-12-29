"use client";

import React, { useState } from "react";
import type {
  DiscordChannelItem,
  DiscordRoleItem,
  PanelButtonItem,
  PanelModalFieldItem,
  PanelModalSchema,
} from "@/types/workflow";
import { ApiError, publishPanel } from "@/lib/api";
import {
  CONDITION_OPERATORS,
  DEFAULT_VARIABLES,
  TRIGGER_EVENTS,
  checkHardBlockedCommand,
  type StudioNode,
  type ValidationIssue,
} from "@/lib/workflow-graph";
import { DiscordPreviewCard } from "./DiscordPreviewCard";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Select } from "@/components/ui/select";
import { AlertTriangle, Check, Send, X } from "lucide-react";

interface NodeInspectorProps {
  tenantId: string;
  workflowName: string;
  workflowDescription: string;
  cooldownSeconds: number;
  selectedNode: StudioNode | null;
  channels: DiscordChannelItem[];
  roles: DiscordRoleItem[];
  issues: ValidationIssue[];
  hideMeta?: boolean;
  onClose?: () => void;
  modalPanelPreset?: {
    title: string;
    description: string;
    embedColor: number;
    buttonCustomId: string;
    buttonLabel: string;
    modalSchema: PanelModalSchema;
  };
  onMetaChange: (patch: { name?: string; description?: string; cooldownSeconds?: number }) => void;
  onUpdateNode: (nodeId: string, patch: { inputs?: Record<string, unknown>; filters?: Record<string, string>; label?: string; nodeType?: string }) => void;
}

const EMBED_COLOR_SWATCHES = [
  { hex: "#d41153", label: "루비" },
  { hex: "#5865F2", label: "디스코드 블루" },
  { hex: "#57F287", label: "초록" },
  { hex: "#FEE75C", label: "노랑" },
  { hex: "#ED4245", label: "빨강" },
  { hex: "#EB459E", label: "핑크" },
  { hex: "#3BA55C", label: "에메랄드" },
  { hex: "#99AAB5", label: "슬레이트" },
] as const;

export function parseColorInt(raw?: string | number): number {
  if (typeof raw === "number") {
    return Number.isInteger(raw) && raw >= 0 && raw <= 0xffffff ? raw : 0xd41153;
  }
  const s = String(raw ?? "").trim();
  if (!s) return 0xd41153;
  let num = Number.NaN;
  if (/^#[0-9a-fA-F]{6}$/.test(s)) num = Number.parseInt(s.slice(1), 16);
  else if (/^0x[0-9a-fA-F]{1,6}$/i.test(s)) num = Number.parseInt(s.slice(2), 16);
  else if (/^\d+$/.test(s)) num = Number.parseInt(s, 10);
  return Number.isFinite(num) && num >= 0 && num <= 0xffffff ? num : 0xd41153;
}

export function normalizeHexColor(raw?: string | number): string {
  return `#${parseColorInt(raw).toString(16).padStart(6, "0")}`;
}

const DISCORD_SUBTYPES: Array<{ value: string; label: string; defaults: Record<string, unknown> }> = [
  { value: "DISCORD_SEND_EMBED", label: "Discord 임베드", defaults: { channel_id: "", embed_title: "새 알림", embed_description: "{User_Nickname}", embed_color: "#d41153" } },
  { value: "DISCORD_SEND_MESSAGE", label: "Discord 메시지", defaults: { channel_id: "", message: "{User_Nickname} 알림" } },
  { value: "DISCORD_ADD_ROLE", label: "Discord 역할 부여", defaults: { role_id: "", user_id: "{Discord_User_ID}" } },
  {
    value: "DISCORD_OPEN_MODAL",
    label: "Discord 모달",
    defaults: {
      trigger_custom_id: "open_apply_modal_btn",
      modal_id: "modal_apply",
      title: "신청서 작성",
      fields: [{ customId: "nickname", label: "닉네임", style: "SHORT", required: true }],
    },
  },
];

export function NodeInspector({
  tenantId,
  workflowName,
  workflowDescription,
  cooldownSeconds,
  selectedNode,
  channels,
  roles,
  issues,
  hideMeta = false,
  onClose,
  modalPanelPreset,
  onMetaChange,
  onUpdateNode,
}: NodeInspectorProps) {
  const [panelStatus, setPanelStatus] = useState<{ ok: boolean; text: string } | null>(null);
  const [publishing, setPublishing] = useState(false);

  const nodeIssues = selectedNode ? issues.filter((i) => i.nodeId === selectedNode.id) : issues;

  const insertVar = (fieldKey: string, variableName: string) => {
    if (!selectedNode) return;
    const prev = String(selectedNode.data.inputs[fieldKey] ?? "");
    onUpdateNode(selectedNode.id, {
      inputs: { ...selectedNode.data.inputs, [fieldKey]: `${prev}{${variableName}}` },
    });
  };

  const renderChannelSelect = (value: string, onChange: (v: string) => void) => (
    <div className="space-y-1">
      <label htmlFor="insp-channel" className="text-[11px] font-semibold text-foreground">
        채널 선택
      </label>
      {channels.length > 0 ? (
        <Select
          id="insp-channel"
          value={value}
          onChange={(e) => onChange(e.target.value)}
        >
          <option value="">채널을 선택하세요</option>
          {channels.map((ch) => (
            <option key={ch.id} value={ch.id}>
              #{ch.name}
            </option>
          ))}
        </Select>
      ) : (
          <Input
            id="insp-channel"
            inputMode="numeric"
            className="font-mono"
            value={value}
            onChange={(e) => onChange(e.target.value)}
            placeholder="123456789012345678"
          />
      )}
    </div>
  );

  const renderRoleSelect = (value: string, onChange: (v: string) => void) => (
    <div className="space-y-1">
      <label htmlFor="insp-role" className="text-[11px] font-semibold text-foreground">
        역할 선택
      </label>
      {roles.length > 0 ? (
        <Select
          id="insp-role"
          value={value}
          onChange={(e) => onChange(e.target.value)}
        >
          <option value="">역할을 선택하세요</option>
          {roles.map((r) => (
            <option key={r.id} value={r.id}>
              @{r.name}
            </option>
          ))}
        </Select>
      ) : (
          <Input
            id="insp-role"
            inputMode="numeric"
            className="font-mono"
            value={value}
            onChange={(e) => onChange(e.target.value)}
            placeholder="999888777666555444"
          />
      )}
    </div>
  );

  const renderVarChips = (targetKey: string) => (
    <div className="space-y-1">
      <div className="text-[10px] font-mono text-muted-foreground">변수 칩 (클릭하여 삽입)</div>
      <div className="flex flex-wrap gap-1">
        {DEFAULT_VARIABLES.map((v) => (
          <button
            key={v}
            type="button"
            onClick={() => insertVar(targetKey, v)}
            className="rounded border border-border bg-background px-1.5 py-0.5 text-[10px] font-mono text-muted-foreground hover:border-primary hover:text-foreground transition-colors"
          >
            {`{${v}}`}
          </button>
        ))}
      </div>
    </div>
  );

  const handlePublishPanel = async () => {
    if (!selectedNode) return;
    setPanelStatus(null);
    const channelId = String(selectedNode.data.inputs.channel_id || "").trim();
    if (!/^\d{17,20}$/.test(channelId)) {
      setPanelStatus({ ok: false, text: "유효한 Discord 채널 ID(17-20자리)를 먼저 선택하세요." });
      return;
    }
    const rawButtons = Array.isArray(selectedNode.data.inputs.buttons)
      ? (selectedNode.data.inputs.buttons as PanelButtonItem[])
      : [];
    const buttons: PanelButtonItem[] =
      rawButtons.length > 0
        ? rawButtons
        : modalPanelPreset
        ? [{ customId: modalPanelPreset.buttonCustomId, label: modalPanelPreset.buttonLabel, style: "PRIMARY" }]
        : [{ customId: "attend_claim_btn", label: "일일 출석 보상 받기", style: "SUCCESS" }];
    const title = String(selectedNode.data.inputs.embed_title || modalPanelPreset?.title || "Ru-Beacon 패널");
    const description = String(selectedNode.data.inputs.embed_description || modalPanelPreset?.description || "");
    const embedColor = parseColorInt(String(selectedNode.data.inputs.embed_color || "#d41153"));

    setPublishing(true);
    try {
      await publishPanel({
        tenantId,
        channelId,
        title,
        description,
        embedColor,
        buttons,
        modalSchema: modalPanelPreset?.modalSchema ?? null,
      });
      setPanelStatus({ ok: true, text: "지정 채널로 버튼 패널 게시 요청을 전송했습니다." });
    } catch (err) {
      setPanelStatus({
        ok: false,
        text: err instanceof ApiError ? err.message : "버튼 패널 게시에 실패했습니다.",
      });
    } finally {
      setPublishing(false);
    }
  };

  const selectedChannelName = selectedNode
    ? channels.find((c) => c.id === String(selectedNode.data.inputs.channel_id || ""))?.name
    : undefined;

  return (
    <aside className={`h-full overflow-y-auto bg-card p-4 space-y-4 ${hideMeta ? "" : "rounded border border-border max-h-[680px]"}`}>
      {!hideMeta && (
        <div className="space-y-2.5 border-b border-border pb-4">
          <div className="text-xs font-semibold text-foreground">규칙 기본 정보</div>
          <div className="space-y-1">
            <label htmlFor="wf-name" className="text-[11px] text-muted-foreground">규칙 이름</label>
            <Input
              id="wf-name"
              value={workflowName}
              maxLength={100}
              onChange={(e) => onMetaChange({ name: e.target.value })}
              placeholder="예: 레벨 30 달성 축하"
            />
          </div>
          <div className="space-y-1">
            <label htmlFor="wf-desc" className="text-[11px] text-muted-foreground">설명 (선택)</label>
            <Input
              id="wf-desc"
              value={workflowDescription}
              onChange={(e) => onMetaChange({ description: e.target.value })}
              placeholder="규칙 동작 요약"
            />
          </div>
          <div className="space-y-1">
            <label htmlFor="wf-cooldown" className="text-[11px] text-muted-foreground">쿨타임(초)</label>
            <Input
              id="wf-cooldown"
              type="number"
              min={0}
              max={86400}
              value={cooldownSeconds}
              onChange={(e) => onMetaChange({ cooldownSeconds: Math.max(0, Math.min(86400, Number(e.target.value) || 0)) })}
            />
          </div>
        </div>
      )}

      {!selectedNode ? (
        <p className="text-xs text-muted-foreground">캔버스에서 노드를 선택해 세부 옵션을 편집하세요.</p>
      ) : (
        <div className="space-y-3">
          <div className="flex items-center justify-between gap-2">
            <div className="min-w-0">
              <div className="text-xs font-semibold text-foreground truncate">{selectedNode.data.label}</div>
              <div className="text-[10px] font-mono text-muted-foreground">{selectedNode.data.nodeType}</div>
            </div>
            {onClose && (
              <button
                type="button"
                onClick={onClose}
                aria-label="속성 패널 닫기"
                title="닫기"
                className="p-1 rounded text-muted-foreground hover:text-foreground hover:bg-surface transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring shrink-0"
              >
                <X className="w-4 h-4" />
              </button>
            )}
          </div>

          {selectedNode.type === "trigger" && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="insp-trigger-ev" className="text-[11px] font-semibold text-foreground">시작 이벤트</label>
                <Select
                  id="insp-trigger-ev"
                  value={String(selectedNode.data.inputs.event_type || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, event_type: e.target.value } })}
                >
                  {TRIGGER_EVENTS.map((ev) => (
                    <option key={ev.value} value={ev.value}>{ev.label} ({ev.value})</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-1">
                <label htmlFor="insp-filter-custom-id" className="text-[11px] font-semibold text-foreground">
                  필터 custom_id (선택)
                </label>
                <Input
                  id="insp-filter-custom-id"
                  className="font-mono"
                  value={selectedNode.data.filters?.custom_id || ""}
                  onChange={(e) =>
                    onUpdateNode(selectedNode.id, {
                      filters: { ...(selectedNode.data.filters || {}), custom_id: e.target.value },
                    })
                  }
                  placeholder="attend_claim_btn"
                />
              </div>
            </div>
          )}

          {selectedNode.data.nodeType === "CONDITION_BRANCH" && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="insp-left" className="text-[11px] font-semibold text-foreground">비교 좌변</label>
                <Input
                  id="insp-left"
                  value={String(selectedNode.data.inputs.left || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, left: e.target.value } })}
                />
              </div>
              {renderVarChips("left")}
              <div className="space-y-1">
                <label htmlFor="insp-op" className="text-[11px] font-semibold text-foreground">연산자</label>
                <Select
                  id="insp-op"
                  value={String(selectedNode.data.inputs.operator || "EQUALS")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, operator: e.target.value } })}
                >
                  {CONDITION_OPERATORS.map((op) => (
                    <option key={op.value} value={op.value}>{op.label}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-1">
                <label htmlFor="insp-right" className="text-[11px] font-semibold text-foreground">비교 기준값</label>
                <Input
                  id="insp-right"
                  value={String(selectedNode.data.inputs.right || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, right: e.target.value } })}
                />
              </div>
            </div>
          )}

          {selectedNode.type === "discordAction" && (
            <div className="space-y-1">
              <label htmlFor="insp-dc-subtype" className="text-[11px] font-semibold text-foreground">
                Discord 액션 유형
              </label>
              <Select
                id="insp-dc-subtype"
                value={selectedNode.data.nodeType}
                onChange={(e) => {
                  const found = DISCORD_SUBTYPES.find((s) => s.value === e.target.value);
                  if (!found) return;
                  onUpdateNode(selectedNode.id, {
                    nodeType: found.value,
                    label: found.label,
                    inputs: { ...found.defaults },
                  });
                }}
              >
                {DISCORD_SUBTYPES.map((s) => (
                  <option key={s.value} value={s.value}>{s.label} ({s.value})</option>
                ))}
              </Select>
            </div>
          )}

          {selectedNode.data.nodeType === "DISCORD_SEND_EMBED" && (
            <div className="space-y-2.5">
              {renderChannelSelect(String(selectedNode.data.inputs.channel_id || ""), (v) =>
                onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, channel_id: v } })
              )}
              <div className="space-y-1">
                <label htmlFor="insp-embed-title" className="text-[11px] font-semibold text-foreground">임베드 제목</label>
                <Input
                  id="insp-embed-title"
                  maxLength={256}
                  value={String(selectedNode.data.inputs.embed_title || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, embed_title: e.target.value } })}
                />
              </div>
              <div className="space-y-1">
                <label htmlFor="insp-embed-desc" className="text-[11px] font-semibold text-foreground">임베드 설명</label>
                <textarea
                  id="insp-embed-desc"
                  rows={3}
                  maxLength={4096}
                  value={String(selectedNode.data.inputs.embed_description || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, embed_description: e.target.value } })}
                  className="w-full rounded border border-input bg-background px-2.5 py-2 text-xs text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
                />
              </div>
              {(() => {
                const rawColor = String(selectedNode.data.inputs.embed_color ?? "#d41153");
                const safeHex = normalizeHexColor(rawColor);
                const setColor = (nextHex: string) =>
                  onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, embed_color: nextHex } });
                return (
                  <div className="space-y-1.5">
                    <label htmlFor="insp-embed-color" className="text-[11px] font-semibold text-foreground">좌측 색상</label>
                    <div className="flex flex-wrap gap-1.5">
                      {EMBED_COLOR_SWATCHES.map((sw) => {
                        const active = safeHex.toLowerCase() === sw.hex.toLowerCase();
                        return (
                          <button
                            key={sw.hex}
                            type="button"
                            aria-label={`색상 ${sw.label}`}
                            title={`${sw.label} (${sw.hex})`}
                            onClick={() => setColor(sw.hex)}
                            style={{ backgroundColor: sw.hex }}
                            className={`w-6 h-6 rounded border border-border/80 transition-transform hover:scale-110 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                              active ? "ring-2 ring-ring ring-offset-1 ring-offset-card" : ""
                            }`}
                          />
                        );
                      })}
                    </div>
                    <div className="flex items-center gap-2">
                      <input
                        type="color"
                        aria-label="카드 색상 선택기"
                        value={safeHex}
                        onChange={(e) => setColor(e.target.value)}
                        className="h-9 w-10 shrink-0 rounded border border-input bg-background p-0.5 cursor-pointer"
                      />
                      <Input
                        id="insp-embed-color"
                        className="font-mono uppercase"
                        maxLength={10}
                        value={rawColor}
                        onChange={(e) => setColor(e.target.value)}
                        placeholder="#d41153"
                      />
                    </div>
                  </div>
                );
              })()}
              {renderVarChips("embed_description")}
              <DiscordPreviewCard
                mode="embed"
                channelName={selectedChannelName}
                title={String(selectedNode.data.inputs.embed_title || "")}
                description={String(selectedNode.data.inputs.embed_description || "")}
                color={normalizeHexColor(String(selectedNode.data.inputs.embed_color ?? "#d41153"))}
                fields={Array.isArray(selectedNode.data.inputs.fields) ? (selectedNode.data.inputs.fields as Array<{ name?: string; value?: string; inline?: boolean }>) : []}
                buttons={Array.isArray(selectedNode.data.inputs.buttons) ? (selectedNode.data.inputs.buttons as PanelButtonItem[]) : []}
              />
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={handlePublishPanel}
                disabled={publishing}
                className="w-full h-8 text-xs gap-1.5 border-primary/40 text-primary hover:bg-primary/10"
              >
                <Send className="w-3.5 h-3.5" />
                지정 채널에 버튼 패널 게시
              </Button>
              {panelStatus && (
                <div
                  role={panelStatus.ok ? "status" : "alert"}
                  className={`flex items-center gap-1.5 text-[11px] ${panelStatus.ok ? "text-success" : "text-destructive"}`}
                >
                  {panelStatus.ok ? <Check className="w-3.5 h-3.5 shrink-0" /> : <AlertTriangle className="w-3.5 h-3.5 shrink-0" />}
                  <span>{panelStatus.text}</span>
                </div>
              )}
            </div>
          )}

          {selectedNode.data.nodeType === "DISCORD_SEND_MESSAGE" && (
            <div className="space-y-2.5">
              {renderChannelSelect(String(selectedNode.data.inputs.channel_id || ""), (v) =>
                onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, channel_id: v } })
              )}
              <div className="space-y-1">
                <label htmlFor="insp-msg" className="text-[11px] font-semibold text-foreground">메시지 내용</label>
                <textarea
                  id="insp-msg"
                  rows={3}
                  maxLength={2000}
                  value={String(selectedNode.data.inputs.message || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, message: e.target.value } })}
                  className="w-full rounded border border-input bg-background px-2.5 py-2 text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring"
                />
              </div>
              {renderVarChips("message")}
              <DiscordPreviewCard
                mode="message"
                channelName={selectedChannelName}
                message={String(selectedNode.data.inputs.message || "")}
              />
            </div>
          )}

          {selectedNode.data.nodeType === "DISCORD_ADD_ROLE" && (
            <div className="space-y-2.5">
              {renderRoleSelect(String(selectedNode.data.inputs.role_id || ""), (v) =>
                onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, role_id: v } })
              )}
              <div className="space-y-1">
                <label htmlFor="insp-role-user" className="text-[11px] font-semibold text-foreground">대상 유저 ID</label>
                <Input
                  id="insp-role-user"
                  value={String(selectedNode.data.inputs.user_id || "{Discord_User_ID}")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, user_id: e.target.value } })}
                />
              </div>
            </div>
          )}

          {selectedNode.data.nodeType === "DISCORD_OPEN_MODAL" && (() => {
            const fields: PanelModalFieldItem[] = Array.isArray(selectedNode.data.inputs.fields)
              ? (selectedNode.data.inputs.fields as PanelModalFieldItem[])
              : [];
            const modalSchema: PanelModalSchema = {
              customId: String(selectedNode.data.inputs.modal_id || "modal_apply"),
              title: String(selectedNode.data.inputs.title || "신청서"),
              fields,
            };
            const updateField = (idx: number, patch: Partial<PanelModalFieldItem>) => {
              const next = fields.map((f, i) => (i === idx ? { ...f, ...patch } : f));
              onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, fields: next } });
            };
            return (
              <div className="space-y-2.5">
                <div className="space-y-1">
                  <label htmlFor="insp-modal-trigger" className="text-[11px] font-semibold text-foreground">트리거 버튼 custom_id</label>
                  <Input
                    id="insp-modal-trigger"
                    value={String(selectedNode.data.inputs.trigger_custom_id || "")}
                    onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, trigger_custom_id: e.target.value } })}
                  />
                </div>
                <div className="space-y-1">
                  <label htmlFor="insp-modal-id" className="text-[11px] font-semibold text-foreground">모달 ID</label>
                  <Input
                    id="insp-modal-id"
                    value={modalSchema.customId}
                    onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, modal_id: e.target.value } })}
                  />
                </div>
                <div className="space-y-1">
                  <label htmlFor="insp-modal-title" className="text-[11px] font-semibold text-foreground">모달 제목 (최대 45자)</label>
                  <Input
                    id="insp-modal-title"
                    maxLength={45}
                    value={modalSchema.title}
                    onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, title: e.target.value } })}
                  />
                </div>
                <div className="space-y-2">
                  <div className="flex items-center justify-between">
                    <span className="text-[11px] font-semibold text-foreground">입력 필드 ({fields.length}/5)</span>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={fields.length >= 5}
                      onClick={() =>
                        onUpdateNode(selectedNode.id, {
                          inputs: {
                            ...selectedNode.data.inputs,
                            fields: [...fields, { customId: `field_${fields.length + 1}`, label: "새 항목", style: "SHORT", required: true }],
                          },
                        })
                      }
                      className="h-6 px-2 text-[10px]"
                    >
                      필드 추가
                    </Button>
                  </div>
                  {fields.map((f, idx) => (
                    <div key={`${f.customId}-${idx}`} className="rounded border border-border bg-background p-2 space-y-1.5">
                      <Input
                        aria-label={`모달 필드 ${idx + 1} 라벨`}
                        maxLength={45}
                        value={f.label}
                        onChange={(e) => updateField(idx, { label: e.target.value })}
                      />
                      <div className="flex items-center gap-1.5">
                        <Input
                          aria-label={`모달 필드 ${idx + 1} ID`}
                          className="font-mono"
                          value={f.customId}
                          onChange={(e) => updateField(idx, { customId: e.target.value })}
                        />
                        <Select
                          selectSize="sm"
                          containerClassName="shrink-0 w-28"
                          aria-label={`모달 필드 ${idx + 1} 유형`}
                          value={f.style}
                          onChange={(e) => updateField(idx, { style: e.target.value as "SHORT" | "PARAGRAPH" })}
                          className="h-9 text-[11px]"
                        >
                          <option value="SHORT">SHORT</option>
                          <option value="PARAGRAPH">PARAGRAPH</option>
                        </Select>
                        {fields.length > 1 && (
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() =>
                              onUpdateNode(selectedNode.id, {
                                inputs: { ...selectedNode.data.inputs, fields: fields.filter((_, i) => i !== idx) },
                              })
                            }
                            className="h-9 px-2 text-[10px]"
                          >
                            삭제
                          </Button>
                        )}
                      </div>
                    </div>
                  ))}
                </div>
                <DiscordPreviewCard mode="modal" modalSchema={modalSchema} />
              </div>
            );
          })()}

          {selectedNode.data.nodeType === "MINECRAFT_DISPATCH_COMMAND" && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="insp-cmd" className="text-[11px] font-semibold text-foreground">실행할 명령어</label>
                <Input
                  id="insp-cmd"
                  className="font-mono"
                  value={String(selectedNode.data.inputs.command || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, command: e.target.value } })}
                  placeholder="give {User_Nickname} diamond 3"
                />
              </div>
              {checkHardBlockedCommand(String(selectedNode.data.inputs.command || "")) && (
                <div role="alert" className="flex items-center gap-1.5 text-[11px] text-warning">
                  <AlertTriangle className="w-3.5 h-3.5 shrink-0" />
                  <span>{checkHardBlockedCommand(String(selectedNode.data.inputs.command || ""))}</span>
                </div>
              )}
              {renderVarChips("command")}
            </div>
          )}

          {selectedNode.data.nodeType === "ATTENDANCE_RESERVATION" && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="insp-att-action" className="text-[11px] font-semibold text-foreground">동작</label>
                <Select
                  id="insp-att-action"
                  value={String(selectedNode.data.inputs.action || "RESERVE")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, action: e.target.value } })}
                >
                  <option value="RESERVE">예약 (RESERVE)</option>
                  <option value="COMMIT">확정 (COMMIT)</option>
                  <option value="RELEASE">반환 (RELEASE)</option>
                </Select>
              </div>
              {String(selectedNode.data.inputs.action || "RESERVE") === "RESERVE" && (
                <div className="space-y-1">
                  <label htmlFor="insp-att-limit" className="text-[11px] font-semibold text-foreground">선착순 정원</label>
                  <Input
                    id="insp-att-limit"
                    type="number"
                    min={1}
                    value={Number(selectedNode.data.inputs.total_limit ?? 100)}
                    onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, total_limit: Number(e.target.value) || 0 } })}
                  />
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {nodeIssues.length > 0 && (
        <div className="border-t border-border pt-3 space-y-1.5">
          {nodeIssues.map((issue, idx) => (
            <div
              key={`${issue.level}-${idx}`}
              className={`flex items-start gap-1.5 text-[11px] ${issue.level === "error" ? "text-destructive" : "text-warning"}`}
            >
              <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span>{issue.message}</span>
            </div>
          ))}
        </div>
      )}
    </aside>
  );
}
