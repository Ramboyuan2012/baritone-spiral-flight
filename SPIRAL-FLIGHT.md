# Baritone 方格螺旋飞行修改版

修改版 JAR：`baritone-26.3-spiral-fabric.jar`

适用于：

- Minecraft 26.3
- Fabric Loader 0.20.1
- 整合包里的 Fabric API 0.167.0+26.3
- 创造模式且有飞行权限（`mayFly`）的服务器或单人世界
- 自动探索命令需要 Xaero's World Map（当前实测数据格式来自 26.3 的 1.47.2）

这个修改版基于上游 Baritone 的 `26.3` 分支（Baritone 版本号 1.20.0，基准提交 `20d2eff1d41d8f8d116f70484bbbd50d1452bded`）。

## 一、自动探索 Xaero 未搜索区块：`#autospiral`

```text
#autospiral <外半径(区块)> [间距(区块)] [Y高度] [速度格/秒] [cw|ccw] [manual] [markPoint]
#autospiral status
#autospiral stop
```

`外半径` 和 `间距` 必须是正整数区块。1 区块 = 16×16 方块。

默认值：间距 `3` 区块、高度为当前 Y、速度 `4` 方块/秒、方向 `cw`。

示例：

```text
#autospiral 48
#autospiral 48 3 100 4 cw
```

需要补已探索区域内部的空洞时，用下面的 `#mapfill`。

### 它怎么判断“未搜索”

- 后台线程只读解析当前世界、当前维度的 Xaero World Map 地表存档。
- 一个 16×16 方块的 Minecraft 区块，在 Xaero 的 `region.xaero` 里没有对应的地表 tile 数据，就视为**未搜索**。
- 只读地表层；`caves/` 洞穴地图和 `cache` 不参与判断。
- 后台线程不移动角色、不改 Xaero 文件，大约每 180ms 重新读取一次变化。
- 本次运行中角色实际进入过的区块会先记入内存“已访问覆盖层”，视为已搜索，避免 Xaero 延迟写盘造成马上又飞回去。
- **注意：** 这是“Xaero 有没有保存数据”，不是“服务器此刻有没有加载这个区块”。Xaero 已经记录过但当前未加载的区块，仍会被当作已搜索。

### 9×9 每秒覆盖模型（v1.20.0-spiral.5 起）

当前设置是 Xaero 每秒记录一次、以角色为中心的 9×9 区块。算法按这个覆盖范围设计：

- 每 20 tick（1 秒）会把角色当前区块周围的 **9×9 = 81 个区块** 一起记入内存“已访问覆盖层”，模拟 Xaero 这一秒实际会记录的范围；沿行连续飞行时每秒的足迹会铺满一条 9 区块宽的行带。
- 这个 9×9 覆盖只是内存中对 Xaero 记录能力的预测，不会写入或修改 Xaero 文件；最终是否已搜索仍以磁盘上的 Xaero 数据为准。
- 若以后修改 Xaero 的采样范围或周期，需要同步修改代码里的 `CAPTURE_RADIUS_CHUNKS = 4` 和 `CAPTURE_INTERVAL_TICKS = 20`。

实测当前实例的 Xaero 文件位于：

```text
xaero/world-map/<当前世界 store>/<当前维度目录>/<多世界目录>/区域坐标.zip
```

区域文件范围是 32×32 个 Minecraft 区块；解析器会从 `region.xaero` 的 4×4 tile 记录中判断每个 16×16 区块是否存在。

### 沿已探索区域边界描边包围（v1.20.0-spiral.11，当前算法）

这一版不再用螺旋或蛇形扫整片地图。它沿着**当前已搜索区域的实际外边界**绕圈（描边），每绕完一圈就把边界向外扩一圈，像包围圈一样一圈圈扩大：

- 后台线程用 Xaero 地表数据 + 内存里本轮的 9×9 覆盖预测，把“已搜索”当成区块格子，用 Moore 邻域边界跟踪（Moore-neighbour tracing）找出玩家所在已探索区域的外轮廓（按区块格子走的一圈边界）。
- 外轮廓先按直线合并拐点，再沿局部法线向外平移 4 区块（`OUTLINE_OFFSET_CHUNKS = 4`），得到这一圈的航点；所以飞行时每秒 9×9 的足迹会把已搜索区向外推进约 8 区块。
- 沿轮廓依次飞过所有航点（目标仍然是区块中心 `cx*16+8, cz*16+8`），绕回起点即完成一圈；然后后台以新的（扩大了的）已搜索区再描下一圈，一直重复。
- 地形不规则也能跟着走：边界往哪凹/凸，轮廓就怎么弯，不再横穿整个方形，也不会跳去角落。
- 当描到的边界已经贴住目标方形的最外边（`|x| = R` 或 `|z| = R` 那一圈，即整个方形都已被覆盖），自动结束并提示。
- 速度仍由 `速度格/秒` 决定（默认 4）。`cw|ccw` 参数仍被接受但不改变方向。
- `#autospiral status` 会显示 `outlining boundary, waypoint i/n`、`tracing explored-area boundary` 等状态（等待后台描线时显示）。

**扫描范围已取消 1,500,000 区块的固定上限。** 每圈只按需描一遍边界，内存主要是一圈的航点数组；仍受 Minecraft 32 位区块坐标范围限制。例如 `#autospiral 48` 覆盖 `97×97 = 9409` 个 16×16 区块。

### 断线后续扫（v1.20.0-spiral.12）

这一版让 `#autospiral` / `#mapfill` 任务在断线后可以自动接着做，配套一个独立的断线重连模组：

**配套仓库：** <https://github.com/Ramboyuan2012/baritone-spiral-reconnect>

- `#autospiral` / `#mapfill` 开始后，模组在内存里记住这次任务的参数（各自的高度、速度等；`#autospiral` 还包括外半径和间距）。
- 断线导致世界卸载时，任务不会被当成“用户停止”，而是标记为 **suspended（被中断、可恢复）**。
- 断线重连模组重新进入世界后，会调用公开 API `baritone.process.SpiralExploreResume.hasSuspendedTask()` / `resumeSuspendedTask()`，用原参数重新启动任务。`#autospiral` 会重新读 Xaero 数据后重建当前边界继续描；`#mapfill` 会根据重新进入世界时的 Xaero 地图重新划定边界，再从玩家当前位置找最近的内部缺口。
- 主动 `#stop`、`#autospiral stop`、任务完成、出错或死亡都会清空 suspended 状态，不会被错误恢复。
- 重连模组 v1.0.2 起：从世界掉线后即使没有 `#autospiral` / `#mapfill` 任务也会自动重连；只有存在 suspended 任务时才做任务恢复。

公开给重连模组用的 API：

```java
baritone.process.SpiralExploreResume.hasSuspendedTask()  // boolean
baritone.process.SpiralExploreResume.resumeSuspendedTask() // boolean
baritone.process.SpiralExploreResume.clear()
```

断线重连模组 JAR：`baritone-spiral-reconnect-1.0.2.jar`，和本扫描模组一起放进 `mods`。

### 补充地图（补洞）：`#mapfill`（v1.20.0-spiral.13 起；v1.20.0-spiral.17 改为自动边界）

描边包围只往已探索区域的外边界扩张，内部的零星空洞它不会专门去补。`#mapfill` 是一个简单的补洞模式：

```text
#mapfill [Y高度] [速度格/秒] [manual] [markPoint]
#mapfill status
#mapfill stop
```

别名：`fillmap`、`autofill`、`spiralfill`。默认高度为当前 Y、速度 4 方块/秒；**没有半径参数**。

**自动边界：**

- 任务开始时读取当前维度 Xaero 的全部地表地图区块，自动找出已知地图的**最外圈轮廓**。
- 已知区块本身以及被已知区块围住、与外部不连通的未探明区块，算作边界内；与外部连通的未探明区域算边界外（例如被切掉的右下象限、或已知地图之外还没探索过的区域）。
- 搜索只遍历初始边界内由已知区块围出的空洞。边界外的未探明区块不会成为目标，也不会为它执行移动命令。
- 边界在任务开始时确定；本次任务中不会因为飞过某处而重新扩大范围。断线恢复时会根据当时的地图重新划定。

**流程：**

- 每次以玩家**当前区块**为起点，在所有剩余内部空洞中按欧氏距离选最近的一个。若已经一个都不剩，任务结束。
- 自动模式（`manual=false`）下，直接导航到目标区块中心 `cx*16+8, cz*16+8`；手动模式下不接管移动。
- 每 **500ms** 到 Xaero 存档中检查一次当前目标区块是否已有地表数据（不再用 9×9 覆盖预测来判断目标是否完成）。
- 一旦目标区块已探明，立即停止水平移动并**停留 100ms**；随后以玩家新位置重新搜索最近的未探明区块、导航前往。
- `markPoint=true` 时，当前目标区块中心显示为浅灰色 `X` 路点。换目标时**先添加新 X，再删除旧 X**；任务结束或停止后删除 X。
- 任务开始时的边界内全部区块都探明后自动结束。
- 与 `#autospiral` 互斥：执行其中一个会取消另一个。同样支持断线重连后的自动续扫。

典型用法：先用 `#autospiral <R> ...` 描边包围，结束后再用 `#mapfill` 补已知地图内部的空洞，例如 `#mapfill 200 20 false true`。

### 断线恢复时序修复（v1.20.0-spiral.14）

- 之前重连成功后立刻恢复任务；如果服务器此时还没把创造飞行权限（`mayFly`）同步过来，`onTick` 的检查会立即 abort 并清空 suspended 状态，任务就不会再继续（2026-12-31 凌晨 03:08 的日志就是这个情况）。
- 现在 `#autospiral` / `#mapfill` 在 `mayFly` 暂时为 false 时最多等 **200 tick（10 秒）**，期间只暂停不动；10 秒后仍为 false 才报错停止。
- 配套重连模组 v1.0.1 也会等 `mayFly` 变 true 后再等 1 秒才调用 `resumeSuspendedTask()`。只升级扫描模组也能被 200 tick 宽限兜住，但建议两个一起更新。

### 手动模式与 Xaero 地图标点（v1.20.0-spiral.15）

三个命令末尾各新增两个 bool 参数（`true`/`false`，也接受 `1`/`0`、`yes`/`no`、`on`/`off`）：

```text
#autospiral <外半径> [间距] [Y] [速度] [cw|ccw] [manual] [markPoint]
#mapfill    [Y] [速度] [manual] [markPoint]
#spiral     <外半径> [间距] [Y] [速度] [cw|ccw] [manual] [markPoint]
```

- `manual`：`true` 时 bot **不接管操作**——不设置速度、不改朝向、不强制开启飞行，也不需要 `mayFly`。`#autospiral` / `#spiral` 仍以玩家水平距离目标区块中心 ≤4 格视为到达；`#mapfill` 则仍以 Xaero 实际探明目标区块为准，探明后停 100ms 再换下一个目标。
- `markPoint`：`true` 时在 Xaero 地图上把**当前目标区块的中心**标为路点，名字 `X`，浅灰色（`WaypointColor.GRAY`）。目标变化时先加入新 X，再删掉旧 X；任务停止/完成时也会删掉 X。
- 示例：`#autospiral 64 3 200 20 cw true true`（手动+标点）；`#mapfill 200 20 false true`（自动飞+标点）；`#spiral 32 4 200 20 cw false false`（全自动、不标点）。
- 想只看标点不手动，第一个 bool 给 `false`；两个 bool 都可省略，默认都是 `false`。
- 路点写在 Xaero 当前世界的 waypoint set 里（名字 `X`），由 Xaero's Minimap 提供显示。

### 自动探索注意事项

- 后台线程是 daemon 线程，停止命令或 `#stop` 会让它结束；不会阻止游戏退出。
- 等待后台描出边界轮廓时不会每 tick 清零速度，因此等待期间可以手动操作。`#autospiral status` 可用来确认当前 waypoint 和目标。
- 依赖 Xaero's World Map 的文件格式。当前解析器针对 1.47.2 生成的区域格式 `8.8`；如果 Xaero 以后改变格式，会报错停止而不是静默当作全部未搜索。
- Xaero 写盘存在延迟，所以边界轮廓可能比实际飞过晚最多一个刷新周期；已访问覆盖层只记录角色实际进入的区块。
- 请先在单人创造世界选小范围测试，例如 `#autospiral 12`，确认日志里的 Xaero 目录和 `status` 的 waypoint 信息正确。
- 角色飞行控制仍使用创造飞行直接速度控制，服务器反作弊可能拦截；默认速度 4 方块/秒，范围 0.1–20。

---

## 二、手动方格螺旋（不读 Xaero）：`#spiral`

这条命令是前一版的纯手动固定路线，仍然可用。它**不读 Xaero 文件**，也不会自动寻找缺口。

```text
#spiral <外半径(区块)> [间距(区块)] [Y高度] [速度格/秒] [cw|ccw] [manual] [markPoint]
#spiral status
#spiral stop
```

半径和间距的单位是区块；区块坐标 `(cx, cz)` 对应目标方块坐标 `(cx*16, cz*16)`（仍为前一版的区块边界坐标，不是中心）。

默认间距 3、`cw` 时：

```text
(0,0) -> (3,0) -> (3,3) -> (-3,3) -> (-3,-3)
       -> (6,-3) -> (6,6) -> (-6,6) -> (-6,-6) -> ...
```

换算成方块坐标：

```text
(0,0) -> (48,0) -> (48,48) -> (-48,48) -> (-48,-48)
       -> (96,-48) -> (96,96) -> (-96,96) -> (-96,-96) -> ...
```

外半径会向下取整到间距的整数倍。例如外半径 12、间距 3 会完整飞 4 层；外半径 13、间距 3 仍然只飞到 12 并提示。

示例：

```text
#spiral 12
#spiral 100 6 100 6 cw
#spiral status
#spiral stop
#stop
```

手动模式会自动开启创造飞行、保持指定高度、逐拐点转向；到达最终航点后会调整到目标高度再停止。开启后不要按 WASD。

---

## 安装和其他

1. 关闭游戏。
2. 打开你实际使用的 PCL 游戏实例的 `mods` 文件夹。
3. 删除或移走原有的 Baritone JAR（例如官方 `baritone-api-fabric-1.20.0.jar`）以及旧版修改版，不要同时安装多个 Baritone。
4. 把 `baritone-26.3-spiral-fabric.jar` 放进同一个 `mods` 文件夹。
5. 用 Minecraft 26.3 + Fabric 0.20.1 启动。Xaero's World Map 保持启用。

通用注意事项：

- 需要服务器给当前角色创造飞行权限；若提示 `mayFly is false` 会直接停止。
- 如果服务器反作弊踢出或回弹，先手动双击空格进入飞行再执行命令，并降低速度。
- 这个版本已完成源码编译、JAR 打包、现有 Xaero 区域文件只读解析验证和几何/轨迹数值模拟，但**尚未在游戏内实际飞行测试**。
- 想回到官方原版 Baritone，把修改版 JAR 换回官方 `baritone-api-fabric-1.20.0.jar` 即可。
