// 【模块职责】解析宠物远征属性（串号、真实等级、魅力、品级）并结算原版奖励表或降级奖励。
// 【上下游】仅由 Phase9WirePetGarden 在事务内调用；只读宠物/特征表并写入奖励账本、背包与远征魅力成长。
// 【线程模型与不变量】无共享可变状态，复用外层连接；显式 pet_charm:* 优先，缺失时按实例与品级确定性派生。
// 【修改后的验证入口】运行 Phase9PetExpeditionRegression、Phase9EndgameAndWaterRegression 与 PhaseFLifeGmRegression。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class Phase9PetExpeditionLedger {
  private static final int DEFAULT_PET_TAB = 6;
  private static final int LEGACY_PET_TAB = 11;
  static final int CLAIM_MODE_SPECIAL = 2;
  private static final int MAX_PET_CHARM = 1000;
  private static final int EVOLVE_STAGE_CHARM_WEIGHT = 15;
  private static final Map<String, Integer> GRADE_CHARM_BONUS =
      Map.ofEntries(
          Map.entry("N", 0),
          Map.entry("NORMAL", 0),
          Map.entry("RARE", 10),
          Map.entry("HIGH", 20),
          Map.entry("LEGEND", 35),
          Map.entry("MYTH", 45));

  record SlotRewards(
      List<Phase9ResponseData.RewardItem> normal, List<Phase9ResponseData.RewardItem> special) {}

  private Phase9PetExpeditionLedger() {}

  static boolean tableExists(Connection connection, String table) throws SQLException {
    return one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?",
            table)
        == 1;
  }

  static boolean columnExists(Connection connection, String table, String column)
      throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static int resolvePetTab(Connection connection) throws SQLException {
    if (!tableExists(connection, "inventory_tab_map")) {
      return DEFAULT_PET_TAB;
    }
    try (var statement =
            connection.prepareStatement(
                "SELECT tab_value FROM inventory_tab_map WHERE code='PET_TAB'"
                    + " ORDER BY CASE WHEN scope='PET' THEN 0 ELSE 1 END, tab_value LIMIT 1");
        var rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : DEFAULT_PET_TAB;
    }
  }

  static String liveInventoryClause(
      Connection connection, String alias, long now, List<Object> params) throws SQLException {
    String prefix = alias.isEmpty() ? "" : alias + ".";
    StringBuilder clause = new StringBuilder();
    if (columnExists(connection, "character_inventory", "slot_index")) {
      clause.append(" AND ").append(prefix).append("slot_index>=0");
    }
    if (columnExists(connection, "character_inventory", "stack_count")) {
      clause.append(" AND ").append(prefix).append("stack_count>0");
    }
    if (columnExists(connection, "character_inventory", "expire_time")) {
      String nowExpr = now > 0L ? "julianday(?,'unixepoch')" : "julianday('now')";
      clause
          .append(" AND (trim(coalesce(")
          .append(prefix)
          .append("expire_time,''))='' OR julianday(")
          .append(prefix)
          .append("expire_time)>")
          .append(nowExpr)
          .append(")");
      if (now > 0L) {
        params.add(now);
      }
    }
    return clause.toString();
  }

  static String collectionInventoryAliveClause(
      Connection connection, String alias, long owner, long now, List<Object> params)
      throws SQLException {
    if (!tableExists(connection, "character_inventory")) {
      return "";
    }
    StringBuilder backed = new StringBuilder();
    backed
        .append("EXISTS(SELECT 1 FROM character_inventory ci WHERE ci.character_id=? AND ci.item_id=")
        .append(alias)
        .append(".collection_id)");
    params.add(owner);
    if (tableExists(connection, "p19_pet_instance")
        && tableExists(connection, "p19_pet_inventory_link")) {
      backed
          .append(" OR EXISTS(SELECT 1 FROM p19_pet_instance pi")
          .append(" JOIN p19_pet_inventory_link pl ON pl.pet_serial=pi.pet_serial")
          .append(" WHERE pi.character_id=? AND pi.pet_id=")
          .append(alias)
          .append(".collection_id)");
      params.add(owner);
    }
    params.add(owner);
    String live = liveInventoryClause(connection, "ci", now, params);
    return " AND (NOT ("
        + backed
        + ") OR EXISTS(SELECT 1 FROM character_inventory ci WHERE ci.character_id=? AND ci.item_id="
        + alias
        + ".collection_id"
        + live
        + "))";
  }

  private static String instanceInventoryAliveClause(
      Connection connection, String alias, long now, List<Object> params) throws SQLException {
    if (!tableExists(connection, "character_inventory")) {
      return "";
    }
    boolean hasSerial = columnExists(connection, "character_inventory", "item_serial");
    String match =
        hasSerial
            ? "(ci.item_serial=" + alias + ".pet_serial"
                + " OR (" + alias + ".pet_serial=0 AND ci.item_id=" + alias + ".pet_id))"
            : "ci.item_id=" + alias + ".pet_id";
    StringBuilder backed = new StringBuilder();
    backed
        .append("EXISTS(SELECT 1 FROM character_inventory ci WHERE ci.character_id=")
        .append(alias)
        .append(".character_id AND ")
        .append(match)
        .append(")");
    if (tableExists(connection, "p19_pet_inventory_link")) {
      backed
          .append(" OR EXISTS(SELECT 1 FROM p19_pet_inventory_link pl WHERE pl.pet_serial=")
          .append(alias)
          .append(".pet_serial)");
    }
    String live = liveInventoryClause(connection, "ci", now, params);
    return " AND (NOT ("
        + backed
        + ") OR EXISTS(SELECT 1 FROM character_inventory ci WHERE ci.character_id="
        + alias
        + ".character_id AND "
        + match
        + live
        + "))";
  }

  private static long querySerialByTab(
      Connection connection, long owner, String petId, int tab, long now) throws SQLException {
    List<Object> params = new ArrayList<>(4);
    params.add(owner);
    params.add(petId);
    params.add(tab);
    String sql =
        "SELECT coalesce(max(item_serial),0) FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND tab=?"
            + liveInventoryClause(connection, "", now, params);
    return one(connection, sql, params.toArray());
  }

  static long resolvePetSerial(Connection connection, long owner, String petId, long now)
      throws SQLException {
    long serial = 0L;
    if (tableExists(connection, "character_inventory")
        && columnExists(connection, "character_inventory", "item_serial")
        && columnExists(connection, "character_inventory", "tab")) {
      int petTab = resolvePetTab(connection);
      serial = querySerialByTab(connection, owner, petId, petTab, now);
      if (serial == 0L && petTab != LEGACY_PET_TAB) {
        serial = querySerialByTab(connection, owner, petId, LEGACY_PET_TAB, now);
      }
    }
    if (serial == 0L && tableExists(connection, "p19_pet_instance")) {
      List<Object> params = new ArrayList<>(4);
      params.add(owner);
      params.add(petId);
      String sql =
          "SELECT coalesce(max(p.pet_serial),0) FROM p19_pet_instance p"
              + " WHERE p.character_id=? AND p.pet_id=? AND p.summoned=0"
              + instanceInventoryAliveClause(connection, "p", now, params);
      serial = one(connection, sql, params.toArray());
    }
    return serial;
  }

  static int resolvePetLevel(Connection connection, long owner, String petId, long serial)
      throws SQLException {
    if (petId == null || petId.isEmpty()) {
      return 0;
    }
    if (!tableExists(connection, "p19_pet_instance")) {
      return 1;
    }
    if (serial > 0L) {
      int bySerial =
          (int)
              one(
                  connection,
                  "SELECT coalesce(max(level),0) FROM p19_pet_instance"
                      + " WHERE character_id=? AND pet_serial=?",
                  owner,
                  serial);
      if (bySerial > 0) {
        return bySerial;
      }
    }
    int byId =
        (int)
            one(
                connection,
                "SELECT coalesce(max(level),0) FROM p19_pet_instance"
                    + " WHERE character_id=? AND pet_id=?",
                owner,
                petId);
    return byId > 0 ? byId : 1;
  }

  private static Integer queryExplicitCharm(
      Connection connection, long owner, String petId, long serial) throws SQLException {
    if (!tableExists(connection, "p9_traits")) {
      return null;
    }
    String sql =
        serial > 0L
            ? "SELECT max(v) FROM p9_traits WHERE owner=? AND k IN (?,?)"
            : "SELECT max(v) FROM p9_traits WHERE owner=? AND k=?";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, "pet_charm:" + petId);
      if (serial > 0L) {
        ps.setString(3, "pet_charm:" + serial);
      }
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long value = rs.getLong(1);
        return rs.wasNull() ? null : (int) Math.max(0L, Math.min(Integer.MAX_VALUE, value));
      }
    }
  }

  private static int queryInstanceCharm(
      Connection connection, long owner, String petId, long serial, long now) throws SQLException {
    if (!tableExists(connection, "p19_pet_instance")) {
      return 0;
    }
    List<Object> params = new ArrayList<>(6);
    params.add(owner);
    StringBuilder sql = new StringBuilder("SELECT p.level, p.evolve_stage FROM p19_pet_instance p");
    if (serial > 0L) {
      sql.append(" WHERE p.character_id=? AND (p.pet_serial=? OR p.pet_id=?)");
      params.add(serial);
      params.add(petId);
    } else {
      sql.append(" WHERE p.character_id=? AND p.pet_id=?");
      params.add(petId);
    }
    sql.append(instanceInventoryAliveClause(connection, "p", now, params));
    if (serial > 0L) {
      sql.append(" ORDER BY CASE WHEN p.pet_serial=? THEN 0 ELSE 1 END,");
      params.add(serial);
    } else {
      sql.append(" ORDER BY");
    }
    sql.append(" p.level DESC, p.evolve_stage DESC LIMIT 1");
    try (var ps = connection.prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        ps.setObject(i + 1, params.get(i));
      }
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        int level = Math.max(0, rs.getInt(1));
        int evolveStage = Math.max(0, rs.getInt(2));
        return level / 2 + evolveStage * EVOLVE_STAGE_CHARM_WEIGHT;
      }
    }
  }

  static int derivePetCharm(
      Connection connection, long owner, String petId, long serial, long now) throws SQLException {
    if (petId == null || petId.isEmpty()) {
      return 0;
    }
    int instanceCharm = queryInstanceCharm(connection, owner, petId, serial, now);
    String grade = queryInventoryGrade(connection, owner, petId, serial, now);
    int gradeBonus =
        grade == null ? 0 : GRADE_CHARM_BONUS.getOrDefault(grade.toUpperCase(Locale.ROOT), 0);
    return Math.max(0, instanceCharm + gradeBonus);
  }

  static int resolvePetCharm(
      Connection connection, long owner, String petId, long serial, long now) throws SQLException {
    if (petId == null || petId.isEmpty()) {
      return 0;
    }
    Integer explicit = queryExplicitCharm(connection, owner, petId, serial);
    if (explicit != null) {
      return explicit;
    }
    return derivePetCharm(connection, owner, petId, serial, now);
  }

  private static void growPetCharm(
      Connection connection, long owner, String petId, long serial, int tier, long now)
      throws SQLException {
    if (petId == null || petId.isEmpty() || !tableExists(connection, "p9_traits")) {
      return;
    }
    int existing = resolvePetCharm(connection, owner, petId, serial, now);
    int derived = derivePetCharm(connection, owner, petId, serial, now);
    int base = Math.max(existing, derived);
    int gain = Math.max(1, tier);
    int updated = base >= MAX_PET_CHARM ? base : Math.min(MAX_PET_CHARM, base + gain);
    exec(
        connection,
        "INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(?,?,?)",
        owner,
        "pet_charm:" + petId,
        updated);
  }

  private static String resolvePetGrade(
      Connection connection,
      long owner,
      String petId,
      long serial,
      StockPetExpeditions.Catalog catalog,
      long now)
      throws SQLException {
    String invGrade = queryInventoryGrade(connection, owner, petId, serial, now);
    if (invGrade != null && catalog.claimCosts().containsKey(invGrade)) {
      return invGrade;
    }
    if (catalog.claimCosts().containsKey("N")) {
      return "N";
    }
    return catalog.claimCosts().isEmpty() ? "" : catalog.claimCosts().keySet().iterator().next();
  }

  static String queryInventoryGrade(
      Connection connection, long owner, String petId, long serial, long now) throws SQLException {
    if (petId == null
        || petId.isEmpty()
        || !tableExists(connection, "character_inventory")
        || !columnExists(connection, "character_inventory", "grade")) {
      return null;
    }
    boolean hasSerial = columnExists(connection, "character_inventory", "item_serial");
    List<Object> params = new ArrayList<>(5);
    params.add(owner);
    params.add(petId);
    StringBuilder sql =
        new StringBuilder(
            "SELECT grade FROM character_inventory WHERE character_id=? AND item_id=?");
    sql.append(liveInventoryClause(connection, "", now, params));
    if (hasSerial) {
      sql.append(" ORDER BY CASE WHEN item_serial=? THEN 0 ELSE 1 END, id LIMIT 1");
      params.add(serial);
    } else {
      sql.append(" ORDER BY id LIMIT 1");
    }
    try (var ps = connection.prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        ps.setObject(i + 1, params.get(i));
      }
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static StockPetExpeditions.Reward pickWeighted(
      List<StockPetExpeditions.Reward> pool, long seed) {
    BigDecimal total = BigDecimal.ZERO;
    for (var reward : pool) {
      total = total.add(reward.weight());
    }
    if (total.signum() <= 0) {
      return pool.getFirst();
    }
    BigDecimal target =
        BigDecimal.valueOf(Math.floorMod(seed, 1_000_000L))
            .multiply(total)
            .divide(BigDecimal.valueOf(1_000_000L), 12, RoundingMode.DOWN);
    BigDecimal cumulative = BigDecimal.ZERO;
    StockPetExpeditions.Reward lastPositive = pool.getFirst();
    for (var reward : pool) {
      if (reward.weight().signum() > 0) {
        lastPositive = reward;
        cumulative = cumulative.add(reward.weight());
        if (target.compareTo(cumulative) < 0) {
          return reward;
        }
      }
    }
    return lastPositive;
  }

  private static boolean consumeSpecialTicket(
      Connection connection, long owner, String itemId, int cost) throws SQLException {
    if (itemId == null || itemId.isBlank() || cost <= 0) {
      return false;
    }
    if (tableExists(connection, "p9_goods")
        && exec(
                connection,
                "UPDATE p9_goods SET n=n-? WHERE owner=? AND item=? AND n>=?",
                cost,
                owner,
                itemId,
                cost)
            == 1) {
      return true;
    }
    return HomesteadInventoryBridge.consumeItemById(connection, owner, itemId, cost);
  }

  private static Phase9ResponseData.RewardItem grantCatalogReward(
      Connection connection,
      Phase9Endgame game,
      long owner,
      int slot,
      int tier,
      long now,
      int repeatCount,
      boolean special,
      StockPetExpeditions.Reward reward)
      throws Exception {
    String kind = special ? "special" : "normal";
    String mailSourceKey =
        "pet_explore:"
            + owner
            + ":"
            + slot
            + ":"
            + tier
            + ":"
            + now
            + ":"
            + repeatCount
            + ":"
            + kind
            + ":"
            + reward.item();
    HomesteadInventoryBridge.grantSingleSourceItem(
        connection,
        game,
        owner,
        reward.item(),
        reward.quantity(),
        "MATERIAL_TAB",
        "HIGH",
        mailSourceKey,
        "宠物远征奖励",
        "背包空间不足，宠物远征奖励已通过系统邮件发送。");
    return new Phase9ResponseData.RewardItem(reward.item(), reward.quantity(), 0L, "");
  }

  static SlotRewards settleSlotRewards(
      Connection connection,
      Phase9Endgame game,
      StockPetExpeditions.Catalog catalog,
      long owner,
      long now,
      int slot,
      int tier,
      String petId,
      long petSerial,
      int repeatCount,
      int claimMode)
      throws Exception {
    require(claimMode == 0 || claimMode == 1 || claimMode == CLAIM_MODE_SPECIAL);
    if (catalog == null) {
      game.credit(connection, "P9_Essence", tier);
      game.gold(connection, 25L * tier);
      return new SlotRewards(List.of(), List.of());
    }
    List<StockPetExpeditions.Reward> normalPool = new ArrayList<>();
    List<StockPetExpeditions.Reward> specialPool = new ArrayList<>();
    for (var reward : catalog.rewardsForArea(tier)) {
      if (Boolean.TRUE.equals(reward.special())) {
        specialPool.add(reward);
      } else {
        normalPool.add(reward);
      }
    }
    long seed = owner * 31L + slot * 17L + tier * 13L + now + repeatCount;
    List<Phase9ResponseData.RewardItem> normal = new ArrayList<>();
    List<Phase9ResponseData.RewardItem> special = new ArrayList<>();
    if (!normalPool.isEmpty()) {
      normal.add(
          grantCatalogReward(
              connection,
              game,
              owner,
              slot,
              tier,
              now,
              repeatCount,
              false,
              pickWeighted(normalPool, seed)));
    }
    if (!specialPool.isEmpty() && claimMode == CLAIM_MODE_SPECIAL) {
      String grade = resolvePetGrade(connection, owner, petId, petSerial, catalog, now);
      int cost = catalog.specialClaimCost(grade);
      boolean paid =
          cost <= 0 || consumeSpecialTicket(connection, owner, catalog.specialClaimItem(), cost);
      if (paid) {
        special.add(
            grantCatalogReward(
                connection,
                game,
                owner,
                slot,
                tier,
                now,
                repeatCount,
                true,
                pickWeighted(specialPool, seed ^ 0x9E3779B9L)));
      } else if (claimMode == CLAIM_MODE_SPECIAL) {
        require(false);
      }
    }
    growPetCharm(connection, owner, petId, petSerial, tier, now);
    return new SlotRewards(normal, special);
  }
}
