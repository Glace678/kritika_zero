/* 【模块职责】处理角色只读查询路由：旧技能快捷栏（0x4009）、推荐技能（0x837F）与副本许可（0xA84E）。
 * 【上游入口与下游输出】P12ProgressionMiscService 派发；只读查询 character_skill/ClassInfo 或复用 StageLicenseDao。
 * 【线程模型与不变量】所有查询先验角色归属与表可用性，绝不写入 p12_progression_state 假计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更编码或查询逻辑后运行 ActorMiscRoutesRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

final class ActorQueryRoutesService {
  static final int SKILL_LEVEL_DATA_TYPE16 = OpcodeHash.hash16("Apple::SkillLevelData");
  static final int STAGE_LICENSE_VALUE_TYPE16 = 63039;
  private static final int MAX_RECOMMAND_SKILLS = 16;

  private record SkillEntry(String skillId, int level, Integer slotOrder) {}
  private record CharacterProfile(int classId, int level) {}
  private record LicenseReadPlan(boolean useDaoRefresh, boolean hasDirectTables) {}

  private ActorQueryRoutesService() {}

  static void requestLicenses(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    new SocialBody(decoded).done();
    long accountId = requireSelectedActor(characterId, clientSession);

    LicenseReadPlan plan = stateDao.runRead(conn -> {
      requireCharacterProfile(conn, characterId, accountId);
      boolean daoReady = hasAllTables(
          conn,
          "ClassInfo",
          "StageInfo",
          "stage_default_license",
          "gameplay_setting",
          "character_stage_license",
          "stage_difficulty_enum",
          "character_quest",
          "quest_stage_license_grant");
      boolean directReady = hasAllTables(conn, "character_stage_license", "stage_difficulty_enum");
      return new LicenseReadPlan(daoReady, directReady);
    });
    require(plan.useDaoRefresh() || plan.hasDirectTables(), "stage license tables unavailable");

    List<StageLicenseDao.License> licenses = plan.useDaoRefresh()
        ? new StageLicenseDao(stateDao.database()).refresh(characterId)
        : stateDao.runRead(conn -> readLicensesDirect(conn, characterId));
    overrides.put("Licenses", encodeLicenses(licenses));
  }

  static void oldSkillsAndQuickSlots(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int skillTab = body.number();
    body.done();
    long accountId = requireSelectedActor(characterId, clientSession);
    require(RoleProtocolDefaults.skillSetKeys().contains(skillTab), "unknown skill tab");

    List<SkillEntry> skills = stateDao.runRead(conn -> {
      requireCharacterProfile(conn, characterId, accountId);
      require(tableExists(conn, "character_skill"), "missing character_skill table");
      int activeTab =
          P12ProgressionMiscService.loadSkillTabState(conn, characterId).selectedTabIndex();
      if (skillTab == activeTab) {
        return loadCharacterSkills(conn, characterId);
      }
      return loadSnapshotSkills(conn, characterId, skillTab);
    });

    overrides.put("Result", 0);
    overrides.put("OldSkills", encodeOldSkills(skills));
    overrides.put("OldSkillQuickSlots", encodeQuickSlots(skills));
  }

  static void recommandSkills(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int requestedClassType = body.number();
    body.done();
    long accountId = requireSelectedActor(characterId, clientSession);
    require(requestedClassType >= 0, "invalid class type");

    List<String> recommended = stateDao.runRead(conn -> {
      CharacterProfile profile = requireCharacterProfile(conn, characterId, accountId);
      if (requestedClassType > 0) {
        require(requestedClassType == profile.classId(), "class type mismatch");
      }
      return resolveRecommendedSkills(conn, characterId, profile);
    });

    overrides.put("Result", 0);
    overrides.put("RecommandSkillList", encodeStringArray(recommended));
  }

  private static long requireSelectedActor(int characterId, Session clientSession) {
    require(clientSession != null && clientSession.accountId() > 0L, "missing authenticated account");
    require(characterId > 0 && clientSession.characterId() == characterId, "no selected actor");
    return clientSession.accountId();
  }

  private static CharacterProfile requireCharacterProfile(
      Connection conn, int characterId, long accountId) throws SQLException {
    require(tableExists(conn, "game_character"), "missing game_character table");
    String sql =
        "SELECT class_id, level FROM game_character "
            + "WHERE id = ? AND account_id = ? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        require(rows.next(), "character not owned by session");
        return new CharacterProfile(rows.getInt(1), Math.max(1, rows.getInt(2)));
      }
    }
  }

  private static List<StageLicenseDao.License> readLicensesDirect(
      Connection conn, int characterId) throws SQLException {
    Map<String, StageLicenseDao.License> ordered = new TreeMap<>();
    String sql =
        "SELECT l.stage_id, l.difficulty, e.wire_value, l.oid, l.license_type "
            + "FROM character_stage_license l "
            + "JOIN stage_difficulty_enum e ON e.name = l.difficulty "
            + "WHERE l.character_id = ? ORDER BY e.wire_value, l.oid";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          ordered.put(
              rows.getString(1),
              new StageLicenseDao.License(
                  rows.getString(1),
                  rows.getString(2),
                  rows.getInt(3),
                  rows.getLong(4),
                  rows.getInt(5)));
        }
      }
    }
    return List.copyOf(ordered.values());
  }

  private static List<SkillEntry> loadCharacterSkills(Connection conn, int characterId)
      throws SQLException {
    String sql =
        "SELECT skill_id, level, slot_order FROM character_skill "
            + "WHERE character_id = ? AND level > 0 "
            + "ORDER BY COALESCE(slot_order, 999999), skill_id";
    List<SkillEntry> entries = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          Integer slotOrder = rows.getObject(3) == null ? null : rows.getInt(3);
          entries.add(new SkillEntry(rows.getString(1), rows.getInt(2), slotOrder));
        }
      }
    }
    return entries;
  }

  private static List<SkillEntry> loadSnapshotSkills(
      Connection conn, int characterId, int skillTab) throws SQLException {
    if (!tableExists(conn, SkillTabSnapshotStore.TABLE_NAME)) {
      return List.of();
    }
    String sql =
        "SELECT skill_id, level, slot_order FROM " + SkillTabSnapshotStore.TABLE_NAME
            + " WHERE character_id = ? AND skill_tab_index = ? AND level > 0 "
            + "ORDER BY COALESCE(slot_order, 999999), skill_id";
    List<SkillEntry> entries = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, skillTab);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          Integer slotOrder = rows.getObject(3) == null ? null : rows.getInt(3);
          entries.add(new SkillEntry(rows.getString(1), rows.getInt(2), slotOrder));
        }
      }
    }
    return entries;
  }

  private static List<String> resolveRecommendedSkills(
      Connection conn, int characterId, CharacterProfile profile) throws SQLException {
    String classCode = resolveClassCode(conn, profile.classId());
    if (classCode != null && tableExists(conn, "Skill")) {
      List<String> fromSkillTable = querySkillsByClassAndLevel(conn, classCode, profile.level());
      if (!fromSkillTable.isEmpty()) {
        return fromSkillTable;
      }
    }
    if (classCode != null && tableExists(conn, "class_skill")) {
      List<String> fromClassSkill = queryClassSkillDefaults(conn, classCode);
      if (!fromClassSkill.isEmpty()) {
        return fromClassSkill;
      }
    }
    if (tableExists(conn, "character_skill")) {
      return loadCharacterSkills(conn, characterId).stream()
          .map(SkillEntry::skillId)
          .limit(MAX_RECOMMAND_SKILLS)
          .toList();
    }
    return List.of();
  }

  private static String resolveClassCode(Connection conn, int classId) throws SQLException {
    if (!tableExists(conn, "ClassInfo")) {
      return null;
    }
    String sql =
        "SELECT Id FROM ClassInfo WHERE CAST(ClassType AS INTEGER) = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, classId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static List<String> querySkillsByClassAndLevel(
      Connection conn, String classCode, int level) throws SQLException {
    String sql =
        "SELECT DISTINCT Id FROM Skill "
            + "WHERE (OwnerClassType = ? OR ('|' || COALESCE(UsableClassTypeList, '') || '|' LIKE '%|' || ? || '|%')) "
            + "AND CAST(COALESCE(NULLIF(SkillDetailInfo_MinLevelToLearn, ''), '1') AS INTEGER) <= ? "
            + "ORDER BY CAST(COALESCE(NULLIF(SkillDetailInfo_MinLevelToLearn, ''), '1') AS INTEGER), Id "
            + "LIMIT ?";
    List<String> result = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, classCode);
      stmt.setString(2, classCode);
      stmt.setInt(3, level);
      stmt.setInt(4, MAX_RECOMMAND_SKILLS);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString(1));
        }
      }
    }
    return result;
  }

  private static List<String> queryClassSkillDefaults(Connection conn, String classCode)
      throws SQLException {
    String sql =
        "SELECT skill_id FROM class_skill WHERE class_code = ? ORDER BY sort_idx, skill_id LIMIT ?";
    List<String> result = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, classCode);
      stmt.setInt(2, MAX_RECOMMAND_SKILLS);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString(1));
        }
      }
    }
    return result;
  }

  private static boolean hasAllTables(Connection conn, String... names) throws SQLException {
    for (String name : names) {
      if (!tableExists(conn, name)) {
        return false;
      }
    }
    return true;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static ContainerPayload encodeLicenses(List<StageLicenseDao.License> licenses) {
    if (licenses.isEmpty()) {
      return ContainerPayload.mapOf(List.of(), 0, STAGE_LICENSE_VALUE_TYPE16);
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(licenses.size());
    for (StageLicenseDao.License license : licenses) {
      byte[] key = RoleListBuilder.wstr(license.stageId());
      byte[] value = new PacketWriter()
          .bytes(RoleListBuilder.wstr(license.difficulty()))
          .u64(license.oid())
          .u32(license.type())
          .toByteArray();
      entries.add(Map.entry(key, value));
    }
    return ContainerPayload.mapOf(entries, 0, STAGE_LICENSE_VALUE_TYPE16);
  }

  private static ContainerPayload encodeOldSkills(List<SkillEntry> skills) {
    if (skills.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(skills.size());
    for (SkillEntry entry : skills) {
      byte[] encoded = new PacketWriter()
          .bytes(RoleListBuilder.wstr(entry.skillId()))
          .u32(entry.level())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, SKILL_LEVEL_DATA_TYPE16);
  }

  private static ContainerPayload encodeQuickSlots(List<SkillEntry> skills) {
    Map<Integer, String> ordered = new TreeMap<>();
    for (SkillEntry entry : skills) {
      if (entry.slotOrder() != null && entry.slotOrder() > 0) {
        ordered.put(entry.slotOrder(), entry.skillId());
      }
    }
    if (ordered.isEmpty()) {
      return ContainerPayload.mapOf(List.of());
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(ordered.size());
    for (Map.Entry<Integer, String> slot : ordered.entrySet()) {
      byte[] key = new PacketWriter().u32(slot.getKey()).toByteArray();
      byte[] value = RoleListBuilder.wstr(slot.getValue());
      entries.add(Map.entry(key, value));
    }
    return ContainerPayload.mapOf(entries);
  }

  private static ContainerPayload encodeStringArray(List<String> values) {
    if (values.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(values.size());
    for (String value : values) {
      items.add(RoleListBuilder.wstr(value));
    }
    return ContainerPayload.arrayOf(items, 0);
  }
}
