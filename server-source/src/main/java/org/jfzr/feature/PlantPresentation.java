// 【模块职责】展示/收回已有自有植物；它们不是种植、拔除、收获或购买。
// 【上下游】既有已选角色的召出与收回业务、持久种植记录和当前会话的只读展示选项。
// 【不变量】这两个操作只读所属角色植物，绝不改种植进度、角色金币、其他人或掉落。
// 【修改指南】显式拔除仍走原 Phase9Endgame.uproot；新增可视回包必须有原协议证据。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

final class PlantPresentation {
  private static final String SEED_PREFIX = "Plant_Seed_";

  private PlantPresentation() {}

  static int summon(Phase9Endgame game, String id) throws Exception {
    Phase9Endgame.require(id != null && !id.isBlank());
    var rules = StockGardenDisplayRules.selected(game.root);
    if (rules != null && !rules.ids().contains(id)) {
      throw new IllegalArgumentException("plant is not registered in original display catalog");
    }
    int slot = game.read(c -> ownedSlot(c, game.who, id));
    return showWithRules(game, slot, id, rules);
  }

  static int summonSlot(Phase9Endgame game, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS);
    String id = game.read(c -> ownedKindAtSlot(c, game.who, slot));
    var rules = StockGardenDisplayRules.selected(game.root);
    if (rules != null && !rules.ids().contains(id)) {
      throw new IllegalArgumentException("plant is not registered in original display catalog");
    }
    return showWithRules(game, slot, id, rules);
  }

  static int summonOrSow(Phase9Endgame game, String requestedName) throws Exception {
    Phase9Endgame.require(requestedName != null && !requestedName.isBlank());
    Phase9Plants.PlantSpec spec = resolveSpec(game.root, requestedName);
    String plantId = spec == null ? requestedName : spec.id();
    Integer existingSlot = game.read(c -> findOwnedSlot(c, game.who, plantId));
    if (existingSlot != null) {
      return summonSlot(game, existingSlot);
    }
    Phase9Endgame.require(spec != null);
    var rules = StockGardenDisplayRules.selected(game.root);
    if (rules != null && !rules.ids().contains(spec.id())) {
      throw new IllegalArgumentException("plant is not registered in original display catalog");
    }
    int targetSlot = findFirstEmptyUnlockedSlot(game);
    long cooldown = rules == null ? 0L : rules.summonCooldownMs();
    game.plantView.requireCanShow(targetSlot, spec.id(), game.clockMillis(), cooldown);
    String seedItemId = resolveOwnedSeedItem(game, spec);
    Phase9HomesteadActivities.sowWithSeed(game, spec.id(), targetSlot, seedItemId);
    return summonSlot(game, targetSlot);
  }

  private static Phase9Plants.PlantSpec resolveSpec(String root, String requestedName) {
    Phase9Plants.PlantSpec direct = Phase9Plants.spec(root, requestedName);
    if (direct != null) {
      return direct;
    }
    if (requestedName.startsWith(SEED_PREFIX) && requestedName.length() > SEED_PREFIX.length()) {
      return Phase9Plants.spec(root, requestedName.substring(SEED_PREFIX.length()));
    }
    return null;
  }

  private static int findFirstEmptyUnlockedSlot(Phase9Endgame game) throws Exception {
    int unlocked = Phase9HomesteadActivities.unlockedSlots(game);
    Set<Integer> occupied = new HashSet<>();
    for (Phase9Endgame.GardenSlot active : Phase9HomesteadActivities.activeSlots(game)) {
      occupied.add(active.slot());
    }
    for (int slot = 0; slot < unlocked; slot++) {
      if (!occupied.contains(slot)) {
        return slot;
      }
    }
    throw new IllegalArgumentException("no empty unlocked garden slot");
  }

  private static String resolveOwnedSeedItem(Phase9Endgame game, Phase9Plants.PlantSpec spec)
      throws Exception {
    return game.read(
        connection -> {
          if (hasInventoryItem(connection, game.who, spec.seedItem())) {
            return spec.seedItem();
          }
          if (hasInventoryItem(connection, game.who, spec.id())) {
            return spec.id();
          }
          return spec.seedItem();
        });
  }

  private static boolean hasInventoryItem(Connection connection, long owner, String itemId)
      throws SQLException {
    if (Phase9Endgame.one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='character_inventory'")
        == 0) {
      return false;
    }
    return Phase9Endgame.one(
            connection,
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?"
                + " AND stack_count>=1",
            owner,
            itemId)
        > 0;
  }

  private static int showWithRules(
      Phase9Endgame game, int slot, String id, StockGardenDisplayRules.Rules rules) {
    long cooldown = rules == null ? 0 : rules.summonCooldownMs();
    return game.plantView.show(slot, id, game.clockMillis(), cooldown);
  }

  private static Integer findOwnedSlot(Connection connection, long owner, String id)
      throws SQLException {
    String sql =
        "SELECT p.slot FROM p9_garden p JOIN game_character g ON g.id=p.owner "
            + "WHERE p.owner=? AND p.kind=? ORDER BY p.slot LIMIT 1";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setString(2, id);
      try (var rows = st.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        int slot = rows.getInt(1);
        Phase9Endgame.require(slot >= 0 && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS);
        return slot;
      }
    }
  }

  private static int ownedSlot(Connection connection, long owner, String id) throws SQLException {
    Integer slot = findOwnedSlot(connection, owner, id);
    Phase9Endgame.require(slot != null);
    return slot;
  }

  private static String ownedKindAtSlot(Connection connection, long owner, int slot)
      throws SQLException {
    String sql =
        "SELECT p.kind FROM p9_garden p JOIN game_character g ON g.id=p.owner "
            + "WHERE p.owner=? AND p.slot=? LIMIT 1";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setInt(2, slot);
      try (var rows = st.executeQuery()) {
        Phase9Endgame.require(rows.next());
        String kind = rows.getString(1);
        Phase9Endgame.require(kind != null && !kind.isBlank());
        return kind;
      }
    }
  }

  static void dismiss(Phase9Endgame game, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS);
    long count =
        game.read(
            c ->
                Phase9Endgame.one(
                    c,
                    "SELECT count(*) FROM p9_garden p JOIN game_character g ON g.id=p.owner WHERE"
                        + " p.owner=? AND p.slot=?",
                    game.who,
                    slot));
    Phase9Endgame.require(count == 1);
    game.plantView.dismiss(slot);
  }
}
