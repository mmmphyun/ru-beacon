"use client";

import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { Button } from "@/components/ui/button";
import { X } from "lucide-react";

export const STUDIO_TOUR_STORAGE_KEY = "rubeacon_studio_tour_v1";

export interface TourStep {
  target: string;
  title: string;
  description: string;
}

export const STUDIO_TOUR_STEPS: TourStep[] = [
  {
    target: "rules-sidebar",
    title: "1. 연동 규칙 목록",
    description: "만들어 둔 규칙을 한눈에 보고 켜기/끄기, 선택, 삭제할 수 있습니다. '+ 새 규칙'으로 빈 화면에서 시작하세요.",
  },
  {
    target: "studio-canvas",
    title: "2. 블록 캔버스 조작",
    description: "블록을 클릭하면 오른쪽 설정 창이 열립니다. 좌드래그로 여러 블록을 선택하고 우/휠드래그로 화면을 이동하며 Ctrl+C/V로 복제할 수 있습니다.",
  },
  {
    target: "studio-starters",
    title: "3. 스타터 팩 불러오기",
    description: "출석 보상, 레벨 축하, 신청서 팝업 등 자주 쓰는 규칙을 한 번에 불러와 채널만 바꾸면 바로 쓸 수 있습니다.",
  },
  {
    target: "studio-save",
    title: "4. 임시 저장과 실서버 적용",
    description: "작업 중에는 '임시 저장'을 누르고, 준비가 끝나면 '실서버 적용'으로 마인크래프트 서버에 즉시 반영하세요.",
  },
  {
    target: "feedback-trigger",
    title: "5. 의견 보내기",
    description: "사용하다 불편한 점이나 필요한 기능이 있으면 여기로 보내 주세요. 디스코드 #베타-피드백 채널로 바로 전달됩니다.",
  },
];

function readTourSeen(): boolean {
  try {
    return window.localStorage.getItem(STUDIO_TOUR_STORAGE_KEY) === "done";
  } catch {
    return true;
  }
}

function writeTourSeen(): void {
  try {
    window.localStorage.setItem(STUDIO_TOUR_STORAGE_KEY, "done");
  } catch {
    // 스토리지 차단 환경 무시
  }
}

function isDesktopViewport(): boolean {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") return false;
  return window.matchMedia("(min-width: 1024px)").matches;
}

interface StudioSpotlightTourProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onEnsureSidebarOpen?: () => void;
}

const TOOLTIP_W = 320;
const TOOLTIP_EST_H = 168;
const PAD = 6;

export function StudioSpotlightTour({
  open,
  onOpenChange,
  onEnsureSidebarOpen,
}: StudioSpotlightTourProps) {
  const [stepIdx, setStepIdx] = useState(0);
  const [rect, setRect] = useState<{ left: number; top: number; width: number; height: number } | null>(null);
  const dialogRef = useRef<HTMLDivElement | null>(null);
  const primaryBtnRef = useRef<HTMLButtonElement | null>(null);

  const finishTour = useCallback(
    (persist: boolean) => {
      if (persist) writeTourSeen();
      setStepIdx(0);
      onOpenChange(false);
    },
    [onOpenChange]
  );

  // PC 최초 방문 1회 자동 시작 (모바일 < 1024px에서는 localStorage 소모 없이 건너뜀)
  useEffect(() => {
    if (!isDesktopViewport()) return;
    if (!readTourSeen()) {
      setStepIdx(0);
      onOpenChange(true);
    }
  }, [onOpenChange]);

  // 1024px 미만으로 리사이즈 시 플래그를 저장하지 않고 안전 종료
  useEffect(() => {
    if (!open || typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const mq = window.matchMedia("(min-width: 1024px)");
    const handleChange = () => {
      if (!mq.matches) finishTour(false);
    };
    mq.addEventListener("change", handleChange);
    return () => mq.removeEventListener("change", handleChange);
  }, [open, finishTour]);

  useEffect(() => {
    if (!open) return;
    primaryBtnRef.current?.focus();
    const onKeyDown = (e: KeyboardEvent) => {
      if (document.querySelector("dialog[open]")) return;
      if (e.key === "Escape") {
        e.stopPropagation();
        finishTour(true);
        return;
      }
      if (e.key === "Tab" && dialogRef.current) {
        const focusables = Array.from(
          dialogRef.current.querySelectorAll<HTMLElement>('button:not([disabled]), [tabindex]:not([tabindex="-1"])')
        );
        if (focusables.length === 0) return;
        const first = focusables[0];
        const last = focusables[focusables.length - 1];
        if (e.shiftKey && document.activeElement === first) {
          e.preventDefault();
          last.focus();
        } else if (!e.shiftKey && document.activeElement === last) {
          e.preventDefault();
          first.focus();
        }
      }
    };
    document.addEventListener("keydown", onKeyDown, true);
    return () => document.removeEventListener("keydown", onKeyDown, true);
  }, [open, finishTour]);

  const currentStep = STUDIO_TOUR_STEPS[stepIdx];

  const measure = useCallback(() => {
    if (!open || !currentStep) return;
    const el = document.querySelector(`[data-tour="${currentStep.target}"]`);
    if (!el) {
      setRect(null);
      return;
    }
    const r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) {
      setRect(null);
      return;
    }
    setRect({
      left: r.left - PAD,
      top: r.top - PAD,
      width: r.width + PAD * 2,
      height: r.height + PAD * 2,
    });
  }, [open, currentStep]);

  useLayoutEffect(() => {
    if (!open || !currentStep) return;
    if (currentStep.target === "rules-sidebar") {
      onEnsureSidebarOpen?.();
    }
    let rafId = requestAnimationFrame(measure);
    const scheduleMeasure = () => {
      cancelAnimationFrame(rafId);
      rafId = requestAnimationFrame(measure);
    };
    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== "undefined") {
      ro = new ResizeObserver(scheduleMeasure);
      const el = document.querySelector(`[data-tour="${currentStep.target}"]`);
      if (el) ro.observe(el);
      ro.observe(document.documentElement);
    }
    window.addEventListener("resize", scheduleMeasure, { passive: true });
    window.addEventListener("scroll", scheduleMeasure, { capture: true, passive: true });
    return () => {
      cancelAnimationFrame(rafId);
      ro?.disconnect();
      window.removeEventListener("resize", scheduleMeasure);
      window.removeEventListener("scroll", scheduleMeasure, { capture: true });
    };
  }, [open, currentStep, measure, onEnsureSidebarOpen]);

  if (!open || !currentStep || typeof document === "undefined") return null;

  const vw = window.innerWidth;
  const vh = window.innerHeight;
  const tooltipLeft = rect
    ? Math.min(Math.max(12, rect.left), Math.max(12, vw - TOOLTIP_W - 12))
    : Math.max(12, (vw - TOOLTIP_W) / 2);
  const preferBelow = rect ? rect.top + rect.height + 12 + TOOLTIP_EST_H <= vh : true;
  const tooltipTop = rect
    ? preferBelow
      ? Math.min(vh - TOOLTIP_EST_H - 12, rect.top + rect.height + 12)
      : Math.max(12, rect.top - TOOLTIP_EST_H - 12)
    : Math.max(12, (vh - TOOLTIP_EST_H) / 2);

  const isLast = stepIdx === STUDIO_TOUR_STEPS.length - 1;

  return createPortal(
    <div role="dialog" aria-modal="true" aria-label="스튜디오 사용법 안내" className="fixed inset-0 z-[60]">
      {rect ? (
        <>
          <div className="fixed inset-0 bg-transparent" onClick={() => finishTour(true)} />
          <div
            aria-hidden="true"
            style={{
              left: rect.left,
              top: rect.top,
              width: rect.width,
              height: rect.height,
              boxShadow: "0 0 0 9999px rgba(0, 0, 0, 0.68)",
            }}
            className="pointer-events-none fixed rounded border-2 border-primary transition-all duration-150"
          />
        </>
      ) : (
        <div className="fixed inset-0 bg-black/70" onClick={() => finishTour(true)} />
      )}

      <div
        ref={dialogRef}
        style={{ left: tooltipLeft, top: tooltipTop, width: Math.min(TOOLTIP_W, vw - 24) }}
        className="fixed rounded border border-border bg-card p-4 shadow-elevation-3 space-y-3"
      >
        <div className="flex items-start justify-between gap-2">
          <div className="space-y-0.5">
            <div className="text-[10px] font-mono text-primary">
              {stepIdx + 1} / {STUDIO_TOUR_STEPS.length}
            </div>
            <h3 className="text-sm font-bold text-foreground">{currentStep.title}</h3>
          </div>
          <button
            type="button"
            onClick={() => finishTour(true)}
            aria-label="튜토리얼 닫기"
            className="p-1 rounded text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <X className="w-4 h-4" />
          </button>
        </div>

        <p className="text-xs text-muted-foreground leading-relaxed">{currentStep.description}</p>

        <div className="flex items-center justify-between gap-2 pt-1">
          <button
            type="button"
            onClick={() => finishTour(true)}
            className="text-[11px] text-muted-foreground hover:text-foreground underline-offset-2 hover:underline"
          >
            건너뛰기
          </button>
          <div className="flex items-center gap-1.5">
            {stepIdx > 0 && (
              <Button type="button" variant="outline" size="sm" onClick={() => setStepIdx((i) => i - 1)} className="h-7 text-xs">
                이전
              </Button>
            )}
            <Button
              ref={primaryBtnRef}
              type="button"
              size="sm"
              onClick={() => (isLast ? finishTour(true) : setStepIdx((i) => i + 1))}
              className="h-7 text-xs"
            >
              {isLast ? "완료" : "다음"}
            </Button>
          </div>
        </div>
      </div>
    </div>,
    document.body
  );
}
