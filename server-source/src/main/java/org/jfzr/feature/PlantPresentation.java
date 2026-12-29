// 【模块职责】展示/收回已有自有植物；它们不是种植、拔除、收获或购买。
// 【上下游】既有已选角色的召出与收回业务、持久种植记录和当前会话的只读展示选项。
// 【不变量】这两个操作只读所属角色植物，绝不改种植进度、角色金币、其他人或掉落。
// 【修改指南】显式拔除仍走原 Phase9Endgame.uproot；新增可视回包必须有原协议证据。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;

final class PlantPresentation {
  private PlantPresentation() {}

  static void summon(Phase9Endgame game, String id) throws Exception {
    Phase9Endgame.require(id != null && !id.isBlank());
    var rules = StockGardenDisplayRules.selected(game.root);
    if (rules != null && !rules.ids().contains(id)) {
      throw new IllegalArgumentException("plant is not registered in original display catalog");
    }
    int slot = game.read(c -> ownedSlot(c, game.who, id));
    showWithRules(game, slot, id, rules);
  }

  static void summonSlot(Phase9Endgame game, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS);
    String id = game.read(c -> ownedKindAtSlot(c, game.who, slot));
    var rules = StockGardenDisplayRules.selected(game.root);
    if (rules != null && !rules.ids().contains(id)) {
      throw new IllegalArgumentException("plant is not registered in original display catalog");
    }
    showWithRules(game, slot, id, rules);
  }

  private static void showWithRules(
      Phase9Endgame game, int slot, String id, StockGardenDisplayRules.Rules rules) {
    long cooldown = rules == null ? 0 : rules.summonCooldownMs();
    game.plantView.show(slot, id, game.clockMillis(), cooldown);
  }

  private static int ownedSlot(Connection connection, long owner, String id) throws SQLException {
    String sql =
        "SELECT p.slot FROM p9_garden p JOIN game_character g ON g.id=p.owner "
            + "WHERE p.owner=? AND p.kind=? ORDER BY p.slot LIMIT 1";
    try (var st = connection.prepareStatement(sql)) {
      st.setLong(1, owner);
      st.setString(2, id);
      try (var rows = st.executeQuery()) {
        Phase9Endgame.require(rows.next());
        int slot = rows.getInt(1);
        Phase9Endgame.require(slot >= 0 && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS);
        return slot;
      }
    }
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
