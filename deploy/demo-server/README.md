# Ru-Beacon 라이브 체험 서버 번들 (`deploy/demo-server`)

## 1. 개요

본 디렉터리는 OCI Always Free 2-Node K3s 백엔드 클러스터와 **CPU·IP가 100% 물리 분리된 외부 저가 VPS**(또는 개발 중 로컬 머신)에서 독립 구동하는 PaperMC 라이브 체험 서버 번들이다.

- **호스팅 토폴로지**: 외부 VPS 독립 운영 (백엔드 클러스터 노이즈 간섭 차단 및 실제 공용 WAN → `wss://api.<도메인>/ws/minecraft/v1` 실증)
- **플러그인 호환성**: Java 17 바이트코드 · `api-version: '1.20'` · Zero-NMS 단일 JAR (`ru-beacon-plugin.jar`) → **Paper 1.20.1 - 1.21.x - 26.x** 지원 (Paper 26.x는 서버 런타임 Java 25 필요)
- **인과적 디스코드 렌더러**: 실제 Discord REST API 전송 완료 ACK(Rich Embed 좌측 색상 바·제목·필드·메시지 ID·실측 RTT)를 인게임 3x2 지도 액자 월에 1:1 스타일로 투영하고 `wall-state.yml`로 재시작 시 자동 복원한다.

> **보안 원칙**: Git 저장소에 실제 인스턴스 토큰이나 실서버 도메인·공용 IP를 커밋하지 않는다. 반드시 `config.yml.example`을 복사해 환경변수 또는 VPS 로컬 시크릿으로 주입하고, `server.properties`에서 `enable-command-block=false`를 강제한다. (과거 커밋에 존재했던 구 데모 토큰은 실서버에서 절대 재사용하지 않는다.)

---

## 2. 다수 체험자 3단 도배 방어

공용 체험 채널과 Discord API를 보호하기 위해 다음 3단 방어를 기본 적용한다.

1. **조건 필터**: 흙·돌 등 일반 블록을 제외하고 지정 이벤트(예: 다이아몬드 원석 채굴, 특정 몬스터 처치, 버튼 클릭)만 알림 트리거로 통과시킨다.
2. **플레이어 쿨타임**: `workflow-worker`가 워크플로우 `cooldown_seconds`(체험 서버 기본 5초) 기준 Redis `SET NX EX`로 동일 플레이어의 연속 격발을 억제한다.
3. **봇 채널 스로틀링 및 429 백오프**: `bot-service`가 채널당 5초당 4건 초과분을 요약 병합하고, Discord HTTP 429 응답 시 `Retry-After` 기반 백오프 재시도를 수행한다.

---

## 3. 빠른 시작 (Quick Start)

### 3.1 번들 셋업

- **Windows (로컬 테스트)**: `.\setup.bat`
- **Linux (외부 VPS 권장)**:
  ```bash
  chmod +x setup.sh run.sh
  ./setup.sh
  ```

### 3.2 플러그인 설정 (`plugins/RuBeaconPlugin/config.yml`)

평탄 키 구조만 사용한다. 실제 값은 환경변수 또는 VPS 로컬 파일로 주입한다(Git 커밋 금지).

```yaml
server-url: "wss://api.<도메인>/ws/minecraft/v1"
tenant-id: "<DEMO_TENANT_ID>"
network-id: "<DEMO_NETWORK_ID>"
instance-id: "<DEMO_INSTANCE_ID>"
instance-token: "<ENV_OR_SECRET_TOKEN>"
ping-interval-ms: 10000
reconnect-initial-delay-ms: 1000
reconnect-max-delay-ms: 10000
enabled: true
```

### 3.3 서버 구동 및 운영

- **로컬 구동**: Windows `.\run.bat` / Linux `./run.sh`
- **외부 VPS 상시 운영**: `systemd`(`rubeacon-demo.service`) 또는 Docker Compose(`docker-compose.yml`, `restart: unless-stopped`)로 감싸고, `update-plugin.sh`로 GitHub Releases의 최신 `ru-beacon-plugin.jar`를 검증·교체한 뒤 **반드시 서버를 재시작**해 반영한다(`/rubeacon reload`는 `config.yml` 및 WSS 연결만 갱신하며 JAR은 교체하지 않음).

---

## 4. 인게임 및 Discord 체험 시나리오

### 지원 명령어

- **인게임 (구현 완료)**: `/rubeacon status`, `/rubeacon map`, `/rubeacon wall [가로] [세로]`, `/rubeacon reload`, `/rubeacon verify <code>`
- **Discord (구현 완료)**: `/verify code:<code>`, `/attend`, 체험 채널 버튼/모달 패널

### 체험 흐름

1. **다중 버전 접속**: Paper 최신 서버 + ViaVersion/ViaBackwards 환경에서 다양한 클라이언트로 접속한다.
2. **3x2 디스코드 월 확인**: `/rubeacon wall 3 2`로 벽면 `GlowItemFrame` 월을 배치한다. 서버 재시작 후에도 `wall-state.yml`로 자동 복원된다.
3. **실시간 양방향 체험**:
   - 다이아몬드 채굴·특정 몹 처치·레벨업 → Discord 지정 채널에 Rich Embed 도착 → 인게임 3x2 월이 동일 색상·제목·필드·실측 RTT로 갱신된다.
   - Discord `/attend` 또는 출석 버튼 클릭 → 연동 계정 확인 및 선착순 보상 처리 → 인게임 아이템 지급 및 Ephemeral 결과 응답을 확인한다.
4. **상태·보안 확인**: `/rubeacon status`로 WSS 온라인 상태와 아웃바운드 큐 상태를 점검하고, 로컬 위험 명령어(`op`, `stop` 등) 차단 동작을 확인한다.

---

## 5. Phase 3 - Phase 5 체크리스트

- [x] Git에 커밋된 평문 토큰 제거 및 `config.yml.example` 전환
- [x] `systemd`/Docker Compose 자동 재시작 및 최신 `ru-beacon-plugin.jar` 자동 갱신 스크립트 추가
- [x] Paper 26.x(Java 25) 및 Paper 1.20.4/1.21.x(Java 21) 동일 단일 JAR 스모크 검증 완료
- [ ] 외부 VPS 배포 후 도메인 `wss://api.<도메인>/ws/minecraft/v1` 연결 및 3단 도배 방어 실측 확인

## 6. 실서버 스모크 검증 기록 (2026-12-23)

- **검증 아티팩트**: 단일 `ru-beacon-plugin.jar` (Java 17 바이트코드 `major version: 61`, `com/rubeacon` 128 클래스 스캔 NMS 참조 0건)
- **대상 서버·런타임**:
  - Paper `1.20.4` (build `499`, JDK `21.0.9`)
  - Paper `1.21.11` (build `133`, SHA-256 일치, JDK `21.0.9`)
  - Paper `26.4.1` (build `83`, SHA-256 일치, Temurin `25.0.1`)
- **검증 항목(3종 모두 통과, 호환성/플러그인 오류 0건, 종료 코드 0)**:
  - 부팅·활성화(`RuBeaconPlugin v0.2.0`), 루프백 목 WSS 핸드셰이크 4종 인증 헤더, `PING`/`PONG`
  - `COMMAND_REQ` `minecraft:op Steve` 하드 차단(`success=false`, `Blocked: Hard-blocked command: op`) 및 `say RuBeaconSmokeOK` 실행(`success=true`)
  - `CHAT_RELAY`(`DISCORD_TO_MC`) 평문 Adventure 브로드캐스트(`[Discord] SmokeBot: <click:run_command:/op x>hello</click> ok`), `DISCORD_DELIVERED` 수신
  - 콘솔 `rubeacon status`, `rubeacon reload` 재연결, `stop` 정상 종료
- **미검증 범위(§5 4번 항목에서 실배포 후 수행)**: 실플레이어 접속 기반 인게임 `AsyncChatEvent` 및 `/rubeacon wall` 배치·재시작 실측, 외부 VPS → 실도메인 `wss://api.<도메인>/ws/minecraft/v1` 연동.
