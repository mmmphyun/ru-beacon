"use client";

import React, { useCallback, useEffect, useMemo, useRef } from "react";
import {
  ReactFlow,
  Background,
  Controls,
  MiniMap,
  SelectionMode,
  addEdge,
  type Connection,
  type EdgeChangeset,
  type NodeChangeset,
  type ReactFlowInstance,
} from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import {
  applyDagreLayout,
  isValidGraphConnection,
  type StudioEdge,
  type StudioNode,
  type ValidationIssue,
} from "@/lib/workflow-graph";
import { CanvasNodeActionsContext, STUDIO_NODE_TYPES } from "./StudioNodes";
import { CanvasOffscreenIndicators } from "./CanvasOffscreenIndicators";
import { Button } from "@/components/ui/button";
import { LayoutGrid, Plus, Trash2, Copy, AlertTriangle, CheckCircle2 } from "lucide-react";

interface WorkflowCanvasProps {
  nodes: StudioNode[];
  edges: StudioEdge[];
  selectedNodeId: string | null;
  selectedEdgeId: string | null;
  issues: ValidationIssue[];
  viewportKey?: string;
  onNodesChange: (nodes: StudioNode[]) => void;
  onEdgesChange: (edges: StudioEdge[]) => void;
  onSelectNode: (nodeId: string | null) => void;
  onSelectEdge: (edgeId: string | null) => void;
  onZoomChange?: (zoom: number) => void;
}

const ANCHOR_ZOOM = 0.9;
const DEFAULT_NODE_H = 104;

function isEditableTarget(el: EventTarget | null): boolean {
  if (!(el instanceof HTMLElement)) return false;
  if (el.isContentEditable) return true;
  return Boolean(
    el.closest('input, textarea, select, [contenteditable="true"], [contenteditable=""], [role="textbox"]')
  );
}

const ADD_NODE_PRESETS: Array<{ label: string; create: (id: string, x: number, y: number) => StudioNode }> = [
  {
    label: "조건 확인",
    create: (id, x, y) => ({
      id,
      type: "condition",
      position: { x, y },
      data: { label: "조건 확인", nodeType: "CONDITION_BRANCH", inputs: { left: "{Level}", operator: "GREATER_THAN_OR_EQUAL", right: "10" } },
    }),
  },
  {
    label: "디스코드 알림 카드",
    create: (id, x, y) => ({
      id,
      type: "discordAction",
      position: { x, y },
      data: {
        label: "디스코드 알림 카드",
        nodeType: "DISCORD_SEND_EMBED",
        inputs: { channel_id: "", embed_title: "새 알림", embed_description: "{User_Nickname}", embed_color: "#d41153" },
      },
    }),
  },
  {
    label: "역할 부여",
    create: (id, x, y) => ({
      id,
      type: "discordAction",
      position: { x, y },
      data: { label: "디스코드 역할 부여", nodeType: "DISCORD_ADD_ROLE", inputs: { role_id: "", user_id: "{Discord_User_ID}" } },
    }),
  },
  {
    label: "마인크래프트 명령어",
    create: (id, x, y) => ({
      id,
      type: "minecraftCommand",
      position: { x, y },
      data: { label: "마인크래프트 명령어", nodeType: "MINECRAFT_DISPATCH_COMMAND", inputs: { command: "give {User_Nickname} diamond 1" } },
    }),
  },
  {
    label: "선착순 출석",
    create: (id, x, y) => ({
      id,
      type: "attendanceQuota",
      position: { x, y },
      data: { label: "선착순 출석", nodeType: "ATTENDANCE_RESERVATION", inputs: { action: "RESERVE", total_limit: 100 } },
    }),
  },
];

/**
 * 다중 선택 삭제 시 시작 블록(trigger)을 자동 보호하고 나머지 블록과 연결선만 삭제 대상으로 반환함.
 */
export function filterDeletableSelection(
  deletingNodes: StudioNode[],
  deletingEdges: StudioEdge[]
): { nodes: StudioNode[]; edges: StudioEdge[] } | false {
  const safeNodes = deletingNodes.filter((n) => n.type !== "trigger");
  const safeIds = new Set(safeNodes.map((n) => n.id));
  const safeEdges = deletingEdges.filter(
    (e) => e.selected || safeIds.has(e.source) || safeIds.has(e.target)
  );
  if (safeNodes.length === 0 && safeEdges.length === 0) return false;
  return { nodes: safeNodes, edges: safeEdges };
}

export function WorkflowCanvas({
  nodes,
  edges,
  selectedNodeId,
  selectedEdgeId,
  issues,
  viewportKey,
  onNodesChange,
  onEdgesChange,
  onSelectNode,
  onSelectEdge,
  onZoomChange,
}: WorkflowCanvasProps) {
  const rfRef = useRef<ReactFlowInstance<StudioNode, StudioEdge> | null>(null);
  const canvasWrapRef = useRef<HTMLDivElement | null>(null);
  const canvasActiveRef = useRef(false);
  const pendingTimerRef = useRef<number | null>(null);
  const pendingRafRef = useRef<number | null>(null);
  const nodesRef = useRef(nodes);
  const edgesRef = useRef(edges);
  const clipboardRef = useRef<{ nodes: StudioNode[]; edges: StudioEdge[] } | null>(null);
  nodesRef.current = nodes;
  edgesRef.current = edges;

  useEffect(() => {
    return () => {
      if (pendingTimerRef.current !== null) clearTimeout(pendingTimerRef.current);
      if (pendingRafRef.current !== null) cancelAnimationFrame(pendingRafRef.current);
    };
  }, []);

  const errorCount = issues.filter((i) => i.level === "error").length;
  const warningCount = issues.filter((i) => i.level === "warning").length;

  const anchorTriggerViewport = useCallback((duration: number) => {
    const inst = rfRef.current;
    if (!inst) return;
    const list = nodesRef.current;
    const trigger = list.find((n) => n.type === "trigger") ?? list[0];
    if (!trigger) return;
    const h = canvasWrapRef.current?.clientHeight || 600;
    const nh = trigger.measured?.height ?? DEFAULT_NODE_H;
    inst.setViewport(
      {
        x: 80 - trigger.position.x * ANCHOR_ZOOM,
        y: h / 2 - (trigger.position.y + nh / 2) * ANCHOR_ZOOM,
        zoom: ANCHOR_ZOOM,
      },
      { duration }
    );
    onZoomChange?.(ANCHOR_ZOOM);
  }, [onZoomChange]);

  useEffect(() => {
    if (!viewportKey) return;
    const rafId = requestAnimationFrame(() => anchorTriggerViewport(150));
    return () => cancelAnimationFrame(rafId);
  }, [viewportKey, anchorTriggerViewport]);

  const duplicateNodesByIds = useCallback(
    (sourceNodes: StudioNode[], sourceEdges: StudioEdge[]) => {
      const copyable = sourceNodes.filter((n) => n.type !== "trigger");
      if (copyable.length === 0) return;
      const idMap = new Map<string, string>();
      const stamp = Date.now().toString(36);
      const clonedNodes: StudioNode[] = copyable.map((n, idx) => {
        const nextId = `node_${stamp}_${idx}_${nodesRef.current.length}`;
        idMap.set(n.id, nextId);
        return {
          ...n,
          id: nextId,
          position: { x: n.position.x + 36, y: n.position.y + 36 },
          selected: true,
          data: {
            ...n.data,
            inputs: JSON.parse(JSON.stringify(n.data.inputs ?? {})),
            ...(n.data.filters ? { filters: { ...n.data.filters } } : {}),
          },
        };
      });
      const clonedEdges: StudioEdge[] = sourceEdges
        .filter((e) => idMap.has(e.source) && idMap.has(e.target))
        .map((e) => {
          const s = idMap.get(e.source)!;
          const t = idMap.get(e.target)!;
          return { ...e, id: `${s}:${e.sourceHandle || "next"}->${t}`, source: s, target: t, selected: false };
        });
      onNodesChange([...nodesRef.current.map((n) => ({ ...n, selected: false })), ...clonedNodes]);
      if (clonedEdges.length > 0) {
        onEdgesChange([...edgesRef.current, ...clonedEdges]);
      }
      onSelectNode(clonedNodes[0].id);
      onSelectEdge(null);
    },
    [onNodesChange, onEdgesChange, onSelectNode, onSelectEdge]
  );

  const duplicateSingleNode = useCallback(
    (nodeId: string) => {
      const target = nodesRef.current.find((n) => n.id === nodeId);
      if (target) duplicateNodesByIds([target], []);
    },
    [duplicateNodesByIds]
  );

  const deleteSingleNode = useCallback(
    (nodeId: string) => {
      const target = nodesRef.current.find((n) => n.id === nodeId);
      if (!target || target.type === "trigger") return;
      onNodesChange(nodesRef.current.filter((n) => n.id !== nodeId));
      onEdgesChange(edgesRef.current.filter((e) => e.source !== nodeId && e.target !== nodeId));
      if (selectedNodeId === nodeId) onSelectNode(null);
    },
    [onNodesChange, onEdgesChange, onSelectNode, selectedNodeId]
  );

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.isComposing || !(e.ctrlKey || e.metaKey) || e.shiftKey || e.altKey) return;
      if (document.querySelector("dialog[open]")) return;
      if (isEditableTarget(e.target) || isEditableTarget(document.activeElement)) return;
      const key = e.key.toLowerCase();
      if (key === "c") {
        if (!canvasActiveRef.current && !canvasWrapRef.current?.contains(document.activeElement)) return;
        if (window.getSelection()?.toString()) return;
        const anySel = nodesRef.current.some((n) => n.selected);
        const selected = anySel
          ? nodesRef.current.filter((n) => n.selected && n.type !== "trigger")
          : nodesRef.current.filter((n) => n.id === selectedNodeId && n.type !== "trigger");
        if (selected.length === 0) return;
        const ids = new Set(selected.map((n) => n.id));
        clipboardRef.current = {
          nodes: selected.map((n) => ({ ...n, data: { ...n.data, inputs: JSON.parse(JSON.stringify(n.data.inputs ?? {})) } })),
          edges: edgesRef.current.filter((ed) => ids.has(ed.source) && ids.has(ed.target)),
        };
      } else if (key === "v") {
        if (!canvasActiveRef.current && !canvasWrapRef.current?.contains(document.activeElement)) return;
        const clip = clipboardRef.current;
        if (!clip || clip.nodes.length === 0) return;
        e.preventDefault();
        duplicateNodesByIds(clip.nodes, clip.edges);
      }
    };
    document.addEventListener("keydown", onKeyDown);
    return () => document.removeEventListener("keydown", onKeyDown);
  }, [selectedNodeId, duplicateNodesByIds]);

  const anySelectedInFlow = nodes.some((n) => n.selected);
  const activeActionNodes = anySelectedInFlow
    ? nodes.filter((n) => n.selected && n.type !== "trigger")
    : nodes.filter((n) => n.id === selectedNodeId && n.type !== "trigger");
  const selectedCount = nodes.filter((n) => n.selected).length;
  const singleSelected = selectedCount <= 1;
  const nodeActions = useMemo(
    () => ({ singleSelected, duplicateNode: duplicateSingleNode, deleteNode: deleteSingleNode }),
    [singleSelected, duplicateSingleNode, deleteSingleNode]
  );

  const errorNodeIds = new Set(issues.filter((i) => i.level === "error" && i.nodeId).map((i) => i.nodeId!));
  const orphanNodeIds = new Set(issues.filter((i) => i.level === "warning" && i.nodeId).map((i) => i.nodeId!));

  const decoratedNodes: StudioNode[] = nodes.map((n) => ({
    ...n,
    deletable: n.type !== "trigger",
    data: {
      ...n.data,
      hasError: errorNodeIds.has(n.id),
      isOrphan: orphanNodeIds.has(n.id),
    },
  }));

  const handleNodesChange = useCallback(
    (changeset: NodeChangeset<StudioNode>) => {
      onNodesChange(changeset.applyTo(nodes));
    },
    [nodes, onNodesChange]
  );

  const handleEdgesChange = useCallback(
    (changeset: EdgeChangeset<StudioEdge>) => {
      onEdgesChange(changeset.applyTo(edges));
    },
    [edges, onEdgesChange]
  );

  const handleBeforeDelete = useCallback(
    async ({ nodes: deletingNodes, edges: deletingEdges }: { nodes: StudioNode[]; edges: StudioEdge[] }) =>
      filterDeletableSelection(deletingNodes, deletingEdges),
    []
  );

  const handleConnect = useCallback(
    (conn: Connection) => {
      if (!isValidGraphConnection(conn, nodes, edges)) return;
      onEdgesChange(addEdge({ ...conn, id: `${conn.source}:${conn.sourceHandle || "next"}->${conn.target}` }, edges));
    },
    [nodes, edges, onEdgesChange]
  );

  const handleAddNode = (presetIdx: number) => {
    const preset = ADD_NODE_PRESETS[presetIdx];
    const id = `node_${Date.now().toString(36)}_${nodes.length}`;
    const maxX = nodes.length > 0 ? nodes.reduce((acc, n) => Math.max(acc, n.position.x), 0) : -210;
    const nextNode: StudioNode = {
      ...preset.create(id, maxX + 290, 120 + (nodes.length % 3) * 48),
      selected: true,
    };
    onNodesChange([...nodes.map((n) => ({ ...n, selected: false })), nextNode]);
    onSelectNode(id);
  };

  const handleAutoLayout = () => {
    const laid = applyDagreLayout(nodes, edges);
    nodesRef.current = laid;
    onNodesChange(laid);
    if (pendingTimerRef.current !== null) clearTimeout(pendingTimerRef.current);
    pendingTimerRef.current = window.setTimeout(() => anchorTriggerViewport(200), 0);
  };

  const handleDuplicateSelected = () => {
    if (activeActionNodes.length === 0) return;
    const ids = new Set(activeActionNodes.map((n) => n.id));
    const internalEdges = edges.filter((e) => ids.has(e.source) && ids.has(e.target));
    duplicateNodesByIds(activeActionNodes, internalEdges);
  };

  const handleDeleteSelected = () => {
    if (activeActionNodes.length > 0) {
      const delIds = new Set(activeActionNodes.map((n) => n.id));
      onNodesChange(nodes.filter((n) => !delIds.has(n.id)));
      onEdgesChange(
        edges.filter((e) => e.id !== selectedEdgeId && !delIds.has(e.source) && !delIds.has(e.target))
      );
      if (selectedNodeId && delIds.has(selectedNodeId)) onSelectNode(null);
      if (selectedEdgeId) onSelectEdge(null);
      return;
    }
    if (selectedEdgeId) {
      onEdgesChange(edges.filter((e) => e.id !== selectedEdgeId));
      onSelectEdge(null);
    }
  };

  const isMultiActionSelected = activeActionNodes.length >= 2;
  const deleteLabel = isMultiActionSelected
    ? `${activeActionNodes.length}개 삭제`
    : selectedEdgeId && activeActionNodes.length === 0
    ? "연결 삭제"
    : "노드 삭제";

  return (
    <div className="flex flex-col h-full min-h-[520px] bg-surface overflow-hidden">
      <div className="flex flex-wrap items-center justify-between gap-2 px-3 py-2 border-b border-border bg-card">
        <div className="flex flex-wrap items-center gap-1.5">
          {ADD_NODE_PRESETS.map((preset, idx) => (
            <Button
              key={preset.label}
              type="button"
              variant="outline"
              size="sm"
              onClick={() => handleAddNode(idx)}
              className="h-7 px-2 text-[11px] gap-1"
            >
              <Plus className="w-3 h-3" />
              {preset.label}
            </Button>
          ))}
        </div>

        <div className="flex items-center gap-1.5">
          <span
            className={`score inline-flex items-center gap-1 px-2 py-0.5 rounded border text-[10px] ${
              errorCount > 0
                ? "border-destructive/40 bg-destructive/10 text-destructive"
                : warningCount > 0
                ? "border-warning/40 bg-warning/10 text-warning"
                : "border-success/30 bg-success/10 text-success"
            }`}
          >
            {errorCount > 0 || warningCount > 0 ? (
              <AlertTriangle className="w-3 h-3" />
            ) : (
              <CheckCircle2 className="w-3 h-3" />
            )}
            오류 {errorCount} · 경고 {warningCount}
          </span>
          <Button type="button" variant="outline" size="sm" onClick={handleAutoLayout} className="h-7 px-2 text-[11px] gap-1">
            <LayoutGrid className="w-3 h-3" />
            자동 정렬
          </Button>
          {isMultiActionSelected && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={handleDuplicateSelected}
              className="h-7 px-2 text-[11px] gap-1"
              aria-label={`${activeActionNodes.length}개 복제`}
            >
              <Copy className="w-3 h-3" />
              {activeActionNodes.length}개 복제
            </Button>
          )}
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={handleDeleteSelected}
            disabled={activeActionNodes.length === 0 && !selectedEdgeId}
            className="h-7 px-2 text-[11px] gap-1"
            aria-label={deleteLabel}
          >
            <Trash2 className="w-3 h-3" />
            {deleteLabel}
          </Button>
        </div>
      </div>

      <div
        ref={canvasWrapRef}
        onContextMenu={(e) => e.preventDefault()}
        onPointerEnter={() => { canvasActiveRef.current = true; }}
        onPointerLeave={() => { canvasActiveRef.current = false; }}
        className="flex-1 min-h-0 bg-background relative"
      >
        <CanvasNodeActionsContext.Provider value={nodeActions}>
          <ReactFlow
            nodes={decoratedNodes}
            edges={edges}
            nodeTypes={STUDIO_NODE_TYPES}
            onInit={(inst) => {
              rfRef.current = inst;
              if (pendingRafRef.current !== null) cancelAnimationFrame(pendingRafRef.current);
              pendingRafRef.current = requestAnimationFrame(() => anchorTriggerViewport(0));
            }}
            onNodesChange={handleNodesChange}
            onEdgesChange={handleEdgesChange}
            onBeforeDelete={handleBeforeDelete}
            onConnect={handleConnect}
            onMoveEnd={(_e, vp) => onZoomChange?.(vp.zoom)}
            onSelectionChange={({ nodes: selNodes }) => {
              if (selNodes.length > 1 && selectedNodeId && !selNodes.some((n) => n.id === selectedNodeId)) {
                onSelectNode(null);
              }
            }}
            isValidConnection={(conn) => isValidGraphConnection(conn as Connection, nodes, edges)}
            onNodeClick={(_e, node) => {
              onSelectNode(node.id);
              onSelectEdge(null);
            }}
            onEdgeClick={(_e, edge) => {
              onSelectEdge(edge.id);
              onSelectNode(null);
            }}
            onPaneClick={() => {
              onSelectNode(null);
              onSelectEdge(null);
            }}
            panOnDrag={[1, 2]}
            selectionOnDrag
            selectionMode={SelectionMode.Partial}
            minZoom={0.4}
            maxZoom={1.6}
            deleteKeyCode={["Backspace", "Delete"]}
          >
            <Background color="hsl(var(--border))" gap={20} />
            <Controls showInteractive={false} />
            <MiniMap nodeColor="hsl(var(--border))" maskColor="hsl(var(--background) / 0.78)" />
            <CanvasOffscreenIndicators nodes={decoratedNodes} />
          </ReactFlow>
        </CanvasNodeActionsContext.Provider>
        {!selectedNodeId && (
          <div className="pointer-events-none absolute bottom-3 left-14 rounded border border-border bg-card/90 px-2.5 py-1 text-[11px] text-muted-foreground backdrop-blur">
            블록을 클릭해 세부 설정 편집 · 좌드래그: 선택 · 우/휠드래그: 이동 · Ctrl+C/V
          </div>
        )}
      </div>
    </div>
  );
}
