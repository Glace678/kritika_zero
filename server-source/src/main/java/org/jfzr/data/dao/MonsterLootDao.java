/*
 * 【模块职责】生成、查询并领取当前扇区的怪物掉落。
 * 【上游入口与下游输出】MonsterLootSync 传入角色、运行与扇区，消费 Ground 和 Claim。
 * 【线程模型与不变量】死亡和拾取入口各用 BEGIN IMMEDIATE，掉落行的角色、运行及扇区不能混用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复死亡、他人掉落及无活动配置的反例，不写真实背包。
 */
package org.jfzr.data.dao;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.random.RandomGenerator;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterLootDao {
  public static final int SERIAL_BASE = 1610612736;
  private final Database db;
  private final SoloLootPolicy soloLoot = new SoloLootPolicy();
  private final RandomGenerator random;

  public MonsterLootDao(Database inputDb) {
    this(inputDb, new SecureRandom());
  }

  public MonsterLootDao(Database inputDb, RandomGenerator inputRandom) {
    this.db = inputDb;
    this.random = inputRandom;
  }

  public List<MonsterLootDao.Ground> ground(
      long groundId, String groundKey, String inputGroundKey) {
    if (!(groundKey != null && inputGroundKey != null)) {
      return List.of();
    }

    try {
      List entries;
      try (Connection connection = this.db.open();
          PreparedStatement findMonsterGroundLoot =
              connection.prepareStatement(
                  "SELECT id FROM monster_ground_loot WHERE character_id=? AND run_id=? AND sector_id=? AND state='GROUND' ORDER BY id"); ) {
        findMonsterGroundLoot.setLong(1, groundId);
        findMonsterGroundLoot.setString(2, groundKey);
        findMonsterGroundLoot.setString(3, inputGroundKey);
        ArrayList currentEntries = new ArrayList();

        try (ResultSet rows = findMonsterGroundLoot.executeQuery()) {
          while (rows.next()) {
            currentEntries.add(load(connection, rows.getLong(1)));
          }
        }

        entries = List.copyOf(currentEntries);
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Restore current-sector ground loot failed", failure);
    }
  }

  public List<MonsterLootDao.Ground> death(
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      String deathKey2,
      int deathIndex,
      String deathKey3,
      float amount,
      float inputAmount,
      float localAmount) {
    if (!(deathId > 0L
        && deathKey != null
        && !deathKey.isBlank()
        && deathKey2 != null
        && NpcClassifier.kindOf(deathKey3) == NpcClassifier.Kind.HOSTILE)) {
      return List.of();
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      List entries;

      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        if (commitLootReplay(connection, statement, deathId, deathKey, deathKey2, deathIndex)) {
          return List.of();
        }

        PreparedMonsterLoot loot =
            prepareMonsterLoot(
                connection,
                deathId,
                deathKey,
                inputDeathKey,
                localDeathKey,
                deathKey2,
                deathIndex,
                deathKey3);
        int localNumber = loot.nativeRank();
        ArrayList currentEntries = loot.items();
        List<MonsterLootDao.Ground> localEntries =
            persistGroundDrops(
                connection,
                deathId,
                deathKey,
                deathKey2,
                deathIndex,
                amount,
                inputAmount,
                localAmount,
                localNumber,
                currentEntries);
        statement.execute("COMMIT");
        entries = List.copyOf(localEntries);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "Generate configured monster loot failed: " + inputDeathKey + "/" + deathKey3,
          currentFailure);
    }
  }

  private void tuneGround(
      Connection connection, long role, int stage, String rank, String difficulty, List<Item> drops)
      throws Exception {
    boolean boss = "BOSS".equalsIgnoreCase(rank);
    int d = SoloLootPolicy.difficulty(difficulty);
    // Only trim ordinary generated low-grade clutter. Keep every native fixed/quest/gold drop.
    for (var it = drops.iterator(); it.hasNext(); ) {
      Item item = it.next();
      if (("LOW".equals(item.grade()) || "MIDDLE".equals(item.grade()))
          && random.nextInt(100) < 65
          && soloLoot.template(connection, item.id())) {
        it.remove();
      }
    }
    if (!boss) {
      return;
    }

    var tuning = db.solo().world();
    int misses = SoloLootPolicy.misses(connection, role);
    var owner = SoloLootPolicy.owner(connection, role);
    boolean natural = false;
    for (var item : drops) {
      if (SoloLootPolicy.premium(item.grade())
          && soloLoot.nativeWearable(connection, owner, item.id())) {
        natural = true;
        break;
      }
    }

    var gear =
        soloLoot.pick(
            connection,
            owner,
            stage,
            SoloLootPolicy.ticket(random, tuning, d, 0, natural ? 0 : misses, true),
            random);
    if (gear != null) {
      drops.add(new Item(gear.id(), 1, 0, gear.grade(), gear.stats()));
    }

    SoloLootPolicy.record(
        connection,
        role,
        misses,
        natural || (gear != null && gear.wearable() && SoloLootPolicy.premium(gear.grade())),
        tuning.pityLimit());
    if (random.nextInt(100) < 20 + d * 8) {
      drops.add(specific(connection, org.jfzr.balance.EnhanceService.MATERIAL, 1));
    }

    if (random.nextInt(100) < 18 + d * 5) {
      drops.add(specific(connection, "ep_1_manapotion_1", 1));
    }
  }

  public MonsterLootDao.Claim claim(
      long claimId, String claimKey, String inputClaimKey, int claimIndex) {
    if (claimIndex <= 1610612736) {
      return new MonsterLootDao.Claim(2, false, null, List.of(), 0L, 0L);
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        return settleGroundClaim(
            connection, statement, claimId, claimKey, inputClaimKey, claimIndex);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

    } catch (Exception currentFailure) {
      throw new IllegalStateException("Claim monster ground loot failed", currentFailure);
    }
  }

  private void npcList(
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      int npcListIndex,
      QuestRulesDao.Value localValue)
      throws Exception {
    List<QuestRulesDao.Value> valueList =
        inputValue.child("Items").children().stream()
            .filter(value2 -> !value2.value("Id").isBlank())
            .toList();
    ArrayList entries = new ArrayList();
    entries.add(number(inputValue.value("DropNothingProbability"), 0.0));
    valueList.forEach(value3 -> entries.add(number(value3.value("Probability"), 0.0)));
    int currentDrawCount = this.drawCount(number(inputValue.value("ItemDropCount"), 1.0));

    for (int index = 0; index < currentDrawCount; index++) {
      int currentChoose = this.choose(entries);
      if (currentChoose != 0) {
        QuestRulesDao.Value currentValue = (QuestRulesDao.Value) valueList.get(currentChoose - 1);
        String value4 = currentValue.value("Id");
        if (!value4.equals("DropNothing")) {
          itemList.add(
              value4.equals("Gold")
                  ? this.gold(connection, QuestRulesDao.EMPTY, npcListIndex, localValue)
                  : this.enhance(
                      connection,
                      specific(
                          connection, value4, this.between(currentValue.value("DropCount"), 1)),
                      currentValue.value("RandomEnhanceInfoId")));
        }
      }
    }
  }

  private void categoryDrops(
      Connection connection,
      Collection<String> values,
      List<MonsterLootDao.Item> itemList,
      String categoryDropsKey,
      int categoryDropsIndex,
      QuestRulesDao.Value inputValue)
      throws Exception {
    for (String text : values) {
      QuestRulesDao.Value currentValue =
          definition(connection, "monster_loot_category", "category_id", text);
      if (currentValue.empty()) {
        throw new IllegalArgumentException("Missing active CN category drop: " + text);
      }

      double currentNumber = number(currentValue.value("DropProbability"), 0.0);
      double localNumber = number(currentValue.value("DropCount"), 0.0);
      if (!Double.isFinite(currentNumber) || currentNumber < 0.0) {
        throw new IllegalArgumentException("Invalid category drop percent: " + text);
      }

      if (currentNumber == 0.0
          || localNumber == 0.0
          || this.random.nextDouble() * 100.0 >= currentNumber) {
        continue;
      }

      List<QuestRulesDao.Value> valueList = currentValue.child("DropInfos").children();
      ArrayList entries = new ArrayList();
      entries.add(number(currentValue.child("Gold").value("Probability"), 0.0));
      valueList.forEach(localValue -> entries.add(number(localValue.value("Probability"), 0.0)));
      int index = 0;

      for (int currentDrawCount = this.drawCount(localNumber); index < currentDrawCount; index++) {
        int currentChoose = this.choose(entries);
        if (currentChoose == 0) {
          int currentIndex = 0;

          for (int currentBetween = this.between(currentValue.child("Gold").value("DropCount"), 0);
              currentIndex < currentBetween;
              currentIndex++) {
            itemList.add(
                this.gold(connection, currentValue.child("Gold"), categoryDropsIndex, inputValue));
          }
        } else {
          int number2 = itemList.size();
          QuestRulesDao.Value value2 = (QuestRulesDao.Value) valueList.get(currentChoose - 1);
          this.addSpecific(connection, value2, itemList, categoryDropsKey, categoryDropsIndex);
          if (itemList.size() > number2 && value2.value("RandomEnhanceInfoId").isBlank()) {
            itemList.set(
                number2,
                this.enhance(
                    connection,
                    (MonsterLootDao.Item) itemList.get(number2),
                    currentValue.value("RandomEnhanceInfoId")));
          }
        }
      }
    }
  }

  private void randomDrops(
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      String randomDropsKey,
      int randomDropsIndex,
      String inputRandomDropsKey,
      QuestRulesDao.Value localValue)
      throws Exception {
    List<QuestRulesDao.Value> valueList = inputValue.child("DropInfos").children();
    ArrayList entries = new ArrayList();
    entries.add(number(inputValue.value("DropNothingProbability"), 0.0));
    entries.add(number(inputValue.child("Gold").value("Probability"), 0.0));
    entries.add(number(inputValue.child("Equipable").value("Probability"), 0.0));
    valueList.forEach(value2 -> entries.add(number(value2.value("Probability"), 0.0)));
    int currentDrawCount = this.drawCount(number(inputValue.value("DropCount"), 0.0));

    for (int index = 0; index < currentDrawCount; index++) {
      int currentChoose = this.choose(entries);
      if (currentChoose != 0) {
        if (currentChoose == 1) {
          int currentIndex = 0;

          for (int currentBetween = this.between(inputValue.child("Gold").value("DropCount"), 1);
              currentIndex < currentBetween;
              currentIndex++) {
            itemList.add(
                this.gold(connection, inputValue.child("Gold"), randomDropsIndex, localValue));
          }
        } else if (currentChoose == 2) {
          itemList.add(
              this.equipment(connection, inputValue.child("Equipable"), inputRandomDropsKey));
        } else {
          this.addSpecific(
              connection,
              (QuestRulesDao.Value) valueList.get(currentChoose - 3),
              itemList,
              randomDropsKey,
              randomDropsIndex);
        }
      }
    }
  }

  private void sureDrops(
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      String sureDropsKey,
      int sureDropsIndex,
      String inputSureDropsKey,
      QuestRulesDao.Value localValue)
      throws Exception {
    int index = 0;

    for (int currentBetween = this.between(inputValue.child("Gold").value("DropCount"), 0);
        index < currentBetween;
        index++) {
      itemList.add(this.gold(connection, inputValue.child("Gold"), sureDropsIndex, localValue));
    }

    index = 0;

    for (int localBetween = this.between(inputValue.child("Equipable").value("DropCount"), 0);
        index < localBetween;
        index++) {
      itemList.add(this.equipment(connection, inputValue.child("Equipable"), inputSureDropsKey));
    }

    QuestRulesDao.Value currentValue = inputValue.child("Specific");
    List<QuestRulesDao.Value> valueList = currentValue.child("DropInfos").children();
    int isEmpty = valueList.isEmpty() ? 0 : this.between(currentValue.value("DropCount"), 0);

    for (int currentIndex = 0; currentIndex < isEmpty; currentIndex++) {
      this.addSpecific(
          connection,
          (QuestRulesDao.Value)
              valueList.get(
                  this.choose(
                      valueList.stream()
                          .map(value2 -> number(value2.value("Probability"), 0.0))
                          .toList())),
          itemList,
          sureDropsKey,
          sureDropsIndex);
    }
  }

  private void addSpecific(
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      String addSpecificKey,
      int addSpecificIndex)
      throws Exception {
    QuestRulesDao.Value currentValue = inputValue.child("DropCondition");
    List entries = currentValue.child("StageIds").strings();
    String localValue = currentValue.value("StageIds");
    if ((entries.isEmpty() || entries.contains(addSpecificKey))
        && (localValue.isBlank()
            || Arrays.asList(localValue.split("[|,]")).contains(addSpecificKey))) {
      String value2 = currentValue.value("StageLevelRange");
      if (!value2.isBlank()) {
        int[] currentRange = range(value2);
        if (addSpecificIndex < currentRange[0] || addSpecificIndex > currentRange[1]) {
          return;
        }
      }

      String value3 = inputValue.value("Id");
      if (value3.isBlank()) {
        value3 = inputValue.value("ItemId");
      }

      if (!value3.equals("DropNothing")) {
        itemList.add(
            this.enhance(
                connection,
                specific(connection, value3, this.between(inputValue.value("DropCount"), 1)),
                inputValue.value("RandomEnhanceInfoId")));
      }
    }
  }

  private MonsterLootDao.Item gold(
      Connection connection,
      QuestRulesDao.Value inputValue,
      int goldIndex,
      QuestRulesDao.Value localValue)
      throws Exception {
    long identifier;
    if (!inputValue.value("AmountRange").isBlank()) {
      identifier = (long) this.between(inputValue.value("AmountRange"), 0);
    } else {
      HashMap lookup = new HashMap();

      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT key,value FROM monster_loot_gold"); ) {
        while (rows.next()) {
          lookup.put(rows.getString(1), rows.getDouble(2));
        }
      }

      String currentValue = localValue.value("ClassType");
      String value2 = localValue.value("Rank");
      double amount =
          (required(lookup, "Basis") + required(lookup, "Increment") * (double) (goldIndex - 1))
              * required(lookup, currentValue);

      String text =
          switch (value2) {
            case "ELITE" -> "EliteRate";
            case "CHAMPION" -> "ChampionRate";
            case "NAMED" -> "NamedRate";
            case "BOSS" -> "BossRate";
            default -> null;
          };
      if (text != null) {
        amount *= required(lookup, text);
      }

      String currentGold = localValue.child("AbsoulteStatusValue").pairs().get("Gold");
      if (currentGold != null) {
        amount = number(currentGold, 0.0);
      }

      amount *= number(localValue.child("IncreaseStatusRate").pairs().get("Gold"), 1.0);
      identifier = (long) amount;
    }

    if (identifier >= 0L && identifier <= 2147483647L) {
      return new MonsterLootDao.Item("Gold", 1, identifier, "LOW", Map.of());
    } else {
      throw new IllegalArgumentException("Drop gold outside native int32");
    }
  }

  private MonsterLootDao.Item equipment(
      Connection connection, QuestRulesDao.Value inputValue, String equipmentKey) throws Exception {
    List<QuestRulesDao.Value> valueList = inputValue.child("EquipPartProbabilities").children();
    List<QuestRulesDao.Value> currentValueList = inputValue.child("GradeProbability").children();
    String text =
        ((QuestRulesDao.Value)
                valueList.get(
                    this.choose(
                        valueList.stream()
                            .map(localValue -> number(localValue.value("Probability"), 0.0))
                            .toList())))
            .value("EquipPart");
    String currentText =
        ((QuestRulesDao.Value)
                currentValueList.get(
                    this.choose(
                        currentValueList.stream()
                            .map(value2 -> number(value2.value("Probability"), 0.0))
                            .toList())))
            .value("ItemGrade");
    QuestRulesDao.Value currentValue = inputValue.child("CreateTypeProbabilities");
    boolean currentEnabled =
        this.choose(
                List.of(
                    number(currentValue.value("RandomType"), 0.0),
                    number(currentValue.value("UniqueType"), 0.0)))
            == 0;
    int[] currentRange =
        range(
            inputValue.value("LevelRange").isBlank()
                ? equipmentKey
                : inputValue.value("LevelRange"));
    ArrayList entries = new ArrayList();
    String localText =
        currentEnabled
            ? "SELECT Id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
            : "SELECT DISTINCT Id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromNpc),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY Id";

    try (PreparedStatement statement = connection.prepareStatement(localText)) {
      statement.setString(1, text);
      statement.setInt(2, currentRange[0]);
      statement.setInt(3, currentRange[1]);
      if (!currentEnabled) {
        statement.setString(4, currentText);
      }

      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    }

    if (entries.isEmpty()) {
      throw new IllegalArgumentException(
          "No DB equipment for " + text + "/" + currentText + "/" + Arrays.toString(currentRange));
    }

    String text2 = (String) entries.get(this.random.nextInt(entries.size()));
    TreeMap sortedLookup = new TreeMap();
    if (currentEnabled) {
      mergeSettlementTemplateStatuses(connection, currentText, text2, sortedLookup);
    }

    return this.enhance(
        connection,
        new MonsterLootDao.Item(text2, 1, 0L, currentText, Map.copyOf(sortedLookup)),
        inputValue.value("RandomEnhanceInfoId"));
  }

  private void mergeSettlementTemplateStatuses(
      Connection connection, String currentText, String text2, TreeMap sortedLookup)
      throws Exception {
    try (PreparedStatement findStageSettlementTemplateStatus =
        connection.prepareStatement(
            "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml' JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml' LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER) WHERE t.item_id=?")) {
      findStageSettlementTemplateStatus.setString(1, currentText);
      findStageSettlementTemplateStatus.setString(2, text2);

      try (ResultSet currentRows = findStageSettlementTemplateStatus.executeQuery()) {
        while (currentRows.next()) {
          double amount = currentRows.getDouble(3);
          if (currentRows.wasNull()) {
            throw new IllegalArgumentException("Missing template equipment factor");
          }

          sortedLookup.put(currentRows.getString(1), currentRows.getDouble(2) * amount);
        }
      }
    }
  }

  private MonsterLootDao.Item enhance(
      Connection connection, MonsterLootDao.Item inputItem, String enhanceKey) throws Exception {
    if (enhanceKey != null && !enhanceKey.isBlank() && !inputItem.id().equals("Gold")) {
      ArrayList entries = new ArrayList();
      ArrayList currentEntries = new ArrayList();

      try (PreparedStatement findRandomEnhanceInfo =
          connection.prepareStatement(
              "SELECT p.EnhanceLevel,p.Probability FROM RandomEnhanceInfo i JOIN EnhanceProbability p ON p._parent_table='RandomEnhanceInfo' AND p._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id=? ORDER BY CAST(p._ordinal AS INTEGER),p.row_id")) {
        findRandomEnhanceInfo.setString(1, enhanceKey);

        try (ResultSet rows = findRandomEnhanceInfo.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getInt(1));
            currentEntries.add(number(rows.getString(2), 0.0));
          }
        }
      }

      if (entries.isEmpty()) {
        throw new IllegalArgumentException(
            "Missing random enhancement distribution: " + enhanceKey);
      } else {
        int currentNumber = (Integer) entries.get(this.choose(currentEntries));
        if (currentNumber < 0) {
          throw new IllegalArgumentException("Negative random enhancement level");
        } else {
          return new MonsterLootDao.Item(
              inputItem.id(),
              inputItem.count(),
              inputItem.gold(),
              inputItem.grade(),
              inputItem.status(),
              currentNumber);
        }
      }
    } else {
      return inputItem;
    }
  }

  private static MonsterLootDao.Item specific(
      Connection connection, String specificKey, int specificIndex) throws Exception {
    MonsterLootDao.Item currentItem;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT Grade FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, specificKey);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown loot item: " + specificKey);
        }

        currentItem =
            new MonsterLootDao.Item(
                specificKey,
                specificIndex,
                0L,
                Objects.requireNonNullElse(rows.getString(1), ""),
                Map.of());
      }
    }

    return currentItem;
  }

  private static QuestRulesDao.Value definition(
      Connection connection,
      String definitionKey,
      String inputDefinitionKey,
      String localDefinitionKey)
      throws Exception {
    QuestRulesDao.Value currentValue;
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT definition_xml FROM "
                + definitionKey
                + " WHERE "
                + inputDefinitionKey
                + "=?")) {
      statement.setString(1, localDefinitionKey);

      try (ResultSet rows = statement.executeQuery()) {
        currentValue = rows.next() ? QuestRulesDao.parse(rows.getString(1)) : QuestRulesDao.EMPTY;
      }
    }

    return currentValue;
  }

  public static QuestRulesDao.Value npcDefinition(Connection connection, String npcDefinitionKey)
      throws Exception {
    return npcDefinition(connection, npcDefinitionKey, new LinkedHashSet<>());
  }

  private static QuestRulesDao.Value npcDefinition(
      Connection connection, String npcDefinitionKey, Set<String> members) throws Exception {
    if (!(members.add(npcDefinitionKey) && members.size() <= 32)) {
      throw new IllegalArgumentException(
          "Cyclic or excessive named NPC inheritance: " + npcDefinitionKey);
    }

    QuestRulesDao.Value currentValue =
        definition(connection, "monster_loot_npc_definition", "npc_id", npcDefinitionKey);
    if (!currentValue.empty()) {
      return currentValue;
    }

    try (PreparedStatement findNamedNpc =
        connection.prepareStatement(
            "SELECT BaseNpcId,Rank,Ignorable FROM NamedNpc WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findNamedNpc.setString(1, npcDefinitionKey);

      try (ResultSet rows = findNamedNpc.executeQuery()) {
        if (!rows.next()) {
          return QuestRulesDao.EMPTY;
        }
        return mapNamedNpcDefinition(connection, npcDefinitionKey, members, rows);
      }
    }
  }

  private static MonsterLootDao.Ground load(Connection connection, long loadId) throws Exception {
    MonsterLootDao.Ground currentGround;
    try (PreparedStatement findMonsterGroundLoot =
        connection.prepareStatement("SELECT * FROM monster_ground_loot WHERE id=?")) {
      findMonsterGroundLoot.setLong(1, loadId);

      try (ResultSet rows = findMonsterGroundLoot.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        TreeMap sortedLookup = readGroundLootStatus(connection, loadId);

        currentGround =
            new MonsterLootDao.Ground(
                loadId,
                rows.getLong("character_id"),
                rows.getString("run_id"),
                rows.getString("sector_id"),
                rows.getInt("npc_serial"),
                new MonsterLootDao.Item(
                    rows.getString("item_id"),
                    rows.getInt("quantity"),
                    rows.getLong("gold"),
                    rows.getString("grade"),
                    Map.copyOf(sortedLookup),
                    rows.getInt("enhance_level")),
                rows.getFloat("x"),
                rows.getFloat("y"),
                rows.getFloat("z"),
                rows.getInt("npc_rank"),
                rows.getString("state"));
      }
    }

    return currentGround;
  }

  private static TreeMap readGroundLootStatus(Connection connection, long loadId) throws Exception {
    TreeMap sortedLookup = new TreeMap();

    try (PreparedStatement findMonsterGroundStatus =
        connection.prepareStatement(
            "SELECT status_key,value FROM monster_ground_status WHERE loot_id=?")) {
      findMonsterGroundStatus.setLong(1, loadId);

      try (ResultSet currentRows = findMonsterGroundStatus.executeQuery()) {
        while (currentRows.next()) {
          sortedLookup.put(currentRows.getString(1), currentRows.getDouble(2));
        }
      }
    }
    return sortedLookup;
  }

  private static void identity(
      PreparedStatement statement,
      long identityId,
      String identityKey,
      String inputIdentityKey,
      int identityIndex)
      throws Exception {
    statement.setLong(1, identityId);
    statement.setString(2, identityKey);
    statement.setString(3, inputIdentityKey);
    statement.setInt(4, identityIndex);
  }

  private int choose(List<Double> entries) {
    double amount = 0.0;

    for (double currentAmount : entries) {
      if (!Double.isFinite(currentAmount) || currentAmount < 0.0) {
        throw new IllegalArgumentException("Invalid DB drop probability");
      }

      amount += currentAmount;
    }

    if (!(amount > 0.0) || !Double.isFinite(amount)) {
      throw new IllegalArgumentException("Invalid drop distribution total");
    }
    double remaining = this.random.nextDouble() * amount;
    int lastPositive = -1;
    for (int i = 0; i < entries.size(); i++) {
      double weight = entries.get(i);
      if (weight == 0.0) {
        continue;
      }

      lastPositive = i;
      remaining -= weight;
      if (remaining < 0.0) {
        return i;
      }
    }
    return lastPositive; // Subnormal multiplication or addition rounding: never select a
    // zero-weight tail.
  }

  private int drawCount(double amount) {
    if (Double.isFinite(amount) && !(amount < 0.0) && !(amount > 1024.0)) {
      return (int) amount + (this.random.nextDouble() < amount - Math.floor(amount) ? 1 : 0);
    } else {
      throw new IllegalArgumentException("Invalid loot count");
    }
  }

  private int between(String betweenKey, int betweenIndex) {
    if (betweenKey != null && !betweenKey.isBlank()) {
      int[] currentRange = range(betweenKey);
      return this.random.nextInt(currentRange[0], currentRange[1] + 1);
    } else {
      return betweenIndex;
    }
  }

  private static int[] range(String rangeKey) {
    if (rangeKey != null && !rangeKey.isBlank()) {
      String[] parts = rangeKey.replace("(", "").replace(")", "").split(",", -1);
      if (parts.length < 1 || parts.length > 2) {
        throw new IllegalArgumentException("Invalid loot range");
      }

      double low = number(parts[0], Double.NaN);
      double high = parts.length == 1 ? low : number(parts[1], Double.NaN);
      if (!Double.isFinite(low)
          || !Double.isFinite(high)
          || low < 0
          || high < low
          || high > 1000000) {
        throw new IllegalArgumentException("Invalid loot bounds");
      }
      return new int[] {(int) low, (int) high};
    } else {
      throw new IllegalArgumentException("Missing loot level/count range");
    }
  }

  private static double number(String numberKey, double amount) {
    return numberKey != null && !numberKey.isBlank()
        ? Double.parseDouble(numberKey.trim().replaceAll("[fFdD]$", ""))
        : amount;
  }

  private static double required(Map<String, Double> lookup, String requiredKey) {
    Double doubleValue = (Double) lookup.get(requiredKey);
    if (doubleValue == null) {
      throw new IllegalArgumentException("Missing NPC Gold scalar: " + requiredKey);
    } else {
      return doubleValue;
    }
  }

  private static long gold(Connection connection, long goldId) throws Exception {
    long identifier;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, goldId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing loot owner");
        }

        identifier = rows.getLong(1);
      }
    }

    return identifier;
  }

  public static record Claim(
      int result,
      boolean replay,
      MonsterLootDao.Ground ground,
      List<FeatureDb.InventoryChange> changes,
      long beforeGold,
      long afterGold,
      java.util.Set<String> changedQuests) {
    Claim(int result, boolean replay, Ground ground, List<FeatureDb.InventoryChange> changes,
        long beforeGold, long afterGold) {
      this(result, replay, ground, changes, beforeGold, afterGold, java.util.Set.of());
    }
  }

  public static record Ground(
      long id,
      long character,
      String run,
      String sector,
      int npcSerial,
      MonsterLootDao.Item item,
      float x,
      float y,
      float z,
      int rank,
      String state) {
    public int serial() {
      if (this.id > 0L && this.id <= 536870911L) {
        return 1610612736 + (int) this.id;
      } else {
        throw new IllegalStateException("Ground-loot serial space exhausted");
      }
    }
  }

  public static record Item(
      String id, int count, long gold, String grade, Map<String, Double> status, int enhanceLevel) {
    public Item(
        String text,
        int inputNumber,
        long identifier,
        String inputText,
        Map<String, Double> lookup) {
      this(text, inputNumber, identifier, inputText, lookup, 0);
    }
  }

  private MonsterLootDao.Claim settleGroundClaim(
      Connection connection,
      Statement statement,
      long claimId,
      String claimKey,
      String inputClaimKey,
      int claimIndex)
      throws Exception {
    MonsterLootDao.Ground currentGround = load(connection, (long) (claimIndex - 1610612736));
    long currentGold = gold(connection, claimId);
    if (currentGround != null
        && currentGround.character() == claimId
        && currentGround.run().equals(claimKey)
        && currentGround.sector().equals(inputClaimKey)) {
      if (currentGround.state().equals("PICKED")) {
        statement.execute("COMMIT");
        return new MonsterLootDao.Claim(
            0, true, currentGround, List.of(), currentGold, currentGold);
      }

      if (!currentGround.state().equals("GROUND")) {
        statement.execute("COMMIT");
        return new MonsterLootDao.Claim(
            2, false, currentGround, List.of(), currentGold, currentGold);
      }

      long identifier = currentGold;
      List entries;
      if (currentGround.item().id().equals("Gold")) {
        entries = List.of();
        identifier = Math.addExact(currentGold, currentGround.item().gold());

        try (PreparedStatement updateGameCharacter =
            connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
          updateGameCharacter.setLong(1, identifier);
          updateGameCharacter.setLong(2, claimId);
          if (updateGameCharacter.executeUpdate() != 1) {
            throw new IllegalArgumentException("Missing pickup owner");
          }
        }
      } else {
        try {
          entries =
              RewardInventory.give(
                  connection, claimId, currentGround.item().id(), currentGround.item().count());
        } catch (RewardInventory.Full full) {
          statement.execute("ROLLBACK");
          return new MonsterLootDao.Claim(
              3, false, currentGround, List.of(), currentGold, currentGold);
        }

        applyGroundItemMetadata(connection, claimId, currentGround, entries);
      }

      markGroundItemPicked(connection, currentGround, entries);

      java.util.Set<String> changedQuests = java.util.Set.of();
      if (!entries.isEmpty()) {
        changedQuests = QuestRuntimeDao.refreshInventoryItem(connection, claimId, currentGround.item().id());
      }

      statement.execute("COMMIT");
      return new MonsterLootDao.Claim(
          0, false, currentGround, List.copyOf(entries), currentGold, identifier, changedQuests);
    }

    statement.execute("COMMIT");
    return new MonsterLootDao.Claim(2, false, null, List.of(), currentGold, currentGold);
  }

  private static void applyGroundItemMetadata(
      Connection connection, long claimId, MonsterLootDao.Ground currentGround, List entries)
      throws Exception {
    for (FeatureDb.InventoryChange inventoryChange :
        (java.lang.Iterable<FeatureDb.InventoryChange>) (java.lang.Iterable<?>) (entries)) {
      if (!currentGround.item().grade().isBlank()) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET grade=?,enhance_level=? WHERE character_id=? AND id=?")) {
          updateCharacterInventory.setString(1, currentGround.item().grade());
          updateCharacterInventory.setInt(2, currentGround.item().enhanceLevel());
          updateCharacterInventory.setLong(3, claimId);
          updateCharacterInventory.setLong(4, inventoryChange.item().id());
          updateCharacterInventory.executeUpdate();
        }
      }

      for (Entry entry : currentGround.item().status().entrySet()) {
        try (PreparedStatement insertEquipmentInstanceStatus =
            connection.prepareStatement(
                ("INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,statu"
                    + "s_key,value,source) VALUES(?,'STATUS',?,?,'monster-loot')"))) {
          insertEquipmentInstanceStatus.setLong(1, inventoryChange.item().id());
          insertEquipmentInstanceStatus.setString(2, (String) entry.getKey());
          insertEquipmentInstanceStatus.setDouble(3, (Double) entry.getValue());
          insertEquipmentInstanceStatus.executeUpdate();
        }
      }
    }
  }

  private static void markGroundItemPicked(
      Connection connection, MonsterLootDao.Ground currentGround, List entries) throws Exception {
    try (PreparedStatement updateMonsterGroundLoot =
        connection.prepareStatement(
            "UPDATE monster_ground_loot SET state='PICKED',inventory_id=? WHERE id=? AND state='GROUND'")) {
      if (entries.isEmpty()) {
        updateMonsterGroundLoot.setNull(1, 4);
      } else {
        updateMonsterGroundLoot.setLong(
            1, ((FeatureDb.InventoryChange) entries.getFirst()).item().id());
      }

      updateMonsterGroundLoot.setLong(2, currentGround.id());
      if (updateMonsterGroundLoot.executeUpdate() != 1) {
        throw new IllegalStateException("Concurrent ground transfer");
      }
    }
  }

  private static LootStageContext readLootStage(
      Connection connection, QuestRulesDao.Value currentValue, String inputDeathKey)
      throws Exception {
    int currentNumber = (int) currentValue.number("Level", 0L);

    String text;
    String currentText;
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT Level,ItemDropRule_Id,ItemDropRule_EquipableItemLevelRange FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, inputDeathKey);

      try (ResultSet currentRows = findStageInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Missing drop stage");
        }

        if (currentNumber <= 0) {
          currentNumber =
              Math.max(1, currentRows.getInt(1) + (int) currentValue.number("DeltaLevel", 0L));
        }

        text = currentRows.getString(2);
        currentText = currentRows.getString(3);
      }
    }

    return new LootStageContext(currentNumber, text, currentText);
  }

  private static int readNativeLootRank(Connection connection, String localValue) throws Exception {
    int localNumber;
    try (PreparedStatement findMonsterLootRank =
        connection.prepareStatement("SELECT wire_rank FROM monster_loot_rank WHERE rank=?")) {
      findMonsterLootRank.setString(1, localValue);

      try (ResultSet localRows = findMonsterLootRank.executeQuery()) {
        if (!localRows.next()) {
          throw new IllegalArgumentException("Missing native NPC rank");
        }

        localNumber = localRows.getInt(1);
      }
    }

    return localNumber;
  }

  private void appendNativeLoot(
      Connection connection,
      List<MonsterLootDao.Item> currentEntries,
      QuestRulesDao.Value currentValue,
      String deathKey3,
      String inputDeathKey,
      String localDeathKey,
      int currentNumber,
      String text,
      String currentText,
      String localValue)
      throws Exception {
    QuestRulesDao.Value value2 = definition(connection, "monster_loot_npc", "npc_id", deathKey3);
    if (value2.empty()) {
      value2 = currentValue;
    }

    QuestRulesDao.Value value3 = npcItemPolicy(value2, localDeathKey);

    if (value3.value("DropByType").equals("BY_NPC_ITEM_LIST")) {
      this.npcList(connection, value3, currentEntries, currentNumber, currentValue);
      this.categoryDrops(
          connection,
          value2.child("CategoryDropInfoIds").strings(),
          currentEntries,
          inputDeathKey,
          currentNumber,
          currentValue);
    } else {
      if (!value3.value("DropByType").isBlank()) {
        throw new UnsupportedOperationException(
            "Unverified NPC drop policy: " + value3.value("DropByType"));
      }

      QuestRulesDao.Value value5 =
          readConfiguredDropRule(connection, text, localDeathKey, localValue);
      this.randomDrops(
          connection,
          value5.child("RandomDropInfo"),
          currentEntries,
          inputDeathKey,
          currentNumber,
          currentText,
          currentValue);
      this.sureDrops(
          connection,
          value5.child("SurelyDropInfo"),
          currentEntries,
          inputDeathKey,
          currentNumber,
          currentText,
          currentValue);
      LinkedHashSet members = new LinkedHashSet<>(value5.child("CategoryDropInfoIds").strings());
      members.addAll(value2.child("CategoryDropInfoIds").strings());
      this.categoryDrops(
          connection, members, currentEntries, inputDeathKey, currentNumber, currentValue);
    }
  }

  static QuestRulesDao.Value npcItemPolicy(QuestRulesDao.Value source, String difficulty) {
    QuestRulesDao.Value selected = source.child("ItemDropInfo");
    for (QuestRulesDao.Value variant : source.child("ItemDropInfoByStageDifficulty").children()) {
      if (Arrays.asList(variant.value("DifficultyRange").split("[|, ]+")).contains(difficulty)) {
        selected = variant;
      }
    }
    return selected;
  }

  static boolean hasDirectNpcItem(QuestRulesDao.Value policy, String item) {
    return policy.value("DropByType").equals("BY_NPC_ITEM_LIST")
        && number(policy.value("ItemDropCount"), 1.0) > 0.0
        && policy.child("Items").children().stream().anyMatch(row -> item.equals(row.value("Id"))
            && number(row.value("Probability"), 0.0) > 0.0);
  }

  private static QuestRulesDao.Value readConfiguredDropRule(
      Connection connection, String text, String localDeathKey, String localValue)
      throws Exception {
    QuestRulesDao.Value value5;
    try (PreparedStatement findMonsterLootRule =
        connection.prepareStatement(
            "SELECT definition_xml FROM monster_loot_rule WHERE rule_id=? AND difficulty=? AND rank=?")) {
      findMonsterLootRule.setString(1, text);
      findMonsterLootRule.setString(2, localDeathKey);
      findMonsterLootRule.setString(3, localValue);

      try (ResultSet rows2 = findMonsterLootRule.executeQuery()) {
        if (!rows2.next()) {
          throw new IllegalArgumentException(
              "Missing enabled CN loot rule: " + text + "/" + localDeathKey + "/" + localValue);
        }

        value5 = QuestRulesDao.parse(rows2.getString(1));
      }
    }

    return value5;
  }

  private static List<MonsterLootDao.Ground> persistGroundDrops(
      Connection connection,
      long deathId,
      String deathKey,
      String deathKey2,
      int deathIndex,
      float amount,
      float inputAmount,
      float localAmount,
      int localNumber,
      List<MonsterLootDao.Item> currentEntries)
      throws Exception {
    ArrayList localEntries = new ArrayList();
    int number2 = 0;

    for (MonsterLootDao.Item currentItem :
        (java.lang.Iterable<MonsterLootDao.Item>) (java.lang.Iterable<?>) (currentEntries)) {
      if (currentItem.count() > 0
          && (!currentItem.id().equals("Gold") || currentItem.gold() > 0L)) {
        long identifier =
            insertGroundItem(
                connection,
                deathId,
                deathKey,
                deathKey2,
                deathIndex,
                number2++,
                amount,
                inputAmount,
                localAmount,
                localNumber,
                currentItem);
        persistGroundItemStatuses(connection, identifier, currentItem);

        MonsterLootDao.Ground currentGround =
            new MonsterLootDao.Ground(
                identifier,
                deathId,
                deathKey,
                deathKey2,
                deathIndex,
                currentItem,
                amount,
                inputAmount,
                localAmount,
                localNumber,
                "GROUND");
        currentGround.serial();
        localEntries.add(currentGround);
      }
    }

    return localEntries;
  }

  private static void persistGroundItemStatuses(
      Connection connection, long identifier, MonsterLootDao.Item currentItem) throws Exception {
    for (Entry entry : currentItem.status().entrySet()) {
      try (PreparedStatement insertMonsterGroundStatus =
          connection.prepareStatement("INSERT INTO monster_ground_status VALUES(?,?,?)")) {
        insertMonsterGroundStatus.setLong(1, identifier);
        insertMonsterGroundStatus.setString(2, (String) entry.getKey());
        insertMonsterGroundStatus.setDouble(3, (Double) entry.getValue());
        insertMonsterGroundStatus.executeUpdate();
      }
    }
  }

  private static long insertGroundItem(
      Connection connection,
      long deathId,
      String deathKey,
      String deathKey2,
      int deathIndex,
      int number2,
      float amount,
      float inputAmount,
      float localAmount,
      int localNumber,
      MonsterLootDao.Item currentItem)
      throws Exception {
    long identifier;
    try (PreparedStatement insertMonsterGroundLoot =
        connection.prepareStatement(
            "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level) VALUES(?,?,?,?,?,?,?,?,?,'',?,?,?,?,?)",
            1)) {
      identity(insertMonsterGroundLoot, deathId, deathKey, deathKey2, deathIndex);
      insertMonsterGroundLoot.setInt(5, number2);
      insertMonsterGroundLoot.setString(6, currentItem.id());
      insertMonsterGroundLoot.setInt(7, currentItem.count());
      insertMonsterGroundLoot.setLong(8, currentItem.gold());
      insertMonsterGroundLoot.setString(9, currentItem.grade());
      insertMonsterGroundLoot.setFloat(10, amount);
      insertMonsterGroundLoot.setFloat(11, inputAmount);
      insertMonsterGroundLoot.setFloat(12, localAmount);
      insertMonsterGroundLoot.setInt(13, localNumber);
      insertMonsterGroundLoot.setInt(14, currentItem.enhanceLevel());
      insertMonsterGroundLoot.executeUpdate();

      try (ResultSet rows3 = insertMonsterGroundLoot.getGeneratedKeys()) {
        if (!rows3.next()) {
          throw new IllegalStateException("Missing loot identity");
        }

        identifier = rows3.getLong(1);
      }
    }

    return identifier;
  }

  private record LootStageContext(int level, String ruleId, String levelRange) {}

  private static boolean commitLootReplay(
      Connection connection,
      Statement statement,
      long deathId,
      String deathKey,
      String deathKey2,
      int deathIndex)
      throws Exception {
    try (PreparedStatement findMonsterLootDeath =
        connection.prepareStatement(
            "SELECT 1 FROM monster_loot_death WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?")) {
      identity(findMonsterLootDeath, deathId, deathKey, deathKey2, deathIndex);

      try (ResultSet rows = findMonsterLootDeath.executeQuery()) {
        if (rows.next()) {
          statement.execute("COMMIT");
          return true;
        }
      }
    }
    return false;
  }

  private static QuestRulesDao.Value mapNamedNpcDefinition(
      Connection connection, String npcDefinitionKey, Set<String> members, ResultSet rows)
      throws Exception {
    String text = rows.getString(1);
    if (text != null && !text.isBlank()) {
      QuestRulesDao.Value localValue = npcDefinition(connection, text, members);
      if (localValue.empty()) {
        throw new IllegalArgumentException("Missing named NPC base definition: " + text);
      } else {
        LinkedHashMap orderedLookup = new LinkedHashMap();
        localValue
            .children()
            .forEach(inputValue -> orderedLookup.put(inputValue.name(), inputValue));
        orderedLookup.put(
            "Id", new QuestRulesDao.Value("Id", "wstring", npcDefinitionKey, List.of()));

        for (int index = 2; index <= 3; index++) {
          String currentText = rows.getString(index);
          String localText = index == 2 ? "Rank" : "Ignorable";
          if (currentText != null && !currentText.isBlank()) {
            orderedLookup.put(
                localText,
                new QuestRulesDao.Value(
                    localText, index == 2 ? "Rank" : "bool", currentText, List.of()));
          }
        }

        return new QuestRulesDao.Value(
            localValue.name(),
            localValue.type(),
            localValue.text(),
            List.copyOf(orderedLookup.values()));
      }
    } else {
      throw new IllegalArgumentException("Missing named NPC base reference: " + npcDefinitionKey);
    }
  }

  private PreparedMonsterLoot prepareMonsterLoot(
      Connection connection,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      String deathKey2,
      int deathIndex,
      String deathKey3)
      throws Exception {
    QuestRulesDao.Value currentValue = npcDefinition(connection, deathKey3, new LinkedHashSet<>());
    if (currentValue.empty()) {
      throw new IllegalArgumentException("Missing NPC drop definition: " + deathKey3);
    }

    ArrayList currentEntries = new ArrayList();
    String localValue = currentValue.value("Rank");
    if (localValue.isBlank()) {
      localValue = "NORMAL";
    }

    LootStageContext lootStage = readLootStage(connection, currentValue, inputDeathKey);
    int currentNumber = lootStage.level();
    String text = lootStage.ruleId();
    String currentText = lootStage.levelRange();

    int localNumber = readNativeLootRank(connection, localValue);
    if (!currentValue.value("DropItemWhenDie").equalsIgnoreCase("false")) {
      appendNativeLoot(
          connection,
          currentEntries,
          currentValue,
          deathKey3,
          inputDeathKey,
          localDeathKey,
          currentNumber,
          text,
          currentText,
          localValue);
    }

    if (db.solo().enabled() && !currentValue.value("DropItemWhenDie").equalsIgnoreCase("false")) {
      tuneGround(connection, deathId, currentNumber, localValue, localDeathKey, currentEntries);
    }

    QuestRuntimeDao.appendCollectibles(
        connection,
        deathId,
        deathKey,
        deathKey2,
        inputDeathKey,
        localDeathKey,
        deathKey3,
        localValue,
        currentEntries,
        random);

    try (PreparedStatement insertMonsterLootDeath =
        connection.prepareStatement("INSERT INTO monster_loot_death VALUES(?,?,?,?,?)")) {
      identity(insertMonsterLootDeath, deathId, deathKey, deathKey2, deathIndex);
      insertMonsterLootDeath.setString(5, deathKey3);
      insertMonsterLootDeath.executeUpdate();
    }

    return new PreparedMonsterLoot(localNumber, currentEntries);
  }

  private record PreparedMonsterLoot(int nativeRank, ArrayList items) {}
}
