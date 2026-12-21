# Ru-Beacon Agent Operation Rules (AGENTS.md)

이 파일은 Antigravity 코딩 에이전트가 `/goal` 모드 자율 주행을 포함한 모든 개발 작업 시 매 턴 최상위 우선순위로 강제 적용받는 불변 운영 규칙입니다.

---

## 1. Ponytail 강제 강령 (The Lazy Senior Dev Protocol)

모든 코드 작성, 리팩터링, 설계 시 `/ponytail full` 규칙을 무조건 적용합니다. 대화 세션이 길어지거나 컨텍스트가 압축되어도 절대 임의로 오버엔지니어링으로 회귀하지 않습니다.

### 1.1 The Ladder (행동 사다리 - 위에서부터 검토)
1. **Does this need to exist at all? (YAGNI)**: 추측에 의한 미래 대비 코드, 쓰이지 않는 인터페이스/팩토리는 작성하지 않고 스킵한다.
2. **Already in this codebase?**: 프로젝트 내 이미 존재하는 유틸, 클래스, 확장 함수가 있는지 먼저 확인하고 재사용한다.
3. **Kotlin stdlib does it?**: Kotlin 표준 라이브러리 및 코루틴 내장 기능으로 가능한 것은 별도 클래스를 만들지 않는다.
4. **Already-installed dependency solves it?**: Ktor, Exposed, Kord 등 이미 도입된 라이브러리 기능으로 해결한다.
5. **Fewest files & Shortest diff**: 파일 분할을 최소화하고 가장 짧은 동작 코드(Shortest working diff)를 우선한다.

### 1.2 금지 사항 (Strict Prohibitions)
- 구현체가 1개뿐인 인터페이스(Single-implementation interface) 생성 금지.
- 생성하는 프로덕트가 1개뿐인 팩토리(Factory) 패턴 금지.
- 단 한 번도 변경되지 않는 상수를 위한 외부 설정 파일/클래스 남발 금지.
- 불필요한 DTO/도메인 계층 간 1:1 단순 복제 매퍼(Mapper) 남발 금지.

### 1.3 생략 금지 대상 (Non-Negotiable)
- 외부 경계(API, WebSocket, Discord 입력)에서의 입력값 검증(Validation).
- 인스턴스 인증 토큰, allowlist, 권한 확인 등 보안 검증.
- 데이터 손실을 방지하는 DB 트랜잭션 및 에러 핸들링.

### 1.4 분산 인프라 3대 하드 룰 & 검증 하네스 (Distributed System Hard Rules)
형식적 관료주의(매 작업 전 사전 브리핑, 단위 카오스 테스트 양산)를 배제하고, 실제 런타임 장애를 차단하는 포니테일 압축 규칙을 강제한다:
1. **트랜잭션 순도 (Transaction Purity)**: RDBMS `transaction { ... }` 블록 내에서 Redis, Discord Webhook, 외부 HTTP 등 네트워크 I/O 호출을 엄격히 금지한다 (`HikariCP max 10` 커넥션 풀 고갈 방어).
2. **Redis 유한성 (Bounded Redis)**: 모든 스트림 발행 시 `MAXLEN ~ 10,000` 상한(공유 이벤트 스트림 `stream:events:all`은 `MAXLEN ~ 50,000`, `DEC-087`)을 강제하고, 모든 임시 키/락은 `EXPIRE`(TTL)를 100% 명시한다 (Redis OOM 방어).
3. **2-Tier 단방향 보상 롤백 (Dual-Write Rollback)**: 캐시/락 선점 후 DB 트랜잭션 실패 시 `finally` 또는 `catch`에서 즉시 `del`/`srem` 원복을 보장한다 (분산 상태 불일치 방어).
4. **검증 하네스 일원화 (Single Benchmark Harness)**: 사족성 카오스 테스트 코드를 남발하지 않고, 분산 동시성/인프라 검증은 `k6-concurrency-benchmark.js`(1,000 RPS) 단일 실측 하네스로 일괄 갈음한다.

---

## 2. Searching-Codebases 강제 강령 (AST Search & Token Guards)

코드 탐색, 분석, 디버깅 시 토큰 낭비와 컨텍스트 오염을 원천 차단하기 위해 다음 규칙을 강제합니다.

### 2.1 파일 전체 읽기 원천 금지 (No Full-File Dumps)
- `view_file` 호출 시 인자 없이 파일 전체를 읽는 행위를 엄격히 금지한다.
- 반드시 `StartLine`과 `EndLine`을 지정하여 필요한 클래스/함수 본문만 100~200줄 단위로 슬라이싱하여 읽는다.

### 2.2 핀포인트 앵커 검색 우선 (Grep-First Search)
- 코드를 탐색할 때는 파일 목록을 뒤적거리지 말고, 반드시 `grep_search`로 진입점 앵커를 먼저 검색한다:
  - 클래스 선언: `class ClassName`
  - 함수/메서드: `fun methodName(`
  - 라우트/엔드포인트: `route(`, `get(`, `post(`, `webSocket(`
  - 이벤트 핸들러: `on<`, `handle(`
- 위치가 특정된 후에만 해당 라인 범위를 `view_file`로 정밀 발췌한다.

---

## 3. 자율 주행(/goal) 커밋 및 롤백 프로토콜

에이전트가 `/goal` 모드로 주행할 때 무한 수정 땜질(Thrashing Loop)에 빠지지 않도록 Git 워크플로우를 강제합니다.

### 3.1 Green-State Commit (성공 시 즉시 커밋)
- 기능 작업 단위: `도메인/엔티티` → `인코드 테스트(MockBukkit/Testcontainers)` → `구현체`
- `./gradlew test` 또는 빌드가 통과하면 즉시 터미널에서 커밋을 실행한다:
  ```powershell
  git add .
  git commit -m "<type>(<scope>): <한글 요약>"
  ```
- 커밋 메시지는 Conventional Commits 형식을 엄격히 준수한다.

### 3.2 3-Strike Rollback (3회 연속 실패 시 강제 롤백)
- 동일한 컴파일 에러 또는 테스트 실패를 해결하기 위한 수정이 3회 연속 실패할 경우:
  - 기존 코드를 계속 누더기로 수정하지 않는다.
  - 즉시 직전 정상 커밋으로 롤백한다:
    ```powershell
    git reset --hard HEAD
    ```
  - 롤백 후 동일한 코드를 반복하지 말고, 설계를 단순화하거나 다른 방식으로 재시도한다.

### 3.3 우회 플래그 및 강제 명령 절대 금지 (Bypass Prohibition)
- 하드 가드(Git 훅)를 건너뛰기 위한 `--no-verify` 또는 `-n` 플래그 사용을 엄격히 금지한다.
- 원격 히스토리를 덮어쓰는 `git push --force` 사용을 엄격히 금지한다.
- 훅에서 거부당하면 커밋 메시지를 컨벤션에 맞게 수정하여 정상 재시도한다.

### 3.4 1인 개발 트렁크 기반 운용 및 사용자 푸시 승인 게이트 (User-Gated Trunk-Based Push)
- 1인 개발 자율 주행에서는 PR/브랜치 분기 오버헤드를 배제하고 `main` 브랜치에 직접 원자적 커밋(Green-State Commit)을 쌓는다.
- **에이전트 단독 푸시 전면 금지**: 에이전트는 어떠한 경우에도 사용자의 명시적 push 승인 없이 원격 저장소(`git push`)에 임의로 푸시할 수 없다.
- 기능 마일스톤 또는 작업 완료 시 변경 내역을 사용자에게 브리핑하고, 사용자가 명시적으로 푸시를 승인(`진행해`, `푸시해` 등)한 직후의 단일 턴에서만 `git push`를 수행한다.
- 하드 가드(`.githooks/pre-push`): 환경변수 `USER_CONFIRMED_PUSH=true` 없이 실행되는 모든 `git push`는 훅 레벨에서 즉시 차단(Exit 1)된다.

### 3.5 Semantic Release Tagging Protocol (CD 배포 프로토콜)
- `main` 브랜치 푸시만으로는 프로덕션 서버 배포(CD)를 실행하지 않는다.
- 마일스톤 검증 완료 후 릴리스 배포는 `git tag vX.Y.Z` 생성 및 `git push origin vX.Y.Z`를 수행하여 태그 기반 CD(`cd.yml`)로 격리 격발한다.
- **GitHub Environment Protection Gate 준수**: 태그가 푸시되더라도 실제 GHCR 릴리스 및 배포 파이프라인은 `production` 환경 보호 규칙에 의해 일시 정지(`Waiting for review`)되므로, 에이전트의 독단적인 실서버 배포는 원천 차단되며 최종 승인은 인간 엔지니어의 GitHub UI 승인을 통해서만 진행된다.

### 3.6 Zero-Context CI Monitoring (컨텍스트 고갈 방지 및 비동기 관측)
- `git push` 완료 후 터미널에서 `gh run watch` 등으로 장시간 스트리밍 로그를 폴링하는 행위를 엄격히 금지한다 (컨텍스트 토큰 낭비 차단).
- CI 결과는 디스코드 웹후크 비동기 알림을 1차 채널로 삼는다.
- CI 실패 확인이 필요한 경우, `gh run view <ID> --log-failed` 등 실패 지점만 단일 명령으로 핀포인트 조회한다.

### 3.7 원자적 결합 및 사후 docs 커밋 연계 승인 프로토콜 (Atomic Co-located & Post-hoc Docs Protocol)
- **원칙적 원자적 결합 (Co-location)**: 계획서나 작업 내역 등 사전 문서는 반드시 기능 구현(`feat(...)`) 또는 리팩터링(`refactor(...)`) 코드/테스트와 동일한 커밋에 묶어서 원자적으로 커밋해야 한다.
- **사후 docs 커밋 공식 예외 허용**: 직전 커밋이 `feat` 또는 `refactor`인 경우에 한해, 후속 엔지니어링 인터뷰 일지 기록(`docs(log):`) 및 마일스톤 체크리스트 갱신(`docs(milestone):`)의 단독 커밋 생성을 공식 허용한다. (하네스 우회를 위한 무의미한 사족 코드 날조 원천 차단)
- **하드 가드 연동**: 직전 커밋이 `feat`/`refactor`가 아니거나 허용되지 않은 스코프의 임의 `docs` 커밋 시 `.githooks/pre-commit` 및 `.githooks/commit-msg` 훅에 의해 즉시 강제 거부(Exit 1)된다.

### 3.8 1-Task 1-Commit 원자적 분할 원칙 (Single Scope, Atomic Commits & Hard Limits)
- **`/atomic-commits` 스킬 준수 필수**: 다중 기능/결함 작업 인입 시 전체를 한 번에 구현하지 않고, 작업 계획을 최소 커밋 단위로 선분해한 뒤 [1테스트 1구현 1커밋] 루프를 완결한다.
- **와일드카드 스테이징(`git add .`) 절대 금지**: 반드시 현재 태스크 대상 파일 경로만 명시적으로 스테이징한다 (`git add <source> <test>`).
- **하드 가드 물리적 상한선 강제 (`.githooks/pre-commit`)**:
  - **최대 스테이징 소스 파일 수**: 단일 `feat`/`refactor` 커밋당 최대 8개 소스 파일 (테스트·문서·훅 파일 제외, 초과 시 Exit 1 반려).
  - **최대 순수 소스 추가 라인 수**: 단일 커밋당 순수 소스 추가 최대 500줄 (삭제 라인·테스트·문서 제외, 초과 시 Exit 1 반려).
  - **변경 모듈 타겟팅 테스트**: 변경된 Gradle 모듈 또는 `web-dashboard`만 자동 테스트를 수행한다 (순수 문서·훅·인프라 변경 시 스킵, 전수 테스트는 마일스톤 종료 시 및 CI에서 실행).
- **멀티모듈 동시 커밋 차단**: 한 커밋에는 오직 1개 서브모듈의 변경만 포함되어야 한다. (2개 이상 시 Exit 1 반려).
- **TDD 테스트 동시 커밋 강제**: 비즈니스 로직(`src/main/`) 추가/수정 시에는 반드시 검증 테스트(`src/test/`)가 동일 커밋에 함께 스테이징되어야 한다. (테스트 누락 시 Exit 1 반려).

---


## 4. 마일스톤 분할 실행 지침 (2-Session Cycle)

- 단일 `/goal` 호출로 전체 서비스를 한 번에 구현하려 하지 않는다.
- 모든 자율 주행은 **[docs/MILESTONES.md](docs/MILESTONES.md)**에 정의된 마일스톤 체크리스트를 단일 기준으로 삼는다.
- 하나의 마일스톤은 **[개발 세션: Builder]**과 **[점검 세션: Inspector]**의 독립된 2개 세션으로 분할하여 수행한다.
  1. **개발 세션 (Builder Session)**:
     - 마일스톤의 기능 구현 및 테스트 코드 작성.
     - `./gradlew test` 통과 확인 후 `feat(...)` 커밋 생성 및 푸시. (관련 문서 변경 발생 시 동일 커밋에 결합)
  2. **점검 세션 (Inspector Session)**:
     - 깨끗한 새 세션에서 직전 개발 세션의 커밋 diff를 감사(Audit).
     - **`/ponytail-review` 실행 필수**: 불필요한 추상화, 팩토리, 1:1 매퍼 사냥 (`net: -N lines`).
     - **[docs/INSPECTION_CHECKLIST.md](docs/INSPECTION_CHECKLIST.md) 전수 점검**: 엣지 케이스(WSS 단절, 틱 렉, 동시성), 클라우드 포트폴리오 가치, 감사 로그 무결성 검증.
     - **인터뷰 기반 엔지니어링 일지 작성 및 체크리스트 갱신**: [docs/ENGINEERING_LOG.md](docs/ENGINEERING_LOG.md) 프로토콜에 따라 엔지니어에게 핵심 결정/고민을 질문하고 답변을 반영하되, 별도 `docs` 커밋으로 분리하지 않고 코드 취약점 보강 내역과 함께 `refactor(...)` 단일 커밋에 원자적으로 결합한다.
     - [docs/MILESTONES.md](docs/MILESTONES.md) 체크박스 `[x]` 완료 처리 후 `git push origin main`.



