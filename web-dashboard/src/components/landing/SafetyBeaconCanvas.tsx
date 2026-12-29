"use client";

import React, { useEffect, useRef, useState } from "react";

export type SafetySceneId = "command" | "duplicate" | "lag";

interface SafetyBeaconCanvasProps {
  scene: SafetySceneId;
  protectedMode: boolean;
  actionSeq: number;
  commandLabel?: string;
}

const SCENE_INDEX: Record<SafetySceneId, number> = { command: 0, duplicate: 1, lag: 2 };

const VERT_SRC = `#version 300 es
precision highp float;
void main() {
  vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
  gl_Position = vec4(pos, 0.0, 1.0);
}`;

// 외부 에셋 없이 4x4 정렬 Bayer 디더링과 SDF 레이마칭으로 3종 안전성 물리 상태를 직접 연출한다.
const FRAG_SRC = `#version 300 es
precision highp float;
out vec4 fragColor;
uniform vec2 u_res;
uniform float u_time, u_phase, u_yaw, u_pitch, u_scene, u_protected, u_light;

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

vec2 mapBeacon(vec3 p, float frameSize, float coreSize, float coreMat, float spinTime) {
  vec2 res = vec2(sdBoxFrame(p, vec3(frameSize), 0.058), 1.0);
  res = minM(res, vec2(sdBox(p - vec3(0.0, -frameSize, 0.0), vec3(frameSize * 0.64, 0.054, frameSize * 0.64)) - 0.015, 2.0));
  vec3 cp = p - vec3(0.0, 0.04 + sin(spinTime * 1.9) * 0.035, 0.0);
  cp.xz *= rot(-spinTime * 0.65);
  return minM(res, vec2(sdOct(cp, coreSize), coreMat));
}

// matId: 1=프레임, 2=받침/거절, 3=루비 코어, 4=방벽, 5=위험/보상 큐브, 6=스파크/패킷, 7=과부하 코어
vec2 mapScene(vec3 p) {
  vec2 res = vec2(100.0, 0.0);
  float phase = fract(u_phase);
  bool isProt = u_protected > 0.5;

  if (u_scene < 0.5) {
    vec3 bp = p - vec3(0.62, 0.0, 0.0);
    if (!isProt && phase > 0.52) {
      float imp = sin((phase - 0.52) * 34.0) * exp(-(phase - 0.52) * 7.0);
      bp.xy *= rot(imp * 0.16);
      bp.x += imp * 0.08;
    }
    res = mapBeacon(bp, 0.84, 0.62, (!isProt && phase > 0.52) ? 7.0 : 3.0, u_time);

    if (isProt) {
      float hit = (phase >= 0.45 && phase < 0.64) ? exp(-(phase - 0.45) * 14.0) : 0.0;
      res = minM(res, vec2(sdBox(p - vec3(-0.40 + hit * 0.03, 0.0, 0.0), vec3(0.05, 0.84, 0.84)), 4.0));
      float cx = (phase < 0.48) ? mix(-2.45, -0.62, phase / 0.48) : mix(-0.62, -2.55, (phase - 0.48) / 0.52);
      vec3 qp = p - vec3(cx, 0.05 + (phase >= 0.48 ? sin((phase - 0.48) * 6.0) * 0.25 : 0.0), 0.0);
      qp.xy *= rot(u_time * 2.2);
      res = minM(res, vec2(sdBox(qp, vec3(0.22)), 5.0));
      if (phase >= 0.48 && phase < 0.78) {
        float st = (phase - 0.48) / 0.30;
        for (int i = 0; i < 3; i++) {
          float fi = float(i) - 1.0;
          res = minM(res, vec2(sdBox(p - vec3(-0.48 - st * 0.85, 0.05 + fi * (0.28 + st * 0.45), fi * 0.24 * st), vec3(0.065 * (1.0 - st * 0.4))), 6.0));
        }
      }
    } else if (phase <= 0.56) {
      vec3 qp = p - vec3(mix(-2.45, 0.62, clamp(phase / 0.52, 0.0, 1.0)), 0.05, 0.0);
      qp.xz *= rot(u_time * 2.8);
      res = minM(res, vec2(sdBox(qp, vec3(0.22)), 5.0));
    }
  } else if (u_scene < 1.5) {
    float bloat = (!isProt && phase > 0.46) ? min(0.24, (phase - 0.46) * 0.9) : 0.0;
    res = mapBeacon(p - vec3(0.68, 0.0, 0.0), 0.84, 0.60 + bloat, (!isProt && phase > 0.52) ? 7.0 : 3.0, u_time);
    if (isProt && phase > 0.38) {
      float wallH = mix(0.08, 0.84, smoothstep(0.38, 0.44, phase));
      res = minM(res, vec2(sdBox(p - vec3(-0.36, 0.84 - wallH, 0.0), vec3(0.05, wallH, 0.80)), 4.0));
    }
    for (int i = 0; i < 3; i++) {
      float fi = float(i), lp = phase - fi * 0.14;
      if (lp < 0.0) continue;
      float rowY = (i == 0) ? 0.26 : ((i == 1) ? 0.0 : -0.26);
      float cx = -2.45, matC = 5.0;
      if (isProt) {
        if (i == 0) {
          if (lp > 0.58) continue;
          cx = mix(-2.45, 0.68, clamp(lp / 0.56, 0.0, 1.0));
          matC = (lp > 0.34) ? 6.0 : 5.0;
        } else {
          cx = (lp < 0.34) ? mix(-2.45, -0.58, lp / 0.34) : mix(-0.58, -2.55, (lp - 0.34) / 0.52);
          matC = (lp >= 0.34) ? 2.0 : 5.0;
        }
      } else {
        if (lp > 0.72 && i < 2) continue;
        cx = mix(-2.45, 0.68, clamp(lp / 0.56, 0.0, 1.0));
      }
      vec3 qp = p - vec3(cx, rowY, 0.0);
      qp.xz *= rot(u_time * 1.4 + fi);
      res = minM(res, vec2(sdBox(qp, vec3(0.165)), matC));
    }
  } else {
    float lagTime = isProt ? u_time : (floor(u_time * 3.6) / 3.6);
    vec3 bp = p - (isProt ? vec3(0.0) : vec3(sin(lagTime * 19.0) * 0.065, sin(lagTime * 19.0) * 0.032, 0.0));
    if (!isProt) bp.xy *= rot(sin(lagTime * 13.0) * 0.14);
    res = mapBeacon(bp, 0.76, 0.58, isProt ? 3.0 : 7.0, lagTime * (isProt ? 1.3 : 0.7));
    float orbitR = isProt ? 1.92 : 0.88;
    for (int i = 0; i < 10; i++) {
      float ang = u_time * (isProt ? 1.15 : 1.75) + float(i) * 0.6283185;
      vec3 q = p - vec3(cos(ang) * orbitR, sin(ang * 2.0 + u_time) * (isProt ? 0.24 : 0.42) + 0.04, sin(ang) * orbitR);
      q.xz *= rot(ang + u_time);
      res = minM(res, vec2(sdBox(q, vec3(isProt ? 0.095 : 0.11)), isProt ? 6.0 : 5.0));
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
  bool isProt = u_protected > 0.5;
  float phase = fract(u_phase);

  vec3 ro = vec3(0.0, 0.0, 6.2);
  ro.yz *= rot(-u_pitch);
  ro.xz *= rot(u_yaw);
  vec3 fwd = normalize(vec3(0.0, 0.06, 0.0) - ro);
  // 오른손 좌표계: -X(Discord 입력)가 왼쪽, +X(내 서버 비콘)가 오른쪽으로 앵커 라벨과 일치한다.
  vec3 right = normalize(cross(fwd, vec3(0.0, 1.0, 0.0)));
  vec3 rd = normalize(fwd * 1.68 + uv.x * right + uv.y * cross(right, fwd));

  // 광선-수직축 최단거리 해석식으로 루프 없이 샘플링하고 상한(1.60)을 낮춰 캔버스 상단 절단을 차단한다.
  float beamX = (u_scene < 0.5) ? 0.62 : ((u_scene < 1.5) ? 0.68 : 0.0);
  bool beamAlive = !((u_scene < 0.5 && !isProt && phase > 0.52) || (u_scene > 1.5 && !isProt && sin(u_time * 17.0) > 0.15));
  float beamHit = 0.0;
  if (beamAlive) {
    vec2 o2 = ro.xz - vec2(beamX, 0.0);
    vec2 d2 = rd.xz;
    float tBeam = clamp(-dot(o2, d2) / max(dot(d2, d2), 1e-5), 0.0, 12.0);
    vec3 bp = ro + rd * tBeam;
    float radial = length(bp.xz - vec2(beamX, 0.0));
    if (radial < 0.12 && bp.y > 0.30 && bp.y < 1.60) {
      beamHit = (1.0 - radial / 0.12) * smoothstep(1.60, 0.45, bp.y) * (0.50 + 0.35 * (0.55 + 0.45 * sin(bp.y * 8.0 - u_time * 5.0)));
    }
  }

  float t = 0.0, matId = 0.0;
  bool hit = false;
  for (int i = 0; i < 48; i++) {
    vec2 m = mapScene(ro + rd * t);
    if (m.x < 0.006) { hit = true; matId = m.y; break; }
    if (t > 12.5) break;
    t += m.x * 0.96;
  }

  if (!hit) {
    if (beamHit > th && beamHit > 0.10) {
      vec3 bCol = isProt ? ((u_light > 0.5) ? vec3(0.75, 0.07, 0.29) : vec3(0.96, 0.30, 0.45)) : ((u_light > 0.5) ? vec3(0.78, 0.14, 0.11) : vec3(0.96, 0.26, 0.24));
      fragColor = vec4(bCol, 1.0);
      return;
    }
    fragColor = vec4(0.0);
    return;
  }

  vec3 p = ro + rd * t, n = calcNormal(p);
  float diff = max(dot(n, normalize(vec3(0.62, 0.85, 0.52))), 0.0);
  float rim = pow(1.0 - max(dot(n, -rd), 0.0), 2.4);
  float d = (clamp(0.24 + diff * 0.66 + rim * 0.22, 0.0, 1.0) > th) ? 1.0 : 0.0;
  bool lt = u_light > 0.5;
  vec3 col = vec3(0.0);

  if (matId < 1.5) col = lt ? mix(vec3(0.24, 0.19, 0.16), vec3(0.56, 0.47, 0.37), d) : mix(vec3(0.22, 0.20, 0.18), vec3(0.84, 0.76, 0.64), d);
  else if (matId < 2.5) col = lt ? mix(vec3(0.16, 0.13, 0.11), vec3(0.38, 0.32, 0.27), d) : mix(vec3(0.12, 0.11, 0.10), vec3(0.38, 0.35, 0.31), d);
  else if (matId < 3.5) {
    float dr = ((clamp(0.24 + diff * 0.62 + rim * 0.28, 0.0, 1.0) - 0.16) * 1.32 > th) ? 1.0 : 0.0;
    col = lt ? mix(vec3(0.46, 0.03, 0.16), vec3(0.82, 0.08, 0.33), dr) : mix(vec3(0.50, 0.04, 0.20), vec3(0.97, 0.26, 0.42), dr);
  } else if (matId < 4.5) col = lt ? mix(vec3(0.06, 0.36, 0.20), vec3(0.14, 0.64, 0.38), d) : mix(vec3(0.08, 0.42, 0.24), vec3(0.22, 0.85, 0.50), d);
  else if (matId < 5.5) col = lt ? mix(vec3(0.52, 0.08, 0.08), vec3(0.86, 0.20, 0.18), d) : mix(vec3(0.62, 0.10, 0.12), vec3(0.98, 0.34, 0.32), d);
  else if (matId < 6.5) {
    col = (u_scene > 1.5)
      ? (lt ? mix(vec3(0.58, 0.08, 0.24), vec3(0.90, 0.20, 0.38), d) : mix(vec3(0.70, 0.16, 0.32), vec3(0.98, 0.82, 0.84), d * 0.7))
      : (lt ? mix(vec3(0.08, 0.45, 0.24), vec3(0.20, 0.74, 0.42), d) : mix(vec3(0.14, 0.62, 0.36), vec3(0.76, 0.98, 0.84), d));
  } else col = mix(vec3(0.45, 0.05, 0.06), vec3(0.98, 0.24 + step(0.5, fract(u_time * 5.0)) * 0.22, 0.20), d);

  fragColor = vec4(col, 1.0);
}`;

const UNIFORM_NAMES = ["u_res", "u_time", "u_phase", "u_yaw", "u_pitch", "u_scene", "u_protected", "u_light"] as const;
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

function drawFallback2D(ctx: CanvasRenderingContext2D, w: number, h: number, scene: SafetySceneId, prot: boolean, phase: number, isDark: boolean) {
  ctx.clearRect(0, 0, w, h);
  const cx = scene === "lag" ? w * 0.5 : w * 0.68;
  const cy = h * 0.54;
  const dangerCol = isDark ? "#f36c62" : "#be271d";
  const coreCol = prot ? (isDark ? "#f54266" : "#be0e49") : dangerCol;
  const shieldCol = isDark ? "#22c55e" : "#15803d";
  ctx.strokeStyle = isDark ? "#d2bea0" : "#6e5a46";
  ctx.lineWidth = 4;
  ctx.strokeRect(cx - 38, cy - 38, 76, 76);
  ctx.fillStyle = coreCol;
  ctx.beginPath();
  ctx.moveTo(cx, cy - 26); ctx.lineTo(cx + 22, cy); ctx.lineTo(cx, cy + 26); ctx.lineTo(cx - 22, cy);
  ctx.closePath();
  ctx.fill();
  if (scene === "command") {
    if (prot) { ctx.fillStyle = shieldCol; ctx.fillRect(w * 0.42, cy - 42, 8, 84); }
    const qx = prot ? (phase < 0.48 ? w * (0.1 + phase * 0.6) : w * (0.39 - (phase - 0.48) * 0.5)) : w * (0.1 + Math.min(phase, 0.58) * 0.95);
    ctx.fillStyle = dangerCol; ctx.fillRect(qx - 9, cy - 9, 18, 18);
  } else if (scene === "duplicate") {
    if (prot && phase > 0.38) { ctx.fillStyle = shieldCol; ctx.fillRect(w * 0.42, cy - 42, 8, 84); }
    [-20, 0, 20].forEach((dy, idx) => {
      const lp = Math.max(0, phase - idx * 0.14);
      const qx = prot && idx > 0 && lp > 0.34 ? w * 0.34 : w * (0.12 + Math.min(lp, 0.55) * 0.9);
      ctx.fillStyle = prot && idx === 0 && lp > 0.34 ? shieldCol : dangerCol;
      ctx.fillRect(qx - 7, cy + dy - 7, 14, 14);
    });
  } else {
    const r = prot ? 74 : 44;
    for (let i = 0; i < 8; i++) {
      const a = phase * Math.PI * 2 + (i * Math.PI) / 4;
      ctx.fillStyle = prot ? coreCol : dangerCol;
      ctx.fillRect(cx + Math.cos(a) * r - 4, cy + Math.sin(a) * r * 0.45 - 4, 8, 8);
    }
  }
}

export function SafetyBeaconCanvas({ scene, protectedMode, actionSeq, commandLabel }: SafetyBeaconCanvasProps) {
  const [fallback2d, setFallback2d] = useState(false);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const sceneRef = useRef(scene);
  const protRef = useRef(protectedMode);
  const phaseRef = useRef(0);
  const dragRef = useRef({ active: false, lastX: 0, lastY: 0, yaw: 0.24, pitch: 0.28 });
  const drawSingleRef = useRef<(() => void) | null>(null);

  useEffect(() => {
    sceneRef.current = scene;
    protRef.current = protectedMode;
    phaseRef.current = 0;
    drawSingleRef.current?.();
  }, [scene, protectedMode, actionSeq]);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    let isDark = document.documentElement.classList.contains("dark");
    let inView = true;
    let contextLost = false;
    let glHandle: Extract<InitResult, { status: "ok" }> | null = null;
    let ctx2d: CanvasRenderingContext2D | null = null;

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

    const renderFrame = (timeVal: number, phaseVal: number) => {
      if (glHandle && !contextLost) {
        const { gl, uniforms: u } = glHandle;
        gl.viewport(0, 0, canvas.width, canvas.height);
        gl.clearColor(0, 0, 0, 0);
        gl.clear(gl.COLOR_BUFFER_BIT);
        gl.uniform2f(u.u_res, canvas.width, canvas.height);
        gl.uniform1f(u.u_time, timeVal);
        gl.uniform1f(u.u_phase, phaseVal);
        gl.uniform1f(u.u_yaw, dragRef.current.yaw);
        gl.uniform1f(u.u_pitch, dragRef.current.pitch);
        gl.uniform1f(u.u_scene, SCENE_INDEX[sceneRef.current]);
        gl.uniform1f(u.u_protected, protRef.current ? 1.0 : 0.0);
        gl.uniform1f(u.u_light, isDark ? 0.0 : 1.0);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
      } else if (ctx2d) {
        drawFallback2D(ctx2d, canvas.width, canvas.height, sceneRef.current, protRef.current, phaseVal, isDark);
      }
    };

    const tick = (now: number) => {
      rafId = null;
      if (!inView || contextLost) return;
      const dt = Math.min(0.05, Math.max(0, (now - lastTs) / 1000));
      lastTs = now;
      elapsed += dt;
      phaseRef.current = (phaseRef.current + dt / 2.6) % 1;
      frameAccum += dt;
      if (frameAccum >= 0.05) {
        frameAccum = 0;
        renderFrame(elapsed, phaseRef.current);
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

    drawSingleRef.current = reduced ? () => renderFrame(1.4, 0.68) : () => renderFrame(elapsed, phaseRef.current);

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

    // 화면 밖으로 스크롤되면 rAF 루프를 중지해 상단 Hero 캔버스와 GPU 경합을 차단한다.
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

  const handlePointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    dragRef.current = { ...dragRef.current, active: true, lastX: e.clientX, lastY: e.clientY };
    try { e.currentTarget.setPointerCapture(e.pointerId); } catch { /* 테스트 환경 미지원 */ }
  };
  const handlePointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!dragRef.current.active) return;
    const { lastX, lastY, yaw, pitch } = dragRef.current;
    dragRef.current = {
      active: true,
      lastX: e.clientX,
      lastY: e.clientY,
      yaw: Math.max(-0.65, Math.min(0.95, yaw + (e.clientX - lastX) * 0.008)),
      pitch: Math.max(0.05, Math.min(0.65, pitch + (e.clientY - lastY) * 0.006)),
    };
    drawSingleRef.current?.();
  };
  const handlePointerUp = (e: React.PointerEvent<HTMLCanvasElement>) => {
    dragRef.current.active = false;
    try { e.currentTarget.releasePointerCapture(e.pointerId); } catch { /* 미지원 환경 무시 */ }
  };

  const cmd = commandLabel || "/op";
  const ariaLabel =
    scene === "command"
      ? protectedMode
        ? `${cmd} 위험 명령 큐브가 방벽에 막혀 튕겨 나가는 3D 시뮬레이션`
        : `${cmd} 위험 명령 큐브가 방벽 없이 루비 비콘 코어를 관통하는 3D 시뮬레이션`
      : scene === "duplicate"
        ? protectedMode
          ? "출석 보상 큐브 3개 중 첫 번째만 통과하고 잠금 벽이 나머지 2개를 막는 3D 시뮬레이션"
          : "출석 보상 큐브 3개가 잠금 없이 모두 루비 비콘 코어에 겹쳐 과부하되는 3D 시뮬레이션"
        : protectedMode
          ? "채팅 패킷 큐브 10개가 외곽 분리 링에서 돌고 중앙 루비 비콘은 일정하게 유지되는 3D 시뮬레이션"
          : "채팅 패킷 큐브가 중앙 코어로 몰려들어 회전이 끊기고 렉이 발생하는 3D 시뮬레이션";

  return (
    <canvas
      key={fallback2d ? "2d" : "gl"}
      ref={canvasRef}
      width={320}
      height={192}
      role="img"
      aria-label={ariaLabel}
      onPointerDown={handlePointerDown}
      onPointerMove={handlePointerMove}
      onPointerUp={handlePointerUp}
      onPointerCancel={handlePointerUp}
      className="block w-full max-w-[640px] mx-auto aspect-[5/3] select-none touch-none cursor-grab active:cursor-grabbing"
      style={{ imageRendering: "pixelated" }}
    />
  );
}
