"use client";

import React, { useEffect } from "react";
import Link from "next/link";
import { LANDING_COPY_KO } from "@/content/landing-copy";
import { InteractiveSimulator } from "@/components/landing/InteractiveSimulator";
import { AppHeader } from "@/components/layout/AppHeader";
import { RuBeaconLogo } from "@/components/brand/RuBeaconLogo";
import { trackFunnelStage } from "@/lib/funnel";
import { ArrowDown, ArrowRight, Check, Hash, Minus, ShieldCheck, X } from "lucide-react";

const TRUST_POINTS = LANDING_COPY_KO.hero.trustLine.split(" · ");
const [HEADLINE_LEAD, HEADLINE_TAIL] = LANDING_COPY_KO.hero.headline.split(", ");

function ComparisonCell({ status, text }: { status: "ok" | "warn" | "no"; text: string }) {
  const Icon = status === "ok" ? Check : status === "warn" ? Minus : X;
  const colorClass =
    status === "ok" ? "text-success" : status === "warn" ? "text-warning" : "text-destructive";
  return (
    <span className="inline-flex items-center gap-1.5 text-xs leading-snug">
      <Icon className={`w-3.5 h-3.5 shrink-0 ${colorClass}`} aria-hidden="true" />
      <span>{text}</span>
    </span>
  );
}

function IsometricBlockIcon() {
  return (
    <svg
      width="28"
      height="28"
      viewBox="0 0 28 28"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
      className="shrink-0"
    >
      <path d="M14 2L25 8.5L14 15L3 8.5L14 2Z" fill="hsl(var(--sand))" />
      <path d="M3 8.5L14 15V26L3 19.5V8.5Z" fill="hsl(var(--primary))" fillOpacity="0.85" />
      <path d="M25 8.5L14 15V26L25 19.5V8.5Z" fill="hsl(var(--sand-strong))" />
    </svg>
  );
}

export default function LandingPage() {
  useEffect(() => {
    trackFunnelStage("LANDING_VIEW");
  }, []);

  return (
    <div className="min-h-screen flex flex-col bg-background text-foreground selection:bg-primary selection:text-primary-foreground">
      <AppHeader
        maxWidth="6xl"
        brandLabel={LANDING_COPY_KO.header.brand}
        nav={
          <nav aria-label="주요 메뉴" className="flex items-center gap-6 text-xs text-muted-foreground">
            {LANDING_COPY_KO.header.nav.map((item) => (
              <a
                key={item.href}
                href={item.href}
                className="rounded hover:text-foreground transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                {item.label}
              </a>
            ))}
          </nav>
        }
        actions={
          <Link
            href="/app"
            className="inline-flex items-center justify-center h-8 px-3 rounded bg-primary text-primary-foreground text-xs font-semibold hover:bg-primary/90 active:translate-y-px transition-colors whitespace-nowrap focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
          >
            {LANDING_COPY_KO.header.cta}
          </Link>
        }
      />

      <main className="flex-1">
        {/* 섹션 1: 게임 네이티브 HUD 스트립 + 7:5 비대칭 에디토리얼 Hero */}
        <section className="max-w-6xl mx-auto px-4 sm:px-6 pt-8 sm:pt-12 pb-16 sm:pb-24 space-y-10 sm:space-y-12">
          {/* 상단 프로토콜 브릿지 HUD */}
          <div className="space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-3">
              <div className="flex items-center gap-2 sm:gap-3 text-[11px] font-mono text-muted-foreground min-w-0">
                <span className="inline-flex items-center gap-1.5 text-foreground font-medium whitespace-nowrap">
                  <span aria-hidden="true" className="w-1.5 h-1.5 rounded-full bg-primary animate-pulse shrink-0" />
                  {LANDING_COPY_KO.hud.leftProtocol}
                </span>
                <span aria-hidden="true" className="hidden sm:inline-block h-px w-8 bg-border" />
                <span className="hidden sm:inline text-muted-foreground whitespace-nowrap">
                  {LANDING_COPY_KO.hud.bridgeLabel}
                </span>
                <span aria-hidden="true" className="h-px w-4 sm:w-8 bg-border shrink-0" />
                <span className="text-foreground whitespace-nowrap">{LANDING_COPY_KO.hud.rightTarget}</span>
              </div>

              <div className="inline-flex items-center border border-border rounded overflow-hidden text-[11px] font-mono shrink-0">
                <span className="px-2 py-0.5 bg-card text-muted-foreground">{LANDING_COPY_KO.hud.statusKey}</span>
                <span className="px-2 py-0.5 bg-foreground text-background font-semibold">
                  {LANDING_COPY_KO.hud.statusValue}
                </span>
              </div>
            </div>
            <p className="text-xs font-mono text-primary">{LANDING_COPY_KO.hero.badge}</p>
          </div>

          {/* 7:5 비대칭 그리드 */}
          <div className="grid grid-cols-1 lg:grid-cols-12 gap-10 lg:gap-12 items-end">
            <div className="lg:col-span-7 space-y-6">
              <h1 className="headline text-3xl sm:text-5xl lg:text-[3.1rem] font-bold leading-[1.16] tracking-tight">
                {HEADLINE_LEAD},{" "}
                <br className="hidden sm:block" />
                {HEADLINE_TAIL}
              </h1>
              <p className="text-base sm:text-lg text-muted-foreground leading-relaxed max-w-xl">
                {LANDING_COPY_KO.hero.subhead}
              </p>

              <ul className="grid grid-cols-1 sm:grid-cols-3 gap-2.5 pt-1">
                {TRUST_POINTS.map((point) => (
                  <li
                    key={point}
                    className="flex items-start gap-2 text-xs text-foreground/90 font-medium leading-snug"
                  >
                    <Check className="w-3.5 h-3.5 text-primary shrink-0 mt-0.5" aria-hidden="true" />
                    <span>{point}</span>
                  </li>
                ))}
              </ul>

              <div className="pt-2 space-y-2.5">
                <Link
                  href="/app"
                  className="inline-flex items-center justify-center h-12 px-7 rounded bg-primary text-primary-foreground text-sm font-semibold hover:bg-primary/90 active:translate-y-px transition-colors gap-2 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
                >
                  <span>{LANDING_COPY_KO.hero.cta}</span>
                  <ArrowRight className="w-4 h-4" aria-hidden="true" />
                </Link>
              </div>
            </div>

            {/* 우측 시그니처 피처: 경량 2D 마인크래프트 ↔ 디스코드 실화면 연결 프리뷰 */}
            <aside
              aria-label="Ru-Beacon 연동 경로 구조도"
              className="lg:col-span-5 rounded border border-border bg-card p-4 sm:p-5"
            >
              <div className="flex flex-col items-stretch">
                {/* 상단: Paper 인게임 이벤트 카드 */}
                <div className="rounded border border-border bg-background overflow-hidden">
                  <div className="flex items-center justify-between gap-2 px-3 py-2 border-b border-border bg-surface text-[10px] font-mono text-muted-foreground">
                    <span className="inline-flex items-center gap-1.5 text-foreground">
                      <span aria-hidden="true" className="w-1.5 h-1.5 rounded-full bg-success" />
                      MC PAPER 1.20.1-26.x
                    </span>
                    <span>코루틴 격리</span>
                  </div>
                  <div className="p-3.5 flex items-center gap-3">
                    <IsometricBlockIcon />
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="text-[11px] font-mono text-foreground truncate">
                        [EVENT] Steve 레벨 30 달성
                      </div>
                      <div className="flex items-center gap-1.5 text-[10px] font-mono text-success">
                        <ShieldCheck className="w-3 h-3 shrink-0" aria-hidden="true" />
                        <span>op/stop 하드 차단</span>
                      </div>
                    </div>
                  </div>
                </div>

                {/* 중앙: Ru-Beacon WSS 시그널 브릿지 */}
                <div className="flex flex-col items-center py-1.5" aria-hidden="true">
                  <span className="w-px h-2.5 bg-border" />
                  <div className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded border border-primary/40 bg-surface text-[10px] font-mono text-foreground">
                    <RuBeaconLogo size={14} decorative />
                    <span>Ru-Beacon 워크플로우 엔진</span>
                  </div>
                  <span className="w-px h-2 bg-primary/60" />
                  <ArrowDown className="w-3.5 h-3.5 -mt-1 text-primary" />
                </div>

                {/* 하단: Ruby-Sand 테마 Discord 임베드 결과 카드 */}
                <div className="rounded border border-primary/40 bg-surface overflow-hidden">
                  <div className="flex items-center justify-between gap-2 px-3 py-2 border-b border-border bg-background text-[10px] font-mono text-muted-foreground">
                    <span className="inline-flex items-center gap-1 text-foreground">
                      <Hash className="w-3 h-3 text-primary" aria-hidden="true" />
                      알림
                    </span>
                    <span>Discord 임베드 결과</span>
                  </div>
                  <div className="p-3.5 space-y-2">
                    <div className="flex items-center gap-2 text-xs">
                      <span className="inline-flex items-center justify-center w-5 h-5 rounded-full border border-border bg-background shrink-0">
                        <RuBeaconLogo size={12} decorative />
                      </span>
                      <span className="font-semibold text-foreground">Ru-Beacon</span>
                      <span className="rounded bg-discord px-1 py-0.5 text-[9px] font-mono text-discord-foreground leading-none">
                        APP
                      </span>
                    </div>
                    <div className="rounded border border-border border-l-4 border-l-primary bg-background p-2.5 space-y-1">
                      <div className="text-xs font-semibold text-foreground">레벨 30 달성 축하</div>
                      <p className="text-[11px] text-muted-foreground">
                        Steve 님께 @레벨30 역할 부여 완료
                      </p>
                      <span className="inline-flex items-center rounded border border-primary/35 bg-primary/10 px-1.5 py-0.5 text-[10px] font-mono text-primary">
                        @레벨30
                      </span>
                    </div>
                  </div>
                </div>
              </div>
            </aside>
          </div>
        </section>

        {/* 섹션 2: 풀블리드 플라크 Before/After 인터랙티브 웹 데모 */}
        <section id="demo" className="bg-card border-y border-border scroll-mt-20">
          <div className="max-w-6xl mx-auto px-4 sm:px-6 py-16 sm:py-24 space-y-6">
            <h2 className="headline text-2xl sm:text-3xl font-bold tracking-tight">
              {LANDING_COPY_KO.demo.title}
            </h2>
            <InteractiveSimulator />

            {/* 스텝사운드 .versus 스타일 4열 반응형 비교 매트릭스 표 */}
            <div className="pt-4 space-y-3">
              <h3 id="compare-table-caption" className="headline text-lg sm:text-xl font-bold tracking-tight">
                {LANDING_COPY_KO.comparisonTable.caption}
              </h3>
              <div
                tabIndex={0}
                role="region"
                aria-labelledby="compare-table-caption"
                className="compare-table-wrapper rounded border border-border bg-background focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                <table className="w-full text-left border-collapse">
                  <caption className="sr-only">{LANDING_COPY_KO.comparisonTable.caption}</caption>
                  <thead>
                    <tr className="border-b border-border text-xs">
                      <th scope="col" className="px-4 py-3.5 font-semibold text-muted-foreground w-[25%]">
                        {LANDING_COPY_KO.comparisonTable.columns[0]}
                      </th>
                      <th
                        scope="col"
                        className="px-4 py-3.5 font-bold text-foreground bg-surface border-x border-primary/35 w-[25%]"
                      >
                        <span className="inline-flex items-center gap-1.5">
                          <RuBeaconLogo size={14} decorative />
                          {LANDING_COPY_KO.comparisonTable.columns[1]}
                        </span>
                      </th>
                      <th scope="col" className="px-4 py-3.5 font-semibold text-muted-foreground w-[25%]">
                        {LANDING_COPY_KO.comparisonTable.columns[2]}
                      </th>
                      <th scope="col" className="px-4 py-3.5 font-semibold text-muted-foreground w-[25%]">
                        {LANDING_COPY_KO.comparisonTable.columns[3]}
                      </th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-border/70">
                    {LANDING_COPY_KO.comparisonTable.rows.map((row) => (
                      <tr key={row.feature}>
                        <th scope="row" className="px-4 py-3.5 text-xs font-semibold text-foreground">
                          {row.feature}
                        </th>
                        <td
                          data-label={LANDING_COPY_KO.comparisonTable.columns[1]}
                          className="px-4 py-3.5 bg-surface border-x border-primary/35 text-foreground font-medium"
                        >
                          <ComparisonCell status={row.rubeacon.status} text={row.rubeacon.text} />
                        </td>
                        <td
                          data-label={LANDING_COPY_KO.comparisonTable.columns[2]}
                          className="px-4 py-3.5 text-muted-foreground"
                        >
                          <ComparisonCell status={row.multiBot.status} text={row.multiBot.text} />
                        </td>
                        <td
                          data-label={LANDING_COPY_KO.comparisonTable.columns[3]}
                          className="px-4 py-3.5 text-muted-foreground"
                        >
                          <ComparisonCell status={row.customScript.status} text={row.customScript.text} />
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </section>

        {/* 섹션 3: 비대칭 2단 에디토리얼 FAQ (네이티브 details/summary) */}
        <section id="faq" aria-labelledby="faq-heading" className="bg-background scroll-mt-20">
          <div className="max-w-6xl mx-auto px-4 sm:px-6 py-16 sm:py-24 grid grid-cols-1 lg:grid-cols-12 gap-8 lg:gap-12">
            <div className="lg:col-span-4 space-y-3">
              <h2 id="faq-heading" className="headline text-2xl sm:text-3xl font-bold tracking-tight">
                {LANDING_COPY_KO.faq.title}
              </h2>
              <p className="text-sm text-muted-foreground leading-relaxed">
                틱 렉 격리, 위험 명령어 하드 차단, 장애 복구 방식, 공개 베타 한도를 확인하세요.
              </p>
            </div>

            <div className="lg:col-span-8 divide-y divide-border border-y border-border">
              {LANDING_COPY_KO.faq.items.map((item) => (
                <details key={item.q} className="faq-item group">
                  <summary className="px-3 sm:px-4 py-5 text-sm sm:text-base font-semibold text-foreground select-none">
                    <span>{item.q}</span>
                  </summary>
                  <div className="px-3 sm:px-4 pb-5 pl-8 sm:pl-10 text-sm text-muted-foreground leading-relaxed max-w-2xl">
                    {item.a}
                  </div>
                </details>
              ))}
            </div>
          </div>
        </section>

        {/* 섹션 4: 명암 반전 고대비 마감 CTA 밴드 */}
        <section className="bg-foreground text-background">
          <div className="max-w-6xl mx-auto px-4 sm:px-6 py-16 sm:py-24 grid grid-cols-1 lg:grid-cols-12 gap-10 lg:gap-12 items-center">
            <div className="lg:col-span-7 space-y-5">
              <h2 className="headline text-2xl sm:text-4xl font-bold tracking-tight leading-tight">
                {LANDING_COPY_KO.closing.headline}
              </h2>
              <p className="text-sm sm:text-base text-background/75 leading-relaxed max-w-xl">
                {LANDING_COPY_KO.closing.subhead}
              </p>
              <div className="pt-2">
                <Link
                  href="/app"
                  className="inline-flex items-center justify-center h-12 px-7 rounded border border-background/25 bg-primary text-primary-foreground text-sm font-semibold hover:bg-primary/90 active:translate-y-px transition-colors gap-2 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-background focus-visible:ring-offset-2 focus-visible:ring-offset-foreground"
                >
                  <span>{LANDING_COPY_KO.closing.cta}</span>
                  <ArrowRight className="w-4 h-4" aria-hidden="true" />
                </Link>
              </div>
            </div>

            <ol className="lg:col-span-5 divide-y divide-background/20 border-y border-background/20">
              {LANDING_COPY_KO.launchSteps.map((item) => (
                <li key={item.step} className="flex items-start gap-4 py-4">
                  <span className="score inline-flex items-center justify-center w-7 h-7 rounded bg-background text-foreground text-xs font-bold shrink-0 mt-0.5">
                    {item.step}
                  </span>
                  <div className="space-y-0.5">
                    <div className="text-sm font-semibold text-background">{item.title}</div>
                    <p className="text-xs text-background/75 leading-relaxed">{item.desc}</p>
                  </div>
                </li>
              ))}
            </ol>
          </div>
        </section>
      </main>

      <footer className="border-t border-border bg-background">
        <div className="max-w-6xl mx-auto px-4 sm:px-6 py-10 flex flex-col md:flex-row md:items-start justify-between gap-6 text-xs text-muted-foreground">
          <div className="space-y-2 max-w-lg">
            <div className="flex items-center gap-2 text-foreground">
              <RuBeaconLogo size={20} decorative />
              <span className="headline font-bold text-sm tracking-tight">{LANDING_COPY_KO.header.brand}</span>
              <span className="px-1.5 py-0.5 rounded border border-border text-[10px] font-mono text-muted-foreground">
                {LANDING_COPY_KO.footer.license}
              </span>
            </div>
            <p className="leading-relaxed">{LANDING_COPY_KO.footer.disclaimer}</p>
          </div>

          <div className="flex flex-wrap items-center gap-5 shrink-0">
            {LANDING_COPY_KO.header.nav.map((item) => (
              <a
                key={item.href}
                href={item.href}
                className="rounded hover:text-foreground transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                {item.label}
              </a>
            ))}
            <Link
              href="/app"
              className="rounded text-foreground font-medium hover:text-primary transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              {LANDING_COPY_KO.footer.consoleLinkLabel}
            </Link>
          </div>
        </div>
      </footer>
    </div>
  );
}
