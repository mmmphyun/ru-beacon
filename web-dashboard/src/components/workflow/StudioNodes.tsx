"use client";

import React, { createContext, useContext } from "react";
import { Handle, NodeToolbar, Position, type NodeProps } from "@xyflow/react";
import type { StudioNode } from "@/lib/workflow-graph";
import { TRIGGER_EVENTS } from "@/lib/workflow-graph";
import { Zap, GitBranch, MessageSquare, Terminal, Gift, AlertTriangle, Copy, Trash2 } from "lucide-react";

export const CanvasNodeActionsContext = createContext<{
  singleSelected?: boolean;
  duplicateNode?: (id: string) => void;
  deleteNode?: (id: string) => void;
}>({});

function SelectedNodeToolbar({ nodeId, visible }: { nodeId: string; visible?: boolean }) {
  const { singleSelected = true, duplicateNode, deleteNode } = useContext(CanvasNodeActionsContext);
  if (!duplicateNode && !deleteNode) return null;
  return (
    <NodeToolbar
      isVisible={Boolean(visible && singleSelected)}
      position={Position.Top}
      offset={8}
      className="flex items-center gap-1 rounded border border-border bg-card p-1 shadow-elevation-2"
    >
      {duplicateNode && (
        <button
          type="button"
          onClick={() => duplicateNode(nodeId)}
          aria-label="선택한 노드 복제"
          className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] font-medium text-foreground hover:bg-surface focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <Copy className="w-3 h-3" />
          복제
        </button>
      )}
      {deleteNode && (
        <button
          type="button"
          onClick={() => deleteNode(nodeId)}
          aria-label="선택한 노드 삭제"
          className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] font-medium text-destructive hover:bg-destructive/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <Trash2 className="w-3 h-3" />
          노드 삭제
        </button>
      )}
    </NodeToolbar>
  );
}

function nodeBorderClass(selected?: boolean, hasError?: boolean, isOrphan?: boolean): string {
  if (hasError) return "border-destructive ring-1 ring-destructive/40";
  if (selected) return "border-primary ring-1 ring-primary/40";
  if (isOrphan) return "border-warning/70";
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
            hasError ? "text-destructive" : "text-warning"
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

const OPERATOR_SYMBOLS: Record<string, string> = {
  EQUALS: "=",
  NOT_EQUALS: "≠",
  GREATER_THAN_OR_EQUAL: "≥",
  GREATER_THAN: ">",
  LESS_THAN_OR_EQUAL: "≤",
  LESS_THAN: "<",
  CONTAINS: "포함",
};

export function TriggerNode({ data, selected }: NodeProps<StudioNode>) {
  const eventType = String(data.inputs.event_type || "minecraft.player.level_up");
  const filterCustomId = data.filters?.custom_id;
  const subtitle = summarizeEvent(eventType);
  return (
    <NodeShell
      title={data.label}
      tag="시작"
      subtitle={filterCustomId ? `${subtitle} · 버튼 지정됨` : subtitle}
      icon={<Zap className="w-3.5 h-3.5 text-primary shrink-0" />}
      selected={selected}
      hasError={data.hasError}
    >
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export function ConditionNode({ id, data, selected }: NodeProps<StudioNode>) {
  const opKey = String(data.inputs.operator || "EQUALS").toUpperCase();
  const subtitle = `${String(data.inputs.left || "?")} ${OPERATOR_SYMBOLS[opKey] || opKey} ${String(data.inputs.right || "?")}`;
  return (
    <NodeShell
      title={data.label}
      tag="조건"
      subtitle={subtitle}
      icon={<GitBranch className="w-3.5 h-3.5 text-warning shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <SelectedNodeToolbar nodeId={id} visible={selected} />
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <div className="mt-2 flex flex-col gap-1 items-end text-[9px] font-mono">
        <span className="text-success pr-2">조건 맞을 때</span>
        <span className="text-muted-foreground pr-2">조건 안 맞을 때</span>
      </div>
      <Handle
        id="on_true"
        type="source"
        position={Position.Right}
        style={{ top: "68%" }}
        className="!w-2.5 !h-2.5 !bg-success !border-background"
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

export function DiscordActionNode({ id, data, selected }: NodeProps<StudioNode>) {
  const subtitle =
    data.nodeType === "DISCORD_ADD_ROLE"
      ? `역할: ${String(data.inputs.role_id || "미지정")}`
      : data.nodeType === "DISCORD_OPEN_MODAL"
      ? `신청서: ${String(data.inputs.title || "미지정")}`
      : data.nodeType === "DISCORD_SEND_EMBED"
      ? String(data.inputs.embed_title || "알림 제목 미입력")
      : String(data.inputs.message || "메시지 미입력");
  return (
    <NodeShell
      title={data.label}
      tag="디스코드"
      subtitle={subtitle}
      icon={<MessageSquare className="w-3.5 h-3.5 text-discord shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <SelectedNodeToolbar nodeId={id} visible={selected} />
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export function MinecraftCommandNode({ id, data, selected }: NodeProps<StudioNode>) {
  return (
    <NodeShell
      title={data.label}
      tag="명령어"
      subtitle={String(data.inputs.command || "명령어 미입력")}
      icon={<Terminal className="w-3.5 h-3.5 text-success shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <SelectedNodeToolbar nodeId={id} visible={selected} />
      <Handle type="target" position={Position.Left} className="!w-2.5 !h-2.5 !bg-muted-foreground !border-background" />
      <Handle type="source" position={Position.Right} className="!w-2.5 !h-2.5 !bg-primary !border-background" />
    </NodeShell>
  );
}

export function AttendanceQuotaNode({ id, data, selected }: NodeProps<StudioNode>) {
  const action = String(data.inputs.action || "RESERVE").toUpperCase();
  const subtitle =
    action === "RESERVE"
      ? `1단계: 자리 잡기 · 선착순 ${String(data.inputs.total_limit ?? 100)}명`
      : action === "COMMIT"
      ? "2단계: 지급 완료 기록"
      : "실패 시: 자리 되돌리기";
  return (
    <NodeShell
      title={data.label}
      tag="선착순"
      subtitle={subtitle}
      icon={<Gift className="w-3.5 h-3.5 text-primary shrink-0" />}
      selected={selected}
      hasError={data.hasError}
      isOrphan={data.isOrphan}
    >
      <SelectedNodeToolbar nodeId={id} visible={selected} />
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
