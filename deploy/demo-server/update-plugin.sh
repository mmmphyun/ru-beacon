#!/usr/bin/env bash
set -euo pipefail

# GitHub Releases에서 ru-beacon-plugin.jar(latest 또는 지정 RELEASE_TAG)를 무결성 검사 후 원자적 교체함.
REPO="${GITHUB_REPO:-mmmphyun/ru-beacon}"
RELEASE_TAG="${RELEASE_TAG:-latest}"
PLUGIN_DIR="${PLUGIN_DIR:-plugins}"
TARGET_JAR="${PLUGIN_DIR}/ru-beacon-plugin.jar"
TMP_JAR="${TARGET_JAR}.download"
BACKUP_JAR="${TARGET_JAR}.bak"

if [ "${RELEASE_TAG}" = "latest" ]; then
    DOWNLOAD_URL="https://github.com/${REPO}/releases/latest/download/ru-beacon-plugin.jar"
else
    DOWNLOAD_URL="https://github.com/${REPO}/releases/download/${RELEASE_TAG}/ru-beacon-plugin.jar"
fi

mkdir -p "${PLUGIN_DIR}"
echo "[*] 다운로드 중: ${DOWNLOAD_URL}"
curl -fsSL -o "${TMP_JAR}" "${DOWNLOAD_URL}"

# ZIP/JAR 무결성 검사
if command -v unzip >/dev/null 2>&1; then
    unzip -tq "${TMP_JAR}" >/dev/null
elif command -v jar >/dev/null 2>&1; then
    jar tf "${TMP_JAR}" | grep -q "^plugin.yml$"
else
    echo "[!] 무결성 검사 도구(unzip 또는 jar)가 없어 중단합니다." >&2
    rm -f "${TMP_JAR}"
    exit 1
fi

if [ -f "${TARGET_JAR}" ]; then
    cp -f "${TARGET_JAR}" "${BACKUP_JAR}"
fi

mv -f "${TMP_JAR}" "${TARGET_JAR}"
echo "[V] ru-beacon-plugin.jar 갱신 완료 (${RELEASE_TAG}). 서버 재시작 또는 /rubeacon reload로 반영하십시오."
