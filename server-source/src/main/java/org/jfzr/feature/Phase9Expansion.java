// 【模块职责】分派本地终局业务，按生活、城镇、卡片、魂石与外观定位所有者。
// 【上下游】现有玩法路由传已解析请求；常规事务从 game.write 进入。
// 【不变量】保持角色、材料、时间与资格校验，原有 SQL 与协议不调整。
// 【修改指南】变更行为只改一个域文件，不在路由里复制它的表或奖励。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.*;

/** Opt-in, local policy only. Every destructive operation is conditional on server-owned state. */
final class Phase9Expansion {
  final Phase9Endgame game;

  final long owner;

  final long now;

  final Phase9ResponseData data = new Phase9ResponseData();

  Phase9Expansion(Phase9Endgame game) {
    this.game = game;
    owner = game.who;
    now = game.now();
  }

  static void install(Statement statement) throws SQLException {
    for (String sql :
        List.of(
            "p9_force_stats(owner INTEGER,k INTEGER,name TEXT,applied INTEGER NOT NULL,pending"
                + " INTEGER NOT NULL,PRIMARY KEY(owner,k,name))",
            "p9_cube_roll(owner INTEGER,slot INTEGER,name TEXT,value REAL NOT NULL,PRIMARY"
                + " KEY(owner,slot))",
            "p9_cubes(owner INTEGER,slot INTEGER,locked INTEGER,grade INTEGER,PRIMARY"
                + " KEY(owner,slot))",
            "p9_pet_repeat(owner INTEGER,slot INTEGER,PRIMARY KEY(owner,slot))",
            "p9_traits(owner INTEGER,k TEXT,v INTEGER NOT NULL CHECK(v>=0),PRIMARY KEY(owner,k))",
            "p9_souls(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,kind TEXT,identified"
                + " INTEGER DEFAULT 0,equipped INTEGER DEFAULT 0,lvl INTEGER DEFAULT 0)",
            "p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,item TEXT,qty INTEGER"
                + " CHECK(qty>=0),price INTEGER CHECK(price>0),expires INTEGER)",
            "p9_tickets(id INTEGER PRIMARY KEY,owner INTEGER,created INTEGER,title TEXT,content"
                + " TEXT,category INTEGER)",
            "p9_pet_storage(oid INTEGER PRIMARY KEY,owner INTEGER,kind TEXT,n INTEGER)",
            "p9_selection(owner INTEGER PRIMARY KEY,kind INTEGER,id TEXT,active INTEGER,expires"
                + " INTEGER)",
            "p9_wire_statistics(owner INTEGER,op INTEGER,accepted INTEGER,denied INTEGER,last_at"
                + " INTEGER,PRIMARY KEY(owner,op))")) {
      statement.execute("CREATE TABLE IF NOT EXISTS " + sql);
    }

    statement.execute("CREATE INDEX IF NOT EXISTS p9_soul_owner ON p9_souls(owner)");
    statement.execute("CREATE INDEX IF NOT EXISTS p9_product_owner ON p9_trades(owner,expires)");
  }

  static void observe(Phase9Endgame phase9Endgame, int opcode, boolean success) throws Exception {
    phase9Endgame.write(
        connection ->
            exec(
                connection,
                "INSERT INTO p9_wire_statistics VALUES(?,?,?,?,?) ON CONFLICT(owner,op) DO UPDATE"
                    + " SET "
                    + "accepted=accepted+excluded.accepted,denied=denied+excluded.denied,last_at=excluded.last_at",
                phase9Endgame.who,
                opcode,
                success ? 1 : 0,
                success ? 0 : 1,
                phase9Endgame.now()));
  }

  static String text(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      try (var currentRows = statement.executeQuery()) {
        require(currentRows.next());
        String currentText = currentRows.getString(1);
        require(currentText != null);
        return currentText;
      }
    }
  }

  void add(Connection connection, String addKey, int delta) throws SQLException {
    if (delta < 0) {
      require(
          exec(
                  connection,
                  "UPDATE p9_traits SET v=v+? WHERE owner=? AND k=? AND v>=?",
                  delta,
                  owner,
                  addKey,
                  -delta)
              == 1);
    } else {
      exec(
          connection,
          "INSERT INTO p9_traits VALUES(?,?,?) ON CONFLICT(owner,k) DO UPDATE SET v=v+excluded.v",
          owner,
          addKey,
          delta);
    }
  }

  private record TakenSlot(long id, String item) {}

  private static TakenSlot matchingSlot(ResultSet rows, int tab) throws SQLException {
    TakenSlot result = null;
    while (rows.next()) {
      if (tab >= 0 && rows.getInt(3) != tab) {
        continue;
      }
      require(result == null || result.item() == null);
      result = new TakenSlot(rows.getLong(1), rows.getString(2));
    }
    require(result != null && result.item() != null);
    return result;
  }

  String take(Connection connection, int slot, int tab, int n, String pattern) throws Exception {
    require(slot >= 0 && slot < 4096 && n >= 1 && n <= 9999);
    String sql =
        "SELECT id,item_id,tab FROM character_inventory WHERE character_id=? AND slot_index=?"
            + " AND equipped=0 AND stack_count>=? AND item_id GLOB ?";
    TakenSlot chosen;
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      statement.setInt(3, n);
      statement.setString(4, pattern);
      try (var currentRows = statement.executeQuery()) {
        chosen = matchingSlot(currentRows, tab);
      }
    }
    long id = chosen.id();
    String item = chosen.item();
    if (exec(
            connection,
            "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",
            id,
            owner,
            n)
        == 0) {
      require(
          exec(
                  connection,
                  "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?"
                      + " AND character_id=? AND stack_count>?",
                  n,
                  id,
                  owner,
                  n)
              == 1);
    }

    return item;
  }

  int materials(Connection connection, List<Phase9Wire.Trace> list, String pattern)
      throws Exception {
    require(!list.isEmpty());
    int total = 0;
    for (var trace : list) {
      total = Math.addExact(total, trace.count());
      require(total <= 100);
      take(connection, trace.slot(), trace.tab(), trace.count(), pattern);
    }
    return total;
  }

  private int fishBait(Phase9Wire.Request request, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    require(world != null && world.canFish(actor, nanos));
    return game.write(
        connection -> {
          long t =
              one(connection, "SELECT at FROM p9_fishing WHERE owner=? AND actor=?", owner, actor);
          require(now >= t && now - t <= 20 && request.i(1) >= 0);
          for (int slot : request.<Integer>list(0)) {
            require(
                one(
                        connection,
                        "SELECT count(*) FROM character_inventory WHERE character_id=?"
                            + " AND slot_index=? AND item_id LIKE '%Bait%' AND stack_count>0",
                        owner,
                        slot)
                    > 0);
          }

          return 1;
        });
  }

  int execute(Phase9Wire.Request request, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    int op = request.shape().opcode();
    switch (op) {
      case 0x3C1B:
        return fishBait(request, world, actor, nanos);
      case 0xD652:
        var catalog = game.forces();
        return game.write(inputConnection -> activate(inputConnection, request, catalog));
      case 0x1192:
        game.change(request.i(0), request.i(1), data);
        // The local profile stores one pending roll. It does not claim a stat until it has been
        // saved.
        data.forceSaved = false;
        return request.i(1);
      case 0x0C24:
        PlantPresentation.dismiss(game, request.i(0));
        return request.i(0);
      case 0xCCEF:
        return game.write(
            localConnection -> Phase9WirePetGarden.explore(this, localConnection, request));
      case 0x3356:
        if (request.oid(0) > 0) {
          game.buy(request.oid(0), request.i(1), UUID.randomUUID());
          return request.i(1);
        }
        break;
      case 0x4498, 0x5D37, 0xB1CA, 0x3894:
        data.market = new Phase9Auction(game).lookup(request);
        return data.market.rows().size();
      default:
        break;
    }
    return game.write(
        connection2 ->
            switch (request.shape().system()) {
              case "Collection" -> collection(connection2, request);
              case "Market" -> Phase9WireTown.trade(this, connection2, request);
              case "Plant" -> Phase9WirePetGarden.garden(this, connection2, request);
              case "Petition" -> Phase9WireTown.petition(this, connection2, request);
              default -> throw new IllegalArgumentException("unsupported endgame operation");
            });
  }

  private int activate(
      Connection connection, Phase9Wire.Request request, Phase9ForceCatalog catalog)
      throws Exception {
    int cube = request.i(0), lockedSlot = request.i(1), locked = request.i(2);
    // CubeIndex is a slot, not ForceIdHash. Limits: PowerOfChaosInfo.xml, MaxCubeCount=5.
    require(cube >= 0 && cube < 5 && lockedSlot >= -1 && lockedSlot < 5);
    require(one(connection, "SELECT count(*) FROM p9_force WHERE owner=?", owner) > 0);
    exec(
        connection,
        "INSERT INTO p9_cubes VALUES(?,?,?,1) ON CONFLICT(owner,slot) DO UPDATE SET"
            + " locked=excluded.locked",
        owner,
        cube,
        locked != 0 ? lockedSlot : -1);
    // The original CLI models one active force per unlocked cube. Bind only if not already
    // assigned.
    if (one(connection, "SELECT count(*) FROM p9_force WHERE owner=? AND cube=?", owner, cube)
        == 0) {
      exec(
          connection,
          "UPDATE p9_force SET cube=? WHERE owner=? AND k=(SELECT k FROM p9_force"
              + " WHERE owner=? AND cube<0 ORDER BY k LIMIT 1)",
          cube,
          owner,
          owner);
    }
    catalog.activate(connection, owner, cube, locked != 0);
    try (var findP =
        connection.prepareStatement(
            "SELECT a.slot,a.grade,coalesce(r.name,''),coalesce(r.value,0) FROM p9_cubes a LEFT"
                + " JOIN p9_cube_roll r ON r.owner=a.owner AND r.slot=a.slot WHERE a.owner=? ORDER"
                + " BY a.slot")) {
      findP.setLong(1, owner);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          data.cubes.add(
              new Phase9ResponseData.Cube(
                  rows.getInt(1), rows.getInt(2), rows.getString(3), rows.getFloat(4)));
        }
      }
    }
    return cube;
  }

  private int collection(Connection connection, Phase9Wire.Request request) throws Exception {
    int op = request.shape().opcode();
    long acct = one(connection, "SELECT account_id FROM game_character WHERE id=?", owner);
    return switch (op) {
      case 0x24FC, 0x3913, 0x0BA8, 0x4C4B, 0x9D6A, 0x632F, 0x4496 ->
          Phase9WireSoulInventory.soul(this, connection, request);
      case 0x2267, 0xAA10, 0x70E6, 0xB7E4, 0x5B01 ->
          Phase9WireEquipmentCollections.crest(this, connection, request);
      case 0xE292, 0x70F6, 0xE9F1, 0x31E4, 0x9631 ->
          Phase9WireEquipmentCollections.appearance(this, connection, request, acct);
      case 0x38E8 -> {
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p4_account_collection WHERE account_id=? AND"
                        + " collection_id=? AND category='NPC_SUMMON'",
                    acct,
                    request.text(1))
                == 1);
        Phase9WirePetGarden.claim(this, connection, "npc:" + request.text(1));
        yield 1;
      }
      default -> Phase9WireCardCollection.cards(this, connection, request, acct);
    };
  }

  String fromItem(Connection connection, String item, String key) throws SQLException {
    return text(
        connection,
        "SELECT UsableInfo_Params_value FROM ItemInfo WHERE Id=? AND UsableInfo_Params_key=?"
            + " AND coalesce(UsableInfo_Params_value,'')!='' ORDER BY rowid LIMIT 1",
        item,
        key);
  }
}
