# MC Dev Bridge 0.3.1 测试服数据同步

适用于 Minecraft 1.21.1、NeoForge 21.1.268 和 Java 21。作者在本地准备覆盖，使用当前游戏连接提交，服务端复验、重载、检查结果并写入存档。适合服主信任的测试人员。所有通过在线认证且在 OP 名单内、具有至少 2 级权限的玩家都能使用，安装前请服主确认这个范围。

## 首装

在项目根目录用 Gradle 9.2.1 运行 `gradle assemble`，生成 `build/distributions/mc_dev_bridge-0.3.1-data-kit.zip`。按端分发，避免把整个压缩包解压到服务端。

| 位置 | 放入的文件 |
|---|---|
| 测试服的 `mods/` | 只放 `server/mods/mc_dev_bridge_data-0.3.1.jar`。它不包含 Bridge 开发工具、HTTP、MCP 或动态执行入口。使用 `online-mode=true` 的独立服。 |
| 测试服已安装 KubeJS | 另将 `server/kubejs/server_scripts/mcdb_recipes.js` 放到服端同名位置。它是服主管理的固定适配器。实测 KubeJS 2101.7.2-build.381 和 Rhino 2101.2.8-build.91，压缩包不分发这两个依赖。 |
| 作者客户端 | 将 `client/mods/mc_dev_bridge-0.3.1.jar` 放进 `mods/`，替换旧版开发桥。将 `client/dbdata.cjs` 和 `client/recipes.example.cjs` 放在游戏目录下，按需使用。 |
| 无 KubeJS 的独立服 | 只安装服务端 JAR。可以发布下文列出的数据资源，不能使用配方事件。 |

同一端不要混装两个 JAR。安装接收端即启用这项能力。没有额外的远程监听端口、文件管理器或服务端脚本上传入口。作者客户端的本地开发桥仍遵循原有配置。不要在别人的服务器上部署完整开发桥。

## 日常使用

在客户端游戏目录下创建 `mc_dev_bridge/overrides/`。这是一个专用的发布目录。JS 源文件、说明文件、编辑器临时文件等请放在外面。Agent 只需在本地改动工作区，作者检查后手动在游戏中执行命令。

```text
mc_dev_bridge/overrides/
├─ recipes.json
├─ drop.json
└─ data/
   ├─ minecraft/recipe/torch.json
   └─ packtest/
      ├─ tags/item/fuels.json
      ├─ tags/block/rocks.json
      ├─ loot_table/reward.json
      └─ advancement/first_coal.json
```

每个文件都是可选的。建议为不同服务器在本地分别保留工作区副本，切服时先核对将要发送的内容。

| 命令 | 作用 |
|---|---|
| `/dbdata status` | 不上传文件，读取当前存档的版本、数量和最近的操作结果。 |
| `/dbdata check` | 上传本地清单，检查合并结果、注册物品与方块、支持的字段和原版资源解码，返回基础版本。不会重载、落盘或试跑脚本。 |
| `/dbdata apply` | 重新读取本地工作区，按缓存的基础版本提交。自动执行一次全服数据重载，通过验证后落盘。无需再手动执行 `/reload`。 |
| `/dbdata undo` | 以新版本号发布上一份快照。再次执行可切换回刚撤掉的一版。 |

每次连接至少先做一次 `status` 或 `check`。推荐按 `check → apply → status` 操作。切服或服务端重启后需要重新绑定，版本冲突应重新检查。预检不锁住本地文件，提交时会再次校验实际内容。断线或超时后先查状态。普通请求至少间隔半秒，发布和撤销共用全服 10 秒冷却。

普通资源按 ID 增量合并。删除本地文件不会删除已发布的定义。要恢复底包定义，可写一次 `drop.json`，例如 `["minecraft:recipe/torch","packtest:tags/item/fuels"]`，提交成功后移走这个文件。省略 `recipes.json` 会保留已有配方计划，提供这个文件时整体替换计划，提交 `[]` 可清空。分批生成计划时先在本地合并，服务端按数组顺序执行。

## KubeJS 配方事件

有两种写法。最直接的是让 Agent 生成受限的 `recipes.json`，你能逐项查看实际要发布的内容。

```json
[
  {"op":"remove","filter":{"id":"minecraft:torch"}},
  {"op":"shaped","id":"minecraft:torch","output":"6x minecraft:torch",
   "pattern":["C","S"],"key":{"C":"minecraft:coal","S":"#c:rods/wooden"}},
  {"op":"replaceInput","filter":{"id":"minecraft:ladder"},
   "from":"minecraft:stick","to":"#c:rods/wooden"}
]
```

也可以在客户端用 Node.js 运行随包的本地生成器。只运行你已审阅、信任的本地代码，Node 具备本机用户的文件和网络权限。生成器会覆盖当前游戏目录的 `mc_dev_bridge/overrides/recipes.json`，不会自行联机或发布。

```powershell
node .\dbdata.cjs .\recipes.example.cjs
```

```js
ServerEvents.recipes(event => {
  event.remove({ id: 'minecraft:torch' })
  event.shaped('6x minecraft:torch', ['C', 'S'], {
    C: 'minecraft:coal', S: '#c:rods/wooden'
  }).id('minecraft:torch')

  for (const stone of ['granite', 'andesite']) {
    event.smelting('minecraft:stone', 'minecraft:' + stone)
      .xp(0.1).cookingTime(100).id('packtest:stone_from_' + stone)
  }
})
```

本地生成器只记录以下调用，循环、变量、辅助函数在本机展开。服务端固定脚本在真实的 [ServerEvents.recipes](https://kubejs.com/wiki/tutorials/recipes) 中按顺序调用相应 API。不会上传源代码。客户端不能定义服务器端的函数或回调。

- 过滤操作支持 `remove`、`replaceInput`、`replaceOutput`。过滤器可组合 `id`、`type`、`mod`、`input`、`output`。拒绝空过滤器、表达式和正则。替换的目标产物须为物品。
- 添加配方支持 `shaped`、`shapeless`、`smelting`、`blasting`、`smoking`、`campfireCooking`、`stonecutting` 和 `custom`。添加操作需显式指定 `.id(...)`。烧炼可附加 `.xp(...)` 和 `.cookingTime(...)`。`custom` 只接受下表支持的原版配方。
- 使用完整的 `namespace:path`、`#namespace:tag` 和 `6x minecraft:torch` 等格式。替换已有配方时推荐先 `remove` 再用同一 ID 添加。勿同时通过原版数据和配方事件定义同一 ID。
- 过滤器匹配数按配方 ID 去重。匹配到配方不保证其中有相应原料或产物。第三方机器的替换支持取决于服务端 KubeJS 配方架构，发布后仍需实际检查合成效果。

## 支持的 1.21.1 数据资源

| 相对位置 | 允许的内容 |
|---|---|
| `data/<ns>/recipe/` | 原版有序、无序、熔炉、高炉、烟熏炉、营火、切石。原料写成单个 `{"item":"minecraft:coal"}` 或 `{"tag":"c:rods/wooden"}`，产物写成 `{"id":"minecraft:torch","count":6}`。有序合成图案最多 3 × 3，用空格与英数字符。 |
| `tags/item/`、`tags/block/` | `values`、可选 `replace` 和 NeoForge 的 `remove`。成员限已注册的直接 ID，不允许引用其他标签。 |
| `loot_table/` | 简单物品池、固定次数、权重、`minecraft:random_chance` 和固定数量 `minecraft:set_count`。 |
| `advancement/` | 基本图标、纯文本、经验奖励和 `impossible`、`location`、`slept_in_bed`、`inventory_changed` 条件。无父级或函数奖励。 |

不支持函数和函数标签、脚本、任意物品组件、嵌套战利品表、可执行文本、包元数据、维度、世界生成和未经支持的自定义序列化器。字段或引用不在模型内时拒绝整批。某些原版可用格式也会被拒绝。

## 优先级、存档与恢复

无 KubeJS 时，接收端将必选数据包 `mc_dev_bridge_data:overrides` 置于已选数据包末尾，保留其他包的相对次序。有 KubeJS 时改用 `ServerEvents.generateData('last')` 提供同一份资源，避免重复注入标签，再由低脚本优先级的配方监听器执行计划。其他模组和更晚的脚本仍可能修改最终结果，无法保证压过所有第三方监听器。

每次发布先在内存暂存候选，实际重载后读取最终资源，核对配方产物与数量、删除结果、替换目标是否仍存在、标签成员、战利品表注册和进度。失败时再重载旧快照。服务端把当前版和上一版写进 `<存档>/mc_dev_bridge_data/state.json`，通过同目录临时文件、强制刷盘和原子替换提交。服务器不会按上传的 ID 拼接磁盘文件名。重启时复验快照并在启动阶段额外重载一次。客户端退出不影响已提交版本。

如果状态文件损坏、依赖移除或恢复失败，接收端保留原文件并锁定发布，尝试恢复底包。服主应在停服后备份状态文件与存档，修复依赖或移走状态文件，再开服检查。撤销仅影响数据定义，已经发出的物品、奖励和第三方脚本产生的副作用不会一起撤回。

## 安全与验证范围

接收端依据实际玩家连接检查在线认证、OP 名单和权限等级，在提交前及重载后再次核验。传输使用 [NeoForge 可选游戏消息](https://docs.neoforged.net/docs/1.21.1/networking/payload/)，服务端只接收固定操作、资源 ID 和受约束的 JSON。每片最多 24 KiB、至多 16 片，15 秒内按序组装，同时至多 4 人上传。单批和合并后的快照各限 384 KiB、256 个资源和 256 个配方操作。每版最多 32 条不指定 ID 的过滤操作，累计匹配至多 1024 条。

这项功能面向受信任的 OP。服务端已有的模组、资源解释器、原版加载函数和 [KubeJS 服务端脚本](https://kubejs.com/wiki/folder-structure/server-scripts)仍受服主管理。重载可能卡顿、触发脚本或影响其他玩家。不要让既有脚本把可编辑的数据解释成可执行内容。测试期间避免其他管理员同时执行 `/reload`、切换数据包或修改脚本。

0.3.1 通过了本机独立服和真实登录客户端的联机测试。使用 2 级 OP 在同一连接中预检、分片提交、查询和撤销，验证了撤权拒绝、客户端配方与标签同步、未知字段拒绝和磁盘版本。撤销新标签会清空其成员，撤销已有标签的覆盖会恢复底包定义。空标签名称可能保留至下次启动。此前的独立服测试还覆盖了磁盘恢复和失败回退。

以上测试使用最小模组集合。另在 Minecraft 1.21.1、NeoForge 21.1.268 的完整整合包专服上，用已安装 0.3.1 的客户端验证了一次独立物品标签的发布、撤销、撤权拒绝和重启恢复。发布后客户端读到一项成员，撤销后为零，重启后接收端恢复到撤销后的版本。该轮没有改动配方，也没有验证未安装 Bridge 的普通客户端或多人同时提交。

在安装了 KubeJS 的服务器上，即使只提交标签，也要安装同版本工具包内的 `server/kubejs/server_scripts/mcdb_recipes.js`。只查 `status` 可能看不出适配器缺失，首次使用请运行 `check`。重载期间查询到的仍可能是旧版本。等提交完成后再确认版本与内容，发布和撤销的 10 秒冷却从重载完成后起算。建议服主在存档副本中核对实际合成、模组加载顺序与重载耗时。
