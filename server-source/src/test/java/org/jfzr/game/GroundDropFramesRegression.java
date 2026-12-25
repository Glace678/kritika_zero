package org.jfzr.game;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao.Ground;
import org.jfzr.data.dao.MonsterLootDao.Item;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.StageSettlementCodec;
import org.sqlite.Function;

/** Checks visible ground rows, current catalog values and one consistent read batch. */
public final class GroundDropFramesRegression {
  private static final int PLAYER = 76;
  private static final String[] ITEMS = {"Ore", "Cloth", "Missing", "Ore"};

  private GroundDropFramesRegression() {}

  public static void run(Path temporary) throws Exception {
    Path file = temporary.resolve("ground-projection.db");
    var db = new Database(file.toString());
    try (var setup = db.open(); var sql = setup.createStatement()) {
      sql.execute("CREATE TABLE Catalog(row_id INTEGER PRIMARY KEY, Id TEXT, amount REAL)");
      sql.execute("INSERT INTO Catalog VALUES(1,'Ore',12.5),(3,'Ore',90),(2,'Cloth',6.25)");
      sql.execute("CREATE VIEW ItemInfo AS SELECT row_id,Id,amount AS EquipInfo_MaxDurability FROM Catalog");
    }
    var ground = drops();
    same(expected(ground, 12.5f, 6.25f), GroundDropFrames.encode(db, PLAYER, ground), "first batch");
    // The test-only SQL observer must be installed on a physical SQLite connection.
    try (var reader = DriverManager.getConnection("jdbc:sqlite:" + file); var writer = db.open()) {
      verifySnapshot(reader, writer, ground);
    }
    same(expected(ground, 40f, 30f), GroundDropFrames.encode(db, PLAYER, ground), "new catalog");
  }

  private static void verifySnapshot(Connection reader, Connection writer, List<Ground> ground)
      throws SQLException {
    int[] projected = {0};
    Function.create(reader, "observe_durability", new Function() {
      @Override protected void xFunc() throws SQLException {
        if (++projected[0] == 1) {
          try (var sql = writer.createStatement()) {
            sql.executeUpdate("UPDATE Catalog SET amount=CASE Id WHEN 'Ore' THEN 40 ELSE 30 END");
          }
        }
        result(value_double(0));
      }
    });
    try (var sql = reader.createStatement()) {
      sql.execute("CREATE TEMP VIEW ItemInfo AS SELECT row_id,Id,"
          + "observe_durability(amount) AS EquipInfo_MaxDurability FROM Catalog");
    }
    reader.setAutoCommit(false);
    same(expected(ground, 12.5f, 6.25f), GroundDropFrames.encodeSnapshot(reader, PLAYER, ground),
        "batch straddling committed catalog change");
    if (projected[0] != 2) {
      throw new AssertionError("expected one projected value per present id, got " + projected[0]);
    }
    reader.commit();
  }

  private static List<Ground> drops() {
    var ground = new ArrayList<Ground>();
    for (int index = 0; index < 64; index++) {
      var item = new Item(ITEMS[index % ITEMS.length], index % 7 + 1, index * 5L, "Common",
          Map.of("Hp", 30.25, "Defense", 7.5), index % 4);
      ground.add(new Ground(index + 1, 15, "run", "sector", 177, item,
          index * .5f, -3.25f, index - 40, index % 3, "ground"));
    }
    return ground;
  }

  private static byte[] expected(List<Ground> ground, float ore, float cloth) {
    var rows = new ArrayList<GroundLootCodec.Drop>();
    for (var drop : ground) {
      float value = switch (drop.item().id()) {
        case "Ore" -> ore;
        case "Cloth" -> cloth;
        default -> 0f;
      };
      var item = drop.item();
      var weapon = new EquipmentCodec.Weapon(ItemHash.of(item.id()), drop.serial(), item.count(),
          item.grade(), value, value, item.enhanceLevel(), new TreeMap<>(Map.of("Defense", 7.5f, "Hp", 30.25f)), Map.of());
      rows.add(new GroundLootCodec.Drop(drop.serial(), drop.x(), drop.y(), drop.z(), 0, 0, 1,
          PLAYER, drop.rank(), StageSettlementCodec.item(weapon, item.gold())));
    }
    return GroundLootCodec.drops(rows);
  }

  private static void same(byte[] expected, byte[] actual, String label) {
    int firstDifference = Arrays.mismatch(expected, actual);
    if (firstDifference >= 0) throw new AssertionError(label + " differing byte " + firstDifference);
  }
}
