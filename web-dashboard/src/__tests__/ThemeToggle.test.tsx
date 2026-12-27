import React from "react";
import { describe, it, expect, beforeEach } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { ThemeToggle } from "@/components/ui/ThemeToggle";

describe("ThemeToggle", () => {
  beforeEach(() => {
    localStorage.clear();
    document.documentElement.classList.remove("dark");

    // OS가 라이트 모드여도 서비스 기본 테마는 다크 모드로 열려야 함
    Object.defineProperty(window, "matchMedia", {
      configurable: true,
      writable: true,
      value: (query: string) => ({
        matches: false,
        media: query,
        onchange: null,
        addListener() {},
        removeListener() {},
        addEventListener() {},
        removeEventListener() {},
        dispatchEvent: () => false,
      }),
    });
  });

  it("저장된 테마가 없으면 OS 설정과 무관하게 기본 다크 모드로 시작하고 클릭 시 라이트 모드로 전환해야 한다", () => {
    render(<ThemeToggle />);
    const button = screen.getByRole("button", { name: "라이트 모드로 전환" });
    expect(button.getAttribute("aria-pressed")).toBe("true");
    expect(document.documentElement.classList.contains("dark")).toBe(true);
    expect(button.querySelector("svg")?.getAttribute("class")).toContain("w-4 h-4");

    fireEvent.click(button);
    expect(document.documentElement.classList.contains("dark")).toBe(false);
    expect(localStorage.getItem("theme")).toBe("light");
    expect(button.getAttribute("aria-pressed")).toBe("false");
    expect(button.getAttribute("aria-label")).toBe("다크 모드로 전환");
  });

  it("localStorage에 light가 저장되어 있으면 라이트 모드로 시작해야 한다", () => {
    localStorage.setItem("theme", "light");
    render(<ThemeToggle />);
    const button = screen.getByRole("button", { name: "다크 모드로 전환" });
    expect(button.getAttribute("aria-pressed")).toBe("false");
    expect(document.documentElement.classList.contains("dark")).toBe(false);
  });
});
