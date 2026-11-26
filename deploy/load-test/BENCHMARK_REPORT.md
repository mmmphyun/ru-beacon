# Ru-Beacon 1,000 RPS 분산 동시성 부하 테스트 리포트 (SSOT)

## 1. 측정 개요 및 환경 (2026-11-26 20:18 KST 실측)

대규모 마인크래프트 네트워크에서 일일 출석 이벤트 개시 시점에 수천 명의 플레이어가 동시 진입하는 **동시성 스파이크(Thundering Herd)** 트래픽을 재현하고, **2-Tier Redis Lua Admission Control**의 정원 무결성(`Overselling Zero`) 및 데이터베이스 커넥션 풀 보호 효과를 실 인프라에서 검증했다.

- **측정 일시**: `2026-11-26 20:18:19 KST`
- **클러스터 사양**: OCI Always Free 2-Node K3s (`rubeacon-node-1` control-plane + `rubeacon-node-2` worker, 각 2 OCPU / 12GB RAM, Ubuntu 24.04.5 LTS ARM64, `v1.36.5+k3s1`)
- **배포 리비전**: Helm `v5` (`sh.helm.release.v1.ru-beacon.v5`, API 파드 1대 / Worker 파드 2대 / Bot 1대 / PostgreSQL 1대 / Redis 1대)
- **타깃 엔드포인트**: `http://api.<OCI_PUBLIC_IP>.sslip.io/api/v1/events/simulate` (Traefik 80 포트 직결, TLS 미적용, Cloudflare 미경유, 한국 WAN -> OCI 오사카)
- **도구 및 프로파일**: `grafana/k6:latest` (`ramping-arrival-rate`: 50 -> 200 -> 1,000 -> 0 RPS, 65초, `TENANT_ID=tenant_sre_20261126201825`)
- **원본 증적 파일**:
  - 사전 점검: [`results/01-preflight.txt`](results/01-preflight.txt)
  - k6 콘솔 원본: [`results/02-k6-1000rps-console.txt`](results/02-k6-1000rps-console.txt)
  - k6 요약 JSON: [`results/02-k6-1000rps-summary.json`](results/02-k6-1000rps-summary.json)
  - 사후 채증 4종: [`results/03-post-evidence.txt`](results/03-post-evidence.txt)
  - KEDA 실증: [`results/04-keda-scaleout-evidence.txt`](results/04-keda-scaleout-evidence.txt)
  - 원복 검증: [`results/05-revert-check.txt`](results/05-revert-check.txt)

---

## 2. 실측 A: 1,000 RPS 2-Tier Redis Lua Admission Control 결과

```text
시나리오: ramping-arrival-rate (50 -> 200 -> 1,000 -> 0 RPS, 65s, maxVUs: 632)
http_reqs......................: 38,716 (595.62/s, 피크 1,000.00 iters/s, dropped_iterations: 533)
admission_fast_fail_total......: 38,702 (99.96%, HTTP 429/409 1차 Redis Lua 차단)
admission_committed_total......: 10     (0.026%, HTTP 200 2차 통과 및 Streams 발행)
unexpected status (3s timeout).: 4      (0.010%, 피크 1,000 RPS 구간 요청 타임아웃)
server_processing_time_ms(TTFB): avg=105.73ms  med=69.04ms  p(90)=254.78ms  p(95)=463.75ms (한국-오사카 WAN RTT 포함)
http_req_duration (WAN)........: avg=105.82ms  med=69.13ms  p(90)=254.89ms  p(95)=463.87ms  p(99)=666.24ms  max=742.99ms
```

### 2.1 핵심 지표 요약표

| 지표 항목 | OCI 2-Node K3s 실측치 (SSOT) | 근거 파일 및 공학적 해석 |
| :--- | :---: | :--- |
| **총 인입 요청 수** | `38,716건` (`595.62/s`, 피크 `1,000/s`) | `02-k6-1000rps-summary.json` (`dropped_iterations: 533`) |
| **1차 Redis Lua 차단** | `38,702건` (`99.96%`) | 정원 10건 소진 이후 중복·초과 요청 인메모리 즉시 차단 |
| **2차 통과·확정 건수** | `10건` (`0.026%`) | `quota:tenant_sre_20261126201825:2026-11-26:players` `SCARD=10` |
| **비정상 오류(타임아웃)** | `4건` (`0.010%`) | 3초 타임아웃 4건 (`unexpected status`); k6 `http_req_failed`는 429 포함 99.97% |
| **클라이언트 관측 TTFB** | `avg 105.73ms / med 69.04ms / P95 463.75ms` | 한국-오사카 WAN RTT(`min 37ms`) + 단일 API 파드 피크 큐잉 포함 |
| **클라이언트 체감 지연(WAN)** | `P95 463.87ms / P99 666.24ms` | 1,000 RPS 버스트 시 단일 API 파드 이벤트 루프 큐잉으로 k6 임계치(`p95<250ms`) 초과 (`EXIT_CODE=99`) |
| **Overselling (초과 발급)** | `0건` (Redis `SCARD = 10`) | 38,716건 경합 중 정원 10건 정확히 준수 (`03-post-evidence.txt`) |
| **Redis Streams 적체** | `XLEN = 10` (`stream:events:tenant_sre_20261126201825`) | 시뮬레이션 테넌트 미등록으로 Consumer Group 미생성 (`03-post-evidence.txt`) |
| **PostgreSQL 연결·적재** | `active=1, idle=6` (총 7개) / 적재 `0건` | HikariCP max 10 미만 유지; `/metrics`에 `hikaricp_*` 미노출, `audit_logs=46` 유지 |
| **파드 안정성** | 전 파드 `1/1 Running`, 재시작 `0건` | `ru-beacon-worker` 2대 유지 (`03-post-evidence.txt`) |

### 2.2 실측에서 드러난 병목 및 한계 (정직한 진단)
1. **단일 `api-service` 파드 피크 큐잉**: `k6` 임계치(`http_req_duration p95 < 250ms`, `server_processing_time_ms p95 < 15ms`)는 초과(`EXIT_CODE=99`)했다. 클라이언트 관측 TTFB(`http_req_waiting`)에는 한국-오사카 물리 왕복 지연(약 37ms 이상)과 `ru-beacon-api` 단일 파드(`replicas: 1`)의 1,000 RPS 동시 연결 큐잉 대기가 함께 포함된다.
2. **시뮬레이션 경로의 RDB 비적재**: `/api/v1/events/simulate`는 API 1차 Redis Lua Admission Control 및 Streams 발행을 검증하는 엔드포인트이며, 테스트용 임시 `TENANT_ID`는 DB `tenants` 테이블에 등록되지 않아 `attendance_quotas`·`reward_reservations` 적재 행 수는 `0`으로 유지되었다.

---

## 3. 실측 B: KEDA 워커 스케일아웃 실증 (`04-keda-scaleout-evidence.txt`)

- **결론**: `ScaledObject` (`ru-beacon-worker-scaler`, `READY=True`, `2-6대`) 매니페스트 구성은 완료했으나, **실측 부하에서 실제 워커 `2 -> N`대 스케일아웃은 미실증**되었다.
- **실험 내용**: `TENANT_ID=default`에 `GENERAL_EVENT` 250건(`vus=50`)을 주입해 `229건`이 수락(21건 3s 타임아웃)되었다.
- **원인 규명**:
  - 부하 직후 `T+5s`, `T+20s`, `T+35s` 시점 모두 `stream:events:default`의 `XLEN=229`, `worker-group` `lag=229`로 `lagThreshold(100)`를 초과했으나 `pending=0`이었다.
  - [scaledobject-worker.yaml](../../deploy/helm/ru-beacon/templates/scaledobject-worker.yaml)이 PEL(미확인 수령 메시지) 기반 `pendingEntriesCount: "100"`을 사용하고 있고, 워커가 `default` 테넌트를 소비하기 전 상태에서는 `pending=0`으로 집계되어 HPA가 `TARGETS: 0/100 (avg)`로 판정, 레플리카 2대가 그대로 유지되었다.

---

## 4. 사후 원복 검증 (`05-revert-check.txt`)

- 테스트 직후 `ru-beacon-config` ConfigMap을 `ENABLE_SIMULATION="false"`로 패치하고 `ru-beacon-api` 롤아웃 재시작을 완료했다.
- `POST /api/v1/events/simulate` 재요청 시 `HTTP 404` 차단을 실측 확인했다.
