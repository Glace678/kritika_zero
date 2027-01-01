// 【模块职责】按原顺序落盘宠物形态、进化阶段、天赋及状态比例。
// 【上游入口与下游输出】普通生命周期与 P12 桥验证价格和资格后，在已有连接中写两张宠物表。
// 【线程模型与不变量】不另开事务；转移先更新两只宠物的时间，再清来源天赋并写目标。
// 【修改指南】不要在这里扣费或改变基础外观；复测两条入口、角色归属与关闭重开后的完整行。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;

final class PetAppearanceStore {
  private PetAppearanceStore() {}

  static void evolve(Connection connection, long characterId, long petSerial, int nextStage,
      String effectiveShape, long now) throws SQLException {
    String sql =
        """
        UPDATE p19_pet_instance
           SET evolve_stage = ?, shape_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, nextStage);
      ps.setString(2, effectiveShape);
      ps.setLong(3, now);
      ps.setLong(4, petSerial);
      ps.setLong(5, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update evolved pet: " + petSerial);
      }
    }
  }

  static void changeShape(Connection connection, PetInstance pet, String display, String base, long now)
      throws SQLException {
    writeDisplayed(connection, pet.characterId(), pet.petSerial(), display, now);
    saveState(connection, pet.petSerial(), base, pet.talentData(), pet.statusPercentage(), now);
  }

  static void changeTraits(Connection connection, PetInstance pet, String talent, int percentage, long now)
      throws SQLException {
    touch(connection, pet.characterId(), pet.petSerial(), now);
    saveState(connection, pet.petSerial(), pet.baseShapeId(), talent, percentage, now);
  }

  static void transferTalent(Connection connection, long characterId, PetInstance source,
      PetInstance target, long now) throws SQLException {
    touch(connection, characterId, source.petSerial(), now);
    touch(connection, characterId, target.petSerial(), now);
    saveState(connection, source.petSerial(), source.baseShapeId(), "", source.statusPercentage(), now);
    saveState(connection, target.petSerial(), target.baseShapeId(), source.talentData(), target.statusPercentage(), now);
  }

  static void saveState(
      Connection connection,
      long petSerial,
      String baseShapeId,
      String talentData,
      int statusPercentage,
      long now)
      throws SQLException {
    String sql =
        """
        INSERT INTO p19_pet_transform_state (
          pet_serial, base_shape_id, talent_data, status_percentage, updated_at
        ) VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(pet_serial) DO UPDATE SET
          base_shape_id = excluded.base_shape_id,
          talent_data = excluded.talent_data,
          status_percentage = excluded.status_percentage,
          updated_at = excluded.updated_at
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setString(2, baseShapeId == null ? "" : baseShapeId);
      ps.setString(3, talentData == null ? "" : talentData);
      ps.setInt(4, statusPercentage);
      ps.setLong(5, now);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to upsert transform state for pet: " + petSerial);
      }
    }
  }

  private static void writeDisplayed(
      Connection connection, long characterId, long petSerial, String shapeId, long now)
      throws SQLException {
    String sql =
        """
        UPDATE p19_pet_instance
           SET shape_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, shapeId);
      ps.setLong(2, now);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update pet shape_id: " + petSerial);
      }
    }
  }

  static void touch(
      Connection connection, long characterId, long petSerial, long now) throws SQLException {
    String sql =
        """
        UPDATE p19_pet_instance
           SET updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setLong(2, petSerial);
      ps.setLong(3, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to touch pet updated_at: " + petSerial);
      }
    }
  }

}
