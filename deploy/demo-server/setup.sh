#!/usr/bin/env bash
set -euo pipefail

# PaperMC Fill v3 API 기반 최신 Paper + ViaVersion + ViaBackwards 셋업 및 config.yml 안전 렌더링 스크립트.
PAPER_VERSION="${PAPER_VERSION:-26.4.1}"
VIA_VERSION="${VIA_VERSION:-5.3.2}"
VIA_BACKWARDS_VERSION="${VIA_BACKWARDS_VERSION:-5.3.2}"
FORCE_RENDER_CONFIG="${FORCE_RENDER_CONFIG:-false}"

verify_sha256() {
    local file="$1"
    local expected="$2"
    if command -v sha256sum >/dev/null 2>&1; then
        echo "${expected}  ${file}" | sha256sum -c -
    elif command -v shasum >/dev/null 2>&1; then
        echo "${expected}  ${file}" | shasum -a 256 -c -
    elif command -v python3 >/dev/null 2>&1; then
        python3 - "${file}" "${expected}" << 'PY'
import hashlib, sys
path, exp = sys.argv[1], sys.argv[2].lower()
h = hashlib.sha256()
with open(path, "rb") as f:
    for chunk in iter(lambda: f.read(65536), b""):
        h.update(chunk)
if h.hexdigest() != exp:
    sys.exit(f"SHA-256 mismatch for {path}")
PY
    else
        echo "[!] SHA-256 검증 도구(sha256sum/shasum/python3)가 없어 중단합니다." >&2
        return 1
    fi
}

load_env_safely() {
    local env_file="$1"
    while IFS= read -r line || [ -n "${line}" ]; do
        line="${line%$'\r'}"
        case "${line}" in
            ""|\#*) continue ;;
        esac
        local key="${line%%=*}"
        local val="${line#*=}"
        case "${key}" in
            RUBEACON_SERVER_URL|RUBEACON_API_BASE_URL|RUBEACON_TENANT_ID|RUBEACON_NETWORK_ID|RUBEACON_INSTANCE_ID|RUBEACON_INSTANCE_TOKEN|PAPER_VERSION|DEMO_JVM_MIN_MEM|DEMO_JVM_MAX_MEM|DEMO_SERVER_PORT|RELEASE_TAG)
                # Docker Compose v2 env_file 규칙과 동일하게 양끝 동일 따옴표만 제거
                if [[ "${val}" =~ ^\".*\"$ ]] || [[ "${val}" =~ ^\'.*\'$ ]]; then
                    val="${val:1:${#val}-2}"
                fi
                # 현재 환경변수가 미설정인 경우에만 .env 리터럴 값을 채움 (셸 평가 없음)
                if [ -z "${!key+x}" ]; then
                    export "${key}=${val}"
                fi
                ;;
        esac
    done < "${env_file}"
}

echo "================================================================================"
echo "[Ru-Beacon] 데모 서버 번들 셋업 (Paper ${PAPER_VERSION} + ViaVersion/ViaBackwards)"
echo "================================================================================"

mkdir -p plugins/RuBeaconPlugin

# 1. PaperMC Fill v3 API로 최신 빌드 조회·다운로드 및 SHA-256 필수 검증
if [ ! -f "paper.jar" ]; then
    echo "[*] Paper ${PAPER_VERSION} 빌드 메타데이터 조회 중..."
    META_JSON="$(curl -fsSL "https://fill.papermc.io/v3/projects/paper/versions/${PAPER_VERSION}/builds")"
    read -r PAPER_URL PAPER_SHA256 < <(python3 -c '
import json, sys
builds = json.loads(sys.stdin.read())
latest = max(builds, key=lambda b: b["id"])
dl = latest["downloads"]["server:default"]
print(dl["url"], dl["checksums"]["sha256"])
' <<< "${META_JSON}")
    echo "[*] Paper ${PAPER_VERSION} 다운로드 중..."
    curl -fsSL -o paper.jar.tmp "${PAPER_URL}"
    if ! verify_sha256 paper.jar.tmp "${PAPER_SHA256}"; then
        rm -f paper.jar.tmp
        exit 1
    fi
    mv -f paper.jar.tmp paper.jar
fi

# 2. ViaVersion / ViaBackwards 다운로드 (멀티버전 클라이언트 접속 지원)
if [ ! -f "plugins/ViaVersion.jar" ]; then
    echo "[*] ViaVersion ${VIA_VERSION} 다운로드 중..."
    curl -fsSL -o "plugins/ViaVersion.jar" \
        "https://hangarcdn.papermc.io/plugins/ViaVersion/ViaVersion/versions/${VIA_VERSION}/PAPER/ViaVersion-${VIA_VERSION}.jar" \
        || echo "[!] ViaVersion 자동 다운로드 실패: 수동 배치가 필요합니다."
fi
if [ ! -f "plugins/ViaBackwards.jar" ]; then
    echo "[*] ViaBackwards ${VIA_BACKWARDS_VERSION} 다운로드 중..."
    curl -fsSL -o "plugins/ViaBackwards.jar" \
        "https://hangarcdn.papermc.io/plugins/ViaVersion/ViaBackwards/versions/${VIA_BACKWARDS_VERSION}/PAPER/ViaBackwards-${VIA_BACKWARDS_VERSION}.jar" \
        || echo "[!] ViaBackwards 자동 다운로드 실패: 수동 배치가 필요합니다."
fi

# 3. ru-beacon-plugin.jar 복사 (로컬 빌드 산출물 존재 시)
if [ -f "../../minecraft-plugin/build/libs/ru-beacon-plugin.jar" ]; then
    echo "[*] 로컬 빌드 ru-beacon-plugin.jar 복사 중..."
    cp -f "../../minecraft-plugin/build/libs/ru-beacon-plugin.jar" "plugins/ru-beacon-plugin.jar"
fi

# 4. .env 안전 파싱 및 config.yml.example 기반 원자적 렌더링 (umask 077, YAML 이스케이프)
if [ -f ".env" ]; then
    load_env_safely ".env"
fi

TARGET_CFG="plugins/RuBeaconPlugin/config.yml"
TEMPLATE_CFG="plugins/RuBeaconPlugin/config.yml.example"
if [ -f "${TEMPLATE_CFG}" ] && { [ ! -f "${TARGET_CFG}" ] || [ "${FORCE_RENDER_CONFIG}" = "true" ]; }; then
    : "${RUBEACON_SERVER_URL:?RUBEACON_SERVER_URL 환경변수가 필요합니다 (.env 확인)}"
    : "${RUBEACON_TENANT_ID:?RUBEACON_TENANT_ID 환경변수가 필요합니다 (.env 확인)}"
    : "${RUBEACON_NETWORK_ID:?RUBEACON_NETWORK_ID 환경변수가 필요합니다 (.env 확인)}"
    : "${RUBEACON_INSTANCE_ID:=paper_demo_01}"
    : "${RUBEACON_INSTANCE_TOKEN:?RUBEACON_INSTANCE_TOKEN 환경변수가 필요합니다 (.env 확인)}"
    : "${RUBEACON_API_BASE_URL:=}"
    export RUBEACON_SERVER_URL RUBEACON_API_BASE_URL RUBEACON_TENANT_ID RUBEACON_NETWORK_ID RUBEACON_INSTANCE_ID RUBEACON_INSTANCE_TOKEN
    (
        umask 077
        trap 'rm -f "${TARGET_CFG}.tmp"' EXIT
        awk '
            function yaml_escape(s,    out) {
                if (s ~ /[[:cntrl:]]/) {
                    print "[!] 환경변수에 제어 문자가 포함되어 중단합니다." > "/dev/stderr"
                    exit 1
                }
                out = s
                gsub(/\\/, "\\\\", out)
                gsub(/"/, "\\\"", out)
                return out
            }
            function replace_once_pass(src, pat, val,    out, rest, pos) {
                out = ""
                rest = src
                while ((pos = index(rest, pat)) > 0) {
                    out = out substr(rest, 1, pos - 1) val
                    rest = substr(rest, pos + length(pat))
                }
                return out rest
            }
            {
                line = $0
                keys[1] = "RUBEACON_SERVER_URL"; keys[2] = "RUBEACON_API_BASE_URL"
                keys[3] = "RUBEACON_TENANT_ID"; keys[4] = "RUBEACON_NETWORK_ID"
                keys[5] = "RUBEACON_INSTANCE_ID"; keys[6] = "RUBEACON_INSTANCE_TOKEN"
                for (i = 1; i <= 6; i++) {
                    k = keys[i]; pat = "${" k "}"; val = yaml_escape(ENVIRON[k])
                    line = replace_once_pass(line, pat, val)
                }
                print line
            }
        ' "${TEMPLATE_CFG}" > "${TARGET_CFG}.tmp"
        mv -f "${TARGET_CFG}.tmp" "${TARGET_CFG}"
        trap - EXIT
    )
    echo "[*] config.yml 렌더링 완료 (0600)"
fi

# 5. eula.txt 동의 및 run.sh 생성
echo "eula=true" > eula.txt

cat << 'EOF' > run.sh
#!/usr/bin/env bash
set -euo pipefail
exec java -Xms${DEMO_JVM_MIN_MEM:-2G} -Xmx${DEMO_JVM_MAX_MEM:-3G} \
  -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 \
  -XX:+UnlockExperimentalVMOptions -XX:+DisableExplicitGC -XX:+AlwaysPreTouch \
  -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1ReservePercent=20 \
  -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4 -XX:InitiatingHeapOccupancyPercent=15 \
  -XX:G1MixedGCLiveThresholdPercent=90 -XX:G1RSetUpdatingPauseTimePercent=5 \
  -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem -XX:MaxTenuringThreshold=1 \
  -jar paper.jar --nogui
EOF
chmod +x run.sh

echo "[V] 셋업 완료! ./run.sh 또는 docker compose up -d 로 실행하십시오."
