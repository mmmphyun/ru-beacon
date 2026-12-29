import React from "react";
import { describe, it, expect, vi, beforeAll, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { AdminConsoleClient } from "@/app/admin/AdminConsoleClient";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    fetchAdminFunnel: vi.fn(),
    unlockAdminSession: vi.fn().mockResolvedValue({ verified: true, expiresInSeconds: 1800 }),
    lockAdminSession: vi.fn().mockResolvedValue({ verified: false }),
    fetchAuditLogs: vi.fn().mockResolvedValue({ items: [], nextCursor: null }),
  };
});

beforeAll(() => {
  Object.defineProperty(window, "matchMedia", {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  });
});

describe("AdminConsoleClient Funnel Tab", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    window.sessionStorage.clear();
  });

  it("Loki 플레이스홀더를 제거하고 HttpOnly 세션 기반 6단계 유저 퍼널 집계를 렌더링해야 한다", async () => {
    vi.mocked(api.fetchAdminFunnel).mockResolvedValue({
      days: 30,
      stages: [
        { stage: "LANDING_VIEW", totalEvents: 100, uniqueSessions: 80, conversionRate: 100 },
        { stage: "DEMO_INTERACT", totalEvents: 50, uniqueSessions: 40, conversionRate: 50 },
        { stage: "LOGIN_SUCCESS", totalEvents: 20, uniqueSessions: 16, conversionRate: 20 },
        { stage: "ONBOARDING_COMPLETE", totalEvents: 10, uniqueSessions: 8, conversionRate: 10 },
        { stage: "FIRST_HEARTBEAT", totalEvents: 6, uniqueSessions: 6, conversionRate: 7.5 },
        { stage: "FIRST_WORKFLOW_ACTIVE", totalEvents: 4, uniqueSessions: 4, conversionRate: 5 },
      ],
    });

    const { container } = render(<AdminConsoleClient initialAdminVerified={false} />);
    fireEvent.change(screen.getByPlaceholderText(/2차 인증키/), { target: { value: "test-secret" } });
    fireEvent.click(screen.getByRole("button", { name: /2차 인증 및 잠금 해제/ }));

    await waitFor(() => {
      expect(api.unlockAdminSession).toHaveBeenCalledWith("test-secret");
      expect(window.sessionStorage.getItem("ru_beacon_admin_secret")).toBeNull();
    });

    expect(container.textContent).not.toContain("PIPELINE_STANDBY");
    expect(container.textContent).not.toContain("Loki");
    expect(container.textContent).not.toContain("PLATFORM_ADMIN_SECRET");
    expect(container.textContent).not.toContain("X-Platform-Admin-Secret");
    expect(container.textContent).not.toContain("PostgreSQL");
    expect(container.textContent).not.toContain("funnel_events");
    const header = screen.getByRole("banner");
    expect(header.querySelector('a[href="/"]')).not.toBeNull();
    expect(screen.getByText("PLATFORM SUPER ADMIN")).toBeDefined();
    expect(header.querySelector("svg")?.getAttribute("aria-hidden")).toBe("true");
    expect(header.textContent).not.toMatch(/\bA\s*Ru-Beacon Control Center/);

    fireEvent.click(screen.getByRole("button", { name: /유저 퍼널 집계/ }));

    await waitFor(() => {
      expect(api.fetchAdminFunnel).toHaveBeenCalledWith(30);
      expect(screen.getByText("1. 랜딩 방문")).toBeDefined();
      expect(screen.getByText("6. 첫 규칙 활성화")).toBeDefined();
      expect(screen.getByText("50%")).toBeDefined();
    });

    fireEvent.change(screen.getByLabelText("집계 기간"), { target: { value: "7" } });
    await waitFor(() => {
      expect(api.fetchAdminFunnel).toHaveBeenCalledWith(7);
    });
  });

  it("401/403 오류 시 잠금 화면으로 전환하고 재인증 안내 오류 메시지를 노출해야 한다", async () => {
    vi.mocked(api.fetchAdminFunnel).mockRejectedValueOnce(new api.ApiError(403, "Forbidden"));
    render(<AdminConsoleClient initialAdminVerified={true} />);
    fireEvent.click(screen.getByRole("button", { name: /유저 퍼널 집계/ }));

    await waitFor(() => {
      expect(screen.getByRole("alert").textContent).toContain("2차 관리자 시크릿");
      expect(screen.getByPlaceholderText(/2차 인증키/)).toBeDefined();
    });
  });
});
