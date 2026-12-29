import type { Connection, Edge, Node } from "@xyflow/react";
import { Graph, layout } from "@dagrejs/dagre";
import type { NodePosition, WorkflowDefinition, WorkflowNode } from "@/types/workflow";

export const DEFAULT_VARIABLES = [
  "User_Nickname",
  "Minecraft_UUID",
  "Discord_User",
  "Discord_User_ID",
  "Server_Name",
  "Current_Time",
  "Level",
  "Advancement",
  "Block_Type",
  "Entity_Type",
  "Entity_Name",
  "World",
  "Death_Cause",
  "Custom_ID",
  "Command",
] as const;

export const VARIABLE_LABELS: Record<(typeof DEFAULT_VARIABLES)[number], string> = {
  User_Nickname: "플레이어 닉네임",
  Minecraft_UUID: "플레이어 고유번호",
  Discord_User: "디스코드 멘션",
  Discord_User_ID: "디스코드 ID",
  Server_Name: "서버 이름",
  Current_Time: "현재 시각",
  Level: "플레이어 레벨",
  Advancement: "달성 도전과제",
  Block_Type: "캔 블록 종류",
  Entity_Type: "대상 몹 종류",
  Entity_Name: "대상 이름",
  World: "월드 이름",
  Death_Cause: "사망 원인",
  Custom_ID: "버튼·신청서 이름",
  Command: "입력 명령어",
};

export const TRIGGER_EVENTS = [
  { value: "minecraft.player.level_up", label: "마인크래프트 레벨업", source: "minecraft" },
  { value: "minecraft.player.advancement_done", label: "마인크래프트 도전과제 달성", source: "minecraft" },
  { value: "minecraft.block.break", label: "마인크래프트 블록 채굴", source: "minecraft" },
  { value: "minecraft.entity.kill", label: "마인크래프트 몹 처치", source: "minecraft" },
  { value: "minecraft.player.joined", label: "마인크래프트 서버 접속", source: "minecraft" },
  { value: "minecraft.player.left", label: "마인크래프트 서버 퇴장", source: "minecraft" },
  { value: "minecraft.player.death", label: "마인크래프트 플레이어 사망", source: "minecraft" },
  { value: "discord.button.clicked", label: "디스코드 버튼 클릭", source: "discord" },
  { value: "discord.modal.submitted", label: "디스코드 신청서 제출", source: "discord" },
  { value: "discord.command.executed", label: "디스코드 슬래시 명령", source: "discord" },
] as const;

export const CONDITION_OPERATORS = [
  { value: "EQUALS", label: "같음 (=)" },
  { value: "NOT_EQUALS", label: "다름 (≠)" },
  { value: "GREATER_THAN_OR_EQUAL", label: "이상 (≥)" },
  { value: "GREATER_THAN", label: "초과 (>)" },
  { value: "LESS_THAN_OR_EQUAL", label: "이하 (≤)" },
  { value: "LESS_THAN", label: "미만 (<)" },
  { value: "CONTAINS", label: "글자 포함" },
] as const;

export const HARD_BLOCKED_COMMANDS = new Set([
  "op", "deop", "stop", "restart", "reload", "rl", "ban-ip", "pardon-ip",
  "execute", "sudo", "plugman", "save-off", "function", "schedule",
  "setblock", "fill", "summon", "data", "tick", "forceload",
]);

export const HARD_BLOCKED_PAIRS = new Set([
  "whitelist off", "paper reload", "paper restart", "spigot reload", "bukkit reload",
]);

const SNOWFLAKE_RE = /^\d{17,20}$/;
const PLACEHOLDER_RE = /\{([a-zA-Z0-9_]+)\}/g;
const HEX_COLOR_RE = /^#[0-9a-fA-F]{6}$/;
const VALID_BTN_STYLES = new Set(["PRIMARY", "SECONDARY", "SUCCESS", "DANGER"]);
const VALID_MODAL_STYLES = new Set(["SHORT", "PARAGRAPH"]);
const MAX_COMMAND_LEN = 512;
const NODE_W = 240;
const NODE_H = 104;

function isValidEmbedColor(raw: unknown): boolean {
  if (raw === undefined || raw === null || raw === "") return true;
  const s = String(raw).trim();
  if (HEX_COLOR_RE.test(s)) return true;
  if (/^0x[0-9a-fA-F]{1,6}$/i.test(s)) {
    const v = Number.parseInt(s.slice(2), 16);
    return v >= 0 && v <= 0xffffff;
  }
  if (/^\d+$/.test(s)) {
    const v = Number.parseInt(s, 10);
    return v >= 0 && v <= 0xffffff;
  }
  return false;
}

export type StudioNodeKind =
  | "trigger"
  | "condition"
  | "discordAction"
  | "minecraftCommand"
  | "attendanceQuota";

export interface StudioNodeData extends Record<string, unknown> {
  label: string;
  nodeType: string;
  inputs: Record<string, unknown>;
  filters?: Record<string, string>;
  continueOnError?: boolean;
  hasError?: boolean;
  isOrphan?: boolean;
}

export type StudioNode = Node<StudioNodeData, StudioNodeKind>;
export type StudioEdge = Edge;

export interface ValidationIssue {
  level: "error" | "warning";
  nodeId?: string;
  message: string;
}

export function nodeKindFromType(nodeType: string): StudioNodeKind {
  if (nodeType === "TRIGGER") return "trigger";
  if (nodeType === "CONDITION_BRANCH") return "condition";
  if (nodeType === "MINECRAFT_DISPATCH_COMMAND") return "minecraftCommand";
  if (nodeType === "ATTENDANCE_RESERVATION") return "attendanceQuota";
  return "discordAction";
}

function stripSlashAndNs(token: string): string {
  const clean = token.replace(/^[\s/]+/, "").toLowerCase();
  const idx = clean.lastIndexOf(":");
  return (idx >= 0 ? clean.slice(idx + 1) : clean).replace(/^\/+/, "");
}

export function checkHardBlockedCommand(rawCommand: string): string | null {
  const trimmed = rawCommand.trim();
  if (!trimmed) return null;
  if (trimmed.length > MAX_COMMAND_LEN) return `명령어가 ${MAX_COMMAND_LEN}자를 초과해 플러그인에서 차단됩니다.`;
  const stripped = trimmed.replace(/^[\s/]+/, "");
  const tokens = stripped.split(/\s+/).filter(Boolean);
  if (tokens.length === 0) return null;
  const base = stripSlashAndNs(tokens[0]);
  const second = tokens[1] ? stripSlashAndNs(tokens[1]) : null;
  const pair = second ? `${base} ${second}` : null;
  if (HARD_BLOCKED_COMMANDS.has(base)) return `서버 보안을 위해 자동 실행이 금지된 위험 명령어입니다: ${base}`;
  if (pair && HARD_BLOCKED_PAIRS.has(pair)) return `서버 보안을 위해 자동 실행이 금지된 위험 명령어입니다: ${pair}`;
  for (let i = 0; i < tokens.length - 1; i++) {
    if (stripSlashAndNs(tokens[i]) === "run") {
      const cb = stripSlashAndNs(tokens[i + 1]);
      const cs = tokens[i + 2] ? stripSlashAndNs(tokens[i + 2]) : null;
      if (HARD_BLOCKED_COMMANDS.has(cb) || (cs && HARD_BLOCKED_PAIRS.has(`${cb} ${cs}`))) {
        return `명령어 뒤에 연결된 위험 명령어(${cb})는 보안상 실행할 수 없습니다.`;
      }
    }
  }
  return null;
}

export function applyDagreLayout(nodes: StudioNode[], edges: StudioEdge[]): StudioNode[] {
  const g = new Graph();
  g.setGraph({ rankdir: "LR", nodesep: 48, ranksep: 92 });
  g.setDefaultEdgeLabel(() => ({}));
  for (const n of nodes) g.setNode(n.id, { width: NODE_W, height: NODE_H });
  for (const e of edges) {
    if (g.hasNode(e.source) && g.hasNode(e.target)) g.setEdge(e.source, e.target);
  }
  layout(g);
  return nodes.map((n) => {
    const pos = g.node(n.id);
    return {
      ...n,
      position: pos ? { x: Math.round(pos.x - NODE_W / 2), y: Math.round(pos.y - NODE_H / 2) } : n.position,
    };
  });
}

function defaultLabelForType(nodeType: string): string {
  switch (nodeType) {
    case "TRIGGER": return "시작 조건";
    case "CONDITION_BRANCH": return "조건 확인";
    case "DISCORD_SEND_MESSAGE": return "디스코드 메시지";
    case "DISCORD_SEND_EMBED": return "디스코드 알림 카드";
    case "DISCORD_ADD_ROLE": return "디스코드 역할 부여";
    case "DISCORD_OPEN_MODAL": return "디스코드 신청서 팝업";
    case "MINECRAFT_DISPATCH_COMMAND": return "마인크래프트 명령어";
    case "ATTENDANCE_RESERVATION": return "선착순 출석";
    default: return nodeType;
  }
}

export function astToGraph(def: WorkflowDefinition): { nodes: StudioNode[]; edges: StudioEdge[] } {
  const layoutMap = def.ui_layout;
  const hasPos = (id: string) => {
    const p = layoutMap?.[id];
    return p != null && Number.isFinite(p.x) && Number.isFinite(p.y);
  };
  const triggerNode: StudioNode = {
    id: def.trigger.id,
    type: "trigger",
    position: hasPos(def.trigger.id) ? { ...layoutMap![def.trigger.id] } : { x: 0, y: 0 },
    data: {
      label: defaultLabelForType("TRIGGER"),
      nodeType: "TRIGGER",
      inputs: { event_type: def.trigger.event_type },
      filters: def.trigger.filters ? { ...def.trigger.filters } : {},
    },
  };
  const actionNodes: StudioNode[] = def.nodes.map((n) => {
    const rawInputs: Record<string, unknown> = { ...(n.inputs || {}) };
    // NodeExecutors.kt 별칭 키(title/description/color)를 스튜디오 표준 embed_* 키로 정규화
    if (n.node_type === "DISCORD_SEND_EMBED") {
      if (rawInputs.embed_title === undefined && rawInputs.title !== undefined) rawInputs.embed_title = rawInputs.title;
      if (rawInputs.embed_description === undefined && rawInputs.description !== undefined) rawInputs.embed_description = rawInputs.description;
      if (rawInputs.embed_color === undefined && rawInputs.color !== undefined) rawInputs.embed_color = rawInputs.color;
    }
    return {
      id: n.id,
      type: nodeKindFromType(n.node_type),
      position: hasPos(n.id) ? { ...layoutMap![n.id] } : { x: 0, y: 0 },
      data: {
        label: defaultLabelForType(n.node_type),
        nodeType: n.node_type,
        inputs: rawInputs,
        continueOnError: Boolean(n.continue_on_error),
      },
    };
  });
  const edges: StudioEdge[] = [];
  for (const tid of def.trigger.next_node_ids || []) {
    edges.push({ id: `${def.trigger.id}->${tid}`, source: def.trigger.id, target: tid });
  }
  for (const n of def.nodes) {
    if (n.branches) {
      for (const [branch, targets] of Object.entries(n.branches)) {
        for (const tid of targets || []) {
          edges.push({ id: `${n.id}:${branch}->${tid}`, source: n.id, sourceHandle: branch, target: tid });
        }
      }
    }
    for (const tid of n.next_node_ids || []) {
      edges.push({ id: `${n.id}->${tid}`, source: n.id, target: tid });
    }
  }
  const allNodes = [triggerNode, ...actionNodes];
  const allPositioned = allNodes.every((n) => hasPos(n.id));
  return { nodes: allPositioned ? allNodes : applyDagreLayout(allNodes, edges), edges };
}

export function graphToAst(
  nodes: StudioNode[],
  edges: StudioEdge[],
  opts: { version?: number; cooldownSeconds?: number; variables?: Record<string, string> } = {}
): WorkflowDefinition {
  const trigger = nodes.find((n) => n.type === "trigger");
  if (!trigger) throw new Error("워크플로우에 시작 트리거 노드가 필요합니다.");
  const uiLayout: Record<string, NodePosition> = {};
  for (const n of nodes) {
    uiLayout[n.id] = { x: Math.round(n.position.x), y: Math.round(n.position.y) };
  }
  const filters: Record<string, string> = {};
  if (trigger.data.filters) {
    for (const [k, v] of Object.entries(trigger.data.filters)) {
      if (k.trim() && v.trim()) filters[k.trim()] = v.trim();
    }
  }
  const triggerNext = edges.filter((e) => e.source === trigger.id).map((e) => e.target);
  const astNodes: WorkflowNode[] = nodes
    .filter((n) => n.type !== "trigger")
    .map((n) => {
      const outEdges = edges.filter((e) => e.source === n.id);
      if (n.data.nodeType === "CONDITION_BRANCH") {
        return {
          id: n.id,
          node_type: n.data.nodeType,
          inputs: { ...n.data.inputs },
          branches: {
            on_true: outEdges.filter((e) => e.sourceHandle === "on_true" || !e.sourceHandle).map((e) => e.target),
            on_false: outEdges.filter((e) => e.sourceHandle === "on_false").map((e) => e.target),
          },
          next_node_ids: [],
          continue_on_error: Boolean(n.data.continueOnError),
        };
      }
      return {
        id: n.id,
        node_type: n.data.nodeType,
        inputs: { ...n.data.inputs },
        next_node_ids: outEdges.map((e) => e.target),
        continue_on_error: Boolean(n.data.continueOnError),
      };
    });

  return {
    version: opts.version ?? 1,
    cooldown_seconds: Math.min(86_400, Math.max(0, Math.trunc(opts.cooldownSeconds ?? 0))),
    variables: opts.variables ?? { Server_Name: "Ru-Beacon" },
    trigger: {
      id: trigger.id,
      event_type: String(trigger.data.inputs.event_type || "minecraft.player.level_up"),
      filters: Object.keys(filters).length > 0 ? filters : undefined,
      next_node_ids: triggerNext,
    },
    nodes: astNodes,
    ui_layout: uiLayout,
  };
}

export function detectCycleInAst(definition: WorkflowDefinition): string[] | null {
  const adj = new Map<string, string[]>();
  adj.set(definition.trigger.id, [...(definition.trigger.next_node_ids || [])]);
  for (const node of definition.nodes) {
    const targets = [...(node.next_node_ids || [])];
    if (node.branches) {
      for (const list of Object.values(node.branches)) {
        if (Array.isArray(list)) targets.push(...list);
      }
    }
    adj.set(node.id, targets);
  }
  const visited = new Map<string, number>();
  const path: string[] = [];
  const dfs = (curr: string): string[] | null => {
    visited.set(curr, 1);
    path.push(curr);
    for (const next of adj.get(curr) || []) {
      const state = visited.get(next) ?? 0;
      if (state === 1) return [...path.slice(path.indexOf(next)), next];
      if (state === 0) {
        const res = dfs(next);
        if (res) return res;
      }
    }
    path.pop();
    visited.set(curr, 2);
    return null;
  };
  for (const id of adj.keys()) {
    if ((visited.get(id) ?? 0) === 0) {
      const cycle = dfs(id);
      if (cycle) return cycle;
    }
  }
  return null;
}

export function isValidGraphConnection(
  conn: Connection | Pick<Edge, "source" | "target" | "sourceHandle">,
  nodes: StudioNode[],
  edges: StudioEdge[]
): boolean {
  const { source, target, sourceHandle } = conn;
  if (!source || !target || source === target) return false;
  const srcNode = nodes.find((n) => n.id === source);
  const tgtNode = nodes.find((n) => n.id === target);
  if (!srcNode || !tgtNode || tgtNode.type === "trigger") return false;
  if (srcNode.data.nodeType === "CONDITION_BRANCH") {
    if (sourceHandle !== "on_true" && sourceHandle !== "on_false") return false;
  } else if (sourceHandle === "on_true" || sourceHandle === "on_false") {
    return false;
  }
  const duplicate = edges.some(
    (e) => e.source === source && e.target === target && (e.sourceHandle || null) === (sourceHandle || null)
  );
  if (duplicate) return false;
  const reachable = new Set<string>([target]);
  const stack = [target];
  while (stack.length > 0) {
    const curr = stack.pop()!;
    if (curr === source) return false;
    for (const e of edges) {
      if (e.source === curr && !reachable.has(e.target)) {
        reachable.add(e.target);
        stack.push(e.target);
      }
    }
  }
  return true;
}

function checkTemplateVars(template: string, nodeId: string, issues: ValidationIssue[]) {
  const allowed = new Set<string>(DEFAULT_VARIABLES);
  let match: RegExpExecArray | null;
  PLACEHOLDER_RE.lastIndex = 0;
  while ((match = PLACEHOLDER_RE.exec(template)) !== null) {
    const key = match[1];
    if (!allowed.has(key) && !key.startsWith("Modal_")) {
      issues.push({ level: "error", nodeId, message: `지원하지 않는 자동 채우기 항목 {${key}}이 들어 있습니다.` });
    }
  }
}

export function validateWorkflowGraph(
  name: string,
  nodes: StudioNode[],
  edges: StudioEdge[],
  cooldownSeconds: number = 0
): ValidationIssue[] {
  const issues: ValidationIssue[] = [];
  if (!name.trim() || name.trim().length > 100) {
    issues.push({ level: "error", message: "규칙 이름은 1-100자로 입력해 주세요." });
  }
  if (!Number.isFinite(cooldownSeconds) || cooldownSeconds < 0 || cooldownSeconds > 86_400) {
    issues.push({ level: "error", message: "재사용 대기시간은 0-86400초 범위로 입력해 주세요." });
  }
  const triggers = nodes.filter((n) => n.type === "trigger");
  if (triggers.length !== 1) {
    issues.push({ level: "error", message: "시작 블록은 꼭 1개 있어야 합니다." });
    return issues;
  }
  const actionCount = nodes.length - 1;
  if (actionCount > 200) {
    issues.push({ level: "error", message: "블록은 최대 200개까지 놓을 수 있습니다." });
  }
  const trigger = triggers[0];
  const ast = graphToAst(nodes, edges, { cooldownSeconds });
  const cycle = detectCycleInAst(ast);
  if (cycle) issues.push({ level: "error", message: "블록들이 서로 꼬리를 물고 무한 반복되도록 연결되어 있습니다. 되돌아가는 연결선을 지워 주세요." });

  const reached = new Set<string>([trigger.id]);
  const queue = [trigger.id];
  while (queue.length > 0) {
    const curr = queue.shift()!;
    for (const e of edges) {
      if (e.source === curr && !reached.has(e.target)) {
        reached.add(e.target);
        queue.push(e.target);
      }
    }
  }
  for (const n of nodes) {
    if (!reached.has(n.id)) {
      issues.push({ level: "warning", nodeId: n.id, message: `'${n.data.label}' 블록이 시작 블록과 이어져 있지 않습니다.` });
    }
    const inp = n.data.inputs;
    const t = n.data.nodeType;
    if (t === "DISCORD_SEND_MESSAGE") {
      const ch = String(inp.channel_id || "").trim();
      const msg = String(inp.message || "");
      if (!SNOWFLAKE_RE.test(ch)) issues.push({ level: "error", nodeId: n.id, message: "메시지를 보낼 디스코드 채널 ID(17-20자리 숫자)를 선택해 주세요." });
      if (!msg.trim() || msg.length > 2000) issues.push({ level: "error", nodeId: n.id, message: "메시지는 1-2000자로 입력해 주세요." });
      else checkTemplateVars(msg, n.id, issues);
    } else if (t === "DISCORD_SEND_EMBED") {
      const ch = String(inp.channel_id || "").trim();
      const title = String(inp.embed_title ?? inp.title ?? "");
      const desc = String(inp.embed_description ?? inp.description ?? "");
      const color = inp.embed_color ?? inp.color;
      const fields = Array.isArray(inp.fields) ? (inp.fields as Array<{ name?: string; value?: string }>) : [];
      const buttons = Array.isArray(inp.buttons) ? (inp.buttons as Array<{ customId?: string; custom_id?: string; label?: string; style?: string }>) : [];
      if (!SNOWFLAKE_RE.test(ch)) issues.push({ level: "error", nodeId: n.id, message: "알림 카드를 보낼 디스코드 채널 ID(17-20자리 숫자)를 선택해 주세요." });
      if (!title.trim() || title.length > 256) issues.push({ level: "error", nodeId: n.id, message: "알림 카드 제목은 1-256자로 입력해 주세요." });
      if (desc.length > 4096) issues.push({ level: "error", nodeId: n.id, message: "알림 카드 내용은 4096자 이하로 입력해 주세요." });
      if (!isValidEmbedColor(color)) issues.push({ level: "error", nodeId: n.id, message: "카드 색상은 #d41153 같은 6자리 색상 코드로 입력해 주세요." });
      if (fields.length > 25) issues.push({ level: "error", nodeId: n.id, message: "알림 카드 추가 항목은 최대 25개입니다." });
      for (const f of fields) {
        const fname = String(f.name || "");
        const fval = String(f.value || "");
        if (!fname.trim() || fname.length > 256 || !fval.trim() || fval.length > 1024) {
          issues.push({ level: "error", nodeId: n.id, message: "알림 카드 항목의 제목(1-256자)과 내용(1-1024자)을 확인해 주세요." });
        }
        checkTemplateVars(fname, n.id, issues);
        checkTemplateVars(fval, n.id, issues);
      }
      if (buttons.length > 5) issues.push({ level: "error", nodeId: n.id, message: "알림 카드 버튼은 최대 5개입니다." });
      for (const b of buttons) {
        const bid = String(b.customId ?? b.custom_id ?? "");
        const blabel = String(b.label ?? "");
        const bstyle = String(b.style ?? "PRIMARY").toUpperCase();
        if (!bid.trim() || bid.length > 100 || !blabel.trim() || blabel.length > 80 || !VALID_BTN_STYLES.has(bstyle)) {
          issues.push({ level: "error", nodeId: n.id, message: "버튼 이름·글자·색상 설정을 다시 확인해 주세요." });
        }
      }
      const totalLen = title.length + desc.length + fields.reduce((s, f) => s + String(f.name || "").length + String(f.value || "").length, 0);
      if (totalLen > 6000) issues.push({ level: "error", nodeId: n.id, message: "알림 카드 전체 글자 수는 6000자 이하로 입력해 주세요." });
      checkTemplateVars(title, n.id, issues);
      checkTemplateVars(desc, n.id, issues);
    } else if (t === "DISCORD_ADD_ROLE") {
      if (!SNOWFLAKE_RE.test(String(inp.role_id || "").trim())) {
        issues.push({ level: "error", nodeId: n.id, message: "부여할 디스코드 역할 ID(17-20자리 숫자)를 선택해 주세요." });
      }
    } else if (t === "DISCORD_OPEN_MODAL") {
      const triggerCustomId = String(inp.trigger_custom_id ?? inp.custom_id ?? "");
      const modalId = String(inp.modal_id ?? triggerCustomId);
      const mTitle = String(inp.title || "");
      const mFields = Array.isArray(inp.fields) ? (inp.fields as Array<{ customId?: string; custom_id?: string; label?: string; style?: string }>) : [];
      if (!triggerCustomId.trim() || triggerCustomId.length > 100) issues.push({ level: "error", nodeId: n.id, message: "신청서를 열 버튼 이름을 입력해 주세요 (1-100자)." });
      if (modalId.length > 100) issues.push({ level: "error", nodeId: n.id, message: "신청서 구분 이름은 100자 이하로 입력해 주세요." });
      if (!mTitle.trim() || mTitle.length > 45) issues.push({ level: "error", nodeId: n.id, message: "신청서 제목은 1-45자로 입력해 주세요." });
      if (mFields.length < 1 || mFields.length > 5) issues.push({ level: "error", nodeId: n.id, message: "신청서 질문 항목은 1-5개여야 합니다." });
      for (const f of mFields) {
        const fid = String(f.customId ?? f.custom_id ?? "");
        const flabel = String(f.label ?? "");
        const fstyle = String(f.style ?? "SHORT").toUpperCase();
        if (!fid.trim() || fid.length > 100 || !flabel.trim() || flabel.length > 45 || !VALID_MODAL_STYLES.has(fstyle)) {
          issues.push({ level: "error", nodeId: n.id, message: "신청서 질문 항목의 이름·내용·입력 방식을 다시 확인해 주세요." });
        }
      }
    } else if (t === "MINECRAFT_DISPATCH_COMMAND") {
      const cmd = String(inp.command || "");
      if (!cmd.trim()) issues.push({ level: "error", nodeId: n.id, message: "실행할 마인크래프트 명령어를 입력해 주세요." });
      else {
        checkTemplateVars(cmd, n.id, issues);
        const blocked = checkHardBlockedCommand(cmd);
        if (blocked) issues.push({ level: "error", nodeId: n.id, message: blocked });
      }
    } else if (t === "ATTENDANCE_RESERVATION" && String(inp.action || "RESERVE").toUpperCase() === "RESERVE") {
      if (Number(inp.total_limit ?? 0) < 1) issues.push({ level: "error", nodeId: n.id, message: "선착순 정원은 1명 이상이어야 합니다." });
    } else if (t === "CONDITION_BRANCH") {
      if (!String(inp.left || "").trim() || !String(inp.right || "").trim()) {
        issues.push({ level: "error", nodeId: n.id, message: "조건에서 확인할 값과 기준 값을 모두 입력해 주세요." });
      }
    }
  }
  return issues;
}
