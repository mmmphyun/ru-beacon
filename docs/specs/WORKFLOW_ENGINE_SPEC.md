# Ru-Beacon 워크플로우 엔진 명세서 (v0.2.0 SSOT)

## 문서 역할

`workflow-worker` 내부에서 구동되는 **인메모리 DAG 기반 워크플로우 런타임의 AST 구조, 노드 실행 계약, 다중 워크플로우 실행, 캐시 무효화, 쿨타임 및 변수 치환 엔진 규격**을 정의한다. 웹 스튜디오(`@xyflow/react` + `dagre`)는 이 스키마를 1:1 직렬화/역직렬화한다.

---

## 1. 워크플로우 AST (Abstract Syntax Tree) 스키마

PostgreSQL `workflow_versions.definition` 컬럼(JSONB)에 저장되는 스냅샷 스키마이다.

```json
{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "title": "WorkflowDefinition",
  "type": "object",
  "required": ["version", "trigger", "nodes"],
  "properties": {
    "version": { "type": "integer" },
    "cooldown_seconds": { "type": "integer", "minimum": 0, "default": 0 },
    "variables": {
      "type": "object",
      "additionalProperties": { "type": "string" }
    },
    "trigger": {
      "type": "object",
      "required": ["id", "event_type"],
      "properties": {
        "id": { "type": "string" },
        "event_type": { "type": "string" },
        "filters": {
          "type": "object",
          "additionalProperties": { "type": "string" }
        },
        "next_node_ids": { "type": "array", "items": { "type": "string" } }
      }
    },
    "nodes": {
      "type": "array",
      "items": { "$ref": "#/definitions/WorkflowNode" }
    },
    "ui_layout": {
      "type": "object",
      "additionalProperties": {
        "type": "object",
        "required": ["x", "y"],
        "properties": {
          "x": { "type": "number" },
          "y": { "type": "number" }
        }
      }
    }
  },
  "definitions": {
    "WorkflowNode": {
      "type": "object",
      "required": ["id", "node_type", "next_node_ids"],
      "properties": {
        "id": { "type": "string" },
        "node_type": {
          "type": "string",
          "enum": [
            "CONDITION_BRANCH",
            "DISCORD_SEND_MESSAGE",
            "DISCORD_SEND_EMBED",
            "DISCORD_ADD_ROLE",
            "DISCORD_OPEN_MODAL",
            "MINECRAFT_DISPATCH_COMMAND",
            "ATTENDANCE_RESERVATION"
          ]
        },
        "inputs": { "type": "object" },
        "branches": {
          "type": "object",
          "properties": {
            "on_true": { "type": "array", "items": { "type": "string" } },
            "on_false": { "type": "array", "items": { "type": "string" } }
          }
        },
        "continue_on_error": { "type": "boolean", "default": false },
        "next_node_ids": { "type": "array", "items": { "type": "string" } }
      }
    }
  }
}
```

- `trigger.filters`: 특정 버튼/모달(`custom_id`) 또는 명령어(`command`)만 선택 매칭한다.
- `ui_layout`: `@xyflow/react` 캔버스의 노드 좌표 `{ x, y }`를 보존하며 워커 실행에는 영향을 주지 않는다.
- `cooldown_seconds`: 플레이어·워크플로우 단위 재실행 억제 시간(초). 체험 서버 등 도배 방어에 사용한다.

---

## 2. 노드 실행 계약 (Kotlin Interface)

```kotlin
package com.rubeacon.worker.engine

import kotlinx.serialization.json.JsonElement

data class WorkflowContext(
    val tenantId: String,
    val correlationId: String,
    val initialEvent: EventEnvelope,
    val variables: Map<String, Any?> = emptyMap()
)

sealed interface NodeResult {
    data class Success(
        val outputVariables: Map<String, Any?> = emptyMap(),
        val branch: String? = null
    ) : NodeResult

    data class Failure(
        val reason: String,
        val errorCode: String
    ) : NodeResult
}

interface NodeExecutor {
    val supportedNodeType: String
    suspend fun execute(context: WorkflowContext, inputs: Map<String, JsonElement>): NodeResult
}
```

### 2.1 표준 `NodeExecutor` 7종

| `node_type` | 주요 동작 | 핵심 제약 |
| :--- | :--- | :--- |
| `CONDITION_BRANCH` | `left`/`field` 와 `right`/`expected_value` 비교 후 `on_true`/`on_false` 분기 | `EQUALS`, `NOT_EQUALS`, `GT`, `GTE`, `LT`, `LTE`, `CONTAINS` |
| `DISCORD_SEND_MESSAGE` | `stream:discord:actions`에 평문 메시지 발행 | ACK 메타데이터(`event_id`, `event_type`, `player_name`, `occurred_at`, `node_id`) 필수 포함 |
| `DISCORD_SEND_EMBED` | Rich Embed(제목·설명·색상·필드) 및 버튼 컴포넌트 패널 발행 | `embed_*` 스타일 메타를 ACK까지 전달해 인게임 3x2 지도와 1:1 동기화 |
| `DISCORD_ADD_ROLE` | 지정 Discord 역할 부여 요청 발행 | Bot 최소 권한 범위 검증 |
| `DISCORD_OPEN_MODAL` | 버튼 클릭 인터랙션과 연결된 모달 팝업 정의 연계 | `discord_panels` 스키마 참조 |
| `MINECRAFT_DISPATCH_COMMAND` | `stream:commands:request`에 명령 요청 발행 | 플러그인 로컬 위험 명령어 하드 차단 이중 방어 |
| `ATTENDANCE_RESERVATION` | `RESERVE` / `COMMIT` / `RELEASE` 선착순 보상 원자 제어 | `account_links` 실제 UUID 조회 필수, DB 트랜잭션 외부에서 Redis `SREM` 롤백 |

---

## 3. 다중 워크플로우 조회 · 캐시 무효화 · DAG 디스패처

### 3.1 다중 워크플로우 매칭 및 즉시 무효화 (`CachedWorkflowLookup`)

- 동일 `(tenant_id, event_type)`에 대해 **활성 워크플로우 목록(`List<WorkflowDefinition>`)**을 반환한다. (기존 첫 1건만 실행하던 결함을 제거한다.)
- `trigger.filters`가 존재하는 경우 이벤트 `payload`와 모든 필터가 일치하는 워크플로우만 실행한다.
- 워커는 `pubsub:workflow:invalidate` 채널을 구독해 워크플로우 배포·수정·토글·삭제 시 로컬 Caffeine 캐시를 즉시 무효화한다.

### 3.2 DAG 병렬 실행 · 합류 배리어 · 쿨타임 (`DagWorkflowDispatcher`)

1. **사전 사이클 검증**: 실행 전 및 배포 시 `TarjanCycleDetector`로 순환 참조(Cycle)를 탐지한다. 발견 시 HTTP 400 및 `WORKFLOW_CYCLE_DETECTED`를 반환한다.
2. **쿨타임 가드**: `cooldown_seconds > 0`이면 Redis `SET cooldown:{tenant_id}:{workflow_id}:{actor_id} 1 NX EX {cooldown_seconds}` 실패 시 실행을 건너뛴다.
3. **진입 차수 배리어(`inDegreeMap`)**: `trigger.next_node_ids` 또는 노드의 `next_node_ids` 크기가 2 이상이면 `coroutineScope` + `async`/`awaitAll`로 병렬 실행하고, 다이아몬드 합류 노드는 정확히 1회만 실행한다.
4. **가지치기(`prune`)**: `CONDITION_BRANCH`가 선택하지 않은 분기의 하위 노드 진입 차수를 감쇄해 불필요 실행을 차단한다.
5. **오류 격리 및 감사 로그**: `CancellationException`은 반드시 재전파한다. 노드 실패 시 `continue_on_error=false`이면 해당 분기만 중단하고 `PARTIAL_FAILURE` 또는 `FAILURE`로 종단 1회 `audit_logs`에 기록한다.
6. **아웃바운드 멱등키**: `DiscordActionConsumer`는 `idemp:discord:action:{correlation_id}:{node_id}`를 사용해 동일 워크플로우 내 다중 메시지 노드가 서로 차단되지 않도록 보장한다.

---

## 4. 무료 티어 실행 제한

- 테넌트당 활성 워크플로우 최대 **10개** (배포/활성화 API에서 검증).
- 테넌트당 일일 이벤트 최대 **5,000건** (API Ingress에서 선차단).
- 워크플로우당 최대 노드 수 200개 (`parseWorkflowJson`).

---

## 5. 변수 치환(Variable Resolution) 엔진

- **정규식**: `\{([a-zA-Z0-9_]+)\}`
- **개행 정제**: 치환 값의 `\r`, `\n`을 제거해 명령어·로그 인젝션을 방지한다.
- **미선언 변수 차단**: 배포 시 `validateTemplate()`으로 미정의 변수가 발견되면 오류를 반환한다.

### 5.1 기본 예약 변수

| 변수명 | 출처 / 설명 |
| :--- | :--- |
| `{User_Nickname}` | Minecraft 닉네임 (Discord 이벤트 시 `account_links` 역조회) |
| `{Minecraft_UUID}` | Minecraft UUID (Discord 이벤트 시 `account_links` 역조회) |
| `{Discord_User}` | Discord 멘션(`<@{Discord_User_ID}>`) |
| `{Discord_User_ID}` | Discord 사용자 Snowflake ID |
| `{Server_Name}` | Minecraft 네트워크/테넌트 이름 |
| `{Current_Time}` | UTC ISO-8601 시각 |
| `{Level}` | 레벨업 이벤트 현재 레벨(`newLevel`) |
| `{Advancement}` | 발전과제 식별자(`advancementId`) |
| `{Block_Type}` | 채굴한 블록 종류(`blockType`) |
| `{Entity_Type}` / `{Entity_Name}` | 처치한 몹 타입 및 표시명 |
| `{World}` | 이벤트 발생 월드명 |
| `{Death_Cause}` | 플레이어 사망 원인 |
| `{Custom_ID}` | Discord 버튼/모달 식별자(`custom_id`) |
| `{Command}` | 실행된 슬래시 명령어명 |
| `{Modal_*}` | 모달 제출 `inputs` 맵의 사용자 입력 필드 (예: `{Modal_nickname}`) |
