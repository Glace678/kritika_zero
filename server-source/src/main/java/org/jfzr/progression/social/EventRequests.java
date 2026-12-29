/* 【模块职责】校验到校、活动标识和限时挑战状态；不执行支付、抽取、发物品或修改凭据。
 * 【上游入口与下游输出】0x8E56/0xD634、0x6008、0x1E9B 等经 P12 DAO 操作出勤与活动计数。
 * 【线程模型与不变量】每次申请先完整解码；同服自然日同帐号同活动只签到一次，计数不允许整型回绕。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改日期分界或事件键请运行 ZenithSocialRegression。
 */

package org.jfzr.progression.social;

import static org.jfzr.feature.P12EventSessionService.*;
import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

public final class EventRequests {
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
    String eventId = packet.opcode() == OP_SCHOOL_ATTENDANCE_V2 ? body.id() : "";
    body.done();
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
    try (PreparedStatement statement = connection.prepareStatement(insert)) {
      statement.setLong(1, account);
      statement.setString(2, eventId);
      statement.setString(3, LocalDate.now().toString());
      statement.executeUpdate();
    }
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
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    if (packet.opcode() == OP_EVENT_LUCKY_DRAW) {
      String eventId = body.id();
      int count = body.positive();
      body.done();
      incrementAndGrant(dao, characterId, packet.opcode(), "lucky_draw:" + eventId, 0L, count);
      reply.put("EventId", eventId);
      return;
    }
    long recipient = body.oid();
    int count = body.positive();
    body.done();
    incrementAndGrant(dao, characterId, packet.opcode(), "event_present_ready", recipient, count);
    reply.put("TargetOidPlayer", recipient);
    reply.put("ReceiveCount", count);
  }

  private static void incrementAndGrant(
      P12WaveStateDao dao, int characterId, int opcode, String key, long recipientOid, int count) {
    String sql = """
        INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) VALUES(?,?,?,?)
        ON CONFLICT(character_id,event_key) DO UPDATE SET
          progress_value=progress_value+excluded.progress_value,updated_at=excluded.updated_at
        WHERE typeof(progress_value)='integer' AND progress_value BETWEEN 0 AND 2147483647-excluded.progress_value
        """;
    dao.runAtomic(true, connection -> {
      long nowMillis = System.currentTimeMillis();
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        statement.setString(2, key);
        statement.setInt(3, count);
        statement.setLong(4, nowMillis);
        require(statement.executeUpdate() == 1, "activity counter overflow");
      }
      EventRewardLedger.recordAndGrant(
          connection, characterId, opcode, key, recipientOid, count, nowMillis);
      return true;
    });
  }

  public static void timeAttack(P12WaveStateDao dao, int characterId, Packet packet) {
    new SocialBody(packet).done();
    boolean expired = packet.opcode() == OP_PREVENT_LEAVING_EXPIRE;
    String sql = """
        UPDATE p12_progression_state SET state_value=?,updated_at=?
        WHERE character_id=? AND state_key='special_time_attack_state'
          AND (state_value='READY' OR (?=1 AND state_value='ACTIVE'))
        """;
    dao.runAtomic(true, connection -> {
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
