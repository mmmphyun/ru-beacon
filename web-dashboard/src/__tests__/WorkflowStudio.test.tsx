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
    fetchWorkflows: vi.fn(),
    fetchWorkflowDetail: vi.fn(),
    createWorkflow: vi.fn(),
    deployWorkflow: vi.fn(),
    publishPanel: vi.fn(),
    updateWorkflow: vi.fn(),
    toggleWorkflow: vi.fn(),
    deleteWorkflow: vi.fn(),
  };
});

describe("WorkflowStudio", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.fetchDiscordChannels).mockResolvedValue([{ id: "1569872816977870858", name: "체험", type: 0 }]);
    vi.mocked(api.fetchDiscordRoles).mockResolvedValue([{ id: "999888777666555444", name: "멤버", color: 0, position: 1, managed: false }]);
    vi.mocked(api.fetchWorkflows).mockResolvedValue([]);
    vi.mocked(api.createWorkflow).mockResolvedValue({ workflowId: "wf_new", version: 1, status: "DRAFT" });
    vi.mocked(api.deployWorkflow).mockResolvedValue({ workflowId: "wf_new", activeVersion: 1, status: "ACTIVE" });
    vi.mocked(api.publishPanel).mockResolvedValue({ panelId: "pnl_1", status: "QUEUED", streamEntryId: "1-0" });
    vi.mocked(api.toggleWorkflow).mockResolvedValue({ workflowId: "wf_1", activeVersion: null, status: "INACTIVE" });
    vi.mocked(api.deleteWorkflow).mockResolvedValue({ workflowId: "wf_1", status: "DELETED" });
  });

  it("빈 테넌트는 단일 시작 트리거로 시작하고 스타터 팩 불러오기 시 실제 채널 ID를 주입해야 한다", async () => {
    render(<WorkflowStudio tenantId="t_1" />);
    await waitFor(() => expect(api.fetchWorkflows).toHaveBeenCalledWith("t_1"));
    expect(screen.getByText(/규칙 만들기와 수정은 PC 화면에서 지원합니다/)).toBeDefined();
    expect(screen.getByText("시작 조건")).toBeDefined();
    expect(screen.queryByText("일일 출석 보상 지급 완료")).toBeNull();

    const starterBtn = screen.getByRole("button", { name: /스타터 팩 불러오기/ });
    expect(starterBtn.getAttribute("aria-expanded")).toBe("false");
    fireEvent.click(starterBtn);
    expect(starterBtn.getAttribute("aria-expanded")).toBe("true");
    fireEvent.keyDown(document, { key: "Escape" });
    expect(starterBtn.getAttribute("aria-expanded")).toBe("false");
    expect(document.activeElement).toBe(starterBtn);

    fireEvent.click(starterBtn);
    fireEvent.pointerDown(document.body);
    expect(starterBtn.getAttribute("aria-expanded")).toBe("false");

    fireEvent.click(starterBtn);
    fireEvent.click(screen.getByRole("menuitem", { name: /선착순 일일 출석 보상/ }));
    fireEvent.click(screen.getByRole("button", { name: /실서버 적용/ }));
    await waitFor(() => {
      expect(api.createWorkflow).toHaveBeenCalledTimes(1);
      expect(api.deployWorkflow).toHaveBeenCalledWith("wf_new", 1);
    });
    const saved = JSON.parse(vi.mocked(api.createWorkflow).mock.calls[0][0].definition);
    const embedNode = saved.nodes.find((n: { node_type: string }) => n.node_type === "DISCORD_SEND_EMBED");
    expect(embedNode.inputs.channel_id).toBe("1569872816977870858");
  });

  it("사이드바에서 기존 규칙 전환·토글·삭제·새 규칙 생성과 인스펙터 열기/닫기가 동작해야 한다", async () => {
    const wf1 = {
      id: "wf_1",
      tenantId: "t_1",
      name: "규칙 A",
      description: "",
      activeVersion: 1,
      createdAt: "2026-12-20T00:00:00Z",
      updatedAt: "2026-12-20T00:00:00Z",
    };
    const wf2 = { ...wf1, id: "wf_2", name: "규칙 B", activeVersion: null };
    vi.mocked(api.fetchWorkflows).mockResolvedValue([wf1, wf2]);
    vi.mocked(api.fetchWorkflowDetail).mockImplementation(async (id) => ({
      id,
      tenantId: "t_1",
      name: id === "wf_1" ? "규칙 A" : "규칙 B",
      description: "설명",
      activeVersion: id === "wf_1" ? 1 : null,
      versions: [
        {
          id: `wfv_${id}`,
          version: 1,
          status: "ACTIVE",
          definition: JSON.stringify({
            version: 1,
            cooldown_seconds: 5,
            trigger: { id: "t1", event_type: "minecraft.player.joined", next_node_ids: ["e1"] },
            nodes: [
              {
                id: "e1",
                node_type: "DISCORD_SEND_EMBED",
                inputs: { channel_id: "1569872816977870858", embed_title: id === "wf_1" ? "알림 A" : "알림 B" },
                next_node_ids: [],
              },
            ],
          }),
          publishedAt: null,
          createdAt: "2026-12-20T00:00:00Z",
        },
      ],
    }));

    render(<WorkflowStudio tenantId="t_1" />);
    await waitFor(() => expect(screen.getByDisplayValue("규칙 A")).toBeDefined());

    // 미선택 시 우측 인스펙터 닫힘 -> 노드 클릭 시 열림 -> X 버튼 닫힘
    expect(screen.queryByRole("button", { name: "속성 패널 닫기" })).toBeNull();
    fireEvent.click(screen.getByText("알림 A"));
    const closeBtn = await screen.findByRole("button", { name: "속성 패널 닫기" });
    fireEvent.click(closeBtn);
    expect(screen.queryByRole("button", { name: "속성 패널 닫기" })).toBeNull();

    // 규칙 설정 팝오버 Esc 닫힘
    const metaBtn = screen.getByRole("button", { name: "규칙 설정" });
    fireEvent.click(metaBtn);
    expect(screen.getByLabelText("쿨타임(초)")).toBeDefined();
    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByLabelText("쿨타임(초)")).toBeNull();

    // 사이드바 규칙 전환·토글·삭제·새 규칙
    fireEvent.click(screen.getByText("규칙 B"));
    await waitFor(() => expect(screen.getByDisplayValue("규칙 B")).toBeDefined());

    fireEvent.click(screen.getByRole("button", { name: "규칙 A 끄기" }));
    await waitFor(() => expect(api.toggleWorkflow).toHaveBeenCalledWith("wf_1", false));

    fireEvent.click(screen.getByRole("button", { name: "규칙 A 규칙 삭제" }));
    fireEvent.click(screen.getByRole("button", { name: "삭제 확인" }));
    await waitFor(() => expect(api.deleteWorkflow).toHaveBeenCalledWith("wf_1"));

    fireEvent.click(screen.getByRole("button", { name: "새 규칙" }));
    expect(screen.getByDisplayValue("새 연동 규칙")).toBeDefined();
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
                inputs: { channel_id: "1569872816977870858", embed_title: "축하", embed_description: "{User_Nickname}" },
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
    expect(await screen.findByText(/잘못 설정된 항목을 먼저 수정/)).toBeDefined();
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
                inputs: { channel_id: "1569872816977870858", embed_title: "안내", embed_description: "신청" },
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
    fireEvent.click(await screen.findByRole("button", { name: /선택한 채널에 버튼 메시지 올리기/ }));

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
                inputs: { channel_id: "1569872816977870858", embed_title: "안내", embed_description: "신청" },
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
    fireEvent.click(await screen.findByRole("button", { name: /선택한 채널에 버튼 메시지 올리기/ }));

    await waitFor(() => {
      expect(api.publishPanel).toHaveBeenCalledWith(expect.objectContaining({ modalSchema: null }));
    });
  });

  it("onRegisterDiagnostics는 채널 ID·메시지 원문·토큰 없이 익명 구조 스냅샷만 반환해야 한다", async () => {
    vi.mocked(api.fetchWorkflowDetail).mockResolvedValueOnce({
      id: "wf_diag",
      tenantId: "t_1",
      name: "민감 규칙명",
      description: "민감 설명",
      activeVersion: 1,
      versions: [
        {
          id: "wfv_d1",
          version: 1,
          status: "ACTIVE",
          definition: JSON.stringify({
            version: 1,
            trigger: { id: "t1", event_type: "minecraft.player.level_up", next_node_ids: ["e1"] },
            nodes: [
              {
                id: "e1",
                node_type: "DISCORD_SEND_EMBED",
                inputs: {
                  channel_id: "1569872816977870858",
                  embed_title: "비밀 토큰 제목",
                  embed_description: "instance-token-secret",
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

    let registered: (() => unknown) | null = null;
    const { unmount } = render(
      <WorkflowStudio
        tenantId="t_1"
        editingWorkflowId="wf_diag"
        onRegisterDiagnostics={(fn) => {
          registered = fn;
        }}
      />
    );
    await waitFor(() => expect(screen.getByDisplayValue("민감 규칙명")).toBeDefined());
    expect(registered).not.toBeNull();
    const snap = registered!() as Record<string, unknown>;
    const serialized = JSON.stringify(snap);

    expect(snap.activeTab).toBe("workflow");
    expect(snap.nodeCount).toBe(2);
    expect(snap.edgeCount).toBe(1);
    expect(snap.nodeTypeCounts).toEqual({ TRIGGER: 1, DISCORD_SEND_EMBED: 1 });
    expect(serialized).not.toContain("1569872816977870858");
    expect(serialized).not.toContain("민감 규칙명");
    expect(serialized).not.toContain("instance-token-secret");
    expect(serialized).not.toContain("비밀 토큰 제목");

    unmount();
    expect(registered).toBeNull();
  });
});
