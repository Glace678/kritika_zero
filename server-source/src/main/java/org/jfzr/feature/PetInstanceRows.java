/* 【职责】名单、当前出战、单只详情与远征投影复用同一宠物行布局。
 * 【上下游】查询已存在的实例表与可选换形表，输出生命周期服务的 PetInstance。
 * 【不变量】前十四个槽位固定；无换形表仍采用本次规则的百分比，不写入兼容数据。
 * 【修改指南】改列顺序时一起核对新/旧结构、换形默认值、原始形态和更新时间。 */
package org.jfzr.feature;

import static org.jfzr.economy.TradeModels.tableExists;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;

final class PetInstanceRows {
  private PetInstanceRows() {}

  static String select(boolean transformTable) {
    return select(transformTable, "");
  }

  static String withExpedition(boolean transformTable, PetExpeditionBindings bindings) {
    return select(transformTable, ", " + bindings.rosterColumn());
  }

  private static String select(boolean transformTable, String extraColumn) {
    String fields = """
        SELECT p.pet_serial, p.character_id, p.pet_id, p.level, p.exp, p.satiety,
               p.max_satiety, p.evolve_stage, p.summoned, p.shape_id,
        """;
    if (!transformTable) {
      return fields + "p.shape_id, '', ?, p.updated_at" + extraColumn + " FROM p19_pet_instance p";
    }
    return fields + """
        COALESCE(t.base_shape_id, p.shape_id), COALESCE(t.talent_data, ''),
        COALESCE(t.status_percentage, ?), MAX(p.updated_at, COALESCE(t.updated_at, p.updated_at))
        """ + extraColumn + " FROM p19_pet_instance p"
        + " LEFT JOIN p19_pet_transform_state t ON p.pet_serial = t.pet_serial";
  }

  static Optional<PetInstance> active(Connection db, long owner, int defaultPercentage)
      throws SQLException {
    String sql = select(tableExists(db, "p19_pet_transform_state"))
        + " WHERE p.character_id = ? AND p.summoned = 1 LIMIT 1";
    PetInstance pet;
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setInt(1, defaultPercentage);
      query.setLong(2, owner);
      pet = first(query);
    }
    return visible(db, owner, pet);
  }

  static Optional<PetInstance> owned(Connection db, long owner, long serial, int defaultPercentage)
      throws SQLException {
    String sql = select(tableExists(db, "p19_pet_transform_state"))
        + " WHERE p.pet_serial = ? AND p.character_id = ? LIMIT 1";
    PetInstance pet;
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setInt(1, defaultPercentage);
      query.setLong(2, serial);
      query.setLong(3, owner);
      pet = first(query);
    }
    return visible(db, owner, pet);
  }

  private static PetInstance first(PreparedStatement query) throws SQLException {
    try (ResultSet rows = query.executeQuery()) {
      return rows.next() ? read(rows) : null;
    }
  }

  private static Optional<PetInstance> visible(Connection db, long owner, PetInstance pet)
      throws SQLException {
    if (pet == null || !PetAndServantLifecycleService.isPetInventoryAliveInTx(db, owner, pet.petSerial())) {
      return Optional.empty();
    }
    return Optional.of(pet);
  }

  static PetInstance read(ResultSet row) throws SQLException {
    return new PetInstance(
        row.getLong(1),
        row.getLong(2),
        row.getString(3),
        row.getInt(4),
        row.getLong(5),
        row.getInt(6),
        row.getInt(7),
        row.getInt(8),
        row.getInt(9) != 0,
        row.getString(10),
        row.getString(11),
        row.getString(12),
        row.getInt(13),
        row.getLong(14));
  }

  static boolean hasSerial(Connection connection, long petSerial) throws SQLException {
    String sql = "SELECT 1 FROM p19_pet_instance WHERE pet_serial = ? LIMIT 1";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
