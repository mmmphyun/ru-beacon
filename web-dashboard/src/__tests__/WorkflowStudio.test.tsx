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
    publishPanel: vi.fn(),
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
    vi.mocked(api.publishPanel).mockResolvedValue({ panelId: "pnl_1", status: "QUEUED", streamEntryId: "1-0" });
  });

  it("모바일 안내 문구와 스타터 팩 불러오기·실서버 적용 흐름을 동작시켜야 한다", async () => {
    render(<WorkflowStudio tenantId="t_1" />);
    expect(screen.getByText(/그래프 편집은 데스크톱 화면에서 지원합니다/)).toBeDefined();
    const starterBtn = screen.getByRole("button", { name: /스타터 팩 불러오기/ });
    expect(starterBtn.getAttribute("aria-expanded")).toBe("false");
    fireEvent.click(starterBtn);
    expect(starterBtn.getAttribute("aria-expanded")).toBe("true");
    fireEvent.keyDown(document, { key: "Escape" });
    expect(starterBtn.getAttribute("aria-expanded")).toBe("false");
    expect(document.activeElement).toBe(starterBtn);

    fireEvent.click(starterBtn);
    expect(starterBtn.getAttribute("aria-expanded")).toBe("true");
    fireEvent.pointerDown(document.body);
    expect(starterBtn.getAttribute("aria-expanded")).toBe("false");

    fireEvent.click(screen.getByRole("button", { name: /실서버 적용/ }));
    await waitFor(() => {
      expect(api.createWorkflow).toHaveBeenCalledTimes(1);
      expect(api.deployWorkflow).toHaveBeenCalledWith("wf_new", 1);
    });
  });

  it("편집 모드에서 기존 variables를 보존하고 검증 오류 시 저장을 차단해야 한다", async () => {
    vi.mocked(api.fetchWorkflowDetail).mockResolvedValueOnce({
      id: "wf_edit",
      tenantId: "t_1",
      name: "기존 규칙",
      description: "설명",
      activeVersion: 1,
      versions: [
        {
          id: "wfv_1",
          version: 1,
          status: "ACTIVE",
          definition: JSON.stringify({
            version: 1,
            cooldown_seconds: 10,
            variables: { Server_Name: "CustomServer", Reward_Tag: "VIP" },
            trigger: { id: "t1", event_type: "minecraft.player.level_up", next_node_ids: ["e1"] },
            nodes: [
              {
                id: "e1",
                node_type: "DISCORD_SEND_EMBED",
                inputs: { channel_id: "123456789012345678", embed_title: "축하", embed_description: "{User_Nickname}" },
                next_node_ids: [],
              },
            ],
          }),
          publishedAt: null,
          createdAt: "2026-12-20T00:00:00Z",
        },
      ],
    });
    vi.mocked(api.updateWorkflow).mockResolvedValueOnce({ workflowId: "wf_edit", version: 2, activeVersion: 2, status: "ACTIVE" });

    render(<WorkflowStudio tenantId="t_1" editingWorkflowId="wf_edit" />);
    await waitFor(() => expect(screen.getByDisplayValue("기존 규칙")).toBeDefined());

    fireEvent.click(screen.getByRole("button", { name: /실서버 적용/ }));
    await waitFor(() => expect(api.updateWorkflow).toHaveBeenCalledTimes(1));
    const savedDef = JSON.parse(vi.mocked(api.updateWorkflow).mock.calls[0][1].definition!);
    expect(savedDef.variables).toEqual({ Server_Name: "CustomServer", Reward_Tag: "VIP" });

    fireEvent.change(screen.getByLabelText("규칙 이름"), { target: { value: "" } });
    fireEvent.click(screen.getByRole("button", { name: /임시 저장/ }));
    expect(await screen.findByText(/그래프 검증 오류를 먼저 해결/)).toBeDefined();
    expect(api.updateWorkflow).toHaveBeenCalledTimes(1);
  });

  it("DISCORD_OPEN_MODAL 노드의 custom_id 별칭을 정규화하고 fields가 비면 modalSchema를 제외해 게시해야 한다", async () => {
    vi.mocked(api.fetchWorkflowDetail).mockResolvedValueOnce({
      id: "wf_modal_alias",
      tenantId: "t_1",
      name: "모달 규칙",
      description: "",
      activeVersion: 1,
      versions: [
        {
          id: "wfv_m1",
          version: 1,
          status: "ACTIVE",
          definition: JSON.stringify({
            version: 1,
            trigger: { id: "t1", event_type: "discord.button.clicked", next_node_ids: ["e1", "m1"] },
            nodes: [
              {
                id: "e1",
                node_type: "DISCORD_SEND_EMBED",
                inputs: { channel_id: "123456789012345678", embed_title: "안내", embed_description: "신청" },
                next_node_ids: [],
              },
              {
                id: "m1",
                node_type: "DISCORD_OPEN_MODAL",
                inputs: {
                  custom_id: "btn_alias",
                  modal_id: "",
                  title: "별칭 모달",
                  fields: [{ custom_id: "nick", label: "닉네임", style: "PARAGRAPH", required: true }],
                },
                next_node_ids: [],
              },
            ],
          }),
          publishedAt: null,
          createdAt: "2026-12-20T00:00:00Z",
        },
      ],
    });

    render(<WorkflowStudio tenantId="t_1" editingWorkflowId="wf_modal_alias" />);
    await waitFor(() => expect(screen.getByDisplayValue("모달 규칙")).toBeDefined());
    fireEvent.click(screen.getByText("안내"));
    fireEvent.click(await screen.findByRole("button", { name: /지정 채널에 버튼 패널 게시/ }));

    await waitFor(() => {
      expect(api.publishPanel).toHaveBeenCalledWith(
        expect.objectContaining({
          modalSchema: {
            customId: "btn_alias",
            title: "별칭 모달",
            fields: [{ customId: "nick", label: "닉네임", style: "PARAGRAPH", required: true }],
          },
        })
      );
    });
  });

  it("DISCORD_OPEN_MODAL 노드의 fields가 비어 있으면 패널 게시에서 빈 modalSchema를 보내지 않아야 한다", async () => {
    vi.mocked(api.fetchWorkflowDetail).mockResolvedValueOnce({
      id: "wf_modal_empty",
      tenantId: "t_1",
      name: "빈 모달 규칙",
      description: "",
      activeVersion: 1,
      versions: [
        {
          id: "wfv_m2",
          version: 1,
          status: "ACTIVE",
          definition: JSON.stringify({
            version: 1,
            trigger: { id: "t1", event_type: "discord.button.clicked", next_node_ids: ["e1", "m1"] },
            nodes: [
              {
                id: "e1",
                node_type: "DISCORD_SEND_EMBED",
                inputs: { channel_id: "123456789012345678", embed_title: "안내", embed_description: "신청" },
                next_node_ids: [],
              },
              {
                id: "m1",
                node_type: "DISCORD_OPEN_MODAL",
                inputs: { trigger_custom_id: "btn_empty", title: "빈 모달", fields: [] },
                next_node_ids: [],
              },
            ],
          }),
          publishedAt: null,
          createdAt: "2026-12-20T00:00:00Z",
        },
      ],
    });

    render(<WorkflowStudio tenantId="t_1" editingWorkflowId="wf_modal_empty" />);
    await waitFor(() => expect(screen.getByDisplayValue("빈 모달 규칙")).toBeDefined());
    fireEvent.click(screen.getByText("안내"));
    fireEvent.click(await screen.findByRole("button", { name: /지정 채널에 버튼 패널 게시/ }));

    await waitFor(() => {
      expect(api.publishPanel).toHaveBeenCalledWith(expect.objectContaining({ modalSchema: null }));
    });
  });
});
