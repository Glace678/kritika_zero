# L013 图鉴装备登记 (`0xE990`) 次日总路由接线清单

## 1. 模块位置（零冲突独立包）

- `server-source/src/main/java/org/jfzr/expansion/l013/L013ItemCollectionRegisterHandler.java`
- `server-source/src/main/java/org/jfzr/expansion/l013/L013ItemEligibilityValidator.java`
- `server-source/src/main/java/org/jfzr/expansion/l013/L013CollectionMetadata.java`
- `server-source/src/test/java/org/jfzr/expansion/L013ItemCollectionRegisterTest.java`

## 2. 次日挂载到总路由的 2 行注册代码

目标文件：`server-source/src/main/java/org/jfzr/feature/Phase9GameplayRouter.java`  
挂载位置：`Phase9GameplayRouter.handle(GameContext, Session, Packet, SqliteWriteBatchEngine, Clock)` 中 `if (!WearSync.selected(ctx, clientSession))` 校验之后、`dispatchOutcome(...)` 调用之前：

```java
if (inputPacket.opcode() == org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler.OPCODE_REQUEST)
  return org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler.tryHandle(ctx, clientSession, inputPacket);
```

> 说明：
> - 上述 2 行代码将 `0xE990`（`RegisterItemCollection`）直接委派给 `L013ItemCollectionRegisterHandler.tryHandle(...)`，完整保留 `(collectionId, category, tab, slot)` 参数，在单事务 `WriteTxn` 内完成精准槽位核验、锁定/强化门槛检查、原子扣减与双分录账本写入、`p4_account_collection` 落盘、里程碑推进与 `p3_status_revision` 递增，提交后显式触发 `CollectionPassiveService.invalidateAccount(accountId)` 并通过 `ActorEquipmentStatusSync.publish(ctx, session)` 即时刷新面板。
> - 如需在 `FeatureCommandRouter.bindFeatures(...)` 单独注册 `0xE990` 亦可直接替换为上述 `tryHandle` 委派，保持 `0x39E2` 回包格式与 `0x221A` 面板回推完全兼容。

## 3. 接线后验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

并运行以下回归：
- `org.jfzr.expansion.L013ItemCollectionRegisterTest`
- `org.jfzr.feature.Phase9CollectionEligibilityRegression`（64 断言）
- `LoopG07CollectionSoulRegression`（186 断言）
