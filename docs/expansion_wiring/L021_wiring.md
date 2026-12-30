# L021 副本隐藏波次 3 秒预警与全套 S2C 编解码接线清单

## 1. 模块边界（200 路并发零冲突写锁）

- 独占业务包：`server-source/src/main/java/org/jfzr/expansion/l021/`
  - `StageDynamicEventPushCodec.java`：严格对表 `p12_s2c_catalog.tsv` 的 6 项 S2C 编解码（`0x08F3`、`0x6D54`、`0x761C`、`0x7EAE`、`0xD66C`、`0x1DFB`）。
  - `HiddenWaveWarningScheduler.java`：基于服务端单调时钟（`System.nanoTime`）的提前 3 秒（`3_000_000_000L` ns）预警调度状态机与 `(roomInstanceId, sectorEpoch, waveSlotKey)` 一次性幂等槽位门控。
- 独占回归测试：`server-source/src/test/java/org/jfzr/expansion/L021HiddenWavePushTest.java`
- 本次提交零修改 `StageWaveRuntime.java`、`StageWaveEngine.java`、`StageRoom.java`、`P12WaveRouter.java` 等任何存量共享文件。

## 2. 次日最小 2 行挂载入口

在 `StageWaveRuntime.schedule(GameContext context, Binding bound, Key key, long delay)`（`server-source/src/main/java/org/jfzr/world/stage/StageWaveRuntime.java`）接入点，仅需以下 **2 行最小注册代码** 即可完成隐藏波次 3 秒前预警与幂等防重入挂载：

```java
// 第 1 行：绑定当前房间 Netty EventLoop 与服务端单调时钟创建 L021 预警调度器（可提升为 StageWaveRuntime 字段复用）
var l021Warning = new org.jfzr.expansion.l021.HiddenWaveWarningScheduler(bound.owner().channel().eventLoop());
// 第 2 行：按 (roomInstanceId=bound.run(), sectorEpoch=bound.entry(), waveSlotKey=key.group()+":"+key.info()) 调度提前 3 秒预警与 0x6D54 放行
l021Warning.scheduleHiddenWave(new org.jfzr.expansion.l021.HiddenWaveWarningScheduler.WaveSlotKey(bound.run(), bound.entry(), key.group() + ":" + key.info()), delay, () -> context.sendPacket(bound.owner(), org.jfzr.expansion.l021.StageDynamicEventPushCodec.encodeNotifyIntrusion(new org.jfzr.expansion.l021.StageDynamicEventPushCodec.IntrusionNotice(key.hashCode()))), () -> attempt(context, bound, key));
```

### 房间销毁 / 切图清理提示

在 `StageWaveRuntime.invalidate()` 中可按需调用 `l021Warning.clearRoom(bound.run())`，即时取消该房间内尚未到期的预警/刷怪句柄并释放幂等槽位。

## 3. 已对齐 S2C 协议清单（`p12_s2c_catalog.tsv`）

| Opcode | 十进制 | 协议名 | 目录行 | 编码入口 |
| --- | --- | --- | --- | --- |
| `0x08F3` | 2291 | `SyncMonsterWaveInfo` | L817 | `StageDynamicEventPushCodec.encodeSyncMonsterWaveInfo` |
| `0x6D54` | 27988 | `CreateNpc` | L845 | `StageDynamicEventPushCodec.encodeCreateNpc` |
| `0x761C` | 30236 | `PopStageSchedule` | L849 | `StageDynamicEventPushCodec.encodePopStageSchedule` |
| `0x7EAE` | 32430 | `SetPopStageInfos` | L852 | `StageDynamicEventPushCodec.encodeSetPopStageInfos` |
| `0xD66C` | 54892 | `SummonNpcByItem` | L864 | `StageDynamicEventPushCodec.encodeSummonNpcByItem` |
| `0x1DFB` | 7675 | `NotifyIntrusion` | L269 | `StageDynamicEventPushCodec.encodeNotifyIntrusion` |
