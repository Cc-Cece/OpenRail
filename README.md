# OpenRail

OpenRail 是面向 **Paper 26.1+（Java 25）** 的自动矿车铁路插件。玩家购买绑定目的地的矿车后坐上即可自动导航：分岔口自动扳道、按预计时间选最快路线、到站渐进刹车停稳并强制下车。路网由游戏内实际铺设的铁轨自动识别，无需手动登记每段轨道。

本仓库是 NeoL 服务器使用的 fork，当前版本 **1.4.3-neol**，在上游 [ysogg/OpenRail](https://github.com/ysogg/OpenRail) 基础上增加了恒速控制、绑定速度与数量购票、购票牌编辑、路线五档、假光幕成对传送门、地图墙与多家在线地图对接等功能。

## 功能一览

- **自动寻路**：站台与分岔为节点、轨道段为边，按预计行驶时间选最快路线；同名站合并为多站台，双线默认靠右行驶（可改靠左）。
- **恒速模式**：绑定矿车由插件控制速度，平路、上下坡同速，按加速度平滑起步与刹车；也可切回原版物理。
- **绑定速度与数量**：`/dest` 可批量购买并指定 2–30 格/秒的绑定速度，快慢车分别计价。
- **购票牌**：站台挂 `[dest]` 牌右键发车；潜行右键打开编辑菜单改目的地、路线、免费与速度。
- **路线五档**：`normal` / `p-direct` / `p-nether` / `p` / `auto`，配合全局优先/强制与回退/严格策略。
- **两种计价**：档位倍率或每档固定价，速度倍率可叠加；接 Vault 经济，`free` 福利牌与免票权限免费。
- **假光幕成对传送门**：不用真地狱门，黑曜石/哭泣黑曜石自建门框加紫色粒子光幕；同编号两门任意维度配对，车用门与人用门自动识别，光幕内全部平行轨道一块牌全登记。
- **步行传送**：右键 `[portal]` 牌或走入人用门即可传送到对面门前。
- **地图墙**：`/railmap wall` 生成可拼墙的拓扑线路图，中文站名、长段断口省略、地狱段虚线。
- **在线地图**：自动对接 BlueMap、Pl3xMap、squaremap、Dynmap，显示站点与线路图层。
- **乘车体验**：Boss 栏显示剩余距离、预计时间与当前速度；绑定矿车关闭实体碰撞，不会被生物或对向车挡停。

## 安装与构建

把插件 jar 放入服务器 `plugins/` 目录后重启或热加载即可。以下插件均为可选软依赖，装了自动启用、没装不影响运行：

| 可选插件 | 用途 |
|---|---|
| Vault + 经济插件（如 EssentialsX Economy） | 票价与步行传送收费；未安装时自动免费并在日志警告 |
| Pl3xMap / BlueMap / squaremap / Dynmap | 在线网页地图站点与线路图层 |

自行构建需要联网（Gradle 会下载 Paper API 与 JDK 25 工具链）：

```
./gradlew build
```

构建产物在 `build/libs/`。运行测试：

```
./gradlew check
```

## 快速上手

1. 在站台轨道上方 1–3 格挂站牌（可悬挂，中间不能被实体方块遮挡）：

   ```
   [station]
   工业区
   ```

   第二行是站名，玩家购票时输入；第三、四行可写说明。双线同名站牌会自动合并为同一站的两个站台。

2. 在分岔处普通铁轨上方 1–3 格挂分岔牌，第二行可写可选名称：

   ```
   [junction]
   东岔口
   ```

   无需红石，插件会在矿车接近时自动设置轨道形状。红石充能的轨道不受插件扳道影响，可用于人工干预。无牌的普通分叉/汇合不会被切换，只按轨道现有形状通行。

3. 轨道连通后路网自动生效。玩家执行 `/dest 工业区` 购买绑定矿车物品，放到轨道上坐上去即自动出发；或在站台挂购票牌右键发车。

4. 到站前矿车渐进刹车停稳，乘客被强制下车到站台安全位置；非目的地站不停车。矿车处置由 `arrival.disposal` 控制：`remove`（默认）直接消失，`return-item` 变回普通矿车物品给买票人（背包满、不在线或空车到站时掉落在站台）。

轨道变化（放置、破坏、爆炸、活塞推动）会被自动追踪更新。轨道伸入未加载区块时会等待区块加载后继续；用 WorldEdit 等不报告方块变化的工具改轨后，管理员可执行 `/railmap retrace` 重新追踪全网（会异步加载沿线区块、不生成新地形；`force` 忽略单次区块与超时上限）。

## 牌子格式速查

| 牌子 | 四行写法 | 说明 |
|---|---|---|
| 站台牌 | `[station]` / 站名 / 说明（可选） / 说明（可选） | 轨道上方 1–3 格；同名合并多站台 |
| 分岔牌 | `[junction]` / 名称（可选） | 普通铁轨上方 1–3 格，自动扳道 |
| 限速牌 | `[speed]` / 格每秒（1–30） | 经过后按该速度行驶至下一限速牌或到站 |
| 购票牌 | `[dest]` / 目的地站名 / `free` 与绑定速度（可选） / 路线档位（可选） | 右键发车；潜行右键编辑，见下节 |
| 传送门牌 | `[portal]` / 配对编号 / 人用门填充材质（可选） / 备注（可选） | 同编号同类型自动配对，见传送门一节 |

牌子第一行不区分大小写。站牌、分岔牌、限速牌向下查找轨道的最大格数由 `sign-search.max-depth` 控制（默认 3）。

## 购票：命令与购票牌

### `/dest` 命令

```
/dest <站名> [数量] [速度] [路线]
```

- 不带参数：清除当前目的地并显示帮助。站名支持 Tab 补全。
- **数量**：默认 1，不设上限；超过 128 需在 30 秒内重复同一命令二次确认。按量计价，余额不足整单拒绝；背包只发放装得下的数量，装不下的部分不扣费并提示实际发放数。
- **速度**：绑定速度 2–30 格/秒，超限报错不成交；不写为普通车（按巡航/限速牌行驶）。速度存入物品与矿车实体，lore 显示，同站同速同路线可堆叠，放置、区块卸载、服务器重启后保留。
- **路线**：五档之一，见下节；不写默认 `normal`。
- 购买时只校验目的地站存在；把矿车放到轨道上时校验可达性：确定不可达则拒绝放置且物品保留；因区块未加载无法确定时允许放置并提示，行驶中补全路线。目的地站已被拆除时退款并收回。

### 购票牌 `[dest]`

四行格式：

```
[dest]
工业区
free 30
p
```

- 第 1 行 `[dest]`；第 2 行目的地站名。
- 第 3 行可选：`free` 表示免费福利牌，数字表示绑定速度（如 `30`），两者可组合写 `free 30`；留空为收费普通车。
- 第 4 行可选：路线档位 `normal` / `p-direct` / `p-nether` / `p` / `auto`；留空默认 `normal`。

行为：

- **右键**：在所属站台轨道生成绑定目的地矿车并扣费（谁获取扣谁，票款销毁不入任何账户）；站台已有待发空车时不重复生成。牌子自动绑定 `dest-sign.station-radius`（默认 16 格）内最近的站点。
- **潜行右键**：打开 54 格编辑菜单，可改目的地站名（同名合并、分页选择）、路线五档、free 开关、绑定速度（无/5/8/15/20/30）。点击即时写回牌面四行并刷新菜单，关菜单即完成；菜单防拿取拖拽，牌被拆自动关菜单。编辑权限同建牌，free 开关须 free 权限。
- **左键**：正常打碎拆除。
- 建牌权限：普通购票牌默认所有玩家可建（`dest-sign.create: everyone`），free 福利牌默认仅 OP（`dest-sign.free-create: op`，建 free 牌须同时满足两项）。两项均支持 `everyone` / `builder` / `op` / 玩家名单 / 混合写法如 `[op, shili]`，大小写不敏感；非法值回退默认并日志警告。

## 恒速模式与速度优先级

`speed-mode: plugin`（默认）为插件恒速：仅绑定目的地矿车由插件控制，普通矿车不受影响。矿车只有速度参数，每 tick 按加速度（`speed.acceleration`，默认 4 格/秒²）朝目标速度平滑靠近，减速度 `speed.deceleration` 默认 4；上坡下坡平路同速，动力铁轨不参与供能。绑定 30 格/秒约 7.5 秒加速到顶速。`speed-mode: vanilla` 切回原版物理与速度修剪逻辑。

目标速度优先级（高到低）：

1. 到站渐进刹车与弯道/分岔降速（`speed.curve-max-speed`，默认 8）
2. 矿车绑定速度（直道盖过限速牌）
3. 道路 `[speed]` 限速牌
4. 全局巡航 `speed.cruise-speed`（默认 8）与铜块加速取较大值

`speed.max-speed` 为正数时对以上直道速度封顶，0 表示不额外封顶。原版矿车物理上限约 30 格/秒，绑定速度上限即 30。

**铜块加速**：轨道下方 1–2 格的铜块/铜格栅/切制铜块按氧化程度提高最高速度（未氧化 2.0 倍、斑驳 1.7、锈蚀 1.3、氧化 1.1），管理员可用 `/copperrails` 与 `/coppermultiplier` 调整并保存到配置。高速过弯可能脱轨式 overshoot，快速铜段建议只铺直道。

**碰撞**：`collision.bound-cart-no-collision` 默认开，绑定矿车穿过生物、玩家、普通矿车与对向绑定车，不停下不倒退，乘客受保护；普通矿车之间碰撞不变。

**Boss 栏**：`bossbar.enabled` 默认开。乘坐绑定矿车的乘客看到独立 Boss 栏：目的地站名、剩余格数、预计时间、当前速度；进度为剩余比例，最后 10 秒变黄；下车、到站、矿车销毁、离线、换世界自动清理。普通矿车不显示。

## 路线五档

购票时选择档位，决定寻路可用哪些传送门边。传送边在配对登记时按两门维度自动打标签：同维度为直达门 `direct`，跨维度为地狱门 `nether`，无需玩家填写。

| 档位 | 中文名 | 可用传送边 |
|---|---|---|
| `normal`（默认） | 普通路线 | 不用门，纯轨道 |
| `p-direct` | 直达门优先 | 只用直达门（同维度配对门），不进地狱 |
| `p-nether` | 地狱门优先 | 只用地狱门（跨维度配对门），不用直达门 |
| `p`（全称 `portal` 也认） | 传送门优先 | 两类门都可 |
| `auto` | 自动最快 | 两类门都可，按预计时间选最快 |

旧值兼容：`overworld` = `normal`、`nether` = `p-nether` 仍可解析，老矿车物品与实体不失效；新票面一律写新档位名。物品 lore 显示中文档位名，同站同速同路线可堆叠。行车中门类闸门同样生效：`p-direct` 车不进地狱门、`p-nether` 车不进直达门，压过非目标门直接穿过光幕不误传。

### 全局模式：prefer / force 与 fallback / strict

服主在 `config.yml` 的 `routing.*` 设定：

- `routing.portal-mode: prefer`（默认，优先）：传送门档寻路时传送边成本乘 `routing.portal-cost-factor`（默认 0.5）打折，倾向走门；无可用门或绕太远时自动走普通路线并聊天提示，票面按实际路线写（没过门按 `normal` 出票计价）。
- `routing.portal-mode: force`（强制）：必须过对应类型门才卖该档。无门时按 `routing.portal-fallback` 处理：
  - `fallback`（默认，回退）：按回退链自动降级卖下一档并提示实际档位，不用重输命令。回退链：`p-direct→p→auto→normal`、`p-nether→p→auto→normal`、`p→auto→normal`。
  - `strict`（不回退）：报错不成交不扣费，并提示这条线路可买哪几档。

`auto` 在任何模式下都按预计时间选最快（过门或不过门都卖 `auto`）；`normal` 永远不过门。票面与 lore 永远按实际卖出档位。

### 计价：倍率与固定价

`economy.route-pricing` 二选一，`free` 牌与免票权限 `openrail.fare.free`（默认 OP）始终免费：

- `multiplier`（默认）：基准票价 `economy.fare`（默认 5）× 档位倍率 `economy.route-multipliers`（传送门档 `p` / `p-direct` / `p-nether` 默认 2.0 倍，`normal` 与 `auto` 未过门 1.0）。
- `fixed`：每档单独固定价 `economy.route-fixed-prices`（默认 `normal` 5、`p-direct` 12、`p-nether` 8、`p` 10、`auto` 5）。

`auto` 按实际选中路线计价：过门收传送价（按 `p` 档），未过门收普通价；回退降级按实际档位计价。速度倍率叠加：绑定速度大于巡航为快车 ×`economy.fast-multiplier`（默认 2），小于等于巡航为慢车 ×`economy.slow-multiplier`（默认 0.5，向上取整，如 5 变 3）；`fixed` 模式由 `economy.fixed-speed-multiplier`（默认 `true`）决定是否叠加。

## 成对传送门 `[portal]`（假光幕）

不用真地狱门：门框玩家自建，铁轨直接穿过中间不断口，紫色粒子光幕按门框尺寸渲染。同编号两扇门任意位置、任意维度配对——同维度直达、跨维度直达（主世界↔地狱、主世界↔末地、自定义世界等），不经地狱中转，也不依赖原版传送门方块。

### 两类门自动检测

立牌登记时按牌子周围（向下及水平 `sign-search.max-depth` 格内）有无铁轨自动判定：

- **车用门（有轨道）**：铁轨穿过门框，不填充方块，渲染粒子光幕；参与铁路寻路，成对门生成双向传送边（边成本 = `portal.transfer-delay + portal.transfer-overhead-seconds`）。绑定矿车按路线档位判定是否传送；玩家也可右键牌子步行传送。第 3 行填充材质对车用门无效。
- **人用门（无轨道）**：专供步行，不接入寻路。门框内填充材质由第 3 行指定（英文关键字与中文别名均可，不区分大小写；留空默认 `particle`）：
  - `water` / `水`：静止水，不外溢，门内呼吸不溺水
  - `lava` / `岩浆` / `熔岩`：静止岩浆，不外溢不引燃，进门与离开瞬间免伤不着火
  - `cobweb` / `web` / `蛛网` / `蜘蛛网`：蜘蛛网，减速下沉不打断传送计时
  - `end` / `end_gateway` / `末地` / `末地星空` / `星空`：末地折跃门星空方块，已关闭光柱并拦截原版折跃
  - `particle` / `粒子` / 留空：不填充，仅粒子光幕

  插件只在门框包围盒内侧空气格填充并记录坐标；拆牌注销时仅清除插件填充的方块，绝不误删玩家建筑。
- **同编号必须同类型**：两扇门须同为车用门或同为人用门，类型不一致时拒绝登记并中文提示。

### 门框与全轨道识别

- 门框材料只认**普通黑曜石与哭泣黑曜石**（可混搭，推荐哭泣黑曜石，自带紫色滴落粒子氛围更佳）。不要用打火石点燃真地狱门；登记时检测到真传送门方块会中文警告提示敲掉。
- 登记时以牌子为中心、按 `portal.frame-scan-radius`（默认 8 格，水平垂直同半径）扫描黑曜石/哭泣黑曜石推算门框包围盒；门框不连通、缺角、留造型镂空均可识别。未扫到门框时用默认光幕尺寸（车用门按触发轨横向跨度 ×3，人用门 1×3）。
- **全轨道识别**：光幕横截面内所有同向平行轨道全部登记为该门触发轨——单/双/三/四轨、间距任意，一块牌管全部，牌子挂门框上方、侧面、中间都行。光幕覆盖全部轨道；落点按相对序位对应，左对左右对右；两侧轨道数不一致时就近对应并在登记时提示。不平行、直道不足或已被别的牌登记的轨道跳过并提示。
- 粒子光幕仅在附近 `portal.particle.radius`（默认 48 格）内有玩家时生成，类型、密度、间隔由 `portal.particle.*` 调整；拆牌后光幕与填充立即清除。

### 车用门施工规范

- 光幕前后各至少 3 格连续水平直轨，不可在触发格或落点前方 3 格内断轨、弯道或坡道；不足将拒绝登记并中文提示。
- 同编号两扇车用门进出方向夹角不超过 90°（允许同向与垂直转向，拒绝 180° 折返）；人用门无此限制。
- 施工流程：先建好一侧门框并挂牌登记；站在已登记门旁 32 格内执行 `/portal tp <编号> [目标世界名]`——已配对直达对面门前；未配对时主世界↔地狱按 1:8 换算坐标，其余维度同坐标或指定目标世界；落地自动找安全高度并附加缓降、抗火与短暂无敌保护。在目标位置建同类型门框挂同编号牌即完成配对。

```
[portal]           <- 第 1 行（不区分大小写）
hub-01             <- 第 2 行：配对编号（同编号同类型自动配对，不区分大小写）
water              <- 第 3 行：仅人用门有效，填充材质；车用门留空
                   <- 第 4 行：可选备注
```

### 传送行为

| 对象 | 行为 |
|---|---|
| 绑定矿车 · 规划命中当前门且门类可用 | 定住停留 `portal.transfer-delay`（默认 1 秒，可设 0 立刻传），粒子环绕加传送音，插件传送到对面落点轨道继续行驶，全程不用下车；多人同车逐个传送，空绑定车也可过 |
| 绑定矿车 · `normal` / 规划未选中 / 门类不可用 | 不停顿直接穿过光幕，不传送 |
| 普通矿车 / 步行走过车用门 | 不拦截正常通过 |
| 右键 `[portal]` 牌（两类门均可） | 原地停留 1 秒粒子环绕后传送到对面门前安全站位；移动或受伤取消 |
| 走入人用门填充/光幕区域 | 门内停留 1 秒自动传送到对面门前；走出门框取消 |

步行传送共用配置：`portal.walk-fare` 费用默认 0 免费（大于 0 接 Vault 扣费，免票权限免费）；`portal.walk.use` 使用权限默认 `everyone`；`portal.walk-cooldown-seconds` 冷却默认 5 秒防刷。落点异常时停车并中文提示，不乱传送。建门权限 `portal.create` 默认 `op`，`/portal tp` 权限 `portal.tp` 默认 `op`，均支持 `everyone` / `builder` / `op` / 玩家名单混合写法。

## 地图墙

```
/railmap wall [宽 高]
```

生成编号地图组「线路图 列-行」，多张原版地图物品拼成大图贴墙，无需资源包或模组。不指定尺寸按内容推荐墙格数；指定宽高则内容缩放适配已有墙，太小提示建议尺寸但不强制。

- 拓扑示意：干线拉直、站距拉匀、支线按方位横出、同名站合并，比例不受地图限制。
- 长段无站超过 `map-wall.break-threshold`（默认 1000 格）时红色双斜线断口省略并标注「约 N 格」。
- 地狱段红色虚线，换乘站双圆标记；内嵌 Noto Sans SC 子集字体渲染中文站名。
- 路网变更（站点/传送门增删、轨道变化、retrace 完成）自动重绘已发放地图墙，`map-wall.auto-update` 可关。
- 权限 `map-wall.create` 默认 `op`，支持 `everyone` / `builder` / `op` / 玩家名单。

## 在线地图

自动检测已安装的在线地图插件并启用对应适配器，未安装不受影响；`web-map.enabled` 总开关，`web-map.bluemap` / `pl3xmap` / `squaremap` / `dynmap` 分开关。图层包括站点标记（站名、说明、`/dest` 命令、坐标）与线路（轨道走向与预计时间），路网变更防抖刷新，地图插件重载后自动恢复。

- **Pl3xMap**：Polyline 线路层 + Icon 站点标记。
- **BlueMap**：LineMarker + POIMarker，另有分岔图层（默认在图层菜单中关闭），细项见 `bluemap.*` 配置。
- **squaremap**：polyline + icon。
- **Dynmap**：PolyLineMarker + Marker。

## 命令列表

| 命令 | 权限 | 说明 |
|---|---|---|
| `/dest <站名> [数量] [速度] [路线]` | `openrail.dest`（默认所有人） | 购买绑定目的地矿车物品；无参数清除目的地。别名 `/destination` |
| `/stations [搜索] [页码]` | `openrail.stations`（默认所有人） | 列出本站世界站点，按距离排序，含距离与方向 |
| `/railmap` 或 `/railmap info` | `openrail.railmap`（默认所有人） | 查看所站线路：端点、长度、预计时间、是否单向 |
| `/railmap wall [宽 高]` | `map-wall.create`（默认 OP） | 生成地图墙线路图 |
| `/railmap retrace [force]` | `openrail.admin`（默认 OP） | 重新追踪全网轨道（如 WorldEdit 改轨后） |
| `/portal tp <编号> [目标世界名]` | `portal.tp`（默认 OP） | 传送门施工辅助传送 |
| `/copperrails <true\|false>` | `openrail.admin`（默认 OP） | 开关铜块加速 |
| `/coppermultiplier <氧化阶段> <倍率>` | `openrail.admin`（默认 OP） | 设置铜块加速倍率（阶段：`unoxidized` / `exposed` / `weathered` / `oxidized`） |

## 权限与配置

权限节点（`plugin.yml` 默认值，配置项可覆盖的以配置为准）：

| 权限节点 | 默认 | 用途 |
|---|---|---|
| `openrail.dest` | 所有人 | 使用 `/dest` |
| `openrail.stations` | 所有人 | 使用 `/stations` |
| `openrail.railmap` | 所有人 | 使用 `/railmap info` |
| `openrail.station.create` | 所有人 | 创建 `[station]` 站牌 |
| `openrail.junction.create` | 所有人 | 创建 `[junction]` 分岔牌 |
| `openrail.speed.create` | 所有人 | 创建 `[speed]` 限速牌 |
| `openrail.fare.free` | OP | 免除乘车与步行传送费用 |
| `openrail.admin` | OP | `/copperrails`、`/coppermultiplier`、`/railmap retrace` |
| `openrail.railmap.wall` | OP | 直接允许 `/railmap wall`（同时受 `map-wall.create` 控制） |
| `portal.tp` / `openrail.portal.tp` | OP | `/portal tp`（同时受 `portal.tp` 配置控制） |
| `openrail.dest.create` | 无 | 兼容旧版：直接允许建购票牌（含 free 牌） |
| `openrail.portal.create` | 无 | 直接允许建 `[portal]` 牌 |
| `portal.walk.use` / `openrail.portal.walk.use` | 无 | 显式允许步行传送（默认由 `portal.walk.use: everyone` 放行） |
| `*.builder` 系列节点 | 无 | 配置为 `builder` 时的判定节点（也可由 LuckPerms `group.builder` 判定） |

主要配置项（`plugins/OpenRail/config.yml`，非法值一般警告并回退默认值）：

| 配置 | 默认 | 说明 |
|---|---|---|
| `speed-mode` | `plugin` | 恒速模式 / `vanilla` 原版物理 |
| `speed.cruise-speed` / `speed.max-speed` / `speed.curve-max-speed` | 8 / 0 / 8 | 巡航速度 / 全局封顶（0 不封顶）/ 弯道分岔降速 |
| `speed.acceleration` / `speed.deceleration` | 4 / 4 | 恒速加减速度（格/秒²） |
| `sign-search.max-depth` | 3 | 牌子向下找轨道最大格数 |
| `arrival.disposal` | `remove` | 到站矿车处置：消失 / `return-item` 还物品 |
| `bossbar.enabled` | `true` | 乘车 Boss 栏 |
| `dest-sign.station-radius` | 16 | 购票牌绑定站点半径 |
| `dest-sign.create` / `dest-sign.free-create` | `everyone` / `op` | 购票牌 / free 牌建牌与编辑权限 |
| `collision.bound-cart-no-collision` | `true` | 绑定矿车关闭实体碰撞 |
| `economy.fare` | 5 | 基准票价 |
| `economy.fast-multiplier` / `economy.slow-multiplier` | 2 / 0.5 | 快车 / 慢车速度倍率 |
| `economy.route-pricing` | `multiplier` | 档位计价：倍率 / `fixed` 固定价 |
| `economy.route-multipliers` / `economy.route-fixed-prices` | 见配置注释 | 各档倍率 / 固定价 |
| `economy.fixed-speed-multiplier` | `true` | fixed 模式是否叠加速度倍率 |
| `routing.portal-mode` / `routing.portal-fallback` | `prefer` / `fallback` | 传送门档全局策略 |
| `routing.portal-cost-factor` | 0.5 | prefer 模式传送边成本折扣 |
| `routing.traffic-side` | `right` | 双线靠右 / `left` 靠左 |
| `routing.wrong-side-penalty-per-block` / `routing.platform-wrong-side-penalty` | 0.5 / 5 | 错侧惩罚（等效秒） |
| `portal.create` / `portal.tp` | `op` / `op` | 建门 / 施工传送权限 |
| `portal.frame-scan-radius` | 8 | 门框扫描半径 |
| `portal.transfer-delay` | 1 | 矿车进光幕停留秒数（可设 0） |
| `portal.walk-fare` / `portal.walk-cooldown-seconds` / `portal.walk.use` | 0 / 5 / `everyone` | 步行传送费用 / 冷却 / 权限 |
| `portal.particle.*` | 见配置注释 | 光幕粒子开关、类型、半径、间隔、密度 |
| `map-wall.create` / `map-wall.break-threshold` / `map-wall.auto-update` | `op` / 1000 / `true` | 地图墙权限 / 断口阈值 / 自动重绘 |
| `web-map.enabled` 及分开关 | `true` | 在线地图对接 |
| `copper-speed.*` / `bluemap.*` | 见配置注释 | 铜块加速与 BlueMap 细项 |

数据文件位于 `plugins/OpenRail/`：`config.yml` 配置、`stations.yml` 站点、`tracks.yml` 路网、`portals.yml` 传送门。

## 寻路说明

- 每条轨道段按预计行驶时间计权（考虑铜块加速与绑定速度），双向搜索从出发点与目的地站台相遇；路线时间接近时（`routing.tie-tolerance-seconds` 内且相差不超过 5%）优先选朝向更贴近目的地直线的路线。
- 矿车不会被路由回进入分岔口的那一侧；行驶中偏离规划（红石改道、中途上下车、轨道变化）时从当前分岔重新搜索。
- 双线平行段错侧行驶按长度累积小额惩罚，站台错侧另有惩罚，靠右是裁决项而非硬约束，单线不惩罚；寻路仍以预计时间最短为主。
- 无路可达时在第一个分岔口提示一次，可按住左右手动转向；无目的地时始终手动转向。手动转向只在 `[junction]` 轨道有效。

## 许可证

MIT，见 [LICENSE](LICENSE)。上游项目：[ysogg/OpenRail](https://github.com/ysogg/OpenRail)。地图墙内嵌字体 Noto Sans SC 子集，SIL OFL-1.1，许可证随 jar 打包。
