import { describe, it, expect, vi, beforeAll, afterEach } from "vitest";
import React from "react";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import TenantConsolePage from "../app/app/page";
import * as api from "@/lib/api";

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

describe("TenantConsolePage", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("초기 세션 확인(loading) 상태에서도 공통 헤더를 렌더링해야 한다", () => {
    vi.spyOn(api, "fetchUserProfile").mockReturnValue(new Promise(() => {}));

    render(<TenantConsolePage />);

    expect(screen.getByText("로그인 상태 확인 중...")).toBeDefined();
    expect(screen.getByRole("banner").querySelector('a[href="/"]')).not.toBeNull();
  });

  it("미인증 사용자(401)에게 Discord 로그인 안내 화면과 링크를 렌더링해야 한다", async () => {
    vi.spyOn(api, "fetchUserProfile").mockResolvedValue(null);

    render(<TenantConsolePage />);

    await waitFor(() => {
      expect(screen.getByText("Ru-Beacon 관리자 콘솔")).toBeDefined();
      expect(screen.getByText("Discord로 로그인")).toBeDefined();
      expect(screen.getByRole("banner").querySelector('a[href="/"]')).not.toBeNull();
    });
  });

  it("비-401 API 오류 시 가짜 로그인 없이 공통 헤더와 오류 안내·재시도 버튼을 노출해야 한다", async () => {
    vi.spyOn(api, "fetchUserProfile").mockRejectedValueOnce(new api.ApiError(503, "서버 점검 중입니다."));

    render(<TenantConsolePage />);

    await waitFor(() => {
      expect(screen.getByRole("banner").querySelector('a[href="/"]')).not.toBeNull();
      expect(screen.getByRole("alert").textContent).toContain("서버 점검 중입니다.");
      expect(screen.getByRole("button", { name: "다시 시도" })).toBeDefined();
    });
  });

  it("인증된 단일 테넌트 사용자에게 서버 선택기 없이 통합 스튜디오·피드백 버튼을 노출하고 LOGIN_SUCCESS를 기록해야 한다", async () => {
    vi.spyOn(api, "fetchUserProfile").mockResolvedValueOnce({
      discordUserId: "u_1",
      username: "Owner",
      avatar: null,
      isPlatformSuperAdmin: false,
      tenants: [{ tenantId: "t_1", guildName: "테스트 서버", role: "OWNER" }],
    });
    vi.spyOn(api, "fetchWorkflows").mockResolvedValue([]);
    vi.spyOn(api, "fetchDiscordChannels").mockResolvedValue([]);
    vi.spyOn(api, "fetchDiscordRoles").mockResolvedValue([]);
    const funnelSpy = vi.spyOn(api, "sendFunnelEvent").mockResolvedValue(true);

    render(<TenantConsolePage />);

    await waitFor(() => {
      const banner = screen.getByRole("banner");
      expect(banner.querySelector('a[href="/"]')).not.toBeNull();
      expect(banner.firstElementChild?.className).toContain("w-full");
      expect(banner.textContent).toContain("의견 보내기");
      expect(screen.getByRole("button", { name: "로그아웃" })).toBeDefined();
      expect(screen.getByText("채팅 · 보안 알림 설정")).toBeDefined();
    });
    fireEvent.click(screen.getByText("서버 연결 설정"));
    expect(screen.getByRole("banner").firstElementChild?.className).toContain("w-full");
    expect(screen.queryByRole("combobox", { name: "서버 선택" })).toBeNull();
    expect(screen.queryByRole("button", { name: "연동 규칙 목록" })).toBeNull();
    expect(screen.queryByRole("button", { name: "노드 그래프 스튜디오" })).toBeNull();
    expect(funnelSpy).toHaveBeenCalledWith(expect.objectContaining({ stage: "LOGIN_SUCCESS", tenantId: "t_1" }));
  });

  it("다중 테넌트 보유 시 헤더 서버 선택기로 테넌트와 역할 배지를 전환해야 한다", async () => {
    vi.spyOn(api, "fetchUserProfile").mockResolvedValueOnce({
      discordUserId: "u_2",
      username: "MultiOwner",
      avatar: null,
      isPlatformSuperAdmin: false,
      tenants: [
        { tenantId: "t_1", guildName: "첫 번째 서버", role: "OWNER" },
        { tenantId: "t_2", guildName: "두 번째 서버", role: "ADMIN" },
      ],
    });
    const wfSpy = vi.spyOn(api, "fetchWorkflows").mockResolvedValue([]);
    vi.spyOn(api, "fetchDiscordChannels").mockResolvedValue([]);
    vi.spyOn(api, "fetchDiscordRoles").mockResolvedValue([]);
    vi.spyOn(api, "sendFunnelEvent").mockResolvedValue(true);

    render(<TenantConsolePage />);

    const switcher = await screen.findByRole("combobox", { name: "서버 선택" });
    expect((switcher as HTMLSelectElement).value).toBe("t_1");
    expect(screen.getByText("서버 소유자")).toBeDefined();

    fireEvent.change(switcher, { target: { value: "t_2" } });

    await waitFor(() => {
      expect((switcher as HTMLSelectElement).value).toBe("t_2");
      expect(screen.getByText("관리자")).toBeDefined();
      expect(wfSpy).toHaveBeenCalledWith("t_2");
    });
  });
});
