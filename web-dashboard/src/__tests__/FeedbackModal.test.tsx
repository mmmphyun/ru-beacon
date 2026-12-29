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

  it("진단 스냅샷 옵트인 기본 활성화 및 체크 해제 시 null 전송을 보장해야 한다", async () => {
    vi.mocked(api.submitFeedback).mockResolvedValue({ status: "DELIVERED" });
    const snapshot = {
      activeTab: "workflow" as const,
      nodeCount: 5,
      edgeCount: 4,
      errorCount: 0,
      warningCount: 1,
      zoom: 0.9,
      viewport: "1440x900",
    };
    render(<FeedbackModal tenantId="t_1" getDiagnostics={() => snapshot} />);

    fireEvent.click(screen.getByRole("button", { name: /의견 보내기/ }));
    expect(screen.getByText(/블록 5개 · 연결 4개 · 오류 0\/경고 1 · 줌 0.9x · 1440x900/)).toBeDefined();
    const checkbox = screen.getByLabelText(/현재 화면 상태 정보 함께 보내기/) as HTMLInputElement;
    expect(checkbox.checked).toBe(true);

    fireEvent.change(screen.getByLabelText("내용"), { target: { value: "진단 정보 포함 테스트입니다." } });
    fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));
    await waitFor(() => {
      expect(api.submitFeedback).toHaveBeenCalledWith(expect.objectContaining({ diagnostics: snapshot }));
    });

    fireEvent.click(screen.getByRole("button", { name: /의견 보내기/ }));
    fireEvent.click(screen.getByLabelText(/현재 화면 상태 정보 함께 보내기/));
    fireEvent.change(screen.getByLabelText("내용"), { target: { value: "진단 정보 제외 테스트입니다." } });
    fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));
    await waitFor(() => {
      expect(api.submitFeedback).toHaveBeenLastCalledWith(expect.objectContaining({ diagnostics: null }));
    });
  });

  it("Ctrl+V 및 파일 선택 이미지 첨부·제거(revokeObjectURL)·SVG/2MB 초과 차단·실패 시 초안 보존이 동작해야 한다", async () => {
    const origCreate = URL.createObjectURL;
    const origRevoke = URL.revokeObjectURL;
    const createSpy = vi.fn(() => "blob:mock-preview-1");
    const revokeSpy = vi.fn();
    Object.defineProperty(URL, "createObjectURL", { value: createSpy, configurable: true, writable: true });
    Object.defineProperty(URL, "revokeObjectURL", { value: revokeSpy, configurable: true, writable: true });

    try {
      vi.mocked(api.submitFeedback).mockRejectedValueOnce(new api.ApiError(429, "요청이 너무 많습니다."));
      render(<FeedbackModal tenantId="t_1" />);
      fireEvent.click(screen.getByRole("button", { name: /의견 보내기/ }));

      const fileInput = document.getElementById("feedback-screenshot") as HTMLInputElement;
      // sr-only + peer로 키보드 포커스 링 및 접근성 유지(display:none 금지)
      expect(fileInput.className).toContain("sr-only");
      expect(fileInput.className).toContain("peer");
      const fileLabel = document.querySelector('label[for="feedback-screenshot"]');
      expect(fileLabel?.className).toContain("peer-focus-visible:ring-2");

      // SVG 차단
      const svgFile = new File(["<svg></svg>"], "evil.svg", { type: "image/svg+xml" });
      fireEvent.change(fileInput, { target: { files: [svgFile] } });
      expect(await screen.findByText(/PNG, JPEG, WEBP/)).toBeDefined();

      // 2MB 초과 차단
      const bigFile = new File([new Uint8Array(2 * 1024 * 1024 + 1)], "huge.png", { type: "image/png" });
      fireEvent.change(fileInput, { target: { files: [bigFile] } });
      expect(await screen.findByText(/2MB 이하 1장/)).toBeDefined();

      // Ctrl+V 붙여넣기 정상 첨부
      const validPng = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], "paste.png", { type: "image/png" });
      const form = document.querySelector("dialog form")!;
      fireEvent.paste(form, {
        clipboardData: {
          items: [{ kind: "file", type: "image/png", getAsFile: () => validPng }],
        },
      });
      expect(await screen.findByAltText("첨부한 화면 캡처 미리보기")).toBeDefined();
      expect(createSpy).toHaveBeenCalledWith(validPng);

      // 429 실패 시 텍스트와 첨부 이미지 모두 보존
      fireEvent.change(screen.getByLabelText("내용"), { target: { value: "화면 캡처와 함께 보냅니다." } });
      fireEvent.click(screen.getByRole("button", { name: "피드백 전송" }));
      await waitFor(() => {
        expect(api.submitFeedback).toHaveBeenCalledWith(expect.objectContaining({ screenshot: validPng }));
        expect(screen.getByRole("alert").textContent).toContain("요청이 너무 많습니다.");
      });
      expect(screen.getByAltText("첨부한 화면 캡처 미리보기")).toBeDefined();
      expect((screen.getByLabelText("내용") as HTMLTextAreaElement).value).toBe("화면 캡처와 함께 보냅니다.");

      // 제거 버튼 클릭 시 revokeObjectURL 호출
      fireEvent.click(screen.getByRole("button", { name: "첨부 이미지 제거" }));
      expect(revokeSpy).toHaveBeenCalledWith("blob:mock-preview-1");
      expect(screen.queryByAltText("첨부한 화면 캡처 미리보기")).toBeNull();
    } finally {
      Object.defineProperty(URL, "createObjectURL", { value: origCreate, configurable: true, writable: true });
      Object.defineProperty(URL, "revokeObjectURL", { value: origRevoke, configurable: true, writable: true });
    }
  });
});
