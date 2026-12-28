#requires -Version 7.0
# Offline integration tests. All discovery files and the HTTP service belong to this test.
param([switch]$Benchmark)

$ErrorActionPreference = 'Stop'
$module = Import-Module "$PSScriptRoot/../McDevBridge.psm1" -PassThru
$previousIndexDir = & $module { $script:indexDir }
$cli = "$PSScriptRoot/../bridge_cli.ps1"
$root = Join-Path $PSScriptRoot ('.mock-' + [guid]::NewGuid().ToString('N'))
$disc = Join-Path $root 'mc_dev_bridge/discovery.json'
$cfg = Join-Path $root 'config/mc_dev_bridge-common.toml'
$missing = Join-Path $root 'missing'
$indexDir = Join-Path $root 'index'
$indexPath = Join-Path $indexDir 'instance.json'
$otherDisc = Join-Path $root 'run/mc_dev_bridge/discovery.json'
$watcher = $null
$requests = [Collections.Concurrent.ConcurrentQueue[string]]::new()
$fail = '{"ok":false,"error":{"code":"TOOL_DISABLED","message":"Disabled","details":{"test":42}}}'
$listener = [Net.HttpListener]::new()
$session = $null
$job = $null

function Assert-Condition($Condition, [string]$Description) {
    if (!$Condition) { throw "Assertion failed. $Description" }
}
function Assert-Failure([scriptblock]$Action, [string]$Pattern) {
    try { $null = & $Action } catch {
        if ($_.Exception.Message -notmatch $Pattern) { throw }
        return
    }
    throw "Expected failure matching $Pattern"
}
function Wait-MockRollback {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        Start-Sleep -Milliseconds 50
        $record = Get-Content -Raw -LiteralPath $disc | ConvertFrom-Json
        if (!$live.eval -and !$record.capabilities.eval -and $live.token -ceq $record.token) { return }
    } while ($timer.Elapsed.TotalSeconds -lt 3)
    throw 'Mock watcher failed to confirm rollback.'
}
function Assert-CheckedCall([string]$Tool, [string]$Outcome, [hashtable]$Options, [string]$Reason) {
    $codes = @{ OK=0; FAILED=1; BLOCKED=2; UNKNOWN=3 }
    $before = $requests.Count
    $json = & $cli check $Tool -GameDir $root @Options
    Assert-Condition ($LASTEXITCODE -eq $codes[$Outcome]) "$Tool exit code for $Outcome (got $LASTEXITCODE)"
    Assert-Condition (($json -join '') -notmatch 'mock-only|rotated-mock') "$Tool safe check output"
    $reply = $json | ConvertFrom-Json
    Assert-Condition ($reply.outcome -ceq $Outcome -and (!$Reason -or $reply.reason -match $Reason)) "$Tool expected $Outcome $Reason"
    # Drain the single-threaded listener after cancellation before counting requests.
    if ($Outcome -eq 'UNKNOWN') { $null = Get-McBridgeInfo $session -Tools }
    $calls = @($requests.ToArray() | Select-Object -Skip $before | Where-Object {
        $_ -like '/api/tools/*' -and $_ -notin '/api/tools/runtime.info','/api/tools/client.worlds'
    })
    if ($Outcome -eq 'BLOCKED') {
        Assert-Condition ($calls.Count -eq 0) "$Tool blocked before dispatch"
    } else {
        $canonical = $Tool -creplace '^([^_.]+)_', '$1.'
        Assert-Condition ($calls.Count -eq 1 -and $calls[0] -ceq "/api/tools/$canonical") "$Tool sent exactly once"
        if ($Outcome -ne 'UNKNOWN') {
            Assert-Condition ($reply.httpStatus -eq 200 -and $reply.response.ok -and $reply.response.tool -ceq $canonical) "$Tool HTTP 200 envelope"
        }
    }
    return $reply
}

try {
    $freePort = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $freePort.Start()
    $port = $freePort.LocalEndpoint.Port
    $freePort.Stop()
    $listener.Prefixes.Add("http://127.0.0.1:$port/")
    $listener.Start()
    $null = New-Item -Type Directory -Path (Split-Path $disc),(Split-Path $cfg),$missing,$indexDir,(Split-Path $otherDisc) -Force
    & $module { param($dir) $script:indexDir = $dir } $indexDir
    $discovery = @{ pid=$PID; token='mock-only'; port=$port; gameDir=$root; capabilities=@{eval=$false}
        dist='CLIENT'; modVersion='0.2.0'
        restBaseUrl="http://127.0.0.1:$port/api" }
    # Live answers can change independently of the discovery file and the session summary.
    $live = [hashtable]::Synchronized(@{
        pid=$PID; gameDir=$root; dist='CLIENT'; modVersion='0.2.0'; levelId='flat'
        token=$discovery.token; eval=$false; switches=$false; toggleTests=$false
    })
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    $original = @'
# enableEval = true
[bridge]
    enableEval = false # preserve comment
[other]
enableEval = false
'@
    Set-Content -LiteralPath $cfg -Value $original -Encoding utf8BOM -NoNewline
    $job = Start-ThreadJob -ArgumentList $listener,$requests,$fail,$cfg,$disc,$live -ScriptBlock {
        param($Server, $Requests, $Failure, $Config, $Discovery, $Live)
        $catalog = foreach ($group in @{
            READ='runtime.info','client.worlds','world.inspect','world.assert','logs.query','client.state','reflect.inspect'
            WRITE='world.set_blocks','command.run','scenario.run','client.join_world'
            EVAL='eval.java','eval.js'
        }.GetEnumerator()) {
            foreach ($name in $group.Value) {
                @{canonicalName=$name; accessLevel=$group.Key; enabled=($name -ne 'eval.java')}
            }
        }
        while ($Server.IsListening) {
            try { $ctx = $Server.GetContext() } catch { break }
            $req = $ctx.Request
            $path = $req.Url.AbsolutePath
            $Requests.Enqueue($path)
            $reader = [IO.StreamReader]::new($req.InputStream)
            $body = $reader.ReadToEnd()
            $reader.Dispose()
            $res = $ctx.Response
            $text = if ($path -eq '/api/health') {
                '{"ok":true,"service":"mc_dev_bridge"}'
            } elseif ($req.Headers['Authorization'] -cne "Bearer $($Live.token)") {
                $res.StatusCode = 401
                '{"ok":false}'
            } else {
                switch ($path) {
                    '/api/tools' {
                        if ($Live.toggleTests) {
                            foreach ($item in $catalog) {
                                if ($item.accessLevel -eq 'EVAL') { $item.enabled = $Live.eval -and !$Live.badCatalog }
                                if ($item.canonicalName -eq 'command.run') { $item.enabled = $Live.modVersion -eq '0.2.0' }
                            }
                        }
                        $tools = if ($Live.dist -eq 'CLIENT') { $catalog } else {
                            $catalog | Where-Object { $_.canonicalName -notlike 'client.*' }
                        }
                        @{ok=$true;tools=$tools} | ConvertTo-Json -Depth 4 -Compress
                    }
                    '/api/tools/runtime.info' {
                        $flags = @{serverAvailable=$true;latestLogSeq=42;enableEval=$Live.eval;enableWriteTools=$true}
                        if ($Live.modVersion -eq '0.2.1') {
                            $flags += @{enableCommandTool=$false;maxCommandPermissionLevel=2;enableScreenshots=$false
                                enableStaticFieldReads=$Live.switches;enableMultiplayerJoin=$Live.switches}
                        }
                        @{ok=$true;tool='runtime.info';data=@{
                            pid=$Live.pid; gameDir=$Live.gameDir.Replace('\','/'); dist=$Live.dist; modVersion=$Live.modVersion
                            bridge=$flags
                            jvm=@{javaCompilerAvailable=$true;kubejsDetected=$false}
                        }} | ConvertTo-Json -Depth 4 -Compress
                    }
                    '/api/tools/client.worlds' {
                        @{ok=$true;tool='client.worlds';data=@{inWorld=[bool]$Live.levelId;currentLevelId=$Live.levelId}} |
                            ConvertTo-Json -Compress
                    }
                    '/api/tools/eval.java' { $res.StatusCode = 403; $Failure }
                    '/api/tools/command.run' {
                        if ($body -match 'devbridge token rotate') {
                            $record = Get-Content -Raw -LiteralPath $Discovery | ConvertFrom-Json
                            $record.token = 'rotated-mock'
                            $record | ConvertTo-Json | Set-Content -LiteralPath $Discovery
                            '{"ok":true,"data":{"succeeded":true,"messages":["rotated-mock"]}}'
                        } elseif ($body -match 'devbridge reload') {
                            $record = Get-Content -Raw -LiteralPath $Discovery | ConvertFrom-Json
                            if ($record.refuseReload) { $res.StatusCode = 403; $Failure; break }
                            $Live.eval = $record.capabilities.eval = (Get-Content -LiteralPath $Config -Raw) -match '(?m)^\s*enableEval = true'
                            $record | ConvertTo-Json | Set-Content -LiteralPath $Discovery
                            '{"ok":true,"data":{"succeeded":true}}'
                        } else {
                            if ($body -match 'server-timeout') {
                                $res.StatusCode = 408
                                '{"ok":false,"tool":"command.run","error":{"code":"TIMEOUT","message":"mock-only"}}'
                                break
                            }
                            if ($body -match 'slow-command') { Start-Sleep -Milliseconds 1300 }
                            '{"ok":true,"tool":"command.run","data":{"succeeded":false}}'
                        }
                    }
                    '/api/tools/scenario_run' { '{"ok":true,"data":{"status":"FAIL"}}' }
                    '/api/tools/scenario.run' { '{"ok":true,"tool":"scenario.run","data":{"status":"FAIL"}}' }
                    '/api/tools/world.assert' { '{"ok":true,"tool":"world.assert","data":{"passed":false}}' }
                    '/api/tools/world.set_blocks' { '{"ok":true,"tool":"world.set_blocks","data":{"errors":["bad"]}}' }
                    '/api/tools/client.state' { '{"ok":true,"tool":"client.state","data":{},"diagnostics":{"errorCount":1}}' }
                    '/api/tools/client.join_world' {
                        '{"ok":true,"tool":"client.join_world","data":{"entered":true,"args":' + $body + '}}'
                    }
                    '/api/tools/world.inspect' {
                        $block = ConvertFrom-Json -InputObject $body -AsHashtable
                        $block.chunkLoaded = (!$block.pos -or $block.pos[0] -ne -1)
                        @{ok=$true;tool='world.inspect';data=$block} | ConvertTo-Json -Depth 6 -Compress
                    }
                    '/api/tools/slow.write' { Start-Sleep -Milliseconds 1300; '{"ok":true,"data":{}}' }
                    default { '{"ok":true,"tool":"' + $path.Split('/')[-1] + '","data":' + $body + '}' }
                }
            }
            $bytes = [Text.Encoding]::UTF8.GetBytes($text)
            try {
                $res.ContentType = 'application/json; charset=utf-8'
                $res.ContentLength64 = $bytes.Length
                $res.OutputStream.Write($bytes,0,$bytes.Length)
            } finally { $res.Close() }
        }
    }

    $session = Connect-McBridge -GameDir $root -ExpectedLevelId flat
    Assert-Condition (($session | ConvertTo-Json -Depth 10) -notmatch 'token|mock-only') 'Safe public session'
    foreach ($n in 1..4) {
        $data = Invoke-McBridgeTool $session world.inspect @{n=$n; keyword='测试'}
        Assert-Condition ($data.n -eq $n -and $data.keyword -ceq '测试') 'UTF-8 data'
    }
    Assert-Condition ($requests.Count -eq 6 -and @($requests | Where-Object { $_ -eq '/api/health' }).Count -eq 1) 'Single health probe'
    Assert-Failure { Invoke-McBridgeTool $session eval.java } 'TOOL_DISABLED'
    $reply = Invoke-McBridgeTool $session eval.java -Envelope
    Assert-Condition (!$reply.ok -and $reply.error.details.test -eq 42) 'Structured failure'
    $echo = Invoke-McBridgeTool $session world.inspect @{keyword='mock-only'} -RawResponse
    Assert-Condition ($echo.Body -notmatch 'mock-only') 'Redacted response'
    Assert-Failure { Invoke-McBridgeTool $session command.run } 'Command failed'
    Assert-Failure { Invoke-McBridgeTool $session scenario_run } 'Scenario failed'
    Assert-Failure { Invoke-McBridgeTool $session world.assert } 'assertion failed'
    Assert-Failure { Invoke-McBridgeTool $session world.set_blocks } 'placement reported'
    Assert-Failure { Invoke-McBridgeTool $session client.state } 'captured'
    Assert-Failure { Connect-McBridge -GameDir $root -ExpectedLevelId FLAT } 'Expected active'
    Push-Location $root
    try {
        Assert-Failure { Connect-McBridge -GameDir $missing } 'No live'
        Assert-Failure { Connect-McBridge -GameDir ' ' } 'blank'
    } finally { Pop-Location }

    & $module {
        if ((Get-BridgeTimeout client.join_world @{} 35) -ne 100 -or
            (Get-BridgeTimeout client_leave_world @{} 35) -ne 40 -or
            (Get-BridgeTimeout client.capture_views @{} 35) -ne 70 -or
            (Get-BridgeTimeout client.wait @{} 1) -ne 20 -or
            (Get-BridgeTimeout client.join_world @{waitForReady=$false} 35) -ne 35 -or
            (Get-BridgeTimeout client.state @{timeoutMs=120001;waitTimeoutMs=80000} 35) -ne 126 -or
            (Get-BridgeTimeout client.state @{timeoutMs=50000;waitTimeoutMs=120001} 35) -ne 131) {
            throw 'Unexpected request deadline'
        }
    }
    $summary = & $cli discover -GameDir $root
    Assert-Condition (($summary -join '') -notmatch 'token|mock-only') 'Safe CLI summary'
    Assert-Condition ((& $cli health -GameDir $root | ConvertFrom-Json).ok) 'CLI health'
    Assert-Condition ((& $cli tools -GameDir $root | ConvertFrom-Json).ok) 'CLI tools'
    Assert-Condition ((& $cli logs -GameDir $root -Keyword '测试' | ConvertFrom-Json).data.keyword -ceq '测试') 'CLI logs'
    $raw = & $cli call eval.java -GameDir $root
    Assert-Condition ($LASTEXITCODE -eq 1 -and $raw -ceq $fail) 'CLI raw 403 and exit code'

    $pins = @{ExpectedPid=$PID;ExpectedLevelId='flat'}
    $write = $pins + @{AllowWrite=$true}
    $eval = $pins + @{AllowEval=$true}
    $target = Get-McBridgeTarget $session @pins
    Assert-Condition ($target.gameDir -ceq $root -and $target.pid -eq $PID -and $target.dist -ceq 'CLIENT' -and
        $target.currentLevelId -ceq 'flat' -and $target.modVersion -ceq '0.2.0') 'SDK target identity'
    Assert-Condition (($target | ConvertTo-Json -Depth 6) -notmatch 'token|mock-only') 'Safe SDK target'
    $raw = & $cli preflight -GameDir $root @pins
    Assert-Condition ($LASTEXITCODE -eq 0 -and $raw -notmatch 'token|mock-only') 'Safe CLI preflight'
    $summary = $raw | ConvertFrom-Json
    Assert-Condition ($summary.pid -eq $PID -and $summary.currentLevelId -ceq 'flat' -and $summary.latestLogSeq -eq 42 -and
        $summary.serverAvailable -and $summary.javaCompilerAvailable -and !$summary.kubejsDetected) 'CLI live target summary'
    Assert-Condition ($summary.tools.'world.inspect' -ceq 'READ' -and $summary.tools.'command.run' -ceq 'WRITE' -and
        $summary.tools.'eval.js' -ceq 'EVAL' -and $summary.tools.'eval.java' -ceq 'DISABLED') 'CLI tool access catalog'
    $raw = & $cli preflight -GameDir $missing
    Assert-Condition ($LASTEXITCODE -eq 2 -and ($raw | ConvertFrom-Json).outcome -ceq 'BLOCKED') 'Preflight missing directory'
    $raw = & $cli preflight -GameDir ' '
    Assert-Condition ($LASTEXITCODE -eq 2 -and ($raw | ConvertFrom-Json).outcome -ceq 'BLOCKED') 'Preflight blank directory'
    $live.gameDir = $missing
    Assert-Failure { Get-McBridgeTarget $session @pins } 'Live runtime'
    $live.gameDir = $root
    $live.pid = $PID + 1
    $null = Assert-CheckedCall command.run BLOCKED $write 'Live runtime'
    $live.pid = $PID
    $null = Assert-CheckedCall command.run BLOCKED @{AllowWrite=$true;ExpectedPid=($PID+1);ExpectedLevelId='flat'} 'PID'
    $live.levelId = 'FLAT'
    Assert-Failure { Get-McBridgeTarget $session @pins } 'ExpectedLevelId'
    $null = Assert-CheckedCall command.run BLOCKED $write 'ExpectedLevelId'
    $live.levelId = 'flat'

    $result = Assert-CheckedCall logs_query OK @{Body='{"keyword":"mock-only"}'}
    Assert-Condition ($result.response.data.keyword -ceq '[redacted]') 'Redacted checked read result'
    $null = Assert-CheckedCall command.run BLOCKED $pins 'AllowWrite'
    $null = Assert-CheckedCall eval.js BLOCKED $pins 'AllowEval'
    $null = Assert-CheckedCall command.run BLOCKED $eval 'AllowWrite'
    $null = Assert-CheckedCall eval.js BLOCKED $write 'AllowEval'
    $null = Assert-CheckedCall eval.js OK $eval
    $null = Assert-CheckedCall command.run BLOCKED @{AllowWrite=$true;ExpectedLevelId='flat'} 'ExpectedPid'
    $null = Assert-CheckedCall command.run BLOCKED @{AllowWrite=$true;ExpectedPid=$PID} 'ExpectedLevelId'
    $null = Assert-CheckedCall eval.java BLOCKED $eval 'disabled'
    $null = Assert-CheckedCall missing.tool BLOCKED $write 'absent'
    $null = Assert-CheckedCall command.run BLOCKED ($write + @{Body='[]'}) 'JSON object'

    $result = Assert-CheckedCall world.assert FAILED @{} 'ASSERTION_FAILED'
    Assert-Condition ($result.response.data.passed -eq $false) 'Preserved failed assertion'
    $null = Assert-CheckedCall world.inspect FAILED @{Body='{"pos":[-1,65,0]}'} 'CHUNK_UNLOADED'
    $null = Assert-CheckedCall world.set_blocks FAILED $write 'PLACEMENT_FAILED'
    $null = Assert-CheckedCall scenario_run FAILED $write 'SCENARIO_FAILED'
    $null = Assert-CheckedCall command.run FAILED $write 'COMMAND_FAILED'
    $null = Assert-CheckedCall client.state FAILED @{} 'ERROR_LOGS'
    $result = Assert-CheckedCall command.run UNKNOWN ($write + @{Body='{"command":"server-timeout"}'}) 'TIMEOUT'
    Assert-Condition ($result.httpStatus -eq 408 -and $result.response.error.message -ceq '[redacted]') 'Redacted timeout envelope'
    $null = Assert-CheckedCall command.run UNKNOWN ($write + @{Body='{"command":"slow-command"}';TimeoutSec=1})
    $live.levelId = $null
    $null = Assert-CheckedCall command.run BLOCKED @{AllowWrite=$true;ExpectedPid=$PID} 'No active client world'
    $null = Assert-CheckedCall client.join_world BLOCKED @{AllowWrite=$true;ExpectedPid=$PID;Body='{"world":"flat","autoConfirmExperimental":null}'} 'boolean'
    $result = Assert-CheckedCall client.join_world OK @{AllowWrite=$true;ExpectedPid=$PID;Body='{"world":"flat"}'}
    Assert-Condition ($result.response.data.args.autoConfirmExperimental -eq $false) 'Join avoids automatic experimental confirmation'
    $live.levelId = 'flat'

    $live.modVersion = '0.1.0'
    Assert-Failure { Get-McBridgeTarget $session } 'Live runtime'
    $discovery.modVersion = $live.modVersion
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    $null = Assert-CheckedCall world.inspect OK @{Body='{"pos":[0,65,0],"includeNbt":false,"includeCapabilities":false}'}
    $null = Assert-CheckedCall world.inspect BLOCKED @{Body='{"fields":["blockId"]}'} '0\.1'
    $null = Assert-CheckedCall logs.query BLOCKED @{Body='{"order":"oldest"}'} '0\.1'
    $null = Assert-CheckedCall scenario.run BLOCKED $write '0\.1'
    $discovery.modVersion = $live.modVersion = '0.2.0'
    $discovery.dist = $live.dist = 'DEDICATED_SERVER'
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    $before = $requests.Count
    $raw = & $cli preflight -GameDir $root -ExpectedPid $PID
    Assert-Condition ($LASTEXITCODE -eq 0 -and ($raw | ConvertFrom-Json).dist -ceq 'DEDICATED_SERVER') 'Dedicated server preflight'
    $null = Assert-CheckedCall client.state BLOCKED @{} 'absent'
    Assert-Condition ('/api/tools/client.worlds' -notin ($requests.ToArray() | Select-Object -Skip $before)) 'Dedicated server skips world list'
    $discovery.dist = $live.dist = 'CLIENT'
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    if ($Benchmark) {
        # Compare the same new CLI and SDK in a warm PowerShell process, excluding game work.
        $payload = @{pos=@(0,65,0);includeNbt=$false;includeCapabilities=$false}
        $samples = @{cli=@();sdk=@()}
        foreach ($round in 1..5) {
            foreach ($mode in $(if ($round % 2) { 'cli','sdk' } else { 'sdk','cli' })) {
                $before = $requests.Count
                $timer = [Diagnostics.Stopwatch]::StartNew()
                if ($mode -eq 'cli') {
                    foreach ($i in 1..30) {
                        $json = ConvertTo-Json -InputObject $payload -Compress
                        $data = (& $cli call world.inspect -GameDir $root -Body $json | ConvertFrom-Json).data
                    }
                } else {
                    $s = Connect-McBridge -GameDir $root
                    try {
                        foreach ($i in 1..30) { $data = Invoke-McBridgeTool $s world.inspect $payload }
                    } finally { Disconnect-McBridge $s }
                }
                $timer.Stop()
                $expected = if ($mode -eq 'cli') { 60 } else { 31 }
                Assert-Condition ($requests.Count - $before -eq $expected -and $data.pos[1] -eq 65) 'Benchmark request count and result'
                $samples[$mode] += [Math]::Round($timer.Elapsed.TotalMilliseconds, 2)
            }
        }
        foreach ($mode in 'cli','sdk') {
            "$mode, 30 calls (ms), median $(($samples[$mode] | Sort-Object)[2]), samples $($samples[$mode] -join ', ')"
        }
    }
    Push-Location $missing
    try {
        $index = @{gameDir=$root;pid=$PID;port=$port;discoveryPath='unused';restBaseUrl='unused'}
        $index | ConvertTo-Json | Set-Content -LiteralPath $indexPath
        $implicit = Connect-McBridge
        try {
            Assert-Condition ($implicit.discoveryPath -ceq $disc) 'Index resolves private discovery'
            $null = Invoke-McBridgeTool $implicit world_inspect
            Assert-Failure { Invoke-McBridgeTool $implicit command.run } 'GameDir'
            Assert-Failure { Invoke-McBridgeTool $implicit eval.js } 'GameDir'
            Assert-Failure { Invoke-McBridgeTool $implicit missing.tool } 'GameDir'
        } finally { Disconnect-McBridge $implicit }
        $index.port++
        $index | ConvertTo-Json | Set-Content -LiteralPath $indexPath
        Assert-Failure { Connect-McBridge } 'No live'
        $index.port--
        $index.pid++
        $index | ConvertTo-Json | Set-Content -LiteralPath $indexPath
        Assert-Failure { Connect-McBridge } 'No live'
        $index.pid--
        $index.token = 'obsolete-mock'
        $index | ConvertTo-Json | Set-Content -LiteralPath $indexPath
        $implicit = Connect-McBridge
        try { $null = Get-McBridgeInfo $implicit -Tools } finally { Disconnect-McBridge $implicit }
        Set-Location $root
        $implicit = Connect-McBridge
        Disconnect-McBridge $implicit
        $second = $discovery.Clone()
        $second.gameDir = Join-Path $root 'run'
        $second | ConvertTo-Json | Set-Content -LiteralPath $otherDisc
        Assert-Failure { Connect-McBridge } 'Multiple live'
    } finally { Pop-Location }

    $live.toggleTests = $true
    Assert-Failure { & $cli eval-toggle -GameDir $root -ExpectedPid ($PID+1) -Enable } 'PID'
    Assert-Failure { & $cli eval-toggle -GameDir $root -Enable } 'ExpectedPid'
    Assert-Failure { & $cli eval-toggle -ExpectedPid $PID -Enable } 'GameDir'
    Assert-Condition ((Get-Content -Raw -LiteralPath $cfg) -ceq $original) 'Unmatched PID leaves eval unchanged'
    $toggle = @{GameDir=$root;ExpectedPid=$PID;TimeoutSec=3}
    $enabled = & $cli eval-toggle @toggle -Enable | ConvertFrom-Json
    Assert-Condition ((Get-Content -Raw -LiteralPath $cfg) -ceq $original.Replace('false #', 'true #')) 'Edit scoped to [bridge]'
    $disabled = & $cli eval-toggle @toggle -Disable | ConvertFrom-Json
    Assert-Condition ($enabled.ok -and $enabled.enableEval -and $disabled.ok -and !$disabled.enableEval) 'Legacy eval toggle'
    Assert-Condition ((Get-Content -LiteralPath $cfg -Raw) -ceq $original -and [IO.File]::ReadAllBytes($cfg)[0] -eq 239) 'TOML BOM and comments preserved'
    $discovery.refuseReload = $true
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    Assert-Failure { & $cli eval-toggle @toggle -Enable } 'restored'
    Assert-Condition ((Get-Content -LiteralPath $cfg -Raw) -ceq $original) 'Rolled back unverified enable'
    Assert-Failure { Invoke-McBridgeTool $session slow.write -TimeoutSec 1 } 'timed out'
    Assert-Condition (@($requests | Where-Object { $_ -eq '/api/tools/slow.write' }).Count -eq 1) 'No write replay'
    $rotated = Invoke-McBridgeTool $session command.run @{command='devbridge token rotate'}
    Assert-Condition ($rotated.messages[0] -ceq '[redacted]') 'Rotated token redaction'
    Assert-Failure { Invoke-McBridgeTool $session client.state } 'Reconnect'
    Disconnect-McBridge $session
    Assert-Failure { Invoke-McBridgeTool $session client.state } 'closed'

    $discovery.modVersion = $live.modVersion = '0.2.1'
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    $summary = & $cli preflight -GameDir $root @pins | ConvertFrom-Json
    Assert-Condition ($summary.enableCommandTool -eq $false -and $summary.maxCommandPermissionLevel -eq 2 -and
        $summary.enableScreenshots -eq $false -and $summary.enableStaticFieldReads -eq $false -and
        $summary.enableMultiplayerJoin -eq $false) 'Security policy summary'
    $join = $write + @{Body='{"serverAddress":"example.invalid"}'}
    $static = @{Body='{"includeStaticValues":true}'}
    $null = Assert-CheckedCall client.join_world BLOCKED $join 'enableMultiplayerJoin'
    $null = Assert-CheckedCall reflect.inspect BLOCKED $static 'enableStaticFieldReads'
    $null = Assert-CheckedCall reflect.inspect OK @{Body='{"includeStaticValues":false}'}
    $live.switches = $true
    $null = Assert-CheckedCall client.join_world OK $join
    $null = Assert-CheckedCall reflect.inspect OK $static
    $session = Connect-McBridge -GameDir $root
    $before = $requests.Count
    $result = & $cli eval-toggle @toggle -Disable | ConvertFrom-Json
    Assert-Condition ($result.ok -and !$result.changed) 'No rotation needed for unchanged state'
    $watcher = Start-ThreadJob -ArgumentList $cfg,$disc,$live -ScriptBlock {
        param($Config, $Discovery, $Live)
        while (!$Live.stop) {
            Start-Sleep -Milliseconds 40
            try { $text = [IO.File]::ReadAllText($Config) } catch { continue }
            $enabled = $text -match '(?m)^\s*enableEval = true'
            if ($enabled -eq $Live.eval) { continue }
            if ($Live.edit) {
                [IO.File]::AppendAllText($Config, '# concurrent change')
                $Live.edit = $false
                $Live.pause = $true
            }
            if ($Live.pause) { continue }
            $record = Get-Content -Raw -LiteralPath $Discovery | ConvertFrom-Json
            if (!$Live.keepToken) { $record.token = $Live.token = [guid]::NewGuid().ToString('N') }
            $Live.eval = $record.capabilities.eval = $enabled
            [IO.File]::WriteAllText("$Discovery.tmp", ($record | ConvertTo-Json))
            [IO.File]::Move("$Discovery.tmp", $Discovery, $true)
        }
    }
    $enabled = & $cli eval-toggle @toggle -Enable | ConvertFrom-Json
    $count = $requests.Count
    Assert-Failure { Invoke-McBridgeTool $session command.run } '401.*Reconnect'
    Assert-Failure { Invoke-McBridgeTool $session command.run } 'Reconnect'
    Assert-Condition ($requests.Count -eq $count+1) '401 expires session without replay'
    $disabled = & $cli eval-toggle @toggle -Disable | ConvertFrom-Json
    Assert-Condition ($enabled.ok -and $enabled.enableEval -and $disabled.ok -and !$disabled.enableEval) 'Watcher eval toggle'
    Assert-Condition (@($requests.ToArray() | Select-Object -Skip $before | Where-Object { $_ -eq '/api/tools/command.run' }).Count -eq 1) 'No watcher reload command'
    $toggle.TimeoutSec = 1
    $live.keepToken = $true
    Assert-Failure { & $cli eval-toggle @toggle -Enable } 'restored'
    Assert-Condition ((Get-Content -Raw -LiteralPath $cfg) -ceq $original) 'No rotation rolls back eval'
    Wait-MockRollback
    $live.keepToken = $false
    $live.badCatalog = $true
    Assert-Failure { & $cli eval-toggle @toggle -Enable } 'restored'
    Assert-Condition ((Get-Content -Raw -LiteralPath $cfg) -ceq $original) 'Bad catalog rolls back eval'
    Wait-MockRollback
    $live.badCatalog = $false
    $live.edit = $true
    Assert-Failure { & $cli eval-toggle @toggle -Enable } 'Cannot safely roll back'
    Assert-Condition ((Get-Content -Raw -LiteralPath $cfg).EndsWith('# concurrent change')) 'Concurrent edit preserved'
    $live.stop = $true
    $null = Wait-Job $watcher -Timeout 2
    $invalid = "[other]"+[char]10+'enableEval = false'
    [IO.File]::WriteAllText($cfg, $invalid)
    Assert-Failure { & $cli eval-toggle @toggle -Enable } 'Cannot verify'
    Assert-Condition ([IO.File]::ReadAllText($cfg) -ceq $invalid) 'Never change another table'
    $discovery.gameDir = $missing
    $discovery | ConvertTo-Json | Set-Content -LiteralPath $disc
    Assert-Failure { Connect-McBridge -GameDir $root } 'Cannot verify'
    'PASS SDK and CLI (isolated loopback mock)'
} finally {
    & $module { param($dir) $script:indexDir = $dir } $previousIndexDir
    if ($session) { Disconnect-McBridge $session }
    $listener.Close()
    if ($job) { Remove-Job -Job $job -Force }
    if ($watcher) { Remove-Job -Job $watcher -Force }
    foreach ($item in "$disc.tmp",$otherDisc,(Split-Path $otherDisc),(Join-Path $root 'run'),$indexPath,$indexDir,$disc,$cfg,$missing,(Split-Path $disc),(Split-Path $cfg),$root) {
        if (Test-Path -LiteralPath $item) { Remove-Item -LiteralPath $item -Force }
    }
}
