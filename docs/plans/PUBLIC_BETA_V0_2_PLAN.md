# Ru-Beacon 공개 베타(v0.2.0) 마스터 설계·실행 계획서

> **상태**: CONFIRMED (2026-12-21 확정, Phase 0 문서 정비 완료)
> **역할**: 새 세션에서 Phase 1 - Phase 5를 추가 인터뷰 없이 순차 구현하기 위한 단일 진실 공급원(SSOT) 실행 명세서.
> **연계 ADR**: [`docs/DECISION_LOG.md`](../DECISION_LOG.md) `DEC-081` - `DEC-088`
> **커밋 규격**: [`.githooks/pre-commit`](../../.githooks/pre-commit) — 단일 서브모듈, 소스 파일 최대 8개, 순수 소스 추가 최대 500줄(테스트·삭제 제외), 변경 모듈 자동 테스트.

---

## 1. 5대 축 10대 확정 의사결정 요약

| 축 | 항목 | 확정 내용 |
| :--- | :--- | :--- |
| **1축 · 기능 컷** | v0.2.0 포함 (8종) | MC→Discord(레벨업·발전과제·채굴·처치·접속/퇴장·사망 → Rich Embed·메시지·역할 부여), Discord→MC(패널 게시·버튼·모달 → MC 명령·보상·선착순 출석 + Ephemeral 응답), 원클릭 스타터 팩, n8n형 노드 그래프 스튜디오, 양방향 채팅 릴레이, `/verify` 양방향 계정 연동, 채널·역할 드롭다운 및 최소 권한 봇 초대, **관리자 2FA Monitor 모드(알림·감사 로그만)**. |
| **1축 · 기능 컷** | v0.3 이연 | 관리자 2FA `Enforce` 차단 모드, 원격 콘솔(`/console`), 자연어 AI 워크플로우 생성기 바(대시보드에서 제거), Velocity 프록시 어댑터. |
| **1축 · 조립 UX** | 워크플로우 편집기 | n8n형 노드 그래프 캔버스(`@xyflow/react` + `dagre`) + 원클릭 스타터 팩 + 우측 인스펙터(Bot REST 기반 채널·역할 드롭다운, 변수 칩 클릭 삽입, 실시간 Discord Embed/Button/Modal 미리보기, 원클릭 채널 패널 게시). 모바일은 목록 조회·ON/OFF 토글 전용. |
| **1축 · 플러그인** | 호환성·보안 | `:common`·`:minecraft-plugin` 바이트코드 **Java 17**, `api-version: '1.20'`, Zero-NMS 표준 Paper/Adventure API 단일 JAR (**Paper 1.20.1 - 1.21.x - 26.x** 호환 + Paper 26.x Java 25 실서버 부팅 스모크 검증 필수). 로컬 위험 명령어 불변 하드 차단 + `config.yml` allowlist/extra-blocklist. |
| **2축 · 랜딩** | 페이지 전면 개편 | `stepsound.app` 스타일 4단 구조: `BeaconStage` 강제 인트로 및 구버전 허위 스펙 전면 제거 → 즉시 Hero + **단일 Primary CTA(`Discord로 3분 무료 연결`, `/app`)** → 가입 전 인터랙티브 Before/After 웹 데모(내부에 보조 체험 서버 주소 복사 + 체험 디스코드 링크) → 안전성·신뢰 FAQ → 하단 단일 CTA. |
| **3축 · 체험 서버** | 호스팅·방어·지도 | **외부 저가 VPS 독립 운영**(OCI 2-Node K3s와 CPU·IP 100% 물리 격리, 실제 WAN → `wss://api.<도메인>/ws/minecraft/v1` 실증). Git 평문 토큰 제거(`config.yml.example` + 환경변수). 공용 채널 **3단 도배 방어**(조건 필터·플레이어당 5초 쿨타임·봇 채널 5초 4건 스로틀링 및 429 `Retry-After` 백오프). **3x2 월 `wall-state.yml` 영속 복원** 및 Rich Embed 메타 1:1 스타일 동기화. |
| **4축 · 도메인·CD** | 라우팅·TLS·배포 | **Same-Origin Ingress**(`https://<도메인>/`·`/app` → `web-dashboard`, `https://<도메인>/api/v1/*` → `api-service`, `wss://api.<도메인>/ws/minecraft/v1` → `api-service`). **Cloudflare `Full (Strict)` + Origin CA 15년 와일드카드 TLS Secret** + OCI Security List 80/443 Cloudflare CIDR 제한 및 22/6443 관리자 IP 제한. `cd.yml` `production` 승인 후 불변 태그(`vX.Y.Z`) `helm upgrade --install --atomic --timeout 5m`. |
| **4축 · 확장·쿼터** | 다중화·KEDA·쿼터 | `api-service` `replicaCount: 2`(Node 1/2 Anti-Affinity) + `SessionRegistry` Pub/Sub 자동 재연결 + HMAC 서명 세션 쿠키(`SESSION_SECRET`) + OAuth 길드 캐시 영구 403 수정 + Redis `maxmemory 384mb`(`volatile-lru`). **공유 스트림 `stream:events:all` 통합**(`MAXLEN ~ 50000`) + KEDA `lagCount: "50"` 교정 + `CachedWorkflowLookup` 다중 실행 및 Pub/Sub 즉시 무효화. **무료 티어 하드 쿼터**: 인스턴스 2대 · 활성 워크플로우 10개 · 일일 이벤트 5,000건 · WSS 20/s · 채널 5초 4건. |
| **4축 · 관측·퍼널** | 장애·퍼널·피드백 | **Grafana Cloud 무료 티어**(K3s 경량 `Grafana Alloy` Remote Write + OCI 전체 장애 시 생존하는 외부 Discord Alert) + **자체 PostgreSQL `funnel_events`**(6단계, `/admin` 집계) + 대시보드 원클릭 피드백 모달(→ Discord `#베타-피드백` 웹후크). |
| **5축 · 문서 SSOT** | 문서 통폐합 | 핵심 SSOT 6종(`PRODUCT_REQUIREMENTS`, `EVENT_CONTRACTS`, `WORKFLOW_ENGINE_SPEC`, `COPYWRITING`, `deploy/demo-server/README`, `DECISION_LOG`) 현행화. 구 계획서 2종(`ALPHA_DEPLOYMENT_PLAN`, `BETA_READINESS_PLAN`) 상단 `SUPERSEDED` 아카이브. `BENCHMARK_REPORT.md`는 2026-11-26 원천 보존(Phase 5 재실측 후 Before/After 추가). |

---

## 2. 코드 전수 감사에서 확정된 1순위 결함 10건 (Phase 매핑)

| # | 결함 요약 | 근거 위치 | 해결 Phase |
| :---: | :--- | :--- | :---: |
| 1 | 웹-API 통신 단절 (`NEXT_PUBLIC_API_URL` 빌드타임 누락, CORS·쿠키 `domain` 부재) | `web-dashboard/Dockerfile`, `web-dashboard/src/lib/api.ts`, `api-service/src/main/kotlin/com/rubeacon/api/Application.kt`, `deploy/helm/ru-beacon/values-oci.yaml` | Phase 4, 5 |
| 2 | 무서명 평문 세션 쿠키 위조 가능 및 OAuth 길드 캐시 15분 만료 후 영구 403 | `api-service/src/main/kotlin/com/rubeacon/api/Application.kt:133-141`, `DiscordOAuthService.kt:38,116-197`, `AuthRoute.kt` | Phase 1 |
| 3 | 테넌트 온보딩 덮어쓰기 탈취 취약점 및 `/accounts/link/verify` 인증 가드 부재 | `api-service/src/main/kotlin/com/rubeacon/api/routes/TenantRoute.kt:84-111`, `AccountLinkRoute.kt:106-138` | Phase 1 |
| 4 | Discord→Worker 스트림 키 불일치 (`guildId` vs `tenants.id`) | `bot-service/src/main/kotlin/com/rubeacon/bot/RuBeaconBot.kt:105,169,214`, `workflow-worker/src/main/kotlin/com/rubeacon/worker/WorkerMain.kt:128-139` | Phase 2 |
| 5 | KEDA 스케일아웃 불능 (`stream:events:default` + `pendingEntriesCount` 고정) | `deploy/helm/ru-beacon/templates/scaledobject-worker.yaml:18-24`, `WorkerMain.kt:128-139` | Phase 2, 5 |
| 6 | 온보딩 생성 `config.yml` 포맷·경로 불일치 및 `lib/api.ts` 9개 함수의 프로덕션 가짜 성공 폴백 | `web-dashboard/src/components/onboarding/OnboardingView.tsx:60-63,152-161`, `web-dashboard/src/lib/api.ts:242-492` | Phase 4 |
| 7 | 출석 중복 방어 무력화(`account_links` 미조회로 랜덤 UUID 생성) 및 `/verify` 미연결 | `workflow-worker/src/main/kotlin/com/rubeacon/worker/engine/NodeExecutors.kt:219-222`, `RuBeaconBot.kt:114-133` | Phase 2 |
| 8 | Discord Rich Embed·버튼 패널·모달 팝업·역할 부여·ACK 메타데이터·429 백오프 부재 | `bot-service/src/main/kotlin/com/rubeacon/bot/consumer/DiscordActionConsumer.kt:126-207`, `NodeExecutors.kt:152-158` | Phase 2 |
| 9 | `CachedWorkflowLookup` 단일 워크플로우 실행(`.firstOrNull()`) 및 캐시 무효화 부재, DB 트랜잭션 내 Redis 호출 | `workflow-worker/src/main/kotlin/com/rubeacon/worker/CachedWorkflowLookup.kt:41-54`, `NodeExecutors.kt:321,488`, `InstanceAuthService.kt:66-83` | Phase 1, 2 |
| 10 | `SessionRegistry` Pub/Sub 재연결 루프 부재, 플러그인 명령어 무검증 실행, 3x2 월 비영속화, 랜딩 구버전 허위 스펙 | `SessionRegistry.kt:118-179`, `RuBeaconPlugin.kt:138-160,253-275`, `landing-copy.ts`, `page.tsx` | Phase 1, 3, 4 |

---

## 3. Phase 1 - Phase 5 상세 실행 체크리스트

### Phase 1: 보안 · 인증 · 공유 스트림 계약 · 다중화 API 기반

- [x] **1.1 `:common` 모듈 (`jvmTarget = 17` 및 v0.2.0 계약 확장)**
  - `common/build.gradle.kts`: Kotlin/Java 바이트코드 타겟 17로 하향.
  - `RedisNamespaces.kt`: `STREAM_EVENTS_ALL = "stream:events:all"`, `PUBSUB_WORKFLOW_INVALIDATE = "pubsub:workflow:invalidate"`, `PUBSUB_CHAT_RELAY = "pubsub:chat:relay"`, `GROUP_WORKER = "worker-group"`.
  - `WebSocketFrame.kt`: `Opcode.CHAT_RELAY` 추가, `DiscordDeliveredPayload`에 Rich Embed 스타일 메타(`embedTitle`, `embedColor`, `embedFields`, `channelName`, `rttMs`, `messageId`) 확장.
  - 테스트: `common/src/test/...` 직렬화 및 호환성 검증.

- [x] **1.2 `api-service` 세션 보안 · 헬스 · OAuth 영구 403 수정**
  - `Application.kt`: `AutoHeadResponse` 설치(`HEAD /healthz` 200), `RU_BEACON_SESSION` 쿠키 `SessionTransportTransformerMessageAuthentication(SESSION_SECRET)` HMAC 서명 강제.
  - `DiscordOAuthService.kt`: OAuth Access Token 암호화 보관(또는 Bot REST 기반 길드·역할 조회)으로 15분 캐시 만료 영구 403 제거 및 `hasAdminRole` 정상화.
  - `TenantRoute.kt`: `POST /api/v1/tenants/onboarding` 기존 `tenantId` 소유권 검증 추가(탈취 차단).
  - `AccountLinkRoute.kt`: `POST /api/v1/accounts/link/verify` 인증 가드 및 속도 제한 적용.
  - `InstanceAuthService.kt`: `reapStaleInstances` 트랜잭션 순도 교정(Redis `exists` 조회를 DB 트랜잭션 외부로 분리).
  - 테스트: `TenantAuthAndRbacTest`, `AccountLinkRoutesTest`, `MetricsAndHealthRoutesTest`.

- [x] **1.3 `api-service` 다중 파드 세션 안전성 · 공유 스트림 · 무료 티어 쿼터**
  - `SessionRegistry.kt`: `jedis.subscribe` 자동 재연결 루프(지수 백오프) 추가, `targetInstance != null`일 때 타 세션으로 오 브로드캐스트하는 `else` 버그 수정.
  - `RedisCommandConsumer.kt`: 로컬 세션 직송 경로에 `tenantId` 일치 검증 추가.
  - `MinecraftWebSocketRoute.kt`: `stream:events:all` 발행(`MAXLEN ~ 50000`), `Opcode.CHAT_RELAY` 양방향 브릿지, WSS 프레임 레이트 리밋(20/s) + 테넌트 일일 5,000 이벤트 하드 쿼터(Redis `INCR` + 자정 TTL).
  - `TokenBucketRateLimiter.kt`: Redis 예외 시 Fail-Open 정책과 코드 구현 일치화(`DEC-079`).
  - 테스트: `DistributedSessionAndCommandRoutingIntegrationTest`, `WebSocketIngressAndRedisIntegrationTest`, `RateLimitingIntegrationTest`.

- [x] **1.4 `api-service` DB V3 마이그레이션 · 워크플로우 CRUD · 패널/퍼널/피드백 API**
  - `V3__beta_funnel_chat_and_panel.sql` (`api-service` 및 `workflow-worker` 양쪽 동기화 — 누락된 `V2` 포함): `funnel_events`, `chat_relay_configs`, `discord_panels` 테이블 생성.
  - `WorkflowRoute.kt`: `PUT /api/v1/workflows/{id}`, `PATCH /api/v1/workflows/{id}/toggle`, `DELETE /api/v1/workflows/{id}` 추가, 활성 워크플로우 **10개** 쿼터 검증, `TenantRoute` 인스턴스 **2대** 쿼터 검증, 배포·수정·토글·삭제 시 `pubsub:workflow:invalidate` 발행.
  - 신규 라우트: Discord 채널/역할 목록 조회(Bot REST 캐시), `POST /api/v1/panels/publish`(패널 DB 저장 + `stream:discord:actions` 게시), `POST /api/v1/telemetry/funnel`(6단계 비식별 기록) & `/admin` 집계, `POST /api/v1/feedback`(Discord `#베타-피드백` 웹후크 전달), `GET/PUT /api/v1/tenants/{id}/chat-relay`.
  - Micrometer: HikariCP 메트릭(`dataSource.metricRegistry`) 및 커스텀 카운터(429, DLQ, WSS 활성 세션, 일일 쿼터 차단) 바인딩.
  - 테스트: `WorkflowRoutesTest`, `FlywayMigrationAndRepositoryTest`, 신규 라우트 통합 테스트.

---

### Phase 2: 양방향 워크플로우 엔진 · 봇 · 3단 도배 방어 완성

- [x] **2.1 `workflow-worker` 단일 스트림 소비 · 다중 워크플로우 실행 · 즉시 캐시 무효화**
  - `WorkerMain.kt`: `stream:events:all` 단일 스트림 소비로 전환(매 2초 `SELECT * FROM tenants` DB 폴링 제거).
  - `CachedWorkflowLookup.kt`: 반환 타입을 `List<WorkflowDefinition>`으로 변경(동일 이벤트에 활성 워크플로우 전부 실행), `trigger.filters`(`custom_id` 등) 매칭 지원, `pubsub:workflow:invalidate` 구독으로 즉시 무효화.
  - `RedisStreamsConsumer.kt`: `stream:events:all` 기반 XREADGROUP/XAUTOCLAIM 및 DLQ 격리 유지.
  - 테스트: `CachedWorkflowLookupTest`, `RedisStreamsConsumerTest`.

- [x] **2.2 `workflow-worker` 신규 노드 · 변수 · 쿨타임 · 트랜잭션 순도**
  - `VariableResolver.kt`: 예약 변수 확장(`Block_Type`, `Entity_Type`, `Entity_Name`, `World`, `Death_Cause`, `Modal_*`) 및 Discord 이벤트 수신 시 `account_links` 기반 `User_Nickname`/`Minecraft_UUID` 자동 역조회.
  - `NodeExecutors.kt`:
    - `DISCORD_SEND_EMBED`(색상·제목·설명·필드·버튼 목록 + ACK 메타데이터 완전 전달: `instance_id`, `event_id`, `event_type`, `player_name`, `occurred_at`, `channel_name`, `embed_*`, `node_id`).
    - `DISCORD_ADD_ROLE`(역할 부여 액션 발행).
    - `DISCORD_OPEN_MODAL`(버튼 클릭 응답용 모달 메타 전달).
    - `AttendanceReservationExecutor`: `account_links` 실제 UUID 조회로 랜덤 UUID 결함 제거 + DB 트랜잭션 외부로 Redis 보상 롤백 이동(트랜잭션 순도 준수).
  - `DagWorkflowDispatcher.kt`: `cooldown_seconds` 설정 시 Redis `SET NX EX` 기반 플레이어/워크플로우 쿨타임 가드 적용.
  - 테스트: `VariableResolverTest`, `DagWorkflowDispatcherTest`, `AttendanceConcurrencyIntegrationTest`, `WorkflowTemplateIntegrationTest`.

- [x] **2.3 `bot-service` 길드-테넌트 매핑 · Rich Embed · 버튼/모달 · 역할 · 채팅 · 2FA Monitor · 429 방어**
  - `guildId → tenantId` 해석기(Redis 캐시 + DB/API 조회) 추가 후 `stream:events:all` 발행.
  - `DiscordActionConsumer.kt`:
    - 멱등키 `$correlationId:$nodeId` 교정(동일 워크플로우 다중 메시지 드롭 버그 수정).
    - Rich Embed 발송, 버튼 컴포넌트 포함 패널 게시, 역할 부여(`addRoleToMember`) 구현.
    - 채널당 **5초 4건** 앱 레벨 스로틀링/요약 병합 및 Discord 429 `Retry-After` 지수 백오프 재시도(일시 오류의 Poison Pill 즉시 XACK 폐기 제거).
    - `pubsub:discord:delivered` ACK에 Embed 색상·제목·필드·실측 RTT·메시지 ID 포함.
  - `RuBeaconBot.kt`: 버튼 클릭 시 연결된 `discord_panels` 모달 정의 팝업 응답, `/verify` 실제 `AccountLinkService` API 호출 연동, `MessageCreateEvent` 양방향 채팅 릴레이(`pubsub:chat:relay`, 봇/자체 메시지 루프 차단 및 `@everyone`/`@here` 이스케이프), 관리자 2FA `Monitor` 모드 알림 발송(차단 없음), 경량 `/metrics` Micrometer HTTP 엔드포인트 노출.
  - 테스트: `DiscordActionConsumerTest`, `DiscordEventNormalizerTest`, `DiscordEventPublisherTest`.

---

### Phase 3: 마인크래프트 플러그인(Java 17 단일 JAR) · 3x2 월 · 외부 VPS 번들

- [x] **3.1 `minecraft-plugin` 호환성 · 로컬 보안 가드 · 이벤트 확장**
  - `minecraft-plugin/build.gradle.kts`: 바이트코드 타겟 Java 17 (`api-version: '1.20'` 유지, Zero-NMS 표준 Paper/Adventure API만 사용).
  - `RuBeaconPlugin.kt`: 로컬 불변 위험 명령어 하드 차단(`op`, `deop`, `stop`, `restart`, `reload`, `ban-ip`, `pardon-ip`, `whitelist off`, `execute` 등) + `config.yml` 로컬 allowlist/extra-blocklist, `/rubeacon reload`, `/rubeacon verify <code>` 추가.
  - `MinecraftEventListener.kt`: `AsyncChatEvent`(양방향 채팅), `PlayerJoinEvent`(2FA Monitor 트리거), `PlayerQuitEvent`, `PlayerDeathEvent` 추가 + 인바운드 `CHAT_RELAY`를 Adventure `Component`로 브로드캐스트.
  - 테스트: `RuBeaconPluginTest`, `RuBeaconWebSocketClientTest`.

- [x] **3.2 `minecraft-plugin` 3x2 월 영속 복원 · Embed 1:1 스타일 동기화**
  - `DiscordStatusMapRenderer.kt`: Rich Embed 좌측 색상 바·제목·필드·메시지 ID·실측 RTT 1:1 렌더링, 타일 크기별 독립 캐시 맵(스래싱 제거), 동일 월드·근접 플레이어 대상 `sendMap` 범위 최적화.
  - `RuBeaconPlugin.kt`: `/rubeacon wall` 배치 정보를 `wall-state.yml`에 저장하고 `onEnable()` 시 기존 `GlowItemFrame` 지도 렌더러를 자동 재바인딩.
  - 테스트: `DiscordStatusMapRendererTest`.

- [x] **3.3 `deploy/demo-server` 외부 VPS 번들 하드닝 & Paper 26.x 스모크 검증**
  - Git에 커밋된 평문 토큰 제거(`config.yml.example` + 환경변수 치환 스크립트).
  - 최신 Paper + ViaVersion/ViaBackwards 셋업, `systemd`/Docker Compose 자동 재시작 및 GitHub Releases 최신 `ru-beacon-plugin.jar` 자동 갱신 스크립트.
  - **스모크 검증**: 동일 단일 JAR를 **Paper 26.x(Java 25)** 및 **Paper 1.20.4/1.21.x(Java 21)** 양쪽에서 부팅·WSS 핸드셰이크·`COMMAND_REQ` 차단/실행·`CHAT_RELAY` 평문 브로드캐스트·`DISCORD_DELIVERED`·`reload`/`stop` 스모크 검증 완료(실플레이어 `AsyncChatEvent`·`/rubeacon wall` 실측은 Phase 5 외부 VPS 배포 항목에서 수행).

---

### Phase 4: 웹 대시보드 전면 개편 (`stepsound.app` 랜딩 + n8n 노드 그래프 + 퍼널·피드백)

- [x] **4.1 API 클라이언트 · 최소 권한 온보딩 결함 수정**
  - `web-dashboard/src/lib/api.ts`: Same-Origin 상대 경로(`API_BASE = ""`, 로컬 개발은 `next.config` `rewrites` 프록시) 전환, 9개 함수의 프로덕션 Mock Fallback 전면 차단.
  - `web-dashboard/src/components/onboarding/OnboardingView.tsx`: 최소 권한 봇 초대 URL(Administrator 권한 제거), Step 2-3에 실제 `config.tenantId` 바인딩, 플러그인 일치 평탄 `plugins/RuBeaconPlugin/config.yml` 생성, 채널·역할 드롭다운 연동.
  - 테스트: `api-mock.test.ts`, `OnboardingView.test.tsx`.

- [x] **4.2 n8n형 노드 그래프 스튜디오 (`@xyflow/react` + `dagre`)**
  - 의존성 추가: `@xyflow/react`, `@dagrejs/dagre` (기존 고장난 자연어 AI 생성기 바·`api/agent/generate` 제거).
  - 커스텀 노드 5종: `Trigger`, `Condition`, `Discord Action(Embed/Message/Role/Modal)`, `Minecraft Command`, `Attendance Quota`.
  - 양방향 AST 직렬화(`ui_layout`, `cooldown_seconds`, `trigger.filters`) + `isValidConnection` 및 고아 노드 실시간 검증.
  - 원클릭 스타터 템플릿 팩 4종 + 우측 인스펙터(채널·역할 드롭다운, 변수 칩 클릭 삽입, 실시간 Discord Embed/Button/Modal 미리보기, `[지정 채널에 버튼 패널 게시]`).
  - `WorkflowList.tsx`: 수정·활성/비활성 토글·삭제 + 채팅 릴레이·2FA Monitor 설정 탭.
  - 모바일 뷰: 캔버스 편집 대신 규칙 목록 조회·ON/OFF 토글 전용.
  - 테스트: `workflow-generator.test.ts`, 신규 노드 그래프·직렬화 테스트.

- [x] **4.3 `stepsound.app` 스타일 랜딩 전면 개편 + 퍼널·피드백**
  - `web-dashboard/src/content/landing-copy.ts` & `src/app/page.tsx`: `BeaconStage` 강제 인트로·구버전 허위 스펙 전면 삭제, 4단 구조(Hero 단일 CTA `Discord로 3분 무료 연결` → 가입 전 Before/After 인터랙티브 웹 데모 + 보조 체험 서버 카드 → 안전성 FAQ → 하단 단일 CTA).
  - 퍼널 6단계 비식별 계측 호출(`POST /api/v1/telemetry/funnel`) + `/admin` 퍼널 집계 뷰(기존 `Loki PIPELINE_STANDBY` 플레이스홀더 정리).
  - 대시보드 우하단 원클릭 피드백 모달(`POST /api/v1/feedback`).
  - 테스트: `landing.test.tsx`, `InteractiveSimulator.test.tsx`, `TenantConsolePage.test.tsx`.

---

### Phase 4.5: Pre-Phase 5 보안 · 확장성 · 부하 하드닝 (전수 감사 26건 반영)

> 2026-12-30 Pre-Phase 5 독립 감사 결과(총 26건: Critical 6 / High 11 / Medium 6 / Low 3; `[M-01]`은 P1/P2 2단계로 분할 표기)를 배포 전 게이트로 승격.

- [x] **4.5.1 P0: 배포 전 필수 차단 (Release Blockers)**
  - `[C-01]` `workflow-worker` `NodeExecutors.kt` 테스트용 싱글톤 인메모리 리스트(`dispatchedCommands`, `sentMessages`, `sentEmbeds`, `roleActions`) 영구 누적 및 병렬 `ArrayList` 손상 제거.
  - `[C-02]` `WorkflowRoute`/`TenantRoute`/`DiscordActionConsumer` 길드-채널 소유권 이중 검증(Cross-Guild 채널 하이재킹 차단).
  - `[C-03]` `workflow-worker` `runWorkerFlyway` 및 중복 마이그레이션(V1-V3) 제거(V4 적용 DB 부팅 크래시 해소).
  - `[C-04]` Helm `deployment-api.yaml`/`deployment-bot.yaml`/`secret.yaml` 필수 시크릿 매핑 + `scaledobject-worker.yaml`(`stream:events:all`) + `ingress.yaml` `webHost` `/api/v1` 라우팅 추가.
  - `[C-05]` OCI Security List `22`/`6443` 운영자 IP 제한, `80`/`443` Cloudflare CIDR 한정 및 Traefik `ipWhiteList` `ipStrategy.depth: 1` 제거.
  - `[C-06]` `minecraft-plugin` 이벤트 구독 필터링(`BlockBreakEvent`/`EntityDeathEvent` 무조건 발행 중단) 및 `Opcode.PING`/`COMMAND_RES` 레이트리밋 버킷 분리.
  - `[H-01]` `api-service` `/metrics` 내부 전용 포트 분리 또는 Ingress 외부 403/404 차단.
  - `[H-02]` 전역 HTTP 요청 바이트 상한 인터셉터(128KB, 피드백 멀티파트 별도 예외) 및 인증 선검증.
  - `[H-03]` `POST /api/v1/accounts/link/request` 길드 소속 검증, 닉네임 정규식, 유저별 레이트리밋 적용.
  - `[H-04]` 3개 서비스 `REDIS_PASSWORD` 지원 및 OCI Redis `--requirepass`/`--appendonly yes`/`--maxmemory 384mb`/PVC 적용, 평문 시크릿 플레이스홀더 제거.
  - `[H-06]` `MINECRAFT_DISPATCH_COMMAND` 변수 치환 인자 인젝션(`@a`/`@e` 셀렉터·공백 주입) 차단.

- [x] **4.5.2 P1: 베타 초기 안정화 (DB·동시성·운영 내구성)**
  - `[H-05]` `ChatRelayBridge` 채널 메시지 병합 스로틀링(`ChannelThrottleBuffer`) 및 429 `Retry-After` 백오프 적용.
  - `[H-07]` `api-service` `TokenBucketRateLimiter` 및 전 라우트 `transaction {}`의 `Dispatchers.IO` 비동기 격리.
  - `[H-08]` `refresh-guilds` Redis 전체 `SCAN` 제거(Hash O(1) 무효화) 및 `/auth/me` Discord REST N+1 해소.
  - `[H-09]` **V5 마이그레이션 + 보존 정책**: 미사용 GIN 인덱스 2종(`idx_audit_logs_details_gin`, `idx_workflow_versions_definition_gin`) 삭제, 누락 인덱스 3종(`audit_logs(created_at DESC)`, `funnel_events(created_at DESC)`, `minecraft_instances(status) WHERE status='ONLINE'`) 추가, `audit_logs`/`funnel_events`/`beta_feedback` 30-90일 보존 정리 CronJob, `reapStaleInstances` `mget` 배치+분산 락, `WorkflowRoute` `MAX(version)` SQL 집계 및 버전/패널 상한 강제.
  - `[H-10]` `bot-service` 인터랙션(슬래시/버튼/모달) 유저 쿨다운 및 공통 일일 이벤트 쿼터 차감.
  - `[H-11]` `DiscordActionConsumer`/`RedisStreamsConsumer` `Semaphore` 기반 제한 병렬화(Head-of-Line 해소).
  - `[M-01a]` HikariCP 풀 예산 vs PostgreSQL `max_connections` 정합화(`api=6, worker=5, bot=2` 또는 PG 상향).
  - `[M-05]` `bot-service` K8s 프로브 추가, `values-oci.yaml` 불변 태그 고정, `pdb.yaml` 데드락(`replicaCount=1`+`minAvailable=1`) 해소.
  - `[M-06]` `web-dashboard` CSP `default-src`/`script-src` 보강 및 어드민 2차 인증 `HttpOnly` 세션화.
  - `[L-03]` `Application.kt` `isProduction` 시 `ENABLE_SIMULATION` 강제 `false` 고정.

- [x] **4.5.3 P2: 대형 서버 확장 (동시접속 100-500+)**
  - `[M-01b]` `AuditLogger` 비동기 배치 버퍼(`batchInsert`) 및 `audit_logs` 시계열 월별 파티셔닝(`DROP PARTITION`).
  - `[M-02]` `AccountLinkService` `tenants FOR UPDATE` -> 유저 단위 `pg_advisory_xact_lock` 전환.
  - `[M-03]` `AttendanceReservationExecutor` 만료 예약(`RESERVED`) 회수 잡 및 `ZoneOffset.UTC` 일관화.
  - `[M-04]` `minecraft-plugin` 지도(Map) AWT 렌더링 비동기 오프로딩 및 바인딩 거리/개수 상한.
  - `[L-01]` `AuditLogRoute.kt` IPv6 마스킹 로직 수정.
  - `[L-02]` `DiscordActionConsumer` DLQ 원본 페이로드 보존 및 `DagWorkflowDispatcher` Tarjan 캐시 시점 1회 검증화.

---

### Phase 5: OCI 실운영 전환 · Grafana Cloud Alloy · CD 자동화 · 재실측 검증

- [ ] **5.1 Helm & Terraform 하드닝**
  - `deploy/helm/ru-beacon/templates/ingress.yaml`: Same-Origin 라우팅(`<도메인>/`·`/app` → `web-dashboard`, `<도메인>/api/v1/*` → `api-service`, `wss://api.<도메인>/ws/minecraft/v1` → `api-service`) + Cloudflare Origin CA 15년 TLS Secret 바인딩(도메인은 `values-oci.yaml` 변수 1개로 교체 가능).
  - `deploy/oci/terraform/network.tf`: 포트 80/443 Cloudflare CIDR 제한, 22/6443 관리자 IP 제한.
  - `deploy/helm/ru-beacon/templates/middleware-security.yaml`: 스푸핑 가능한 `ipStrategy.depth: 1` 제거 및 Traefik v3 호환 문법 점검.
  - `values-oci.yaml`, `configmap.yaml`, `secret.yaml`, `deployment-api.yaml`, `deployment-web.yaml`, `deployment-bot.yaml`: `apiService.replicaCount: 2`(Node 1/2 Anti-Affinity), `DISCORD_CLIENT_ID`/`SECRET`/`REDIRECT_URI`/`FRONTEND_URL`/`SESSION_SECRET`/`FEEDBACK_WEBHOOK_URL`/`PLATFORM_SUPER_ADMIN_IDS`/`PLATFORM_ADMIN_SECRET` 바인딩, `NEXT_PUBLIC_DISCORD_CLIENT_ID` 빌드타임 주입.
  - `deploy/oci/stateful-services.yaml`: PostgreSQL 비밀번호 Secret 분리, Redis `maxmemory 384mb` + `maxmemory-policy volatile-lru` + 비밀번호 설정.
  - `deploy/helm/ru-beacon/templates/scaledobject-worker.yaml`: `stream: stream:events:all`, `lagCount: "50"` 교정.
  - `deploy/helm/ru-beacon/templates/pdb.yaml`: `api-service` 2대 기준 정상 동작 확인 및 `worker` PDB 추가.

- [ ] **5.2 관측성(Grafana Cloud Alloy) & CD 자동 롤아웃**
  - `deploy/observability/alloy-values.yaml`: API·Worker·Bot `/metrics` 스크래핑 → Grafana Cloud Prometheus Remote Write + 외부 Discord Alert 룰 정의.
  - `.github/workflows/cd.yml`: `production` 승인 게이트 이후 불변 태그(`vX.Y.Z`) 기반 `helm upgrade --install --atomic --timeout 5m` 자동 롤아웃 잡 추가.

- [ ] **5.3 전수 검증 · 실측 재실행 · 독립 감사**
  - 자동 검증: `.\gradlew.bat test`, `pnpm --dir web-dashboard test`, `pnpm --dir web-dashboard build`, `helm lint deploy/helm/ru-beacon`.
  - OCI v0.2.0 배포 후 k6 1,000 RPS(API 2대 P95 개선) + KEDA `lagCount` 실증(`2 -> N`대 스케일아웃) 재실측 → `deploy/load-test/BENCHMARK_REPORT.md` Before/After 섹션 추가.
  - 공개 릴리스 직전 clean-context `research` 서브에이전트로 코드·문서·실측 로그 1:1 교차 감사 수행.

---

## 4. Phase 5 착수 전 외부 준비물

Phase 0 - Phase 4 개발·테스트는 로컬 환경에서 완료 가능하며, 아래 4종은 **Phase 5 실배포 직전**에 준비하면 된다.
1. **실운영 도메인명**: Cloudflare DNS 등록 + Origin CA 15년 와일드카드 인증서 발급 (`.com` 기준 연 약 \$10.44).
2. **Discord Developer Portal 설정**: OAuth2 Redirect URI(`https://<도메인>/api/v1/auth/discord/callback`) 및 Bot `Message Content Intent` 활성화.
3. **Grafana Cloud 무료 계정**: Prometheus Remote Write URL, Username, API Token 발급.
4. **외부 체험 VPS**: 4GB RAM 권장, Java 25/21 (개발 중엔 로컬 구동 가능, 공개 직전 외부 VPS 대여 또는 OCI 격리 대안 최종 확인).

---

## 5. Re-plan 트리거

- Paper 26.x 실서버 부팅 스모크 테스트에서 `api-version: '1.20'` + Java 17 단일 JAR가 API 삭제로 로딩 실패할 경우 → 2종 JAR 병행 배포로 즉시 전환.
- `@xyflow/react` 기반 노드 그래프가 단일 커밋 상한(소스 8파일 · 순수 추가 500줄)을 초과할 경우 → 직렬화 유틸·커스텀 노드·인스펙터 단위로 재분할.
- OCI 2-Node K3s 실배포 시 API 2대 + Grafana Alloy 추가 후 메모리/CPU 여유율이 20% 미만으로 떨어질 경우 → Worker `minReplicaCount` 1로 조정 후 KEDA `1 -> 6` 탄력 확장으로 재조정.
