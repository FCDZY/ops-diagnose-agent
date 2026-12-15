#Requires -Version 5.1
<#
.SYNOPSIS
    运维诊断 Agent 微服务系统 —— 端到端演示脚本（Windows PowerShell）

.DESCRIPTION
    一条命令完成：构建 → 启动服务 → 跑完整演示 → 可选停止。
    演示内容覆盖项目的全部卖点，顺序刻意设计成"由浅入深"：

      1. 服务健康检查与工具注册表      —— 证明四服务都起来了、智能体有几个工具
      2. 网关鉴权：无 token            —— 401，证明鉴权生效
      3. 网关鉴权：正确 token          —— 200
      4. 网关限流                      —— 突发请求触发 429 + Retry-After
      5. 工具链路自检（不花 token）    —— 经网关执行工具，证明 Feign + Nacos/直连链路通
      6. 服务直连路由                  —— 经网关直接访问 log-service / rag-service
      7. 智能诊断（同步）              —— 真实大模型多轮推理，打印完整推理轨迹 + 诊断报告
      8. 流式诊断（SSE）               —— 打字机效果，实时展示智能体"边想边说"
      9. 多轮对话记忆                  —— 同一 conversationId 追问，验证上下文记忆
         （7~9 默认走手写 ReAct 引擎；加 -Engine fc 走原生 Function Calling 引擎，同一套工具与 trace）

.PARAMETER Mode
    quick（默认）= 零外部依赖：log/rag/agent-core 用 http 直连 + rag 用 H2 内存库，
                   不需要 Docker / Nacos / MySQL，任何机器都能跑。
    full         = 完整微服务形态：docker 起 Nacos + MySQL，四个服务走 Nacos 服务发现（lb://）。
                   需要安装 Docker Desktop。若你已有原生 Nacos/MySQL，加 -SkipInfra 跳过 docker。

.PARAMETER Llm
    real（默认）= 调用真实大模型（需要环境变量 DEEPSEEK_API_KEY，会产生少量费用）。
    mock        = 启动内置 Mock 大模型（tools/mock-llm，零成本、可离线、结果确定），
                  完整 ReAct 流程 + SSE 流式照跑，适合排练和排查问题。
    skip        = 跳过第 7~9 步（不调用任何大模型）。

.PARAMETER Engine
    react（默认）= 手写 ReAct 循环（文本协议，推理轨迹可审计）。
    fc           = 原生 Function Calling 引擎（模型返回 tool_calls，循环仍由 FcAgent 控制）。

.PARAMETER Build
    强制先执行 mvn clean package。若发现 jar 不存在，脚本会自动构建。

.PARAMETER SkipInfra
    full 模式下不去启动 docker 容器，假定你已经自己起好了 Nacos 和 MySQL。

.PARAMETER KeepRunning
    演示结束后不停止服务（方便你接着用 IDEA 或浏览器继续玩）。

.PARAMETER Yes
    所有交互确认都自动回答"是"（适合录屏或非交互环境）。

.PARAMETER Stop
    只停止由本脚本启动的服务，不跑演示。

.EXAMPLE
    .\scripts\demo.ps1
    快速模式 + 真实大模型，跑完整演示。

.EXAMPLE
    .\scripts\demo.ps1 -Llm mock -KeepRunning
    零成本排练：用 Mock 大模型跑完整 ReAct，演示完保留服务。

.EXAMPLE
    .\scripts\demo.ps1 -Mode full
    完整微服务形态（需要 Docker）。

.EXAMPLE
    .\scripts\demo.ps1 -Stop
    停止服务。

.NOTES
    【Windows 执行策略】
    Windows 默认禁止运行 .ps1 脚本，直接跑会报"在此系统上禁止运行脚本"。
    两种解决办法（任选其一）：
      1) 用同目录下的包装脚本（推荐，最简单，也可以直接双击运行）：
             .\scripts\demo.cmd
             .\scripts\demo.cmd -Llm mock -KeepRunning
      2) 手动绕过执行策略：
             powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\demo.ps1
         或者永久放开当前用户：
             Set-ExecutionPolicy -Scope CurrentUser RemoteSigned

    【中文乱码】
    Windows 控制台默认是 GBK(936)，而本脚本输出 UTF-8。
    用 demo.cmd 启动会自动执行 chcp 65001 切换代码页；
    手动运行时若看到乱码，先执行 chcp 65001 再运行。
#>
[CmdletBinding()]
param(
    [ValidateSet('quick', 'full')]
    [string]$Mode = 'quick',

    [ValidateSet('real', 'mock', 'skip')]
    [string]$Llm = 'real',

    [ValidateSet('react', 'fc')]
    [string]$Engine = 'react',

    [switch]$Build,
    [switch]$SkipInfra,
    [switch]$KeepRunning,
    [switch]$Yes,
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'

# ==========================================================================
# 0. 全局常量与路径
# ==========================================================================
$RepoRoot   = Split-Path -Parent $PSScriptRoot        # scripts/ 的上一级就是仓库根目录
$LogDir     = Join-Path $RepoRoot 'logs'
$StateDir   = Join-Path $env:TEMP 'opsagent-demo'     # 存放启动的进程 PID，供 -Stop 使用
$PidFile    = Join-Path $StateDir 'pids.txt'

$GatewayUrl   = 'http://127.0.0.1:8080'
$AgentUrl     = 'http://127.0.0.1:8081'
$LogUrl       = 'http://127.0.0.1:8082'
$RagUrl       = 'http://127.0.0.1:8083'
$MockLlmUrl   = 'http://127.0.0.1:18080'

# 这两个 token 必须和 gateway/src/main/resources/application.yml 里的 ops-gateway.auth.tokens 一致
$DemoToken    = 'demo-token-123'      # 演示主用（刻意和限流测试的 token 分开，避免限流影响后续步骤）
$BurstToken   = 'another-token-456'   # 只用于限流突发测试，用独立令牌桶

$script:StartedPids = @()

# ==========================================================================
# 1. 输出辅助（演示脚本的输出是给人看的，可读性和"节奏感"很重要）
# ==========================================================================
function Write-Title([string]$Text) {
    Write-Host ''
    Write-Host ('=' * 78) -ForegroundColor DarkCyan
    Write-Host "  $Text" -ForegroundColor Cyan
    Write-Host ('=' * 78) -ForegroundColor DarkCyan
}

function Write-Step([int]$Index, [string]$Text) {
    Write-Host ''
    Write-Host "[$Index] $Text" -ForegroundColor Yellow
    Write-Host ('-' * 78) -ForegroundColor DarkGray
}

function Write-Ok([string]$Text)   { Write-Host "  [OK]   $Text" -ForegroundColor Green }
function Write-Info([string]$Text) { Write-Host "  [..]   $Text" -ForegroundColor Gray }
function Write-Warn([string]$Text) { Write-Host "  [!!]   $Text" -ForegroundColor DarkYellow }
function Write-Fail([string]$Text) { Write-Host "  [XX]   $Text" -ForegroundColor Red }

# 输出一段文本并缩进（用于打印诊断报告）
function Write-Block([string]$Text, [int]$MaxLines = 0) {
    if ([string]::IsNullOrEmpty($Text)) { return }
    $lines = $Text -split "`r?`n"
    if ($MaxLines -gt 0 -and $lines.Count -gt $MaxLines) {
        $lines = $lines[0..($MaxLines - 1)] + @("... (共 $($lines.Count) 行，已截断)")
    }
    foreach ($line in $lines) { Write-Host "  | $line" -ForegroundColor Gray }
}

function Confirm-Continue([string]$Message) {
    if ($Yes) { Write-Info "$Message -> 自动确认（-Yes）"; return $true }
    $answer = Read-Host "  $Message [Y/n]"
    return ($answer -eq '' -or $answer -match '^[Yy]')
}

# ==========================================================================
# 2. HTTP 辅助（用 .NET HttpClient 而不是 Invoke-WebRequest：
#    PowerShell 5.1 的 Invoke-WebRequest 遇到 4xx 会抛异常、拿不到响应体，
#    而我们演示的重点之一恰恰是 401 / 429 这些"错误响应"长什么样）
# ==========================================================================
# Windows PowerShell 5.1 默认没有加载 System.Net.Http 程序集，必须先 Add-Type，
# 否则 New-Object System.Net.Http.HttpClient 会报 TypeNotFound。
# （PowerShell 7 内置该类型，这句仍然安全。）
Add-Type -AssemblyName System.Net.Http -ErrorAction SilentlyContinue

$script:Http = New-Object System.Net.Http.HttpClient
$script:Http.Timeout = [TimeSpan]::FromSeconds(300)

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Url,
        [string]$Body,
        [string]$Token,
        [int]$TimeoutSec = 300
    )
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::$Method, $Url)
    if ($Token) { $req.Headers.Add('Authorization', "Bearer $Token") }
    if ($Body)  { $req.Content = New-Object System.Net.Http.StringContent($Body, [System.Text.Encoding]::UTF8, 'application/json') }
    try {
        $resp = $script:Http.SendAsync($req).Result
        $text = [System.Text.Encoding]::UTF8.GetString($resp.Content.ReadAsByteArrayAsync().Result)
        $retryAfter = ''
        if ($resp.Headers.Contains('Retry-After')) { $retryAfter = ($resp.Headers.GetValues('Retry-After') -join ',') }
        return [pscustomobject]@{
            Status     = [int]$resp.StatusCode
            Body       = $text
            RetryAfter = $retryAfter
            Ok         = ([int]$resp.StatusCode -ge 200 -and [int]$resp.StatusCode -lt 300)
        }
    } catch {
        return [pscustomobject]@{ Status = -1; Body = $_.Exception.Message; RetryAfter = ''; Ok = $false }
    }
}

function Test-PortOpen([int]$Port) {
    return ((Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Measure-Object).Count -gt 0)
}

function Wait-Ready {
    param([string]$Name, [scriptblock]$Probe, [int]$TimeoutSec = 90)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
        try { if (& $Probe) { Write-Ok "$Name 就绪（耗时 $([int]$sw.Elapsed.TotalSeconds)s）"; return $true } } catch { }
        Start-Sleep -Milliseconds 700
    }
    Write-Fail "$Name 在 ${TimeoutSec}s 内没有就绪，请查看日志: $LogDir\$Name.out.log"
    return $false
}

# ==========================================================================
# 3. 进程管理（用 Start-Process 而不是后台 Job：
#    这样能拿到真实 PID 写进文件，-Stop 才能精确停掉，不会误杀别的 java 进程）
# ==========================================================================
function Save-Pids {
    if (-not (Test-Path $StateDir)) { New-Item -ItemType Directory -Path $StateDir -Force | Out-Null }
    $script:StartedPids | Set-Content -Path $PidFile -Encoding ASCII
}

function Get-SavedPids {
    if (-not (Test-Path $PidFile)) { return @() }
    return Get-Content $PidFile | Where-Object { $_ -match '^\d+$' } | ForEach-Object { [int]$_ }
}

function Stop-DemoServices {
    Write-Title '停止演示服务'
    $stopped = 0
    foreach ($procId in Get-SavedPids) {
        $proc = Get-Process -Id $procId -ErrorAction SilentlyContinue
        if ($proc) {
            Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
            Write-Ok "已停止 PID $procId ($($proc.ProcessName))"
            $stopped++
        }
    }
    Remove-Item $PidFile -Force -ErrorAction SilentlyContinue
    if ($stopped -eq 0) { Write-Info '没有由本脚本启动的、仍在运行的服务' }
    Start-Sleep -Seconds 2
    foreach ($port in 8080, 8081, 8082, 8083, 18080) {
        if (Test-PortOpen $port) { Write-Warn "端口 $port 仍被占用（可能是你自己启动的进程）" }
    }
}

function Start-App {
    param(
        [string]$Name,
        [int]$Port,
        [string]$Jar,
        [string[]]$ExtraArgs,
        [scriptblock]$Probe
    )
    if (Test-PortOpen $Port) {
        Write-Warn "$Name 已在端口 $Port 运行，跳过启动（如果你改过配置，先执行 -Stop）"
        return $true
    }
    $outLog = Join-Path $LogDir "$Name.out.log"
    $errLog = Join-Path $LogDir "$Name.err.log"
    $argList = @('-jar', $Jar) + $ExtraArgs
    $proc = Start-Process -FilePath 'java' -ArgumentList $argList -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput $outLog -RedirectStandardError $errLog
    $script:StartedPids += $proc.Id
    Save-Pids
    Write-Info "$Name 启动中 (PID $($proc.Id))，日志: logs\$Name.out.log"
    return (Wait-Ready -Name $Name -Probe $Probe)
}

# ==========================================================================
# 4. 基础设施（仅 full 模式需要）
# ==========================================================================
function Ensure-Docker {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        Write-Fail '未检测到 docker 命令。'
        Write-Info '方案 A：安装 Docker Desktop 后重试（推荐，最省事）'
        Write-Info '方案 B：自己下载 Nacos（https://nacos.io/download/nacos-server/ 解压后 startup.cmd -m standalone）'
        Write-Info '        和 MySQL 8（建库 ops_knowledge，账号 root/root），再执行：.\scripts\demo.ps1 -Mode full -SkipInfra'
        Write-Info '方案 C：直接不加参数跑快速模式，零依赖也能完整演示（推荐先用这个）'
        exit 1
    }
    docker info 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) {
        Write-Fail 'docker 守护进程没有运行，请先启动 Docker Desktop。'
        exit 1
    }
}

function Ensure-Container {
    param([string]$Name, [string[]]$RunArgs)
    $exists = docker ps -a --filter "name=^/$($Name)$" --format '{{.Names}}' 2>$null
    if ($exists) {
        docker start $Name 2>&1 | Out-Null
        Write-Ok "容器 $Name 已存在，已启动"
    } else {
        docker run -d --name $Name @RunArgs 2>&1 | Out-Null
        Write-Ok "容器 $Name 已创建并启动"
    }
}

function Start-Infra {
    Write-Title '第 0 步：启动基础设施（Nacos + MySQL）'
    Ensure-Docker

    # Nacos 3.0 起控制台是独立端口，默认 8080 —— 会和我们的网关撞端口！
    # 所以这里把控制台映射到宿主机 8090。
    Ensure-Container -Name 'ops-demo-nacos' -RunArgs @(
        '-e', 'MODE=standalone',
        '-p', '8848:8848', '-p', '9848:9848', '-p', '8090:8080',
        'nacos/nacos-server:v3.0.3'
    )
    Ensure-Container -Name 'ops-demo-mysql' -RunArgs @(
        '-e', 'MYSQL_ROOT_PASSWORD=root',
        '-p', '3306:3306',
        'mysql:8.0'
    )

    Write-Info '等待 Nacos (8848) 就绪...'
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt 120) {
        if (Test-PortOpen 8848) { break }
        Start-Sleep -Seconds 2
    }
    Write-Ok "Nacos 端口已就绪，控制台: http://127.0.0.1:8090  (账号密码 nacos/nacos)"

    Write-Info '等待 MySQL (3306) 就绪（首次启动初始化较慢）...'
    $sw.Restart()
    while ($sw.Elapsed.TotalSeconds -lt 120) {
        if (Test-PortOpen 3306) { break }
        Start-Sleep -Seconds 2
    }
    Start-Sleep -Seconds 8   # MySQL 端口通了之后还要几秒才能真正接受连接
    Write-Ok 'MySQL 已就绪（rag-service 会自动建库建表并灌入知识库数据）'
}

# ==========================================================================
# 5. 构建
# ==========================================================================
function Ensure-Built {
    $jars = @(
        'gateway\target\agent-gateway-1.0.0.jar',
        'log-service\target\log-service-1.0.0.jar',
        'rag-service\target\rag-service-1.0.0.jar',
        'agent-core\target\agent-core-1.0.0.jar'
    )
    $missing = $jars | Where-Object { -not (Test-Path (Join-Path $RepoRoot $_)) }
    if ($Build -or $missing.Count -gt 0) {
        if ($missing.Count -gt 0) { Write-Warn "发现 $($missing.Count) 个服务还没构建，开始构建..." }
        Write-Info '执行 mvn clean package -DskipTests（首次会下载依赖，耐心等）'
        Push-Location $RepoRoot
        try {
            & mvn -B clean package -DskipTests
            if ($LASTEXITCODE -ne 0) { Write-Fail 'Maven 构建失败，请先解决编译问题'; exit 1 }
        } finally { Pop-Location }
        Write-Ok '构建完成'
    }
}

# ==========================================================================
# 6. 启动业务服务
# ==========================================================================
function Start-Services {
    param([string]$LlmMode)

    # ---------- 决定 agent-core 连哪个大模型 ----------
    $agentArgs = @()
    $mockProcess = $null

    if ($LlmMode -eq 'mock') {
        Write-Title '第 0 步：启动 Mock 大模型（零成本，可离线）'
        if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
            Write-Fail 'Mock 大模型需要 Node.js（未检测到 node 命令）。请改用 -Llm real 或 -Llm skip。'
            exit 1
        }
        if (-not (Test-PortOpen 18080)) {
            $mockJs = Join-Path $RepoRoot 'tools\mock-llm\mock-llm.js'
            $mockOutLog = Join-Path $LogDir 'mock-llm.out.log'
            $mockErrLog = Join-Path $LogDir 'mock-llm.err.log'
            $mockProcess = Start-Process -FilePath 'node' -ArgumentList @($mockJs) -PassThru -WindowStyle Hidden `
                -RedirectStandardOutput $mockOutLog -RedirectStandardError $mockErrLog
            $script:StartedPids += $mockProcess.Id
            Save-Pids
            Write-Info "Mock 大模型启动中 (PID $($mockProcess.Id))"
            Wait-Ready -Name 'mock-llm' -Probe {
                (Invoke-Api -Method Post -Url "$MockLlmUrl/v1/chat/completions" `
                    -Body '{"model":"mock-model","messages":[{"role":"user","content":"ping"}]}').Ok
            } -TimeoutSec 30 | Out-Null
        } else {
            Write-Warn '端口 18080 已被占用，直接复用已有的 Mock 服务'
        }
        # 把 agent-core 指向 Mock（覆盖 yaml 里的 DeepSeek 配置）
        $agentArgs += @(
            "--spring.ai.openai.base-url=$MockLlmUrl",
            '--spring.ai.openai.api-key=mock-key',
            '--spring.ai.openai.chat.options.model=mock-model'
        )
        Write-Ok 'ReAct 将运行在 Mock 大模型上：流程与真实模型完全一致，只是结果确定、不花钱'
    }
    elseif ($LlmMode -eq 'real') {
        if ([string]::IsNullOrWhiteSpace($env:DEEPSEEK_API_KEY)) {
            Write-Warn '环境变量 DEEPSEEK_API_KEY 为空，无法调用真实大模型。'
            Write-Info '设置方式：$env:DEEPSEEK_API_KEY="sk-你的key" 然后重新运行本脚本'
            if ((Get-Command node -ErrorAction SilentlyContinue) -and (Test-Path (Join-Path $RepoRoot 'tools\mock-llm\mock-llm.js'))) {
                Write-Warn '已自动降级为 Mock 大模型（加 -Llm skip 可直接跳过推理演示）'
                return (Start-Services -LlmMode 'mock')
            }
            Write-Warn 'Node.js 也不可用，将跳过第 7~9 步'
            return 'skip'
        }
        if ($env:DEEPSEEK_API_KEY.Length -gt 12) {
            $masked = $env:DEEPSEEK_API_KEY.Substring(0, 6) + '****' + $env:DEEPSEEK_API_KEY.Substring($env:DEEPSEEK_API_KEY.Length - 4)
        } else {
            $masked = '(长度异常，请确认 key 是否复制完整)'
        }
        Write-Ok "检测到 DEEPSEEK_API_KEY $masked，将调用真实大模型（每轮约 1.3k tokens 输入，注意少量费用）"
    }
    else {
        Write-Info 'llm=skip：跳过所有大模型相关步骤'
    }

    # ---------- 各服务的启动参数 ----------
    # quick 模式：关掉 Nacos 注册（避免连不上注册中心），Feign 用直连地址，rag 用 H2 内存库
    $nacosOff = @('--spring.cloud.nacos.discovery.enabled=false', '--spring.cloud.discovery.enabled=false')

    $logArgs = @()
    $ragArgs = @()
    $gwArgs  = @()

    if ($Mode -eq 'quick') {
        $logArgs += $nacosOff
        $ragArgs += $nacosOff + @('--spring.profiles.active=h2')
        $agentArgs += $nacosOff + @(
            "--ops-agent.feign.log-url=$LogUrl",
            "--ops-agent.feign.rag-url=$RagUrl"
        )
        $gwArgs += @('--spring.profiles.active=local')
    }

    Write-Title '第 0 步：启动业务服务'

    # 启动顺序有讲究：先起被依赖的（log/rag），再起 agent-core，最后起网关。
    # 虽然 Nacos 服务发现能容忍乱序（实例上线后自动可见），但按依赖顺序起，日志更干净。
    if (-not (Start-App -Name 'log-service' -Port 8082 -Jar 'log-service\target\log-service-1.0.0.jar' `
            -ExtraArgs $logArgs -Probe {
                (Invoke-Api -Method Post -Url "$LogUrl/api/logs/search" -Body '{"minutes":1,"limit":1}').Ok
            })) { exit 1 }

    if (-not (Start-App -Name 'rag-service' -Port 8083 -Jar 'rag-service\target\rag-service-1.0.0.jar' `
            -ExtraArgs $ragArgs -Probe {
                (Invoke-Api -Method Post -Url "$RagUrl/api/rag/search" -Body '{"query":"Redis 超时"}').Ok
            })) { exit 1 }

    if (-not (Start-App -Name 'agent-core' -Port 8081 -Jar 'agent-core\target\agent-core-1.0.0.jar' `
            -ExtraArgs $agentArgs -Probe {
                (Invoke-Api -Method Get -Url "$AgentUrl/api/agent/tools").Ok
            })) { exit 1 }

    if (-not (Start-App -Name 'gateway' -Port 8080 -Jar 'gateway\target\agent-gateway-1.0.0.jar' `
            -ExtraArgs $gwArgs -Probe {
                (Invoke-Api -Method Get -Url "$GatewayUrl/api/agent/tools" -Token $DemoToken).Ok
            })) { exit 1 }

    return $LlmMode
}

# ==========================================================================
# 7. 演示步骤
# ==========================================================================
function Demo-Step1-Health {
    Write-Step 1 '服务健康检查与工具注册表'
    foreach ($item in @(
            @{ n = 'log-service'; u = "$LogUrl/api/logs/search"; m = 'Post'; b = '{"minutes":1,"limit":1}' },
            @{ n = 'rag-service'; u = "$RagUrl/api/rag/search"; m = 'Post'; b = '{"query":"连接池"}' },
            @{ n = 'agent-core';  u = "$AgentUrl/api/agent/tools"; m = 'Get'; b = '' }
        )) {
        $r = Invoke-Api -Method $item.m -Url $item.u -Body $item.b
        if ($r.Ok) { Write-Ok "$($item.n) 正常" } else { Write-Fail "$($item.n) 异常: $($r.Status)" }
    }

    $r = Invoke-Api -Method Get -Url "$GatewayUrl/api/agent/tools" -Token $DemoToken
    if (-not $r.Ok) { Write-Fail "网关异常: $($r.Status)"; return }
    Write-Ok 'gateway 正常，智能体已注册的工具如下：'
    ($r.Body | ConvertFrom-Json) | ForEach-Object {
        Write-Host "         - $($_.name)" -ForegroundColor White
        Write-Host "           $($_.description.Substring(0, [Math]::Min(60, $_.description.Length)))..." -ForegroundColor DarkGray
        Write-Host "           入参示例: $($_.inputExample)" -ForegroundColor DarkGray
    }
}

function Demo-Step2-4-AuthAndRateLimit {
    Write-Step 2 '网关鉴权：不带 token 访问'
    $r = Invoke-Api -Method Get -Url "$GatewayUrl/api/agent/tools"
    Write-Host "  HTTP $($r.Status)" -ForegroundColor White
    Write-Block $r.Body
    if ($r.Status -eq 401) { Write-Ok '鉴权生效：未认证请求被网关拦下' } else { Write-Fail "期望 401，实际 $($r.Status)" }

    Write-Step 3 '网关鉴权：带正确 token'
    $r = Invoke-Api -Method Get -Url "$GatewayUrl/api/agent/tools?token=$DemoToken"
    if ($r.Ok) { Write-Ok "查询参数方式通过（?token=）—— 浏览器 EventSource 不能自定义请求头，SSE 就靠这种方式" }
    else { Write-Fail "期望 200，实际 $($r.Status)" }

    Write-Step 4 "网关限流：用独立 token 连续发 14 个请求（桶容量 10、每秒补 5）"
    Write-Info '用 $BurstToken 而不是演示 token，避免把后续步骤的额度消耗掉'
    $ok = 0; $limited = 0; $other = 0; $firstLimitedBody = ''
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    for ($i = 1; $i -le 14; $i++) {
        $r = Invoke-Api -Method Get -Url "$GatewayUrl/api/agent/tools" -Token $BurstToken
        if ($r.Status -eq 200) { $ok++ }
        elseif ($r.Status -eq 429) { $limited++; if (-not $firstLimitedBody) { $firstLimitedBody = $r.Body } }
        else { $other++ }
    }
    $sw.Stop()
    Write-Host "  14 个请求耗时 $($sw.ElapsedMilliseconds)ms -> 放行=$ok, 限流=$limited, 其他=$other" -ForegroundColor White
    Write-Block $firstLimitedBody
    if ($limited -gt 0) { Write-Ok '令牌桶生效：突发被限制，并返回了标准的 Retry-After 头' }
    else { Write-Warn '没有触发限流（可能请求间隔较久，令牌被补充了）' }
}

function Demo-Step5-6-ToolChain {
    Write-Step 5 '工具链路自检（不调用大模型，零成本）'
    Write-Info '排查 Agent 问题的第一原则：先确认工具本身是好的，再去怀疑模型'
    $r = Invoke-Api -Method Post -Url "$GatewayUrl/api/agent/tools/search_logs/invoke" -Token $DemoToken `
        -Body '{"serviceName":"shortlink-service","level":"WARN","minutes":10,"limit":3}'
    if ($r.Ok) {
        Write-Ok '经网关 -> agent-core -> Feign -> log-service 链路正常'
        Write-Block ($r.Body | ConvertFrom-Json).observation 12
    } else { Write-Fail "失败: $($r.Status) $($r.Body)" }

    $r = Invoke-Api -Method Post -Url "$GatewayUrl/api/agent/tools/search_knowledge/invoke" -Token $DemoToken `
        -Body '{"query":"Redis 超时 连接池","limit":2}'
    if ($r.Ok) {
        Write-Ok '经网关 -> agent-core -> Feign -> rag-service 链路正常'
        Write-Block ($r.Body | ConvertFrom-Json).observation 10
    } else { Write-Fail "失败: $($r.Status) $($r.Body)" }

    Write-Step 6 '服务直连路由（网关也能单独暴露下游服务，方便调试）'
    $r = Invoke-Api -Method Post -Url "$GatewayUrl/api/logs/search" -Token $DemoToken -Body '{"serviceName":"shortlink-service","level":"ERROR","minutes":5,"limit":2}'
    if ($r.Ok) {
        $d = $r.Body | ConvertFrom-Json
        Write-Ok "GET /api/logs/search -> 命中 $($d.total) 条，窗口 $($d.windowStart) ~ $($d.windowEnd)"
    } else { Write-Fail "失败: $($r.Status)" }

    $r = Invoke-Api -Method Post -Url "$GatewayUrl/api/rag/search" -Token $DemoToken -Body '{"query":"Full GC","limit":1}'
    if ($r.Ok) {
        $d = $r.Body | ConvertFrom-Json
        Write-Ok "POST /api/rag/search -> 命中 $($d.total) 篇，首篇《$($d.docs[0].title)》 相关度 $($d.docs[0].score)"
    } else { Write-Fail "失败: $($r.Status)" }
}

function Demo-Step7-SyncDiagnose {
    Write-Step 7 "智能诊断（同步接口，引擎 $Engine，完整推理轨迹）"
    $question = '帮我查短链接服务最近5分钟报错，定位根因'
    Write-Host "  提问: $question" -ForegroundColor White
    Write-Info '大模型正在多轮推理（每轮真实调用一次，通常 3~4 轮，请稍候）...'

    $body = @{ conversationId = 'demo-001'; question = $question; engine = $Engine } | ConvertTo-Json -Compress
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $r = Invoke-Api -Method Post -Url "$GatewayUrl/api/agent/diagnose" -Token $DemoToken -Body $body
    $sw.Stop()

    if (-not $r.Ok) { Write-Fail "调用失败: $($r.Status) $($r.Body)"; return }
    $d = $r.Body | ConvertFrom-Json
    Write-Ok "status=$($d.status)  轮次=$($d.steps)  耗时=$($d.elapsedMs)ms (含所有大模型调用与工具远程调用)"

    Write-Host ''
    Write-Host '  ===== 推理轨迹（智能体是怎么一步步得出结论的）=====' -ForegroundColor Magenta
    foreach ($s in $d.trace) {
        Write-Host "  第 $($s.step) 轮" -ForegroundColor Magenta
        Write-Host "    Thought    : $($s.thought)" -ForegroundColor White
        if ($s.action) {
            Write-Host "    Action     : $($s.action)  $($s.actionInput)" -ForegroundColor Yellow
            $obs = $s.observation
            if ($obs.Length -gt 150) { $obs = $obs.Substring(0, 150) + '...(截断)' }
            Write-Host "    Observation: $($obs -replace "`r?`n", ' / ')" -ForegroundColor DarkGray
        }
    }

    Write-Host ''
    Write-Host '  ===== 最终诊断报告 =====' -ForegroundColor Magenta
    Write-Block $d.answer
}

function Demo-Step8-SseDiagnose {
    Write-Step 8 "流式诊断（SSE，打字机效果，引擎 $Engine）"
    Write-Info '注意观察：事件是"逐条到达"的，不是等全部算完才一起返回'
    $body = @{ conversationId = 'demo-002'; question = '短链接服务为什么大量 500？'; engine = $Engine } | ConvertTo-Json -Compress

    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post,
        "$GatewayUrl/api/agent/diagnose/stream?token=$DemoToken&engine=$Engine")
    $req.Content = New-Object System.Net.Http.StringContent($body, [System.Text.Encoding]::UTF8, 'application/json')

    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $resp = $script:Http.SendAsync($req, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead).Result
    Write-Ok "HTTP $([int]$resp.StatusCode)  Content-Type=$($resp.Content.Headers.ContentType)  TTFB=$($sw.ElapsedMilliseconds)ms"

    $reader = New-Object System.IO.StreamReader($resp.Content.ReadAsStreamAsync().Result, [System.Text.Encoding]::UTF8)
    $curEvent = ''
    $tokenChars = 0
    $charSinceTick = 0
    $report = ''
    while (-not $reader.EndOfStream) {
        $line = $reader.ReadLine()
        if ($line.StartsWith('event:')) { $curEvent = $line.Substring(6).Trim(); continue }
        if (-not $line.StartsWith('data:')) { continue }
        $data = $line.Substring(5)

        switch ($curEvent) {
            'start' {
                $s = $data | ConvertFrom-Json
                Write-Host "  [+$($sw.ElapsedMilliseconds)ms] 开始诊断，已注册工具: $($s.tools -join ', ')" -ForegroundColor Cyan
            }
            'token' {
                # 这是模型"原始输出"的增量片段（ReAct 要求它输出 JSON，所以看到的是 JSON 片段）。
                # 这里只做计数 + 进度提示，避免把几千字符的 JSON 刷满屏幕；
                # 想要干净的报告，看最后的 done 事件。
                $tokenChars += $data.Length
                $charSinceTick += $data.Length
                if ($charSinceTick -ge 120) {
                    $charSinceTick = 0
                    Write-Host "`r  [+$($sw.ElapsedMilliseconds)ms] 模型输出中... 已接收 $tokenChars 字符" -NoNewline -ForegroundColor DarkGray
                }
            }
            'step' {
                Write-Host ("`r" + (' ' * 70) + "`r") -NoNewline
                $s = $data | ConvertFrom-Json
                if ($s.action) {
                    Write-Host "  [+$($sw.ElapsedMilliseconds)ms] 第 $($s.step) 轮 -> 调用工具 $($s.action) $($s.actionInput)" -ForegroundColor Yellow
                } else {
                    Write-Host "  [+$($sw.ElapsedMilliseconds)ms] 第 $($s.step) 轮 -> 直接给出结论" -ForegroundColor Yellow
                }
                Write-Host "        思考: $($s.thought)" -ForegroundColor DarkYellow
            }
            'done' {
                Write-Host ("`r" + (' ' * 70) + "`r") -NoNewline
                $d = $data | ConvertFrom-Json
                $report = $d.answer
                Write-Ok "完成 status=$($d.status) 轮次=$($d.steps) 报告 $($d.answer.Length) 字  总耗时 $($sw.ElapsedMilliseconds)ms"
            }
            'error' {
                Write-Host ("`r" + (' ' * 70) + "`r") -NoNewline
                $e = $data | ConvertFrom-Json
                Write-Fail $e.message
            }
        }
    }
    $reader.Close()
    if ($report) {
        Write-Host ''
        Write-Host '  ===== done 事件里解析干净的最终报告（前 12 行）=====' -ForegroundColor Magenta
        Write-Block $report 12
    }
}

function Demo-Step9-Memory {
    Write-Step 9 "多轮对话记忆（引擎 $Engine，同一个 conversationId 追问）"
    $body = @{ conversationId = 'demo-001'; question = '那按你的建议，我现在第一步应该先做什么？'; engine = $Engine } | ConvertTo-Json -Compress
    Write-Host '  提问: 那按你的建议，我现在第一步应该先做什么？（省略了主语，必须依赖上一轮记忆）' -ForegroundColor White

    $r = Invoke-Api -Method Post -Url "$GatewayUrl/api/agent/diagnose" -Token $DemoToken -Body $body
    if (-not $r.Ok) { Write-Fail "失败: $($r.Status) $($r.Body)"; return }
    $d = $r.Body | ConvertFrom-Json
    Write-Ok "第 1 轮思考: $($d.trace[0].thought)"
    if ($d.trace[0].thought -match '短链|连接池|Redis|Hikari|上一轮|刚才') {
        Write-Ok '记忆生效：模型知道"你的建议"指的是上一轮的故障处置方案'
    } else {
        Write-Info '模型没有明显引用上文（小模型偶发），但历史消息确实已注入提示词'
    }
    Write-Host ''
    Write-Block $d.answer 6
}

# ==========================================================================
# 8. 主流程
# ==========================================================================
try {
    Write-Title '运维诊断 Agent 微服务系统 —— 端到端演示'
    Write-Host "  仓库根目录 : $RepoRoot"
    Write-Host "  运行模式   : $Mode  ($(if ($Mode -eq 'quick') { 'http 直连 + H2，零外部依赖' } else { 'Nacos 服务发现 + MySQL' }))"
    Write-Host "  大模型     : $Llm"
    Write-Host "  引擎       : $Engine"
    Write-Host "  PowerShell : $($PSVersionTable.PSVersion)"
    if ($Stop) { Stop-DemoServices; return }

    if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir -Force | Out-Null }
    if (-not (Test-Path $StateDir)) { New-Item -ItemType Directory -Path $StateDir -Force | Out-Null }

    if ($Mode -eq 'full' -and -not $SkipInfra) { Start-Infra }
    Ensure-Built
    $effectiveLlm = Start-Services -LlmMode $Llm
    if ($effectiveLlm -eq 'skip') { $Llm = 'skip' } elseif ($effectiveLlm -eq 'mock') { $Llm = 'mock' }

    Write-Title '演示开始'
    Demo-Step1-Health
    Demo-Step2-4-AuthAndRateLimit
    Demo-Step5-6-ToolChain

    if ($Llm -eq 'skip') {
        Write-Step 7 '大模型相关演示已跳过（-Llm skip）'
        Write-Info '用 .\scripts\demo.ps1 -Llm mock 可以零成本体验完整 ReAct + SSE 流式'
    } else {
        $paid = if ($Llm -eq 'real') { '（会调用真实大模型，产生少量费用）' } else { '（Mock 大模型，零成本）' }
        Write-Host ''
        if (Confirm-Continue "接下来演示 ReAct 智能诊断 $paid，是否继续？") {
            Demo-Step7-SyncDiagnose
            Demo-Step8-SseDiagnose
            Demo-Step9-Memory
        } else {
            Write-Info '已跳过第 7~9 步'
        }
    }

    Write-Title '演示结束'
    Write-Host '  关键日志位置：' -ForegroundColor White
    Get-ChildItem $LogDir -Filter '*.out.log' -ErrorAction SilentlyContinue | ForEach-Object {
        Write-Host "    logs\$($_.Name)" -ForegroundColor Gray
    }
    Write-Host ''
    Write-Host '  面试讲解可用的几个观察点：' -ForegroundColor White
    Write-Host '    1) 鉴权与限流都在网关完成，下游服务零改造' -ForegroundColor Gray
    Write-Host '    2) 工具自检接口能脱离大模型验证 Feign 链路，排障效率高' -ForegroundColor Gray
    Write-Host '    3) 推理轨迹(trace)把"模型怎么得出结论"完全暴露出来，结论可审计' -ForegroundColor Gray
    Write-Host '    4) SSE 的 step 事件构建推理时间线、token 事件做打字机效果' -ForegroundColor Gray
} finally {
    if (-not $KeepRunning -and -not $Stop) {
        Write-Host ''
        if ($Yes -or (Confirm-Continue '是否停止本次启动的服务？')) {
            Stop-DemoServices
        } else {
            Write-Info '服务保持运行。之后可用 .\scripts\demo.ps1 -Stop 停止'
        }
    }
    # 释放 HttpClient 的连接池。不释放的话，Windows PowerShell 5.1 常常会在脚本跑完后
    # 因为非后台线程/未释放的 socket 句柄而"进程不退出"——表现就是命令行一直不返回。
    try { $script:Http.Dispose() } catch { }
}

# ==========================================================================
# 显式退出
#
# 为什么需要这一行？（真实踩坑记录）
#   在 Windows PowerShell 5.1 上，当脚本同时满足：
#     a) 用 Start-Process 启动了一批长期运行的子进程（本项目的 4 个微服务），且没有回收；
#     b) 用过 .NET 的 HttpClient（连接池持有后台线程/句柄）；
#   脚本最后一行执行完，宿主进程仍可能迟迟不退出，表现为"命令行卡住不返回"。
#   对演示脚本来说，跑完就应该干净退出，所以这里显式结束宿主进程。
#
# 注意：请用 `.\scripts\demo.ps1` 或 `demo.cmd` 执行，不要 dot-source（`. .\demo.ps1`），
#       否则这句 exit 会把你自己的终端会话关掉。
# ==========================================================================
exit 0
