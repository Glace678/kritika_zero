# L007 组队小游戏多模式彩蛋与 06:00 快照协议次日接线清单

本清单仅在次日合入窗口修改存量共享文件；当前分支严格保持零共享文件修改，所有逻辑均封装在 `org.jfzr.expansion.l007` 内。

## 1. 角色动态快照 `PartyMiniGameCountInfoList` 填充（2 行）
- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleDynamicNativeCodec.java:L315` 与角色动态快照构造处
- **接线动作**：
  1. 在 `RoleDynamicNativeCodec.java:L315` 将 `empty(wire, "PartyMiniGameCountInfoList", 52878);` 替换为 `intMap(wire, "PartyMiniGameCountInfoList");`。
  2. 在登录动态快照填充处写入 `dynamicInfo.put("PartyMiniGameCountInfoList", L007MiniGameProtocolSnapshot.toDynamicSnapshotEntries(ledger.queryCounts(characterId, nowMs)));`。

## 2. `0x52B8` (`PartyMiniGameSystem::End`) 替换编码（2 行）
- **目标文件**：`server-source/src/main/java/org/jfzr/pvp/PartyMiniGameService.java:L1179`（原调用 `PartyMiniGameBroadcaster.encodeEnd` 处）
- **接线动作**：
  1. 结算完成时调用 `MatchSettlement settlement = L007MiniGameEasterEggSettler.settle(modeConfig, runRecords, nowMs);`。
  2. 将 `Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);` 替换为 `Packet endPush = L007MiniGameProtocolSnapshot.encodeEndPacket(PartyMiniGameBroadcaster.END_TYPE_NORMAL, settlement);`。

## 3. 跨日 `Asia/Shanghai 06:00` 推送 `0xE230` (`Reset`)（2 行）
- **目标文件**：组队小游戏定时巡检入口（严禁修改 `DailyTimer.java`，复用小游戏自有调度循环）
- **接线动作**：
  1. 在周期巡检中调用 `L007MiniGameProtocolSnapshot.DailyCountLedger#pollCrossDayReset(lastTickMs, nowMs)`，按 `DailyGrants.businessDay(Instant.ofEpochMilli(nowMs))` 判定是否跨越北京时间 `06:00`。
  2. 若返回非空 `Packet resetPacket`，向在线会话广播 `0xE230` (`Reset`)，并在小游戏日上限查询处以 `L007MiniGameProtocolSnapshot.businessDayStartMs(nowMs)` 替换原 UTC 00:00 的 `dayStart`。
