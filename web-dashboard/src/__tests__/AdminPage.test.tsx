import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";

const notFoundMock = vi.fn(() => {
  throw new Error("NEXT_NOT_FOUND");
});
const cookieGetMock = vi.fn();

vi.mock("next/navigation", () => ({
  notFound: () => notFoundMock(),
}));

vi.mock("next/headers", () => ({
  cookies: () => ({ get: cookieGetMock }),
}));

vi.mock("@/app/admin/AdminConsoleClient", () => ({
  AdminConsoleClient: () => null,
}));

import AdminPage from "@/app/admin/page";

describe("AdminPage SSR authorization guard", () => {
  const originalEnv = process.env;

  beforeEach(() => {
    vi.clearAllMocks();
    process.env = { ...originalEnv };
  });

  afterEach(() => {
    vi.unstubAllEnvs();
    process.env = originalEnv;
    vi.restoreAllMocks();
  });

  it("production 환경에서 세션 쿠키가 없으면 notFound()를 호출해야 한다", async () => {
    vi.stubEnv("NODE_ENV", "production");
    cookieGetMock.mockReturnValue(undefined);

    await expect(AdminPage()).rejects.toThrow("NEXT_NOT_FOUND");
    expect(notFoundMock).toHaveBeenCalledTimes(1);
  });

  it("production 환경에서 일반 사용자(isPlatformSuperAdmin=false)는 notFound()로 차단해야 한다", async () => {
    vi.stubEnv("NODE_ENV", "production");
    vi.stubEnv("INTERNAL_API_URL", "http://api-internal:8080");
    cookieGetMock.mockReturnValue({ value: "signed_cookie" });

    const fetchSpy = vi.spyOn(global, "fetch").mockResolvedValueOnce({
      ok: true,
      json: async () => ({ discordUserId: "u1", username: "user", isPlatformSuperAdmin: false }),
    } as Response);

    await expect(AdminPage()).rejects.toThrow("NEXT_NOT_FOUND");
    expect(fetchSpy).toHaveBeenCalledWith(
      "http://api-internal:8080/api/v1/auth/me",
      expect.objectContaining({ headers: { Cookie: "RU_BEACON_SESSION=signed_cookie" }, cache: "no-store" })
    );
  });

  it("production 환경에서 플랫폼 최고 관리자(isPlatformSuperAdmin=true)는 렌더링을 허용해야 한다", async () => {
    vi.stubEnv("NODE_ENV", "production");
    cookieGetMock.mockReturnValue({ value: "admin_cookie" });
    vi.spyOn(global, "fetch").mockResolvedValueOnce({
      ok: true,
      json: async () => ({ discordUserId: "admin1", username: "admin", isPlatformSuperAdmin: true }),
    } as Response);

    const el = await AdminPage();
    expect(el).toBeTruthy();
    expect(notFoundMock).not.toHaveBeenCalled();
  });

  it("production 환경에서 백엔드 장애(fetch 예외) 시 Fail-Closed로 notFound()를 호출해야 한다", async () => {
    vi.stubEnv("NODE_ENV", "production");
    cookieGetMock.mockReturnValue({ value: "admin_cookie" });
    vi.spyOn(global, "fetch").mockRejectedValueOnce(new Error("ECONNREFUSED"));

    await expect(AdminPage()).rejects.toThrow("NEXT_NOT_FOUND");
  });

  it("production 환경에서 쿠키가 있어도 백엔드가 401/500 비-ok 응답 시 notFound()로 차단해야 한다", async () => {
    vi.stubEnv("NODE_ENV", "production");
    cookieGetMock.mockReturnValue({ value: "stale_cookie" });
    vi.spyOn(global, "fetch")
      .mockResolvedValueOnce({ ok: false, status: 401 } as Response)
      .mockResolvedValueOnce({ ok: false, status: 500 } as Response);

    await expect(AdminPage()).rejects.toThrow("NEXT_NOT_FOUND");
    await expect(AdminPage()).rejects.toThrow("NEXT_NOT_FOUND");
  });
});
