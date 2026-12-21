# Ru-Beacon 제품 요구사항 (공개 베타 v0.2.0 SSOT)

## 1. 문서 목적

Ru-Beacon 공개 베타(`v0.2.0`)가 사용자에게 제공해야 하는 기능 범위, 무료 티어 한도, 보안 경계 및 완료 조건을 정의한다. 실행 로드맵은 [`PUBLIC_BETA_V0_2_PLAN.md`](../plans/PUBLIC_BETA_V0_2_PLAN.md), 이벤트·엔진 계약은 [`EVENT_CONTRACTS.md`](../specs/EVENT_CONTRACTS.md), [`WORKFLOW_ENGINE_SPEC.md`](../specs/WORKFLOW_ENGINE_SPEC.md), 카피 SSOT는 [`COPYWRITING.md`](../COPYWRITING.md), 의사결정 이력은 [`DECISION_LOG.md`](../DECISION_LOG.md)를 따른다.

## 2. 제품 정의

Ru-Beacon은 디스코드 봇 세팅과 복잡한 ID 복붙이 부담스러운 마인크래프트 서버 운영자가, 단일 웹 스튜디오와 경량 플러그인으로 인게임-디스코드 양방향 자동화를 구축·운영하도록 돕는 플랫폼이다.

- 여러 Discord 봇과 수작업 설정을 조합하는 대신, 원클릭 스타터 템플릿과 시각적 노드 그래프로 알림·임베드·역할·버튼·모달·출석 보상을 구성한다.
- 마인크래프트 플러그인은 Zero-NMS 표준 Paper/Adventure API 단일 JAR(Java 17 바이트코드, `api-version: '1.20'`)로 **Paper 1.20.1 - 1.21.x - 26.x** 환경을 지원한다.

## 3. 사용자와 운영 범위

### 3.1 Tenant/Workspace

하나의 Tenant/Workspace는 다음을 묶는다.

- Discord Community(Guild) 1개
- Minecraft Network 1개 (v0.2.0 무료 티어 기준 최대 Backend Instance 2대)
- 해당 커뮤니티를 관리하는 관리자 팀 (Guild Owner 및 지정 관리자 역할)

### 3.2 주요 사용자

- **서버 소유자**: Discord OAuth2 로그인, 최소 권한 봇 초대, 인스턴스 토큰 발급, 보안 정책 및 워크플로우 관리
- **운영 관리자**: 워크플로우 생성·수정·토글, 채널 패널 게시, 감사 로그 조회
- **일반 사용자**: 계정 연동(`/verify`), 버튼·모달 상호작용, 일일 출석 보상 수령, 양방향 채팅 이용
- **플랫폼 운영자**: 배포, Grafana Cloud 관측·장애 대응, `/admin` 퍼널 지표·피드백 확인

## 4. Core 기능 (v0.2.0)

### 4.1 양방향 계정 연동 (`/verify`)

- Discord `/verify code:<code>` 및 인게임 `/rubeacon verify <code>`(Phase 3.1 구현) 양방향 경로 모두 `AccountLinkService`와 실연동한다.
- 인증 코드는 5분 유효, 최대 5회 실패 시 즉시 폐기·잠금, 성공 시 `ACTIVE` 승격, 재사용 불가, Tenant·Discord 사용자·Minecraft UUID 귀속.
- 정품 계정 기준, Discord 계정당 기본 Minecraft 계정 2개(관리자 변경 가능), Minecraft 계정 1개는 Discord 계정 1개에만 연결.
- `/api/v1/accounts/link/verify` 엔드포인트는 인증 가드와 속도 제한으로 보호한다.
- Discord 출석·보상 워크플로우는 반드시 `account_links` 테이블에서 실제 연동 UUID·닉네임을 역조회해 중복 수령 방어를 보장한다.

### 4.2 관리자 2FA (`Monitor` 모드 한정)

- **v0.2.0 포함**: **`Monitor` 모드**만 제공한다. 지정 관리자 역할을 보유한 플레이어가 접속(`minecraft.player.joined`)하면 지정 인증 채널에 Discord 알림을 전송하고 `audit_logs`에 기록한다. **강제 차단/퇴장은 수행하지 않는다.**
- **v0.3 이연**: `Enforce` 모드(60초 미승인 시 접속 차단/강제 퇴장)는 베타 초기 Discord/클러스터 일시 장애로 인한 서버장 본인 접속 차단(Lockout) 위험을 피하기 위해 v0.3으로 이연한다.

### 4.3 양방향 채팅 릴레이

- 운영자가 대시보드에서 지정한 Discord 채널과 마인크래프트 전체 채팅 간 양방향 릴레이를 지원한다(`AsyncChatEvent` + Adventure `Component` ↔ Discord `MessageCreateEvent`).
- 봇/자체 발송 메시지 에코 루프를 차단하고 `@everyone`/`@here` 멘션을 이스케이프한다.
- 자체 다중 채팅 채널 분할 및 외부 채팅 플러그인 전용 어댑터는 후속 검토 범위다.

### 4.4 제한된 원격 콘솔 및 플러그인 로컬 보안 가드

- **원격 콘솔(`/console` 직접 실행)**: 보안 사고 책임 반경 축소를 위해 **v0.3으로 이연**한다.
- **워크플로우 경유 인게임 명령 실행**: 플러그인 로컬에 불변 위험 명령어 하드 차단 목록(`op`, `deop`, `stop`, `restart`, `reload`, `ban-ip`, `pardon-ip`, `whitelist off`, `execute` 등)을 내장한다. 운영자는 플러그인 `config.yml`에서 로컬 allowlist 또는 extra-blocklist를 추가 지정할 수 있다.
- 모든 명령 실행 요청·결과·실패 사유는 `audit_logs`에 기록한다.

### 4.5 관측성 · 유저 퍼널 · 피드백

- **인프라·장애 관측**: K3s 경량 **Grafana Alloy** 에이전트가 API·Worker·Bot `/metrics`를 수집해 **Grafana Cloud 무료 티어**로 Remote Write하며, OCI 전체 장애 시에도 생존하는 외부 Discord Alert로 통보한다.
- **유저 퍼널 계측**: 자체 PostgreSQL `funnel_events` 테이블에 비식별 6단계(랜딩 → Before/After 데모 → 로그인 → 온보딩 → 첫 하트비트 → 첫 활성 워크플로우)를 적재하고 `/admin`에서 집계한다.
- **피드백 수집**: 대시보드 우하단 원클릭 피드백 모달로 제보를 받아 Discord `#베타-피드백` 웹후크로 전달한다.

### 4.6 권한 및 보안 기본선

- `RU_BEACON_SESSION` 쿠키는 `HttpOnly`, `Secure`(production), `SameSite=Lax` 및 HMAC 서명(`SESSION_SECRET`)을 강제한다.
- 봇 초대 URL은 `Administrator`(`permissions=8`급 전체 권한)을 요구하지 않으며, 메시지 전송·임베드·역할 관리·채널 조회에 필요한 최소 권한 비트마스크만 요청한다.
- RBAC 역할 경계: `OWNER`(온보딩·토큰·전체 관리), `ADMIN`(워크플로우·감사 로그 조회), `PLATFORM_SUPER_ADMIN`(`/admin` 전역 관제·퍼널 집계).

## 5. Sandbox Workflow 스튜디오

### 5.1 조립 UX (`@xyflow/react` + `dagre`)

- **n8n형 노드 그래프 캔버스**: 데스크톱에서 `Trigger` → `Condition` → `Discord/Minecraft Action` → `Attendance Quota` 노드를 시각적으로 연결·편집한다. `isValidConnection`과 Tarjan 사이클 검증으로 잘못된 연결·무한 루프를 사전 차단한다.
- **원클릭 스타터 템플릿 팩**: 빈 캔버스 이탈을 막기 위해 완성된 그래프 4종(일일 출석 보상 파이프라인, 레벨 달성 축하+역할 부여, 화이트리스트/신청 모달→MC 처리, 서버 접속/사망 알림)을 원클릭으로 설치한다.
- **우측 친절한 인스펙터**:
  - Bot REST 연동 채널·역할 드롭다운 (18자리 ID 수동 입력 제거)
  - 변수 칩 클릭 삽입
  - 실시간 Discord Rich Embed / Button / Modal 미리보기
  - `[지정 채널에 버튼 패널 게시]` 원클릭 발행
- **모바일 뷰**: 캔버스 편집 대신 규칙 목록 조회 및 ON/OFF 토글만 지원한다.

### 5.2 표준 노드 및 지원 이벤트

- **트리거 이벤트**:
  - Minecraft: 레벨업(`minecraft.player.level_up`), 발전과제 달성(`minecraft.player.advancement_done`), 블록 채굴(`minecraft.block.break`), 몹 처치(`minecraft.entity.kill`), 접속(`minecraft.player.joined`), 퇴장(`minecraft.player.left`), 사망(`minecraft.player.death`)
  - Discord: 버튼 클릭(`discord.button.clicked`), 모달 제출(`discord.modal.submitted`), 슬래시 명령(`discord.command.executed`)
- **노드 범주**:
  - `CONDITION_BRANCH` (조건 분기: `on_true` / `on_false`)
  - `DISCORD_SEND_MESSAGE` (일반 메시지 전송)
  - `DISCORD_SEND_EMBED` (Rich Embed + 버튼 패널 게시)
  - `DISCORD_ADD_ROLE` (역할 자동 부여)
  - `DISCORD_OPEN_MODAL` (버튼 클릭 시 모달 팝업 응답)
  - `MINECRAFT_DISPATCH_COMMAND` (로컬 하드 차단 검증 통과 명령 실행)
  - `ATTENDANCE_RESERVATION` (2-Tier Redis Lua + PostgreSQL 선착순 예약·확정·롤백)

### 5.3 실행 및 쿨타임 규칙

- 동일 `(tenant_id, event_type)`에 연결된 **복수의 활성 워크플로우**를 모두 실행한다.
- `trigger.filters`(예: `custom_id`)로 특정 버튼·모달만 정확히 매칭한다.
- 병렬 분기 중 일부 노드 실패 시 이미 완료된 외부 부작용은 롤백하지 않고 `PARTIAL_FAILURE`로 기록한다.
- 배포·수정·토글·삭제 시 Redis Pub/Sub(`pubsub:workflow:invalidate`)로 워커 로컬 캐시를 즉시 무효화한다.
- 3단 도배 방어(조건 필터, 워크플로우/플레이어 쿨타임 `cooldown_seconds`, `bot-service` 채널당 5초 4건 스로틀링 및 429 `Retry-After` 백오프)를 적용한다.

## 6. 온보딩 및 설정 규격

1. Discord OAuth2 로그인 → 소유/관리 길드 드롭다운 선택 → 최소 권한 봇 초대
2. 인스턴스 ID·이름 등록 → SHA-256 해시 토큰 발급(원문 1회 노출) → 플러그인 파서와 일치하는 평탄 `plugins/RuBeaconPlugin/config.yml` 복사 안내
3. 첫 WSS 하트비트 수신 확인 → 원클릭 스타터 템플릿 설치 및 `/rubeacon reload` 지원

## 7. 무료 티어 하드 쿼터 (v0.2.0)

OCI Always Free 클러스터의 자원 보호 및 Noisy Neighbor 방어를 위해 테넌트당 아래 하드 쿼터를 강제한다.

| 항목 | 무료 티어 상한 | 초과 시 동작 |
| :--- | :---: | :--- |
| 연결 가능 Minecraft 인스턴스 | **2대** | 토큰 발급 거부 (HTTP 429/409) |
| 활성 워크플로우 수 | **10개** | 활성화/배포 거부 |
| 일일 인입 이벤트 수 | **5,000건/일** | 당일 이벤트 수집 차단·로그 기록 |
| WSS 프레임 속도 | **20/s** | 초과 프레임 드롭 및 경고 |
| Discord 채널 액션 발송 | **5초당 4건** | 초과분 요약 병합 및 429 백오프 |

## 8. v0.2.0 포함 vs v0.3 이연 범위

### v0.2.0 공개 베타 포함
- MC→Discord(레벨업·발전과제·채굴·처치·접속/퇴장·사망 → Rich Embed·메시지·역할 부여)
- Discord→MC(패널 게시·버튼·모달 → MC 명령·보상·선착순 출석 + Ephemeral 응답)
- 원클릭 스타터 템플릿 팩 4종 + n8n형 노드 그래프 스튜디오(`@xyflow/react`)
- 양방향 채팅 릴레이 + 양방향 `/verify` 계정 연동 + 최소 권한 봇 + 평탄 `config.yml`
- 관리자 2FA `Monitor` 모드(알림·감사 로그만)
- Paper 1.20.1 - 26.x Java 17 단일 JAR + 로컬 위험 명령어 하드 차단
- 외부 VPS 독립 라이브 체험 서버(3단 도배 방어 + 3x2 월 영속 복원·Embed 1:1 동기화)
- Same-Origin Ingress + Cloudflare Origin CA TLS + API 2대 + `stream:events:all` + KEDA `lagCount`
- Grafana Cloud Alloy 외부 관측/알림 + 자체 DB `funnel_events` + 원클릭 피드백 모달

### v0.3 이연 (v0.2.0 비포함)
- 관리자 2FA `Enforce` 강제 차단 모드 및 Break-glass 복구
- 제한된 원격 콘솔(`/console`) 직접 명령 실행 UI/명령어
- 자연어 AI 워크플로우 생성기 바(v0.2.0 대시보드에서 제거)
- Velocity 프록시 어댑터(멀티서버 네트워크)
- Microsoft OAuth, 외부 개발자 SDK, 템플릿 마켓플레이스

## 9. 완료 조건 원칙

각 기능은 다음을 모두 만족해야 한다.

- 정상·실패 흐름 단위/통합 테스트 통과 (변경 모듈 pre-commit + 전수 CI)
- 권한 검증(테넌트 격리, HMAC 쿠키, RBAC) 및 중복·동시성 검증
- 감사 로그(`audit_logs`) 및 핵심 메트릭 확인
- 장애 시 일반 마인크래프트 플레이 무영향 보장
- 문서화된 SSOT 계약과 코드의 1:1 일치 (독립 감사 패스 통과)
