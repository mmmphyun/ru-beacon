@echo off
chcp 65001 > nul
setlocal enabledelayedexpansion
if not defined PAPER_VERSION set PAPER_VERSION=26.4.1
if not defined VIA_VERSION set VIA_VERSION=5.3.2
if not defined VIA_BACKWARDS_VERSION set VIA_BACKWARDS_VERSION=5.3.2

echo ================================================================================
echo [Ru-Beacon] 데모 서버 번들 셋업 (Paper %PAPER_VERSION% + ViaVersion/ViaBackwards)
echo ================================================================================

if not exist "plugins" mkdir plugins
if not exist "plugins\RuBeaconPlugin" mkdir "plugins\RuBeaconPlugin"

REM 1. PaperMC Fill v3 API로 최신 빌드 다운로드 및 SHA-256 검증
if not exist "paper.jar" (
    echo [*] Paper %PAPER_VERSION% 다운로드 및 SHA-256 검증 중...
    powershell -NoProfile -Command "$ErrorActionPreference='Stop'; $b = Invoke-RestMethod 'https://fill.papermc.io/v3/projects/paper/versions/%PAPER_VERSION%/builds'; $l = $b | Sort-Object id -Descending | Select-Object -First 1; $dl = $l.downloads.'server:default'; Invoke-WebRequest -Uri $dl.url -OutFile 'paper.jar'; $h = (Get-FileHash 'paper.jar' -Algorithm SHA256).Hash.ToLower(); if ($h -ne $dl.checksums.sha256.ToLower()) { Remove-Item 'paper.jar'; throw 'SHA256 mismatch' }"
    if errorlevel 1 exit /b 1
)

REM 2. ViaVersion / ViaBackwards 다운로드
if not exist "plugins\ViaVersion.jar" (
    echo [*] ViaVersion %VIA_VERSION% 다운로드 중...
    curl -fsSL -o "plugins\ViaVersion.jar" "https://hangarcdn.papermc.io/plugins/ViaVersion/ViaVersion/versions/%VIA_VERSION%/PAPER/ViaVersion-%VIA_VERSION%.jar" || echo [!] ViaVersion 수동 배치 필요
)
if not exist "plugins\ViaBackwards.jar" (
    echo [*] ViaBackwards %VIA_BACKWARDS_VERSION% 다운로드 중...
    curl -fsSL -o "plugins\ViaBackwards.jar" "https://hangarcdn.papermc.io/plugins/ViaVersion/ViaBackwards/versions/%VIA_BACKWARDS_VERSION%/PAPER/ViaBackwards-%VIA_BACKWARDS_VERSION%.jar" || echo [!] ViaBackwards 수동 배치 필요
)

REM 3. ru-beacon-plugin.jar 복사
if exist "..\..\minecraft-plugin\build\libs\ru-beacon-plugin.jar" (
    echo [*] 로컬 빌드 ru-beacon-plugin.jar 복사 중...
    copy /Y "..\..\minecraft-plugin\build\libs\ru-beacon-plugin.jar" "plugins\ru-beacon-plugin.jar" > nul
)

REM 4. config.yml.example 안내 (평문 시크릿 기본 파일 미생성)
if not exist "plugins\RuBeaconPlugin\config.yml" (
    echo [!] plugins\RuBeaconPlugin\config.yml.example 을 참고해 환경변수 또는 로컬 config.yml 을 구성하십시오.
)

REM 5. eula.txt 동의 및 run.bat 생성
echo eula=true> eula.txt
echo @echo off > run.bat
echo java -Xms2G -Xmx3G -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 -XX:+UnlockExperimentalVMOptions -XX:+DisableExplicitGC -XX:+AlwaysPreTouch -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4 -XX:InitiatingHeapOccupancyPercent=15 -XX:G1MixedGCLiveThresholdPercent=90 -XX:G1RSetUpdatingPauseTimePercent=5 -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem -XX:MaxTenuringThreshold=1 -jar paper.jar --nogui >> run.bat
echo pause >> run.bat

echo [V] 셋업 완료! config.yml 설정 후 run.bat 을 실행하십시오.
