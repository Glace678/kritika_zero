/*
 * 【模块职责】使用服主已显式授予本角色、绑定指定效果的隔离养成点，逐次原子记账。
 * 【上游入口与下游输出】0x3BAC → p12_progression_state 的余额、分效果等级及总进度 → 0xD03C。
 * 【线程模型与不变量】WAL 单写事务同时扣点和升级；不从 XML 上限推导余额，不从角色原存档扣点。
 * 【安全修改指南（供人类与轻量 AI 阅读）】授权键和总等级兼容键必须同事务，运行 ZenithSocialRegression。
 */
package org.jfzr.progression.social;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class AbilityLedger {
  private AbilityLedger() {}

  public static void upgrade(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    String effectId = body.id();
    body.done();
    long ownerId = session.accountId();
    require(characterId > 0 && ownerId > 0 && characterId == session.characterId(), "no actor");
    Map<String, Object> receipt = dao.runAtomic(true, connection -> {
      int remaining = spend(connection, characterId, ownerId, effectId);
      int level = advance(connection, characterId, "ability:" + effectId, effectId);
      advance(connection, characterId, "ability_level", effectId);
      return Map.of("EffectId", effectId, "Level", level, "AbilityPoint", remaining);
    });
    reply.putAll(receipt);
  }

  private static int spend(Connection connection, int characterId, long accountId, String effectId)
      throws SQLException {
    String available = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='game_character'";
    try (PreparedStatement statement = connection.prepareStatement(available);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), "missing character directory");
    }
    String sql = """
        UPDATE p12_progression_state SET level_value=level_value-1,updated_at=?
        WHERE character_id=? AND state_key='ability_points' AND state_value=?
          AND typeof(level_value)='integer' AND level_value BETWEEN 1 AND 2147483647
          AND EXISTS(SELECT 1 FROM game_character ch WHERE ch.id=? AND ch.account_id=?)
        RETURNING level_value
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, System.currentTimeMillis());
      statement.setInt(2, characterId);
      statement.setString(3, effectId);
      statement.setInt(4, characterId);
      statement.setLong(5, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "no points for this owner and effect");
        return rows.getInt(1);
      }
    }
  }

  private static int advance(Connection connection, int characterId, String key, String effectId)
      throws SQLException {
    String sql = """
        INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)
        VALUES(?,?,?,1,?)
        ON CONFLICT(character_id,state_key) DO UPDATE SET
          state_value=excluded.state_value, level_value=level_value+1,updated_at=excluded.updated_at
        WHERE typeof(level_value)='integer' AND level_value>=0 AND level_value<2147483647
        RETURNING level_value
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      statement.setString(3, effectId);
      statement.setLong(4, System.currentTimeMillis());
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "ability level overflow");
        return rows.getInt(1);
      }
    }
  }
}
