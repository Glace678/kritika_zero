# L016 位置事件引擎次日一键挂载与回滚清单

## 1. 模块概述
- **扩展包位置**：`server-source/src/main/java/org/jfzr/expansion/l016/`
  - `L016LocationEventSpec.java`：不可变位置事件模型（多区域、多人、非零怪物计数、刷怪、Buff）。
  - `L016LocationEventCodec.java`：`0xD67A`（`54906`）严格解码与 `0x7BCD`（`31693`，`Result|i32;EventId|wstring`）编码。
  - `L016LenientEventCatalog.java`：禁用 DTD/外部实体（XXE 防护）的宽容版 Stage XML / SQLite 只读解析器，兼容回退 `StageInfoDao.catalog()`。
  - `L016LocationFairPlayGuard.java`：服务端权威位置/扇区/拓扑/存活怪校验、红队跨区盲发与百次重放 `FairPlayReportBridge.checkProtocolMessage` 上报、跨会话 `(dungeonRunId, stageId, sectorId, eventId)` CAS 原子幂等锁与多人站位聚合。
  - `L016LocationEventDispatcher.java`：统一公开静态调度入口 `L016LocationEventDispatcher.handle(GameContext, Session, Packet)`。
- **零冲突写锁说明**：当前分支仅新增上述独立包、自动化测试与本文档，未修改任何存量共享 `.java` 文件，无数据库 schema 变更。

## 2. 次日解除并发写锁后的精确 2 行接线
目标文件：`server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java`

1. **第 1 行（导入区域新增）**：
```java
import org.jfzr.expansion.l016.L016LocationEventDispatcher;
```

2. **第 2 行（替换 `bindProgression` 中原 L66 的 `quest.place` 注册）**：
```java
    index.game("quest.place", (h, s, p) -> L016LocationEventDispatcher.handle(h.ctx, s, p), OP_LOCATION_CONDITION);
```

> 可选启动期预加载（推荐在非热路径初始化阶段调用一次，避免 EventLoop 磁盘扫描）：
> `L016LocationEventDispatcher.preloadCatalog(Path.of(config.effectiveResourceRoot()));`

## 3. 一键回滚步骤
若上线观察期需要立即恢复原日志空壳行为：
1. 将 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java:L66` 恢复为：
```java
    index.game("quest.place", FeatureCommandRouter::onLocationConditionAchieve, OP_LOCATION_CONDITION);
```
2. 移除 `FeatureCommandRouter.java` 顶部的 `import org.jfzr.expansion.l016.L016LocationEventDispatcher;`。
3. 重新构建 `server-source/build.py` 并重启服务即可；本模块无任何持久化表结构变更，零回滚残留。

## 4. 外部资源挂载与预发布复测清单
由于主仓不含正式版外部 `Resource/`（568 份正式版 Stage XML）与 `data/jfzr.db`，次日合入上述 2 行接线后需在挂载正式资源的预发布环境补跑以下验证：
1. **全量 Stage XML 宽容解析覆盖率**：调用 `L016LenientEventCatalog.loadFromResourceRoot(resourceRoot)` 确认 568 份正式版 Stage XML 零未捕获异常，统计多人/带怪/Buff 位置事件解析总数。
2. **协议与路由回归**：运行 `ZenithDispatchRegression` 与 `StageWaveRegression`，确认既有单人移动驱动路径（`StageWaveRuntime.serverLanding` / `onValidatedPosition`）与 `emittedLocations` 幂等保护未被破坏。
3. **实机客户端抓包验证**：实机触发副本位置彩蛋，抓包核对上行 `0xD67A` → 下行 `0x7BCD`（`Result=0`, `EventId` 匹配）客户端确认弹窗/效果正常；验证跨区盲发与重放脚本均收到非零拒绝码并写入 `FairPlayRiskRegistry`。
