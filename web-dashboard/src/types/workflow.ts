export interface WorkflowTrigger {
  id: string;
  event_type: string;
  next_node_ids: string[];
  filters?: Record<string, string>;
}

export interface WorkflowNode {
  id: string;
  node_type: string;
  inputs?: Record<string, unknown>;
  branches?: {
    on_true?: string[];
    on_false?: string[];
  };
  next_node_ids: string[];
  continue_on_error?: boolean;
}

export interface NodePosition {
  x: number;
  y: number;
}

export interface WorkflowDefinition {
  version: number;
  cooldown_seconds?: number;
  variables?: Record<string, string>;
  trigger: WorkflowTrigger;
  nodes: WorkflowNode[];
  ui_layout?: Record<string, NodePosition>;
}

export interface WorkflowSummary {
  id: string;
  tenantId: string;
  name: string;
  description: string | null;
  activeVersion: number | null;
  createdAt: string;
  updatedAt: string;
}

export interface WorkflowVersionItem {
  id: string;
  version: number;
  status: "DRAFT" | "TESTING" | "ACTIVE" | "INACTIVE" | "ARCHIVED";
  definition: string;
  publishedAt: string | null;
  createdAt: string;
}

export interface WorkflowDetail {
  id: string;
  tenantId: string;
  name: string;
  description: string | null;
  activeVersion: number | null;
  versions: WorkflowVersionItem[];
}

export interface WorkflowActionResponse {
  workflowId: string;
  version?: number | null;
  activeVersion?: number | null;
  status: string;
}

export interface UpdateWorkflowRequest {
  name?: string;
  description?: string;
  definition?: string;
  activate?: boolean;
}

// Step 7에서 WorkflowWizard 삭제와 함께 제거 예정
export interface WizardFormState {
  workflowName: string;
  description: string;
  triggerType: "MINECRAFT_LEVEL_UP" | "MINECRAFT_ADVANCEMENT_DONE" | "DISCORD_BUTTON_CLICK" | "DISCORD_SLASH_COMMAND";
  triggerParams: {
    customId?: string;
    advancementKey?: string;
  };
  enableCondition: boolean;
  conditionField: string;
  conditionOperator: "GREATER_OR_EQUAL" | "EQUALS" | "CONTAINS";
  conditionValue: string;
  actionType:
    | "DISCORD_SEND_MESSAGE"
    | "MINECRAFT_DISPATCH_COMMAND"
    | "COMMAND_AND_DISCORD"
    | "ATTENDANCE_REWARD_PIPELINE";
  actionParams: {
    channelId?: string;
    message?: string;
    roleId?: string;
    command?: string;
    totalLimit?: number;
  };
}

export type PolicyMode = "DISABLED" | "MONITOR";

export interface TenantConfig {
  tenantId: string;
  name: string;
  discordGuildId: string;
  adminRoleId?: string | null;
  policyMode: PolicyMode | "ENFORCE"; // ENFORCE는 Step 2 OnboardingView 정리 시 제거
  authChannelId?: string | null;
}

export interface InstanceItem {
  id: string;
  name: string;
  instanceType: "PROXY" | "BACKEND";
  status: "ONLINE" | "OFFLINE" | "STALE";
  lastHeartbeatAt: string | null;
}

export interface TenantMemberItem {
  tenantId: string;
  guildName: string;
  role: "OWNER" | "ADMIN";
}

export interface UserProfile {
  discordUserId: string;
  username: string;
  avatar: string | null;
  isPlatformSuperAdmin: boolean;
  tenants: TenantMemberItem[];
  ownedGuilds?: { id: string; name: string }[];
}

export interface DiscordChannelItem {
  id: string;
  name: string;
  type: number;
}

export interface DiscordRoleItem {
  id: string;
  name: string;
  color: number;
  position: number;
  managed: boolean;
}

export interface ChatRelayConfig {
  tenantId: string;
  enabled: boolean;
  discordChannelId: string | null;
  mcFormat: string;
  discordFormat: string;
}

export interface UpdateChatRelayRequest {
  enabled: boolean;
  discordChannelId?: string | null;
  mcFormat: string;
  discordFormat: string;
}

export interface PanelButtonItem {
  customId: string;
  label: string;
  style: "PRIMARY" | "SECONDARY" | "SUCCESS" | "DANGER";
}

export interface PanelModalFieldItem {
  customId: string;
  label: string;
  style: "SHORT" | "PARAGRAPH";
  required: boolean;
}

export interface PanelModalSchema {
  customId: string;
  title: string;
  fields: PanelModalFieldItem[];
}

export interface PublishPanelRequest {
  tenantId: string;
  channelId: string;
  title: string;
  description: string;
  embedColor: number;
  buttons: PanelButtonItem[];
  modalSchema?: PanelModalSchema | null;
}

export interface DiscordPanelItem {
  id: string;
  tenantId: string;
  channelId: string;
  messageId: string | null;
  title: string;
  description: string;
  embedColor: number;
  buttons: PanelButtonItem[];
  modalSchema: PanelModalSchema | null;
  createdAt: string;
}

export type FunnelStage =
  | "LANDING_VIEW"
  | "DEMO_INTERACT"
  | "LOGIN_SUCCESS"
  | "ONBOARDING_COMPLETE"
  | "FIRST_HEARTBEAT"
  | "FIRST_WORKFLOW_ACTIVE";

export interface FunnelEventRequest {
  sessionId: string;
  stage: FunnelStage;
  tenantId?: string | null;
  metadata?: string;
}

export interface FunnelStageMetric {
  stage: FunnelStage;
  totalEvents: number;
  uniqueSessions: number;
  conversionRate: number;
}

export interface FunnelSummaryResponse {
  days: number;
  stages: FunnelStageMetric[];
}

export type FeedbackCategory = "BUG" | "FEATURE" | "UX" | "GENERAL";

export interface FeedbackRequest {
  category: FeedbackCategory;
  message: string;
  tenantId?: string | null;
  pageUrl?: string | null;
}

export interface AuditLogItem {
  id: string;
  tenantId: string;
  correlationId: string;
  actorType: string;
  actorId: string;
  action: string;
  targetType: string | null;
  targetId: string | null;
  status: string;
  details: string;
  ipAddress: string | null;
  createdAt: string;
}

export interface AuditLogPage {
  items: AuditLogItem[];
  nextCursor: string | null;
}
