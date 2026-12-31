# L013 图鉴与纹章扩展统一接线清单（零冲突单版）

> **基线对齐**：本清单已按基线 `Glace678/kritika_zero@c76e293b7` 逐行核对全部共享文件行号、方法签名与作用域。
> **文件锁合规说明**：`org.jfzr.expansion.l013` 扩展包及本清单不修改任何存量共享 `.java` 文件；所有受检异常转换、`accountId` 解析与协议分发均收口于统一门面 `L013ExpansionFacade`，次日合入主干时各共享入口仅需极简 2 行调用即可一次性编译通过。

---

## 1. 模块总览（`org.jfzr.expansion.l013`）

| 文件路径 | 职责 | 协议 / 依赖 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013ExpansionFacade.java` | **统一接线门面**：无受检异常构建 `0xA78D`/`0x9FB5`、自动解析 `accountId` 与统一路由 `0x12A6`/`0xE990`/`0x2267`/`0xAA10`/`0x70E6`/`0xB7E4` | 委派包内全部 Handler 与 Codec，对外不声明 `throws SQLException` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013BookmarkGuardHandler.java` | `0x12A6` (`MarkingItemCollection`) 目录校验、分类前缀隔离、单账号 50 条上限与滑动窗口频控 | `0x12A6` → `0x16D2`，读写 `p9_book` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013ItemCollectionRegisterHandler.java` | `0xE990` (`RegisterItemCollection`) 单事务精准槽位核验、锁定/强化门槛检查、原子扣减与双分录账本落盘、里程碑推进与面板推送 | `0xE990` → `0x39E2` + `0x221A`，依赖 `L013ItemEligibilityValidator`、`L013CollectionMetadata` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013CrestAdvancementHandler.java` | 账号级串行锁 + 单事务处理 `0x2267`（强化）、`0xAA10`（成长）、`0x70E6`（付费重置）并递增 `p3_status_revision` | `0x2267`/`0xAA10`/`0x70E6`，依赖 `L013CrestStore`、`L013CrestCurveTable`、`L013StatusRevisionHook` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013CrestMakeHandler.java` | `0xB7E4` (`MakeCrestItem`) 配方解析、单事务扣材并原子发奖至 `character_inventory` (`CONSUME_TAB`) | `0xB7E4` → `0x2F0B`，依赖 `L013CrestRecipeResolver` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013SyncItemCollectionCodec.java` | `0x9FB5` (`SyncItemCollectionInfo`) 合并 `p4_account_collection` 与 `p9_book` 并按单包上限（默认 32768B）分片编码 | `0x9FB5` (40885) 只读编码/解码 |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013PartialCrestSnapshotBuilder.java` | `0xA78D` (`PartialListPlayersCrestInfos`) 只读 `p4_account_collection` 与 `p9_traits` 构建非空 `CrestInfos` 快照 | `0xA78D` (42893) 只读编码/解码 |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013CrestOwnershipResolver.java` | 只读联合校验 `p4_account_collection(account_id,'CREST',crest)` 账号级解锁与角色独享 `p9_traits` 进阶 | 供 `L013CrestProgressionService` 与 `L013ScopedPassiveCache` 复用 |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013ScopedPassiveCache.java` | 账号共享图鉴层 + 角色独享纹章层双层被动缓存，原子 `compute` CAS 防止切角串号与旧快照覆盖 | 只读委派 `CollectionPassiveService` 与 `L013PassiveFingerprints` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013CrestPassiveAggregator.java` | 非递归合并纹章强化/成长阶梯被动属性，输出面板属性与战力精算结果 | 供 `CollectionPassiveService` 与面板计算复用 |

---

## 2. 次日精确挂载点（已核对基线 `c76e293b7`）

### 挂载点 1：在线总路由统一接管（`Phase9GameplayRouter.java`）

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/Phase9GameplayRouter.java`
- **精确位置**：`handle(GameContext, Session, Packet, SqliteWriteBatchEngine, Clock)` 中 **`L140`（`settleSessionIfNeeded(ctx, clientSession, game);`）之后、`L144`（`dispatchOutcome(...)`）之前**。
- **硬性安全顺序约束**：
  1. 会话鉴权与开关校验（`L114-L125`）
  2. `WearSync.selected(ctx, clientSession)`（`L127-L129`）
  3. **`isTownOnlyOpcode(inputPacket.opcode()) && !clientSession.villageEntry()` 城镇场景守卫（`L130-L136`，覆盖 `Collection` 系统）**
  4. **`settleSessionIfNeeded(ctx, clientSession, game);` 离线结算（`L140`）**
  5. **必须仅在上述全部守卫与离线结算完成之后**，才插入以下 2 行门面调用（严禁提前到 `L130` 或 `L140` 之前，否则副本/战斗态会绕过城镇守卫与离线结算）：

```java
if (org.jfzr.expansion.l013.L013ExpansionFacade.tryHandleOnline(ctx, clientSession, inputPacket)) {
  return true;
}
```

- **同步补充白名单（`L31-L32`）**：在 `STATUS_SYNC_OPCODES` 集合中补入 `0x2267, 0xAA10, 0x70E6`，使状态同步白名单与 `L013CrestAdvancementHandler` 的在线回推保持一致。
- **说明**：
  - `L013ExpansionFacade.tryHandleOnline` 统一路由 `0x12A6`、`0xE990`、`0x2267`、`0xAA10`、`0x70E6`、`0xB7E4`；非 L013 协议号原样返回 `false`，绝不吞包。
  - `0x12A6` 由门面优先读取 `clientSession.accountId()`，若 `<= 0` 自动按 `clientSession.characterId()` 回退查询 `account_id`，彻底消除原清单在 `original(...)`（`L384-L397`）引用未定义变量 `accountId` 的编译错误。
  - `0x2267` / `0xAA10` / `0x70E6` 统一交由 `L013CrestAdvancementHandler.handleOnline(...)` 接管后，不再进入旧 `Phase9WireEquipmentCollections.crest(...)` 分支；若需保留旧路径兜底，见挂载点 4.5。
  - `0xB7E4` 成功后如需即时刷新背包槽位，可在发奖后追加推送对应 `character_inventory` 槽位变更包（`60812 SetItem`）。

---

### 挂载点 2：`0xA78D` 纹章快照无异常接入（`RoleBusinessFrames.java`）

- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleBusinessFrames.java`
- **精确位置**：`byOpcode(RoleBusinessFrames.Snapshot inputSnapshot, int byOpcodeIndex)`（`L82-L135`）中，`else if (byOpcodeIndex == 3064)` 分支（`L120-L126`）之后、`else` 默认分支（`L127`）之前。
- **挂载代码（2 行，无受检异常）**：

```java
} else if (byOpcodeIndex == org.jfzr.expansion.l013.L013ExpansionFacade.OP_PARTIAL_CREST_SNAPSHOT) {
  return org.jfzr.expansion.l013.L013ExpansionFacade.buildPartialCrestPacketUnchecked(
      this.ctx.database(), inputSnapshot.character.accountId(), inputSnapshot.character.id(),
      inputSnapshot.account, inputSnapshot.character.name());
```

- **说明**：`RoleBusinessFrames.byOpcode` 方法签名未声明 `throws SQLException`；`buildPartialCrestPacketUnchecked` 内部捕获 `SQLException` / 非法参数并记录 `WARN` 日志，优雅降级返回空 `CrestInfos` 的有效 `0xA78D` 帧，绝不中断登录流程。

---

### 挂载点 3：`0x9FB5` 登录 / 切角全量图鉴同步下发

- **目标位置**：角色进入世界 / 切角完成后的登录快照下发点（持有 `this.ctx` 与 `clientSession` 作用域）。
- **挂载代码（无受检异常）**：

```java
for (Packet syncFrame : org.jfzr.expansion.l013.L013ExpansionFacade
    .buildSyncItemCollectionPacketsUnchecked(this.ctx.database(), clientSession.accountId())) {
  this.ctx.sendPacket(clientSession, syncFrame);
}
```

- **说明**：内部自动按 `DEFAULT_MAX_PACKET_BYTES`（32768 字节）分片编码；遇到 `SQLException` 记录 `WARN` 并返回 `List.of()`，不影响登录主流程。

---

### 挂载点 4：被动缓存、切角版本戳与可选兜底点（已校正行号）

#### 4.1 角色面板属性汇总接入双层缓存（`PlayerStatusCalculator.java`）
- **目标文件**：`server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java`
- **精确位置**：`applyCharacterBonuses(...)` **`L344-L346`**
- **挂载动作**：将 `CollectionPassiveService.bonuses(db, resourceRoot, equipmentSnapshot.characterId())` 替换为：

```java
org.jfzr.expansion.l013.L013ScopedPassiveCache.shared()
    .resolveMergedBonuses(db, resourceRoot, equipmentSnapshot.characterId())
    .forEach((calculateKey4, v) -> extra.merge(calculateKey4, v, Double::sum));
```

#### 4.2 切角色时递增角色层版本戳（`Session.java`）
- **目标文件**：`server-source/src/main/java/org/jfzr/session/Session.java`
- **精确位置**：`selectCharacter(CharacterDao.Character role)`（**`L369`**）及 `characterId(int inputCharacterId)`（**`L432`**）
- **挂载动作**：记录切换前 `long previousCharacterId = this.characterId;`；切换生效且 `this.accountId > 0L` 时调用：

```java
org.jfzr.expansion.l013.L013ScopedPassiveCache.shared()
    .onCharacterSwitch(this.accountId, previousCharacterId, this.characterId);
```

#### 4.3 图鉴与卡组写入后的账号层版本戳同步
- **目标文件与精确行号**：
  - `server-source/src/main/java/org/jfzr/feature/EquipmentCollectionSupport.java`（**`L92`**，`CollectionPassiveService.invalidateAccount(accountId);` 旁）
  - `server-source/src/main/java/org/jfzr/feature/CardDeckSupport.java`（**`L183`** 与 **`L202`**，`CollectionPassiveService.invalidateAccount(accountId);` 旁）
- **挂载动作**：在对应位置追加：

```java
org.jfzr.expansion.l013.L013ScopedPassiveCache.shared().onCollectionChanged(accountId);
```

#### 4.4 纹章阶梯被动合并与启动建表（可选）
- **被动汇总**：`server-source/src/main/java/org/jfzr/feature/CollectionPassiveService.java` 的 `bonuses(Database, String, long)`（**`L369-L375`**，替换 `L374` 返回语句）：
  ```java
  return org.jfzr.expansion.l013.L013CrestPassiveAggregator.mergeInto(
      db, characterId, CollectionPassiveCache.resolveBonuses(db, resourceRoot, characterId));
  ```
- **启动建表（可选）**：`server-source/src/main/java/org/jfzr/feature/Phase9Endgame.java` 的 `install(Database)`（**`L147-L175`** 末尾）追加：
  ```java
  org.jfzr.expansion.l013.L013CrestAdvancementHandler.install(db);
  ```

#### 4.5 仅当回退使用旧 `Phase9WireEquipmentCollections.crest` 路径时的单角色校验修复
- **目标文件**：`server-source/src/main/java/org/jfzr/feature/Phase9WireEquipmentCollections.java`
- **精确位置**：`crest(...)` **`L165-L167`**（单角色 `p9_traits` 存在性校验）
- **说明**：采用挂载点 1 后，`0x2267`/`0xAA10`/`0x70E6` 已由 `L013ExpansionFacade.tryHandleOnline` → `L013CrestAdvancementHandler` 统一接管，无需改动此处；若运维临时关闭门面并回退旧路径，可将 `L165-L167` 替换为 `L013CrestOwnershipResolver.requireUnlocked(connection, ctx.owner, item);` 以避免同账号小号被单角色校验误拒。

---

## 3. 回归验证命令

### 3.1 全量编译服务端
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

### 3.2 编译并运行 L013 统一门面与全部专项测试
```bash
mkdir -p /tmp/l013-tc
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l013-tc \
  server-source/src/test/java/org/jfzr/expansion/L013ExpansionFacadeTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013BookmarkAndSyncTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013ItemCollectionRegisterTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013CrestAdvancementTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013CrestOwnershipTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013PassiveCacheIsolationTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013CrestMakeClosureTest.java

CP="/tmp/l013-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
for cls in \
  L013ExpansionFacadeTest \
  L013BookmarkAndSyncTest \
  L013ItemCollectionRegisterTest \
  L013CrestAdvancementTest \
  L013CrestOwnershipTest \
  L013PassiveCacheIsolationTest \
  L013CrestMakeClosureTest; do
  LC_ALL=C.UTF-8 java -Xmx512m -cp "$CP" "org.jfzr.expansion.$cls"
done
```

---

## 4. 回滚方案

1. 移除共享入口中的 2 行门面调用（`Phase9GameplayRouter.java`、`RoleBusinessFrames.java` 及登录同步点）。
2. 如需完全撤回本门面提交，删除 `L013ExpansionFacade.java`、`L013ExpansionFacadeTest.java` 并 `git revert` 本清单文件即可，无数据库结构变更或存量代码副作用。
