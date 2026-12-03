# Start RUYI Grounding service with the PRODUCTION multi engine (title/author/date
# adapters) PLUS the doc_no/anyou head, so 文号 and 多责任者 are both available.
#
# Why this script exists: launching `--engine model` (old court-span BIO) or omitting
# GM_DOC_HEAD silently degrades the run (single responsible party, empty 文号). Models
# were fully migrated to A: (D: is deprecated), so all paths below default to A:.
#
# Usage:  powershell -File .\test\start_grounding_multi.ps1
param(
    [int]$Port = 8100,
    [string]$GroundingRepo = 'A:\workshop-tmp\wt-gm\ruyi-grounding-model',
    [string]$ArtifactsRoot = 'A:\workshop-tmp\spec_poc',
    [string]$L1Root = 'A:\workshop-tmp\l1\qwen3',
    [string]$DocHead = 'A:\workshop-tmp\spec_poc\head_casual13_d',
    [string]$Python = 'C:\ProgramData\Anaconda3\envs\py39ruyi\python.exe'
)

$ErrorActionPreference = 'Stop'

$listener = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($listener) {
    Stop-Process -Id $listener.OwningProcess -Force -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 2
}

$env:PYTHONPATH = 'src'
$env:GM_ARTIFACTS_ROOT = $ArtifactsRoot
$env:GM_L1_ROOT = $L1Root
$env:GM_DOC_HEAD = $DocHead
$env:NO_PROXY = '127.0.0.1,localhost'

Start-Process -FilePath $Python `
    -ArgumentList @('-m', 'grounding_model.service', '--port', "$Port", '--engine', 'multi') `
    -WorkingDirectory $GroundingRepo -WindowStyle Hidden

for ($i = 0; $i -lt 90; $i++) {
    Start-Sleep -Seconds 2
    try {
        $r = Invoke-RestMethod -Uri ("http://127.0.0.1:$Port/ready") -TimeoutSec 5
        if ($r.engine -like 'multi*') {
            Write-Host ("[grounding] engine=" + $r.engine + " port=" + $Port)
            return
        }
    } catch { }
}
throw "Grounding service failed to start on port $Port (expected engine multi)"
