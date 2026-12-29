import type { PanelModalSchema, WorkflowDefinition } from "@/types/workflow";

export interface StarterPack {
  id: string;
  name: string;
  description: string;
  definition: WorkflowDefinition;
  modalPanelPreset?: {
    title: string;
    description: string;
    embedColor: number;
    buttonCustomId: string;
    buttonLabel: string;
    modalSchema: PanelModalSchema;
  };
}

const DEMO_CHANNEL_ID = "123456789012345678";
const DEMO_ROLE_ID = "999888777666555444";

export const WORKFLOW_STARTER_PACKS: StarterPack[] = [
  {
    id: "starter_attendance",
    name: "선착순 일일 출석 보상",
    description: "버튼 클릭 -> 선착순 100명 확인 -> 아이템 지급 -> 완료 기록 -> 알림 카드 전송",
    definition: {
      version: 1,
      cooldown_seconds: 5,
      variables: { Server_Name: "Ru-Beacon" },
      trigger: {
        id: "trigger_01",
        event_type: "discord.button.clicked",
        filters: { custom_id: "attend_claim_btn" },
        next_node_ids: ["reserve_01"],
      },
      nodes: [
        {
          id: "reserve_01",
          node_type: "ATTENDANCE_RESERVATION",
          inputs: { action: "RESERVE", total_limit: 100 },
          next_node_ids: ["cmd_01"],
        },
        {
          id: "cmd_01",
          node_type: "MINECRAFT_DISPATCH_COMMAND",
          inputs: { command: "give {User_Nickname} diamond 3" },
          next_node_ids: ["commit_01"],
        },
        {
          id: "commit_01",
          node_type: "ATTENDANCE_RESERVATION",
          inputs: { action: "COMMIT" },
          next_node_ids: ["embed_01"],
        },
        {
          id: "embed_01",
          node_type: "DISCORD_SEND_EMBED",
          inputs: {
            channel_id: DEMO_CHANNEL_ID,
            embed_title: "일일 출석 보상 지급 완료",
            embed_description: "{User_Nickname}님께 다이아몬드 3개를 지급했습니다.",
            embed_color: "#d41153",
            fields: [{ name: "수령자", value: "{Discord_User}", inline: true }],
          },
          next_node_ids: [],
        },
      ],
    },
  },
  {
    id: "starter_level_role",
    name: "레벨 달성 축하 + 역할 부여",
    description: "레벨 30 이상 달성 시 축하 알림 카드 전송 및 디스코드 역할 자동 부여",
    definition: {
      version: 1,
      cooldown_seconds: 5,
      variables: { Server_Name: "Ru-Beacon" },
      trigger: {
        id: "trigger_01",
        event_type: "minecraft.player.level_up",
        next_node_ids: ["cond_01"],
      },
      nodes: [
        {
          id: "cond_01",
          node_type: "CONDITION_BRANCH",
          inputs: { left: "{Level}", operator: "GREATER_THAN_OR_EQUAL", right: "30" },
          branches: { on_true: ["embed_01", "role_01"], on_false: [] },
          next_node_ids: [],
        },
        {
          id: "embed_01",
          node_type: "DISCORD_SEND_EMBED",
          inputs: {
            channel_id: DEMO_CHANNEL_ID,
            embed_title: "레벨 {Level} 달성 축하",
            embed_description: "{User_Nickname}님이 목표 레벨에 도달했습니다.",
            embed_color: "#19b366",
          },
          next_node_ids: [],
        },
        {
          id: "role_01",
          node_type: "DISCORD_ADD_ROLE",
          inputs: { role_id: DEMO_ROLE_ID, user_id: "{Discord_User_ID}" },
          next_node_ids: [],
        },
      ],
    },
  },
  {
    id: "starter_modal_apply",
    name: "입장 신청서 팝업 → 자동 화이트리스트 등록",
    description: "버튼 클릭 -> 신청서 제출 -> 게임 명령어 실행 -> 결과 알림 전송",
    definition: {
      version: 1,
      cooldown_seconds: 5,
      variables: { Server_Name: "Ru-Beacon" },
      trigger: {
        id: "trigger_01",
        event_type: "discord.modal.submitted",
        filters: { custom_id: "modal_apply" },
        next_node_ids: ["cmd_01"],
      },
      nodes: [
        {
          id: "cmd_01",
          node_type: "MINECRAFT_DISPATCH_COMMAND",
          inputs: { command: "whitelist add {Modal_nickname}" },
          next_node_ids: ["embed_01"],
        },
        {
          id: "embed_01",
          node_type: "DISCORD_SEND_EMBED",
          inputs: {
            channel_id: DEMO_CHANNEL_ID,
            embed_title: "화이트리스트 신청 처리 완료",
            embed_description: "{Modal_nickname} 님을 서버 화이트리스트에 등록했습니다.",
            embed_color: "#5865f2",
          },
          next_node_ids: [],
        },
      ],
    },
    modalPanelPreset: {
      title: "서버 입장 신청",
      description: "아래 버튼을 눌러 마인크래프트 닉네임을 입력해 신청하세요.",
      embedColor: 0xd41153,
      buttonCustomId: "open_apply_modal_btn",
      buttonLabel: "신청서 작성",
      modalSchema: {
        customId: "modal_apply",
        title: "화이트리스트 신청",
        fields: [
          { customId: "nickname", label: "마인크래프트 닉네임", style: "SHORT", required: true },
        ],
      },
    },
  },
  {
    id: "starter_join_death",
    name: "서버 접속·사망 실시간 알림",
    description: "플레이어가 사망하면 지정 채널에 사망 원인과 월드 정보를 알림 카드로 보냅니다.",
    definition: {
      version: 1,
      cooldown_seconds: 5,
      variables: { Server_Name: "Ru-Beacon" },
      trigger: {
        id: "trigger_01",
        event_type: "minecraft.player.death",
        next_node_ids: ["embed_01"],
      },
      nodes: [
        {
          id: "embed_01",
          node_type: "DISCORD_SEND_EMBED",
          inputs: {
            channel_id: DEMO_CHANNEL_ID,
            embed_title: "플레이어 사망 알림",
            embed_description: "{User_Nickname} 님이 사망했습니다.",
            embed_color: "#f42e24",
            fields: [
              { name: "원인", value: "{Death_Cause}", inline: true },
              { name: "월드", value: "{World}", inline: true },
            ],
          },
          next_node_ids: [],
        },
      ],
    },
  },
];
