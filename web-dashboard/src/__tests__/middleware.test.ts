import { describe, expect, it } from "vitest";
import { NextRequest } from "next/server";
import nextConfig from "../../next.config.mjs";
import { buildContentSecurityPolicy, middleware } from "@/middleware";

describe("CSP Middleware", () => {
  it("buildContentSecurityPolicy는 default-src 'self'와 Nonce script-src를 포함하고 unsafe-inline을 배제한다", () => {
    const csp = buildContentSecurityPolicy("abc123", false);
    expect(csp).toContain("default-src 'self'");
    expect(csp).toContain("script-src 'self' 'nonce-abc123'");
    expect(csp).not.toContain("script-src 'self' 'nonce-abc123' 'unsafe-inline'");
    expect(csp).not.toContain("'unsafe-eval'");
  });

  it("요청마다 고유한 Nonce를 생성해 CSP 헤더로 설정한다", () => {
    const req1 = new NextRequest("http://localhost:3000/");
    const req2 = new NextRequest("http://localhost:3000/");
    const csp1 = middleware(req1).headers.get("Content-Security-Policy") ?? "";
    const csp2 = middleware(req2).headers.get("Content-Security-Policy") ?? "";
    expect(csp1).toContain("nonce-");
    expect(csp2).toContain("nonce-");
    expect(csp1).not.toBe(csp2);
  });

  it("next.config.mjs 정적 headers()는 Nonce CSP와 충돌하는 Content-Security-Policy를 중복 설정하지 않는다", async () => {
    const headerRules = (await nextConfig.headers?.()) ?? [];
    const cspHeaders = headerRules.flatMap((rule) =>
      rule.headers.filter((h) => h.key.toLowerCase() === "content-security-policy")
    );
    expect(cspHeaders).toHaveLength(0);
  });
});
