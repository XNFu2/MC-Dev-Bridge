# 用 Kotlin 生成 MC Dev Bridge 测试场景

这个可选示例在游戏外生成 `scenario.run` 的 JSON 请求体。主项目仍用 Java 构建。游戏里无需安装 Kotlin、开启 `eval` 或加载示例 JAR。在 Bridge 0.2.0 及以上版本执行场景需要 `enableWriteTools=true`，包括只有读取步骤的场景。从 0.2.1 起，新配置默认关闭写入。场景中的命令另需 `security.enableCommandTool=true` 并服从权限上限。仅需核对世界时优先使用 `world.assert`。

## 离线编译和验证

在 Windows 下使用 PowerShell 7、JDK 21。验证脚本从 Gradle Wrapper 的 `wrapper/dists` 缓存读取 Gradle 9.2.1 自带的 Kotlin 2.2.20 编译器，并从依赖缓存读取 Gson 2.10.1。脚本本身不下载依赖，也不连接游戏。首次使用时，在项目根目录用 Gradle 9.2.1 生成 Wrapper，再通过 Wrapper 联网准备缓存。已有对应 Wrapper 时可跳过第一行。

```powershell
gradle wrapper --gradle-version 9.2.1 --distribution-type bin
.\gradlew.bat test
```

在项目根目录运行以下命令。需要时使用 `-JavaHome` 和 `-GradleHome` 指定 JDK 目录和 Gradle 用户缓存目录。

```powershell
pwsh -NoProfile -File .\examples\kotlin-dsl\verify.ps1
Get-Content -LiteralPath .\build\kotlin-dsl\observe.json -Raw
```

[verify.ps1](verify.ps1) 以 JVM 21 为目标编译 [Scenario.kt](Scenario.kt)、[Examples.kt](Examples.kt) 和 [Verify.kt](Verify.kt)。检查请求结构、坐标和方向编码、等待、快照比较、清理顺序以及无效参数后生成两个请求文件。

| 文件 | 运行前提和行为 |
|---|---|
| `build/kotlin-dsl/observe.json` | 检查主世界 `[0,70,0]` 和 `[1,70,0]` 为已加载的空气，比较首个位置的两次快照。全程无写入步骤。 |
| `build/kotlin-dsl/barrel.json` | **仅限可丢弃的测试世界**。先确认 `[0,70,0]` 为已加载的空地。该请求会覆盖此位置，放置木桶、插入 3 个铁锭、检查数量和快照，末尾取出铁锭并将该点设为空气。 |

## 编写场景

下面的示例等待两个方块满足预期，再检查其中一个方块的库存。可以把它作为新函数添加到 [Examples.kt](Examples.kt)，在 [Verify.kt](Verify.kt) 的 `main` 末尾用 `Files.writeString(output.resolve("line.json"), line())` 写出新文件。

```kotlin
fun line() = scenario("检查输出端") {
    val output = Pos(2, 70, 3)
    await(blocksMatch(
        Block(output, "minecraft:barrel", mapOf("facing" to "north")),
        Block(Pos(2, 70, 4), "minecraft:lever", mapOf("face" to "wall"))
    ), timeoutTicks = 80, intervalTicks = 2)
    expect(itemsAtLeast(output, "minecraft:iron_ingot", 3, Side.UP))
}
```

- 每个 `blocksMatch` 支持 1 至 64 个位置。每个位置可检查 ID、状态属性和方块实体类。等待按服务端 tick 计时，长场景还需为请求本身预留足够的超时预算。
- `insert`、`extract`、`receiveEnergy`、`fillTank` 分别生成物品、能量和流体能力操作。省略 `side` 表示无方向。用断言核对实际结果，尤其是机器只接受部分输入时。
- DSL 默认启用 `failFast`，仅返回失败明细。使用 `failuresOnly = false` 获取完整报告。`cleanup { ... }` 内的步骤追加到末尾并带 `always=true`，普通步骤失败后仍会尝试执行。快照只用于比较。超时或停服可能导致清理未完成，执行后应检查现场。

## 可选的隔离服验证

确认目标测试服目录、存档和区块就绪后，把 `$gameDir` 设为该服的绝对游戏目录。下例仅提交观察场景。也可以将 JSON 直接传给 MCP 的 `scenario_run`。

```powershell
if ([string]::IsNullOrWhiteSpace($gameDir)) { throw '请先指定测试服目录。' }
$cli = '.\.agents\skills\mc-dev-bridge\scripts\bridge_cli.ps1'
$r = & $cli call scenario.run -GameDir $gameDir -BodyFile .\build\kotlin-dsl\observe.json |
    ConvertFrom-Json
if (!$r.ok -or $r.data.status -ne 'PASS' -or $r.diagnostics.errorCount) {
    throw ($r | ConvertTo-Json -Depth 12)
}
$r.data
```
