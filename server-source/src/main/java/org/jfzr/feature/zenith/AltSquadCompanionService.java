/* 【模块职责】管理同账号小号 AI 助战军团编队（单人凑齐 4 人团本协同）与灵宠磁吸拾取聚合。
 * 【上游入口与下游输出】读写 game_character 与幂等表 p14_alt_squad_preset，衔接 SoloRaidDirector。
 * 【线程模型与不变量】严禁跨账号拉取小号或重复选主号；AI 仅作用于本地单人/房主授权副本会话。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持战术决策确定性，禁止对线上 jfzr.db 跑测试。
 */

package org.jfzr.feature.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.feature.WriteTxn;

public final class AltSquadCompanionService {
  public static final int MAX_COMPANIONS = 3;
  public static final int MAX_COMPANION_LEVEL = 70;
  public static final long DEFAULT_ASSIST_COOLDOWN_MS = 15_000L;
  public static final long MIN_ASSIST_COOLDOWN_MS = 5_000L;
  private static final AtomicLong SAVEPOINT_SEQ = new AtomicLong();
  private static final String ACTIVE_DELETE_AT_CLAUSE =
      " AND (delete_at IS NULL OR trim(delete_at) = '')";
  private static final String ACTIVE_BANNED_CLAUSE = " AND COALESCE(banned, 0) = 0";

  public enum TacticalRole {
    ROLE_ATTACKER_NEAR,
    ROLE_ATTACKER_FAR,
    ROLE_DEFENDER_NEAR,
    ROLE_SUPPORTER
  }

  public enum ActionDecision {
    EVADE_TELEGRAPH,
    STEP_RAID_PLATE,
    SYNERGY_BURST,
    GUARD_AND_HEAL,
    BASIC_COMBO
  }

  public record CompanionMember(
      long characterId, String name, int level, int classType, TacticalRole role) {}

  public record CompanionCommand(long characterId, TacticalRole role, ActionDecision decision) {}

  public record AssistTriggerResult(
      long leaderCharacterId,
      long companionCharacterId,
      ActionDecision decision,
      long triggeredAtMs,
      long nextReadyAtMs) {}

  public record SquadStatBonus(
      int activeCompanions,
      int distinctRoles,
      double attackBonusRate,
      double defenseBonusRate,
      double critRateBonus,
      double maxHpBonusRate) {}

  public record LootDrop(long dropId, double x, double y, int itemCount) {}

  public record MagnetResult(List<Long> collectedDropIds, int totalItems) {}

  private record CharacterSchema(String classColumn, boolean hasDeleteAt, boolean hasBanned) {
    String activeClause() {
      StringBuilder clause = new StringBuilder();
      if (hasDeleteAt) {
        clause.append(ACTIVE_DELETE_AT_CLAUSE);
      }
      if (hasBanned) {
        clause.append(ACTIVE_BANNED_CLAUSE);
      }
      return clause.toString();
    }
  }

  @FunctionalInterface
  private interface SqlAction<T> {
    T run() throws SQLException;
  }

  private static <T> T inWriteTxn(Connection conn, SqlAction<T> action) throws SQLException {
    if (!conn.getAutoCommit()) {
      return runInSavepoint(conn, action);
    }
    WriteTxn tx = tryBeginWriteTxn(conn);
    if (tx == null) {
      return runInSavepoint(conn, action);
    }
    try (tx) {
      T result = action.run();
      tx.commit();
      return result;
    }
  }

  private static WriteTxn tryBeginWriteTxn(Connection conn) throws SQLException {
    try {
      return WriteTxn.withFiveSecondWait(conn);
    } catch (SQLException e) {
      if (isAlreadyInTransaction(e)) {
        return null;
      }
      throw e;
    }
  }

  private static boolean isAlreadyInTransaction(SQLException e) {
    String message = e.getMessage();
    return message != null
        && message.toLowerCase(Locale.ROOT)
            .contains("cannot start a transaction within a transaction");
  }

  private static <T> T runInSavepoint(Connection conn, SqlAction<T> action) throws SQLException {
    String savepoint = "altsquad_sp_" + SAVEPOINT_SEQ.incrementAndGet();
    execSql(conn, "SAVEPOINT " + savepoint);
    boolean released = false;
    try {
      T result = action.run();
      execSql(conn, "RELEASE SAVEPOINT " + savepoint);
      released = true;
      return result;
    } catch (Throwable t) {
      if (!released) {
        rollbackAndReleaseSavepoint(conn, savepoint, t);
      }
      throw t;
    }
  }

  private static void rollbackAndReleaseSavepoint(
      Connection conn, String savepoint, Throwable primary) {
    try {
      execSql(conn, "ROLLBACK TO SAVEPOINT " + savepoint);
      execSql(conn, "RELEASE SAVEPOINT " + savepoint);
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }

  private static void execSql(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  public void ensureSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_alt_squad_preset ("
              + "leader_character_id INTEGER NOT NULL, "
              + "slot INTEGER NOT NULL, "
              + "companion_character_id INTEGER NOT NULL, "
              + "tactical_role TEXT NOT NULL, "
              + "PRIMARY KEY(leader_character_id, slot), "
              + "UNIQUE(leader_character_id, companion_character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_alt_squad_cooldown ("
              + "leader_character_id INTEGER NOT NULL, "
              + "companion_character_id INTEGER NOT NULL, "
              + "last_triggered_ms INTEGER NOT NULL, "
              + "ready_at_ms INTEGER NOT NULL, "
              + "PRIMARY KEY(leader_character_id, companion_character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_alt_squad_assist_ledger ("
              + "request_id TEXT PRIMARY KEY, "
              + "account_id INTEGER NOT NULL, "
              + "leader_character_id INTEGER NOT NULL, "
              + "companion_character_id INTEGER NOT NULL, "
              + "decision TEXT NOT NULL, "
              + "triggered_at_ms INTEGER NOT NULL, "
              + "next_ready_at_ms INTEGER NOT NULL)");
    }
  }

  public List<CompanionMember> saveSquad(
      Connection conn, long accountId, long leaderId, List<Long> companionIds, List<TacticalRole> roles)
      throws SQLException {
    validateSaveInputs(accountId, leaderId, companionIds, roles);
    ensureSchema(conn);
    return inWriteTxn(conn, () -> {
      CharacterSchema schema = inspectCharacterSchema(conn);
      requireOwnedCharacter(conn, schema, accountId, leaderId, "Leader");
      List<CompanionMember> resolved = new ArrayList<>(companionIds.size());
      for (int i = 0; i < companionIds.size(); i++) {
        resolved.add(loadSameAccountCharacter(conn, schema, accountId, companionIds.get(i), roles.get(i)));
      }
      persistSquadRows(conn, leaderId, resolved);
      return List.copyOf(resolved);
    });
  }

  public void clearSquad(Connection conn, long accountId, long leaderId) throws SQLException {
    validateAccountAndLeader(accountId, leaderId);
    ensureSchema(conn);
    inWriteTxn(conn, () -> {
      requireOwnedCharacter(conn, inspectCharacterSchema(conn), accountId, leaderId, "Leader");
      try (var del = conn.prepareStatement("DELETE FROM p14_alt_squad_preset WHERE leader_character_id = ?")) {
        del.setLong(1, leaderId);
        del.executeUpdate();
      }
      return null;
    });
  }

  public List<CompanionMember> listEligibleCompanions(
      Connection conn, long accountId, long leaderId) throws SQLException {
    validateAccountAndLeader(accountId, leaderId);
    CharacterSchema schema = inspectCharacterSchema(conn);
    requireOwnedCharacter(conn, schema, accountId, leaderId, "Leader");
    String sql = "SELECT id, name, level, " + schema.classColumn()
        + " FROM game_character WHERE account_id = ? AND id <> ? AND level > 0"
        + activeFilterClause(schema)
        + " ORDER BY id ASC";
    List<CompanionMember> out = new ArrayList<>();
    try (var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, leaderId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          long companionId = rs.getLong(1);
          if (!isCharacterBanned(conn, companionId)) {
            out.add(new CompanionMember(
                companionId, rs.getString(2), rs.getInt(3), rs.getInt(4), TacticalRole.ROLE_ATTACKER_NEAR));
          }
        }
      }
    }
    return List.copyOf(out);
  }

  public List<CompanionMember> loadSquad(Connection conn, long accountId, long leaderId) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection required");
    }
    validateAccountAndLeader(accountId, leaderId);
    if (!tableExists(conn, "p14_alt_squad_preset")) {
      return List.of();
    }
    CharacterSchema schema = inspectCharacterSchema(conn);
    requireOwnedCharacter(conn, schema, accountId, leaderId, "Leader");
    if (isAccountBanned(conn, accountId)) {
      return List.of();
    }
    List<CompanionMember> out = new ArrayList<>();
    try (var ps = conn.prepareStatement(
        "SELECT companion_character_id, tactical_role FROM p14_alt_squad_preset "
            + "WHERE leader_character_id = ? ORDER BY slot ASC")) {
      ps.setLong(1, leaderId);
      return readSquadRows(conn, schema, accountId, leaderId, ps);
    }
  }

  private List<CompanionMember> readSquadRows(
      Connection conn, CharacterSchema schema, long accountId, long leaderId, java.sql.PreparedStatement ps)
      throws SQLException {
    List<CompanionMember> out = new ArrayList<>();
    Set<Long> seenCompanions = new LinkedHashSet<>();
    try (var rs = ps.executeQuery()) {
      while (rs.next()) {
        long companionId = rs.getLong(1);
        if (companionId == leaderId) {
          throw new IllegalStateException("Corrupted self companion in squad: " + companionId);
        }
        if (out.size() >= MAX_COMPANIONS || seenCompanions.contains(companionId)) {
          continue;
        }
        TacticalRole role = parseTacticalRoleOrNull(rs.getString(2));
        if (role == null) {
          continue;
        }
        CompanionMember member = findSameAccountCharacter(conn, schema, accountId, companionId, role);
        if (member != null && seenCompanions.add(companionId)) {
          out.add(member);
        }
      }
    }
    return List.copyOf(out);
  }

  private static TacticalRole parseTacticalRoleOrNull(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    for (TacticalRole role : TacticalRole.values()) {
      if (role.name().equals(raw)) {
        return role;
      }
    }
    return null;
  }

  public AssistTriggerResult triggerAssist(
      Connection conn,
      long accountId,
      long leaderId,
      long companionId,
      ActionDecision decision,
      long nowMs)
      throws SQLException {
    return triggerAssist(conn, accountId, leaderId, companionId, decision, nowMs, DEFAULT_ASSIST_COOLDOWN_MS);
  }

  public AssistTriggerResult triggerAssist(
      Connection conn, long accountId, long leaderId, long companionId,
      ActionDecision decision, long nowMs, long cooldownMs)
      throws SQLException {
    return triggerAssistInternal(
        conn, accountId, leaderId, companionId, decision, nowMs, cooldownMs, null);
  }

  public AssistTriggerResult triggerAssist(
      Connection conn, long accountId, long leaderId, long companionId,
      ActionDecision decision, long nowMs, long cooldownMs, String requestId)
      throws SQLException {
    if (requestId == null || requestId.isBlank()) {
      throw new IllegalArgumentException("Non-blank requestId required");
    }
    return triggerAssistInternal(
        conn, accountId, leaderId, companionId, decision, nowMs, cooldownMs, requestId.trim());
  }

  private AssistTriggerResult triggerAssistInternal(
      Connection conn, long accountId, long leaderId, long companionId,
      ActionDecision decision, long nowMs, long cooldownMs, String requestId)
      throws SQLException {
    validateAccountAndLeader(accountId, leaderId);
    if (decision == null || nowMs < 0 || cooldownMs < MIN_ASSIST_COOLDOWN_MS
        || companionId <= 0 || companionId == leaderId) {
      throw new IllegalArgumentException("Invalid assist trigger parameters");
    }
    long readyAtMs = Math.addExact(nowMs, cooldownMs);
    if (!tableExists(conn, "p14_alt_squad_preset")
        || !tableExists(conn, "p14_alt_squad_cooldown")
        || (requestId != null && !tableExists(conn, "p14_alt_squad_assist_ledger"))) {
      ensureSchema(conn);
    }
    return inWriteTxn(conn, () ->
        executeAssistTrigger(conn, accountId, leaderId, companionId, decision, nowMs, readyAtMs, requestId));
  }

  private AssistTriggerResult executeAssistTrigger(
      Connection conn, long accountId, long leaderId, long companionId,
      ActionDecision decision, long nowMs, long readyAtMs, String requestId)
      throws SQLException {
    if (requestId != null) {
      AssistTriggerResult replayed = lookupLedgerReplay(conn, requestId, accountId, leaderId, companionId);
      if (replayed != null) {
        return replayed;
      }
    }
    requireActiveAccount(conn, accountId);
    List<CompanionMember> squad = loadSquad(conn, accountId, leaderId);
    boolean inSquad = squad.stream().anyMatch(m -> m.characterId() == companionId);
    if (!inSquad) {
      throw new IllegalArgumentException("Companion is not assigned to leader squad: " + companionId);
    }
    long maxReadyAtMs = queryCompanionReadyAtMs(conn, companionId);
    if (maxReadyAtMs > nowMs) {
      throw new IllegalStateException("Companion assist on cooldown, remainingMs=" + (maxReadyAtMs - nowMs));
    }
    upsertCooldown(conn, leaderId, companionId, nowMs, readyAtMs);
    if (requestId != null) {
      insertAssistLedger(conn, requestId, accountId, leaderId, companionId, decision, nowMs, readyAtMs);
    }
    return new AssistTriggerResult(leaderId, companionId, decision, nowMs, readyAtMs);
  }

  private void upsertCooldown(
      Connection conn, long leaderId, long companionId, long nowMs, long readyAtMs)
      throws SQLException {
    try (var ps = conn.prepareStatement(
        "INSERT INTO p14_alt_squad_cooldown("
            + "leader_character_id, companion_character_id, last_triggered_ms, ready_at_ms) "
            + "VALUES(?, ?, ?, ?) "
            + "ON CONFLICT(leader_character_id, companion_character_id) DO UPDATE SET "
            + "last_triggered_ms = excluded.last_triggered_ms, ready_at_ms = excluded.ready_at_ms "
            + "WHERE p14_alt_squad_cooldown.ready_at_ms <= excluded.last_triggered_ms")) {
      ps.setLong(1, leaderId);
      ps.setLong(2, companionId);
      ps.setLong(3, nowMs);
      ps.setLong(4, readyAtMs);
      if (ps.executeUpdate() == 0) {
        long remaining = Math.max(1L, queryCompanionReadyAtMs(conn, companionId) - nowMs);
        throw new IllegalStateException("Companion assist on cooldown, remainingMs=" + remaining);
      }
    }
  }

  private AssistTriggerResult lookupLedgerReplay(
      Connection conn, String requestId, long accountId, long leaderId, long companionId)
      throws SQLException {
    String sql = "SELECT account_id, leader_character_id, companion_character_id, "
        + "decision, triggered_at_ms, next_ready_at_ms "
        + "FROM p14_alt_squad_assist_ledger WHERE request_id = ?";
    try (var ps = conn.prepareStatement(sql)) {
      ps.setString(1, requestId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        if (rs.getLong(1) != accountId || rs.getLong(2) != leaderId || rs.getLong(3) != companionId) {
          throw new IllegalArgumentException("Replay requestId ownership mismatch: " + requestId);
        }
        return new AssistTriggerResult(
            rs.getLong(2), rs.getLong(3), ActionDecision.valueOf(rs.getString(4)),
            rs.getLong(5), rs.getLong(6));
      }
    }
  }

  private void insertAssistLedger(
      Connection conn, String requestId, long accountId, long leaderId, long companionId,
      ActionDecision decision, long triggeredAtMs, long nextReadyAtMs)
      throws SQLException {
    String sql = "INSERT INTO p14_alt_squad_assist_ledger("
        + "request_id, account_id, leader_character_id, companion_character_id, "
        + "decision, triggered_at_ms, next_ready_at_ms) VALUES(?, ?, ?, ?, ?, ?, ?)";
    try (var ps = conn.prepareStatement(sql)) {
      ps.setString(1, requestId);
      ps.setLong(2, accountId);
      ps.setLong(3, leaderId);
      ps.setLong(4, companionId);
      ps.setString(5, decision.name());
      ps.setLong(6, triggeredAtMs);
      ps.setLong(7, nextReadyAtMs);
      ps.executeUpdate();
    }
  }

  public long remainingCooldownMs(
      Connection conn, long accountId, long leaderId, long companionId, long nowMs)
      throws SQLException {
    validateAccountAndLeader(accountId, leaderId);
    if (companionId <= 0 || companionId == leaderId || nowMs < 0) {
      throw new IllegalArgumentException("Invalid cooldown query parameters");
    }
    if (tableExists(conn, "game_character")) {
      CharacterSchema schema = inspectCharacterSchema(conn);
      requireActiveAccount(conn, accountId);
      requireOwnedCharacter(conn, schema, accountId, leaderId, "Leader");
      requireOwnedCharacter(conn, schema, accountId, companionId, "Companion");
    }
    return queryRemainingCooldownMs(conn, companionId, nowMs);
  }

  /**
   * 仅用于历史无账号上下文调用；新调用方应改用带 {@code accountId} 的 5 参重载。
   */
  @Deprecated
  public long remainingCooldownMs(Connection conn, long leaderId, long companionId, long nowMs)
      throws SQLException {
    if (leaderId <= 0 || companionId <= 0 || companionId == leaderId || nowMs < 0) {
      throw new IllegalArgumentException("Invalid cooldown query parameters");
    }
    if (tableExists(conn, "game_character")) {
      CharacterSchema schema = inspectCharacterSchema(conn);
      long leaderAccountId = requireActiveCharacterAccountId(conn, schema, leaderId, "Leader");
      long companionAccountId = requireActiveCharacterAccountId(conn, schema, companionId, "Companion");
      if (leaderAccountId != companionAccountId) {
        throw new IllegalArgumentException("Leader and companion do not belong to same account");
      }
      requireActiveAccount(conn, leaderAccountId);
    }
    return queryRemainingCooldownMs(conn, companionId, nowMs);
  }

  private long queryRemainingCooldownMs(Connection conn, long companionId, long nowMs)
      throws SQLException {
    if (!tableExists(conn, "p14_alt_squad_cooldown")) {
      return 0L;
    }
    long readyAtMs = queryCompanionReadyAtMs(conn, companionId);
    return Math.max(0L, readyAtMs - nowMs);
  }

  public SquadStatBonus computeSquadBonus(Connection conn, long accountId, long leaderId)
      throws SQLException {
    return computeSquadBonus(loadSquad(conn, accountId, leaderId));
  }

  public SquadStatBonus computeSquadBonus(List<CompanionMember> squad) {
    List<CompanionMember> active = sanitizeSquad(squad);
    if (active.isEmpty()) {
      return new SquadStatBonus(0, 0, 0.0, 0.0, 0.0, 0.0);
    }
    EnumSet<TacticalRole> roles = EnumSet.noneOf(TacticalRole.class);
    double atk = 0.0;
    double def = 0.0;
    double crit = 0.0;
    double hp = 0.0;
    for (CompanionMember member : active) {
      double levelFactor = Math.max(0.1, Math.min(1.0, member.level() / (double) MAX_COMPANION_LEVEL));
      TacticalRole role = member.role();
      roles.add(role);
      switch (role) {
        case ROLE_ATTACKER_NEAR -> {
          atk += 0.035 * levelFactor;
          crit += 0.012 * levelFactor;
        }
        case ROLE_ATTACKER_FAR -> {
          atk += 0.030 * levelFactor;
          crit += 0.015 * levelFactor;
        }
        case ROLE_DEFENDER_NEAR -> {
          def += 0.045 * levelFactor;
          hp += 0.040 * levelFactor;
        }
        case ROLE_SUPPORTER -> {
          atk += 0.020 * levelFactor;
          def += 0.025 * levelFactor;
          hp += 0.030 * levelFactor;
        }
      }
    }
    double diversity = roles.size() >= 2 ? (roles.size() - 1) * 0.01 : 0.0;
    return new SquadStatBonus(
        active.size(),
        roles.size(),
        Math.min(0.15, atk + diversity),
        Math.min(0.15, def + diversity),
        Math.min(0.06, crit),
        Math.min(0.15, hp + diversity));
  }

  private static boolean isValidCompanion(CompanionMember member) {
    return member != null
        && member.characterId() > 0
        && member.level() > 0
        && member.level() <= MAX_COMPANION_LEVEL
        && member.role() != null;
  }

  private static List<CompanionMember> sanitizeSquad(List<CompanionMember> squad) {
    if (squad == null || squad.isEmpty()) {
      return List.of();
    }
    Set<Long> seen = new LinkedHashSet<>();
    List<CompanionMember> valid = new ArrayList<>(Math.min(squad.size(), MAX_COMPANIONS));
    for (CompanionMember member : squad) {
      if (valid.size() >= MAX_COMPANIONS) {
        break;
      }
      if (!isValidCompanion(member) || !seen.add(member.characterId())) {
        continue;
      }
      valid.add(member);
    }
    return valid;
  }

  private void validateSaveInputs(
      long accountId, long leaderId, List<Long> companionIds, List<TacticalRole> roles) {
    validateAccountAndLeader(accountId, leaderId);
    if (companionIds == null || roles == null || companionIds.isEmpty()
        || companionIds.size() > MAX_COMPANIONS || companionIds.size() != roles.size()) {
      throw new IllegalArgumentException("Expected 1..3 companion alts with matching roles");
    }
    Set<Long> unique = new LinkedHashSet<>();
    for (int i = 0; i < companionIds.size(); i++) {
      Long id = companionIds.get(i);
      if (id == null || id <= 0 || roles.get(i) == null || id == leaderId || !unique.add(id)) {
        throw new IllegalArgumentException("Duplicate, invalid, or self companion rejected");
      }
    }
  }

  private static void validateAccountAndLeader(long accountId, long leaderId) {
    if (accountId <= 0 || leaderId <= 0) {
      throw new IllegalArgumentException("Positive accountId and leaderId required");
    }
  }

  private void persistSquadRows(Connection conn, long leaderId, List<CompanionMember> resolved)
      throws SQLException {
    try (var del = conn.prepareStatement("DELETE FROM p14_alt_squad_preset WHERE leader_character_id = ?")) {
      del.setLong(1, leaderId);
      del.executeUpdate();
    }
    try (var ins = conn.prepareStatement(
        "INSERT INTO p14_alt_squad_preset(leader_character_id,slot,companion_character_id,tactical_role) VALUES(?,?,?,?)")) {
      for (int i = 0; i < resolved.size(); i++) {
        CompanionMember m = resolved.get(i);
        ins.setLong(1, leaderId);
        ins.setInt(2, i);
        ins.setLong(3, m.characterId());
        ins.setString(4, m.role().name());
        ins.executeUpdate();
      }
    }
  }

  private boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private long queryCompanionReadyAtMs(Connection conn, long companionId) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT COALESCE(MAX(ready_at_ms), 0) FROM p14_alt_squad_cooldown "
            + "WHERE companion_character_id = ?")) {
      ps.setLong(1, companionId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private CharacterSchema inspectCharacterSchema(Connection conn) throws SQLException {
    boolean hasClassId = false;
    boolean hasClassType = false;
    boolean hasDeleteAt = false;
    boolean hasBanned = false;
    try (var ps = conn.prepareStatement("SELECT name FROM pragma_table_info('game_character')");
        var rs = ps.executeQuery()) {
      while (rs.next()) {
        String col = rs.getString(1);
        if ("class_id".equalsIgnoreCase(col)) {
          hasClassId = true;
        } else if ("class_type".equalsIgnoreCase(col)) {
          hasClassType = true;
        } else if ("delete_at".equalsIgnoreCase(col)) {
          hasDeleteAt = true;
        } else if ("banned".equalsIgnoreCase(col)) {
          hasBanned = true;
        }
      }
    }
    String classCol = "0";
    if (hasClassId) {
      classCol = "class_id";
    } else if (hasClassType) {
      classCol = "class_type";
    }
    return new CharacterSchema(classCol, hasDeleteAt, hasBanned);
  }

  private static String activeFilterClause(CharacterSchema schema) {
    StringBuilder clause = new StringBuilder();
    if (schema.hasDeleteAt()) {
      clause.append(ACTIVE_DELETE_AT_CLAUSE);
    }
    if (schema.hasBanned()) {
      clause.append(ACTIVE_BANNED_CLAUSE);
    }
    return clause.toString();
  }

  private boolean isAccountBanned(Connection conn, long accountId) throws SQLException {
    if (tableExists(conn, "account") && tableHasColumn(conn, "account", "banned")) {
      try (var ps = conn.prepareStatement("SELECT banned FROM account WHERE id = ? LIMIT 1")) {
        ps.setLong(1, accountId);
        try (var rs = ps.executeQuery()) {
          if (rs.next() && rs.getInt(1) != 0) {
            return true;
          }
        }
      }
    }
    return hasActiveFairPlayBan(conn, "ACCOUNT", String.valueOf(accountId));
  }

  private void requireActiveAccount(Connection conn, long accountId) throws SQLException {
    if (!tableExists(conn, "account") || !accountHasBannedColumn(conn)) {
      return;
    }
    try (var ps = conn.prepareStatement("SELECT COALESCE(banned, 0) FROM account WHERE id = ?")) {
      ps.setLong(1, accountId);
      try (var rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) != 0) {
          throw new IllegalArgumentException("Account is banned: " + accountId);
        }
      }
    }
  }

  private boolean tableHasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (var ps = conn.prepareStatement("SELECT name FROM pragma_table_info(?)")) {
      ps.setString(1, tableName);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          if (columnName.equalsIgnoreCase(rs.getString(1))) {
            return true;
          }
        }
        return false;
      }
    }
  }

  private boolean accountHasBannedColumn(Connection conn) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT name FROM pragma_table_info('account')");
        var rs = ps.executeQuery()) {
      while (rs.next()) {
        if ("banned".equalsIgnoreCase(rs.getString(1))) {
          return true;
        }
      }
    }
    return false;
  }

  private long requireActiveCharacterAccountId(
      Connection conn, CharacterSchema schema, long characterId, String label)
      throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ?" + schema.activeClause();
    try (var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(label + " does not exist or is inactive: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  private boolean isCharacterBanned(Connection conn, long characterId) throws SQLException {
    return hasActiveFairPlayBan(conn, "CHARACTER", String.valueOf(characterId));
  }

  private boolean hasActiveFairPlayBan(Connection conn, String targetType, String targetValue)
      throws SQLException {
    if (!tableExists(conn, "p9_fairplay_bans")) {
      return false;
    }
    long nowEpochSec = System.currentTimeMillis() / 1000L;
    try (var ps = conn.prepareStatement(
        "SELECT 1 FROM p9_fairplay_bans "
            + "WHERE active = 1 AND target_type = ? AND target_value = ? "
            + "AND (expires_at = 0 OR expires_at > ?) LIMIT 1")) {
      ps.setString(1, targetType);
      ps.setString(2, targetValue);
      ps.setLong(3, nowEpochSec);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private void requireOwnedCharacter(
      Connection conn, CharacterSchema schema, long accountId, long characterId, String label)
      throws SQLException {
    if (isAccountBanned(conn, accountId)) {
      throw new IllegalArgumentException("Account is banned: " + accountId);
    }
    if (isCharacterBanned(conn, characterId)) {
      throw new IllegalArgumentException(label + " is banned: " + characterId);
    }
    String sql = "SELECT 1 FROM game_character WHERE id = ? AND account_id = ?"
        + activeFilterClause(schema);
    try (var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(label + " does not belong to same account: " + characterId);
        }
      }
    }
  }

  private CompanionMember loadSameAccountCharacter(
      Connection conn, CharacterSchema schema, long accountId, long characterId, TacticalRole role)
      throws SQLException {
    CompanionMember member = findSameAccountCharacter(conn, schema, accountId, characterId, role);
    if (member == null) {
      throw new IllegalArgumentException("Companion does not belong to same account: " + characterId);
    }
    return member;
  }

  private CompanionMember findSameAccountCharacter(
      Connection conn, CharacterSchema schema, long accountId, long characterId, TacticalRole role)
      throws SQLException {
    if (isAccountBanned(conn, accountId) || isCharacterBanned(conn, characterId)) {
      return null;
    }
    String sql = "SELECT id, name, level, " + schema.classColumn()
        + " FROM game_character WHERE id = ? AND account_id = ? AND level > 0"
        + activeFilterClause(schema);
    try (var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new CompanionMember(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4), role);
      }
    }
  }

  public List<CompanionCommand> evaluateTick(
      List<CompanionMember> squad,
      SoloRaidDirector.Rule raidRule,
      boolean bossTelegraphActive,
      boolean playerOnRaidPlate,
      int requiredPlates,
      boolean bossSuperArmorBroken,
      double leaderHpRatio) {
    List<CompanionMember> active = sanitizeSquad(squad);
    if (active.isEmpty()) {
      return List.of();
    }
    double safeHpRatio = Double.isFinite(leaderHpRatio)
        ? Math.max(0.0, Math.min(1.0, leaderHpRatio))
        : 1.0;
    int plateHelpers = raidRule != null && playerOnRaidPlate && requiredPlates >= 1
        ? Math.min(active.size(), Math.max(0, raidRule.occupied(requiredPlates, true) - 1))
        : 0;
    List<CompanionCommand> commands = new ArrayList<>(active.size());
    for (int i = 0; i < active.size(); i++) {
      CompanionMember m = active.get(i);
      ActionDecision decision;
      if (bossTelegraphActive) {
        decision = ActionDecision.EVADE_TELEGRAPH;
      } else if (i < plateHelpers) {
        decision = ActionDecision.STEP_RAID_PLATE;
      } else if (safeHpRatio < 0.45
          && (m.role() == TacticalRole.ROLE_SUPPORTER || m.role() == TacticalRole.ROLE_DEFENDER_NEAR)) {
        decision = ActionDecision.GUARD_AND_HEAL;
      } else if (bossSuperArmorBroken) {
        decision = ActionDecision.SYNERGY_BURST;
      } else {
        decision = ActionDecision.BASIC_COMBO;
      }
      commands.add(new CompanionCommand(m.characterId(), m.role(), decision));
    }
    return List.copyOf(commands);
  }

  public MagnetResult collectMagnetLoot(
      double petX, double petY, double magnetRadius, List<LootDrop> drops) {
    if (drops == null || !Double.isFinite(magnetRadius) || magnetRadius < 0.0
        || !Double.isFinite(petX) || !Double.isFinite(petY)) {
      throw new IllegalArgumentException("Invalid magnet loot parameters");
    }
    Set<Long> picked = new LinkedHashSet<>();
    long total = 0L;
    for (LootDrop d : drops) {
      if (d == null || d.dropId() <= 0L || d.itemCount() <= 0
          || !Double.isFinite(d.x()) || !Double.isFinite(d.y())) {
        continue;
      }
      if (Math.hypot(d.x() - petX, d.y() - petY) <= magnetRadius && picked.add(d.dropId())) {
        total = Math.min((long) Integer.MAX_VALUE, total + d.itemCount());
      }
    }
    return new MagnetResult(List.copyOf(picked), (int) total);
  }

  /**
   * Computes mount banking lean angle theta = atan(v^2 * kappa / g), clamped to [-38, +38] deg.
   */
  public double computeMountLeanRadians(double speedMps, double curvatureInvM, double gravityMps2) {
    if (!Double.isFinite(speedMps) || !Double.isFinite(curvatureInvM)) {
      return 0.0;
    }
    double g = Double.isFinite(gravityMps2) && gravityMps2 > 0.1 ? gravityMps2 : 9.80665;
    double raw = Math.atan((speedMps * speedMps * curvatureInvM) / g);
    if (!Double.isFinite(raw)) {
      return 0.0;
    }
    double maxRad = Math.toRadians(38.0);
    return Math.max(-maxRad, Math.min(maxRad, raw));
  }
}
