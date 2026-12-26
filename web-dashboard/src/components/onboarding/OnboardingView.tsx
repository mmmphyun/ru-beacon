"use client";

import React, { useState, useEffect, useRef } from "react";
import { DiscordChannelItem, DiscordRoleItem, PolicyMode, TenantConfig } from "@/types/workflow";
import {
  ApiError,
  saveOnboarding,
  issueInstanceToken,
  fetchTenantDetail,
  fetchUserProfile,
  fetchDiscordChannels,
  fetchDiscordRoles,
} from "@/lib/api";
import {
  buildDiscordBotInviteUrl,
  generatePluginConfigYaml,
  SNOWFLAKE_REGEX,
} from "@/lib/plugin-config";
import { trackFunnelStage } from "@/lib/funnel";
import { Card, CardHeader, CardTitle, CardDescription, CardContent, CardFooter } from "@/components/ui/card";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  Bot,
  Key,
  Radio,
  Copy,
  Check,
  ExternalLink,
  ArrowRight,
  ChevronLeft,
  Zap,
  HelpCircle,
  AlertTriangle,
} from "lucide-react";

interface OnboardingViewProps {
  tenantId: string;
  isOwner?: boolean;
  ownedGuilds?: { id: string; name: string }[];
  onComplete?: () => void;
}

function getErrorMessage(err: unknown, fallback: string): string {
  if (err instanceof ApiError) return err.message;
  if (err instanceof Error && err.message) return err.message;
  return fallback;
}

export function OnboardingView({ tenantId, isOwner = true, ownedGuilds, onComplete }: OnboardingViewProps) {
  const [currentStep, setCurrentStep] = useState<1 | 2 | 3>(1);
  const [guildsList, setGuildsList] = useState<{ id: string; name: string }[]>(ownedGuilds || []);
  const [roles, setRoles] = useState<DiscordRoleItem[]>([]);
  const [channels, setChannels] = useState<DiscordChannelItem[]>([]);

  const [config, setConfig] = useState<TenantConfig>({
    tenantId,
    name: "Ru-Beacon 마인크래프트 서버",
    discordGuildId: "",
    adminRoleId: "",
    policyMode: "MONITOR",
    authChannelId: "",
  });

  const [newInstanceId, setNewInstanceId] = useState("survival-node-01");
  const [newInstanceName, setNewInstanceName] = useState("야생 1번 서버");
  const [issuedToken, setIssuedToken] = useState<{ instanceId: string; token: string } | null>(null);
  const [copied, setCopied] = useState(false);
  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const [isOnline, setIsOnline] = useState(false);
  const [lastPingTime, setLastPingTime] = useState<string | null>(null);
  const [hasExistingTenant, setHasExistingTenant] = useState(false);
  const pollingRef = useRef<ReturnType<typeof setInterval> | null>(null);

  const activeTenantId = config.tenantId;
  const discordClientId = process.env.NEXT_PUBLIC_DISCORD_CLIENT_ID || "";
  const discordInviteUrl = buildDiscordBotInviteUrl(discordClientId, config.discordGuildId);

  useEffect(() => {
    if (ownedGuilds && ownedGuilds.length > 0) {
      setGuildsList(ownedGuilds);
      return;
    }
    fetchUserProfile()
      .then((u) => {
        if (u?.ownedGuilds && u.ownedGuilds.length > 0) {
          setGuildsList(u.ownedGuilds);
        }
      })
      .catch(() => {
        // 길드 목록은 수동 입력으로 대체 가능
      });
  }, [ownedGuilds]);

  useEffect(() => {
    setHasExistingTenant(false);
    fetchTenantDetail(tenantId)
      .then((res) => {
        if (!res) return;
        setHasExistingTenant(true);
        setConfig((prev) => ({
          ...prev,
          tenantId: res.tenantId,
          name: res.name || prev.name,
          discordGuildId: res.discordGuildId || prev.discordGuildId,
          adminRoleId: res.adminRoleId ?? prev.adminRoleId,
          policyMode: res.policyMode === "DISABLED" ? "DISABLED" : "MONITOR",
          authChannelId: res.authChannelId ?? prev.authChannelId,
        }));
        if (res.instances && res.instances.length > 0) {
          const firstInst = res.instances[0];
          setNewInstanceId(firstInst.id);
          setNewInstanceName(firstInst.name);
          if (firstInst.status === "ONLINE") {
            setIsOnline(true);
          }
        }
      })
      .catch(() => {
        // 신규 테넌트 초기 진입 시 404 이외 오류도 온보딩 폼 입력 자체는 허용
      });
  }, [tenantId]);

  useEffect(() => {
    if (!activeTenantId) return;
    fetchDiscordRoles(activeTenantId).then(setRoles).catch(() => setRoles([]));
    fetchDiscordChannels(activeTenantId).then(setChannels).catch(() => setChannels([]));
  }, [activeTenantId]);

  // Step 3 진입 시 config.tenantId 기준 2초 간격 하트비트 폴링
  useEffect(() => {
    if (currentStep === 3 && !isOnline) {
      pollingRef.current = setInterval(async () => {
        try {
          const detail = await fetchTenantDetail(activeTenantId);
          const onlineInst = detail?.instances?.find((i) => i.status === "ONLINE");
          if (onlineInst) {
            setIsOnline(true);
            setLastPingTime(new Date().toLocaleTimeString("ko-KR"));
            trackFunnelStage("FIRST_HEARTBEAT", { tenantId: activeTenantId });
            if (pollingRef.current) clearInterval(pollingRef.current);
          }
        } catch {
          // 일시적 폴링 오류는 다음 주기에 재시도
        }
      }, 2000);
    }

    return () => {
      if (pollingRef.current) clearInterval(pollingRef.current);
    };
  }, [currentStep, isOnline, activeTenantId]);

  const handleStep1Submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg(null);
    if (!SNOWFLAKE_REGEX.test(config.discordGuildId.trim())) {
      setErrorMsg("Discord 서버 ID는 17-20자리 숫자(Snowflake)여야 합니다.");
      return;
    }
    if (!config.name.trim()) {
      setErrorMsg("서버 표시 이름을 입력해 주세요.");
      return;
    }
    if (config.adminRoleId && !SNOWFLAKE_REGEX.test(config.adminRoleId.trim())) {
      setErrorMsg("관리자 역할 ID는 17-20자리 숫자(Snowflake)여야 합니다.");
      return;
    }
    if (config.authChannelId && !SNOWFLAKE_REGEX.test(config.authChannelId.trim())) {
      setErrorMsg("알림 채널 ID는 17-20자리 숫자(Snowflake)여야 합니다.");
      return;
    }

    setLoading(true);
    try {
      await saveOnboarding({
        ...config,
        discordGuildId: config.discordGuildId.trim(),
        name: config.name.trim(),
        adminRoleId: config.adminRoleId?.trim() || null,
        authChannelId: config.authChannelId?.trim() || null,
      });
      trackFunnelStage("ONBOARDING_COMPLETE", { tenantId: activeTenantId });
      setCurrentStep(2);
    } catch (err) {
      setErrorMsg(getErrorMessage(err, "온보딩 설정 저장에 실패했습니다."));
    } finally {
      setLoading(false);
    }
  };

  const handleIssueToken = async () => {
    setErrorMsg(null);
    if (!newInstanceId.trim() || !newInstanceName.trim()) {
      setErrorMsg("인스턴스 식별자와 이름을 모두 입력해 주세요.");
      return;
    }
    setLoading(true);
    try {
      const res = await issueInstanceToken({
        tenantId: activeTenantId,
        instanceId: newInstanceId.trim(),
        name: newInstanceName.trim(),
        instanceType: "BACKEND",
      });
      setIssuedToken({ instanceId: res.instanceId, token: res.token });
    } catch (err) {
      setErrorMsg(getErrorMessage(err, "인스턴스 토큰 발급에 실패했습니다."));
    } finally {
      setLoading(false);
    }
  };

  const generatedYaml = generatePluginConfigYaml({
    serverUrl: process.env.NEXT_PUBLIC_PLUGIN_WSS_URL || undefined,
    tenantId: activeTenantId,
    instanceId: issuedToken?.instanceId || newInstanceId,
    instanceToken: issuedToken?.token || "발급_후_자동_생성됩니다",
    enabled: true,
  });

  const copyToClipboard = async (text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setErrorMsg("클립보드 복사에 실패했습니다. 설정 텍스트를 직접 선택해 복사해 주세요.");
    }
  };

  return (
    <div className="max-w-4xl mx-auto space-y-6">
      <div className="border-b border-border pb-4 space-y-1">
        <h2 className="text-xl font-bold tracking-tight text-foreground">
          Ru-Beacon 서버 관리 콘솔 온보딩
        </h2>
        <p className="text-xs text-muted-foreground">
          마인크래프트 서버와 디스코드 서버를 연결하는 3단계 설정입니다.
        </p>
      </div>

      <nav aria-label="온보딩 진행 단계" className="grid grid-cols-1 sm:grid-cols-3 gap-2">
        {[
          { step: 1 as const, label: "Step 1. 디스코드 서버 연결", Icon: Bot },
          { step: 2 as const, label: "Step 2. 인스턴스 토큰 발급", Icon: Key },
          { step: 3 as const, label: "Step 3. 연결 상태 확인", Icon: Radio },
        ].map(({ step, label, Icon }) => (
          <div
            key={step}
            aria-current={currentStep === step ? "step" : undefined}
            className={`p-3 rounded border text-xs transition-colors ${
              currentStep === step
                ? "border-primary bg-primary/10 text-foreground"
                : currentStep > step
                ? "border-border bg-card text-muted-foreground"
                : "border-border/60 bg-surface text-muted-foreground/60"
            }`}
          >
            <div className="flex items-center gap-2 font-mono font-semibold">
              <Icon className="w-3.5 h-3.5 text-primary shrink-0" />
              <span>{label}</span>
            </div>
          </div>
        ))}
      </nav>

      {errorMsg && (
        <div
          role="alert"
          className="p-3 rounded border border-destructive/40 bg-destructive/10 text-destructive text-xs flex items-center gap-2"
        >
          <AlertTriangle className="w-4 h-4 shrink-0" />
          <span>{errorMsg}</span>
        </div>
      )}

      {currentStep === 1 && (
        <form onSubmit={handleStep1Submit}>
          <Card className="border-border bg-card">
            <CardHeader>
              <div className="flex items-center gap-2">
                <Bot className="w-4 h-4 text-primary" />
                <CardTitle>Step 1. Discord 서버 연결 및 최소 권한 봇 초대</CardTitle>
              </div>
              <CardDescription>
                연동할 Discord 서버를 드롭다운에서 선택하고, 필요한 최소 권한만 가진 Ru-Beacon 봇을 초대합니다.
              </CardDescription>
            </CardHeader>
            <CardContent className="space-y-4">
              <div className="p-3.5 rounded border border-border bg-surface flex flex-col sm:flex-row sm:items-center justify-between gap-3 text-xs">
                <div className="space-y-0.5">
                  <span className="font-semibold text-foreground">최소 권한 봇 초대</span>
                  <p className="text-muted-foreground text-[11px]">
                    Administrator 권한을 요청하지 않고 메시지·임베드·역할 관리 최소 권한만 요청합니다.
                  </p>
                </div>
                {discordInviteUrl ? (
                  <a
                    href={discordInviteUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center justify-center gap-1.5 px-3 py-1.5 rounded border border-primary/40 bg-primary/10 text-primary hover:bg-primary/20 text-xs font-medium transition-colors shrink-0"
                  >
                    <ExternalLink className="w-3.5 h-3.5" />
                    최소 권한으로 봇 초대하기
                  </a>
                ) : (
                  <span className="text-[11px] font-mono text-muted-foreground shrink-0">
                    봇 클라이언트 ID 미설정
                  </span>
                )}
              </div>

              {guildsList.length > 0 && (
                <div className="space-y-1.5 p-3 rounded border border-border/80 bg-surface/50">
                  <label htmlFor="onb-guild-select" className="text-xs font-semibold text-foreground">
                    Discord 서버 선택
                  </label>
                  <select
                    id="onb-guild-select"
                    aria-label="소유한 Discord 서버 선택"
                    className="w-full text-xs rounded border border-input bg-background px-3 py-2 text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary h-9"
                    defaultValue=""
                    onChange={(e) => {
                      const selected = guildsList.find((g) => g.id === e.target.value);
                      if (selected) {
                        setConfig((prev) => ({
                          ...prev,
                          discordGuildId: selected.id,
                          name: selected.name,
                          tenantId: hasExistingTenant ? prev.tenantId : `tenant_${selected.id.slice(-12)}`,
                        }));
                      }
                    }}
                  >
                    <option value="" disabled>
                      연동할 Discord 서버를 선택하세요
                    </option>
                    {guildsList.map((guild) => (
                      <option key={guild.id} value={guild.id}>
                        {guild.name} ({guild.id})
                      </option>
                    ))}
                  </select>
                </div>
              )}

              <div className="grid grid-cols-1 md:grid-cols-2 gap-4 pt-1">
                <div className="space-y-1.5">
                  <label htmlFor="onb-guild-id" className="text-xs font-semibold text-foreground">
                    서버 고유 식별자(길드 ID)
                  </label>
                  <Input
                    id="onb-guild-id"
                    inputMode="numeric"
                    className="font-mono"
                    value={config.discordGuildId}
                    onChange={(e) => setConfig({ ...config, discordGuildId: e.target.value })}
                    placeholder="123456789012345678"
                  />
                </div>
                <div className="space-y-1.5">
                  <label htmlFor="onb-name" className="text-xs font-semibold text-foreground">
                    서버 표시 이름
                  </label>
                  <Input
                    id="onb-name"
                    value={config.name}
                    onChange={(e) => setConfig({ ...config, name: e.target.value })}
                    placeholder="Ru-Beacon 마인크래프트 서버"
                    maxLength={100}
                  />
                </div>
              </div>

              <div className="grid grid-cols-1 md:grid-cols-2 gap-4 pt-1">
                <div className="space-y-1.5">
                  <label htmlFor="onb-admin-role" className="text-xs font-semibold text-foreground">
                    관리자 역할 선택 (2FA Monitor 알림 대상)
                  </label>
                  {roles.length > 0 ? (
                    <select
                      id="onb-admin-role"
                      value={config.adminRoleId || ""}
                      onChange={(e) => setConfig({ ...config, adminRoleId: e.target.value })}
                      className="w-full text-xs rounded border border-input bg-background px-3 py-2 text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary h-9"
                    >
                      <option value="">선택 안 함</option>
                      {roles.map((r) => (
                        <option key={r.id} value={r.id}>
                          @{r.name}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <Input
                      id="onb-admin-role"
                      inputMode="numeric"
                      className="font-mono"
                      value={config.adminRoleId || ""}
                      onChange={(e) => setConfig({ ...config, adminRoleId: e.target.value })}
                      placeholder="Discord 관리자 역할 ID (선택)"
                    />
                  )}
                </div>

                <div className="space-y-1.5">
                  <label htmlFor="onb-auth-channel" className="text-xs font-semibold text-foreground">
                    2FA Monitor 알림 채널 (선택)
                  </label>
                  {channels.length > 0 ? (
                    <select
                      id="onb-auth-channel"
                      value={config.authChannelId || ""}
                      onChange={(e) => setConfig({ ...config, authChannelId: e.target.value })}
                      className="w-full text-xs rounded border border-input bg-background px-3 py-2 text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary h-9"
                    >
                      <option value="">선택 안 함</option>
                      {channels.map((ch) => (
                        <option key={ch.id} value={ch.id}>
                          #{ch.name}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <Input
                      id="onb-auth-channel"
                      inputMode="numeric"
                      className="font-mono"
                      value={config.authChannelId || ""}
                      onChange={(e) => setConfig({ ...config, authChannelId: e.target.value })}
                      placeholder="Discord 알림 채널 ID (선택)"
                    />
                  )}
                </div>
              </div>

              <div className="space-y-1.5">
                <label htmlFor="onb-policy-mode" className="text-xs font-semibold text-foreground">
                  2FA 보안 정책 모드 (v0.2.0)
                </label>
                <select
                  id="onb-policy-mode"
                  aria-label="2FA 보안 정책 모드"
                  value={config.policyMode}
                  onChange={(e) => setConfig({ ...config, policyMode: e.target.value as PolicyMode })}
                  className="w-full md:w-1/2 text-xs rounded border border-input bg-background px-3 py-2 text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary h-9"
                >
                  <option value="MONITOR">MONITOR (알림·감사 로그 전용)</option>
                  <option value="DISABLED">DISABLED (비활성화)</option>
                </select>
                <p className="text-[11px] text-muted-foreground">
                  접속 차단(Enforce) 모드는 Discord 장애 시 서버장 Lockout 방지를 위해 v0.3으로 이연되었습니다.
                </p>
              </div>
            </CardContent>
            <CardFooter className="flex justify-end border-t border-border pt-4">
              <Button
                type="submit"
                size="sm"
                disabled={loading || !isOwner}
                className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground font-semibold gap-1.5"
              >
                다음: 인스턴스 토큰 발급
                <ArrowRight className="w-3.5 h-3.5" />
              </Button>
            </CardFooter>
          </Card>
        </form>
      )}

      {currentStep === 2 && (
        <Card className="border-border bg-card">
          <CardHeader>
            <div className="flex items-center gap-2">
              <Key className="w-4 h-4 text-primary" />
              <CardTitle>Step 2. 인스턴스 토큰 발급 및 플러그인 설정</CardTitle>
            </div>
            <CardDescription>
              마인크래프트 서버를 안전하게 인증할 전용 토큰을 발급합니다. 토큰 원문은 지금 한 번만 표시됩니다.
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-4">
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <div className="space-y-1.5">
                <label htmlFor="onb-inst-id" className="text-xs font-semibold text-foreground">
                  인스턴스 식별자
                </label>
                <Input
                  id="onb-inst-id"
                  value={newInstanceId}
                  onChange={(e) => setNewInstanceId(e.target.value)}
                  placeholder="survival-node-01"
                />
              </div>
              <div className="space-y-1.5">
                <label htmlFor="onb-inst-name" className="text-xs font-semibold text-foreground">
                  인스턴스 이름
                </label>
                <Input
                  id="onb-inst-name"
                  value={newInstanceName}
                  onChange={(e) => setNewInstanceName(e.target.value)}
                  placeholder="야생 1번 서버"
                />
              </div>
            </div>

            <div className="pt-1">
              <Button
                type="button"
                size="sm"
                onClick={handleIssueToken}
                disabled={loading || !newInstanceId.trim() || !newInstanceName.trim() || !isOwner}
                className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground font-semibold gap-1.5"
              >
                <Zap className="w-3.5 h-3.5" />
                토큰 발급 및 config.yml 생성
              </Button>
            </div>

            <div className="rounded border border-border bg-surface overflow-hidden">
              <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2 px-3.5 py-2 border-b border-border bg-card text-xs">
                <span className="font-mono text-[11px] text-muted-foreground">
                  plugins/RuBeaconPlugin/config.yml 파일에 아래 평탄 설정을 그대로 붙여넣으십시오.
                </span>
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  onClick={() => copyToClipboard(generatedYaml)}
                  className="h-6 text-[11px] border-border hover:bg-muted gap-1 px-2 font-mono shrink-0"
                >
                  {copied ? <Check className="w-3 h-3 text-success" /> : <Copy className="w-3 h-3" />}
                  {copied ? "복사 완료" : "설정 내용 전체 복사"}
                </Button>
              </div>
              <pre className="p-3.5 font-mono text-xs text-foreground bg-background/80 overflow-x-auto leading-relaxed">
                {generatedYaml}
              </pre>
            </div>
            <p className="text-[11px] text-muted-foreground">
              설정 저장 후 서버를 재시작하거나 인게임에서{" "}
              <code className="text-foreground font-mono font-semibold">/rubeacon reload</code>를 실행하십시오.
            </p>
          </CardContent>
          <CardFooter className="flex justify-between border-t border-border pt-4">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => setCurrentStep(1)}
              className="h-8 text-xs border-border hover:bg-card gap-1 font-mono"
            >
              <ChevronLeft className="w-3.5 h-3.5" />
              이전 단계
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={() => setCurrentStep(3)}
              className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground font-semibold gap-1.5"
            >
              다음: 연결 상태 확인
              <ArrowRight className="w-3.5 h-3.5" />
            </Button>
          </CardFooter>
        </Card>
      )}

      {currentStep === 3 && (
        <Card className="border-border bg-card">
          <CardHeader>
            <div className="flex items-center gap-2">
              <Radio className="w-4 h-4 text-primary" />
              <CardTitle>Step 3. 연결 상태 확인 및 스타터 팩 설치</CardTitle>
            </div>
            <CardDescription>
              마인크래프트 서버 구동 후 발생하는 첫 번째 웹소켓 하트비트를 실시간으로 감지합니다.
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-6">
            <div className="p-8 rounded border border-border bg-surface text-center space-y-4">
              <div className="w-16 h-16 mx-auto rounded-full border border-primary/40 flex items-center justify-center bg-card">
                <div
                  className={`w-4 h-4 rounded-full ${
                    isOnline ? "bg-success" : "bg-primary animate-pulse"
                  }`}
                />
              </div>

              {!isOnline ? (
                <div className="space-y-3">
                  <div className="space-y-1">
                    <div className="font-semibold text-sm text-foreground">
                      플러그인의 첫 웹소켓 하트비트를 기다리고 있습니다.
                    </div>
                    <p className="text-xs text-muted-foreground font-mono">
                      대상 테넌트: {activeTenantId}
                    </p>
                  </div>

                  <div className="p-3.5 rounded border border-border/60 bg-card/60 text-left text-xs space-y-1.5 max-w-md mx-auto">
                    <div className="font-semibold text-foreground flex items-center gap-1.5 text-xs">
                      <HelpCircle className="w-3.5 h-3.5 text-primary shrink-0" />
                      연결 신호가 감지되지 않나요?
                    </div>
                    <ul className="list-disc list-inside text-muted-foreground space-y-1 text-[11px] leading-relaxed">
                      <li>서버의 <code className="text-foreground font-mono font-semibold">plugins/</code> 폴더에 JAR 파일이 있는지 확인하세요.</li>
                      <li><code className="text-foreground font-mono font-semibold">plugins/RuBeaconPlugin/config.yml</code>의 토큰·테넌트 ID를 확인하세요.</li>
                      <li>콘솔에서 <code className="text-foreground font-mono font-semibold">/rubeacon reload</code>를 실행하거나 서버를 재시작하세요.</li>
                    </ul>
                  </div>
                </div>
              ) : (
                <div className="space-y-2" role="status">
                  <div className="inline-flex items-center gap-1.5 px-3 py-1 rounded bg-success/10 border border-success/30 text-success text-xs font-semibold font-mono">
                    <Check className="w-3.5 h-3.5" />
                    연결되었습니다. 이제 원클릭 스타터 팩으로 첫 규칙을 켜 보세요.
                  </div>
                  <div className="font-mono text-xs text-muted-foreground">
                    상태: ONLINE | 프로토콜: WSS v1
                    {lastPingTime && ` | 최근 신호: ${lastPingTime}`}
                  </div>
                </div>
              )}
            </div>
          </CardContent>
          <CardFooter className="flex justify-between border-t border-border pt-4">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => setCurrentStep(2)}
              className="h-8 text-xs border-border hover:bg-card gap-1 font-mono"
            >
              <ChevronLeft className="w-3.5 h-3.5" />
              이전 단계
            </Button>
            {isOnline ? (
              <Button
                type="button"
                size="sm"
                onClick={onComplete}
                className="h-8 text-xs bg-primary hover:bg-primary/90 text-primary-foreground font-semibold gap-1.5"
              >
                노드 그래프 스튜디오로 이동
                <ArrowRight className="w-3.5 h-3.5" />
              </Button>
            ) : (
              <span className="text-xs font-mono text-muted-foreground">신호 수신 대기 중...</span>
            )}
          </CardFooter>
        </Card>
      )}
    </div>
  );
}
