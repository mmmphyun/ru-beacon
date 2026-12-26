"use client";

import React, { useEffect, useState } from "react";
import type { DiscordChannelItem, DiscordRoleItem, PolicyMode } from "@/types/workflow";
import {
  ApiError,
  fetchChatRelay,
  fetchDiscordChannels,
  fetchDiscordRoles,
  fetchTenantDetail,
  saveOnboarding,
  updateChatRelay,
} from "@/lib/api";
import { SNOWFLAKE_REGEX } from "@/lib/plugin-config";
import { Card, CardHeader, CardTitle, CardDescription, CardContent } from "@/components/ui/card";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { AlertTriangle, Check, MessageSquare, Shield } from "lucide-react";

interface ServerSettingsPanelProps {
  tenantId: string;
  isOwner: boolean;
}

export function ServerSettingsPanel({ tenantId, isOwner }: ServerSettingsPanelProps) {
  const [channels, setChannels] = useState<DiscordChannelItem[]>([]);
  const [roles, setRoles] = useState<DiscordRoleItem[]>([]);

  // 채팅 릴레이 상태
  const [relayEnabled, setRelayEnabled] = useState(false);
  const [relayChannelId, setRelayChannelId] = useState("");
  const [mcFormat, setMcFormat] = useState("[Discord] {author}: {message}");
  const [discordFormat, setDiscordFormat] = useState("**[{author}]** {message}");
  const [relayStatus, setRelayStatus] = useState<{ ok: boolean; text: string } | null>(null);
  const [savingRelay, setSavingRelay] = useState(false);

  // 2FA Monitor 상태
  const [tenantName, setTenantName] = useState("");
  const [discordGuildId, setDiscordGuildId] = useState("");
  const [adminRoleId, setAdminRoleId] = useState("");
  const [authChannelId, setAuthChannelId] = useState("");
  const [policyMode, setPolicyMode] = useState<PolicyMode>("MONITOR");
  const [policyStatus, setPolicyStatus] = useState<{ ok: boolean; text: string } | null>(null);
  const [savingPolicy, setSavingPolicy] = useState(false);

  useEffect(() => {
    fetchDiscordChannels(tenantId).then(setChannels).catch(() => setChannels([]));
    fetchDiscordRoles(tenantId).then(setRoles).catch(() => setRoles([]));
    fetchChatRelay(tenantId)
      .then((cfg) => {
        setRelayEnabled(cfg.enabled);
        setRelayChannelId(cfg.discordChannelId || "");
        setMcFormat(cfg.mcFormat || "[Discord] {author}: {message}");
        setDiscordFormat(cfg.discordFormat || "**[{author}]** {message}");
      })
      .catch(() => {
        setRelayStatus({ ok: false, text: "채팅 릴레이 설정을 불러오지 못했습니다." });
      });
    fetchTenantDetail(tenantId)
      .then((detail) => {
        if (!detail) return;
        setTenantName(detail.name);
        setDiscordGuildId(detail.discordGuildId);
        setAdminRoleId(detail.adminRoleId || "");
        setAuthChannelId(detail.authChannelId || "");
        setPolicyMode(detail.policyMode === "DISABLED" ? "DISABLED" : "MONITOR");
      })
      .catch(() => {
        setPolicyStatus({ ok: false, text: "2FA 정책 설정을 불러오지 못했습니다." });
      });
  }, [tenantId]);

  const handleSaveRelay = async (e: React.FormEvent) => {
    e.preventDefault();
    setRelayStatus(null);
    const trimmedChannel = relayChannelId.trim();
    if (relayEnabled && !SNOWFLAKE_REGEX.test(trimmedChannel)) {
      setRelayStatus({ ok: false, text: "채팅 릴레이 활성화 시 유효한 Discord 채널 ID(17-20자리)가 필요합니다." });
      return;
    }
    setSavingRelay(true);
    try {
      await updateChatRelay(tenantId, {
        enabled: relayEnabled,
        discordChannelId: trimmedChannel || null,
        mcFormat: mcFormat.slice(0, 128),
        discordFormat: discordFormat.slice(0, 128),
      });
      setRelayStatus({ ok: true, text: "양방향 채팅 릴레이 설정을 저장했습니다." });
    } catch (err) {
      setRelayStatus({ ok: false, text: err instanceof ApiError ? err.message : "채팅 릴레이 저장에 실패했습니다." });
    } finally {
      setSavingRelay(false);
    }
  };

  const handleSavePolicy = async (e: React.FormEvent) => {
    e.preventDefault();
    setPolicyStatus(null);
    if (!SNOWFLAKE_REGEX.test(discordGuildId.trim())) {
      setPolicyStatus({ ok: false, text: "테넌트 Discord 서버 ID가 확인되지 않았습니다." });
      return;
    }
    if (adminRoleId.trim() && !SNOWFLAKE_REGEX.test(adminRoleId.trim())) {
      setPolicyStatus({ ok: false, text: "관리자 역할 ID는 17-20자리 숫자여야 합니다." });
      return;
    }
    if (authChannelId.trim() && !SNOWFLAKE_REGEX.test(authChannelId.trim())) {
      setPolicyStatus({ ok: false, text: "알림 채널 ID는 17-20자리 숫자여야 합니다." });
      return;
    }
    setSavingPolicy(true);
    try {
      await saveOnboarding({
        tenantId,
        name: tenantName,
        discordGuildId: discordGuildId.trim(),
        adminRoleId: adminRoleId.trim() || null,
        authChannelId: authChannelId.trim() || null,
        policyMode,
      });
      setPolicyStatus({ ok: true, text: "관리자 2FA Monitor 정책을 저장했습니다." });
    } catch (err) {
      setPolicyStatus({ ok: false, text: err instanceof ApiError ? err.message : "2FA 정책 저장에 실패했습니다." });
    } finally {
      setSavingPolicy(false);
    }
  };

  const renderChannelField = (id: string, value: string, onChange: (v: string) => void) =>
    channels.length > 0 ? (
      <select
        id={id}
        value={value}
        onChange={(e) => onChange(e.target.value)}
        className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring"
      >
        <option value="">채널 선택 안 함</option>
        {channels.map((ch) => (
          <option key={ch.id} value={ch.id}>#{ch.name}</option>
        ))}
      </select>
    ) : (
      <Input id={id} inputMode="numeric" value={value} onChange={(e) => onChange(e.target.value)} placeholder="123456789012345678" />
    );

  return (
    <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
      <Card className="border-border bg-card">
        <CardHeader>
          <CardTitle className="text-sm font-semibold flex items-center gap-2">
            <MessageSquare className="w-4 h-4 text-primary" />
            양방향 채팅 릴레이
          </CardTitle>
          <CardDescription className="text-xs">
            지정 Discord 채널과 인게임 채팅을 연결합니다. 봇 에코 루프와 @everyone 멘션은 자동 차단됩니다.
          </CardDescription>
        </CardHeader>
        <CardContent>
          <form onSubmit={handleSaveRelay} className="space-y-3">
            <label className="flex items-center gap-2 text-xs text-foreground cursor-pointer">
              <input
                type="checkbox"
                checked={relayEnabled}
                onChange={(e) => setRelayEnabled(e.target.checked)}
                className="rounded border-border"
              />
              채팅 릴레이 활성화
            </label>
            <div className="space-y-1">
              <label htmlFor="relay-channel" className="text-[11px] font-semibold text-foreground">연결 Discord 채널</label>
              {renderChannelField("relay-channel", relayChannelId, setRelayChannelId)}
            </div>
            <div className="space-y-1">
              <label htmlFor="relay-mc-fmt" className="text-[11px] font-semibold text-foreground">MC 출력 형식 (최대 128자)</label>
              <Input id="relay-mc-fmt" maxLength={128} value={mcFormat} onChange={(e) => setMcFormat(e.target.value)} />
            </div>
            <div className="space-y-1">
              <label htmlFor="relay-dc-fmt" className="text-[11px] font-semibold text-foreground">Discord 출력 형식 (최대 128자)</label>
              <Input id="relay-dc-fmt" maxLength={128} value={discordFormat} onChange={(e) => setDiscordFormat(e.target.value)} />
            </div>
            {relayStatus && (
              <div role={relayStatus.ok ? "status" : "alert"} className={`flex items-center gap-1.5 text-xs ${relayStatus.ok ? "text-success" : "text-destructive"}`}>
                {relayStatus.ok ? <Check className="w-3.5 h-3.5" /> : <AlertTriangle className="w-3.5 h-3.5" />}
                <span>{relayStatus.text}</span>
              </div>
            )}
            <Button type="submit" size="sm" disabled={savingRelay} className="h-8 text-xs">
              채팅 릴레이 저장
            </Button>
          </form>
        </CardContent>
      </Card>

      <Card className="border-border bg-card">
        <CardHeader>
          <CardTitle className="text-sm font-semibold flex items-center gap-2">
            <Shield className="w-4 h-4 text-primary" />
            관리자 2FA Monitor 모드
          </CardTitle>
          <CardDescription className="text-xs">
            지정 관리자 역할 보유자가 접속하면 알림과 감사 로그만 남깁니다. 접속 차단(Enforce)은 v0.3 이연입니다.
          </CardDescription>
        </CardHeader>
        <CardContent>
          <form onSubmit={handleSavePolicy} className="space-y-3">
            <div className="space-y-1">
              <label htmlFor="sec-policy-mode" className="text-[11px] font-semibold text-foreground">보안 정책 모드</label>
              <select
                id="sec-policy-mode"
                value={policyMode}
                disabled={!isOwner}
                onChange={(e) => setPolicyMode(e.target.value as PolicyMode)}
                className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring disabled:opacity-50"
              >
                <option value="MONITOR">MONITOR (알림·감사 로그 전용)</option>
                <option value="DISABLED">DISABLED (비활성화)</option>
              </select>
            </div>
            <div className="space-y-1">
              <label htmlFor="sec-admin-role" className="text-[11px] font-semibold text-foreground">관리자 역할</label>
              {roles.length > 0 ? (
                <select
                  id="sec-admin-role"
                  value={adminRoleId}
                  disabled={!isOwner}
                  onChange={(e) => setAdminRoleId(e.target.value)}
                  className="w-full h-9 rounded border border-input bg-background px-2.5 text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring disabled:opacity-50"
                >
                  <option value="">역할 선택 안 함</option>
                  {roles.map((r) => (
                    <option key={r.id} value={r.id}>@{r.name}</option>
                  ))}
                </select>
              ) : (
                <Input id="sec-admin-role" inputMode="numeric" disabled={!isOwner} value={adminRoleId} onChange={(e) => setAdminRoleId(e.target.value)} placeholder="999888777666555444" />
              )}
            </div>
            <div className="space-y-1">
              <label htmlFor="sec-auth-channel" className="text-[11px] font-semibold text-foreground">알림 채널</label>
              {renderChannelField("sec-auth-channel", authChannelId, setAuthChannelId)}
            </div>
            {policyStatus && (
              <div role={policyStatus.ok ? "status" : "alert"} className={`flex items-center gap-1.5 text-xs ${policyStatus.ok ? "text-success" : "text-destructive"}`}>
                {policyStatus.ok ? <Check className="w-3.5 h-3.5" /> : <AlertTriangle className="w-3.5 h-3.5" />}
                <span>{policyStatus.text}</span>
              </div>
            )}
            <Button type="submit" size="sm" disabled={savingPolicy || !isOwner} className="h-8 text-xs">
              2FA 정책 저장
            </Button>
          </form>
        </CardContent>
      </Card>
    </div>
  );
}
