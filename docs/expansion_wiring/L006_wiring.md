# L006 单一权威接线清单（锦标赛决胜闭环 + 自动对战频道聚合）

本清单以 `main@c76e293b7` 为基线，将 5 条 L006 目标 C2S 协议（`0x2F1A`、`0x658E`、`0x65F4`、`0x6DB9`、`0xF9C3`）全部收敛至单一门面 `org.jfzr.expansion.l006.L006PacketDispatcher`，并在内部真实委托全部 4 项 L006 领域子服务：

- `L006TournamentArchiveService`：`0x2F1A` 冻结决赛 OID 快照、`0x658E` 跨期冠军殿堂展示窗口（空快照安全回退 `PvpMatchService`）。
- `L006TournamentGuardService`：`0x65F4` 赛中禁取消原子守卫（非 `REGISTRATION` 期、活跃对局/房间或已授冠一律拒绝并返回 `0x2BB2 IsCancel=false`）与唯一冠军锁校验。
- `L006PvpAwaitingService` + `L006AwaitingMutexGuard`：`0x6DB9` 参赛资格核验、1500ms 冷却、60 秒 6 次限频、同态重放零广播与 `l006_pvp_awaiting_state` 持久化互斥锁。
- `L006AutoBattleChannelService` + `L006ChannelRequestGuard`：`0xF9C3` 载荷/白名单/战力/分页校验与 500ms 频控，实时聚合公开房并剔除 `TEST_`/`GM_`/`HIDDEN_`/`PRIVATE_` 与幽灵房，输出原生 `0xDB71` pair 数组回包。

---

## 1. 主路由挂载（2 行代码）

### 第 1 行：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（L614，`buildRoutes()`）

将 `index.freeze(...)` 的第 1 个准入谓词 `P12BinaryWireCodec::supportsC2s,` 替换为：

```java
        op -> P12BinaryWireCodec.supportsC2s(op) || org.jfzr.expansion.l006.L006PacketDispatcher.supports(op),
```

### 第 2 行：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（L159，`tryHandle(...)`）

在 `P12BinaryWireCodec.RouteSchema routeSchema = P12BinaryWireCodec.route(opcode);` 之前插入：

```java
    if (org.jfzr.expansion.l006.L006PacketDispatcher.tryHandle(context, clientSession, packet)) return true;
```

> 说明：挂载上述 2 行后，5 条 L006 协议全部在旧路由之前由 `L006PacketDispatcher` 统一拦截并直达四大子服务，无需再修改 `PvpPacketHandler.java` 或 `PvpMatchViews.java`。

---

## 2. 备战态跨系统互斥锁挂载（2 行代码）

### 第 1 行（副本入口）：`server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java`（`onStageEnterMid` L176 / `prepareStageEntry` L445）

在扣除疲劳/创建副本实例前插入：

```java
    if (!org.jfzr.expansion.l006.L006AwaitingMutexGuard.canEnterDungeon(dao, characterId)) { rejectEntry(game, clientSession, "PVP_AWAITING_LOCKED"); return; }
```

### 第 2 行（交易入口）：`server-source/src/main/java/org/jfzr/feature/P12SocialService.java`（`handleTrade` L208-226，`TradeOfferEdits.handleTradeBegin` 之前）

在发起交易前插入：

```java
    if (!org.jfzr.expansion.l006.L006AwaitingMutexGuard.canInitiateTrade(stateDao, characterId)) { SocialBody.reject(packet, overrides); return; }
```

---

## 3. 协议表缺失补录（仅 2 行，与 `main@c76e293b7` 对齐）

经核对，`p12_wire_schemas.tsv` 已包含 `0x2F1A`（L413）、`0x658E`（L424）、`0x65F4`（L425）与 `0x6DB9`（L429），`p12_s2c_catalog.tsv` 已包含 `0x3D6C`（L11）、`0xDB71`（L120）、`0x8515`（L656）与 `0x9758`（L658）。严禁重复追加已存在行，仅补录以下 2 条缺失表项（Tab 分隔）：

### 3.1 `server-source/src/main/resources/p12_wire_schemas.tsv`（仅追加 1 行：`63939`）

```tsv
63939	56177	4	AutoBattleSystem	GetAutoBattleChannelList	GetAutoBattleChannels	reply	0x01839940	0x018eee50	Channels|array|14449|14652
```

### 3.2 `server-source/src/main/resources/p12_s2c_catalog.tsv`（仅追加 1 行：`11186`）

```tsv
11186	3	PvpSystem	UpdatePvpTournamentCancel	c2s_direct_reply	0x014B14C0	0x014b1500	IsCancel|bool|0|0
```

---

## 4. 协议与子服务映射核对表

| C2S Opcode | S2C Opcode | 协议名 | 收敛子服务 | 原生线格式摘要 |
| --- | --- | --- | --- | --- |
| `0x2F1A` | `0x8515` | `GetPvpTournamentFinalPlayerIds` | `L006TournamentArchiveService`（回退 `PvpMatchService`） | `PrevFinalPlayerIds` (`32084\|45978`) + `key`/`value` (`wstring`) |
| `0x658E` | `0x9758` | `GetPvpTournamentWinner` | `L006TournamentArchiveService` + `L006TournamentGuardService`（回退 `PvpMatchService`） | `WinnerPlayerId` (`wstring`) |
| `0x65F4` | `0x2BB2` | `UpdatePvpTournamentCancel` | `L006TournamentGuardService.handleUpdateCancel` | `IsCancel` (`bool8`) |
| `0x6DB9` | `0x3D6C` | `RequestSetPvpAwaiting` -> `PartialListPlayersDynamicInfo` | `L006PvpAwaitingService.setAwaiting` + `L006AwaitingMutexGuard` | `AccountId` + `PlayerId` + `DynamicInfo.IsPvpAwaiting` (`bool8`) |
| `0xF9C3` | `0xDB71` | `GetAutoBattleChannelList` -> `GetAutoBattleChannels` | `L006AutoBattleChannelService.handleGetAutoBattleChannelList` | `Channels` (`14449\|14652`, `item_N` + `45978` + `wstring` + `wstring`) |

---

## 5. 验证命令

```bash
# 1. 全量构建服务端 JAR（须 0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并执行全部 5 组 L006 专属测试（含门面穿透断言）
CP="server-source/build/server.jar:app/lib/*"
mkdir -p /tmp/l006-test-classes
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l006-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L006ProtocolRouterTest.java \
  server-source/src/test/java/org/jfzr/expansion/l006/L006TournamentArchiveTest.java \
  server-source/src/test/java/org/jfzr/expansion/l006/L006PvpAwaitingTest.java \
  server-source/src/test/java/org/jfzr/expansion/l006/L006AutoBattleChannelTest.java \
  server-source/src/test/java/L006TournamentAntiCheatTest.java

LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l006-test-classes:$CP" org.jfzr.expansion.L006ProtocolRouterTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l006-test-classes:$CP" org.jfzr.expansion.l006.L006TournamentArchiveTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l006-test-classes:$CP" org.jfzr.expansion.l006.L006PvpAwaitingTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l006-test-classes:$CP" org.jfzr.expansion.l006.L006AutoBattleChannelTest
LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "/tmp/l006-test-classes:$CP" L006TournamentAntiCheatTest
```
