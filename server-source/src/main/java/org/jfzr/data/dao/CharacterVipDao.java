/*
 * 【模块职责】读取和更新角色 VIP 状态行。
 * 【上游入口与下游输出】当前主源码未见外部调用；find 与 upsert 对应 character_vip 的角色键。
 * 【线程模型与不变量】调用分别租借连接，缺记录返回 null，单条 UPSERT 保存。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺记录、重复修改及跨角色数据测试，不推定 VIP 生效边界。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

public final class CharacterVipDao {
  private final Database db;

  public CharacterVipDao(Database inputDb) {
    this.db = inputDb;
  }

  public CharacterVipDao.Vip find(long findId) {
    try {
      CharacterVipDao.Vip vip;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterVip =
              connection.prepareStatement(
                  "SELECT character_id, vip_point, update_time, expire_time, source, vip_step, vip_step_level, vip_max_gain_point, vip_start_time FROM character_vip WHERE character_id = ?"); ) {
        findCharacterVip.setLong(1, findId);

        try (ResultSet rows = findCharacterVip.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          vip =
              new CharacterVipDao.Vip(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getString(3),
                  rows.getString(4),
                  rows.getString(5),
                  rows.getInt(6),
                  rows.getInt(7),
                  rows.getInt(8),
                  rows.getString(9));
        }
      }

      return vip;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb VIP \u5931\u8d25: " + findId, failure);
    }
  }

  public void upsert(
      long upsertId,
      int upsertIndex,
      int inputUpsertIndex,
      int localUpsertIndex,
      int upsertIndex2,
      String upsertKey,
      String inputUpsertKey) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement insertCharacterVip =
              connection.prepareStatement(
                  "INSERT INTO character_vip(character_id, vip_point, vip_step, vip_step_level, vip_max_gain_point, expire_time, source) VALUES(?,?,?,?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET vip_point=excluded.vip_point, vip_step=excluded.vip_step, vip_step_level=excluded.vip_step_level, vip_max_gain_point=excluded.vip_max_gain_point, expire_time=excluded.expire_time, source=excluded.source"); ) {
        insertCharacterVip.setLong(1, upsertId);
        insertCharacterVip.setInt(2, upsertIndex);
        insertCharacterVip.setInt(3, inputUpsertIndex);
        insertCharacterVip.setInt(4, localUpsertIndex);
        insertCharacterVip.setInt(5, upsertIndex2);
        insertCharacterVip.setString(6, upsertKey);
        insertCharacterVip.setString(7, inputUpsertKey == null ? "" : inputUpsertKey);
        insertCharacterVip.executeUpdate();
      }
    } catch (Exception failure) {
      throw new IllegalStateException("\u5199 VIP \u5931\u8d25: " + upsertId, failure);
    }
  }

  public static record Vip(
      long characterId,
      int vipPoint,
      String updateTime,
      String expireTime,
      String source,
      int vipStep,
      int vipStepLevel,
      int vipMaxGainPoint,
      String vipStartTime) {}
}
