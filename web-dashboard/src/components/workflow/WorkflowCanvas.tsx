"use client";

import React, { useCallback, useEffect, useRef } from "react";
import {
  ReactFlow,
  Background,
  Controls,
  MiniMap,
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
import { STUDIO_NODE_TYPES } from "./StudioNodes";
import { Button } from "@/components/ui/button";
import { LayoutGrid, Plus, Trash2, AlertTriangle, CheckCircle2 } from "lucide-react";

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
}

const FIT_VIEW_OPTIONS = { padding: 0.16, minZoom: 0.78, maxZoom: 1 } as const;

const ADD_NODE_PRESETS: Array<{ label: string; create: (id: string, x: number, y: number) => StudioNode }> = [
  {
    label: "조건 분기",
    create: (id, x, y) => ({
      id,
      type: "condition",
      position: { x, y },
      data: { label: "조건 분기", nodeType: "CONDITION_BRANCH", inputs: { left: "{Level}", operator: "GREATER_THAN_OR_EQUAL", right: "10" } },
    }),
  },
  {
    label: "Discord 임베드",
    create: (id, x, y) => ({
      id,
      type: "discordAction",
      position: { x, y },
      data: {
        label: "Discord 임베드",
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
      data: { label: "Discord 역할 부여", nodeType: "DISCORD_ADD_ROLE", inputs: { role_id: "", user_id: "{Discord_User_ID}" } },
    }),
  },
  {
    label: "MC 명령",
    create: (id, x, y) => ({
      id,
      type: "minecraftCommand",
      position: { x, y },
      data: { label: "MC 명령 실행", nodeType: "MINECRAFT_DISPATCH_COMMAND", inputs: { command: "give {User_Nickname} diamond 1" } },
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
}: WorkflowCanvasProps) {
  const rfRef = useRef<ReactFlowInstance<StudioNode, StudioEdge> | null>(null);
  const errorCount = issues.filter((i) => i.level === "error").length;
  const warningCount = issues.filter((i) => i.level === "warning").length;

  useEffect(() => {
    if (!viewportKey) return;
    const rafId = requestAnimationFrame(() => {
      rfRef.current?.fitView({ ...FIT_VIEW_OPTIONS, duration: 150 });
    });
    return () => cancelAnimationFrame(rafId);
  }, [viewportKey]);

  const errorNodeIds = new Set(issues.filter((i) => i.level === "error" && i.nodeId).map((i) => i.nodeId!));
  const orphanNodeIds = new Set(issues.filter((i) => i.level === "warning" && i.nodeId).map((i) => i.nodeId!));

  const decoratedNodes: StudioNode[] = nodes.map((n) => ({
    ...n,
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
    async ({ nodes: deletingNodes }: { nodes: StudioNode[]; edges: StudioEdge[] }) => {
      return !deletingNodes.some((n) => n.type === "trigger");
    },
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
    const nextNode = preset.create(id, maxX + 290, 120 + (nodes.length % 3) * 48);
    onNodesChange([...nodes, nextNode]);
    onSelectNode(id);
  };

  const handleAutoLayout = () => {
    const laid = applyDagreLayout(nodes, edges);
    onNodesChange(laid);
    setTimeout(() => rfRef.current?.fitView({ ...FIT_VIEW_OPTIONS, duration: 200 }), 0);
  };

  const handleDeleteSelected = () => {
    if (selectedEdgeId) {
      onEdgesChange(edges.filter((e) => e.id !== selectedEdgeId));
      onSelectEdge(null);
      return;
    }
    if (selectedNodeId) {
      const target = nodes.find((n) => n.id === selectedNodeId);
      if (!target || target.type === "trigger") return;
      onNodesChange(nodes.filter((n) => n.id !== selectedNodeId));
      onEdgesChange(edges.filter((e) => e.source !== selectedNodeId && e.target !== selectedNodeId));
      onSelectNode(null);
    }
  };

  const selectedIsTrigger = nodes.find((n) => n.id === selectedNodeId)?.type === "trigger";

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
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={handleDeleteSelected}
            disabled={(!selectedNodeId || selectedIsTrigger) && !selectedEdgeId}
            className="h-7 px-2 text-[11px] gap-1"
            aria-label="선택 항목 삭제"
          >
            <Trash2 className="w-3 h-3" />
            삭제
          </Button>
        </div>
      </div>

      <div className="flex-1 min-h-0 bg-background relative">
        <ReactFlow
          nodes={decoratedNodes}
          edges={edges}
          nodeTypes={STUDIO_NODE_TYPES}
          onInit={(inst) => {
            rfRef.current = inst;
          }}
          onNodesChange={handleNodesChange}
          onEdgesChange={handleEdgesChange}
          onBeforeDelete={handleBeforeDelete}
          onConnect={handleConnect}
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
          minZoom={0.4}
          maxZoom={1.6}
          fitView
          fitViewOptions={FIT_VIEW_OPTIONS}
          deleteKeyCode={["Backspace", "Delete"]}
        >
          <Background color="hsl(var(--border))" gap={20} />
          <Controls showInteractive={false} />
          <MiniMap nodeColor="hsl(var(--border))" maskColor="hsl(var(--background) / 0.78)" />
        </ReactFlow>
        {!selectedNodeId && (
          <div className="pointer-events-none absolute bottom-3 left-14 rounded border border-border bg-card/90 px-2.5 py-1 text-[11px] text-muted-foreground backdrop-blur">
            노드를 클릭해 세부 설정 편집
          </div>
        )}
      </div>
    </div>
  );
}
