// 【模块职责】将毕业标记和双方金币、精华奖励放在同一事务内。
// 【上游入口与下游输出】P12FriendMentorService.claimGraduation 调用；未达条件时不领取。
// 【线程模型与不变量】任一角色无法收取完整金币时抛业务拒绝，所有奖励和毕业标记一起回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试正常发放、钱包上限、解除上限后的领取和普通重放，保持奖励数值不变。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService.MentorBinding;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_ESSENCE;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_GOLD;
import static org.jfzr.feature.P12FriendMentorService.GRADUATION_POINTS;
import static org.jfzr.feature.P12FriendMentorService.ensureMentorSchema;
import static org.jfzr.feature.P12FriendMentorService.exec;

final class MentorGraduation {
  private MentorGraduation() {}

  static boolean claim(P12WaveStateDao stateDao, long bindingId) {
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureMentorSchema(conn);
          MentorBinding b = MentorReadModel.queryBinding(conn, bindingId);
          if (!"ACTIVE".equals(b.status()) || b.graduated() || b.milestonePoints() < GRADUATION_POINTS) {
            return false;
          }
          int n =
              exec(
                  conn,
                  "UPDATE p12_mentor_binding SET status='GRADUATED',graduation_claimed=1,updated_at=? "
                      + "WHERE id=? AND graduation_claimed=0 AND status='ACTIVE'",
                  Instant.now().getEpochSecond(),
                  bindingId);
          if (n != 1) {
            return false;
          }
          grantGraduationReward(conn, b.mentorId());
          grantGraduationReward(conn, b.apprenticeId());
          return true;
        });
  }

  private static void grantGraduationReward(Connection conn, long characterId) throws SQLException {
    int credited = exec(
        conn,
        "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
        GRADUATION_GOLD,
        characterId,
        GRADUATION_GOLD);
    if (credited != 1) {
      throw new BusinessRejectionException("graduation_gold_unavailable");
    }
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS p9_goods(owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),PRIMARY KEY(owner,item))");
    exec(
        conn,
        "INSERT INTO p9_goods VALUES(?,'P9_Essence',?) ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        characterId,
        GRADUATION_ESSENCE);
  }
}
