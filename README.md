# OpenRail

Automatic minecart routing for **Paper 26.1+** (Java 25). Players type `/dest <station>`, ride, and arrive:
junctions switch themselves along the quickest route. The network is built out from the rails themselves as you
build in-game. For examples see [ModrinthDesc.md](ModrinthDesc.md)

## Building

Requires an internet connection (Gradle downloads Paper API and, if needed, a JDK 25 toolchain).

```
./gradlew build
```

The plugin jar is written to `build/libs/OpenRail-1.0.0.jar`. Drop it into your server's `plugins/` folder.
[BlueMap](https://bluemap.bluecolored.de) is optional.

## Building a network

There are two signs, and only stations have names.

**Stations** go directly above a platform rail:

```
[station]          <- line 1 (case-insensitive)
Mall               <- line 2: the name players type after /dest (one word; use - or _ instead of spaces)
Food court         <- lines 3-4: optional description
```

* The sign goes directly above a platform rail (any kind of rail). That rail *is* the station: a cart only
  arrives (the arrival message and clearing `/dest`) when it reaches that exact block.

**Junctions** go directly above the junction rail, the plain rail where track meets:

```
[junction]         <- line 1
Eastgate           <- line 2: optional label for the map (not a destination)
```

* The junction rail must be a plain rail on the same y-level so that it can curve.
* No redstone is needed. OpenRail sets the rail's shape itself as each cart approaches, so any two sides of a T-junction or
  cross can be joined and junctions work from every direction. Adjacently connected rails are switched too.
* **Redstone overrides OpenRail:** if any rail in a junction is powered that specific rail will not receive block updates from OpenRail.
* Track can split or merge without a sign (for example separate tracks for each direction). Only signed
  junctions are switched, and only stations and junctions are points on the network.

**Connecting it:** As soon as track joins two points (stations or junctions), that stretch is part of
the network and `/dest` can route over it. OpenRail follows the rails out of every station and junction the way a
cart would, and follows them again whenever rails (or the copper under them) are placed, broken, blown up or
pushed by pistons. **Hold left or right** to manually steer through a junction.

## Travelling

| Command | Effect |
|---|---|
| `/dest <station>` | Plan a trip to a station from the nearest station or junction |
| `/dest` | Clear your destination |
| `/stations` | Stations in your world, nearest first, with distance and compass direction (`/stations mall`, `/stations 2`) |

Board a cart and go. `/dest` searches from the station or junction nearest you; once your cart is moving on the
track, the route is searched again from the station or junction it will come to next, so the plan starts from where
you really are. After that each junction is switched from the stored plan;
nothing is searched. Only if your cart reaches a junction
that isn't on the rest of the plan (redstone sent it another way, you got off and on elsewhere, the track changed)
does OpenRail search again, from that junction, never backing out the way you came. When you reach the station
your destination clears ("Arrived at Mall").

If no track leads to your destination, you're told once at the first junction, and you can steer by holding left or right.
With no destination set, you always steer. Steering only works at `[junction]` rails; apart from a junction's
arms, unsigned rails are never switched.

### How routes are chosen

* **Network:** every station and junction is a node; every stretch of track between two of them is an edge.
* **Weights:** each edge is weighted by its time at top speed. OpenRail considers coppered rails when doing this. Copper setting changes (`/copperrails`,
  `/coppermultiplier`) take effect on routes immediately.
* **Search:** a bidirectional search runs forward from the starting junction and backward from the station (from
  all of them, if several share the name), and the two meet in the middle.
* **Compass tie-break:** when two whole routes are about equally quick (within `routing.tie-tolerance-seconds`,
  and never more than 5% apart), the one heading closer to the straight line towards your destination wins. The
  search itself is exact, so near-ties can never add up hop by hop into a longer route.
* **No reversing:** a cart never gets routed back out of the side of a junction it came in on.
* **Any number of hops:** the search runs over every stretch, so a junction only needs to be connected
  to the network somehow; it doesn't need a stretch leading straight to the station.
* **New and removed points:** signing a station or junction on existing track splits the stretches there at once.
  Removing one (breaking its sign or rail, which is logged) joins them back up; put the sign or plain rail back and
  it splits them again.
* **Directions:** a stretch is only used in the directions a cart can actually follow it, so separate tracks for
  each direction stay separate. `/railmap info` says when a line is one way only.

## Track map

* Each way out of a station or junction is followed rail by rail, the way a cart would go, to the next station or
  junction. Junction arms count as the switcher would set them: an arm that can lead on more than one way gives a
  line for each, and track that splits right beside another junction gives a line into it and one past it.
* Only the stretch around a change is followed again (from just before it, rejoining the old line just after it),
  so building or editing a long line costs about the same per block as a short one.
* Track running into an unloaded chunk waits there and carries on when the chunk loads. Changes made while
  OpenRail isn't running, or by tools that don't report block changes (such as WorldEdit), aren't seen until
  something nearby changes again or an operator runs `/railmap retrace`.
* Unsigned splits are followed as their rail is shaped. Track that runs straight into the outside of a curve carries
  on straight across it so parallel tracks with a crossover at each end don't need a junction.
  Any other rail reached from a side it doesn't join counts as the end of the track.
* Lines are simplified to their corners for the map. Stored in `plugins/OpenRail/tracks.yml`. Routing and
  estimates work with or without BlueMap.

Each line has an estimate such as **Est. Time: 0:12-0:24**. The first time assumes every rail is over fresh
(unoxidized) copper; the second assumes no copper. Both assume top speed the whole way. When copper rails are off,
only the no-copper time is shown.

| Command | Who | Effect |
|---|---|---|
| `/railmap` or `/railmap info` | everyone | The line you're standing on: end points, length, Est. Time, and whether it's one way |
| `/railmap retrace` | operators | Follow every line again from the rails (e.g. after editing track with WorldEdit) |

## BlueMap

If BlueMap is installed, OpenRail adds three layers to every map. Markers update live and come back
automatically after `/bluemap reload`.

* **Rail Stations** (shown): name, description, the `/dest` command and coordinates.
* **Rail Lines** (shown): the track between stations and junctions, labelled with its Est. Time.
* **Rail Junctions** (in the layer menu, off by default): each junction and the stations/junctions it connects to.

## Copper speed boost

A copper block, copper grate, or cut copper block **1 or 2 blocks beneath a rail** raises the top speed of minecarts carrying a player:

| Copper under the rail (block or grate, waxed or not) | Default top-speed multiplier |
|---|---|
| Unoxidized | 2.0x |
| Exposed | 1.7x |
| Weathered | 1.3x |
| Oxidized | 1.1x |

Copper only raises the **top speed**; powered rails (or slopes) still do the accelerating, and momentum a cart has
stored above its limit is trimmed when it rolls onto faster copper. On a fully unoxidized line, about 8 powered
rails in a row take a ridden cart from a standstill to 16 blocks/s.

**Note:** at 2x speed carts can overshoot sharp curves and slopes under vanilla physics. Keep the fastest
copper on straight runs.

| Command (operators) | Effect |
|---|---|
| `/copperrails true` / `false` | Turn the copper effect on or off (no argument shows the state) |
| `/coppermultiplier <state> <multiplier>` | e.g. `/coppermultiplier exposed 1.5`; states are `unoxidized`, `exposed`, `weathered`, `oxidized`. Must be above 0 and at most 3.75 (warning above 2.5) |

Both save to `config.yml`.

## Permissions

| Permission | Default | Purpose |
|---|---|---|
| `openrail.dest` | everyone | Use `/dest` |
| `openrail.stations` | everyone | Use `/stations` |
| `openrail.railmap` | everyone | Use `/railmap info` |
| `openrail.station.create` | everyone | Create `[station]` signs |
| `openrail.junction.create` | everyone | Create `[junction]` signs |
| `openrail.admin` | operators | Use `/copperrails`, `/coppermultiplier` and `/railmap retrace` |

---

## 成对传送门（`[portal]`）假光幕施工规范与行为说明

OpenRail 1.4.2 全面采用**成对传送门（假光幕粒子 / 自定义填充）**，**不再限制维度**：同编号的两扇 `[portal]` 传送门可建在**任意位置、任意维度**——支持**同维度直达**（如主世界两地直连、地狱两地直连）以及**跨维度直达**（如主世界↔地狱、主世界↔末地、地狱↔末地、自定义世界），无需经过地狱中转；且**不再依赖原版真地狱门方块触发**。

### 1. 两类传送门自动检测 & 同编号同类型约束

立牌登记 `[portal]` 时，插件会自动根据牌子周围（向下及水平 `sign-search.max-depth` 格内）是否存在铁轨自动判定门类型：

- **车用门（牌下/周围有轨道）**：
  - 铁轨直接穿过自建黑曜石/哭泣黑曜石门框，**不填充方块**，持续渲染轻量紫色粒子光幕。
  - 参与铁路寻路图：成对车用门在寻路中生成双向传送边（同世界与跨世界均支持，单次边成本 = `portal.transfer-delay + portal.transfer-overhead-seconds`）。
  - 绑定目的地矿车按路线模式判定是否传送；玩家也可右键牌子步行传送。
  - 第三行填充材质对车用门无效（若填写会被忽略并给出提示）。
- **人用门（牌下/周围无轨道）**：
  - 专供玩家步行通行，不接入铁路寻路图，无需铺铁轨。
  - 门框内侧填充材质由牌子**第 3 行**指定（支持英文关键字与中文别名，不区分大小写；留空默认为 `particle`）：
    - `water` / `水`：门框内填充静止水（`WATER`，自动锁定水流不外溢，门内呼吸不溺水）
    - `lava` / `岩浆` / `熔岩`：门框内填充静止岩浆（`LAVA`，不外溢、不引燃周边建筑，进门与离开瞬间免疫岩浆/火焰伤害且不着火）
    - `cobweb` / `web` / `蛛网` / `蜘蛛网`：门框内填充蜘蛛网（`COBWEB`，减速可接受且下沉/缓移**不会打断** 1 秒传送计时）
    - `end` / `end_gateway` / `末地` / `末地星空` / `星空`：门框内填充末地折跃门星空方块（`END_GATEWAY`，已关闭信标光柱并拦截原版折跃门传送，安全展示立体星空）
    - `particle` / `粒子` / 留空：不填充方块，仅渲染紫色粒子光幕
  - 插件仅在门框包围盒内侧的空气格填充对应方块，并将精确坐标记录至 `plugins/OpenRail/portals.yml`；**拆除 `[portal]` 牌注销时，仅清除插件填充的方块恢复空气**，绝不误删玩家建筑。
  - 玩家走入填充区域（或粒子光幕区域）停留 **1 秒**（紫色粒子环绕 + 传送音）即可传送至对面门前安全位置；冷却与费用复用 `portal.walk-cooldown-seconds`、`portal.walk-fare` 与 `portal.walk.use`。
- **同编号必须同类型**：
  - 同一编号的两扇门必须同为**车用门**或同为**人用门**；登记第二扇门时若检测到与已有同编号门类型不一致，系统将**拒绝登记**并输出中文冲突提示。

### 2. 假光幕门框扫描与粒子光幕

- **门框自建，推荐哭泣黑曜石**：用**哭泣黑曜石**（推荐：自带紫色滴落粒子，光幕氛围更佳）或**普通黑曜石**（支持任意混搭）自建传送门门框，**不要用打火石点燃原版真地狱门**。
- **不要保留真传送门方块**：登记时若系统在触发轨道上方或门框内检测到原版真地狱门方块（`NETHER_PORTAL`），会发出中文黄色警告提示敲掉（保留真传送门方块不保证行为正常）。
- **以牌子为中心扫描包围盒**：立牌登记时，插件会以 `[portal]` 牌为中心、按 `portal.frame-scan-radius`（默认 `8` 格，水平与垂直同半径）扫描周围的普通黑曜石与哭泣黑曜石，推算门框内侧包围盒（存入 `plugins/OpenRail/portals.yml`）；**门框不连通、缺角、留造型镂空或车用门轨道下方铺铜块均可正常识别**。若周围未扫到黑曜石/哭泣黑曜石，自动使用**默认光幕尺寸**（车用门按触发轨横向跨度 ×3；人用门默认 1×3）。
- **轻量紫色粒子光幕**：对车用门及 `particle` 模式人用门定时在光幕平面生成紫色粒子（默认紫色 `DUST` + `PORTAL`），仅在附近 `portal.particle.radius`（默认 48 格）内存在在线玩家时发送，可通过 `config.yml` 的 `portal.particle.*` 调整；**拆除 `[portal]` 牌后光幕与填充方块立即清除**。

### 3. 推荐施工流程（`/portal tp <编号> [目标世界名]`）

1. **建造并登记第一侧**：在任意维度建好门框（车用门同时铺好铁轨；人用门不铺铁轨，第 3 行可选写填充材质），挂上 `[portal]` 牌并填写编号（如 `hub-01`）。
2. **施工辅助传送**：站在已登记传送门旁（32 格内）执行 `/portal tp hub-01`（车用门与人用门、任意维度均支持，默认 OP 可用，可通过 `config.yml` 的 `portal.tp` 或权限节点 `portal.tp` / `openrail.portal.tp` 调整）：
   - **已配对时**：不限维度（同维度或跨维度），直接传送到**对面传送门前安全位置**并附加短暂保护。
   - **未配对（施工中）时**：
     - 仅**主世界 ↔ 地狱**组合按 1:8 / 8:1 换算对应坐标（主世界→地狱 `x/z ÷ 8`，地狱→主世界 `x/z × 8`）。
     - 其余维度/世界（例如末地、自定义世界，或通过可选第 3 参数 `/portal tp <编号> <目标世界名>` 指定同维度/跨维度目标世界）直接前往目标世界的对应 `(x, z)` 安全落点。
   - 落地自动寻找安全高度（无现成地面时保持安全高度并缓降），并附加短暂**缓降、抗火与抗性/无敌保护**。
3. **建造另一侧完成配对**：在目标位置建造同类型门框并挂上**同编号** `[portal]` 牌，系统即刻自动完成配对！

### 4. 车用门轨道施工规范

- **光幕前后各 3 格直道**：触发格前后各铺设至少 3 格连续水平直轨（`NORTH_SOUTH` 或 `EAST_WEST`），不可在触发格或落点前方 3 格内出现断轨、弯道或坡道；不足 3 格将拒绝登记并输出中文提示。
- **多轨一块牌（全轨道识别）**：登记时先按 `portal.frame-scan-radius`（默认 8 格）扫描门框得到光幕范围，光幕横截面内**所有同向平行轨道全部登记为该门触发轨**——单/双/三/四轨、间距任意（相邻、间隔 1 格或更宽均可），只需挂一块 `[portal]` 牌，牌子挂门框上/侧/中间都行。光幕覆盖全部轨道。传送落点按相对位置对应：进门轨道的相对序位（左起第几条）对应出门同序位轨道，左对左右对右；两侧轨道数不一致时就近对应并在登记时提示。未扫到门框时降级为相邻平行轨双轨识别；横截面内不平行/直道不足/已被别的牌登记的轨道会跳过并提示。
- **进出门方向夹角 ≤ 90°**：同编号两扇车用门配对时，系统校验两端进门方向与对端出门方向的夹角：允许同向（`0°`）或垂直转向（`90°`），拒绝反向折返（`180°`）。（人用门无此限制，朝向任意。）

```
        出门方向（例：向北）
           |   |
           |   |   <- 至少 3 格连续水平直轨（不可转弯/爬坡）
           |   |
     ###[==光幕==]###  <- 自建黑曜石门框 + 紫色粒子假光幕（铁轨直接穿过）
           |   |         [portal] 牌挂门框上方 / 侧柱 / 门内中间均可
           |   |   <- 建议同样保留至少 3 格直道
           |   |
        进门来向（例：向南）
```

### 5. `[portal]` 编号牌写法与挂法

```
[portal]           <- 第 1 行（不区分大小写）
hub-01             <- 第 2 行：配对编号（任意维度同编号同类型自动配对，不区分大小写）
water              <- 第 3 行：仅人用门有效，填充材质（water/lava/cobweb/end/particle 或 水/岩浆/蛛网/末地/粒子；留空默认粒子）
                   <- 第 4 行：可选备注
```

- **位置灵活**：可挂在门框上方（门梁正面/顶部）、门框侧柱或门内中间（悬挂/立牌）。车用门在 `sign-search.max-depth`（默认 3）范围内自动寻找触发轨道；人用门以牌为中心在 `portal.frame-scan-radius` 内扫描门框包围盒。
- **车用门朝向**：单侧终端轨自动以接轨侧作为出门方向；贯通双侧轨以牌面朝向作为出门方向。
- **权限**：受 `config.yml` 的 `portal.create`（默认 `op`）与权限节点 `openrail.portal.create` 控制。

### 6. 步行传送（右键牌子 & 走入人用门）

- **右键 `[portal]` 牌（车用门、人用门均支持）**：直接右键已配对的 `[portal]` 牌，原地停留 **1 秒**（紫色粒子环绕 + 蓄力音）后传送至对面传送门前安全站位；期间移动或受伤取消。
- **走入人用门填充区域（仅人用门）**：直接走入/触碰填充材质（水/岩浆/蛛网/末地星空/粒子光幕），在门内停留 **1 秒**（紫色粒子环绕）即自动传送到对面门前安全位置（走出门框区域则取消，蛛网减速下沉或水中/岩浆轻晃不会打断计时；岩浆门内与离开瞬间免伤不着火，水门内保持呼吸）。
- **共用配置与权限**：
  - `portal.walk-fare`：步行传送费用，默认 `0.0`（免费）；设为正数时接入 Vault 扣费，余额不足拒绝并提示（持有 `openrail.fare.free` 免扣费）。
  - `portal.walk.use`：步行传送使用权限，默认 `everyone`（所有玩家可用），支持 `everyone` / `builder` / `op` / 玩家名单混合配置，也可通过权限节点 `portal.walk.use` / `openrail.portal.walk.use` 单独授予。
  - `portal.walk-cooldown-seconds`：步行传送冷却时间（秒），默认 `5.0` 防刷。

### 7. 路线五档、全局模式与计价

`/dest <站名> [数量] [速度] [路线]`、购票牌 `[dest]` 第 4 行与 Tab 补全支持**路线五档**（物品 lore 显示中文档位名，同站同速同路线可堆叠）：

| 档位 | 中文名 | 可用传送边 |
|---|---|---|
| `normal`（默认） | 普通路线 | 不用门，纯轨道 |
| `p-direct` | 直达门优先 | 只用直达门（同维度配对门），不进地狱 |
| `p-nether` | 地狱门优先 | 只用地狱门（跨维度配对门），不用直达门 |
| `p`（全称 `portal` 也认） | 传送门优先 | 两类门都可 |
| `auto` | 自动最快 | 两类门都可，按预计时间选最快 |

- **传送边标签**：配对登记时按两门维度自动打标签——同维度 = 直达门 `direct`，跨维度 = 地狱门 `nether`，无需玩家填写；旧存档自动补齐。
- **旧值兼容**：`overworld` = `normal`、`nether` = `p-nether` 仍可解析，老矿车物品/实体不失效；新票面一律写新档位名。

**全局模式**（`config.yml` 的 `routing.*`）：

- `routing.portal-mode: prefer`（默认）：传送门档寻路时传送边成本乘 `routing.portal-cost-factor`（默认 `0.5`）打折，倾向走门；无可用门或绕太远时自动走普通路线并聊天提示，**票面按实际路线写**（没过门就按 `normal` 出票计价）。
- `routing.portal-mode: force`：必须过对应类型门才卖该档。无门时按 `routing.portal-fallback` 处理：
  - `fallback`（默认）：按回退链自动降级卖下一档并提示实际档位，不用重输命令。回退链：`p-direct→p→auto→normal`、`p-nether→p→auto→normal`、`p→auto→normal`。
  - `strict`：报错不成交不扣费，并提示这条线路可买哪几档。
- `auto` 在任何模式下都按预计时间选最快（过门或不过门都卖 `auto`）；`normal` 永远不过门。票面/lore 永远按实际卖出档位。

**计价**（`config.yml` 的 `economy.*`，`free` 牌/免票权限仍免费）：

- `economy.route-pricing: multiplier`（默认）：基准票价 `economy.fare` × 档位倍率 `economy.route-multipliers`（传送门档 `p`/`p-direct`/`p-nether` 默认 `2.0` 倍，`normal` 与 `auto` 未过门 `1.0`）。
- `economy.route-pricing: fixed`：每档单独固定价 `economy.route-fixed-prices`（默认 `normal` 5、`p-direct` 12、`p-nether` 8、`p` 10、`auto` 5）。
- `auto` 按实际选中路线计价：过门收传送价（按 `p` 档），未过门收普通价；回退降级按实际档位计价。
- 速度倍率叠加：快车 ×`economy.fast-multiplier`（默认 2）、慢车 ×`economy.slow-multiplier`（默认 0.5）；`fixed` 模式由 `economy.fixed-speed-multiplier`（默认 `true`）决定是否叠加。

| 对象 / 路线档位 | 进入车用门触发格行为 | 是否插件传送 | 备注 |
|---|---|---|---|
| 绑定矿车 · `normal` | 不停顿，直接穿过假光幕 | 否 | 首次经过时提示当前路线不经传送门 |
| 绑定矿车 · `p-direct` / `p-nether` / `p`（规划命中当前门且门类可用） | 速度清零定住停留 `portal.transfer-delay`（默认 1 秒），紫色粒子环绕 + 传送音 | 是（不用下车） | 传送后按对应落点轨与出门方向恒速滑出；`p-direct` 不进地狱门、`p-nether` 不进直达门 |
| 绑定矿车 · 传送门档（规划未选中当前门 / 门类不可用） | 不停顿，直接穿过假光幕 | 否 | 压过非目标门不会误传 |
| 绑定矿车 · `auto`（规划命中当前门） | 同传送门档命中 | 是（不用下车） | 规划未选中时直行穿过 |
| 乘坐绑定矿车的创造模式玩家 | 同上方对应路线档位，无原版瞬传干扰 | 同上方对应路线档位 | 假光幕无真传送门方块，且保留原版传送事件防御拦截 |
| 普通未绑定矿车 / 步行走过车用门 | 不拦截，正常通过 | 否 | 车用门步行传送请右键 `[portal]` 牌；直接走入传送请建人用门 |

### 8. 常用牌子与命令速查

| 类型 | 写法 / 命令 | 说明 |
|---|---|---|
| 站台牌 | `[station]` / `站名` | 轨道上方 1–3 格，同名多牌自动合并为同一站的多站台 |
| 分岔牌 | `[junction]` / `可选名称` | 普通铁轨上方 1–3 格，自动切轨导航 |
| 限速牌 | `[speed]` / `格每秒(1-30)` | 经过后按该速度行驶至下一限速牌或到站 |
| 购票牌 | `[dest]` / `目标站` / `可选 free 与绑定速度（如 free 30）` / `可选 normal\|p-direct\|p-nether\|p\|auto` | 右键自动发车；**潜行右键打开编辑菜单**改目的地/路线/free/绑定速度，改完牌面自动更新（编辑权限同建牌，free 开关须 free 权限） |
| 传送门牌 | `[portal]` / `配对编号` / `可选人用门填充材质` | 不限维度同编号同类型自动配对；有轨为车用门（门框内全部平行轨一块牌全登记），无轨为人用门（支持水/岩浆/蛛网/末地/粒子填充），两类均支持右键牌子传送 |
| 传送门施工传送 | `/portal tp <编号> [目标世界名]` | 车用门/人用门、任意维度可用；已配对直达对面门，未配对主世界↔地狱按 1:8 换算、其余同坐标（默认 OP） |
| 购票命令 | `/dest <站名> [数量] [速度] [normal\|p-direct\|p-nether\|p\|auto]` | 购买绑定目的地矿车物品；无参数清除当前目的地 |
| 线路与地图墙 | `/railmap [info\|wall [宽 高]\|retrace [force]]` | 查看所在线路、生成地图墙或重新追踪路网 |
