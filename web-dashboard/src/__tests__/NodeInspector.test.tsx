import React, { useState } from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { NodeInspector, normalizeHexColor, parseColorInt } from "@/components/workflow/NodeInspector";
import type { StudioNode } from "@/lib/workflow-graph";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    publishPanel: vi.fn(),
  };
});

function InspectorHarness({
  initialNode,
  hideMeta,
  onClose,
}: {
  initialNode: StudioNode;
  hideMeta?: boolean;
  onClose?: () => void;
}) {
  const [node, setNode] = useState(initialNode);
  const [name, setName] = useState("테스트 규칙");
  const [desc, setDesc] = useState("");
  const [cooldown, setCooldown] = useState(5);

  return (
    <NodeInspector
      tenantId="tenant_test"
      workflowName={name}
      workflowDescription={desc}
      cooldownSeconds={cooldown}
      selectedNode={node}
      channels={[{ id: "123456789012345678", name: "출석-채널", type: 0 }]}
      roles={[{ id: "999888777666555444", name: "레벨30", color: 0, position: 1, managed: false }]}
      issues={[]}
      hideMeta={hideMeta}
      onClose={onClose}
      onMetaChange={(patch) => {
        if (patch.name !== undefined) setName(patch.name);
        if (patch.description !== undefined) setDesc(patch.description);
        if (patch.cooldownSeconds !== undefined) setCooldown(patch.cooldownSeconds);
      }}
      onUpdateNode={(_id, patch) => {
        setNode((prev) => ({
          ...prev,
          data: {
            ...prev.data,
            nodeType: patch.nodeType ?? prev.data.nodeType,
            label: patch.label ?? prev.data.label,
            inputs: patch.inputs ?? prev.data.inputs,
            filters: patch.filters ?? prev.data.filters,
          },
        }));
      }}
    />
  );
}

describe("NodeInspector & DiscordPreviewCard", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.publishPanel).mockResolvedValue({ panelId: "pnl_1", status: "QUEUED", streamEntryId: "1-0" });
  });

  it("변수 칩 클릭 시 임베드 설명에 변수가 삽입되고 XSS 문자열을 안전하게 텍스트로 렌더링해야 한다", () => {
    const xssPayload = '<img src=x onerror="alert(1)">';
    const node: StudioNode = {
      id: "embed_01",
      type: "discordAction",
      position: { x: 0, y: 0 },
      data: {
        label: "Discord 임베드",
        nodeType: "DISCORD_SEND_EMBED",
        inputs: {
          channel_id: "123456789012345678",
          embed_title: xssPayload,
          embed_description: "안녕 ",
          embed_color: "#d41153",
        },
      },
    };
    const { container } = render(<InspectorHarness initialNode={node} />);
    expect(container.querySelector("img")).toBeNull();
    expect(screen.getByText(xssPayload)).toBeDefined();

    fireEvent.click(screen.getByRole("button", { name: "플레이어 닉네임" }));
    expect(screen.getByDisplayValue("안녕 {User_Nickname}")).toBeDefined();
  });

  it("버튼 패널 게시 버튼 클릭 시 publishPanel을 호출하고 유효성 오류를 처리해야 한다", async () => {
    const node: StudioNode = {
      id: "embed_01",
      type: "discordAction",
      position: { x: 0, y: 0 },
      data: {
        label: "Discord 임베드",
        nodeType: "DISCORD_SEND_EMBED",
        inputs: {
          channel_id: "",
          embed_title: "출석 패널",
          embed_description: "눌러주세요",
          embed_color: "#d41153",
        },
      },
    };
    render(<InspectorHarness initialNode={node} />);

    fireEvent.click(screen.getByRole("button", { name: /선택한 채널에 버튼 메시지 올리기/ }));
    expect(await screen.findByRole("alert")).toBeDefined();
    expect(api.publishPanel).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("채널 선택"), { target: { value: "123456789012345678" } });
    fireEvent.click(screen.getByRole("button", { name: /선택한 채널에 버튼 메시지 올리기/ }));

    await waitFor(() => {
      expect(api.publishPanel).toHaveBeenCalledWith(
        expect.objectContaining({
          tenantId: "tenant_test",
          channelId: "123456789012345678",
          title: "출석 패널",
        })
      );
      expect(screen.getByRole("status").textContent).toContain("게시 요청");
    });
  });

  it("hideMeta=true 시 규칙 기본 정보를 숨기고 onClose 닫기 버튼을 노출해야 한다", () => {
    const onClose = vi.fn();
    const node: StudioNode = {
      id: "cmd_01",
      type: "minecraftCommand",
      position: { x: 0, y: 0 },
      data: { label: "MC 명령", nodeType: "MINECRAFT_DISPATCH_COMMAND", inputs: { command: "say hi" } },
    };
    render(<InspectorHarness initialNode={node} hideMeta onClose={onClose} />);
    expect(screen.queryByText("규칙 기본 정보")).toBeNull();
    expect(screen.getByDisplayValue("say hi")).toBeDefined();
    fireEvent.click(screen.getByRole("button", { name: "속성 패널 닫기" }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("Discord 액션 유형을 DISCORD_OPEN_MODAL로 전환하고 제목·필드를 편집해 실시간 미리보기에 반영해야 한다", () => {
    const node: StudioNode = {
      id: "dc_01",
      type: "discordAction",
      position: { x: 0, y: 0 },
      data: {
        label: "Discord 임베드",
        nodeType: "DISCORD_SEND_EMBED",
        inputs: { channel_id: "123456789012345678", embed_title: "t", embed_description: "d" },
      },
    };
    render(<InspectorHarness initialNode={node} />);

    fireEvent.change(screen.getByLabelText("디스코드 동작 종류"), { target: { value: "DISCORD_OPEN_MODAL" } });
    fireEvent.change(screen.getByLabelText("신청서 제목 (최대 45자)"), { target: { value: "화이트리스트 신청" } });
    fireEvent.click(screen.getByRole("button", { name: "질문 추가" }));

    expect(screen.getByText("화이트리스트 신청")).toBeDefined();
    expect(screen.getByText("질문 항목 (2/5)")).toBeDefined();
    expect(screen.getByText("신청서 팝업 미리보기")).toBeDefined();
  });

  it("임베드 색상 스와치·컬러 피커 동기화 및 10진수 색상 정수 정규화가 정확해야 한다", () => {
    expect(parseColorInt("14753096")).toBe(14753096);
    expect(normalizeHexColor("14753096")).toBe("#e11d48");
    expect(normalizeHexColor("0x5865F2")).toBe("#5865f2");

    const node: StudioNode = {
      id: "embed_color_01",
      type: "discordAction",
      position: { x: 0, y: 0 },
      data: { label: "Discord 임베드", nodeType: "DISCORD_SEND_EMBED", inputs: { channel_id: "123456789012345678", embed_title: "색상", embed_color: "14753096" } },
    };
    render(<InspectorHarness initialNode={node} />);
    const picker = screen.getByLabelText("카드 색상 선택기") as HTMLInputElement;
    expect(picker.value.toLowerCase()).toBe("#e11d48");

    fireEvent.click(screen.getByRole("button", { name: "색상 디스코드 블루" }));
    expect((screen.getByLabelText("카드 왼쪽 띠 색상") as HTMLInputElement).value).toBe("#5865F2");

    fireEvent.change(picker, { target: { value: "#3ba55c" } });
    expect((screen.getByLabelText("카드 왼쪽 띠 색상") as HTMLInputElement).value).toBe("#3ba55c");

    const chSelect = screen.getByLabelText("채널 선택") as HTMLSelectElement;
    expect(chSelect.className).toContain("rb-select");
    expect(chSelect.style.appearance).toBe("none");
  });
});
