import React from "react";
import { describe, it, expect } from "vitest";
import { render, screen } from "@testing-library/react";
import { DiscordPreviewCard } from "@/components/workflow/DiscordPreviewCard";

describe("DiscordPreviewCard", () => {
  it("XSS 문자열을 실행 가능한 HTML 없이 텍스트 노드로만 렌더링해야 한다", () => {
    const xssPayload = '<img src=x onerror="alert(1)">';
    const { container } = render(
      <DiscordPreviewCard
        mode="embed"
        channelName="알림"
        title={xssPayload}
        description="설명"
        color="#19b366"
        fields={[{ name: "레벨", value: "30", inline: true }]}
        buttons={[{ customId: "b1", label: "확인", style: "PRIMARY" }]}
      />
    );
    expect(container.querySelector("img")).toBeNull();
    expect(screen.getByText(xssPayload)).toBeDefined();
    expect(screen.getByText("#알림")).toBeDefined();
    expect(screen.getByText("확인")).toBeDefined();
  });

  it("모달 미리보기 모드에서 필드와 필수 표시를 렌더링해야 한다", () => {
    render(
      <DiscordPreviewCard
        mode="modal"
        modalSchema={{
          customId: "m1",
          title: "입장 신청",
          fields: [{ customId: "nick", label: "닉네임", style: "SHORT", required: true }],
        }}
      />
    );
    expect(screen.getByText("입장 신청")).toBeDefined();
    expect(screen.getByText("닉네임")).toBeDefined();
  });
});
