import React from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { SafetyProofLab } from "@/components/landing/SafetyProofLab";

vi.mock("@/lib/funnel", () => ({
  trackFunnelStage: vi.fn(),
}));

describe("SafetyProofLab 2-state visual proof", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("3개 시나리오 탭 전환과 기존 위험/Ru-Beacon 보호 스탬프·앵커 라벨·콘솔 출력을 정확히 전환해야 한다", () => {
    const { container } = render(<SafetyProofLab />);

    const tablist = screen.getByRole("tablist", { name: "안전성 시연 항목" });
    expect(tablist.className).toContain("overflow-y-hidden");

    expect(screen.getByText(/동작 원리 시연 · 실측 수치 아님/)).toBeDefined();

    // 기본: 위험 명령 차단 + 보호 모드
    expect(screen.getByText("원천 차단 · 서버 정상 가동")).toBeDefined();
    expect(screen.getByText("Discord 입력: /op")).toBeDefined();
    expect(screen.getByText("플러그인 방벽 · 잠김")).toBeDefined();
    expect(screen.getByText(/\[RuBeacon\] 차단됨 — 위험 명령\(\/op\)/)).toBeDefined();

    const riskBtn = screen.getByRole("button", { name: "기존 방식 (위험)" });
    fireEvent.click(riskBtn);
    expect(riskBtn.className).toContain("border-destructive");
    expect(riskBtn.className).not.toContain("bg-destructive");
    const riskStamp = screen.getByText("콘솔 장악 · 서버 종료 위험");
    expect(riskStamp.className).toContain("border-destructive");
    expect(riskStamp.className).not.toContain("bg-destructive");
    expect(screen.getByText("방벽 없음 · 열림")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "/stop 명령 보내기" }));
    expect(screen.getByText(/\/stop 명령이 서버 콘솔로/)).toBeDefined();
    expect(screen.getByText("Discord 입력: /stop")).toBeDefined();
    expect(screen.getByText(/\[Server\] 경고 — 검증 없이 \/stop/)).toBeDefined();

    // 키보드 ArrowRight -> 출석 연타 방어
    const cmdTab = screen.getByRole("tab", { name: "위험 명령 차단" });
    fireEvent.keyDown(cmdTab, { key: "ArrowRight" });
    const dupTab = screen.getByRole("tab", { name: "출석 연타 방어" });
    expect(dupTab.getAttribute("aria-selected")).toBe("true");
    expect(document.activeElement).toBe(dupTab);
    expect(screen.getByText("3회 중복 지급 · 서버 경제 붕괴")).toBeDefined();
    expect(screen.getByText("잠금 없음")).toBeDefined();
    expect(screen.getByText(/\[Server\] 중복 지급/)).toBeDefined();

    fireEvent.click(screen.getByRole("button", { name: "Ru-Beacon 보호" }));
    expect(screen.getByText("1인 1회만 정확 지급")).toBeDefined();
    expect(screen.getByText("1인 1회 잠금 링")).toBeDefined();
    expect(screen.getByText(/\[RuBeacon\] 1회만 지급/)).toBeDefined();

    // Home/End 키보드 탭 이동 -> 서버 렉 격리 / 위험 명령 차단
    fireEvent.keyDown(dupTab, { key: "End" });
    const lagTab = screen.getByRole("tab", { name: "서버 렉 격리" });
    expect(lagTab.getAttribute("aria-selected")).toBe("true");
    expect(document.activeElement).toBe(lagTab);
    expect(screen.getByText("게임 화면 쾌적 유지")).toBeDefined();
    expect(screen.getByText("외곽 통신 링 분리")).toBeDefined();
    expect(screen.getByText("내 서버 · 20.0 TPS")).toBeDefined();
    expect(screen.getByText(/\[RuBeacon\] 20\.0 TPS 유지/)).toBeDefined();

    fireEvent.keyDown(lagTab, { key: "Home" });
    expect(screen.getByRole("tab", { name: "위험 명령 차단" }).getAttribute("aria-selected")).toBe("true");
    fireEvent.click(lagTab);

    fireEvent.click(screen.getByRole("button", { name: "기존 방식 (위험)" }));
    expect(screen.getByText("서버 렉 · 블록 씹힘 발생")).toBeDefined();
    expect(screen.getByText("게임 코어와 충돌")).toBeDefined();
    expect(screen.getByText("내 서버 · 9.4 TPS (렉)")).toBeDefined();
    expect(screen.getByText(/\[Server\] 과부하 경고/)).toBeDefined();

    const text = container.textContent || "";
    expect(text).not.toContain("Redis");
    expect(text).not.toContain("코루틴");
    expect(text).not.toContain("LMAX");
    expect(text).not.toContain("0.00ms");
    expect(text).not.toContain("0.08ms");
    expect(text).not.toContain("45ms");
    expect(text).not.toContain("BeaconStage");
    expect(text).not.toContain("WSS BRIDGE");
  });
});
