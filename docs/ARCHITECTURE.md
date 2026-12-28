# MC Dev Bridge 0.3.1 架构

MC Dev Bridge 在 Minecraft 进程内提供本地 HTTP 服务。Agent 和脚本可以独立运行，连接同一套工具。本文说明调度、状态归属及失败行为。请求参数、配置项和协议示例见 [API 与接入手册](API_REFERENCE.md)。

| 项目 | 取值 |
|---|---|
| 模组 ID / Java 包根 | `mc_dev_bridge` / `com.xnfu.mc_dev_bridge` |
| 游戏与加载器 | Minecraft 1.21.1、NeoForge 21.1.268、Parchment 2024.11.17 |
| 构建环境 | Gradle 9.2.1、ModDevGradle 2.0.148、Java 21 |
| 目标运行环境 | Java 21 及 Java 25 / ZGC |

项目保留 Java 核心，默认零 Mixin，无整合包专属依赖。HTTP 使用 JDK 的 `jdk.httpserver`，Java 动态编译需要可用的 JDK 编译器。Rhino 通过反射探测，Kotlin 示例完全在游戏外运行。

0.3.0 增加独立的[联机测试服数据同步](SERVER_DATA_EDITING_PROPOSAL.md)。客户端 `DataClient` 只在手动命令触发时采集本地工作区，通过 NeoForge 可选消息发送至 `mc_dev_bridge_data`。接收端入口位于 `src/receiver/java`，打包时只选取数据同步和路径校验代码。下文的 HTTP、MCP 与调度工具均不进入服务端接收包。

`DataReceiver` 按连接鉴权、组装分片和检查会话版本。`DataRules` 校验合并后的快照。`DataServer` 使用 `OverlayPack` 或 KubeJS 最高层生成资源，配方操作由服主预装的 `mcdb_recipes.js` 在真实配方事件执行。验证重载结果后，`Snapshots` 将当前版和上一版作为单一文件原子替换。失败时尝试回退，恢复无法确认则锁定后续发布。服务端运行时只处理一个存档，停服时清除暂存状态。

0.3.1 修正了 1.21.1 撤销标签后的同步行为。`MappedRegistry.bindTags` 对本轮缺失的标签可能保留旧成员集合，客户端会收到这些过期成员。`RecipeBridge.forReload` 在切换快照时对移除的标签生成空的增量定义，保留底层数据包，并让标签加载器重新绑定成员。该定义只用于本次资源视图，不计入存档快照。接收端还独立记录权限拒绝的冷却时间，确保撤权后的首个请求收到明确拒绝。

## 1. 调用链与工具边界

```mermaid
flowchart TD
    Agent["MCP 客户端 / PowerShell SDK / HTTP 脚本"] --> HTTP["BridgeHttpServer · 127.0.0.1"]
    HTTP --> G["GuardedHttpHandler · 来源、凭据、请求上限"]
    G --> MCP["McpHttpHandler · /mcp"]
    G --> REST["RestApiHandler · /api"]
    MCP --> T["ToolExecutor"]
    REST --> T
    T --> R["ToolRegistry · 名称、权限与参数"]
    T <--> L["LogRingBufferAppender · 日志窗口"]
    T --> W["工具任务 · 虚拟线程"]
    W --> D["DualSideScheduler"]
    D --> S["逻辑服务端主线程"]
    D --> C["客户端主线程"]
    S --> Q["TickDelayScheduler · ServerTickEvent.Post"]
    C --> P["ClientPolling · 帧与时间条件"]
    C --> PNG["后台 PNG 编码"]
```

`McDevBridgeMod` 注册 18 个通用工具。`ClientBridgeHooks` 仅在 `Dist.CLIENT` 分支安装客户端调度器及 7 个客户端工具。专用服务端不会注册 `client.*`。通用工具中需要访问世界的部分依赖同进程内的逻辑服务端。客户端停在标题界面或连接远端服务器时，本地世界工具可能返回 `409 SERVER_UNAVAILABLE`。

| Java 目录 | 权限 | 工具 |
|---|---|---|
| `tool/l1` | READ | `runtime.info`、`world.inspect`、`world.assert`、`registry.query`、`registry.batch`、`recipe.inspect`、`logs.query`、`logs.summary` |
| `tool/l2` | WRITE | `world.set_blocks`、`structure.grab`、`structure.place`、`cap.mutate`、`interact.fake_player`、`command.run`、`scenario.run` |
| `tool/l3` | READ | `reflect.inspect` |
| `tool/l3` | EVAL | `eval.java`、`eval.js` |
| `client` | READ | `client.state`、`client.worlds`、`client.wait`、`client.screenshot` |
| `client` | WRITE | `client.join_world`、`client.leave_world`、`client.capture_views` |

`ToolRegistry` 解析规范名和下划线别名。MCP `tools/list` 使用下划线，REST 和 MCP 调用都接受两种写法。两条路由共用 `ToolExecutionEnvelope`。REST 用 HTTP 状态码表示调用结果，MCP 另有 JSON-RPC 错误、`result.isError` 和 `result.structuredContent`。内联截图在 MCP 中单独放入图片内容块，避免在结构化数据中重复传输。

## 2. 本地服务、配置与生命周期

- `BridgeHttpServer` 使用 JDK `HttpServer` 和有界守护线程池（`maxConcurrentRequests + 4` 个工作线程，队列 32，空闲 60 秒回收）。仅绑定 `127.0.0.1`，默认端口 25580。开启 `bridge.autoFallbackPort` 时可尝试附近端口或由操作系统分配。连接时以发现文件中的实际地址为准。
- `GuardedHttpHandler` 统一调用 `HostGuard` 检查回环 Host 和实际端口，再核对 Origin、请求方法与正文限制。除 `GET /api/health` 外，请求均须携带随机生成的 256 位 Bearer Token。`AuthService` 生成令牌并在校验时发放只引用本轮标识的授权检查函数。读取正文后、工具调度时和 `ToolContext.checkActive()` 中均会复查。权限变化先使旧授权失效，再发布新设置。MCP 会话保留该检查函数，令牌轮换后原会话不可再用。
- `DiscoveryWriter` 用当前用户私有的临时文件原子发布 `<gameDir>/mc_dev_bridge/discovery.json`，失败时关闭监听。`paths.writeGlobalInstanceIndex` 默认开启，另写不含凭据的 `~/.mc_dev_bridge/instances/<pid>.json`。仅清理本次发布且所有者、内容未变的记录。客户端离开单人世界后保留本地 HTTP 服务，便于查询存档、进入下一个世界。
- `config/mc_dev_bridge-common.toml` 中 `bridge.enableBridge=true` 为总开关。`bridge.enableWriteTools` 与 `bridge.enableEval` 独立，默认均关闭。`[security]` 分别控制命令、权限等级上限、截图、联机和静态字段读取。见[权限矩阵与边界](SECURITY_021.md)。动态代码具有进程内权限，受信任的开发会话才应临时开启。
- 本机控制台或有权限的单人存档所有者可以管理服务。`/devbridge reload` 同步从磁盘读取配置，刷新日志容量、工具缓存、服务与发现文件。`/devbridge token rotate` 更换凭据并更新发现信息。配置变化及逻辑服务端停止时会清理 Java 编译与反射搜索缓存。专用服务端停止或 JVM 退出时关闭 Bridge。

## 3. 请求预算与双端调度

### 工具准入与取消

`ToolExecutor` 在调用开始时记录单调时钟、日志序号和服务端会话标识。通过权限检查后，原子计数器限制同时执行的工具任务数，`bridge.maxConcurrentRequests` 默认 16，范围 1–128。达到上限返回 429。此限制针对工具执行，HTTP 工作线程和截图队列各自管理。

工具从虚拟线程启动，参数校验、同步编译或类搜索和后续异步任务共用同一截止时间。任务开始时再次检查当前权限。HTTP 工作线程等待剩余预算。即使请求先超时，占用的执行名额也要等到底层任务结束才归还。

`bridge.defaultTimeoutMs` 默认 30000，外层工具预算上限 300000 毫秒。客户端等待工具结合 `waitTimeoutMs` 为调度预留 5000 毫秒，PowerShell SDK 再为传输预留时间。`ToolContext` 通过截止时间和取消标记进行协作式检查。超时可阻止后续步骤或尚未开始的操作，已经产生的副作用不会回滚，正在运行的第三方代码也可能继续执行。

### 世界与 tick

`DualSideScheduler` 在 NeoForge 服务端生命周期事件中维护 `MinecraftServer` 引用。在服务端主线程可以直接执行，其他线程经 `server.execute` 提交。客户端任务通过 `ClientBridgeHooks` 提供的执行器提交到客户端线程。无目标端时返回 `SERVER_UNAVAILABLE` 或 `CLIENT_UNAVAILABLE`。

`TickDelayScheduler` 用按目标 tick 排序的优先队列保存等待任务。`ServerTickEvent.Post` 推进计数并取出到期任务，锁外执行回调。服务端暂停时 tick 可能停滞，带截止时间的等待仍由独立计时器清理。启动和停止会更新会话标识、清空队列，并使旧等待以 `SERVER_UNAVAILABLE` 结束。

`ToolContext` 持有请求发起时的会话标识。`scenario.run` 在步骤开始、结果处理与最终汇总时核对会话，等待也携带相同标识。切换存档会中止原场景，避免在新世界继续先前的写入或清理。会话指逻辑服务端实例，与 HTTP 端口、MCP 会话 ID 和存档名称分别管理。

## 4. 世界观察与回归场景

### 读取范围

`world.inspect` 先解析字段与坐标，一批最多 64 个位置。同一批次在服务端主线程处理，同一位置的重复读取可复用结果，输出仍按输入顺序排列。`fields` 控制状态、方块实体、NBT 和能力的读取。能力再按 `sides` 与 `capabilities` 选择，物品先按物理槽位分页，再过滤空槽。`WorldSerializeSupport` 处理状态、NBT 和 1.21.1 物品数据组件。

`registry.query` 用于搜索与分页，`registry.batch` 按精确 ID 批量核对。标签成员的精确检验独立于预览截断。`recipe.inspect` 限制返回的原料及候选数量，并标记动态配方无法提供的静态信息。

### 判定与报告

`WorldAssertions` 为 `world.assert`、场景 `assert` 和 `wait_until` 提供一致的实时判断。`blocks_match` 逐项核对 ID、状态属性和方块实体类，仅输出不匹配项。未加载区块、缺少能力和数值为零分别处理。指定面缺少能力不会回退到无方向。未给 `world.assert` 传 `timeoutTicks` 时只检查一次。

`ScenarioPlan` 先检查场景结构。`ScenarioRunTool` 用 `CompletableFuture` 串行连接动作，复用注册表中的写工具。快照只保存在本次请求中，可供后续断言和比较使用。`wait_until` 按服务端 tick 重查条件，避免调用端反复发送 HTTP 请求。

- `executionOk` 记录步骤是否正常返回。`ok` 还考虑命令失败、方块放置错误及断言失败。调用层成功时仍须检查 `data.status` 或只读断言的 `data.passed`。
- 默认 `report="full"`。`report="failures"` 只保留失败明细，完整断言结果在 `assertions[]` 中，通过 `stepIndex` 关联。统计项覆盖所有已执行步骤和已记录断言。
- 默认 `failFast=false`。启用后，失败会跳过后续普通步骤。标有 `always=true` 的清理仍会尝试执行，外层取消、超时、关闭写权限或服务端切换可提前终止场景。最终日志检查发生在场景结束时。

## 5. 日志与异常窗口

从 0.2.2 起，`LogRingBufferAppender` 在挂接 Log4j2 根记录器前先用空字符串初始化 `LogRedactor`。Mixin 在持有转换锁时也可能产生日志，首次回调再加载脱敏器会与其他线程的类加载锁冲突。初始化过程不写入日志环，也不消耗序号。

日志提交时统一分配递增序号。主环 `logging.logBufferCapacity` 默认 8000 条，独立告警环 `logging.warnBufferCapacity` 默认 4000 条，两者都可配置为 100–50000 条。WARN、ERROR、FATAL 会进入告警环，低级别消息不会挤占告警容量。`LogRedactor` 在写入两个环之前过滤常见凭据。消息正文与异常消息各限制 4096 个 UTF-16 代码单元，栈最多 80 项、5 层异常和 16384 个代码单元。原始 Log4j2 控制台和文件不受影响。

工具在开始时记录日志序号，结束时读取之后的告警。`diagnostics` 最多附带 50 条明细。`warnCount` 统计 WARN，`errorCount` 统计 ERROR 和 FATAL。两种不完整情况需分开解释。

| 情况 | 结果 |
|---|---|
| 可用明细超过响应上限 | `truncated=true`，仍统计整个可用窗口 |
| 调用期间告警环覆盖相关记录 | `truncated=true`、`countsLowerBound=true`，保留能确认的最低计数，不能恢复已丢失的正文与堆栈 |

告警环按严重程度分别记录淘汰序号范围和次数。对于从调用开始延伸至当前的窗口，即使唯一一次 ERROR 已被后续 WARN 覆盖，仍能确认窗口内至少出现过一次错误。`no_errors`、`no_warnings` 和场景结束判定使用该窗口。默认 `failOnError=true`、`failOnWarn=false`。日志是进程范围的时间关联，并发任务也会影响结果。

`logs.query` 和 `logs.summary` 根据最低级别选择主环或告警环。前者用 `order="oldest"` 和 `nextAfterSeq` 支持连续读取，后者对有限样本按级别、记录器与消息分组。`historyLost` 反映游标之后可能丢失历史，与单次工具诊断中的计数下界含义不同。

## 6. 客户端等待和截图

`ClientPolling` 在客户端线程逐次采样，用延迟执行器安排下一次检查。`client.wait` 可同时要求持续时间与渲染帧数，条件不再匹配时重置稳定计数。`client.join_world` 只按已枚举的存档解析 ID，默认不代点确认。多人连接另需 `enableMultiplayerJoin`。进退存档使用原版会话流程，操作结束后应核对实际存档与界面状态。

两种截图均需 `security.enableScreenshots`。`client.screenshot` 在渲染线程获取图像，后台线程编码 PNG。分配图像前先预留目标路径，最多同时保留 3 个待处理目标。队列已满或目标文件正在写入时返回 429。文件位于 `paths.screenshotDir`，默认 `mc_dev_bridge/screenshots`。结构模板独立使用 `paths.structureDir`，默认 `mc_dev_bridge/structures`。

`client.capture_views` 在同一批次内依次移动真实玩家、等待画面稳定并截图。仅允许满足权限和飞行条件的私有单人测试世界。工具尝试恢复位置、朝向与 HUD。切换会话、超时或其他失败可能留下文件或未恢复的状态，调用方需要复核。

## 7. 反射、动态执行与外部脚本

- `reflect.inspect` 按类名查签名时默认不初始化类，读取静态值需额外授权，可能触发初始化。`ClassNameSearch` 搜索模组、模块层和适用的类路径，按查询条件缓存最多 64 页类名。`refresh=true` 可在开发目录变化后刷新。
- `eval.java` 借助 `ModuleAwareFileManager` 和 JDK 编译器在内存中编译。`EvalCompilationCache` 以源码、类名和有序导入列表为键，相同请求可共享进行中的编译。仅缓存成功字节码及相关元数据，最多 32 项、估算 8 MiB，闲置 10 分钟后按访问淘汰。每次执行使用独立加载器，参数由 `ctx.args()` 提供。实际编译、并发共享和缓存命中通过响应字段区分。
- `eval.js` 可选使用 Rhino，缺少运行时返回 `409 NOT_AVAILABLE`。两个动态执行工具均支持异步返回。操作游戏状态应选择正确的主线程。
- [PowerShell SDK](../.agents/skills/mc-dev-bridge/scripts/McDevBridge.psm1) 在游戏外复用 HTTP 会话，支持按游戏目录连接和连接时核验单人存档。默认检查信封和常见业务错误，也可返回完整信封或原始 HTTP 响应。
- [Agent 预检和调用](API_REFERENCE.md#agent) 由脚本实现。`Get-McBridgeTarget` 对照会话内部保存的身份与 `runtime.info`、REST 工具清单、客户端存档。CLI `check` 在发出目标请求前检查权限和版本，收到响应后检查业务字段。它不重放超时操作。MCP 和原始 REST 调用仍由服务端独立校验，使用者按相同原则核对现场。
- [Kotlin DSL](../examples/kotlin-dsl/README.md) 在游戏外生成标准 `scenario.run` 请求，独立脚本可离线编译和验证。DSL 默认启用快速失败和精简报告，生成的 JSON 显式设置这些选项。提交仍经过相同的 WRITE 权限、结构校验和调度流程。核心模组无需加载 Kotlin、启动额外编译服务或开启 `eval`。
