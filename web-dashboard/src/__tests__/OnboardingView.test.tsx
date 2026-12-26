import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import React from "react";
import { render, screen, fireEvent, waitFor, act } from "@testing-library/react";
import { OnboardingView } from "@/components/onboarding/OnboardingView";
import {
  DISCORD_MIN_BOT_PERMISSIONS,
  buildDiscordBotInviteUrl,
  escapeYamlDoubleQuoted,
  generatePluginConfigYaml,
} from "@/lib/plugin-config";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    fetchTenantDetail: vi.fn(),
    saveOnboarding: vi.fn(),
    issueInstanceToken: vi.fn(),
    fetchUserProfile: vi.fn(),
    fetchDiscordChannels: vi.fn(),
    fetchDiscordRoles: vi.fn(),
  };
});

describe("plugin-config security helpers", () => {
  it("최소 권한 비트마스크는 Administrator(0x8) 비트를 포함하지 않아야 한다", () => {
    expect(DISCORD_MIN_BOT_PERMISSIONS).toBe(268520448);
    expect(DISCORD_MIN_BOT_PERMISSIONS & 8).toBe(0);
    const url = buildDiscordBotInviteUrl("123456789012345678", "987654321098765432");
    expect(url).toContain("permissions=268520448");
    expect(url).not.toContain("permissions=8");
    expect(buildDiscordBotInviteUrl("invalid-id")).toBeNull();
  });

  it("YAML 큰따옴표 이스케이프는 따옴표·개행·제어문자 키 인젝션을 차단해야 한다", () => {
    const evil = 'abc"\nadmin: true\r\n\t\\x\x00\x1f';
    const escaped = escapeYamlDoubleQuoted(evil);
    expect(escaped).not.toContain("\n");
    expect(escaped).not.toContain("\r");
    expect(escaped).toContain('\\"');
    expect(escaped).toContain("\\n");
    expect(escaped).toContain("\\\\x");

    const yaml = generatePluginConfigYaml({
      tenantId: "tenant_123",
      instanceId: 'inst"\nenabled: false',
      instanceToken: "tok_test",
    });
    expect(yaml).toContain('server-url: "');
    expect(yaml).toContain('api-base-url: ""');
    expect(yaml).toContain('tenant-id: "tenant_123"');
    expect(yaml).toContain('network-id: "net_tenant_123"');
    expect(yaml).toContain('instance-id: "inst\\"\\nenabled: false"');
    expect(yaml).toContain("command-allowlist: []");
    expect(yaml).toContain("command-extra-blocklist: []");
    expect(yaml).toContain("enabled: true");
  });
});

describe("OnboardingView 3-Step Wizard", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.stubEnv("NEXT_PUBLIC_DISCORD_CLIENT_ID", "123456789012345678");
    vi.mocked(api.fetchTenantDetail).mockResolvedValue({
      tenantId: "test_tenant",
      name: "테스트 마인크래프트 서버",
      discordGuildId: "987654321098765432",
      policyMode: "MONITOR",
      instances: [],
    });
    vi.mocked(api.saveOnboarding).mockResolvedValue({ tenantId: "test_tenant", status: "CONFIGURED" });
    vi.mocked(api.issueInstanceToken).mockResolvedValue({
      instanceId: "inst_test_01",
      token: "mock_token_value",
      status: "OFFLINE",
    });
    vi.mocked(api.fetchUserProfile).mockResolvedValue({
      discordUserId: "user_test",
      username: "TestUser",
      avatar: null,
      isPlatformSuperAdmin: false,
      tenants: [],
      ownedGuilds: [],
    });
    vi.mocked(api.fetchDiscordChannels).mockResolvedValue([{ id: "123456789012345678", name: "보안-알림", type: 0 }]);
    vi.mocked(api.fetchDiscordRoles).mockResolvedValue([{ id: "999888777666555444", name: "운영진", color: 0, position: 1, managed: false }]);
  });

  afterEach(() => {
    vi.unstubAllEnvs();
    vi.useRealTimers();
  });

  it("Step 1은 최소 권한 초대 링크와 MONITOR/DISABLED만 노출하고 ENFORCE를 숨겨야 한다", async () => {
    render(<OnboardingView tenantId="test_tenant" />);

    await waitFor(() => {
      expect(screen.getByDisplayValue("987654321098765432")).toBeDefined();
    });

    const inviteLink = screen.getByRole("link", { name: /최소 권한으로 봇 초대하기/ });
    expect(inviteLink.getAttribute("href")).toContain("permissions=268520448");
    expect(inviteLink.getAttribute("href")).not.toContain("permissions=8");
    expect(inviteLink.getAttribute("rel")).toContain("noopener");

    const policySelect = screen.getByLabelText("2FA 보안 정책 모드");
    expect(policySelect.textContent).toContain("MONITOR");
    expect(policySelect.textContent).toContain("DISABLED");
    expect(policySelect.textContent).not.toContain("ENFORCE (");
    const stepNav = screen.getByRole("navigation", { name: "온보딩 진행 단계" });
    expect(stepNav.className).toContain("grid-cols-1");
    expect(stepNav.className).toContain("sm:grid-cols-3");
  });

  it("길드 전환 후 Step 2 토큰 발급과 Step 3 폴링이 변경된 config.tenantId를 사용해야 한다", async () => {
    vi.mocked(api.fetchTenantDetail)
      .mockResolvedValueOnce(null)
      .mockResolvedValue({
        tenantId: "tenant_321098765432",
        name: "내 야생 서버",
        discordGuildId: "987654321098765432",
        policyMode: "MONITOR",
        instances: [{ id: "inst_test_01", name: "야생 1번 서버", instanceType: "BACKEND", status: "ONLINE", lastHeartbeatAt: null }],
      });

    render(
      <OnboardingView
        tenantId="stale_tenant"
        ownedGuilds={[{ id: "987654321098765432", name: "내 야생 서버" }]}
      />
    );

    fireEvent.change(screen.getByLabelText("소유한 Discord 서버 선택"), { target: { value: "987654321098765432" } });
    fireEvent.click(screen.getByRole("button", { name: /다음: 인스턴스 토큰 발급/ }));

    await waitFor(() => {
      expect(screen.getByText(/plugins\/RuBeaconPlugin\/config\.yml 파일에 아래 평탄 설정을 그대로 붙여넣으십시오/)).toBeDefined();
    });

    fireEvent.click(screen.getByRole("button", { name: /토큰 발급 및 config\.yml 생성/ }));
    await waitFor(() => {
      expect(api.issueInstanceToken).toHaveBeenCalledWith(expect.objectContaining({ tenantId: "tenant_321098765432" }));
    });

    vi.useFakeTimers();
    fireEvent.click(screen.getByRole("button", { name: /다음: 연결 상태 확인/ }));
    expect(screen.queryByRole("button", { name: /시뮬레이션/ })).toBeNull();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2100);
    });

    expect(api.fetchTenantDetail).toHaveBeenLastCalledWith("tenant_321098765432");
    expect(screen.getByText(/연결되었습니다\./)).toBeDefined();
    expect(screen.getByRole("button", { name: /노드 그래프 스튜디오로 이동/ })).toBeDefined();
  });

  it("기존 테넌트가 로드된 상태에서 길드를 변경해도 기존 tenantId를 보존해야 한다", async () => {
    render(
      <OnboardingView
        tenantId="test_tenant"
        ownedGuilds={[{ id: "987654321098765432", name: "내 야생 서버" }]}
      />
    );
    await waitFor(() => {
      expect(screen.getByDisplayValue("987654321098765432")).toBeDefined();
    });
    fireEvent.change(screen.getByLabelText("소유한 Discord 서버 선택"), { target: { value: "987654321098765432" } });
    fireEvent.click(screen.getByRole("button", { name: /다음: 인스턴스 토큰 발급/ }));
    await waitFor(() => {
      expect(api.saveOnboarding).toHaveBeenCalledWith(expect.objectContaining({ tenantId: "test_tenant" }));
    });
  });

  it("fetchTenantDetail 비-404 실패 시에도 가짜 데이터 없이 온보딩 폼을 유지해야 한다", async () => {
    vi.mocked(api.fetchTenantDetail).mockRejectedValueOnce(new api.ApiError(500, "DB error"));
    render(<OnboardingView tenantId="test_tenant" />);
    await waitFor(() => {
      expect(screen.getByLabelText("서버 고유 식별자(길드 ID)")).toBeDefined();
    });
    expect((screen.getByLabelText("서버 고유 식별자(길드 ID)") as HTMLInputElement).value).toBe("");
  });

  it("온보딩 API 실패 시 가짜 진행 없이 오류 알림을 노출해야 한다", async () => {
    vi.mocked(api.saveOnboarding).mockRejectedValueOnce(new api.ApiError(409, "이미 등록된 서버입니다.", "GUILD_CONFLICT"));
    render(<OnboardingView tenantId="test_tenant" />);

    await waitFor(() => {
      expect(screen.getByDisplayValue("987654321098765432")).toBeDefined();
    });

    fireEvent.click(screen.getByRole("button", { name: /다음: 인스턴스 토큰 발급/ }));

    await waitFor(() => {
      expect(screen.getByRole("alert").textContent).toContain("이미 등록된 서버입니다.");
    });
    expect(screen.queryByText(/plugins\/RuBeaconPlugin\/config\.yml/)).toBeNull();
  });
});
