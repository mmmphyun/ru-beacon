import React from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { WorkflowStudio } from "@/components/workflow/WorkflowStudio";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    fetchDiscordChannels: vi.fn(),
    fetchDiscordRoles: vi.fn(),
    fetchWorkflowDetail: vi.fn(),
    createWorkflow: vi.fn(),
    deployWorkflow: vi.fn(),
    updateWorkflow: vi.fn(),
  };
});

describe("WorkflowStudio", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.fetchDiscordChannels).mockResolvedValue([{ id: "123456789012345678", name: "알림", type: 0 }]);
    vi.mocked(api.fetchDiscordRoles).mockResolvedValue([{ id: "999888777666555444", name: "멤버", color: 0, position: 1, managed: false }]);
    vi.mocked(api.createWorkflow).mockResolvedValue({ workflowId: "wf_new", version: 1, status: "DRAFT" });
    vi.mocked(api.deployWorkflow).mockResolvedValue({ workflowId: "wf_new", activeVersion: 1, status: "ACTIVE" });
  });

  it("모바일 안내 문구와 스타터 팩 불러오기·실서버 적용 흐름을 동작시켜야 한다", async () => {
    render(<WorkflowStudio tenantId="t_1" />);
    expect(screen.getByText(/그래프 편집은 데스크톱 화면에서 지원합니다/)).toBeDefined();
    expect(screen.getByRole("button", { name: /스타터 팩 불러오기/ })).toBeDefined();

    fireEvent.click(screen.getByRole("button", { name: /실서버 적용/ }));
    await waitFor(() => {
      expect(api.createWorkflow).toHaveBeenCalledTimes(1);
      expect(api.deployWorkflow).toHaveBeenCalledWith("wf_new", 1);
    });
  });
});
