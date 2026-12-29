"use client";

import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type {
  DiscordChannelItem,
  DiscordRoleItem,
  FeedbackDiagnostics,
  PanelModalFieldItem,
  PanelModalSchema,
  WorkflowDefinition,
  WorkflowSummary,
} from "@/types/workflow";
import {
  ApiError,
  createWorkflow,
  deleteWorkflow,
  deployWorkflow,
  fetchDiscordChannels,
  fetchDiscordRoles,
  fetchWorkflowDetail,
  fetchWorkflows,
  toggleWorkflow,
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
import { WorkflowRulesSidebar } from "./WorkflowRulesSidebar";
import { StudioSpotlightTour } from "./StudioSpotlightTour";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { AlertTriangle, Check, HelpCircle, Monitor, PanelLeftOpen, Rocket, Save, SlidersHorizontal, Sparkles } from "lucide-react";

const PLACEHOLDER_CHANNEL_ID = "123456789012345678";
const PLACEHOLDER_ROLE_ID = "999888777666555444";

function createEmptyGraph(): { nodes: StudioNode[]; edges: StudioEdge[] } {
  return {
    nodes: [
      {
        id: "trigger_01",
        type: "trigger",
        position: { x: 80, y: 160 },
        data: { label: "시작 조건", nodeType: "TRIGGER", inputs: { event_type: "minecraft.player.level_up" }, filters: {} },
      },
    ],
    edges: [],
  };
}

const ALLOWED_DIAG_NODE_TYPES = new Set([
  "TRIGGER",
  "CONDITION_BRANCH",
  "DISCORD_SEND_MESSAGE",
  "DISCORD_SEND_EMBED",
  "DISCORD_OPEN_MODAL",
  "DISCORD_ADD_ROLE",
  "MINECRAFT_DISPATCH_COMMAND",
  "ATTENDANCE_RESERVATION",
]);

interface WorkflowStudioProps {
  tenantId: string;
  editingWorkflowId?: string | null;
  onWorkflowSaved?: (deployed: boolean) => void;
  onCancel?: () => void;
  onRegisterDiagnostics?: (getter: (() => FeedbackDiagnostics) | null) => void;
}

export function WorkflowStudio({
  tenantId,
  editingWorkflowId,
  onWorkflowSaved,
  onCancel,
  onRegisterDiagnostics,
}: WorkflowStudioProps) {
  const emptyGraph = useMemo(() => createEmptyGraph(), []);
  const [workflows, setWorkflows] = useState<WorkflowSummary[]>([]);
  const [listLoading, setListLoading] = useState(true);
  const [listError, setListError] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [sidebarOpen, setSidebarOpen] = useState(true);

  const [workflowId, setWorkflowId] = useState<string | null>(editingWorkflowId ?? null);
  const [name, setName] = useState("새 연동 규칙");
  const [description, setDescription] = useState("");
  const [cooldownSeconds, setCooldownSeconds] = useState(5);
  const [variables, setVariables] = useState<Record<string, string>>({ Server_Name: "Ru-Beacon" });
  const [nodes, setNodes] = useState<StudioNode[]>(emptyGraph.nodes);
  const [edges, setEdges] = useState<StudioEdge[]>(emptyGraph.edges);
  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(null);
  const [selectedEdgeId, setSelectedEdgeId] = useState<string | null>(null);
  const [activeStarter, setActiveStarter] = useState<StarterPack | undefined>(undefined);
  const [viewportKey, setViewportKey] = useState("init");

  const [channels, setChannels] = useState<DiscordChannelItem[]>([]);
  const [roles, setRoles] = useState<DiscordRoleItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [statusMsg, setStatusMsg] = useState<{ ok: boolean; text: string } | null>(null);

  const [starterMenuOpen, setStarterMenuOpen] = useState(false);
  const [metaOpen, setMetaOpen] = useState(false);
  const [tourOpen, setTourOpen] = useState(false);
  const starterMenuRef = useRef<HTMLDivElement | null>(null);
  const starterBtnRef = useRef<HTMLButtonElement | null>(null);
  const metaRef = useRef<HTMLDivElement | null>(null);
  const metaBtnRef = useRef<HTMLButtonElement | null>(null);
  const detailReqRef = useRef(0);

  useEffect(() => {
    if (!starterMenuOpen && !metaOpen) return;
    const handlePointerDown = (e: PointerEvent) => {
      if (starterMenuOpen && starterMenuRef.current && !starterMenuRef.current.contains(e.target as Node)) {
        setStarterMenuOpen(false);
      }
      if (metaOpen && metaRef.current && !metaRef.current.contains(e.target as Node)) {
        setMetaOpen(false);
      }
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      if (starterMenuOpen) {
        setStarterMenuOpen(false);
        starterBtnRef.current?.focus();
      }
      if (metaOpen) {
        setMetaOpen(false);
        metaBtnRef.current?.focus();
      }
    };
    document.addEventListener("pointerdown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("pointerdown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [starterMenuOpen, metaOpen]);

  useEffect(() => {
    let cancelled = false;
    fetchDiscordChannels(tenantId).then((res) => !cancelled && setChannels(res)).catch(() => !cancelled && setChannels([]));
    fetchDiscordRoles(tenantId).then((res) => !cancelled && setRoles(res)).catch(() => !cancelled && setRoles([]));
    return () => { cancelled = true; };
  }, [tenantId]);

  const resetToEmpty = useCallback(() => {
    const g = createEmptyGraph();
    detailReqRef.current += 1;
    setWorkflowId(null);
    setName("새 연동 규칙");
    setDescription("");
    setCooldownSeconds(5);
    setVariables({ Server_Name: "Ru-Beacon" });
    setNodes(g.nodes);
    setEdges(g.edges);
    setSelectedNodeId(null);
    setSelectedEdgeId(null);
    setActiveStarter(undefined);
    setViewportKey(`empty_${Date.now()}`);
    setStatusMsg(null);
  }, []);

  const loadWorkflowDetail = useCallback(async (id: string) => {
    const reqId = ++detailReqRef.current;
    setLoading(true);
    setStatusMsg(null);
    try {
      const detail = await fetchWorkflowDetail(id);
      if (reqId !== detailReqRef.current) return;
      if (!detail) {
        setStatusMsg({ ok: false, text: "연동 규칙 정보를 찾을 수 없습니다." });
        return;
      }
      setWorkflowId(detail.id);
      setName(detail.name);
      setDescription(detail.description || "");
      const targetVer = detail.versions.find((v) => v.version === detail.activeVersion) || detail.versions[0];
      if (targetVer?.definition) {
        const parsed = JSON.parse(targetVer.definition) as WorkflowDefinition;
        const g = astToGraph(parsed);
        setNodes(g.nodes);
        setEdges(g.edges);
        setCooldownSeconds(parsed.cooldown_seconds ?? 0);
        setVariables(parsed.variables ?? { Server_Name: "Ru-Beacon" });
        setSelectedNodeId(null);
        setSelectedEdgeId(null);
        setActiveStarter(undefined);
        setViewportKey(`${detail.id}_${Date.now()}`);
      }
    } catch (err) {
      if (reqId !== detailReqRef.current) return;
      setStatusMsg({ ok: false, text: err instanceof ApiError ? err.message : "연동 규칙을 불러오지 못했습니다." });
    } finally {
      if (reqId === detailReqRef.current) setLoading(false);
    }
  }, []);

  const refreshWorkflowList = useCallback(async (): Promise<WorkflowSummary[]> => {
    setListLoading(true);
    setListError(null);
    try {
      const list = await fetchWorkflows(tenantId);
      setWorkflows(list);
      return list;
    } catch (err) {
      setListError(err instanceof ApiError ? err.message : "규칙 목록을 불러오지 못했습니다.");
      return [];
    } finally {
      setListLoading(false);
    }
  }, [tenantId]);

  useEffect(() => {
    let cancelled = false;
    setListLoading(true);
    setListError(null);
    fetchWorkflows(tenantId)
      .then((list) => {
        if (cancelled) return;
        setWorkflows(list);
        if (editingWorkflowId) {
          void loadWorkflowDetail(editingWorkflowId);
        } else if (list.length > 0) {
          void loadWorkflowDetail(list[0].id);
        } else {
          resetToEmpty();
        }
      })
      .catch((err) => {
        if (cancelled) return;
        setListError(err instanceof ApiError ? err.message : "규칙 목록을 불러오지 못했습니다.");
        if (editingWorkflowId) {
          void loadWorkflowDetail(editingWorkflowId);
        }
      })
      .finally(() => {
        if (!cancelled) setListLoading(false);
      });
    return () => { cancelled = true; };
  }, [tenantId, editingWorkflowId, loadWorkflowDetail, resetToEmpty]);

  const issues = useMemo(() => validateWorkflowGraph(name, nodes, edges, cooldownSeconds), [name, nodes, edges, cooldownSeconds]);
  const hasErrors = issues.some((i) => i.level === "error");
  const selectedNode = nodes.find((n) => n.id === selectedNodeId) ?? null;

  const nodesRef = useRef(nodes);
  const edgesRef = useRef(edges);
  const issuesRef = useRef(issues);
  const zoomRef = useRef(0.9);
  nodesRef.current = nodes;
  edgesRef.current = edges;
  issuesRef.current = issues;

  const handleZoomChange = useCallback((zoom: number) => {
    zoomRef.current = Math.round(zoom * 100) / 100;
  }, []);

  useEffect(() => {
    if (!onRegisterDiagnostics) return;
    onRegisterDiagnostics(() => {
      const nodeTypeCounts: Record<string, number> = {};
      for (const n of nodesRef.current) {
        const t = n.data.nodeType;
        if (!ALLOWED_DIAG_NODE_TYPES.has(t)) continue;
        nodeTypeCounts[t] = (nodeTypeCounts[t] ?? 0) + 1;
      }
      const viewport =
        typeof window !== "undefined" ? `${window.innerWidth}x${window.innerHeight}` : undefined;
      return {
        activeTab: "workflow",
        nodeCount: Math.min(200, nodesRef.current.length),
        edgeCount: Math.min(500, edgesRef.current.length),
        nodeTypeCounts,
        errorCount: Math.min(200, issuesRef.current.filter((i) => i.level === "error").length),
        warningCount: Math.min(200, issuesRef.current.filter((i) => i.level === "warning").length),
        zoom: zoomRef.current,
        viewport,
      };
    });
    return () => onRegisterDiagnostics(null);
  }, [onRegisterDiagnostics]);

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
      if (fields.length === 0) return activeStarter?.modalPanelPreset;
      const triggerCustomId = String(modalNode.data.inputs.trigger_custom_id || modalNode.data.inputs.custom_id || "open_apply_modal_btn").trim() || "open_apply_modal_btn";
      const modalId = String(modalNode.data.inputs.modal_id || "").trim() || triggerCustomId;
      const title = String(modalNode.data.inputs.title || "").trim() || "신청서";
      const modalSchema: PanelModalSchema = { customId: modalId, title, fields };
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
    const firstChannelId = channels[0]?.id;
    const firstRoleId = roles[0]?.id;
    const mappedNodes = g.nodes.map((n) => {
      const nextInputs = { ...n.data.inputs };
      if (firstChannelId && nextInputs.channel_id === PLACEHOLDER_CHANNEL_ID) nextInputs.channel_id = firstChannelId;
      if (firstRoleId && nextInputs.role_id === PLACEHOLDER_ROLE_ID) nextInputs.role_id = firstRoleId;
      return { ...n, data: { ...n.data, inputs: nextInputs } };
    });
    setName(pack.name);
    setDescription(pack.description);
    setCooldownSeconds(pack.definition.cooldown_seconds ?? 0);
    setVariables(pack.definition.variables ?? { Server_Name: "Ru-Beacon" });
    setNodes(mappedNodes);
    setEdges(g.edges);
    setSelectedNodeId(null);
    setSelectedEdgeId(null);
    setActiveStarter(pack);
    setStarterMenuOpen(false);
    setViewportKey(`${pack.id}_${Date.now()}`);
    setStatusMsg({ ok: true, text: `스타터 팩 '${pack.name}'을 불러왔습니다.` });
  };

  const handleEnsureSidebarOpen = useCallback(() => setSidebarOpen(true), []);

  const handleSave = async (activate: boolean) => {
    setStatusMsg(null);
    if (hasErrors) {
      setStatusMsg({ ok: false, text: "잘못 설정된 항목을 먼저 수정해 주세요." });
      return;
    }
    setSaving(true);
    try {
      const definitionJson = JSON.stringify(graphToAst(nodes, edges, { version: 1, cooldownSeconds, variables }));
      if (workflowId) {
        await updateWorkflow(workflowId, { name: name.trim(), description: description.trim(), definition: definitionJson, activate });
      } else {
        const created = await createWorkflow({ tenantId, name: name.trim(), description: description.trim(), definition: definitionJson });
        setWorkflowId(created.workflowId);
        if (activate) await deployWorkflow(created.workflowId, created.version);
      }
      if (activate) trackFunnelStage("FIRST_WORKFLOW_ACTIVE", { tenantId });
      setStatusMsg({ ok: true, text: activate ? "실서버에 적용했습니다." : "임시 저장했습니다." });
      await refreshWorkflowList();
      onWorkflowSaved?.(activate);
    } catch (err) {
      setStatusMsg({ ok: false, text: err instanceof ApiError ? err.message : "연동 규칙 저장에 실패했습니다." });
    } finally {
      setSaving(false);
    }
  };

  const handleToggleRule = async (wf: WorkflowSummary) => {
    setBusyId(wf.id);
    setStatusMsg(null);
    try {
      await toggleWorkflow(wf.id, wf.activeVersion == null);
      await refreshWorkflowList();
    } catch (err) {
      setStatusMsg({ ok: false, text: err instanceof ApiError ? err.message : "상태 전환에 실패했습니다." });
    } finally {
      setBusyId(null);
    }
  };

  const handleDeleteRule = async (id: string) => {
    setBusyId(id);
    setStatusMsg(null);
    try {
      await deleteWorkflow(id);
      const nextList = await refreshWorkflowList();
      if (workflowId === id) {
        if (nextList.length > 0) await loadWorkflowDetail(nextList[0].id);
        else resetToEmpty();
      }
    } catch (err) {
      setStatusMsg({ ok: false, text: err instanceof ApiError ? err.message : "연동 규칙 삭제에 실패했습니다." });
    } finally {
      setBusyId(null);
    }
  };

  const handleUpdateNode = (
    nodeId: string,
    patch: { inputs?: Record<string, unknown>; filters?: Record<string, string>; label?: string; nodeType?: string }
  ) => {
    setNodes((prev) =>
      prev.map((n) => (n.id === nodeId ? { ...n, data: { ...n.data, ...patch } } : n))
    );
  };

  return (
    <div className="space-y-3">
      <div className="lg:hidden rounded border border-warning/40 bg-warning/10 p-4 text-xs text-foreground space-y-2">
        <div className="flex items-center gap-2 font-semibold text-warning">
          <Monitor className="w-4 h-4 shrink-0" />
          <span>데스크톱 화면 전용 편집기</span>
        </div>
        <p className="text-muted-foreground leading-relaxed">
          규칙 만들기와 수정은 PC 화면에서 지원합니다. 모바일에서는 규칙 확인과 켜기/끄기만 가능합니다.
        </p>
        {onCancel && (
          <Button type="button" variant="outline" size="sm" onClick={onCancel} className="h-8 text-xs">
            규칙 목록으로 돌아가기
          </Button>
        )}
      </div>

      <div className="hidden lg:flex lg:flex-col h-[calc(100vh-132px)] min-h-[580px] rounded border border-border bg-card overflow-hidden">
        <div className="flex items-center justify-between gap-2 px-3 py-2 border-b border-border bg-card shrink-0">
          <div className="flex items-center gap-2 min-w-0">
            {!sidebarOpen && (
              <Button type="button" variant="outline" size="sm" onClick={() => setSidebarOpen(true)} className="h-8 px-2 text-xs gap-1 shrink-0">
                <PanelLeftOpen className="w-3.5 h-3.5" />
                규칙 목록
              </Button>
            )}
            <Input
              aria-label="규칙 이름"
              value={name}
              maxLength={100}
              onChange={(e) => setName(e.target.value)}
              placeholder="규칙 이름을 입력하세요"
              className="h-8 w-52 xl:w-64 text-xs font-semibold shrink-0"
            />
            <div ref={metaRef} className="relative shrink-0">
              <Button
                ref={metaBtnRef}
                type="button"
                variant="outline"
                size="sm"
                aria-expanded={metaOpen}
                onClick={() => setMetaOpen((v) => !v)}
                className="h-8 text-xs gap-1"
              >
                <SlidersHorizontal className="w-3.5 h-3.5" />
                규칙 설정
              </Button>
              {metaOpen && (
                <div className="absolute left-0 top-10 z-30 w-72 rounded border border-border bg-card p-3 shadow-elevation-3 space-y-2.5">
                  <div className="space-y-1">
                    <label htmlFor="wf-desc" className="text-[11px] font-medium text-muted-foreground">설명 (선택)</label>
                    <Input id="wf-desc" value={description} onChange={(e) => setDescription(e.target.value)} placeholder="규칙 동작 요약" className="h-8 text-xs" />
                  </div>
                  <div className="space-y-1">
                    <label htmlFor="wf-cooldown" className="text-[11px] font-medium text-muted-foreground">쿨타임(초)</label>
                    <Input
                      id="wf-cooldown"
                      type="number"
                      min={0}
                      max={86400}
                      value={cooldownSeconds}
                      onChange={(e) => setCooldownSeconds(Math.max(0, Math.min(86400, Number(e.target.value) || 0)))}
                      className="h-8 text-xs"
                    />
                  </div>
                </div>
              )}
            </div>
            <div ref={starterMenuRef} data-tour="studio-starters" className="relative shrink-0">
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
                <div role="menu" className="absolute left-0 top-10 z-30 w-80 rounded border border-border bg-card p-1.5 shadow-elevation-3 space-y-1">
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
            </div>
            <span className="hidden xl:inline text-[11px] text-muted-foreground truncate" title={workflowId ?? undefined}>
              {workflowId ? "저장된 규칙 수정 중" : "새 규칙"}
            </span>
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => setTourOpen(true)}
              aria-label="사용법 투어 보기"
              title="사용법 투어"
              className="h-8 w-8 p-0"
            >
              <HelpCircle className="w-3.5 h-3.5" />
            </Button>
            <div data-tour="studio-save" className="flex items-center gap-1.5">
              <Button type="button" variant="outline" size="sm" onClick={() => handleSave(false)} disabled={saving || loading} className="h-8 text-xs gap-1">
                <Save className="w-3.5 h-3.5" />
                임시 저장
              </Button>
              <Button type="button" size="sm" onClick={() => handleSave(true)} disabled={saving || loading} className="h-8 text-xs gap-1">
                <Rocket className="w-3.5 h-3.5" />
                실서버 적용
              </Button>
            </div>
          </div>
        </div>

        {statusMsg && (
          <div
            role={statusMsg.ok ? "status" : "alert"}
            className={`flex items-center gap-2 border-b px-3 py-1.5 text-xs shrink-0 ${
              statusMsg.ok
                ? "border-success/30 bg-success/10 text-success"
                : "border-destructive/40 bg-destructive/10 text-destructive"
            }`}
          >
            {statusMsg.ok ? <Check className="w-3.5 h-3.5 shrink-0" /> : <AlertTriangle className="w-3.5 h-3.5 shrink-0" />}
            <span>{statusMsg.text}</span>
          </div>
        )}

        <div className="flex-1 min-h-0 flex overflow-hidden">
          {sidebarOpen && (
            <div data-tour="rules-sidebar" className="w-[260px] shrink-0 border-r border-border h-full overflow-hidden">
              <WorkflowRulesSidebar
                workflows={workflows}
                loading={listLoading}
                errorMsg={listError}
                selectedWorkflowId={workflowId}
                isCreatingNew={workflowId === null}
                busyId={busyId}
                onSelectWorkflow={(id) => void loadWorkflowDetail(id)}
                onCreateNew={resetToEmpty}
                onToggle={(wf) => void handleToggleRule(wf)}
                onDelete={(id) => void handleDeleteRule(id)}
                onRefresh={() => void refreshWorkflowList()}
                onCollapse={() => setSidebarOpen(false)}
              />
            </div>
          )}

          <div data-tour="studio-canvas" className="flex-1 min-w-0 h-full">
            {loading ? (
              <div className="h-full flex items-center justify-center bg-background text-xs text-muted-foreground font-mono">
                연동 규칙을 불러오는 중...
              </div>
            ) : (
              <WorkflowCanvas
                nodes={nodes}
                edges={edges}
                selectedNodeId={selectedNodeId}
                selectedEdgeId={selectedEdgeId}
                issues={issues}
                viewportKey={viewportKey}
                onNodesChange={setNodes}
                onEdgesChange={setEdges}
                onSelectNode={setSelectedNodeId}
                onSelectEdge={setSelectedEdgeId}
                onZoomChange={handleZoomChange}
              />
            )}
          </div>

          {selectedNode && (
            <div className="w-[360px] xl:w-[380px] shrink-0 border-l border-border h-full overflow-hidden">
              <NodeInspector
                hideMeta
                onClose={() => setSelectedNodeId(null)}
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
          )}
        </div>
      </div>

      <StudioSpotlightTour
        open={tourOpen}
        onOpenChange={setTourOpen}
        onEnsureSidebarOpen={handleEnsureSidebarOpen}
      />
    </div>
  );
}
