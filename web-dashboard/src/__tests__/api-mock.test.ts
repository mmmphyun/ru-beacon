import { describe, it, expect, vi, afterEach } from "vitest";
import {
  ApiError,
  fetchUserProfile,
  getDiscordLoginUrl,
  fetchTenantDetail,
  fetchWorkflows,
  updateWorkflow,
  toggleWorkflow,
  deleteWorkflow,
  saveOnboarding,
  issueInstanceToken,
  fetchDiscordChannels,
  fetchDiscordRoles,
  fetchChatRelay,
  updateChatRelay,
  publishPanel,
  sendFunnelEvent,
  fetchAdminFunnel,
  submitFeedback,
  fetchAuditLogs,
} from "@/lib/api";

function jsonResponse(body: unknown, status = 200): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    statusText: String(status),
    json: async () => body,
    text: async () => (typeof body === "string" ? body : JSON.stringify(body)),
  } as Response;
}

describe("Same-Origin API client contract & zero mock fallback", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("getDiscordLoginUrl은 Same-Origin 상대 경로를 반환해야 한다", () => {
    expect(getDiscordLoginUrl()).toBe("/api/v1/auth/discord/login");
  });

  it("fetchUserProfile은 401에서만 null을 반환하고 500/네트워크 오류에서는 ApiError를 던져야 한다", async () => {
    const fetchSpy = vi
      .spyOn(global, "fetch")
      .mockResolvedValueOnce(jsonResponse({ error: "unauthorized" }, 401));
    expect(await fetchUserProfile()).toBeNull();
    expect(fetchSpy).toHaveBeenCalledWith(
      "/api/v1/auth/me",
      expect.objectContaining({ credentials: "include" })
    );

    fetchSpy.mockResolvedValueOnce(jsonResponse({ error: "INTERNAL", message: "DB down" }, 500));
    await expect(fetchUserProfile()).rejects.toMatchObject({ status: 500, code: "INTERNAL", message: "DB down" });

    fetchSpy.mockRejectedValueOnce(new TypeError("Failed to fetch"));
    await expect(fetchUserProfile()).rejects.toBeInstanceOf(ApiError);

    fetchSpy.mockResolvedValueOnce(jsonResponse("<html><body>Internal Stack Trace</body></html>", 502));
    await expect(fetchUserProfile()).rejects.toMatchObject({
      status: 502,
      message: "서버 일시 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.",
    });
  });

  it("fetchUserProfile은 백엔드 UserProfileDto를 정상 정규화해야 한다", async () => {
    vi.spyOn(global, "fetch").mockResolvedValueOnce(
      jsonResponse({
        discordUserId: "user_12345",
        username: "TestPlayer",
        avatar: "avatar_hash",
        isPlatformSuperAdmin: false,
        tenants: [
          { id: "tenant_alpha", name: "알파 서버", discordGuildId: "987654321098765432", isOwner: true },
          { id: "tenant_beta", name: "베타 서버", discordGuildId: "123456789012345678", isOwner: false },
        ],
        ownedGuilds: [{ id: "987654321098765432", name: "알파 서버" }],
      })
    );

    const profile = await fetchUserProfile();
    expect(profile?.tenants).toEqual([
      { tenantId: "tenant_alpha", guildName: "알파 서버", role: "OWNER" },
      { tenantId: "tenant_beta", guildName: "베타 서버", role: "ADMIN" },
    ]);
    expect(profile?.ownedGuilds?.[0].id).toBe("987654321098765432");
  });

  it("fetchTenantDetail은 404에서 null, 403/500에서는 Mock Fallback 없이 ApiError를 던져야 한다", async () => {
    const fetchSpy = vi
      .spyOn(global, "fetch")
      .mockResolvedValueOnce(jsonResponse({ id: "t_1", name: "S", discordGuildId: "987654321098765432", instances: [] }))
      .mockResolvedValueOnce(jsonResponse({ error: "not found" }, 404))
      .mockResolvedValueOnce(jsonResponse({ error: "forbidden" }, 403));

    const detail = await fetchTenantDetail("t_1");
    expect(detail?.tenantId).toBe("t_1");
    expect(await fetchTenantDetail("missing")).toBeNull();
    await expect(fetchTenantDetail("denied")).rejects.toMatchObject({ status: 403 });
    expect(fetchSpy.mock.calls[0][0]).toBe("/api/v1/tenants/t_1");
  });

  it("워크플로우·온보딩·토큰 API는 실패 시 가짜 성공 없이 ApiError를 전파해야 한다", async () => {
    const fetchSpy = vi
      .spyOn(global, "fetch")
      .mockResolvedValueOnce(jsonResponse({ error: "QUOTA" }, 409))
      .mockResolvedValueOnce(jsonResponse({ error: "CONFLICT" }, 409))
      .mockResolvedValueOnce(jsonResponse({ error: "DOWN" }, 503))
      .mockResolvedValueOnce(jsonResponse({ error: "CYCLE", message: "순환" }, 400))
      .mockResolvedValueOnce(jsonResponse({ error: "FORBIDDEN" }, 403))
      .mockResolvedValueOnce(jsonResponse({ error: "NOT_FOUND" }, 404));

    await expect(
      issueInstanceToken({ tenantId: "t1", instanceId: "i1", name: "n", instanceType: "BACKEND" })
    ).rejects.toMatchObject({ status: 409 });
    await expect(
      saveOnboarding({ tenantId: "t1", name: "n", discordGuildId: "123456789012345678", policyMode: "MONITOR" })
    ).rejects.toMatchObject({ status: 409 });
    await expect(fetchWorkflows("t1")).rejects.toMatchObject({ status: 503 });
    await expect(updateWorkflow("wf_1", { activate: true })).rejects.toMatchObject({ status: 400 });
    await expect(toggleWorkflow("wf_1", true)).rejects.toMatchObject({ status: 403 });
    await expect(deleteWorkflow("wf_1")).rejects.toMatchObject({ status: 404 });
    expect(fetchSpy.mock.calls[3][1]?.method).toBe("PUT");
    expect(fetchSpy.mock.calls[4][1]?.method).toBe("PATCH");
    expect(fetchSpy.mock.calls[5][1]?.method).toBe("DELETE");
  });

  it("saveOnboarding은 ENFORCE 정책 모드를 클라이언트에서도 즉시 거부해야 한다", async () => {
    const fetchSpy = vi.spyOn(global, "fetch");
    await expect(
      saveOnboarding({
        tenantId: "t1",
        name: "n",
        discordGuildId: "123456789012345678",
        policyMode: "ENFORCE" as unknown as "MONITOR",
      })
    ).rejects.toMatchObject({ status: 400, code: "INVALID_POLICY_MODE" });
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("Discord 채널/역할·채팅 릴레이·패널·피드백·어드민 퍼널·감사 로그 엔드포인트가 올바른 경로와 헤더를 사용해야 한다", async () => {
    const fetchSpy = vi
      .spyOn(global, "fetch")
      .mockResolvedValueOnce(jsonResponse([]))
      .mockResolvedValueOnce(jsonResponse([]))
      .mockResolvedValueOnce(jsonResponse({ tenantId: "t/1", enabled: false, discordChannelId: null, mcFormat: "", discordFormat: "" }))
      .mockResolvedValueOnce(jsonResponse({ tenantId: "t/1", enabled: true, discordChannelId: "123456789012345678", mcFormat: "a", discordFormat: "b" }))
      .mockResolvedValueOnce(jsonResponse({ panelId: "p1", status: "QUEUED", streamEntryId: "1-0" }, 201))
      .mockResolvedValueOnce(jsonResponse({ status: "DELIVERED" }, 202))
      .mockResolvedValueOnce(jsonResponse({ days: 365, stages: [] }))
      .mockResolvedValueOnce(jsonResponse({ items: [], nextCursor: null }));

    await fetchDiscordChannels("t/1");
    await fetchDiscordRoles("t/1");
    await fetchChatRelay("t/1");
    await updateChatRelay("t/1", { enabled: true, discordChannelId: "123456789012345678", mcFormat: "a", discordFormat: "b" });
    await publishPanel({
      tenantId: "t/1",
      channelId: "123456789012345678",
      title: "T",
      description: "D",
      embedColor: 0xd41153,
      buttons: [{ customId: "b1", label: "확인", style: "PRIMARY" }],
    });
    await submitFeedback({ category: "BUG", message: "테스트 버그 제보입니다." });
    await fetchAdminFunnel(999, "sec-123");
    await fetchAuditLogs({ tenantId: "t/1", adminSecret: "sec-123" });

    expect(fetchSpy.mock.calls[0][0]).toBe("/api/v1/tenants/t%2F1/discord/channels");
    expect(fetchSpy.mock.calls[1][0]).toBe("/api/v1/tenants/t%2F1/discord/roles");
    expect(fetchSpy.mock.calls[2][0]).toBe("/api/v1/tenants/t%2F1/chat-relay");
    expect(fetchSpy.mock.calls[3][1]?.method).toBe("PUT");
    expect(fetchSpy.mock.calls[4][0]).toBe("/api/v1/panels/publish");
    expect(fetchSpy.mock.calls[5][0]).toBe("/api/v1/feedback");
    expect(fetchSpy.mock.calls[6][0]).toBe("/api/v1/admin/funnel?days=365");
    expect((fetchSpy.mock.calls[6][1]?.headers as Record<string, string>)["X-Platform-Admin-Secret"]).toBe("sec-123");
    expect(fetchSpy.mock.calls[7][0]).toBe("/api/v1/audit-logs?tenantId=t%2F1");
  });

  it("sendFunnelEvent는 네트워크 오류 시 예외를 던지지 않고 false를 반환해야 한다", async () => {
    vi.spyOn(global, "fetch").mockRejectedValueOnce(new Error("offline"));
    expect(await sendFunnelEvent({ sessionId: "s1", stage: "LANDING_VIEW" })).toBe(false);
  });

  it("unlockAdminSession과 lockAdminSession은 /api/v1/auth/admin-session POST/DELETE를 호출한다", async () => {
    const fetchSpy = vi.spyOn(global, "fetch").mockResolvedValue({
      ok: true,
      json: async () => ({ verified: true, expiresInSeconds: 1800 }),
    } as Response);
    const { unlockAdminSession, lockAdminSession } = await import("@/lib/api");
    await unlockAdminSession("master-key");
    await lockAdminSession();
    expect(fetchSpy.mock.calls[0][0]).toBe("/api/v1/auth/admin-session");
    expect(fetchSpy.mock.calls[0][1]?.method).toBe("POST");
    expect(fetchSpy.mock.calls[1][0]).toBe("/api/v1/auth/admin-session");
    expect(fetchSpy.mock.calls[1][1]?.method).toBe("DELETE");
  });
});
