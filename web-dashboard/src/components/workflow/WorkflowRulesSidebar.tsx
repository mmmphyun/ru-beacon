"use client";

import React, { useState } from "react";
import type { WorkflowSummary } from "@/types/workflow";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { AlertTriangle, PanelLeftClose, Plus, Power, RefreshCw, Trash2 } from "lucide-react";

const MAX_ACTIVE_WORKFLOWS = 10;

interface WorkflowRulesSidebarProps {
  workflows: WorkflowSummary[];
  loading: boolean;
  errorMsg: string | null;
  selectedWorkflowId: string | null;
  isCreatingNew: boolean;
  busyId: string | null;
  onSelectWorkflow: (workflowId: string) => void;
  onCreateNew: () => void;
  onToggle: (wf: WorkflowSummary) => void;
  onDelete: (workflowId: string) => void;
  onRefresh: () => void;
  onCollapse: () => void;
}

export function WorkflowRulesSidebar({
  workflows,
  loading,
  errorMsg,
  selectedWorkflowId,
  isCreatingNew,
  busyId,
  onSelectWorkflow,
  onCreateNew,
  onToggle,
  onDelete,
  onRefresh,
  onCollapse,
}: WorkflowRulesSidebarProps) {
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);
  const activeCount = workflows.filter((w) => w.activeVersion != null).length;

  return (
    <aside className="flex flex-col h-full bg-surface/40">
      <div className="p-2.5 border-b border-border space-y-2 shrink-0 bg-card/70">
        <div className="flex items-center justify-between gap-1.5">
          <div className="flex items-center gap-1.5 min-w-0">
            <span className="text-xs font-semibold text-foreground truncate">연동 규칙</span>
            <Badge variant="outline" className="score text-[10px] px-1.5 py-0 shrink-0">
              {activeCount} / {MAX_ACTIVE_WORKFLOWS}
            </Badge>
          </div>
          <div className="flex items-center gap-0.5 shrink-0">
            <button
              type="button"
              onClick={onRefresh}
              disabled={loading}
              aria-label="규칙 목록 새로고침"
              title="새로고침"
              className="p-1 rounded text-muted-foreground hover:text-foreground hover:bg-surface disabled:opacity-50 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              <RefreshCw className={`w-3.5 h-3.5 ${loading ? "animate-spin" : ""}`} />
            </button>
            <button
              type="button"
              onClick={onCollapse}
              aria-label="규칙 목록 접기"
              title="목록 접기"
              className="p-1 rounded text-muted-foreground hover:text-foreground hover:bg-surface transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              <PanelLeftClose className="w-3.5 h-3.5" />
            </button>
          </div>
        </div>
        <Button
          type="button"
          size="sm"
          variant={isCreatingNew ? "secondary" : "default"}
          onClick={onCreateNew}
          className="w-full h-7 text-xs gap-1"
        >
          <Plus className="w-3.5 h-3.5" />
          새 규칙
        </Button>
      </div>

      <div className="flex-1 overflow-y-auto p-2 space-y-1.5">
        {errorMsg && (
          <div role="alert" className="flex items-start gap-1.5 rounded border border-destructive/40 bg-destructive/10 p-2 text-[11px] text-destructive">
            <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
            <span>{errorMsg}</span>
          </div>
        )}

        {loading && workflows.length === 0 ? (
          <p className="px-2 py-6 text-center text-[11px] text-muted-foreground font-mono">목록 불러오는 중...</p>
        ) : workflows.length === 0 ? (
          <div className="rounded border border-dashed border-border bg-card/50 p-3 text-[11px] text-muted-foreground text-center leading-relaxed">
            등록된 규칙이 없습니다. + 새 규칙 또는 스타터 팩으로 시작하세요.
          </div>
        ) : (
          workflows.map((wf) => {
            const isActive = wf.activeVersion != null;
            const isSelected = !isCreatingNew && selectedWorkflowId === wf.id;
            const isBusy = busyId === wf.id;
            return (
              <div
                key={wf.id}
                className={`rounded border transition-colors ${
                  isSelected
                    ? "border-primary/40 border-l-2 border-l-primary bg-primary/5"
                    : "border-border/70 bg-card hover:bg-surface"
                }`}
              >
                <button
                  type="button"
                  onClick={() => onSelectWorkflow(wf.id)}
                  className="w-full px-2.5 pt-2 pb-1.5 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring rounded-t"
                >
                  <div className="text-xs font-medium text-foreground truncate">{wf.name}</div>
                  <div className="mt-1 flex items-center justify-between gap-1">
                    <Badge
                      variant={isActive ? "success" : "secondary"}
                      title={isActive ? `버전 v${wf.activeVersion}` : undefined}
                      className="text-[9px] px-1.5 py-0"
                    >
                      {isActive ? "실행 중" : "꺼짐"}
                    </Badge>
                  </div>
                </button>
                <div className="flex items-center justify-end gap-1 px-2 pb-1.5">
                  <button
                    type="button"
                    disabled={isBusy}
                    onClick={() => onToggle(wf)}
                    aria-label={`${wf.name} ${isActive ? "끄기" : "켜기"}`}
                    title={isActive ? "끄기" : "켜기"}
                    className="inline-flex items-center gap-0.5 rounded px-1.5 py-0.5 text-[10px] text-muted-foreground hover:text-foreground hover:bg-background disabled:opacity-50 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                  >
                    <Power className={`w-3 h-3 ${isActive ? "text-success" : "text-muted-foreground"}`} />
                    {isActive ? "끄기" : "켜기"}
                  </button>
                  {confirmDeleteId === wf.id ? (
                    <>
                      <button
                        type="button"
                        disabled={isBusy}
                        onClick={() => {
                          setConfirmDeleteId(null);
                          onDelete(wf.id);
                        }}
                        className="rounded px-1.5 py-0.5 text-[10px] font-semibold bg-destructive text-destructive-foreground disabled:opacity-50"
                      >
                        삭제 확인
                      </button>
                      <button
                        type="button"
                        onClick={() => setConfirmDeleteId(null)}
                        className="rounded px-1.5 py-0.5 text-[10px] text-muted-foreground hover:text-foreground"
                      >
                        취소
                      </button>
                    </>
                  ) : (
                    <button
                      type="button"
                      disabled={isBusy}
                      onClick={() => setConfirmDeleteId(wf.id)}
                      aria-label={`${wf.name} 규칙 삭제`}
                      title="규칙 삭제"
                      className="rounded p-1 text-muted-foreground hover:text-destructive hover:bg-destructive/10 disabled:opacity-50 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    >
                      <Trash2 className="w-3 h-3" />
                    </button>
                  )}
                </div>
              </div>
            );
          })
        )}
      </div>
    </aside>
  );
}
