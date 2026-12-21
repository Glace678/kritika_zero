// 【职责】确认可选错误物品字段不会阻断同一件装备其他已知数值。
// 【输入】新建临时 SQLite 与自编装备，不读取玩家资料或发放物品。
// 【边界】核对原数值类型、金钱与所有者代码不变，未知字段不得贡献战斗能力。
// 【入口】运行 main 并指定一个新的临时数据库文件。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;

public final class Phase19StatusProjectionProof {
  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[0]);
    if (Files.exists(path)) {
      throw new IllegalArgumentException("new fixture required");
    }
    try (var db = new Database(path.toString())) {
      var stats = new HashMap<String, Double>();
      var types = Map.of("Armor", "Float", "Broken", "Float", "Flavor", "wstring", "AttackPower", "Float");
      var item = new EquipmentSnapshot.Item("HELMET", 1, 2, "Teaching", null, 0, 1, 1, "LOW", 1,
          1, Map.of("Armor", 6f, "Flavor", 50f, "Broken", Float.NaN),
          Map.of("UnknownBase", 1000f, "AttackPower", 4f), 1, 0, Map.of());
      new StatusItemProjection(db).apply(stats, Map.of(), types, item, 0);
      double armor = StatusItemProjection.effectiveItemStatus(db, item, 0, "Armor", 6f);
      double attack = StatusItemProjection.effectiveItemStatus(db, item, 0, "AttackPower", 4f);
      if (!stats.equals(Map.of("Armor", armor, "AttackPower", attack))) {
        throw new AssertionError("unsupported optional field changed the panel: " + stats);
      }
      System.out.println("Equipment: optional unknown/text/non-finite fields omitted; independent real stats retained PASS");
    }
  }
}
