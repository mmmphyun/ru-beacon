# Ru-Beacon 이벤트 계약 (v0.2.0 SSOT)

## 1. 목적

Ru-Beacon 중앙 서비스(`api-service`, `bot-service`, `workflow-worker`)와 전용 Minecraft 플러그인 사이의 이벤트 형식, 전달 보장, 중복 방지·쿨타임·스로틀링 및 Redis/WSS 전송 계약을 정의한다. 기능 범위는 [`PRODUCT_REQUIREMENTS.md`](../product/PRODUCT_REQUIREMENTS.md), 엔진 실행 규격은 [`WORKFLOW_ENGINE_SPEC.md`](./WORKFLOW_ENGINE_SPEC.md)를 따른다.

## 2. 식별자 모델

```text
Tenant/Workspace (tenant_id)
├── Discord Guild (discord_guild_id -> tenant_id 매핑)
└── Minecraft Network (minecraft_network_id)
    └── Backend Instance (source_instance_id)
```

- `tenant_id`: Discord Community와 Minecraft Network를 묶는 격리 경계. **모든 스트림 소비·워크플로우 매칭은 `discord_guild_id`가 아닌 정규 `tenant_id`를 사용한다.**
- `bot-service`는 Discord 인터랙션 수신 시 Redis 캐시 및 DB/API를 통해 `guild_id -> tenant_id`를 먼저 해석한 뒤 이벤트 봉투에 주입한다.
- `event_id`: Producer가 발급하는 이벤트 고유 ID
- `correlation_id`: 단일 사용자 동작 또는 워크플로우 실행 추적 ID
- `causation_id`: 현재 이벤트를 유발한 상위 이벤트/노드 ID
- `idempotency_key`: 부작용 중복 실행 방지 키

## 3. 공통 이벤트 봉투

모든 표준 이벤트는 다음 봉투를 사용한다.

```json
{
  "event_id": "evt_01J...",
  "event_type": "minecraft.player.level_up",
  "source": "minecraft",
  "source_instance_id": "backend-survival-01",
  "tenant_id": "tenant_01J...",
  "minecraft_network_id": "network_01J...",
  "occurred_at": "2026-12-21T00:00:00Z",
  "received_at": "2026-12-21T00:00:01Z",
  "correlation_id": "corr_01J...",
  "causation_id": null,
  "idempotency_key": "mc:lvl:uuid:30",
  "actor": {
    "type": "minecraft_player",
    "id": "minecraft-uuid"
  },
  "subject": {
    "type": "minecraft_player",
    "id": "minecraft-uuid"
  },
  "schema_version": 1,
  "payload": {}
}
```

### 3.1 필드 규칙

| 필드 | 필수 | 규칙 |
|---|---:|---|
| `event_id` | 예 | Producer가 발급하는 전역 고유값 |
| `event_type` | 예 | `source.subject.action` 형태의 안정적인 이름 |
| `source` | 예 | `minecraft`, `discord`, `system`, `external` |
| `source_instance_id` | 예 | 발생 인스턴스 ID. 논리 이벤트는 서비스 ID 사용 |
| `tenant_id` | 예 | 모든 이벤트는 정규 Tenant 경계를 가져야 함 |
| `minecraft_network_id` | 조건부 | Minecraft 관련 이벤트는 필수 |
| `occurred_at` | 예 | 원천 발생 시각, UTC ISO-8601 |
| `received_at` | 예 | 중앙 수신 시각, UTC ISO-8601 |
| `correlation_id` | 예 | 실행 추적용. 없으면 Ingress에서 생성 |
| `causation_id` | 조건부 | 파생 이벤트가 아니면 null |
| `idempotency_key` | 예 | 부작용 실행 전에 중복 확인 |
| `actor` / `subject` | 아니오 | 시스템 이벤트는 null 가능 |
| `schema_version` | 예 | payload 계약 버전 |
| `payload` | 예 | 이벤트별 데이터. 봉투 필드와 중복 금지 |

호환 가능한 필드 추가는 `schema_version`을 유지하며, 의미·타입을 깨는 변경은 새 버전을 사용한다.

## 4. 표준 이벤트 카탈로그 (v0.2.0)

### 4.1 Minecraft 이벤트

| 이벤트 | 주요 payload |
|---|---|
| `minecraft.player.level_up` | `playerUuid`, `playerName`, `oldLevel`, `newLevel` |
| `minecraft.player.advancement_done` | `playerUuid`, `playerName`, `advancementId` |
| `minecraft.block.break` | `playerUuid`, `playerName`, `blockType`, `world`, `x`, `y`, `z` |
| `minecraft.entity.kill` | `playerUuid`, `playerName`, `entityType`, `entityName`, `world` |
| `minecraft.player.joined` | `playerUuid`, `playerName`, `world` (관리자 2FA Monitor 알림 트리거 포함) |
| `minecraft.player.left` | `playerUuid`, `playerName`, `world` |
| `minecraft.player.death` | `playerUuid`, `playerName`, `deathCause`, `world` |
| `minecraft.chat.sent` | `playerUuid`, `playerName`, `message` (양방향 채팅 릴레이 — Pub/Sub 우선) |
| `minecraft.command.result` | `requestId`, `success`, `output` |

### 4.2 Discord 이벤트

| 이벤트 | 주요 payload |
|---|---|
| `discord.button.clicked` | `user_id`, `custom_id`, `message_id`, `interaction_id` |
| `discord.modal.submitted` | `user_id`, `custom_id`, `inputs` (필드별 맵 → `{Modal_*}` 바인딩), `interaction_id` |
| `discord.command.executed` | `user_id`, `command`, `options`, `interaction_id` (`/verify`, `/attend` 포함) |
| `discord.chat.sent` | `user_id`, `username`, `channel_id`, `message` (양방향 채팅 릴레이 — `@everyone`/`@here` 이스케이프) |

### 4.3 시스템 이벤트

| 이벤트 | 주요 payload |
|---|---|
| `system.workflow.activated` | `workflow_id`, `version` |
| `system.workflow.execution_failed` | `workflow_id`, `node_id`, `reason` |
| `system.discord.connection_changed` | `status`, `error_code`, `at` |
| `system.minecraft.connection_changed` | `instance_id`, `status`, `error_code` |

## 5. 전달 보장

| 이벤트 종류 | 유실 | 중복 | 순서 | 처리 방식 |
|---|---:|---:|---:|---|
| 채팅·하트비트 | 허용 | 허용 | 최신값 우선 | Redis Pub/Sub / TTL |
| 인증·보상·명령·워크플로우 | 불허 | 가능 | 필요한 범위 | Redis Streams + 멱등성 |
| Sandbox 워크플로우 실패 | DLQ 격리 | 가능 | Workflow 기준 | 최대 3회 재시도 후 DLQ |

## 6. 중복 방지 · 쿨타임 · 3단 도배 방어

중복 방지, 쿨타임, 채널 스로틀링은 서로 다른 계층으로 분리한다.

- **중복 방지**:
  - 이벤트: `idemp:event:{idempotency_key}` 24시간 TTL (`SET NX EX`).
  - Discord 아웃바운드 액션: **`idemp:discord:action:{correlation_id}:{node_id}`** 24시간 TTL (동일 워크플로우 내 다중 메시지 노드가 서로 드롭되지 않도록 `node_id`를 포함한다).
- **3단 도배 방어 (체험 서버 및 실유저 공용)**:
  1. **조건 필터**: 워크플로우 `CONDITION_BRANCH`로 관심 블록/몹/버튼만 통과시킨다.
  2. **워크플로우/플레이어 쿨타임**: `workflow-worker`가 `cooldown_seconds > 0`일 때 Redis `SET NX EX` 키(`cooldown:{tenant_id}:{workflow_id}:{actor_id}`)로 재실행을 억제한다.
  3. **채널 스로틀링 및 429 백오프**: `bot-service`가 채널당 **5초당 4건** 상한으로 초과분을 요약 병합하고, Discord HTTP 429 응답 시 즉시 XACK 폐기하지 않고 `Retry-After` 기반 백오프 재시도를 수행한다.

## 7. 명령 요청과 결과

```text
Workflow Worker
→ Redis Streams: stream:commands:request (MAXLEN ~ 10000)
→ API Service (api-ingress-group)
  - 로컬 세션 보유 및 tenant_id 일치 시 즉시 WSS 전송
  - 미보유 또는 "all" 시 pubsub:commands:broadcast 발행
→ 대상 Backend Plugin (Paper 1.20.1 - 26.x)
  - 로컬 위험 명령어 불변 하드 차단 + allowlist/extra-blocklist 검사
  - BukkitScheduler 메인 틱 동기 실행
→ WebSocket Frame (COMMAND_RES)
→ API Service
→ Redis Streams: stream:commands:result
```

- `targetInstance != null`인 명령은 해당 인스턴스 세션을 보유한 단일 API Pod만 전송한다(타 세션으로 오 브로드캐스트 금지).
- Plugin은 DB·Redis에 직접 접근하지 않고 WSS로만 통신한다.

## 8. 출석 보상 이벤트 계약

```text
discord.button.clicked / discord.command.executed (/attend)
→ account_links 실연동 UUID·닉네임 역조회 (미연동 시 거부)
→ Redis Lua 원자 예약 (SISMEMBER/SCARD/SADD, TTL 48h)
→ PostgreSQL attendance_quotas / reward_reservations 저장 (실패 시 트랜잭션 외부에서 Redis SREM 보상 롤백)
→ minecraft.command.request (via WSS)
→ reward.committed | reward.released
→ Ephemeral 결과 응답
```

## 9. 전송 계층 매핑 및 키 네임스페이스

### 9.1 내부 Redis 네임스페이스

- **Redis Streams (영속/신뢰성)**:
  - **`stream:events:all`** (`MAXLEN ~ 50000`, Consumer Group: `worker-group`): 모든 테넌트의 정규 이벤트를 단일 공유 스트림에 적재하고 `EventEnvelope.tenant_id`로 논리 격리한다. KEDA `ScaledObject`는 이 스트림의 **`lagCount: "50"`**을 감시해 워커를 `2 - 6`대로 탄력 확장한다.
  - `stream:events:dlq` (`MAXLEN ~ 10000`): Poison Pill 및 `maxDeliveries` 초과 이벤트 격리.
  - `stream:commands:request` (`MAXLEN ~ 10000`, Consumer Group: `api-ingress-group`): Minecraft 명령 실행 요청.
  - `stream:commands:result` (`MAXLEN ~ 10000`, Consumer Group: `worker-group`): Minecraft 명령 실행 결과.
  - `stream:discord:actions` (`MAXLEN ~ 10000`, Consumer Group: `bot-group`): Discord 메시지·Rich Embed·버튼 패널·역할 부여 요청.
- **Redis Pub/Sub (실시간 전파/유실 허용)**:
  - `pubsub:chat:relay`: MC ↔ Discord 양방향 채팅 릴레이.
  - `pubsub:commands:broadcast`: 다중 API Pod 간 명령 라우팅.
  - `pubsub:discord:delivered`: Discord REST ACK(Rich Embed 색상·제목·필드·`messageId`·`channelName`·실측 `rttMs` 포함) 역전송.
  - `pubsub:workflow:invalidate`: 워크플로우 배포·수정·토글·삭제 시 모든 `workflow-worker` Caffeine 캐시 즉시 무효화.
- **Redis Key / TTL (OOM 방어 `maxmemory 384mb`, `volatile-lru`)**:
  - `presence:instance:{instance_id}`: TTL 60초 하트비트.
  - `quota:{tenant_id}:{date}:players`: 일일 출석 선착순 Set, TTL 48시간.
  - `quota:events:{tenant_id}:{yyyy-MM-dd}`: 무료 티어 일일 이벤트 카운터(상한 5,000건), TTL 26시간.
  - `cooldown:{tenant_id}:{workflow_id}:{actor_id}`: 플레이어별 워크플로우 쿨타임.
  - `ratelimit:*`: Lua 토큰 버킷(테넌트/유저/IP/WSS 프레임 20/s).

### 9.2 외부 WebSocket 프레임 구조

`wss://api.<도메인>/ws/minecraft/v1` (SHA-256 토큰 핸드셰이크, 실패 시 Close `4003`, `maxFrameSize = 256KB`, 테넌트당 **20 frames/s** 레이트 리밋, 일일 **5,000 이벤트** 하드 쿼터).

```json
{
  "op": "EVENT | COMMAND_REQ | COMMAND_RES | DISCORD_DELIVERED | CHAT_RELAY | PING | PONG",
  "trace_id": "trc_01J...",
  "timestamp": 1757318838000,
  "payload": {}
}
```

- `DISCORD_DELIVERED` 페이로드는 `event_id`, `event_type`, `player_name`, `message_id`, `channel_name`, `occurred_at`, `confirmed_at`, `rtt_ms`, `summary`, `embed_title`, `embed_color`, `embed_fields`를 포함해 인게임 3x2 지도 월과 실제 Discord Rich Embed를 1:1 스타일로 동기화한다.

## 10. 이벤트 계약 변경 규칙

- 기존 필드 의미 변경 금지.
- 호환 필드 추가는 `schema_version` 유지 가능.
- 필드 삭제·타입 변경·필수성 변경은 새 버전으로 분리.
- Producer와 Consumer 계약 테스트 필수.
- 변경 이유와 영향은 [`DECISION_LOG.md`](../DECISION_LOG.md)에 기록한다.
