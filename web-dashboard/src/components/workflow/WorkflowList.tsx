"use client";

import React, { useEffect, useState } from "react";
import type { WorkflowSummary } from "@/types/workflow";
import { ApiError, deleteWorkflow, fetchWorkflows, toggleWorkflow } from "@/lib/api";
import { Card, CardHeader, CardTitle, CardDescription, CardContent } from "@/components/ui/card";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { AlertTriangle, Clock, Pencil, Power, Trash2 } from "lucide-react";

const MAX_ACTIVE_WORKFLOWS = 10;

interface WorkflowListProps {
  tenantId: string;
  refreshTrigger?: number;
  onCreateNew?: () => void;
  onEdit?: (workflowId: string) => void;
}

export function WorkflowList({ tenantId, refreshTrigger, onCreateNew, onEdit }: WorkflowListProps) {
  const [workflows, setWorkflows] = useState<WorkflowSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);

  const loadData = async () => {
    setLoading(true);
    setErrorMsg(null);
    try {
      setWorkflows(await fetchWorkflows(tenantId));
    } catch (err) {
      setErrorMsg(err instanceof ApiError ? err.message : "워크플로우 목록을 불러오지 못했습니다.");
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadData();
  }, [tenantId, refreshTrigger]);

  const handleToggle = async (wf: WorkflowSummary) => {
    setBusyId(wf.id);
    setErrorMsg(null);
    try {
      await toggleWorkflow(wf.id, wf.activeVersion == null);
      await loadData();
    } catch (err) {
      setErrorMsg(err instanceof ApiError ? err.message : "상태 전환에 실패했습니다.");
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (id: string) => {
    setBusyId(id);
    setErrorMsg(null);
    try {
      await deleteWorkflow(id);
      setConfirmDeleteId(null);
      await loadData();
    } catch (err) {
      setErrorMsg(err instanceof ApiError ? err.message : "워크플로우 삭제에 실패했습니다.");
    } finally {
      setBusyId(null);
    }
  };

  const activeCount = workflows.filter((w) => w.activeVersion != null).length;

  return (
    <Card className="border border-border bg-card">
      <CardHeader>
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <CardTitle className="text-base font-semibold text-foreground flex items-center gap-2">
              <span>등록된 연동 규칙 목록</span>
              <Badge variant="outline" className="score text-[10px]">
                활성 {activeCount} / {MAX_ACTIVE_WORKFLOWS}
              </Badge>
            </CardTitle>
            <CardDescription className="text-xs text-muted-foreground mt-0.5">
              마인크래프트와 디스코드를 연결하는 실시간 자동화 규칙 목록입니다.
            </CardDescription>
          </div>
          <Button type="button" variant="outline" size="sm" onClick={loadData} disabled={loading} className="h-8 text-xs">
            새로고침
          </Button>
        </div>
      </CardHeader>
      <CardContent className="space-y-3">
        {errorMsg && (
          <div role="alert" className="flex items-center gap-2 rounded border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
            <AlertTriangle className="w-3.5 h-3.5 shrink-0" />
            <span>{errorMsg}</span>
          </div>
        )}

        {loading ? (
          <div className="p-8 text-center text-muted-foreground text-xs">워크플로우 목록을 불러오는 중...</div>
        ) : workflows.length === 0 ? (
          <div className="p-10 text-center border border-dashed border-border rounded bg-surface space-y-3">
            <p className="text-sm font-medium text-foreground">등록된 연동 규칙이 없습니다.</p>
            <p className="text-xs text-muted-foreground">원클릭 스타터 팩으로 출석·레벨 축하·알림 규칙을 바로 켜 보세요.</p>
            {onCreateNew && (
              <Button type="button" size="sm" onClick={onCreateNew} className="hidden lg:inline-flex h-8 text-xs mt-2">
                새 연동 규칙 만들기
              </Button>
            )}
            <p className="lg:hidden text-[11px] text-muted-foreground pt-1">
              규칙 만들기와 수정은 PC 화면에서 지원합니다. 모바일에서는 규칙 확인과 켜기/끄기만 가능합니다.
            </p>
          </div>
        ) : (
          <div className="space-y-2.5">
            {workflows.map((wf) => {
              const isActive = wf.activeVersion != null;
              const isBusy = busyId === wf.id;
              return (
                <div
                  key={wf.id}
                  className="p-4 rounded border border-border bg-surface flex flex-col md:flex-row md:items-center justify-between gap-3"
                >
                  <div className="space-y-1 min-w-0">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="font-semibold text-sm text-foreground">{wf.name}</span>
                      <Badge
                        variant={isActive ? "success" : "secondary"}
                        title={isActive ? `버전 v${wf.activeVersion}` : undefined}
                        className="text-[10px]"
                      >
                        {isActive ? "실행 중" : "꺼짐"}
                      </Badge>
                    </div>
                    {wf.description && <p className="text-xs text-muted-foreground">{wf.description}</p>}
                    <div className="flex items-center gap-4 text-[11px] text-muted-foreground font-mono pt-0.5">
                      <span>{wf.id}</span>
                      <span className="flex items-center gap-1">
                        <Clock className="w-3 h-3" /> {new Date(wf.updatedAt).toLocaleDateString("ko-KR")}
                      </span>
                    </div>
                  </div>

                  <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={isBusy}
                      onClick={() => handleToggle(wf)}
                      className="h-8 text-xs gap-1"
                    >
                      <Power className={`w-3.5 h-3.5 ${isActive ? "text-success" : "text-muted-foreground"}`} />
                      {isActive ? "끄기" : "켜기"}
                    </Button>
                    {onEdit && (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={isBusy}
                        onClick={() => onEdit(wf.id)}
                        className="hidden lg:inline-flex h-8 text-xs gap-1"
                      >
                        <Pencil className="w-3.5 h-3.5" />
                        수정
                      </Button>
                    )}
                    {confirmDeleteId === wf.id ? (
                      <>
                        <Button
                          type="button"
                          size="sm"
                          variant="destructive"
                          disabled={isBusy}
                          onClick={() => handleDelete(wf.id)}
                          className="h-8 text-xs"
                        >
                          삭제 확인
                        </Button>
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => setConfirmDeleteId(null)}
                          className="h-8 text-xs"
                        >
                          취소
                        </Button>
                      </>
                    ) : (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={isBusy}
                        onClick={() => setConfirmDeleteId(wf.id)}
                        className="hidden lg:inline-flex h-8 text-xs gap-1 text-destructive border-destructive/30 hover:bg-destructive/10"
                      >
                        <Trash2 className="w-3.5 h-3.5" />
                        삭제
                      </Button>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </CardContent>
    </Card>
  );
}
