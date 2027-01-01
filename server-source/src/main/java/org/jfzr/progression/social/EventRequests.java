/* 【模块职责】校验角色教学完成标记（0x136A）；仅核验已有报告记录，不执行增删或发奖。
 * 【上游入口与下游输出】P12EventSessionService 将 TutorialSystem 0x136A 委托至本类，经 P12WaveStateDao 查询 character_tutorial_state。
 * 【线程模型与不变量】每次请求先完整解码并核对角色归属，仅确认当前角色已报告的同名教学标记。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改教学校验后运行 P12AllWavesRegression 与 P12SessionPrefsAndMiscEventRegression。
 */

package org.jfzr.progression.social;

import static org.jfzr.feature.P12EventSessionService.*;
import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.SocialBody;

public final class EventRequests {
  private static final Set<String> ACTIVE_SCHOOL_EVENTS =
      Set.of("Campus", "P12_SCHOOL_ATTENDANCE_DEFAULT");
  private static final Set<String> ACTIVE_LUCKY_DRAW_EVENTS =
      Set.of("record", "P12_LUCKY_DRAW_DEFAULT");
  private static final int MAX_CLIENT_REQUEST_COUNT = 5;
  private static final int FIXED_PROGRESS_STEP = 1;
  private static final int DEFAULT_DAILY_LIMIT = 1;
  private static final String DAILY_PARTICIPATION_DDL = """
      CREATE TABLE IF NOT EXISTS p12_event_daily_participation(
        character_id INTEGER NOT NULL,
        event_key TEXT NOT NULL,
        business_day TEXT NOT NULL,
        play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0),
        updated_at INTEGER NOT NULL,
        PRIMARY KEY(character_id,event_key,business_day)
      ) WITHOUT ROWID
      """;
  private static final String DAILY_PARTICIPATION_UPSERT = """
      INSERT INTO p12_event_daily_participation(
        character_id,event_key,business_day,play_count,updated_at)
      VALUES(?,?,?,1,?)
      ON CONFLICT(character_id,event_key,business_day) DO UPDATE SET
        play_count=play_count+1,
        updated_at=excluded.updated_at
      WHERE play_count < ?
      """;
  private static final String PROGRESS_UPSERT = """
      INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) VALUES(?,?,?,?)
      ON CONFLICT(character_id,event_key) DO UPDATE SET
        progress_value=progress_value+excluded.progress_value,updated_at=excluded.updated_at
      WHERE typeof(progress_value)='integer' AND progress_value BETWEEN 0 AND 2147483647-excluded.progress_value
      RETURNING progress_value
      """;

  private EventRequests() {}

  // 0xD04F 已明确由 CharacterTutorialDao.report 写入。0x136A 含义不足以增删报告；
  // 仅可确认当前角色已有的同名标记，不能把客户端请求当作已完成的证据。
  public static void tutorial(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    String player = body.id();
    String tutorial = body.id();
    body.done();
    require(tutorial.length() <= 1023, "tutorial identifier too long");
    dao.runAtomic(true, connection -> {
      CommunityIdentity actor = CommunityIdentity.owner(connection, session);
      require(actor.characterId() == characterId && actor.name().equals(player), "wrong tutorial owner");
      String available = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='character_tutorial_state'";
      try (PreparedStatement query = connection.prepareStatement(available);
          ResultSet rows = query.executeQuery()) {
        require(rows.next(), "no tutorial directory");
      }
      String exists = "SELECT 1 FROM character_tutorial_state WHERE character_id=? AND tutorial_id=?";
      try (PreparedStatement query = connection.prepareStatement(exists)) {
        query.setInt(1, characterId);
        query.setString(2, tutorial);
        try (ResultSet rows = query.executeQuery()) {
          require(rows.next(), "tutorial was not reported by this character");
        }
      }
      return true;
    });
    reply.put("PlayerId", player);
    reply.put("TutorialId", tutorial);
  }

  public static void school(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    boolean isV2 = packet.opcode() == OP_SCHOOL_ATTENDANCE_V2;
    String eventId = isV2 ? body.id() : "";
    body.done();
    require(!isV2 || ACTIVE_SCHOOL_EVENTS.contains(eventId), "unregistered school attendance event");
    int updated = dao.runAtomic(true, connection -> {
      CommunityIdentity actor = CommunityIdentity.owner(connection, session);
      require(actor.characterId() == characterId, "attendance owner changed");
      return attend(connection, actor.accountId(), eventId);
    });
    reply.put("AccountAttendCount", updated);
    if (!eventId.isEmpty()) {
      reply.put("EventId", eventId);
    }
  }

  private static int attend(Connection connection, long account, String eventId) throws SQLException {
    require(eventId.isEmpty() || ACTIVE_SCHOOL_EVENTS.contains(eventId),
        "unregistered school attendance event");
    String schema = """
        CREATE TABLE IF NOT EXISTS p14_school_attendance(
          account_id INTEGER NOT NULL,event_id TEXT NOT NULL,server_day TEXT NOT NULL,
          PRIMARY KEY(account_id,event_id,server_day)) WITHOUT ROWID
        """;
    try (Statement statement = connection.createStatement()) {
      statement.execute(schema);
    }
    String insert = """
        INSERT INTO p14_school_attendance(account_id,event_id,server_day) VALUES(?,?,?)
        ON CONFLICT(account_id,event_id,server_day) DO NOTHING
        """;
    int inserted;
    try (PreparedStatement statement = connection.prepareStatement(insert)) {
      statement.setLong(1, account);
      statement.setString(2, eventId);
      statement.setString(3, DailyGrants.businessDay().toString());
      inserted = statement.executeUpdate();
    }
    require(inserted == 1, "already attended on current business day");
    String select = "SELECT count(*) FROM p14_school_attendance WHERE account_id=? AND event_id=?";
    try (PreparedStatement statement = connection.prepareStatement(select)) {
      statement.setLong(1, account);
      statement.setString(2, eventId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next() && rows.getLong(1) <= Integer.MAX_VALUE, "bad attendance count");
        return rows.getInt(1);
      }
    }
  }

  public static void recordEvent(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> reply) {
    require(session != null, "missing session");
    recordEventInternal(dao, characterId, session, packet, reply);
  }

  /**
   * @deprecated 无会话公共重载仅保留供既有测试兼容；所有网络路径必须调用带 {@link Session} 参数的权威重载。
   */
  @Deprecated
  public static void recordEvent(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> reply) {
    recordEventInternal(dao, characterId, null, packet, reply);
  }

  private static void recordEventInternal(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    if (packet.opcode() == OP_EVENT_LUCKY_DRAW) {
      String eventId = body.id();
      int requestedCount = body.positive();
      body.done();
      require(ACTIVE_LUCKY_DRAW_EVENTS.contains(eventId), "unregistered lucky draw event");
      require(requestedCount <= MAX_CLIENT_REQUEST_COUNT, "requested count exceeds server limit");
      String key = "lucky_draw:" + eventId;
      claimDailyProgressAndGrant(
          dao,
          characterId,
          session,
          packet.opcode(),
          key,
          key,
          0L,
          DEFAULT_DAILY_LIMIT,
          FIXED_PROGRESS_STEP);
      reply.put("EventId", eventId);
      return;
    }
    require(packet.opcode() == OP_EVENT_PRESENT_READY, "unsupported event opcode");
    long recipient = body.oid();
    int requestedCount = body.positive();
    body.done();
    require(requestedCount <= MAX_CLIENT_REQUEST_COUNT, "requested count exceeds server limit");
    require(recipient != characterId, "cannot present reward to self");
    claimDailyProgressAndGrant(
        dao,
        characterId,
        session,
        packet.opcode(),
        "event_present_ready",
        "event_present_ready",
        recipient,
        DEFAULT_DAILY_LIMIT,
        FIXED_PROGRESS_STEP);
    reply.put("TargetOidPlayer", recipient);
    reply.put("ReceiveCount", FIXED_PROGRESS_STEP);
  }

  private static int claimDailyProgressAndGrant(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      int opcode,
      String dailyKey,
      String progressKey,
      long recipientOid,
      int dailyLimit,
      int fixedStep) {
    require(characterId > 0 && dailyLimit > 0 && fixedStep > 0, "invalid event participation claim");
    require(dailyKey != null && !dailyKey.isBlank(), "missing daily event key");
    require(progressKey != null && !progressKey.isBlank(), "missing progress event key");
    String businessDay = DailyGrants.businessDay().toString();
    long nowMillis = System.currentTimeMillis();
    String idempotencyKey = "daily:" + businessDay;
    return dao.runAtomic(true, connection -> {
      CommunityIdentity actor = requireActor(connection, characterId, session);
      if (opcode == OP_EVENT_PRESENT_READY) {
        requireValidRecipient(connection, actor, recipientOid);
      }
      ensureDailyParticipationTable(connection);
      recordDailyParticipation(connection, characterId, dailyKey, businessDay, dailyLimit, nowMillis);
      int updated = incrementProgressInTx(connection, characterId, progressKey, fixedStep, nowMillis);
      EventRewardLedger.recordAndGrant(
          connection,
          characterId,
          opcode,
          progressKey,
          idempotencyKey,
          recipientOid,
          fixedStep,
          nowMillis);
      return updated;
    });
  }

  private static CommunityIdentity requireActor(
      Connection connection, int characterId, Session session) throws SQLException {
    if (session != null) {
      CommunityIdentity actor = CommunityIdentity.owner(connection, session);
      require(actor.characterId() == characterId, "event actor mismatch");
      return actor;
    }
    return requireActiveCharacter(connection, characterId, "event actor unavailable or banned");
  }

  private static void requireValidRecipient(
      Connection connection, CommunityIdentity actor, long recipientOid) throws SQLException {
    require(recipientOid > 0L && recipientOid <= Integer.MAX_VALUE, "invalid recipient");
    require(recipientOid != actor.characterId(), "cannot present reward to self");
    CommunityIdentity recipient =
        requireActiveCharacter(connection, (int) recipientOid, "recipient unavailable or banned");
    if (TradeModels.tableExists(connection, "p12_friend_relation")) {
      require(
          !FriendLedger.isBlockedBetweenAccounts(connection, actor.accountId(), recipient.accountId()),
          "blocked between accounts");
    }
  }

  private static CommunityIdentity requireActiveCharacter(
      Connection connection, int characterId, String reason) throws SQLException {
    require(characterId > 0, reason);
    CommunityIdentity.requireDirectory(connection);
    String sql = """
        SELECT ch.id, ch.account_id, a.login, ch.name, ch.level
        FROM game_character ch
        JOIN account a ON a.id = ch.account_id
        WHERE ch.id = ? AND ch.delete_at IS NULL AND a.banned = 0
        LIMIT 2
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), reason);
        CommunityIdentity identity =
            new CommunityIdentity(
                rows.getInt(1),
                rows.getLong(2),
                rows.getString(3),
                rows.getString(4),
                rows.getInt(5));
        require(!rows.next(), "ambiguous character");
        require(identity.characterId() > 0 && identity.accountId() > 0, reason);
        return identity;
      }
    }
  }

  public static int claimDailyProgress(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      String dailyKey,
      String progressKey,
      int dailyLimit,
      int fixedStep) {
    require(session != null, "missing session");
    return claimDailyProgressInternal(
        dao, characterId, session, dailyKey, progressKey, dailyLimit, fixedStep);
  }

  /**
   * @deprecated 无会话公共重载仅保留供既有测试兼容；所有网络路径必须调用带 {@link Session} 参数的权威重载。
   */
  @Deprecated
  public static int claimDailyProgress(
      P12WaveStateDao dao,
      int characterId,
      String dailyKey,
      String progressKey,
      int dailyLimit,
      int fixedStep) {
    return claimDailyProgressInternal(
        dao, characterId, null, dailyKey, progressKey, dailyLimit, fixedStep);
  }

  private static int claimDailyProgressInternal(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      String dailyKey,
      String progressKey,
      int dailyLimit,
      int fixedStep) {
    require(characterId > 0 && dailyLimit > 0 && fixedStep > 0, "invalid event participation claim");
    require(dailyKey != null && !dailyKey.isBlank(), "missing daily event key");
    require(progressKey != null && !progressKey.isBlank(), "missing progress event key");
    String businessDay = DailyGrants.businessDay().toString();
    long nowMillis = System.currentTimeMillis();
    return dao.runAtomic(true, connection -> {
      requireActor(connection, characterId, session);
      ensureDailyParticipationTable(connection);
      recordDailyParticipation(connection, characterId, dailyKey, businessDay, dailyLimit, nowMillis);
      return incrementProgressInTx(connection, characterId, progressKey, fixedStep, nowMillis);
    });
  }

  private static void ensureDailyParticipationTable(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DAILY_PARTICIPATION_DDL);
    }
  }

  private static void recordDailyParticipation(
      Connection connection,
      int characterId,
      String dailyKey,
      String businessDay,
      int dailyLimit,
      long nowMillis) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(DAILY_PARTICIPATION_UPSERT)) {
      statement.setInt(1, characterId);
      statement.setString(2, dailyKey);
      statement.setString(3, businessDay);
      statement.setLong(4, nowMillis);
      statement.setInt(5, dailyLimit);
      require(statement.executeUpdate() == 1, "daily event limit reached");
    }
  }

  private static int incrementProgressInTx(
      Connection connection, int characterId, String key, int step, long nowMillis) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(PROGRESS_UPSERT)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      statement.setInt(3, step);
      statement.setLong(4, nowMillis);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "activity counter overflow");
        return rows.getInt(1);
      }
    }
  }

  public static void timeAttack(
      P12WaveStateDao dao, int characterId, Session session, Packet packet) {
    require(session != null, "missing session");
    timeAttackInternal(dao, characterId, session, packet);
  }

  /**
   * @deprecated 无会话公共重载仅保留供既有测试兼容；所有网络路径必须调用带 {@link Session} 参数的权威重载。
   */
  @Deprecated
  public static void timeAttack(P12WaveStateDao dao, int characterId, Packet packet) {
    timeAttackInternal(dao, characterId, null, packet);
  }

  private static void timeAttackInternal(
      P12WaveStateDao dao, int characterId, Session session, Packet packet) {
    new SocialBody(packet).done();
    boolean expired = packet.opcode() == OP_PREVENT_LEAVING_EXPIRE;
    String sql = """
        UPDATE p12_progression_state SET state_value=?,updated_at=?
        WHERE character_id=? AND state_key='special_time_attack_state'
          AND (state_value='READY' OR (?=1 AND state_value='ACTIVE'))
        """;
    dao.runAtomic(true, connection -> {
      requireActor(connection, characterId, session);
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, expired ? "EXPIRED" : "CLAIMED");
        statement.setLong(2, System.currentTimeMillis());
        statement.setInt(3, characterId);
        statement.setInt(4, expired ? 1 : 0);
        require(statement.executeUpdate() == 1, "challenge not ready or already closed");
      }
      return true;
    });
  }
}
