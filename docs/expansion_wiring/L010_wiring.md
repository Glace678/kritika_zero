# L010 单调时钟 0x28CC 在线计费与防变速齿轮引擎挂载说明

## 1. 模块定位与零冲突文件锁边界

- 实现类：`org.jfzr.expansion.l010.L010ConnectionTimeService`
- 独立持久化表：`l010_connection_time_ledger (character_id, business_day_cst, daily_seconds, total_seconds, last_save_epoch_ms, PRIMARY KEY (character_id, business_day_cst))`
- 零冲突文件锁：本模块不修改 `GatewayBusinessRequests.java`、`ClientUplinkTable.java`、`P12OnTimeAndPeriodEventService.java` 或 `DailyTimer.java`；保持 `0x28CC (10444)` 官方不回包语义（`disposition = 0`）。
- 日切口径：只读对齐 `DailyGrants.businessDay(Instant)`（06:00 CST 日切），跨日自动切分新行，`daily_seconds` 从 0 重新累计且单日封顶 `86400` 秒，`total_seconds` 跨日连续延续。

## 2. 服务端挂载点

| 生命周期 / 协议事件 | 建议挂载位置 | 调用方法 | 说明 |
| --- | --- | --- | --- |
| 角色进入会话（登录/选角完成） | 会话激活入口（`GameContext` / `Session` 登录完成回调） | `l010ConnectionTimeService.onSessionLogin(characterId)` | 初始化该角色当前会话单调水位（`lastAckNano = nanoTime()`, `carryNanos = 0`, `businessDayCst`），确保离线时段不计入在线时长。 |
| 收到 C2S `0x28CC (10444)` `EventSystem::RequestConnectionTimeSave` | 网关/游戏服上行分派（原 `GatewayBusinessRequests` `case 10444` 旁路或游戏服 `ClientUplinkTable` 处理器） | `l010ConnectionTimeService.handleConnectionTimeSave(characterId, packet)` | 以服务端单调时钟计算真实流逝秒数并钳制客户端增量 `acceptedSec = min(max(0, clientDelta), serverElapsedSec)`，仅按已消费秒数推进水位；**不向客户端回包**（`noReply == true`）。 |
| 会话断开 / 角色登出 | 会话关闭清理回调（`channelInactive` / 登出路径） | `l010ConnectionTimeService.onSessionDisconnect(characterId)` | 先按纯服务端单调时钟结算最后一段在线增量并落盘，再移除内存水位；重连后从已落盘秒数平滑续计，不回退、不倍增。 |
| 角色动态属性回填 / 在线奖励门槛校验 | 角色动态包构建（`RoleProtocolDefaults` / `RoleDynamicNativeCodec` 中的 `DailyPlayingSecondsInKeepConnectionEvent` 与 `StackPlayingSecondsInKeepConnectionEvent`）或活动领奖校验 | `l010ConnectionTimeService.queryDailyOnlineSeconds(characterId)` 与 `l010ConnectionTimeService.queryTotalOnlineSeconds(characterId)` | 纯只读查询当日在线秒数与历史总在线秒数，不触发建表写操作，兼容只读快照库。 |

## 3. 构造与生命周期建议

```java
// 生产环境：默认使用 System::nanoTime 与 Clock.systemUTC()
L010ConnectionTimeService connectionTimeService = new L010ConnectionTimeService(database);
connectionTimeService.ensureSchema(); // 可在启动阶段幂等建表，写路径亦会自动幂等兜底
```

## 4. 防作弊不变量

1. **单调时钟权威**：流逝时长仅由 `System.nanoTime()` 差值与亚秒余数 `carryNanos` 计算，系统墙钟前后跳变不影响计费增量。
2. **变速齿轮钳制**：无论客户端虚报多大增量，单次入账严格不超过服务端单调流逝秒数。
3. **亚秒余数无损推进**：高频亚秒发包保留 `carryNanos`，既不因向上取整膨胀，也不因截断吞秒。
4. **溢出与日上限防护**：所有累加使用 `Math.addExact`，单日严格封顶 `86400` 秒。
