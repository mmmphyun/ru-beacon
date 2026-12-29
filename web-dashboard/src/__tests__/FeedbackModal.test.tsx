import React from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { FeedbackModal } from "@/components/feedback/FeedbackModal";
import { trackFunnelStage } from "@/lib/funnel";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    submitFeedback: vi.fn(),
    sendFunnelEvent: vi.fn(),
  };
});

describe("FeedbackModal & trackFunnelStage", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    window.sessionStorage.clear();
  });

  it("네이티브 dialog 열기·길이 검증·전송 성공 토스트를 동작시켜야 한다", async () => {
    vi.mocked(api.submitFeedback).mockResolvedValueOnce({ status: "DELIVERED" });
    render(<FeedbackModal tenantId="t_1" />);

    fireEvent.click(screen.getByRole("button", { name: /의견 보내기/ }));
    const dialog = document.querySelector("dialog");
    expect(dialog?.hasAttribute("open")).toBe(true);
    expect(dialog?.getAttribute("role")).toBeNull();
    expect(dialog?.getAttribute("aria-modal")).toBeNull();
    const closeBtn = screen.getByRole("button", { name: "피드백 창 닫기" });
    expect(closeBtn.className).toContain("focus-visible:ring-2");

    const textarea = screen.getByLabelText("내용");
    fireEvent.change(textarea, { target: { value: "짧음" } });
    fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));
    expect(await screen.findByText(/5자 이상 2000자 이하/)).toBeDefined();
    expect(api.submitFeedback).not.toHaveBeenCalled();

    fireEvent.change(textarea, { target: { value: "워크플로우 저장이 잘 됩니다!" } });
    fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));

    await waitFor(() => {
      expect(api.submitFeedback).toHaveBeenCalledWith(
        expect.objectContaining({ category: "BUG", message: "워크플로우 저장이 잘 됩니다!", tenantId: "t_1" })
      );
      expect(screen.getByRole("status").textContent).toContain("#베타-피드백 채널로 전달되었습니다");
    });
  });

  it("variant=header 모드와 LOGGED_ONLY 상태 응답을 정확히 렌더링해야 한다", async () => {
    vi.mocked(api.submitFeedback).mockResolvedValueOnce({ status: "LOGGED_ONLY" });
    render(<FeedbackModal tenantId="t_1" variant="header" />);
    const btn = screen.getByRole("button", { name: /의견 보내기/ });
    expect(btn.getAttribute("data-tour")).toBe("feedback-trigger");
    expect(btn.className).not.toContain("fixed");

    fireEvent.click(btn);
    fireEvent.change(screen.getByLabelText("내용"), { target: { value: "헤더 버튼 테스트 의견입니다." } });
    fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));

    await waitFor(() => {
      expect(screen.getByRole("status").textContent).toContain("디스코드 채널 미연동");
    });
    expect(document.body.lastElementChild?.textContent).toContain("디스코드 채널 미연동");
  });

  it("429/502 오류 시 작성 중인 피드백 초안을 보존하고 XSS 문자열을 텍스트로만 처리해야 한다", async () => {
    vi.mocked(api.submitFeedback).mockRejectedValueOnce(new api.ApiError(429, "요청 한도를 초과했습니다."));
    const xssDraft = '<script>alert("xss")</script> 버그가 있습니다.';
    const { container } = render(<FeedbackModal tenantId="t_1" />);

    fireEvent.click(screen.getByRole("button", { name: /의견 보내기/ }));
    const textarea = screen.getByLabelText("내용") as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: xssDraft } });
    fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));

    await waitFor(() => {
      expect(screen.getByRole("alert").textContent).toContain("요청 한도를 초과했습니다.");
    });
    expect(textarea.value).toBe(xssDraft);
    expect(container.querySelector("script")).toBeNull();
  });

  it("trackFunnelStage는 동일 세션·단계 중복 전송을 차단하고 오류 시 예외를 던지지 않아야 한다", async () => {
    vi.mocked(api.sendFunnelEvent).mockResolvedValueOnce(true);
    expect(await trackFunnelStage("LANDING_VIEW")).toBe(true);
    expect(await trackFunnelStage("LANDING_VIEW")).toBe(false);
    expect(api.sendFunnelEvent).toHaveBeenCalledTimes(1);

    vi.mocked(api.sendFunnelEvent).mockRejectedValueOnce(new Error("boom"));
    expect(await trackFunnelStage("DEMO_INTERACT")).toBe(false);
  });
});
