import React from "react";
import { describe, it, expect, vi } from "vitest";
import { render, screen, fireEvent } from "@testing-library/react";
import { WorkflowRulesSidebar } from "@/components/workflow/WorkflowRulesSidebar";
import type { WorkflowSummary } from "@/types/workflow";

const SAMPLE_WF: WorkflowSummary = {
  id: "wf_1",
  tenantId: "t_1",
  name: "출석 보상",
  description: "",
  activeVersion: 1,
  createdAt: "2026-12-20T00:00:00Z",
  updatedAt: "2026-12-20T00:00:00Z",
};

describe("WorkflowRulesSidebar", () => {
  it("규칙 목록 선택·토글·2단계 삭제·새 규칙·접기 콜백을 동작시켜야 한다", () => {
    const onSelect = vi.fn();
    const onCreate = vi.fn();
    const onToggle = vi.fn();
    const onDelete = vi.fn();
    const onRefresh = vi.fn();
    const onCollapse = vi.fn();

    render(
      <WorkflowRulesSidebar
        workflows={[SAMPLE_WF]}
        loading={false}
        errorMsg={null}
        selectedWorkflowId="wf_1"
        isCreatingNew={false}
        busyId={null}
        onSelectWorkflow={onSelect}
        onCreateNew={onCreate}
        onToggle={onToggle}
        onDelete={onDelete}
        onRefresh={onRefresh}
        onCollapse={onCollapse}
      />
    );

    expect(screen.getByText("1 / 10")).toBeDefined();
    fireEvent.click(screen.getByText("출석 보상"));
    expect(onSelect).toHaveBeenCalledWith("wf_1");

    fireEvent.click(screen.getByRole("button", { name: "출석 보상 끄기" }));
    expect(onToggle).toHaveBeenCalledWith(SAMPLE_WF);

    fireEvent.click(screen.getByRole("button", { name: "출석 보상 규칙 삭제" }));
    fireEvent.click(screen.getByRole("button", { name: "삭제 확인" }));
    expect(onDelete).toHaveBeenCalledWith("wf_1");

    fireEvent.click(screen.getByRole("button", { name: "새 규칙" }));
    expect(onCreate).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "규칙 목록 접기" }));
    expect(onCollapse).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "규칙 목록 새로고침" }));
    expect(onRefresh).toHaveBeenCalledTimes(1);
  });
});
