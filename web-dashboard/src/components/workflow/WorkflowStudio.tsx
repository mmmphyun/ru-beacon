"use client";

import React, { useEffect, useMemo, useRef, useState } from "react";
import type { DiscordChannelItem, DiscordRoleItem, PanelModalFieldItem, PanelModalSchema, WorkflowDefinition } from "@/types/workflow";
import {
  ApiError,
  createWorkflow,
  deployWorkflow,
  fetchDiscordChannels,
  fetchDiscordRoles,
  fetchWorkflowDetail,
  updateWorkflow,
} from "@/lib/api";
import {
  astToGraph,
  graphToAst,
  validateWorkflowGraph,
  type StudioEdge,
  type StudioNode,
} from "@/lib/workflow-graph";
import { WORKFLOW_STARTER_PACKS, type StarterPack } from "@/lib/workflow-starters";
import { trackFunnelStage } from "@/lib/funnel";
import { WorkflowCanvas } from "./WorkflowCanvas";
import { NodeInspector } from "./NodeInspector";
import { Button } from "@/components/ui/button";
import { AlertTriangle, Check, Monitor, Rocket, Save, Sparkles } from "lucide-react";

interface WorkflowStudioProps {
  tenantId: string;
  editingWorkflowId?: string | null;
  onWorkflowSaved?: (deployed: boolean) => void;
  onCancel?: () => void;
}

export function WorkflowStudio({
  tenantId,
  editingWorkflowId,
  onWorkflowSaved,
  onCancel,
}: WorkflowStudioProps) {
  const defaultPack = WORKFLOW_STARTER_PACKS[0];
  const initialGraph = useMemo(() => astToGraph(defaultPack.definition), [defaultPack]);

  const [workflowId, setWorkflowId] = useState<string | null>(editingWorkflowId ?? null);
  const [name, setName] = useState(defaultPack.name);
  const [description, setDescription] = useState(defaultPack.description);
  const [cooldownSeconds, setCooldownSeconds] = useState(defaultPack.definition.cooldown_seconds ?? 5);
  const [variables, setVariables] = useState<Record<string, string>>(defaultPack.definition.variables ?? { Server_Name: "Ru-Beacon" });
  const [nodes, setNodes] = useState<StudioNode[]>(initialGraph.nodes);
  const [edges, setEdges] = useState<StudioEdge[]>(initialGraph.edges);
  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(initialGraph.nodes[0]?.id ?? null);
  const [selectedEdgeId, setSelectedEdgeId] = useState<string | null>(null);
  const [activeStarter, setActiveStarter] = useState<StarterPack | undefined>(defaultPack);

  const [channels, setChannels] = useState<DiscordChannelItem[]>([]);
  const [roles, setRoles] = useState<DiscordRoleItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [statusMsg, setStatusMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [starterMenuOpen, setStarterMenuOpen] = useState(false);
  const starterMenuRef = useRef<HTMLDivElement | null>(null);
  const starterBtnRef = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!starterMenuOpen) return;
    const handlePointerDown = (e: PointerEvent) => {
      if (starterMenuRef.current && !starterMenuRef.current.contains(e.target as Node)) {
        setStarterMenuOpen(false);
      }
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setStarterMenuOpen(false);
        starterBtnRef.current?.focus();
      }
    };
    document.addEventListener("pointerdown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("pointerdown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [starterMenuOpen]);

  useEffect(() => {
    fetchDiscordChannels(tenantId).then(setChannels).catch(() => setChannels([]));
    fetchDiscordRoles(tenantId).then(setRoles).catch(() => setRoles([]));
  }, [tenantId]);

  useEffect(() => {
    if (!editingWorkflowId) {
      setWorkflowId(null);
      return;
    }
    setLoading(true);
    setStatusMsg(null);
    fetchWorkflowDetail(editingWorkflowId)
      .then((detail) => {
        if (!detail) {
          setStatusMsg({ ok: false, text: "워크플로우 정보를 찾을 수 없습니다." });
          return;
        }
        setWorkflowId(detail.id);
        setName(detail.name);
        setDescription(detail.description || "");
        const targetVer =
          detail.versions.find((v) => v.version === detail.activeVersion) || detail.versions[0];
        if (targetVer?.definition) {
          const parsed = JSON.parse(targetVer.definition) as WorkflowDefinition;
          const g = astToGraph(parsed);
          setNodes(g.nodes);
          setEdges(g.edges);
          setCooldownSeconds(parsed.cooldown_seconds ?? 0);
          setVariables(parsed.variables ?? { Server_Name: "Ru-Beacon" });
          setSelectedNodeId(g.nodes[0]?.id ?? null);
          setActiveStarter(undefined);
        }
      })
      .catch((err) => {
        setStatusMsg({
          ok: false,
          text: err instanceof ApiError ? err.message : "워크플로우를 불러오지 못했습니다.",
        });
      })
      .finally(() => setLoading(false));
  }, [editingWorkflowId]);

  const issues = useMemo(
    () => validateWorkflowGraph(name, nodes, edges, cooldownSeconds),
    [name, nodes, edges, cooldownSeconds]
  );
  const hasErrors = issues.some((i) => i.level === "error");
  const selectedNode = nodes.find((n) => n.id === selectedNodeId) ?? null;

  // 그래프 내 DISCORD_OPEN_MODAL 노드 편집 내용이 패널 게시에 즉시 반영되도록 우선 파생
  const effectiveModalPreset = useMemo(() => {
    const modalNode = nodes.find((n) => n.data.nodeType === "DISCORD_OPEN_MODAL");
    if (modalNode) {
      const rawFields = Array.isArray(modalNode.data.inputs.fields)
        ? (modalNode.data.inputs.fields as Array<Partial<PanelModalFieldItem> & { custom_id?: string }>)
        : [];
      const fields: PanelModalFieldItem[] = rawFields
        .map((f) => ({
          customId: String(f.customId ?? f.custom_id ?? "").trim(),
          label: String(f.label ?? "").trim(),
          style: (String(f.style ?? "SHORT").toUpperCase() === "PARAGRAPH" ? "PARAGRAPH" : "SHORT") as "SHORT" | "PARAGRAPH",
          required: f.required ?? true,
        }))
        .filter((f) => f.customId.length > 0 && f.label.length > 0)
        .slice(0, 5);
      // 백엔드 PanelAndChatRoute는 modal.fields.size !in 1..5 시 400을 반환하므로 빈 배열이면 폴백
      if (fields.length === 0) {
        return activeStarter?.modalPanelPreset;
      }
      const triggerCustomId = String(
        modalNode.data.inputs.trigger_custom_id || modalNode.data.inputs.custom_id || "open_apply_modal_btn"
      ).trim() || "open_apply_modal_btn";
      const modalId = String(modalNode.data.inputs.modal_id || "").trim() || triggerCustomId;
      const title = String(modalNode.data.inputs.title || "").trim() || "신청서";
      const modalSchema: PanelModalSchema = {
        customId: modalId,
        title,
        fields,
      };
      return {
        title: activeStarter?.modalPanelPreset?.title || modalSchema.title,
        description: activeStarter?.modalPanelPreset?.description || "",
        embedColor: activeStarter?.modalPanelPreset?.embedColor ?? 0xd41153,
        buttonCustomId: triggerCustomId,
        buttonLabel: activeStarter?.modalPanelPreset?.buttonLabel || "신청서 작성",
        modalSchema,
      };
    }
    return activeStarter?.modalPanelPreset;
  }, [nodes, activeStarter]);

  const applyStarterPack = (pack: StarterPack) => {
    const g = astToGraph(pack.definition);
    setName(pack.name);
    setDescription(pack.description);
    setCooldownSeconds(pack.definition.cooldown_seconds ?? 0);
    setVariables(pack.definition.variables ?? { Server_Name: "Ru-Beacon" });
    setNodes(g.nodes);
    setEdges(g.edges);
    setSelectedNodeId(g.nodes[0]?.id ?? null);
    setSelectedEdgeId(null);
    setActiveStarter(pack);
    setStarterMenuOpen(false);
    setStatusMsg({ ok: true, text: `스타터 팩 '${pack.name}'을 불러왔습니다.` });
  };

  const handleSave = async (activate: boolean) => {
    setStatusMsg(null);
    if (hasErrors) {
      setStatusMsg({ ok: false, text: "그래프 검증 오류를 먼저 해결해 주세요." });
      return;
    }
    setSaving(true);
    try {
      const ast = graphToAst(nodes, edges, { version: 1, cooldownSeconds, variables });
      const definitionJson = JSON.stringify(ast);
      if (workflowId) {
        await updateWorkflow(workflowId, { name: name.trim(), description: description.trim(), definition: definitionJson, activate });
      } else {
        const created = await createWorkflow({
          tenantId,
          name: name.trim(),
          description: description.trim(),
          definition: definitionJson,
        });
        setWorkflowId(created.workflowId);
        if (activate) {
          await deployWorkflow(created.workflowId, created.version);
        }
      }
      if (activate) {
        trackFunnelStage("FIRST_WORKFLOW_ACTIVE", { tenantId });
      }
      setStatusMsg({ ok: true, text: activate ? "실서버에 적용했습니다." : "임시 저장했습니다." });
      onWorkflowSaved?.(activate);
    } catch (err) {
      setStatusMsg({
        ok: false,
        text: err instanceof ApiError ? err.message : "워크플로우 저장에 실패했습니다.",
      });
    } finally {
      setSaving(false);
    }
  };

  const handleUpdateNode = (
    nodeId: string,
    patch: { inputs?: Record<string, unknown>; filters?: Record<string, string>; label?: string; nodeType?: string }
  ) => {
    setNodes((prev) =>
      prev.map((n) =>
        n.id === nodeId
          ? {
              ...n,
              data: {
                ...n.data,
                ...(patch.inputs !== undefined ? { inputs: patch.inputs } : {}),
                ...(patch.filters !== undefined ? { filters: patch.filters } : {}),
                ...(patch.label !== undefined ? { label: patch.label } : {}),
                ...(patch.nodeType !== undefined ? { nodeType: patch.nodeType } : {}),
              },
            }
          : n
      )
    );
  };

  return (
    <div className="space-y-3">
      {/* 1024px(lg) 미만 모바일/태블릿 조회 전용 안내 배너 */}
      <div className="lg:hidden rounded border border-warning/40 bg-warning/10 p-4 text-xs text-foreground space-y-2">
        <div className="flex items-center gap-2 font-semibold text-warning">
          <Monitor className="w-4 h-4 shrink-0" />
          <span>데스크톱 화면 전용 편집기</span>
        </div>
        <p className="text-muted-foreground leading-relaxed">
          그래프 편집은 데스크톱 화면에서 지원합니다. 모바일에서는 규칙 조회와 ON/OFF 전환만 가능합니다.
        </p>
        {onCancel && (
          <Button type="button" variant="outline" size="sm" onClick={onCancel} className="h-8 text-xs">
            규칙 목록으로 돌아가기
          </Button>
        )}
      </div>

      {/* 데스크톱(>= 1024px) 2단 노드 그래프 스튜디오 */}
      <div className="hidden lg:block space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2 rounded border border-border bg-card px-3 py-2">
          <div ref={starterMenuRef} className="flex items-center gap-2 relative">
            <Button
              ref={starterBtnRef}
              type="button"
              variant="outline"
              size="sm"
              aria-expanded={starterMenuOpen}
              aria-haspopup="menu"
              onClick={() => setStarterMenuOpen((v) => !v)}
              className="h-8 text-xs gap-1.5"
            >
              <Sparkles className="w-3.5 h-3.5 text-primary" />
              스타터 팩 불러오기
            </Button>
            {starterMenuOpen && (
              <div
                role="menu"
                className="absolute left-0 top-10 z-30 w-80 rounded border border-border bg-card p-1.5 shadow-elevation-3 space-y-1"
              >
                {WORKFLOW_STARTER_PACKS.map((pack) => (
                  <button
                    key={pack.id}
                    type="button"
                    role="menuitem"
                    onClick={() => applyStarterPack(pack)}
                    className="w-full rounded px-2.5 py-2 text-left hover:bg-surface focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring transition-colors"
                  >
                    <div className="text-xs font-semibold text-foreground">{pack.name}</div>
                    <div className="text-[11px] text-muted-foreground">{pack.description}</div>
                  </button>
                ))}
              </div>
            )}
            <span className="text-[11px] font-mono text-muted-foreground">
              {workflowId ? `수정 중: ${workflowId}` : "새 규칙 작성"}
            </span>
          </div>

          <div className="flex items-center gap-2">
            {onCancel && (
              <Button type="button" variant="outline" size="sm" onClick={onCancel} className="h-8 text-xs">
                취소
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => handleSave(false)}
              disabled={saving || loading}
              className="h-8 text-xs gap-1.5"
            >
              <Save className="w-3.5 h-3.5" />
              임시 저장
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={() => handleSave(true)}
              disabled={saving || loading}
              className="h-8 text-xs gap-1.5"
            >
              <Rocket className="w-3.5 h-3.5" />
              실서버 적용
            </Button>
          </div>
        </div>

        {statusMsg && (
          <div
            role={statusMsg.ok ? "status" : "alert"}
            className={`flex items-center gap-2 rounded border px-3 py-2 text-xs ${
              statusMsg.ok
                ? "border-success/30 bg-success/10 text-success"
                : "border-destructive/40 bg-destructive/10 text-destructive"
            }`}
          >
            {statusMsg.ok ? <Check className="w-3.5 h-3.5 shrink-0" /> : <AlertTriangle className="w-3.5 h-3.5 shrink-0" />}
            <span>{statusMsg.text}</span>
          </div>
        )}

        {loading ? (
          <div className="rounded border border-border bg-card p-12 text-center text-xs text-muted-foreground font-mono">
            워크플로우를 불러오는 중...
          </div>
        ) : (
          <div className="grid grid-cols-12 gap-3 items-stretch">
            <div className="col-span-8">
              <WorkflowCanvas
                nodes={nodes}
                edges={edges}
                selectedNodeId={selectedNodeId}
                selectedEdgeId={selectedEdgeId}
                issues={issues}
                onNodesChange={setNodes}
                onEdgesChange={setEdges}
                onSelectNode={setSelectedNodeId}
                onSelectEdge={setSelectedEdgeId}
              />
            </div>
            <div className="col-span-4">
              <NodeInspector
                tenantId={tenantId}
                workflowName={name}
                workflowDescription={description}
                cooldownSeconds={cooldownSeconds}
                selectedNode={selectedNode}
                channels={channels}
                roles={roles}
                issues={issues}
                modalPanelPreset={effectiveModalPreset}
                onMetaChange={(patch) => {
                  if (patch.name !== undefined) setName(patch.name);
                  if (patch.description !== undefined) setDescription(patch.description);
                  if (patch.cooldownSeconds !== undefined) setCooldownSeconds(patch.cooldownSeconds);
                }}
                onUpdateNode={handleUpdateNode}
              />
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
