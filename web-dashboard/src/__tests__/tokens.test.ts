import { describe, it, expect } from "vitest";
import colors from "../../.design/tokens/colors.json";
import fs from "fs";
import path from "path";

describe("Ruby-Sand Design Tokens & SSOT Bridge", () => {
  it("루비-샌드 핵심 서피스 및 시그니처 컬러 토큰이 규격대로 정의되어야 한다", () => {
    expect(colors.background.primary).toBe("#141414");
    expect(colors.background.surface).toBe("#1c1c1c");
    expect(colors.border.default).toBe("#32302b");
    expect(colors.accent.primary).toBe("#d41153");
    expect(colors.text.primary).toBe("#f6f5f3");
    expect(colors.text.muted).toBe("#928e85");
  });

  it("시스템 관제 상태 시맨틱 컬러가 정의되어야 한다", () => {
    expect(colors.status.error).toBe("#f42e24");
    expect(colors.status.warning).toBe("#f59f0a");
    expect(colors.status.success).toBe("#19b366");
  });

  it("DESIGN.md에 3-Dial Taste 설정이 규격대로 정의되어야 한다", () => {
    const designMdPath = path.resolve(__dirname, "../../.design/DESIGN.md");
    const content = fs.readFileSync(designMdPath, "utf-8");
    expect(content).toMatch(/`DESIGN_VARIANCE`:\s*5/);
    expect(content).toMatch(/`VISUAL_DENSITY`:\s*5/);
    expect(content).toMatch(/`MOTION_INTENSITY`:\s*2/);
  });

  it("globals.css의 Line 1에서 design tokens.css를 임포트하고 LevelUp 클래스를 정의해야 한다", () => {
    const globalsCssPath = path.resolve(__dirname, "../app/globals.css");
    const content = fs.readFileSync(globalsCssPath, "utf-8");
    const firstLine = content.split("\n")[0].trim();
    expect(firstLine).toBe('@import "../../.design/tokens/tokens.css";');
    expect(content).toContain('font-family: "LevelUp"');
    expect(content).toContain(".headline");
    expect(content).toContain(".score");
    expect(content).toContain("--sand:");
    expect(content).toContain("--background: 35 12% 9%;");
  });

  it("라이트·다크 --surface HSL, color-scheme, 가독성 및 FAQ 아코디언 규칙이 정의되어야 한다", () => {
    const globalsCssPath = path.resolve(__dirname, "../app/globals.css");
    const tailwindPath = path.resolve(__dirname, "../../tailwind.config.ts");
    const globalsContent = fs.readFileSync(globalsCssPath, "utf-8");
    const tailwindContent = fs.readFileSync(tailwindPath, "utf-8");

    expect(globalsContent).toContain("color-scheme: light;");
    expect(globalsContent).toContain("color-scheme: dark;");
    expect(globalsContent).toContain("--surface: 36 26% 90%;");
    expect(globalsContent).toContain("--surface: 35 10% 11%;");
    expect(globalsContent).toContain("text-wrap: balance;");
    expect(globalsContent).toContain("word-break: keep-all;");
    expect(globalsContent).toContain("overflow-wrap: break-word;");
    expect(globalsContent).toContain("container-type: inline-size;");
    expect(globalsContent).toContain("::details-content");
    expect(globalsContent).not.toContain("background-attachment: fixed;");
    expect(globalsContent).not.toContain(".beacon-trace");
    expect(tailwindContent).toContain('surface: "hsl(var(--surface))"');
    expect(tailwindContent).toContain('discord: "hsl(var(--discord))"');
    expect(tailwindContent).toContain('"discord-foreground": "hsl(var(--discord-foreground))"');
  });

  it("라이트·다크 핵심 시맨틱 토큰 조합이 WCAG AA(4.5:1) 명도 대비를 만족해야 한다", () => {
    const globalsContent = fs.readFileSync(path.resolve(__dirname, "../app/globals.css"), "utf-8");

    const parseBlock = (selector: string): Record<string, [number, number, number]> => {
      const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
      const match = globalsContent.match(new RegExp(`${escaped}\\s*\\{([\\s\\S]*?)\\}`));
      expect(match).not.toBeNull();
      const map: Record<string, [number, number, number]> = {};
      for (const m of match![1].matchAll(/--([a-z-]+):\s*([\d.]+)\s+([\d.]+)%\s+([\d.]+)%/g)) {
        map[m[1]] = [Number(m[2]), Number(m[3]), Number(m[4])];
      }
      return map;
    };

    const hslToRgb = ([h, s, l]: [number, number, number]): [number, number, number] => {
      const sn = s / 100;
      const ln = l / 100;
      const k = (n: number) => (n + h / 30) % 12;
      const a = sn * Math.min(ln, 1 - ln);
      const f = (n: number) => ln - a * Math.max(-1, Math.min(k(n) - 3, Math.min(9 - k(n), 1)));
      return [Math.round(f(0) * 255), Math.round(f(8) * 255), Math.round(f(4) * 255)];
    };

    const relLum = (rgb: [number, number, number]) => {
      const [r, g, b] = rgb.map((v) => {
        const c = v / 255;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
      });
      return r * 0.2126 + g * 0.7152 + b * 0.0722;
    };

    const contrast = (a: [number, number, number], b: [number, number, number]) => {
      const l1 = relLum(a);
      const l2 = relLum(b);
      return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
    };

    for (const selector of [":root", ".dark"]) {
      const t = parseBlock(selector);
      const bg = hslToRgb(t["background"]);
      const card = hslToRgb(t["card"]);
      const surface = hslToRgb(t["surface"]);
      for (const name of ["primary", "destructive", "warning", "success"]) {
        const fg = hslToRgb(t[`${name}-foreground`]);
        const base = hslToRgb(t[name]);
        expect(contrast(fg, base), `${selector} ${name}-fg on ${name}`).toBeGreaterThanOrEqual(4.5);
        expect(contrast(base, bg), `${selector} ${name} on bg`).toBeGreaterThanOrEqual(4.5);
        expect(contrast(base, card), `${selector} ${name} on card`).toBeGreaterThanOrEqual(4.5);
        expect(contrast(base, surface), `${selector} ${name} on surface`).toBeGreaterThanOrEqual(4.5);
      }
    }
  });
});
