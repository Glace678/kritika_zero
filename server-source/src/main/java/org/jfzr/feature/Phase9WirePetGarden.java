// 【模块职责】既有宠物远征和种植业务请求的状态与响应。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import static org.jfzr.feature.Phase9PetExpeditionLedger.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;

final class Phase9WirePetGarden {
  private static final int DEFAULT_REPEAT_FACTOR = 10;

  private record Binding(String petId, long petSerial, int repeatCount) {}

  private record PetCandidate(String petId, long serial, int level, int charm) {}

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
              + "account_id INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner,slot),"
              + "UNIQUE(owner,pet_id))");
      if (!columnExists(connection, "p9_explore_pet_binding", "account_id")) {
        statement.execute(
            "ALTER TABLE p9_explore_pet_binding ADD COLUMN account_id INTEGER NOT NULL DEFAULT 0");
      }
      if (columnExists(connection, "p9_explore_pet_binding", "owner")
          && tableExists(connection, "game_character")
          && columnExists(connection, "game_character", "account_id")) {
        statement.execute(
            "UPDATE p9_explore_pet_binding"
                + " SET account_id=COALESCE("
                + "(SELECT account_id FROM game_character WHERE id=p9_explore_pet_binding.owner),0)"
                + " WHERE account_id=0");
      }
      if (columnExists(connection, "p9_explore_pet_binding", "pet_id")) {
        statement.execute(
            "DELETE FROM p9_explore_pet_binding"
                + " WHERE account_id>0 AND rowid NOT IN ("
                + "SELECT min(rowid) FROM p9_explore_pet_binding"
                + " WHERE account_id>0 GROUP BY account_id,pet_id)");
        statement.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS uq_p9_explore_account_pet"
                + " ON p9_explore_pet_binding(account_id,pet_id) WHERE account_id>0");
      }
    }
  }

  private static long resolveAccountId(Connection connection, long owner) throws SQLException {
    if (!tableExists(connection, "game_character")
        || !columnExists(connection, "game_character", "account_id")) {
      return 0L;
    }
    long accountId =
        one(connection, "SELECT coalesce(account_id,0) FROM game_character WHERE id=?", owner);
    return Math.max(0L, accountId);
  }

  private static void appendLiveInventoryFilter(
      Connection connection,
      long owner,
      long nowEpochSeconds,
      StringBuilder sql,
      List<Object> params)
      throws SQLException {
    if (!tableExists(connection, "character_inventory")) {
      return;
    }
    List<Object> liveParams = new ArrayList<>();
    String livePredicate = liveInventoryPredicate(connection, "ci_live", nowEpochSeconds, liveParams);
    sql.append(
        " AND (EXISTS("
            + "SELECT 1 FROM character_inventory ci_live"
            + " WHERE ci_live.character_id=? AND ci_live.item_id=c.collection_id")
        .append(livePredicate)
        .append(
            ") OR (NOT EXISTS("
                + "SELECT 1 FROM character_inventory ci_any"
                + " WHERE ci_any.character_id=? AND ci_any.item_id=c.collection_id)");
    params.add(owner);
    params.addAll(liveParams);
    params.add(owner);
    if (tableExists(connection, "p19_pet_instance")
        && tableExists(connection, "p19_pet_inventory_link")) {
      sql.append(
          " AND NOT EXISTS("
              + "SELECT 1 FROM p19_pet_instance pi"
              + " JOIN p19_pet_inventory_link pl ON pl.pet_serial=pi.pet_serial"
              + " WHERE pi.character_id=? AND pi.pet_id=c.collection_id)");
      params.add(owner);
    }
    sql.append("))");
  }

  static List<String> listAvailablePets(
      Connection connection, long owner, long nowEpochSeconds) throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT c.collection_id FROM p4_account_collection c"
                + " WHERE c.category='PET'"
                + " AND c.account_id=(SELECT account_id FROM game_character WHERE id=?)"
                + " AND NOT EXISTS("
                + "SELECT 1 FROM p9_explore_pet_binding b"
                + " WHERE b.pet_id=c.collection_id"
                + " AND (b.owner=? OR (b.account_id>0 AND b.account_id=c.account_id)))");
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
    appendLiveInventoryFilter(connection, owner, nowEpochSeconds, sql, params);
    sql.append(" ORDER BY c.collection_id");
    List<String> pets = new ArrayList<>();
    try (var statement = connection.prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        statement.setObject(i + 1, params.get(i));
      }
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          String petId = rows.getString(1);
          if (petId != null && !petId.isEmpty()) {
            pets.add(petId);
          }
        }
      }
    }
    return pets;
  }

  static String pickAvailablePet(Connection connection, long owner, long nowEpochSeconds)
      throws SQLException {
    List<String> pets = listAvailablePets(connection, owner, nowEpochSeconds);
    return pets.isEmpty() ? null : pets.getFirst();
  }

  private static PetCandidate selectPetForArea(
      Connection connection, long owner, long now, int tier, StockPetExpeditions.Catalog catalog)
      throws SQLException {
    List<String> available = listAvailablePets(connection, owner, now);
    require(!available.isEmpty());
    if (catalog == null) {
      String petId = available.getFirst();
      long serial = resolvePetSerial(connection, owner, petId, now);
      int petLevel = resolvePetLevel(connection, owner, petId, serial);
      return new PetCandidate(petId, serial, petLevel, 0);
    }
    PetCandidate best = null;
    for (String petId : available) {
      long serial = resolvePetSerial(connection, owner, petId, now);
      int charm = resolvePetCharm(connection, owner, petId, serial, now);
      if (catalog.meetsCharm(tier, charm) && (best == null || charm < best.charm())) {
        best = new PetCandidate(petId, serial, 0, charm);
      }
    }
    if (best == null) {
      throw new IllegalArgumentException("pet charm below area requirement");
    }
    int petLevel = resolvePetLevel(connection, owner, best.petId(), best.serial());
    return new PetCandidate(best.petId(), best.serial(), petLevel, best.charm());
  }

  private static Binding readBindingOptional(Connection connection, long owner, int slot)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT pet_id,pet_serial,repeat_count FROM p9_explore_pet_binding"
                + " WHERE owner=? AND slot=?")) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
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

  static Phase9ResponseData.Pet dispatchExplore(
      Connection connection,
      Phase9Endgame game,
      long owner,
      long now,
      int tier,
      int slot,
      boolean repeat)
      throws Exception {
    require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    require(one(connection, "SELECT level FROM game_character WHERE id=?", owner) >= tier * 5);
    ensureBindingTable(connection);
    StockPetExpeditions.Catalog catalog = StockPetExpeditions.selected(game.root);
    PetCandidate selected = selectPetForArea(connection, owner, now, tier, catalog);
    String petId = selected.petId();
    long serial = selected.serial();
    int petLevel = selected.level();
    long ready = Math.addExact(now, game.expeditionSeconds(tier));
    long accountId = resolveAccountId(connection, owner);
    require(
        exec(connection, "INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)", owner, slot, tier, ready)
            == 1);
    require(
        exec(
                connection,
                "INSERT OR IGNORE INTO p9_explore_pet_binding"
                    + "(owner,slot,pet_id,pet_serial,repeat_count,account_id)"
                    + " VALUES(?,?,?,?,0,?)",
                owner,
                slot,
                petId,
                serial,
                accountId)
            == 1);
    if (tableExists(connection, "p9_pet_repeat")) {
      exec(connection, "DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?", owner, slot);
      if (repeat) {
        exec(connection, "INSERT INTO p9_pet_repeat VALUES(?,?)", owner, slot);
      }
    }
    return new Phase9ResponseData.Pet(serial, petId, petLevel, ready, repeat);
  }

  static int explore(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int tier = request.i(0), slot = request.i(1);
    boolean repeat = request.i(2) == 1;
    Phase9ResponseData.Pet pet =
        dispatchExplore(connection, ctx.game, ctx.owner, ctx.now, tier, slot, repeat);
    ctx.data.recordPet(pet);
    return slot;
  }

  static int garden(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    switch (request.shape().opcode()) {
      case 0xB4D4 -> {
        return Phase9HomesteadActivities.accelerateGrowth(
            ctx.game, connection, request.i(1), request.list(0));
      }
      case 0xF077 -> {
        int slot = request.i(0);
        require(
            slot >= 0
                && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS
                && request.i(1) >= 0
                && request.i(2) >= 0);
        require(
            exec(
                    connection,
                    "UPDATE p9_garden SET ready=? WHERE owner=? AND slot=? AND ready<?",
                    ctx.now + 60,
                    ctx.owner,
                    slot,
                    ctx.now - 86400)
                == 1);
        ctx.game.gold(connection, -5);
        return 1;
      }
      case 0xFCA0 -> {
        int index = request.i(0);
        require(index >= 1 && index <= 100);
        require(Phase9Plants.harvestedSpeciesCount(connection, ctx.owner) >= index);
        Phase9Plants.recordCollectionReward(connection, ctx.owner, index);
        claim(ctx, connection, "garden:" + index);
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
      Phase9Expansion ctx,
      Connection connection,
      int slot,
      int tier,
      int petLevel,
      Binding binding,
      SlotRewards rewards)
      throws Exception {
    long next = Math.addExact(ctx.now, ctx.game.expeditionSeconds(tier));
    int nextRepeatCount = Math.addExact(binding.repeatCount(), 1);
    long accountId = resolveAccountId(connection, ctx.owner);
    require(
        exec(connection, "INSERT INTO p9_explore VALUES(?,?,?,?)", ctx.owner, slot, tier, next)
            == 1);
    require(
        exec(
                connection,
                "INSERT OR IGNORE INTO p9_explore_pet_binding"
                    + "(owner,slot,pet_id,pet_serial,repeat_count,account_id)"
                    + " VALUES(?,?,?,?,?,?)",
                ctx.owner,
                slot,
                binding.petId(),
                binding.petSerial(),
                nextRepeatCount,
                accountId)
            == 1);
    ctx.data.recordPet(
        new Phase9ResponseData.Pet(
            binding.petSerial(),
            binding.petId(),
            petLevel,
            next,
            true,
            rewards.normal(),
            rewards.special()));
  }

  static int returnSlotOffline(
      Connection connection, Phase9Endgame game, long owner, long now, int slot) throws Exception {
    require(slot >= 0 && slot < 3);
    ensureBindingTable(connection);
    int tier =
        (int)
            one(
                connection,
                "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                owner,
                slot,
                now);
    Binding binding = readBindingOptional(connection, owner, slot);
    require(
        exec(
                connection,
                "DELETE FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                owner,
                slot,
                now)
            == 1);
    exec(connection, "DELETE FROM p9_explore_pet_binding WHERE owner=? AND slot=?", owner, slot);
    if (tableExists(connection, "p9_pet_repeat")) {
      exec(connection, "DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?", owner, slot);
    }
    StockPetExpeditions.Catalog catalog = StockPetExpeditions.selected(game.root);
    settleSlotRewards(
        connection,
        game,
        catalog,
        owner,
        now,
        slot,
        tier,
        binding == null ? "" : binding.petId(),
        binding == null ? 0L : binding.petSerial(),
        binding == null ? 0 : binding.repeatCount(),
        0);
    return tier;
  }

  private static int claimSlot(
      Phase9Expansion ctx,
      Connection connection,
      StockPetExpeditions.Catalog catalog,
      int slot,
      int claimMode)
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
    Binding binding = readBindingOptional(connection, ctx.owner, slot);
    require(
        exec(
                connection,
                "DELETE FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                ctx.owner,
                slot,
                ctx.now)
            == 1);
    if (binding != null) {
      require(
          exec(
                  connection,
                  "DELETE FROM p9_explore_pet_binding WHERE owner=? AND slot=?",
                  ctx.owner,
                  slot)
              == 1);
    }
    String petId = binding == null ? "" : binding.petId();
    long petSerial = binding == null ? 0L : binding.petSerial();
    int repeatCount = binding == null ? 0 : binding.repeatCount();
    SlotRewards rewards =
        settleSlotRewards(
            connection,
            ctx.game,
            catalog,
            ctx.owner,
            ctx.now,
            slot,
            tier,
            petId,
            petSerial,
            repeatCount,
            claimMode);
    boolean hasRepeatTable = tableExists(connection, "p9_pet_repeat");
    boolean repeat =
        binding != null
            && hasRepeatTable
            && one(
                    connection,
                    "SELECT count(*) FROM p9_pet_repeat WHERE owner=? AND slot=?",
                    ctx.owner,
                    slot)
                > 0;
    int petLevel = resolvePetLevel(connection, ctx.owner, petId, petSerial);
    if (repeat && canRepeat(catalog, repeatCount)) {
      repeatSlot(ctx, connection, slot, tier, petLevel, binding, rewards);
    } else {
      if (hasRepeatTable) {
        exec(connection, "DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?", ctx.owner, slot);
      }
      ctx.data.recordPet(
          new Phase9ResponseData.Pet(
              petSerial, petId, petLevel, 0L, false, rewards.normal(), rewards.special()));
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
    for (var entry : pets.entrySet()) {
      result += claimSlot(ctx, connection, catalog, entry.getKey(), entry.getValue());
    }
    return result;
  }

  static int claimPetStorage(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    long oid = request.oid(0);
    String item =
        Phase9Expansion.text(
            connection,
            "SELECT kind FROM p9_pet_storage WHERE oid=? AND owner=?",
            oid,
            ctx.owner);
    int n =
        (int)
            one(
                connection,
                "SELECT n FROM p9_pet_storage WHERE oid=? AND owner=?",
                oid,
                ctx.owner);
    require(
        exec(
                connection,
                "DELETE FROM p9_pet_storage WHERE oid=? AND owner=?",
                oid,
                ctx.owner)
            == 1);
    if (request.i(1) == 1) {
      HomesteadInventoryBridge.grantSingleSourceItem(
          connection,
          ctx.game,
          ctx.owner,
          item,
          n,
          "MATERIAL_TAB",
          "HIGH",
          "pet_storage:" + ctx.owner + ":" + oid,
          "宠物仓库领取",
          "背包空间不足，宠物仓库物品已通过系统邮件发送。");
    }

    return n;
  }
}
