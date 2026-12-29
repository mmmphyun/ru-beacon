"use client";

import React, { useEffect } from "react";
import Link from "next/link";
import { LANDING_COPY_KO } from "@/content/landing-copy";
import { InteractiveSimulator } from "@/components/landing/InteractiveSimulator";
import { HeroArchitectureCanvas } from "@/components/landing/HeroArchitectureCanvas";
import { SafetyProofLab } from "@/components/landing/SafetyProofLab";
import { AppHeader } from "@/components/layout/AppHeader";
import { RuBeaconLogo } from "@/components/brand/RuBeaconLogo";
import { trackFunnelStage } from "@/lib/funnel";
import { ArrowRight, Check, Minus, X } from "lucide-react";

const TRUST_POINTS = LANDING_COPY_KO.hero.trustLine.split(" · ");
const [HEADLINE_LEAD, HEADLINE_TAIL] = LANDING_COPY_KO.hero.headline.split(", ");

function ComparisonCell({ status, text }: { status: "ok" | "warn" | "no"; text: string }) {
  const Icon = status === "ok" ? Check : status === "warn" ? Minus : X;
  const colorClass = status === "ok" ? "text-success" : status === "warn" ? "text-warning" : "text-destructive";
  return (
    <span className="inline-flex items-center gap-1.5 text-xs leading-snug">
      <Icon className={`w-3.5 h-3.5 shrink-0 ${colorClass}`} aria-hidden="true" />
      <span>{text}</span>
    </span>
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
        {/* 섹션 1: stepsound형 풀폭 커맨딩 Hero + WebGL2 연동 경로 구조도 */}
        <section className="max-w-6xl mx-auto px-4 sm:px-6 pt-8 sm:pt-12 pb-16 sm:pb-24 space-y-8 sm:space-y-10">
          {/* 단일 HUD 바 1줄 */}
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-3">
            <div className="flex items-center gap-2 sm:gap-3 text-[11px] font-mono text-muted-foreground min-w-0">
              <span className="inline-flex items-center gap-1.5 text-foreground font-medium whitespace-nowrap">
                <span aria-hidden="true" className="w-1.5 h-1.5 rounded-full bg-primary motion-safe:animate-pulse shrink-0" />
                {LANDING_COPY_KO.hud.leftProtocol}
              </span>
              <span aria-hidden="true" className="hidden sm:inline-block h-px w-8 bg-border" />
              <span className="hidden sm:inline whitespace-nowrap">{LANDING_COPY_KO.hud.bridgeLabel}</span>
              <span aria-hidden="true" className="h-px w-4 sm:w-8 bg-border shrink-0" />
              <span className="text-foreground whitespace-nowrap">{LANDING_COPY_KO.hud.rightTarget}</span>
            </div>

            <div className="inline-flex items-center border border-border rounded overflow-hidden text-[11px] font-mono shrink-0">
              <span className="px-2 py-0.5 bg-card text-muted-foreground">공개 베타</span>
              <span className="px-2 py-0.5 bg-foreground text-background font-semibold">
                {LANDING_COPY_KO.hud.statusValue}
              </span>
            </div>
          </div>

          {/* 풀폭 커맨딩 2행 빌보드 H1 */}
          <h1 className="headline max-w-5xl text-3xl sm:text-5xl lg:text-[3rem] xl:text-[3.35rem] font-bold leading-[1.14] tracking-tight">
            {HEADLINE_LEAD},{" "}
            <br className="hidden sm:block" />
            {HEADLINE_TAIL}
          </h1>

          {/* 하단 6:6: 반론 차단 세로 체크리스트 + CTA | WebGL2 연동 경로 구조도 */}
          <div className="grid grid-cols-1 lg:grid-cols-12 gap-10 lg:gap-12 items-center pt-1">
            <div className="lg:col-span-6 space-y-6">
              <p className="text-base sm:text-lg text-muted-foreground leading-relaxed max-w-xl">
                {LANDING_COPY_KO.hero.subhead}
              </p>

              <ul className="space-y-2.5">
                {TRUST_POINTS.map((point) => (
                  <li key={point} className="flex items-center gap-2.5 text-sm font-medium text-foreground">
                    <Check className="w-4 h-4 text-primary shrink-0" aria-hidden="true" />
                    <span>{point}</span>
                  </li>
                ))}
              </ul>

              <div className="pt-2 space-y-2">
                <Link
                  href="/app"
                  className="inline-flex items-center justify-center h-12 px-8 rounded bg-primary text-primary-foreground text-sm font-semibold hover:bg-primary/90 active:translate-y-px transition-colors gap-2 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
                >
                  <span>{LANDING_COPY_KO.hero.cta}</span>
                  <ArrowRight className="w-4 h-4" aria-hidden="true" />
                </Link>
                <p className="text-xs text-muted-foreground">{LANDING_COPY_KO.hero.ctaNote}</p>
              </div>
            </div>

            <aside aria-label="Ru-Beacon 연동 경로 구조도" className="lg:col-span-6">
              <HeroArchitectureCanvas />
            </aside>
          </div>
        </section>

        {/* 섹션 2: 플라크 Before/After 체험 시연 + 4열 비교 매트릭스 표 */}
        <section id="demo" className="bg-card border-y border-border scroll-mt-20">
          <div className="max-w-6xl mx-auto px-4 sm:px-6 py-16 sm:py-24 space-y-10">
            <h2 className="headline text-2xl sm:text-3xl font-bold tracking-tight">
              {LANDING_COPY_KO.demo.title}
            </h2>

            <InteractiveSimulator />

            <div className="pt-6 space-y-4">
              <h3 id="compare-table-caption" className="headline text-lg sm:text-xl font-bold tracking-tight">
                {LANDING_COPY_KO.comparisonTable.caption}
              </h3>
              <div
                tabIndex={0}
                role="region"
                aria-labelledby="compare-table-caption"
                className="compare-table-wrapper border-y border-border focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                <table className="w-full text-left border-collapse">
                  <caption className="sr-only">{LANDING_COPY_KO.comparisonTable.caption}</caption>
                  <thead>
                    <tr className="border-b border-border text-xs">
                      <th scope="col" className="px-4 py-3.5 font-semibold text-muted-foreground w-[25%]">
                        {LANDING_COPY_KO.comparisonTable.columns[0]}
                      </th>
                      <th scope="col" className="px-4 py-3.5 font-bold text-foreground bg-background w-[25%]">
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
                          className="px-4 py-3.5 bg-background text-foreground font-medium"
                        >
                          <ComparisonCell status={row.rubeacon.status} text={row.rubeacon.text} />
                        </td>
                        <td data-label={LANDING_COPY_KO.comparisonTable.columns[2]} className="px-4 py-3.5 text-muted-foreground">
                          <ComparisonCell status={row.multiBot.status} text={row.multiBot.text} />
                        </td>
                        <td data-label={LANDING_COPY_KO.comparisonTable.columns[3]} className="px-4 py-3.5 text-muted-foreground">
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

        {/* 섹션 3: blood-lang형 2상태 안전·안정성 인터랙티브 시연 */}
        <section id="safety" className="bg-background border-b border-border scroll-mt-20">
          <div className="max-w-6xl mx-auto px-4 sm:px-6 py-16 sm:py-24">
            <SafetyProofLab />
          </div>
        </section>

        {/* 섹션 4: 비대칭 2단 에디토리얼 FAQ (bg-card 교차 리듬) */}
        <section id="faq" aria-labelledby="faq-heading" className="bg-card border-b border-border scroll-mt-20">
          <div className="max-w-6xl mx-auto px-4 sm:px-6 py-16 sm:py-24 grid grid-cols-1 lg:grid-cols-12 gap-8 lg:gap-12">
            <div className="lg:col-span-4 space-y-3">
              <h2 id="faq-heading" className="headline text-2xl sm:text-3xl font-bold tracking-tight">
                {LANDING_COPY_KO.faq.title}
              </h2>
              <p className="text-sm text-muted-foreground leading-relaxed">
                서버 렉 방지, 위험 명령 차단, 장애 시 동작, 무료 이용 한도를 확인하세요.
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

        {/* 섹션 5: 명암 반전 고대비 마감 CTA 밴드 */}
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
