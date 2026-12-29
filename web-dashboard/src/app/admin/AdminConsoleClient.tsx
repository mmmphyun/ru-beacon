"use client";

import React, { useState, useEffect } from "react";
import Link from "next/link";
import type { FunnelStage, FunnelSummaryResponse } from "@/types/workflow";
import { ApiError, fetchAdminFunnel, lockAdminSession, unlockAdminSession } from "@/lib/api";
import { AuditLogTable } from "@/components/audit/AuditLogTable";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Badge } from "@/components/ui/badge";
import { AppHeader } from "@/components/layout/AppHeader";
import { Card, CardHeader, CardTitle, CardDescription, CardContent } from "@/components/ui/card";
import {
  ShieldAlert,
  KeyRound,
  Activity,
  Lock,
  Unlock,
  RefreshCw,
  AlertTriangle,
} from "lucide-react";

const FUNNEL_STAGE_LABELS: Record<FunnelStage, string> = {
  LANDING_VIEW: "1. 랜딩 방문",
  DEMO_INTERACT: "2. 데모 체험",
  LOGIN_SUCCESS: "3. 로그인 성공",
  ONBOARDING_COMPLETE: "4. 온보딩 완료",
  FIRST_HEARTBEAT: "5. 첫 하트비트 수신",
  FIRST_WORKFLOW_ACTIVE: "6. 첫 규칙 활성화",
};

export function AdminConsoleClient({
  initialAdminVerified = false,
}: {
  initialAdminVerified?: boolean;
}) {
  const [activeTab, setActiveTab] = useState<"audit" | "funnel">("audit");
  const [inputSecret, setInputSecret] = useState<string>("");
  const [isUnlocked, setIsUnlocked] = useState(initialAdminVerified);
  const [errorMsg, setErrorMsg] = useState("");

  const [funnelDays, setFunnelDays] = useState<number>(30);
  const [funnelData, setFunnelData] = useState<FunnelSummaryResponse | null>(null);
  const [funnelLoading, setFunnelLoading] = useState(false);
  const [funnelError, setFunnelError] = useState<string | null>(null);

  const loadFunnel = async (days: number) => {
    setFunnelLoading(true);
    setFunnelError(null);
    try {
      const res = await fetchAdminFunnel(days);
      setFunnelData(res);
    } catch (err) {
      if (err instanceof ApiError && (err.status === 401 || err.status === 403)) {
        const authMsg = "2차 관리자 시크릿 인증이 유효하지 않습니다. 다시 잠금 해제해 주세요.";
        setFunnelError(authMsg);
        setErrorMsg(authMsg);
        setIsUnlocked(false);
      } else {
        setFunnelError(err instanceof ApiError ? err.message : "퍼널 집계 데이터를 불러오지 못했습니다.");
      }
      setFunnelData(null);
    } finally {
      setFunnelLoading(false);
    }
  };

  useEffect(() => {
    if (isUnlocked && activeTab === "funnel") {
      loadFunnel(funnelDays);
    }
  }, [isUnlocked, activeTab, funnelDays]);

  const handleUnlock = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = inputSecret.trim();
    if (!trimmed) {
      setErrorMsg("마스터 시크릿을 입력해주세요.");
      return;
    }

    try {
      await unlockAdminSession(trimmed);
      setInputSecret("");
      setIsUnlocked(true);
      setErrorMsg("");
    } catch (err) {
      setErrorMsg(
        err instanceof ApiError ? err.message : "2차 관리자 인증에 실패했습니다."
      );
    }
  };

  const handleLock = async () => {
    try {
      await lockAdminSession();
    } catch {
      // 서버 세션 만료 시에도 클라이언트 UI는 즉시 잠금 처리
    }
    setIsUnlocked(false);
    setFunnelData(null);
  };

  const maxUnique = Math.max(
    1,
    ...(funnelData?.stages.map((s) => s.uniqueSessions) ?? [1])
  );

  return (
    <div className="min-h-screen flex flex-col bg-background text-foreground selection:bg-primary selection:text-primary-foreground">
      <AppHeader
        maxWidth="7xl"
        brandLabel="Ru-Beacon Control Center"
        context={
          <Badge
            variant="outline"
            className="border-destructive/40 bg-destructive/10 text-destructive text-[10px] font-mono px-2 gap-1.5 shrink-0"
          >
            <span aria-hidden="true" className="w-1.5 h-1.5 rounded-full bg-destructive animate-pulse" />
            <ShieldAlert className="w-3 h-3" aria-hidden="true" />
            <span>PLATFORM SUPER ADMIN</span>
          </Badge>
        }
        actions={
          <>
            {isUnlocked ? (
              <Button
                variant="outline"
                size="sm"
                onClick={handleLock}
                className="h-7 text-xs border-border text-muted-foreground hover:text-foreground gap-1.5"
              >
                <Unlock className="w-3 h-3 text-success" />
                <span className="hidden sm:inline">2차 잠금 해제됨 (잠그기)</span>
              </Button>
            ) : (
              <span className="text-[11px] font-mono text-warning flex items-center gap-1">
                <Lock className="w-3 h-3" />
                <span className="hidden sm:inline">2차 인증 필요</span>
              </span>
            )}
            <Link href="/app" className="rounded focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
              <Button variant="outline" size="sm" className="h-7 text-xs gap-1 border-border">
                고객 콘솔로 전환
              </Button>
            </Link>
          </>
        }
      />

      <div className="border-b border-border/60 bg-muted/20">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 flex space-x-6 overflow-x-auto whitespace-nowrap">
          <button
            type="button"
            onClick={() => setActiveTab("audit")}
            className={`py-3 px-1 border-b-2 font-medium text-xs flex items-center gap-2 transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              activeTab === "audit"
                ? "border-primary text-primary font-semibold"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            <ShieldAlert className="w-3.5 h-3.5" /> 전체 테넌트 감사 로그
          </button>
          <button
            type="button"
            onClick={() => setActiveTab("funnel")}
            className={`py-3 px-1 border-b-2 font-medium text-xs flex items-center gap-2 transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              activeTab === "funnel"
                ? "border-primary text-primary font-semibold"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            <Activity className="w-3.5 h-3.5" /> 유저 퍼널 집계
          </button>
        </div>
      </div>

      <main className="flex-1 max-w-7xl w-full mx-auto px-4 sm:px-6 py-6">
        {!isUnlocked ? (
          <div className="max-w-md mx-auto my-12">
            <Card className="border border-border/60 bg-card/80 backdrop-blur">
              <CardHeader className="text-center pb-3">
                <div className="mx-auto w-10 h-10 rounded-full bg-destructive/10 border border-destructive/30 flex items-center justify-center text-destructive mb-2">
                  <KeyRound className="w-5 h-5" />
                </div>
                <CardTitle className="text-base font-semibold">2차 마스터 시크릿 인증</CardTitle>
                <CardDescription className="text-xs text-muted-foreground">
                  운영자용 2차 인증키를 입력하세요.
                </CardDescription>
              </CardHeader>
              <CardContent>
                <form onSubmit={handleUnlock} className="space-y-3">
                  <div>
                    <label htmlFor="admin-secret-input" className="sr-only">
                      2차 마스터 시크릿
                    </label>
                    <Input
                      id="admin-secret-input"
                      type="password"
                      placeholder="2차 인증키 입력..."
                      value={inputSecret}
                      onChange={(e) => setInputSecret(e.target.value)}
                      className="text-xs font-mono h-9 bg-background"
                      autoFocus
                    />
                    {errorMsg && <p role="alert" className="text-[11px] text-destructive mt-1">{errorMsg}</p>}
                  </div>
                  <Button type="submit" className="w-full text-xs h-9 bg-primary hover:bg-primary/90 text-primary-foreground font-medium">
                    2차 인증 및 잠금 해제
                  </Button>
                </form>
              </CardContent>
            </Card>
          </div>
        ) : activeTab === "audit" ? (
          <AuditLogTable
            onAuthError={() => {
              void handleLock();
              setErrorMsg("2차 인증키가 올바르지 않거나 만료되었습니다.");
            }}
            title="플랫폼 전수 비즈니스 감사 로그"
            description="모든 테넌트의 워크플로우 배포, 토큰 발급, 이상 징후를 추적하는 플랫폼 전역 감사 스트림입니다."
          />
        ) : (
          <Card className="border border-border bg-card">
            <CardHeader className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
              <div>
                <CardTitle className="text-base font-semibold flex items-center gap-2">
                  <Activity className="w-4 h-4 text-primary" />
                  공개 베타 6단계 유저 퍼널 집계
                </CardTitle>
                <CardDescription className="text-xs text-muted-foreground mt-0.5">
                  비식별 세션 기준 6단계 전환율 집계입니다.
                </CardDescription>
              </div>
              <div className="flex items-center gap-2">
                <label htmlFor="funnel-days" className="sr-only">집계 기간</label>
                <select
                  id="funnel-days"
                  aria-label="집계 기간"
                  value={funnelDays}
                  onChange={(e) => setFunnelDays(Number(e.target.value))}
                  className="h-8 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring"
                >
                  <option value={7}>최근 7일</option>
                  <option value={14}>최근 14일</option>
                  <option value={30}>최근 30일</option>
                  <option value={90}>최근 90일</option>
                </select>
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  onClick={() => loadFunnel(funnelDays)}
                  disabled={funnelLoading}
                  className="h-8 text-xs gap-1.5"
                >
                  <RefreshCw className={`w-3.5 h-3.5 ${funnelLoading ? "animate-spin" : ""}`} />
                  새로고침
                </Button>
              </div>
            </CardHeader>
            <CardContent className="space-y-4">
              {funnelError && (
                <div role="alert" className="flex items-center gap-2 rounded border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
                  <AlertTriangle className="w-3.5 h-3.5 shrink-0" />
                  <span>{funnelError}</span>
                </div>
              )}

              {funnelLoading ? (
                <div className="py-10 text-center text-xs text-muted-foreground font-mono">
                  퍼널 데이터를 집계하는 중...
                </div>
              ) : funnelData && funnelData.stages.length > 0 ? (
                <div className="space-y-3">
                  {funnelData.stages.map((metric) => {
                    const widthPct = Math.round((metric.uniqueSessions / maxUnique) * 100);
                    return (
                      <div key={metric.stage} className="rounded border border-border bg-surface p-3.5 space-y-2">
                        <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                          <span className="font-semibold text-foreground">
                            {FUNNEL_STAGE_LABELS[metric.stage] || metric.stage}
                          </span>
                          <div className="flex items-center gap-4 score text-[11px] text-muted-foreground">
                            <span>고유 세션 {metric.uniqueSessions}</span>
                            <span>전체 이벤트 {metric.totalEvents}</span>
                            <span className="text-primary font-semibold">{metric.conversionRate}%</span>
                          </div>
                        </div>
                        <div className="h-2 w-full rounded bg-background overflow-hidden border border-border/60">
                          <div
                            className="h-full bg-primary transition-all"
                            style={{ width: `${Math.max(0, Math.min(100, widthPct))}%` }}
                          />
                        </div>
                      </div>
                    );
                  })}
                </div>
              ) : (
                !funnelError && (
                  <div className="py-10 text-center text-xs text-muted-foreground border border-dashed border-border rounded">
                    집계된 퍼널 이벤트가 없습니다.
                  </div>
                )
              )}
            </CardContent>
          </Card>
        )}
      </main>
    </div>
  );
}
