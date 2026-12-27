"use client";

import React, { useState } from "react";
import { LANDING_COPY_KO } from "@/content/landing-copy";
import { RuBeaconLogo } from "@/components/brand/RuBeaconLogo";
import { trackFunnelStage } from "@/lib/funnel";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { Check, Copy, ExternalLink, AlertCircle, Hash, Terminal } from "lucide-react";

interface ScenarioField {
  name: string;
  value: string;
}

interface Scenario {
  id: string;
  label: string;
  channel: string;
  trigger: string;
  discordTitle: string;
  discordDesc: string;
  discordColor: string;
  fields: ScenarioField[];
  componentBadge: { kind: "role" | "button" | "modal"; label: string };
  mcResult: string;
  extraNote: string;
}

const SCENARIOS: Scenario[] = [
  {
    id: "level_30",
    label: "레벨 30 달성",
    channel: "알림",
    trigger: "인게임 이벤트 · Steve 님이 레벨 30 달성",
    discordTitle: "레벨 30 달성 축하",
    discordDesc: "Steve 님이 목표 레벨 30에 도달했습니다.",
    discordColor: "#19b366",
    fields: [
      { name: "플레이어", value: "Steve" },
      { name: "달성 레벨", value: "30" },
      { name: "자동 부여 역할", value: "@레벨30" },
    ],
    componentBadge: { kind: "role", label: "@레벨30 역할 부여" },
    mcResult: "역할 자동 부여: @레벨30",
    extraNote: "레벨 30 조건 확인 후 축하 카드 알림 발송 및 역할 부여",
  },
  {
    id: "attend_btn",
    label: "출석 버튼 클릭",
    channel: "출석-이벤트",
    trigger: "디스코드 이벤트 · '일일 출석 받기' 버튼 클릭",
    discordTitle: "일일 출석 보상 지급 완료",
    discordDesc: "Steve 님께 다이아몬드 3개를 지급했습니다.",
    discordColor: "#d41153",
    fields: [
      { name: "참여자", value: "Steve" },
      { name: "지급 아이템", value: "다이아몬드 3개" },
      { name: "중복 방어", value: "선착순 보상 확정" },
    ],
    componentBadge: { kind: "button", label: "일일 출석 받기" },
    mcResult: "아이템 지급: 다이아몬드 3개",
    extraNote: "연동 계정 확인 후 중복 없는 선착순 보상 지급",
  },
  {
    id: "apply_modal",
    label: "신청서 제출",
    channel: "화이트리스트-신청",
    trigger: "디스코드 이벤트 · 화이트리스트 신청서 제출",
    discordTitle: "화이트리스트 신청 처리 완료",
    discordDesc: "Alex 님을 서버 화이트리스트에 등록했습니다.",
    discordColor: "#5865f2",
    fields: [
      { name: "신청 닉네임", value: "Alex" },
      { name: "처리 결과", value: "화이트리스트 등록 완료" },
    ],
    componentBadge: { kind: "modal", label: "신청 입력창: 화이트리스트 신청" },
    mcResult: "화이트리스트 등록: Alex",
    extraNote: "신청서에 적은 닉네임을 자동 반영해 안전하게 등록",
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
    <div className="space-y-6">
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 sm:border-b sm:border-border">
        <div className="flex items-center gap-5 border-b border-border sm:border-b-0" role="tablist" aria-label="전후 비교">
          <button
            id="demo-tab-before"
            type="button"
            role="tab"
            aria-selected={mode === "before"}
            aria-controls="demo-tabpanel"
            tabIndex={mode === "before" ? 0 : -1}
            onClick={() => handleModeChange("before")}
            onKeyDown={(e) => handleTabKeyDown(e, "before")}
            className={`pb-3 -mb-px border-b-2 text-xs sm:text-sm font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              mode === "before"
                ? "border-primary text-foreground"
                : "border-transparent text-muted-foreground hover:text-foreground"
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
            className={`pb-3 -mb-px border-b-2 text-xs sm:text-sm font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-t ${
              mode === "after"
                ? "border-primary text-foreground"
                : "border-transparent text-muted-foreground hover:text-foreground"
            }`}
          >
            {LANDING_COPY_KO.demo.afterTab}
          </button>
        </div>

        <Badge variant="outline" className="self-start sm:self-auto sm:mb-2 text-[11px] font-mono text-muted-foreground">
          {LANDING_COPY_KO.demo.disclaimer}
        </Badge>
      </div>

      <div
        id="demo-tabpanel"
        role="tabpanel"
        aria-labelledby={mode === "before" ? "demo-tab-before" : "demo-tab-after"}
      >
        {mode === "before" ? (
          <div className="grid grid-cols-1 lg:grid-cols-12 gap-8 py-1">
            <ul className="lg:col-span-6 divide-y divide-border border-y border-border text-sm text-foreground">
              {LANDING_COPY_KO.demo.beforeItems.map((item) => (
                <li key={item} className="flex items-start gap-2.5 py-4">
                  <AlertCircle className="w-4 h-4 text-destructive shrink-0 mt-0.5" aria-hidden="true" />
                  <span className="leading-relaxed">{item}</span>
                </li>
              ))}
            </ul>

            <div className="lg:col-span-6 space-y-5 py-1">
              <div className="text-xs font-medium text-muted-foreground">운영 방식 한눈에 비교</div>
              {LANDING_COPY_KO.beforeComparison.map((row) => (
                <div key={row.metric} className="space-y-1.5">
                  <div className="text-xs font-semibold text-foreground">{row.metric}</div>
                  <div className="space-y-1.5">
                    <div className="flex items-center gap-3 text-[11px] text-muted-foreground">
                      <div className="flex-1 h-2 rounded bg-background overflow-hidden">
                        <div className="h-full bg-muted-foreground/45" style={{ width: `${row.beforeWidth}%` }} />
                      </div>
                      <span className="w-32 shrink-0 text-right">{row.beforeLabel}</span>
                    </div>
                    <div className="flex items-center gap-3 text-[11px] text-foreground font-medium">
                      <div className="flex-1 h-2 rounded bg-background overflow-hidden">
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
          <div className="space-y-5">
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

            <div className="grid grid-cols-1 lg:grid-cols-12 gap-6 items-start">
              {/* 좌측: 외곽 박스 없는 플랫 타임라인 */}
              <div className="lg:col-span-5 space-y-5 py-1">
                <div className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
                  <Terminal className="w-3.5 h-3.5 text-primary" aria-hidden="true" />
                  <span>마인크래프트 · 자동 처리 흐름</span>
                </div>
                <div className="pl-3.5 border-l-2 border-primary/70 space-y-1">
                  <div className="text-[11px] text-muted-foreground">1. 발생 이벤트</div>
                  <div className="text-sm font-medium text-foreground">{scenario.trigger}</div>
                </div>
                <div className="pl-3.5 border-l-2 border-success space-y-1">
                  <div className="text-[11px] text-muted-foreground">2. 처리 결과</div>
                  <div className="text-sm font-semibold text-success">{scenario.mcResult}</div>
                  <p className="text-xs text-muted-foreground pt-1 leading-relaxed">{scenario.extraNote}</p>
                </div>
              </div>

              {/* 우측: 단일 초점 Ruby-Sand 테마 Discord 클라이언트 UI 셸 */}
              <div className="lg:col-span-7 rounded border border-border bg-background overflow-hidden flex min-h-[240px]">
                {/* 미니 채널 사이드바 */}
                <div className="hidden sm:flex w-44 shrink-0 flex-col border-r border-border bg-surface/70">
                  <div className="px-3 py-2.5 border-b border-border text-xs font-semibold text-foreground truncate">
                    내 야생 서버
                  </div>
                  <div className="p-2 space-y-1" aria-label="시연 Discord 채널 목록">
                    <div className="px-2 py-0.5 text-[10px] font-medium text-muted-foreground">텍스트 채널</div>
                    {SCENARIOS.map((item) => {
                      const active = scenario.id === item.id;
                      return (
                        <button
                          key={item.channel}
                          type="button"
                          onClick={() => handleScenarioClick(item)}
                          className={`w-full flex items-center gap-1.5 rounded px-2 py-1.5 text-left text-xs transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
                            active
                              ? "bg-primary/15 text-foreground font-semibold"
                              : "text-muted-foreground hover:bg-background hover:text-foreground"
                          }`}
                        >
                          <Hash className="w-3.5 h-3.5 shrink-0 opacity-80" aria-hidden="true" />
                          <span className="truncate">{item.channel}</span>
                        </button>
                      );
                    })}
                  </div>
                </div>

                {/* 채널 메시지 뷰포트 */}
                <div className="flex-1 flex flex-col min-w-0">
                  <div className="flex items-center justify-between gap-2 px-3.5 py-2.5 border-b border-border text-xs">
                    <span className="inline-flex items-center gap-1.5 font-semibold text-foreground truncate">
                      <Hash className="w-3.5 h-3.5 text-muted-foreground shrink-0" aria-hidden="true" />
                      {scenario.channel}
                    </span>
                    <span className="text-[10px] font-mono text-muted-foreground shrink-0">체험 미리보기</span>
                  </div>

                  <div className="p-4 flex items-start gap-3">
                    <div className="w-8 h-8 rounded-full bg-surface flex items-center justify-center shrink-0">
                      <RuBeaconLogo size={18} decorative />
                    </div>
                    <div className="flex-1 min-w-0 space-y-2.5">
                      <div className="flex items-center gap-1.5 text-xs">
                        <span className="font-semibold text-foreground">Ru-Beacon</span>
                        <span className="rounded bg-discord px-1 py-0.5 text-[9px] font-mono text-discord-foreground leading-none">
                          APP
                        </span>
                      </div>

                      <div
                        className="rounded-r bg-card p-3 space-y-2.5 border-l-4"
                        style={{ borderLeftColor: scenario.discordColor }}
                      >
                        <div className="text-sm font-semibold text-foreground">{scenario.discordTitle}</div>
                        <p className="text-xs text-muted-foreground leading-relaxed">{scenario.discordDesc}</p>

                        <div className="grid grid-cols-2 gap-2 pt-2 border-t border-border/60">
                          {scenario.fields.map((field) => (
                            <div key={field.name} className="min-w-0">
                              <div className="text-[10px] text-muted-foreground">{field.name}</div>
                              <div className="text-xs font-medium text-foreground truncate">{field.value}</div>
                            </div>
                          ))}
                        </div>
                      </div>

                      <div className="pt-0.5">
                        {scenario.componentBadge.kind === "button" ? (
                          <span className="inline-flex items-center gap-1.5 rounded bg-primary px-3 py-1.5 text-[11px] font-semibold text-primary-foreground">
                            {scenario.componentBadge.label}
                          </span>
                        ) : scenario.componentBadge.kind === "modal" ? (
                          <span className="inline-flex items-center gap-1.5 rounded bg-surface px-2.5 py-1 text-[11px] text-foreground">
                            {scenario.componentBadge.label}
                          </span>
                        ) : (
                          <span className="inline-flex items-center gap-1.5 rounded bg-primary/15 px-2 py-0.5 text-[11px] font-medium text-primary">
                            {scenario.componentBadge.label}
                          </span>
                        )}
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>
        )}
      </div>

      {/* 보조 체험 서버 안내 (독립 박스 대신 상단 헤어라인 밴드) */}
      <div className="border-t border-border pt-5 flex flex-col sm:flex-row sm:items-center justify-between gap-3">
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
            <span className="text-[11px] text-muted-foreground">체험 서버 준비 중</span>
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
