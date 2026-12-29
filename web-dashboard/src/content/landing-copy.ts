/**
 * 랜딩 페이지 한국어(KO) 공식 카피라이팅 SSOT (docs/COPYWRITING.md §1 1:1 일치)
 */
export const LANDING_COPY_KO = {
  header: {
    brand: "Ru-Beacon",
    nav: [
      { label: "전후 비교", href: "#demo" },
      { label: "안전성 시연", href: "#safety" },
      { label: "안전성 FAQ", href: "#faq" },
    ],
    cta: "Discord로 3분 무료 연결",
  },
  hero: {
    badge: "Paper 1.20.1 - 26.x 지원 · 공개 베타 무료",
    headline: "디스코드 봇 5개와 ID 복붙 없이, 마인크래프트와 디스코드를 한 번에 연결하세요",
    subhead:
      "레벨업 축하 알림, 역할 자동 부여, 출석 보상 버튼, 화이트리스트 신청서, 양방향 채팅까지 웹 화면에서 조립해 바로 적용합니다.",
    trustLine: "서버 렉 없는 분리 실행 · 최소 권한 봇 초대 · op·stop 위험 명령 자동 차단",
    cta: "Discord로 3분 무료 연결",
    ctaNote: "카드 등록 없음 · 3분 연결",
  },
  demo: {
    title: "가입 전에 직접 눌러보고 차이를 확인하세요",
    beforeTab: "기존 방식 보기",
    afterTab: "Ru-Beacon으로 체험하기",
    disclaimer: "실제 Discord 전송 아님 · 체험 시연",
    beforeItems: [
      "알림봇·연동봇·채팅봇·출석봇을 따로 설치하고 설정 파일마다 충돌 해결",
      "채널 ID·역할 ID 18자리를 개발자 모드로 일일이 복사해 설정 파일에 붙여넣기",
      "출석 보상 버튼이나 신청서 하나를 만들려면 별도 스크립트 제작 필요",
    ],
    demoServerTitle: "실제 마인크래프트 서버에서 보고 싶다면",
    demoServerDesc:
      "외부 독립 체험 서버에서 3x2 인게임 디스코드 지도 월과 실시간 알림 연동을 직접 확인할 수 있습니다.",
    copyServerBtn: "체험 서버 주소 복사",
    copiedServerBtn: "주소 복사 완료",
    openDiscordBtn: "체험 디스코드 열기",
  },
  faq: {
    title: "안전성·신뢰 FAQ",
    items: [
      {
        q: "디스코드 이벤트가 몰리면 마인크래프트 서버에 렉이 생기지 않나요?",
        a: "통신과 연결 확인은 게임 처리와 분리된 별도 공간에서 실행되어 서버 렉을 일으키지 않습니다. 꼭 필요한 인게임 명령 실행만 안전하게 전달합니다.",
      },
      {
        q: "외부 서비스가 내 서버 콘솔 권한(op, stop)을 악용할 수는 없나요?",
        a: "플러그인 내부에 op, deop, stop, restart, reload, ban-ip, pardon-ip, whitelist off, execute 등 위험 명령어가 변경 불가 기본 차단으로 들어 있습니다. 내 서버 config.yml에서 허용 명령어만 남길 수 있고, 봇도 관리자 전체 권한 없이 필요한 최소 권한만 요청합니다.",
      },
      {
        q: "Ru-Beacon 서버가 잠깐 멈추면 내 마인크래프트 서버도 끊기나요?",
        a: "아니오. 일반 게임 플레이와 서버 자체 명령어는 그대로 유지되며, 연결이 복구되면 자동으로 다시 이어집니다.",
      },
      {
        q: "공개 베타는 무료인가요? 제한과 라이선스는 어떻게 되나요?",
        a: "공개 베타는 무료입니다. 서버 보호를 위해 디스코드 서버당 마인크래프트 서버 2대, 활성 규칙 10개, 일일 이벤트 5,000건 한도가 적용됩니다. 소스코드는 AGPL-3.0으로 공개되어 있습니다.",
      },
    ],
  },
  closing: {
    headline: "내 서버에 3분 만에 연결해 보세요",
    subhead: "원클릭 템플릿 4종으로 출석·레벨 축하·양방향 채팅을 바로 켤 수 있습니다.",
    cta: "Discord로 3분 무료 연결",
  },
  hud: {
    leftProtocol: "Paper 1.20.1-26.x",
    bridgeLabel: "실시간 양방향 연결",
    rightTarget: "Discord 봇",
    statusKey: "BETA",
    statusValue: "무료",
  },
  beforeComparison: [
    {
      metric: "설치 봇 수",
      beforeLabel: "4-5개 개별 운영",
      beforeWidth: 100,
      afterLabel: "Ru-Beacon 1개",
      afterWidth: 24,
    },
    {
      metric: "ID 설정 방식",
      beforeLabel: "18자리 수동 복붙",
      beforeWidth: 92,
      afterLabel: "화면에서 목록 선택",
      afterWidth: 28,
    },
    {
      metric: "출석·신청서 제작",
      beforeLabel: "별도 스크립트 작성",
      beforeWidth: 88,
      afterLabel: "원클릭 템플릿 제공",
      afterWidth: 26,
    },
  ],
  launchSteps: [
    { step: "1", title: "Discord 계정 로그인", desc: "소유 서버를 선택하고 최소 권한 봇을 초대합니다." },
    { step: "2", title: "config.yml 서버 붙여넣기", desc: "발급된 연결 키가 담긴 설정 파일을 플러그인 폴더에 넣습니다." },
    { step: "3", title: "원클릭 템플릿 바로 적용", desc: "출석·레벨 축하·양방향 채팅 규칙을 바로 켭니다." },
  ],
  comparisonTable: {
    caption: "기존 운영 방식과 Ru-Beacon 핵심 비교",
    columns: ["비교 항목", "Ru-Beacon", "다중 봇 4-5개 조합", "직접 스크립트 작성"],
    rows: [
      {
        feature: "필요 봇 · 플러그인",
        rubeacon: { status: "ok" as const, text: "봇 1개 + 플러그인 1개" },
        multiBot: { status: "no" as const, text: "봇 4-5개 충돌 관리" },
        customScript: { status: "warn" as const, text: "봇 + 별도 플러그인" },
      },
      {
        feature: "채널 · 역할 ID 설정",
        rubeacon: { status: "ok" as const, text: "화면에서 목록 선택" },
        multiBot: { status: "no" as const, text: "18자리 ID 수동 복붙" },
        customScript: { status: "no" as const, text: "코드에 직접 입력·수정" },
      },
      {
        feature: "출석 버튼 · 신청서",
        rubeacon: { status: "ok" as const, text: "원클릭 템플릿 제공" },
        multiBot: { status: "warn" as const, text: "유료 애드온 · 기능 제한" },
        customScript: { status: "no" as const, text: "직접 코딩 · 유지보수" },
      },
      {
        feature: "위험 명령어 보안",
        rubeacon: { status: "ok" as const, text: "op·stop 원천 차단" },
        multiBot: { status: "warn" as const, text: "콘솔 권한 노출 우려" },
        customScript: { status: "warn" as const, text: "차단 로직 직접 구현" },
      },
      {
        feature: "서버 렉 방지",
        rubeacon: { status: "ok" as const, text: "게임 처리와 분리 실행" },
        multiBot: { status: "warn" as const, text: "플러그인별 편차 큼" },
        customScript: { status: "warn" as const, text: "구현 품질에 의존" },
      },
    ],
  },
  footer: {
    license: "AGPL-3.0 오픈소스",
    disclaimer: "Minecraft는 Mojang AB, Discord는 Discord Inc.의 상표이며 본 프로젝트는 공식 제휴 서비스가 아닙니다.",
    consoleLinkLabel: "대시보드 열기",
  },
} as const;
