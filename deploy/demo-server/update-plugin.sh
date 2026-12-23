#!/usr/bin/env bash
set -euo pipefail

# GitHub Releases에서 ru-beacon-plugin.jar(latest 또는 지정 RELEASE_TAG)를 무결성 검사 후 원자적 교체함.
REPO="${GITHUB_REPO:-mmmphyun/ru-beacon}"
RELEASE_TAG="${RELEASE_TAG:-latest}"
PLUGIN_DIR="${PLUGIN_DIR:-plugins}"
EXPECTED_SHA256="${EXPECTED_SHA256:-}"
TARGET_JAR="${PLUGIN_DIR}/ru-beacon-plugin.jar"
TMP_JAR="${TARGET_JAR}.download"
BACKUP_JAR="${TARGET_JAR}.bak"

if ! [[ "${REPO}" =~ ^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*/[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*$ ]]; then
    echo "[!] 유효하지 않은 GITHUB_REPO 형식입니다: ${REPO}" >&2
    exit 1
fi
if ! [[ "${RELEASE_TAG}" =~ ^(latest|v[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9]+)*)$ ]]; then
    echo "[!] 유효하지 않은 RELEASE_TAG 형식입니다 (latest 또는 vX.Y.Z): ${RELEASE_TAG}" >&2
    exit 1
fi

if [ "${RELEASE_TAG}" = "latest" ]; then
    DOWNLOAD_URL="https://github.com/${REPO}/releases/latest/download/ru-beacon-plugin.jar"
else
    DOWNLOAD_URL="https://github.com/${REPO}/releases/download/${RELEASE_TAG}/ru-beacon-plugin.jar"
fi

trap 'rm -f "${TMP_JAR}"' EXIT

mkdir -p "${PLUGIN_DIR}"
echo "[*] 다운로드 중: ${DOWNLOAD_URL}"
curl -fsSL -o "${TMP_JAR}" "${DOWNLOAD_URL}"

# 선택적 SHA-256 검증 (지정 시 불일치/검증 도구 부재는 실패 폐쇄)
if [ -n "${EXPECTED_SHA256}" ]; then
    if ! [[ "${EXPECTED_SHA256}" =~ ^[A-Fa-f0-9]{64}$ ]]; then
        echo "[!] EXPECTED_SHA256 형식이 올바르지 않습니다." >&2
        exit 1
    fi
    if command -v sha256sum >/dev/null 2>&1; then
        echo "${EXPECTED_SHA256}  ${TMP_JAR}" | sha256sum -c -
    elif command -v shasum >/dev/null 2>&1; then
        echo "${EXPECTED_SHA256}  ${TMP_JAR}" | shasum -a 256 -c -
    elif command -v python3 >/dev/null 2>&1; then
        python3 - "${TMP_JAR}" "${EXPECTED_SHA256}" << 'PY'
import hashlib, sys
path, expected = sys.argv[1], sys.argv[2].lower()
h = hashlib.sha256()
with open(path, "rb") as f:
    for chunk in iter(lambda: f.read(65536), b""):
        h.update(chunk)
if h.hexdigest() != expected:
    sys.exit("SHA-256 mismatch")
PY
    else
        echo "[!] SHA-256 검증 도구가 없어 중단합니다." >&2
        exit 1
    fi
fi

# 실제 ZIP 엔트리 CRC/무결성 검사 + plugin.yml 존재 확인
if command -v unzip >/dev/null 2>&1; then
    unzip -tq "${TMP_JAR}" >/dev/null
    unzip -Z1 "${TMP_JAR}" | grep -E '^plugin\.yml$' >/dev/null
elif command -v python3 >/dev/null 2>&1; then
    python3 - "${TMP_JAR}" << 'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "r") as zf:
    bad = zf.testzip()
    if bad is not None:
        sys.exit(f"Corrupt zip entry: {bad}")
    if "plugin.yml" not in zf.namelist():
        sys.exit("Missing plugin.yml")
PY
else
    echo "[!] 무결성 검사 도구(unzip 또는 python3)가 없어 중단합니다." >&2
    exit 1
fi

if [ -f "${TARGET_JAR}" ]; then
    cp -f "${TARGET_JAR}" "${BACKUP_JAR}"
fi

mv -f "${TMP_JAR}" "${TARGET_JAR}"
trap - EXIT
echo "[V] ru-beacon-plugin.jar 갱신 완료 (${RELEASE_TAG}). JAR 교체를 반영하려면 서버를 재시작하십시오(예: systemctl restart rubeacon-demo 또는 docker compose restart)."
