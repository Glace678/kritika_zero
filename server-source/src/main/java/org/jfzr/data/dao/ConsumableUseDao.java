/* 【模块职责】事务化处理使用消耗品和礼包开封。
 * 【上游入口与下游输出】ConsumableUseService 与 PackageUseService 传入拥有者和道具，返回 Outcome。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内绑定库存槽、条件、冷却和消耗，失败回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测槽冲突、类型不支持以及条件不足，不能跳过专用开包流程。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.data.dao.ConsumableEffects.applyVerifiedConsumable;
import static org.jfzr.data.dao.ConsumableEffects.recordConsumableUsage;
import static org.jfzr.data.dao.ConsumableEffects.rejectOutsideItemLevel;

public final class ConsumableUseDao {
  public static final String MEGAPHONE_EFFECT = "USE_MEGAPHONE";
  private static final Set<String> MEGAPHONE_EFFECTS = Set.of(MEGAPHONE_EFFECT, "MEGAPHONE");
  private final Database db;
  private final PermanentVehicleCollection.Scope vehicleScope;
  private final boolean vehicleFixture;

  public ConsumableUseDao(Database inputDb) {
    this(inputDb, null);
  }

  public ConsumableUseDao(Database inputDb, PermanentVehicleCollection.Scope scope) {
    this(inputDb, scope, false);
  }

  private ConsumableUseDao(Database inputDb, PermanentVehicleCollection.Scope scope, boolean fixture) {
    this.db = inputDb;
    this.vehicleScope = scope;
    this.vehicleFixture = fixture;
  }

  static ConsumableUseDao isolatedVehicleFixture(Database db, PermanentVehicleCollection.Scope scope) {
    var path = db.file().normalize();
    if (!"test-only.db".equals(path.getFileName().toString())
        || !path.getParent().getFileName().toString().startsWith("owned-vehicle-smoke-")) {
      throw new IllegalArgumentException("A separate authored vehicle fixture is required");
    }
    return new ConsumableUseDao(db, scope, true);
  }

  public ConsumableUseDao.Outcome use(
      long useId, int useIndex, int inputUseIndex, boolean enabled, boolean inputEnabled) {
    return this.use(useId, useIndex, inputUseIndex, enabled, inputEnabled, null, 1, Map.of());
  }

  public ConsumableUseDao.Outcome open(
      long identifier,
      int number,
      int inputNumber,
      boolean enabled,
      boolean inputEnabled,
      String text,
      int localNumber,
      Map<String, Integer> lookup) {
    return this.use(
        identifier, number, inputNumber, enabled, inputEnabled, text, localNumber, lookup);
  }

  private ConsumableUseDao.Outcome use(
      long useId,
      int useIndex,
      int inputUseIndex,
      boolean enabled,
      boolean inputEnabled,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup) {
    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      ConsumableUseDao.Outcome outcome;

      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        if (inputEnabled) {
          return reject(statement, "PLAYER_IS_DEAD");
        }

        int capacity = InventoryCapacityDao.capacity(connection, useId, useIndex);
        if (inputUseIndex >= 0 && inputUseIndex < capacity) {
          return useInSlot(
              connection,
              statement,
              useId,
              useIndex,
              inputUseIndex,
              enabled,
              useKey,
              localUseIndex,
              lookup);
        }

        outcome = reject(statement, "INVALID_SLOT");
      } catch (RewardInventory.Full full) {
        statement.execute("ROLLBACK");
        return new ConsumableUseDao.Outcome("INVENTORY_FULL", "", null, 0, List.of(), "");
      } catch (UnsupportedOperationException unsupportedOperationException) {
        statement.execute("ROLLBACK");
        return new ConsumableUseDao.Outcome(
            "UNSUPPORTED_PACKAGE",
            "",
            null,
            0,
            List.of(),
            unsupportedOperationException.getMessage());
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

      return outcome;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Use consumable rolled back", currentFailure);
    }
  }

  static ConsumableUseDao.Outcome reject(Statement statement, String rejectKey)
      throws Exception {
    statement.execute("ROLLBACK");
    return new ConsumableUseDao.Outcome(rejectKey, "", null, 0, List.of(), "");
  }

  public enum SelectionIssue {
    NONE,
    PACKAGE_ROUTE_REQUIRED,
    UNEXPECTED_FOR_DIRECT,
    INVALID_ITEM_OR_QUANTITY,
    COUNT_MISMATCH
  }

  public static record Outcome(
      String code,
      String effect,
      FeatureDb.InvRow before,
      int remaining,
      List<FeatureDb.InventoryChange> rewards,
      String detail,
      SelectionIssue selectionIssue,
      List<RewardInventory.Removed> consumedItems,
      Long walletGoldAfter) {
    public Outcome {
      consumedItems = consumedItems == null ? List.of() : List.copyOf(consumedItems);
    }

    public Outcome(String code, String effect, FeatureDb.InvRow before, int remaining,
        List<FeatureDb.InventoryChange> rewards, String detail) {
      this(code, effect, before, remaining, rewards, detail, SelectionIssue.NONE, List.of(), null);
    }

    public Outcome(String code, String effect, FeatureDb.InvRow before, int remaining,
        List<FeatureDb.InventoryChange> rewards, String detail, SelectionIssue selectionIssue) {
      this(code, effect, before, remaining, rewards, detail, selectionIssue, List.of(), null);
    }

    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  private ConsumableUseDao.Outcome useInSlot(
      Connection connection,
      Statement statement,
      long useId,
      int useIndex,
      int inputUseIndex,
      boolean enabled,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup)
      throws Exception {
    String text;
    FeatureDb.InvRow invRow;
    String expireClause =
        org.jfzr.economy.TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (coalesce(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
            : "";
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,d.definition_xml FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab JOIN consumable_item_definition d ON d.item_id=v.item_id WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0"
                + expireClause)) {
      findCharacterInventory.setLong(1, useId);
      findCharacterInventory.setInt(2, useIndex);
      findCharacterInventory.setInt(3, inputUseIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return reject(statement, "NO_USABLE_ITEM");
        }

        invRow = FeatureDb.InvRow.fromBagResultSet(rows, useIndex, inputUseIndex);
        text = rows.getString(6);
        if (rows.next()) {
          throw new IllegalStateException("Duplicate inventory slot");
        }
      }
    }

    if (invRow.count() < 1) {
      return reject(statement, "NO_USABLE_ITEM");
    }

    if (useKey != null && !useKey.equals(invRow.itemId())) {
      return reject(statement, "ITEM_MISMATCH");
    }

    if (localUseIndex >= 1 && localUseIndex <= invRow.count()) {
      return useVerifiedCount(
          connection, statement, useId, enabled, useKey, localUseIndex, lookup, invRow, text);
    }

    return reject(statement, "INVALID_OPEN_COUNT");
  }

  private ConsumableUseDao.Outcome useVerifiedCount(
      Connection connection,
      Statement statement,
      long useId,
      boolean enabled,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      String text)
      throws Exception {
    if (useKey != null) {
      int number;
      try (ResultSet currentRows =
          statement.executeQuery(
              "SELECT value FROM gameplay_setting WHERE key='consumable.max_package_open'")) {
        if (!currentRows.next()) {
          return reject(statement, "UNKNOWN_OPEN_LIMIT");
        }

        number = currentRows.getInt(1);
      }

      if (number < 1 || localUseIndex > number) {
        return reject(statement, "INVALID_OPEN_COUNT");
      }
    }

    QuestRulesDao.Value currentValue = QuestRulesDao.parse(text);
    QuestRulesDao.Value localValue = currentValue.child("UsableInfo");
    String value2 = localValue.value("UseEffect");
    if (enabled && "false".equalsIgnoreCase(localValue.value("CanUseInVillage"))) {
      return reject(statement, "CANNOT_USE_IN_VILLAGE");
    }

    if (localValue.child("DailyUseCountLimit").empty()
        && localValue.child("PlayerInfoStates").empty()) {
      if (PermanentVehicleCollection.EFFECT.equals(value2) && vehicleScope != null) {
        if (useKey != null || localUseIndex != 1 || !lookup.isEmpty()) {
          return reject(statement, "UNVERIFIED_EFFECT");
        }
        return registerVehicle(connection, statement, useId, invRow, currentValue);
      }
      return applyVerifiedConsumable(
          connection, statement, useId, useKey, localUseIndex, lookup, invRow, localValue, value2);
    }

    return reject(statement, "UNVERIFIED_CONDITION");
  }

  private ConsumableUseDao.Outcome registerVehicle(
      Connection connection, Statement statement, long owner, FeatureDb.InvRow source,
      QuestRulesDao.Value definition) throws Exception {
    var usable = definition.child("UsableInfo");
    var params = usable.child("Params");
    String vehicle = params.pairs().get("VehicleId");
    if (!PermanentVehicleCollection.enabled() || source.count() != 1 || params.children().size() != 1
        || !"NONE".equals(usable.value("CooldownCategory"))
        || !"(0, 0)".equals(usable.value("TargetLimitItemLevel"))
        || !"(0, 0)".equals(usable.value("TargetLimitGrade"))
        || !PermanentVehicleCollection.verified(vehicleScope, vehicle, definition)) {
      return reject(statement, "UNVERIFIED_EFFECT");
    }
    Outcome levelFailure = rejectOutsideItemLevel(connection, statement, owner, usable);
    if (levelFailure != null) {
      return levelFailure;
    }
    long uid = PermanentVehicleCollection.eligible(connection, vehicleScope, owner, source, vehicle);
    if (uid == 0) {
      return reject(statement, "UNVERIFIED_EFFECT");
    }
    if (!vehicleFixture) {
      return reject(statement, "VEHICLE_PREVIEW_ONLY");
    }
    PermanentVehicleCollection.registerFixture(connection, vehicleScope, owner, source, vehicle, uid);
    recordConsumableUsage(connection, owner, source, 0, "NONE", 0, PermanentVehicleCollection.EFFECT, vehicle);
    statement.execute("COMMIT");
    return new Outcome("OK", PermanentVehicleCollection.EFFECT, source, 0, List.of(), vehicle);
  }

  public ConsumableUseDao.Outcome consumeMegaphone(
      long characterId, int tab, int slot, boolean inVillage, boolean dead) {
    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");
      try {
        if (dead) {
          return reject(statement, "PLAYER_IS_DEAD");
        }
        int capacity = InventoryCapacityDao.capacity(connection, characterId, tab);
        if (slot < 0 || slot >= capacity) {
          return reject(statement, "INVALID_SLOT");
        }
        return consumeMegaphoneInSlot(connection, statement, characterId, tab, slot, inVillage);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Consume megaphone rolled back", currentFailure);
    }
  }

  private ConsumableUseDao.Outcome consumeMegaphoneInSlot(
      Connection connection,
      Statement statement,
      long characterId,
      int tab,
      int slot,
      boolean inVillage)
      throws Exception {
    FeatureDb.InvRow invRow;
    String definitionXml;
    String expireClause =
        org.jfzr.economy.TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? "AND (coalesce(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
            : "";
    String sql =
        "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,d.definition_xml "
            + "FROM character_inventory v "
            + "JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
            + "JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab "
            + "JOIN consumable_item_definition d ON d.item_id=v.item_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 "
            + expireClause;
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setInt(3, slot);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return reject(statement, "NO_USABLE_ITEM");
        }
        invRow = FeatureDb.InvRow.fromBagResultSet(rows, tab, slot);
        definitionXml = rows.getString(6);
        if (rows.next()) {
          throw new IllegalStateException("Duplicate inventory slot");
        }
      }
    }
    if (invRow.count() < 1) {
      return reject(statement, "NO_USABLE_ITEM");
    }
    return applyVerifiedMegaphone(connection, statement, characterId, inVillage, invRow, definitionXml);
  }

  private ConsumableUseDao.Outcome applyVerifiedMegaphone(
      Connection connection,
      Statement statement,
      long characterId,
      boolean inVillage,
      FeatureDb.InvRow invRow,
      String definitionXml)
      throws Exception {
    QuestRulesDao.Value usable = QuestRulesDao.parse(definitionXml).child("UsableInfo");
    String effect = usable.value("UseEffect");
    if (!MEGAPHONE_EFFECTS.contains(effect)) {
      return reject(statement, "UNVERIFIED_EFFECT");
    }
    if (inVillage && "false".equalsIgnoreCase(usable.value("CanUseInVillage"))) {
      return reject(statement, "CANNOT_USE_IN_VILLAGE");
    }
    if (!usable.child("DailyUseCountLimit").empty()
        || !usable.child("PlayerInfoStates").empty()) {
      return reject(statement, "UNVERIFIED_CONDITION");
    }
    Outcome invalidLevel = rejectOutsideItemLevel(connection, statement, characterId, usable);
    if (invalidLevel != null) {
      return invalidLevel;
    }
    String category = usable.value("CooldownCategory");
    long startedAt = System.currentTimeMillis();
    long duration = megaphoneCooldownDuration(connection, statement, characterId, category, startedAt);
    if (duration < 0L) {
      return new Outcome(duration == -1L ? "UNKNOWN_COOLDOWN" : "COOLDOWN_NOT_FINISHED", "", null, 0, List.of(), "");
    }
    int remaining = invRow.count() - 1;
    debitMegaphoneStack(connection, characterId, invRow, remaining);
    recordConsumableUsage(connection, characterId, invRow, duration, category, startedAt, effect, "");
    statement.execute("COMMIT");
    return new Outcome("OK", effect, invRow, remaining, List.of(), "");
  }

  private static long megaphoneCooldownDuration(
      Connection connection, Statement statement, long owner, String category, long now)
      throws Exception {
    if (category.isBlank() || category.equals("NONE")) {
      return 0L;
    }
    String sql =
        "SELECT Cooldown FROM ItemCooldownInfo WHERE Id=? "
            + "ORDER BY CASE WHEN src_file='Item/ItemCooldown_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1";
    long duration;
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, category);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          statement.execute("ROLLBACK");
          return -1L;
        }
        duration = Math.multiplyExact(rows.getLong(1), 1000L);
      }
    }
    String clock = "SELECT expires_ms FROM character_item_cooldown WHERE character_id=? AND category=?";
    try (PreparedStatement query = connection.prepareStatement(clock)) {
      query.setLong(1, owner);
      query.setString(2, category);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next() && rows.getLong(1) > now) {
          statement.execute("ROLLBACK");
          return -2L;
        }
      }
    }
    return duration;
  }

  private static void debitMegaphoneStack(
      Connection connection, long owner, FeatureDb.InvRow source, int remaining) throws SQLException {
    String where = " WHERE id=? AND character_id=? AND stack_count=?";
    String sql =
        (remaining == 0 ? "DELETE FROM character_inventory" : "UPDATE character_inventory SET stack_count=?")
            + where;
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      int param = 1;
      if (remaining != 0) {
        update.setInt(param++, remaining);
      }
      update.setLong(param++, source.id());
      update.setLong(param++, owner);
      update.setInt(param, source.count());
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Input stack changed");
      }
    }
  }

}
