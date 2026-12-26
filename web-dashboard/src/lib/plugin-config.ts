// VIEW_CHANNEL(1024) | SEND_MESSAGES(2048) | EMBED_LINKS(16384) | READ_MESSAGE_HISTORY(65536) | MANAGE_ROLES(268435456)
export const DISCORD_MIN_BOT_PERMISSIONS = 268520448;
export const SNOWFLAKE_REGEX = /^\d{17,20}$/;
export const DEFAULT_PLUGIN_WSS_URL = "wss://api.rubeacon.example/ws/minecraft/v1";

/**
 * YAML 큰따옴표 스칼라에 안전하게 삽입되도록 역슬래시·따옴표·개행·제어문자를 이스케이프함.
 */
export function escapeYamlDoubleQuoted(raw: string): string {
  return raw
    .replace(/\\/g, "\\\\")
    .replace(/"/g, '\\"')
    .replace(/\r/g, "\\r")
    .replace(/\n/g, "\\n")
    .replace(/\t/g, "\\t")
    .replace(/[\x00-\x1f\x7f]/g, "");
}

/**
 * Administrator(0x8) 권한이 제외된 최소 권한 Discord 봇 초대 URL을 생성함.
 * clientId가 유효한 Snowflake가 아니면 null을 반환함.
 */
export function buildDiscordBotInviteUrl(clientId: string, guildId?: string): string | null {
  const cleanClientId = clientId.trim();
  if (!SNOWFLAKE_REGEX.test(cleanClientId)) return null;

  const params = new URLSearchParams({
    client_id: cleanClientId,
    permissions: String(DISCORD_MIN_BOT_PERMISSIONS),
    scope: "bot applications.commands",
  });

  const cleanGuildId = guildId?.trim();
  if (cleanGuildId && SNOWFLAKE_REGEX.test(cleanGuildId)) {
    params.set("guild_id", cleanGuildId);
    params.set("disable_guild_select", "false");
  }

  return `https://discord.com/oauth2/authorize?${params.toString()}`;
}

export interface PluginConfigParams {
  serverUrl?: string;
  apiBaseUrl?: string;
  tenantId: string;
  networkId?: string;
  instanceId: string;
  instanceToken: string;
  enabled?: boolean;
}

/**
 * minecraft-plugin/src/main/resources/config.yml 평탄 키 규격과 1:1 일치하는 YAML 설정 문자열 생성.
 */
export function generatePluginConfigYaml(params: PluginConfigParams): string {
  const serverUrl = escapeYamlDoubleQuoted(params.serverUrl || DEFAULT_PLUGIN_WSS_URL);
  const apiBaseUrl = escapeYamlDoubleQuoted(params.apiBaseUrl || "");
  const tenantId = escapeYamlDoubleQuoted(params.tenantId);
  const networkId = escapeYamlDoubleQuoted(params.networkId || `net_${params.tenantId}`);
  const instanceId = escapeYamlDoubleQuoted(params.instanceId);
  const instanceToken = escapeYamlDoubleQuoted(params.instanceToken);
  const enabled = params.enabled ?? true;

  return `# Ru-Beacon Plugin Configuration (plugins/RuBeaconPlugin/config.yml)
server-url: "${serverUrl}"
api-base-url: "${apiBaseUrl}"
tenant-id: "${tenantId}"
network-id: "${networkId}"
instance-id: "${instanceId}"
instance-token: "${instanceToken}"
command-allowlist: []
command-extra-blocklist: []
enabled: ${enabled ? "true" : "false"}
`;
}
