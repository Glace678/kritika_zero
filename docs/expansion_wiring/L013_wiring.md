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
