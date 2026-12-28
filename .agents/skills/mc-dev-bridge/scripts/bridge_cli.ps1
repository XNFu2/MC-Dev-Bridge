#requires -Version 7.0
param(
    [Parameter(Position = 0, Mandatory = $true)]
    [ValidateSet('preflight', 'check', 'discover', 'health', 'tools', 'call', 'logs', 'eval-toggle')]
    [string]$Action,

    [Parameter(Position = 1)]
    [string]$ToolName,

    [string]$Body = '{}',
    [string]$BodyFile,
    [string]$GameDir,
    [ValidateRange(1,2147483647)][int]$ExpectedPid,
    [ValidateNotNullOrEmpty()][string]$ExpectedLevelId,
    [switch]$AllowWrite,
    [switch]$AllowEval,
    [string]$MinLevel = 'WARN',
    [string]$Keyword,
    [int]$Limit = 50,
    [switch]$Enable,
    [switch]$Disable,
    [int]$TimeoutSec = 35
)

$ErrorActionPreference = 'Stop'

Import-Module (Join-Path $PSScriptRoot 'McDevBridge.psm1')
$options = @{}
if ($PSBoundParameters.ContainsKey('GameDir')) { $options.GameDir = $GameDir }
$session = $null
$checked = $Action -in 'preflight','check'
$targetOptions = @{}
foreach ($key in 'ExpectedPid','ExpectedLevelId') {
    if ($PSBoundParameters.ContainsKey($key)) { $targetOptions[$key] = $PSBoundParameters[$key] }
}
if ((!$checked -and $Action -ne 'eval-toggle' -and $targetOptions.Count) -or
    ($Action -ne 'check' -and ($AllowWrite -or $AllowEval))) {
    throw 'Use check for guarded tool calls. Target checks are also supported by preflight and eval-toggle.'
}

# A normal HTTP reply can contain a failed assertion or an incomplete action.
function Get-CheckFailure([string]$Name, $Reply, $Payload) {
    $data = $Reply.data
    if ($Reply.ok -isnot [bool]) { return 'INVALID_REPLY' }
    if (!$Reply.ok) { return 'BRIDGE_ERROR' }
    if ($Reply.tool -cne $Name -or $null -eq $data) { return 'INVALID_REPLY' }
    if ($Reply.diagnostics.errorCount -gt 0) { return 'ERROR_LOGS' }
    switch ($Name) {
        'world.assert' { if ($data.passed -isnot [bool] -or !$data.passed) { return 'ASSERTION_FAILED' } }
        'world.inspect' {
            $blocks = if ($null -ne $Payload.positions) { $data.blocks } else { $data }
            $expected = if ($null -ne $Payload.positions) { $Payload.positions.Count } else { 1 }
            if (@($blocks).Count -ne $expected) { return 'INCOMPLETE_INSPECTION' }
            foreach ($block in $blocks) {
                if ($block.chunkLoaded -isnot [bool] -or !$block.chunkLoaded) { return 'CHUNK_UNLOADED' }
            }
        }
        'world.set_blocks' {
            if ($null -eq $data.errors -or $data.errors.Count -gt 0 -or $data.placed -lt 1) { return 'PLACEMENT_FAILED' }
            if (!$Payload.fill -and $data.placed -ne $Payload.blocks.Count) { return 'PLACEMENT_COUNT' }
        }
        'scenario.run' { if ($data.status -cne 'PASS') { return 'SCENARIO_FAILED' } }
        'command.run' { if ($data.succeeded -isnot [bool] -or !$data.succeeded) { return 'COMMAND_FAILED' } }
        'structure.place' { if ($data.placed -isnot [bool] -or !$data.placed) { return 'STRUCTURE_NOT_PLACED' } }
        'interact.fake_player' { if (!$data.interactionResult -or $data.interactionResult -eq 'FAIL') { return 'INTERACTION_FAILED' } }
        'client.wait' { if ($data.matched -isnot [bool] -or !$data.matched) { return 'CONDITION_NOT_MET' } }
        'client.join_world' { if ($data.entered -isnot [bool] -or !$data.entered) { return 'JOIN_NOT_CONFIRMED' } }
        'client.leave_world' { if ($data.left -isnot [bool] -or !$data.left) { return 'LEAVE_NOT_CONFIRMED' } }
        'client.capture_views' {
            if ($data.restored -isnot [bool] -or !$data.restored -or !$data.views -or $data.views.Count -ne $Payload.views.Count) {
                return 'CAPTURE_INCOMPLETE'
            }
        }
    }
}

function Write-BridgeResponse($Response) {
    Write-Output $Response.Body
    if ($Response.Status -ne 200) { exit 1 }
}

$sent = $false
try {
    if (($checked -or $Action -eq 'eval-toggle') -and [string]::IsNullOrWhiteSpace($GameDir)) {
        throw 'Specify -GameDir for an explicit target.'
    }
    if ($Action -eq 'eval-toggle' -and !$ExpectedPid) { throw 'Pin the process with -ExpectedPid from preflight.' }
    $session = Connect-McBridge @options
    if ($checked) {
        $target = Get-McBridgeTarget $session @targetOptions
        if ($Action -eq 'preflight') {
            $target | ConvertTo-Json -Depth 6 -Compress
            exit 0
        }
        if (!$ToolName) { throw 'Specify the tool name.' }
        $name = if ($ToolName.Contains('.')) { $ToolName } else { $ToolName -creplace '^([^_]+)_', '$1.' }
        if ($name -cnotin $target.tools.Keys) { throw 'Tool absent from this runtime. Check preflight for version and available names.' }
        $access = $target.tools[$name]
        if ($access -eq 'DISABLED') { throw 'Tool disabled on this instance. No setting was changed.' }
        if ($access -eq 'WRITE' -and !$AllowWrite) { throw 'An authorized write requires -AllowWrite.' }
        if ($access -eq 'EVAL' -and !$AllowEval) { throw 'Authorized evaluation requires -AllowEval separately.' }
        if ($access -ne 'READ') {
            if (!$ExpectedPid) { throw 'Pin the process with -ExpectedPid from preflight.' }
            if ($target.dist -eq 'CLIENT' -and !$target.inWorld -and $name -notin 'client.join_world','client.leave_world') {
                throw 'No active client world. Verify the target save before changing it.'
            }
            if ($target.dist -eq 'CLIENT' -and $target.inWorld -and !$ExpectedLevelId) {
                throw 'Pin the active singleplayer save with -ExpectedLevelId before changing it.'
            }
        }
        if ($BodyFile) {
            if ($PSBoundParameters.ContainsKey('Body')) { throw 'Use either -BodyFile or -Body.' }
            $Body = Get-Content -LiteralPath $BodyFile -Raw -Encoding UTF8
        }
        try { $payload = ConvertFrom-Json -InputObject $Body -AsHashtable -NoEnumerate }
        catch { throw 'Invalid JSON. Supply one object.' }
        if ($payload -isnot [Collections.IDictionary]) { throw 'Supply a JSON object.' }
        if ($target.modVersion -match '^0\.1\.') {
            if ($name -eq 'scenario.run') { throw 'Bridge 0.1.x scenario results are unreliable. Verify with explicit reads.' }
            if ($name -eq 'world.inspect' -and @($payload.Keys | Where-Object {
                $_ -in 'fields','capabilities','sides','slotOffset','slotLimit','skipEmptySlots','nbtFormat'
            }).Count) { throw 'Bridge 0.1.x lacks projection options. Use includeNbt and includeCapabilities.' }
            if ($name -eq 'logs.query' -and $payload.Contains('order')) { throw 'Bridge 0.1.x lacks cursor ordering.' }
        }
        if ($target.modVersion -notmatch '^0\.(?:1\.\d+|2\.0)(?:[-+].*)?$') {
            if ($name -eq 'client.join_world' -and $payload.Contains('serverAddress') -and
                ($target.enableMultiplayerJoin -isnot [bool] -or !$target.enableMultiplayerJoin)) {
                throw 'Multiplayer join requires enableMultiplayerJoin.'
            }
            if ($name -eq 'reflect.inspect' -and $payload.includeStaticValues -and
                ($target.enableStaticFieldReads -isnot [bool] -or !$target.enableStaticFieldReads)) {
                throw 'Reading static values requires enableStaticFieldReads.'
            }
        }
        if ($name -eq 'client.join_world') {
            if (!$payload.Contains('autoConfirmExperimental')) {
                $payload['autoConfirmExperimental'] = $false
                $Body = ConvertTo-Json -InputObject $payload -Depth 100 -Compress -WarningAction Stop
            } elseif ($payload.autoConfirmExperimental -isnot [bool]) {
                throw 'autoConfirmExperimental must be a JSON boolean.'
            }
        }
        $sent = $true
        $raw = Invoke-McBridgeTool $session $name $Body -TimeoutSec $TimeoutSec -RawResponse
        $reply = ConvertFrom-Json -InputObject $raw.Body -AsHashtable
        $reason = Get-CheckFailure $name $reply $payload
        if ($raw.Status -ne 200 -or $reason -eq 'BRIDGE_ERROR') {
            $reason = if ($reply.error.code) { $reply.error.code } else { "HTTP_$($raw.Status)" }
        }
        $outcome = if ($raw.Status -eq 408 -or $reason -in 'TIMEOUT','INVALID_REPLY','JOIN_NOT_CONFIRMED','LEAVE_NOT_CONFIRMED') {
            'UNKNOWN'
        } elseif ($reason) { 'FAILED' } else { 'OK' }
        [ordered]@{
            outcome=$outcome; reason=$reason; pid=$target.pid; levelId=$target.currentLevelId
            httpStatus=$raw.Status; response=$reply
        } | ConvertTo-Json -Depth 100 -Compress -WarningAction Stop
        if ($outcome -eq 'UNKNOWN') { exit 3 }
        if ($outcome -eq 'FAILED') { exit 1 }
        exit 0
    }
    switch ($Action) {
        'discover' { $session | ConvertTo-Json -Depth 6 }
        'health' { Write-BridgeResponse (Get-McBridgeInfo $session -RawResponse) }
        'tools' { Write-BridgeResponse (Get-McBridgeInfo $session -Tools -RawResponse) }
        'call' {
            if ([string]::IsNullOrWhiteSpace($ToolName)) {
                throw 'Missing required argument: -ToolName (positional arg 2).'
            }
            if (![string]::IsNullOrWhiteSpace($BodyFile)) {
                $Body = Get-Content -LiteralPath $BodyFile -Raw -Encoding UTF8
            }
            Write-BridgeResponse (Invoke-McBridgeTool $session $ToolName $Body -TimeoutSec $TimeoutSec -RawResponse)
        }
        'logs' {
            $query = [ordered]@{ minLevel = $MinLevel; limit = $Limit }
            if (![string]::IsNullOrWhiteSpace($Keyword)) { $query.keyword = $Keyword }
            Write-BridgeResponse (Invoke-McBridgeTool $session logs.query $query -TimeoutSec $TimeoutSec -RawResponse)
        }
        'eval-toggle' {
            if ($Enable.IsPresent -eq $Disable.IsPresent) { throw 'Specify exactly one of -Enable or -Disable.' }
            Set-McBridgeEval -Session $session -Enabled $Enable.IsPresent @targetOptions -TimeoutSec $TimeoutSec |
                ConvertTo-Json -Depth 4
            exit 0
        }
    }
} catch {
    if (!$checked) { throw }
    if ($sent) {
        [ordered]@{outcome='UNKNOWN'; reason='Response unavailable. Reconnect and inspect state before retrying.'} | ConvertTo-Json -Compress
        exit 3
    }
    [ordered]@{outcome='BLOCKED'; reason=$_.Exception.Message} | ConvertTo-Json -Compress
    exit 2
} finally {
    if ($session) { Disconnect-McBridge $session }
}
