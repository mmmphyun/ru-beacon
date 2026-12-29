"use client";

import React, { useEffect, useRef, useState } from "react";

const OUTPUT_BRANCHES = [
  { id: 0, title: "축하 알림", dotClass: "bg-primary", topClass: "sm:top-[29%]" },
  { id: 1, title: "역할 부여", dotClass: "bg-success", topClass: "sm:top-[49%]" },
  { id: 2, title: "보상 지급", dotClass: "bg-sand-strong dark:bg-sand", topClass: "sm:top-[67%]" },
] as const;

const VERT_SRC = `#version 300 es
precision highp float;
void main() {
  vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
  gl_Position = vec4(pos, 0.0, 1.0);
}`;

// SafetyBeaconCanvas와 동일한 4x4 정렬 Bayer 디더링·루비 옥타헤드론 조형으로 연동 경로를 그린다.
const FRAG_SRC = `#version 300 es
precision highp float;
out vec4 fragColor;
uniform vec2 u_res;
uniform float u_time, u_focus, u_light;

mat2 rot(float a) { float s = sin(a), c = cos(a); return mat2(c, -s, s, c); }
int bayer2(int x, int y) { return ((x ^ y) << 1) | y; }
float bayer4(ivec2 p) {
  int x = p.x & 3, y = p.y & 3;
  return (float((bayer2(x & 1, y & 1) << 2) | bayer2(x >> 1, y >> 1)) + 0.5) / 16.0;
}
float sdBox(vec3 p, vec3 b) {
  vec3 q = abs(p) - b;
  return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0);
}
float sdBoxFrame(vec3 p, vec3 b, float e) {
  p = abs(p) - b;
  vec3 q = abs(p + e) - e;
  return min(min(
    length(max(vec3(p.x, q.y, q.z), 0.0)) + min(max(p.x, max(q.y, q.z)), 0.0),
    length(max(vec3(q.x, p.y, q.z), 0.0)) + min(max(q.x, max(p.y, q.z)), 0.0)),
    length(max(vec3(q.x, q.y, p.z), 0.0)) + min(max(q.x, max(q.y, p.z)), 0.0));
}
float sdOct(vec3 p, float s) { p = abs(p); return (p.x + p.y + p.z - s) * 0.57735027; }
vec2 minM(vec2 a, vec2 b) { return (a.x < b.x) ? a : b; }
float branchY(float x, float ty) { return mix(0.0, ty, smoothstep(0.62, 1.48, x)); }

// matId: 1=웜 샌드, 2=다크/뮤트 스톤, 3=루비 코어, 4=알림(루비), 5=역할(에메랄드), 6=보상(샌드), 7=레일
vec2 mapScene(vec3 p) {
  vec2 res = vec2(100.0, 0.0);

  // 1. 좌측: Paper 서버 복셀 블록 (-2.05) — 뚜껑 분기 없이 단색 웜 샌드 정육면체로 중앙 루비 코어만 강조한다.
  float bob = sin(u_time * 1.4) * 0.04;
  vec3 sp = p - vec3(-2.05, bob, 0.0);
  sp.xz *= rot(sin(u_time * 0.7) * 0.22);
  res = minM(res, vec2(sdBox(sp, vec3(0.45)) - 0.028, 1.0));

  // 2. 중앙: Ru-Beacon 코어 (-0.10)
  vec3 bp = p - vec3(-0.10, 0.0, 0.0);
  res = minM(res, vec2(sdBoxFrame(bp, vec3(0.62), 0.048), 1.0));
  res = minM(res, vec2(sdBox(bp - vec3(0.0, -0.62, 0.0), vec3(0.40, 0.042, 0.40)) - 0.012, 2.0));
  vec3 cp = bp - vec3(0.0, 0.02 + sin(u_time * 1.9) * 0.025, 0.0);
  cp.xz *= rot(-u_time * 0.75);
  res = minM(res, vec2(sdOct(cp, 0.44), 3.0));

  // 3. 좌 -> 중 단일 레일 및 유입 패킷 2개
  res = minM(res, vec2(sdBox(p - vec3(-1.14, 0.0, 0.0), vec3(0.38, 0.022, 0.022)), 7.0));
  for (int k = 0; k < 2; k++) {
    float ph = fract(u_time * 0.55 + float(k) * 0.5);
    vec3 qp = p - vec3(mix(-1.50, -0.74, ph), 0.0, 0.0);
    qp.xz *= rot(u_time * 2.0);
    res = minM(res, vec2(sdBox(qp, vec3(0.088)), 4.0));
  }

  // 4. 중 -> 우 3갈래 분기 레일, 종단 다이아 노드, 흐르는 패킷 큐브
  bool hasFocus = u_focus >= -0.5;
  for (int i = 0; i < 3; i++) {
    float fi = float(i);
    float ty = (i == 0) ? 0.72 : ((i == 1) ? 0.0 : -0.72);
    bool isAct = !hasFocus || abs(u_focus - fi) < 0.25;
    float bMat = isAct ? (4.0 + fi) : 2.0;

    // 기울기 립시츠 보정(0.62)과 clamp로 레일 SDF 불연속 및 픽셀 누락을 제거한다.
    float cx = clamp(p.x, 0.54, 2.38);
    float dRail = length(vec3(p.x - cx, p.y - branchY(cx, ty), p.z)) * 0.62 - (isAct ? 0.024 : 0.016);
    res = minM(res, vec2(dRail, isAct ? 7.0 : 2.0));

    vec3 np = p - vec3(2.32, ty, 0.0);
    np.xz *= rot(u_time * 0.9 + fi);
    res = minM(res, vec2(sdOct(np, isAct ? 0.165 : 0.125), bMat));

    for (int k = 0; k < 2; k++) {
      float ph = fract(u_time * (isAct ? 0.50 : 0.28) + float(k) * 0.5 + fi * 0.18);
      float px = mix(0.60, 2.24, ph);
      vec3 qp = p - vec3(px, branchY(px, ty), 0.0);
      qp.xy *= rot(u_time * 1.6 + fi);
      res = minM(res, vec2(sdBox(qp, vec3(isAct ? (hasFocus ? 0.115 : 0.092) : 0.058)), bMat));
    }
  }
  return res;
}

vec3 calcNormal(vec3 p) {
  vec2 e = vec2(0.005, -0.005);
  return normalize(e.xyy * mapScene(p + e.xyy).x + e.yyx * mapScene(p + e.yyx).x + e.yxy * mapScene(p + e.yxy).x + e.xxx * mapScene(p + e.xxx).x);
}

void main() {
  vec2 uv = (gl_FragCoord.xy - 0.5 * u_res) / u_res.y;
  float th = bayer4(ivec2(gl_FragCoord.xy));
  bool lt = u_light > 0.5;

  vec3 ro = vec3(0.0, 0.0, 6.2);
  ro.yz *= rot(-0.22);
  ro.xz *= rot(0.10);
  vec3 fwd = normalize(-ro);
  // 오른손 좌표계: -X(Paper 서버)가 좌측, +X(3갈래 분기 출력)가 우측으로 라벨과 1:1 정렬된다.
  vec3 right = normalize(cross(fwd, vec3(0.0, 1.0, 0.0)));
  vec3 rd = normalize(fwd * 1.72 + uv.x * right + uv.y * cross(right, fwd));

  // 광선-수직축 최단거리 해석식으로 루프 없이 스카이빔을 샘플링해 스텝 누락을 차단한다.
  float beamHit = 0.0;
  vec2 o2 = ro.xz - vec2(-0.10, 0.0);
  vec2 d2 = rd.xz;
  float tBeam = clamp(-dot(o2, d2) / max(dot(d2, d2), 1e-5), 0.0, 12.0);
  vec3 bp = ro + rd * tBeam;
  float radial = length(bp.xz - vec2(-0.10, 0.0));
  if (radial < 0.10 && bp.y > 0.28 && bp.y < 1.25) {
    beamHit = (1.0 - radial / 0.10) * smoothstep(1.25, 0.38, bp.y) * (0.50 + 0.35 * (0.55 + 0.45 * sin(bp.y * 9.0 - u_time * 5.0)));
  }

  float t = 0.0, matId = 0.0;
  bool hit = false;
  for (int i = 0; i < 48; i++) {
    vec2 m = mapScene(ro + rd * t);
    if (m.x < 0.006) { hit = true; matId = m.y; break; }
    if (t > 12.0) break;
    t += m.x * 0.96;
  }

  if (!hit) {
    if (beamHit > th && beamHit > 0.10) {
      fragColor = vec4(lt ? vec3(0.75, 0.07, 0.29) : vec3(0.96, 0.30, 0.45), 1.0);
      return;
    }
    fragColor = vec4(0.0);
    return;
  }

  vec3 p = ro + rd * t, n = calcNormal(p);
  float diff = max(dot(n, normalize(vec3(0.58, 0.85, 0.52))), 0.0);
  float rim = pow(1.0 - max(dot(n, -rd), 0.0), 2.4);
  float d = (clamp(0.24 + diff * 0.66 + rim * 0.20, 0.0, 1.0) > th) ? 1.0 : 0.0;
  vec3 col = vec3(0.0);

  if (matId < 1.5) col = lt ? mix(vec3(0.26, 0.21, 0.17), vec3(0.60, 0.50, 0.40), d) : mix(vec3(0.24, 0.21, 0.18), vec3(0.84, 0.76, 0.64), d);
  else if (matId < 2.5) col = lt ? mix(vec3(0.22, 0.19, 0.16), vec3(0.48, 0.43, 0.37), d) : mix(vec3(0.14, 0.13, 0.12), vec3(0.36, 0.33, 0.30), d);
  else if (matId < 3.5) {
    float dr = ((clamp(0.24 + diff * 0.62 + rim * 0.28, 0.0, 1.0) - 0.16) * 1.32 > th) ? 1.0 : 0.0;
    col = lt ? mix(vec3(0.46, 0.03, 0.16), vec3(0.82, 0.08, 0.33), dr) : mix(vec3(0.50, 0.04, 0.20), vec3(0.97, 0.26, 0.42), dr);
  } else if (matId < 4.5) col = lt ? mix(vec3(0.56, 0.06, 0.22), vec3(0.88, 0.18, 0.36), d) : mix(vec3(0.66, 0.10, 0.28), vec3(0.98, 0.34, 0.50), d);
  else if (matId < 5.5) col = lt ? mix(vec3(0.06, 0.38, 0.22), vec3(0.16, 0.68, 0.40), d) : mix(vec3(0.08, 0.44, 0.26), vec3(0.24, 0.86, 0.52), d);
  else if (matId < 6.5) col = lt ? mix(vec3(0.38, 0.28, 0.18), vec3(0.68, 0.54, 0.38), d) : mix(vec3(0.46, 0.38, 0.28), vec3(0.88, 0.78, 0.64), d);
  else col = lt ? vec3(0.42, 0.37, 0.32) : vec3(0.40, 0.37, 0.33);

  fragColor = vec4(col, 1.0);
}`;

const UNIFORM_NAMES = ["u_res", "u_time", "u_focus", "u_light"] as const;
type UniformMap = Record<(typeof UNIFORM_NAMES)[number], WebGLUniformLocation | null>;
type InitResult =
  | { status: "ok"; gl: WebGL2RenderingContext; prog: WebGLProgram; uniforms: UniformMap }
  | { status: "no-webgl" }
  | { status: "compile-failed" };

function initWebGL2(canvas: HTMLCanvasElement): InitResult {
  try {
    const gl = canvas.getContext("webgl2", { alpha: true, antialias: false, premultipliedAlpha: false });
    if (!gl) return { status: "no-webgl" };
    const vs = gl.createShader(gl.VERTEX_SHADER);
    const fs = gl.createShader(gl.FRAGMENT_SHADER);
    if (!vs || !fs) {
      if (vs) gl.deleteShader(vs);
      if (fs) gl.deleteShader(fs);
      return { status: "compile-failed" };
    }
    gl.shaderSource(vs, VERT_SRC);
    gl.compileShader(vs);
    gl.shaderSource(fs, FRAG_SRC);
    gl.compileShader(fs);
    if (!gl.getShaderParameter(vs, gl.COMPILE_STATUS) || !gl.getShaderParameter(fs, gl.COMPILE_STATUS)) {
      gl.deleteShader(vs);
      gl.deleteShader(fs);
      return { status: "compile-failed" };
    }
    const prog = gl.createProgram();
    if (!prog) {
      gl.deleteShader(vs);
      gl.deleteShader(fs);
      return { status: "compile-failed" };
    }
    gl.attachShader(prog, vs);
    gl.attachShader(prog, fs);
    gl.linkProgram(prog);
    // 링크 후 셰이더 핸들을 즉시 해제한다(프로그램 삭제 전까지 바이너리는 유지됨).
    gl.deleteShader(vs);
    gl.deleteShader(fs);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
      gl.deleteProgram(prog);
      return { status: "compile-failed" };
    }
    gl.useProgram(prog);
    const uniforms = Object.fromEntries(UNIFORM_NAMES.map((n) => [n, gl.getUniformLocation(prog, n)])) as UniformMap;
    return { status: "ok", gl, prog, uniforms };
  } catch {
    return { status: "no-webgl" };
  }
}

function drawFallback2D(ctx: CanvasRenderingContext2D, w: number, h: number, focus: number, isDark: boolean) {
  ctx.clearRect(0, 0, w, h);
  const cy = h * 0.5;
  const muted = isDark ? "#524c44" : "#9c9182";
  ctx.fillStyle = isDark ? "#d2bea0" : "#6e5a46";
  ctx.fillRect(26, cy - 18, 36, 36);
  ctx.strokeStyle = isDark ? "#d2bea0" : "#6e5a46";
  ctx.lineWidth = 3;
  ctx.strokeRect(w * 0.44 - 22, cy - 22, 44, 44);
  ctx.fillStyle = isDark ? "#f54266" : "#be0e49";
  ctx.fillRect(w * 0.44 - 10, cy - 10, 20, 20);
  const cols = [isDark ? "#f54266" : "#be0e49", isDark ? "#22c55e" : "#15803d", isDark ? "#c6aa80" : "#9b7850"];
  [0.29, 0.49, 0.67].forEach((yf, i) => {
    const isAct = focus < 0 || focus === i;
    ctx.strokeStyle = isAct ? cols[i] : muted;
    ctx.lineWidth = isAct ? 3 : 1.5;
    ctx.beginPath();
    ctx.moveTo(w * 0.44 + 22, cy);
    ctx.lineTo(w - 18, h * yf);
    ctx.stroke();
    ctx.fillStyle = isAct ? cols[i] : muted;
    ctx.fillRect(w - 22, h * yf - 6, 12, 12);
  });
}

export function HeroArchitectureCanvas() {
  const [selectedBranch, setSelectedBranch] = useState<number | null>(null);
  const [hoveredBranch, setHoveredBranch] = useState<number | null>(null);
  const [fallback2d, setFallback2d] = useState(false);
  const activeBranch = hoveredBranch ?? selectedBranch;

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const focusRef = useRef<number>(-1);
  const drawSingleRef = useRef<(() => void) | null>(null);

  useEffect(() => {
    focusRef.current = activeBranch === null ? -1 : activeBranch;
    drawSingleRef.current?.();
  }, [activeBranch]);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    let isDark = document.documentElement.classList.contains("dark");
    let inView = true;
    let contextLost = false;
    let glHandle: Extract<InitResult, { status: "ok" }> | null = null;
    let ctx2d: CanvasRenderingContext2D | null = null;

    // WebGL2 선점 후 셰이더 실패 시 같은 요소에서 2D 컨텍스트를 얻을 수 없으므로 새 canvas로 재마운트한다.
    if (!fallback2d) {
      const init = initWebGL2(canvas);
      if (init.status === "compile-failed") {
        setFallback2d(true);
        return;
      }
      if (init.status === "ok") glHandle = init;
    }
    if (!glHandle) {
      ctx2d = canvas.getContext("2d");
    }

    let elapsed = 0;
    let rafId: number | null = null;
    let lastTs = performance.now();
    let frameAccum = 0.05;
    const reduced = typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;

    const renderFrame = (timeVal: number) => {
      if (glHandle && !contextLost) {
        const { gl, uniforms: u } = glHandle;
        gl.viewport(0, 0, canvas.width, canvas.height);
        gl.clearColor(0, 0, 0, 0);
        gl.clear(gl.COLOR_BUFFER_BIT);
        gl.uniform2f(u.u_res, canvas.width, canvas.height);
        gl.uniform1f(u.u_time, timeVal);
        gl.uniform1f(u.u_focus, focusRef.current);
        gl.uniform1f(u.u_light, isDark ? 0.0 : 1.0);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
      } else if (ctx2d) {
        drawFallback2D(ctx2d, canvas.width, canvas.height, focusRef.current, isDark);
      }
    };

    const tick = (now: number) => {
      rafId = null;
      if (!inView || contextLost) return;
      const dt = Math.min(0.05, Math.max(0, (now - lastTs) / 1000));
      lastTs = now;
      elapsed += dt;
      frameAccum += dt;
      if (frameAccum >= 0.05) {
        frameAccum = 0;
        renderFrame(elapsed);
      }
      rafId = requestAnimationFrame(tick);
    };

    const startLoop = () => {
      if (reduced || !inView || contextLost || rafId !== null) return;
      lastTs = performance.now();
      rafId = requestAnimationFrame(tick);
    };

    const stopLoop = () => {
      if (rafId !== null) {
        cancelAnimationFrame(rafId);
        rafId = null;
      }
    };

    drawSingleRef.current = reduced ? () => renderFrame(1.2) : () => renderFrame(elapsed);

    const handleContextLost = (e: Event) => {
      e.preventDefault();
      contextLost = true;
      stopLoop();
    };
    const handleContextRestored = () => {
      contextLost = false;
      const restored = initWebGL2(canvas);
      if (restored.status === "ok") {
        glHandle = restored;
        drawSingleRef.current?.();
        startLoop();
      } else {
        glHandle = null;
        setFallback2d(true);
      }
    };
    canvas.addEventListener("webglcontextlost", handleContextLost);
    canvas.addEventListener("webglcontextrestored", handleContextRestored);

    const observer = new MutationObserver(() => {
      isDark = document.documentElement.classList.contains("dark");
      drawSingleRef.current?.();
    });
    observer.observe(document.documentElement, { attributes: true, attributeFilter: ["class"] });

    // 화면 밖으로 스크롤되면 rAF 루프 자체를 중지해 GPU 경합과 CPU 깨움을 차단한다.
    const io =
      typeof IntersectionObserver !== "undefined"
        ? new IntersectionObserver(
            (entries) => {
              inView = entries[0]?.isIntersecting ?? true;
              if (inView) {
                drawSingleRef.current?.();
                startLoop();
              } else {
                stopLoop();
              }
            },
            { threshold: 0.05 },
          )
        : null;
    io?.observe(canvas);

    drawSingleRef.current();
    startLoop();

    return () => {
      stopLoop();
      canvas.removeEventListener("webglcontextlost", handleContextLost);
      canvas.removeEventListener("webglcontextrestored", handleContextRestored);
      observer.disconnect();
      io?.disconnect();
      if (glHandle && !glHandle.gl.isContextLost()) {
        glHandle.gl.deleteProgram(glHandle.prog);
      }
      drawSingleRef.current = null;
    };
  }, [fallback2d]);

  return (
    <div className="grid grid-cols-1 sm:grid-cols-[1fr_108px] gap-3 items-stretch">
      <canvas
        key={fallback2d ? "2d" : "gl"}
        ref={canvasRef}
        width={300}
        height={180}
        role="img"
        aria-label="Paper 서버 블록에서 Ru-Beacon 루비 코어를 거쳐 축하 알림·역할 부여·보상 지급으로 신호 패킷이 분기되는 3D 연동 구조도"
        className="block w-full aspect-[5/3] select-none"
        style={{ imageRendering: "pixelated" }}
      />

      <div
        className="flex flex-wrap justify-center sm:block sm:relative sm:h-full gap-3"
        role="group"
        aria-label="연동 출력 항목 강조"
      >
        {OUTPUT_BRANCHES.map((branch) => {
          const pressed = selectedBranch === branch.id;
          const highlighted = activeBranch === branch.id;
          return (
            <button
              key={branch.id}
              type="button"
              aria-pressed={pressed}
              onClick={() => setSelectedBranch((cur) => (cur === branch.id ? null : branch.id))}
              onMouseEnter={() => setHoveredBranch(branch.id)}
              onMouseLeave={() => setHoveredBranch(null)}
              onFocus={() => setHoveredBranch(branch.id)}
              onBlur={() => setHoveredBranch(null)}
              className={`inline-flex items-center gap-2 py-1.5 text-left transition-colors sm:absolute sm:left-0 sm:-translate-y-1/2 ${branch.topClass} focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded`}
            >
              <span aria-hidden="true" className={`w-2 h-2 rotate-45 shrink-0 ${branch.dotClass}`} />
              <span
                className={`text-xs whitespace-nowrap ${
                  highlighted
                    ? "font-bold text-foreground underline underline-offset-4 decoration-primary/70"
                    : "font-medium text-muted-foreground hover:text-foreground"
                }`}
              >
                {branch.title}
              </span>
            </button>
          );
        })}
      </div>
    </div>
  );
}
