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
    const button = screen.getByRole("button", { name: "다크 모드" });
    expect(button.getAttribute("aria-pressed")).toBe("true");
    expect(button.getAttribute("title")).toBe("라이트 모드로 전환");
    expect(document.documentElement.classList.contains("dark")).toBe(true);
    expect(button.querySelector("svg")?.getAttribute("class")).toContain("w-4 h-4");

    fireEvent.click(button);
    expect(document.documentElement.classList.contains("dark")).toBe(false);
    expect(localStorage.getItem("theme")).toBe("light");
    expect(button.getAttribute("aria-pressed")).toBe("false");
    expect(button.getAttribute("title")).toBe("다크 모드로 전환");
  });

  it("localStorage에 light가 저장되어 있으면 라이트 모드로 시작해야 한다", () => {
    localStorage.setItem("theme", "light");
    render(<ThemeToggle />);
    const button = screen.getByRole("button", { name: "다크 모드" });
    expect(button.getAttribute("aria-pressed")).toBe("false");
    expect(document.documentElement.classList.contains("dark")).toBe(false);
  });

  it("localStorage 접근이 예외를 던져도 안전하게 테마 전환을 수행해야 한다", () => {
    const origGet = Storage.prototype.getItem;
    const origSet = Storage.prototype.setItem;
    Storage.prototype.getItem = () => { throw new Error("blocked"); };
    Storage.prototype.setItem = () => { throw new Error("blocked"); };
    try {
      render(<ThemeToggle />);
      const button = screen.getByRole("button", { name: "다크 모드" });
      expect(button.getAttribute("aria-pressed")).toBe("true");
      fireEvent.click(button);
      expect(button.getAttribute("aria-pressed")).toBe("false");
      expect(document.documentElement.classList.contains("dark")).toBe(false);
    } finally {
      Storage.prototype.getItem = origGet;
      Storage.prototype.setItem = origSet;
    }
  });
});
