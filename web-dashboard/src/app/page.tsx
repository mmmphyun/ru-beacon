"use client";

import React, { useEffect } from "react";
import Link from "next/link";
import { LANDING_COPY_KO } from "@/content/landing-copy";
import { InteractiveSimulator } from "@/components/landing/InteractiveSimulator";
import { RuBeaconLogo } from "@/components/brand/RuBeaconLogo";
import { ThemeToggle } from "@/components/ui/ThemeToggle";
import { trackFunnelStage } from "@/lib/funnel";
import { ArrowRight } from "lucide-react";

export default function LandingPage() {
  useEffect(() => {
    trackFunnelStage("LANDING_VIEW");
  }, []);

  return (
    <div className="min-h-screen flex flex-col bg-background text-foreground selection:bg-primary selection:text-primary-foreground">
      {/* 상단 헤더 */}
      <header className="sticky top-0 z-40 border-b border-border bg-background/95 backdrop-blur">
        <div className="max-w-5xl mx-auto px-4 h-14 flex items-center justify-between gap-4">
          <Link href="/" className="flex items-center gap-2 shrink-0">
            <RuBeaconLogo size={22} />
            <span className="font-semibold text-sm tracking-tight">{LANDING_COPY_KO.header.brand}</span>
          </Link>

          <nav aria-label="주요 메뉴" className="hidden sm:flex items-center gap-6 text-xs text-muted-foreground">
            {LANDING_COPY_KO.header.nav.map((item) => (
              <a key={item.href} href={item.href} className="hover:text-foreground transition-colors">
                {item.label}
              </a>
            ))}
          </nav>

          <div className="flex items-center gap-2 shrink-0">
            <ThemeToggle />
            <Link
              href="/app"
              className="inline-flex items-center justify-center h-8 px-3 rounded bg-primary text-primary-foreground text-xs font-semibold hover:bg-primary/90 transition-colors"
            >
              {LANDING_COPY_KO.header.cta}
            </Link>
          </div>
        </div>
      </header>

      <main className="flex-1">
        {/* 섹션 1: 단일 고통 해결 Hero */}
        <section className="max-w-5xl mx-auto px-4 pt-20 pb-16 space-y-6">
          <p className="text-xs font-mono text-primary">{LANDING_COPY_KO.hero.badge}</p>
          <h1 className="headline text-3xl sm:text-5xl font-bold leading-tight tracking-tight max-w-4xl">
            {LANDING_COPY_KO.hero.headline}
          </h1>
          <p className="text-base sm:text-lg text-muted-foreground leading-relaxed max-w-2xl">
            {LANDING_COPY_KO.hero.subhead}
          </p>
          <div className="pt-2 space-y-3">
            <Link
              href="/app"
              className="inline-flex items-center justify-center h-11 px-6 rounded bg-primary text-primary-foreground text-sm font-semibold hover:bg-primary/90 transition-colors gap-2"
            >
              <span>{LANDING_COPY_KO.hero.cta}</span>
              <ArrowRight className="w-4 h-4" />
            </Link>
            <p className="text-xs font-mono text-muted-foreground">{LANDING_COPY_KO.hero.trustLine}</p>
          </div>
        </section>

        {/* 섹션 2: 가입 전 Before/After 인터랙티브 웹 데모 */}
        <section id="demo" className="max-w-5xl mx-auto px-4 py-14 border-t border-border space-y-5">
          <h2 className="text-2xl font-bold tracking-tight">{LANDING_COPY_KO.demo.title}</h2>
          <InteractiveSimulator />
        </section>

        {/* 섹션 3: 안전성·신뢰 FAQ (네이티브 details/summary) */}
        <section id="faq" aria-labelledby="faq-heading" className="max-w-5xl mx-auto px-4 py-14 border-t border-border space-y-5">
          <h2 id="faq-heading" className="text-2xl font-bold tracking-tight">
            {LANDING_COPY_KO.faq.title}
          </h2>
          <div className="divide-y divide-border rounded border border-border bg-card">
            {LANDING_COPY_KO.faq.items.map((item) => (
              <details key={item.q} className="faq-item group">
                <summary className="px-5 py-4 text-sm font-semibold text-foreground select-none">
                  <span>{item.q}</span>
                </summary>
                <div className="px-5 pb-4 text-sm text-muted-foreground leading-relaxed max-w-3xl">
                  {item.a}
                </div>
              </details>
            ))}
          </div>
        </section>

        {/* 섹션 4: 하단 마감 단일 CTA */}
        <section className="max-w-5xl mx-auto px-4 py-16 border-t border-border text-center space-y-4">
          <h2 className="text-2xl sm:text-3xl font-bold tracking-tight">{LANDING_COPY_KO.closing.headline}</h2>
          <p className="text-sm text-muted-foreground">{LANDING_COPY_KO.closing.subhead}</p>
          <div className="pt-2">
            <Link
              href="/app"
              className="inline-flex items-center justify-center h-11 px-6 rounded bg-primary text-primary-foreground text-sm font-semibold hover:bg-primary/90 transition-colors gap-2"
            >
              <span>{LANDING_COPY_KO.closing.cta}</span>
              <ArrowRight className="w-4 h-4" />
            </Link>
          </div>
        </section>
      </main>
    </div>
  );
}
