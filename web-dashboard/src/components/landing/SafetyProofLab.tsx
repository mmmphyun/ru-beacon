"use client";

import React, { useState } from "react";
import { trackFunnelStage } from "@/lib/funnel";
import { Button } from "@/components/ui/button";
import { Check, ShieldAlert, ShieldCheck, Zap, RotateCcw } from "lucide-react";

type ProofTabId = "command" | "duplicate" | "lag";

const PROOF_TABS: Array<{ id: ProofTabId; label: string; principle: string; prompt: string }> = [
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

function CommandGateSvg({ protectedMode, cmd }: { protectedMode: boolean; cmd: "op" | "stop" }) {
  const accent = protectedMode ? "hsl(var(--success))" : "hsl(var(--destructive))";
  const labelCmd = cmd === "op" ? "/op hacker" : "/stop";
  return (
    <svg
      viewBox="0 0 640 200"
      role="img"
      aria-label={protectedMode ? `${labelCmd} 명령이 보안 관문에서 차단된 도식` : `${labelCmd} 명령이 서버 콘솔로 통과한 도식`}
      className="w-full h-auto block"
    >
      <rect x="24" y="64" width="144" height="72" rx="4" fill="hsl(var(--card))" stroke="hsl(var(--border))" />
      <text x="96" y="92" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="13" fontWeight="500">디스코드 입력</text>
      <text x="96" y="118" textAnchor="middle" fill="hsl(var(--destructive))" fontSize="16" fontWeight="700" fontFamily="monospace">{labelCmd}</text>

      <rect x="472" y="64" width="144" height="72" rx="4" fill="hsl(var(--card))" stroke={protectedMode ? "hsl(var(--success) / 0.55)" : "hsl(var(--destructive) / 0.7)"} />
      <text x="544" y="92" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="13" fontWeight="500">내 서버 콘솔</text>
      <text x="544" y="118" textAnchor="middle" fill={accent} fontSize="15" fontWeight="700">{protectedMode ? "정상 가동" : "위험 명령 실행"}</text>

      <text x="320" y="34" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="13" fontWeight="600">{protectedMode ? "보호 관문 · 잠김" : "보호 없음 · 열림"}</text>
      <rect x="268" y="46" width="104" height="10" rx="2" fill="hsl(var(--surface))" stroke="hsl(var(--border))" />
      <rect x="268" y="144" width="104" height="10" rx="2" fill="hsl(var(--surface))" stroke="hsl(var(--border))" />

      {protectedMode ? (
        <>
          <rect x="312" y="56" width="16" height="88" rx="2" fill="hsl(var(--success))" fillOpacity="0.22" stroke="hsl(var(--success))" strokeWidth="2" />
          <line x1="168" y1="100" x2="306" y2="100" stroke="hsl(var(--destructive))" strokeWidth="3" strokeDasharray="8 6" className="beacon-trace" />
          <path d="M294 86 L306 100 L294 114" fill="none" stroke="hsl(var(--destructive))" strokeWidth="3" strokeLinecap="round" strokeLinejoin="round" />
          <text x="242" y="84" textAnchor="middle" fill="hsl(var(--destructive))" fontSize="13" fontWeight="700">차단</text>
          <line x1="334" y1="100" x2="472" y2="100" stroke="hsl(var(--success) / 0.35)" strokeWidth="2" strokeDasharray="4 6" />
        </>
      ) : (
        <>
          <rect x="315" y="56" width="10" height="16" rx="1" fill="hsl(var(--destructive))" />
          <rect x="315" y="128" width="10" height="16" rx="1" fill="hsl(var(--destructive))" />
          <line x1="168" y1="100" x2="466" y2="100" stroke={accent} strokeWidth="3" strokeDasharray="8 6" className="beacon-trace" />
          <path d="M454 90 L468 100 L454 110" fill="none" stroke={accent} strokeWidth="3" strokeLinecap="round" strokeLinejoin="round" />
          <text x="320" y="178" textAnchor="middle" fill="hsl(var(--destructive))" fontSize="13" fontWeight="700">검증 없이 그대로 통과</text>
        </>
      )}
    </svg>
  );
}

function DuplicateGuardSvg({ protectedMode, burstCount }: { protectedMode: boolean; burstCount: number }) {
  const lanes = [64, 100, 136];
  return (
    <svg
      viewBox="0 0 640 200"
      role="img"
      aria-label={protectedMode ? "3연타 중 첫 1회만 지급되고 나머지 2회가 차단된 도식" : "3연타가 모두 통과해 3회 중복 지급된 도식"}
      className="w-full h-auto block"
    >
      <rect x="24" y="48" width="140" height="104" rx="4" fill="hsl(var(--card))" stroke="hsl(var(--border))" />
      <text x="94" y="88" textAnchor="middle" fill="hsl(var(--foreground))" fontSize="14" fontWeight="700">버튼 {burstCount}연타</text>
      <text x="94" y="114" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="13">0.1초 간격 요청</text>

      <rect x="266" y="40" width="108" height="120" rx="4" fill="hsl(var(--surface))" stroke={protectedMode ? "hsl(var(--primary))" : "hsl(var(--border))"} strokeWidth={protectedMode ? "2" : "1"} />
      <text x="320" y="92" textAnchor="middle" fill="hsl(var(--foreground))" fontSize="13" fontWeight="700">{protectedMode ? "1인 1회" : "잠금 없음"}</text>
      <text x="320" y="114" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="12">{protectedMode ? "중복 차단" : "동시 통과"}</text>

      <rect x="472" y="48" width="144" height="104" rx="4" fill="hsl(var(--card))" stroke={protectedMode ? "hsl(var(--success) / 0.55)" : "hsl(var(--destructive) / 0.7)"} />
      <text x="544" y="86" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="13">아이템 지급 결과</text>
      <text x="544" y="118" textAnchor="middle" fill={protectedMode ? "hsl(var(--success))" : "hsl(var(--destructive))"} fontSize="16" fontWeight="700">
        {protectedMode ? "다이아 3개 (1회)" : "다이아 9개 (3회)"}
      </text>

      {lanes.map((y, idx) => {
        const passed = !protectedMode || idx === 0;
        const passColor = protectedMode ? "hsl(var(--success))" : "hsl(var(--destructive))";
        return (
          <g key={y}>
            <line x1="164" y1={y} x2="266" y2={y} stroke={passed ? passColor : "hsl(var(--muted-foreground))"} strokeWidth="2.5" strokeDasharray="7 5" className="beacon-trace" />
            {passed ? (
              <line x1="374" y1={y} x2="472" y2={y} stroke={passColor} strokeWidth="2.5" strokeDasharray="7 5" className="beacon-trace" />
            ) : (
              <>
                <line x1="252" y1={y - 7} x2="264" y2={y + 7} stroke="hsl(var(--destructive))" strokeWidth="2.5" />
                <line x1="264" y1={y - 7} x2="252" y2={y + 7} stroke="hsl(var(--destructive))" strokeWidth="2.5" />
                <text x="422" y={y + 4} textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="12">거절</text>
              </>
            )}
          </g>
        );
      })}
    </svg>
  );
}

function LagIsolationSvg({ protectedMode, burstTick }: { protectedMode: boolean; burstTick: number }) {
  return (
    <svg
      viewBox="0 0 640 200"
      role="img"
      aria-label={protectedMode ? "게임 처리와 디스코드 통신이 분리되어 렉이 없는 도식" : "한 통로에 뒤섞여 서버 렉이 발생하는 도식"}
      className="w-full h-auto block"
    >
      <text x="24" y="46" fill="hsl(var(--foreground))" fontSize="13" fontWeight="700">게임 월드 처리 (이동 · 전투 · 블록)</text>
      <rect x="24" y="58" width="592" height="40" rx="4" fill="hsl(var(--card))" stroke={protectedMode ? "hsl(var(--success) / 0.5)" : "hsl(var(--destructive) / 0.65)"} />
      {protectedMode ? (
        <>
          <line x1="44" y1="78" x2="596" y2="78" stroke="hsl(var(--success))" strokeWidth="3" strokeDasharray="10 10" className="beacon-trace" />
          <text x="596" y="46" textAnchor="end" fill="hsl(var(--success))" fontSize="13" fontWeight="700">쾌적 유지</text>
        </>
      ) : (
        <>
          <line x1="44" y1="78" x2="596" y2="78" stroke="hsl(var(--destructive))" strokeWidth="4" strokeDasharray="5 5" className="beacon-trace-slow" />
          {[140, 190, 240, 290, 340, 390, 440].map((x) => (
            <rect key={`${burstTick}-${x}`} x={x} y="67" width="24" height="22" rx="2" fill="hsl(var(--destructive))" fillOpacity="0.85" />
          ))}
          <text x="596" y="46" textAnchor="end" fill="hsl(var(--destructive))" fontSize="13" fontWeight="700">병목 · 렉 발생</text>
        </>
      )}

      <text x="24" y="132" fill={protectedMode ? "hsl(var(--foreground))" : "hsl(var(--muted-foreground))"} fontSize="13" fontWeight="700">
        {protectedMode ? "디스코드 통신 전담 통로 (분리 실행)" : "별도 통로 없음 (게임 줄에 끼어듦)"}
      </text>
      <rect x="24" y="144" width="592" height="40" rx="4" fill="hsl(var(--surface))" stroke={protectedMode ? "hsl(var(--primary) / 0.55)" : "hsl(var(--border))"} strokeDasharray={protectedMode ? undefined : "5 5"} />
      {protectedMode ? (
        <>
          {[80, 140, 200, 260, 320, 380, 440, 500].map((x) => (
            <rect key={`${burstTick}-${x}`} x={x} y="154" width="20" height="20" rx="2" fill="hsl(var(--primary))" fillOpacity="0.78" />
          ))}
          <text x="596" y="132" textAnchor="end" fill="hsl(var(--primary))" fontSize="13" fontWeight="600">채팅 50건 흡수</text>
        </>
      ) : (
        <text x="320" y="169" textAnchor="middle" fill="hsl(var(--muted-foreground))" fontSize="13">비어 있음 — 모든 요청이 위쪽 게임 통로를 막음</text>
      )}
    </svg>
  );
}

export function SafetyProofLab() {
  const [activeTab, setActiveTab] = useState<ProofTabId>("command");
  const [protectedMode, setProtectedMode] = useState(true);
  const [cmd, setCmd] = useState<"op" | "stop">("op");
  const [burstCount, setBurstCount] = useState(3);
  const [burstTick, setBurstTick] = useState(0);

  const tabMeta = PROOF_TABS.find((t) => t.id === activeTab) || PROOF_TABS[0];

  const handleSelectTab = (id: ProofTabId) => {
    setActiveTab(id);
    trackFunnelStage("DEMO_INTERACT", { metadata: { safetyTab: id } });
  };

  const handleTabKeyDown = (e: React.KeyboardEvent<HTMLButtonElement>, currentIdx: number) => {
    if (e.key !== "ArrowLeft" && e.key !== "ArrowRight") return;
    e.preventDefault();
    const delta = e.key === "ArrowRight" ? 1 : -1;
    const next = PROOF_TABS[(currentIdx + delta + PROOF_TABS.length) % PROOF_TABS.length];
    handleSelectTab(next.id);
    document.getElementById(`safety-tab-${next.id}`)?.focus();
  };

  const verdict =
    activeTab === "command"
      ? protectedMode
        ? { stamp: "원천 차단 · 서버 정상 가동", detail: `/${cmd} 명령을 내 서버 플러그인 관문에서 즉시 거절했습니다.` }
        : { stamp: "콘솔 장악 · 서버 종료 위험", detail: `권한 확인이 빠져 /${cmd} 명령이 서버 콘솔로 그대로 실행됩니다.` }
      : activeTab === "duplicate"
      ? protectedMode
        ? { stamp: "1인 1회만 정확 지급", detail: `버튼 ${burstCount}연타 중 첫 요청 1건만 다이아몬드 3개를 지급하고 나머지는 차단했습니다.` }
        : { stamp: "3회 중복 지급 · 서버 경제 붕괴", detail: `동시 요청 ${burstCount}건이 모두 통과해 다이아몬드 9개가 중복 지급됩니다.` }
      : protectedMode
      ? { stamp: "게임 화면 쾌적 유지", detail: "채팅 50건이 동시에 몰려도 전용 통로에서 처리해 게임 월드는 흔들리지 않습니다." }
      : { stamp: "서버 렉 · 블록 씹힘 발생", detail: "디스코드 통신과 게임 처리가 한 줄에 뒤섞여 모든 플레이어가 렉을 겪습니다." };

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
        <div role="tablist" aria-label="안전성 시연 항목" className="flex items-center gap-5 border-b border-border overflow-x-auto whitespace-nowrap">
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
                onClick={() => setProtectedMode(false)}
                className={`px-3 py-1.5 rounded text-xs font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                  !protectedMode ? "bg-destructive text-destructive-foreground" : "text-muted-foreground hover:text-foreground"
                }`}
              >
                기존 방식 (위험)
              </button>
              <button
                type="button"
                aria-pressed={protectedMode}
                onClick={() => setProtectedMode(true)}
                className={`px-3 py-1.5 rounded text-xs font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                  protectedMode ? "bg-success text-success-foreground" : "text-muted-foreground hover:text-foreground"
                }`}
              >
                Ru-Beacon 보호
              </button>
            </div>

            {activeTab === "command" && (
              <Button type="button" variant="outline" size="sm" onClick={() => setCmd((c) => (c === "op" ? "stop" : "op"))} className="h-8 text-xs gap-1.5">
                <RotateCcw className="w-3.5 h-3.5" aria-hidden="true" />
                {cmd === "op" ? "/stop 명령 보내기" : "/op 명령 보내기"}
              </Button>
            )}
            {activeTab === "duplicate" && (
              <Button type="button" variant="outline" size="sm" onClick={() => setBurstCount(3)} className="h-8 text-xs gap-1.5">
                <Zap className="w-3.5 h-3.5 text-primary" aria-hidden="true" />
                출석 버튼 3번 연타해 보기
              </Button>
            )}
            {activeTab === "lag" && (
              <Button type="button" variant="outline" size="sm" onClick={() => setBurstTick((t) => t + 1)} className="h-8 text-xs gap-1.5">
                <Zap className="w-3.5 h-3.5 text-primary" aria-hidden="true" />
                채팅 50건 동시 폭주 테스트
              </Button>
            )}
          </div>

          <p className="text-xs text-muted-foreground">{tabMeta.prompt}</p>

          <div className="py-2">
            {activeTab === "command" && <CommandGateSvg protectedMode={protectedMode} cmd={cmd} />}
            {activeTab === "duplicate" && <DuplicateGuardSvg protectedMode={protectedMode} burstCount={burstCount} />}
            {activeTab === "lag" && <LagIsolationSvg protectedMode={protectedMode} burstTick={burstTick} />}
          </div>

          <div className="flex flex-wrap items-center gap-3 border-t border-border pt-4" role="status" aria-live="polite">
            <span className={`inline-flex items-center gap-1.5 rounded px-2.5 py-1 text-xs font-bold shrink-0 ${protectedMode ? "bg-success text-success-foreground" : "bg-destructive text-destructive-foreground"}`}>
              {protectedMode ? <ShieldCheck className="w-3.5 h-3.5" aria-hidden="true" /> : <ShieldAlert className="w-3.5 h-3.5" aria-hidden="true" />}
              {verdict.stamp}
            </span>
            <p className="text-xs text-foreground leading-relaxed flex-1 min-w-[200px]">{verdict.detail}</p>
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
