#Requires -Version 5.1
<#
.SYNOPSIS
    OCI 2-Node K3s 벤치마크(실측 A/B) 및 사후 증거 채증·원복 자동화 스크립트.
    .env.oci.local에서 접속 정보를 읽어 실행하고, 결과 파일에는 모든 공용 IP를 <OCI_PUBLIC_IP>로 마스킹하여 저장한다.
#>
Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $repoRoot ".env.oci.local"
$loadTestDir = Join-Path $repoRoot "deploy/load-test"
$resultsDir = Join-Path $loadTestDir "results"

if (-not (Test-Path $envFile)) {
    Write-Error "환경변수 파일이 없습니다: $envFile"
    exit 1
}

$envMap = @{}
Get-Content $envFile -Encoding UTF8 | ForEach-Object {
    if ($_ -match '^\s*([^#=]+?)\s*=\s*(.+?)\s*$') {
        $envMap[$matches[1].Trim()] = $matches[2].Trim().Trim('"').Trim("'")
    }
}

$nodeIp = $envMap["OCI_NODE1_IP"]
$sshUser = if ($envMap.ContainsKey("OCI_SSH_USER") -and $envMap["OCI_SSH_USER"]) { $envMap["OCI_SSH_USER"] } else { "ubuntu" }

if ([string]::IsNullOrWhiteSpace($nodeIp)) {
    Write-Error ".env.oci.local 파일에 OCI_NODE1_IP 값이 비어 있습니다."
    exit 1
}

New-Item -ItemType Directory -Force -Path $resultsDir | Out-Null

# 마스킹 대상 공용 IP 목록 수집 (Node 1 IP + 클러스터 전체 ExternalIP)
$script:PublicIpsToMask = [System.Collections.Generic.HashSet[string]]::new()
[void]$script:PublicIpsToMask.Add($nodeIp)

function Invoke-OciSsh {
    param([Parameter(Mandatory = $true)][string]$RemoteCommand)
    # Windows PowerShell 파이프의 UTF-8 BOM 및 CR(\r) 유입을 막기 위해 Base64(UTF-8 No-BOM, LF)로 전달
    $unixCmd = ($RemoteCommand -replace "`r`n", "`n").TrimEnd("`r", "`n") + "`n"
    $bytes = [System.Text.UTF8Encoding]::new($false).GetBytes($unixCmd)
    $b64 = [Convert]::ToBase64String($bytes)

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = & ssh -o BatchMode=yes -o ConnectTimeout=15 -o ServerAliveInterval=15 "$sshUser@$nodeIp" "echo $b64 | base64 -d | bash" 2>&1
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $prevEap
    }
    $text = ($output | ForEach-Object { $_.ToString() }) -join "`n"
    return [pscustomobject]@{
        ExitCode = $exitCode
        Output   = $text
    }
}

function Invoke-NativeCapture {
    param(
        [Parameter(Mandatory = $true)][scriptblock]$CommandBlock
    )
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = & $CommandBlock 2>&1
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $prevEap
    }
    return [pscustomobject]@{
        ExitCode = $exitCode
        Output   = (($output | ForEach-Object { $_.ToString() }) -join "`n")
    }
}

function Protect-OutputText {
    param([AllowEmptyString()][string]$Text)
    if ([string]::IsNullOrEmpty($Text)) { return "" }
    $masked = $Text
    foreach ($ip in $script:PublicIpsToMask) {
        if (-not [string]::IsNullOrWhiteSpace($ip)) {
            $masked = $masked -replace [regex]::Escape($ip), "<OCI_PUBLIC_IP>"
        }
    }
    $masked = [regex]::Replace($masked, '(?i)(api|dashboard)\.\d{1,3}(?:\.\d{1,3}){3}\.sslip\.io', '$1.<OCI_PUBLIC_IP>.sslip.io')
    return $masked
}

function Save-MaskedFile {
    param(
        [Parameter(Mandatory = $true)][string]$FileName,
        [AllowEmptyString()][string]$Content
    )
    $path = Join-Path $resultsDir $FileName
    $masked = Protect-OutputText -Text $Content
    [System.IO.File]::WriteAllText($path, $masked, [System.Text.UTF8Encoding]::new($false))
    Write-Host "[SAVED] $path"
}

Write-Host "=== [Step 0] 클러스터 ExternalIP 목록 수집 ==="
$extIpRes = Invoke-OciSsh -RemoteCommand @'
sudo k3s kubectl get nodes -o jsonpath='{.items[*].status.addresses[?(@.type=="ExternalIP")].address}'
'@
if ($extIpRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($extIpRes.Output)) {
    foreach ($foundIp in ($extIpRes.Output -split '\s+')) {
        if ($foundIp -match '^\d{1,3}(\.\d{1,3}){3}$') {
            [void]$script:PublicIpsToMask.Add($foundIp)
        }
    }
}

Write-Host "=== [Step 1] 클러스터 및 엔드포인트 사전 점검 ==="
$preflightCmd = @'
echo "=== TIMESTAMP (UTC / KST) ==="
TZ=Asia/Seoul date '+%Y-%m-%d %H:%M:%S %Z'
echo "=== NODES ==="
sudo k3s kubectl get nodes -o wide
echo "=== PODS (ru-beacon) ==="
sudo k3s kubectl get pods -n ru-beacon -o wide
echo "=== PODS (database) ==="
sudo k3s kubectl get pods -n database -o wide
echo "=== INGRESS ==="
sudo k3s kubectl get ingress -n ru-beacon -o wide
echo "=== KEDA ==="
sudo k3s kubectl get scaledobject,hpa -n ru-beacon 2>&1
echo "=== HELM RELEASES (Secrets) ==="
sudo k3s kubectl get secrets -n ru-beacon -l owner=helm 2>&1
echo "=== DEPLOYMENTS ==="
sudo k3s kubectl get deploy -n ru-beacon -o custom-columns=NAME:.metadata.name,IMAGE:.spec.template.spec.containers[0].image,REPLICAS:.spec.replicas
echo "=== CONFIGMAP (ru-beacon-config) ==="
sudo k3s kubectl get configmap ru-beacon-config -n ru-beacon -o yaml
'@
$preflightRes = Invoke-OciSsh -RemoteCommand $preflightCmd
if ($preflightRes.ExitCode -ne 0) {
    Save-MaskedFile -FileName "01-preflight.txt" -Content $preflightRes.Output
    Write-Error "OCI 사전 점검 SSH 명령 실패 (ExitCode: $($preflightRes.ExitCode))"
    exit 1
}

# Ingress 호스트 및 TLS 여부 기반 타깃 URL 결정
$hostQuery = Invoke-OciSsh -RemoteCommand @'
sudo k3s kubectl get ingress -n ru-beacon -o jsonpath='{.items[0].spec.rules[0].host}'
'@
$tlsQuery = Invoke-OciSsh -RemoteCommand @'
sudo k3s kubectl get ingress -n ru-beacon -o jsonpath='{.items[0].spec.tls[0].secretName}'
'@
$ingressHost = $hostQuery.Output.Trim()
$tlsSecret = $tlsQuery.Output.Trim()
if ([string]::IsNullOrWhiteSpace($ingressHost)) {
    $ingressHost = "api.$nodeIp.sslip.io"
}
$scheme = if ([string]::IsNullOrWhiteSpace($tlsSecret)) { "http" } else { "https" }
$targetUrl = "${scheme}://${ingressHost}"

$probeRes = Invoke-NativeCapture -CommandBlock { & curl.exe -sI --max-time 10 "$targetUrl/healthz" }
$preflightFull = $preflightRes.Output + "`n=== TARGET URL PROBE (/healthz) ===`nTarget: $targetUrl`n$($probeRes.Output)"
Save-MaskedFile -FileName "01-preflight.txt" -Content $preflightFull

$dateRes = Invoke-OciSsh -RemoteCommand "TZ=Asia/Seoul date +%F"
$rewardDate = ($dateRes.Output -split "`n")[-1].Trim()
if ($rewardDate -notmatch '^\d{4}-\d{2}-\d{2}$') {
    $rewardDate = (Get-Date).ToString("yyyy-MM-dd")
}
$tenantId = "tenant_sre_$(Get-Date -Format 'yyyyMMddHHmmss')"

$shouldRevert = $false
try {
    Write-Host "=== [Step 2] ConfigMap ENABLE_SIMULATION=true 적용 및 롤아웃 ==="
    $enableCmd = @'
sudo k3s kubectl patch configmap ru-beacon-config -n ru-beacon --type merge -p '{"data":{"ENABLE_SIMULATION":"true"}}'
sudo k3s kubectl set env -n ru-beacon deploy/ru-beacon-api ENABLE_SIMULATION- 2>/dev/null || true
sudo k3s kubectl rollout restart -n ru-beacon deploy/ru-beacon-api
sudo k3s kubectl rollout status -n ru-beacon deploy/ru-beacon-api --timeout=120s
'@
    $enableRes = Invoke-OciSsh -RemoteCommand $enableCmd
    $shouldRevert = $true
    if ($enableRes.ExitCode -ne 0) {
        throw "ENABLE_SIMULATION=true 적용 실패: $(Protect-OutputText $enableRes.Output)"
    }
    Start-Sleep -Seconds 3

    Write-Host "=== [Step 3] 실측 A: 1,000 RPS 2-Tier Redis Lua Admission Control (TENANT_ID=$tenantId) ==="
    $summaryContainerPath = "/scripts/results/02-k6-1000rps-summary.json"
    $summaryHostPath = Join-Path $resultsDir "02-k6-1000rps-summary.json"
    if (Test-Path $summaryHostPath) { Remove-Item $summaryHostPath -Force }

    $k6Res = Invoke-NativeCapture -CommandBlock {
        & docker run --rm -v "${loadTestDir}:/scripts" grafana/k6:latest run `
            -e NETWORK_ENV=cloud `
            -e API_BASE_URL="$targetUrl" `
            -e TENANT_ID="$tenantId" `
            --summary-export="$summaryContainerPath" `
            /scripts/k6-concurrency-benchmark.js
    }
    Save-MaskedFile -FileName "02-k6-1000rps-console.txt" -Content "TARGET_URL=$targetUrl`nTENANT_ID=$tenantId`nREWARD_DATE=$rewardDate`nEXIT_CODE=$($k6Res.ExitCode)`n`n$($k6Res.Output)"

    if (Test-Path $summaryHostPath) {
        $rawSummary = Get-Content $summaryHostPath -Raw -Encoding UTF8
        Save-MaskedFile -FileName "02-k6-1000rps-summary.json" -Content $rawSummary
    }

    Write-Host "=== [Step 4] 실측 A 사후 채증 4종 ==="
    $postCmd = @"
echo "=== 1. REDIS QUOTA SCARD ==="
echo "KEY=quota:${tenantId}:${rewardDate}:players"
sudo k3s kubectl exec -n database deploy/redis-master -- redis-cli SCARD "quota:${tenantId}:${rewardDate}:players"
echo "=== 2. REDIS STREAMS XLEN & XINFO GROUPS ==="
echo "STREAM=stream:events:${tenantId}"
sudo k3s kubectl exec -n database deploy/redis-master -- redis-cli XLEN "stream:events:${tenantId}"
sudo k3s kubectl exec -n database deploy/redis-master -- redis-cli XINFO GROUPS "stream:events:${tenantId}" 2>&1 || true
echo "=== 3. POSTGRESQL STAT & ROW COUNTS ==="
sudo k3s kubectl exec -n database deploy/postgres-postgresql -- psql -U rubeacon_app -d rubeacon -c "SELECT state, count(*) FROM pg_stat_activity WHERE datname='rubeacon' GROUP BY state;" -c "SELECT count(*) AS attendance_quotas_count FROM attendance_quotas;" -c "SELECT count(*) AS reward_reservations_count FROM reward_reservations;" -c "SELECT count(*) AS audit_logs_count FROM audit_logs;" 2>&1
echo "=== 4. KUBECTL GET PODS -A ==="
sudo k3s kubectl get pods -A
"@
    $postRes = Invoke-OciSsh -RemoteCommand $postCmd
    $metricsRes = Invoke-NativeCapture -CommandBlock { & curl.exe -s --max-time 10 "$targetUrl/metrics" }
    $hikariLines = (($metricsRes.Output -split "`n") | Where-Object { $_ -match '^hikaricp_' }) -join "`n"
    if ([string]::IsNullOrWhiteSpace($hikariLines)) {
        $hikariLines = "(hikaricp_ 메트릭 미노출 또는 빈 응답)"
    }
    $postFull = $postRes.Output + "`n=== 5. API /metrics (hikaricp_*) ===`n$hikariLines"
    Save-MaskedFile -FileName "03-post-evidence.txt" -Content $postFull

    Write-Host "=== [Step 5] 실측 B: KEDA 워커 스케일아웃 실증 (stream:events:default) ==="
    $kedaBefore = Invoke-OciSsh -RemoteCommand "sudo k3s kubectl get scaledobject,hpa,pods -n ru-beacon && sudo k3s kubectl exec -n database deploy/redis-master -- redis-cli XLEN stream:events:default"
    $kedaJs = @'
import http from 'k6/http';
import { check } from 'k6';
export const options = {
  scenarios: {
    keda_burst: {
      executor: 'shared-iterations',
      vus: 50,
      iterations: 250,
      maxDuration: '30s',
    },
  },
};
export default function () {
  const payload = JSON.stringify({
    event_id: `keda_${Date.now()}_${__VU}_${__ITER}`,
    event_type: 'minecraft.player.interact',
    source: 'MINECRAFT_BACKEND',
    tenant_id: 'default',
    minecraft_network_id: 'net_sre_keda',
    timestamp: new Date().toISOString(),
    correlation_id: `keda-trace-${__VU}-${__ITER}`,
    idempotency_key: `keda-idem-${Date.now()}-${__VU}-${__ITER}`,
    version: 1,
    payload: { action: 'GENERAL_EVENT' }
  });
  const res = http.post(`${__ENV.API_BASE_URL}/api/v1/events/simulate`, payload, {
    headers: { 'Content-Type': 'application/json', 'X-Tenant-Id': 'default' },
    timeout: '3s',
  });
  check(res, { 'accepted 202': (r) => r.status === 202 });
}
'@
    $kedaRunRes = Invoke-NativeCapture -CommandBlock {
        $kedaJs | & docker run --rm -i -e API_BASE_URL="$targetUrl" grafana/k6:latest run -
    }

    $kedaSnapshots = [System.Text.StringBuilder]::new()
    [void]$kedaSnapshots.AppendLine("=== BEFORE BURST ===")
    [void]$kedaSnapshots.AppendLine($kedaBefore.Output)
    [void]$kedaSnapshots.AppendLine("=== K6 BURST OUTPUT (250 GENERAL_EVENT -> TENANT=default) ===")
    [void]$kedaSnapshots.AppendLine($kedaRunRes.Output)

    foreach ($waitSec in @(5, 15, 15)) {
        Start-Sleep -Seconds $waitSec
        $snapCmd = "TZ=Asia/Seoul date '+%H:%M:%S' && sudo k3s kubectl exec -n database deploy/redis-master -- redis-cli XLEN stream:events:default && (sudo k3s kubectl exec -n database deploy/redis-master -- redis-cli XINFO GROUPS stream:events:default 2>&1 || true) && sudo k3s kubectl get scaledobject,hpa,pods -n ru-beacon"
        $snap = Invoke-OciSsh -RemoteCommand $snapCmd
        [void]$kedaSnapshots.AppendLine("=== SNAPSHOT (+${waitSec}s) ===")
        [void]$kedaSnapshots.AppendLine($snap.Output)
    }
    Save-MaskedFile -FileName "04-keda-scaleout-evidence.txt" -Content $kedaSnapshots.ToString()
}
finally {
    if ($shouldRevert) {
        Write-Host "=== [Step 6] ConfigMap ENABLE_SIMULATION=false 즉시 원복 및 차단 검증 ==="
        $revertCmd = @'
sudo k3s kubectl patch configmap ru-beacon-config -n ru-beacon --type merge -p '{"data":{"ENABLE_SIMULATION":"false"}}'
sudo k3s kubectl set env -n ru-beacon deploy/ru-beacon-api ENABLE_SIMULATION- 2>/dev/null || true
sudo k3s kubectl rollout restart -n ru-beacon deploy/ru-beacon-api
sudo k3s kubectl rollout status -n ru-beacon deploy/ru-beacon-api --timeout=120s
sudo k3s kubectl get configmap ru-beacon-config -n ru-beacon -o jsonpath='{.data.ENABLE_SIMULATION}'
echo ""
'@
        $revertRes = Invoke-OciSsh -RemoteCommand $revertCmd
        Start-Sleep -Seconds 3
        $probeRevert = Invoke-NativeCapture -CommandBlock { & curl.exe -s -o NUL -w "%{http_code}" -X POST -H "Content-Type: application/json" -d "{}" --max-time 10 "$targetUrl/api/v1/events/simulate" }
        $revertText = "REVERT_EXIT=$($revertRes.ExitCode)`n$($revertRes.Output)`nPOST_SIMULATE_HTTP_STATUS=$($probeRevert.Output)"
        Save-MaskedFile -FileName "05-revert-check.txt" -Content $revertText
    }
}

Write-Host "=== 완료: deploy/load-test/results/ 파일 생성 및 IP 마스킹 종료 ==="
