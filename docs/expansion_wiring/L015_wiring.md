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
