# L012 卡牌被动缓存失效、状态同步与 0x4FBB 道具守卫接线清单

## 1. 模块清单与隔离范围

本批次新增模块全部位于独立包 `org.jfzr.expansion.l012`，**未修改** `Phase9GameplayRouter.java`、`Phase9WireCardCollection.java`、`Phase9Expansion.java` 或任何存量共享文件，对灵魂石（L011）与纹章/道具图鉴（L013）零影响。

| 文件路径 | 职责 |
| :--- | :--- |
| `server-source/src/main/java/org/jfzr/expansion/l012/L012CardSyncAndCacheHook.java` | 定义权威卡牌状态同步操作码集合 `L012_CARD_STATUS_SYNC_OPCODES`，并在事务提交成功后统一执行账号级被动属性缓存失效与角色状态同步推送（空安全回调）。 |
| `server-source/src/main/java/org/jfzr/expansion/l012/L012UseCardItemHandler.java` | 补齐 `0x4FBB (UseCardItem)` 的背包道具 `expire_time` 过期守卫与 `ItemInfo.UsableInfo_Params_key -> RandomCardInfo.Id` 只读映射（仅在 `item_id` 显式存在于 `RandomCardInfo` 白名单时回退），原子扣耗发卡并在提交后触发 `L012CardSyncAndCacheHook`。 |
| `server-source/src/test/java/org/jfzr/expansion/L012SyncAndUseCardItemTest.java` | 覆盖 `INV-08` 操作码集合完整性、卡牌升星/定卡后 `CollectionPassiveService` 缓存失效与空安全回调、以及 `0x4FBB` 过期拒单/永久道具放行/`ItemInfo` 参数映射与白名单回退。 |

## 2. 集成接线说明（合入主路由时执行）

### 2.1 状态同步操作码并入（修复 INV-08）

在 `Phase9GameplayRouter.STATUS_SYNC_OPCODES` 或 `Phase9GameplayRouter.publishStatusIfNeeded(...)` 中并入 `L012CardSyncAndCacheHook.L012_CARD_STATUS_SYNC_OPCODES`：

```java
// 权威卡牌状态同步操作码集合（共 8 项）：
// 0x544F (CardLevelUp), 0x9510 (DisassembleCard), 0xF3B8 (DisassembleAllCard),
// 0x1CDC (DecisionAllCard), 0x9077 (DecisionCard), 0x135B (MakeRandomCard),
// 0x7151 (MakeCard), 0x4FBB (UseCardItem)
boolean needsSync =
    STATUS_SYNC_OPCODES.contains(opcode)
        || L012CardSyncAndCacheHook.requiresStatusSync(opcode);
```

- 仅当 `outcome.succeeded() == true` 时触发 `ActorEquipmentStatusSync.publish(ctx, session)`，失败/拒单路径严禁误推 `0x221A`。

### 2.2 在线卡牌写路径后置被动缓存失效

在 `Phase9WireCardCollection` 及主路由完成卡牌写事务提交（`tx.commit()`）后，统一调用：

```java
L012CardSyncAndCacheHook.afterCommit(accountId, opcode, succeeded, ctx, session);
```

- 若离线测试环境未注入 `CollectionPassiveService` 或会话上下文，可通过 `L012CardSyncAndCacheHook.of(null, null)` 注入空安全回调（no-op），避免 `NullPointerException`。

### 2.3 `0x4FBB (UseCardItem)` 路由挂载

在主路由处理 `0x4FBB` 时，将原 `Phase9WireCardCollection.cards(...)` 中直接 `ctx.take(..., "Card_*") -> mint(...)` 的分支替换为：

```java
L012UseCardItemHandler.defaultHandler()
    .useCardItem(db, accountId, characterId, request.i(0), request.i(1), ctx, session);
```

执行顺序不变量：
1. 开启 `BEGIN IMMEDIATE` 写事务；
2. 唯一查询 `character_inventory` 目标槽位并校验 `expire_time`（`NULL`/空字符串永久道具放行，`expire_time <= nowUtc` 立即原子拒单，不消耗、不发卡）；
3. 只读查询 `ItemInfo.UsableInfo_Params_key` 映射至合法 `RandomCardInfo.Id`（无法映射时仅在 `item_id` 显式存在于 `RandomCardInfo` 白名单时回退，否则原子拒单）；
4. 原子扣减背包堆叠并入库 `account_login_card`，提交事务；
5. 提交成功后调用 `L012CardSyncAndCacheHook.onCardWriteCommitted(...)` 失效被动缓存并推送状态同步帧。

## 3. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l012_tc \
  server-source/src/test/java/org/jfzr/expansion/L012SyncAndUseCardItemTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l012_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L012SyncAndUseCardItemTest
```
