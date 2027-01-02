// 【模块职责】保留怪物掉落的公共入口、序列区间、权重选择及经独立边界用例验证的范围解析。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class MonsterLootDao {
  public static final int SERIAL_BASE = 1610612736;
  public static final int MAX_RUN_SERIAL = 536870911;

  final Database db;

  final SoloLootPolicy soloLoot = new SoloLootPolicy();

  final RandomGenerator random;

  final Path resourceRoot;

  public MonsterLootDao(Database inputDb) {
    this(inputDb, new SecureRandom(), null);
  }

  public MonsterLootDao(Database inputDb, RandomGenerator inputRandom) {
    this(inputDb, inputRandom, null);
  }

  public MonsterLootDao(Database inputDb, Path inputResourceRoot) {
    this(inputDb, new SecureRandom(), inputResourceRoot);
  }

  public MonsterLootDao(Database inputDb, RandomGenerator inputRandom, Path inputResourceRoot) {
    this.db = inputDb;
    this.random = inputRandom;
    this.resourceRoot = inputResourceRoot;
  }

  public List<MonsterLootDao.Ground> ground(long groundId, String groundKey, String inputGroundKey) {
    return GroundLootCatalog.ground(this, groundId, groundKey, inputGroundKey);
  }

  public List<MonsterLootDao.Ground> death(long character, String run, String stage,
      String difficulty, String sector, int serial, String npc, float x, float y, float z) {
    return MonsterDropGeneration.death(this, character, run, stage, difficulty, sector, serial, npc, x, y, z);
  }

  public MonsterLootDao.Claim claim(
      long claimId, String claimKey, String inputClaimKey, int claimIndex) {
    return GroundLootClaims.claim(this, claimId, claimKey, inputClaimKey, claimIndex);
  }

  public MonsterLootDao.Claim claim(
      long claimId,
      String claimKey,
      String inputClaimKey,
      int claimIndex,
      float playerX,
      float playerY,
      float playerZ) {
    return GroundLootClaims.claim(
        this, claimId, claimKey, inputClaimKey, claimIndex, playerX, playerY, playerZ);
  }

  public int purgeRun(long characterId, String runId) {
    return GroundLootPersistence.purgeRun(this.db, characterId, runId);
  }

  public int purgeCharacter(long characterId) {
    return GroundLootPersistence.purgeCharacter(this.db, characterId);
  }

  public int purgeStaleCharacters() {
    return GroundLootPersistence.purgeStaleCharacters(this.db);
  }

  public static QuestRulesDao.Value npcDefinition(Connection connection, String npcDefinitionKey)
      throws Exception {
    return GroundLootCatalog.npcDefinition(connection, npcDefinitionKey);
  }

  int choose(List<Double> entries) {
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

  static int[] range(String rangeKey) {
    if (rangeKey != null && !rangeKey.isBlank()) {
      String[] parts = rangeKey.replace("(", "").replace(")", "").split(",", -1);
      if (parts.length < 1 || parts.length > 2) {
        throw new IllegalArgumentException("Invalid loot range");
      }

      double low = RewardInputs.number(parts[0], Double.NaN);
      double high = parts.length == 1 ? low : RewardInputs.number(parts[1], Double.NaN);
      if (!Double.isFinite(low) || !Double.isFinite(high) || low < 0 || high < low
          || high > 1000000) {
        throw new IllegalArgumentException("Invalid loot bounds");
      }
      return new int[] {(int) low, (int) high};
    } else {
      throw new IllegalArgumentException("Missing loot level/count range");
    }
  }

  public static record Claim(int result, boolean replay, MonsterLootDao.Ground ground,
      List<FeatureDb.InventoryChange> changes, long beforeGold, long afterGold,
      java.util.Set<String> changedQuests) {
    Claim(int result, boolean replay, Ground ground, List<FeatureDb.InventoryChange> changes,
        long beforeGold, long afterGold) {
      this(result, replay, ground, changes, beforeGold, afterGold, java.util.Set.of());
    }
  }

  public static record Ground(long id, long character, String run, String sector, int npcSerial,
      MonsterLootDao.Item item, float x, float y, float z, int rank, String state, int runSerial) {
    public Ground(long id, long character, String run, String sector, int npcSerial,
        MonsterLootDao.Item item, float x, float y, float z, int rank, String state) {
      this(id, character, run, sector, npcSerial, item, x, y, z, rank, state, legacyRunSerial(id));
    }

    private static int legacyRunSerial(long id) {
      return id > 0L && id <= MAX_RUN_SERIAL ? (int) id : 0;
    }

    public int serial() {
      if (this.runSerial > 0 && this.runSerial <= MAX_RUN_SERIAL) {
        return SERIAL_BASE + this.runSerial;
      } else {
        throw new IllegalStateException("Ground-loot serial space exhausted");
      }
    }
  }

  public static record Item(
      String id,
      int count,
      long gold,
      String grade,
      Map<String, Double> status,
      int enhanceLevel,
      Map<String, String> statusSources) {
    public static final String DEFAULT_STATUS_SOURCE = "monster-loot";

    public Item {
      status = status == null ? Map.of() : Map.copyOf(status);
      statusSources = statusSources == null ? Map.of() : Map.copyOf(statusSources);
    }

    public Item(
        String text, int inputNumber, long identifier, String inputText, Map<String, Double> lookup) {
      this(text, inputNumber, identifier, inputText, lookup, 0, Map.of());
    }

    public Item(
        String id, int count, long gold, String grade, Map<String, Double> status, int enhanceLevel) {
      this(id, count, gold, grade, status, enhanceLevel, Map.of());
    }

    public String statusSource(String statusKey) {
      String source = statusSources.get(statusKey);
      return source == null || source.isBlank() ? DEFAULT_STATUS_SOURCE : source;
    }
  }

  static QuestRulesDao.Value npcItemPolicy(QuestRulesDao.Value source, String difficulty) {
    return MonsterDropGeneration.npcItemPolicy(source, difficulty);
  }

  static boolean hasDirectNpcItem(QuestRulesDao.Value policy, String item) {
    return MonsterDropGeneration.hasDirectNpcItem(policy, item);
  }

  record LootStageContext(int level, String ruleId, String levelRange) {}

  record PreparedMonsterLoot(int nativeRank, ArrayList items) {}
}
