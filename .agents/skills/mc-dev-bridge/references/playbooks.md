# MC Dev Bridge 实机操作示例

命令从本 Skill 目录运行。替换目录、存档 ID 和坐标。示例不会安装模组。一次性检查使用 [CLI](../scripts/bridge_cli.ps1)，多次调用可用 [SDK](../scripts/McDevBridge.psm1)。

<a id="session"></a>
## 同一实例连续读取

```powershell
Import-Module ./scripts/McDevBridge.psm1
$game = (Resolve-Path 'D:/path/to/instance/minecraft').Path
$level = 'mc_dev_bridge_qa_flat'  # 任务指定的单人存档目录名
$s = Connect-McBridge -GameDir $game
try {
    $target = Get-McBridgeTarget $s -ExpectedLevelId $level
    if ($target.tools.'world.assert' -ne 'READ') { throw 'Use the legacy inspection procedure' }
    $check = Invoke-McBridgeTool $s world.assert @{
        dimension='minecraft:overworld'
        check='blocks_match'
        blocks=@(
            @{pos=@(0,70,0); id='minecraft:barrel'; properties=@{facing='north'}}
            @{pos=@(1,70,0); id='minecraft:lever'; properties=@{face='wall'}}
        )
    } -Envelope
    if (!$check.ok -or !$check.data.passed -or $check.diagnostics.errorCount -gt 0) {
        $check.data.mismatches
        throw "Check failed $($check.error.code) $($check.data.detail)"
    }
    $check.data.detail
} finally {
    Disconnect-McBridge $s
}
```

专用服省略 `-ExpectedLevelId`，核对目录、预期 PID、`dist` 和 `serverAvailable`。0.2.0 和 0.2.1 的专用服均不提供存档目录 ID，不能从 `runtime.info` 推导存档名。需要特定存档时，另核实该服的启动参数和配置。集成服用 `client.worlds.currentLevelId`，它和显示名可能不同。

`Get-McBridgeTarget` 复查实时身份和工具清单。会话建立时传给 `Connect-McBridge` 的 `-ExpectedLevelId` 只检查一次。循环内复用会话和目录，切换、重启或令牌轮换后重新定位。在可能改变现场的操作前重新检查。脚本的预检与后续请求分开执行，不能锁住存档。不要把另一个实例的 PID、路径或已过期的预检结果补进请求。

<a id="legacy"></a>
## 较旧的实例

先从 `preflight` 或 MCP 列表确认工具。0.1.0 缺少 `world.assert`、`registry.batch`、`recipe.inspect`、`logs.summary`、`client.wait` 和 `client.capture_views`。安装在磁盘上的新版 JAR 和当前进程的版本可能不同。

- 批查使用 `world.inspect` 和 `{"positions":[[0,70,0],[1,70,0]],"includeNbt":false,"includeCapabilities":false}`。对每个坐标验证 `chunkLoaded`，逐项比较方块 ID 与属性。查能力时保留能力数据，明确方向和是否取得目标处理器。
- 查注册信息用 `registry.query`，查日志用 `logs.query`。旧版日志缺少可靠的增量游标，不能宣称结果完整。需要界面等待时，有限次采样 `client.state`，设置总截止时间。
- 0.1.0 曾把命令失败、放置错误、未加载时方块不相等与缺失能量判零误报为 PASS。`check` 会拦截 0.1.x 的场景、部分新版筛选参数和日志排序。保留原有调用时单独核对每项结果。不能验证的条件标为未确认。

<a id="world"></a>
## 进入指定存档和执行场景

1. 先看 `preflight` 的 `dist`、`inWorld`、`currentLevelId` 与 `screenClass`，再用 `client.worlds` 精确匹配存档目录 ID。选中存档与进入存档都可能改变游戏状态。只在允许操作的测试环境执行。离开当前存档可能触发保存。
2. 在标题界面进入本地存档，使用 `client.join_world`。传 `{"world":"mc_dev_bridge_qa_flat","waitForReady":true,"autoConfirmExperimental":false,"leaveCurrentIfNeeded":false}`。旧版原生默认可能跳过备份提示，CLI `check` 和 0.2.1 的原生工具默认保留提示。如遇 `CONFIRMATION_REQUIRED`，先检查界面，等用户处理，不代点弹窗或重发进服请求。
3. 核对 `entered`、`serverAvailable`，再次用预期 `levelId` 核对当前存档。画面相关测试用 `client.wait` 等 `screenClass:"none"` 和若干稳定帧。远程服务器上的世界操作应通过已授权的服务端 Bridge 完成。
4. 以下为 **0.2.0 或 0.2.1 已许可写入的单人测试存档** 示例。先在独占的测试位置确认空气，再放置木桶并检查朝向。若该位置属于原有建筑或可能有其他玩家写入，换用测试副本。独立复读结果能发现未执行的清理。

```powershell
$cli = './scripts/bridge_cli.ps1'
$game = (Resolve-Path 'D:/path/to/instance/minecraft').Path
$level = 'mc_dev_bridge_qa_flat'
$target = & $cli preflight -GameDir $game -ExpectedLevelId $level | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw $target.reason }
$pin = @{GameDir=$game; ExpectedPid=$target.pid; ExpectedLevelId=$level}
$air = '{"check":"block_is","dimension":"minecraft:overworld","pos":[0,70,0],"expected":"minecraft:air"}'
$before = & $cli check world.assert @pin -Body $air | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw "Stop before placement $($before.reason)" }
$plan = @{
    dimension='minecraft:overworld'
    report='failures'
    failFast=$true
    steps=@(
        @{type='set_blocks'; blocks=@(@{pos=@(0,70,0); state='minecraft:barrel[facing=north]'})}
        @{type='wait_until'; check='blocks_match'; timeoutTicks=40; intervalTicks=2
          blocks=@(@{pos=@(0,70,0); id='minecraft:barrel'; properties=@{facing='north'}})}
        @{type='set_blocks'; always=$true; blocks=@(@{pos=@(0,70,0); state='minecraft:air'})}
    )
} | ConvertTo-Json -Depth 12 -Compress
$run = & $cli check scenario.run @pin -AllowWrite -Body $plan | ConvertFrom-Json
$runExit = $LASTEXITCODE
$after = & $cli check world.assert @pin -Body $air | ConvertFrom-Json
if ($LASTEXITCODE -ne 0 -or $runExit -ne 0) {
    $run.response.data.assertions
    throw "Scenario $($run.outcome) $($run.reason), final state $($after.outcome)"
}
```

`always` 在首步失败时也可能执行，因此不要把保护已有方块的唯一前置断言写进同一个含无条件清理的场景。清理只针对本次测试创建的对象。执行中断时先确认目标存档和位置，再处理遗留物。跨 tick 的 `timeoutTicks` 受 TPS 和暂停影响，还要为 `timeoutMs` 留出足够时间。

## 机器、日志和画面

- **多方块机器**　先用 `registry.batch` 分别核对方块和物品，再用 `blocks_match` 检查布局与朝向。核对 `interact.fake_player` 的面、手持物、`chainTrace` 和交互后的方块实体。以实际结构或产出验证成型。例如 IE 焦炉可以参考[锤子交互参数](tools-cheatsheet.md#fake-player)。拆解可能影响第三方模组时在副本测试，不批量清除原结构。
- **插入和提取**　查看槽位、处理器方向和 `simulate`，对照请求数量与 `inserted`、`extractedCount` 或 `transferred`。成功传入一部分也可能得到 HTTP 200。生产测试还要等输出达到要求，必要时对比前后快照。
- **日志**　用预检的 `latestLogSeq` 标记起点。先汇总，再用相同过滤条件和 `order:"oldest"`，把 `nextAfterSeq` 传给下页 `afterSeq`，直到无更多记录或到达本轮截止点。重启后重置游标。`historyLost` 表示可能丢失历史，`countsLowerBound` 表示计数仅为下界，`truncated` 仅说明明细截断。执行窗口可能含其他任务的日志。
- **截图**　0.2.1 先确认 `enableScreenshots` 和任务许可。使用唯一文件名，默认 `inlineBase64:false`，按返回路径查看画面。多视角仅用于允许移动玩家的私有单人世界，需旁观或创造飞行、权限等级 2、区块加载且未暂停。无论成功与否，复查玩家位置、朝向、HUD 和已有文件。

<a id="result"></a>
## 结果和恢复

| CLI `check` 退出码 | `outcome` | 下一步 |
|---|---|---|
| 0 | `OK` | 通用检查通过。按用户目标核对数据，特别是数量、标签归属、配方和画面 |
| 1 | `FAILED` | 查看 `reason`、`response.error`、`response.data` 和 `response.diagnostics`。部分写入可能已经生效 |
| 2 | `BLOCKED` | 预检或参数不满足。可能已做只读探测，未发送目标操作 |
| 3 | `UNKNOWN` | 超时、连接中断、异步尚未完成或返回不可确认。保持同一目标，先读回现场，禁止盲目重放写入 |

CLI `call` 保留原始 HTTP 语义。SDK 的 `-Envelope` 能一次拿到业务错误和诊断，`-RawResponse` 保留 HTTP 状态。不要为了拿完整响应再次执行同一写入。错误码 400 先修参数，401 重新确认实例和连接，403 检查权限与开关，409 检查端别、会话和依赖，429 等队列腾出后再有限重试读取。清理和失败证据分开报告。

<a id="eval"></a>
## 临时诊断

先尝试 `reflect.inspect` 的准确类名和 `memberFilter`。仅在现有工具无法完成且任务允许时使用 eval。用预检确认工具、JDK 编译器或 Rhino 可用性。稳定代码及 imports，只变更 `args`。编译失败查看 `error.details.errors` 和带行号的源码，避免直接贴出整段敏感内容。

若确需临时改配置，先确认这次任务允许，并记录原值、实例路径与 PID。`eval-toggle` 必须指定 `-GameDir` 和 `-ExpectedPid`，单人世界可附 `-ExpectedLevelId`。0.2.1 通过 NeoForge 文件监听器更新，在新会话中核对 PID、权限和工具，无需 `command.run`。旧版仍需可用的逻辑服务端和 `command.run`。原来关闭时，在 `try` 内运行 `& $cli eval-toggle -GameDir $game -ExpectedPid $target.pid -Enable` 并确认生效，在 `finally` 内运行 `& $cli eval-toggle -GameDir $game -ExpectedPid $target.pid -Disable`。原来开启时保留原值。每次权限变更后用新连接运行 `preflight`，关停后核对 `enableEval=false` 且两种 eval 工具均为 `DISABLED`。不要用旧会话的 401 作为关闭证明。脚本仅支持 NeoForge 生成的简单 TOML 表和标量。配置并发修改时不会强制覆盖。实例已切换、进程失联或恢复失败时报告未确认状态，不对其他实例改配置。
