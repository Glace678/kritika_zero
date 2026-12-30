# L011 多槽灵魂装备页、套装共鸣与权威属性战力增量引擎 — 次日接线说明

## 1. 模块定位与零冲突边界

本扩展模块全部隔离于 `org.jfzr.expansion.l011` 包内，当前版本未修改任何既有共享 `.java` 文件：

- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulEquipSetStore.java`：多槽灵魂装备页（`l011_soul_equip_slot` / `l011_soul_active_page` / `l011_soul_options`）、三道唯一性防刷战力守卫、`p9_souls.equipped` 同步及 `p3_status_revision` 触发器。
- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulBonusCache.java`：以 `(owner, activePage, soulRowVersionHash)` 为版本指纹的线程安全缓存与精准失效器。
- `server-source/src/main/java/org/jfzr/expansion/l011/L011SoulPassiveBonusEngine.java`：只读属性与 2/4/6 件套装共鸣汇总提供者，支持特性开关秒级关闭。

## 2. 次日 2 行接线注册（`PlayerStatusCalculator`）

在 `server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java` 的 `applyCharacterBonuses(...)`（约第 340–343 行，`CollectionPassiveService.bonuses(...)` 汇总之后）追加以下 **2 行只读注册**：

```java
      org.jfzr.expansion.l011.L011SoulPassiveBonusEngine.bonuses(
              db, equipmentSnapshot.characterId())
          .forEach((soulStatKey, v) -> extra.merge(soulStatKey, v, Double::sum));
```

接入后的完整权威链路：

1. `L011SoulEquipSetStore` 执行穿戴、卸下、切页、强化或鉴定词条变更时，在同一 `WriteTxn` 内同步更新 `p9_souls.equipped` 并递增 `p3_status_revision`。
2. 事务提交后立即调用 `L011SoulBonusCache.invalidateForCharacter(db, owner)`，同时失效 L011 灵魂缓存与账号级 `CollectionPassiveService` 缓存。
3. `PlayerStatusCalculator.calculate(...)` 因 `Phase3Gear.revision(db, characterId)` 修订号递增自动失效旧快照并重算面板属性（合并 L011 灵魂属性与套装共鸣）。
4. `StageCombatPowerCalculator.calculateAuthoritative(...)` 与 `TownCombatPowerSync` / `ActorEquipmentStatusSync` 自动以新面板属性计算并下发零误差战力。

## 3. 既有灵魂写路径联动（可选扩展）

若在 `Phase9WireSoulInventory` 的 `0x0BA8`（强化）、`0x4C4B`（穿戴）、`0x9D6A`（卸下）、`0x24FC`（合成）提交后需要触发额外即时失效，可在事务提交后追加 1 行调用：

```java
org.jfzr.expansion.l011.L011SoulBonusCache.invalidateForCharacter(db, owner);
```

注：即使遗漏显式失效调用，`L011SoulBonusCache` 仍会在每次读取时通过 `soulRowVersionHash`（覆盖 `activePage`、`l011_soul_equip_slot`、`p9_souls` 行字段与 `l011_soul_options`）实时检测版本漂移并自动重算，确保零脏读。

## 4. 启动建表与秒级回滚

- **幂等建表**：服务端启动阶段（事务外）调用 `L011SoulEquipSetStore.ensureSchema(db)`，幂等创建 `l011_soul_equip_slot`、`l011_soul_active_page`、`l011_soul_options` 与 `p3_status_revision` 触发器。
- **秒级特性开关回滚**：
  - 启动参数关闭：`-Djfzr.l011.soul.enabled=false`
  - 运行期动态关闭：`L011SoulPassiveBonusEngine.setEnabled(false)`（立即返回空属性映射，不影响既有 `p9_souls` 数据与登录/战斗链路）。

## 5. 验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l011-test \
  server-source/src/test/java/org/jfzr/expansion/L011SoulEquipResonanceAndCombatPowerTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l011-test:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L011SoulEquipResonanceAndCombatPowerTest
```
