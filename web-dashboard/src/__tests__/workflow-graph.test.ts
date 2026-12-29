import { describe, it, expect } from "vitest";
import {
  astToGraph,
  checkHardBlockedCommand,
  detectCycleInAst,
  graphToAst,
  isValidGraphConnection,
  validateWorkflowGraph,
} from "@/lib/workflow-graph";
import type { WorkflowDefinition } from "@/types/workflow";

const SAMPLE_COND_AST: WorkflowDefinition = {
  version: 1,
  cooldown_seconds: 5,
  variables: { Server_Name: "Ru-Beacon" },
  trigger: {
    id: "trigger_01",
    event_type: "minecraft.player.level_up",
    next_node_ids: ["cond_01"],
  },
  nodes: [
    {
      id: "cond_01",
      node_type: "CONDITION_BRANCH",
      inputs: { left: "{Level}", operator: "GREATER_THAN_OR_EQUAL", right: "30" },
      branches: { on_true: ["embed_01", "role_01"], on_false: [] },
      next_node_ids: [],
    },
    {
      id: "embed_01",
      node_type: "DISCORD_SEND_EMBED",
      inputs: {
        channel_id: "123456789012345678",
        embed_title: "레벨 달성",
        embed_description: "{User_Nickname} 레벨 {Level}",
        embed_color: "#19b366",
      },
      next_node_ids: [],
    },
    {
      id: "role_01",
      node_type: "DISCORD_ADD_ROLE",
      inputs: { role_id: "999888777666555444", user_id: "{Discord_User_ID}" },
      next_node_ids: [],
    },
  ],
};

describe("workflow-graph AST round-trip & validation", () => {
  it("ui_layout이 존재하면 좌표를 유지하고 미존재 시 dagre 자동 정렬 좌표를 생성해야 한다", () => {
    const withLayout: WorkflowDefinition = {
      ...SAMPLE_COND_AST,
      ui_layout: {
        trigger_01: { x: 10, y: 20 },
        cond_01: { x: 250, y: 20 },
        embed_01: { x: 500, y: 0 },
        role_01: { x: 500, y: 160 },
      },
    };
    const preserved = astToGraph(withLayout);
    expect(preserved.nodes.find((n) => n.id === "embed_01")?.position).toEqual({ x: 500, y: 0 });

    const auto = astToGraph(SAMPLE_COND_AST);
    expect(auto.nodes.find((n) => n.id === "embed_01")!.position.x).toBeGreaterThan(
      auto.nodes.find((n) => n.id === "trigger_01")!.position.x
    );
    const rt = graphToAst(auto.nodes, auto.edges, { cooldownSeconds: 5 });
    expect(rt.cooldown_seconds).toBe(5);
    expect(rt.ui_layout).toBeDefined();
    expect(Object.keys(rt.ui_layout!)).toContain("trigger_01");
  });

  it("isValidGraphConnection은 자기 참조·트리거 진입·중복·사이클·잘못된 핸들을 모두 거부해야 한다", () => {
    const { nodes, edges } = astToGraph(SAMPLE_COND_AST);
    expect(isValidGraphConnection({ source: "cond_01", target: "cond_01", sourceHandle: "on_true" }, nodes, edges)).toBe(false);
    expect(isValidGraphConnection({ source: "embed_01", target: "trigger_01", sourceHandle: null }, nodes, edges)).toBe(false);
    expect(isValidGraphConnection({ source: "cond_01", target: "embed_01", sourceHandle: "on_true" }, nodes, edges)).toBe(false);
    expect(isValidGraphConnection({ source: "embed_01", target: "cond_01", sourceHandle: null }, nodes, edges)).toBe(false);
    expect(isValidGraphConnection({ source: "cond_01", target: "embed_01", sourceHandle: "bad_handle" }, nodes, edges)).toBe(false);
    expect(isValidGraphConnection({ source: "embed_01", target: "role_01", sourceHandle: "on_true" }, nodes, edges)).toBe(false);
    expect(isValidGraphConnection({ source: "embed_01", target: "role_01", sourceHandle: null }, nodes, edges)).toBe(true);
  });

  it("미선언 변수는 오류로 거부하고 {Modal_*} 접두사 변수는 허용해야 한다", () => {
    const modalAst: WorkflowDefinition = {
      version: 1,
      trigger: { id: "t1", event_type: "discord.modal.submitted", filters: { custom_id: "modal_apply" }, next_node_ids: ["e1"] },
      nodes: [
        {
          id: "e1",
          node_type: "DISCORD_SEND_EMBED",
          inputs: { channel_id: "123456789012345678", embed_title: "신청", embed_description: "{Modal_nickname}" },
          next_node_ids: [],
        },
      ],
    };
    const { nodes, edges } = astToGraph(modalAst);
    expect(validateWorkflowGraph("모달", nodes, edges).filter((i) => i.level === "error")).toEqual([]);

    const badNodes = nodes.map((n) =>
      n.id === "e1" ? { ...n, data: { ...n.data, inputs: { ...n.data.inputs, embed_description: "{Evil_Secret}" } } } : n
    );
    expect(validateWorkflowGraph("모달", badNodes, edges).some((i) => i.level === "error" && i.message.includes("Evil_Secret"))).toBe(true);
  });

  it("고아 노드, 잘못된 Snowflake, Discord 길이 초과 및 하드 차단 명령을 검증해야 한다", () => {
    const base = astToGraph(SAMPLE_COND_AST);
    const badNodes = [
      ...base.nodes.map((n) =>
        n.id === "embed_01"
          ? {
              ...n,
              data: {
                ...n.data,
                inputs: { channel_id: "invalid", embed_title: "t".repeat(300), embed_description: "d" },
              },
            }
          : n
      ),
      {
        id: "orphan_cmd",
        type: "minecraftCommand" as const,
        position: { x: 0, y: 200 },
        data: { label: "MC 명령", nodeType: "MINECRAFT_DISPATCH_COMMAND", inputs: { command: "/minecraft:op Steve" } },
      },
    ];
    const issues = validateWorkflowGraph("검사", badNodes, base.edges);
    expect(issues.some((i) => i.level === "error" && i.message.includes("채널 ID"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.message.includes("256"))).toBe(true);
    expect(issues.some((i) => i.level === "warning" && i.nodeId === "orphan_cmd")).toBe(true);
    expect(checkHardBlockedCommand("execute as @a run op Steve")).not.toBeNull();
    expect(checkHardBlockedCommand("whitelist off")).not.toBeNull();
    expect(checkHardBlockedCommand("give {User_Nickname} diamond 1")).toBeNull();
  });

  it("detectCycleInAst는 사이클 경로를 정확히 반환해야 한다", () => {
    const cycle = detectCycleInAst({
      version: 1,
      trigger: { id: "t1", event_type: "minecraft.player.level_up", next_node_ids: ["n1"] },
      nodes: [
        { id: "n1", node_type: "MINECRAFT_DISPATCH_COMMAND", next_node_ids: ["n2"] },
        { id: "n2", node_type: "MINECRAFT_DISPATCH_COMMAND", next_node_ids: ["n1"] },
      ],
    });
    expect(cycle).toEqual(["n1", "n2", "n1"]);
  });

  it("embed_color·fields·buttons·modal 세부 제약과 하드 차단 명령 error 격상 및 별칭 정규화를 검증해야 한다", () => {
    const aliasAst: WorkflowDefinition = {
      version: 1,
      trigger: { id: "t1", event_type: "minecraft.player.level_up", next_node_ids: ["e1", "m1", "c1"] },
      nodes: [
        {
          id: "e1",
          node_type: "DISCORD_SEND_EMBED",
          inputs: {
            channel_id: "123456789012345678",
            title: "별칭 제목",
            description: "별칭 설명",
            color: "invalid-color",
            fields: [{ name: "", value: "v".repeat(1025) }],
            buttons: [{ customId: "", label: "L", style: "INVALID" }],
          },
          next_node_ids: [],
        },
        {
          id: "m1",
          node_type: "DISCORD_OPEN_MODAL",
          inputs: {
            trigger_custom_id: "",
            modal_id: "x".repeat(101),
            title: "신청",
            fields: [{ customId: "f1", label: "l".repeat(46), style: "BAD" }],
          },
          next_node_ids: [],
        },
        {
          id: "c1",
          node_type: "MINECRAFT_DISPATCH_COMMAND",
          inputs: { command: "/op Steve" },
          next_node_ids: [],
        },
      ],
    };
    const { nodes, edges } = astToGraph(aliasAst);
    const embedNode = nodes.find((n) => n.id === "e1")!;
    expect(embedNode.data.inputs.embed_title).toBe("별칭 제목");
    expect(embedNode.data.inputs.embed_description).toBe("별칭 설명");

    const issues = validateWorkflowGraph("세부 검증", nodes, edges);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "e1" && i.message.includes("색상"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "e1" && i.message.includes("항목"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "e1" && i.message.includes("버튼"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "m1" && i.message.includes("버튼 이름"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "m1" && i.message.includes("신청서 구분 이름"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "m1" && i.message.includes("질문 항목"))).toBe(true);
    expect(issues.some((i) => i.level === "error" && i.nodeId === "c1" && i.message.includes("금지된 위험 명령어"))).toBe(true);
  });
});
