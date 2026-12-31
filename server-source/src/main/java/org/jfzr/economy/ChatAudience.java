/* 【模块职责】按角色归属、城镇、队伍、公会或私聊对象选择接收者。
 * 【上游入口与下游输出】ChatSync 交给本类做真实接收者选择，普通发送保留原频道，审计独立写入。
 * 【线程模型与不变量】按会话执行器送达前再确认当前角色；私有攻略从不进入普通接收者集合。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖同村、换角、不同队伍和普通密聊的正常准入，不变更既有游戏协议。
 */
package org.jfzr.economy;

import static org.jfzr.economy.ChatSync.*;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

final class ChatAudience {
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(ChatAudience.class);
  record ScopeKey(boolean town, String area, Object room) {}

  private static volatile PartyMemberResolver partyResolver;
  private static final Map<Database, Boolean> CHAR_HAS_DELETE_AT =
      Collections.synchronizedMap(new WeakHashMap<>());

  static void setPartyResolver(PartyMemberResolver resolver) {
    partyResolver = resolver;
  }

  static ScopeKey scope(Session clientSession) {
    if (clientSession == null
        || clientSession.stage() != Stage.GAME
        || clientSession.playerSerial() == 0
        || clientSession.account().isEmpty()
        || clientSession.characterId() <= 0
        || clientSession.currentStage() == null
        || clientSession.currentStage().isBlank()
        || !clientSession.channel().isActive()) {
      return null;
    }
    return clientSession.villageEntry()
        ? new ScopeKey(true, clientSession.currentStage(), null)
        : new ScopeKey(false, clientSession.currentStage(), clientSession.stageRoom());
  }

  static String resolveSenderName(GameContext ctx, Database db, Session sender, int owner) {
    var character = selectedCharacter(ctx, db, sender, owner);
    return character == null ? null : ChatMessagePolicy.sanitizeSenderName(character.name(), owner);
  }

  static CharacterDao.Character selectedCharacter(GameContext ctx, Database db, Session sender, int owner) {
    CharacterDao dao = resolveCharDao(ctx, db);
    if (dao == null) {
      return null;
    }
    var selected = dao.findById(owner);
    if (selected == null) {
      return null;
    }
    if (db != null && !hasDeleteAtColumn(db)) {
      return isOwnedWithoutDeleteAt(db, sender.account(), owner) ? selected : null;
    }
    var role = dao.findByLoginAndName(sender.account(), selected.name());
    if (role == null || role.id() != owner) {
      return null;
    }
    return role;
  }

  private static boolean hasDeleteAtColumn(Database db) {
    Boolean cached = CHAR_HAS_DELETE_AT.get(db);
    if (cached != null) {
      return cached;
    }
    try (Connection conn = db.open()) {
      return hasDeleteAtColumn(db, conn);
    } catch (SQLException ex) {
      return true;
    }
  }

  private static boolean isOwnedWithoutDeleteAt(Database db, String login, int owner) {
    String sql =
        "SELECT 1 FROM game_character ch JOIN account a ON a.id = ch.account_id "
            + "WHERE LOWER(a.login) = LOWER(?) AND ch.id = ? LIMIT 1";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, login);
      ps.setInt(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("按账号校验角色归属失败: " + owner, ex);
    }
  }

  private static CharacterDao resolveCharDao(GameContext ctx, Database db) {
    if (ctx != null) {
      return ctx.characters();
    }
    return db == null ? null : new CharacterDao(db);
  }

  static Result dispatchToAudience(
      Database db,
      SessionManager sessions,
      Session sender,
      ScopeKey expected,
      int owner,
      String senderName,
      ChatRequest req,
      String message,
      String design,
      ChannelDelivery out) {
    List<Session> recipients = new ArrayList<>();
    Status lookupStatus = collectRecipients(db, sessions, sender, expected, owner, req, recipients);
    if (lookupStatus != Status.OK) {
      return new Result(lookupStatus, 0, senderName, message);
    }
    if (req.channel() != Channel.WHISPER) {
      recipients = filterBlockedRecipients(db, sender, owner, recipients);
    }
    int scheduled = 0;
    for (Session peer : recipients) {
      int recipientId = peer.characterId();
      scheduled++;
      runOnPeer(
          peer,
          () -> {
            if (sender.characterId() == owner
                && peer.characterId() == recipientId
                && scope(peer) != null
                && (req.channel() != Channel.VILLAGE || expected.equals(scope(peer)))) {
              out.send(peer, req.channel(), senderName, message, design);
            }
          });
    }
    ChatHistory.recordAudit(db, req.channel(), owner, senderName, req.targetName(), message, design, scheduled);
    return new Result(Status.OK, scheduled, senderName, message);
  }

  private static Status collectRecipients(
      Database db,
      SessionManager sessions,
      Session sender,
      ScopeKey expected,
      int owner,
      ChatRequest req,
      List<Session> recipients) {
    if (req.channel() == Channel.GLOBAL || req.channel() == Channel.MEGAPHONE) {
      addActiveGameSessions(sessions, recipients);
      return Status.OK;
    }
    if (req.channel() == Channel.VILLAGE) {
      for (Session peer : sessions.byStage(Stage.GAME)) {
        if (expected.equals(scope(peer))) {
          recipients.add(peer);
        }
      }
      return Status.OK;
    }
    if (req.channel() == Channel.PARTY) {
      return collectParty(sessions, owner, recipients);
    }
    if (req.channel() == Channel.GUILD) {
      return collectGuild(db, sessions, owner, recipients);
    }
    return collectWhisper(db, sessions, sender, owner, req.targetName(), recipients);
  }

  private static void addActiveGameSessions(SessionManager sessions, List<Session> recipients) {
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null) {
        recipients.add(peer);
      }
    }
  }

  private static Status collectParty(SessionManager sessions, int owner, List<Session> recipients) {
    PartyMemberResolver resolver = partyResolver;
    Set<Integer> members = resolver == null ? Set.of() : resolver.memberCharacterIds(owner);
    if (members == null || members.isEmpty()) {
      return Status.NO_PARTY;
    }
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null && members.contains(peer.characterId())) {
        recipients.add(peer);
      }
    }
    return recipients.isEmpty() ? Status.NO_PARTY : Status.OK;
  }

  private static Status collectGuild(
      Database db, SessionManager sessions, int owner, List<Session> recipients) {
    Set<Integer> members = guildMemberIds(db, owner);
    if (members.isEmpty()) {
      return Status.NO_GUILD;
    }
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null && members.contains(peer.characterId())) {
        recipients.add(peer);
      }
    }
    return recipients.isEmpty() ? Status.NO_GUILD : Status.OK;
  }

  private static Set<Integer> guildMemberIds(Database db, int characterId) {
    if (db == null) {
      return Set.of();
    }
    String sql =
        "SELECT m2.character_id FROM guild_member m1 "
            + "JOIN guild_member m2 ON m1.guild_id = m2.guild_id WHERE m1.character_id = ?";
    Set<Integer> out = new LinkedHashSet<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getInt(1));
        }
      }
    } catch (SQLException ex) {
      log.warn("[Chat] Guild lookup failed for char={}: {}", characterId, ex.getMessage());
      return Set.of();
    }
    return out;
  }

  private static Status collectWhisper(
      Database db,
      SessionManager sessions,
      Session sender,
      int owner,
      String targetName,
      List<Session> out) {
    if (targetName == null || targetName.isBlank() || db == null) {
      return Status.TARGET_OFFLINE;
    }
    String wanted = targetName.strip();
    int targetCharId;
    try (Connection conn = db.open()) {
      targetCharId = findActiveCharacterIdByName(db, conn, wanted);
      if (targetCharId <= 0) {
        return Status.TARGET_OFFLINE;
      }
      if (targetCharId != owner
          && tableExists(conn, "p12_friend_relation")
          && hasAccountBlockRelation(conn, targetCharId, owner)) {
        return Status.BLOCKED;
      }
    } catch (SQLException ex) {
      log.warn(
          "[Chat] Whisper target/blocklist lookup failed for target={}, sender={}: {}",
          wanted,
          owner,
          ex.getMessage());
      return Status.BLOCKED;
    }
    Session match = findOnlineSessionByCharacterId(sessions, targetCharId);
    if (match == null) {
      return Status.TARGET_OFFLINE;
    }
    out.add(match);
    if (match != sender) {
      out.add(sender);
    }
    return Status.OK;
  }

  private static Session findOnlineSessionByCharacterId(SessionManager sessions, int targetCharId) {
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (scope(peer) != null && peer.characterId() == targetCharId) {
        return peer;
      }
    }
    return null;
  }

  private static int findActiveCharacterIdByName(Database db, Connection conn, String wanted)
      throws SQLException {
    String sql =
        hasDeleteAtColumn(db, conn)
            ? "SELECT id FROM game_character WHERE name = ? AND delete_at IS NULL LIMIT 1"
            : "SELECT id FROM game_character WHERE name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, wanted);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean hasDeleteAtColumn(Database db, Connection conn) throws SQLException {
    Boolean cached = CHAR_HAS_DELETE_AT.get(db);
    if (cached != null) {
      return cached;
    }
    boolean hasTable = false;
    boolean hasDeleteAt = false;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        hasTable = true;
        if ("delete_at".equalsIgnoreCase(rs.getString("name"))) {
          hasDeleteAt = true;
          break;
        }
      }
    }
    if (hasTable) {
      CHAR_HAS_DELETE_AT.put(db, hasDeleteAt);
    }
    return hasDeleteAt;
  }

  private record BlockedTargets(Set<Integer> charIds, Set<Long> accountIds) {
    static final BlockedTargets EMPTY = new BlockedTargets(Set.of(), Set.of());

    boolean isEmpty() {
      return charIds.isEmpty() && accountIds.isEmpty();
    }

    boolean matches(Session peer) {
      if (charIds.contains(peer.characterId())) {
        return true;
      }
      return peer.accountId() > 0L && accountIds.contains(peer.accountId());
    }
  }

  private static List<Session> filterBlockedRecipients(
      Database db, Session sender, int ownerCharId, List<Session> recipients) {
    if (db == null || ownerCharId <= 0 || !hasOtherPeer(recipients, sender)) {
      return recipients;
    }
    BlockedTargets blocked;
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "p12_friend_relation")) {
        return recipients;
      }
      blocked = loadBlockedTargets(conn, ownerCharId);
    } catch (SQLException ex) {
      log.warn(
          "[Chat] Blocklist batch lookup failed for sender={}: {}",
          ownerCharId,
          ex.getMessage());
      return retainOnlySender(recipients, sender);
    }
    if (blocked.isEmpty()) {
      return recipients;
    }
    List<Session> filtered = new ArrayList<>(recipients.size());
    for (Session peer : recipients) {
      if (peer == sender || !blocked.matches(peer)) {
        filtered.add(peer);
      }
    }
    return filtered;
  }

  private static boolean hasOtherPeer(List<Session> recipients, Session sender) {
    for (Session peer : recipients) {
      if (peer != sender) {
        return true;
      }
    }
    return false;
  }

  private static List<Session> retainOnlySender(List<Session> recipients, Session sender) {
    List<Session> retained = new ArrayList<>(1);
    for (Session peer : recipients) {
      if (peer == sender) {
        retained.add(peer);
      }
    }
    return retained;
  }

  private static BlockedTargets loadBlockedTargets(Connection conn, int ownerCharId)
      throws SQLException {
    Set<Integer> charIds = new HashSet<>();
    Set<Long> accountIds = new HashSet<>();
    String sql =
        "SELECT DISTINCT peer_ch.id, peer_ch.account_id "
            + "FROM p12_friend_relation rel "
            + "JOIN game_character sender_ch ON sender_ch.id = ? "
            + "JOIN game_character sibling ON sibling.account_id = sender_ch.account_id "
            + "JOIN game_character blocker ON blocker.id = rel.character_id "
            + "JOIN game_character peer_ch ON peer_ch.account_id = blocker.account_id "
            + "WHERE rel.relation_type = 'BLOCKED' AND rel.target_name = sibling.name";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, ownerCharId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          charIds.add(rs.getInt(1));
          accountIds.add(rs.getLong(2));
        }
      }
    }
    if (charIds.isEmpty() && accountIds.isEmpty()) {
      return BlockedTargets.EMPTY;
    }
    return new BlockedTargets(charIds, accountIds);
  }

  private static boolean hasAccountBlockRelation(
      Connection conn, int recipientCharId, int senderCharId) throws SQLException {
    String sql =
        "SELECT 1 FROM game_character recipient_ch "
            + "JOIN game_character blocker ON blocker.account_id = recipient_ch.account_id "
            + "JOIN p12_friend_relation rel "
            + "ON rel.character_id = blocker.id AND rel.relation_type = 'BLOCKED' "
            + "JOIN game_character sender_ch ON sender_ch.id = ? "
            + "JOIN game_character sibling ON sibling.account_id = sender_ch.account_id "
            + "WHERE recipient_ch.id = ? AND rel.target_name = sibling.name LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, senderCharId);
      ps.setInt(2, recipientCharId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean isAccountSilenced(Database db, int ownerCharId) {
    if (ServerTuning.silenced(db, ownerCharId)) {
      return true;
    }
    if (db == null) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character owner_ch "
            + "JOIN game_character sibling ON sibling.account_id = owner_ch.account_id "
            + "JOIN p9_character_mutes m ON m.character_id = sibling.id "
            + "WHERE owner_ch.id = ? AND m.mute_until > ? LIMIT 1";
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "p9_character_mutes")) {
        return false;
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, ownerCharId);
        ps.setLong(2, AdminSupport.now());
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    } catch (SQLException ex) {
      log.warn("[Chat] Mute lookup failed for char={}: {}", ownerCharId, ex.getMessage());
      return true;
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static void runOnPeer(Session peer, Runnable task) {
    if (peer.channel().eventLoop().inEventLoop()) {
      task.run();
    } else {
      peer.channel().eventLoop().execute(task);
    }
  }

  private ChatAudience() {}
}
