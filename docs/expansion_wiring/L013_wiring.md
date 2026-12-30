# L013 纹章阶梯进阶与被动精算次日接线清单

本模块位于独立无冲突扩展包 `org.jfzr.expansion.l013`，次日合入主干时仅需在两处共享入口完成以下 2 行标准注册：

## 1. 总路由与状态同步白名单接入（`Phase9GameplayRouter.java`）

1. 在 `Phase9GameplayRouter.handle(...)` 派发前拦截 `0x2267` / `0xAA10` / `0x70E6` 并委托给 L013 原子处理器：
   ```java
   if (org.jfzr.expansion.l013.L013CrestAdvancementHandler.handleOnline(ctx, clientSession, inputPacket)) { return true; }
   ```
2. 在 `Phase9GameplayRouter.STATUS_SYNC_OPCODES` 白名单中补入纹章进阶协议号（`0x2267, 0xAA10, 0x70E6`），确保状态同步通道与在线回推一致。

## 2. 被动属性汇总与面板精算接入（`CollectionPassiveService.java`）

在 `CollectionPassiveService.bonuses(Database db, String resourceRoot, long characterId)` 返回前合并 L013 纹章强化/成长阶梯被动（非递归调用）：
```java
return org.jfzr.expansion.l013.L013CrestPassiveAggregator.mergeInto(db, characterId, CollectionPassiveCache.resolveBonuses(db, resourceRoot, characterId));
```

## 3. 启动建表与触发器安装（可选，Handler 首次写事务亦会幂等建表）

在 `Phase9Endgame.install(Database db)` 末尾追加：
```java
org.jfzr.expansion.l013.L013CrestAdvancementHandler.install(db);
```
