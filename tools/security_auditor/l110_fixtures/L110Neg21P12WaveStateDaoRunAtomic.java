package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.dao.P12WaveStateDao;

/** 负样本 21：单次 P12WaveStateDao.runAtomic 原子执行先读后写（受 BEGIN IMMEDIATE / SAVEPOINT 保护，安全）。 */
public final class L110Neg21P12WaveStateDaoRunAtomic {
  public void settleRewardAtomic(P12WaveStateDao stateDao, long charId, long rewardGold) {
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement q =
          conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
        q.setLong(1, charId);
        try (ResultSet rs = q.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
        }
      }
      try (PreparedStatement u =
          conn.prepareStatement("UPDATE game_character SET gold = gold + ? WHERE id=?")) {
        u.setLong(1, rewardGold);
        u.setLong(2, charId);
        u.executeUpdate();
      }
      return null;
    });
  }
}
