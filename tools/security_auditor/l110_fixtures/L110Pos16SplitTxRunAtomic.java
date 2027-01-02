package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.data.dao.P12WaveStateDao;

/** 正样本 16：正常路径连续两次调用 stateDao.runAtomic 拆单扣金币与发装备，必须检出 L110-SPLIT-TX。 */
public final class L110Pos16SplitTxRunAtomic {
  public void buyAndGrantSplit(P12WaveStateDao stateDao, long charId, long price, String itemId) {
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement ps =
          conn.prepareStatement("UPDATE game_character SET gold = gold - ? WHERE id=?")) {
        ps.setLong(1, price);
        ps.setLong(2, charId);
        ps.executeUpdate();
      }
      return null;
    });
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO character_inventory(character_id, item_id) VALUES(?, ?)")) {
        ps.setLong(1, charId);
        ps.setString(2, itemId);
        ps.executeUpdate();
      }
      return null;
    });
  }
}
