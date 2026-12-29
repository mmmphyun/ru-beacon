import React, { useState } from "react";
import { describe, it, expect } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { WorkflowCanvas } from "@/components/workflow/WorkflowCanvas";
import { astToGraph, type StudioEdge, type StudioNode } from "@/lib/workflow-graph";
import { WORKFLOW_STARTER_PACKS } from "@/lib/workflow-starters";

function CanvasHarness({ onNodesSnapshot }: { onNodesSnapshot?: (nodes: StudioNode[]) => void }) {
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
      onNodesChange={(next) => {
        setNodes(next);
        onNodesSnapshot?.(next);
      }}
      onEdgesChange={setEdges}
      onSelectNode={setSelectedNodeId}
      onSelectEdge={setSelectedEdgeId}
    />
  );
}

describe("WorkflowCanvas", () => {
  it("커스텀 노드 5종 추가 버튼과 자동 정렬·조건 분기 핸들을 렌더링해야 한다", () => {
    render(<CanvasHarness />);

    expect(screen.getByText("시작 조건")).toBeDefined();
    expect(screen.getAllByText("조건 확인").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("조건 맞을 때")).toBeDefined();
    expect(screen.getByText("조건 안 맞을 때")).toBeDefined();
    expect(screen.getByRole("button", { name: /자동 정렬/ })).toBeDefined();
    expect(screen.getByRole("button", { name: /마인크래프트 명령어/ })).toBeDefined();
    expect(screen.getByRole("button", { name: /선착순 출석/ })).toBeDefined();
  });

  it("노드 추가 및 자동 정렬 클릭 시 기존 노드 폭(240px) 이상 떨어진 좌표에 배치되어야 한다", () => {
    let latest: StudioNode[] = [];
    const prevMaxX = Math.max(...astToGraph(WORKFLOW_STARTER_PACKS[1].definition).nodes.map((n) => n.position.x));
    render(<CanvasHarness onNodesSnapshot={(n) => { latest = n; }} />);
    expect(screen.getByText(/블록을 클릭해 세부 설정 편집/)).toBeDefined();
    expect(screen.getByRole("button", { name: "노드 삭제" })).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: /마인크래프트 명령어/ }));
    expect(screen.getAllByText("마인크래프트 명령어").length).toBeGreaterThanOrEqual(2);
    const added = latest.find((n) => n.data.nodeType === "MINECRAFT_DISPATCH_COMMAND");
    expect(added).toBeDefined();
    expect(added!.position.x).toBeGreaterThanOrEqual(prevMaxX + 240);
    fireEvent.click(screen.getByRole("button", { name: /자동 정렬/ }));
    expect(screen.getByText("오류 0 · 경고 0")).toBeDefined();
  });

  it("우클릭 컨텍스트 메뉴를 차단하고 Ctrl+C/V는 입력 포커스 외 비-트리거 노드만 복제해야 한다", () => {
    let latest: StudioNode[] = [];
    const { container } = render(<CanvasHarness onNodesSnapshot={(n) => { latest = n; }} />);

    // 우클릭 드래그 종료 시 네이티브 contextmenu 차단
    const paneWrap = container.querySelector(".react-flow")?.parentElement;
    expect(paneWrap).not.toBeNull();
    const ctxEv = new MouseEvent("contextmenu", { bubbles: true, cancelable: true });
    paneWrap!.dispatchEvent(ctxEv);
    expect(ctxEv.defaultPrevented).toBe(true);

    // 마인크래프트 명령어 노드 추가 후 Ctrl+Shift+C 무시, Ctrl+C -> Ctrl+V 복제
    fireEvent.click(screen.getByRole("button", { name: /마인크래프트 명령어/ }));
    const countAfterAdd = latest.length;
    fireEvent.pointerEnter(paneWrap!);
    fireEvent.keyDown(document, { key: "c", ctrlKey: true, shiftKey: true });
    fireEvent.keyDown(document, { key: "v", ctrlKey: true });
    expect(latest.length).toBe(countAfterAdd);
    fireEvent.keyDown(document, { key: "c", ctrlKey: true });
    fireEvent.keyDown(document, { key: "v", ctrlKey: true });
    expect(latest.length).toBe(countAfterAdd + 1);

    // input 포커스 중에는 Ctrl+V 무시
    const input = document.createElement("input");
    document.body.appendChild(input);
    input.focus();
    fireEvent.keyDown(input, { key: "v", ctrlKey: true });
    expect(latest.length).toBe(countAfterAdd + 1);
    document.body.removeChild(input);

    // 선택된 비-트리거 노드의 NodeToolbar 복제·삭제 버튼은 트리거에는 없어야 함
    expect(screen.queryByRole("button", { name: "선택한 노드 삭제" })).not.toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "선택한 노드 삭제" }));
    expect(latest.length).toBe(countAfterAdd);
  });
});
