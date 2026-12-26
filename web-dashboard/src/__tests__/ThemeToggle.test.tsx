import React from "react";
import { describe, it, expect, beforeEach, vi } from "vitest";
import { render, screen, fireEvent, act } from "@testing-library/react";
import { ThemeToggle } from "@/components/ui/ThemeToggle";

describe("ThemeToggle", () => {
  let changeListener: ((event: MediaQueryListEvent) => void) | null = null;

  beforeEach(() => {
    localStorage.clear();
    document.documentElement.classList.remove("dark");
    changeListener = null;

    Object.defineProperty(window, "matchMedia", {
      configurable: true,
      writable: true,
      value: (query: string) => ({
        matches: true,
        media: query,
        onchange: null,
        addListener() {},
        removeListener() {},
        addEventListener: (_type: string, cb: (event: MediaQueryListEvent) => void) => {
          changeListener = cb;
        },
        removeEventListener: vi.fn(),
        dispatchEvent: () => false,
      }),
    });
  });

  it("클릭 시 다크/라이트 클래스, localStorage, aria-pressed를 전환해야 한다", () => {
    render(<ThemeToggle />);
    const button = screen.getByRole("button", { name: "라이트 모드로 전환" });
    expect(button.getAttribute("aria-pressed")).toBe("true");
    expect(document.documentElement.classList.contains("dark")).toBe(true);

    fireEvent.click(button);
    expect(document.documentElement.classList.contains("dark")).toBe(false);
    expect(localStorage.getItem("theme")).toBe("light");
    expect(button.getAttribute("aria-pressed")).toBe("false");
    expect(button.getAttribute("aria-label")).toBe("다크 모드로 전환");
  });

  it("사용자 저장값이 없으면 OS color-scheme change 이벤트를 반영해야 한다", () => {
    render(<ThemeToggle />);
    expect(document.documentElement.classList.contains("dark")).toBe(true);
    expect(changeListener).not.toBeNull();

    act(() => {
      changeListener?.({ matches: false } as MediaQueryListEvent);
    });
    expect(document.documentElement.classList.contains("dark")).toBe(false);

    // 수동 저장 이후에는 OS 변경이 덮어쓰지 않아야 함
    localStorage.setItem("theme", "light");
    act(() => {
      changeListener?.({ matches: true } as MediaQueryListEvent);
    });
    expect(document.documentElement.classList.contains("dark")).toBe(false);
  });
});
