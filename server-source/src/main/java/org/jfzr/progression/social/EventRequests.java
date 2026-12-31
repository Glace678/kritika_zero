/* 【模块职责】校验角色教学完成标记（0x136A）；仅核验已有报告记录，不执行增删或发奖。
 * 【上游入口与下游输出】P12EventSessionService 将 TutorialSystem 0x136A 委托至本类，经 P12WaveStateDao 查询 character_tutorial_state。
 * 【线程模型与不变量】每次请求先完整解码并核对角色归属，仅确认当前角色已报告的同名教学标记。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改教学校验后运行 P12AllWavesRegression 与 P12SessionPrefsAndMiscEventRegression。
 */

package org.jfzr.progression.social;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
}
