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

## 地狱快线（`[portal]`）施工规范与行为说明

OpenRail 支持通过 `[portal]` 传送门牌在**主世界（Overworld）**与**地狱（Nether）**之间建立跨维度地狱快线。为保证高速矿车与双线铁路在跨维度传送时稳定、不卡顿、不串轨，建牌与铺轨须遵守以下施工规范。

### 1. 光幕前后各 3 格直道

- 传送门光幕（触发格）**前后各铺设至少 3 格连续水平直轨**（`NORTH_SOUTH` 或 `EAST_WEST`），不可在触发格或落点前方 3 格内出现断轨、弯道或坡道。
- **登记校验**：创建 `[portal]` 牌时，系统会自动检查落点前方（沿出门方向）是否至少有 **3 格连续水平直轨**；不足 3 格将**拒绝登记**并输出中文原因与改法提示。

```
        出门方向（例：向北）
           |   |
           |   |   <- 至少 3 格连续水平直轨（不可转弯/爬坡）
           |   |
      ====[=====]====  <- 光幕 / [portal] 触发格（正上方 1–3 格挂牌）
           |   |
           |   |   <- 建议同样保留至少 3 格直道
           |   |
        进门来向（例：向南）
```

### 2. 双线同向平行

- 双线铁路穿过传送门时，两股轨道须**左右相邻 1 格**且**平行同向**（同为南北水平直轨或同为东西水平直轨），两股轨道落点前方均须满足至少 3 格连续直道。
- 若相邻 1 格处的轨道与牌下轨道**不平行**（例如一曲一直或垂直相交），系统不会将其并入双轨，而是**仅登记牌下单轨**并给出黄色提示。

### 3. 转弯在直道之后 & 进出门方向夹角 ≤ 90°

- 弯道、渡线、分岔口（`[junction]`）与坡道必须布置在 **3 格直道缓冲段之后**。
- **方向夹角校验**：主世界与地狱两端完成同编号配对时，系统会同时校验两端的**进门方向**与对端**落点出门方向**的夹角：
  - **允许**：同向（`0°`）或垂直转向（`90°`）。
  - **拒绝**：反向折返（`180°`，即夹角 `> 90°`），校验失败时**不登记、不配对**，并提示具体冲突方向与改法。

### 4. 牌子挂法

```
[portal]           <- 第 1 行（不区分大小写）
hub-01             <- 第 2 行：配对编号（主世界与地狱填相同编号自动配对，不区分大小写）
                   <- 第 3–4 行：可选备注
```

- **位置**：挂在触发轨道正上方 **1–3 格**（受 `config.yml` 的 `sign-search.max-depth` 控制），牌与轨道之间不能被实体方块遮挡。
- **朝向**：推荐将**悬挂牌挂在门梁正下方**或将**壁挂牌贴在门梁正面**，使**牌面朝向出门方向**：
  - 单侧终端轨（仅一侧接轨）：自动以接轨侧作为出门方向。
  - 贯通双侧轨（光幕前后均有轨道）：以牌面朝向作为出门方向；若牌面垂直于轨道方向且两侧均有直道，系统会拒绝登记并提示改为面向出门方向挂牌。
- **权限**：受 `config.yml` 的 `portal.create`（默认 `op`）与权限节点 `openrail.portal.create` 控制。

### 5. 双轨一块牌

- 双线铁路只需在**其中一股轨道正上方挂一块 `[portal]` 牌**，无需并排立两块牌。
- 登记时插件会自动查找左右相邻 1 格的平行同向轨道，一并登记为该牌的双轨触发点。
- **左右落点自动对应**：配对时按进门/出门视角的左右相对位置算好对应关系并写入 `plugins/OpenRail/portals.yml`（同时兼容旧版单轨数据）：
  - 去程轨（进门侧靠右 / 靠左）落对方去程轨（出门侧同侧），回程轨落回程轨，0° 直通与 90° 转向均自动保持靠右（或靠左）行车规则不串轨。
  - 传送时按矿车所在轨道的左右身份自动选择对应落点轨与出门方向。

### 6. 路线模式行为表

`/dest <站名> [数量] [速度] [overworld|nether|auto]` 与 `[dest]` 牌第 4 行支持 `overworld`（默认）、`nether`、`auto` 三种路线模式。各模式及对象经过 `[portal]` 触发格/光幕时的行为如下：

| 对象 / 路线模式 | 拦截原版传送 | 进入触发格行为 | 是否插件跨维度传送 | 备注 |
|---|---|---|---|---|
| 绑定矿车 · `overworld` | 是（立即取消原版传送并设冷却） | 不停顿，直接穿过光幕 | 否 | 首次经过时提示当前为主世界路线 |
| 绑定矿车 · `nether` | 是（同 tick 取消原版传送） | 速度清零定住光幕内停留 `portal.transfer-delay`（默认 1 秒） | 是 | 停留期间恒速控制器停手，传送后按对应落点轨与出门方向恒速无惯性滑出；返回目的地所在维度后不再误入其他传送门 |
| 绑定矿车 · `auto`（规划选择地狱且命中当前门） | 是（同 tick 取消原版传送） | 速度清零定住停留 `transfer-delay`（默认 1 秒） | 是 | 与 `nether` 一致，传送后恒速滑出 |
| 绑定矿车 · `auto`（规划未选中当前门 / 选主世界直达） | 是（取消原版传送） | 不停顿，直接穿过光幕 | 否 | 由 `TripPlanner` 规划结果 / 下一跳门控判定，偶然压过非目标门不会误传 |
| 乘坐绑定矿车的创造模式玩家 | 是（`EntityPortalEnter` 取消+冷却，`Entity/PlayerPortalEvent` 最高优先级取消） | 同上方对应路线模式 | 同上方对应路线模式 | 在触碰光幕瞬间拦住创造模式瞬时原版传送 |
| 普通未绑定矿车 / 步行玩家 | 否（完全不拦截） | 按原版机制运行 | 否 | 不受插件地狱快线干预 |

### 7. 常用牌子与命令速查

| 类型 | 写法 / 命令 | 说明 |
|---|---|---|
| 站台牌 | `[station]` / `站名` | 轨道上方 1–3 格，同名多牌自动合并为同一站的多站台 |
| 分岔牌 | `[junction]` / `可选名称` | 普通铁轨上方 1–3 格，自动切轨导航 |
| 限速牌 | `[speed]` / `格每秒(1-30)` | 经过后按该速度行驶至下一限速牌或到站 |
| 购票牌 | `[dest]` / `目标站` / `可选 free` / `可选 overworld\|nether\|auto` | 右键自动发车，按所属站最近站台选轨 |
| 传送门牌 | `[portal]` / `配对编号` | 主世界与地狱同编号自动配对，支持一块牌管双轨 |
| 购票命令 | `/dest <站名> [数量] [速度] [overworld\|nether\|auto]` | 购买绑定目的地矿车物品；无参数清除当前目的地 |
| 线路与地图墙 | `/railmap [info\|wall [宽 高]\|retrace [force]]` | 查看所在线路、生成地图墙或重新追踪路网 |
