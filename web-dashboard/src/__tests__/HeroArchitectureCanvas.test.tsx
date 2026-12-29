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

  it("박스 없는 다이아 불릿 버튼 3개를 렌더링하고 클릭 강조·토글 복원과 중복 문구 제거를 검증해야 한다", () => {
    const { container } = render(<HeroArchitectureCanvas />);

    expect(container.textContent).not.toContain("항목을 눌러 흐름 확인");
    expect(container.textContent).not.toContain("서버 렉 없음");

    const noticeBtn = screen.getByRole("button", { name: "축하 알림" });
    const roleBtn = screen.getByRole("button", { name: "역할 부여" });
    const rewardBtn = screen.getByRole("button", { name: "보상 지급" });

    for (const btn of [noticeBtn, roleBtn, rewardBtn]) {
      expect(btn.className).not.toContain("border ");
      expect(btn.className).not.toContain("bg-card");
      expect(btn.querySelector(".rotate-45")).not.toBeNull();
    }

    fireEvent.click(roleBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("true");
    expect(noticeBtn.className).toContain("opacity-40");
    expect(rewardBtn.className).toContain("opacity-40");

    // 다시 클릭하면 강조가 해제되고 모든 항목이 선명해진다.
    fireEvent.click(roleBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("false");
    expect(noticeBtn.className).toContain("opacity-100");
    expect(rewardBtn.className).toContain("opacity-100");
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
    // 뚜껑 결함(sp.y > 0.26)과 GLSL ES 3.00 예약어(active) 제거를 회귀 검증한다.
    expect(src).not.toContain("sp.y > 0.26");
    expect(src).not.toMatch(/\bbool\s+active\b/);

    rafSpy.mockRestore();
    moDisconnect.mockRestore();
  });
});
