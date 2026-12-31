// 【模块职责】无条件回放角色外观显隐设置，并将城镇隐藏武器开关（selector=0）投影至快照与 0x5EEB 他方视野包。
// 【上游入口与下游输出】接收 Database、RoleBusinessFrames.Snapshot 与 0x5EEB Packet；输出补全显隐字段后的快照副本或修正包。
// 【线程模型与不变量】无状态纯函数式只读适配器；不修改入参 Map/Snapshot，不依赖 solo().enabled() 门控，缺省 selector=0 严格回退 0L。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改字段映射或编解码后运行 python3 server-source/build.py 与 org.jfzr.expansion.L015AppearanceProjectionTest。

package org.jfzr.expansion.l015;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.feature.WearPreferences;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;

/**
 * Appearance projection adapter for L015:
 * 1) Replays persisted HiddenEquipments and VisibleAvatar regardless of solo mode.
 * 2) Projects selector 0 (disable_weapon_invillage) into DisableWeaponInVillage on both self
 *    dynamic snapshot (15724) and other-player packet (0x5EEB / 24299).
 */
public final class L015AppearanceProjectionAdapter {
  public static final int SELECTOR_DISABLE_WEAPON_IN_VILLAGE = 0;

  private static final String FIELD_HIDDEN_EQUIPMENTS = "HiddenEquipments";
  private static final String FIELD_DISABLE_WEAPON_IN_VILLAGE = "DisableWeaponInVillage";
  private static final String FIELD_VISIBLE_AVATAR = "VisibleAvatar";

  private L015AppearanceProjectionAdapter() {}

  /**
   * Returns a shallow-copied Snapshot with persisted HiddenEquipments, DisableWeaponInVillage,
   * and VisibleAvatar populated unconditionally (both solo and non-solo modes).
   */
  public static RoleBusinessFrames.Snapshot enrichSnapshot(
      Database db, RoleBusinessFrames.Snapshot snapshot) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(snapshot.character(), "snapshot.character");

    long characterId = snapshot.character().id();
    List<Map<String, Object>> hidden = WearPreferences.hidden(db, characterId);
    List<Map<String, Object>> visibleAvatar = WearPreferences.avatar(db, characterId);
    long disableWeaponInVillage = resolveDisableWeaponInVillage(hidden);

    Map<String, Object> dynamicCopy = copyMap(snapshot.dynamicInfo());
    dynamicCopy.put(FIELD_HIDDEN_EQUIPMENTS, hidden);
    dynamicCopy.put(FIELD_DISABLE_WEAPON_IN_VILLAGE, disableWeaponInVillage);

    Map<String, Object> etcCopy = copyMap(snapshot.etc());
    etcCopy.put(FIELD_VISIBLE_AVATAR, visibleAvatar);

    return new RoleBusinessFrames.Snapshot(
        snapshot.account(),
        snapshot.character(),
        snapshot.equipment(),
        snapshot.classCode(),
        snapshot.actionList(),
        snapshot.defaultAction(),
        snapshot.playerSerial(),
        snapshot.staticInfo(),
        dynamicCopy,
        snapshot.customizing(),
        snapshot.statuses(),
        snapshot.skills(),
        snapshot.equipmentGroups(),
        etcCopy,
        snapshot.vip());
  }

  /**
   * Patches a 0x5EEB (24299) other-player packet so DisableWeaponInVillage reflects selector=0
   * and HiddenEquipments is populated from persistence even in non-solo mode.
   * Non-0x5EEB packets are returned unchanged.
   */
  public static Packet patchOtherPlayerPacket(
      Database db, long targetCharacterId, Packet otherPlayerPacket) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(otherPlayerPacket, "otherPlayerPacket");

    if (otherPlayerPacket.opcode() != RoleOtherPlayerNativeCodec.OPCODE) {
      return otherPlayerPacket;
    }
    if (targetCharacterId <= 0) {
      throw new IllegalArgumentException("targetCharacterId must be positive");
    }
    byte[] body = otherPlayerPacket.body();
    if (body == null) {
      throw new IllegalArgumentException("Other-player packet body is null");
    }

    NativeWireCodec.Decoded decoded = RoleOtherPlayerNativeCodec.decode(body);
    Map<String, Object> patchedValues = new LinkedHashMap<>(decoded.values());

    List<Map<String, Object>> hidden = WearPreferences.hidden(db, targetCharacterId);
    patchedValues.put(FIELD_DISABLE_WEAPON_IN_VILLAGE, resolveDisableWeaponInVillage(hidden));
    patchedValues.put(FIELD_HIDDEN_EQUIPMENTS, hidden);

    byte[] encoded = RoleOtherPlayerNativeCodec.encode(patchedValues);
    return new Packet(RoleOtherPlayerNativeCodec.OPCODE, encoded);
  }

  private static long resolveDisableWeaponInVillage(List<Map<String, Object>> hidden) {
    if (hidden == null || hidden.isEmpty()) {
      return 0L;
    }
    for (Map<String, Object> entry : hidden) {
      if (entry == null) {
        continue;
      }
      Object key = entry.get("Key");
      if (key instanceof Number keyNumber
          && keyNumber.intValue() == SELECTOR_DISABLE_WEAPON_IN_VILLAGE) {
        return toFlagLong(entry.get("Value"));
      }
    }
    return 0L;
  }

  private static long toFlagLong(Object rawValue) {
    if (rawValue instanceof Number number) {
      return number.intValue() != 0 ? 1L : 0L;
    }
    if (rawValue instanceof Boolean bool) {
      return bool ? 1L : 0L;
    }
    return 0L;
  }

  private static Map<String, Object> copyMap(Map<String, Object> source) {
    if (source == null) {
      return new LinkedHashMap<>();
    }
    return new LinkedHashMap<>(source);
  }
}
