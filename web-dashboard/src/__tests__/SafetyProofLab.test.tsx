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

  it("3개 시나리오 탭 전환과 기존 위험/Ru-Beacon 보호 스탬프 판정을 정확히 전환해야 한다", () => {
    const { container } = render(<SafetyProofLab />);

    // 기본: 위험 명령 차단 + 보호 모드
    expect(screen.getByText("원천 차단 · 서버 정상 가동")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "기존 방식 (위험)" }));
    expect(screen.getByText("콘솔 장악 · 서버 종료 위험")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "/stop 명령 보내기" }));
    expect(screen.getByText(/\/stop 명령이 서버 콘솔로/)).toBeDefined();

    // 키보드 ArrowRight -> 출석 연타 방어
    const cmdTab = screen.getByRole("tab", { name: "위험 명령 차단" });
    fireEvent.keyDown(cmdTab, { key: "ArrowRight" });
    const dupTab = screen.getByRole("tab", { name: "출석 연타 방어" });
    expect(dupTab.getAttribute("aria-selected")).toBe("true");
    expect(document.activeElement).toBe(dupTab);
    expect(screen.getByText("3회 중복 지급 · 서버 경제 붕괴")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "Ru-Beacon 보호" }));
    expect(screen.getByText("1인 1회만 정확 지급")).toBeDefined();

    // 클릭 -> 서버 렉 격리
    fireEvent.click(screen.getByRole("tab", { name: "서버 렉 격리" }));
    expect(screen.getByText("게임 화면 쾌적 유지")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "기존 방식 (위험)" }));
    expect(screen.getByText("서버 렉 · 블록 씹힘 발생")).toBeDefined();

    const text = container.textContent || "";
    expect(text).not.toContain("Redis");
    expect(text).not.toContain("코루틴");
    expect(text).not.toContain("LMAX");
    expect(text).not.toContain("0.00ms");
  });
});
