import React from "react";
import fs from "fs";
import path from "path";
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { SafetyBeaconCanvas } from "@/components/landing/SafetyBeaconCanvas";

describe("SafetyBeaconCanvas", () => {
  const originalGetContext = HTMLCanvasElement.prototype.getContext;
  const originalMatchMedia = window.matchMedia;

  beforeEach(() => {
    vi.clearAllMocks();
    // jsdom은 WebGL2 및 2D 캔버스 컨텍스트를 기본 구현하지 않으므로 null 폴백 안전성을 함께 검증한다.
    HTMLCanvasElement.prototype.getContext = vi.fn().mockReturnValue(null) as typeof originalGetContext;
  });

  afterEach(() => {
    HTMLCanvasElement.prototype.getContext = originalGetContext;
    window.matchMedia = originalMatchMedia;
  });

  it("3종 시나리오와 보호/비보호 상태마다 의미 있는 aria-label을 노출해야 한다", () => {
    const { rerender } = render(
      <SafetyBeaconCanvas scene="command" protectedMode actionSeq={0} commandLabel="/op" />,
    );
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("/op");
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("방벽에 막혀");

    rerender(<SafetyBeaconCanvas scene="command" protectedMode={false} actionSeq={1} commandLabel="/stop" />);
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("/stop");
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("관통");

    rerender(<SafetyBeaconCanvas scene="duplicate" protectedMode actionSeq={2} />);
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("잠금 벽");

    rerender(<SafetyBeaconCanvas scene="duplicate" protectedMode={false} actionSeq={3} />);
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("과부하");

    rerender(<SafetyBeaconCanvas scene="lag" protectedMode actionSeq={4} />);
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("외곽 분리 링");

    rerender(<SafetyBeaconCanvas scene="lag" protectedMode={false} actionSeq={5} />);
    expect(screen.getByRole("img").getAttribute("aria-label")).toContain("렉이 발생");
  });

  it("포인터 드래그 이벤트를 예외 없이 처리하고 reduced-motion에서는 requestAnimationFrame을 호출하지 않아야 한다", () => {
    const rafSpy = vi.spyOn(window, "requestAnimationFrame");
    const cancelSpy = vi.spyOn(window, "cancelAnimationFrame");

    window.matchMedia = vi.fn().mockImplementation((query: string) => ({
      matches: query.includes("prefers-reduced-motion"),
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }));

    const { unmount } = render(<SafetyBeaconCanvas scene="command" protectedMode actionSeq={0} />);
    const canvas = screen.getByRole("img");

    fireEvent.pointerDown(canvas, { clientX: 100, clientY: 80, pointerId: 1 });
    fireEvent.pointerMove(canvas, { clientX: 160, clientY: 110, pointerId: 1 });
    fireEvent.pointerUp(canvas, { clientX: 160, clientY: 110, pointerId: 1 });

    expect(rafSpy).not.toHaveBeenCalled();
    unmount();
    expect(cancelSpy).not.toHaveBeenCalled();

    rafSpy.mockRestore();
    cancelSpy.mockRestore();
  });

  it("일반 모션 환경에서는 언마운트 시 애니메이션 프레임과 MutationObserver를 정리해야 한다", () => {
    const rafSpy = vi.spyOn(window, "requestAnimationFrame").mockReturnValue(42);
    const cancelSpy = vi.spyOn(window, "cancelAnimationFrame");
    const disconnectSpy = vi.spyOn(MutationObserver.prototype, "disconnect");

    window.matchMedia = vi.fn().mockImplementation((query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }));

    const { unmount } = render(<SafetyBeaconCanvas scene="lag" protectedMode actionSeq={0} />);
    expect(rafSpy).toHaveBeenCalledTimes(1);

    unmount();
    expect(cancelSpy).toHaveBeenCalledWith(42);
    expect(disconnectSpy).toHaveBeenCalled();

    rafSpy.mockRestore();
    cancelSpy.mockRestore();
    disconnectSpy.mockRestore();
    // 오른손 좌표계(cross(fwd, up))를 유지해 -X 입력이 좌측, +X 비콘이 우측에 배치되도록 검증한다.
    const src = fs.readFileSync(
      path.resolve(__dirname, "../components/landing/SafetyBeaconCanvas.tsx"),
      "utf-8",
    );
    expect(src).toContain("cross(fwd, vec3(0.0, 1.0, 0.0))");
    expect(src).toContain("cross(right, fwd)");
    expect(src).toContain("frameAccum >= 0.05");
  });
});
