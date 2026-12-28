# MC Dev Bridge API 与接入手册

MC Dev Bridge **0.3.1** · Minecraft 1.21.1 · NeoForge 21.1.268 · MCP Streamable HTTP（2025-03-26）和 REST JSON

[Agent Skill](../.agents/skills/mc-dev-bridge/SKILL.md) · [工具示例](../.agents/skills/mc-dev-bridge/references/tools-cheatsheet.md) · [Kotlin 场景示例](../examples/kotlin-dsl/README.md)

## 1. 连接正确的实例

将 `build/libs/mc_dev_bridge-0.3.1.jar` 安装在目标 NeoForge 开发实例的 `mods/` 下，避免同一实例存在两份 Bridge。启动后从 `<gameDir>/mc_dev_bridge/discovery.json` 读取连接信息。PrismLauncher 的 `gameDir` 一般是实例目录下的 `minecraft`。非默认端口、重启、轮换令牌后都应重新发现。

测试服上只需使用[数据同步接收端](SERVER_DATA_EDITING_PROPOSAL.md)。接收端不提供本文中的 MCP 或 REST 接口。

- 本地文件包含 `pid`、`gameDir`、`dist`、`port`、`restBaseUrl`、`mcpUrl`、`token`、版本和 `capabilities`。后者报告 `writeTools`、`eval`、`javaCompilerAvailable` 和 `kubejsDetected`。
- 可选全局索引位于 `~/.mc_dev_bridge/instances/<pid>.json`。0.2.1 的索引不含令牌，按 `gameDir` 读取本地实例文件，核对目录、PID 和端口。旧版本留下的索引仍应保密。CLI 显式指定 `-GameDir` 后只检查该目录。自动发现有多台可用实例时停止，未指定目录的 SDK 连接限用已启用的 READ 工具。路径须位于本地，脚本拒绝网络盘、链接和重解析点。
- 服务仅监听 `127.0.0.1`，检查 Host 头。除 `GET /api/health` 外，所有请求都要设置 `Authorization: Bearer <token>`。请勿提交、打印或外传发现文件和令牌。`discover` 仅输出可供核对的摘要。

### 1.1 PowerShell 7

在项目根目录运行。以下用本地开发实例 `run` 演示，改用其他实例时替换 `$gameDir`。CLI 和模块需要放在同一个 `scripts` 目录。

```powershell
$gameDir = (Resolve-Path ./run).Path
$scripts = './.agents/skills/mc-dev-bridge/scripts'
$cli = "$scripts/bridge_cli.ps1"
$target = & $cli preflight -GameDir $gameDir | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw $target.reason }
$target.tools
$pin = @{GameDir=$gameDir; ExpectedPid=$target.pid}
& $cli check logs.query @pin -Body '{"minLevel":"WARN","limit":5}'
```

<a id="agent"></a>
#### Agent 单次检查

项目里的 [Agent 操作规范](../.agents/skills/mc-dev-bridge/SKILL.md) 适用于 PowerShell、MCP 和直接 REST 调用。以下参数和退出码属于 CLI，MCP 仍使用原生信封。使用已有 MCP 连接时先查询工具与 `runtime_info`，客户端再核对 `client_worlds`。

- `preflight -GameDir <目录>` 核对发现记录与实际进程的路径、PID、端别和模组版本，返回当前单人存档 ID、服务端状态、日志起点、工具权限表与写入、动态执行及 `[security]` 的当前值。旧版未提供的配置显示为 `null`。表中 `DISABLED` 表示配置已禁用。工具已启用仍可能缺少世界、JDK 编译器或 Rhino。专用服没有单人存档 ID。
- `check <工具名> -GameDir <目录>` 每次重做预检，接受点号名或 MCP 下划线名。传入 `-ExpectedPid` 或 `-ExpectedLevelId` 时必须匹配。请求体使用 `-Body` 或 `-BodyFile`。写入和动态执行分别需要 `-AllowWrite` 或 `-AllowEval`，并需指定预检得到的 PID。已进入世界的客户端还要传入任务指定的单人存档目录 ID。两个开关均不会改服务器配置。
- 在标题界面进入已授权的单人存档时，用 `client.join_world` 指定目标 `world`。预检中的 `-ExpectedLevelId` 约束操作前的当前存档。新存档应在进入后另行核对。`check` 对各版本显式保留备份提示。0.2.1 原生工具也默认保留提示，遇到需要人工确认的界面可返回 `409 CONFIRMATION_REQUIRED`。切换存档和重启后重新预检。
- 0.1.x 实例使用 `world.inspect` 的 `includeNbt` 与 `includeCapabilities`，加载状态和属性逐项核对。`check` 会拦截旧版易误报的 `scenario.run`、新版投影选项和日志排序。详见[版本兼容与实机示例](../.agents/skills/mc-dev-bridge/references/playbooks.md#legacy)。

| `check` 退出码 | `outcome` | 判断与处置 |
|---|---|---|
| 0 | `OK` | 通用检查通过。继续核对本任务所需的数量、标签归属、配方或图像内容 |
| 1 | `FAILED` | 工具或业务失败，包括 HTTP 200 的断言失败。检查 `reason`、`response.data`、`response.error` 与 `response.diagnostics` |
| 2 | `BLOCKED` | 预检或参数拦截，未派发目标操作。核实实例、版本或授权范围 |
| 3 | `UNKNOWN` | 超时、失联、响应不可确认或异步切换未完成。先核实现场再决定是否重试 |

`check` 收到信封时将其放在 `response`，`levelId` 为操作前的值。PowerShell 参数绑定错误等脚本启动失败可能没有结构化输出，缺少有效响应时不能判定成功。完整的读写、清理及临时配置流程见[操作示例](../.agents/skills/mc-dev-bridge/references/playbooks.md#world)。

#### SDK 循环调用

循环调用时复用连接，避免每次查询都启动 CLI 和扫描存档。可在建立连接时加 `-ExpectedLevelId 'mc_dev_bridge_qa_flat'` 核对当前存档。它仅检查一次。需要重新确认时用 `Get-McBridgeTarget $s -ExpectedPid $target.pid -ExpectedLevelId $level`，其中 `$level` 为任务指定的存档目录 ID。预检与执行分开进行，不能阻止其他操作者在此期间切换存档。

```powershell
Import-Module "$scripts/McDevBridge.psm1"
$s = Connect-McBridge -GameDir $gameDir
try {
    $catalog = Get-McBridgeInfo $s -Tools
    $summary = Invoke-McBridgeTool $s logs.summary @{limit=5}
    $check = Invoke-McBridgeTool $s registry.batch @{
        type='item'
        ids=@('minecraft:stick','minecraft:oak_log')
    }
    $check.missing
} finally {
    Disconnect-McBridge $s
}
```

`Invoke-McBridgeTool` 默认返回 `data`。HTTP 或信封失败、捕获 ERROR、命令失败、放置出错、断言失败及场景 FAIL 都会抛错。使用 `-Envelope` 取完整信封自行判断，或 `-RawResponse` 取 `Status` 和 `Body`。CLI 的 `call` 返回 JSON，HTTP 成功时仍需检查业务字段。支持 `-BodyFile` 直接读取场景 JSON。所有模式下收到 HTTP 401 时 SDK 都会将当前会话标为失效并抛错。使用新会话核实世界状态，勿自动重放写入。

### 1.2 配置与游戏内命令

`config/mc_dev_bridge-common.toml` 中各项使用相应的 TOML 分组。下表是全新配置的默认值，旧文件中已有的开关不会因升级被强制关闭。参阅[升级与安全说明](SECURITY_021.md)。`runtime.info` 的 `data.bridge` 提供生效的写入、动态执行以及下列五项安全配置，字段名称省略分组前缀。

| 配置项 | 默认值 | 用途 |
|---|---|---|
| `bridge.enableBridge` | `true` | HTTP 服务开关 |
| `bridge.enableWriteTools` | `false` | 世界写入、场景、客户端会话控制和多视角移动 |
| `bridge.enableEval` | `false` | 独立控制 Java / JS 动态执行，代码拥有游戏进程权限 |
| `security.enableCommandTool` | `false` | `command.run` 和场景中的命令步骤，还需写权限 |
| `security.maxCommandPermissionLevel` | `2` | 可请求的最高 Minecraft 命令权限等级，0–4 |
| `security.enableMultiplayerJoin` | `false` | 允许 `client.join_world` 使用 `serverAddress`，还需写权限 |
| `security.enableStaticFieldReads` | `false` | 允许 `reflect.inspect` 的 `includeStaticValues=true` |
| `security.enableScreenshots` | `false` | 允许客户端截图。`client.capture_views` 还需写权限 |
| `bridge.port` / `bridge.autoFallbackPort` | `25580` / `true` | 首选端口和端口冲突自动回退 |
| `bridge.defaultTimeoutMs` | `30000` | 默认执行预算，单位毫秒 |
| `bridge.maxConcurrentRequests` | `16` | 并发请求上限 |
| `logging.logBufferCapacity` | `8000` | 主日志环，100–50000 条 |
| `logging.warnBufferCapacity` | `4000` | WARN、ERROR、FATAL 独立日志环，100–50000 条 |
| `paths.structureDir` / `paths.screenshotDir` | `mc_dev_bridge/structures` / `mc_dev_bridge/screenshots` | 相对游戏目录的模板和截图路径 |
| `paths.writeGlobalInstanceIndex` | `true` | 是否维护全局发现索引 |

`/devbridge status` 要求权限等级 2。管理命令还限定服务器控制台或有权限的单人世界所有者。`/devbridge reload` 同步重读配置，`/devbridge token` 只提示私有文件的位置，`/devbridge token rotate` 轮换凭据。调整权限、命令等级上限或输出目录也会使旧令牌失效。重新发现实例，并为有状态的 MCP 连接重新初始化会话。

CLI `eval-toggle -GameDir <目录> -ExpectedPid <进程号> -Enable` 仅在授权后临时使用，结束用原参数和 `-Disable` 恢复先前关闭的配置。0.2.1 通过 NeoForge 文件监听器生效，并核对新凭据和实际配置。旧版依赖 `command.run` 重载。若监听器未生效或有并发修改，核对配置文件及新连接中的运行状态。不要只凭文件值判定。

## 2. 调用协议与成功判据

POST 请使用 `Content-Type: application/json` 和 UTF-8。仅旧式原生 REST 请求在没有 `Origin` 与 `Sec-Fetch-Site` 时可省略媒体类型。`Host` 必须匹配回环主机和实际端口。若带 `Origin`，须与 HTTP 请求同源。正文上限 16 MiB、64 层容器和 262144 个 JSON 值，不接收重复键。返回 `Cache-Control: no-store`。

### 2.1 REST

| 方法与路径 | 功能 |
|---|---|
| `GET /api/health` | 存活探测，返回 `{"ok":true,"service":"mc_dev_bridge"}` |
| `GET /api/tools` | 当前实例工具、别名、启用状态、权限和参数 Schema |
| `POST /api/tools/{toolName}` | 请求体为参数对象，支持点号名或下划线名 |
| `GET /api/runtime/info?includeMods=false` | 运行状态快捷入口 |
| `GET /api/logs?minLevel=WARN&limit=50` | 日志快捷入口，完整筛选和翻页请用 `POST /api/tools/logs.query` |

### 2.2 MCP

1. 向 `/mcp` 发送 `initialize`，记录响应头 `Mcp-Session-Id` 并在后续请求中携带。
2. 发送不带 id 的 `notifications/initialized`，返回 HTTP 202。
3. 调用 `tools/list` 获取下划线形式的工具名和输入 Schema。`tools/call` 也接受点号名。
4. 读取 `result.structuredContent` 中的信封。内联图片从 `result.content` 的 `image` 块读取。
5. 结束时携带该会话头发送 `DELETE /mcp`，成功返回 204。

每条工具请求需有 `jsonrpc:"2.0"`、字符串或数字类型 `id` 和正确的 `params.name`。`arguments` 若提供必须是对象。支持无会话头的单次调用，所有 MCP 请求都需有效 Bearer。最多保留 256 个会话，空闲 30 分钟过期。已携带失效会话头且 Bearer 仍有效时返回 `404 SESSION_NOT_FOUND`。

```json
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"agent","version":"1.0"}}}
```

```json
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"world_inspect","arguments":{"pos":[0,65,0],"fields":["blockState"]}}}
```

### 2.3 响应信封

```json
{
  "ok":true,"tool":"world.inspect","mcpName":"world_inspect",
  "executionMs":1,"tickStart":42,"tickEnd":42,
  "data":{"pos":[0,65,0],"dimension":"minecraft:overworld","chunkLoaded":false},
  "error":null,
  "diagnostics":{"warnCount":0,"errorCount":0,"truncated":false,"countsLowerBound":false,"capturedLogs":[]}
}
```

上例只说明调用完成，该位置仍未加载。诊断覆盖执行时间窗口，可能包括并发任务的日志。失败时查看 `error.code`、`error.message` 和可选的 `error.details`。MCP 还需检查 JSON-RPC 的 `error` 和 `result.isError`。

`diagnostics.capturedLogs` 最多附带 50 条记录。`truncated=true` 表示日志明细不完整。若 `countsLowerBound=true`，`warnCount` 和 `errorCount` 只保证是实际次数的下界。即使告警环已经覆盖某次 ERROR，场景仍会将窗口内能够确认的已淘汰错误计入 `errorCount`，避免把有异常的场景误判为零错误。单纯超过 50 条明细上限不会降低计数精度。

| 工具 | 成功判据 |
|---|---|
| `world.inspect` | 每个目标的 `chunkLoaded=true` 后再解释状态或能力 |
| `world.assert` | `data.passed=true`。没有读取到目标能力不能按零处理 |
| `command.run` | `data.succeeded=true`，必要时再查 `returnValue` 与 `messages` |
| `world.set_blocks` | `data.errors` 为空且 `placed` 符合预期。`blocks` 的单项失败可能伴随 HTTP 200，`fill` 遇到未加载区块可返回 400 |
| `scenario.run` | `data.status="PASS"`，失败可按 `steps[].index` 定位。仅检查外层 `ok` 会漏掉失败 |

**超时与重试。** 通用 `timeoutMs` 最高 300000 毫秒。`client.join_world`、`client.leave_world`、`client.wait`、`client.capture_views` 的内部等待默认分别为 90000、30000、10000、60000 毫秒。等待时外层预算会给 `waitTimeoutMs` 留出 5000 毫秒余量，仍受总上限约束。PowerShell SDK 再为 HTTP 留出余量。长时间的 tick 等待应显式传入足够大的 `timeoutMs`，不要假设服务器一直运行在 20 TPS。超时不会回滚已完成的写入，重试之前先检查实际状态。

常见 REST 状态码包括 `400 INVALID_ARGUMENT / COMPILE_ERROR`、`401 UNAUTHORIZED`、`403 FORBIDDEN_HOST / FORBIDDEN_ORIGIN / TOOL_DISABLED`、`404 NOT_FOUND`、`405 METHOD_NOT_ALLOWED`、`408 TIMEOUT`、`409 SERVER_UNAVAILABLE / CLIENT_UNAVAILABLE / COMPILER_UNAVAILABLE / NOT_AVAILABLE / EVAL_INVALIDATED`、`413 PAYLOAD_TOO_LARGE`、`415 UNSUPPORTED_MEDIA_TYPE`、`429 TOO_MANY_REQUESTS`、`500 INTERNAL_ERROR / EVAL_EXCEPTION / EVAL_JS_ERROR`。MCP 的工具错误可随 HTTP 200 返回。

## 3. 工具索引

共 25 个工具。专用服务端注册 18 个，客户端另有 7 个 `client.*` 工具。服务端世界操作要求本地存在逻辑服务端，连接远程服务器的客户端不能替远端访问世界。查询当前可用工具以实例返回的 `tools/list` 或 `GET /api/tools` 为准。

| 通用工具 | 权限 | 参数与用途 |
|---|---|---|
| `runtime.info` | READ | `includeMods=false` 省略完整模组列表，保留 JVM、GC、内存、服务端状态和桥接能力 |
| `world.inspect` | READ | 指定 `pos` 或 `positions`，可投影字段、分页读取槽位 |
| `world.assert` | READ | 即时断言或限时轮询，支持批量属性检查 |
| `registry.query` | READ | 按 `type` 搜索，支持 `query`、`namespace`、`offset`、`limit` |
| `registry.batch` | READ | 按 `type` 和 `ids` 精确核验存在性及标签成员 |
| `recipe.inspect` | READ | 按 `id` 查看配方原料、结果和序列化器 |
| `logs.query` | READ | 日志正文、异常栈、时间与序号筛选、增量分页 |
| `logs.summary` | READ | 按级别、记录器和消息汇总高频日志 |
| `reflect.inspect` | READ | `className` 查签名，`search` / `packagePrefix` 搜类名 |
| `world.set_blocks` | WRITE | `blocks:[{pos,state,nbt?}]` 或 `fill:{from,to,state}`，默认 `requireLoaded=true` |
| `structure.grab` | WRITE | `from`、`to`、`name`、`includeEntities`、`author`，保存为 .nbt |
| `structure.place` | WRITE | `origin`、`name`，`source` 取 `file` 或 `template_manager`，可设置 `rotation`、`mirror`、`ignoreEntities`、`flags` |
| `cap.mutate` | WRITE | `pos`、`kind`、`op`、`side` 和 `payload`，操作能量、流体或物品 |
| `interact.fake_player` | WRITE | `pos`、`side`、`hitOffset`、`hand`、`item`、`action`、`sneaking`。`auto` 按交互结果决定是否继续调用，返回 `chainTrace`、`before`、`after` |
| `command.run` | WRITE | `command` 可省略开头的斜杠，要求 `enableCommandTool`。`permissionLevel` 缺省时取 2 与配置上限的较小值，超出上限返回 403。可指定 `dimension`、`pos` |
| `scenario.run` | WRITE | 有序步骤、快照、等待和断言 |
| `eval.java` | EVAL | 纯 JDK 内存编译，模式 `snippet` 或 `class` |
| `eval.js` | EVAL | 通过可用的 Rhino 运行脚本，未加载时返回 `409 NOT_AVAILABLE` |

| 客户端工具 | 权限 | 参数与用途 |
|---|---|---|
| `client.state` | READ | 当前界面、菜单、FPS、准星、玩家、主副手、`guiScale` 与 `hideGui` |
| `client.worlds` | READ | 列出单人存档 ID、显示名及当前会话 |
| `client.wait` | READ | 等待界面、维度、玩家位置或视角条件稳定 |
| `client.screenshot` | READ | 单张 PNG，可选 `fileName` 和 `inlineBase64` |
| `client.capture_views` | WRITE | 在单人测试存档中移动真实玩家，依次拍摄多个视角 |
| `client.join_world` | WRITE | `world`（目录 ID 或显示名）与 `serverAddress` 二选一，可选 `serverName`。`waitForReady=true`、`leaveCurrentIfNeeded=false`。`serverAddress` 需 `enableMultiplayerJoin`。`autoConfirmExperimental=false`，显式启用也只处理已识别的单人备份跳过按钮 |
| `client.leave_world` | WRITE | 断开并在单人模式保存，默认 `waitForTitle=true` |

## 4. 高效查询

### 4.1 方块、NBT 与能力

方块坐标使用三个整数 `[x,y,z]` 或 `{"x":0,"y":65,"z":0}`，默认维度 `minecraft:overworld`。`positions` 一次接收 1–64 个位置，保留顺序和重复位置，批量结果在 `data.blocks`。未指定 `fields` 时保留完整结果。只验证方块和方块实体类时使用以下请求。

```json
{"positions":[[0,70,0],[1,70,0]],"fields":["blockState","blockEntity"]}
```

- `fields` 可选择 `blockState`、`blockEntity`、`nbt`、`capabilities`。总会返回 `dimension`、`pos`、`chunkLoaded`。`blockEntity` 包含 `hasBlockEntity` 及存在时的类名、类型。`nbtFormat` 取 `json`、`snbt` 或默认 `both`。旧字段 `includeNbt=false`、`includeCapabilities=false` 仍可关闭对应读取。
- `capabilities` 可选 `item`、`fluid`、`energy`。`sides` 接受六个面和 `null`（无方向，也接受字符串 `"null"`）。各选择数组不能为空或重复。未提供某一面或能力时，不应把缺值当作零。
- `slotOffset` 从 0 起，`slotLimit` 可指定 1–1024，省略时读取剩余槽位。先按物理槽位分页再过滤空槽，`contents` 为空时仍可能有 `nextSlotOffset`。下次将其传入 `slotOffset`。

```json
{"pos":[0,70,0],"fields":["capabilities"],"capabilities":["item"],"sides":[null,"up"],"slotOffset":0,"slotLimit":16,"skipEmptySlots":true}
```

### 4.2 注册表与配方

`registry.query` 的 `type` 支持 `item`、`block`、`fluid`、`tag`、`recipe`、`loot_table`。`limit` 默认 50，上限 500。配方可加 `recipeType` 与 `output`。标签的 `registry` 默认为 `item`，也支持 `block`、`fluid` 和 `entity_type`。`includeEntries=true` 最多预览 32 个成员，检查 `membersTruncated`。设置 `member` 可对整个标签做精确检查。

`registry.batch` 支持以上所有类型及 `entity_type`，每次 1–256 个 ID，保留输入顺序和重复项。`entries[].exists`、`missing`、`allFound` 描述目标 ID 是否存在。标签成员另看 `memberExists` 和命中标签的 `containsMember`。

```json
{"type":"tag","registry":"item","ids":["minecraft:logs","minecraft:planks"],"member":"minecraft:oak_log"}
```

`recipe.inspect` 接收精确 ID，找不到返回 404。`maxInputs` 默认 32、上限 64，`maxAlternatives` 默认 8、上限 32。动态或自定义配方未必暴露完整原料及结果。核对 `ingredientsAvailable`、`ingredientsTruncated`、各槽位的 `available`、`alternativesTruncated` 与 `resultAvailable`，避免把候选样本当成全部匹配规则。

```json
{"id":"minecraft:stick","maxInputs":16,"maxAlternatives":4}
```

### 4.3 增量日志和摘要

两种工具均可指定 `minLevel`、`keyword`、`regex`、`loggerPrefix`、`afterSeq` 和 `sinceEpochMs`。WARN 及更高级别使用独立告警环。两环容量均有限，`historyLost=true` 表示所选环已淘汰游标之后的记录，丢掉的记录未必与筛选条件匹配。

- `logs.query` 默认 `order="latest"`，取最近一页。`limit` 默认 100、上限 500。连续跟踪改用 `order="oldest"`，保持筛选条件，把 `nextAfterSeq` 传回 `afterSeq`，`hasMore=true` 时继续读取。每页按序号升序返回。不要把最新一页的 `latestSeq` 当作连续游标。实例重启后重置游标。
- `logs.summary` 默认从最近 500 条匹配 WARN 及以上记录中返回前 20 组。`sampleLimit` 上限 500，`limit` 上限 100。查看 `groups[]` 的 `count`、`firstSeq`、`lastSeq`。`sampleTruncated`、`groupsTruncated` 或 `historyLost` 为真时，统计只代表部分数据。

```json
{"order":"oldest","minLevel":"WARN","afterSeq":0,"limit":50}
```

## 5. 测试、等待与清理

### 5.1 `world.assert` 与 `scenario.run`

只读 `world.assert` 接收单个实时条件。默认立即检查，提供 `timeoutTicks` 后重复检查直到通过或用完 tick 预算。返回 `passed`、`detail`，批量条件另有 `mismatches`。等待结果含 `attempts`、`waitedTicks`、`timedOut`。用完条件等待预算可正常返回 `passed=false`，工具总超时时则查看外层 `error`。

```json
{
  "check":"blocks_match","timeoutTicks":80,"intervalTicks":2,
  "blocks":[
    {"pos":[0,70,0],"id":"minecraft:barrel","properties":{"facing":"north"}},
    {"pos":[1,70,0],"id":"minecraft:lever","properties":{"face":"wall"}}
  ]
}
```

| 实时条件 `check` | 参数 |
|---|---|
| `blocks_match` | 1–64 项 `blocks`，每项有 `pos`，并指定 `id`、非空 `properties` 或完整 `blockEntityClass` 中至少一项，按实际值精确匹配 |
| `block_is`、`block_not` | `pos`、`expected` 为 ID 或完整状态字符串，检查部分属性建议改用 `blocks_match` |
| `has_block_entity`、`nbt_contains` | `pos`、`expected` 分别为布尔值或 SNBT 子串 |
| `energy_equals`、`energy_min`、`energy_max` | `pos`、`side`、`expected`，单位 FE |
| `fluid_equals`、`fluid_min`、`item_count_min` | `pos`、`side`、`expected`，可用 `fluid` 或 `item` 限定 ID，流体单位 mB |

未加载区块与能力缺失分别标记 `CHUNK_UNLOADED`、`MISSING_CAPABILITY`。指定面缺失不会自动回退到无方向。`blocks_match` 的 `mismatches[]` 包含从零开始的 `index` 和 `pos`。每个不匹配字段（如 `properties.facing`）记录 `expected` 和 `actual`，字段缺失时改记 `missing=true`。

`scenario.run` 受写开关控制，按顺序执行 1–512 个 `steps`。所有命令步骤的开关和权限上限在首次写入前统一核验，执行时复查。`set_blocks` 至少需要一个方块或一个填充区域。结构校验失败时先返回错误。合法请求仍可能在执行中部分失败，已完成的步骤不会自动回滚。

- 写步骤 `set_blocks`、`structure_place`、`cap_mutate`、`interact_fake_player`（别名 `interact`）、`command` 直接使用对应工具的参数。`wait_ticks` 等待指定 `ticks`。`snapshot` 保存指定 `pos` 的完整结果，可用 `name` 命名。
- `assert` 支持所有实时条件。单点检查可用之前的 `snapshot` 名替代 `pos`。另支持 `diff_changed`（传入 `before` 和 `after` 快照名，`expected` 默认 true）、`no_errors`、`no_warnings`。
- `wait_until` 仅接受实时条件，默认 `timeoutTicks=100`、`intervalTicks=1`，两者范围 1–6000。长等待还需调整外层 `timeoutMs`。
- 默认 `report="full"` 在 `steps[].result` 和 `assertions[]` 保留断言详情。`report="failures"` 只列出失败步骤及失败断言，详情仅在 `assertions[]` 中，用 `stepIndex` 关联步骤。
- `stepCount` 计已执行步骤，`skippedCount` 计跳过的步骤，`assertionCount` 计已记录的全部断言。`executionOk` 表示步骤是否正常返回，`ok` 还包含业务判定。命令失败或逐项放置报错都会使场景 FAIL。
- `failFast=true` 时失败后跳过后续普通步骤，`always=true` 的步骤仍可执行。`failOnError` 默认 true、`failOnWarn` 默认 false，在结束时核对日志窗口。此时自动追加的失败断言没有 `stepIndex`。场景报告中的 `data.countsLowerBound` 同样标明该窗口的告警和错误计数是否只保证下界。
- 场景绑定请求开始时的逻辑服务端。停服或切换单人存档会中止场景，仍可响应时返回 `409 SERVER_UNAVAILABLE`。剩余步骤不会转到新存档执行。服务器切换、外层超时或取消都可能阻止 `always` 清理，须重新核对原存档与现场。

```json
{
  "name":"barrel_output","report":"failures","failFast":true,"timeoutMs":60000,
  "steps":[
    {"type":"snapshot","name":"before","pos":[0,70,0]},
    {"type":"wait_until","check":"item_count_min","pos":[0,70,0],"side":null,"item":"minecraft:iron_ingot","expected":3,"timeoutTicks":200,"intervalTicks":4},
    {"type":"snapshot","name":"after","pos":[0,70,0]},
    {"type":"assert","check":"diff_changed","before":"before","after":"after"}
  ]
}
```

该例假设测试装置正在向空木桶输送铁锭。也可用游戏外的 [Kotlin DSL](../examples/kotlin-dsl/README.md) 生成同一格式的 JSON，无需在模组中运行 Kotlin 编译器。

### 5.2 `cap.mutate`

物品示例使用 1.21.1 Data Components。物品操作支持 `get`、`insert`、`extract`、`set_slot`、`clear`。确认每次实际接受的数量，再判断机器状态。

```json
{"pos":[0,65,0],"kind":"item","op":"insert","payload":{"item":{"id":"minecraft:diamond_sword","count":1,"components":{"minecraft:damage":12}}}}
```

能量常用 `get`、`receive`、`extract`，流体常用 `get`、`fill`、`drain`。

```json
{"pos":[2,65,0],"side":"up","kind":"energy","op":"receive","payload":{"amount":256,"simulate":true}}
```

```json
{"pos":[4,65,0],"side":"up","kind":"fluid","op":"fill","payload":{"fluid":{"id":"minecraft:water","amount":1000}}}
```

### 5.3 客户端状态等待和多视角拍摄

`client.wait` 同时匹配提供的条件。`screenClass` 可用全名、短类名或 `"none"`。还支持 `inWorld`、`dimension`、`pos`、`yaw`、`pitch`。脚部位置容差 `positionTolerance` 默认 0.1 格，角度容差 `angleTolerance` 默认 1 度。可叠加 `stableMs` 和 `stableFrames`。条件满足返回 `matched=true` 与 `waitedMs`。

```json
{"inWorld":true,"screenClass":"none","dimension":"minecraft:overworld","stableFrames":3,"waitTimeoutMs":15000}
```

两种截图都需 `security.enableScreenshots=true`。截图和外部结构模板限于配置目录下的普通文件，禁止链接，使用同目录临时文件原子替换。结构抓取上限 262144 格。外部 `.nbt` 读取上限为压缩 16 MiB、NBT 计量 64 MiB、所有调色板展开合计 262144 条方块记录。

`client.screenshot` 默认返回 `path`、`width`、`height`、`sizeBytes`。仅在需要传图时指定 `inlineBase64=true`，REST 另返 `imageBase64` 与 `mimeType`。同名文件会被替换，队列已满或并发写入同一文件可返回 429。

`client.capture_views` 仅用于未对局域网开放的单人测试世界，要求只有一位拥有等级 2 权限的玩家，处于创造飞行或旁观模式。不得骑乘、暂停、打开界面或切换相机。每批 1–32 个视角，每项必填唯一相对文件名、`yaw` 和 `pitch`（−90 到 90 度）。可选 `pos` 为玩家脚部位置，默认使用起始位置，目标区块必须已加载。

```json
{"views":[{"fileName":"north.png","yaw":180,"pitch":20},{"fileName":"south.png","yaw":0,"pitch":20}],"hideGui":true,"stableMs":250,"stableFrames":2,"waitTimeoutMs":60000}
```

默认值如上。总等待时间必须大于全部视角的 `stableMs` 之和。成功时检查 `restored`、`count` 和 `views`。拍摄过程会尝试恢复玩家位置、朝向和 HUD，过程中请勿切换存档或维度。失败或超时后核查实际状态，已写出的 PNG 可能保留。

## 6. 反射与动态执行

- `reflect.inspect` 已知类名时用 `className` 配合 `memberFilter`，可控制 `includeInherited`、`includePrivate`。默认加载不初始化类，读取静态值需同时启用 `security.enableStaticFieldReads` 和 `includeStaticValues`，可能引发类初始化。
- 搜索类名用 `search` 配合 `packagePrefix`，支持 `includeInner` 和 `limit`（最多 500）。查看 `cacheHit` 与 `truncated`。开发目录更新后用 `refresh=true` 重扫。
- `eval.java` 需要 JDK 编译器。默认 `mode="snippet"`，可传 `imports`。完整类使用 `mode="class"`、`className` 与 `public static Object eval(EvalContext ctx)`。`side` 默认为 `server`，亦可选 `client` 或 `any`。不要从任意后台线程访问世界或 GUI。
- 复用编译结果时，保持源码、类名和导入顺序一致，通过 `args` 传入变化值。每次执行仍创建独立加载器。`cacheHit` 表示复用了现成字节码，`compileShared` 表示共享进行中的编译，两种情况下 `compileMs=0`。`compilePhaseMs` 含等待。缓存最多 32 项，估算上限 8 MiB，闲置 10 分钟后按访问淘汰。配置重载会失效，排队调用可能返回 `409 EVAL_INVALIDATED`。编译错误查看 `error.details.errors[]` 与 `numberedSource`。
- `EvalContext` 提供 `server()`、`overworld()`、`level(dimensionId)`、`client()`、`scheduler()`、`args()`、`logger()` 和 `waitTicks(int)`。后者返回 `CompletableFuture<Long>`，可以直接返回异步结果，避免阻塞主线程。

```json
{"side":"server","args":{"ticks":3},"code":"return ctx.waitTicks(ctx.args().get(\"ticks\").getAsInt());"}
```

`eval.js` 注入 `ctx`、`server`、`args` 并支持异步返回。KubeJS / Rhino 2101.x 部分 getter 映射为属性，例如 `ctx.server().overworld().dimension.location()`。仅在常规工具无法完成任务时临时启用动态执行，结束后立即关闭，核验 `403 TOOL_DISABLED`。
