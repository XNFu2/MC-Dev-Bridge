#requires -Version 7.0
using namespace System.Net.Http
using namespace System.Threading

$ErrorActionPreference = 'Stop'

# Only the safe discovery summary crosses the module boundary. Its object identity
# selects the connection. Editing or serializing the summary cannot redirect requests.
$connections = @{}
$ExecutionContext.SessionState.Module.OnRemove = {
    foreach ($connection in $connections.Values) { $connection.Client.Dispose() }
    $connections.Clear()
}

$pathComparison = if ($IsWindows) { [StringComparison]::OrdinalIgnoreCase } else { [StringComparison]::Ordinal }
$indexDir = [IO.Path]::Combine($HOME, '.mc_dev_bridge', 'instances')

function Resolve-LocalPath([string]$Path) {
    # Check before any filesystem lookup. Never resolve a provider, UNC or device path from JSON.
    if (![IO.Path]::IsPathFullyQualified($Path) -or $Path -match '^[\\/]{2}' -or
        ($IsWindows -and $Path -notmatch '^[A-Za-z]:[\\/][^:]*\z')) {
        throw 'Expected a local absolute filesystem path.'
    }
    $full = [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetFullPath($Path))
    $current = [IO.Path]::GetPathRoot($full)
    if ($IsWindows -and [IO.DriveInfo]::new($current).DriveType -notin 'Fixed','Removable','Ram') {
        throw 'Expected a local drive.'
    }
    foreach ($part in $full.Substring($current.Length).Split([IO.Path]::DirectorySeparatorChar)) {
        $current = [IO.Path]::Combine($current, $part)
        if ([IO.File]::GetAttributes($current) -band [IO.FileAttributes]::ReparsePoint) {
            throw 'Cannot use links for Bridge discovery or configuration.'
        }
    }
    return $full
}

function Read-BridgeRecord([string]$Path) {
    # Permit atomic publication of a replacement document while reading this snapshot.
    $stream = [IO.File]::Open((Resolve-LocalPath $Path), 'Open', 'Read', [IO.FileShare]'Read,Delete')
    try {
        if ($stream.Length -gt 65536) { throw 'Invalid discovery size.' }
        $reader = [IO.StreamReader]::new($stream)
        try { return ConvertFrom-Json -InputObject $reader.ReadToEnd() -AsHashtable -NoEnumerate }
        finally { $reader.Dispose() }
    } finally { $stream.Dispose() }
}

function Get-DiscoveryCandidates([string]$GameDir) {
    if ($GameDir) { return @{Root=$GameDir} }
    if ($PWD.Provider.Name -eq 'FileSystem') {
        @{Root=[IO.Path]::Combine($PWD.ProviderPath, 'run')}
        @{Root=$PWD.ProviderPath}
    }
    try { $files = [IO.Directory]::GetFiles((Resolve-LocalPath $indexDir), '*.json') } catch { return }
    foreach ($file in $files) {
        try {
            $index = Read-BridgeRecord $file
            # Even for legacy indexes ignore token, discoveryPath and all URLs.
            if ($index.gameDir -is [string] -and $index.pid -is [long] -and $index.port -is [long]) {
                @{Root=(Resolve-LocalPath $index.gameDir); Pid=$index.pid; Port=$index.port}
            }
        } catch { continue }
    }
}

function Invoke-BridgeRequest($Connection, [string]$Route, [int]$Seconds, [string]$Json) {
    if (!$Connection) { throw 'MC Dev Bridge session is closed or unknown. Connect again.' }
    if ($Connection.Expired) { throw 'Bridge credentials expired. Reconnect and verify the instance.' }
    $method = if ($PSBoundParameters.ContainsKey('Json')) { [HttpMethod]::Post } else { [HttpMethod]::Get }
    $request = [HttpRequestMessage]::new($method, $Route)
    $cancel = [CancellationTokenSource]::new([TimeSpan]::FromSeconds($Seconds))
    $response = $null
    try {
        if ($Route -ne 'health') {
            $request.Headers.Authorization = [Headers.AuthenticationHeaderValue]::new('Bearer', $Connection.Token)
        }
        if ($method -eq [HttpMethod]::Post) {
            $request.Content = [StringContent]::new($Json, [Text.Encoding]::UTF8, 'application/json')
        }
        # One attempt only. A timed-out write might already have changed the world.
        $response = $Connection.Client.SendAsync($request, $cancel.Token).GetAwaiter().GetResult()
        if ([int]$response.StatusCode -eq 401) {
            $Connection.Expired = $true
            throw 'Bridge HTTP 401. Reconnect and verify the instance. The request was not retried.'
        }
        $text = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        # Older bridges can include a newly rotated token in command feedback.
        # Redact it too, without adopting new credentials or replaying a request.
        if ($Json -match 'devbridge\s+token\s+rotate') {
            try {
                $record = Read-BridgeRecord $Connection.Path
                if ($record.token -cne $Connection.Token) { $Connection.Expired = $true }
                $text = $text.Replace($record.token, '[redacted]')
            } catch {
                throw 'Cannot verify redaction after token rotation. Reconnect before continuing.'
            }
        }
        [pscustomobject]@{
            Status = [int]$response.StatusCode
            Body   = $text.Replace($Connection.Token, '[redacted]')
        }
    } catch [OperationCanceledException] {
        throw "Bridge request timed out after $Seconds s. Check the result before retrying."
    } finally {
        if ($response) { $response.Dispose() }
        $request.Dispose()
        $cancel.Dispose()
    }
}

function Connect-McBridge {
    <# .SYNOPSIS
    Open one local connection. Optional ExpectedLevelId checks the singleplayer save once, at connect time.
    #>
    [CmdletBinding()]
    param(
        [ValidateNotNullOrEmpty()][string]$GameDir,
        [ValidateNotNullOrEmpty()][string]$ExpectedLevelId
    )
    if ($PSBoundParameters.ContainsKey('GameDir')) {
        if ([string]::IsNullOrWhiteSpace($GameDir)) { throw 'GameDir must not be blank.' }
        $GameDir = Resolve-LocalPath ([IO.Path]::GetFullPath($GameDir, $PWD.ProviderPath))
    }
    $selected = $null
    foreach ($candidate in Get-DiscoveryCandidates $GameDir) {
        $client = $null
        try {
            $root = Resolve-LocalPath $candidate.Root
            $path = [IO.Path]::Combine($root, 'mc_dev_bridge', 'discovery.json')
            $disc = Read-BridgeRecord $path
            $port = [int]$disc.port
            $base = "http://127.0.0.1:$port/api"
            if ($disc.port -isnot [long] -or $port -lt 1 -or $port -gt 65535 -or $disc.restBaseUrl -cne $base -or
                $disc.token -isnot [string] -or $disc.token -cnotmatch '^[A-Za-z0-9_-]+\z' -or
                $disc.pid -isnot [long] -or $disc.pid -le 0 -or $disc.pid -gt [int]::MaxValue -or
                ($candidate.ContainsKey('Pid') -and ($candidate.Pid -ne $disc.pid -or $candidate.Port -ne $port))) {
                throw 'Invalid Bridge discovery record.'
            }
            if ($disc.gameDir -isnot [string] -or !$root.Equals((Resolve-LocalPath $disc.gameDir), $pathComparison)) {
                throw 'Bridge discovery record belongs to a different GameDir.'
            }
            if ($selected -and $selected.discoveryPath.Equals($path, $pathComparison)) { continue }
            $null = Get-Process -Id $disc.pid
            $handler = [HttpClientHandler]::new()
            $handler.UseProxy = $false
            $handler.AllowAutoRedirect = $false
            $handler.UseCookies = $false
            $client = [HttpClient]::new($handler)
            $client.BaseAddress = "$base/"
            $client.Timeout = [Timeout]::InfiniteTimeSpan
            # Keep identity private as well. The caller can edit a displayed session summary.
            $connection = @{
                Client = $client; Token = $disc.token; Path = $path; Root = $root; Port = $port
                Explicit = [bool]$GameDir; Pid = [long]$disc.pid; Dist = $disc.dist; Version = $disc.modVersion
            }
            $probe = Invoke-BridgeRequest $connection 'health' 3
            $health = ConvertFrom-Json -InputObject $probe.Body
            if ($probe.Status -ne 200 -or $health.ok -ne $true -or $health.service -cne 'mc_dev_bridge') {
                throw 'Unexpected Bridge health response.'
            }
            $connection.Health = $probe
        } catch {
            if ($client) { $client.Dispose() }
            if ($GameDir) { throw 'Cannot verify discovery. No live MC Dev Bridge confirmed for the specified GameDir.' }
            continue
        }
        if ($selected) {
            $client.Dispose()
            Disconnect-McBridge $selected
            throw 'Multiple live Bridge instances found. Specify -GameDir.'
        }
        $selected = [pscustomobject]@{
            discoveryPath = $path
            pid           = $disc.pid
            modVersion    = $disc.modVersion
            dist          = $disc.dist
            gameDir       = $disc.gameDir
            port          = $port
            mcpUrl        = "http://127.0.0.1:$port/mcp"
            restBaseUrl   = $base
            capabilities  = [ordered]@{
                writeTools = $disc.capabilities.writeTools; eval = $disc.capabilities.eval
                javaCompilerAvailable = $disc.capabilities.javaCompilerAvailable
                kubejsDetected = $disc.capabilities.kubejsDetected
            }
        }
        $connections[$selected] = $connection
    }
    if (!$selected) { throw 'No live MC Dev Bridge instance found. Check the game directory and launch Minecraft with mc_dev_bridge installed.' }
    try {
        if ($ExpectedLevelId) {
            $world = Invoke-McBridgeTool $selected client.worlds
            if (!$world.inWorld -or $world.currentLevelId -cne $ExpectedLevelId) {
                throw "Expected active singleplayer world '$ExpectedLevelId'."
            }
        }
        return $selected
    } catch {
        Disconnect-McBridge $selected
        throw
    }
}

function Get-McBridgeTarget {
    <# .SYNOPSIS
    Compare live identity, available tools and active singleplayer save with an explicitly selected instance.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory,Position=0)]$Session,
        [ValidateRange(1,2147483647)][int]$ExpectedPid,
        [ValidateNotNullOrEmpty()][string]$ExpectedLevelId
    )
    $pin = $connections[$Session]
    if (!$pin.Explicit) { throw 'Preflight requires an open session connected with -GameDir.' }
    if ($ExpectedPid -and $pin.Pid -ne $ExpectedPid) { throw 'Unexpected PID. Recheck the target instance.' }
    $live = Invoke-McBridgeTool $Session runtime.info @{ includeMods = $false }
    if (!$live.gameDir -or ![IO.Path]::IsPathFullyQualified($live.gameDir) -or
        !$pin.Root.Equals([IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetFullPath($live.gameDir)), $pathComparison) -or
        $pin.Pid -ne $live.pid -or $pin.Dist -cne $live.dist -or $live.dist -cnotin 'CLIENT','DEDICATED_SERVER' -or
        !$live.modVersion -or ($pin.Version -and $pin.Version -cne $live.modVersion)) {
        throw 'Live runtime does not match discovery. Recheck the instance, PID and version.'
    }
    $catalog = Get-McBridgeInfo $Session -Tools
    if ($catalog.ok -ne $true -or !$catalog.tools) { throw 'Cannot verify the live tool catalog.' }
    $tools = [ordered]@{}
    foreach ($item in $catalog.tools) {
        if (!$item.canonicalName -or $item.accessLevel -cnotin 'READ','WRITE','EVAL' -or $item.enabled -isnot [bool]) {
            throw 'Unrecognized tool catalog entry.'
        }
        $tools[$item.canonicalName] = if ($item.enabled) { $item.accessLevel } else { 'DISABLED' }
    }
    $world = $null
    if ($live.dist -ceq 'CLIENT') {
        $world = Invoke-McBridgeTool $Session client.worlds
        if ($world.inWorld -isnot [bool]) { throw 'Could not establish the client world state.' }
    }
    if ($ExpectedLevelId -and (!$world.inWorld -or $world.currentLevelId -cne $ExpectedLevelId)) {
        throw 'Active singleplayer save differs from -ExpectedLevelId or is unavailable.'
    }
    [pscustomobject]@{
        gameDir = $pin.Root; pid = $pin.Pid; dist = $pin.Dist; modVersion = $live.modVersion
        serverAvailable = $live.bridge.serverAvailable; inWorld = $world.inWorld
        enableWriteTools = $live.bridge.enableWriteTools; enableEval = $live.bridge.enableEval
        enableCommandTool = $live.bridge.enableCommandTool; maxCommandPermissionLevel = $live.bridge.maxCommandPermissionLevel
        enableScreenshots = $live.bridge.enableScreenshots; enableStaticFieldReads = $live.bridge.enableStaticFieldReads
        enableMultiplayerJoin = $live.bridge.enableMultiplayerJoin
        currentLevelId = $world.currentLevelId; screenClass = $world.screenClass
        latestLogSeq = $live.bridge.latestLogSeq
        javaCompilerAvailable = $live.jvm.javaCompilerAvailable; kubejsDetected = $live.jvm.kubejsDetected
        tools = $tools
    }
}

function Get-BridgeTimeout([string]$Name, $Payload, [int]$Seconds) {
    # The server allows 5 s for dispatch after waitTimeoutMs. Leave another 5 s for HTTP.
    $waitMs = 0L
    $limitMs = 0L
    [void][long]::TryParse([string]$Payload.waitTimeoutMs, [ref]$waitMs)
    [void][long]::TryParse([string]$Payload.timeoutMs, [ref]$limitMs)
    if ($Name -match '^client[._]join_world$' -and $Payload.waitForReady -ne $false) {
        $waitMs = if ($null -eq $Payload.waitTimeoutMs) { 90000 } else { [Math]::Max(5000L, $waitMs) }
    }
    if ($Name -match '^client[._]leave_world$' -and $Payload.waitForTitle -ne $false) {
        $waitMs = if ($null -eq $Payload.waitTimeoutMs) { 30000 } else { [Math]::Max(5000L, $waitMs) }
    }
    if ($null -eq $Payload.waitTimeoutMs) {
        if ($Name -match '^client[._]wait$') { $waitMs = 10000 }
        if ($Name -match '^client[._]capture_views$') { $waitMs = 60000 }
    }
    if ($waitMs -gt 0) { $limitMs = [Math]::Max($limitMs, [Math]::Min(300000L, [long]$waitMs) + 5000L) }
    if ($limitMs -le 0) { return $Seconds }
    return [Math]::Max($Seconds, [int][Math]::Ceiling([Math]::Min(300000L, $limitMs) / 1000) + 5)
}

function Invoke-McBridgeTool {
    <# .SYNOPSIS
    Return data or throw on failure. Use -Envelope to inspect JSON errors and diagnostics yourself.
    .EXAMPLE
    Invoke-McBridgeTool $session world.inspect @{ pos = @(0,65,0); includeNbt = $false }
    #>
    [CmdletBinding(DefaultParameterSetName='Envelope')]
    param(
        [Parameter(Mandatory,Position=0)]$Session,
        [Parameter(Mandatory,Position=1)][ValidatePattern('^[a-zA-Z0-9_][a-zA-Z0-9_.-]*$')][string]$ToolName,
        [Parameter(Position=2)][Alias('Body')]$Arguments = @{},
        [ValidateRange(1, 2147483)][int]$TimeoutSec = 35,
        [Parameter(ParameterSetName='Envelope')][switch]$Envelope,
        [Parameter(ParameterSetName='Raw')][switch]$RawResponse
    )

    if (!$connections[$Session].Explicit) {
        $canonical = $ToolName -creplace '^([^_.]+)_', '$1.'
        $catalog = Get-McBridgeInfo $Session -Tools
        $matched = @($catalog.tools | Where-Object { $_.canonicalName -ceq $canonical })
        if (!$catalog.ok -or $matched.Count -ne 1 -or $matched[0].accessLevel -cne 'READ' -or !$matched[0].enabled) {
            throw 'Specify -GameDir before calling anything other than an enabled READ tool.'
        }
    }
    $payload = $Arguments
    if ($Arguments -is [string]) {
        $json = $Arguments
        # Preserve raw CLI payloads, including malformed JSON for server diagnostics.
        try { $payload = ConvertFrom-Json -InputObject $json -AsHashtable } catch { $payload = @{} }
    } else {
        $json = ConvertTo-Json -InputObject $Arguments -Depth 100 -Compress -WarningAction Stop
    }
    $seconds = Get-BridgeTimeout $ToolName $payload $TimeoutSec
    $response = Invoke-BridgeRequest $connections[$Session] "tools/$ToolName" $seconds $json
    if ($RawResponse) { return $response }
    $reply = ConvertFrom-Json -InputObject $response.Body -AsHashtable
    if ($Envelope) { return $reply }
    if ($response.Status -ne 200 -or $reply.ok -ne $true) {
        throw "$ToolName HTTP $($response.Status) $($reply.error.code) $($reply.error.message)"
    }
    if ($ToolName -match '^command[._]run$' -and $reply.data.succeeded -ne $true) {
        throw "Command failed. $($reply.data.errorMessages -join ' ')"
    }
    if ($ToolName -match '^scenario[._]run$' -and $reply.data.status -ne 'PASS') {
        throw 'Scenario failed. The -Envelope option returns the assertion report.'
    }
    if ($ToolName -match '^world[._]assert$' -and $reply.data.passed -ne $true) {
        throw 'World assertion failed. The -Envelope option returns the assertion report.'
    }
    if ($ToolName -match '^world[._]set_blocks$' -and $reply.data.errors.Count -gt 0) {
        throw "Block placement reported $($reply.data.errors.Count) error(s)."
    }
    if ($reply.diagnostics.errorCount -gt 0) {
        throw "$ToolName captured $($reply.diagnostics.errorCount) error(s). Use -Envelope to inspect diagnostics."
    }
    return $reply.data
}

function Get-McBridgeInfo {
    <# .SYNOPSIS
    Return the health probe from connection time or the current list of tools.
    #>
    [CmdletBinding()]
    param([Parameter(Mandatory,Position=0)]$Session, [switch]$Tools, [switch]$RawResponse)
    $connection = $connections[$Session]
    if (!$connection) { throw 'MC Dev Bridge session is closed or unknown. Connect again.' }
    $response = if ($Tools) { Invoke-BridgeRequest $connection 'tools' 10 } else { $connection.Health }
    if ($RawResponse) { return $response }
    return ConvertFrom-Json -InputObject $response.Body -AsHashtable
}

function Get-EvalSetting([string]$Text) {
    # Accept the simple tables emitted by NeoForge. Fail closed on ambiguous TOML,
    # e.g. a table-like line inside a multiline string or an inline/array table.
    $section = ''
    $seen = $false
    $value = $null
    foreach ($line in [regex]::Matches($Text, '(?m)^[^\r\n]+')) {
        $content = $line.Value.TrimStart([char]0xFEFF)
        if ($content -match '^\s*(?:#|$)') { continue }
        if ($content -cmatch '^\s*\[([\w-]+)\]\s*(?:#.*)?$') {
            $section = $Matches[1]
            if ($section -ceq 'bridge') {
                if ($seen) { throw 'Duplicate bridge section.' }
                $seen = $true
            }
        } elseif ($content -cmatch '^\s*enableEval\s*=\s*(true|false)\s*(?:#.*)?$') {
            if ($section -cne 'bridge') { continue }
            if ($value) { throw 'Duplicate enableEval key.' }
            $value = @{Offset=$line.Index + $line.Value.IndexOf($Matches[1], [StringComparison]::Ordinal); Text=$Matches[1]}
        } elseif ($content -cnotmatch '^\s*(?!enableEval\s*=)[\w-]+\s*=\s*(?:true|false|[+-]?[0-9_]+|"(?:[^"\\]|\\.)*"|''[^'']*'')\s*(?:#.*)?$') {
            throw 'Unsupported Bridge configuration syntax.'
        }
    }
    if (!$value) { throw 'Missing [bridge] enableEval boolean.' }
    return $value
}

function Set-ConfigIfUnchanged([string]$Path, [string]$Expected, [string]$Replacement) {
    # Hold one exclusive handle across comparison and write. Preserve BOM, line endings and comments.
    $utf8 = [Text.UTF8Encoding]::new($false, $true)
    $file = [IO.File]::Open((Resolve-LocalPath $Path), 'Open', 'ReadWrite', 'None')
    try {
        $reader = [IO.StreamReader]::new($file, $utf8, $false, 4096, $true)
        try { $current = $reader.ReadToEnd() } finally { $reader.Dispose() }
        if (!$Expected.Equals($current, [StringComparison]::Ordinal)) { throw 'Configuration changed concurrently.' }
        $bytes = $utf8.GetBytes($Replacement)
        $file.Position = 0
        $file.Write($bytes, 0, $bytes.Length)
        $file.SetLength($bytes.Length)
        $file.Flush($true)
    } finally { $file.Dispose() }
}

function Get-PinnedDiscovery($Pin) {
    $record = Read-BridgeRecord $Pin.Path
    if ($Pin.Pid -ne $record.pid -or $Pin.Port -ne $record.port -or $Pin.Version -cne $record.modVersion -or
        $Pin.Dist -cne $record.dist -or !$Pin.Root.Equals((Resolve-LocalPath $record.gameDir), $pathComparison)) {
        throw 'Instance changed. Reconnect before continuing.'
    }
    return $record
}

function Test-EvalState($Target, $Record, [bool]$Enabled) {
    $access = if ($Enabled) { 'EVAL' } else { 'DISABLED' }
    return ($Target.enableEval -is [bool] -and $Target.enableEval -eq $Enabled -and
        $Record.capabilities.eval -is [bool] -and $Record.capabilities.eval -eq $Enabled -and
        $Target.tools.'eval.java' -ceq $access -and $Target.tools.'eval.js' -ceq $access)
}

function Set-McBridgeEval {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]$Session,
        [Parameter(Mandatory)][bool]$Enabled,
        [Parameter(Mandatory)][ValidateRange(1,2147483647)][int]$ExpectedPid,
        [ValidateNotNullOrEmpty()][string]$ExpectedLevelId,
        [ValidateRange(1,2147483)][int]$TimeoutSec = 35
    )
    $pin = $connections[$Session]
    $targetOptions = @{ExpectedPid=$ExpectedPid}
    if ($ExpectedLevelId) { $targetOptions.ExpectedLevelId = $ExpectedLevelId }
    $target = Get-McBridgeTarget $Session @targetOptions
    $legacy = $target.modVersion -match '^0\.(?:1\.\d+|2\.0)(?:[-+].*)?$'
    $path = [IO.Path]::Combine($pin.Root, 'config', 'mc_dev_bridge-common.toml')
    $utf8 = [Text.UTF8Encoding]::new($false, $true)
    try {
        $original = $utf8.GetString([IO.File]::ReadAllBytes((Resolve-LocalPath $path)))
        $setting = Get-EvalSetting $original
        $record = Get-PinnedDiscovery $pin
        if ($record.token -cne $pin.Token -or !(Test-EvalState $target $record ($setting.Text -ceq 'true'))) {
            throw 'Initial state mismatch.'
        }
    } catch { throw 'Cannot verify [bridge] enableEval, discovery and live tools. Reconnect and check the configuration.' }
    $desired = $Enabled.ToString().ToLowerInvariant()
    $result = [ordered]@{ok=$true; configPath=$path; pid=$pin.Pid; enableEval=$Enabled; changed=$false; reloadStatus=$null}
    if ($setting.Text -ceq $desired) { return $result }
    if ($legacy -and ($target.tools.'command.run' -cne 'WRITE' -or !$target.serverAvailable)) {
        throw 'Legacy eval-toggle requires an available server and command.run.'
    }
    $updated = $original.Remove($setting.Offset, $setting.Text.Length).Insert($setting.Offset, $desired)
    try { Set-ConfigIfUnchanged $path $original $updated }
    catch { throw 'Cannot safely update [bridge] enableEval. Check the configuration before retrying.' }
    $fresh = $null
    try {
        if ($legacy) {
            $null = Invoke-McBridgeTool $Session command.run @{command='devbridge reload'} -TimeoutSec $TimeoutSec
            $result.reloadStatus = 200
        }
        # 0.2.1+ rotates credentials on eval changes. Poll the file, never retry an authenticated request.
        $timer = [Diagnostics.Stopwatch]::StartNew()
        do {
            $next = Get-PinnedDiscovery $pin
            if ($next.capabilities.eval -is [bool] -and $next.capabilities.eval -eq $Enabled -and
                ($legacy -or $next.token -cne $pin.Token)) { break }
            if ($timer.Elapsed.TotalSeconds -ge $TimeoutSec) { throw 'Configuration reload timed out.' }
            Start-Sleep -Milliseconds 200
        } while ($true)
        $fresh = Connect-McBridge -GameDir $pin.Root
        $newPin = $connections[$fresh]
        if ($newPin.Token -cne $next.token -or $newPin.Port -ne $pin.Port -or $newPin.Version -cne $pin.Version -or
            $newPin.Dist -cne $pin.Dist) { throw 'Instance changed.' }
        $live = Get-McBridgeTarget $fresh @targetOptions
        $last = Get-PinnedDiscovery $pin
        if ($last.token -cne $newPin.Token -or !(Test-EvalState $live $last $Enabled) -or
            !$updated.Equals($utf8.GetString([IO.File]::ReadAllBytes((Resolve-LocalPath $path))), [StringComparison]::Ordinal)) {
            throw 'Updated state mismatch.'
        }
        if (!$legacy) { $pin.Expired = $true }
        $result.changed = $true
        return $result
    } catch {
        try {
            $null = Get-PinnedDiscovery $pin
            Set-ConfigIfUnchanged $path $updated $original
        } catch {
            throw 'Eval change unconfirmed. Cannot safely roll back. Check the instance, configuration and live state manually.'
        }
        throw 'Eval change unconfirmed. Original configuration restored. Reconnect and verify the live state.'
    } finally {
        if ($fresh) { Disconnect-McBridge $fresh }
    }
}

function Disconnect-McBridge {
    [CmdletBinding()]
    param([Parameter(Mandatory,Position=0)]$Session)
    if ($connections.ContainsKey($Session)) {
        $connections[$Session].Client.Dispose()
        $connections.Remove($Session)
    }
}

Export-ModuleMember -Function Connect-McBridge,Invoke-McBridgeTool,Disconnect-McBridge,Get-McBridgeInfo,Get-McBridgeTarget,Set-McBridgeEval
