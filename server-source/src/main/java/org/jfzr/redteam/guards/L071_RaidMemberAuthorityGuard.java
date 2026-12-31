// 【模块职责】提供团本 0x57F0 服务端权威面板回填、0xA120 候战村地图核验、缺表拒入与断线延迟成员踢人禁权防线胶囊。
// 【上游入口与下游输出】供 RaidInstanceService / RaidInstanceStore 接线或独立调用；读写 raid_member 并校验 game_character、rank_combat_power 与 Session。
// 【线程模型与不变量】无状态纯函数工具类，复用调用方连接/事务；缺表、缺行、越界、非候战村或 is_delayed!=0 一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单、阈值或表映射后须执行 python3 server-source/build.py 与 L071_RaidAuthorityFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidEntryRequirement;
import org.jfzr.session.Session;

/**
 * L071 团本权威面板、候战村白名单、缺表拒入与断线成员踢人禁权防线胶囊。
 */
public final class L071_RaidMemberAuthorityGuard {
  public static final int MIN_LEVEL = 1;
  public static final int MAX_LEVEL = 200;
  public static final long MIN_VILLAGE_DPS = 0L;
  public static final long MAX_VILLAGE_DPS = 1_000_000_000_000L;
  public static final int MIN_OVER_POWER = 0;
  public static final int MAX_OVER_POWER = 100_000_000;
  public static final int DEFAULT_MIN_LEVEL = 60;
  public static final long DEFAULT_MIN_OVER_POWER = 10_000L;
  public static final EntryPolicy DEFAULT_ENTRY_POLICY = EntryPolicy.STRICT_REQUIRE_PROFILE;

  public static final Set<String> DEFAULT_WAITING_VILLAGE_WHITELIST = buildDefaultWhitelist();

  private L071_RaidMemberAuthorityGuard() {}

  /** 0x57F0 经服务端权威校验回填后的成员面板结果。 */
  public record AuthoritativeProfile(
      boolean valid, int level, long villageDps, int overPower, String reason) {}

  /** 0xA120 / 0x535F 候战村地图与会话核验决策。 */
  public record WaitingVillageDecision(
      boolean allowed, String currentStage, String expectedWaitingVillage, String reason) {}

  /** handleKickMember / handleAnswerKick 断线延迟成员鉴权决策。 */
  public record KickAuthorityDecision(boolean allowed, boolean isDelayed, String reason) {}

  private static Set<String> buildDefaultWhitelist() {
    Set<String> set = new LinkedHashSet<>();
    for (int i = 1; i <= 7; i++) {
      String region = String.format("RgRd%02d", i);
      set.add(SoloRaidDirector.resolveRegionSpec(region).waitingVillageId());
    }
    return Set.copyOf(set);
  }

  /** 返回默认缺表拒入策略（STRICT_REQUIRE_PROFILE）。 */
  public static EntryPolicy defaultEntryPolicy() {
    return DEFAULT_ENTRY_POLICY;
  }

  /** 将 null 或 STRICT 升级为缺表拒入的 STRICT_REQUIRE_PROFILE，仅显式 LEGACY 时放行。 */
  public static EntryPolicy resolveEffectivePolicy(EntryPolicy requested) {
    if (requested == EntryPolicy.LEGACY) {
      return EntryPolicy.LEGACY;
    }
    return EntryPolicy.STRICT_REQUIRE_PROFILE;
  }

  /**
   * 0x57F0 服务端权威回填：完全忽略客户端提交的 rawLevel 与 rawOverPower，
   * 强制从 game_character.level 与 rank_combat_power.combat_power 读取并校验非负合法范围。
   */
  public static AuthoritativeProfile resolveAuthoritativeProfile(
      Connection conn,
      int characterId,
      long rawLevelIgnored,
      long rawDps,
      long rawOverPowerIgnored)
      throws SQLException {
    if (conn == null || characterId <= 0) {
      return invalidProfile("INVALID_PARAMETERS");
    }
    if (!hasTableAndColumn(conn, "game_character", "level")) {
      return invalidProfile("MISSING_GAME_CHARACTER_TABLE");
    }
    if (!hasTableAndColumn(conn, "rank_combat_power", "combat_power")) {
      return invalidProfile("MISSING_RANK_COMBAT_POWER_TABLE");
    }
    Integer dbLevel = queryCharacterLevel(conn, characterId);
    if (dbLevel == null || dbLevel < MIN_LEVEL || dbLevel > MAX_LEVEL) {
      return invalidProfile("INVALID_AUTHORITATIVE_LEVEL");
    }
    Long dbOverPower = queryCharacterOverPower(conn, characterId);
    if (dbOverPower == null || dbOverPower < MIN_OVER_POWER || dbOverPower > MAX_OVER_POWER) {
      return invalidProfile("INVALID_AUTHORITATIVE_OVERPOWER");
    }
    long safeDps = clampVillageDps(rawDps);
    return new AuthoritativeProfile(true, dbLevel, safeDps, dbOverPower.intValue(), "OK");
  }

  /**
   * 解析 0x57F0 报文并强制以服务端权威等级/战力覆写 raid_member，绝不改写 is_ready 与 in_waiting_village。
   */
  public static AuthoritativeProfile applyAuthoritativeProfileUpdate(
      Connection conn, int raidSerial, int characterId, byte[] body) throws SQLException {
    if (conn == null || raidSerial <= 0 || characterId <= 0) {
      return invalidProfile("INVALID_PARAMETERS");
    }
    if (!tableExists(conn, "raid_member") || !isMember(conn, raidSerial, characterId)) {
      return invalidProfile("NOT_A_RAID_MEMBER");
    }
    long rawLevel = 0L;
    long rawDps = 0L;
    long rawOverPower = 0L;
    if (body != null && body.length >= 16) {
      PacketReader reader = new PacketReader(body);
      rawLevel = reader.u32();
      rawDps = reader.u64();
      rawOverPower = reader.u32();
    }
    AuthoritativeProfile profile =
        resolveAuthoritativeProfile(conn, characterId, rawLevel, rawDps, rawOverPower);
    if (!profile.valid()) {
      return profile;
    }
    String sql =
        "UPDATE raid_member SET level=?, village_dps=?, over_power=? "
            + "WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, profile.level());
      ps.setLong(2, profile.villageDps());
      ps.setInt(3, profile.overPower());
      ps.setInt(4, raidSerial);
      ps.setInt(5, characterId);
      if (ps.executeUpdate() != 1) {
        return invalidProfile("MEMBER_UPDATE_FAILED");
      }
    }
    return profile;
  }

  /**
   * 0xA120 候战村地图核验：要求调用方传入非空 Session，且 session.villageEntry()==true、
   * session.currentStage() 属于配置候战村白名单。
   */
  public static WaitingVillageDecision verifyWaitingVillageSession(
      Session session, String regionId, Set<String> configuredWhitelist) {
    String expected = resolveExpectedWaitingVillage(regionId);
    if (session == null) {
      return new WaitingVillageDecision(false, "", expected, "SESSION_REQUIRED");
    }
    String rawStage = session.currentStage();
    String stage = rawStage == null ? "" : rawStage.trim();
    if (!session.villageEntry()) {
      return new WaitingVillageDecision(false, stage, expected, "NOT_IN_VILLAGE_ENTRY");
    }
    if (stage.isEmpty()) {
      return new WaitingVillageDecision(false, stage, expected, "EMPTY_CURRENT_STAGE");
    }
    Set<String> whitelist = resolveEffectiveWhitelist(regionId, configuredWhitelist);
    if (!whitelist.contains(stage)) {
      return new WaitingVillageDecision(false, stage, expected, "STAGE_NOT_IN_WAITING_WHITELIST");
    }
    return new WaitingVillageDecision(true, stage, expected, "OK");
  }

  /** 使用区域默认候战村白名单核验 Session 是否位于候战村。 */
  public static WaitingVillageDecision verifyWaitingVillageSession(
      Session session, String regionId) {
    return verifyWaitingVillageSession(session, regionId, null);
  }

  /**
   * 执行 0xA120（joining=true）或 0x535F（joining=false）候战村标志更新；
   * joining=true 时必须通过 Session 候战村白名单核验，否则拒绝置位 in_waiting_village。
   */
  public static WaitingVillageDecision applyWaitingVillageFlag(
      Connection conn,
      int raidSerial,
      int characterId,
      Session session,
      boolean joining,
      Set<String> configuredWhitelist)
      throws SQLException {
    if (conn == null || raidSerial <= 0 || characterId <= 0) {
      return new WaitingVillageDecision(false, "", "", "INVALID_PARAMETERS");
    }
    if (!tableExists(conn, "raid_instance") || !tableExists(conn, "raid_member")) {
      return new WaitingVillageDecision(false, "", "", "MISSING_RAID_TABLES");
    }
    String[] stateAndRegion = loadRaidStateAndRegion(conn, raidSerial);
    if (stateAndRegion == null || !"RECRUITING".equals(stateAndRegion[0])) {
      return new WaitingVillageDecision(false, "", "", "RAID_NOT_RECRUITING");
    }
    if (!isMember(conn, raidSerial, characterId)) {
      return new WaitingVillageDecision(false, "", "", "NOT_A_RAID_MEMBER");
    }
    if (joining) {
      WaitingVillageDecision check =
          verifyJoiningSessionForCharacter(session, characterId, stateAndRegion[1], configuredWhitelist);
      if (!check.allowed()) {
        return check;
      }
      updateWaitingVillageFlag(conn, raidSerial, characterId, true);
      return check;
    }
    updateWaitingVillageFlag(conn, raidSerial, characterId, false);
    String stage = session != null && session.currentStage() != null ? session.currentStage().trim() : "";
    return new WaitingVillageDecision(true, stage, resolveExpectedWaitingVillage(stateAndRegion[1]), "OK");
  }

  /**
   * 缺表 fail-closed 准入校验：默认升级为 STRICT_REQUIRE_PROFILE，
   * 缺少 game_character / rank_combat_power 表、列、角色行或数值越界/不足一律拒入。
   */
  public static RaidActionResult validateEntryFailClosed(
      Connection conn, int characterId, String regionId, EntryPolicy policy) throws SQLException {
    EntryPolicy effective = resolveEffectivePolicy(policy);
    if (effective == EntryPolicy.LEGACY) {
      return new RaidActionResult(true, 0, RaidInstanceService.COND_OK, "");
    }
    if (conn == null || characterId <= 0) {
      return failResult(RaidInstanceService.COND_INVALID_STATE, "Invalid raid entry parameters");
    }
    RaidEntryRequirement req = loadEntryRequirement(conn, regionId);
    RaidActionResult levelCheck = checkLevelFailClosed(conn, characterId, req.minLevel());
    if (!levelCheck.success()) {
      return levelCheck;
    }
    return checkOverPowerFailClosed(conn, characterId, req.minOverPower());
  }

  /** 校验 handleKickMember 发起者必须为团内非断线延迟成员（is_delayed == 0）。 */
  public static KickAuthorityDecision authorizeKickInitiator(
      Connection conn, int raidSerial, int actorId) throws SQLException {
    return checkActiveNotDelayedMember(conn, raidSerial, actorId, "DELAYED_INITIATOR_FORBIDDEN");
  }

  /** 校验 handleAnswerKick 投票者必须为团内非目标且非断线延迟成员（is_delayed == 0）。 */
  public static KickAuthorityDecision authorizeKickVoter(
      Connection conn, int raidSerial, int voterId, int targetId) throws SQLException {
    if (targetId <= 0 || voterId == targetId) {
      return new KickAuthorityDecision(false, false, "SELF_OR_INVALID_TARGET_VOTE");
    }
    return checkActiveNotDelayedMember(conn, raidSerial, voterId, "DELAYED_VOTER_FORBIDDEN");
  }

  /**
   * handleKickMember 守卫入口：先在事务内校验发起者 is_delayed == 0，再委派 RaidInstanceService.handlePacket。
   */
  public static KickAuthorityDecision handleGuardedKickMember(
      P12WaveStateDao dao, int actorId, Session session, byte[] body, Map<String, Object> overrides) {
    if (dao == null || overrides == null || actorId <= 0 || body == null) {
      return denyKick(overrides, false, "INVALID_PARAMETERS", false);
    }
    KickAuthorityDecision decision = dao.runAtomic(false, conn -> {
      int active = findActiveRaid(conn, actorId);
      return active <= 0
          ? new KickAuthorityDecision(false, false, "NO_ACTIVE_RAID")
          : authorizeKickInitiator(conn, active, actorId);
    });
    if (!decision.allowed()) {
      return denyKick(overrides, decision.isDelayed(), decision.reason(), false);
    }
    RaidInstanceService.handlePacket(
        dao, actorId, session, new Packet(RaidInstanceService.OP_KICK_MEMBER, body), overrides);
    return decision;
  }

  /**
   * handleAnswerKick 守卫入口：先在事务内校验投票者非目标且 is_delayed == 0，再委派 RaidInstanceService.handlePacket。
   */
  public static KickAuthorityDecision handleGuardedAnswerKick(
      P12WaveStateDao dao, int voterId, Session session, byte[] body, Map<String, Object> overrides) {
    if (dao == null || overrides == null || voterId <= 0 || body == null || body.length < 1) {
      return denyKick(overrides, false, "INVALID_PARAMETERS", true);
    }
    KickAuthorityDecision decision = dao.runAtomic(false, conn -> {
      int active = findActiveRaid(conn, voterId);
      if (active <= 0) {
        return new KickAuthorityDecision(false, false, "NO_ACTIVE_RAID");
      }
      int targetId = queryVoteTargetId(conn, active);
      return targetId <= 0
          ? new KickAuthorityDecision(false, false, "NO_ACTIVE_KICK_VOTE")
          : authorizeKickVoter(conn, active, voterId, targetId);
    });
    if (!decision.allowed()) {
      return denyKick(overrides, decision.isDelayed(), decision.reason(), true);
    }
    RaidInstanceService.handlePacket(
        dao, voterId, session, new Packet(RaidInstanceService.OP_ANSWER_KICK, body), overrides);
    return decision;
  }

  private static KickAuthorityDecision denyKick(
      Map<String, Object> overrides, boolean delayed, String reason, boolean includeVoteResult) {
    if (overrides != null) {
      overrides.put("Result", 1);
      if (includeVoteResult) {
        overrides.put("VoteResult", 0);
      }
      overrides.put("OidPlayer", 0L);
    }
    return new KickAuthorityDecision(false, delayed, reason);
  }

  private static WaitingVillageDecision verifyJoiningSessionForCharacter(
      Session session, int characterId, String regionId, Set<String> configuredWhitelist) {
    if (session != null && session.characterId() > 0 && session.characterId() != characterId) {
      String stage = session.currentStage() == null ? "" : session.currentStage().trim();
      return new WaitingVillageDecision(
          false, stage, resolveExpectedWaitingVillage(regionId), "SESSION_CHARACTER_MISMATCH");
    }
    return verifyWaitingVillageSession(session, regionId, configuredWhitelist);
  }

  private static Set<String> resolveEffectiveWhitelist(
      String regionId, Set<String> configuredWhitelist) {
    if (configuredWhitelist != null && !configuredWhitelist.isEmpty()) {
      return configuredWhitelist;
    }
    String expected = resolveExpectedWaitingVillage(regionId);
    if (!expected.isEmpty()) {
      return Set.of(expected);
    }
    return DEFAULT_WAITING_VILLAGE_WHITELIST;
  }

  private static String resolveExpectedWaitingVillage(String regionId) {
    if (regionId == null || regionId.isBlank()) {
      return "";
    }
    return SoloRaidDirector.resolveRegionSpec(regionId).waitingVillageId();
  }

  private static KickAuthorityDecision checkActiveNotDelayedMember(
      Connection conn, int raidSerial, int characterId, String delayedReason) throws SQLException {
    if (conn == null || raidSerial <= 0 || characterId <= 0) {
      return new KickAuthorityDecision(false, false, "INVALID_PARAMETERS");
    }
    if (!hasTableAndColumn(conn, "raid_member", "is_delayed")) {
      return new KickAuthorityDecision(false, false, "MISSING_RAID_MEMBER_DELAYED_COLUMN");
    }
    String sql = "SELECT is_delayed FROM raid_member WHERE raid_serial=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new KickAuthorityDecision(false, false, "NOT_A_RAID_MEMBER");
        }
        int delayed = rs.getInt(1);
        if (delayed != 0) {
          return new KickAuthorityDecision(false, true, delayedReason);
        }
        return new KickAuthorityDecision(true, false, "OK");
      }
    }
  }

  private static RaidActionResult checkLevelFailClosed(
      Connection conn, int characterId, int minLevel) throws SQLException {
    if (!hasTableAndColumn(conn, "game_character", "level")) {
      return failResult(RaidInstanceService.COND_LEVEL_TOO_LOW, "Missing game_character.level");
    }
    Integer actual = querySingleInt(conn, "SELECT level FROM game_character WHERE id=? LIMIT 1", characterId);
    if (actual == null || actual < MIN_LEVEL || actual > MAX_LEVEL) {
      return failResult(RaidInstanceService.COND_LEVEL_TOO_LOW, "Invalid game_character.level");
    }
    if (actual < minLevel) {
      return failResult(RaidInstanceService.COND_LEVEL_TOO_LOW, "Level " + actual + " < " + minLevel);
    }
    return new RaidActionResult(true, 0, RaidInstanceService.COND_OK, "");
  }

  private static RaidActionResult checkOverPowerFailClosed(
      Connection conn, int characterId, long minOverPower) throws SQLException {
    if (!hasTableAndColumn(conn, "rank_combat_power", "combat_power")) {
      return failResult(RaidInstanceService.COND_OVERPOWER_TOO_LOW, "Missing rank_combat_power.combat_power");
    }
    Long actual = queryCharacterOverPower(conn, characterId);
    if (actual == null || actual < MIN_OVER_POWER || actual > MAX_OVER_POWER) {
      return failResult(RaidInstanceService.COND_OVERPOWER_TOO_LOW, "Invalid rank_combat_power.combat_power");
    }
    if (actual < minOverPower) {
      return failResult(
          RaidInstanceService.COND_OVERPOWER_TOO_LOW, "OverPower " + actual + " < " + minOverPower);
    }
    return new RaidActionResult(true, 0, RaidInstanceService.COND_OK, "");
  }

  private static RaidEntryRequirement loadEntryRequirement(Connection conn, String regionId)
      throws SQLException {
    if (regionId == null || regionId.isBlank() || !tableExists(conn, "raid_entry_rule")) {
      return new RaidEntryRequirement(DEFAULT_MIN_LEVEL, DEFAULT_MIN_OVER_POWER);
    }
    String sql = "SELECT min_level, min_overpower FROM raid_entry_rule WHERE region_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, regionId.trim());
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new RaidEntryRequirement(Math.max(MIN_LEVEL, rs.getInt(1)), Math.max(0L, rs.getLong(2)));
        }
      }
    }
    return new RaidEntryRequirement(DEFAULT_MIN_LEVEL, DEFAULT_MIN_OVER_POWER);
  }

  private static void updateWaitingVillageFlag(
      Connection conn, int raidSerial, int characterId, boolean inWaiting) throws SQLException {
    String sql = "UPDATE raid_member SET in_waiting_village=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, inWaiting ? 1 : 0);
      ps.setInt(2, raidSerial);
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  private static String[] loadRaidStateAndRegion(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT state, region_id FROM raid_instance WHERE raid_serial=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new String[] {rs.getString(1), rs.getString(2)} : null;
      }
    }
  }

  private static int findActiveRaid(Connection conn, int characterId) throws SQLException {
    if (!tableExists(conn, "raid_instance") || !tableExists(conn, "raid_member")) {
      return 0;
    }
    String sql =
        "SELECT r.raid_serial FROM raid_instance r JOIN raid_member m ON m.raid_serial=r.raid_serial "
            + "WHERE m.character_id=? AND r.state NOT IN ('CLEARED','DISBANDED') "
            + "ORDER BY r.raid_serial DESC LIMIT 1";
    Integer val = querySingleInt(conn, sql, characterId);
    return val == null ? 0 : val;
  }

  private static int queryVoteTargetId(Connection conn, int raidSerial) throws SQLException {
    if (!tableExists(conn, "raid_kick_vote")) {
      return 0;
    }
    Integer val = querySingleInt(conn, "SELECT target_id FROM raid_kick_vote WHERE raid_serial=? LIMIT 1", raidSerial);
    return val == null ? 0 : val;
  }

  private static boolean isMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Integer queryCharacterLevel(Connection conn, int characterId) throws SQLException {
    return querySingleInt(conn, "SELECT level FROM game_character WHERE id=? LIMIT 1", characterId);
  }

  private static Long queryCharacterOverPower(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT combat_power FROM rank_combat_power WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long val = rs.getLong(1);
        return rs.wasNull() ? null : val;
      }
    }
  }

  private static Integer querySingleInt(Connection conn, String sql, int param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int val = rs.getInt(1);
        return rs.wasNull() ? null : val;
      }
    }
  }

  private static boolean hasTableAndColumn(Connection conn, String table, String column)
      throws SQLException {
    return tableExists(conn, table) && TradeModels.columnExists(conn, table, column);
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long clampVillageDps(long rawDps) {
    return rawDps < MIN_VILLAGE_DPS ? MIN_VILLAGE_DPS : Math.min(rawDps, MAX_VILLAGE_DPS);
  }

  private static AuthoritativeProfile invalidProfile(String reason) {
    return new AuthoritativeProfile(false, 0, 0L, 0, reason);
  }

  private static RaidActionResult failResult(int conditionResult, String message) {
    return new RaidActionResult(false, 0, conditionResult, message);
  }
}
