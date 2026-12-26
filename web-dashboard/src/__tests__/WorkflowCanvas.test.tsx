import React, { useState } from "react";
import { describe, it, expect } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { WorkflowCanvas } from "@/components/workflow/WorkflowCanvas";
import { astToGraph, type StudioEdge, type StudioNode } from "@/lib/workflow-graph";
import { WORKFLOW_STARTER_PACKS } from "@/lib/workflow-starters";

function CanvasHarness() {
  const initial = astToGraph(WORKFLOW_STARTER_PACKS[1].definition);
  const [nodes, setNodes] = useState<StudioNode[]>(initial.nodes);
  const [edges, setEdges] = useState<StudioEdge[]>(initial.edges);
  const [selectedNodeId, setSelectedNodeId] = useState<string | null>(null);
  const [selectedEdgeId, setSelectedEdgeId] = useState<string | null>(null);

  return (
    <WorkflowCanvas
      nodes={nodes}
      edges={edges}
      selectedNodeId={selectedNodeId}
      selectedEdgeId={selectedEdgeId}
      issues={[]}
      onNodesChange={setNodes}
      onEdgesChange={setEdges}
      onSelectNode={setSelectedNodeId}
      onSelectEdge={setSelectedEdgeId}
    />
  );
}

describe("WorkflowCanvas", () => {
  it("커스텀 노드 5종 추가 버튼과 자동 정렬·조건 분기 핸들을 렌더링해야 한다", () => {
    render(<CanvasHarness />);

    expect(screen.getByText("시작 트리거")).toBeDefined();
    expect(screen.getAllByText("조건 분기").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("참 (on_true)")).toBeDefined();
    expect(screen.getByText("거짓 (on_false)")).toBeDefined();
    expect(screen.getByRole("button", { name: /자동 정렬/ })).toBeDefined();
    expect(screen.getByRole("button", { name: /MC 명령/ })).toBeDefined();
    expect(screen.getByRole("button", { name: /선착순 출석/ })).toBeDefined();
  });

  it("노드 추가 및 자동 정렬 클릭 시 그래프에 새 노드가 추가되어야 한다", () => {
    render(<CanvasHarness />);
    fireEvent.click(screen.getByRole("button", { name: /MC 명령/ }));
    expect(screen.getByText("MC 명령 실행")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: /자동 정렬/ }));
    expect(screen.getByText("오류 0 · 경고 0")).toBeDefined();
  });
});
