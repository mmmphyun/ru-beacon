"use client";

import React, { useState } from "react";
import { trackFunnelStage } from "@/lib/funnel";
import { Button } from "@/components/ui/button";
import { SafetyBeaconCanvas, type SafetySceneId } from "@/components/landing/SafetyBeaconCanvas";
import { Check, ShieldAlert, ShieldCheck, Zap, RotateCcw } from "lucide-react";

const BURST_COUNT = 3;

const PROOF_TABS: Array<{ id: SafetySceneId; label: string; principle: string; prompt: string }> = [
  {
    id: "command",
    label: "위험 명령 차단",
    principle: "플러그인이 내 서버 안에서 op·stop·restart 같은 위험 명령을 무조건 먼저 막습니다.",
    prompt: "디스코드에서 위험 명령이 들어왔을 때 두 상태를 비교해 보세요.",
  },
  {
    id: "duplicate",
    label: "출석 연타 방어",
    principle: "같은 사람이 버튼을 순식간에 여러 번 눌러도 첫 1회만 예약하고 나머지는 즉시 돌려보냅니다.",
    prompt: "보상 버튼을 3번 연달아 눌렀을 때 지급 결과를 비교해 보세요.",
  },
  {
    id: "lag",
    label: "서버 렉 격리",
    principle: "디스코드 알림과 채팅 처리를 게임 월드와 다른 통로로 분리해 플레이 화면을 지킵니다.",
    prompt: "채팅이 한꺼번에 쏟아질 때 게임 서버 상태를 비교해 보세요.",
  },
];

function buildStageMeta(tab: SafetySceneId, protectedMode: boolean, cmd: "op" | "stop", burstCount: number) {
  if (tab === "command") {
    return {
      labels: [
        `Discord 입력: /${cmd}`,
        protectedMode ? "플러그인 방벽 · 잠김" : "방벽 없음 · 열림",
        protectedMode ? "내 서버 · 정상" : "내 서버 · 위험 명령 실행",
      ],
      consoleLine: protectedMode
        ? `[RuBeacon] 차단됨 — 위험 명령(/${cmd}) 실행을 플러그인이 거절했습니다`
        : `[Server] 경고 — 검증 없이 /${cmd} 명령이 서버 콘솔에서 실행되었습니다`,
      stamp: protectedMode ? "원천 차단 · 서버 정상 가동" : "콘솔 장악 · 서버 종료 위험",
      detail: protectedMode
        ? `/${cmd} 명령을 내 서버 플러그인 관문에서 즉시 거절했습니다.`
        : `권한 확인이 빠져 /${cmd} 명령이 서버 콘솔로 그대로 실행됩니다.`,
    };
  }
  if (tab === "duplicate") {
    return {
      labels: [
        `출석 버튼 ${burstCount}연타 (+0.1초)`,
        protectedMode ? "1인 1회 잠금 링" : "잠금 없음",
        protectedMode ? "지급: 다이아 3개 (1회)" : "지급: 다이아 9개 (3회)",
      ],
      consoleLine: protectedMode
        ? "[RuBeacon] 1회만 지급 — 같은 유저의 중복 출석 요청 2건을 즉시 거절했습니다"
        : "[Server] 중복 지급 — 출석 보상 다이아몬드 3개가 3번 연속 지급되었습니다",
      stamp: protectedMode ? "1인 1회만 정확 지급" : "3회 중복 지급 · 서버 경제 붕괴",
      detail: protectedMode
        ? `버튼 ${burstCount}연타 중 첫 요청 1건만 다이아몬드 3개를 지급하고 나머지는 차단했습니다.`
        : `동시 요청 ${burstCount}건이 모두 통과해 다이아몬드 9개가 중복 지급됩니다.`,
    };
  }
  return {
    labels: [
      "채팅 폭주 · 동시 유입",
      protectedMode ? "외곽 통신 링 분리" : "게임 코어와 충돌",
      protectedMode ? "내 서버 · 20.0 TPS" : "내 서버 · 9.4 TPS (렉)",
    ],
    consoleLine: protectedMode
      ? "[RuBeacon] 20.0 TPS 유지 — 채팅 처리를 분리해 게임 월드가 흔들리지 않습니다"
      : "[Server] 과부하 경고 — 처리가 밀려 9.4 TPS로 떨어졌습니다 (블록 씹힘 발생)",
    stamp: protectedMode ? "게임 화면 쾌적 유지" : "서버 렉 · 블록 씹힘 발생",
    detail: protectedMode
      ? "채팅 50건이 동시에 몰려도 전용 통로에서 처리해 게임 월드는 흔들리지 않습니다."
      : "디스코드 통신과 게임 처리가 한 줄에 뒤섞여 모든 플레이어가 렉을 겪습니다.",
  };
}

export function SafetyProofLab() {
  const [activeTab, setActiveTab] = useState<SafetySceneId>("command");
  const [protectedMode, setProtectedMode] = useState(true);
  const [cmd, setCmd] = useState<"op" | "stop">("op");
  const [actionSeq, setActionSeq] = useState(0);

  const tabMeta = PROOF_TABS.find((t) => t.id === activeTab) || PROOF_TABS[0];
  const stage = buildStageMeta(activeTab, protectedMode, cmd, BURST_COUNT);

  const replay = () => setActionSeq((s) => s + 1);

  const handleSelectTab = (id: SafetySceneId) => {
    setActiveTab(id);
    replay();
    trackFunnelStage("DEMO_INTERACT", { metadata: { safetyTab: id } });
  };

  const handleToggleMode = (nextProtected: boolean) => {
    setProtectedMode(nextProtected);
    replay();
  };

  const handleTabKeyDown = (e: React.KeyboardEvent<HTMLButtonElement>, currentIdx: number) => {
    let nextIdx: number | null = null;
    if (e.key === "ArrowRight") nextIdx = (currentIdx + 1) % PROOF_TABS.length;
    else if (e.key === "ArrowLeft") nextIdx = (currentIdx - 1 + PROOF_TABS.length) % PROOF_TABS.length;
    else if (e.key === "Home") nextIdx = 0;
    else if (e.key === "End") nextIdx = PROOF_TABS.length - 1;
    if (nextIdx === null) return;
    e.preventDefault();
    const next = PROOF_TABS[nextIdx];
    handleSelectTab(next.id);
    document.getElementById(`safety-tab-${next.id}`)?.focus();
  };

  return (
    <div className="grid grid-cols-1 lg:grid-cols-12 gap-8 lg:gap-12 items-start">
      <div className="lg:col-span-4 space-y-4">
        <h2 className="headline text-2xl sm:text-3xl font-bold tracking-tight leading-tight">
          말로만 안전하다고 하지 않습니다
        </h2>
        <p className="text-sm text-muted-foreground leading-relaxed">
          직접 위험한 상황을 눌러 보고, Ru-Beacon이 서버를 어떻게 지키는지 눈으로 확인하세요.
        </p>
        <div className="pt-2 border-t border-border space-y-1.5">
          <div className="text-xs font-semibold text-foreground">{tabMeta.label}</div>
          <p className="text-xs text-muted-foreground leading-relaxed">{tabMeta.principle}</p>
        </div>
      </div>

      <div className="lg:col-span-8 space-y-5">
        <div
          role="tablist"
          aria-label="안전성 시연 항목"
          className="flex items-center gap-5 border-b border-border overflow-x-auto overflow-y-hidden whitespace-nowrap"
        >
          {PROOF_TABS.map((tab, idx) => {
            const active = tab.id === activeTab;
            return (
              <button
                key={tab.id}
                id={`safety-tab-${tab.id}`}
                type="button"
                role="tab"
                aria-selected={active}
                aria-controls="safety-tabpanel"
                tabIndex={active ? 0 : -1}
                onClick={() => handleSelectTab(tab.id)}
                onKeyDown={(e) => handleTabKeyDown(e, idx)}
                className={`pb-3 -mb-px border-b-2 text-xs sm:text-sm font-semibold transition-colors shrink-0 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
                  active ? "border-primary text-foreground" : "border-transparent text-muted-foreground hover:text-foreground"
                }`}
              >
                {tab.label}
              </button>
            );
          })}
        </div>

        <div id="safety-tabpanel" role="tabpanel" aria-labelledby={`safety-tab-${activeTab}`} className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="inline-flex rounded bg-surface p-1 gap-1" role="group" aria-label="보호 상태 전환">
              <button
                type="button"
                aria-pressed={!protectedMode}
                onClick={() => handleToggleMode(false)}
                className={`px-3 py-1.5 rounded text-xs font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                  !protectedMode
                    ? "border border-destructive bg-background text-destructive"
                    : "border border-transparent text-muted-foreground hover:text-foreground"
                }`}
              >
                기존 방식 (위험)
              </button>
              <button
                type="button"
                aria-pressed={protectedMode}
                onClick={() => handleToggleMode(true)}
                className={`px-3 py-1.5 rounded text-xs font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                  protectedMode ? "bg-success text-success-foreground" : "text-muted-foreground hover:text-foreground"
                }`}
              >
                Ru-Beacon 보호
              </button>
            </div>

            {activeTab === "command" && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => {
                  setCmd((c) => (c === "op" ? "stop" : "op"));
                  replay();
                }}
                className="h-8 text-xs gap-1.5"
              >
                <RotateCcw className="w-3.5 h-3.5" aria-hidden="true" />
                {cmd === "op" ? "/stop 명령 보내기" : "/op 명령 보내기"}
              </Button>
            )}
            {activeTab === "duplicate" && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={replay}
                className="h-8 text-xs gap-1.5"
              >
                <Zap className="w-3.5 h-3.5 text-primary" aria-hidden="true" />
                출석 버튼 3번 연타해 보기
              </Button>
            )}
            {activeTab === "lag" && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={replay}
                className="h-8 text-xs gap-1.5"
              >
                <Zap className="w-3.5 h-3.5 text-primary" aria-hidden="true" />
                채팅 50건 동시 폭주 테스트
              </Button>
            )}
          </div>

          <p className="text-xs text-muted-foreground">{tabMeta.prompt}</p>

          <div className="border-y border-border py-4 space-y-3">
            {/* 캔버스 상단 3열 앵커 라벨: 3D 기하학과 겹치지 않도록 분리 배치 */}
            <div className="grid grid-cols-1 sm:grid-cols-3 gap-2 text-xs font-mono">
              <span className="text-muted-foreground sm:text-left">{stage.labels[0]}</span>
              <span className={`font-semibold sm:text-center ${protectedMode ? "text-success" : "text-destructive"}`}>
                {stage.labels[1]}
              </span>
              <span className={`font-semibold sm:text-right ${protectedMode ? "text-foreground" : "text-destructive"}`}>
                {stage.labels[2]}
              </span>
            </div>

            <SafetyBeaconCanvas
              scene={activeTab}
              protectedMode={protectedMode}
              actionSeq={actionSeq}
              commandLabel={cmd === "op" ? "/op" : "/stop"}
            />

            <div className="font-mono text-xs border-t border-border/70 pt-3 flex flex-wrap items-center justify-between gap-2">
              <span className={protectedMode ? "text-foreground" : "text-destructive"}>{stage.consoleLine}</span>
              <span className="text-[11px] text-muted-foreground shrink-0">동작 원리 시연 · 실측 수치 아님 · 드래그 회전</span>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-3 pt-1" role="status" aria-live="polite">
            <span
              className={`inline-flex items-center gap-1.5 rounded px-2.5 py-1 text-xs font-bold shrink-0 ${
                protectedMode
                  ? "bg-success text-success-foreground"
                  : "border border-destructive bg-background text-destructive"
              }`}
            >
              {protectedMode ? <ShieldCheck className="w-3.5 h-3.5" aria-hidden="true" /> : <ShieldAlert className="w-3.5 h-3.5" aria-hidden="true" />}
              {stage.stamp}
            </span>
            <p className="text-xs text-foreground leading-relaxed flex-1 min-w-[200px]">{stage.detail}</p>
            {protectedMode && (
              <span className="hidden sm:inline-flex items-center gap-1 text-[11px] font-medium text-success shrink-0">
                <Check className="w-3.5 h-3.5" aria-hidden="true" />
                기본 적용됨
              </span>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
