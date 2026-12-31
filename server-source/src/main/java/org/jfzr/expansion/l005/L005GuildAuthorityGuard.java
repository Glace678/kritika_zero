// 【模块职责】提供零信任公会权限矩阵评估、0xCA1A 白名单校验、原子落库广播及解散清理能力。
// 【上游入口与下游输出】供公会邀请/申请/技能/治理/0xCA1A 入口调用；读写 guild_management_authority，绝不修改存量核心表。
// 【线程模型与不变量】无状态纯静态工具；只读校验绝不建表或写库，非法 0xCA1A 在任何写库前拒绝并保持零 DB 写入。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改键白名单、掩码或主权核验后运行 L005GuildAuthorityAdversarialTest。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongConsumer;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;

public final class L005GuildAuthorityGuard {
  public static final int AUTH_MASK_MASTER = 0x01;
  public static final int AUTH_MASK_MANAGER = 0x02;
  public static final int AUTH_MASK_NORMAL = 0x04;
  public static final int VALID_MASK_BITS = AUTH_MASK_MASTER | AUTH_MASK_MANAGER | AUTH_MASK_NORMAL;

  public static final int AUTH_KEY_KICK = 1;
  public static final int AUTH_KEY_NOTICE = 2;
  public static final int AUTH_KEY_PROMOTION = 3;
  public static final int AUTH_KEY_RECRUIT = 4;
  public static final int AUTH_KEY_SIEGE = 5;
  public static final int AUTH_KEY_DISTRIBUTE_DIA = 6;
  public static final int AUTH_KEY_MEMO = 7;
  public static final int AUTH_KEY_SKILL_MANAGE = 8;
  public static final int AUTH_KEY_SKILL_RESET = 9;

  public static final String KEY_KICK = "KICK";
  public static final String KEY_NOTICE = "NOTICE";
  public static final String KEY_PROMOTION = "PROMOTION";
  public static final String KEY_RECRUIT = "RECRUIT";
  public static final String KEY_SIEGE = "SIEGE";
  public static final String KEY_DISTRIBUTE_DIA = "DISTRIBUTE_DIA";
  public static final String KEY_MEMO = "MEMO";
  public static final String KEY_SKILL_MANAGE = "SKILL_MANAGE";
  public static final String KEY_SKILL_RESET = "SKILL_RESET";

  private static final int MAX_AUTH_ENTRIES = 64;
  private static final String TABLE_AUTHORITY = "guild_management_authority";
  private static final String DDL_AUTHORITY =
      "CREATE TABLE IF NOT EXISTS guild_management_authority ("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
          + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, authority_key))";

  private static final Map<Integer, String> WHITELIST_KEY_BY_ID;
  private static final Map<String, Integer> WHITELIST_ID_BY_KEY;
  private static final Set<Integer> HIGH_RISK_NO_NORMAL_IDS =
      Set.of(AUTH_KEY_KICK, AUTH_KEY_SKILL_RESET);
  private static final Set<String> HIGH_RISK_NO_NORMAL_KEYS =
      Set.of(KEY_KICK, KEY_SKILL_RESET);

  static {
    Map<Integer, String> byId = new LinkedHashMap<>();
    byId.put(AUTH_KEY_KICK, KEY_KICK);
    byId.put(AUTH_KEY_NOTICE, KEY_NOTICE);
    byId.put(AUTH_KEY_PROMOTION, KEY_PROMOTION);
    byId.put(AUTH_KEY_RECRUIT, KEY_RECRUIT);
    byId.put(AUTH_KEY_SIEGE, KEY_SIEGE);
    byId.put(AUTH_KEY_DISTRIBUTE_DIA, KEY_DISTRIBUTE_DIA);
    byId.put(AUTH_KEY_MEMO, KEY_MEMO);
    byId.put(AUTH_KEY_SKILL_MANAGE, KEY_SKILL_MANAGE);
    byId.put(AUTH_KEY_SKILL_RESET, KEY_SKILL_RESET);
    WHITELIST_KEY_BY_ID = Collections.unmodifiableMap(byId);

    Map<String, Integer> byKey = new LinkedHashMap<>();
    for (Map.Entry<Integer, String> entry : byId.entrySet()) {
      byKey.put(entry.getValue(), entry.getKey());
    }
    WHITELIST_ID_BY_KEY = Collections.unmodifiableMap(byKey);
  }

  public record UpdateResult(
      boolean accepted, String reason, long guildOid, Map<Integer, Integer> persisted) {
    public static UpdateResult rejected(String reason) {
      return new UpdateResult(false, reason, 0L, Map.of());
    }
  }

  private record ActorMembership(long guildOid, long masterCharacterId, String grade) {
    boolean isVerifiedMaster(long actorId) {
      return "MASTER".equals(grade) && masterCharacterId > 0L && masterCharacterId == actorId;
    }
  }

  private L005GuildAuthorityGuard() {}

  public static boolean isAllowedKeyId(int keyId) {
    return WHITELIST_KEY_BY_ID.containsKey(keyId);
  }

  public static String whitelistKeyName(int keyId) {
    return WHITELIST_KEY_BY_ID.get(keyId);
  }

  public static int whitelistKeyId(String keyName) {
    if (keyName == null || keyName.isBlank()) {
      return 0;
    }
    return WHITELIST_ID_BY_KEY.getOrDefault(keyName, 0);
  }

  public static boolean isValidMaskForKey(int keyId, int mask) {
    if (!isAllowedKeyId(keyId)) {
      return false;
    }
    if (mask < 0 || (mask & ~VALID_MASK_BITS) != 0) {
      return false;
    }
    return !HIGH_RISK_NO_NORMAL_IDS.contains(keyId) || (mask & AUTH_MASK_NORMAL) == 0;
  }

  public static Map<Integer, Integer> parseAndValidateAuthorityUpdate(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    reader.u16();
    int secondWord = reader.u16();
    long count;
    if (secondWord == P12BinaryWireCodec.MAP_TYPE_TAG) {
      count = reader.u32();
    } else {
      reader = new PacketReader(body);
      count = reader.u32();
    }
    if (count <= 0L || count > MAX_AUTH_ENTRIES || reader.remaining() != count * 8L) {
      return null;
    }
    TreeMap<Integer, Integer> parsed = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      int keyId = (int) reader.u32();
      int mask = (int) reader.u32();
      if (!isValidMaskForKey(keyId, mask) || parsed.containsKey(keyId)) {
        return null;
      }
      parsed.put(keyId, mask);
    }
    return Collections.unmodifiableMap(parsed);
  }

  public static boolean validateAuthorityEntries(Map<Integer, Integer> entries) {
    if (entries == null || entries.isEmpty() || entries.size() > MAX_AUTH_ENTRIES) {
      return false;
    }
    for (Map.Entry<Integer, Integer> entry : entries.entrySet()) {
      Integer keyId = entry.getKey();
      Integer mask = entry.getValue();
      if (keyId == null || mask == null || !isValidMaskForKey(keyId, mask)) {
        return false;
      }
    }
    return true;
  }

  public static UpdateResult applyAuthorityUpdate(
      Connection conn,
      long expectedGuildOid,
      long actorCharacterId,
      byte[] wireBody,
      long nowMs,
      LongConsumer onGuildBroadcast)
      throws SQLException {
    Map<Integer, Integer> validated = parseAndValidateAuthorityUpdate(wireBody);
    if (validated == null) {
      return UpdateResult.rejected("INVALID_WIRE_OR_WHITELIST");
    }
    return applyAuthorityUpdate(
        conn, expectedGuildOid, actorCharacterId, validated, nowMs, onGuildBroadcast);
  }

  public static UpdateResult applyAuthorityUpdate(
      Connection conn,
      long expectedGuildOid,
      long actorCharacterId,
      Map<Integer, Integer> entries,
      long nowMs,
      LongConsumer onGuildBroadcast)
      throws SQLException {
    if (conn == null || actorCharacterId <= 0L) {
      return UpdateResult.rejected("INVALID_ACTOR");
    }
    if (!validateAuthorityEntries(entries)) {
      return UpdateResult.rejected("INVALID_KEY_OR_MASK");
    }
    long verifiedGuildOid = verifyMasterActor(conn, expectedGuildOid, actorCharacterId);
    if (verifiedGuildOid <= 0L) {
      return UpdateResult.rejected("MASTER_VERIFICATION_FAILED");
    }
    ensureAuthorityTable(conn);
    upsertEntries(conn, verifiedGuildOid, entries, nowMs);
    Map<Integer, Integer> persisted = loadWhitelistedAuthorityMap(conn, verifiedGuildOid);
    if (onGuildBroadcast != null) {
      onGuildBroadcast.accept(verifiedGuildOid);
    }
    return new UpdateResult(true, "OK", verifiedGuildOid, persisted);
  }

  public static boolean canRecruit(Connection conn, long guildOid, long actorId)
      throws SQLException {
    return hasAuthority(conn, guildOid, actorId, KEY_RECRUIT, true);
  }

  public static boolean canManageSkills(Connection conn, long guildOid, long actorId)
      throws SQLException {
    return hasAuthority(conn, guildOid, actorId, KEY_SKILL_MANAGE, true);
  }

  public static boolean canResetSkills(Connection conn, long guildOid, long actorId)
      throws SQLException {
    return hasAuthority(conn, guildOid, actorId, KEY_SKILL_RESET, false);
  }

  public static boolean hasAuthority(
      Connection conn,
      long guildOid,
      long actorId,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    if (conn == null || guildOid <= 0L || actorId <= 0L || whitelistKeyId(authorityKey) <= 0) {
      return false;
    }
    ActorMembership actor = resolveAliveMembership(conn, guildOid, actorId);
    if (actor == null) {
      return false;
    }
    if (actor.isVerifiedMaster(actorId)) {
      return true;
    }
    if (!hasTable(conn, TABLE_AUTHORITY)) {
      return defaultManagerAllowed && "MANAGER".equals(actor.grade());
    }
    Integer persistedMask = queryGrantedMask(conn, guildOid, authorityKey);
    if (persistedMask == null) {
      return defaultManagerAllowed && "MANAGER".equals(actor.grade());
    }
    return evaluatesMask(actor.grade(), authorityKey, persistedMask);
  }

  public static int cleanupDissolvedGuildAuthority(Connection conn, long guildOid)
      throws SQLException {
    if (conn == null || guildOid <= 0L || !hasTable(conn, TABLE_AUTHORITY)) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM guild_management_authority WHERE guild_id=?")) {
      ps.setLong(1, guildOid);
      return ps.executeUpdate();
    }
  }

  public static long verifyMasterActor(
      Connection conn, long expectedGuildOid, long actorCharacterId) throws SQLException {
    if (conn == null || actorCharacterId <= 0L) {
      return 0L;
    }
    if (!hasRequiredCoreTables(conn)) {
      return 0L;
    }
    String sql =
        "SELECT g.id, COALESCE(g.master_character_id,0), m.grade "
            + "FROM guild_member m "
            + "JOIN game_guild g ON g.id=m.guild_id "
            + "JOIN game_character ch ON ch.id=m.character_id "
            + "WHERE m.character_id=? AND g.novice=0 AND "
            + aliveCharacterPredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, actorCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        long guildOid = rs.getLong(1);
        long masterId = rs.getLong(2);
        String grade = rs.getString(3);
        if (!"MASTER".equals(grade) || masterId != actorCharacterId) {
          return 0L;
        }
        if (expectedGuildOid > 0L && guildOid != expectedGuildOid) {
          return 0L;
        }
        return guildOid;
      }
    }
  }

  public static Map<Integer, Integer> loadWhitelistedAuthorityMap(Connection conn, long guildOid)
      throws SQLException {
    if (conn == null || guildOid <= 0L || !hasTable(conn, TABLE_AUTHORITY)) {
      return Map.of();
    }
    TreeMap<Integer, Integer> result = new TreeMap<>();
    String sql =
        "SELECT authority_key, granted_mask FROM guild_management_authority WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int keyId = whitelistKeyId(rs.getString(1));
          int mask = rs.getInt(2);
          if (keyId > 0 && isValidMaskForKey(keyId, mask)) {
            result.put(keyId, mask);
          }
        }
      }
    }
    return Collections.unmodifiableMap(result);
  }

  private static ActorMembership resolveAliveMembership(
      Connection conn, long guildOid, long actorId) throws SQLException {
    if (!hasRequiredCoreTables(conn)) {
      return null;
    }
    String sql =
        "SELECT g.id, COALESCE(g.master_character_id,0), m.grade "
            + "FROM guild_member m "
            + "JOIN game_guild g ON g.id=m.guild_id "
            + "JOIN game_character ch ON ch.id=m.character_id "
            + "WHERE g.id=? AND m.character_id=? AND g.novice=0 AND "
            + aliveCharacterPredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      ps.setLong(2, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActorMembership(rs.getLong(1), rs.getLong(2), rs.getString(3));
      }
    }
  }

  private static boolean evaluatesMask(String grade, String authorityKey, int mask) {
    if (mask < 0 || (mask & ~VALID_MASK_BITS) != 0) {
      return false;
    }
    if ("MANAGER".equals(grade)) {
      return (mask & AUTH_MASK_MANAGER) != 0;
    }
    if ("NORMAL".equals(grade)) {
      if (HIGH_RISK_NO_NORMAL_KEYS.contains(authorityKey)) {
        return false;
      }
      return (mask & AUTH_MASK_NORMAL) != 0;
    }
    return false;
  }

  private static Integer queryGrantedMask(Connection conn, long guildOid, String authorityKey)
      throws SQLException {
    String sql =
        "SELECT granted_mask FROM guild_management_authority "
            + "WHERE guild_id=? AND authority_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildOid);
      ps.setString(2, authorityKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static void ensureAuthorityTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(DDL_AUTHORITY);
    }
  }

  private static void upsertEntries(
      Connection conn, long guildOid, Map<Integer, Integer> entries, long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at) "
            + "VALUES(?,?,?,?) ON CONFLICT(guild_id,authority_key) DO UPDATE SET "
            + "granted_mask=excluded.granted_mask, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : entries.entrySet()) {
        ps.setLong(1, guildOid);
        ps.setString(2, whitelistKeyName(entry.getKey()));
        ps.setInt(3, entry.getValue());
        ps.setLong(4, nowMs);
        ps.executeUpdate();
      }
    }
  }

  private static boolean hasRequiredCoreTables(Connection conn) throws SQLException {
    return hasTable(conn, "game_guild")
        && hasTable(conn, "guild_member")
        && hasTable(conn, "game_character");
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String aliveCharacterPredicate(Connection conn, String alias) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if ("delete_at".equalsIgnoreCase(rs.getString("name"))) {
          return "(" + alias + ".delete_at IS NULL OR trim(" + alias + ".delete_at) = '')";
        }
      }
      return "1=1";
    }
  }
}
