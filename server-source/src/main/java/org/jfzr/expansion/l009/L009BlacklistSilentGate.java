/* 【模块职责】提供账号级双向静默黑名单隔离闸门，覆盖私聊、组队、交易、好友与师徒 5 条社交链路，并显式标记 c2s_direct_reply 无泄露伪回执模式。
 * 【上游入口与下游输出】由次日串行接线清单挂载至各社交入口，只读复用 FriendLedger 判定并按 Database 实例惰性一次性初始化审计表。
 * 【线程模型与不变量】实例不可变；不存在目标与未知账号均 Fail-Closed 且与被拉黑不可区分；热路径审计仅执行纯 INSERT 零 DDL。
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
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.social.community.FriendLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009BlacklistSilentGate {
  private static final Logger log = LoggerFactory.getLogger(L009BlacklistSilentGate.class);
  public static final String ENABLED_PROPERTY = "jfzr.l009.silentGate.enabled";
  public static final String AUDIT_PROPERTY = "jfzr.l009.silentGate.audit";
  public static final String AUDIT_TABLE = "l009_silent_gate_audit";
  public static final int OP_DIRECT_REPLY_PARTY_INVITE = 57821;
  public static final int OP_DIRECT_REPLY_PARTY_JOIN = 7209;
  public static final int OP_DIRECT_REPLY_TRADE_BEGIN = 26749;
  public static final int OP_DIRECT_REPLY_FRIEND_ADD = 31748;

  private static final int MAX_TRACKED_DB_URLS = 1_024;
  private static final Map<Database, Boolean> INITIALIZED_DATABASES =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Set<String> INITIALIZED_DB_URLS = ConcurrentHashMap.newKeySet();
  private static final Map<Connection, Boolean> INITIALIZED_CONNECTIONS =
      Collections.synchronizedMap(new WeakHashMap<>());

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

  public enum DirectReplyMode {
    NONE,
    PSEUDO_OK_NO_LEAK
  }

  public record GateDecision(
      Channel channel,
      Action action,
      int wireResultCode,
      boolean deliverToTarget,
      boolean echoToSender,
      boolean mutateState,
      DirectReplyMode directReplyMode,
      int directReplyOpcode) {

    public boolean isAllowed() {
      return action == Action.ALLOW;
    }

    public boolean isSilentIntercept() {
      return action != Action.ALLOW;
    }

    public boolean requiresDirectReply() {
      return directReplyMode != DirectReplyMode.NONE && directReplyOpcode > 0;
    }

    public ChatSync.Status whisperStatus() {
      return isAllowed() ? ChatSync.Status.OK : ChatSync.Status.TARGET_OFFLINE;
    }

    public static GateDecision allow(Channel channel) {
      return new GateDecision(channel, Action.ALLOW, 0, true, true, true, DirectReplyMode.NONE, 0);
    }

    public static GateDecision silentDrop(Channel channel) {
      int replyOpcode = directReplyOpcodeFor(channel);
      DirectReplyMode mode = replyOpcode > 0
          ? DirectReplyMode.PSEUDO_OK_NO_LEAK
          : DirectReplyMode.NONE;
      return new GateDecision(channel, Action.SILENT_DROP, 0, false, false, false, mode, replyOpcode);
    }

    public static GateDecision silentSwallowOk(Channel channel) {
      int replyOpcode = directReplyOpcodeFor(channel);
      DirectReplyMode mode = replyOpcode > 0
          ? DirectReplyMode.PSEUDO_OK_NO_LEAK
          : DirectReplyMode.NONE;
      return new GateDecision(
          channel, Action.SILENT_SWALLOW_OK, 0, false, false, false, mode, replyOpcode);
    }
  }

  public static int directReplyOpcodeFor(Channel channel) {
    if (channel == null) {
      return 0;
    }
    return switch (channel) {
      case PARTY_INVITE -> OP_DIRECT_REPLY_PARTY_INVITE;
      case PARTY_JOIN -> OP_DIRECT_REPLY_PARTY_JOIN;
      case TRADE_REQUEST -> OP_DIRECT_REPLY_TRADE_BEGIN;
      case SOCIAL_APPLY -> OP_DIRECT_REPLY_FRIEND_ADD;
      case WHISPER -> 0;
    };
  }

  public static boolean isDirectReplyOpcode(int opcode) {
    return opcode == OP_DIRECT_REPLY_PARTY_INVITE
        || opcode == OP_DIRECT_REPLY_PARTY_JOIN
        || opcode == OP_DIRECT_REPLY_TRADE_BEGIN
        || opcode == OP_DIRECT_REPLY_FRIEND_ADD;
  }

  public static void ensureAuditTableInitialized(Database db) {
    if (db == null || Boolean.TRUE.equals(INITIALIZED_DATABASES.get(db))) {
      return;
    }
    try (Connection conn = db.open()) {
      ensureAuditTableOnce(db, conn);
    } catch (SQLException | RuntimeException ex) {
      log.debug("[L009] Lazy audit table bootstrap skipped: {}", ex.getMessage());
    }
  }

  private final boolean enabled;
  private final boolean auditEnabled;

  public L009BlacklistSilentGate(boolean enabled, boolean auditEnabled) {
    this.enabled = enabled;
    this.auditEnabled = auditEnabled;
  }

  public static L009BlacklistSilentGate fromSystemProperties() {
    boolean gateOn = Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
    boolean auditOn = Boolean.parseBoolean(System.getProperty(AUDIT_PROPERTY, "true"));
    return new L009BlacklistSilentGate(gateOn, auditOn);
  }

  public boolean isEnabled() {
    return enabled;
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
    if (!enabled) {
      return whisperWhenDisabled(targetOnline);
    }
    return withDatabase(db, Channel.WHISPER,
        conn -> evaluateWhisperInternal(db, conn, senderCharId, targetName, targetOnline));
  }

  public GateDecision evaluateWhisper(
      Connection conn, long senderCharId, String targetName, boolean targetOnline) {
    return evaluateWhisperInternal(null, conn, senderCharId, targetName, targetOnline);
  }

  private GateDecision evaluateWhisperInternal(
      Database db, Connection conn, long senderCharId, String targetName, boolean targetOnline) {
    if (!enabled) {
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
            db, conn, Channel.WHISPER, senderAcc.getAsLong(), targetAcc.getAsLong(), Action.SILENT_DROP);
        return GateDecision.silentDrop(Channel.WHISPER);
      }
      if (!targetOnline || senderAcc.isEmpty() || targetAcc.isEmpty()) {
        return GateDecision.silentDrop(Channel.WHISPER);
      }
      return GateDecision.allow(Channel.WHISPER);
    } catch (SQLException | RuntimeException ex) {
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
        conn -> evaluatePartyInviteInternal(db, conn, inviterCharId, partyMemberCharIds, inviteeName));
  }

  public GateDecision evaluatePartyInvite(Connection conn, long inviterCharId, String inviteeName) {
    return evaluatePartyInvite(conn, inviterCharId, Collections.emptyList(), inviteeName);
  }

  public GateDecision evaluatePartyInvite(
      Connection conn,
      long inviterCharId,
      Collection<Integer> partyMemberCharIds,
      String inviteeName) {
    return evaluatePartyInviteInternal(null, conn, inviterCharId, partyMemberCharIds, inviteeName);
  }

  private GateDecision evaluatePartyInviteInternal(
      Database db,
      Connection conn,
      long inviterCharId,
      Collection<Integer> partyMemberCharIds,
      String inviteeName) {
    if (!enabled) {
      return GateDecision.allow(Channel.PARTY_INVITE);
    }
    if (conn == null || inviterCharId <= 0L) {
      return GateDecision.silentDrop(Channel.PARTY_INVITE);
    }
    try {
      OptionalLong inviteeAcc = resolveAccountIdByCharacterName(conn, inviteeName);
      if (inviteeAcc.isEmpty()) {
        return GateDecision.silentDrop(Channel.PARTY_INVITE);
      }
      long targetAcc = inviteeAcc.getAsLong();
      if (isCharBlockedWithAccount(db, conn, inviterCharId, targetAcc, Channel.PARTY_INVITE)
          || anyMemberBlockedWithAccount(db, conn, partyMemberCharIds, targetAcc, Channel.PARTY_INVITE)) {
        return GateDecision.silentDrop(Channel.PARTY_INVITE);
      }
      return GateDecision.allow(Channel.PARTY_INVITE);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Party invite gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.PARTY_INVITE);
    }
  }

  public GateDecision evaluatePartyJoin(
      Database db, long requesterCharId, Collection<Integer> partyMemberCharIds) {
    return withDatabase(db, Channel.PARTY_JOIN,
        conn -> evaluatePartyJoinInternal(db, conn, requesterCharId, partyMemberCharIds));
  }

  public GateDecision evaluatePartyJoin(
      Connection conn, long requesterCharId, Collection<Integer> partyMemberCharIds) {
    return evaluatePartyJoinInternal(null, conn, requesterCharId, partyMemberCharIds);
  }

  private GateDecision evaluatePartyJoinInternal(
      Database db, Connection conn, long requesterCharId, Collection<Integer> partyMemberCharIds) {
    if (!enabled) {
      return GateDecision.allow(Channel.PARTY_JOIN);
    }
    if (conn == null || requesterCharId <= 0L) {
      return GateDecision.silentDrop(Channel.PARTY_JOIN);
    }
    try {
      OptionalLong requesterAcc = resolveAccountIdByCharacterId(conn, requesterCharId);
      if (requesterAcc.isEmpty()
          || anyMemberBlockedWithAccount(
              db, conn, partyMemberCharIds, requesterAcc.getAsLong(), Channel.PARTY_JOIN)) {
        return GateDecision.silentDrop(Channel.PARTY_JOIN);
      }
      return GateDecision.allow(Channel.PARTY_JOIN);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Party join gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.PARTY_JOIN);
    }
  }

  public GateDecision evaluateTradeRequest(Database db, long initiatorCharId, String targetName) {
    return withDatabase(db, Channel.TRADE_REQUEST,
        conn -> evaluateTradeRequestInternal(db, conn, initiatorCharId, targetName));
  }

  public GateDecision evaluateTradeRequest(
      Connection conn, long initiatorCharId, String targetName) {
    return evaluateTradeRequestInternal(null, conn, initiatorCharId, targetName);
  }

  private GateDecision evaluateTradeRequestInternal(
      Database db, Connection conn, long initiatorCharId, String targetName) {
    if (!enabled) {
      return GateDecision.allow(Channel.TRADE_REQUEST);
    }
    if (conn == null || initiatorCharId <= 0L) {
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
    try {
      OptionalLong initiatorAcc = resolveAccountIdByCharacterId(conn, initiatorCharId);
      OptionalLong targetAcc = resolveAccountIdByCharacterName(conn, targetName);
      if (initiatorAcc.isEmpty() || targetAcc.isEmpty()) {
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      if (isMutuallyBlockedByAccounts(conn, initiatorAcc.getAsLong(), targetAcc.getAsLong())) {
        recordAuditBestEffort(
            db, conn, Channel.TRADE_REQUEST, initiatorAcc.getAsLong(), targetAcc.getAsLong(), Action.SILENT_DROP);
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      return GateDecision.allow(Channel.TRADE_REQUEST);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Trade gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
  }

  public GateDecision evaluateTradeRequestByIds(
      Database db, long initiatorCharId, long targetCharId) {
    return withDatabase(db, Channel.TRADE_REQUEST,
        conn -> evaluateTradeRequestByIdsInternal(db, conn, initiatorCharId, targetCharId));
  }

  public GateDecision evaluateTradeRequestByIds(
      Connection conn, long initiatorCharId, long targetCharId) {
    return evaluateTradeRequestByIdsInternal(null, conn, initiatorCharId, targetCharId);
  }

  private GateDecision evaluateTradeRequestByIdsInternal(
      Database db, Connection conn, long initiatorCharId, long targetCharId) {
    if (!enabled) {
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
            db, conn, Channel.TRADE_REQUEST, initiatorAcc.getAsLong(), targetAcc.getAsLong(), Action.SILENT_DROP);
        return GateDecision.silentDrop(Channel.TRADE_REQUEST);
      }
      return GateDecision.allow(Channel.TRADE_REQUEST);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Trade-by-ID gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentDrop(Channel.TRADE_REQUEST);
    }
  }

  public GateDecision evaluateSocialApply(
      Connection conn, long requesterAccountId, long targetAccountId) {
    if (!enabled) {
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    }
    if (conn == null || requesterAccountId <= 0L || targetAccountId <= 0L) {
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
    try {
      if (isMutuallyBlockedByAccounts(conn, requesterAccountId, targetAccountId)) {
        recordAuditBestEffort(
            null, conn, Channel.SOCIAL_APPLY, requesterAccountId, targetAccountId, Action.SILENT_SWALLOW_OK);
        return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
      }
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Social apply gate query failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
  }

  public GateDecision evaluateSocialApplyByCharIds(
      Connection conn, long requesterCharId, long targetCharId) {
    if (!enabled) {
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
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Social apply char-ID lookup failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
  }

  public GateDecision evaluateSocialApplyByCharName(
      Connection conn, long requesterCharId, String targetName) {
    if (!enabled) {
      return GateDecision.allow(Channel.SOCIAL_APPLY);
    }
    if (conn == null || requesterCharId <= 0L || targetName == null || targetName.isBlank()) {
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
    try {
      OptionalLong reqAcc = resolveAccountIdByCharacterId(conn, requesterCharId);
      OptionalLong tgtAcc = resolveAccountIdByCharacterName(conn, targetName);
      if (reqAcc.isEmpty() || tgtAcc.isEmpty()) {
        return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
      }
      return evaluateSocialApply(conn, reqAcc.getAsLong(), tgtAcc.getAsLong());
    } catch (SQLException | RuntimeException ex) {
      log.warn("[L009] Social apply name lookup failed (fail-closed): {}", ex.getMessage());
      return GateDecision.silentSwallowOk(Channel.SOCIAL_APPLY);
    }
  }

  private GateDecision withDatabase(
      Database db, Channel channel, Function<Connection, GateDecision> evaluator) {
    if (!enabled) {
      return GateDecision.allow(channel);
    }
    if (db == null) {
      return failClosedDecision(channel);
    }
    try (Connection conn = db.open()) {
      return evaluator.apply(conn);
    } catch (SQLException | RuntimeException ex) {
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
      Database db, Connection conn, long charId, long otherAccountId, Channel channel)
      throws SQLException {
    OptionalLong acc = resolveAccountIdByCharacterId(conn, charId);
    if (acc.isEmpty()) {
      return true;
    }
    long charAcc = acc.getAsLong();
    if (!isMutuallyBlockedByAccounts(conn, charAcc, otherAccountId)) {
      return false;
    }
    recordAuditBestEffort(db, conn, channel, charAcc, otherAccountId, Action.SILENT_DROP);
    return true;
  }

  private boolean anyMemberBlockedWithAccount(
      Database db,
      Connection conn,
      Collection<Integer> memberCharIds,
      long otherAccountId,
      Channel channel)
      throws SQLException {
    if (memberCharIds == null || memberCharIds.isEmpty()) {
      return false;
    }
    for (Integer memberId : memberCharIds) {
      if (memberId != null
          && isCharBlockedWithAccount(db, conn, memberId.longValue(), otherAccountId, channel)) {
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

  private static void ensureAuditTableOnce(Database db, Connection conn) throws SQLException {
    if (db != null) {
      if (Boolean.TRUE.equals(INITIALIZED_DATABASES.get(db))) {
        return;
      }
      synchronized (db) {
        if (Boolean.TRUE.equals(INITIALIZED_DATABASES.get(db))) {
          return;
        }
        createAuditTable(conn);
        INITIALIZED_DATABASES.put(db, Boolean.TRUE);
        markUrlInitialized(readJdbcUrl(conn));
      }
      return;
    }
    String url = readJdbcUrl(conn);
    if (url != null && !url.isBlank()) {
      if (INITIALIZED_DB_URLS.contains(url)) {
        return;
      }
      synchronized (INITIALIZED_DB_URLS) {
        if (INITIALIZED_DB_URLS.contains(url)) {
          return;
        }
        createAuditTable(conn);
        markUrlInitialized(url);
      }
      return;
    }
    if (Boolean.TRUE.equals(INITIALIZED_CONNECTIONS.get(conn))) {
      return;
    }
    synchronized (INITIALIZED_CONNECTIONS) {
      if (Boolean.TRUE.equals(INITIALIZED_CONNECTIONS.get(conn))) {
        return;
      }
      createAuditTable(conn);
      INITIALIZED_CONNECTIONS.put(conn, Boolean.TRUE);
    }
  }

  private static void createAuditTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(SQL_CREATE_AUDIT_TABLE);
    }
  }

  private static void markUrlInitialized(String url) {
    if (url == null || url.isBlank()) {
      return;
    }
    if (INITIALIZED_DB_URLS.size() >= MAX_TRACKED_DB_URLS) {
      INITIALIZED_DB_URLS.clear();
    }
    INITIALIZED_DB_URLS.add(url);
  }

  private static String readJdbcUrl(Connection conn) {
    try {
      var meta = conn.getMetaData();
      return meta == null ? null : meta.getURL();
    } catch (SQLException | RuntimeException ignored) {
      return null;
    }
  }

  private void recordAuditBestEffort(
      Database db,
      Connection conn,
      Channel channel,
      long actorAccountId,
      long targetAccountId,
      Action action) {
    if (!auditEnabled || conn == null) {
      return;
    }
    try {
      if (conn.isReadOnly()) {
        return;
      }
      ensureAuditTableOnce(db, conn);
      try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_AUDIT)) {
        ps.setString(1, channel.name());
        ps.setLong(2, actorAccountId);
        ps.setLong(3, targetAccountId);
        ps.setString(4, action.name());
        ps.setLong(5, System.currentTimeMillis());
        ps.executeUpdate();
      }
    } catch (SQLException | RuntimeException ex) {
      log.debug("[L009] Audit write skipped on {}: {}", channel, ex.getMessage());
    }
  }
}
