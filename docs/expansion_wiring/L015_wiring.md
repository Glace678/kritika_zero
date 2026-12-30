# L015 独立衣柜到期时间聚合器与缓存失效包装器挂载清单

## 1. 背景与目标

`StatusItemProjection.earliestEquippedExpiryMs` 当前仅联查 `character_equipment JOIN character_inventory`，遗漏了 `p3_worn`（属性时装 `tab=1` 与宠物 `tab=3`），导致仅穿戴限时属性时装或宠物时 `PlayerStatusCalculator` 缓存的 `expiresAtEpochMs` 为 `Long.MAX_VALUE`，在线到期后不会自动失效重算。

本扩展包在零修改存量共享文件的前提下提供只读聚合器与缓存失效合并包装器，集成日只需挂载 2 行代码即可生效。

## 2. 独立扩展包组件清单

- `server-source/src/main/java/org/jfzr/expansion/l015/L015WardrobeExpiryDeadlineProvider.java`
  - 入口：`public static long earliestWornBonusExpiryMs(Database db, long characterId) throws SQLException`
  - 职责：只读聚合 `p3_worn(tab IN (1, 3)) JOIN character_inventory(equipped=1)` 的最小未过期 `expire_time` 毫秒戳；表/列缺失或无未过期限时记录时返回 `Long.MAX_VALUE`。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015StatusCacheExpiryGuard.java`
  - 入口：`public static long mergeExpiryEpochMs(Database db, long characterId, long legacyExpiryEpochMs) throws SQLException`
  - 职责：将存量 `nextExpiryEpochMs` 与 `earliestWornBonusExpiryMs` 取 `Math.min`，并支持对已过期临界实例的守护重算。
- `server-source/src/test/java/org/jfzr/expansion/L015WardrobeExpiryCacheTest.java`
  - 独立临时 SQLite 回归测试，覆盖 `tab=1`、`tab=3`、`tab=2` 隔离、永久时装、多来源取最小值、缺表/缺列回退与过期穿透重算。

## 3. 目标挂载位点（2 行注册代码）

### 推荐主挂载点：`StatusItemProjection.nextExpiryEpochMs`

- 目标文件：`server-source/src/main/java/org/jfzr/game/StatusItemProjection.java`
- 目标方法：`static long nextExpiryEpochMs(Database db, long characterId, Phase3Gear.Revision rev, List<TitleSelection.SelectedDetail> titles) throws Exception`
- 目标行号：`L113`（原 `return earliest;` 处）
- 挂载代码（2 行替换 `return earliest;`）：

```java
    return org.jfzr.expansion.l015.L015StatusCacheExpiryGuard.mergeExpiryEpochMs(
        db, characterId, earliest);
```

- 生效范围：所有调用 `StatusItemProjection.nextExpiryEpochMs(...)` 的入口（包括 `PlayerStatusCalculator.java:L133-L135`）自动将 `p3_worn(tab IN (1, 3))` 最早到期时间戳纳入缓存有效期最小值计算。

### 备选调用侧挂载点：`PlayerStatusCalculator.calculate`

若希望仅在 `PlayerStatusCalculator` 缓存写入处挂载，可在 `server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java` 的 `L133-L135` 处紧随 `StatusItemProjection.nextExpiryEpochMs(...)` 后追加 2 行：

```java
        expiresAt = org.jfzr.expansion.l015.L015StatusCacheExpiryGuard.mergeExpiryEpochMs(
            db, equipmentSnapshot.characterId(), expiresAt);
```

> 注意：主挂载点与备选挂载点二选一即可，推荐主挂载点以避免重复查询。

## 4. 入参签名与契约不变量

- `mergeExpiryEpochMs(Database db, long characterId, long legacyExpiryEpochMs) throws SQLException`
  - `db`：当前只读/业务 `Database` 实例（非空）。
  - `characterId`：目标角色 ID（`<= 0` 时返回 `legacyExpiryEpochMs` 与 `Long.MAX_VALUE` 的最小值，即不缩短有效期）。
  - `legacyExpiryEpochMs`：存量 `StatusItemProjection.nextExpiryEpochMs` 计算出的普通装备、称号、VIP 最早到期毫秒戳。
  - 返回值：`Math.min(legacyExpiryEpochMs, earliestWornBonusExpiryMs(db, characterId))`。
- 契约约束：
  - 纯只读查询，不触发 `p3_worn` 自动卸装写库，不引入写事务与锁竞争。
  - 仅聚合 `tab IN (1, 3)`，视觉栏 `tab=2` 与永久时装（`NULL`/空串/纯空白 `expire_time`）不缩短缓存有效期。
  - SQL 时间转换公式与空白裁剪语义与 `StatusItemProjection.java:L123-L127` 及 `WardrobeStatusBonuses.java:L173-L174` 保持一致。

## 5. 回滚方式

1. 将上述 2 行挂载调用还原为原 `return earliest;`（若采用备选挂载点则删除追加的 2 行 `expiresAt = ...`）。
2. 无任何数据库 Schema 变更、触发器变更或持久化数据写入，回滚后立即 100% 恢复存量行为。
