/* 【模块职责】处理城镇便捷只读查询 0xC7FE，聚合目标角色档案、外观、装备、称号、VIP 与隐私门禁。
 * 【上游入口与下游输出】P12InventoryTransformService 委托调用；只读复用 CharacterAppearanceService 与 PlayerStatusCalculator，输出 0x2F5A 覆盖字段。
 * 【线程模型与不变量】全程无写库；空包体、查无目标、隔离库或隐私拒绝时 12 个容器字段必为空，严禁串用请求者 Serial。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 P12OtherPlayerDetailRegression 与 P12AllWavesRegression，确保 482 路由与并发畸形包零报错。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.CharacterAppearanceService.AppearanceSnapshot;
import org.jfzr.feature.P12OtherPlayerDetailWire.CustomPart;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class P12TownOtherPlayerDetailService {
  private static final Logger log = LoggerFactory.getLogger(P12TownOtherPlayerDetailService.class);
  private static final String[] PART_NAMES = {
    "HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"
  };

  private P12TownOtherPlayerDetailService() {}

  private record TargetProfile(
      int characterId, long accountId, String name, int serial, String classType, int level,
      int skinColorIndex, boolean pcCafe, boolean overcome, long overPower, long vipPoint,
      int vipStep, List<CustomPart> customParts, List<Integer> unlockedSlots,
      List<String> selectedTitles, Map<Integer, Integer> tolerances, float baseStatusRate,
      boolean hasAppearanceTables, boolean hasStatusTables, boolean hasEquipTables) {}

  @FunctionalInterface
  private interface RowReader<T> {
    T read(ResultSet rs) throws SQLException;
  }

  public static void handleOtherPlayerDetail(
      P12WaveStateDao stateDao,
      int requesterCharacterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    String targetName =
        P12OtherPlayerDetailWire.decodeTargetName(packet == null ? null : packet.body());
    if (targetName.isEmpty() || stateDao == null || stateDao.database() == null) {
      reject(overrides, "");
      return;
    }
    TargetProfile profile = stateDao.runRead(conn -> loadTargetProfile(conn, targetName));
    if (profile == null) {
      reject(overrides, targetName);
      return;
    }
    String allowDisplay =
        stateDao.getPreference(profile.characterId(), "allow_display_info", "true");
    if (profile.characterId() != requesterCharacterId
        && "false".equalsIgnoreCase(allowDisplay.trim())) {
      reject(overrides, targetName);
      return;
    }
    populateDetailOverrides(stateDao, profile, overrides);
  }

  private static void reject(Map<String, Object> overrides, String targetName) {
    overrides.put("Result", 1);
    overrides.put("PlayerId", targetName);
  }

  private static TargetProfile loadTargetProfile(Connection conn, String targetName)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return null;
    }
    boolean hasAccountId = TradeModels.columnExists(conn, "game_character", "account_id");
    boolean hasClassId = TradeModels.columnExists(conn, "game_character", "class_id");
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    boolean hasPcCafe = TradeModels.columnExists(conn, "game_character", "revive_stone_pccafe");
    String accountCol = hasAccountId ? "COALESCE(account_id, 0)" : "0";
    String classCol = hasClassId ? "class_id" : "0";
    String pcCafeCol = hasPcCafe ? "revive_stone_pccafe" : "0";
    String deleteClause = hasDeleteAt ? " AND delete_at IS NULL" : "";
    String sql = "SELECT id, " + accountCol + ", name, COALESCE(level, 1), "
        + classCol + ", " + pcCafeCol + " FROM game_character WHERE name = ?"
        + deleteClause + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetName);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int charId = rs.getInt(1);
        long accountId = rs.getLong(2);
        String realName = rs.getString(3);
        int level = Math.max(1, rs.getInt(4));
        int classId = hasClassId ? rs.getInt(5) : 0;
        boolean pcCafe = hasPcCafe && rs.getLong(6) > 0L;
        return assembleProfile(conn, charId, accountId, realName, classId, level, pcCafe);
      }
    }
  }

  private static TargetProfile assembleProfile(
      Connection conn, int charId, long accountId, String realName,
      int classId, int level, boolean pcCafe) throws SQLException {
    int serial = queryScalar(conn, "character_protocol_identity",
        "SELECT player_serial FROM character_protocol_identity WHERE character_id = ? LIMIT 1",
        charId, charId, rs -> rs.getInt(1));
    int skin = queryScalar(conn, "character_protocol_customizing_state",
        "SELECT skin_index FROM character_protocol_customizing_state WHERE character_id = ? LIMIT 1",
        charId, 0, rs -> rs.getInt(1));
    boolean overcome = level >= 70 || queryScalar(conn, "p12_stage_ranking",
        "SELECT COALESCE(MAX(overcome), 0) FROM p12_stage_ranking WHERE character_id = ?",
        charId, 0L, rs -> rs.getLong(1)) != 0L;
    long overPower = Math.max(0L, queryScalar(conn, "character_quest_permanent_stat",
        "SELECT value FROM character_quest_permanent_stat WHERE character_id = ? AND status_key = 'OverPower' LIMIT 1",
        charId, 0L, rs -> rs.getLong(1)));
    float baseRate = queryScalar(conn, "p12_base_status_state",
        "SELECT COALESCE(SUM(value), 0) FROM p12_base_status_state WHERE character_id = ?",
        charId, 0.0F, rs -> rs.getFloat(1));
    long[] vip = readVipInfo(conn, charId, accountId);
    boolean hasAppearance = hasAllTables(conn, "p3_worn", "character_inventory", "ItemInfo",
        "p3_dye", "p4_avatar_visibility", "p4_hidden_equipment");
    boolean hasEquip = hasAllTables(conn, "character_equipment", "character_inventory", "ItemInfo");
    boolean hasStatus = hasEquip && TradeModels.tableExists(conn, "DefaultStatusData");
    return new TargetProfile(
        charId, accountId, realName, serial, resolveClassType(conn, classId), level, skin, pcCafe,
        overcome, overPower, vip[0], (int) vip[1], readCustomParts(conn, charId),
        readUnlockedSlots(conn, charId), readSelectedTitles(conn, charId),
        readTolerances(conn, charId), baseRate, hasAppearance, hasStatus, hasEquip);
  }

  private static void populateDetailOverrides(
      P12WaveStateDao stateDao, TargetProfile profile, Map<String, Object> overrides) {
    Database db = stateDao.database();
    AppearanceSnapshot appearance = loadAppearance(db, profile);
    EquipmentSnapshot equipment = loadEquipment(db, profile);
    Map<String, Double> stats = computeStats(db, profile, appearance, equipment);
    float totalPower = computeCombatPower(db, profile, stats);
    long tierPower = Math.max(0L, Math.round(stats.getOrDefault("TierAttackPower", 0.0)));
    float viability = stats.getOrDefault("Viability", stats.getOrDefault("MaxHp", 0.0)).floatValue();
    float baseRate = stats.getOrDefault(
        "IncreasedAttackPowerRateByBaseStatus", (double) profile.baseStatusRate()).floatValue();
    long overPower = Math.max(profile.overPower(), Math.round(stats.getOrDefault("OverPower", 0.0)));
    String nameType = stateDao.getPreference(profile.characterId(), "name_display_type", "");
    int nameColor = parseIntSafe(stateDao.getPreference(profile.characterId(), "name_display_color", "0"));

    overrides.put("Result", 0);
    overrides.put("PlayerId", profile.name());
    overrides.put("Serial", profile.serial());
    overrides.put("ClassType", profile.classType());
    overrides.put("GameLevel", (long) profile.level());
    overrides.put("TierAttackPower", tierPower);
    overrides.put("AttackPowerForSecond", totalPower);
    overrides.put("SelectedSkinColorIndex", (long) Math.max(0, profile.skinColorIndex()));
    overrides.put("IsPcCafe", profile.pcCafe());
    overrides.put("Viability", viability);
    overrides.put("NameDisplayType", nameType);
    overrides.put("NameDisplayColor", nameColor);
    overrides.put("TotalAttackPower", totalPower);
    overrides.put("IncreasedAttackPowerRateByBaseStatus", baseRate);
    overrides.put("VipPoint", Math.max(0L, profile.vipPoint()));
    overrides.put("CurrentVipStep", profile.vipStep());
    overrides.put("IsOvercome", profile.overcome());
    overrides.put("OverPower", Math.max(0L, overPower));
    Map<Long, String> givenNames =
        stateDao.runRead(
            conn -> P12TownConvenienceService.loadEquipGivenNames(conn, profile.characterId()));
    P12OtherPlayerDetailWire.putContainers(
        profile.tolerances(),
        stats,
        appearance,
        equipment,
        givenNames,
        profile.customParts(),
        profile.unlockedSlots(),
        profile.selectedTitles(),
        overrides);
  }

  private static AppearanceSnapshot loadAppearance(Database db, TargetProfile profile) {
    if (!profile.hasAppearanceTables()) {
      return null;
    }
    try {
      return new CharacterAppearanceService().snapshot(db, profile.characterId());
    } catch (RuntimeException failure) {
      log.debug("Appearance fallback for {}: {}", profile.characterId(), failure.getMessage());
      return null;
    }
  }

  private static EquipmentSnapshot loadEquipment(Database db, TargetProfile profile) {
    if (!profile.hasEquipTables()) {
      return null;
    }
    try {
      return new EquipmentDao(db, resolveResourceRoot(db)).snapshot(profile.characterId());
    } catch (RuntimeException failure) {
      log.debug("Equipment fallback for {}: {}", profile.characterId(), failure.getMessage());
      return null;
    }
  }

  private static Map<String, Double> computeStats(
      Database db, TargetProfile profile, AppearanceSnapshot appearance, EquipmentSnapshot equip) {
    String root = resolveResourceRoot(db);
    if (profile.hasStatusTables() && equip != null
        && Files.isRegularFile(Path.of(root, "Common/Script/Formula/PlayerStatus.lua"))) {
      try {
        return new PlayerStatusCalculator(db, root)
            .calculate(profile.classType(), profile.level(), equip).values();
      } catch (RuntimeException failure) {
        log.debug("StatusCalculator fallback for {}: {}", profile.characterId(), failure.getMessage());
      }
    }
    return buildFallbackStats(profile, appearance, equip);
  }

  private static Map<String, Double> buildFallbackStats(
      TargetProfile profile, AppearanceSnapshot appearance, EquipmentSnapshot equipment) {
    Map<String, Double> stats = new TreeMap<>();
    double attack = 120.0 + profile.level() * 35.0;
    double maxHp = 800.0 + profile.level() * 140.0;
    double tierPower = profile.level() * 100.0;
    if (appearance != null) {
      for (var part : appearance.displayedParts()) {
        attack += 25.0 + part.enhanceLevel() * 18.0;
        tierPower += 50.0 + part.enhanceLevel() * 20.0;
      }
      appearance.wardrobeBonuses().totalBonuses().forEach((k, v) -> stats.merge(k, v, Double::sum));
    } else if (equipment != null) {
      for (var item : equipment.items()) {
        double gearAtk = item.panelAttackPower() == null ? 25.0 : item.panelAttackPower();
        attack += gearAtk + item.enhanceLevel() * 18.0;
        tierPower += 50.0 + item.enhanceLevel() * 20.0;
      }
    }
    stats.merge("AttackPower", attack, Double::sum);
    stats.merge("MaxHp", maxHp, Double::sum);
    stats.merge("TierAttackPower", tierPower, Double::sum);
    stats.putIfAbsent("Viability", maxHp);
    if (profile.baseStatusRate() > 0.0F) {
      stats.put("IncreasedAttackPowerRateByBaseStatus", (double) profile.baseStatusRate());
    }
    return stats;
  }

  private static float computeCombatPower(
      Database db, TargetProfile profile, Map<String, Double> stats) {
    try {
      float power = new StageCombatPowerCalculator(db).calculate(profile.classType(), profile.level(), stats);
      if (Float.isFinite(power) && power > 0.0F) {
        return power;
      }
    } catch (RuntimeException failure) {
      log.debug("CombatPower fallback for {}: {}", profile.characterId(), failure.getMessage());
    }
    return stats.getOrDefault("AttackPower", 0.0).floatValue();
  }

  private static String resolveClassType(Connection conn, int classId) throws SQLException {
    if (TradeModels.tableExists(conn, "ClassInfo")) {
      String sql = "SELECT Id FROM ClassInfo WHERE ClassType = ? OR CAST(ClassType AS INTEGER) = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, String.valueOf(classId));
        ps.setInt(2, classId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
            return rs.getString(1);
          }
        }
      }
    }
    return classId > 0 ? "Class_" + classId : "UNKNOWN";
  }

  private static long[] readVipInfo(Connection conn, int charId, long accountId) throws SQLException {
    long[] charVip = queryScalar(conn, "character_vip",
        "SELECT COALESCE(vip_point, 0), COALESCE(vip_step, 0) FROM character_vip WHERE character_id = ? LIMIT 1",
        charId, null, rs -> new long[] {rs.getLong(1), rs.getLong(2)});
    if (charVip != null) {
      return charVip;
    }
    if (accountId > 0L && TradeModels.tableExists(conn, "account_vip")) {
      String stepCol = TradeModels.columnExists(conn, "account_vip", "vip_step")
          ? "COALESCE(vip_step, 0)" : "0";
      long[] acctVip = queryScalar(conn, "account_vip",
          "SELECT COALESCE(vip_point, 0), " + stepCol + " FROM account_vip WHERE account_id = ? LIMIT 1",
          accountId, null, rs -> new long[] {rs.getLong(1), rs.getLong(2)});
      if (acctVip != null) {
        return acctVip;
      }
    }
    return new long[] {0L, 0L};
  }

  private static List<CustomPart> readCustomParts(Connection conn, int charId) throws SQLException {
    List<CustomPart> parts = queryList(conn, "character_protocol_customizing",
        "SELECT part_type, mesh_index, color1_index, color2_index FROM character_protocol_customizing"
            + " WHERE character_id = ? ORDER BY CASE part_type WHEN 'HEAD' THEN 0 WHEN 'UPPER' THEN 1"
            + " WHEN 'LOWER' THEN 2 WHEN 'HAND' THEN 3 WHEN 'FOOT' THEN 4 WHEN 'FACE' THEN 5"
            + " WHEN 'EYE' THEN 6 ELSE 7 END",
        charId, rs -> new CustomPart(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
    if (!parts.isEmpty() || !TradeModels.columnExists(conn, "game_character", "part_head")) {
      return parts;
    }
    String sql = "SELECT part_head, part_upper, part_lower, part_hand, part_foot, part_face, part_eye,"
        + " color_head, color_upper, color_lower, color_hand, color_foot, color_face, color_eye"
        + " FROM game_character WHERE id = ? LIMIT 1";
    return queryScalar(conn, "game_character", sql, charId, List.of(), rs -> {
      List<CustomPart> out = new ArrayList<>(PART_NAMES.length);
      for (int i = 0; i < PART_NAMES.length; i++) {
        out.add(new CustomPart(PART_NAMES[i], rs.getInt(1 + i), rs.getInt(8 + i), 0));
      }
      return out;
    });
  }

  private static List<Integer> readUnlockedSlots(Connection conn, int charId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_quest_equip_unlock")) {
      return List.of();
    }
    if (TradeModels.tableExists(conn, "quest_equip_part_enum")) {
      return queryList(conn, "character_quest_equip_unlock",
          "SELECT COALESCE(m.wire_value, 100) FROM character_quest_equip_unlock e"
              + " LEFT JOIN quest_equip_part_enum m ON m.name = e.equip_part"
              + " WHERE e.character_id = ? ORDER BY COALESCE(m.wire_value, 999), e.equip_part",
          charId, rs -> rs.getInt(1));
    }
    List<String> parts = queryList(conn, "character_quest_equip_unlock",
        "SELECT equip_part FROM character_quest_equip_unlock WHERE character_id = ? ORDER BY equip_part",
        charId, rs -> rs.getString(1));
    List<Integer> slots = new ArrayList<>(parts.size());
    for (int i = 0; i < parts.size(); i++) {
      slots.add(i);
    }
    return slots;
  }

  private static List<String> readSelectedTitles(Connection conn, int charId) throws SQLException {
    if (!hasAllTables(conn, "p4_selected_title", "character_quest_title")) {
      return List.of();
    }
    if (!TradeModels.tableExists(conn, "quest_title_definition")) {
      return queryList(conn, "p4_selected_title",
          "SELECT t.title_id FROM p4_selected_title s JOIN character_quest_title t"
              + " ON t.oid = s.oid AND t.character_id = s.character_id WHERE s.character_id = ? ORDER BY s.slot",
          charId, rs -> rs.getString(1));
    }
    boolean hasMeta = TradeModels.tableExists(conn, "character_quest_title_meta");
    long nowSec = Instant.now().getEpochSecond();
    List<String[]> rows = queryList(conn, "p4_selected_title",
        "SELECT t.title_id, d.definition_xml FROM p4_selected_title s"
            + " JOIN character_quest_title t ON t.oid = s.oid AND t.character_id = s.character_id"
            + " JOIN quest_title_definition d ON d.title_id = t.title_id WHERE s.character_id = ? ORDER BY s.slot",
        charId, rs -> new String[] {rs.getString(1), rs.getString(2)});
    List<String> titles = new ArrayList<>();
    for (String[] row : rows) {
      Long expiresAt = readTitleExpiry(conn, hasMeta, charId, row[0]);
      if (TitleSelection.evaluateTitle(row[1], expiresAt, nowSec).active()) {
        titles.add(row[0]);
      }
    }
    return titles;
  }

  private static Long readTitleExpiry(
      Connection conn, boolean hasMeta, int charId, String titleId) throws SQLException {
    if (!hasMeta) {
      return null;
    }
    String sql = "SELECT expires_at FROM character_quest_title_meta WHERE character_id = ? AND title_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, titleId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static Map<Integer, Integer> readTolerances(Connection conn, int charId) throws SQLException {
    List<int[]> rows = queryList(conn, "character_tolerance",
        "SELECT tolerance_type, tolerance_value FROM character_tolerance WHERE character_id = ? ORDER BY tolerance_type",
        charId, rs -> new int[] {rs.getInt(1), rs.getInt(2)});
    Map<Integer, Integer> tolerances = new LinkedHashMap<>(rows.size());
    for (int[] row : rows) {
      tolerances.put(row[0], row[1]);
    }
    return tolerances;
  }

  private static <T> T queryScalar(
      Connection conn, String table, String sql, long param, T fallback, RowReader<T> reader)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return fallback;
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? reader.read(rs) : fallback;
      }
    }
  }

  private static <T> List<T> queryList(
      Connection conn, String table, String sql, long param, RowReader<T> reader)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return List.of();
    }
    List<T> results = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          results.add(reader.read(rs));
        }
      }
    }
    return results;
  }

  private static boolean hasAllTables(Connection conn, String... tables) throws SQLException {
    for (String table : tables) {
      if (!TradeModels.tableExists(conn, table)) {
        return false;
      }
    }
    return true;
  }

  private static String resolveResourceRoot(Database db) {
    String configured = System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, "");
    if (!configured.isBlank()) {
      return configured;
    }
    Path minimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    return Files.isDirectory(minimal)
        ? minimal.toString()
        : db.file().getParent().resolve("../../Resource").normalize().toString();
  }

  private static int parseIntSafe(String raw) {
    try {
      return Integer.parseInt(raw.trim());
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
