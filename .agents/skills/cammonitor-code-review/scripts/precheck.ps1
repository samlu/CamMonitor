# CamMonitor Code Review Mechanical Precheck Script (Windows PowerShell 5.1)
# Collects objective red-flag grep hits and fast config/web checks for Phase 0.

$ErrorActionPreference = "Continue"
$repoRoot = Resolve-Path (Join-Path $PSScriptRoot "..\..\..\..")
Push-Location $repoRoot

try {
    Write-Host "============================================================"
    Write-Host " CamMonitor Code Review Precheck ($(Get-Date -Format 'yyyy-MM-dd HH:mm:ss'))"
    Write-Host "============================================================"

    Write-Host "`n[1/6] Git Status & Diff Summary"
    git status --short
    Write-Host "--- Diff stat ---"
    git diff --stat

    Write-Host "`n[2/6] Concurrency Red Flags: Detached Coroutines & stopListening() in Android"
    Get-ChildItem app\src\main -Recurse -Filter *.kt | Select-String -Pattern "CoroutineScope\(|GlobalScope|stopListening\(" | ForEach-Object {
        Write-Host ("  {0}:{1}: {2}" -f $_.Filename, $_.LineNumber, $_.Line.Trim())
    }

    Write-Host "`n[3/6] Singleton Hot Flows: MutableStateFlow / MutableSharedFlow in data & service"
    Get-ChildItem app\src\main\java\com\a0soft\gphone\camonitor\data,app\src\main\java\com\a0soft\gphone\camonitor\service -Recurse -Filter *.kt |
        Select-String -Pattern "Mutable(State|Shared)Flow" | ForEach-Object {
            Write-Host ("  {0}:{1}: {2}" -f $_.Filename, $_.LineNumber, $_.Line.Trim())
        }

    Write-Host "`n[4/6] Power & Manifest Red Flags (FLAG_KEEP_SCREEN_ON, WifiLock, exported=true, allowBackup)"
    Get-ChildItem app\src\main -Recurse -Include *.kt,*.xml |
        Select-String -Pattern "FLAG_KEEP_SCREEN_ON|WifiLock|android:exported=`"true`"|allowBackup|FLAG_SECURE|ACCESS_LOCAL_NETWORK" | ForEach-Object {
            Write-Host ("  {0}:{1}: {2}" -f $_.Filename, $_.LineNumber, $_.Line.Trim())
        }

    Write-Host "`n[5/6] Web Viewer Config Sync Check"
    node scripts\sync-web-config.mjs --check

    Write-Host "`n[6/6] Web Viewer Unit Tests (Node.js)"
    node --test docs/viewer/test/*.test.js

    Write-Host "`nPrecheck complete."
} finally {
    Pop-Location
}
