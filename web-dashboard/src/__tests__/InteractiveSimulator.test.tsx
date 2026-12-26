import { describe, it, expect, vi, beforeEach } from "vitest";
import React from "react";
import { render, screen, fireEvent } from "@testing-library/react";
import { InteractiveSimulator } from "../components/landing/InteractiveSimulator";
import * as funnel from "@/lib/funnel";

vi.mock("@/lib/funnel", () => ({
  trackFunnelStage: vi.fn(),
}));

describe("InteractiveSimulator Before/After Demo", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("Before/After 탭 전환과 3개 시나리오 클릭 시 예시 안내와 퍼널 이벤트를 기록해야 한다", () => {
    render(<InteractiveSimulator />);

    expect(screen.getByText("실제 Discord 전송 아님 · 체험 시연")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "출석 버튼 클릭" }));
    expect(screen.getByText("일일 출석 보상 지급 완료")).toBeDefined();
    expect(funnel.trackFunnelStage).toHaveBeenCalledWith("DEMO_INTERACT", { metadata: { scenario: "attend_btn" } });

    fireEvent.click(screen.getByRole("button", { name: "신청 모달 제출" }));
    expect(screen.getByText("화이트리스트 신청 처리 완료")).toBeDefined();

    fireEvent.click(screen.getByRole("tab", { name: "기존 방식 보기" }));
    expect(screen.getByText(/알림봇·연동봇·채팅봇·출석봇/)).toBeDefined();
    expect(screen.getByText("구성 복잡도 비교 (사실 기준)")).toBeDefined();
    expect(screen.getByText("4-5개 개별 운영")).toBeDefined();
  });
});
