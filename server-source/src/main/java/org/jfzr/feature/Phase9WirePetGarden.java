// 【模块职责】既有宠物远征和种植业务请求的状态与响应。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;

final class Phase9WirePetGarden {
  private static final int DEFAULT_PET_TAB = 6;
  private static final int LEGACY_PET_TAB = 11;
  private static final int DEFAULT_REPEAT_FACTOR = 10;

  private record Binding(String petId, long petSerial, int repeatCount) {}

  private Phase9WirePetGarden() {}

  static void ensureBindingTable(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding("
              + "owner INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,"
              + "repeat_count INTEGER NOT NULL DEFAULT 0 CHECK(repeat_count>=0),"
              + "PRIMARY KEY(owner,slot),"
              + "UNIQUE(owner,pet_id))");
    }
  }

  private static int resolvePetTab(Connection connection) throws SQLException {
    boolean hasTabMap =
        one(
                connection,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='inventory_tab_map'")
            == 1;
    if (!hasTabMap) {
      return DEFAULT_PET_TAB;
    }
    try (var statement =
            connection.prepareStatement(
                "SELECT tab_value FROM inventory_tab_map WHERE code='PET_TAB'"
                    + " ORDER BY CASE WHEN scope='PET' THEN 0 ELSE 1 END, tab_value LIMIT 1");
        var rows = statement.executeQuery()) {
      if (rows.next()) {
        return rows.getInt(1);
      }
      return DEFAULT_PET_TAB;
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?",
            tableName)
        == 1;
  }

  private static long resolvePetSerial(Connection connection, long owner, String petId)
      throws SQLException {
    int petTab = resolvePetTab(connection);
    long serial =
        one(
            connection,
            "SELECT coalesce(max(item_serial),0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=? AND tab=?",
            owner,
            petId,
            petTab);
    if (serial == 0 && petTab != LEGACY_PET_TAB) {
      serial =
          one(
              connection,
              "SELECT coalesce(max(item_serial),0) FROM character_inventory"
                  + " WHERE character_id=? AND item_id=? AND tab=?",
              owner,
              petId,
              LEGACY_PET_TAB);
    }
    if (serial == 0 && tableExists(connection, "p19_pet_instance")) {
      serial =
          one(
              connection,
              "SELECT coalesce(max(pet_serial),0) FROM p19_pet_instance"
                  + " WHERE character_id=? AND pet_id=? AND summoned=0",
              owner,
              petId);
    }
    return serial;
  }

  private static String pickAvailablePet(Connection connection, long owner) throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT c.collection_id FROM p4_account_collection c"
                + " WHERE c.category='PET'"
                + " AND c.account_id=(SELECT account_id FROM game_character WHERE id=?)"
                + " AND NOT EXISTS("
                + "SELECT 1 FROM p9_explore_pet_binding b"
                + " WHERE b.owner=? AND b.pet_id=c.collection_id)");
    List<Object> params = new ArrayList<>();
    params.add(owner);
    params.add(owner);
    if (tableExists(connection, "p19_pet_instance")) {
      sql.append(
          " AND NOT EXISTS("
              + "SELECT 1 FROM p19_pet_instance p"
              + " WHERE p.character_id=? AND p.pet_id=c.collection_id AND p.summoned=1)");
      params.add(owner);
    }
    if (tableExists(connection, "p19_servant_ride_state")) {
      sql.append(
          " AND NOT EXISTS("
              + "SELECT 1 FROM p19_servant_ride_state r"
              + " WHERE r.character_id=? AND r.servant_id=c.collection_id AND r.riding=1)");
      params.add(owner);
    }
    sql.append(" ORDER BY c.collection_id LIMIT 1");
    return Phase9Expansion.text(connection, sql.toString(), params.toArray());
  }

  private static Binding readBinding(Connection connection, long owner, int slot)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT pet_id,pet_serial,repeat_count FROM p9_explore_pet_binding"
                + " WHERE owner=? AND slot=?")) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      try (var rows = statement.executeQuery()) {
        require(rows.next());
        String petId = rows.getString(1);
        require(petId != null && !petId.isEmpty());
        return new Binding(petId, rows.getLong(2), rows.getInt(3));
      }
    }
  }

  private static boolean canRepeat(StockPetExpeditions.Catalog catalog, int completedRepeats) {
    if (catalog != null) {
      return catalog.canRepeat(completedRepeats);
    }
    return completedRepeats >= 0 && completedRepeats < DEFAULT_REPEAT_FACTOR;
  }

  static int explore(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int tier = request.i(0), slot = request.i(1);
    boolean repeat = request.i(2) == 1;
    require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    require(one(connection, "SELECT level FROM game_character WHERE id=?", ctx.owner) >= tier * 5);
    ensureBindingTable(connection);
    long ready = Math.addExact(ctx.now, ctx.game.expeditionSeconds(tier));
    String petId = pickAvailablePet(connection, ctx.owner);
    long serial = resolvePetSerial(connection, ctx.owner, petId);
    require(
        exec(
                connection,
                "INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)",
                ctx.owner,
                slot,
                tier,
                ready)
            == 1);
    require(
        exec(
                connection,
                "INSERT OR IGNORE INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count)"
                    + " VALUES(?,?,?,?,0)",
                ctx.owner,
                slot,
                petId,
                serial)
            == 1);
    exec(connection, "DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?", ctx.owner, slot);
    if (repeat) {
      exec(connection, "INSERT INTO p9_pet_repeat VALUES(?,?)", ctx.owner, slot);
    }
    ctx.data.pet = new Phase9ResponseData.Pet(serial, petId, tier, ready, repeat);
    return slot;
  }

  static int garden(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    switch (request.shape().opcode()) {
      case 0xB4D4 -> {
        int n = ctx.materials(connection, request.list(0), "*Plant*Food*");
        require(
            exec(
                    connection,
                    "UPDATE p9_garden SET ready=max(?,ready-?) WHERE owner=? AND slot=? AND"
                        + " ready>?",
                    ctx.now,
                    n * 15,
                    ctx.owner,
                    request.i(1),
                    ctx.now)
                == 1);
        return n;
      }
      case 0xF077 -> {
        require(request.i(1) >= 0 && request.i(2) >= 0);
        require(
            exec(
                    connection,
                    "UPDATE p9_garden SET ready=? WHERE owner=? AND slot=? AND ready<?",
                    ctx.now + 60,
                    ctx.owner,
                    request.i(0),
                    ctx.now - 86400)
                == 1);
        ctx.game.gold(connection, -5);
        return 1;
      }
      case 0xFCA0 -> {
        require(request.i(0) >= 1 && request.i(0) <= 100);
        require(
            one(
                    connection,
                    "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k='harvests'",
                    ctx.owner)
                >= request.i(0) * 5L);
        claim(ctx, connection, "garden:" + request.i(0));
        return 1;
      }
      default -> throw new IllegalArgumentException();
    }
  }

  static void claim(Phase9Expansion ctx, Connection connection, String key) throws Exception {
    require(
        exec(connection, "INSERT OR IGNORE INTO p9_traits VALUES(?,?,1)", ctx.owner, "claim:" + key)
            == 1);
    ctx.game.credit(connection, "P9_Essence", 1);
  }

  private static void repeatSlot(
      Phase9Expansion ctx, Connection connection, int slot, int tier, Binding binding)
      throws Exception {
    long next = Math.addExact(ctx.now, ctx.game.expeditionSeconds(tier));
    int nextRepeatCount = Math.addExact(binding.repeatCount(), 1);
    require(
        exec(connection, "INSERT INTO p9_explore VALUES(?,?,?,?)", ctx.owner, slot, tier, next)
            == 1);
    require(
        exec(
                connection,
                "INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count)"
                    + " VALUES(?,?,?,?,?)",
                ctx.owner,
                slot,
                binding.petId(),
                binding.petSerial(),
                nextRepeatCount)
            == 1);
    ctx.data.pet =
        new Phase9ResponseData.Pet(binding.petSerial(), binding.petId(), tier, next, true);
  }

  private static int claimSlot(
      Phase9Expansion ctx,
      Connection connection,
      StockPetExpeditions.Catalog catalog,
      int slot)
      throws Exception {
    require(slot >= 0 && slot < 3);
    int tier =
        (int)
            one(
                connection,
                "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                ctx.owner,
                slot,
                ctx.now);
    Binding binding = readBinding(connection, ctx.owner, slot);
    require(
        exec(
                connection,
                "DELETE FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                ctx.owner,
                slot,
                ctx.now)
            == 1);
    require(
        exec(
                connection,
                "DELETE FROM p9_explore_pet_binding WHERE owner=? AND slot=?",
                ctx.owner,
                slot)
            == 1);
    boolean repeat =
        one(
                connection,
                "SELECT count(*) FROM p9_pet_repeat WHERE owner=? AND slot=?",
                ctx.owner,
                slot)
            > 0;
    if (repeat && canRepeat(catalog, binding.repeatCount())) {
      repeatSlot(ctx, connection, slot, tier, binding);
    } else {
      exec(connection, "DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?", ctx.owner, slot);
      ctx.data.pet =
          new Phase9ResponseData.Pet(binding.petSerial(), binding.petId(), tier, 0L, false);
    }
    return tier;
  }

  static int claimExplorationMap(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request) throws Exception {
    Map<Integer, Integer> pets = request.map(1);
    require(!pets.isEmpty() && pets.size() <= 3);
    ensureBindingTable(connection);
    StockPetExpeditions.Catalog catalog = StockPetExpeditions.selected(ctx.game.root);
    int result = 0;
    for (int slot : pets.keySet()) {
      result += claimSlot(ctx, connection, catalog, slot);
    }
    ctx.game.credit(connection, "P9_Essence", result);
    ctx.game.gold(connection, 25L * result);
    return result;
  }

  static int claimPetStorage(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    String item =
        Phase9Expansion.text(
            connection,
            "SELECT kind FROM p9_pet_storage WHERE oid=? AND owner=?",
            request.oid(0),
            ctx.owner);
    int n =
        (int)
            one(
                connection,
                "SELECT n FROM p9_pet_storage WHERE oid=? AND owner=?",
                request.oid(0),
                ctx.owner);
    require(
        exec(
                connection,
                "DELETE FROM p9_pet_storage WHERE oid=? AND owner=?",
                request.oid(0),
                ctx.owner)
            == 1);
    if (request.i(1) == 1) {
      ctx.game.credit(connection, item, n);
    }

    return n;
  }
}
