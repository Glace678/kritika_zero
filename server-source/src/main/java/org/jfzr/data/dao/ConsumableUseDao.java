/* 【模块职责】事务化处理使用消耗品和礼包开封。
 * 【上游入口与下游输出】ConsumableUseService 与 PackageUseService 传入拥有者和道具，返回 Outcome。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内绑定库存槽、条件、冷却和消耗，失败回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测槽冲突、类型不支持以及条件不足，不能跳过专用开包流程。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class ConsumableUseDao {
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

  private static ConsumableUseDao.Outcome reject(Statement statement, String rejectKey)
      throws Exception {
    statement.execute("ROLLBACK");
    return new ConsumableUseDao.Outcome(rejectKey, "", null, 0, List.of(), "");
  }

  private record PackagePlan(
      SelectionIssue issue, String unsupportedReason, long requiredGold, Map<String, Integer> requiredKeys) {
    static PackagePlan ok() {
      return new PackagePlan(SelectionIssue.NONE, "", 0L, Map.of());
    }
    static PackagePlan ok(long gold, Map<String, Integer> keys) {
      return new PackagePlan(SelectionIssue.NONE, "", gold, keys);
    }
    static PackagePlan issue(SelectionIssue issue) {
      return new PackagePlan(issue, "", 0L, Map.of());
    }
    static PackagePlan unsupported(String reason) {
      return new PackagePlan(SelectionIssue.NONE, reason, 0L, Map.of());
    }
  }

  private static PackagePlan packageItems(
      QuestRulesDao.Value inputValue, String charClass, int charLevel, int openCount,
      Map<String, Integer> picks, boolean viaPackageRoute, Map<String, Integer> pending) {
    String pkgType = inputValue.value("ItemPackageType").trim().toUpperCase(java.util.Locale.ROOT);
    String openType = inputValue.value("ItemPackageOpenType").trim().toUpperCase(java.util.Locale.ROOT);
    if (!Set.of("", "NORMAL", "SELECTION", "FIREWORK", "FEVER").contains(pkgType)
        || !Set.of("", "NORMAL", "EQUIPMENT", "CASH").contains(openType)) {
      return PackagePlan.unsupported("Unsupported package type: " + pkgType + "/" + openType);
    }
    boolean isSelection = "SELECTION".equals(pkgType);
    List<QuestRulesDao.Value> branch =
        selectEligibleBranch(inputValue.child("PackageLists").children(), charLevel);
    if (branch.isEmpty()) {
      return PackagePlan.unsupported("No eligible package branch for level " + charLevel);
    }
    QuestRulesDao.Value chosen = branch.getFirst();
    if (!chosen.child("RemainLockExpirationRange").empty()) {
      return PackagePlan.unsupported("Package has unverified lock-expiration modifier");
    }
    return evaluatePackageBranch(
        chosen, charClass, openCount, picks, viaPackageRoute, isSelection, pending);
  }

  private static List<QuestRulesDao.Value> selectEligibleBranch(
      List<QuestRulesDao.Value> branches, int charLevel) {
    List<QuestRulesDao.Value> emptyKeyMatches = new ArrayList<>();
    List<QuestRulesDao.Value> keyedMatches = new ArrayList<>();
    for (QuestRulesDao.Value b : branches) {
      if (!levelRangeMatches(b.child("LevelRange"), charLevel)) {
        continue;
      }
      if (b.child("RequireItemIds").empty()) {
        emptyKeyMatches.add(b);
      } else {
        keyedMatches.add(b);
      }
    }
    return !emptyKeyMatches.isEmpty() ? List.of(emptyKeyMatches.getFirst()) : keyedMatches;
  }

  private static boolean levelRangeMatches(QuestRulesDao.Value range, int level) {
    if (range.empty()) {
      return true;
    }
    String[] parts = range.text().replace("(", "").replace(")", "").split(",");
    if (parts.length != 2) {
      return false;
    }
    int lo = Integer.parseInt(parts[0].trim());
    int hi = Integer.parseInt(parts[1].trim());
    return (lo <= 0 || level >= lo) && (hi <= 0 || level <= hi);
  }

  private static PackagePlan evaluatePackageBranch(
      QuestRulesDao.Value branch, String charClass, int openCount, Map<String, Integer> picks,
      boolean viaPackageRoute, boolean isSelection, Map<String, Integer> pending) {
    long requiredGold = Math.max(0L, branch.number("RequiredGold", 0L));
    Map<String, Integer> requiredKeys = readRequiredKeys(branch);
    long selectionsPerPkg = branch.number("SelectionCount", 0L);
    Map<String, Integer> selectMap = new LinkedHashMap<>();
    List<Map<String, Integer>> pools = new ArrayList<>();
    List<Double> weights = new ArrayList<>();
    double totalWeight = 0.0;
    for (QuestRulesDao.Value candidate : branch.child("ContainedItems").children()) {
      double w = appendPackageCandidate(candidate, charClass, isSelection, selectMap, pools, weights);
      if (w < 0.0) {
        return PackagePlan.unsupported("Unsupported package candidate modifier");
      }
      totalWeight += w;
    }
    if (isSelection) {
      if (!viaPackageRoute) {
        return PackagePlan.issue(SelectionIssue.PACKAGE_ROUTE_REQUIRED);
      }
      long perPkg = selectionsPerPkg;
      if (perPkg < 1L) {
        perPkg = selectMap.isEmpty() ? 0L : 1L;
      }
      PackagePlan plan = planSelectedPackageItems(picks, openCount, pending, selectMap, perPkg);
      return plan.issue() == SelectionIssue.NONE && plan.unsupportedReason().isEmpty()
          ? PackagePlan.ok(requiredGold, requiredKeys)
          : plan;
    }
    if (!picks.isEmpty()) {
      return PackagePlan.issue(SelectionIssue.UNEXPECTED_FOR_DIRECT);
    }
    if (pools.isEmpty()) {
      return PackagePlan.unsupported("No matching package reward candidates");
    }
    if (!Double.isFinite(totalWeight) || totalWeight <= 0.0) {
      totalWeight = equalizeWeights(weights);
    }
    rewardRandomPackageDraws(openCount, pending, pools, weights, totalWeight);
    return PackagePlan.ok(requiredGold, requiredKeys);
  }

  private static Map<String, Integer> readRequiredKeys(QuestRulesDao.Value branch) {
    int count = Math.max(1, Math.toIntExact(branch.number("RequireItemCount", 1L)));
    Map<String, Integer> keys = new LinkedHashMap<>();
    for (String id : branch.child("RequireItemIds").strings()) {
      if (id != null && !id.isBlank()) {
        keys.merge(id, count, Math::addExact);
      }
    }
    return Map.copyOf(keys);
  }

  private static double equalizeWeights(List<Double> weights) {
    for (int i = 0; i < weights.size(); i++) {
      weights.set(i, 1.0);
    }
    return weights.size();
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
      SelectionIssue selectionIssue) {
    public Outcome(String code, String effect, FeatureDb.InvRow before, int remaining,
        List<FeatureDb.InventoryChange> rewards, String detail) {
      this(code, effect, before, remaining, rewards, detail, SelectionIssue.NONE);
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
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,d.definition_xml FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab JOIN consumable_item_definition d ON d.item_id=v.item_id WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0")) {
      findCharacterInventory.setLong(1, useId);
      findCharacterInventory.setInt(2, useIndex);
      findCharacterInventory.setInt(3, inputUseIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return reject(statement, "NO_USABLE_ITEM");
        }

        invRow =
            new FeatureDb.InvRow(
                rows.getLong(1),
                inputUseIndex,
                useIndex,
                rows.getLong(2),
                rows.getString(3),
                rows.getInt(4),
                false,
                rows.getString(5));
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

  private static ConsumableUseDao.Outcome applyVerifiedConsumable(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      QuestRulesDao.Value localValue,
      String value2)
      throws Exception {
    ConsumableUseDao.Outcome levelFailure =
        rejectOutsideItemLevel(connection, statement, useId, localValue);
    if (levelFailure != null) {
      return levelFailure;
    }
    Map currentLookup = localValue.child("Params").pairs();
    ArrayList entries = new ArrayList();
    String currentText = "";
    String value4 = localValue.value("CooldownCategory");
    ItemCooldown cooldown = readItemCooldown(connection, statement, useId, value4);
    if (cooldown.failure() != null) {
      return cooldown.failure();
    }
    long currentTimeMillis = cooldown.startedAt();
    long identifier = cooldown.duration();
    LinkedHashMap orderedLookup = new LinkedHashMap();
    ItemTitle effect =
        prepareConsumableEffect(
            connection,
            statement,
            useId,
            useKey,
            localUseIndex,
            lookup,
            invRow,
            value2,
            currentLookup,
            orderedLookup);
    if (effect.failure() != null) {
      return effect.failure();
    }
    String localText = effect.value();
    int number3 = invRow.count() - localUseIndex;
    currentText =
        grantConsumedItem(
            connection,
            useId,
            localUseIndex,
            invRow,
            number3,
            localText,
            orderedLookup,
            entries,
            identifier,
            value4,
            currentTimeMillis,
            value2);
    statement.execute("COMMIT");
    return new ConsumableUseDao.Outcome(
        "OK", value2, invRow, number3, List.copyOf(entries), currentText);
  }

  private static ConsumableUseDao.Outcome rejectOutsideItemLevel(
      Connection connection, Statement statement, long useId, QuestRulesDao.Value localValue)
      throws Exception {
    String value3 = localValue.value("LimitLevel");
    if (!value3.isBlank()) {
      String[] parts = value3.replace("(", "").replace(")", "").split(",");
      if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid item level range");
      }

      int currentNumber = Integer.parseInt(parts[0].trim());
      int localNumber = Integer.parseInt(parts[1].trim());

      int number2;
      try (PreparedStatement findGameCharacter =
          connection.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
        findGameCharacter.setLong(1, useId);

        try (ResultSet localRows = findGameCharacter.executeQuery()) {
          if (!localRows.next()) {
            return reject(statement, "NO_CHARACTER");
          }

          number2 = localRows.getInt(1);
        }
      }

      if (currentNumber > 0 && number2 < currentNumber
          || localNumber > 0 && number2 > localNumber) {
        return reject(statement, "LEVEL_LIMIT");
      }
    }

    return null;
  }

  private static ItemCooldown readItemCooldown(
      Connection connection, Statement statement, long useId, String value4) throws Exception {
    long identifier = 0L;
    long currentTimeMillis = System.currentTimeMillis();
    if (!value4.isBlank() && !value4.equals("NONE")) {
      try (PreparedStatement findItemCooldownInfo =
          connection.prepareStatement(
              "SELECT Cooldown FROM ItemCooldownInfo WHERE Id=? ORDER BY CASE WHEN src_file='Item/ItemCooldown_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1")) {
        findItemCooldownInfo.setString(1, value4);

        try (ResultSet rows2 = findItemCooldownInfo.executeQuery()) {
          if (!rows2.next()) {
            return new ItemCooldown(
                currentTimeMillis, identifier, reject(statement, "UNKNOWN_COOLDOWN"));
          }

          identifier = Math.multiplyExact(rows2.getLong(1), 1000);
        }
      }

      try (PreparedStatement findCharacterItemCooldown =
          connection.prepareStatement(
              "SELECT expires_ms FROM character_item_cooldown WHERE character_id=? AND category=?")) {
        findCharacterItemCooldown.setLong(1, useId);
        findCharacterItemCooldown.setString(2, value4);

        try (ResultSet rows3 = findCharacterItemCooldown.executeQuery()) {
          if (rows3.next() && rows3.getLong(1) > currentTimeMillis) {
            return new ItemCooldown(
                currentTimeMillis, identifier, reject(statement, "COOLDOWN_NOT_FINISHED"));
          }
        }
      }
    }

    return new ItemCooldown(currentTimeMillis, identifier, null);
  }

  private record ItemCooldown(long startedAt, long duration, ConsumableUseDao.Outcome failure) {}

  private static ItemTitle validateConsumableTitle(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map currentLookup)
      throws Exception {
    if (useKey != null || localUseIndex != 1) {
      return new ItemTitle(null, reject(statement, "UNVERIFIED_EFFECT"));
    }

    String localText = (String) currentLookup.get("TitleId");
    if (localText == null || currentLookup.size() != 1) {
      return new ItemTitle(null, reject(statement, "UNVERIFIED_EFFECT"));
    }

    try (PreparedStatement findQuestTitleDefinition =
        connection.prepareStatement(
            "SELECT definition_xml FROM quest_title_definition WHERE title_id=?")) {
      findQuestTitleDefinition.setString(1, localText);

      try (ResultSet rows4 = findQuestTitleDefinition.executeQuery()) {
        if (!rows4.next()) {
          return new ItemTitle(null, reject(statement, "UNKNOWN_TITLE"));
        }

        QuestRulesDao.Value value5 = QuestRulesDao.parse(rows4.getString(1));
        if (!value5.child("PeriodOption").empty() || !value5.child("EventOptionList").empty()) {
          return new ItemTitle(null, reject(statement, "UNVERIFIED_TITLE"));
        }
      }
    }

    try (PreparedStatement findCharacterQuestTitle =
        connection.prepareStatement(
            "SELECT 1 FROM character_quest_title WHERE character_id=? AND title_id=?")) {
      findCharacterQuestTitle.setLong(1, useId);
      findCharacterQuestTitle.setString(2, localText);

      try (ResultSet rows5 = findCharacterQuestTitle.executeQuery()) {
        if (rows5.next()) {
          return new ItemTitle(null, reject(statement, "TITLE_ALREADY_ACTIVE"));
        }
      }
    }

    return new ItemTitle(localText, null);
  }

  private static ConsumableUseDao.Outcome readConsumablePackage(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      String value2,
      Map currentLookup,
      LinkedHashMap orderedLookup)
      throws Exception {
    if (!value2.equals("OPEN_ITEMPACKAGE")) {
      return reject(statement, "UNSUPPORTED_EFFECT");
    }

    String itemPackageId = (String) currentLookup.get("ItemPackageId");
    if (itemPackageId == null || currentLookup.size() != 1) {
      return reject(statement, "UNVERIFIED_EFFECT");
    }

    String characterClass;
    int characterLevel;
    try (PreparedStatement currentFindGameCharacter =
        connection.prepareStatement(
            """
            SELECT i.Id,ch.level FROM game_character ch
            JOIN ClassInfo i ON CAST(i.ClassType AS INTEGER)=ch.class_id
            WHERE ch.id=? ORDER BY i.row_id LIMIT 1
            """)) {
      currentFindGameCharacter.setLong(1, useId);

      try (ResultSet rows6 = currentFindGameCharacter.executeQuery()) {
        if (!rows6.next()) {
          return reject(statement, "NO_CHARACTER");
        }

        characterClass = rows6.getString(1);
        characterLevel = rows6.getInt(2);
      }
    }

    try (PreparedStatement findConsumablePackageDefinition =
        connection.prepareStatement(
            "SELECT definition_xml FROM consumable_package_definition WHERE package_id=?")) {
      findConsumablePackageDefinition.setString(1, itemPackageId);

      try (ResultSet rows7 = findConsumablePackageDefinition.executeQuery()) {
        if (!rows7.next()) {
          return reject(statement, "UNKNOWN_PACKAGE");
        }

        var rule = QuestRulesDao.parse(rows7.getString(1));
        PackagePlan planResult;
        if ("NORMAL".equals(rule.value("ItemPackageType"))) {
          var plan = LevelPackage.resolve(rule, itemPackageId, characterLevel);
          if (!plan.recognized()) {
            planResult = packageItems(rule, characterClass, characterLevel, localUseIndex, lookup, useKey != null, orderedLookup);
          } else if (plan.item().isEmpty()) {
            return reject(statement, "LEVEL_LIMIT");
          } else if (!lookup.isEmpty()) {
            planResult = PackagePlan.issue(SelectionIssue.UNEXPECTED_FOR_DIRECT);
          } else {
            orderedLookup.put(plan.item(), localUseIndex);
            planResult = PackagePlan.ok();
          }
        } else {
          planResult = packageItems(rule, characterClass, characterLevel, localUseIndex, lookup, useKey != null, orderedLookup);
        }
        if (!planResult.unsupportedReason().isEmpty()) {
          statement.execute("ROLLBACK");
          return new Outcome("UNSUPPORTED_PACKAGE", "", null, 0, List.of(), planResult.unsupportedReason());
        }
        if (planResult.issue() != SelectionIssue.NONE) {
          statement.execute("ROLLBACK");
          return new Outcome("INVALID_PACKAGE_SELECTION", "", null, 0, List.of(), "", planResult.issue());
        }
        Outcome costFailure = debitPackageRequirements(connection, statement, useId, localUseIndex, planResult);
        if (costFailure != null) {
          return costFailure;
        }
      }
    }

    if (orderedLookup.isEmpty()) {
      return reject(statement, "EMPTY_PACKAGE");
    }

    if (orderedLookup.containsKey(invRow.itemId())) {
      return reject(statement, "SELF_REWARD_PACKAGE");
    }

    return null;
  }

  private static ConsumableUseDao.Outcome debitPackageRequirements(
      Connection conn, Statement statement, long owner, int openCount, PackagePlan plan)
      throws Exception {
    if (plan.requiredGold() > 0L) {
      long totalGold = Math.multiplyExact(plan.requiredGold(), openCount);
      try (PreparedStatement ps =
          conn.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
        ps.setLong(1, totalGold);
        ps.setLong(2, owner);
        ps.setLong(3, totalGold);
        if (ps.executeUpdate() != 1) {
          return reject(statement, "INSUFFICIENT_GOLD");
        }
      }
    }
    for (Entry<String, Integer> req : plan.requiredKeys().entrySet()) {
      int need = Math.multiplyExact(req.getValue(), openCount);
      if (RewardInventory.count(conn, owner, req.getKey()) < need) {
        return reject(statement, "MISSING_KEY_ITEM");
      }
      RewardInventory.remove(conn, owner, req.getKey(), need);
    }
    return null;
  }

  private record ItemTitle(String value, ConsumableUseDao.Outcome failure) {}

  private static String grantConsumedItem(
      Connection connection,
      long useId,
      int localUseIndex,
      FeatureDb.InvRow invRow,
      int number3,
      String localText,
      LinkedHashMap orderedLookup,
      ArrayList entries,
      long identifier,
      String value4,
      long currentTimeMillis,
      String value2)
      throws Exception {
    String currentText;

    debitConsumableStack(connection, useId, localUseIndex, invRow, number3);
    if (localText != null) {
      try (PreparedStatement insertCharacterQuestTitle =
          connection.prepareStatement(
              "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)")) {
        insertCharacterQuestTitle.setLong(1, useId);
        insertCharacterQuestTitle.setString(2, localText);
        insertCharacterQuestTitle.setString(3, "item:" + invRow.itemId() + ":" + invRow.id());
        insertCharacterQuestTitle.executeUpdate();
      }

      currentText = localText;
    } else {
      for (Entry entry :
          (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
        entries.addAll(
            RewardInventory.give(
                connection, useId, (String) entry.getKey(), (Integer) entry.getValue()));
      }

      currentText = orderedLookup.toString();
    }

    recordConsumableUsage(
        connection, useId, invRow, identifier, value4, currentTimeMillis, value2, currentText);
    return currentText;
  }

  private static double appendPackageCandidate(
      QuestRulesDao.Value value2, String charClass, boolean isSelection,
      Map<String, Integer> selectMap, List<Map<String, Integer>> pools, List<Double> weights) {
    String probText = value2.value("Probability");
    double prob = probText.isBlank() ? 1.0 : Double.parseDouble(probText);
    if (!Double.isFinite(prob) || prob < 0.0) {
      return -1.0;
    }
    String infoType = value2.value("InfoType").trim().toUpperCase(java.util.Locale.ROOT);
    if (infoType.isEmpty()) {
      infoType = "DEFAULT";
    }
    if (!Set.of("DEFAULT", "CLASS", "CLASS_BASESTATUS").contains(infoType)) {
      return -1.0;
    }
    QuestRulesDao.Value itemList = resolveCandidateItems(value2, infoType, charClass);
    if (itemList == null) {
      return 0.0;
    }
    if (hasUnknownCandidateField(value2)) {
      return -1.0;
    }
    return collectCandidateItems(itemList, isSelection, selectMap, pools, weights, prob);
  }

  private static QuestRulesDao.Value resolveCandidateItems(
      QuestRulesDao.Value candidate, String infoType, String charClass) {
    QuestRulesDao.Value classBranch = candidate.child("ItemIdForClass");
    if ("DEFAULT".equals(infoType) && classBranch.empty()) {
      return candidate.child("ItemList");
    }
    if (classBranch.empty()) {
      return candidate.child("ItemList");
    }
    for (QuestRulesDao.Value branch : classBranch.children()) {
      boolean match = branch.child("ClassList").strings().stream()
          .anyMatch(c -> c != null && c.equalsIgnoreCase(charClass));
      if (match) {
        return branch.child("ItemList");
      }
    }
    return null;
  }

  private static boolean hasUnknownCandidateField(QuestRulesDao.Value candidate) {
    Set<String> allowed =
        Set.of("InfoType", "Probability", "ItemList", "ItemIdForClass", "IsJackPot", "PreviewItems");
    return candidate.children().stream()
        .anyMatch(child -> !allowed.contains(child.name()) && !child.empty());
  }

  private static double collectCandidateItems(
      QuestRulesDao.Value itemList, boolean isSelection, Map<String, Integer> selectMap,
      List<Map<String, Integer>> pools, List<Double> weights, double prob) {
    LinkedHashMap<String, Integer> entryMap = new LinkedHashMap<>();
    for (QuestRulesDao.Value item : itemList.children()) {
      String id = item.value("Id");
      int count = Math.toIntExact(item.number("Count", 0L));
      boolean badField = item.children().stream()
          .anyMatch(c -> !Set.of("Id", "Count").contains(c.name()) && !c.empty());
      if (id.isBlank() || count <= 0 || badField) {
        return -1.0;
      }
      entryMap.merge(id, count, Math::addExact);
      if (isSelection) {
        Integer existing = selectMap.putIfAbsent(id, count);
        if (existing != null && existing != count) {
          return -1.0;
        }
      }
    }
    if (entryMap.isEmpty()) {
      return 0.0;
    }
    pools.add(Map.copyOf(entryMap));
    weights.add(prob);
    return prob;
  }

  private static void rewardRandomPackageDraws(
      int index,
      Map<String, Integer> inputLookup,
      List<Map<String, Integer>> currentEntries,
      List<Double> localEntries,
      double amount) {
    for (int currentIndex = 0; currentIndex < index; currentIndex++) {
      double nextDouble = ThreadLocalRandom.current().nextDouble(amount);
      double currentAmount = 0.0;
      int number = -1;

      for (int localIndex = 0; localIndex < localEntries.size(); localIndex++) {
        double weight = localEntries.get(localIndex);
        currentAmount += weight;
        if (weight > 0.0 && nextDouble < currentAmount) {
          number = localIndex;
          break;
        }
      }
      if (number < 0) {
        number = localEntries.size() - 1;
      }
      for (Entry<String, Integer> entry : currentEntries.get(number).entrySet()) {
        inputLookup.merge(entry.getKey(), entry.getValue(), Math::addExact);
      }
    }
  }

  private static PackagePlan planSelectedPackageItems(
      Map<String, Integer> lookup,
      int index,
      Map<String, Integer> pending,
      Map<String, Integer> candidates,
      long selectionsPerPackage) {
    if (selectionsPerPackage < 1L) {
      return PackagePlan.unsupported("Missing selected-item count");
    }
    long choices = 0L;
    for (var selection : lookup.entrySet()) {
      Integer unit = candidates.get(selection.getKey());
      Integer quantity = selection.getValue();
      if (unit == null || unit < 1 || quantity == null || quantity < 1 || quantity % unit != 0) {
        return PackagePlan.issue(SelectionIssue.INVALID_ITEM_OR_QUANTITY);
      }
      choices = Math.addExact(choices, (long) (quantity / unit));
    }
    if (choices != Math.multiplyExact(selectionsPerPackage, index)) {
      return PackagePlan.issue(SelectionIssue.COUNT_MISMATCH);
    }
    pending.putAll(lookup);
    return PackagePlan.ok();
  }

  private static ItemTitle prepareConsumableEffect(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      String value2,
      Map currentLookup,
      LinkedHashMap orderedLookup)
      throws Exception {
    String localText = null;
    if (value2.equals("ACTIVE_TITLE")) {
      ItemTitle title =
          validateConsumableTitle(
              connection, statement, useId, useKey, localUseIndex, currentLookup);
      if (title.failure() != null) {
        return title;
      }
      localText = title.value();
    } else {
      ConsumableUseDao.Outcome packageFailure =
          readConsumablePackage(
              connection,
              statement,
              useId,
              useKey,
              localUseIndex,
              lookup,
              invRow,
              value2,
              currentLookup,
              orderedLookup);
      if (packageFailure != null) {
        return new ItemTitle(null, packageFailure);
      }
    }

    return new ItemTitle(localText, null);
  }

  private static void debitConsumableStack(
      Connection connection, long useId, int localUseIndex, FeatureDb.InvRow invRow, int number3)
      throws java.sql.SQLException {
    try (PreparedStatement deleteCharacterInventory =
        connection.prepareStatement(
            number3 == 0
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
                : "UPDATE character_inventory SET stack_count=stack_count-"
                    + localUseIndex
                    + " WHERE id=? AND character_id=? AND stack_count=?")) {
      deleteCharacterInventory.setLong(1, invRow.id());
      deleteCharacterInventory.setLong(2, useId);
      deleteCharacterInventory.setInt(3, invRow.count());
      if (deleteCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Input stack changed");
      }
    }
  }

  private static void recordConsumableUsage(
      Connection connection,
      long useId,
      FeatureDb.InvRow invRow,
      long identifier,
      String value4,
      long currentTimeMillis,
      String value2,
      String currentText)
      throws java.sql.SQLException {
    if (identifier > 0L) {
      try (PreparedStatement insertCharacterItemCooldown =
          connection.prepareStatement(
              "INSERT INTO character_item_cooldown VALUES(?,?,?) ON CONFLICT(character_id,category) DO UPDATE SET expires_ms=excluded.expires_ms")) {
        insertCharacterItemCooldown.setLong(1, useId);
        insertCharacterItemCooldown.setString(2, value4);
        insertCharacterItemCooldown.setLong(3, Math.addExact(currentTimeMillis, identifier));
        insertCharacterItemCooldown.executeUpdate();
      }
    }

    try (PreparedStatement insertCharacterItemUseEvent =
        connection.prepareStatement(
            "INSERT INTO character_item_use_event(event_id,character_id,item_id,inventory_id,effect,result_detail) VALUES(?,?,?,?,?,?)")) {
      insertCharacterItemUseEvent.setString(1, UUID.randomUUID().toString());
      insertCharacterItemUseEvent.setLong(2, useId);
      insertCharacterItemUseEvent.setString(3, invRow.itemId());
      insertCharacterItemUseEvent.setLong(4, invRow.id());
      insertCharacterItemUseEvent.setString(5, value2);
      insertCharacterItemUseEvent.setString(6, currentText);
      insertCharacterItemUseEvent.executeUpdate();
    }
  }
}
