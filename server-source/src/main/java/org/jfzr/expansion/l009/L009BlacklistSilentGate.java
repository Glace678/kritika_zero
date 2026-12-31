/* 【模块职责】提供账号级双向静默黑名单隔离闸门，覆盖私聊、组队、交易、好友与师徒 5 条社交链路。
 * 【上游入口与下游输出】由次日串行接线清单挂载至各社交入口，只读复用 FriendLedger 判定并可选惰性写入独立审计表。
 * 【线程模型与不变量】实例完全不可变、无全局可变锁；数据库连接异常遵循 fail-closed，审计失败绝不反向放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改决策语义或 SQL 后运行 L009BlacklistSilentGateTest 与 build.py。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Collections;
import java.util.OptionalLong;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009BlacklistSilentGate {
  private static final Logger log = LoggerFactory.getLogger(L009BlacklistSilentGate.class);
  public static final String MASTER_ENABLED_PROPERTY = "jfzr.l009.enabled";
  public static final String ENABLED_PROPERTY = "jfzr.l009.silentGate.enabled";
  public static final String AUDIT_PROPERTY = "jfzr.l009.silentGate.audit";
  public static final String AUDIT_TABLE = "l009_silent_gate_audit";

  private static final String SQL_ACCOUNT_BY_CHAR_ID =
      "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1";
  private static final String SQL_ACCOUNT_BY_CHAR_NAME =
      "SELECT account_id FROM game_character WHERE name = ? AND delete_at IS NULL LIMIT 1";
  private static final String SQL_TABLE_EXISTS =
      "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
  private static final String SQL_CREATE_AUDIT_TABLE =
      "CREATE TABLE IF NOT EXISTS " + AUDIT_TABLE + " ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "channel TEXT NOT NULL,"
          + "actor_account_id INTEGER NOT NULL,"
          + "target_account_id INTEGER NOT NULL,"
          + "action TEXT NOT NULL,"
          + "created_at INTEGER NOT NULL)";
  private static final String SQL_INSERT_AUDIT =
      "INSERT INTO " + AUDIT_TABLE
          + "(channel, actor_account_id, target_account_id, action, created_at) "
          + "VALUES (?, ?, ?, ?, ?)";

  public static final L009BlacklistSilentGate DEFAULT = new L009BlacklistSilentGate(true, true);

  public enum Channel {
    WHISPER,
    PARTY_INVITE,
    PARTY_JOIN,
    TRADE_REQUEST,
    SOCIAL_APPLY
  }

  public enum Action {
    ALLOW,
    SILENT_DROP,
    SILENT_SWALLOW_OK
  }

  public record GateDecision(
      Channel channel,
      Action action,
      int wireResultCode,
      boolean deliverToTarget,
      boolean echoToSender,
      boolean mutateState) {

    public boolean isAllowed() {
      return action == Action.ALLOW;
    }

    public boolean isSilentIntercept() {
      return action != Action.ALLOW;
    }

    public ChatSync.Status whisperStatus() {
      return isAllowed() ? ChatSync.Status.OK : ChatSync.Status.TARGET_OFFLINE;
    }

    public static GateDecision allow(Channel channel) {
      return new GateDecision(channel, Action.ALLOW, 0, true, true, true);
    }

    public static GateDecision silentDrop(Channel channel) {
      return new GateDecision(channel, Action.SILENT_DROP, 0, false, false, false);
    }

    public static GateDecision silentSwallowOk(Channel channel) {
      return new GateDecision(channel, Action.SILENT_SWALLOW_OK, 0, false, false, false);
    }
  }

  private final boolean enabled;
  private final boolean auditEnabled;

  public L009BlacklistSilentGate(boolean enabled, boolean auditEnabled) {
    this.enabled = enabled;
    this.auditEnabled = auditEnabled;
  }

  public static boolean isMasterEnabled() {
    return Boolean.parseBoolean(System.getProperty(MASTER_ENABLED_PROPERTY, "true"));
  }

  public static boolean isSubSwitchEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  public static L009BlacklistSilentGate fromSystemProperties() {
    boolean gateOn = isMasterEnabled() && isSubSwitchEnabled();
    boolean auditOn = Boolean.parseBoolean(System.getProperty(AUDIT_PROPERTY, "true"));
    return new L009BlacklistSilentGate(gateOn, auditOn);
  }

  public static void invalidateBlacklistCache(long accountA, long accountB) {
    L009PrivacyPresenceFilter.invalidateAccountPair(accountA, accountB);
  }

  public static void clearSharedBlacklistCache() {
    L009PrivacyPresenceFilter.shared().clearAllState();
  }

  public static GateDecision gateWhisper(
      Database db, int senderCharId, String targetName, boolean targetOnline) {
    return fromSystemProperties().evaluateWhisper(db, senderCharId, targetName, targetOnline);
  }

  public static GateDecision gatePartyInvite(
      Database db, Session inviter, Collection<Integer> partyMemberCharIds, String inviteeName) {
    long inviterCharId = inviter == null ? 0L : inviter.characterId();
    return fromSystemProperties()
        .evaluatePartyInvite(db, inviterCharId, partyMemberCharIds, inviteeName);
  }

  public static GateDecision gatePartyJoin(
      Database db, Session requester, Collection<Integer> partyMemberCharIds) {
    long requesterCharId = requester == null ? 0L : requester.characterId();
    return fromSystemProperties().evaluatePartyJoin(db, requesterCharId, partyMemberCharIds);
  }

  public static GateDecision gatePartyJoin(
      Database db, int requesterCharId, Collection<Integer> partyMemberCharIds) {
    return fromSystemProperties().evaluatePartyJoin(db, requesterCharId, partyMemberCharIds);
  }

  public static GateDecision gateTradeBegin(
      Connection conn, long initiatorCharId, String targetName) {
    return fromSystemProperties().evaluateTradeRequest(conn, initiatorCharId, targetName);
  }

  public static GateDecision gateTradeBegin(
      P12WaveStateDao stateDao, int initiatorCharId, String targetName) {
    Database db = stateDao == null ? null : stateDao.database();
    return fromSystemProperties().evaluateTradeRequest(db, initiatorCharId, targetName);
  }

  public static GateDecision gateTradeByIds(
      Connection conn, long initiatorCharId, long partnerCharId) {
    return fromSystemProperties().evaluateTradeRequestByIds(conn, initiatorCharId, partnerCharId);
  }

  public static GateDecision gateSocialApply(
      Connection conn, long requesterAccountId, long targetAccountId) {
    return fromSystemProperties().evaluateSocialApply(conn, requesterAccountId, targetAccountId);
  }

  public boolean isEnabled() {
    return enabled && isMasterEnabled() && isSubSwitchEnabled();
  }

  public boolean isAuditEnabled() {
    return auditEnabled;
  }

  public OptionalLong resolveAccountIdByCharacterId(Connection conn, long characterId)
      throws SQLException {
    if (conn == null || characterId <= 0L) {
      return OptionalLong.empty();
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_ACCOUNT_BY_CHAR_ID)) {
      ps.setLong(1, characterId);
      return readPositiveLong(ps);
    }
  }

  public OptionalLong resolveAccountIdByCharacterName(Connection conn, String characterName)
      throws SQLException {
    if (conn == null || characterName == null || characterName.isBlank()) {
      return OptionalLong.empty();
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_ACCOUNT_BY_CHAR_NAME)) {
      ps.setString(1, characterName.strip());
      return readPositiveLong(ps);
    }
  }

  public boolean isMutuallyBlockedByAccounts(Connection conn, long accountA, long accountB)
      throws SQLException {
    if (conn == null || accountA <= 0L || accountB <= 0L || accountA == accountB) {
      return false;
    }
    if (!tableExists(conn, "p12_friend_relation")) {
      return false;
    }
    return FriendLedger.isBlockedBetweenAccounts(conn, accountA, accountB);
  }

  public GateDecision evaluateWhisper(
      Database db, long senderCharId, String targetName, boolean targetOnline) {
    if (!isEnabled()) {
      return whisperWhenDisabled(targetOnline);
    }
    return withDatabase(db, Channel.WHISPER,
        conn -> evaluateWhisper(conn, senderCharId, targetName, targetOnline));
  }

  public GateDecision evaluateWhisper(
      Connection conn, long senderCharId, String targetName, boolean targetOnline) {
    if (!isEnabled()) {
      return whisperWhenDisabled(targetOnline);
    }
    if (conn == null || senderCharId <= 0L || targetName == null || targetName.isBlank()) {
      return GateDecision.silentDrop(Channel.WHISPER);
    }
    try {
      OptionalLong senderAcc = resolveAccountIdByCharacterId(conn, senderCharId);
      OptionalLong targetAcc = resolveAccountIdByCharacterName(conn, targetName);
      if (senderAcc.isPresent()
          && targetAcc.isPresent()
          && isMutuallyBlockedByAccounts(conn, senderAcc.getAsLong(), targetAcc.getAsLong())) {
        recordAuditBestEffort(
            conn, Channel.WHISPER, senderAcc.getAsLong(), targetAcc.getAsLong(), Action.SILENT_DROP);
        return GateDecision.silentDrop(Channel.WHISPER);
      }
      if (!targetOnline || targetAcc.isEmpty()) {
        return GateDecision.silentDrop(Channel.WHISPER);
      }
      return GateDecision.allow(Channel.WHISPER);
    } catch (SQLException ex) {
      log.warn("[L009] Whisper gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.WHISPER);
    }
  }

  public GateDecision evaluatePartyInvite(Database db, long inviterCharId, String inviteeName) {
    return evaluatePartyInvite(db, inviterCharId, Collections.emptyList(), inviteeName);
  }

  public GateDecision evaluatePartyInvite(
      Database db, long inviterCharId, Collection<Integer> partyMemberCharIds, String inviteeName) {
    return withDatabase(db, Channel.PARTY_INVITE,
        conn -> evaluatePartyInvite(conn, inviterCharId, partyMemberCharIds, inviteeName));
  }

  public GateDecision evaluatePartyInvite(Connection conn, long inviterCharId, String inviteeName) {
    return evaluatePartyInvite(conn, inviterCharId, Collections.emptyList(), inviteeName);
  }

  public GateDecision evaluatePartyInvite(
      Connection conn,
      long inviterCharId,
      Collection<Integer> partyMemberCharIds,
      String inviteeName) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.PARTY_INVITE);
    }
    if (conn == null || inviterCharId <= 0L) {
      return GateDecision.silentDrop(Channel.PARTY_INVITE);
    }
    try {
      OptionalLong inviteeAcc = resolveAccountIdByCharacterName(conn, inviteeName);
      if (inviteeAcc.isEmpty()) {
        return GateDecision.allow(Channel.PARTY_INVITE);
      }
      long targetAcc = inviteeAcc.getAsLong();
      if (isCharBlockedWithAccount(conn, inviterCharId, targetAcc, Channel.PARTY_INVITE)
          || anyMemberBlockedWithAccount(conn, partyMemberCharIds, targetAcc, Channel.PARTY_INVITE)) {
        return GateDecision.silentDrop(Channel.PARTY_INVITE);
      }
      return GateDecision.allow(Channel.PARTY_INVITE);
    } catch (SQLException ex) {
      log.warn("[L009] Party invite gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.PARTY_INVITE);
    }
  }

  public GateDecision evaluatePartyJoin(
      Database db, long requesterCharId, Collection<Integer> partyMemberCharIds) {
    return withDatabase(db, Channel.PARTY_JOIN,
        conn -> evaluatePartyJoin(conn, requesterCharId, partyMemberCharIds));
  }

  public GateDecision evaluatePartyJoin(
      Connection conn, long requesterCharId, Collection<Integer> partyMemberCharIds) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.PARTY_JOIN);
    }
    if (conn == null || requesterCharId <= 0L) {
      return GateDecision.silentDrop(Channel.PARTY_JOIN);
    }
    try {
      OptionalLong requesterAcc = resolveAccountIdByCharacterId(conn, requesterCharId);
      if (requesterAcc.isEmpty()
          || anyMemberBlockedWithAccount(
              conn, partyMemberCharIds, requesterAcc.getAsLong(), Channel.PARTY_JOIN)) {
        return GateDecision.silentDrop(Channel.PARTY_JOIN);
      }
      return GateDecision.allow(Channel.PARTY_JOIN);
    } catch (SQLException ex) {
      log.warn("[L009] Party join gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.PARTY_JOIN);
    }
  }

  public GateDecision evaluateTradeRequest(Database db, long initiatorCharId, String targetName) {
    return withDatabase(db, Channel.TRADE_REQUEST,
        conn -> evaluateTradeRequest(conn, initiatorCharId, targetName));
  }

  public GateDecision evaluateTradeRequest(
      Connection conn, long initiatorCharId, String targetName) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.TRADE_REQUEST);
    }
    if (conn == null || initiatorCharId <= 0L) {
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
    try {
      OptionalLong initiatorAcc = resolveAccountIdByCharacterId(conn, initiatorCharId);
      OptionalLong targetAcc = resolveAccountIdByCharacterName(conn, targetName);
      if (initiatorAcc.isEmpty()) {
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      if (targetAcc.isPresent()
          && isMutuallyBlockedByAccounts(conn, initiatorAcc.getAsLong(), targetAcc.getAsLong())) {
        recordAuditBestEffort(
            conn, Channel.TRADE_REQUEST, initiatorAcc.getAsLong(), targetAcc.getAsLong(), Action.SILENT_DROP);
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      return GateDecision.allow(Channel.TRADE_REQUEST);
    } catch (SQLException ex) {
      log.warn("[L009] Trade gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
  }

  public GateDecision evaluateTradeRequestByIds(
      Database db, long initiatorCharId, long targetCharId) {
    return withDatabase(db, Channel.TRADE_REQUEST,
        conn -> evaluateTradeRequestByIds(conn, initiatorCharId, targetCharId));
  }

  public GateDecision evaluateTradeRequestByIds(
      Connection conn, long initiatorCharId, long targetCharId) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.TRADE_REQUEST);
    }
    if (conn == null || initiatorCharId <= 0L || targetCharId <= 0L) {
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
    try {
      OptionalLong initiatorAcc = resolveAccountIdByCharacterId(conn, initiatorCharId);
      OptionalLong targetAcc = resolveAccountIdByCharacterId(conn, targetCharId);
      if (initiatorAcc.isEmpty() || targetAcc.isEmpty()) {
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      if (isMutuallyBlockedByAccounts(conn, initiatorAcc.getAsLong(), targetAcc.getAsLong())) {
        recordAuditBestEffort(
            conn, Channel.TRADE_REQUEST, initiatorAcc.getAsLong(), targetAcc.getAsLong(), Action.SILENT_DROP);
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      return GateDecision.allow(Channel.TRADE_REQUEST);
    } catch (SQLException ex) {
      log.warn("[L009] Trade-by-ID gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
  }

  public GateDecision evaluateSocialApply(
      Connection conn, long requesterAccountId, long targetAccountId) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    }
    if (conn == null || requesterAccountId <= 0L || targetAccountId <= 0L) {
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
    try {
      if (isMutuallyBlockedByAccounts(conn, requesterAccountId, targetAccountId)) {
        recordAuditBestEffort(
            conn, Channel.SOCIAL_APPLY, requesterAccountId, targetAccountId, Action.SILENT_SWALLOW_OK);
        return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
      }
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    } catch (SQLException ex) {
      log.warn("[L009] Social apply gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
  }

  public GateDecision evaluateSocialApplyByCharIds(
      Connection conn, long requesterCharId, long targetCharId) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    }
    if (conn == null || requesterCharId <= 0L || targetCharId <= 0L) {
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
    try {
      OptionalLong reqAcc = resolveAccountIdByCharacterId(conn, requesterCharId);
      OptionalLong tgtAcc = resolveAccountIdByCharacterId(conn, targetCharId);
      if (reqAcc.isEmpty() || tgtAcc.isEmpty()) {
        return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
      }
      return evaluateSocialApply(conn, reqAcc.getAsLong(), tgtAcc.getAsLong());
    } catch (SQLException ex) {
      log.warn("[L009] Social apply char-ID lookup failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
  }

  public GateDecision evaluateSocialApplyByCharName(
      Connection conn, long requesterCharId, String targetName) {
    if (!isEnabled()) {
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    }
    if (conn == null || requesterCharId <= 0L || targetName == null || targetName.isBlank()) {
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
    try {
      OptionalLong reqAcc = resolveAccountIdByCharacterId(conn, requesterCharId);
      OptionalLong tgtAcc = resolveAccountIdByCharacterName(conn, targetName);
      if (reqAcc.isEmpty() || tgtAcc.isEmpty()) {
        return GateDecision.allow(Channel.SOCIAL_APPLY);
      }
      return evaluateSocialApply(conn, reqAcc.getAsLong(), tgtAcc.getAsLong());
    } catch (SQLException ex) {
      log.warn("[L009] Social apply name lookup failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
  }

  private GateDecision withDatabase(
      Database db, Channel channel, Function<Connection, GateDecision> evaluator) {
    if (!isEnabled()) {
      return GateDecision.allow(channel);
    }
    if (db == null) {
      return failClosedDecision(channel);
    }
    try (Connection conn = db.open()) {
      return evaluator.apply(conn);
    } catch (SQLException ex) {
      log.warn("[L009] {} gate DB error (fail-closed): {}", channel, ex.getMessage());
      return failClosedDecision(channel);
    }
  }

  private static GateDecision whisperWhenDisabled(boolean targetOnline) {
    return targetOnline
        ? GateDecision.allow(Channel.WHISPER)
        : GateDecision.silentDrop(Channel.WHISPER);
  }

  private static GateDecision failClosedDecision(Channel channel) {
    return channel == Channel.SOCIAL_APPLY
        ? GateDecision.silentSwallowOk(channel)
        : GateDecision.silentDrop(channel);
  }

  private static OptionalLong readPositiveLong(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return OptionalLong.empty();
      }
      long value = rs.getLong(1);
      return value > 0L ? OptionalLong.of(value) : OptionalLong.empty();
    }
  }

  private boolean isCharBlockedWithAccount(
      Connection conn, long charId, long otherAccountId, Channel channel) throws SQLException {
    OptionalLong acc = resolveAccountIdByCharacterId(conn, charId);
    if (acc.isEmpty()) {
      return false;
    }
    long charAcc = acc.getAsLong();
    if (!isMutuallyBlockedByAccounts(conn, charAcc, otherAccountId)) {
      return false;
    }
    recordAuditBestEffort(conn, channel, charAcc, otherAccountId, Action.SILENT_DROP);
    return true;
  }

  private boolean anyMemberBlockedWithAccount(
      Connection conn, Collection<Integer> memberCharIds, long otherAccountId, Channel channel)
      throws SQLException {
    if (memberCharIds == null || memberCharIds.isEmpty()) {
      return false;
    }
    for (Integer memberId : memberCharIds) {
      if (memberId != null
          && isCharBlockedWithAccount(conn, memberId.longValue(), otherAccountId, channel)) {
        return true;
      }
    }
    return false;
  }

  private boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_TABLE_EXISTS)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private void recordAuditBestEffort(
      Connection conn, Channel channel, long actorAccountId, long targetAccountId, Action action) {
    if (!auditEnabled || conn == null) {
      return;
    }
    try {
      if (conn.isReadOnly()) {
        return;
      }
      try (Statement st = conn.createStatement()) {
        st.execute(SQL_CREATE_AUDIT_TABLE);
      }
      try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_AUDIT)) {
        ps.setString(1, channel.name());
        ps.setLong(2, actorAccountId);
        ps.setLong(3, targetAccountId);
        ps.setString(4, action.name());
        ps.setLong(5, System.currentTimeMillis());
        ps.executeUpdate();
      }
    } catch (SQLException ex) {
      log.debug("[L009] Audit write skipped on {}: {}", channel, ex.getMessage());
    }
  }
}
