"use client";

import React, { useState } from "react";
import type {
  DiscordChannelItem,
  DiscordRoleItem,
  PanelButtonItem,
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
import { AlertTriangle, Check, Send } from "lucide-react";

interface NodeInspectorProps {
  tenantId: string;
  workflowName: string;
  workflowDescription: string;
  cooldownSeconds: number;
  selectedNode: StudioNode | null;
  channels: DiscordChannelItem[];
  roles: DiscordRoleItem[];
  issues: ValidationIssue[];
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

function parseColorInt(raw?: string): number {
  const clean = (raw || "#d41153").trim().replace(/^#/, "");
  const num = Number.parseInt(clean, 16);
  return Number.isFinite(num) && num >= 0 && num <= 0xffffff ? num : 0xd41153;
}

export function NodeInspector({
  tenantId,
  workflowName,
  workflowDescription,
  cooldownSeconds,
  selectedNode,
  channels,
  roles,
  issues,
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
        <select
          id="insp-channel"
          value={value}
          onChange={(e) => onChange(e.target.value)}
          className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
        >
          <option value="">채널을 선택하세요</option>
          {channels.map((ch) => (
            <option key={ch.id} value={ch.id}>
              #{ch.name}
            </option>
          ))}
        </select>
      ) : (
        <Input
          id="insp-channel"
          inputMode="numeric"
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
        <select
          id="insp-role"
          value={value}
          onChange={(e) => onChange(e.target.value)}
          className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
        >
          <option value="">역할을 선택하세요</option>
          {roles.map((r) => (
            <option key={r.id} value={r.id}>
              @{r.name}
            </option>
          ))}
        </select>
      ) : (
        <Input
          id="insp-role"
          inputMode="numeric"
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
    <aside className="rounded border border-border bg-card p-4 space-y-4 overflow-y-auto max-h-[680px]">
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

      {!selectedNode ? (
        <p className="text-xs text-muted-foreground">캔버스에서 노드를 선택해 세부 옵션을 편집하세요.</p>
      ) : (
        <div className="space-y-3">
          <div className="flex items-center justify-between">
            <span className="text-xs font-semibold text-foreground">{selectedNode.data.label}</span>
            <span className="text-[10px] font-mono text-muted-foreground">{selectedNode.data.nodeType}</span>
          </div>

          {selectedNode.type === "trigger" && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="insp-trigger-ev" className="text-[11px] font-semibold text-foreground">시작 이벤트</label>
                <select
                  id="insp-trigger-ev"
                  value={String(selectedNode.data.inputs.event_type || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, event_type: e.target.value } })}
                  className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
                >
                  {TRIGGER_EVENTS.map((ev) => (
                    <option key={ev.value} value={ev.value}>{ev.label} ({ev.value})</option>
                  ))}
                </select>
              </div>
              <div className="space-y-1">
                <label htmlFor="insp-filter-custom-id" className="text-[11px] font-semibold text-foreground">
                  필터 custom_id (선택)
                </label>
                <Input
                  id="insp-filter-custom-id"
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
                <select
                  id="insp-op"
                  value={String(selectedNode.data.inputs.operator || "EQUALS")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, operator: e.target.value } })}
                  className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground"
                >
                  {CONDITION_OPERATORS.map((op) => (
                    <option key={op.value} value={op.value}>{op.label}</option>
                  ))}
                </select>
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
              <div className="space-y-1">
                <label htmlFor="insp-embed-color" className="text-[11px] font-semibold text-foreground">좌측 색상</label>
                <Input
                  id="insp-embed-color"
                  value={String(selectedNode.data.inputs.embed_color || "#d41153")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, embed_color: e.target.value } })}
                />
              </div>
              {renderVarChips("embed_description")}
              <DiscordPreviewCard
                mode="embed"
                channelName={selectedChannelName}
                title={String(selectedNode.data.inputs.embed_title || "")}
                description={String(selectedNode.data.inputs.embed_description || "")}
                color={String(selectedNode.data.inputs.embed_color || "#d41153")}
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
                  className={`flex items-center gap-1.5 text-[11px] ${panelStatus.ok ? "text-emerald-500" : "text-destructive"}`}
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
                  className="w-full rounded border border-input bg-background px-2.5 py-2 text-xs text-foreground"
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

          {selectedNode.data.nodeType === "MINECRAFT_DISPATCH_COMMAND" && (
            <div className="space-y-2.5">
              <div className="space-y-1">
                <label htmlFor="insp-cmd" className="text-[11px] font-semibold text-foreground">실행할 명령어</label>
                <Input
                  id="insp-cmd"
                  value={String(selectedNode.data.inputs.command || "")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, command: e.target.value } })}
                  placeholder="give {User_Nickname} diamond 3"
                />
              </div>
              {checkHardBlockedCommand(String(selectedNode.data.inputs.command || "")) && (
                <div role="alert" className="flex items-center gap-1.5 text-[11px] text-amber-500">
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
                <select
                  id="insp-att-action"
                  value={String(selectedNode.data.inputs.action || "RESERVE")}
                  onChange={(e) => onUpdateNode(selectedNode.id, { inputs: { ...selectedNode.data.inputs, action: e.target.value } })}
                  className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground"
                >
                  <option value="RESERVE">예약 (RESERVE)</option>
                  <option value="COMMIT">확정 (COMMIT)</option>
                  <option value="RELEASE">반환 (RELEASE)</option>
                </select>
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
              className={`flex items-start gap-1.5 text-[11px] ${issue.level === "error" ? "text-destructive" : "text-amber-500"}`}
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
