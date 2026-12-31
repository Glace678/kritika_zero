/* 【模块职责】计算怪物死亡事件的经验并记录同一事件只获一次。
 * 【上游入口与下游输出】MonsterExperienceSync 提供角色、副本、扇区和实体身份，查询经验曲线及倍率。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内绑定死亡记录与角色经验，同一键重放不得重复发放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以虚拟角色测非法身份、缺公式和重复死亡，不能只测正向经验值。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.balance.SoloProgressionPolicy;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.SdbSectorReader;

public final class MonsterExperienceDao {
  private static final int MAX_STAGE_NPC_LEVEL_DELTA = 10;
  private final Database db;

  public MonsterExperienceDao(Database db) {
    this.db = db;
  }

  public record Reward(boolean applied, long amount, String reason, CharacterProgressionDao.Change progression) {}

  private record Death(long character, String run, String stage, String sector, int serial, String npc) {
    void bindKey(PreparedStatement query) throws SQLException {
      query.setLong(1, character);
      query.setString(2, run);
      query.setString(3, stage);
      query.setInt(4, serial);
    }

    void bindRecord(PreparedStatement insert) throws SQLException {
      insert.setLong(1, character);
      insert.setString(2, run);
      insert.setString(3, stage);
      insert.setString(4, sector);
      insert.setInt(5, serial);
    }

    String eventKey() {
      return "monster:" + run + ":" + stage + ":" + serial;
    }
  }

  private record Stage(int level, boolean givesExperience) {}
  private record Eligibility(long amount, String reason) {}

  public Reward death(long character, String run, String stage, String sector, int serial,
      String npc, double bonus, boolean playerDead) {
    if (character <= 0 || run == null || run.isBlank() || stage == null || sector == null || npc == null
        || !Double.isFinite(bonus) || bonus < 0) {
      throw new IllegalArgumentException("Invalid monster XP identity/bonus");
    }
    var kill = new Death(character, run, stage, sector, serial, npc);
    try (var connection = db.open(); var txn = WriteTxn.withFiveSecondWait(connection)) {
      Reward result = grantDeath(connection, kill, bonus, playerDead);
      txn.commit();
      return result;
    } catch (IllegalArgumentException invalid) {
      throw invalid;
    } catch (Exception failure) {
      throw new IllegalStateException("Grant configured monster experience failed: " + stage + "/" + npc, failure);
    }
  }

  private Reward grantDeath(Connection connection, Death kill, double bonus, boolean playerDead) throws Exception {
    if (alreadyGranted(connection, kill)) {
      return new Reward(false, 0L, "REPLAY", null);
    }
    int playerLevel = CharacterProgressionDao.state(connection, kill.character()).level();
    Stage stage = stage(connection, kill.stage(), playerLevel);
    var npc = MonsterLootDao.npcDefinition(connection, kill.npc());
    if (npc.empty()) {
      throw new IllegalArgumentException("Missing XP NPC definition: " + kill.npc());
    }
    int npcLevel = (int) npc.number("Level", 0L);
    if (npcLevel <= 0) {
      npcLevel = Math.max(1, stage.level() + (int) npc.number("DeltaLevel", 0L));
    }
    Eligibility eligible = eligibility(connection, kill, npc, stage,
        playerLevel, npcLevel, bonus, playerDead);
    long amount = eligible.amount();
    if (db.solo().enabled() && amount > 0 && !playerDead) {
      amount = SoloProgressionPolicy.dueOnKill(connection, kill.character(), playerLevel, stage.level(),
          amount, db.solo().world());
    }
    CharacterProgressionDao.Change change = null;
    if (amount != 0L) {
      change = CharacterProgressionDao.grant(connection, kill.character(), kill.eventKey(),
          amount, "MONSTER:" + kill.npc());
      amount = change.amount();
    }
    recordDeath(connection, kill, npcLevel, amount, eligible.reason());
    return new Reward(true, amount, eligible.reason(), change);
  }

  private static boolean alreadyGranted(Connection connection, Death kill) throws SQLException {
    String sql = "SELECT 1 FROM monster_exp_death WHERE character_id=? AND run_id=?"
        + " AND stage_id=? AND npc_serial=?";
    try (var query = connection.prepareStatement(sql)) {
      kill.bindKey(query);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static Stage stage(Connection connection, String stage, int playerLevel) throws SQLException {
    String sql = "SELECT Level,IsStageLevelByPlayer,EnableGiveExpWhenNpcDie FROM StageInfo"
        + " WHERE Id=? AND StageType='STAGE' ORDER BY row_id LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, stage);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown XP stage");
        }
        int level = "true".equalsIgnoreCase(rows.getString(2)) ? playerLevel : rows.getInt(1);
        String fallback = MonsterXpConfiguration.setting(connection, "stage_default_give_exp");
        return new Stage(level, MonsterXpConfiguration.flag(rows.getString(3), fallback));
      }
    }
  }

  private static Eligibility eligibility(Connection connection, Death kill, QuestRulesDao.Value npc, Stage stage,
      int playerLevel, int npcLevel, double bonus, boolean playerDead) throws SQLException {
    if (!stage.givesExperience()) {
      return new Eligibility(0, "STAGE_DISABLED");
    }
    if (NpcClassifier.kindOf(kill.npc()) != NpcClassifier.Kind.HOSTILE
        || npc.value("RaceId").equals("Destructibleobject")) {
      return new Eligibility(0, "NOT_HOSTILE");
    }
    String fallback = MonsterXpConfiguration.setting(connection, "npc_default_give_exp");
    if (!MonsterXpConfiguration.flag(npc.value("GiveExpWhenDie"), fallback)) {
      return new Eligibility(0, "NPC_DISABLED");
    }
    if (npcLevel > stage.level() + MAX_STAGE_NPC_LEVEL_DELTA
        && !isNpcConfiguredForSector(connection, kill.stage(), kill.sector(), kill.npc())) {
      return new Eligibility(0, "STAGE_NPC_MISMATCH");
    }
    int effectiveLevelDiff = Math.max(stage.level(), npcLevel) - playerLevel;
    long amount = MonsterXpConfiguration.amount(connection, npc, npcLevel, effectiveLevelDiff,
        bonus, playerDead);
    return new Eligibility(amount, amount == 0L ? "ZERO_REWARD" : "GRANTED");
  }

  private static boolean isNpcConfiguredForSector(
      Connection connection, String stageId, String sectorId, String npcId) {
    long sectorRow = SdbSectorReader.sectorRowId(connection, stageId, sectorId);
    if (sectorRow < 0L) {
      return false;
    }
    boolean inPop = SdbSectorReader.popInfos(connection, sectorRow).stream()
        .anyMatch(pop -> npcId.equals(pop.npcId()));
    if (inPop) {
      return true;
    }
    return SdbSectorReader.waveGroups(connection, stageId, sectorId).stream()
        .flatMap(group -> group.entries().stream())
        .anyMatch(entry -> npcId.equals(entry.npcId()));
  }

  private static void recordDeath(Connection connection, Death kill, int npcLevel, long amount, String reason)
      throws SQLException {
    String sql = "INSERT INTO monster_exp_death(character_id,run_id,stage_id,sector_id,npc_serial,"
        + "npc_id,npc_level,amount,reason) VALUES(?,?,?,?,?,?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      kill.bindRecord(insert);
      insert.setString(6, kill.npc());
      insert.setInt(7, npcLevel);
      insert.setLong(8, amount);
      insert.setString(9, reason);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Monster XP death receipt was not persisted");
      }
    }
  }
}
