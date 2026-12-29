import {
  WorkflowSummary,
  WorkflowDetail,
  WorkflowActionResponse,
  UpdateWorkflowRequest,
  TenantConfig,
  InstanceItem,
  TenantMemberItem,
  UserProfile,
  AuditLogPage,
  DiscordChannelItem,
  DiscordRoleItem,
  ChatRelayConfig,
  UpdateChatRelayRequest,
  PublishPanelRequest,
  DiscordPanelItem,
  FunnelEventRequest,
  FunnelSummaryResponse,
  FeedbackRequest,
} from "@/types/workflow";

// Same-Origin 상대 경로: 운영은 Ingress, 로컬 개발은 next.config.mjs rewrites 프록시 사용
const API_BASE = "";

export class ApiError extends Error {
  readonly status: number;
  readonly code?: string;
  readonly details?: unknown;

  constructor(status: number, message: string, code?: string, details?: unknown) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
    this.details = details;
  }
}

async function parseErrorResponse(res: Response): Promise<ApiError> {
  const raw = await res.text().catch(() => "");
  if (raw) {
    try {
      const parsed = JSON.parse(raw) as Record<string, unknown>;
      const code = typeof parsed.error === "string" ? parsed.error : undefined;
      const rawMsg =
        typeof parsed.message === "string"
          ? parsed.message
          : typeof parsed.error === "string"
          ? parsed.error
          : res.statusText || `HTTP ${res.status}`;
      const msg = rawMsg.slice(0, 300);
      return new ApiError(res.status, msg, code, parsed);
    } catch {
      // 비-JSON 응답(프록시 HTML 오류 페이지·스택 조각)은 원문 노출을 차단함
      const fallbackMsg =
        res.status >= 500
          ? "서버 일시 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."
          : res.statusText || "요청 처리에 실패했습니다.";
      return new ApiError(res.status, fallbackMsg);
    }
  }
  const fallbackMsg =
    res.status >= 500
      ? "서버 일시 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."
      : res.statusText || `HTTP ${res.status}`;
  return new ApiError(res.status, fallbackMsg);
}

async function requestJson<T>(endpoint: string, options: RequestInit = {}): Promise<T> {
  let res: Response;
  try {
    res = await fetch(`${API_BASE}${endpoint}`, {
      ...options,
      credentials: "include",
      headers: {
        "Content-Type": "application/json",
        ...(options.headers || {}),
      },
    });
  } catch (err: unknown) {
    throw new ApiError(
      0,
      err instanceof Error ? err.message : "네트워크 연결에 실패했습니다.",
      "NETWORK_ERROR"
    );
  }

  if (!res.ok) {
    throw await parseErrorResponse(res);
  }

  if (res.status === 204) {
    return undefined as T;
  }

  return (await res.json()) as T;
}

/**
 * 세션 및 사용자 프로필 조회 (GET /api/v1/auth/me)
 * HTTP 401에서만 null을 반환하며 그 외 오류는 ApiError를 전파함.
 */
export async function fetchUserProfile(): Promise<UserProfile | null> {
  try {
    const data = await requestJson<{
      discordUserId: string;
      username: string;
      avatar?: string | null;
      isPlatformSuperAdmin?: boolean;
      tenants?: Array<{
        tenantId?: string;
        id?: string;
        guildName?: string;
        name?: string;
        role?: "OWNER" | "ADMIN";
        isOwner?: boolean;
      }>;
      ownedGuilds?: Array<{ id: string; name: string }>;
    }>("/api/v1/auth/me");

    const normalizedTenants: TenantMemberItem[] = (data.tenants || []).map((t) => ({
      tenantId: t.tenantId || t.id || "",
      guildName: t.guildName || t.name || "",
      role: t.role || (t.isOwner ? "OWNER" : "ADMIN"),
    }));

    return {
      discordUserId: data.discordUserId,
      username: data.username,
      avatar: data.avatar ?? null,
      isPlatformSuperAdmin: Boolean(data.isPlatformSuperAdmin),
      tenants: normalizedTenants,
      ownedGuilds: (data.ownedGuilds || []).map((g) => ({ id: g.id, name: g.name })),
    };
  } catch (err: unknown) {
    if (err instanceof ApiError && err.status === 401) {
      return null;
    }
    throw err;
  }
}

export function getDiscordLoginUrl(): string {
  return `${API_BASE}/api/v1/auth/discord/login`;
}

export async function logoutUser(): Promise<boolean> {
  await requestJson<{ status: string }>("/api/v1/auth/logout", { method: "POST" });
  return true;
}

export async function refreshUserGuilds(): Promise<{ status: string }> {
  return requestJson<{ status: string }>("/api/v1/auth/refresh-guilds", { method: "POST" });
}

export async function devMockLogin(
  discordUserId: string = "dev_user_999",
  username: string = "RuBeaconOwner",
  _role: "OWNER" | "ADMIN" = "OWNER"
): Promise<boolean> {
  await requestJson<{ status: string }>("/api/v1/auth/dev-mock-login", {
    method: "POST",
    body: JSON.stringify({ discordUserId, username }),
  });
  return true;
}

export async function fetchAuditLogs(params: {
  tenantId?: string;
  cursor?: string;
  limit?: number;
  adminSecret?: string;
}): Promise<AuditLogPage> {
  const query = new URLSearchParams();
  if (params.tenantId) query.set("tenantId", params.tenantId);
  if (params.cursor) query.set("cursor", params.cursor);
  if (params.limit) query.set("limit", params.limit.toString());

  const headers: Record<string, string> = {};
  if (params.adminSecret) {
    headers["X-Platform-Admin-Secret"] = params.adminSecret;
  }

  return requestJson<AuditLogPage>(`/api/v1/audit-logs?${query.toString()}`, { headers });
}

export async function fetchWorkflows(tenantId: string): Promise<WorkflowSummary[]> {
  return requestJson<WorkflowSummary[]>(
    `/api/v1/workflows?tenantId=${encodeURIComponent(tenantId)}`
  );
}

export async function fetchWorkflowDetail(id: string): Promise<WorkflowDetail | null> {
  try {
    return await requestJson<WorkflowDetail>(`/api/v1/workflows/${encodeURIComponent(id)}`);
  } catch (err: unknown) {
    if (err instanceof ApiError && err.status === 404) {
      return null;
    }
    throw err;
  }
}

export async function createWorkflow(data: {
  tenantId: string;
  name: string;
  description?: string;
  definition: string;
}): Promise<{ workflowId: string; version: number; status: string }> {
  return requestJson<{ workflowId: string; version: number; status: string }>("/api/v1/workflows", {
    method: "POST",
    body: JSON.stringify(data),
  });
}

export async function createWorkflowVersion(
  workflowId: string,
  definition: string
): Promise<{ workflowId: string; version: number; status: string }> {
  return requestJson<{ workflowId: string; version: number; status: string }>(
    `/api/v1/workflows/${encodeURIComponent(workflowId)}/versions`,
    {
      method: "POST",
      body: JSON.stringify({ definition }),
    }
  );
}

export async function updateWorkflow(
  workflowId: string,
  data: UpdateWorkflowRequest
): Promise<WorkflowActionResponse> {
  return requestJson<WorkflowActionResponse>(
    `/api/v1/workflows/${encodeURIComponent(workflowId)}`,
    {
      method: "PUT",
      body: JSON.stringify(data),
    }
  );
}

export async function toggleWorkflow(
  workflowId: string,
  active: boolean,
  version?: number
): Promise<WorkflowActionResponse> {
  return requestJson<WorkflowActionResponse>(
    `/api/v1/workflows/${encodeURIComponent(workflowId)}/toggle`,
    {
      method: "PATCH",
      body: JSON.stringify({ active, version }),
    }
  );
}

export async function deleteWorkflow(workflowId: string): Promise<WorkflowActionResponse> {
  return requestJson<WorkflowActionResponse>(
    `/api/v1/workflows/${encodeURIComponent(workflowId)}`,
    { method: "DELETE" }
  );
}

export async function deployWorkflow(
  workflowId: string,
  version?: number
): Promise<{ workflowId: string; activeVersion: number; status: string }> {
  return requestJson<{ workflowId: string; activeVersion: number; status: string }>(
    `/api/v1/workflows/${encodeURIComponent(workflowId)}/deploy`,
    {
      method: "POST",
      body: JSON.stringify({ version }),
    }
  );
}

export async function rollbackWorkflow(
  workflowId: string,
  targetVersion: number
): Promise<{ workflowId: string; activeVersion: number; status: string }> {
  return requestJson<{ workflowId: string; activeVersion: number; status: string }>(
    `/api/v1/workflows/${encodeURIComponent(workflowId)}/rollback`,
    {
      method: "POST",
      body: JSON.stringify({ targetVersion }),
    }
  );
}

export async function saveOnboarding(
  data: TenantConfig
): Promise<{ tenantId: string; status: string }> {
  if (data.policyMode !== "DISABLED" && data.policyMode !== "MONITOR") {
    throw new ApiError(400, "v0.2.0에서는 DISABLED 또는 MONITOR 정책 모드만 지원합니다.", "INVALID_POLICY_MODE");
  }
  return requestJson<{ tenantId: string; status: string }>("/api/v1/tenants/onboarding", {
    method: "POST",
    body: JSON.stringify({
      tenantId: data.tenantId,
      name: data.name,
      discordGuildId: data.discordGuildId,
      adminRoleId: data.adminRoleId || null,
      authChannelId: data.authChannelId || null,
      policyMode: data.policyMode,
    }),
  });
}

export async function fetchTenantDetail(
  tenantId: string
): Promise<(TenantConfig & { instances: InstanceItem[] }) | null> {
  try {
    const data = await requestJson<TenantConfig & { id?: string; instances: InstanceItem[] }>(
      `/api/v1/tenants/${encodeURIComponent(tenantId)}`
    );
    return {
      ...data,
      tenantId: data.tenantId || data.id || tenantId,
    };
  } catch (err: unknown) {
    if (err instanceof ApiError && err.status === 404) {
      return null;
    }
    throw err;
  }
}

export async function issueInstanceToken(data: {
  tenantId: string;
  instanceId: string;
  name: string;
  instanceType: "PROXY" | "BACKEND";
  networkId?: string;
}): Promise<{ instanceId: string; tenantId?: string; token: string; status: string }> {
  return requestJson<{ instanceId: string; tenantId?: string; token: string; status: string }>(
    "/api/v1/instances/token",
    {
      method: "POST",
      body: JSON.stringify(data),
    }
  );
}

export async function fetchDiscordChannels(tenantId: string): Promise<DiscordChannelItem[]> {
  return requestJson<DiscordChannelItem[]>(
    `/api/v1/tenants/${encodeURIComponent(tenantId)}/discord/channels`
  );
}

export async function fetchDiscordRoles(tenantId: string): Promise<DiscordRoleItem[]> {
  return requestJson<DiscordRoleItem[]>(
    `/api/v1/tenants/${encodeURIComponent(tenantId)}/discord/roles`
  );
}

export async function fetchChatRelay(tenantId: string): Promise<ChatRelayConfig> {
  return requestJson<ChatRelayConfig>(
    `/api/v1/tenants/${encodeURIComponent(tenantId)}/chat-relay`
  );
}

export async function updateChatRelay(
  tenantId: string,
  data: UpdateChatRelayRequest
): Promise<ChatRelayConfig> {
  return requestJson<ChatRelayConfig>(
    `/api/v1/tenants/${encodeURIComponent(tenantId)}/chat-relay`,
    {
      method: "PUT",
      body: JSON.stringify(data),
    }
  );
}

export async function fetchPanels(tenantId: string): Promise<DiscordPanelItem[]> {
  return requestJson<DiscordPanelItem[]>(
    `/api/v1/panels?tenantId=${encodeURIComponent(tenantId)}`
  );
}

export async function publishPanel(
  data: PublishPanelRequest
): Promise<{ panelId: string; status: string; streamEntryId: string }> {
  return requestJson<{ panelId: string; status: string; streamEntryId: string }>(
    "/api/v1/panels/publish",
    {
      method: "POST",
      body: JSON.stringify(data),
    }
  );
}

export async function sendFunnelEvent(data: FunnelEventRequest): Promise<boolean> {
  try {
    await requestJson<{ status: string }>("/api/v1/telemetry/funnel", {
      method: "POST",
      body: JSON.stringify({
        sessionId: data.sessionId,
        stage: data.stage,
        tenantId: data.tenantId ?? null,
        metadata: data.metadata ?? "{}",
      }),
    });
    return true;
  } catch {
    return false;
  }
}

export async function unlockAdminSession(secret: string): Promise<{ verified: boolean; expiresInSeconds: number }> {
  return requestJson<{ verified: boolean; expiresInSeconds: number }>("/api/v1/auth/admin-session", {
    method: "POST",
    body: JSON.stringify({ secret }),
  });
}

export async function lockAdminSession(): Promise<{ verified: boolean }> {
  return requestJson<{ verified: boolean }>("/api/v1/auth/admin-session", {
    method: "DELETE",
  });
}

export async function fetchAdminFunnel(
  days: number = 30,
  adminSecret?: string
): Promise<FunnelSummaryResponse> {
  const clampedDays = Math.min(365, Math.max(1, Math.trunc(days)));
  const headers: Record<string, string> = {};
  if (adminSecret) {
    headers["X-Platform-Admin-Secret"] = adminSecret;
  }
  return requestJson<FunnelSummaryResponse>(
    `/api/v1/admin/funnel?days=${encodeURIComponent(String(clampedDays))}`,
    { headers }
  );
}

export async function submitFeedback(data: FeedbackRequest): Promise<{ status: string }> {
  const { screenshot, ...payload } = data;
  if (screenshot) {
    const form = new FormData();
    form.append("payload", JSON.stringify(payload));
    form.append("screenshot", screenshot);
    let res: Response;
    try {
      // multipart boundary를 브라우저가 자동 생성하도록 Content-Type 헤더를 지정하지 않음
      res = await fetch(`${API_BASE}/api/v1/feedback`, {
        method: "POST",
        credentials: "include",
        body: form,
      });
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : "네트워크 연결 오류";
      throw new ApiError(0, `API 서버(${API_BASE || window.location.origin})와 연결할 수 없습니다: ${msg}`);
    }
    if (!res.ok) {
      throw await parseErrorResponse(res);
    }
    return (await res.json()) as { status: string };
  }
  return requestJson<{ status: string }>("/api/v1/feedback", {
    method: "POST",
    body: JSON.stringify(payload),
  });
}
