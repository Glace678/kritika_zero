# L013 纹章双层归属与版本戳 CAS 缓存接线清单

## 1. 模块清单（仅新建于隔离路径）

| 文件路径 | 职责 | 依赖关系 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013CrestOwnershipResolver.java` | 只读联合校验 `p4_account_collection(account_id,'CREST',crest)` 账号级解锁权威源与角色独享 `p9_traits` 进阶读取 | 仅只读 SQLite (`game_character` / `p4_account_collection` / `p9_traits`) |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013CrestProgressionService.java` | 基于账号解锁门禁执行角色独享 `0x2267`（强化）、`0xAA10`（成长）与 `0x70E6`（重置成长）并递增角色层版本戳 | 依赖 `L013CrestOwnershipResolver`、`L013ScopedPassiveCache` |
| `server-source/src/main/java/org/jfzr/expansion/l013/L013ScopedPassiveCache.java` | 账号共享图鉴层 `(dbFile, resourceRoot, accountId, accountEpoch)` + 角色独享纹章层 `(dbFile, resourceRoot, accountId, characterId, charEpoch)` 双层缓存与原子 `compute` CAS | 只读委派 `CollectionPassiveService.bonuses(...)` 与 `CollectionPassiveService.invalidateAccount(...)` |
| `server-source/src/test/java/org/jfzr/expansion/L013CrestOwnershipTest.java` | 验证角色 101 登记后同账号小号 102 执行 `0x2267`/`0xAA10`/`0x70E6`、跨账号拒绝与旧库降级 | 独立隔离 SQLite 夹具 |
| `server-source/src/test/java/org/jfzr/expansion/L013PassiveCacheIsolationTest.java` | 16 线程交错读写/切角/版本失效压测、陈旧快照 CAS 拒绝验证、服务端重启重算零偏差校验 | 独立隔离 SQLite + 临时 XML 目录 |

> **文件锁合规说明**：本批次严格遵守 200 路全并发零冲突文件锁，未改动任何存量共享 `.java` 文件（含 `Phase9WireEquipmentCollections.java`、`CollectionPassiveCache.java`、`CrestRegistration.java`、`PlayerStatusCalculator.java`、`Session.java`、`Phase9GameplayRouter.java` 等）。

---

## 2. 次日挂载入口（Wiring Hooks）

### 入口 A：纹章强化/成长/重置拥有权门禁替换
- **目标文件**：`server-source/src/main/java/org/jfzr/feature/Phase9WireEquipmentCollections.java`
- **精确位置**：`crest(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)` 第 `153–171` 行
- **现状问题**：当前使用 `SELECT v FROM p9_traits WHERE owner=? AND k=?`（单角色校验），导致同账号小号对已登记在 `p4_account_collection` 的纹章被拒绝（`P03 altStatus=1`）。
- **挂载动作**：
  1. 将第 `155–157` 行的单角色 `p9_traits` 存在性校验替换为：
     ```java
     L013CrestOwnershipResolver.OwnershipDecision decision =
         L013CrestOwnershipResolver.requireUnlocked(connection, ctx.owner, item);
     ```
  2. 保留第 `158–171` 行向当前角色 `ctx.owner` 写入 `enhance:<item>` / `growth:<item>` 或删除 `growth:<item>` 的角色独享语义。
  3. 事务提交后（建议在 `Phase9GameplayRouter.java` 第 `124–129` 行提交确认分支）：
     - `0x5B01` 成功后调用 `L013ScopedPassiveCache.shared().onCollectionChanged(accountId)`；
     - `0x2267` / `0xAA10` / `0x70E6` 成功后调用 `L013ScopedPassiveCache.shared().onCharacterCrestChanged(accountId, characterId)`。

### 入口 B：角色面板属性汇总接入双层缓存
- **目标文件**：`server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java`
- **精确位置**：`applyCharacterBonuses(...)` 第 `340–342` 行
- **挂载动作**：
  - 将：
    ```java
    org.jfzr.feature.CollectionPassiveService.bonuses(
            db, resourceRoot, equipmentSnapshot.characterId())
        .forEach((calculateKey4, v) -> extra.merge(calculateKey4, v, Double::sum));
    ```
  - 替换为：
    ```java
    org.jfzr.expansion.l013.L013ScopedPassiveCache.shared()
        .resolveMergedBonuses(db, resourceRoot, equipmentSnapshot.characterId())
        .forEach((calculateKey4, v) -> extra.merge(calculateKey4, v, Double::sum));
    ```
  - 说明：`L013ScopedPassiveCache` 内部只读委派 `CollectionPassiveService.bonuses(...)` 作为账号共享图鉴层，并叠加当前角色独享纹章层，通过纯函数 `mergeLayers` 杜绝重复累加。

### 入口 C：切角色登录时递增角色层版本戳
- **目标文件**：`server-source/src/main/java/org/jfzr/session/Session.java`
- **精确位置**：`selectCharacter(CharacterDao.Character role)`（第 `320` 行）及 `characterId(int inputCharacterId)`（第 `383` 行）
- **挂载动作**：
  - 在角色 ID 切换前记录 `long previousCharacterId = this.characterId;`；切换生效后若 `accountId > 0`，调用：
    ```java
    org.jfzr.expansion.l013.L013ScopedPassiveCache.shared()
        .onCharacterSwitch(accountId, previousCharacterId, nextCharacterId);
    ```

### 入口 D：图鉴与卡组写入后的账号层版本戳同步
- **目标文件**：
  - `server-source/src/main/java/org/jfzr/feature/EquipmentCollectionSupport.java`（第 `92` 行 `CollectionPassiveService.invalidateAccount(accountId)` 旁）
  - `server-source/src/main/java/org/jfzr/feature/CardDeckSupport.java`（第 `182`、`201` 行 `CollectionPassiveService.invalidateAccount(accountId)` 旁）
- **挂载动作**：
  - 在对应 `CollectionPassiveService.invalidateAccount(accountId)` 处同步调用：
    ```java
    org.jfzr.expansion.l013.L013ScopedPassiveCache.shared().onCollectionChanged(accountId);
    ```

---

## 3. 验证与回滚

- **编译服务端**：
  ```bash
  JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
  ```
- **运行 L013 专项测试**：
  ```bash
  javac --release 21 -encoding UTF-8 \
    -sourcepath server-source/src/test/java \
    -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
    -d /tmp/l013-tc \
    server-source/src/test/java/org/jfzr/expansion/L013CrestOwnershipTest.java \
    server-source/src/test/java/org/jfzr/expansion/L013PassiveCacheIsolationTest.java

  LC_ALL=C.UTF-8 java -Xmx512m \
    -cp "/tmp/l013-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
    org.jfzr.expansion.L013CrestOwnershipTest

  LC_ALL=C.UTF-8 java -Xmx512m \
    -cp "/tmp/l013-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
    org.jfzr.expansion.L013PassiveCacheIsolationTest
  ```
- **回滚方案**：移除上述 4 处次日挂载调用或直接 `git revert` 本提交即可完全回退，不涉及数据库表结构变更。

---

<!-- Merged from PR #976 -->

# L013 接线清单（0x12A6 收藏风控 & 0x9FB5 / 0xA78D 登录同步）

本清单声明 `org.jfzr.expansion.l013` 独立包在次日合入共享路由与登录同步管线时的最小 2 行注册点，本次提交不修改任何存量共享 `.java` 文件。

## 1. 模块清单

- `server-source/src/main/java/org/jfzr/expansion/l013/L013BookmarkGuardHandler.java`
  - 负责 `0x12A6` (`MarkingItemCollection`) 静态目录校验、跨分类前缀隔离（`CATEGORY:id`）、单账号上限封顶（默认 `50` 条）、滑动窗口频控（默认 `30 req / 1000ms`）与取消标记幂等释放名额。
- `server-source/src/main/java/org/jfzr/expansion/l013/L013SyncItemCollectionCodec.java`
  - 依据 `opcodes.csv:994` 与 `p12_s2c_catalog.tsv:227` (`40885`, `ItemCollectionList|map|46418|52878`) 编码/解码 `0x9FB5` (`SyncItemCollectionInfo`)；**已与 `L020TitleCollectionCodec.encodeSyncItemCollectionInfo` 统一为 `map<wstring,u32>` 逐字节兼容线格式**（key 为图鉴存储键，value 为状态位掩码 `bit0=registered`、`bit1=bookmarked`，移除未经原生导出的 5 字段 `Apple::ItemCollectionInfo` 伪造结构体），保留确定性排序与单包 `32768B` 自动分片 (`encodeChunked` / `buildPackets`)。
- `server-source/src/main/java/org/jfzr/expansion/l013/L013PartialCrestSnapshotBuilder.java`
  - 依据 `native_structured_schema.xml:49`（`Apple::CrestInfo` writer `007e4220` 标注为 `unsupported`）与 `p12_s2c_catalog.tsv:23` (`42893`, `CrestInfos|map|58990|52878`, `PetStorageInfos|array|33899|14652`) 构建 `0xA78D` (`PartialListPlayersCrestInfos`) 快照。
  - **原生安全门控**：引入系统属性 `jfzr.l013.crestSnapshot.allowUncertifiedNativeStruct`（**默认 `false`**）。默认模式下仅编码 `AccountId`/`PlayerId` 与空 `CrestInfos` map（与 `RolePartialNativeCodec` 逐字节对齐，严禁向真实原生客户端发送未认证 `Apple::CrestInfo` 结构体）；显式开启门控后可通过 `encodeChunked(Snapshot, maxBodyBytes)`（默认上限 `32768`）将 600+ 条纹章自动拆分为多帧合法 `0xA78D` 包，单条超限时安全跳过并记录日志，不抛出未捕获 `IllegalArgumentException`。

## 2. 次日 2 行挂载点

### 2.1 `0x12A6` 路由挂载（`Phase9GameplayRouter.java`）

在 `Phase9GameplayRouter.java` 的 `case 0x12A6:` 分支（约 L279-292），将原 `game.bookmark(...)` 替换为 2 行调用：

```java
// 1) 类级静态实例（支持通过构造参数覆写上限与频控窗口）
private static final org.jfzr.expansion.l013.L013BookmarkGuardHandler L013_BOOKMARK_GUARD =
    new org.jfzr.expansion.l013.L013BookmarkGuardHandler();

// 2) case 0x12A6: 分支直接委托处理并返回 0x16D2 回复包
case 0x12A6:
  return L013_BOOKMARK_GUARD.handlePacket(
      game.db, accountId, game.root, NativeRequestEnvelope.payload(inputPacket, 0, 4200));
```

### 2.2 登录/切角同步管线挂载（`RoleBusinessFrames.java` & 登录下发处）

1. **`0xA78D` (`42893`) 原生安全快照与分片下发** — 在 `RoleBusinessFrames.byOpcode(Snapshot, int)`（约 L113-133）默认输出与 `RolePartialNativeCodec` 对齐的安全空 `CrestInfos`；若未来完成 `0x007e4220` 原生逆向认证并显式开启 `-Djfzr.l013.crestSnapshot.allowUncertifiedNativeStruct=true`，应调用 `buildPackets` 按 `32768B` 分片下发：

```java
} else if (byOpcodeIndex == org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.OPCODE) {
  return org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.buildPacket(
      this.ctx.database(), inputSnapshot.character.accountId(), inputSnapshot.character.id(),
      inputSnapshot.account, inputSnapshot.character.name());
```

2. **`0x9FB5` (`40885`) 登录/切角全量同步推送（与 L020 统一线格式）** — 在角色进入世界 / 切角完成后的登录同步下发点（如 `SessionGatewayRouter` 角色快照下发后）追加 2 行：

```java
for (Packet syncFrame : org.jfzr.expansion.l013.L013SyncItemCollectionCodec.buildPackets(
    this.ctx.database(), clientSession.accountId(),
    org.jfzr.expansion.l013.L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES)) {
  this.ctx.sendPacket(clientSession, syncFrame);
}
```

## 3. 回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d server-source/build/test-classes \
  server-source/src/test/java/org/jfzr/expansion/L013BookmarkAndSyncTest.java \
  server-source/src/test/java/org/jfzr/expansion/L013WireSafetyTest.java
java -Xmx256m -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L013BookmarkAndSyncTest
java -Xmx256m -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L013WireSafetyTest
```

---

<!-- Merged from PR #982 -->

# L013 Next-Day Routing Wiring Checklist

- `Phase9GameplayRouter.handle` / `Phase9WireEquipmentCollections.crest` (`0xB7E4 MakeCrestItem`) -> delegate to `org.jfzr.expansion.l013.L013CrestMakeHandler.handlePacket(ctx.database(), ctx.config().resourceRoot(), clientSession.characterId(), inputPacket)` and reply `0x2F0B`.
- Post-commit `0xB7E4` success (`status == 0`) -> push updated `character_inventory` slot packet (`60812 SetItem`) for consumed material slots and granted `CONSUME_TAB` crest slot so client can immediately invoke `0x5B01 UseCrestItem`.

---

<!-- Merged from PR #1005 -->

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

---

<!-- Merged from PR #1015 -->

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
