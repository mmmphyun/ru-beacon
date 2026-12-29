import React from "react";
import fs from "fs";
import path from "path";
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { HeroArchitectureCanvas } from "@/components/landing/HeroArchitectureCanvas";

describe("HeroArchitectureCanvas", () => {
  const originalGetContext = HTMLCanvasElement.prototype.getContext;
  const originalMatchMedia = window.matchMedia;
  const originalIntersectionObserver = globalThis.IntersectionObserver;

  beforeEach(() => {
    vi.clearAllMocks();
    HTMLCanvasElement.prototype.getContext = vi.fn().mockReturnValue(null) as typeof originalGetContext;
  });

  afterEach(() => {
    HTMLCanvasElement.prototype.getContext = originalGetContext;
    window.matchMedia = originalMatchMedia;
    globalThis.IntersectionObserver = originalIntersectionObserver;
  });

  it("3개 출력 항목 클릭 시 흐름 설명과 aria-pressed를 전환하고 전체 보기로 복원해야 한다", () => {
    render(<HeroArchitectureCanvas />);

    expect(screen.getByText("서버 렉 없음")).toBeDefined();
    expect(screen.getByText("op·stop 자동 차단")).toBeDefined();

    const roleBtn = screen.getByRole("button", { name: /역할 부여/ });
    fireEvent.click(roleBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("true");
    expect(screen.getByText("조건 충족 → Discord 등급 역할 자동 부여")).toBeDefined();

    const rewardBtn = screen.getByRole("button", { name: /보상 지급/ });
    fireEvent.click(rewardBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("false");
    expect(rewardBtn.getAttribute("aria-pressed")).toBe("true");
    expect(screen.getByText("출석 버튼 클릭 → 인게임 다이아몬드 3개 안전 지급")).toBeDefined();

    fireEvent.click(screen.getByRole("button", { name: "전체 보기" }));
    expect(rewardBtn.getAttribute("aria-pressed")).toBe("false");
    expect(screen.getByText("서버 렉 없음")).toBeDefined();
  });

  it("reduced-motion에서는 rAF를 호출하지 않고 언마운트 시 옵저버를 정리해야 한다", () => {
    const rafSpy = vi.spyOn(window, "requestAnimationFrame");
    const moDisconnect = vi.spyOn(MutationObserver.prototype, "disconnect");
    const ioDisconnect = vi.fn();

    globalThis.IntersectionObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {
        ioDisconnect();
      }
      takeRecords() {
        return [];
      }
      root = null;
      rootMargin = "";
      thresholds = [];
    } as unknown as typeof IntersectionObserver;

    window.matchMedia = vi.fn().mockImplementation((query: string) => ({
      matches: query.includes("prefers-reduced-motion"),
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }));

    const { unmount } = render(<HeroArchitectureCanvas />);
    expect(rafSpy).not.toHaveBeenCalled();

    unmount();
    expect(moDisconnect).toHaveBeenCalled();
    expect(ioDisconnect).toHaveBeenCalled();

    const src = fs.readFileSync(
      path.resolve(__dirname, "../components/landing/HeroArchitectureCanvas.tsx"),
      "utf-8",
    );
    expect(src).toContain("cross(fwd, vec3(0.0, 1.0, 0.0))");
    expect(src).toContain("frameAccum >= 0.05");
    // GLSL ES 3.00 예약어(active) 사용으로 인한 셰이더 컴파일 실패를 방지한다.
    expect(src).not.toMatch(/\bbool\s+active\b/);

    rafSpy.mockRestore();
    moDisconnect.mockRestore();
  });
});
