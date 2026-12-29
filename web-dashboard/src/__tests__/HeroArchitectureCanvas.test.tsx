import React from "react";
import fs from "fs";
import path from "path";
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, fireEvent, act } from "@testing-library/react";
import { HeroArchitectureCanvas } from "@/components/landing/HeroArchitectureCanvas";

const GLSL_RESERVED = [
  "active", "input", "output", "filter", "sample", "half", "fixed", "common", "partition",
  "resource", "patch", "asm", "class", "union", "enum", "typedef", "template", "this",
  "goto", "inline", "noinline", "public", "static", "extern", "external", "interface",
  "long", "short", "double", "unsigned", "superp", "sizeof", "cast", "namespace", "using",
];

function createMockWebGL2(opts?: { compileOk?: boolean }) {
  const compileOk = opts?.compileOk ?? true;
  let lost = false;
  const deleteShader = vi.fn();
  const deleteProgram = vi.fn();
  const gl = {
    VERTEX_SHADER: 1,
    FRAGMENT_SHADER: 2,
    COMPILE_STATUS: 3,
    LINK_STATUS: 4,
    COLOR_BUFFER_BIT: 5,
    TRIANGLES: 6,
    createShader: vi.fn((t: number) => ({ kind: t })),
    shaderSource: vi.fn(),
    compileShader: vi.fn(),
    getShaderParameter: vi.fn(() => compileOk),
    deleteShader,
    createProgram: vi.fn(() => ({ id: "prog" })),
    attachShader: vi.fn(),
    linkProgram: vi.fn(),
    getProgramParameter: vi.fn(() => compileOk),
    deleteProgram,
    useProgram: vi.fn(),
    getUniformLocation: vi.fn(() => ({})),
    viewport: vi.fn(),
    clearColor: vi.fn(),
    clear: vi.fn(),
    uniform2f: vi.fn(),
    uniform1f: vi.fn(),
    drawArrays: vi.fn(),
    isContextLost: vi.fn(() => lost),
    __setLost: (v: boolean) => { lost = v; },
  };
  return { gl, deleteShader, deleteProgram };
}

describe("HeroArchitectureCanvas", () => {
  const originalGetContext = HTMLCanvasElement.prototype.getContext;
  const originalMatchMedia = window.matchMedia;
  const originalIO = globalThis.IntersectionObserver;

  beforeEach(() => {
    vi.clearAllMocks();
    HTMLCanvasElement.prototype.getContext = vi.fn().mockReturnValue(null) as typeof originalGetContext;
  });

  afterEach(() => {
    HTMLCanvasElement.prototype.getContext = originalGetContext;
    window.matchMedia = originalMatchMedia;
    globalThis.IntersectionObserver = originalIO;
  });

  it("박스·opacity-40 없는 다이아 불릿 3개와 정투영 좌표 배치를 렌더링해야 한다", () => {
    const { container } = render(<HeroArchitectureCanvas />);

    expect(container.textContent).not.toContain("항목을 눌러 흐름 확인");
    expect(container.textContent).not.toContain("서버 렉 없음");

    const noticeBtn = screen.getByRole("button", { name: "축하 알림" });
    const roleBtn = screen.getByRole("button", { name: "역할 부여" });
    const rewardBtn = screen.getByRole("button", { name: "보상 지급" });

    expect(noticeBtn.className).toContain("sm:top-[29%]");
    expect(roleBtn.className).toContain("sm:top-[49%]");
    expect(rewardBtn.className).toContain("sm:top-[67%]");
    expect(rewardBtn.querySelector(".rotate-45")?.className).toContain("bg-sand-strong");

    for (const btn of [noticeBtn, roleBtn, rewardBtn]) {
      expect(btn.className).not.toContain("border ");
      expect(btn.className).not.toContain("bg-card");
      expect(btn.className).not.toContain("opacity-40");
      expect(btn.querySelector(".rotate-45")).not.toBeNull();
    }

    fireEvent.click(roleBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("true");
    expect(roleBtn.querySelector("span:last-child")?.className).toContain("underline");
    expect(noticeBtn.className).not.toContain("opacity-40");

    fireEvent.focus(rewardBtn);
    expect(rewardBtn.querySelector("span:last-child")?.className).toContain("font-bold");
    fireEvent.blur(rewardBtn);

    fireEvent.click(roleBtn);
    expect(roleBtn.getAttribute("aria-pressed")).toBe("false");
  });

  it("WebGL2 셰이더 정리·컨텍스트 손실 처리·컴파일 실패 2D 재마운트·오프스크린 rAF 정지를 검증해야 한다", () => {
    const { gl, deleteShader, deleteProgram } = createMockWebGL2({ compileOk: true });
    HTMLCanvasElement.prototype.getContext = vi.fn((type: string) => (type === "webgl2" ? gl : null)) as unknown as typeof originalGetContext;

    const rafSpy = vi.spyOn(window, "requestAnimationFrame").mockReturnValue(77);
    const cancelSpy = vi.spyOn(window, "cancelAnimationFrame");
    let ioCb: ((entries: Array<{ isIntersecting: boolean }>) => void) | null = null;
    const ioDisconnect = vi.fn();

    globalThis.IntersectionObserver = class {
      constructor(cb: typeof ioCb) { ioCb = cb; }
      observe() {}
      unobserve() {}
      disconnect() { ioDisconnect(); }
      takeRecords() { return []; }
      root = null;
      rootMargin = "";
      thresholds = [];
    } as unknown as typeof IntersectionObserver;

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

    const { unmount } = render(<HeroArchitectureCanvas />);
    expect(deleteShader).toHaveBeenCalledTimes(2);
    expect(rafSpy).toHaveBeenCalled();

    // 화면 밖으로 나가면 rAF 루프 자체가 중지된다.
    act(() => { ioCb?.([{ isIntersecting: false }]); });
    expect(cancelSpy).toHaveBeenCalledWith(77);

    // 컨텍스트 손실 시 preventDefault() 호출
    const canvas = screen.getByRole("img");
    const lostEv = new Event("webglcontextlost", { cancelable: true });
    act(() => { canvas.dispatchEvent(lostEv); });
    expect(lostEv.defaultPrevented).toBe(true);

    unmount();
    expect(deleteProgram).toHaveBeenCalledTimes(1);
    expect(ioDisconnect).toHaveBeenCalled();

    // 셰이더 컴파일 실패 시 2D 컨텍스트용 새 canvas 요소로 재마운트한다.
    const fail = createMockWebGL2({ compileOk: false });
    const ctx2d = { clearRect: vi.fn(), fillRect: vi.fn(), strokeRect: vi.fn(), beginPath: vi.fn(), moveTo: vi.fn(), lineTo: vi.fn(), stroke: vi.fn() };
    HTMLCanvasElement.prototype.getContext = vi.fn((type: string) =>
      type === "webgl2" ? fail.gl : type === "2d" ? ctx2d : null,
    ) as unknown as typeof originalGetContext;
    const { unmount: unmount2 } = render(<HeroArchitectureCanvas />);
    expect(fail.deleteShader).toHaveBeenCalledTimes(2);
    expect(ctx2d.clearRect).toHaveBeenCalled();
    unmount2();

    rafSpy.mockRestore();
    cancelSpy.mockRestore();
  });

  it("GLSL ES 3.00 전체 예약어 충돌과 뚜껑 결함이 없어야 한다", () => {
    const src = fs.readFileSync(path.resolve(__dirname, "../components/landing/HeroArchitectureCanvas.tsx"), "utf-8");
    expect(src).toContain("cross(fwd, vec3(0.0, 1.0, 0.0))");
    expect(src).toContain("frameAccum >= 0.05");
    expect(src).not.toContain("sp.y > 0.26");

    const glslBlocks = [...src.matchAll(/`(#version 300 es[\s\S]*?)`/g)].map((m) => m[1]).join("\n");
    for (const kw of GLSL_RESERVED) {
      expect(glslBlocks).not.toMatch(new RegExp(`\\b(bool|int|float|vec[234]|mat[234])\\s+${kw}\\b`));
    }
  });
});
