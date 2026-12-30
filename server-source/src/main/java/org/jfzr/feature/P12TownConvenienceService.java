/* 【模块职责】只读聚合 0xC7FE 他人角色详情：执行隐私门禁、真实档案/外观/装备/称号/VIP 与战斗面板填充。
 * 【上游入口与下游输出】由 P12InventoryTransformService 委托调用，只读查询主库及 CharacterAppearanceService/PlayerStatusCalculator，输出 0x2F5A 覆盖字段。
 * 【线程模型与不变量】全流程只读不写主存档；空包体、查无目标、隔离库或隐私拒绝时所有 12 个容器必须保持 count=0，严禁串用发起者 Serial。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改容器布局或隐私门禁后运行 P12OtherPlayerDetailRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Read-only aggregator for {@code 0xC7FE -> 0x2F5A} ({@code GetOtherPlayerDetailInfo}). */
final class P12TownConvenienceService {
  private static final Logger log = LoggerFactory.getLogger(P12TownConvenienceService.class);
  private static final String[] CUSTOM_PARTS = {"HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"};
  private static final int TYPE_CUSTOMIZING_PART = OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData");
  private static final int TYPE_PAIR = OpcodeHash.hash16("pair");
  private static final int TYPE_RENDER_ITEM = OpcodeHash.hash16("Apple::RenderItem");
  private static final int TYPE_TITLE = OpcodeHash.hash16("Apple::Title");
  private static final int TYPE_TITLE_PERIOD = OpcodeHash.hash16("Apple::Title::PeriodOptionInfo");
  private static final long APPLE_PERMANENT_EXPIRE_US = 271389657600000000L;

  private P12TownConvenienceService() {}

  @FunctionalInterface
  private interface ResultConsumer {
    void accept(ResultSet rs) throws SQLException;
  }

  private record TargetProfile(long characterId, long accountId, String name, int classId, int level, int[] partColors) {}

  private record CustomizingPart(String partType, int mesh, int color1, int color2) {}

  private record TitleRow(long oid, String titleId) {}

  private record DetailSnapshot(
      long serial, String classType, int skinColorIndex, long vipPoint, int vipStep,
      boolean pcCafe, boolean overcome, float baseViability, String nameDisplayType, int nameDisplayColor,
      List<CustomizingPart> customizingParts, List<Integer> unlockedSlots, List<TitleRow> selectedTitles,
      Map<String, Double> permanentStats, boolean hasAppearanceTables, boolean hasEquipmentTables,
      boolean hasDefaultStatusTable) {}

  static void handleOtherPlayerDetail(
      P12WaveStateDao stateDao, int requesterCharacterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    byte[] body = packet == null ? null : packet.body();
    String target = P12WireDecoders.tryReadWideString(body);
    if (target.isEmpty() || stateDao == null || stateDao.database() == null) {
      writeFailure(overrides, "");
      return;
    }
    TargetProfile profile = stateDao.runRead(conn -> loadTargetProfile(conn, target));
    if (profile == null) {
      writeFailure(overrides, target);
      return;
    }
    if (profile.characterId() != requesterCharacterId && isDisplayDenied(stateDao, profile.characterId())) {
      writeFailure(overrides, profile.name());
      return;
    }
    DetailSnapshot snapshot = stateDao.runRead(conn -> loadDetailSnapshot(conn, profile));
    populateDetailOverrides(stateDao.database(), profile, snapshot, overrides);
  }

  private static void writeFailure(Map<String, Object> overrides, String targetName) {
    overrides.put("Result", 1);
    overrides.put("PlayerId", targetName == null ? "" : targetName);
  }

  private static boolean isDisplayDenied(P12WaveStateDao stateDao, long targetCharacterId) {
    String pref = stateDao.getPreference((int) targetCharacterId, "allow_display_info", "true");
    return pref != null && "false".equalsIgnoreCase(pref.trim());
  }

  private static TargetProfile loadTargetProfile(Connection conn, String targetName) throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return null;
    }
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    boolean hasAccountId = TradeModels.columnExists(conn, "game_character", "account_id");
    boolean hasColorCols = TradeModels.columnExists(conn, "game_character", "color_head");
    String accountExpr = hasAccountId ? "account_id" : "0";
    String colorExpr = hasColorCols
        ? ", color_head, color_upper, color_lower, color_hand, color_foot, color_face, color_eye"
        : "";
    String deleteClause = hasDeleteAt ? " AND delete_at IS NULL" : "";
    String sql = "SELECT id, " + accountExpr + ", name, class_id, level" + colorExpr
        + " FROM game_character WHERE name = ?" + deleteClause + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetName);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int[] colors = new int[7];
        if (hasColorCols) {
          for (int i = 0; i < 7; i++) {
            colors[i] = rs.getInt(6 + i);
          }
        }
        return new TargetProfile(
            rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4), Math.max(1, rs.getInt(5)), colors);
      }
    }
  }

  private static DetailSnapshot loadDetailSnapshot(Connection conn, TargetProfile profile) throws SQLException {
    long charId = profile.characterId();
    String classType = loadClassType(conn, profile.classId());
    long[] vip = loadVipInfo(conn, charId, profile.accountId());
    Map<String, String> protoVals = loadProtocolValues(conn, charId);
    boolean hasAppearance = hasAllTables(
        conn, "p3_worn", "character_inventory", "ItemInfo", "p3_dye", "p4_avatar_visibility", "p4_hidden_equipment");
    boolean hasEquipment = hasAllTables(conn, "character_equipment", "character_inventory", "equipment_slot_map");
    return new DetailSnapshot(
        loadPlayerSerial(conn, charId), classType, loadSkinColorIndex(conn, charId, classType),
        vip[0], (int) vip[1], parseProtoBool(protoVals.get("IsPcCafe")),
        parseProtoBool(protoVals.get("IsOvercome")), parseProtoFloat(protoVals.get("Viability")),
        protoVals.getOrDefault("NameDisplayType", ""), parseProtoInt(protoVals.get("NameDisplayColor")),
        loadCustomizingParts(conn, profile), loadUnlockedSlots(conn, charId), loadSelectedTitles(conn, charId),
        loadPermanentStats(conn, charId), hasAppearance, hasEquipment,
        TradeModels.tableExists(conn, "DefaultStatusData"));
  }

  private static void populateDetailOverrides(
      Database database, TargetProfile profile, DetailSnapshot snap, Map<String, Object> overrides) {
    CharacterAppearanceService.AppearanceSnapshot appearance =
        loadAppearanceSnapshot(database, profile.characterId(), snap.hasAppearanceTables());
    Map<String, Double> stats = computeCharacterStats(database, profile, snap, appearance);
    float[] powerMetrics = computeCombatPower(database, snap.classType(), profile.level(), stats);
    float totalPower = powerMetrics[0];
    float dps = stats.getOrDefault("AttackPower", (double) totalPower).floatValue();
    double statViability = stats.getOrDefault("Viability", 0.0);
    float viability = statViability > 0.0 && Double.isFinite(statViability) ? (float) statViability : snap.baseViability();
    long overPower = Math.max(0L, Math.round(stats.getOrDefault("OverPower", 0.0)));

    overrides.put("Result", 0);
    overrides.put("PlayerId", profile.name());
    overrides.put("Serial", (int) snap.serial());
    overrides.put("ClassType", snap.classType());
    overrides.put("GameLevel", (long) profile.level());
    overrides.put("TierAttackPower", Math.max(0L, Math.round(stats.getOrDefault("TierAttackPower", 0.0))));
    overrides.put("AttackPowerForSecond", dps);
    overrides.put("SelectedSkinColorIndex", (long) snap.skinColorIndex());
    overrides.put("IsPcCafe", snap.pcCafe());
    overrides.put("Viability", viability);
    overrides.put("NameDisplayType", snap.nameDisplayType());
    overrides.put("NameDisplayColor", snap.nameDisplayColor());
    overrides.put("TotalAttackPower", totalPower);
    overrides.put("IncreasedAttackPowerRateByBaseStatus", powerMetrics[1]);
    overrides.put("VipPoint", Math.max(0L, snap.vipPoint()));
    overrides.put("CurrentVipStep", snap.vipStep());
    overrides.put("IsOvercome", snap.overcome() || overPower > 0L);
    overrides.put("OverPower", overPower);

    putContainer(overrides, "Tolerances", encodeToleranceMap(stats));
    putContainer(overrides, "DefaultStatusData", encodeStringFloatMap(stats));
    putContainer(overrides, "EquipInfo", encodeEquipInfo(database, profile.characterId(), snap, appearance));
    putContainer(overrides, "CustomizingPartDatas", encodeCustomizingParts(snap.customizingParts()));
    putContainer(overrides, "AvatarVisibleInfo", encodeAvatarVisibility(appearance));
    putContainer(overrides, "UnlockedEquipSlotList", encodeUnlockedSlots(snap.unlockedSlots()));
    putContainer(overrides, "SelectedTitles", encodeSelectedTitles(snap.selectedTitles()));
  }

  private static void putContainer(Map<String, Object> overrides, String key, ContainerPayload payload) {
    if (payload != null) {
      overrides.put(key, payload);
    }
  }

  private static CharacterAppearanceService.AppearanceSnapshot loadAppearanceSnapshot(
      Database database, long characterId, boolean hasAppearanceTables) {
    if (!hasAppearanceTables) {
      return null;
    }
    try {
      return new CharacterAppearanceService().snapshot(database, characterId);
    } catch (RuntimeException failure) {
      log.debug("[other-detail] Appearance snapshot fallback characterId={}: {}", characterId, failure.getMessage());
      return null;
    }
  }

  private static Map<String, Double> computeCharacterStats(
      Database database, TargetProfile profile, DetailSnapshot snap,
      CharacterAppearanceService.AppearanceSnapshot appearance) {
    String resourceRoot = resolveFormulaRoot(database);
    if (snap.hasDefaultStatusTable() && snap.hasEquipmentTables() && resourceRoot != null) {
      try {
        EquipmentSnapshot eq = new EquipmentDao(database, resourceRoot).snapshot(profile.characterId());
        return new PlayerStatusCalculator(database, resourceRoot)
            .calculate(snap.classType(), profile.level(), eq).values();
      } catch (RuntimeException failure) {
        log.debug("[other-detail] PlayerStatusCalculator fallback characterId={}: {}", profile.characterId(), failure.getMessage());
      }
    }
    TreeMap<String, Double> derived = new TreeMap<>(snap.permanentStats());
    double baseAtk = 100.0 + profile.level() * 25.0;
    double baseHp = 500.0 + profile.level() * 80.0;
    if (appearance != null) {
      appearance.wardrobeBonuses().totalBonuses().forEach((k, v) -> derived.merge(k, v, Double::sum));
      for (CharacterAppearanceService.DisplayedPart part : appearance.displayedParts()) {
        baseAtk += 40.0 + part.enhanceLevel() * 15.0;
      }
    }
    derived.merge("AttackPower", baseAtk, Double::sum);
    derived.merge("MaxHp", baseHp, Double::sum);
    return derived;
  }

  private static float[] computeCombatPower(
      Database database, String classType, int level, Map<String, Double> stats) {
    double explicitRate = stats.getOrDefault("IncreasedAttackPowerRateByBaseStatus", 0.0);
    float rate = explicitRate > 0.0 && Double.isFinite(explicitRate) ? (float) explicitRate : 0.0F;
    try {
      StageCombatPowerCalculator.Breakdown power =
          new StageCombatPowerCalculator(database).calculateBreakdown(classType, level, stats);
      if (rate == 0.0F && power.baseAttack() > 0.0 && power.primaryAdjustedAttack() > power.baseAttack()) {
        rate = (float) ((power.primaryAdjustedAttack() / power.baseAttack()) - 1.0);
      }
      return new float[] {power.totalCombatPower(), rate};
    } catch (RuntimeException failure) {
      log.debug("[other-detail] StageCombatPowerCalculator fallback classType={}: {}", classType, failure.getMessage());
      float fallback = stats.getOrDefault("AttackPower", 0.0).floatValue();
      return new float[] {Math.max(0.0F, fallback), rate};
    }
  }

  private static String resolveFormulaRoot(Database database) {
    String configured = System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP);
    if (configured != null && !configured.isBlank()
        && Files.isRegularFile(Path.of(configured).resolve("Common/Script/Formula/PlayerStatus.lua"))) {
      return configured;
    }
    if (database != null && database.file() != null && database.file().getParent() != null) {
      Path rel = database.file().getParent().resolve("../../Resource").normalize();
      if (Files.isRegularFile(rel.resolve("Common/Script/Formula/PlayerStatus.lua"))) {
        return rel.toString();
      }
    }
    return Files.isRegularFile(Path.of("resource-minimal/Common/Script/Formula/PlayerStatus.lua"))
        ? "resource-minimal"
        : null;
  }

  private static void queryLongKey(Connection conn, String sql, long key, ResultConsumer consumer) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          consumer.accept(rs);
        }
      }
    }
  }

  private static long loadPlayerSerial(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_protocol_identity")) {
      return characterId;
    }
    long[] out = {characterId};
    queryLongKey(conn, "SELECT player_serial FROM character_protocol_identity WHERE character_id = ? LIMIT 1",
        characterId, rs -> { if (rs.getLong(1) > 0L) out[0] = rs.getLong(1); });
    return out[0];
  }

  private static String loadClassType(Connection conn, int classId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ClassInfo")) {
      return "CLASS_" + classId;
    }
    String[] out = {"CLASS_" + classId};
    queryLongKey(conn, "SELECT Id FROM ClassInfo WHERE CAST(ClassType AS INTEGER) = ? ORDER BY row_id LIMIT 1",
        classId, rs -> { String id = rs.getString(1); if (id != null && !id.isBlank()) out[0] = id; });
    return out[0];
  }

  private static int loadSkinColorIndex(Connection conn, long characterId, String classType) throws SQLException {
    if (TradeModels.tableExists(conn, "character_protocol_customizing_state")) {
      int[] out = {-1};
      queryLongKey(conn, "SELECT skin_index FROM character_protocol_customizing_state WHERE character_id = ? LIMIT 1",
          characterId, rs -> out[0] = Math.max(0, rs.getInt(1)));
      if (out[0] >= 0) {
        return out[0];
      }
    }
    if (!TradeModels.tableExists(conn, "ClassInfo")
        || !TradeModels.columnExists(conn, "ClassInfo", "DefaultCustomizing_SelectedSkinColorIndex")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT DefaultCustomizing_SelectedSkinColorIndex FROM ClassInfo WHERE Id = ? LIMIT 1")) {
      ps.setString(1, classType);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static long[] loadVipInfo(Connection conn, long characterId, long accountId) throws SQLException {
    long[] vip = queryVipRow(conn, "character_vip", "character_id", characterId);
    return vip[0] == 0L && vip[1] == 0L && accountId > 0L
        ? queryVipRow(conn, "account_vip", "account_id", accountId)
        : vip;
  }

  private static long[] queryVipRow(Connection conn, String table, String keyCol, long keyVal) throws SQLException {
    long[] vip = {0L, 0L};
    if (!TradeModels.tableExists(conn, table)) {
      return vip;
    }
    String ptExpr = TradeModels.columnExists(conn, table, "vip_point") ? "vip_point" : "0";
    String stepExpr = TradeModels.columnExists(conn, table, "vip_step") ? "vip_step" : "0";
    String sql = "SELECT " + ptExpr + ", " + stepExpr + " FROM " + table + " WHERE " + keyCol + " = ? LIMIT 1";
    queryLongKey(conn, sql, keyVal, rs -> {
      vip[0] = Math.max(0L, rs.getLong(1));
      vip[1] = Math.max(0L, rs.getLong(2));
    });
    return vip;
  }

  private static Map<String, String> loadProtocolValues(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_protocol_value")) {
      return Map.of();
    }
    Map<String, String> values = new LinkedHashMap<>();
    queryLongKey(conn, "SELECT field_path, value FROM character_protocol_value WHERE character_id = ?",
        characterId, rs -> values.put(rs.getString(1), rs.getString(2)));
    return values;
  }

  private static List<CustomizingPart> loadCustomizingParts(Connection conn, TargetProfile profile) throws SQLException {
    List<CustomizingPart> parts = new ArrayList<>();
    if (TradeModels.tableExists(conn, "character_protocol_customizing")) {
      String sql = "SELECT part_type, mesh_index, color1_index, color2_index"
          + " FROM character_protocol_customizing WHERE character_id = ?"
          + " ORDER BY CASE part_type WHEN 'HEAD' THEN 0 WHEN 'UPPER' THEN 1 WHEN 'LOWER' THEN 2"
          + " WHEN 'HAND' THEN 3 WHEN 'FOOT' THEN 4 WHEN 'FACE' THEN 5 WHEN 'EYE' THEN 6 ELSE 7 END";
      queryLongKey(conn, sql, profile.characterId(), rs ->
          parts.add(new CustomizingPart(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4))));
    }
    if (!parts.isEmpty()) {
      return parts;
    }
    for (int i = 0; i < CUSTOM_PARTS.length; i++) {
      int p = profile.partColors()[i];
      parts.add(new CustomizingPart(CUSTOM_PARTS[i], (p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF));
    }
    return parts;
  }

  private static List<Integer> loadUnlockedSlots(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_quest_equip_unlock")) {
      return List.of();
    }
    String sql = TradeModels.tableExists(conn, "quest_equip_part_enum")
        ? "SELECT e.equip_part, m.wire_value FROM character_quest_equip_unlock e"
            + " LEFT JOIN quest_equip_part_enum m ON m.name = e.equip_part"
            + " WHERE e.character_id = ? ORDER BY COALESCE(m.wire_value, 999), e.equip_part"
        : "SELECT equip_part, NULL FROM character_quest_equip_unlock WHERE character_id = ? ORDER BY equip_part";
    List<Integer> slots = new ArrayList<>();
    int[] fallbackIdx = {100};
    queryLongKey(conn, sql, characterId, rs -> {
      int wire = rs.getInt(2);
      int resolved = rs.wasNull() ? fallbackIdx[0]++ : wire;
      if (!slots.contains(resolved)) {
        slots.add(resolved);
      }
    });
    return slots;
  }

  private static List<TitleRow> loadSelectedTitles(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_quest_title")) {
      return List.of();
    }
    String sql = TradeModels.tableExists(conn, "p4_selected_title")
        ? "SELECT t.oid, t.title_id FROM p4_selected_title s"
            + " JOIN character_quest_title t ON t.oid = s.oid AND t.character_id = s.character_id"
            + " WHERE s.character_id = ? ORDER BY s.slot"
        : "SELECT oid, title_id FROM character_quest_title WHERE character_id = ? ORDER BY oid LIMIT 5";
    List<TitleRow> titles = new ArrayList<>();
    queryLongKey(conn, sql, characterId, rs -> titles.add(new TitleRow(rs.getLong(1), rs.getString(2))));
    return titles;
  }

  private static Map<String, Double> loadPermanentStats(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_quest_permanent_stat")) {
      return Map.of();
    }
    Map<String, Double> stats = new TreeMap<>();
    queryLongKey(conn, "SELECT status_key, value FROM character_quest_permanent_stat WHERE character_id = ?",
        characterId, rs -> stats.put(rs.getString(1), (double) rs.getLong(2)));
    return stats;
  }

  private static ContainerPayload encodeToleranceMap(Map<String, Double> stats) {
    Map<String, Double> tolerances = new TreeMap<>();
    for (Map.Entry<String, Double> entry : stats.entrySet()) {
      String lower = entry.getKey().toLowerCase(Locale.ROOT);
      if ((lower.contains("tolerance") || lower.contains("resist")) && Double.isFinite(entry.getValue())) {
        tolerances.put(entry.getKey(), entry.getValue());
      }
    }
    return encodeStringFloatMap(tolerances);
  }

  private static ContainerPayload encodeStringFloatMap(Map<String, Double> values) {
    if (values == null || values.isEmpty()) {
      return null;
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(values.size());
    for (Map.Entry<String, Double> entry : values.entrySet()) {
      if (entry.getKey() == null || entry.getValue() == null || !Double.isFinite(entry.getValue())) {
        continue;
      }
      byte[] keyBytes = RoleListBuilder.wstr(entry.getKey());
      byte[] valBytes = new PacketWriter().f32(entry.getValue().floatValue()).toByteArray();
      entries.add(new AbstractMap.SimpleImmutableEntry<>(keyBytes, valBytes));
    }
    return entries.isEmpty() ? null : ContainerPayload.mapOf(entries);
  }

  private static ContainerPayload encodeEquipInfo(
      Database database, long characterId, DetailSnapshot snap,
      CharacterAppearanceService.AppearanceSnapshot appearance) {
    Map<Long, Map.Entry<byte[], byte[]>> byTabSlot = new LinkedHashMap<>();
    if (snap.hasEquipmentTables()) {
      EquipmentSnapshot eq = new EquipmentDao(database).snapshot(characterId);
      for (EquipmentSnapshot.Item item : eq.items()) {
        int slot = eq.slotIndex(item.slot());
        byte[] key = new PacketWriter().u16(0).u16(slot).toByteArray();
        byte[] val = encodeRenderItem(
            item.definitionId(), item.enhanceLevel(), item.durability(), true,
            item.durability() <= 0.0F, item.grade(), "", List.of());
        byTabSlot.put((long) slot, new AbstractMap.SimpleImmutableEntry<>(key, val));
      }
    }
    if (appearance != null) {
      for (CharacterAppearanceService.DisplayedPart part : appearance.displayedParts()) {
        byte[] key = new PacketWriter().u16(part.tab()).u16(part.slot()).toByteArray();
        byte[] val = encodeRenderItem(
            part.itemId(), part.enhanceLevel(), part.durability(), part.visible(),
            part.broken(), part.gradeId(), part.petInfoId(), part.channelColors());
        long composite = (((long) part.tab()) << 16) | (part.slot() & 0xFFFFL);
        byTabSlot.put(composite, new AbstractMap.SimpleImmutableEntry<>(key, val));
      }
    }
    return byTabSlot.isEmpty()
        ? null
        : ContainerPayload.mapOf(new ArrayList<>(byTabSlot.values()), TYPE_PAIR, TYPE_RENDER_ITEM);
  }

  private static byte[] encodeRenderItem(
      String itemId, int enhanceLevel, float durability, boolean visible, boolean broken,
      String gradeId, String petInfoId, List<CharacterAppearanceService.RgbaColor> colors) {
    PacketWriter w = new PacketWriter().bytes(RoleListBuilder.wstr(itemId));
    if (itemId.isEmpty()) {
      return w.toByteArray();
    }
    w.bytes(RoleListBuilder.wstr("")).u32(enhanceLevel).f32(durability)
        .u8(visible ? 1 : 0).u8(broken ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gradeId)).bytes(RoleListBuilder.wstr(""))
        .fieldTag("ChannelColors").u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(colors.size());
    for (CharacterAppearanceService.RgbaColor color : colors) {
      w.f32(color.r()).f32(color.g()).f32(color.b()).f32(color.a());
    }
    return w.bytes(RoleListBuilder.wstr(petInfoId)).u32(0L).toByteArray();
  }

  private static ContainerPayload encodeCustomizingParts(List<CustomizingPart> parts) {
    if (parts == null || parts.isEmpty()) {
      return null;
    }
    List<byte[]> items = new ArrayList<>(parts.size());
    for (CustomizingPart part : parts) {
      items.add(new PacketWriter().bytes(RoleListBuilder.wstr(part.partType()))
          .u8(part.mesh() & 0xFF).u8(part.color1() & 0xFF).u8(part.color2() & 0xFF).toByteArray());
    }
    return ContainerPayload.arrayOf(items, TYPE_CUSTOMIZING_PART);
  }

  private static ContainerPayload encodeAvatarVisibility(CharacterAppearanceService.AppearanceSnapshot appearance) {
    if (appearance == null || appearance.avatarVisibility().isEmpty()) {
      return null;
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    for (Map.Entry<Integer, Map<Integer, Boolean>> tabEntry : appearance.avatarVisibility().entrySet()) {
      PacketWriter inner = new PacketWriter().u32(tabEntry.getValue().size());
      for (Map.Entry<Integer, Boolean> slotEntry : tabEntry.getValue().entrySet()) {
        inner.u32(slotEntry.getKey()).u8(Boolean.TRUE.equals(slotEntry.getValue()) ? 1 : 0);
      }
      byte[] key = new PacketWriter().u32(tabEntry.getKey()).toByteArray();
      entries.add(new AbstractMap.SimpleImmutableEntry<>(key, inner.toByteArray()));
    }
    return ContainerPayload.mapOf(entries, 0, P12BinaryWireCodec.MAP_TYPE_TAG);
  }

  private static ContainerPayload encodeUnlockedSlots(List<Integer> slots) {
    if (slots == null || slots.isEmpty()) {
      return null;
    }
    PacketWriter arr = new PacketWriter().u32(slots.size());
    for (int slot : slots) {
      arr.u32(slot);
    }
    byte[] key = new PacketWriter().u32(0L).toByteArray();
    return ContainerPayload.mapOf(
        List.of(new AbstractMap.SimpleImmutableEntry<>(key, arr.toByteArray())),
        0, P12BinaryWireCodec.ARRAY_TYPE_TAG);
  }

  private static ContainerPayload encodeSelectedTitles(List<TitleRow> titles) {
    if (titles == null || titles.isEmpty()) {
      return null;
    }
    List<byte[]> items = new ArrayList<>(titles.size());
    for (TitleRow title : titles) {
      PacketWriter w = new PacketWriter().bytes(RoleListBuilder.wstr(title.titleId())).u64(title.oid())
          .fieldTag("Status").u16(P12BinaryWireCodec.MAP_TYPE_TAG).u32(0L)
          .fieldTag("EventOptions").u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(0L)
          .fieldTag("PeriodOption").u16(TYPE_TITLE_PERIOD)
          .fieldTag("Status").u16(P12BinaryWireCodec.MAP_TYPE_TAG).u32(0L)
          .fieldTag("EventOptions").u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(0L)
          .fieldTag("ExpirationTime").u16(P12BinaryWireCodec.DATETIME_TYPE_TAG).u64(0L)
          .fieldTag("ExpirationTime").u16(P12BinaryWireCodec.DATETIME_TYPE_TAG).u64(APPLE_PERMANENT_EXPIRE_US);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, TYPE_TITLE);
  }

  private static boolean hasAllTables(Connection conn, String... tables) throws SQLException {
    for (String table : tables) {
      if (!TradeModels.tableExists(conn, table)) {
        return false;
      }
    }
    return true;
  }

  private static boolean parseProtoBool(String raw) {
    return raw != null && ("true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim()));
  }

  private static int parseProtoInt(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0;
    }
    try {
      return Integer.parseInt(raw.trim());
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static float parseProtoFloat(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0.0F;
    }
    try {
      float parsed = Float.parseFloat(raw.trim());
      return Float.isFinite(parsed) ? parsed : 0.0F;
    } catch (NumberFormatException ignored) {
      return 0.0F;
    }
  }
}
