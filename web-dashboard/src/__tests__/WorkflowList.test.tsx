import React from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { WorkflowList } from "@/components/workflow/WorkflowList";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    fetchWorkflows: vi.fn(),
    toggleWorkflow: vi.fn(),
    deleteWorkflow: vi.fn(),
  };
});

describe("WorkflowList CRUD", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("활성 쿼터 배지·토글·삭제 확인 흐름을 동작시켜야 한다", async () => {
    vi.mocked(api.fetchWorkflows).mockResolvedValue([
      {
        id: "wf_1",
        tenantId: "t_1",
        name: "출석 보상",
        description: "설명",
        activeVersion: 1,
        createdAt: "2026-12-20T00:00:00Z",
        updatedAt: "2026-12-20T00:00:00Z",
      },
    ]);
    vi.mocked(api.toggleWorkflow).mockResolvedValue({ workflowId: "wf_1", activeVersion: null, status: "INACTIVE" });
    vi.mocked(api.deleteWorkflow).mockResolvedValue({ workflowId: "wf_1", status: "DELETED" });

    const onEdit = vi.fn();
    render(<WorkflowList tenantId="t_1" onEdit={onEdit} />);
    await waitFor(() => expect(screen.getByText("활성 1 / 10")).toBeDefined());

    fireEvent.click(screen.getByRole("button", { name: /수정/ }));
    expect(onEdit).toHaveBeenCalledWith("wf_1");

    fireEvent.click(screen.getByRole("button", { name: /끄기/ }));
    await waitFor(() => expect(api.toggleWorkflow).toHaveBeenCalledWith("wf_1", false));

    fireEvent.click(screen.getByRole("button", { name: /^삭제$/ }));
    fireEvent.click(screen.getByRole("button", { name: /삭제 확인/ }));
    await waitFor(() => expect(api.deleteWorkflow).toHaveBeenCalledWith("wf_1"));
  });

  it("빈 상태 카드에 모바일 편집 제한 안내 문구를 노출해야 한다", async () => {
    vi.mocked(api.fetchWorkflows).mockResolvedValue([]);
    render(<WorkflowList tenantId="t_1" onCreateNew={vi.fn()} />);
    await waitFor(() => {
      expect(screen.getByText("등록된 연동 규칙이 없습니다.")).toBeDefined();
      expect(screen.getByText("규칙 만들기와 수정은 PC 화면에서 지원합니다. 모바일에서는 규칙 확인과 켜기/끄기만 가능합니다.")).toBeDefined();
    });
  });
});
