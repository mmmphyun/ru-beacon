# Ru-Beacon 알파 배포 결과 및 베타 전환 로드맵 (ALPHA_DEPLOYMENT_PLAN.md)

> [!WARNING]
> **SUPERSEDED (아카이브)**: 이 문서는 2026-11-26 알파 배포 실측 이력을 보존하는 참고 문서입니다. TLS/도메인/Cloudflare 등 실제 OCI 클러스터 미반영 항목을 포함한 공개 베타 v0.2.0 최신 계획의 단일 진실 공급원(SSOT)은 [`docs/plans/PUBLIC_BETA_V0_2_PLAN.md`](plans/PUBLIC_BETA_V0_2_PLAN.md)입니다.

## 1. 개요
본 문서는 Ru-Beacon 알파 배포 완료 결과를 정리하고, 실인프라 검증 과정에서 식별된 보안 결함을 보강하여 **안전한 실유저 오픈 베타(v0.2.0-beta)**로 전환하기 위한 공식 로드맵이다.

---

## 2. 배포 인프라 토폴로지 (Topology)

```
[Oracle Cloud Infrastructure (Always Free 2-Node)]
  │
  ├── Node 1 (Master / Ingress / Data Store): 2 OCPU, 12GB RAM, Ubuntu 24.04 ARM64
  │     ├─ K3s Control Plane Server (API Server, SQLite)
  │     ├─ Traefik Ingress Controller (포트 80 수신)
  │     ├─ PostgreSQL 16 (10Gi 로컬 볼륨 고정 핀팅)
  │     ├─ Redis 7 (로컬 볼륨 고정 핀팅, Streams / 2-Tier Admission)
  │     ├─ api-service 파드 1대 (Ktor Ingress, WSS 수신)
  │     └─ web-dashboard 파드 1대 (Next.js 14 대시보드)
  │
  └── Node 2 (Worker / Processing / Bot): 2 OCPU, 12GB RAM, Ubuntu 24.04 ARM64
        ├─ K3s Agent Worker
        ├─ workflow-worker 파드 2대 (KEDA 오토스케일링 적용, 최대 6대)
        └─ bot-service 파드 1대 (Kord Discord Bot)

========================= [ 공용 인터넷 (Public WAN) 경유 ] =========================

[외부 독립 호스팅 (PaperMC 데모 서버)]
  └── PaperMC 1.20.4+ 데모 서버
        ├─ RuBeacon Paper Plugin (Shadow JAR Relocation 적용)
        └─ 통신: ws://api.<NODE_IP>.sslip.io 단방향 아웃바운드 WSS 연결

[공식 디스코드 서버 (관제 채널)]
  ├─ #인게임-실시간-로그 (접속/퇴장, 출석, 이벤트 브로드캐스트)
  ├─ #깃허브-알림 (GitHub Webhook 커밋 및 릴리스 알림)
  └─ #시스템-경보 (STALE 인스턴스 감지, 에러 알림)
```

---

## 3. 알파 배포 실측 검증 완료 내역

1. **2단계 진입 제어 1,000 RPS 극한 부하 테스트 실측 완결 (2026-11-26 SSOT)**:
   - 총 `38,716건` 요청 중 1차 Redis Lua 관문 차단 `38,702건(99.96%)`, 2차 확정 `10건(0.026%)`, 타임아웃 오류 `4건(0.010%)`.
   - Redis `SCARD = 10`으로 초과 지급 0건(Overselling Zero) 및 PostgreSQL 활성/유휴 연결 총 7개(`active=1, idle=6`, 풀 고갈 0건) 확인.
   - 한국-오사카 WAN 경유 클라이언트 관측 TTFB(`http_req_waiting`) `avg 105.73ms / P95 463.75ms`, 체감 지연 WAN `P95 463.87ms / P99 666.24ms` (단일 API 파드 피크 큐잉 포함).
   - 원본 증적: [`deploy/load-test/results/`](../deploy/load-test/results/) 및 [`deploy/load-test/BENCHMARK_REPORT.md`](../deploy/load-test/BENCHMARK_REPORT.md).
2. **FinOps 0원 방어선 구축**:
   - Terraform OCI Quota 정책으로 A1 코어 4개, 메모리 24GB, 스토리지 200GB 상한 하드 차단.
   - $1 초과 시 즉시 경보가 발송되는 예산 감시 룰 적용 완료.
3. **멀티아키텍처 CI/CD 파이프라인 가동**:
   - QEMU 에뮬레이터를 통해 linux/amd64 및 linux/arm64 듀얼 아키텍처 컨테이너 이미지 자동 빌드 및 GHCR 배포 완료.

---

## 4. 단계별 실행 현황 (Action Plan)

- [x] **Step 1: OCI 2-Node 인프라 프로비저닝**
  - OCI Console 및 Terraform으로 Ubuntu 24.04 ARM 인스턴스 2대(각 2 OCPU, 12GB RAM) 생성 완료.
  - VCN 사설망 대역(10.0.0.0/16) 및 Flannel VXLAN(UDP 8472) 사설 통신망 구성 완료.
- [x] **Step 2: K3s 멀티노드 클러스터링 및 Helm 배포**
  - Node 1 Control-Plane 및 Node 2 Agent 조인 완료.
  - PostgreSQL 16, Redis 7, API, Worker, Bot, Web 대시보드 Helm 릴리스 배포 완료.
  - Stateful 볼륨 유실 방지를 위해 데이터베이스 파드를 Node 1에 영구 고정(nodeSelector) 조치 완료.
- [x] **Step 3: 외부 마인크래프트 데모 서버 연동 라이브 쇼케이스**
  - PaperMC 1.20.4+ 데모 서버 독립 번들 패키징(`deploy/demo-server`) 및 ViaVersion(1.20.4-1.21.x) 호환 완료.
  - 채굴/처치/출석 자유 탐색형 이벤트 확장 및 Graphics2D 지도 액자 디스코드 카드 렌더링 구현 완료.
  - 디스코드 REST API 전송 완료 ACK(`DISCORD_DELIVERED`) 역전송 기반 인과적 일관성 100% 확립 완료.
  - OCI K8s 디스코드 봇 시크릿 갱신 및 봇 파드(`RuBea#9564`) 가동, 글로벌 커맨드(`/verify`, `/attend`) 등록 완료.
  - PostgreSQL DB 데모 테넌트(`tenant_demo`), 네트워크(`net_demo_01`), 인스턴스(`paper_demo_01`), 활성 워크플로우 2종(블록 파괴/몹 처치) 적재 완료.
  - 타 머신 독립 구동 번들 사전 설정(`plugins/RuBeaconPlugin/config.yml`) 및 인수인계 런북(`deploy/demo-server/README.md`) 작성 완료.
  - *(대기)* 타 머신/PC에서 데모 서버 구동 및 실서버 인게임 라이브 테스트 수행 예정.
- [x] **Step 4: k6 극한 부하 테스트 수행 및 벤치마크 리포트 작성**
  - 공용망 경유 1,000 RPS 피크 버스트 주입 완료.
  - 실측 결과 문서(`deploy/load-test/BENCHMARK_REPORT.md`) 커밋 완료.
- [x] **Step 5: 베타 전환 4대 보안 및 인프라 과제 수행**
- [ ] **Step 6: 단일 제휴 서버 14일 파일럿 실증 및 운영 지표 수집**
  - 동시 접속 20-50명 규모의 단일 PaperMC 실운영 서버 1곳 섭외 및 플러그인 연동.
  - 테넌트 격리(`X-Tenant-Id`) 및 동적 토큰 버킷 Rate Limiter 가드 하에서 14일 연속 가동.
  - 네트워크 단절 시의 WSS 세션 복구 안정성 및 틱 간섭 0ms 무결성 실측 데이터 확보.

---

## 5. 베타 전환 4대 보안 및 인프라 강화 과제 (Beta Hardening)

알파 실측 과정에서 노출된 취약점을 해결하고 실유저를 안정적으로 수용하기 위해 오픈 베타 이전에 다음 4대 과제를 필수로 완결한다.

### 5.1 Origin IP 은닉 및 Cloudflare 프록시 WAF 연동 [x] (완료)
- **문제**: sslip.io 기반 임시 도메인 운용 시 노드 원본 공용 IP가 외부에 노출되어 L4/L7 DDoS 표적이 됨.
- **해결 방안 및 조치 결과**:
  - `middleware-security.yaml`: Traefik `ipWhiteList` 미들웨어를 구축하여 Cloudflare 공식 CIDR 대역 외 OCI 공용 IP 직접 접근(우회 L4/L7 공격) 100% 차단.
  - `values-oci.yaml`: Cloudflare 오렌지 구름 프록시 기반 공식 도메인(`api.rubeacon.com`, `dashboard.rubeacon.com`) 선언 및 Ingress 미들웨어 자동 바인딩 완료.

### 5.2 종단간(End-to-End) TLS 암호화 체계화 [x] (완료)
- **문제**: 현재 포트 80(HTTP/WS) 통신으로 운영되어 브라우저 자동 HTTPS 승격 시 접속 오류가 발생하고 패킷 스니핑에 취약함.
- **해결 방안 및 조치 결과**:
  - `middleware-security.yaml`: Traefik `redirectScheme` 미들웨어를 통해 80 포트 인입 시 즉시 443(HTTPS)으로 301 영구 승격 강제.
  - `ingress.yaml` & `values-oci.yaml`: `spec.tls` 시크릿(`rubeacon-api-tls`, `rubeacon-dashboard-tls`) 바인딩 완료 및 외부 통신 전면 `https://` / `wss://` 암호화 확립.

### 5.3 CI/CD 시크릿 및 공용 IP 누출 방지 하드 가드 표준화 [x] (완료)
- **문제**: Gitleaks 기본 룰셋이 엔트로피 기반 Credential만 탐지하여 공용 IPv4 누출을 감지하지 못함.
- **해결 방안 및 조치 결과**:
  - `scripts/check-public-ip.sh`: 사설망(RFC 1918)·루프백(127.x)·메타데이터(169.254.x) 제외 공용 IPv4 감지 스크립트 작성 완료.
  - `.githooks/pre-commit`: 로컬 스테이징 diff 자동 검증을 `scripts/check-public-ip.sh`로 일원화 완료.
  - `.github/workflows/ci.yml`: `security-check` 잡을 추가하여 PR 및 Push 시 공용 IP 검사 및 Gitleaks v2 연동 완료.
  - `.gitleaks.toml`: Gitleaks v8 커스텀 룰셋(`public-ipv4-leak`) 및 사설 대역 allowlist 등록 완료.

### 5.4 실유저 보호를 위한 테넌트별 동적 Rate Limiting [x] (완료)
- **문제**: 다수 게임 서버 및 사용자가 유입될 때 특정 테넌트의 트래픽 폭주가 전체 클러스터 장애로 전이될 수 있음.
- **해결 방안 및 조치 결과**:
  - `TokenBucketRateLimiter`: Redis Lua 스크립트 기반 원자적 토큰 버킷 알고리즘 구현 완료 ($O(1)$ 공간/시간 복잡도, 경계면 2배 버스트 및 저트래픽 위양성 차단).
  - `Application.kt`: Ktor 요청 파이프라인 인터셉터에 테넌트(`X-Tenant-Id`)·유저(`discordUserId`)·비인증 IP(`X-Forwarded-For`/`remoteHost`) 3단계 동적 가드 연동 완료.
  - 한도 초과 시 `HTTP 429 Too Many Requests` 및 표준 헤더(`Retry-After`, `X-RateLimit-Limit`, `X-RateLimit-Remaining`) 반환 및 Fail-Open 고가용성 보장.
  - `RateLimitingIntegrationTest`: Testcontainers Redis 7 환경에서 단위 및 E2E 통합 테스트 100% 통과 확인.

---

## 6. 제휴 서버 파일럿 운영 및 실증 지침 (Pilot Partnership Protocol)

실운영 트래픽 검증과 기술 포트폴리오 가치 극대화를 위해 외부 서버 연동 시 다음 원칙을 강제한다.

### 6.1 단일 서버(1-Server) 격리 연동 원칙
- **선정 기준**: PaperMC 1.20.4+ 기반, 동시 접속 20-50명 규모의 단 1개 커뮤니티 서버로 제한.
- **운영 경계**: 신규 기능 추가 요구는 전면 배제하며, 기존 이벤트(출석, 상점, 접속) 수집 및 디스코드 동기화 안정성 검증에만 집중.
- **자원 방어**: OCI K3s 클러스터의 Always Free 자원 보호를 위해 해당 테넌트에 초당 요청 상한을 하드 쿼터로 강제 바인딩.

### 6.2 3대 엔지니어링 실측 검증 항목
1. **틱 무영향(Zero-Tick Impact)**: 플러그인 `/rubeacon status` 진단을 통해 게임 메인 스레드 지연 0ms 지속 확인.
2. **세션 복구(Self-Healing Session)**: 공용 WAN 네트워크 단절 시 익스포넨셜 백오프 기반 WSS 재연결 및 큐 적체 해소 무결성 검증.
3. **정량 지표 확보(14-Day Production Metrics)**: 14일 연속 무중단 서빙, 누적 수집 이벤트 N건, Redis Lua 기반 테넌트 쿼터 제어 성공률 100% 입증.
