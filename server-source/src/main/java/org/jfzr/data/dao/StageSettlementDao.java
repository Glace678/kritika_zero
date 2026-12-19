/*
 * 【模块职责】准备并查询副本结算、回执以及奖励卡领取。
 * 【上游入口与下游输出】StageSettlementSync 和 TowerSettlement 传角色与 run/卡号，输出 Run、Claim 或回执字节。
 * 【线程模型与不变量】写路径使用 BEGIN IMMEDIATE，持久键绑定角色和运行，异关复用不允许。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试同一运行重放和越界卡号；回执存在不等于新的战斗胜利。
 */
package org.jfzr.data.dao;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.TreeMap;
import java.util.random.RandomGenerator;
import org.jfzr.balance.StageLedger;
import org.jfzr.economy.zenith.StageGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageSettlementDao {
  private static final Logger log = LoggerFactory.getLogger(StageSettlementDao.class);
  private final Database db;
  private final org.jfzr.balance.SoloLootPolicy soloLoot = new org.jfzr.balance.SoloLootPolicy();
  private final RandomGenerator random;

  public StageSettlementDao(Database inputDb) {
    this(inputDb, new SecureRandom());
  }

  public StageSettlementDao(Database inputDb, RandomGenerator inputRandom) {
    this.db = inputDb;
    this.random = inputRandom;
  }

  public String defaultRank() {
    try {
      String text;
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT value FROM stage_settlement_policy WHERE key='default_clear_rank'"); ) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing default clear rank policy");
        }

        text = rows.getString(1);
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException("Read clear rank policy failed", failure);
    }
  }

  public org.jfzr.balance.RunMetrics.Snapshot findPerformance(
      long findPerformanceId, String findPerformanceKey) {
    if (!this.db.solo().enabled() || findPerformanceKey == null || findPerformanceKey.isBlank()) {
      return null;
    }
    try (Connection connection = this.db.open();
        PreparedStatement findSoloRunPerformance =
            connection.prepareStatement(
                "SELECT kills,hits,deaths,score,tier FROM solo_run_performance WHERE character_id=? AND run_id=?"); ) {
      findSoloRunPerformance.setLong(1, findPerformanceId);
      findSoloRunPerformance.setString(2, findPerformanceKey);
      try (ResultSet rows = findSoloRunPerformance.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String text = rows.getString(5);
        return new org.jfzr.balance.RunMetrics.Snapshot(
            rows.getLong(1),
            rows.getLong(2),
            rows.getLong(3),
            rows.getLong(4),
            text,
            "SSS".equals(text) ? "SS" : text);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read persisted run performance failed", failure);
    }
  }

  public StageSettlementDao.Run prepare(
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex) {
    return prepare(
        prepareId, prepareKey, inputPrepareKey, localPrepareKey, prepareKey2, prepareIndex, null);
  }

  public StageSettlementDao.Run prepare(
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex,
      org.jfzr.balance.RunMetrics.Snapshot stats) {
    if (!(prepareKey != null && !prepareKey.isBlank() && prepareIndex >= 1 && prepareIndex <= 16)) {
      throw new IllegalArgumentException("Invalid settlement run/card identity");
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        StageSettlementDao.Run currentRun = load(connection, prepareId, prepareKey);
        if (currentRun == null) {
          prepareNewSettlement(
              connection,
              prepareId,
              prepareKey,
              inputPrepareKey,
              localPrepareKey,
              prepareKey2,
              prepareIndex,
              stats);
          StageSettlementDao.Run localRun = load(connection, prepareId, prepareKey);
          statement.execute("COMMIT");
          return localRun;

        } else if (!currentRun.stageId().equals(inputPrepareKey)
            || !currentRun.difficulty().equals(localPrepareKey)
            || !currentRun.rank().equals(prepareKey2)
            || currentRun.cards().size() != prepareIndex) {
          throw new IllegalArgumentException("Dungeon run identity reused for another settlement");
        } else {
          statement.execute("COMMIT");
          return currentRun;
        }
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Prepare stage settlement failed", currentFailure);
    }
  }

  public StageSettlementDao.Run find(long findId, String findKey) {
    try {
      StageSettlementDao.Run currentRun;
      try (Connection connection = this.db.open()) {
        currentRun = load(connection, findId, findKey);
      }

      return currentRun;
    } catch (Exception failure) {
      throw new IllegalStateException("Read stage settlement failed", failure);
    }
  }

  public byte[] receipt(long receiptId, String receiptKey, int receiptIndex) {
    try {
      byte[] payload;
      try (Connection connection = this.db.open();
          PreparedStatement findStageSettlementReceipt =
              connection.prepareStatement(
                  "SELECT body FROM stage_settlement_receipt WHERE character_id=? AND run_id=? AND card_index=?"); ) {
        findStageSettlementReceipt.setLong(1, receiptId);
        findStageSettlementReceipt.setString(2, receiptKey);
        findStageSettlementReceipt.setInt(3, receiptIndex);

        try (ResultSet rows = findStageSettlementReceipt.executeQuery()) {
          payload = rows.next() ? rows.getBytes(1) : null;
        }
      }

      return payload;
    } catch (Exception failure) {
      throw new IllegalStateException("Read settlement receipt failed", failure);
    }
  }

  public byte[] saveReceipt(
      long saveReceiptId, String saveReceiptKey, int saveReceiptIndex, byte[] payload) {
    try (Connection connection = this.db.open();
        PreparedStatement insertStageSettlementReceipt =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO stage_settlement_receipt(character_id,run_id,card_index,body) SELECT character_id,run_id,chosen_index,? FROM stage_settlement_run WHERE character_id=? AND run_id=? AND chosen_index=?"); ) {
      insertStageSettlementReceipt.setBytes(1, payload);
      insertStageSettlementReceipt.setLong(2, saveReceiptId);
      insertStageSettlementReceipt.setString(3, saveReceiptKey);
      insertStageSettlementReceipt.setInt(4, saveReceiptIndex);
      insertStageSettlementReceipt.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("Persist settlement receipt failed", failure);
    }

    byte[] currentReceipt = this.receipt(saveReceiptId, saveReceiptKey, saveReceiptIndex);
    if (currentReceipt == null) {
      throw new IllegalStateException("Receipt has no committed selection");
    } else {
      return currentReceipt;
    }
  }

  public StageSettlementDao.Claim claim(long claimId, String claimKey, int claimIndex) {
    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        return settleCardClaim(connection, statement, claimId, claimKey, claimIndex);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

    } catch (Exception currentFailure) {
      throw new IllegalStateException("Claim stage settlement failed", currentFailure);
    }
  }

  private StageSettlementDao.Reward sample(
      Connection connection,
      QuestRulesDao.Value inputValue,
      String sampleKey,
      int sampleIndex,
      String inputSampleKey,
      String localSampleKey,
      int inputSampleIndex,
      long character)
      throws Exception {
    if (!inputValue.child("CategoryDropInfoIds").strings().isEmpty()) {
      throw new UnsupportedOperationException(
          "CategoryDropInfo clear rewards require a verified category adapter for " + sampleKey);
    }

    QuestRulesDao.Value currentValue = inputValue.child("RandomDropInfo");
    double currentNumber = number(currentValue.value("DropCount"), 0.0);
    if (currentNumber == 0.0) {
      return new StageSettlementDao.Reward(
          "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
    }

    double localNumber = number(currentValue.value("DropNothingProbability"), 0.0);
    double number2 = number(currentValue.child("Gold").value("Probability"), 0.0);
    double number3 = number(currentValue.child("Equipable").value("Probability"), 0.0);
    List entries = currentValue.child("DropInfos").children();
    ArrayList currentEntries = new ArrayList<>(List.of(localNumber, number2, number3));

    for (QuestRulesDao.Value localValue :
        (java.lang.Iterable<QuestRulesDao.Value>) (java.lang.Iterable<?>) (entries)) {
      currentEntries.add(number(localValue.value("Probability"), 0.0));
    }

    int currentChoose = this.choose(currentEntries);
    if (currentChoose == 0) {
      return new StageSettlementDao.Reward(
          "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
    }
    if (currentChoose == 1) {
      return sampleSettlementGold(
          connection, currentValue, sampleIndex, inputSampleKey, inputSampleIndex);
    }
    if (currentChoose > 2) {
      return sampleSpecificSettlementReward(
          connection, entries, currentChoose, sampleKey, sampleIndex, inputSampleIndex);
    }
    return sampleSettlementEquipment(
        connection, currentValue, localSampleKey, inputSampleIndex, character);
  }

  private StageSettlementDao.Reward specific(
      Connection connection, String specificKey, int specificIndex, int inputSpecificIndex)
      throws Exception {
    StageSettlementDao.Reward currentReward;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT row_id,Grade,ItemLevel FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, specificKey);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown specific stage reward" + specificKey);
        }

        currentReward =
            new StageSettlementDao.Reward(
                "ITEM",
                specificKey,
                specificIndex,
                0L,
                Objects.requireNonNullElse(rows.getString(2), ""),
                rows.getInt(3),
                rows.getLong(1),
                inputSpecificIndex,
                null,
                Map.of());
      }
    }

    return currentReward;
  }

  private static QuestRulesDao.Value rule(
      Connection connection, String ruleKey, String inputRuleKey, String localRuleKey)
      throws Exception {
    QuestRulesDao.Value currentValue =
        optionalRule(connection, ruleKey, inputRuleKey, localRuleKey);
    if (currentValue == null) {
      throw new IllegalArgumentException(
          "No canonical stage clear reward rule for "
              + ruleKey
              + "/"
              + inputRuleKey
              + "/"
              + localRuleKey);
    } else {
      return currentValue;
    }
  }

  private static QuestRulesDao.Value optionalRule(
      Connection connection,
      String optionalRuleKey,
      String inputOptionalRuleKey,
      String localOptionalRuleKey)
      throws Exception {
    QuestRulesDao.Value currentValue;
    try (PreparedStatement findStageSettlementRule =
        connection.prepareStatement(
            "SELECT definition_xml FROM stage_settlement_rule WHERE rule_id=? AND difficulty=? AND clear_rank=?")) {
      findStageSettlementRule.setString(1, optionalRuleKey);
      findStageSettlementRule.setString(2, inputOptionalRuleKey);
      findStageSettlementRule.setString(3, localOptionalRuleKey);

      try (ResultSet rows = findStageSettlementRule.executeQuery()) {
        currentValue = rows.next() ? QuestRulesDao.parse(rows.getString(1)) : null;
      }
    }

    return currentValue;
  }

  private org.jfzr.balance.SoloBalance.Bonus creditSolo(
      Connection connection, long character, String run, Run stage) throws Exception {
    org.jfzr.balance.SoloProgressionPolicy.clear(
        connection, character, run, stage.stageId(), stage.stageLevel());
    String tier = stage.rank();
    try (var findSoloRunPerformance =
        connection.prepareStatement(
            "SELECT tier FROM solo_run_performance WHERE character_id=? AND run_id=?")) {
      findSoloRunPerformance.setLong(1, character);
      findSoloRunPerformance.setString(2, run);
      try (var rows = findSoloRunPerformance.executeQuery()) {
        if (rows.next()) {
          tier = rows.getString(1);
        }
      }
    }
    boolean first;
    try (var findSoloClearIncome =
        connection.prepareStatement(
            "SELECT 1 FROM solo_clear_income WHERE character_id=? AND stage_id=? LIMIT 1")) {
      findSoloClearIncome.setLong(1, character);
      findSoloClearIncome.setString(2, stage.stageId());
      try (var currentRows = findSoloClearIncome.executeQuery()) {
        first = !currentRows.next();
      }
    }
    var bonus = db.solo().bonus(tier, stage.stageLevel(), first);
    try (var insertSoloClearIncome =
        connection.prepareStatement(
            "INSERT INTO solo_clear_income(character_id,run_id,stage_id,tier,first_clear,gold,cash,bound) VALUES(?,?,?,?,?,?,?,?)")) {
      insertSoloClearIncome.setLong(1, character);
      insertSoloClearIncome.setString(2, run);
      insertSoloClearIncome.setString(3, stage.stageId());
      insertSoloClearIncome.setString(4, tier);
      insertSoloClearIncome.setInt(5, first ? 1 : 0);
      insertSoloClearIncome.setInt(6, bonus.gold());
      insertSoloClearIncome.setInt(7, bonus.cash());
      insertSoloClearIncome.setInt(8, bonus.bound());
      insertSoloClearIncome.executeUpdate();
    }
    try (var updateAccount =
        connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point+?,bound_cash_point=bound_cash_point+? WHERE id=(SELECT account_id FROM game_character WHERE id=?) AND cash_point<=2147483647-? AND bound_cash_point<=2147483647-?")) {
      updateAccount.setInt(1, bonus.cash());
      updateAccount.setInt(2, bonus.bound());
      updateAccount.setLong(3, character);
      updateAccount.setInt(4, bonus.cash());
      updateAccount.setInt(5, bonus.bound());
      if (updateAccount.executeUpdate() != 1) {
        throw new IllegalStateException(
            "No settlement wallet owner or native balance range exceeded");
      }
    }
    return bonus;
  }

  private static String policy(Connection connection, String policyKey) throws Exception {
    String text;
    try (PreparedStatement findStageSettlementPolicy =
        connection.prepareStatement("SELECT value FROM stage_settlement_policy WHERE key=?")) {
      findStageSettlementPolicy.setString(1, policyKey);

      try (ResultSet rows = findStageSettlementPolicy.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing settlement policy: " + policyKey);
        }

        text = rows.getString(1);
      }
    }

    return text;
  }

  private boolean member(Connection connection, long memberId) throws Exception {
    boolean enabled;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT v.membership_expire,ch.account_id FROM game_character ch LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?")) {
      findGameCharacter.setLong(1, memberId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown settlement owner");
        }

        LocalDateTime localDateTime =
            FeaturePackets.parseExpire(
                org.jfzr.balance.SoloQuality.effectiveMembership(
                    connection, this.db.solo(), rows.getLong(2), rows.getString(1)));
        enabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
      }
    }

    return enabled;
  }

  private void save(
      Connection connection,
      long saveId,
      String saveKey,
      int saveIndex,
      int inputSaveIndex,
      StageSettlementDao.Reward inputReward)
      throws Exception {
    try (PreparedStatement insertStageSettlementReward =
        connection.prepareStatement(
            "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
      insertStageSettlementReward.setLong(1, saveId);
      insertStageSettlementReward.setString(2, saveKey);
      insertStageSettlementReward.setInt(3, saveIndex);
      insertStageSettlementReward.setInt(4, inputSaveIndex);
      insertStageSettlementReward.setInt(5, inputReward.rewardType());
      insertStageSettlementReward.setString(6, inputReward.kind());
      insertStageSettlementReward.setString(7, inputReward.itemId());
      insertStageSettlementReward.setLong(8, inputReward.itemRowId());
      insertStageSettlementReward.setInt(9, inputReward.count());
      insertStageSettlementReward.setLong(10, inputReward.gold());
      insertStageSettlementReward.setString(11, inputReward.grade());
      insertStageSettlementReward.setInt(12, inputReward.itemLevel());
      insertStageSettlementReward.executeUpdate();
    }

    for (Entry entry : inputReward.statuses().entrySet()) {
      try (PreparedStatement insertStageSettlementRewardStatus =
          connection.prepareStatement(
              "INSERT INTO stage_settlement_reward_status VALUES(?,?,?,?,?,?)")) {
        insertStageSettlementRewardStatus.setLong(1, saveId);
        insertStageSettlementRewardStatus.setString(2, saveKey);
        insertStageSettlementRewardStatus.setInt(3, saveIndex);
        insertStageSettlementRewardStatus.setInt(4, inputSaveIndex);
        insertStageSettlementRewardStatus.setString(5, (String) entry.getKey());
        insertStageSettlementRewardStatus.setDouble(6, (Double) entry.getValue());
        insertStageSettlementRewardStatus.executeUpdate();
      }
    }
  }

  private static StageSettlementDao.Run load(Connection connection, long loadId, String loadKey)
      throws Exception {
    StageSettlementDao.Run currentRun;
    try (PreparedStatement findStageSettlementRun =
        connection.prepareStatement(
            "SELECT * FROM stage_settlement_run WHERE character_id=? AND run_id=?")) {
      findStageSettlementRun.setLong(1, loadId);
      findStageSettlementRun.setString(2, loadKey);

      try (ResultSet rows = findStageSettlementRun.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        ArrayList entries = readPersistedSettlementCards(rows, connection, loadId, loadKey);

        Integer currentChosenIndex =
            rows.getObject("chosen_index") instanceof Number localNumber
                ? localNumber.intValue()
                : null;
        currentRun =
            new StageSettlementDao.Run(
                loadId,
                loadKey,
                rows.getString("stage_id"),
                rows.getString("difficulty"),
                rows.getString("clear_rank"),
                rows.getString("rule_id"),
                rows.getInt("stage_level"),
                rows.getInt("vip_active") != 0,
                rows.getInt("reward_count"),
                List.copyOf(entries),
                currentChosenIndex);
      }
    }

    return currentRun;
  }

  private static ArrayList readPersistedSettlementCards(
      ResultSet rows, Connection connection, long loadId, String loadKey) throws Exception {
    ArrayList entries = new ArrayList();

    for (int currentIndex = 0; currentIndex < rows.getInt("card_count"); currentIndex++) {
      ArrayList currentEntries = new ArrayList();

      try (PreparedStatement findStageSettlementReward =
          connection.prepareStatement(
              "SELECT * FROM stage_settlement_reward WHERE character_id=? AND run_id=? AND card_index=? ORDER BY reward_index")) {
        findStageSettlementReward.setLong(1, loadId);
        findStageSettlementReward.setString(2, loadKey);
        findStageSettlementReward.setInt(3, currentIndex);

        try (ResultSet currentRows = findStageSettlementReward.executeQuery()) {
          while (currentRows.next()) {
            TreeMap sortedLookup =
                readPersistedRewardStatuses(connection, loadId, loadKey, currentIndex, currentRows);

            Long currentInventoryId =
                currentRows.getObject("inventory_id") instanceof Number currentNumber
                    ? currentNumber.longValue()
                    : null;
            currentEntries.add(
                new StageSettlementDao.Reward(
                    currentRows.getString("kind"),
                    currentRows.getString("item_id"),
                    currentRows.getInt("quantity"),
                    currentRows.getLong("gold"),
                    currentRows.getString("grade"),
                    currentRows.getInt("item_level"),
                    currentRows.getLong("item_row_id"),
                    currentRows.getInt("reward_type"),
                    currentInventoryId,
                    Map.copyOf(sortedLookup)));
          }
        }
      }

      entries.add(new StageSettlementDao.Card(currentIndex, List.copyOf(currentEntries)));
    }
    return entries;
  }

  private static TreeMap readPersistedRewardStatuses(
      Connection connection, long loadId, String loadKey, int currentIndex, ResultSet currentRows)
      throws Exception {
    TreeMap sortedLookup = new TreeMap();

    try (PreparedStatement findStageSettlementRewardStatus =
        connection.prepareStatement(
            "SELECT status_key,value FROM stage_settlement_reward_status WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?")) {
      findStageSettlementRewardStatus.setLong(1, loadId);
      findStageSettlementRewardStatus.setString(2, loadKey);
      findStageSettlementRewardStatus.setInt(3, currentIndex);
      findStageSettlementRewardStatus.setInt(4, currentRows.getInt("reward_index"));

      try (ResultSet localRows = findStageSettlementRewardStatus.executeQuery()) {
        while (localRows.next()) {
          sortedLookup.put(localRows.getString(1), localRows.getDouble(2));
        }
      }
    }
    return sortedLookup;
  }

  private int choose(List<Double> entries) {
    double currentAmount = 0.0;

    for (double localAmount : entries) {
      if (!Double.isFinite(localAmount) || localAmount < 0.0) {
        throw new IllegalArgumentException("Invalid clear-drop weight");
      }

      currentAmount += localAmount;
    }

    if (currentAmount <= 0.0) {
      throw new IllegalArgumentException("Empty clear-drop distribution");
    } else {
      double amount2 = this.random.nextDouble() * currentAmount;

      for (int currentIndex = 0; currentIndex < entries.size(); currentIndex++) {
        amount2 -= entries.get(currentIndex);
        if (amount2 < 0.0) {
          return currentIndex;
        }
      }

      return entries.size() - 1;
    }
  }

  private long between(String betweenKey) {
    int[] currentRange = range(betweenKey);
    return this.random.nextLong((long) currentRange[0], (long) currentRange[1] + 1L);
  }

  private static int[] range(String rangeKey) {
    if (rangeKey != null && !rangeKey.isBlank()) {
      String[] parts = rangeKey.replace("(", "").replace(")", "").split(",");
      if (parts.length == 1) {
        int currentNumber = (int) number(parts[0], 0.0);
        return new int[] {currentNumber, currentNumber};
      } else if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid clear-drop range");
      } else {
        int localNumber = (int) number(parts[0], 0.0);
        int number2 = (int) number(parts[1], 0.0);
        if (localNumber >= 0 && number2 >= localNumber) {
          return new int[] {localNumber, number2};
        } else {
          throw new IllegalArgumentException("Invalid clear-drop range");
        }
      }
    } else {
      throw new IllegalArgumentException("Missing clear-drop range");
    }
  }

  private static double number(String numberKey, double inputAmount) {
    return numberKey != null && !numberKey.isBlank()
        ? Double.parseDouble(numberKey.trim().replaceAll("[fFdD]$", ""))
        : inputAmount;
  }

  private static long gold(Connection connection, long goldId) throws Exception {
    long identifier;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, goldId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown settlement character");
        }

        identifier = rows.getLong(1);
      }
    }

    return identifier;
  }

  public static record Card(int index, List<StageSettlementDao.Reward> rewards) {}

  public static record Claim(
      String code,
      boolean replay,
      StageSettlementDao.Run run,
      List<FeatureDb.InventoryChange> changes,
      long goldBefore,
      long goldAfter,
      CharacterProgressionDao.Change progression) {
    public Claim(
        String code,
        boolean replay,
        Run run,
        List<FeatureDb.InventoryChange> changes,
        long goldBefore,
        long goldAfter) {
      this(code, replay, run, changes, goldBefore, goldAfter, null);
    }

    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  public static record Reward(
      String kind,
      String itemId,
      int count,
      long gold,
      String grade,
      int itemLevel,
      long itemRowId,
      int rewardType,
      Long inventoryId,
      Map<String, Double> statuses) {}

  public static record Run(
      long characterId,
      String runId,
      String stageId,
      String difficulty,
      String rank,
      String ruleId,
      int stageLevel,
      boolean vip,
      int rewardCount,
      List<StageSettlementDao.Card> cards,
      Integer chosenIndex) {}

  private StageSettlementDao.Claim settleCardClaim(
      Connection connection, Statement statement, long claimId, String claimKey, int claimIndex)
      throws Exception {
    StageSettlementDao.Run currentRun = load(connection, claimId, claimKey);
    long currentGold = gold(connection, claimId);
    if (currentRun == null) {
      statement.execute("ROLLBACK");
      return new StageSettlementDao.Claim(
          "NOT_PREPARED", false, null, List.of(), currentGold, currentGold);
    }

    if (claimIndex >= 0 && claimIndex < currentRun.cards().size()) {
      if (currentRun.chosenIndex() != null) {
        statement.execute("COMMIT");
        return new StageSettlementDao.Claim(
            currentRun.chosenIndex() == claimIndex ? "OK" : "ALREADY_CHOSEN",
            currentRun.chosenIndex() == claimIndex,
            currentRun,
            List.of(),
            currentGold,
            currentGold);
      }

      ArrayList entries = new ArrayList();
      long identifier = 0L;
      StageSettlementDao.Card currentCard = currentRun.cards().get(claimIndex);

      try {
        identifier =
            applyCardRewards(connection, claimId, claimKey, claimIndex, currentCard, entries);
      } catch (RewardInventory.Full full) {
        statement.execute("ROLLBACK");
        return new StageSettlementDao.Claim(
            "INVENTORY_FULL", false, currentRun, List.of(), currentGold, currentGold);
      }

      return finishCardClaim(
          connection,
          statement,
          claimId,
          claimKey,
          claimIndex,
          currentRun,
          currentGold,
          entries,
          identifier);
    }

    statement.execute("ROLLBACK");
    return new StageSettlementDao.Claim(
        "INVALID_INDEX", false, currentRun, List.of(), currentGold, currentGold);
  }

  private long applyCardRewards(
      Connection connection,
      long claimId,
      String claimKey,
      int claimIndex,
      StageSettlementDao.Card currentCard,
      List entries)
      throws Exception {
    long identifier = 0L;
    for (int currentIndex = 0; currentIndex < currentCard.rewards().size(); currentIndex++) {
      StageSettlementDao.Reward currentReward = currentCard.rewards().get(currentIndex);
      if (currentReward.kind().equals("GOLD")) {
        identifier = Math.addExact(identifier, currentReward.gold());
      } else if (!currentReward.kind().equals("NONE")) {
        // Older saves may already contain an item card with a sampled quantity of zero.
        if ("ITEM".equals(currentReward.kind()) && currentReward.count() == 0) {
          continue;
        }

        List currentEntries =
            RewardInventory.give(
                connection, claimId, currentReward.itemId(), currentReward.count());
        entries.addAll(currentEntries);

        applyCardRewardMetadata(connection, claimId, currentReward, currentEntries);

        markCardRewardItem(connection, claimId, claimKey, claimIndex, currentIndex, currentEntries);
      }
    }
    if (db.solo().enabled()) {
      entries.addAll(
          RewardInventory.give(connection, claimId, org.jfzr.balance.EnhanceService.MATERIAL, 2));
    }

    return identifier;
  }

  private static void applyCardRewardMetadata(
      Connection connection,
      long claimId,
      StageSettlementDao.Reward currentReward,
      List currentEntries)
      throws Exception {
    for (FeatureDb.InventoryChange inventoryChange :
        (java.lang.Iterable<FeatureDb.InventoryChange>) (java.lang.Iterable<?>) (currentEntries)) {
      if (!currentReward.grade().isBlank()) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET grade=? WHERE id=? AND character_id=?")) {
          updateCharacterInventory.setString(1, currentReward.grade());
          updateCharacterInventory.setLong(2, inventoryChange.item().id());
          updateCharacterInventory.setLong(3, claimId);
          updateCharacterInventory.executeUpdate();
        }
      }

      for (Entry entry : currentReward.statuses().entrySet()) {
        try (PreparedStatement insertEquipmentInstanceStatus =
            connection.prepareStatement(
                ("INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,statu"
                    + "s_key,value,source) VALUES(?,'STATUS',?,?,'stage-settlement')"))) {
          insertEquipmentInstanceStatus.setLong(1, inventoryChange.item().id());
          insertEquipmentInstanceStatus.setString(2, (String) entry.getKey());
          insertEquipmentInstanceStatus.setDouble(3, (Double) entry.getValue());
          insertEquipmentInstanceStatus.executeUpdate();
        }
      }
    }
  }

  private static void markCardRewardItem(
      Connection connection,
      long claimId,
      String claimKey,
      int claimIndex,
      int currentIndex,
      List currentEntries)
      throws Exception {
    try (PreparedStatement updateStageSettlementReward =
        connection.prepareStatement(
            "UPDATE stage_settlement_reward SET inventory_id=? WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?")) {
      updateStageSettlementReward.setLong(
          1, ((FeatureDb.InventoryChange) currentEntries.getFirst()).item().id());
      updateStageSettlementReward.setLong(2, claimId);
      updateStageSettlementReward.setString(3, claimKey);
      updateStageSettlementReward.setInt(4, claimIndex);
      updateStageSettlementReward.setInt(5, currentIndex);
      updateStageSettlementReward.executeUpdate();
    }
  }

  private StageSettlementDao.Claim finishCardClaim(
      Connection connection,
      Statement statement,
      long claimId,
      String claimKey,
      int claimIndex,
      StageSettlementDao.Run currentRun,
      long currentGold,
      List entries,
      long identifier)
      throws Exception {
    long cardGold = identifier;
    var walletBefore = StageLedger.wallet(connection, claimId);
    var xpBefore = CharacterProgressionDao.state(connection, claimId);
    var spec = StageLedger.read(connection, currentRun.stageId(), currentRun.difficulty());
    if (spec.netXp() > 0) {
      CharacterProgressionDao.grant(
          connection, claimId, "stage:clear:" + claimKey, spec.netXp(), "STAGE_CLEAR");
    }

    var extra =
        db.solo().enabled()
            ? creditSolo(connection, claimId, claimKey, currentRun)
            : new org.jfzr.balance.SoloBalance.Bonus(0, 0, 0);
    identifier = Math.addExact(identifier, Math.addExact(spec.netGold(), extra.gold()));
    long addExact = Math.addExact(currentGold, identifier);
    if (addExact > Integer.MAX_VALUE) {
      throw new IllegalStateException("Settlement exceeds native gold range");
    }

    persistCardGoldAndSelection(connection, claimId, claimKey, claimIndex, addExact);
    StageSettlementDao.Run localRun = load(connection, claimId, claimKey);
    long localGold = gold(connection, claimId);
    long bridge = readSoloXpBridge(connection, claimId, claimKey);
    var walletAfter = StageLedger.wallet(connection, claimId);
    StageLedger.write(
        connection,
        claimId,
        claimKey,
        walletBefore,
        walletAfter,
        spec,
        cardGold,
        extra.gold(),
        extra.cash(),
        extra.bound(),
        bridge);
    if (db.solo().enabled() && UnifiedGameLedgerRepository.enabled() && identifier > 0) {
      StageGoldJournal.record(
          connection, claimId, claimKey, walletBefore.gold(), walletAfter.gold(), identifier);
    }
    var xpAfter = CharacterProgressionDao.state(connection, claimId);
    var xp =
        new CharacterProgressionDao.Change(
            true, xpBefore, xpAfter, walletAfter.xp() - walletBefore.xp());
    statement.execute("COMMIT");
    return new StageSettlementDao.Claim(
        "OK", false, localRun, List.copyOf(entries), currentGold, localGold, xp);
  }

  private static void persistCardGoldAndSelection(
      Connection connection, long claimId, String claimKey, int claimIndex, long addExact)
      throws Exception {
    try (PreparedStatement updateGameCharacter =
        connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      updateGameCharacter.setLong(1, addExact);
      updateGameCharacter.setLong(2, claimId);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new IllegalStateException("Settlement character disappeared");
      }
    }

    try (PreparedStatement updateStageSettlementRun =
        connection.prepareStatement(
            "UPDATE stage_settlement_run SET chosen_index=?,claimed_at=CURRENT_TIMESTAMP WHERE character_id=? AND run_id=? AND chosen_index IS NULL")) {
      updateStageSettlementRun.setInt(1, claimIndex);
      updateStageSettlementRun.setLong(2, claimId);
      updateStageSettlementRun.setString(3, claimKey);
      if (updateStageSettlementRun.executeUpdate() != 1) {
        throw new IllegalStateException("Settlement claimed concurrently");
      }
    }
  }

  private static long readSoloXpBridge(Connection connection, long claimId, String claimKey)
      throws Exception {
    long bridge = 0;
    try (var findCharacterExpEvent =
        connection.prepareStatement(
            "SELECT amount FROM character_exp_event WHERE character_id=? AND event_key=? AND source='SOLO_STAGE_BRIDGE'")) {
      findCharacterExpEvent.setLong(1, claimId);
      findCharacterExpEvent.setString(2, "solo:clear:" + claimKey);
      try (var rs = findCharacterExpEvent.executeQuery()) {
        if (rs.next()) {
          bridge = rs.getLong(1);
        }
      }
    }
    return bridge;
  }

  private static SettlementStage readSettlementStage(Connection connection, String inputPrepareKey)
      throws java.sql.SQLException {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT StageClearRewardRule_Id,StageClearRewardRule_EquipableItemLevelRange,Level,StageClearRewardRule_VipAdditionalRewardId FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, inputPrepareKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown settlement stage");
        }

        return new SettlementStage(
            rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4));
      }
    }
  }

  private record SettlementStage(String rule, String levelRange, int level, String vipRule) {}

  private static void insertSettlementRun(
      Connection connection,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      String localText,
      int currentNumber,
      boolean currentMember,
      int localNumber,
      int prepareIndex)
      throws java.sql.SQLException {
    try (PreparedStatement insertStageSettlementRun =
        connection.prepareStatement(
            "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
      insertStageSettlementRun.setLong(1, prepareId);
      insertStageSettlementRun.setString(2, prepareKey);
      insertStageSettlementRun.setString(3, inputPrepareKey);
      insertStageSettlementRun.setString(4, localPrepareKey);
      insertStageSettlementRun.setString(5, prepareKey2);
      insertStageSettlementRun.setString(6, localText);
      insertStageSettlementRun.setInt(7, currentNumber);
      insertStageSettlementRun.setInt(8, currentMember ? 1 : 0);
      insertStageSettlementRun.setInt(9, localNumber);
      insertStageSettlementRun.setInt(10, prepareIndex);
      insertStageSettlementRun.executeUpdate();
    }
  }

  private void saveSoloRunPerformance(
      Connection connection,
      long prepareId,
      String prepareKey,
      org.jfzr.balance.RunMetrics.Snapshot stats)
      throws java.sql.SQLException {
    if (this.db.solo().enabled() && stats != null) {
      try (var insertSoloRunPerformance =
          connection.prepareStatement(
              "INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier) VALUES(?,?,?,?,?,?,?)")) {
        insertSoloRunPerformance.setLong(1, prepareId);
        insertSoloRunPerformance.setString(2, prepareKey);
        insertSoloRunPerformance.setLong(3, stats.kills());
        insertSoloRunPerformance.setLong(4, stats.hitsTaken());
        insertSoloRunPerformance.setLong(5, stats.deaths());
        insertSoloRunPerformance.setLong(6, stats.score());
        insertSoloRunPerformance.setString(7, stats.tier());
        insertSoloRunPerformance.executeUpdate();
      }
    }
  }

  private void drawSettlementCards(
      Connection connection,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex,
      org.jfzr.balance.RunMetrics.Snapshot stats,
      QuestRulesDao.Value currentValue,
      QuestRulesDao.Value localValue,
      int currentNumber,
      int localNumber,
      String text)
      throws Exception {
    for (int currentIndex = 0; currentIndex < prepareIndex; currentIndex++) {
      for (int localIndex = 0; localIndex < localNumber; localIndex++) {
        StageSettlementDao.Reward currentReward =
            this.sample(
                connection,
                localIndex == 0 ? currentValue : localValue,
                inputPrepareKey,
                currentNumber,
                prepareKey2,
                text,
                localIndex == 0 ? 0 : 2,
                prepareId);
        if (db.solo().enabled()) {
          currentReward =
              adjustSoloSettlementReward(
                  connection,
                  prepareId,
                  inputPrepareKey,
                  localPrepareKey,
                  prepareKey2,
                  stats,
                  currentNumber,
                  text,
                  localIndex,
                  currentReward);
        }
        this.save(connection, prepareId, prepareKey, currentIndex, localIndex, currentReward);
      }
    }
  }

  private StageSettlementDao.Reward adjustSoloSettlementReward(
      Connection connection,
      long prepareId,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      org.jfzr.balance.RunMetrics.Snapshot stats,
      int currentNumber,
      String text,
      int localIndex,
      StageSettlementDao.Reward currentReward)
      throws Exception {
    int d = org.jfzr.balance.SoloLootPolicy.difficulty(localPrepareKey);
    int rating = org.jfzr.balance.SoloLootPolicy.rank(stats != null ? stats.tier() : prepareKey2);
    boolean template =
        currentReward.kind().equals("ITEM")
            && soloLoot.template(connection, currentReward.itemId());
    boolean empty = currentReward.kind().equals("NONE");
    var setGear =
        (template || empty)
                && inputPrepareKey.matches("Ep0[456]Stage[0-9A-F]{2}")
                && text != null
                && !text.isBlank()
            ? soloLoot.clearSet(
                connection, prepareId, inputPrepareKey, range(text)[0], range(text)[1], d, random)
            : null;
    if (setGear != null) {
      currentReward = fromSoloGear(setGear, localIndex);
    } else if (template || (empty && random.nextInt(100) < 30 + 7 * d + 6 * rating)) {
      var gear =
          soloLoot.pick(
              connection,
              org.jfzr.balance.SoloLootPolicy.owner(connection, prepareId),
              currentNumber,
              org.jfzr.balance.SoloLootPolicy.ticket(
                  random, db.solo().world(), d, rating, 0, false),
              random);
      if (gear != null) {
        currentReward = fromSoloGear(gear, localIndex);
      }

    } else if (empty && random.nextInt(100) < 20 + d * 4 + rating * 3) {
      currentReward =
          this.specific(
              connection, org.jfzr.balance.EnhanceService.MATERIAL, 1, localIndex == 0 ? 0 : 2);
    }
    return currentReward;
  }

  private StageSettlementDao.Reward sampleSettlementGold(
      Connection connection,
      QuestRulesDao.Value currentValue,
      int sampleIndex,
      String inputSampleKey,
      int inputSampleIndex)
      throws Exception {
    String value2 = currentValue.child("Gold").value("AmountRange");
    if (value2.isBlank()) {
      try (PreparedStatement findStageRewardGoldElement =
          connection.prepareStatement(
              "SELECT GoldRange FROM StageRewardGoldElement WHERE CAST(StageLevel AS INTEGER)=? AND ClearRank=? ORDER BY row_id LIMIT 1")) {
        findStageRewardGoldElement.setInt(1, sampleIndex);
        findStageRewardGoldElement.setString(2, inputSampleKey);

        try (ResultSet rows = findStageRewardGoldElement.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Missing stage reward gold range");
          }

          value2 = rows.getString(1);
        }
      }
    }

    return new StageSettlementDao.Reward(
        "GOLD", "", 0, this.between(value2), "", 0, 0L, inputSampleIndex, null, Map.of());
  }

  private StageSettlementDao.Reward sampleSpecificSettlementReward(
      Connection connection,
      List entries,
      int currentChoose,
      String sampleKey,
      int sampleIndex,
      int inputSampleIndex)
      throws Exception {
    QuestRulesDao.Value value3 = (QuestRulesDao.Value) entries.get(currentChoose - 3);
    QuestRulesDao.Value value4 = value3.child("DropCondition");
    List localEntries = value4.child("StageIds").strings();
    String value5 = value4.value("StageIds");
    if ((localEntries.isEmpty() || localEntries.contains(sampleKey))
        && (value5.isBlank() || Arrays.asList(value5.split("\\|")).contains(sampleKey))) {
      if (!value4.value("StageLevelRange").isBlank()) {
        int[] currentRange = range(value4.value("StageLevelRange"));
        if (sampleIndex < currentRange[0] || sampleIndex > currentRange[1]) {
          return new StageSettlementDao.Reward(
              "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
        }
      }

      String value6 = value3.value("Id");
      if (value6.isBlank()) {
        value6 = value3.value("ItemId");
      }

      int currentBetween =
          (int)
              this.between(
                  value3.value("DropCount").isBlank() ? "(1,1)" : value3.value("DropCount"));
      if (currentBetween == 0) {
        return new StageSettlementDao.Reward(
            "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
      }

      return this.specific(connection, value6, currentBetween, inputSampleIndex);
    } else {
      return new StageSettlementDao.Reward(
          "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
    }
  }

  private StageSettlementDao.Reward sampleSettlementEquipment(
      Connection connection,
      QuestRulesDao.Value currentValue,
      String localSampleKey,
      int inputSampleIndex,
      long character)
      throws Exception {
    QuestRulesDao.Value value7 = currentValue.child("Equipable");
    List<QuestRulesDao.Value> valueList = value7.child("EquipPartProbabilities").children();
    List<QuestRulesDao.Value> currentValueList = value7.child("GradeProbability").children();
    String text =
        ((QuestRulesDao.Value)
                valueList.get(
                    this.choose(
                        valueList.stream()
                            .map(value8 -> number(value8.value("Probability"), 0.0))
                            .toList())))
            .value("EquipPart");
    String currentText =
        ((QuestRulesDao.Value)
                currentValueList.get(
                    this.choose(
                        currentValueList.stream()
                            .map(value9 -> number(value9.value("Probability"), 0.0))
                            .toList())))
            .value("ItemGrade");
    double number4 = number(value7.child("CreateTypeProbabilities").value("UniqueType"), 0.0);
    double number5 = number(value7.child("CreateTypeProbabilities").value("RandomType"), 0.0);
    boolean enabled = this.choose(List.of(number5, number4)) == 0;
    int[] localRange = range(localSampleKey);
    ArrayList entries2 = new ArrayList();
    String localText =
        enabled
            ? "SELECT row_id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
            : "SELECT row_id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromStageClear),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY row_id";

    if (this.db.solo().enabled()) {
      localText =
          localText.replace(
              " ORDER BY row_id",
              " AND (COALESCE(EquipInfo_EquipCategory,'')='' OR EXISTS(SELECT 1 FROM game_character ch JOIN class_equip_category ce ON ce.class_type=ch.class_id WHERE ch.id=? AND ce.category=ItemInfo.EquipInfo_EquipCategory)) ORDER BY row_id");
    }
    try (PreparedStatement statement = connection.prepareStatement(localText)) {
      statement.setString(1, text);
      statement.setInt(2, localRange[0]);
      statement.setInt(3, localRange[1]);
      if (!enabled) {
        statement.setString(4, currentText);
      }

      if (this.db.solo().enabled()) {
        statement.setLong(enabled ? 4 : 5, character);
      }

      try (ResultSet currentRows = statement.executeQuery()) {
        while (currentRows.next()) {
          entries2.add(currentRows.getLong(1));
        }
      }
    }

    if (entries2.isEmpty()) {
      if (db.solo().enabled()) {
        return this.specific(
            connection, org.jfzr.balance.EnhanceService.MATERIAL, 2, inputSampleIndex);
      }

      throw new IllegalStateException(
          "No configured settlement equipment: " + text + "/" + currentText + "/" + localSampleKey);
    }
    return materializeSettlementEquipment(
        connection, entries2, enabled, currentText, inputSampleIndex);
  }

  private static void readSettlementStatusFactors(
      Connection connection, int itemLevel, String text2, TreeMap sortedLookup)
      throws java.sql.SQLException {
    try (PreparedStatement findStageSettlementTemplateStatus =
        connection.prepareStatement(
            "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=? WHERE t.item_id=?")) {
      findStageSettlementTemplateStatus.setInt(1, itemLevel);
      findStageSettlementTemplateStatus.setString(2, text2);

      try (ResultSet rows3 = findStageSettlementTemplateStatus.executeQuery()) {
        while (rows3.next()) {
          double currentAmount = rows3.getDouble(2);
          double localAmount = rows3.getDouble(3);
          if (rows3.wasNull()) {
            throw new IllegalStateException("Missing equipment level/grade status factor");
          }

          sortedLookup.put(rows3.getString(1), currentAmount * localAmount);
        }
      }
    }
  }

  private StageSettlementDao.Reward materializeSettlementEquipment(
      Connection connection,
      ArrayList entries2,
      boolean enabled,
      String currentText,
      int inputSampleIndex)
      throws Exception {
    long identifier = (Long) entries2.get(this.random.nextInt(entries2.size()));

    String text2;
    int number6;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement("SELECT Id,ItemLevel FROM ItemInfo WHERE row_id=?")) {
      findItemInfo.setLong(1, identifier);

      try (ResultSet localRows = findItemInfo.executeQuery()) {
        localRows.next();
        text2 = localRows.getString(1);
        number6 = localRows.getInt(2);
      }
    }

    TreeMap sortedLookup = new TreeMap();
    if (enabled) {
      int number7 = 0;

      try (PreparedStatement findItemGrade =
          connection.prepareStatement(
              "SELECT BonusItemLevel FROM ItemGrade WHERE src_file='Item/ItemGrade.xml' AND Id=? ORDER BY row_id LIMIT 1")) {
        findItemGrade.setString(1, currentText);

        try (ResultSet rows2 = findItemGrade.executeQuery()) {
          if (rows2.next()) {
            number7 = rows2.getInt(1);
          }
        }
      }

      readSettlementStatusFactors(connection, number6 + number7, text2, sortedLookup);
    }

    return new StageSettlementDao.Reward(
        "ITEM",
        text2,
        1,
        0L,
        currentText,
        number6,
        identifier,
        inputSampleIndex,
        null,
        Map.copyOf(sortedLookup));
  }

  private static QuestRulesDao.Value selectVipSettlementRule(
      Connection connection,
      String currentText,
      String localPrepareKey,
      String prepareKey2,
      QuestRulesDao.Value localValue,
      String inputPrepareKey,
      String localText)
      throws Exception {
    QuestRulesDao.Value value2 =
        optionalRule(connection, currentText, localPrepareKey, prepareKey2);
    if (value2 != null) {
      localValue = value2;
    } else {
      if (!policy(connection, "missing_vip_rule").equals("BASE_RULE")) {
        throw new IllegalArgumentException("Missing VIP clear rule: " + currentText);
      }

      log.warn(
          "[stage-reward] missing VIP clear rule {} for {}, drawing independent base reward from {}",
          new Object[] {currentText, inputPrepareKey, localText});
    }
    return localValue;
  }

  private static Reward fromSoloGear(org.jfzr.balance.SoloLootPolicy.Gear gear, int localIndex) {
    return new Reward(
        "ITEM",
        gear.id(),
        1,
        0,
        gear.grade(),
        gear.level(),
        gear.row(),
        localIndex == 0 ? 0 : 2,
        null,
        gear.stats());
  }

  private void prepareNewSettlement(
      Connection connection,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex,
      org.jfzr.balance.RunMetrics.Snapshot stats)
      throws Exception {
    String text;
    String currentText;
    int currentNumber;
    String localText;
    SettlementStage stage = readSettlementStage(connection, inputPrepareKey);
    localText = stage.rule();
    text = stage.levelRange();
    currentNumber = stage.level();
    currentText = stage.vipRule();

    SettlementRules rules =
        chooseSettlementRules(
            connection,
            prepareId,
            inputPrepareKey,
            localPrepareKey,
            prepareKey2,
            localText,
            currentText);
    QuestRulesDao.Value currentValue = rules.base();
    QuestRulesDao.Value localValue = rules.vip();
    boolean currentMember = rules.member();
    int localNumber = rules.count();
    insertSettlementRun(
        connection,
        prepareId,
        prepareKey,
        inputPrepareKey,
        localPrepareKey,
        prepareKey2,
        localText,
        currentNumber,
        currentMember,
        localNumber,
        prepareIndex);

    saveSoloRunPerformance(connection, prepareId, prepareKey, stats);
    drawSettlementCards(
        connection,
        prepareId,
        prepareKey,
        inputPrepareKey,
        localPrepareKey,
        prepareKey2,
        prepareIndex,
        stats,
        currentValue,
        localValue,
        currentNumber,
        localNumber,
        text);
  }

  private SettlementRules chooseSettlementRules(
      Connection connection,
      long prepareId,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      String localText,
      String currentText)
      throws Exception {
    QuestRulesDao.Value currentValue = rule(connection, localText, localPrepareKey, prepareKey2);
    QuestRulesDao.Value localValue = currentValue;
    boolean currentMember = member(connection, prepareId);
    int localNumber =
        Integer.parseInt(
            policy(connection, currentMember ? "membership_reward_count" : "normal_reward_count"));
    if (!(localNumber >= 1 && localNumber <= 16)) {
      throw new IllegalArgumentException("Invalid settlement reward count policy");
    }

    if (currentMember && currentText != null && !currentText.isBlank()) {
      localValue =
          selectVipSettlementRule(
              connection,
              currentText,
              localPrepareKey,
              prepareKey2,
              localValue,
              inputPrepareKey,
              localText);
    }

    return new SettlementRules(currentValue, localValue, currentMember, localNumber);
  }

  private record SettlementRules(
      QuestRulesDao.Value base, QuestRulesDao.Value vip, boolean member, int count) {}
}
