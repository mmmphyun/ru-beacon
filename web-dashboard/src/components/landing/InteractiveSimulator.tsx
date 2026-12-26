"use client";

import React, { useState } from "react";
import { LANDING_COPY_KO } from "@/content/landing-copy";
import { trackFunnelStage } from "@/lib/funnel";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { Check, Copy, ExternalLink, AlertCircle } from "lucide-react";

interface Scenario {
  id: string;
  label: string;
  trigger: string;
  discordTitle: string;
  discordDesc: string;
  discordColor: string;
  mcResult: string;
  extraNote: string;
}

const SCENARIOS: Scenario[] = [
  {
    id: "level_30",
    label: "레벨 30 달성",
    trigger: "minecraft.player.level_up (Level = 30)",
    discordTitle: "레벨 30 달성 축하",
    discordDesc: "Steve 님이 목표 레벨 30에 도달했습니다.",
    discordColor: "#19b366",
    mcResult: "역할 부여 요청: @레벨30",
    extraNote: "조건 필터 통과 후 Rich Embed 발송 및 역할 부여",
  },
  {
    id: "attend_btn",
    label: "출석 버튼 클릭",
    trigger: "discord.button.clicked (attend_claim_btn)",
    discordTitle: "일일 출석 보상 지급 완료",
    discordDesc: "Steve 님께 다이아몬드 3개를 지급했습니다.",
    discordColor: "#d41153",
    mcResult: "명령 실행: give Steve diamond 3",
    extraNote: "연동 계정 확인 후 Redis 선착순 예약 및 보상 확정",
  },
  {
    id: "apply_modal",
    label: "신청 모달 제출",
    trigger: "discord.modal.submitted (modal_apply)",
    discordTitle: "화이트리스트 신청 처리 완료",
    discordDesc: "Alex 님을 서버 화이트리스트에 등록했습니다.",
    discordColor: "#5865f2",
    mcResult: "명령 실행: whitelist add Alex",
    extraNote: "모달 입력 {Modal_nickname} 치환 후 안전 실행",
  },
];

function safeHttpsUrl(raw?: string): string | null {
  if (!raw) return null;
  try {
    const parsed = new URL(raw);
    return parsed.protocol === "https:" ? parsed.toString() : null;
  } catch {
    return null;
  }
}

export function InteractiveSimulator() {
  const [mode, setMode] = useState<"before" | "after">("after");
  const [scenario, setScenario] = useState<Scenario>(SCENARIOS[0]);
  const [copied, setCopied] = useState(false);
  const [copyError, setCopyError] = useState(false);

  const demoServerAddress = process.env.NEXT_PUBLIC_DEMO_SERVER_ADDRESS?.trim() || "";
  const demoDiscordUrl = safeHttpsUrl(process.env.NEXT_PUBLIC_DEMO_DISCORD_URL?.trim());

  const handleModeChange = (next: "before" | "after") => {
    setMode(next);
    trackFunnelStage("DEMO_INTERACT", { metadata: { mode: next } });
  };

  const handleScenarioClick = (item: Scenario) => {
    setScenario(item);
    trackFunnelStage("DEMO_INTERACT", { metadata: { scenario: item.id } });
  };

  const handleCopyServer = async () => {
    if (!demoServerAddress) return;
    setCopyError(false);
    try {
      await navigator.clipboard.writeText(demoServerAddress);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopyError(true);
    }
  };

  const handleTabKeyDown = (e: React.KeyboardEvent<HTMLButtonElement>, current: "before" | "after") => {
    if (e.key !== "ArrowLeft" && e.key !== "ArrowRight") return;
    e.preventDefault();
    const next = current === "before" ? "after" : "before";
    handleModeChange(next);
    document.getElementById(`demo-tab-${next}`)?.focus();
  };

  return (
    <div className="rounded border border-border bg-background p-5 md:p-6 space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-4">
        <div className="inline-flex rounded border border-border bg-card p-1 gap-1" role="tablist" aria-label="전후 비교">
          <button
            id="demo-tab-before"
            type="button"
            role="tab"
            aria-selected={mode === "before"}
            aria-controls="demo-tabpanel"
            tabIndex={mode === "before" ? 0 : -1}
            onClick={() => handleModeChange("before")}
            onKeyDown={(e) => handleTabKeyDown(e, "before")}
            className={`px-3 py-1.5 rounded text-xs font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
              mode === "before"
                ? "bg-surface text-foreground border border-border"
                : "text-muted-foreground hover:text-foreground"
            }`}
          >
            {LANDING_COPY_KO.demo.beforeTab}
          </button>
          <button
            id="demo-tab-after"
            type="button"
            role="tab"
            aria-selected={mode === "after"}
            aria-controls="demo-tabpanel"
            tabIndex={mode === "after" ? 0 : -1}
            onClick={() => handleModeChange("after")}
            onKeyDown={(e) => handleTabKeyDown(e, "after")}
            className={`px-3 py-1.5 rounded text-xs font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
              mode === "after"
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:text-foreground"
            }`}
          >
            {LANDING_COPY_KO.demo.afterTab}
          </button>
        </div>

        <Badge variant="outline" className="text-[11px] font-mono text-muted-foreground">
          {LANDING_COPY_KO.demo.disclaimer}
        </Badge>
      </div>

      <div
        id="demo-tabpanel"
        role="tabpanel"
        aria-labelledby={mode === "before" ? "demo-tab-before" : "demo-tab-after"}
      >
      {mode === "before" ? (
        <div className="grid grid-cols-1 lg:grid-cols-12 gap-4 py-1">
          <ul className="lg:col-span-6 space-y-2.5 text-sm text-foreground">
            {LANDING_COPY_KO.demo.beforeItems.map((item) => (
              <li key={item} className="flex items-start gap-2.5 rounded border border-border bg-surface p-3.5">
                <AlertCircle className="w-4 h-4 text-destructive shrink-0 mt-0.5" aria-hidden="true" />
                <span className="leading-relaxed">{item}</span>
              </li>
            ))}
          </ul>

          {/* 수평 비교 마이크로 차트 */}
          <div className="lg:col-span-6 rounded border border-border bg-surface p-4 space-y-4">
            <div className="text-[11px] font-mono text-muted-foreground">구성 방식 비교 (정성 개념도)</div>
            {LANDING_COPY_KO.beforeComparison.map((row) => (
              <div key={row.metric} className="space-y-1.5">
                <div className="text-xs font-semibold text-foreground">{row.metric}</div>
                <div className="space-y-1">
                  <div className="flex items-center gap-2 text-[11px] text-muted-foreground">
                    <div className="flex-1 h-2 rounded bg-background overflow-hidden border border-border/60">
                      <div className="h-full bg-muted-foreground/50" style={{ width: `${row.beforeWidth}%` }} />
                    </div>
                    <span className="w-32 shrink-0 text-right">{row.beforeLabel}</span>
                  </div>
                  <div className="flex items-center gap-2 text-[11px] text-foreground font-medium">
                    <div className="flex-1 h-2 rounded bg-background overflow-hidden border border-border/60">
                      <div className="h-full bg-primary" style={{ width: `${row.afterWidth}%` }} />
                    </div>
                    <span className="w-32 shrink-0 text-right">{row.afterLabel}</span>
                  </div>
                </div>
              </div>
            ))}
          </div>
        </div>
      ) : (
        <div className="space-y-4">
          <div className="flex flex-wrap gap-2">
            {SCENARIOS.map((item) => (
              <Button
                key={item.id}
                type="button"
                variant={scenario.id === item.id ? "default" : "outline"}
                size="sm"
                onClick={() => handleScenarioClick(item)}
                className="h-8 text-xs"
              >
                {item.label}
              </Button>
            ))}
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            <div className="rounded border border-border bg-surface p-4 space-y-3">
              <div className="pl-3 border-l-2 border-primary/60 space-y-1">
                <div className="text-[11px] font-mono text-muted-foreground">1. 입력 이벤트</div>
                <div className="text-xs font-mono text-foreground">{scenario.trigger}</div>
              </div>
              <div className="pl-3 border-l-2 border-success space-y-1">
                <div className="text-[11px] font-mono text-muted-foreground">2. 처리 결과</div>
                <div className="text-xs font-mono text-success">{scenario.mcResult}</div>
                <p className="text-xs text-muted-foreground pt-0.5 leading-relaxed">{scenario.extraNote}</p>
              </div>
            </div>

            <div
              className="rounded border border-border bg-card p-4 space-y-2 border-l-4"
              style={{ borderLeftColor: scenario.discordColor }}
            >
              <div className="flex items-center gap-1.5 text-xs">
                <span className="font-semibold text-foreground">Ru-Beacon</span>
                <span className="rounded bg-discord px-1 py-0.5 text-[9px] font-mono text-discord-foreground leading-none">APP</span>
              </div>
              <div className="text-sm font-semibold text-foreground">{scenario.discordTitle}</div>
              <p className="text-xs text-muted-foreground leading-relaxed">{scenario.discordDesc}</p>
            </div>
          </div>
        </div>
      )}
      </div>

      {/* 보조 체험 서버 카드 (Before/After 섹션 내부 전용) */}
      <div className="rounded border border-border bg-surface p-4 flex flex-col sm:flex-row sm:items-center justify-between gap-3">
        <div className="space-y-1">
          <h3 className="text-sm font-semibold text-foreground">{LANDING_COPY_KO.demo.demoServerTitle}</h3>
          <p className="text-xs text-muted-foreground">{LANDING_COPY_KO.demo.demoServerDesc}</p>
        </div>
        <div className="flex flex-wrap items-center gap-2 shrink-0">
          {demoServerAddress ? (
            <Button type="button" variant="outline" size="sm" onClick={handleCopyServer} className="h-8 text-xs gap-1.5">
              {copied ? <Check className="w-3.5 h-3.5 text-success" /> : <Copy className="w-3.5 h-3.5" />}
              {copied ? LANDING_COPY_KO.demo.copiedServerBtn : LANDING_COPY_KO.demo.copyServerBtn}
            </Button>
          ) : (
            <span className="text-[11px] font-mono text-muted-foreground">체험 서버 준비 중</span>
          )}
          {demoDiscordUrl && (
            <a
              href={demoDiscordUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex items-center justify-center h-8 px-3 rounded border border-border text-xs font-medium text-foreground hover:bg-muted/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring gap-1.5"
            >
              <ExternalLink className="w-3.5 h-3.5" />
              {LANDING_COPY_KO.demo.openDiscordBtn}
            </a>
          )}
          {copyError && <span role="alert" className="text-[11px] text-destructive">복사에 실패했습니다.</span>}
        </div>
      </div>
    </div>
  );
}
