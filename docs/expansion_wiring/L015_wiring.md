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
