"use client";

import React from "react";
import { Handle, Position, type NodeProps } from "@xyflow/react";
import type { StudioNode } from "@/lib/workflow-graph";
import { TRIGGER_EVENTS } from "@/lib/workflow-graph";
import { Zap, GitBranch, MessageSquare, Terminal, Gift, AlertTriangle } from "lucide-react";

function nodeBorderClass(selected?: boolean, hasError?: boolean, isOrphan?: boolean): string {
  if (hasError) return "border-destructive ring-1 ring-destructive/40";
  if (selected) return "border-primary ring-1 ring-primary/40";
  if (isOrphan) return "border-amber-500/70";
  return "border-border hover:border-muted-foreground/60";
}

function summarizeEvent(eventType: string): string {
  return TRIGGER_EVENTS.find((e) => e.value === eventType)?.label || eventType;
}

function NodeShell({
  title,
  tag,
  subtitle,
  icon,
  selected,
  hasError,
  isOrphan,
  children,
}: {
  title: string;
  tag: string;
  subtitle: string;
  icon: React.ReactNode;
  selected?: boolean;
  hasError?: boolean;
  isOrphan?: boolean;
  children?: React.ReactNode;
}) {
  return (
    <div
      className={`w-[240px] rounded border bg-card px-3 py-2.5 text-left transition-colors ${nodeBorderClass(
        selected,
        hasError,
        isOrphan
      )}`}
    >
      <div className="flex items-center justify-between gap-2">
        <span className="inline-flex items-center gap-1.5 text-[11px] font-semibold text-foreground truncate">
          {icon}
          <span className="truncate">{title}</span>
        </span>
        <span className="text-[9px] font-mono text-muted-foreground uppercase shrink-0">{tag}</span>
      </div>
      <p className="mt-1.5 text-[11px] font-mono text-muted-foreground truncate">{subtitle}</p>
      {(hasError || isOrphan) && (
        <div
          className={`mt-1.5 flex items-center gap-1 text-[10px] font-mono ${
            hasError ? "text-destructive" : "text-amber-500"
          }`}
        >
          <AlertTriangle className="w-3 h-3 shrink-0" />
          <span>{hasError ? "설정 오류" : "연결되지 않음"}</span>
        </div>
      )}
      {children}
    </div>
  );
}

export function TriggerNode({ data, selected }: NodeProps<StudioNode>) {
  const eventType = String(data.inputs.event_type || "minecraft.player.level_up");
  const filterCustomId = data.filters?.custom_id;
  const subtitle = filterCustomId ? `${summarizeEvent(eventType)} · ${filterCustomId}` : summarizeEvent(eventType);
  return (
    <NodeShell
      title={data.label}
      tag="TRIGGER"
      subtitle={subtitle}
      icon={<Zap className="w-3.5 h-3.5 text-primary shrink-0" />}
      selected={selected}
      hasError={data.hasError}
    >
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export function ConditionNode({ data, selected }: NodeProps<StudioNode>) {
  const subtitle = `${String(data.inputs.left || "?")} ${String(data.inputs.operator || "EQUALS")} ${String(data.inputs.right || "?")}`;
  return (
    <NodeShell
      title={data.label}
      tag="COND"
      subtitle={subtitle}
      icon={<GitBranch className="w-3.5 h-3.5 text-amber-500 shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <div className="mt-2 flex flex-col gap-1 items-end text-[9px] font-mono">
        <span className="text-emerald-500 pr-2">참 (on_true)</span>
        <span className="text-muted-foreground pr-2">거짓 (on_false)</span>
      </div>
      <Handle
        id="on_true"
        type="source"
        position={Position.Right}
        style={{ top: "68%" }}
        className="!w-2.5 !h-2.5 !bg-emerald-500 !border-background"
      />
      <Handle
        id="on_false"
        type="source"
        position={Position.Right}
        style={{ top: "86%" }}
        className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background"
      />
    </NodeShell>
  );
}

export function DiscordActionNode({ data, selected }: NodeProps<StudioNode>) {
  const subtitle =
    data.nodeType === "DISCORD_ADD_ROLE"
      ? `역할: ${String(data.inputs.role_id || "미지정")}`
      : data.nodeType === "DISCORD_OPEN_MODAL"
      ? `모달: ${String(data.inputs.title || "미지정")}`
      : data.nodeType === "DISCORD_SEND_EMBED"
      ? String(data.inputs.embed_title || "임베드 제목 미입력")
      : String(data.inputs.message || "메시지 미입력");
  return (
    <NodeShell
      title={data.label}
      tag="DISCORD"
      subtitle={subtitle}
      icon={<MessageSquare className="w-3.5 h-3.5 text-[#5865F2] shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export function MinecraftCommandNode({ data, selected }: NodeProps<StudioNode>) {
  return (
    <NodeShell
      title={data.label}
      tag="MC CMD"
      subtitle={String(data.inputs.command || "명령어 미입력")}
      icon={<Terminal className="w-3.5 h-3.5 text-emerald-500 shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export function AttendanceQuotaNode({ data, selected }: NodeProps<StudioNode>) {
  const action = String(data.inputs.action || "RESERVE").toUpperCase();
  const subtitle =
    action === "RESERVE"
      ? `예약 · 선착순 ${String(data.inputs.total_limit ?? 100)}명`
      : action === "COMMIT"
      ? "보상 확정 (COMMIT)"
      : "예약 반환 (RELEASE)";
  return (
    <NodeShell
      title={data.label}
      tag="QUOTA"
      subtitle={subtitle}
      icon={<Gift className="w-3.5 h-3.5 text-primary shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export const STUDIO_NODE_TYPES = {
  trigger: TriggerNode,
  condition: ConditionNode,
  discordAction: DiscordActionNode,
  minecraftCommand: MinecraftCommandNode,
  attendanceQuota: AttendanceQuotaNode,
};
