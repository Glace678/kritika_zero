# L015 外观投影适配器次日一键挂载清单

## 概述

`org.jfzr.expansion.l015.L015AppearanceProjectionAdapter` 以零冲突方式补齐以下两项外观回放与城镇藏武联动能力：

1. **本人快照无门控回放与城镇藏武联动**：无论 `db.solo().enabled()` 为真或假，均从 `WearPreferences` 读取 `HiddenEquipments` 与 `VisibleAvatar`，并将 `selector=0`（`disable_weapon_invillage`）同步投影至本人动态帧（`15724`）的 `DisableWeaponInVillage` 字段以及扩展帧（`16326`）的 `VisibleAvatar` 字段。
2. **他方视野包 `0x5EEB`（`24299`）补丁化**：解码 `RoleBusinessFrames.otherPlayer(...)` 产出的 `0x5EEB` 数据包，将 `DisableWeaponInVillage` 覆写为目标角色 `selector=0` 的持久化值（`0L`/`1L`），并补齐 `HiddenEquipments`，避免非 solo 模式下置空。

---

## 次日两行挂载接入点

> 以下两处改动均仅在原调用链外侧做一层包装，不改数据库表结构、不改协议编码器。

### 接入点 1：本人快照生成后包装 `enrichSnapshot`

在角色登录、选角、换区/进图或装备显隐同步生成 `RoleBusinessFrames.Snapshot` 之后（例如 `RoleIdentityFrames`、`RoleEquipmentFrames`、`P4FeatureRouter`、`WearSync` 等调用 `roleBusinessFrames.snapshot(...)` 处），将原快照交由适配器包装：

```java
import org.jfzr.expansion.l015.L015AppearanceProjectionAdapter;

// 原调用：
// var snapshot = roleBusinessFrames.snapshot(account, character, villageEntry);
// 挂载后（1 行）：
var snapshot = L015AppearanceProjectionAdapter.enrichSnapshot(
    ctx.database(), roleBusinessFrames.snapshot(account, character, villageEntry));
```

包装后的 `snapshot` 传入 `roleBusinessFrames.listFive(snapshot)`、`byOpcode(snapshot, 15724)` 与 `byOpcode(snapshot, 16326)` 时，会自动携带完整的 `HiddenEquipments`、`DisableWeaponInVillage` 与 `VisibleAvatar`。

### 接入点 2：`TownServiceRouter.sendActualOtherPlayers` 发送 `0x5EEB` 前包装 `patchOtherPlayerPacket`

在 `server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java` 的 `sendActualOtherPlayers`（约 L389-L396）构造并发送 `0x5EEB` 之前，增加一行补丁调用：

```java
import org.jfzr.expansion.l015.L015AppearanceProjectionAdapter;

// 原调用：
// Packet otherPacket = roleBusinessFrames.otherPlayer(
//     roleBusinessFrames.snapshot(
//         currentClientSession.account(), currentCharacter, currentClientSession.villageEntry()),
//     currentScene);
// 挂载后（1 行）：
Packet otherPacket = L015AppearanceProjectionAdapter.patchOtherPlayerPacket(
    game.ctx.database(),
    currentCharacter.id(),
    roleBusinessFrames.otherPlayer(
        roleBusinessFrames.snapshot(
            currentClientSession.account(), currentCharacter, currentClientSession.villageEntry()),
        currentScene));
game.ctx.sendPacket(clientSession, otherPacket);
```

---

## 回滚方案

回滚仅需移除上述 **2 处** 包装调用（还原直接透传 `roleBusinessFrames.snapshot(...)` 与 `roleBusinessFrames.otherPlayer(...)`），无需回滚数据库迁移或清理持久化数据。

## 验收验证

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

编译并运行回归测试 `org.jfzr.expansion.L015AppearanceProjectionTest`，确认全部断言通过。

---

<!-- Merged from PR #932 -->

# L015 次日一键挂载清单 — `L015SafeAppearanceCodec`

> **并发窗口文件锁声明**：当前 200 路全并发开发窗口严禁直接修改 `RoleAppearanceFrames.java`、`RoleWardrobeView.java`、`DyePointCodec.java` 或 `DyePointService.java`。所有安全编解码能力已无状态封装至 `org.jfzr.expansion.l015.L015SafeAppearanceCodec`，待次日统一合流窗口按下方 2 行替换接入即可生效；移除对应委托行即可瞬时回滚。

## 1. 外观帧补丁（`RoleAppearanceFrames.java`）

目标文件：`server-source/src/main/java/org/jfzr/protocol/RoleAppearanceFrames.java`（L235-L272）

将 `patchAppleItemUid` 与 `patchStatusFloat` 方法体分别替换为 1 行委托：

```java
// L235: patchAppleItemUid
return org.jfzr.expansion.l015.L015SafeAppearanceCodec.patchAppleItemUidSafe(inputPayload, numbers);

// L254: patchStatusFloat
return org.jfzr.expansion.l015.L015SafeAppearanceCodec.patchStatusFloatSafe(inputPayload, patchStatusFloatKey, amount);
```

修复效果：偏移循环变量由有符号 `byte` 升级为 `int`，彻底消除 >127 字节载荷 `flag` 从 `126` 溢出为 `-128` 导致的 `ArrayIndexOutOfBoundsException`。

## 2. 衣柜通道色值编码（`RoleWardrobeView.java`）

目标文件：`server-source/src/main/java/org/jfzr/protocol/RoleWardrobeView.java`（L181-L195）

将 `wardrobeColors` 方法体替换为 2 行委托：

```java
var catalog = org.jfzr.feature.SoloGuildProgress.catalog(ctx.database());
return org.jfzr.expansion.l015.L015SafeAppearanceCodec.wardrobeColorsSafe(catalog, channels);
```

修复效果：通过 `AppearanceCatalog.resolveColor` 在色表缺失键 `0` 时稳定回退 `DEFAULT_RGBA`，消除仅染高编号通道（1/2/3）触发的 `IllegalStateException`。

## 3. `0xE036` 染色点购买 CRC-16 验签（`DyePointService.java`）

目标文件：`server-source/src/main/java/org/jfzr/feature/DyePointService.java`（L173）

将 `DyePointCodec.product(packet.body())` 替换为 1 行委托（无需改动 `DyePointCodec.java`）：

```java
// 替换前: long product = DyePointCodec.product(packet.body());
long product = org.jfzr.expansion.l015.L015SafeAppearanceCodec.decodeDyeProductSafe(packet);
```

修复效果：对带 3 字节尾帧的 7 字节 `0xE036` 请求强制执行 `NativeRequestEnvelope.payload(packet, 4, 4)` CRC-16 完整性校验，拒绝篡改尾帧，同时兼容 4 字节无尾帧内部测试包。

## 4. 验证与回滚

- **单测验证**：运行 `org.jfzr.expansion.L015SafeAppearanceCodecTest`
- **瞬时回滚**：还原上述委托行即可无副作用退回原实现。

---

<!-- Merged from PR #940 -->

# L015 扩展包挂载清单：时装快捷栏前置校验与冷却门禁拦截器

## 1. 模块清单
- `server-source/src/main/java/org/jfzr/expansion/l015/L015AvatarQuickSlotCooldownStore.java`
- `server-source/src/main/java/org/jfzr/expansion/l015/L015AvatarQuickSlotGuard.java`
- `server-source/src/test/java/org/jfzr/expansion/L015AvatarQuickSlotGuardTest.java`

## 2. 次日一键挂载（2 行前置拦截接入）

在 `server-source/src/main/java/org/jfzr/feature/P12InventoryTransformService.java` 的 `handleInventoryQuickSlotsAndStatus` 方法中，于 `0x2483`（`OP_REGIST_AVATAR_QUICKSLOT`）与 `0x951F`（`OP_EQUIP_AVATAR_QUICKSLOT`）分发入口接入前置拦截：

```java
// 1) 0x2483 登记入口：进入 P12TownConvenienceService.handleRegistAvatarQuickSlot 前置拦截
if (opcode == OP_REGIST_AVATAR_QUICKSLOT) {
  if (!L015AvatarQuickSlotGuard.guardRegistPacket(stateDao.database(), characterId, clientSession, packet, overrides)) return true;
  P12TownConvenienceService.handleRegistAvatarQuickSlot(stateDao, characterId, clientSession, packet, overrides);
  return true;
}

// 2) 0x951F 一键换装入口：进入 P12TownConvenienceService.handleEquipAvatarQuickSlot 前置拦截 + 成功后记录冷却与外观刷新标志
if (opcode == OP_EQUIP_AVATAR_QUICKSLOT) {
  if (!L015AvatarQuickSlotGuard.guardEquipPacket(stateDao.database(), characterId, clientSession, packet, overrides)) return true;
  P12TownConvenienceService.handleEquipAvatarQuickSlot(stateDao, characterId, clientSession, packet, overrides);
  L015AvatarQuickSlotGuard.onEquipCompleted(characterId, overrides);
  return true;
}
```

## 3. 可选配套钩子（路由层外观广播与离线清理）

1. **外观同步广播（`P12StockSyncSender.PostCommitSync`）**：
   在 `collect(Map<String, Object> overrides)` 中读取 `L015AvatarQuickSlotGuard.WEAR_SYNC_REQUIRED_KEY`，当为 `Boolean.TRUE` 时在 `flush(GameContext context, Session clientSession)` 内调用 `WearSync.publish(context, clientSession)`。
2. **角色离线冷却清理（会话断开 / 切换角色回调）**：
   在角色下线清理处调用 `L015AvatarQuickSlotGuard.onCharacterOffline(characterId)`。

## 4. 协议与回滚说明
- **协议兼容性**：100% 保持原版 `0x2483 -> 0x9031` 与 `0x951F -> 0x1E1F` 字段和错误码（拒绝返回 `Result=1`，`0x2483` 额外写入 `Index=0L`），不引入任何非原版线协议字段。
- **零 Schema 变更回滚**：移除上述 2 行 `L015AvatarQuickSlotGuard` 前置拦截调用与 `onEquipCompleted` 钩子即可完整回滚至存量逻辑。

---

<!-- Merged from PR #943 -->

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

---

<!-- Merged from PR #963 -->

# L015 次日一键挂载清单：`0xB566`（`DyeAvatar`）原生尾帧验签适配器

## 1. 背景与模块入口

- **问题根因**：真实客户端发送 `0xB566`（`46438`）染色上行包时会在末尾附加 3 字节 `[seq][crc16]` 尾帧，`FrameCodec.tryDecode` 原样保留在 `Packet.body()` 中；存量 `DyePointService.apply` 直接将裸 `packet.body()` 传入 `PlayerEquipInfoBuilder.dyes(byte[])`，后者仅在末尾两字节等于测试魔数 `0xAA 0x55` 时剥离 3 字节，导致真实 CRC-16 尾帧残留在流中并触发 `IllegalArgumentException: Unread quest bytes`，使线上染色请求返回 `0xE237 Result=1`。
- **新增处理器**：`server-source/src/main/java/org/jfzr/expansion/l015/L015DyeAvatarEnvelopeHandler.java`
- **入口方法**：`L015DyeAvatarEnvelopeHandler.apply(GameContext ctx, Session clientSession, Packet packet)`
- **当前状态**：本变更**零修改任何存量 `.java` 文件**，仅新增独立模块、回归测试与本挂载清单；需在次日发布窗口执行下方 2 行挂载生效。

## 2. 次日两行挂载步骤

主路由链路为 `TownServiceRouter.bindInventory`（`server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java:L49-L50`）将 `OP_CHARACTER_EQUIPMENT_B566`（`0xB566` / `46438`）分派至 `EquipmentActions.onPacket`。

### 推荐方式（2 行修改 `EquipmentActions.java`）

目标文件：`server-source/src/main/java/org/jfzr/feature/EquipmentActions.java`

1. 在文件顶部 `import` 区域新增 1 行：
   ```java
   import org.jfzr.expansion.l015.L015DyeAvatarEnvelopeHandler;
   ```
2. 将第 72-75 行的 `DyePointService.apply` 替换为 `L015DyeAvatarEnvelopeHandler.apply`：
   ```java
   if (packet.opcode() == 0xB566) {
     L015DyeAvatarEnvelopeHandler.apply(ctx, clientSession, packet);
     return true;
   }
   ```

### 备选方式（直接在 `TownServiceRouter.java` 独立路由）

若需绕过 `EquipmentActions.onPacket` 直接在主路由器绑定，可在 `TownServiceRouter.java:L49-L50` 将 `OP_CHARACTER_EQUIPMENT_B566` 拆出并绑定：
```java
index.positioned("character.dye", (h, s, p) -> L015DyeAvatarEnvelopeHandler.apply(h.ctx, s, p), OP_CHARACTER_EQUIPMENT_B566);
```

## 3. 一键回滚步骤

若上线后需回退至原版行为，仅需将 `EquipmentActions.java:L73` 恢复为原 1 行绑定并移除对应 `import`：

```java
if (packet.opcode() == 0xB566) {
  DyePointService.apply(ctx, clientSession, packet);
  return true;
}
```

回滚不涉及任何数据库表结构或持久化数据迁移。

## 4. 兼容性与注意事项

- **测试夹具兼容**：`NativeRequestEnvelope.payload` 在启用 `-Djfzr.test.legacyUplinks=true` 时自动兼容 `0xAA55` 假尾帧；存量直接调用 `DyePointService.apply` 的单元测试（如 `WardrobeCommitRegression`）在挂载前完全不受影响，切换主路由后若经路由器调用 `0xB566`，需确保夹具携带合法 CRC-16 尾帧或开启 `-Djfzr.test.legacyUplinks=true`。
- **`0xAA55` 净荷尾字节边界**：若剥离 3 字节真实尾帧后的净荷本身恰好以 `0xAA 0x55` 结尾，`L015DyeAvatarEnvelopeHandler.shieldLegacySentinel` 会显式检测并在长度允许（`<= 2045` 字节）时附加 3 字节保护尾 `[0x00, 0xAA, 0x55]`，抵消 `PlayerEquipInfoBuilder.payload` 的误截断；若超过长度上限则 fail-closed 返回 `0xE237 Result=1`。

## 5. 挂载前后验收命令

```bash
# 1. 编译服务端 JAR
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译定向回归测试
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L015DyeAvatarEnvelopeTest.java

# 3. 运行原生 CRC-16 回归（默认模式，拒绝假 0xAA55 尾帧）
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L015DyeAvatarEnvelopeTest

# 4. 运行 legacyUplinks 兼容回归（允许 0xAA55 夹具）
LC_ALL=C.UTF-8 java -Xmx512m -Djfzr.test.legacyUplinks=true \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L015DyeAvatarEnvelopeTest
```

---

<!-- Merged from PR #974 -->

# L015 独立多槽位变身外观服务与 0xE093 同步挂载清单

## 1. 模块清单（零冲突文件锁）
- 存储层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceCollectionStore.java`
- 校验层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceValidator.java`
- 协议处理层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceCollectionHandler.java`
- 编解码层：`server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceSyncCodec.java`
- 回归测试：`server-source/src/test/java/org/jfzr/expansion/L015AppearanceCollectionTest.java`

## 2. 次日挂载代码（2 行路由 + 登录/切图生命周期钩子）

### 2.1 上行变身协议族路由（`Phase9GameplayRouter.dispatchOutcome`）
在 `Phase9GameplayRouter.java` 解析 `var request = Phase9Wire.decode(inputPacket);` 之后插入 1 行分发拦截，将 `0xE292` / `0xE9F1` / `0x31E4` / `0x9631` / `0x70F6` 交由 `L015AppearanceCollectionHandler` 处理，并在 `syncRequired()` 时附带下发 `0xE093`（以及可选的 `aoiBroadcastPacket` 交房间广播）：

```java
if (org.jfzr.expansion.l015.L015AppearanceCollectionHandler.supportsOpcode(inputPacket.opcode())) {
  var l015 = org.jfzr.expansion.l015.L015AppearanceCollectionHandler.dispatch(game.db, game.who, actor, request, game.now());
  return new DispatchOutcome(l015.syncRequired() ? List.of(l015.reply(), l015.syncPacket()) : List.of(l015.reply()), l015.accepted());
}
```

### 2.2 登录与切图自动到期清理及 `0xE093` 初始同步钩子
在角色登录激活（`Phase9GameplayRouter.settleSessionIfNeeded` 或 `SessionGatewayRouter` 选角进城）及切图切换时插入 1 行生命周期同步与清理调用：

```java
var l015Snap = org.jfzr.expansion.l015.L015AppearanceCollectionHandler.loadLoginSyncSnapshot(ctx.database(), clientSession.characterId(), clock.instant().getEpochSecond());
org.jfzr.expansion.l015.L015AppearanceSyncCodec.encodeLoginSyncBundle(l015Snap, clientSession.playerSerial()).forEach(p -> ctx.sendPacket(clientSession, p));
```

- 场景层（`StageRoom`）AOI 广播与 `p3_worn` 外观投影过滤按需消费：
  - 切图清理：`L015AppearanceCollectionHandler.purgeExpiredOnLifecycle(db, characterId, nowEpochSec)`
  - 穿戴外观过期过滤：`L015AppearanceCollectionHandler.filterActiveWornVisuals(db, characterId, wornList, nowEpochSec)`
  - AOI 广播包：复用 `DispatchResult.aoiBroadcastPacket()`（标准 `0x7E74` `ChangeAppearance` 帧）。

## 3. 回滚路径
1. 移除上述 `Phase9GameplayRouter` 路由拦截与登录/切图钩子的 2 处调用即可无损回退至存量行为。
2. 独立扩展表 `l015_appearance_slots` 不修改存量 `p9_selection` 与 `p4_account_collection` 表结构，无需逆向 DDL 迁移。

---

<!-- Merged from PR #1016 -->

# L015 显隐上行限流拦截器与单快照幂等提交管线 — 次日挂载清单

## 1. 模块清单（零冲突新增文件）

- `server-source/src/main/java/org/jfzr/expansion/l015/L015VisibilityRateLimiter.java`：每会话/角色隔离的线程安全令牌桶限流器（默认容量 5、稳态 2 次/秒、最大 4096 桶有界驱逐）。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015StrictVisibilityValidator.java`：`0x78A0` 严格上行校验器（验签后拒绝同包重复 `selector`、越界索引及非法布尔值）。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCoordinator.java`：显隐实质变更落盘后的可选 AOI 外观广播回调接口。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015VisibilityCommitPipeline.java`：`0x78A0` 与 `0x3F91` 统一限流、脏位差分幂等抑制与单次 `RoleBusinessFrames.snapshot` 发布管线。
- `server-source/src/test/java/org/jfzr/expansion/L015VisibilityGuardTest.java`：可控时钟限流、重复键拒收、单快照与帧序列等价性回归测试。

## 2. 次日 2 行委托接入点

建议在 `GameContext` 或共享扩展持有者中维护一个单例 `L015VisibilityCommitPipeline` 实例（可直接注入 `new L015AoiAppearanceBroadcaster(aoiScenes)` 作为 `L015AppearanceBroadcastCoordinator` 回调，自动按 `0x3F91` / `0x78A0` 分派正确下行广播帧），并在以下两处入口委托：

### 2.1 `0x78A0` 装备显隐（`server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java`）

在 `P4FeatureRouter.visibility(GameContext context, Session session, Packet packet)` 中替换为：

```java
private static boolean visibility(GameContext context, Session session, Packet packet) {
  return VISIBILITY_PIPELINE.handleEquipmentVisibility(context, session, packet);
}
```

### 2.2 `0x3F91` 时装显隐（`server-source/src/main/java/org/jfzr/feature/FeatureHandler.java`）

在 `FeatureHandler.acceptWardrobeVisibility(Session clientSession, Packet packet)` 中替换为：

```java
private void acceptWardrobeVisibility(Session clientSession, Packet packet) {
  visibilityPipeline.handleAvatarVisibility(ctx, clientSession, packet);
}
```

### 2.3 会话断线清理（可选推荐）

在会话断线/通道关闭清理回调（如 `SessionManager.remove` 或 `GameHandler.channelInactive`）中追加 1 行：

```java
visibilityPipeline.onSessionDisconnect(session);
```

即使未接入断线清理，`L015VisibilityRateLimiter` 仍具备 `maxEntries=4096` 的最久未访问驱逐兜底，避免长运行内存增长。

## 3. 一键回退说明

若上线后需要立即回退至原版直写逻辑，只需撤销上述两处委托调用并恢复原实现即可，无需删除 `org.jfzr.expansion.l015` 包或做数据库迁移（本模块完全复用既有 `p4_hidden_equipment` 与 `p4_avatar_visibility` 表结构，无 Schema 变更）：

1. 恢复 `P4FeatureRouter.visibility` 调用 `WearPreferences.setHidden` + `RoleBusinessFrames` + `WearSync.publish`。
2. 恢复 `FeatureHandler.acceptWardrobeVisibility` 调用 `Phase3Gear.visibility` + `WearSync.publish`。
3. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 打包重启。

## 4. 协议与行为不变量

- `0x78A0` 合法变更下发帧序保持不变：`15724` → `56648` → `48117` → `16326` → `8730`（单次 `RoleBusinessFrames.snapshot` 聚合）。
- `0x3F91` 合法变更下发帧序保持不变：`56648` → `48117` → `16326` → `8730`。
- 非法包（CRC 错误、重复 `selector`、越界槽位/布尔值）与超限包均静默丢弃并计入指标，不踢断正常连接，不开启 SQLite 写事务。

---

<!-- Merged PR #1028 -->

# L015 外观增量编码器与严格同场景 AOI 广播协调器 — 次日挂载清单

## 1. 模块清单（零冲突新增文件）

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCodec.java` | 编码原版 `0x58AE`（`SetOtherPlayerVisibleAvatar`）与 `0xA68F`（`SetOtherPlayerEquipment`） |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015SafeAoiNeighborFilter.java` | 前置村庄/坐标/场景守卫，阻断 `SpatialAoiGrid.Scenes.candidates` 的全服 `Stage.GAME` 回退 |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCoordinator.java` | `@FunctionalInterface` 回调接口（供 `L015VisibilityCommitPipeline` 注入广播器） |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015AoiAppearanceBroadcaster.java` | 统一外观广播门面（实现 `L015AppearanceBroadcastCoordinator`，内部委托 `L015AppearanceBroadcastCoordinator_PR1028` 与 `L015AppearanceProjectionAdapter`） |
| `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCoordinator_PR1028.java` | AOI 邻域枚举、过期 `p3_worn` 过滤与异常隔离扇出实现 |
| `server-source/src/test/java/org/jfzr/expansion/L015AppearanceAoiBroadcastTest.java` | 协议字节往返、AOI 边界隔离与端到端协调验证 |
| `server-source/src/test/java/org/jfzr/expansion/L015AppearanceBroadcastCoordinatorTest.java` | 接线签名反射校验、`0x78A0`/`0x3F91` 语义分离与过期穿戴过滤回归测试 |

## 2. 挂载前置条件

确认各外观处理器可访问 `GameHandler` 持有的 `SpatialAoiGrid.Scenes aoi` 实例（例如由 `GameHandler` 通过只读 getter 或构造注入暴露给下游路由；若 `aoi == null`，广播器内部将安全返回 `0` 且不抛异常）。

若同时接入 `L015VisibilityCommitPipeline`，可直接构造统一门面实例注入管线，自动按 `0x3F91` / `0x78A0` 分派：

```java
var broadcaster = new org.jfzr.expansion.l015.L015AoiAppearanceBroadcaster(aoiScenes);
var visibilityPipeline = new org.jfzr.expansion.l015.L015VisibilityCommitPipeline(
    new org.jfzr.expansion.l015.L015VisibilityRateLimiter(), broadcaster);
```

## 3. 四类外观提交路径挂载代码（每处 2 行）

### 3.1 `0x78A0` 装备显隐 / 城镇藏武 — `P4FeatureRouter.visibility`
挂载位置：`server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java`（紧接 `WearSync.publish(context, session);` 之后）

```java
org.jfzr.expansion.l015.L015AoiAppearanceBroadcaster.broadcastHiddenEquipments(
    context, aoiScenes, session);
```

> 说明：`broadcastHiddenEquipments` 结合 `L015AppearanceProjectionAdapter` 同步 `HiddenEquipments` / `DisableWeaponInVillage`（`0x5EEB`）及过滤过期条目后的穿戴帧 `0xA68F`，绝不误发仅承载 `p4_avatar_visibility` 的 `0x58AE`。

### 3.2 `0x3F91` 时装显隐 — `FeatureHandler.acceptWardrobeVisibility`
挂载位置：`server-source/src/main/java/org/jfzr/feature/FeatureHandler.java`（紧接 `WearSync.publish(ctx, clientSession);` 之后）

```java
org.jfzr.expansion.l015.L015AoiAppearanceBroadcaster.broadcastAvatarVisibility(
    ctx, aoiScenes, clientSession);
```

### 3.3 `0xB566` 时装染色 — `DyePointService.apply`
挂载位置：`server-source/src/main/java/org/jfzr/feature/DyePointService.java`（紧接 `WearSync.publish(ctx, clientSession);` 之后，位于 `reply(ctx, clientSession, 0);` 之前）

```java
org.jfzr.expansion.l015.L015AoiAppearanceBroadcaster.broadcastEquipment(
    ctx, aoiScenes, clientSession);
```

### 3.4 `0x951F` 快捷换装 — `P12TownAvatarQuickSlotService.handleEquipAvatarQuickSlot`（或 `P12WaveRouter` 成功回执后置钩子）
挂载位置：`server-source/src/main/java/org/jfzr/feature/P12TownAvatarQuickSlotService.java`（事务提交成功、`overrides.put("Result", 0);` 之后）

```java
org.jfzr.expansion.l015.L015AoiAppearanceBroadcaster.onQuickSlotEquipped(
    ctx, aoiScenes, clientSession);
```

> 说明：`onQuickSlotEquipped` 会先在异常隔离块内补齐本人 `WearSync.publish(ctx, clientSession)`，再经 `L015AppearanceValidator.filterActiveWornVisuals` 过滤已过期限时时装/武器时装/宠物后向同场景 3x3 AOI 有效邻居广播 `0xA68F`；操作者自身不会收到自身的 `0x58AE`/`0xA68F`/`0x5EEB`。

## 4. 一键回滚说明

1. 删除上述 4 处挂载调用（共 8 行）。
2. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可瞬间回退至变更前的本人单播行为；`org.jfzr.expansion.l015` 为纯无状态旁路模块，不修改任何数据库表结构，无需执行数据迁移回滚。
