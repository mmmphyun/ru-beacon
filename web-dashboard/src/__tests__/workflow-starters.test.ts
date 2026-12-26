import { describe, it, expect } from "vitest";
import { astToGraph, graphToAst, validateWorkflowGraph } from "@/lib/workflow-graph";
import { WORKFLOW_STARTER_PACKS } from "@/lib/workflow-starters";

describe("workflow starter packs", () => {
  it("스타터 팩 4종이 모두 유효하고 AST <-> Graph 왕복 직렬화 시 구조를 보존해야 한다", () => {
    expect(WORKFLOW_STARTER_PACKS).toHaveLength(4);
    for (const pack of WORKFLOW_STARTER_PACKS) {
      const { nodes, edges } = astToGraph(pack.definition);
      expect(nodes.length).toBe(pack.definition.nodes.length + 1);
      const roundTripped = graphToAst(nodes, edges, {
        version: pack.definition.version,
        cooldownSeconds: pack.definition.cooldown_seconds,
      });
      expect(roundTripped.trigger.event_type).toBe(pack.definition.trigger.event_type);
      expect(roundTripped.trigger.filters).toEqual(pack.definition.trigger.filters);
      expect(roundTripped.cooldown_seconds).toBe(pack.definition.cooldown_seconds);
      expect(roundTripped.nodes.length).toBe(pack.definition.nodes.length);
      expect(roundTripped.ui_layout).toBeDefined();
      expect(Object.keys(roundTripped.ui_layout!)).toContain(pack.definition.trigger.id);

      const issues = validateWorkflowGraph(pack.name, nodes, edges, pack.definition.cooldown_seconds ?? 0);
      expect(issues.filter((i) => i.level === "error")).toEqual([]);
    }
  });
});
