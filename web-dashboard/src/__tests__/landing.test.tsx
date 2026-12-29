import { describe, it, expect, vi, beforeAll, beforeEach } from "vitest";
import React from "react";
import { render, screen, fireEvent } from "@testing-library/react";
import LandingPage from "../app/page";
import { LANDING_COPY_KO } from "@/content/landing-copy";
import * as funnel from "@/lib/funnel";

vi.mock("@/lib/funnel", () => ({
  trackFunnelStage: vi.fn(),
}));

beforeAll(() => {
  Object.defineProperty(window, "matchMedia", {
    writable: true,
    value: vi.fn().mockImplementation((query) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })),
  });
});

beforeEach(() => {
  vi.clearAllMocks();
});

describe("LandingPage v0.2.0 (stepsound 4-section layout)", () => {
  it("4단 구조 카피와 단일 Primary CTA(/app)를 렌더링하고 LANDING_VIEW 퍼널 이벤트를 호출해야 한다", () => {
    const { container } = render(<LandingPage />);

    expect(screen.getByText(LANDING_COPY_KO.hero.headline)).toBeDefined();
    expect(screen.getByText(LANDING_COPY_KO.demo.title)).toBeDefined();
    expect(screen.getByText(LANDING_COPY_KO.faq.title)).toBeDefined();
    expect(screen.getByText(LANDING_COPY_KO.closing.headline)).toBeDefined();

    const ctas = screen.getAllByRole("link", { name: LANDING_COPY_KO.hero.cta });
    expect(ctas.length).toBe(3);
    for (const cta of ctas) {
      expect(cta.getAttribute("href")).toBe("/app");
    }
    expect(ctas[2].className).toContain("focus-visible:ring-background");
    expect(container.querySelectorAll("p.sr-only").length).toBe(0);

    expect(container.querySelectorAll("details.faq-item").length).toBe(4);
    expect(container.querySelectorAll("summary h1, summary h2, summary h3, summary h4").length).toBe(0);
    const h1 = screen.getByRole("heading", { level: 1 });
    expect(h1.textContent).toBe(LANDING_COPY_KO.hero.headline);
    expect(h1.className).toContain("xl:text-[3.35rem]");
    const aside = screen.getByLabelText("Ru-Beacon 연동 경로 구조도");
    expect(aside).toBeDefined();
    const roleBtn = screen.getByRole("button", { name: "역할 부여" });
    const noticeBtn = screen.getByRole("button", { name: "축하 알림" });
    const rewardBtn = screen.getByRole("button", { name: "보상 지급" });
    fireEvent.click(roleBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("true");
    fireEvent.click(noticeBtn);
    expect(noticeBtn.getAttribute("aria-pressed")).toBe("true");
    expect(roleBtn.getAttribute("aria-pressed")).toBe("false");
    fireEvent.click(rewardBtn);
    expect(rewardBtn.getAttribute("aria-pressed")).toBe("true");
    expect(noticeBtn.getAttribute("aria-pressed")).toBe("false");
    expect(screen.getByText("말로만 안전하다고 하지 않습니다")).toBeDefined();
    expect(screen.getByRole("tab", { name: "위험 명령 차단" })).toBeDefined();
    expect(screen.getByRole("tab", { name: "출석 연타 방어" })).toBeDefined();
    expect(screen.getByRole("tab", { name: "서버 렉 격리" })).toBeDefined();
    const compareTable = screen.getByRole("table", { name: LANDING_COPY_KO.comparisonTable.caption });
    expect(compareTable.querySelectorAll("tbody tr").length).toBe(5);
    expect(compareTable.querySelector("thead th:nth-child(2)")?.textContent).toContain("Ru-Beacon");
    expect(screen.getByText("Discord 계정 로그인")).toBeDefined();
    const footer = screen.getByRole("contentinfo");
    expect(footer.textContent).toContain("AGPL-3.0");
    expect(footer.textContent).toContain("Mojang 또는 Microsoft의 공식 승인·제휴 제품이 아닙니다");
    expect(footer.querySelector('a[href="/app"]')?.textContent).toBe("대시보드 열기");
    expect(container.querySelector(".motion-safe\\:animate-pulse")).not.toBeNull();
    expect(funnel.trackFunnelStage).toHaveBeenCalledWith("LANDING_VIEW");
  });

  it("구버전 허위 스펙·BeaconStage·내부 인프라명·난해한 개발 용어가 노출되지 않아야 한다", () => {
    const { container } = render(<LandingPage />);
    const text = container.textContent || "";
    expect(text).not.toContain("LMAX");
    expect(text).not.toContain("0.00ms");
    expect(text).not.toContain("0.08ms");
    expect(text).not.toContain("45ms");
    expect(text).not.toContain("BeaconStage");
    expect(text).not.toContain("Redis");
    expect(text).not.toContain("코루틴");
    expect(text).not.toContain("WSS BRIDGE");
    expect(text).not.toContain("minecraft.player.level_up");
    expect(text).not.toContain("modal_apply");
    expect(text).not.toContain("attend_claim_btn");
    expect(text).not.toContain("PLATFORM_ADMIN_SECRET");
    expect(text).not.toContain("funnel_events");
  });
});
