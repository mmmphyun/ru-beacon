import React from "react";
import { render, screen, waitFor } from "@testing-library/react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { AuditLogTable } from "@/components/audit/AuditLogTable";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    fetchAuditLogs: vi.fn(),
  };
});

describe("AuditLogTable Component", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("감사 로그 항목을 올바르게 렌더링하고 더보기 버튼을 노출해야 한다", async () => {
    vi.mocked(api.fetchAuditLogs).mockResolvedValueOnce({
      items: [
        {
          id: "audit_test_01",
          tenantId: "tenant_default",
          correlationId: "corr_01",
          actorType: "DISCORD_USER",
          actorId: "user_123",
          action: "WORKFLOW_DEPLOYED",
          targetType: "WORKFLOW",
          targetId: "wf_01",
          status: "SUCCESS",
          details: "버전 1 배포 완료",
          ipAddress: "127.0.***.***",
          createdAt: "2026-09-14T09:00:00Z",
        },
      ],
      nextCursor: "cursor_next_token",
    });

    render(<AuditLogTable tenantId="tenant_default" />);

    await waitFor(() => {
      expect(screen.getByText("규칙 적용")).toBeDefined();
      expect(screen.getByTitle("WORKFLOW_DEPLOYED")).toBeDefined();
      expect(screen.getByText("버전 1 배포 완료")).toBeDefined();
      expect(screen.getByText("이전 로그 더 불러오기")).toBeDefined();
    });
  });

  it("401/403 인증 오류 시 onAuthError를 호출하고 role=alert 안내를 노출해야 한다", async () => {
    const onAuthError = vi.fn();
    vi.mocked(api.fetchAuditLogs).mockRejectedValueOnce(new api.ApiError(403, "Forbidden"));

    render(<AuditLogTable adminSecret="wrong-key" onAuthError={onAuthError} />);

    await waitFor(() => {
      expect(onAuthError).toHaveBeenCalledTimes(1);
      expect(screen.getByRole("alert").textContent).toContain("유효하지 않거나 권한이 없습니다");
    });
  });
});
