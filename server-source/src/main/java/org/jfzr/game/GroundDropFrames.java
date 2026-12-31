// 【模块职责】按本批掉落的既有可见顺序，用同一物品目录快照编码装备耐久和掉落字段。
// 【上下游】掉落服务传入本批已完成的 Ground；返回原有地面掉落字节。
// 【线程模型与不变量】数据库读取一批一个事务，每种物品查询一次；不改背包、掉落或角色数据。
// 【复核】保留缺失目录项、重复物品、首次目录行优先及并行目录提交的快照一致性。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao.Ground;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.StageSettlementCodec;

/** Projects one visible batch in its original order from one item-catalog snapshot. */
final class GroundDropFrames {
  private static final String DURABILITY =
      "SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";

  private GroundDropFrames() {}

  static byte[] encode(Database database, int playerSerial, List<Ground> ground) {
    try (var connection = database.open()) {
      connection.setAutoCommit(false);
      byte[] payload = encodeSnapshot(connection, playerSerial, ground);
      connection.commit();
      return payload;
    } catch (SQLException failure) {
      throw new IllegalStateException("Read ground item durability failed", failure);
    }
  }

  static byte[] encodeSnapshot(Connection connection, int playerSerial, List<Ground> ground)
      throws SQLException {
    var durabilityById = new HashMap<String, Float>();
    var drops = new ArrayList<GroundLootCodec.Drop>(ground.size());
    try (var find = connection.prepareStatement(DURABILITY)) {
      for (Ground drop : ground) {
        String id = drop.item().id();
        Float durability = durabilityById.get(id);
        if (durability == null) {
          durability = durability(find, id);
          durabilityById.put(id, durability);
        }
        drops.add(project(playerSerial, drop, durability));
      }
    }
    return GroundLootCodec.drops(drops);
  }

  private static float durability(PreparedStatement find, String id) throws SQLException {
    find.setString(1, id);
    try (var rows = find.executeQuery()) {
      return rows.next() ? rows.getFloat(1) : 0.0F;
    }
  }

  private static GroundLootCodec.Drop project(int playerSerial, Ground ground, float durability) {
    var item = ground.item();
    var status = new TreeMap<String, Float>();
    item.status().forEach((name, value) -> status.put(name, value.floatValue()));
    var weapon = new EquipmentCodec.Weapon(ItemHash.of(item.id()), (long) ground.serial(),
        item.count(), item.grade(), durability, durability, item.enhanceLevel(), status, Map.of());
    return new GroundLootCodec.Drop(ground.serial(), ground.x(), ground.y(), ground.z(),
        0.0F, 0.0F, 1.0F, playerSerial, ground.rank(), StageSettlementCodec.item(weapon, item.gold()));
  }
}
