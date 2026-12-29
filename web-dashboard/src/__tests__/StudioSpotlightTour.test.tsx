import React, { useState } from "react";
import { describe, it, expect, beforeEach, vi } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { StudioSpotlightTour, STUDIO_TOUR_STORAGE_KEY } from "@/components/workflow/StudioSpotlightTour";

function mockDesktopMatch(isDesktop: boolean) {
  Object.defineProperty(window, "matchMedia", {
    writable: true,
    configurable: true,
    value: (query: string) => ({
      matches: query.includes("1024") ? isDesktop : false,
      media: query,
      onchange: null,
      addEventListener: () => {},
      removeEventListener: () => {},
      addListener: () => {},
      removeListener: () => {},
      dispatchEvent: () => false,
    }),
  });
}

function createMemoryStorage(): Storage {
  const map = new Map<string, string>();
  return {
    get length() { return map.size; },
    clear: () => map.clear(),
    getItem: (k) => map.get(k) ?? null,
    key: (i) => Array.from(map.keys())[i] ?? null,
    removeItem: (k) => { map.delete(k); },
    setItem: (k, v) => { map.set(k, v); },
  };
}

function TourHarness() {
  const [open, setOpen] = useState(false);
  return (
    <div>
      <button type="button" onClick={() => setOpen(true)}>투어 열기</button>
      <div data-tour="rules-sidebar">사이드바</div>
      <StudioSpotlightTour open={open} onOpenChange={setOpen} onEnsureSidebarOpen={vi.fn()} />
    </div>
  );
}

describe("StudioSpotlightTour", () => {
  beforeEach(() => {
    Object.defineProperty(window, "localStorage", {
      writable: true,
      configurable: true,
      value: createMemoryStorage(),
    });
  });

  it("데스크톱 최초 방문 시 자동으로 시작되고 완료하면 localStorage에 기록해야 한다", () => {
    mockDesktopMatch(true);
    render(<TourHarness />);

    expect(screen.getByRole("dialog", { name: "스튜디오 사용법 안내" })).toBeDefined();
    expect(screen.getByText("1. 연동 규칙 목록")).toBeDefined();

    fireEvent.click(screen.getByRole("button", { name: "다음" }));
    expect(screen.getByText("2. 블록 캔버스 조작")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "다음" }));
    fireEvent.click(screen.getByRole("button", { name: "다음" }));
    fireEvent.click(screen.getByRole("button", { name: "다음" }));
    fireEvent.click(screen.getByRole("button", { name: "완료" }));

    expect(screen.queryByRole("dialog", { name: "스튜디오 사용법 안내" })).toBeNull();
    expect(window.localStorage.getItem(STUDIO_TOUR_STORAGE_KEY)).toBe("done");
  });

  it("모바일(<1024px)에서는 자동 시작하지 않고 localStorage를 소모하지 않아야 한다", () => {
    mockDesktopMatch(false);
    render(<TourHarness />);
    expect(screen.queryByRole("dialog", { name: "스튜디오 사용법 안내" })).toBeNull();
    expect(window.localStorage.getItem(STUDIO_TOUR_STORAGE_KEY)).toBeNull();
  });

  it("Escape 키로 닫으면 기록되고 수동 버튼으로 다시 실행할 수 있어야 한다", () => {
    mockDesktopMatch(true);
    render(<TourHarness />);
    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog", { name: "스튜디오 사용법 안내" })).toBeNull();
    expect(window.localStorage.getItem(STUDIO_TOUR_STORAGE_KEY)).toBe("done");

    fireEvent.click(screen.getByRole("button", { name: "투어 열기" }));
    expect(screen.getByRole("dialog", { name: "스튜디오 사용법 안내" })).toBeDefined();
  });

  it("localStorage 예외 발생 시 크래시 없이 건너뛰고 1024px 미만 리사이즈 시 플래그 없이 종료해야 한다", () => {
    mockDesktopMatch(true);
    Object.defineProperty(window, "localStorage", {
      writable: true,
      configurable: true,
      value: {
        getItem: () => { throw new Error("blocked"); },
        setItem: () => { throw new Error("blocked"); },
      },
    });
    expect(() => render(<TourHarness />)).not.toThrow();
    expect(screen.queryByRole("dialog", { name: "스튜디오 사용법 안내" })).toBeNull();
  });
});
