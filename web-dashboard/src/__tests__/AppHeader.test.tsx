import React from "react";
import { describe, it, expect } from "vitest";
import { render, screen } from "@testing-library/react";
import { AppHeader } from "@/components/layout/AppHeader";

describe("AppHeader", () => {
  it("홈 링크, 장식용 로고 aria-hidden, 슬롯과 테마 토글을 렌더링해야 한다", () => {
    const { container } = render(
      <AppHeader
        maxWidth="6xl"
        brandLabel="Ru-Beacon"
        context={<span data-testid="ctx">길드명</span>}
        nav={<a href="#demo">전후 비교</a>}
        actions={<button type="button">액션</button>}
      />
    );

    const homeLink = screen.getByRole("link", { name: "Ru-Beacon" });
    expect(homeLink.getAttribute("href")).toBe("/");
    const svg = container.querySelector("svg");
    expect(svg?.getAttribute("aria-hidden")).toBe("true");
    expect(svg?.getAttribute("aria-label")).toBeNull();
    expect(screen.getByTestId("ctx").textContent).toBe("길드명");
    expect(screen.getByRole("link", { name: "전후 비교" })).toBeDefined();
    expect(screen.getByRole("button", { name: "액션" })).toBeDefined();
    expect(screen.getByRole("button", { name: /모드로 전환/ })).toBeDefined();
  });
});
