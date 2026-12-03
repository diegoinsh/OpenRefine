<#
.SYNOPSIS
  测试环境一键启动：沙箱三服务 + 生产三服务 + Grounding 服务（8100，multi 引擎）。

.DESCRIPTION
  端口约定（与 .trae/rules 一致，沙箱必须与生产错开）：
    生产  OR 3333 / RCP 8090 / AIMP 7998，OR 数据 %APPDATA%\JinRefine，
          RCP 数据 C:\ProgramData\JinRefine\data\platform
    沙箱  OR 3335 / RCP 8092 / AIMP 7999，数据 A:\workshop-tmp\wt-gm\{data-systest,rcp-data}
    Grounding  8100（--engine multi；回归 run_batch_extraction.ps1 要求 multi*）

  代码来源（-CodeRoot）：
    sandbox（默认）A:\workshop-tmp\wt-gm\{OpenRefine,ruyi-aimp,ruyi-capability-platform}
    prod           G:\workshop\RUYI\{...}（用最新已提交代码验证时选它）

  数据来源：
    -Profile sandbox           沙箱数据（默认）
    -Profile sandbox -ProdData 沙箱端口 + 生产数据（在生产数据上跑测试用）
    也可用 -OrDataDir / -RcpDataDir 精确指定。

  已占用端口自动跳过；日志落在 -LogDir（默认 A:\workshop-tmp\svc\logs）。

.PARAMETER Profile
  both（默认）| prod | sandbox

.PARAMETER ProdData
  仅作用于 sandbox 服务：OR/RCP 改用生产数据目录，端口仍是 3335/8092。

.PARAMETER CodeRoot
  sandbox（默认，A 盘工作区）| prod（G 盘工作区）

.PARAMETER GroundingRepo
  sandbox（默认，A 盘克隆）| g（G 盘工作区，当前已提交且干净）

.PARAMETER AimpEngine
  grounding（默认，写 local_config.yaml）/ ollama（不动本地覆盖文件，回退受控配置）

.PARAMETER SkipGrounding
  不启动 8100。

.PARAMETER Stop
  停止沙箱三服务与 Grounding（3335/8092/7999/8100），不动生产。

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\test\start_test_env.ps1 -Profile sandbox
  powershell -ExecutionPolicy Bypass -File .\test\start_test_env.ps1 -Profile sandbox -ProdData
  powershell -ExecutionPolicy Bypass -File .\test\start_test_env.ps1 -Profile sandbox -CodeRoot prod
  powershell -ExecutionPolicy Bypass -File .\test\start_test_env.ps1 -Stop
#>
param(
    [ValidateSet('both', 'prod', 'sandbox')]
    [string]$Profile = 'both',
    [switch]$ProdData,
    [ValidateSet('sandbox', 'prod')]
    [string]$CodeRoot = 'sandbox',
    [switch]$SkipGrounding,
    [switch]$Stop,
    [ValidateSet('sandbox', 'g')]
    [string]$GroundingRepo = 'sandbox',
    [ValidateSet('grounding', 'ollama')]
    [string]$AimpEngine = 'grounding',
    [string]$OrDataDir = '',
    [string]$RcpDataDir = '',
    [string]$SandboxRoot = 'A:\workshop-tmp\wt-gm',
    [string]$LogDir = 'A:\workshop-tmp\svc\logs',
    [string]$Root = ''
)

$ErrorActionPreference = 'Stop'

# ---------------- 路径与可执行文件 ----------------
$Py = 'C:\ProgramData\Anaconda3\envs\py39ruyi\python.exe'
$JavaCandidates = @(
    $(if ($env:RUYI_JAVA_HOME) { Join-Path $env:RUYI_JAVA_HOME 'bin\java.exe' }),
    'D:\Program Files\jdk-17.0.1\bin\java.exe',
    'C:\Program Files\Java\jdk-17.0.1\bin\java.exe'
) | Where-Object { $_ -and (Test-Path $_) }
$Java = $JavaCandidates | Select-Object -First 1
$PowerShellExe = (Get-Command powershell.exe).Source

# 本脚本可能在 OpenRefine\test 或 ruyi-capability-platform\test 下：两者上两级都是 RUYI 根
if (-not $Root) { $Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path }

$G_OR = Join-Path $Root 'OpenRefine'
$G_AIMP = Join-Path $Root 'ruyi-aimp'
$G_RCP = Join-Path $Root 'ruyi-capability-platform'
$G_GM = Join-Path $Root 'ruyi-grounding-model'
$G_SHARED = Join-Path $G_RCP 'data\shared'

$A_ROOT = $SandboxRoot
$A_OR = Join-Path $A_ROOT 'OpenRefine'
$A_AIMP = Join-Path $A_ROOT 'ruyi-aimp'
$A_RCP = Join-Path $A_ROOT 'ruyi-capability-platform'
$A_GM = Join-Path $A_ROOT 'ruyi-grounding-model'
$A_SHARED = Join-Path $A_ROOT 'shared'
$A_GM_ARTIFACTS = 'A:\workshop-tmp\spec_poc'
$A_GM_L1 = 'A:\workshop-tmp\l1\qwen3'
$A_GM_DOC_HEAD = 'A:\workshop-tmp\spec_poc\head_casual13_d'

# 代码来源（沙箱段）
if ($CodeRoot -eq 'prod') {
    $SBX_OR = $G_OR; $SBX_AIMP = $G_AIMP; $SBX_RCP = $G_RCP
}
else {
    $SBX_OR = $A_OR; $SBX_AIMP = $A_AIMP; $SBX_RCP = $A_RCP
}

# 数据来源（沙箱段）
if ($ProdData) {
    $SBX_OR_DATA = Join-Path $env:APPDATA 'JinRefine'
    $SBX_RCP_DATA = Join-Path $env:ProgramData 'JinRefine\data\platform'
    $SBX_SHARED = $G_SHARED
}
else {
    $SBX_OR_DATA = Join-Path $A_ROOT 'data-systest'
    $SBX_RCP_DATA = Join-Path $A_ROOT 'rcp-data'
    $SBX_SHARED = $A_SHARED
}
if ($OrDataDir) { $SBX_OR_DATA = $OrDataDir }
if ($RcpDataDir) { $SBX_RCP_DATA = $RcpDataDir }

$Ports = @{
    ProdOr = 3333; ProdRcp = 8090; ProdAimp = 7998
    SbxOr = 3335; SbxRcp = 8092; SbxAimp = 7999
    Grounding = 8100
}

# ---------------- 小工具 ----------------
function Test-Port([int]$Port) {
    return [bool](Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
}

function Wait-Port([int]$Port, [int]$TimeoutSec = 180) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
        if (Test-Port $Port) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

function Wait-Url([string]$Url, [int]$TimeoutSec = 300) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
        try {
            $r = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 5
            if ($r.StatusCode -eq 200) { return $true }
        }
        catch { }
        Start-Sleep -Seconds 2
    }
    return $false
}

function Start-Svc {
    param(
        [string]$Name,
        [string]$File,
        [string[]]$ArgList,
        [string]$WorkDir,
        [hashtable]$EnvMap = @{},
        [int]$Port = 0,
        [int]$WaitSec = 180
    )
    if (Test-Port $Port) {
        Write-Host ("[跳过] {0} 已在端口 {1} 运行" -f $Name, $Port) -ForegroundColor DarkGray
        return
    }
    if (-not (Test-Path $File)) {
        Write-Host ("[错误] {0} 可执行文件不存在：{1}" -f $Name, $File) -ForegroundColor Red
        return
    }
    if ($WorkDir -and -not (Test-Path $WorkDir)) {
        Write-Host ("[错误] {0} 工作目录不存在：{1}" -f $Name, $WorkDir) -ForegroundColor Red
        return
    }
    New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
    $stdout = Join-Path $LogDir ("{0}.out.log" -f $Name)
    $stderr = Join-Path $LogDir ("{0}.err.log" -f $Name)

    $saved = @{}
    foreach ($k in $EnvMap.Keys) {
        $saved[$k] = [Environment]::GetEnvironmentVariable($k, 'Process')
        [Environment]::SetEnvironmentVariable($k, [string]$EnvMap[$k], 'Process')
    }
    try {
        $proc = Start-Process -FilePath $File -ArgumentList $ArgList -WorkingDirectory $WorkDir `
            -RedirectStandardOutput $stdout -RedirectStandardError $stderr -WindowStyle Hidden -PassThru
    }
    finally {
        foreach ($k in $EnvMap.Keys) {
            [Environment]::SetEnvironmentVariable($k, $saved[$k], 'Process')
        }
    }
    Write-Host ("[启动] {0} PID={1} 端口={2} 日志={3}" -f $Name, $proc.Id, $Port, $stdout) -ForegroundColor Cyan
    if ($Port -gt 0) {
        if (Wait-Port $Port $WaitSec) {
            Write-Host ("[就绪] {0} http://127.0.0.1:{1}" -f $Name, $Port) -ForegroundColor Green
        }
        else {
            Write-Host ("[警告] {0} 在 {1}s 内未监听 {2}，请查看 {3} / {4}" -f $Name, $WaitSec, $Port, $stdout, $stderr) -ForegroundColor Yellow
        }
    }
}

function Get-OrArgs([int]$Port, [string]$DataDir, [int]$RcpPort) {
    return @(
        "-Drefine.port=$Port",
        "-Drefine.data_dir=`"$DataDir`"",
        '-Drefine.headless=true',
        "-Drefine.auth.platform-url=http://127.0.0.1:$RcpPort",
        '-cp',
        '"server\classes;server\target\lib\*"',
        'com.google.refine.Refine'
    )
}

# 确保 AIMP 走 grounding：受控 single_gpu_config.yaml 保持 engine: ollama，
# 本地差异只写 config/local_config.yaml（已在 .gitignore，删文件即回滚）。
function Ensure-AimpEngine([string]$AimpDir, [string]$Engine) {
    if ($Engine -ne 'grounding') {
        Write-Host "[信息] AIMP 引擎用受控配置（ollama），不改 local_config.yaml" -ForegroundColor DarkGray
        return
    }
    $cfgDir = Join-Path $AimpDir 'config'
    $local = Join-Path $cfgDir 'local_config.yaml'
    if (-not (Test-Path $cfgDir)) {
        Write-Host ("[警告] 缺少 AIMP 配置目录：{0}" -f $cfgDir) -ForegroundColor Yellow
        return
    }
    $body = @"
# 本地环境覆盖（不入库，.gitignore 已忽略）。
# 由 test/start_test_env.ps1 -AimpEngine grounding 生成/校正。
extraction:
  engine: grounding
  grounding:
    # 卷级分件由共享基座的补全通道承接，否则 grounding 下整卷降级规则分件
    split_pieces: true
    # 4bit 基座生成一条长分件结论会到分钟级，客户端等待上限必须抬高
    timeout: 600
"@
    $text = ''
    if (Test-Path $local) { $text = Get-Content $local -Raw }
    if ($text -match '(?m)^\s*engine:\s*(\S+)') {
        if ($Matches[1] -eq 'grounding') {
            Write-Host "[信息] AIMP local_config.yaml 已是 engine: grounding" -ForegroundColor DarkGray
            return
        }
        # 只改 engine 行，保留其余本地覆盖
        $text = [regex]::Replace($text, '(?m)^(\s*engine:\s*)\S+', '${1}grounding')
        [System.IO.File]::WriteAllText($local, $text, (New-Object System.Text.UTF8Encoding($false)))
        Write-Host "[修正] AIMP local_config.yaml engine -> grounding" -ForegroundColor Yellow
        return
    }
    [System.IO.File]::WriteAllText($local, $body, (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ("[写入] AIMP local_config.yaml -> grounding：{0}" -f $local) -ForegroundColor Yellow
}

# ---------------- -Stop：只停沙箱与 Grounding ----------------
if ($Stop) {
    foreach ($p in @($Ports.SbxOr, $Ports.SbxRcp, $Ports.SbxAimp, $Ports.Grounding)) {
        $conn = Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($conn) {
            try {
                Stop-Process -Id $conn.OwningProcess -Force -ErrorAction Stop
                Write-Host ("[停止] 端口 {0} PID={1}" -f $p, $conn.OwningProcess) -ForegroundColor Yellow
            }
            catch {
                Write-Host ("[失败] 端口 {0} 停止失败：{1}" -f $p, $_.Exception.Message) -ForegroundColor Red
            }
        }
        else {
            Write-Host ("[空] 端口 {0} 未监听" -f $p) -ForegroundColor DarkGray
        }
    }
    return
}

if (-not $Java) { throw '未找到 JDK 17+（设置 RUYI_JAVA_HOME 或确认 D:\Program Files\jdk-17.0.1 存在）' }
if (-not (Test-Path $Py)) { throw "未找到 Python：$Py" }

Write-Host ("=== 测试环境启动 Profile={0} CodeRoot={1} ===" -f $Profile, $CodeRoot) -ForegroundColor Magenta
if ($ProdData) {
    # OR 数据目录不支持两进程并发：生产在跑时严禁共用，否则会损坏生产项目
    foreach ($p in @($Ports.ProdOr, $Ports.ProdRcp, $Ports.ProdAimp)) {
        if (Test-Port $p) {
            throw ("生产端口 {0} 正在监听：测试不能与生产共用数据目录，请先停生产再跑 -ProdData" -f $p)
        }
    }
    Write-Host ("[注意] sandbox 段使用生产数据：OR={0}；RCP={1}（会写入真实项目）" -f $SBX_OR_DATA, $SBX_RCP_DATA) -ForegroundColor Red
}

# ---------------- Grounding（沙箱/生产共用，回归要求 multi 引擎） ----------------
if (-not $SkipGrounding) {
    $GM = if ($GroundingRepo -eq 'g') { $G_GM } else { $A_GM }
    Write-Host "[信息] Grounding 代码来源: $GM" -ForegroundColor DarkGray
    if (-not (Test-Path $GM)) {
        Write-Host ("[错误] Grounding 仓库不存在：{0}" -f $GM) -ForegroundColor Red
    }
    else {
        Start-Svc -Name 'grounding' -File $Py `
            -ArgList @('-m', 'grounding_model.service', '--port', "$($Ports.Grounding)", '--engine', 'multi') `
            -WorkDir $GM `
            -EnvMap @{
                PYTHONPATH = (Join-Path $GM 'src')
                GM_ARTIFACTS_ROOT = $A_GM_ARTIFACTS
                GM_L1_ROOT = $A_GM_L1
                GM_DOC_HEAD = $A_GM_DOC_HEAD
                NO_PROXY = '127.0.0.1,localhost'
            } `
            -Port $Ports.Grounding -WaitSec 240
        # 端口先于模型就绪：必须等 /ready 且 engine=multi*，否则回归会拒绝或静默降级
        $ready = $false
        $sw = [Diagnostics.Stopwatch]::StartNew()
        while ($sw.Elapsed.TotalSeconds -lt 420) {
            try {
                $r = Invoke-RestMethod -Uri "http://127.0.0.1:$($Ports.Grounding)/ready" -TimeoutSec 5
                if ([string]$r.engine -like 'multi*') { $ready = $true; break }
            }
            catch { }
            Start-Sleep -Seconds 2
        }
        if ($ready) {
            Write-Host ("[就绪] grounding engine={0}（/ready）" -f $r.engine) -ForegroundColor Green
        }
        else {
            Write-Host '[警告] grounding 420s 内未就绪或不是 multi 引擎，跑回归前请先确认' -ForegroundColor Yellow
        }
    }
}

# ---------------- 生产（G 盘） ----------------
if ($Profile -in @('both', 'prod')) {
    Write-Host '--- 生产：G 盘 3333 / 8090 / 7998 ---' -ForegroundColor Cyan
    Start-Svc -Name 'prod-or' -File $Java `
        -ArgList (Get-OrArgs $Ports.ProdOr (Join-Path $env:APPDATA 'JinRefine') $Ports.ProdRcp) `
        -WorkDir $G_OR -Port $Ports.ProdOr -WaitSec 120

    Start-Svc -Name 'prod-rcp' -File $PowerShellExe `
        -ArgList @(
            '-NoProfile', '-ExecutionPolicy', 'Bypass',
            '-File', "`"$G_RCP\run.ps1`"",
            '-Port', "$($Ports.ProdRcp)",
            '-DataDir', "`"$(Join-Path $env:ProgramData 'JinRefine\data\platform')`"",
            '-OrDataDir', "`"$(Join-Path $env:APPDATA 'JinRefine')`""
        ) `
        -WorkDir $G_RCP `
        -EnvMap @{ JINREFINE_SHARED = $G_SHARED } `
        -Port $Ports.ProdRcp -WaitSec 240

    Ensure-AimpEngine $G_AIMP $AimpEngine
    Start-Svc -Name 'prod-aimp' -File $Py -ArgList @('start_service.py') -WorkDir $G_AIMP `
        -EnvMap @{ AIMP_PORT = "$($Ports.ProdAimp)"; JINREFINE_SHARED = $G_SHARED; RCP_PLATFORM_URL = "http://127.0.0.1:$($Ports.ProdRcp)" } `
        -Port $Ports.ProdAimp -WaitSec 180
}

# ---------------- 沙箱（A 盘代码/端口，可切生产数据与 G 盘代码） ----------------
if ($Profile -in @('both', 'sandbox')) {
    Write-Host ("--- 沙箱：{0} 3335 / 8092 / 7999 ---" -f $CodeRoot) -ForegroundColor Cyan
    Start-Svc -Name 'sandbox-or' -File $Java `
        -ArgList (Get-OrArgs $Ports.SbxOr $SBX_OR_DATA $Ports.SbxRcp) `
        -WorkDir $SBX_OR -Port $Ports.SbxOr -WaitSec 120

    $cpFile = Join-Path $SBX_RCP 'target\classpath.txt'
    if (-not (Test-Path $cpFile)) {
        Write-Host ("[错误] 缺少 {0}；请先在 {1} 执行一次 run.ps1 -Port {2} -DataDir {3} -OrDataDir {4} 生成构建产物" -f $cpFile, $SBX_RCP, $Ports.SbxRcp, $SBX_RCP_DATA, $SBX_OR_DATA) -ForegroundColor Red
    }
    else {
        $deps = (Get-Content $cpFile -Raw).Trim()
        Start-Svc -Name 'sandbox-rcp' -File $Java `
            -ArgList @(
                '-Druyi.license.dev=true',
                "-Dserver.port=$($Ports.SbxRcp)",
                "-Dplatform.data-dir=`"$SBX_RCP_DATA`"",
                "-Dplatform.compliance.or-data-dir=`"$SBX_OR_DATA`"",
                "-Dplatform.jinrefine.url=http://127.0.0.1:$($Ports.SbxOr)",
                '-cp',
                "`"$(Join-Path $SBX_RCP 'target\classes');$deps`"",
                'com.jiongche.platform.App'
            ) `
            -WorkDir $SBX_RCP `
            -EnvMap @{ JINREFINE_SHARED = $SBX_SHARED } `
            -Port $Ports.SbxRcp -WaitSec 240

        Ensure-AimpEngine $SBX_AIMP $AimpEngine
        Start-Svc -Name 'sandbox-aimp' -File $Py -ArgList @('start_service.py') -WorkDir $SBX_AIMP `
            -EnvMap @{ AIMP_PORT = "$($Ports.SbxAimp)"; JINREFINE_SHARED = $SBX_SHARED; RCP_PLATFORM_URL = "http://127.0.0.1:$($Ports.SbxRcp)" } `
            -Port $Ports.SbxAimp -WaitSec 180
    }
}

# ---------------- 汇总 ----------------
Write-Host '--- 端口检查 ---' -ForegroundColor Magenta
$summary = @(
    @{ Name = 'Grounding'; Port = $Ports.Grounding; Url = 'http://127.0.0.1:8100/ready' },
    @{ Name = '生产 OR'; Port = $Ports.ProdOr; Url = 'http://127.0.0.1:3333/' },
    @{ Name = '生产 RCP'; Port = $Ports.ProdRcp; Url = 'http://127.0.0.1:8090/' },
    @{ Name = '生产 AIMP'; Port = $Ports.ProdAimp; Url = 'http://127.0.0.1:7998/health' },
    @{ Name = '沙箱 OR'; Port = $Ports.SbxOr; Url = 'http://127.0.0.1:3335/' },
    @{ Name = '沙箱 RCP'; Port = $Ports.SbxRcp; Url = 'http://127.0.0.1:8092/' },
    @{ Name = '沙箱 AIMP'; Port = $Ports.SbxAimp; Url = 'http://127.0.0.1:7999/health' }
)
foreach ($s in $summary) {
    $state = if (Test-Port $s.Port) { 'UP  ' } else { 'DOWN' }
    $color = if ($state -eq 'UP  ') { 'Green' } else { 'DarkGray' }
    Write-Host ("  [{0}] {1,-10} {2}" -f $state, $s.Name, $s.Url) -ForegroundColor $color
}
Write-Host ("sandbox OR 数据：{0}" -f $SBX_OR_DATA) -ForegroundColor DarkGray
Write-Host ("sandbox RCP 数据：{0}" -f $SBX_RCP_DATA) -ForegroundColor DarkGray
Write-Host ("日志目录：{0}" -f $LogDir) -ForegroundColor DarkGray
Write-Host '停止沙箱与 Grounding：.\test\start_test_env.ps1 -Stop' -ForegroundColor DarkGray
