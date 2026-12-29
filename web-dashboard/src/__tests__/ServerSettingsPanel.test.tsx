import React from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { ServerSettingsPanel } from "@/components/settings/ServerSettingsPanel";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    fetchDiscordChannels: vi.fn(),
    fetchDiscordRoles: vi.fn(),
    fetchChatRelay: vi.fn(),
    updateChatRelay: vi.fn(),
    fetchTenantDetail: vi.fn(),
    saveOnboarding: vi.fn(),
  };
});

describe("ServerSettingsPanel", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.fetchDiscordChannels).mockResolvedValue([{ id: "123456789012345678", name: "채팅-릴레이", type: 0 }]);
    vi.mocked(api.fetchDiscordRoles).mockResolvedValue([{ id: "999888777666555444", name: "운영진", color: 0, position: 1, managed: false }]);
    vi.mocked(api.fetchChatRelay).mockResolvedValue({
      tenantId: "t_1",
      enabled: false,
      discordChannelId: null,
      mcFormat: "[Discord] {author}: {message}",
      discordFormat: "**[{author}]** {message}",
    });
    vi.mocked(api.fetchTenantDetail).mockResolvedValue({
      tenantId: "t_1",
      name: "테스트 서버",
      discordGuildId: "987654321098765432",
      adminRoleId: null,
      authChannelId: null,
      policyMode: "MONITOR",
      instances: [],
    });
    vi.mocked(api.updateChatRelay).mockResolvedValue({
      tenantId: "t_1",
      enabled: true,
      discordChannelId: "123456789012345678",
      mcFormat: "[Discord] {author}: {message}",
      discordFormat: "**[{author}]** {message}",
    });
    vi.mocked(api.saveOnboarding).mockResolvedValue({ tenantId: "t_1", status: "CONFIGURED" });
  });

  it("채팅 연동 활성화 시 채널 미선택이면 차단하고 선택 후 저장해야 한다", async () => {
    render(<ServerSettingsPanel tenantId="t_1" isOwner={true} />);
    await waitFor(() => expect(screen.getByLabelText("연결할 디스코드 채널")).toBeDefined());

    fireEvent.click(screen.getByRole("checkbox", { name: /채팅 연동 켜기/ }));
    fireEvent.click(screen.getByRole("button", { name: /채팅 연동 설정 저장/ }));
    expect(await screen.findByRole("alert")).toBeDefined();
    expect(api.updateChatRelay).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("연결할 디스코드 채널"), { target: { value: "123456789012345678" } });
    fireEvent.click(screen.getByRole("button", { name: /채팅 연동 설정 저장/ }));
    await waitFor(() => expect(api.updateChatRelay).toHaveBeenCalledTimes(1));
  });

  it("ADMIN 권한에서는 보안 알림 설정 저장 버튼이 비활성화되어야 하고 ENFORCE 옵션이 없어야 한다", async () => {
    render(<ServerSettingsPanel tenantId="t_1" isOwner={false} />);
    await waitFor(() => expect(screen.getByLabelText("알림 동작 방식")).toBeDefined());

    const select = screen.getByLabelText("알림 동작 방식");
    expect(select.textContent).not.toContain("ENFORCE");
    expect((screen.getByRole("button", { name: /보안 알림 설정 저장/ }) as HTMLButtonElement).disabled).toBe(true);
  });
});
