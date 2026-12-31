// 【模块职责】定向红队与单元测试，验证 L008 存活态门禁、一次性重生令牌、团本/组队代理与翻牌拦截。
// 【上游入口与下游输出】独立临时 SQLite 与 EmbeddedChannel 驱动 L008 全部类与真实 P12CombatReports/RaidInstanceService/PartyDungeonSync/StageSettlementSync。
// 【线程模型与不变量】单线程确定性执行，每个用例结束清理临时目录与内存态，绝不触碰正式库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持全部 4 组验收用例与存活态零误杀断言完整。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.expansion.l008.L008AliveStateGate_PR1008;
import org.jfzr.expansion.l008.L008P12ReportGuard_PR1008;
import org.jfzr.expansion.l008.L008RaidCombatLootProxy_PR1008;
import org.jfzr.expansion.l008.L008RebirthTokenRegistry_PR1008;
import org.jfzr.expansion.l008.L008SettlementClaimGuard_PR1008;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008DeadStateGateTest_PR1008 {
  private static final String STAGE = "L008TestStage01";

  private L008DeadStateGateTest_PR1008() {}

  public static void main(String[] args) throws Exception {
    L008P12ReportGuard_PR1008.resetMetrics();
    L008SettlementClaimGuard_PR1008.resetMetrics();
    L008RebirthTokenRegistry_PR1008.clearAll();
    L008RaidCombatLootProxy_PR1008.clearDropLedger();

    verifyCase1And2RebirthTokenGuard();
    verifyCase3DeadFloorAndDeadlyGaugeGuard();
    verifyCase4RaidDamageProxy();
    verifyCase4PartyDamageAndDropProxy();
    verifyCase4SettlementClaimGuard();

    System.out.println("PASS L008DeadStateGateTest_PR1008 all 4 acceptance cases verified");
  }

  private static void verifyCase1And2RebirthTokenGuard() throws Exception {
    Path dir = Files.createTempDirectory("l008-rebirth-");
    Path dbPath = dir.resolve("rebirth.db");
    Session session = new Session("l008-rebirth-sess", null, Stage.GAME);
    session.characterId(701);
    session.account("l008_tester");
    session.playerSerial(1701);
    session.dungeonRunId("run-l008-1");
    session.combatPlayerHp(500.0);
    session.scenePosition(new float[] {100.0F, 0.0F, 100.0F});

    try (Database db = new Database(dbPath.toString());
        BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      // Enter authoritative dead state via OP_LOCAL_DEAD
      session.combatPlayerHp(0.0);
      boolean deadHandled =
          L008P12ReportGuard_PR1008.handle(
              db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      require(deadHandled, "OP_LOCAL_DEAD must pass through whitelist");
      require(P12CombatReports.stateOf(session).dead, "state.dead must be true after OP_LOCAL_DEAD");
      require(!L008AliveStateGate_PR1008.isSessionAlive(session), "dead session must fail alive gate");
      require(
          L008RebirthTokenRegistry_PR1008.currentDeathOrdinal(session) == 1L,
          "deathOrdinal must advance on OP_LOCAL_DEAD");

      // Case 1: Dead without token sends OP_REBIRTH_POS within 10.0F (<= 150.0F) -> MUST reject
      long rejectedBefore = L008P12ReportGuard_PR1008.rejectedRebirthCount();
      boolean noTokenResult =
          L008P12ReportGuard_PR1008.handle(
              db,
              session,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1701, 110.0F, 0.0F, 100.0F)),
              buffs,
              null);
      require(!noTokenResult, "OP_REBIRTH_POS without token must be rejected");
      require(P12CombatReports.stateOf(session).dead, "state.dead must remain true without token");
      require(
          session.scenePosition()[0] == 100.0F,
          "scenePosition must not be overwritten without token");
      require(
          L008P12ReportGuard_PR1008.rejectedRebirthCount() == rejectedBefore + 1L,
          "rejectedRebirthCount must increment");

      // TTL expiration check (deterministic clock)
      L008RebirthTokenRegistry_PR1008.issueToken(session, 1000L, 10_000L);
      require(
          !L008RebirthTokenRegistry_PR1008.consumeIfValid(session, 11_001L),
          "expired rebirth token must be rejected");

      // Case 2: Issue valid token -> first OP_REBIRTH_POS succeeds, replay is rejected
      L008RebirthTokenRegistry_PR1008.issueToken(session);
      boolean firstRebirth =
          L008P12ReportGuard_PR1008.handle(
              db,
              session,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1701, 120.0F, 0.0F, 105.0F)),
              buffs,
              null);
      require(firstRebirth, "first OP_REBIRTH_POS with valid token must succeed");
      require(!P12CombatReports.stateOf(session).dead, "valid token OP_REBIRTH_POS clears state.dead");
      require(session.scenePosition()[0] == 120.0F, "valid token OP_REBIRTH_POS updates position");

      long rejectedBeforeReplay = L008P12ReportGuard_PR1008.rejectedRebirthCount();
      boolean replayResult =
          L008P12ReportGuard_PR1008.handle(
              db,
              session,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1701, 130.0F, 0.0F, 105.0F)),
              buffs,
              null);
      require(!replayResult, "replayed OP_REBIRTH_POS must be rejected");
      require(session.scenePosition()[0] == 120.0F, "replayed OP_REBIRTH_POS must keep position");
      require(
          L008P12ReportGuard_PR1008.rejectedRebirthCount() == rejectedBeforeReplay + 1L,
          "replay must increment rejectedRebirthCount");
    } finally {
      P12CombatReports.clearState(session);
      L008RebirthTokenRegistry_PR1008.clear(session);
      deleteRecursively(dir);
    }
  }

  private static void verifyCase3DeadFloorAndDeadlyGaugeGuard() {
    Session session = new Session("l008-floor-sess", null, Stage.GAME);
    session.characterId(702);
    session.playerSerial(1702);
    session.villageEntry(false);
    session.dungeonRunId("l008-floor-run");
    session.combatPlayerHp(0.0);
    P12CombatReports.ActorReportState state = P12CombatReports.stateOf(session);
    state.dead = true;

    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      Packet addFloorPkt =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(1702, 10, "Floor_L008", 10f, 0f, 20f, 0f, 0f, 1f, 30f));
      Packet changeFloorPkt =
          new Packet(
              P12CombatReports.OP_CHANGE_FLOOR,
              changeFloorBody(1702, 10, 15f, 0f, 25f, 0f, 0f, 1f));
      Packet gaugePkt =
          new Packet(
              P12CombatReports.OP_DEADLY_GAUGE,
              new PacketWriter().u32(1702).u32(0).u32(50).toByteArray());

      // Dead state: all 3 must be blocked
      long floorRej0 = L008P12ReportGuard_PR1008.rejectedDeadFloorCount();
      long gaugeRej0 = L008P12ReportGuard_PR1008.rejectedDeadGaugeCount();
      require(!L008P12ReportGuard_PR1008.handle(null, session, addFloorPkt, buffs, null), "dead OP_ADD_FLOOR blocked");
      require(!L008P12ReportGuard_PR1008.handle(null, session, changeFloorPkt, buffs, null), "dead OP_CHANGE_FLOOR blocked");
      require(!L008P12ReportGuard_PR1008.handle(null, session, gaugePkt, buffs, null), "dead OP_DEADLY_GAUGE blocked");
      require(state.floorOpCount == 0, "dead floor ops must not increment floorOpCount");
      require(state.deadlyGauge == 0, "dead gauge op must not mutate deadlyGauge");
      require(
          L008P12ReportGuard_PR1008.rejectedDeadFloorCount() == floorRej0 + 2L,
          "rejectedDeadFloorCount must record both floor rejections");
      require(
          L008P12ReportGuard_PR1008.rejectedDeadGaugeCount() == gaugeRej0 + 1L,
          "rejectedDeadGaugeCount must record gauge rejection");

      // Whitelisted dead-state opcodes pass through
      boolean stageFailHandled =
          L008P12ReportGuard_PR1008.handle(
              null, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), buffs, null);
      require(stageFailHandled && state.stageFailed, "OP_STAGE_FAIL must pass through while dead");

      // Alive state: same packets succeed
      session.combatPlayerHp(1000.0);
      state.dead = false;
      require(L008AliveStateGate_PR1008.isSessionAlive(session), "revived session must pass alive gate");
      require(L008P12ReportGuard_PR1008.handle(null, session, addFloorPkt, buffs, null), "alive OP_ADD_FLOOR allowed");
      require(L008P12ReportGuard_PR1008.handle(null, session, changeFloorPkt, buffs, null), "alive OP_CHANGE_FLOOR allowed");
      require(L008P12ReportGuard_PR1008.handle(null, session, gaugePkt, buffs, null), "alive OP_DEADLY_GAUGE allowed");
      require(state.floorOpCount == 2, "alive floor ops must increment floorOpCount to 2");
      require(state.deadlyGauge == 50, "alive gauge op must update deadlyGauge to 50");
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static void verifyCase4RaidDamageProxy() throws Exception {
    Path dir = Files.createTempDirectory("l008-raid-");
    Path dbPath = dir.resolve("raid.db");
    Session attacker = new Session("l008-raid-sess", null, Stage.GAME);
    attacker.characterId(801);
    attacker.combatPlayerHp(0.0);
    P12CombatReports.stateOf(attacker).dead = true;

    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int raidSerial =
          RaidInstanceService.createRaid(dao, 801, 1001L, "RaidHero", "L008Raid", "RAID_01", 3);
      require(raidSerial > 0, "raid must be created");
      require(RaidInstanceService.startRaid(dao, raidSerial, 801, "2026-W52"), "raid must start");

      // Dead session -> blocked
      require(
          !L008RaidCombatLootProxy_PR1008.recordAliveRaidDamage(dao, raidSerial, attacker, 5000L),
          "dead attacker must not record raid damage");
      require(queryRaidDamage(db, raidSerial, 801) == 0L, "damage_dealt must stay 0 when dead");

      // Alive session but member_state = 0 -> blocked
      attacker.combatPlayerHp(2000.0);
      P12CombatReports.stateOf(attacker).dead = false;
      execSql(
          db,
          "UPDATE raid_member SET member_state=0 WHERE raid_serial="
              + raidSerial
              + " AND character_id=801");
      require(
          !L008RaidCombatLootProxy_PR1008.recordAliveRaidDamage(dao, raidSerial, attacker, 5000L),
          "member_state=0 must not record raid damage");
      require(
          queryRaidDamage(db, raidSerial, 801) == 0L,
          "damage_dealt must stay 0 when member_state=0");

      // Alive session and member_state = 1 -> allowed
      execSql(
          db,
          "UPDATE raid_member SET member_state=1 WHERE raid_serial="
              + raidSerial
              + " AND character_id=801");
      require(
          L008RaidCombatLootProxy_PR1008.recordAliveRaidDamage(dao, raidSerial, attacker, 12345L),
          "alive active raid member must record damage");
      require(
          queryRaidDamage(db, raidSerial, 801) == 12345L,
          "damage_dealt must equal 12345 for alive active member");
    } finally {
      P12CombatReports.clearState(attacker);
      deleteRecursively(dir);
    }
  }

  private static void verifyCase4PartyDamageAndDropProxy() {
    L008RaidCombatLootProxy_PR1008.clearDropLedger();
    PartyDungeonSync sync = new PartyDungeonSync();
    Session aliveA = new Session("l008-party-a", null, Stage.GAME);
    aliveA.characterId(901);
    aliveA.combatPlayerHp(1000.0);
    Session deadB = new Session("l008-party-b", null, Stage.GAME);
    deadB.characterId(902);
    deadB.combatPlayerHp(0.0);
    P12CombatReports.stateOf(deadB).dead = true;

    try {
      MemberSnapshot mA =
          new MemberSnapshot(901, 1901, "AliveA", 1, 60, 1000L, 1000L, 500, 500, "V1", true, false, "", 0L, 0, 0);
      MemberSnapshot mB =
          new MemberSnapshot(902, 1902, "DeadB", 1, 60, 0L, 1000L, 500, 500, "V1", true, false, "", 0L, 0, 0);
      PartySnapshot party =
          new PartySnapshot(
              55, "ROOM55", "L008Party", "R1", 1, STAGE, 1, 4, false, true,
              LootRule.ROUND_ROBIN, 901, "AliveA", false, 0, List.of(mA, mB), "");
      sync.beginRun(party, STAGE, "S1", 1, 0);
      sync.advanceWave(55, 1, Map.of(9001, 5000L));

      // Dead member B damage -> rejected
      PartyDungeonSync.MonsterHpSnapshot deadHit =
          L008RaidCombatLootProxy_PR1008.applyAlivePartyMonsterDamage(sync, 55, 9001, 1500L, deadB);
      require(deadHit == null, "dead party member damage must return null");
      require(sync.snapshot(55).monsters().get(9001).hp() == 5000L, "monster HP unchanged on dead hit");

      // Alive member A damage -> accepted
      PartyDungeonSync.MonsterHpSnapshot aliveHit =
          L008RaidCombatLootProxy_PR1008.applyAlivePartyMonsterDamage(sync, 55, 9001, 1000L, aliveA);
      require(aliveHit != null && aliveHit.hp() == 4000L, "alive party member damage must apply");

      Map<Integer, Session> sessions = Map.of(901, aliveA, 902, deadB);
      // Dead killer cannot assign drop
      require(
          L008RaidCombatLootProxy_PR1008.assignAlivePartyDrop(sync, 55, "drop-dead", "ITEM_1", 1, deadB, sessions) == null,
          "dead killer must not assign party drop");

      // Round-robin drops: slot 0 is 901 (alive), slot 1 is 902 (dead) -> both must assign to 901
      PartyDungeonSync.DropAssignment d1 =
          L008RaidCombatLootProxy_PR1008.assignAlivePartyDrop(sync, 55, "drop-1", "ITEM_1", 1, aliveA, sessions);
      PartyDungeonSync.DropAssignment d2 =
          L008RaidCombatLootProxy_PR1008.assignAlivePartyDrop(sync, 55, "drop-2", "ITEM_2", 1, aliveA, sessions);
      require(d1 != null && d1.ownerCharId() == 901, "first drop must belong to alive member 901");
      require(d2 != null && d2.ownerCharId() == 901, "second drop must skip dead member 902 and go to 901");
      PartyDungeonSync.DropAssignment d2Replay =
          L008RaidCombatLootProxy_PR1008.assignAlivePartyDrop(sync, 55, "drop-2", "ITEM_2", 1, aliveA, sessions);
      require(d2Replay != null && d2Replay.ownerCharId() == 901, "replayed drop must stay idempotent on 901");
    } finally {
      P12CombatReports.clearState(aliveA);
      P12CombatReports.clearState(deadB);
      L008RaidCombatLootProxy_PR1008.clearDropLedger();
    }
  }

  private static void verifyCase4SettlementClaimGuard() throws Exception {
    Path root = Files.createTempDirectory("l008-settlement-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("settlement.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 150, 0);
    GameContext ctx = null;
    Database db = null;
    Session session = new Session("l008-settle-sess", channel, Stage.GAME);
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedMinimalSettlementDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString(), solo);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      StageSettlementSync sync = new StageSettlementSync(ctx);
      StageSettlementDao dao = new StageSettlementDao(db);

      session.account("l008User");
      session.accountId(1L);
      session.characterId(1);
      session.villageEntry(false);
      session.currentStage(STAGE);
      session.dungeonDifficulty(1);
      session.combatSector("Sector02");
      session.dungeonRunId("run-l008-settle");

      var stats = new org.jfzr.balance.RunMetrics.Snapshot(3, 0, 0, 1200, "SS", "SS");
      dao.prepareOpen(1L, "run-l008-settle", STAGE, "NORMAL", "SS", 4, stats, null);

      // Dead state claim -> blocked + 3695 notice emitted + no reward claimed
      session.combatPlayerHp(0.0);
      P12CombatReports.stateOf(session).dead = true;
      byte[] claimPayload = new PacketWriter().u32(0).toByteArray();
      boolean deadClaim = L008SettlementClaimGuard_PR1008.claim(ctx, sync, session, claimPayload);
      require(!deadClaim, "dead session settlement claim must be rejected");
      require(
          scalar(db, "SELECT count(*) FROM stage_settlement_run WHERE run_id='run-l008-settle' AND claimed_at IS NOT NULL") == 0L,
          "dead claim must not mark settlement run claimed");
      require(
          scalar(db, "SELECT gold FROM game_character WHERE id=1") == 100L,
          "dead claim must not grant settlement gold");
      List<Integer> deadOpcodes = drainOpcodes(channel);
      require(
          deadOpcodes.contains(L008SettlementClaimGuard_PR1008.OP_SYSTEM_NOTICE),
          "dead claim must emit 3695 system notice");

      // Alive state claim -> allowed + reward granted
      session.combatPlayerHp(1000.0);
      P12CombatReports.stateOf(session).dead = false;
      boolean aliveClaim = L008SettlementClaimGuard_PR1008.claim(ctx, sync, session, claimPayload);
      require(aliveClaim, "alive session settlement claim must succeed");
      require(
          scalar(db, "SELECT count(*) FROM stage_settlement_run WHERE run_id='run-l008-settle' AND claimed_at IS NOT NULL") == 1L,
          "alive claim must commit claimed_at");
      require(
          scalar(db, "SELECT gold FROM game_character WHERE id=1") == 125L,
          "alive claim must grant 25 gold reward");
    } finally {
      P12CombatReports.clearState(session);
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static byte[] rebirthPoseBody(int serial, float x, float y, float z) {
    return new PacketWriter()
        .u32(serial)
        .f32(x).f32(y).f32(z)
        .f32(0.0F).f32(0.0F).f32(1.0F)
        .toByteArray();
  }

  private static byte[] addFloorNativeBody(
      int creator, int serial, String infoId,
      float px, float py, float pz, float dx, float dy, float dz, float duration) {
    return new PacketWriter()
        .u16(12769).u16(54659)
        .u32(creator).u32(serial)
        .u16(54126).u16(28574)
        .bytes(RoleListBuilder.wstr(infoId))
        .u32(0x1234)
        .u16(29266).u16(14652).u32(0)
        .f32(0.0F).f32(10.0F)
        .f32(px).f32(pz)
        .f32(5.0F)
        .u16(17938).u16(7199)
        .f32(px).f32(py).f32(pz)
        .f32(dx).f32(dy).f32(dz)
        .f32(1.0F).f32(1.0F).f32(1.0F)
        .u8(0)
        .f32(duration)
        .toByteArray();
  }

  private static byte[] changeFloorBody(
      int creator, int serial, float px, float py, float pz, float dx, float dy, float dz) {
    return new PacketWriter()
        .u32(0)
        .u32(creator)
        .u32(serial)
        .f32(px).f32(py).f32(pz)
        .f32(dx).f32(dy).f32(dz)
        .toByteArray();
  }

  private static long queryRaidDamage(Database db, int raidSerial, int characterId) throws Exception {
    return scalar(
        db,
        "SELECT damage_dealt FROM raid_member WHERE raid_serial="
            + raidSerial
            + " AND character_id="
            + characterId);
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Files.createDirectories(resources.resolve("Common/Script/Formula"));
    Files.writeString(
        resources.resolve("Common/Script/Formula/ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 10 + avgMultikill * 5 end\n");
  }

  private static void seedMinimalSettlementDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      StageSettlementMigration.createSettlementTables(s);
      for (String sql : List.of(
          "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT",
          "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN daily_time TEXT",
          "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, RecommandLevel TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, LinkedStageId TEXT, QuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, OverrideQuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)")) {
        s.execute(sql);
      }
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
      s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE + "','STAGE','Sector01','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','RuleL008','(8,12)','','','(18,0,0)')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector02','(20,0,0)','/Test/S2','true','')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + STAGE + "','NORMAL')");
      String goldRuleXml =
          "<Reward><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
              + "<Gold><Probability value=\"1\"/><AmountRange value=\"(25,25)\"/></Gold>"
              + "<Equipable><Probability value=\"0\"/></Equipable><DropInfos/></RandomDropInfo></Reward>";
      s.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('RuleL008','NORMAL','SS','" + goldRuleXml + "','test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')");
      s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l008User','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL008',1,10,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + STAGE + "','NORMAL',1,0,'TEST')");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int offset = 0;
          while (offset + 6 <= bytes.length) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
