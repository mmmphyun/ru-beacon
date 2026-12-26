import React, { useState } from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { NodeInspector } from "@/components/workflow/NodeInspector";
import type { StudioNode } from "@/lib/workflow-graph";
import * as api from "@/lib/api";

vi.mock("@/lib/api", async () => {
  const actual = await vi.importActual<typeof import("@/lib/api")>("@/lib/api");
  return {
    ...actual,
    publishPanel: vi.fn(),
  };
});

function InspectorHarness({ initialNode }: { initialNode: StudioNode }) {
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

    fireEvent.click(screen.getByRole("button", { name: "{User_Nickname}" }));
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

    fireEvent.click(screen.getByRole("button", { name: /지정 채널에 버튼 패널 게시/ }));
    expect(await screen.findByRole("alert")).toBeDefined();
    expect(api.publishPanel).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("채널 선택"), { target: { value: "123456789012345678" } });
    fireEvent.click(screen.getByRole("button", { name: /지정 채널에 버튼 패널 게시/ }));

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
});
