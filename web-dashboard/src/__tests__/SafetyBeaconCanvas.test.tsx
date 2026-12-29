import React from "react";
import fs from "fs";
import path from "path";
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, fireEvent, act } from "@testing-library/react";
import { SafetyBeaconCanvas } from "@/components/landing/SafetyBeaconCanvas";

const GLSL_RESERVED = [
  "active", "input", "output", "filter", "sample", "half", "fixed", "common", "partition",
  "resource", "patch", "asm", "class", "union", "enum", "typedef", "template", "this",
  "goto", "inline", "noinline", "public", "static", "extern", "external", "interface",
  "long", "short", "double", "unsigned", "superp", "sizeof", "cast", "namespace", "using",
];

function createMockWebGL2(opts?: { compileOk?: boolean }) {
  const compileOk = opts?.compileOk ?? true;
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
    isContextLost: vi.fn(() => false),
  };
  return { gl, deleteShader, deleteProgram };
}

describe("SafetyBeaconCanvas", () => {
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

  it("WebGL2 셰이더 정리·컨텍스트 손실 처리·컴파일 실패 2D 재마운트·오프스크린 rAF 정지를 검증해야 한다", () => {
    const { gl, deleteShader, deleteProgram } = createMockWebGL2({ compileOk: true });
    HTMLCanvasElement.prototype.getContext = vi.fn((type: string) => (type === "webgl2" ? gl : null)) as unknown as typeof originalGetContext;

    const rafSpy = vi.spyOn(window, "requestAnimationFrame").mockReturnValue(88);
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

    const { unmount } = render(<SafetyBeaconCanvas scene="lag" protectedMode actionSeq={0} />);
    expect(deleteShader).toHaveBeenCalledTimes(2);
    expect(rafSpy).toHaveBeenCalled();

    act(() => { ioCb?.([{ isIntersecting: false }]); });
    expect(cancelSpy).toHaveBeenCalledWith(88);

    const canvas = screen.getByRole("img");
    fireEvent.pointerDown(canvas, { clientX: 100, clientY: 80, pointerId: 1 });
    fireEvent.pointerMove(canvas, { clientX: 140, clientY: 100, pointerId: 1 });
    fireEvent.pointerUp(canvas, { clientX: 140, clientY: 100, pointerId: 1 });

    const lostEv = new Event("webglcontextlost", { cancelable: true });
    act(() => { canvas.dispatchEvent(lostEv); });
    expect(lostEv.defaultPrevented).toBe(true);

    unmount();
    expect(deleteProgram).toHaveBeenCalledTimes(1);
    expect(ioDisconnect).toHaveBeenCalled();

    const fail = createMockWebGL2({ compileOk: false });
    const ctx2d = { clearRect: vi.fn(), fillRect: vi.fn(), strokeRect: vi.fn(), beginPath: vi.fn(), moveTo: vi.fn(), lineTo: vi.fn(), closePath: vi.fn(), fill: vi.fn() };
    HTMLCanvasElement.prototype.getContext = vi.fn((type: string) =>
      type === "webgl2" ? fail.gl : type === "2d" ? ctx2d : null,
    ) as unknown as typeof originalGetContext;
    const { unmount: unmount2 } = render(<SafetyBeaconCanvas scene="command" protectedMode actionSeq={0} />);
    expect(fail.deleteShader).toHaveBeenCalledTimes(2);
    expect(ctx2d.clearRect).toHaveBeenCalled();
    unmount2();

    rafSpy.mockRestore();
    cancelSpy.mockRestore();
  });

  it("오른손 좌표계·20 FPS 스로틀·GLSL ES 3.00 전체 예약어 안전성을 유지해야 한다", () => {
    const src = fs.readFileSync(path.resolve(__dirname, "../components/landing/SafetyBeaconCanvas.tsx"), "utf-8");
    expect(src).toContain("cross(fwd, vec3(0.0, 1.0, 0.0))");
    expect(src).toContain("cross(right, fwd)");
    expect(src).toContain("frameAccum >= 0.05");
    expect(src).not.toContain("#f42e24");

    const glslBlocks = [...src.matchAll(/`(#version 300 es[\s\S]*?)`/g)].map((m) => m[1]).join("\n");
    for (const kw of GLSL_RESERVED) {
      expect(glslBlocks).not.toMatch(new RegExp(`\\b(bool|int|float|vec[234]|mat[234])\\s+${kw}\\b`));
    }
  });
});
