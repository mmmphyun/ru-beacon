"use client";

import React, { useState, useEffect } from "react";
import Link from "next/link";
import { WorkflowStudio } from "@/components/workflow/WorkflowStudio";
import { WorkflowList } from "@/components/workflow/WorkflowList";
import { OnboardingView } from "@/components/onboarding/OnboardingView";
import { AuditLogTable } from "@/components/audit/AuditLogTable";
import { ServerSettingsPanel } from "@/components/settings/ServerSettingsPanel";
import { FeedbackModal } from "@/components/feedback/FeedbackModal";
import { trackFunnelStage } from "@/lib/funnel";
import { ApiError, fetchUserProfile, devMockLogin, getDiscordLoginUrl, logoutUser } from "@/lib/api";
import { UserProfile } from "@/types/workflow";
import { AppHeader } from "@/components/layout/AppHeader";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { RuBeaconLogo } from "@/components/brand/RuBeaconLogo";
import {
  AlertTriangle,
  Layers,
  Settings,
  Shield,
  PlusCircle,
  ListFilter,
  LogOut,
  ShieldAlert,
  Sliders,
} from "lucide-react";

export default function TenantConsolePage() {
  const [activeTab, setActiveTab] = useState<"onboarding" | "workflow" | "settings" | "audit">("workflow");
  const [workflowSubView, setWorkflowSubView] = useState<"list" | "studio">("list");
  const [editingWorkflowId, setEditingWorkflowId] = useState<string | null>(null);
  const [user, setUser] = useState<UserProfile | null>(null);
  const [loadingUser, setLoadingUser] = useState(true);
  const [sessionError, setSessionError] = useState<string | null>(null);
  const [refreshTrigger, setRefreshTrigger] = useState(0);

  const loadSession = async () => {
    setLoadingUser(true);
    setSessionError(null);
    try {
      const profile = await fetchUserProfile();
      setUser(profile);
      if (profile) {
        trackFunnelStage("LOGIN_SUCCESS", { tenantId: profile.tenants[0]?.tenantId ?? null });
        if (profile.tenants.length === 0) {
          setActiveTab("onboarding");
        }
      }
    } catch (err) {
      setSessionError(err instanceof ApiError ? err.message : "세션 확인 중 오류가 발생했습니다.");
      setUser(null);
    } finally {
      setLoadingUser(false);
    }
  };

  useEffect(() => {
    loadSession();
  }, []);

  const handleDevRoleSwitch = async (role: "OWNER" | "ADMIN") => {
    await devMockLogin(
      role === "OWNER" ? "dev_owner_01" : "dev_admin_01",
      role === "OWNER" ? "GuildOwner" : "GuildAdmin",
      role
    );
    await loadSession();
  };

  const handleWorkflowSaved = () => {
    setRefreshTrigger((prev) => prev + 1);
    setEditingWorkflowId(null);
    setWorkflowSubView("list");
  };

  if (loadingUser) {
    return (
      <div className="min-h-screen flex flex-col bg-background text-foreground">
        <AppHeader maxWidth="7xl" />
        <main className="flex-1 flex items-center justify-center text-muted-foreground text-xs font-mono">
          세션 확인 중...
        </main>
      </div>
    );
  }

  if (sessionError) {
    return (
      <div className="min-h-screen flex flex-col bg-background text-foreground">
        <AppHeader maxWidth="7xl" />
        <main className="flex-1 flex items-center justify-center p-4">
          <div role="alert" className="w-full max-w-sm p-6 rounded border border-destructive/40 bg-card text-center space-y-4">
            <div className="flex justify-center">
              <AlertTriangle className="w-6 h-6 text-destructive" aria-hidden="true" />
            </div>
            <h1 className="text-base font-bold text-foreground">연결 오류</h1>
            <p className="text-xs text-muted-foreground">{sessionError}</p>
            <Button type="button" size="sm" onClick={loadSession} className="w-full text-xs">
              다시 시도
            </Button>
          </div>
        </main>
      </div>
    );
  }

  if (!user) {
    return (
      <div className="min-h-screen flex flex-col bg-background text-foreground">
        <AppHeader maxWidth="7xl" />
        <main className="flex-1 flex flex-col items-center justify-center p-4">
          <div className="w-full max-w-sm p-6 rounded border border-border bg-card text-center space-y-5">
            <div className="flex justify-center">
              <RuBeaconLogo size={42} decorative />
            </div>
            <div className="space-y-1.5">
              <h1 className="headline text-lg font-bold text-foreground tracking-tight">Ru-Beacon 관리자 콘솔</h1>
              <p className="text-xs text-muted-foreground leading-relaxed">
                마인크래프트 서버와 디스코드 연동 관리를 위해 Discord 계정으로 로그인해 주세요.
              </p>
            </div>
            <a
              href={getDiscordLoginUrl()}
              className="w-full inline-flex items-center justify-center bg-discord hover:bg-discord/90 text-white font-medium py-2.5 rounded transition-colors active:translate-y-px focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-card text-xs"
            >
              Discord로 로그인
            </a>
            <p className="text-[11px] text-muted-foreground">
              서버 소유자 또는 관리자 역할을 보유한 계정만 접근 가능합니다.
            </p>
          </div>
        </main>
      </div>
    );
  }

  const currentTenant = user.tenants[0] || {
    tenantId: "tenant_default",
    guildName: user.ownedGuilds?.[0]?.name || "새 마인크래프트 서버",
    role: "OWNER" as const,
  };

  const isOwner = currentTenant.role === "OWNER";

  return (
    <div className="min-h-screen flex flex-col bg-background text-foreground selection:bg-primary selection:text-primary-foreground">
      <AppHeader
        maxWidth="7xl"
        context={
          <>
            <span className="text-xs font-medium text-foreground truncate max-w-[140px] sm:max-w-none">
              {currentTenant.guildName}
            </span>
            <Badge
              variant="outline"
              className={`text-[10px] font-mono px-1.5 py-0 shrink-0 ${
                isOwner
                  ? "border-primary/40 bg-primary/10 text-primary font-semibold"
                  : "border-border text-muted-foreground"
              }`}
            >
              {currentTenant.role}
            </Badge>
          </>
        }
        actions={
          <>
            {/* 로컬 개발용 퀵 스위처: DEV_MOCK 활성화 시에만 노출 */}
            {process.env.NEXT_PUBLIC_DEV_MOCK === "true" && (
              <div className="hidden sm:flex items-center gap-1 rounded border border-border bg-card p-0.5 text-xs">
                <span className="text-[10px] font-mono text-muted-foreground px-2">DevMock:</span>
                <button
                  type="button"
                  onClick={() => handleDevRoleSwitch("OWNER")}
                  className={`px-2 py-0.5 rounded text-[11px] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                    isOwner ? "bg-primary text-primary-foreground font-medium" : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  OWNER
                </button>
                <button
                  type="button"
                  onClick={() => handleDevRoleSwitch("ADMIN")}
                  className={`px-2 py-0.5 rounded text-[11px] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                    !isOwner ? "bg-primary text-primary-foreground font-medium" : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  ADMIN
                </button>
              </div>
            )}

            {/* 유저 배지 및 로그아웃 */}
            <div className="flex items-center gap-1.5 text-xs text-muted-foreground">
              <span className="hidden sm:inline font-mono text-[11px] text-foreground">{user?.username || "Guest"}</span>
              <button
                type="button"
                onClick={async () => {
                  await logoutUser();
                  await loadSession();
                }}
                aria-label="로그아웃"
                title="로그아웃"
                className="text-muted-foreground hover:text-foreground p-1 rounded transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                <LogOut className="w-3.5 h-3.5" />
              </button>
            </div>

            {/* 슈퍼어드민인 경우 관제센터 바로가기 */}
            {user?.isPlatformSuperAdmin && (
              <Link href="/admin" className="rounded focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
                <Button variant="outline" size="sm" className="h-7 text-[11px] text-primary border-primary/30 hover:bg-primary/10 gap-1">
                  <ShieldAlert className="w-3 h-3 text-primary" />
                  <span className="hidden sm:inline">플랫폼 관제</span>
                </Button>
              </Link>
            )}
          </>
        }
      />

      {/* 대시보드 4대 탭 네비게이션: 모바일 가로 스크롤 안전 처리 */}
      <div className="border-b border-border/60 bg-muted/20">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 flex space-x-6 overflow-x-auto whitespace-nowrap">
          <button
            type="button"
            onClick={() => setActiveTab("workflow")}
            className={`py-3 px-1 border-b-2 font-medium text-xs sm:text-sm flex items-center gap-2 transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              activeTab === "workflow"
                ? "border-primary text-primary font-semibold"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            <Layers className="w-3.5 h-3.5" /> 이벤트 연동 규칙
          </button>
          <button
            type="button"
            onClick={() => setActiveTab("onboarding")}
            className={`py-3 px-1 border-b-2 font-medium text-xs sm:text-sm flex items-center gap-2 transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              activeTab === "onboarding"
                ? "border-primary text-primary font-semibold"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            <Settings className="w-3.5 h-3.5" /> 서버 연결 설정
          </button>
          <button
            type="button"
            onClick={() => setActiveTab("settings")}
            className={`py-3 px-1 border-b-2 font-medium text-xs sm:text-sm flex items-center gap-2 transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              activeTab === "settings"
                ? "border-primary text-primary font-semibold"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            <Sliders className="w-3.5 h-3.5" /> 채팅 · 2FA 설정
          </button>
          <button
            type="button"
            onClick={() => setActiveTab("audit")}
            className={`py-3 px-1 border-b-2 font-medium text-xs sm:text-sm flex items-center gap-2 transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              activeTab === "audit"
                ? "border-primary text-primary font-semibold"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            <Shield className="w-3.5 h-3.5" /> 활동 감사 기록
          </button>
        </div>
      </div>

      {/* 메인 컨텐츠 영역 */}
      <main className="flex-1 max-w-7xl w-full mx-auto px-4 sm:px-6 py-6">
        {/* 탭 1: 워크플로우 자동화 (서브 세그먼트: 목록 <-> 스튜디오) */}
        {activeTab === "workflow" && (
          <div className="space-y-4">
            <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pb-2 border-b border-border/40">
              <div className="inline-flex rounded border border-border bg-muted/40 p-0.5 text-xs">
                <button
                  type="button"
                  onClick={() => {
                    setEditingWorkflowId(null);
                    setWorkflowSubView("list");
                  }}
                  className={`px-3 py-1.5 rounded transition-all font-medium flex items-center gap-1.5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                    workflowSubView === "list"
                      ? "bg-card text-foreground font-semibold border border-border/60"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  <ListFilter className="w-3.5 h-3.5" /> 연동 규칙 목록
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setEditingWorkflowId(null);
                    setWorkflowSubView("studio");
                  }}
                  className={`px-3 py-1.5 rounded transition-all font-medium flex items-center gap-1.5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                    workflowSubView === "studio"
                      ? "bg-card text-foreground font-semibold border border-border/60"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  <PlusCircle className="w-3.5 h-3.5 text-primary" /> 노드 그래프 스튜디오
                </button>
              </div>

              {workflowSubView === "list" && (
                <Button
                  size="sm"
                  onClick={() => {
                    setEditingWorkflowId(null);
                    setWorkflowSubView("studio");
                  }}
                  className="hidden lg:inline-flex h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground font-medium gap-1 self-start sm:self-auto"
                >
                  <PlusCircle className="w-3.5 h-3.5" />
                  새 연동 규칙 만들기
                </Button>
              )}
            </div>

            {workflowSubView === "list" ? (
              <WorkflowList
                tenantId={currentTenant.tenantId}
                refreshTrigger={refreshTrigger}
                onCreateNew={() => {
                  setEditingWorkflowId(null);
                  setWorkflowSubView("studio");
                }}
                onEdit={(id) => {
                  setEditingWorkflowId(id);
                  setWorkflowSubView("studio");
                }}
              />
            ) : (
              <WorkflowStudio
                tenantId={currentTenant.tenantId}
                editingWorkflowId={editingWorkflowId}
                onWorkflowSaved={handleWorkflowSaved}
                onCancel={() => {
                  setEditingWorkflowId(null);
                  setWorkflowSubView("list");
                }}
              />
            )}
          </div>
        )}

        {/* 탭 2: 개요 & 온보딩 (OWNER 가드) */}
        {activeTab === "onboarding" && (
          <div className="space-y-4">
            {!isOwner && (
              <div className="p-3 rounded border border-warning/40 bg-warning/10 text-warning text-xs flex items-center gap-2">
                <ShieldAlert className="w-4 h-4 text-warning shrink-0" />
                <span>
                  현재 관리자(ADMIN) 권한으로 확인 중입니다. 서버 연결 키 발급 및 기본 설정 변경은 서버 소유자(OWNER)만 가능합니다.
                </span>
              </div>
            )}
            <OnboardingView
              tenantId={currentTenant.tenantId}
              isOwner={isOwner}
              ownedGuilds={user.ownedGuilds}
              onComplete={() => setActiveTab("workflow")}
            />
          </div>
        )}

        {/* 탭 3: 채팅 릴레이 & 관리자 2FA Monitor 설정 */}
        {activeTab === "settings" && (
          <ServerSettingsPanel tenantId={currentTenant.tenantId} isOwner={isOwner} />
        )}

        {/* 탭 4: 테넌트 비즈니스 감사 로그 */}
        {activeTab === "audit" && (
          <AuditLogTable
            tenantId={currentTenant.tenantId}
            title={`${currentTenant.guildName} 활동 감사 이력`}
            description="서버에서 수행된 규칙 적용, 연결 키 발급, 인게임 명령어 실행 등 모든 활동 이력입니다."
          />
        )}
      </main>

      <FeedbackModal tenantId={currentTenant.tenantId} />
    </div>
  );
}
