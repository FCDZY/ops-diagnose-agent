<#
.SYNOPSIS
    运维诊断 Agent —— 评测基线脚本（第 0 步）

.DESCRIPTION
    两档评测，互不依赖：

      rag  —— 只测知识库检索质量。直接打 rag-service 的 /api/rag/search，
              不需要大模型、不需要 Nacos、不需要网关，秒级出结果。
              产出：hit@1 / hit@3 / MRR / P95。

      e2e  —— 测端到端。走网关的 /api/agent/diagnose，需要 Nacos + 四个服务 + API Key。
              产出：工具选择召回/精确、平均轮数、P95 延迟、报告完整率、拒答准确率。

    为什么拆两档：混在一起测，一题答错你分不清是"检索器没找到"还是"模型没生成对关键词"。

.PARAMETER Mode
    rag | e2e | all

.PARAMETER RagUrl
    rag-service 地址。默认直连 8083，绕过网关。

.PARAMETER AgentUrl
    agent-core 的对外入口。默认走网关 8080（顺带验证鉴权链路是通的）。

.PARAMETER Token
    网关鉴权 token，默认取自 gateway/application.yml 的演示值。

.PARAMETER CaseId
    只跑某一题，如 Q15。调试用。

.PARAMETER DelayMs
    e2e 档每题之间的间隔，避免把在线 API 打到限流。

.PARAMETER SearchMode
    rag 档的检索模式：keyword（默认）| vector | hybrid。
    三种模式跑同一套题，用来做"关键词 vs 向量 vs 混合"的对照实验。

.PARAMETER Engine
    e2e 档的诊断引擎：react（默认）| fc。
    用来做"文本 ReAct vs 原生 Function Calling"的对照实验。

.EXAMPLE
    .\run-eval.ps1 -Mode rag
    .\run-eval.ps1 -Mode rag -SearchMode vector
    .\run-eval.ps1 -Mode rag -SearchMode hybrid
    .\run-eval.ps1 -Mode e2e
    .\run-eval.ps1 -Mode e2e -Engine fc
    .\run-eval.ps1 -Mode e2e -CaseId Q15
#>
[CmdletBinding()]
param(
    [ValidateSet('rag', 'e2e', 'all')]
    [string]$Mode = 'rag',
    [string]$RagUrl = 'http://127.0.0.1:8083',
    [string]$AgentUrl = 'http://127.0.0.1:8080',
    [string]$Token = 'demo-token-123',
    [string]$CaseId = '',
    [int]$DelayMs = 800,
    [string]$OutDir = '',
    [ValidateSet('keyword', 'vector', 'hybrid')]
    [string]$SearchMode = 'keyword',
    [ValidateSet('react', 'fc')]
    [string]$Engine = 'react'
)

# 参数默认值里的 $PSScriptRoot 在 powershell -File 调用时是空的，所以在正文里再兜一次
if (-not $OutDir) { $OutDir = $PSScriptRoot }

$ErrorActionPreference = 'Stop'
$casesPath = Join-Path $PSScriptRoot 'cases.tsv'

# ============================================================================
# 一、基础工具函数
# ============================================================================

function Read-Cases {
    # 用 Get-Content -Encoding UTF8 而不是 Import-Csv 直接读文件：
    # Windows PowerShell 5.1 的 Import-Csv 默认按 ANSI 解码，中文会变乱码。
    $csv = (Get-Content -Path $casesPath -Encoding UTF8) -join "`n" | ConvertFrom-Csv -Delimiter "`t"
    if ($CaseId) {
        $csv = $csv | Where-Object { $_.id -eq $CaseId }
        if (-not $csv) { throw "cases.tsv 里没有题号 $CaseId" }
    }
    return @($csv)
}

function Invoke-Json {
    param([string]$Uri, [string]$Json, [hashtable]$Headers = @{})
    # 不用 Invoke-RestMethod：Windows PowerShell 5.1 在响应头没有 charset 时会按
    # ISO-8859-1 解码，中文全变乱码（Spring 返回的正是 application/json 不带 charset）。
    # 这里用 HttpClient 直接拿字节，自己按 UTF-8 解，两个 PowerShell 版本行为一致。
    try {
        if (-not ([System.Management.Automation.PSTypeName]'System.Net.Http.HttpClient').Type) {
            Add-Type -AssemblyName System.Net.Http
        }
    }
    catch { }

    $client = New-Object System.Net.Http.HttpClient
    $client.Timeout = [TimeSpan]::FromSeconds(180)
    try {
        foreach ($k in $Headers.Keys) {
            [void]$client.DefaultRequestHeaders.TryAddWithoutValidation($k, $Headers[$k])
        }
        # body 也必须显式按 UTF-8 编码，否则中文参数到服务端变问号
        $content = New-Object System.Net.Http.StringContent($Json, [System.Text.Encoding]::UTF8, 'application/json')
        $resp = $client.PostAsync($Uri, $content).GetAwaiter().GetResult()
        $bytes = $resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
        $text = [System.Text.Encoding]::UTF8.GetString($bytes)
        if (-not $resp.IsSuccessStatusCode) {
            throw "HTTP $([int]$resp.StatusCode) $($resp.StatusCode): $text"
        }
        return ($text | ConvertFrom-Json)
    }
    finally {
        $client.Dispose()
    }
}

function Get-Percentile {
    param($Values, [double]$P)
    $s = @($Values | Sort-Object)
    if ($s.Count -eq 0) { return 0 }
    $idx = [Math]::Ceiling($P * $s.Count) - 1
    if ($idx -lt 0) { $idx = 0 }
    if ($idx -ge $s.Count) { $idx = $s.Count - 1 }
    return $s[$idx]
}

function Split-Tools {
    param([string]$Spec)
    if ([string]::IsNullOrWhiteSpace($Spec) -or $Spec -eq 'none') { return @() }
    # cases.tsv 里写的是人类可读的别名（logs / knowledge），
    # 实际返回的 trace.action 是工具注册名（search_logs / search_knowledge），这里做一次映射。
    return @($Spec -split '\+' | ForEach-Object {
        switch ($_.Trim()) {
            'logs'      { 'search_logs' }
            'knowledge' { 'search_knowledge' }
            default     { $_.Trim() }
        }
    } | Where-Object { $_ })
}

function Write-Step {
    param([string]$Text)
    Write-Host "  $Text" -ForegroundColor DarkGray
}

# ============================================================================
# 二、rag 档：只测检索
# ============================================================================

function Invoke-RagEval {
    param($Cases, [string]$Field)

    # 两档检索口径，答案完全相同、只有"喂给检索器的查询"不同：
    #   keywords —— 假设模型完美提取了关键词（上限）
    #   question —— 直接拿用户原句去检索（真实下限：不做关键词提取会掉多少）
    # 两档的差值，就是"关键词提取这个环节"的价值。
    $label = if ($Field -eq 'keywords') { "A 档：理想关键词 · $SearchMode" } else { "B 档：用户原句 · $SearchMode" }

    # 负样本（expectedDocId = 0）在检索层不评分：
    # 关键词检索没有"相关度阈值"，总会返回 topK，判断"该不该拒答"是模型的事 → 放到 e2e 测。
    $scored = @($Cases | Where-Object { [int]$_.expectedDocId -gt 0 })
    if ($scored.Count -eq 0) { throw '没有可评分的正样本（expectedDocId > 0）' }

    Write-Host "`n[rag] $label — 共 $($scored.Count) 题 → $RagUrl" -ForegroundColor Cyan

    $rows = @()
    $i = 0
    # 预热一次再开始计时：第一次调用要付 JVM JIT + Hikari 建连 + 类加载的代价，
    # 不预热的话 P95 会被这一发冷启动污染（实测 A 档 P95 从 77ms 降到 20ms 以内）。
    try { [void](Invoke-Json -Uri "$RagUrl/api/rag/search" -Json "{`"query`":`"warmup`",`"limit`":1,`"mode`":`"$SearchMode`"}") } catch { }
    foreach ($c in $scored) {
        $i++
        $query = [string]$c.$Field
        $body = @{ query = $query; limit = 3; mode = $SearchMode } | ConvertTo-Json -Compress
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            $resp = Invoke-Json -Uri "$RagUrl/api/rag/search" -Json $body
        }
        catch {
            throw "调用 rag-service 失败（$RagUrl）：$($_.Exception.Message)`n请先启动：java -jar rag-service/target/rag-service-1.0.0.jar --spring.profiles.active=h2 --spring.cloud.nacos.discovery.enabled=false"
        }
        $sw.Stop()

        $expected = [int]$c.expectedDocId
        $rank = 0
        $ids = @()
        $title = ''
        $n = 0
        foreach ($d in @($resp.docs)) {
            if ($null -eq $d) { continue }
            $n++
            $ids += [int]$d.id
            if ([int]$d.id -eq $expected -and $rank -eq 0) { $rank = $n; $title = $d.title }
        }

        $rows += [pscustomobject]@{
            id       = $c.id
            expected = $expected
            rank     = $rank
            got      = ($ids -join ',')
            ms       = [int]$sw.ElapsedMilliseconds
            terms    = ($resp.matchedTerms -join ' ')
            title    = $title
            query    = $query
        }

        $mark = if ($rank -eq 1) { '✅' } elseif ($rank -ge 2 -and $rank -le 3) { '🟡' } else { '❌' }
        Write-Step ("{0} expect={1} got=[{2}] rank={3} {4} {5}ms" -f $c.id, $expected, ($ids -join ','), $rank, $mark, [int]$sw.ElapsedMilliseconds)
    }

    # ---------- 指标 ----------
    $n1 = @($rows | Where-Object { $_.rank -eq 1 }).Count
    $n3 = @($rows | Where-Object { $_.rank -ge 1 -and $_.rank -le 3 }).Count
    $mrr = 0.0
    foreach ($r in $rows) { if ($r.rank -gt 0) { $mrr += 1.0 / $r.rank } }
    $mrr = $mrr / $rows.Count
    $ms = @($rows | ForEach-Object { $_.ms })

    return [pscustomobject]@{
        kind       = 'rag'
        field      = $Field
        label      = $label
        searchMode = $SearchMode
        total      = $rows.Count
        hit1       = $n1 / $rows.Count
        hit3       = $n3 / $rows.Count
        mrr        = $mrr
        avgMs      = [Math]::Round((($ms | Measure-Object -Average).Average), 1)
        p95Ms      = Get-Percentile -Values $ms -P 0.95
        rows       = $rows
    }
}

# ============================================================================
# 三、e2e 档：端到端
# ============================================================================

function Invoke-E2eEval {
    param($Cases)

    Write-Host "`n[e2e] 端到端评测（engine=$Engine），共 $($Cases.Count) 题 → $AgentUrl" -ForegroundColor Cyan
    $headers = @{ Authorization = "Bearer $Token" }

    $rows = @()
    foreach ($c in $Cases) {
        $body = @{ conversationId = "eval-$($c.id)"; question = $c.question } | ConvertTo-Json -Compress
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            $resp = Invoke-Json -Uri "$AgentUrl/api/agent/diagnose?engine=$Engine" -Json $body -Headers $headers
        }
        catch {
            throw "调用 agent-core 失败（$AgentUrl）：$($_.Exception.Message)`n检查：Nacos 起了吗？四个服务都起来了吗？DEEPSEEK_API_KEY 配了吗？"
        }
        $sw.Stop()

        # 实际被调用的工具（去重，保持顺序）
        $used = @()
        # 工具"调用次数"（不去重）：FC 一轮可能并发调多个工具，ReAct 一轮一个动作。
        # 这两个计数口径必须分开看，否则两个引擎的"平均轮数"不可比。
        $toolCalls = 0
        foreach ($s in @($resp.trace)) {
            if ($null -eq $s) { continue }
            if (-not [string]::IsNullOrWhiteSpace($s.action)) { $toolCalls++ }
            if (-not [string]::IsNullOrWhiteSpace($s.action) -and $used -notcontains $s.action) { $used += $s.action }
        }

        # 时间 / Token 统计（来自 agent-core 的 trace.llmMs / trace.toolMs / usage 字段）。
        # FC 一轮并发调用多个工具时，同一次 LLM 调用的耗时会在多条 trace 上重复出现，
        # 所以 LLM 耗时按 step 去重后再求和；工具耗时则逐条累加。
        $llmByStep = @{}
        $toolMsTotal = 0
        foreach ($s in @($resp.trace)) {
            if ($null -eq $s) { continue }
            if (-not $llmByStep.ContainsKey([int]$s.step)) { $llmByStep[[int]$s.step] = [int]$s.llmMs }
            $toolMsTotal += [int]$s.toolMs
        }
        $llmMsTotal = 0
        foreach ($v in $llmByStep.Values) { $llmMsTotal += [int]$v }
        $tokens = if ($resp.usage) { [int]$resp.usage.totalTokens } else { 0 }

        $exp = Split-Tools $c.expectedTools
        $anyTool = ($c.expectedTools -eq 'any')

        # 召回：期望的工具一个都没漏
        $hitAll = $true
        foreach ($t in $exp) { if ($used -notcontains $t) { $hitAll = $false } }
        # 精确：没有多调期望之外的工具
        $noExtra = $true
        foreach ($t in $used) { if ($exp -notcontains $t) { $noExtra = $false } }

        $answer = [string]$resp.answer
        $hasCause = $answer -match '根因'
        $hasAction = $answer -match '(建议|处置|方案|修复)'
        # 拒答判定：模型明确说"不归我管/知识库没有/无法确认"才算，不是看它有没有给建议。
        # 注意 Q17 这类越界问题说的是"不属于运维排障范畴/无法回答"，要一并覆盖。
$abstained = $answer -match '(未收录|没有收录|知识库(中|里)?(没有|未)|无法确认|无法直接回答|无法回答|建议人工|超出.{0,8}范围|不在.{0,8}范围|不属于)'
        $isNegative = ([int]$c.expectedDocId -eq 0)

        $rows += [pscustomobject]@{
            id         = $c.id
            status     = $resp.status
            steps      = [int]$resp.steps
            toolCalls  = $toolCalls
            ms         = [int]$resp.elapsedMs
            wallMs     = [int]$sw.ElapsedMilliseconds
            tokens     = $tokens
            llmMs      = $llmMsTotal
            toolMs     = $toolMsTotal
            expected   = $c.expectedTools
            used       = ($used -join '+')
            hitAll     = $hitAll
            noExtra    = $noExtra
            anyTool    = $anyTool
            hasCause   = $hasCause
            hasAction  = $hasAction
            abstained  = $abstained
            isNegative = $isNegative
            answerLen  = $answer.Length
        }

        $mark = if ($hitAll -and ($noExtra -or $anyTool)) { '✅' } else { '🟡' }
        Write-Step ("{0} {1,-16} step={2} {3,6}ms {4} answer={5}字" -f $c.id, $resp.status, $resp.steps, [int]$resp.elapsedMs, $mark, $answer.Length)

        if ($DelayMs -gt 0) { Start-Sleep -Milliseconds $DelayMs }
    }

    # ---------- 指标 ----------
    $scored = @($rows | Where-Object { -not $_.anyTool })
    $recall = if ($scored.Count) { @($scored | Where-Object { $_.hitAll }).Count / $scored.Count } else { 0 }
    $precise = if ($scored.Count) { @($scored | Where-Object { $_.noExtra }).Count / $scored.Count } else { 0 }
    $neg = @($rows | Where-Object { $_.isNegative })
    $abstainRate = if ($neg.Count) { @($neg | Where-Object { $_.abstained }).Count / $neg.Count } else { 0 }
    $complete = @($rows | Where-Object { $_.hasCause -and $_.hasAction }).Count / $rows.Count
    $stepsArr = @($rows | ForEach-Object { $_.steps })
    $toolArr = @($rows | ForEach-Object { $_.toolCalls })
    $msArr = @($rows | ForEach-Object { $_.ms })
    $tokenArr = @($rows | ForEach-Object { $_.tokens })
    $llmArr = @($rows | ForEach-Object { $_.llmMs })
    $toolMsArr = @($rows | ForEach-Object { $_.toolMs })

    return [pscustomobject]@{
        kind        = 'e2e'
        engine      = $Engine
        total       = $rows.Count
        recall      = $recall
        precision   = $precise
        abstainRate = $abstainRate
        complete    = $complete
        avgSteps    = [Math]::Round((($stepsArr | Measure-Object -Average).Average), 2)
        avgToolCalls = [Math]::Round((($toolArr | Measure-Object -Average).Average), 2)
        avgTokens   = [Math]::Round((($tokenArr | Measure-Object -Average).Average), 0)
        avgLlmMs    = [Math]::Round((($llmArr | Measure-Object -Average).Average), 0)
        avgToolMs   = [Math]::Round((($toolMsArr | Measure-Object -Average).Average), 0)
        p95Ms       = Get-Percentile -Values $msArr -P 0.95
        rows        = $rows
    }
}

# ============================================================================
# 四、报告输出
# ============================================================================

function Format-Rate { param([double]$V) return ('{0:N1}%' -f ($V * 100)) }

function Write-Report {
    param($Rags, $E2e)

    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $tag = if ($Mode -eq 'rag') { "rag-$SearchMode" } elseif ($Mode -eq 'e2e') { "e2e-$Engine" } else { 'all' }
    $md = Join-Path $OutDir "baseline-$stamp-$tag.md"
    $js = Join-Path $OutDir "baseline-$stamp-$tag.json"
    $L = New-Object System.Collections.Generic.List[string]

    $L.Add("# 评测基线 $stamp")
    $L.Add('')
        $L.Add('> 由 `eval/run-eval.ps1` 生成。同一套题用于「改造前后 / 不同方案」的回归对比。')
    $L.Add('')

    if ($Rags) {
        $L.Add('## 一、检索质量（rag 档）')
        $L.Add('')
        $L.Add('两档口径，题库完全相同，只有「喂给检索器的查询」不同：**A 档**用 `keywords` 列（理想关键词，衡量检索器本身）；**B 档**用 `question` 列（用户原句，衡量「关键词提取」这个环节的价值）。')
        $L.Add('')
        $L.Add('| 口径 | hit@1 | hit@3 | MRR | 结论 |')
        $L.Add('|------|-------|-------|-----|------|')
        foreach ($x in $Rags) {
            $L.Add("| $($x.label) | $(Format-Rate $x.hit1) | $(Format-Rate $x.hit3) | $('{0:N3}' -f $x.mrr) | $(if ($x.hit1 -ge 0.70) { '✅ 达标' } else { '❌ 未达标' }) |")
        }
        $L.Add('')
    }
    foreach ($Rag in @($Rags)) {
        if (-not $Rag) { continue }
        $L.Add("### $($Rag.label)")
        $L.Add('')
        $L.Add('| 指标 | 值 | 合格线 | 结论 |')
        $L.Add('|------|-----|--------|------|')
        $L.Add("| hit@1 | $(Format-Rate $Rag.hit1) | ≥ 70% | $(if ($Rag.hit1 -ge 0.70) { '✅' } else { '❌' }) |")
        $L.Add("| hit@3 | $(Format-Rate $Rag.hit3) | ≥ 90% | $(if ($Rag.hit3 -ge 0.90) { '✅' } else { '❌' }) |")
        $L.Add("| MRR | $('{0:N3}' -f $Rag.mrr) | ≥ 0.80 | $(if ($Rag.mrr -ge 0.80) { '✅' } else { '❌' }) |")
        $L.Add("| 平均耗时 | $($Rag.avgMs) ms | — | — |")
        $L.Add("| P95 耗时 | $($Rag.p95Ms) ms | < 50ms | $(if ($Rag.p95Ms -lt 50) { '✅' } else { '❌' }) |")
        $L.Add('')
        $L.Add('### 逐题明细')
        $L.Add('')
        $L.Add('| 题号 | 期望文档 | 实得 | 排名 | 命中标题 | 耗时 |')
        $L.Add('|------|----------|------|------|----------|------|')
        foreach ($r in $Rag.rows) {
            $mark = if ($r.rank -eq 1) { '✅1' } elseif ($r.rank -le 3 -and $r.rank -ge 1) { "🟡$($r.rank)" } else { '❌' }
            $L.Add("| $($r.id) | $($r.expected) | [$($r.got)] | $mark | $($r.title) | $($r.ms)ms |")
        }
        $L.Add('')
        $miss = @($Rag.rows | Where-Object { $_.rank -ne 1 })
        if ($miss.Count -gt 0) {
            $L.Add('### 错例题（面试重点：能讲清为什么错）')
            $L.Add('')
            foreach ($r in $miss) {
                $L.Add("- **$($r.id)** 期望文档 $($r.expected)，实际返回 [$($r.got)]，实际用的检索词：``$($r.terms)``")
            }
            $L.Add('')
        }
    }

    if ($E2e) {
        if ($Rags) { $L.Add('## 二、端到端（e2e 档）') } else { $L.Add('## 一、端到端（e2e 档）') }
        $L.Add('')
        $L.Add("> 诊断引擎：**$($E2e.engine)**（文本 ReAct / 原生 Function Calling 对照用同一套题）")
        $L.Add('')
        $L.Add('| 指标 | 值 | 合格线 | 结论 |')
        $L.Add('|------|-----|--------|------|')
        $L.Add("| 工具选择召回 | $(Format-Rate $E2e.recall) | ≥ 90% | $(if ($E2e.recall -ge 0.90) { '✅' } else { '❌' }) |")
        $L.Add("| 工具选择精确 | $(Format-Rate $E2e.precision) | ≥ 80% | $(if ($E2e.precision -ge 0.80) { '✅' } else { '❌' }) |")
        $L.Add("| 平均轮数（LLM 循环次数） | $($E2e.avgSteps) | ≤ 4 | $(if ($E2e.avgSteps -le 4) { '✅' } else { '❌' }) |")
        $L.Add("| 平均工具调用次数 | $($E2e.avgToolCalls) | — | — |")
        $L.Add("| 平均 Token 消耗 | $($E2e.avgTokens) | — | — |")
        $L.Add("| 平均 LLM 耗时 | $($E2e.avgLlmMs) ms | — | — |")
        $L.Add("| 平均工具耗时 | $($E2e.avgToolMs) ms | — | — |")
        $L.Add("| P95 延迟 | $($E2e.p95Ms) ms | < 30000ms | $(if ($E2e.p95Ms -lt 30000) { '✅' } else { '❌' }) |")
        $L.Add("| 报告完整率 | $(Format-Rate $E2e.complete) | ≥ 90% | $(if ($E2e.complete -ge 0.90) { '✅' } else { '❌' }) |")
        $L.Add("| 拒答准确率（负样本） | $(Format-Rate $E2e.abstainRate) | ≥ 75% | $(if ($E2e.abstainRate -ge 0.75) { '✅' } else { '❌' }) |")
        $L.Add('')
        $L.Add('### 逐题明细')
        $L.Add('')
        $L.Add('| 题号 | 状态 | 轮数 | 工具调用 | 耗时 | Token | LLM耗时 | 工具耗时 | 期望工具 | 实际工具 | 召回 | 精确 | 含根因 | 含建议 | 拒答 |')
        $L.Add('|------|------|------|----------|------|-------|---------|----------|----------|----------|------|------|--------|--------|------|')
        foreach ($r in $E2e.rows) {
            $recallMark = if ($r.anyTool) { '—' } elseif ($r.hitAll) { '✅' } else { '❌' }
            $preciseMark = if ($r.anyTool) { '—' } elseif ($r.noExtra) { '✅' } else { '❌' }
            $L.Add("| $($r.id) | $($r.status) | $($r.steps) | $($r.toolCalls) | $($r.ms)ms | $($r.tokens) | $($r.llmMs)ms | $($r.toolMs)ms | $($r.expected) | $($r.used) | $recallMark | $preciseMark | $(if ($r.hasCause) { '✅' } else { '❌' }) | $(if ($r.hasAction) { '✅' } else { '❌' }) | $(if ($r.isNegative) { if ($r.abstained) { '✅' } else { '❌编造' } } else { '—' }) |")
        }
        $L.Add('')
    }

    $L.Add('## 怎么用这份基线')
    $L.Add('')
    $L.Add('1. **存档**：这份 `.md` 和 `.json` 是「改造前」的证据，别覆盖。')
    $L.Add('2. **改造后回归**：同一套命令再跑一次，逐项对比。')
    $L.Add('3. **面试话术**：先说指标怎么设计的，再说数字——指标设计体现工程思维，数字只证明你跑过。')
    $L.Add('4. **重点看你错在哪**：错例题的「实际检索词」一列，能直接说明是关键词生成的问题还是打分的问题。')

    $text = $L -join "`r`n"
    [System.IO.File]::WriteAllText($md, $text, (New-Object System.Text.UTF8Encoding($false)))

    $payload = [pscustomobject]@{
        generatedAt = (Get-Date -Format 'o')
        mode        = $Mode
        engine      = if ($Mode -in @('e2e', 'all')) { $Engine } else { $null }
        searchMode  = if ($Mode -in @('rag', 'all')) { $SearchMode } else { $null }
        rag         = $Rags
        e2e         = $E2e
    }
    [System.IO.File]::WriteAllText($js, ($payload | ConvertTo-Json -Depth 6), (New-Object System.Text.UTF8Encoding($false)))

    return @{ md = $md; json = $js }
}

# ============================================================================
# 五、主流程
# ============================================================================

$cases = @(Read-Cases)
Write-Host "评测集：$casesPath（$($cases.Count) 题）" -ForegroundColor Gray

$ragResults = @()
$e2eResult = $null

if ($Mode -in @('rag', 'all')) {
    $ragResults += Invoke-RagEval -Cases $cases -Field 'keywords'
    $ragResults += Invoke-RagEval -Cases $cases -Field 'question'
}
if ($Mode -in @('e2e', 'all')) {
    if (-not $env:DEEPSEEK_API_KEY) {
        Write-Host "`n⚠ 环境变量 DEEPSEEK_API_KEY 未设置（若服务端已配置 local application-secret.yml 则不受影响）。" -ForegroundColor Yellow
    }
    $e2eResult = Invoke-E2eEval -Cases $cases
}

$out = Write-Report -Rags $ragResults -E2e $e2eResult
Write-Host "`n报告已生成：" -ForegroundColor Green
Write-Host "  $($out.md)"
Write-Host "  $($out.json)"
