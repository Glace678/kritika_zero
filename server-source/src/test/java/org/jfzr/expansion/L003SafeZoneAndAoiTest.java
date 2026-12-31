/* 【模块职责】逐项验证 L003SafeZoneGate 全部非安全态拦截、零脏写双检、L003PostCommitSync 战斗态清零、面板重推与双客户端城镇 AOI 广播。
 * 【上游入口与下游输出】独立运行于临时 SQLite 与 EmbeddedChannel，直接驱动 L003SafeZoneGate 与 L003PostCommitSync。
 * 【线程模型与不变量】单线程隔离库；不修改真实存档，测试结束清理 TradeEscrowBook 内存项并关闭批量写引擎。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更安全区拦截项、帧序或 AOI 广播逻辑后须全量重跑本测试。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.combat.SkillCast;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SafeZoneGate;
import org.jfzr.expansion.l003.L003SafeZoneGate.GuardedOutcome;
import org.jfzr.expansion.l003.L003SafeZoneGate.RejectReason;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.ActorClassCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleScenePlayerNativeCodec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L003SafeZoneAndAoiTest {
  private static int assertions = 0;

  private L003SafeZoneAndAoiTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l003-safe-zone-aoi-");
    Path dbPath = tempDir.resolve("l003.sqlite");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbPath, resDir);

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      seedSchemaAndCatalog(db);
      try (GameContext ctx = createGameContext(config, db)) {
        verifySafeZoneSessionRejects(db);
        verifySafeZoneTradeMutexAndToctou(db);
        verifySafeZoneAllCrossSystemTables(db);
        verifySafeZoneCoreTableFailClosed(tempDir);
        verifyPostCommitCombatCleanupSelfSyncAndTownAoi(ctx);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("L003_SAFE_ZONE_AND_AOI_OK assertions=" + assertions);
  }

  private static void verifySafeZoneSessionRejects(Database db) throws Exception {
    L003SafeZoneGate gate = new L003SafeZoneGate((cid, name) -> false);
    int cid = 101;

    // 1. Null / mismatched characterId
    assertRejectedZeroDirtyWrite(db, gate, null, cid, "HeroOne", RejectReason.INVALID_SESSION);

    // 2. Non-GAME stage
    EmbeddedChannel gwCh = new EmbeddedChannel();
    try {
      Session gwSession = new Session("s-gw", gwCh, Stage.GATEWAY);
      gwSession.characterId(cid);
      gwSession.villageEntry(true);
      gwSession.combatPlayerHp(500.0);
      assertRejectedZeroDirtyWrite(db, gate, gwSession, cid, "HeroOne", RejectReason.NOT_GAME_STAGE);
    } finally {
      gwCh.finishAndReleaseAll();
    }

    // 3. Inactive channel
    EmbeddedChannel closedCh = new EmbeddedChannel();
    Session closedSession = new SafeFixtureBuilder(closedCh, cid).build();
    closedCh.finishAndReleaseAll();
    assertRejectedZeroDirtyWrite(
        db, gate, closedSession, cid, "HeroOne", RejectReason.CHANNEL_INACTIVE);

    // 4. Not in village
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new SafeFixtureBuilder(ch, cid).build();
      s.villageEntry(false);
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.NOT_IN_VILLAGE);

      // 5. In dungeon run
      s.villageEntry(true);
      s.dungeonRunId("run-dungeon-42");
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.IN_DUNGEON_RUN);

      // 6. LoadingGate open
      s.dungeonRunId(null);
      s.gate().open("portal-loading");
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.LOADING_GATE_OPEN);
      s.gate().discard("test-clear");

      // 7. Dead / non-positive / non-finite HP rejected; town sentinel -1.0 allowed
      s.combatPlayerHp(0.0);
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.PLAYER_DEAD);
      s.combatPlayerHp(-10.0);
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.PLAYER_DEAD);
      s.combatPlayerHp(Double.NaN);
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.PLAYER_DEAD);
      s.combatPlayerHp(Double.POSITIVE_INFINITY);
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.PLAYER_DEAD);
      s.combatPlayerHp(Double.NEGATIVE_INFINITY);
      assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", RejectReason.PLAYER_DEAD);

      s.combatPlayerHp(-1.0);
      check(gate.checkSession(s, cid).allowed(), "主城默认 combatPlayerHp == -1.0 必须放行");
      GuardedOutcome<String> sentinelOk =
          gate.executeGuarded(db, s, cid, "HeroOne", conn -> "TOWN_SENTINEL_OK");
      check(sentinelOk.committed(), "主城默认 -1.0 HP 经 executeGuarded 必须放行");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifySafeZoneTradeMutexAndToctou(Database db) throws Exception {
    int cid = 101;
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new SafeFixtureBuilder(ch, cid).build();

      // Real TradeEscrowBook: CHAR_TO_TRADE
      Class<?> bookClass = Class.forName("org.jfzr.feature.TradeEscrowBook");
      Field charToTradeField = bookClass.getDeclaredField("CHAR_TO_TRADE");
      charToTradeField.setAccessible(true);
      Map<Integer, String> charToTrade = (Map<Integer, String>) charToTradeField.get(null);

      Field pendingField = bookClass.getDeclaredField("PENDING_BY_TARGET");
      pendingField.setAccessible(true);
      Map<String, String> pendingByTarget = (Map<String, String>) pendingField.get(null);

      L003SafeZoneGate defaultGate = new L003SafeZoneGate();
      charToTrade.put(cid, "trade-active-1");
      try {
        assertRejectedZeroDirtyWrite(
            db, defaultGate, s, cid, "HeroOne", RejectReason.TRADE_ACTIVE_OR_PENDING);
      } finally {
        charToTrade.remove(cid, "trade-active-1");
      }

      // Real TradeEscrowBook: PENDING_BY_TARGET (explicit name + blank/null name DB lookup)
      pendingByTarget.put("HeroOne", "trade-pending-2");
      try {
        assertRejectedZeroDirtyWrite(
            db, defaultGate, s, cid, "HeroOne", RejectReason.TRADE_ACTIVE_OR_PENDING);
        assertRejectedZeroDirtyWrite(
            db, defaultGate, s, cid, null, RejectReason.TRADE_ACTIVE_OR_PENDING);
        assertRejectedZeroDirtyWrite(
            db, defaultGate, s, cid, "   ", RejectReason.TRADE_ACTIVE_OR_PENDING);
      } finally {
        pendingByTarget.remove("HeroOne", "trade-pending-2");
      }

      // Persistent trade_sessions PENDING target_name lookup when characterName is null/blank
      execSql(
          db,
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,created_at,updated_at) "
              + "VALUES ('p2p-1',202,0,'HeroOne','PENDING',1,1)");
      try {
        assertRejectedZeroDirtyWrite(
            db, defaultGate, s, cid, null, RejectReason.TRADE_ACTIVE_OR_PENDING);
        assertRejectedZeroDirtyWrite(
            db, defaultGate, s, cid, "", RejectReason.TRADE_ACTIVE_OR_PENDING);
      } finally {
        execSql(db, "DELETE FROM trade_sessions WHERE trade_id='p2p-1'");
      }

      // TOCTOU double-check: passes pre-check (call 1 = false), blocked inside BEGIN IMMEDIATE (call 2 = true)
      AtomicInteger calls = new AtomicInteger(0);
      L003SafeZoneGate toctouGate =
          new L003SafeZoneGate((c, name) -> calls.incrementAndGet() >= 2);
      assertRejectedZeroDirtyWrite(
          db, toctouGate, s, cid, "HeroOne", RejectReason.TRADE_ACTIVE_OR_PENDING);
      check(calls.get() == 2, "双检必须执行 2 次（事务前 + BEGIN IMMEDIATE 内）");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifySafeZoneAllCrossSystemTables(Database db) throws Exception {
    int cid = 101;
    L003SafeZoneGate gate = new L003SafeZoneGate((c, name) -> false);
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new SafeFixtureBuilder(ch, cid).build();

      List<TableCase> cases =
          List.of(
              new TableCase(
                  "INSERT INTO pvp_match_queue(character_id,player_name,mode,rating,status,queued_at) "
                      + "VALUES (101,'HeroOne','1V1',1500,'QUEUED',1)",
                  "DELETE FROM pvp_match_queue WHERE character_id=101",
                  RejectReason.PVP_MATCH_QUEUE),
              new TableCase(
                  "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index) "
                      + "VALUES (1,101,'HeroOne',0,0)",
                  "DELETE FROM pvp_room_member WHERE character_id=101",
                  RejectReason.PVP_ROOM_MEMBER),
              new TableCase(
                  "INSERT INTO pvp_room_watcher(room_serial,character_id,player_name,joined_at) "
                      + "VALUES (1,101,'HeroOne',1)",
                  "DELETE FROM pvp_room_watcher WHERE character_id=101",
                  RejectReason.PVP_ROOM_WATCHER),
              new TableCase(
                  "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,updated_at) "
                      + "VALUES (1,101,'HeroOne','REGISTERED',1)",
                  "DELETE FROM pvp_tournament_entry WHERE character_id=101",
                  RejectReason.PVP_TOURNAMENT_ENTRY),
              new TableCase(
                  "INSERT INTO pvp_guild_siege_entry(zone_index,guild_id,character_id,player_name,state,updated_at) "
                      + "VALUES (1,9,101,'HeroOne','JOINED',1)",
                  "DELETE FROM pvp_guild_siege_entry WHERE character_id=101",
                  RejectReason.PVP_GUILD_SIEGE_ENTRY),
              new TableCase(
                  "INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) "
                      + "VALUES (101,1,1,0,'READY')",
                  "DELETE FROM p14_auto_seat WHERE character_id=101",
                  RejectReason.AUTO_BATTLE_SEAT),
              new TableCase(
                  "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,level,joined_at) "
                      + "VALUES (1,101,1,'HeroOne',1,60,1)",
                  "DELETE FROM raid_member WHERE character_id=101",
                  RejectReason.RAID_MEMBER),
              new TableCase(
                  "INSERT INTO raid_join_requester(raid_serial,character_id,account_id,player_name,region_id,level,class_type,requested_at) "
                      + "VALUES (1,101,1,'HeroOne','R1',60,1,1)",
                  "DELETE FROM raid_join_requester WHERE character_id=101",
                  RejectReason.RAID_JOIN_REQUESTER),
              new TableCase(
                  "INSERT INTO minigame_player(match_id,character_id,player_name,updated_at) "
                      + "VALUES (1,101,'HeroOne',1)",
                  "DELETE FROM minigame_player WHERE character_id=101",
                  RejectReason.MINIGAME_PLAYER),
              new TableCase(
                  "INSERT INTO auction_listings(listing_id,seller_id,status) VALUES (1,101,'ACTIVE')",
                  "DELETE FROM auction_listings WHERE listing_id=1",
                  RejectReason.AUCTION_LISTING_ACTIVE),
              new TableCase(
                  "INSERT INTO auction_bids(bid_id,listing_id,bidder_id,status) VALUES (1,1,101,'ACTIVE')",
                  "DELETE FROM auction_bids WHERE bid_id=1",
                  RejectReason.AUCTION_BID_ACTIVE),
              new TableCase(
                  "INSERT INTO p12_special_attack_session(character_id,state,updated_at) "
                      + "VALUES (101,'ACTIVATED',1)",
                  "DELETE FROM p12_special_attack_session WHERE character_id=101",
                  RejectReason.SPECIAL_ATTACK_ACTIVE),
              new TableCase(
                  "INSERT INTO p12_special_attack_session(character_id,state,updated_at) "
                      + "VALUES (101,'STARTED',1)",
                  "DELETE FROM p12_special_attack_session WHERE character_id=101",
                  RejectReason.SPECIAL_ATTACK_ACTIVE),
              new TableCase(
                  "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,state,updated_at) "
                      + "VALUES ('escrow-1',101,202,100,0,'OPEN',1)",
                  "DELETE FROM p12_trade_escrow WHERE trade_id='escrow-1'",
                  RejectReason.TRADE_ACTIVE_OR_PENDING),
              new TableCase(
                  "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,state,updated_at) "
                      + "VALUES ('escrow-2',202,101,0,50,'LOCKED',1)",
                  "DELETE FROM p12_trade_escrow WHERE trade_id='escrow-2'",
                  RejectReason.TRADE_ACTIVE_OR_PENDING),
              new TableCase(
                  "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,item_row_id,grade,durability,origin_uid,tab,origin_slot) "
                      + "VALUES (1,101,88001,'SWORD',1,500,999999,1,'RARE',100.0,88001,0,0)",
                  "DELETE FROM economy_auction_escrow WHERE oid=1",
                  RejectReason.AUCTION_ESCROW_ACTIVE),
              new TableCase(
                  "INSERT INTO p12_party_roster(party_id,leader_id,members_csv,mode,minigame_score,state,updated_at) "
                      + "VALUES ('party-1',101,'101,202','PARTY',0,'OPEN',1)",
                  "DELETE FROM p12_party_roster WHERE party_id='party-1'",
                  RejectReason.PARTY_ROSTER_ACTIVE),
              new TableCase(
                  "INSERT INTO p12_party_roster(party_id,leader_id,members_csv,mode,minigame_score,state,updated_at) "
                      + "VALUES ('party-2',202,'202, 101, 303','PARTY',0,'OPEN',1)",
                  "DELETE FROM p12_party_roster WHERE party_id='party-2'",
                  RejectReason.PARTY_ROSTER_ACTIVE),
              new TableCase(
                  "INSERT INTO l025_party_maze_run_lock(run_id,party_serial,stage_id,maze_step,branch_stage_id,boss_sector_id,initial_sector_id,affix_buffs,member_ids,status) "
                      + "VALUES ('maze-1',10,'STG_MAZE',1,'STG_MAZE','BOSS','S1','AFFIX','202,101','ACTIVE')",
                  "DELETE FROM l025_party_maze_run_lock WHERE run_id='maze-1'",
                  RejectReason.PARTY_MAZE_LOCK_ACTIVE),
              new TableCase(
                  "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted) "
                      + "VALUES (501,101,1,'t','m',1,0,'',0,0,0,0);"
                      + "INSERT INTO mail_attachments(attach_id,mail_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,tab,origin_slot,state) "
                      + "VALUES (601,501,99001,99001,'RING',1,'RARE',100.0,1,0,0,'HELD')",
                  "DELETE FROM mail_attachments WHERE attach_id=601; DELETE FROM track2_mail WHERE id=501",
                  RejectReason.MAIL_ATTACHMENT_HELD));

      // Active parent-state rows for minigame_match & raid_instance must reject
      execSql(db, "INSERT INTO minigame_match(match_id,party_id,mode_type,board_index,state) VALUES (1,'p1',1,0,'PLAYING')");
      execSql(db, "INSERT INTO raid_instance(raid_serial,title,region_id,leader_id,leader_account_id,state,created_at,updated_at) VALUES (1,'R','R1',101,1,'IN_PROGRESS',1,1)");
      try {
        for (TableCase tc : cases) {
          execSqlStatements(db, tc.insertSql());
          try {
            assertRejectedZeroDirtyWrite(db, gate, s, cid, "HeroOne", tc.reason());
          } finally {
            execSqlStatements(db, tc.cleanupSql());
          }
        }
      } finally {
        execSql(db, "DELETE FROM minigame_match WHERE match_id=1");
        execSql(db, "DELETE FROM raid_instance WHERE raid_serial=1");
      }

      // Non-blocking historical / terminal rows must be allowed
      execSql(db, "INSERT INTO auction_listings(listing_id,seller_id,status) VALUES (2,101,'SOLD')");
      execSql(db, "INSERT INTO auction_bids(bid_id,listing_id,bidder_id,status) VALUES (2,2,101,'OUTBID')");
      execSql(db, "INSERT INTO p12_special_attack_session(character_id,state,updated_at) VALUES (101,'IDLE',1)");
      execSql(db, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,updated_at) VALUES (10,101,'HeroOne','CANCELLED',1)");
      execSql(db, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,updated_at) VALUES (11,101,'HeroOne','ELIMINATED',1)");
      execSql(db, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,updated_at) VALUES (12,101,'HeroOne','WINNER',1)");
      execSql(db, "INSERT INTO pvp_guild_siege_entry(zone_index,guild_id,character_id,player_name,state,updated_at) VALUES (10,9,101,'HeroOne','LEFT',1)");
      execSql(db, "INSERT INTO pvp_guild_siege_entry(zone_index,guild_id,character_id,player_name,state,updated_at) VALUES (11,9,101,'HeroOne','KICKED',1)");
      execSql(db, "INSERT INTO minigame_match(match_id,party_id,mode_type,board_index,state) VALUES (20,'p20',1,0,'ENDED')");
      execSql(db, "INSERT INTO minigame_player(match_id,character_id,player_name,updated_at) VALUES (20,101,'HeroOne',1)");
      execSql(db, "INSERT INTO raid_instance(raid_serial,title,region_id,leader_id,leader_account_id,state,created_at,updated_at) VALUES (20,'R20','R1',101,1,'CLEARED',1,1)");
      execSql(db, "INSERT INTO raid_instance(raid_serial,title,region_id,leader_id,leader_account_id,state,created_at,updated_at) VALUES (21,'R21','R1',101,1,'FAILED',1,1)");
      execSql(db, "INSERT INTO raid_instance(raid_serial,title,region_id,leader_id,leader_account_id,state,created_at,updated_at) VALUES (22,'R22','R1',101,1,'DISBANDED',1,1)");
      execSql(db, "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,level,joined_at) VALUES (20,101,1,'HeroOne',1,60,1)");
      execSql(db, "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,level,joined_at) VALUES (21,101,1,'HeroOne',1,60,1)");
      execSql(db, "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,level,joined_at) VALUES (22,101,1,'HeroOne',1,60,1)");
      execSql(db, "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,state,updated_at) VALUES ('escrow-done',101,202,100,0,'COMMITTED',1)");
      execSql(db, "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,state,updated_at) VALUES ('escrow-rb',202,101,0,50,'ROLLED_BACK',1)");
      execSql(db, "INSERT INTO p12_party_roster(party_id,leader_id,members_csv,mode,minigame_score,state,updated_at) VALUES ('party-done',101,'101','PARTY',0,'DISBANDED',1)");
      execSql(db, "INSERT INTO p12_party_roster(party_id,leader_id,members_csv,mode,minigame_score,state,updated_at) VALUES ('party-other',202,'1010,202','PARTY',0,'OPEN',1)");
      execSql(db, "INSERT INTO l025_party_maze_run_lock(run_id,party_serial,stage_id,maze_step,branch_stage_id,boss_sector_id,initial_sector_id,affix_buffs,member_ids,status) VALUES ('maze-done',11,'STG',1,'STG','B','S1','','101','COMPLETED')");
      execSql(db, "INSERT INTO l025_party_maze_run_lock(run_id,party_serial,stage_id,maze_step,branch_stage_id,boss_sector_id,initial_sector_id,affix_buffs,member_ids,status) VALUES ('maze-other',12,'STG',1,'STG','B','S1','','1010,2101','ACTIVE')");
      execSql(db, "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted) VALUES (502,101,1,'t','m',1,0,'',0,0,0,0)");
      execSql(db, "INSERT INTO mail_attachments(attach_id,mail_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,tab,origin_slot,state) VALUES (602,502,99002,99002,'RING',1,'RARE',100.0,1,0,0,'CLAIMED')");

      GuardedOutcome<String> ok =
          gate.executeGuarded(
              db,
              s,
              cid,
              "HeroOne",
              conn -> {
                try (PreparedStatement ps =
                    conn.prepareStatement("UPDATE game_character SET level = level + 1 WHERE id = ?")) {
                  ps.setInt(1, cid);
                  ps.executeUpdate();
                }
                return "COMMITTED";
              });
      check(ok.committed() && ok.decision().errorCode() == 0, "安全区合规状态与历史终态必须放行提交");
      check("COMMITTED".equals(ok.value()), "放行后写事务回调应返回提交值");
      check(readInt(db, "SELECT level FROM game_character WHERE id=101") == 61, "合法提交应持久化生效");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifySafeZoneCoreTableFailClosed(Path tempDir) throws Exception {
    Path emptyDbPath = tempDir.resolve("empty-core.sqlite");
    L003SafeZoneGate gate = new L003SafeZoneGate((c, name) -> false);
    EmbeddedChannel ch = new EmbeddedChannel();
    try (Database emptyDb = new Database(emptyDbPath.toString())) {
      Session s = new SafeFixtureBuilder(ch, 101).build();
      GuardedOutcome<String> outcome =
          gate.executeGuarded(emptyDb, s, 101, "HeroOne", conn -> "SHOULD_NOT_RUN");
      check(!outcome.committed(), "缺失核心表 game_character 时必须 fail-closed 拒单");
      check(
          outcome.decision().reason() == RejectReason.CORE_SCHEMA_MISSING,
          "缺失 game_character 预期返回 CORE_SCHEMA_MISSING，实际=" + outcome.decision().reason());
    } finally {
      ch.finishAndReleaseAll();
      Files.deleteIfExists(emptyDbPath);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyPostCommitCombatCleanupSelfSyncAndTownAoi(GameContext ctx)
      throws Exception {
    Database db = ctx.database();
    long acc1 = ctx.accounts().findOrCreate("l003_main", "").id();
    long acc2 = ctx.accounts().findOrCreate("l003_peer", "").id();
    CharacterDao.Character mainChar = ctx.characters().create(acc1, 0, "MainHero", 1);
    CharacterDao.Character peerChar = ctx.characters().create(acc2, 0, "TownPeer", 1);
    int mainCid = Math.toIntExact(mainChar.id());
    int peerCid = Math.toIntExact(peerChar.id());

    // Seed an equipped old-class weapon, then simulate post-commit state: class_id=2 (BERSERKER) & unequipped weapon
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,grade,durability,enhance_level,tab) "
            + "VALUES (7001,"
            + mainCid
            + ",0,0,90001,'OLD_WARRIOR_SWORD',1,1,1,'RARE',100.0,7,0)");
    execSql(
        db,
        "INSERT OR REPLACE INTO item_detail(equip_id,item_def_id,item_level,grade,equip_category,equip_part,attack_power,uid_lo,uid_mid,uid_hi) "
            + "VALUES (1001,'OLD_WARRIOR_SWORD',60,'RARE','WEAPON','WEAPON',350.0,90001,0,0)");
    execSql(
        db,
        "INSERT OR REPLACE INTO character_equipment(character_id,slot,equip_id,source,instance_id) "
            + "VALUES ("
            + mainCid
            + ",'MAIN_WEAPON',1001,'test',7001)");

    EmbeddedChannel mainCh = new EmbeddedChannel();
    EmbeddedChannel peerSameCh = new EmbeddedChannel();
    EmbeddedChannel peerOtherSectorCh = new EmbeddedChannel();
    EmbeddedChannel peerClosedCh = new EmbeddedChannel();
    EmbeddedChannel peerBrokenCh =
        new EmbeddedChannel() {
          @Override
          public io.netty.channel.ChannelFuture write(Object msg) {
            if (msg instanceof ByteBuf buf) {
              buf.release();
            }
            throw new IllegalStateException("simulated peer disconnect failure");
          }

          @Override
          public io.netty.channel.ChannelFuture writeAndFlush(Object msg) {
            if (msg instanceof ByteBuf buf) {
              buf.release();
            }
            throw new IllegalStateException("simulated peer disconnect failure");
          }
        };

    try {
      Session mainSession =
          buildTownSession(ctx, mainCh, "main-1", "l003_main", acc1, mainChar, 5001, "TownA", "Square", 10f, 10f);
      Session peerSame =
          buildTownSession(ctx, peerSameCh, "peer-same", "l003_peer", acc2, peerChar, 5002, "TownA", "Square", 20f, 10f);
      Session peerOtherSector =
          buildTownSession(ctx, peerOtherSectorCh, "peer-sec2", "l003_peer", acc2, peerChar, 5003, "TownA", "Market", 20f, 10f);
      Session peerClosed =
          buildTownSession(ctx, peerClosedCh, "peer-closed", "l003_peer", acc2, peerChar, 5004, "TownA", "Square", 20f, 10f);
      Session peerBroken =
          buildTownSession(ctx, peerBrokenCh, "peer-broken", "l003_peer", acc2, peerChar, 5005, "TownA", "Square", 20f, 10f);

      // Capture pre-change equipment snapshot & actor payload (WARRIOR)
      EquipmentSnapshot beforeEquip = ctx.equipment().snapshot(mainCid);
      check(!beforeEquip.items().isEmpty(), "切职前应有已穿戴旧职业武器");
      // 补齐 PlayerStatusCalculator 计算出的全部属性键元数据，使 RoleBusinessFrames 编帧完整
      var calcKeys =
          ctx.playerStatuses().calculate("WARRIOR", 1, beforeEquip).values().keySet();
      try (Connection c = db.open();
          var ps =
              c.prepareStatement(
                  "INSERT OR IGNORE INTO role_protocol_status_type(status_key, status_type) VALUES (?, 'Float')")) {
        for (String key : calcKeys) {
          ps.setString(1, key);
          ps.executeUpdate();
        }
      }
      mainSession.equipmentSnapshot(beforeEquip);
      mainSession.actorStatusPublishedRevision("stale-rev-before-class-change");

      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      byte[] oldActorPayload =
          frames.scenePlayer(frames.snapshot("l003_main", mainChar, true), mainSession.sceneIdentity()).body();

      // Populate dirty combat state before commit
      StageRoom room = mainSession.stageRoom();
      StageCombatState combat = room.combat();
      populateDirtyCombatState(combat, mainSession);

      long nowMs = 1_700_000_000_000L;
      BuffTickScheduler buffScheduler = new BuffTickScheduler(null, null);
      buffScheduler.applyBuff(
          mainSession.playerSerial(),
          mainSession.playerSerial(),
          new BuffTickScheduler.BuffSpec("OLD_WARRIOR_BUFF", "COMBAT", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of("AttackPower", 100.0), true, false),
          nowMs);
      buffScheduler.applyBuff(
          mainSession.playerSerial(),
          mainSession.playerSerial(),
          new BuffTickScheduler.BuffSpec("OLD_GLOBAL_BUFF", "AURA", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of(), true, true),
          nowMs);
      buffScheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              mainSession.playerSerial(), 901, "OLD_FLOOR", 0f, 0f, 0f, 0f, 0f, 1f, nowMs + 10_000L, true));
      Phase8GameplayRouter.setServerAwakeningGauge(mainCid, 500L);
      execSql(
          db,
          "INSERT OR REPLACE INTO p12_special_attack_session(character_id,state,target_serial,gauge_value,activated_at_ms,expires_at_ms,cooldown_until_ms,trigger_count,updated_at) "
              + "VALUES ("
              + mainCid
              + ",'ACTIVATED',99,200,"
              + nowMs
              + ","
              + (nowMs + 15_000L)
              + ",0,1,"
              + nowMs
              + ")");

      // Simulate committed class change & unequip old weapon in DB
      execSql(db, "UPDATE game_character SET class_id = 2 WHERE id = " + mainCid);
      execSql(db, "UPDATE character_inventory SET equipped = 0 WHERE character_id = " + mainCid);
      execSql(db, "DELETE FROM character_equipment WHERE character_id = " + mainCid);

      // Register AOI grid & VillagePositionStream
      SpatialAoiGrid.Scenes aoi = new SpatialAoiGrid.Scenes();
      aoi.update(mainSession);
      aoi.update(peerSame);
      aoi.update(peerOtherSector);
      aoi.update(peerClosed);
      aoi.update(peerBroken);
      peerClosedCh.close();

      VillagePositionStream positionStream =
          new VillagePositionStream(ctx.sessions(), ctx::sendPacket, System::nanoTime, 10.0);

      // Execute L003PostCommitSync
      L003PostCommitSync.SyncRequest req =
          new L003PostCommitSync.SyncRequest(
              "WARRIOR",
              "BERSERKER",
              20,
              35,
              List.of("SK_OLD_SLASH"),
              List.of("SK_NEW_RAGE"),
              List.of(1),
              Map.of(1, "SK_NEW_RAGE"),
              0,
              new byte[] {1, 2, 3, 4},
              true,
              oldActorPayload,
              buffScheduler,
              aoi,
              positionStream,
              nowMs);

      L003PostCommitSync.SyncResult result = L003PostCommitSync.afterCommit(ctx, mainSession, req);

      // 1. Assert combat state zero residue
      assertCombatStateZeroResidue(combat, buffScheduler, mainSession, mainCid, db, nowMs);
      check(result.detachedBuffs() == 2, "应清理 2 个旧职业 Buff（含 global）");
      check(result.removedFloors() == 1, "应清理 1 个旧职业地板效果");
      check(result.specialAttackReset(), "应重置激活态 p12_special_attack_session");

      // 2. Assert ActorClassCodec.promotedClass updated actor payload
      check(result.promotedActorPayload() != null, "应返回更新后的 Actor 载荷");
      check(
          ActorClassCodec.classTypeOffset(result.promotedActorPayload(), "BERSERKER") >= 0,
          "更新后的 Actor 载荷必须包含新职业 BERSERKER");
      check(
          ActorClassCodec.classTypeOffset(result.promotedActorPayload(), "WARRIOR") < 0,
          "更新后的 Actor 载荷不得残留旧职业 WARRIOR");

      // 3. Assert self frames & status bundle 0x221A & refreshed equipmentSnapshot
      check(mainSession.equipmentSnapshot().items().isEmpty(), "卸装后会话 equipmentSnapshot 必须刷新为空");
      check(
          mainSession.actorStatusPublishedRevision() != null
              && !"stale-rev-before-class-change".equals(mainSession.actorStatusPublishedRevision()),
          "面板缓存修订号必须失效并重新发布");

      List<Packet> selfPackets = drain(mainCh);
      List<Integer> selfOpcodes = selfPackets.stream().map(Packet::opcode).toList();
      check(selfOpcodes.contains(0x2465), "本机应收到 0x2465 职业/SP 帧");
      check(selfOpcodes.contains(0xFE35), "本机应收到 0xFE35 技能重置帧");
      check(selfOpcodes.contains(0x1AA5), "本机应收到 0x1AA5 技能等级帧");
      check(selfOpcodes.contains(0x187B), "本机应收到 0x187B 快捷栏帧");
      check(selfOpcodes.contains(0xED8C), "本机应收到 0xED8C 扣券帧");
      check(selfOpcodes.contains(56648), "卸装后本机应收到 WearSync 外观帧");
      check(selfOpcodes.contains(0x221A), "本机必须收到全量面板重推 0x221A");

      // 4. Assert AOI broadcast to same-town peer, filtering, and broken-peer isolation
      check(result.aoiNotifiedPeers() == 1, "同村同分线正常邻近玩家通知数应为 1，实际=" + result.aoiNotifiedPeers());
      check(result.aoiFailedPeers() == 1, "异常断线 peer 应被隔离计数为 1，实际=" + result.aoiFailedPeers());

      List<Packet> peerPackets = drain(peerSameCh);
      check(peerPackets.size() == 3, "同村邻近 peer 必须收到 3 帧（0xF7C0 + 0x5EEB + 0x0F20），实际=" + peerPackets.size());
      check(peerPackets.get(0).opcode() == 0xF7C0, "AOI 第 1 帧必须为 0xF7C0 销毁帧");
      check(peerPackets.get(1).opcode() == 0x5EEB, "AOI 第 2 帧必须为 0x5EEB(otherPlayer) 实体重建帧");
      check(peerPackets.get(2).opcode() == 0x0F20, "AOI 第 3 帧必须为 0x0F20 位置同步帧");

      NativeWireCodec.Decoded decodedOther =
          org.jfzr.protocol.RoleOtherPlayerNativeCodec.decode(peerPackets.get(1).body());
      Map<String, Object> otherPlayer = (Map<String, Object>) decodedOther.values().get("Player");
      check("BERSERKER".equals(otherPlayer.get("ClassType")), "AOI 0x5EEB 必须携带新职业 BERSERKER");
      check(
          !new String(peerPackets.get(1).body(), java.nio.charset.StandardCharsets.UTF_16LE)
              .contains("WARRIOR"),
          "AOI 0x5EEB 不得残留旧职业 WARRIOR");
      List<?> equipItems = (List<?>) decodedOther.values().get("MinimumEquipRenderInfos");
      check(equipItems == null || equipItems.isEmpty(), "AOI 0x5EEB 卸装后不应残留旧职业武器外观");

      check(drain(peerOtherSectorCh).isEmpty(), "不同分线/区域 peer 不得收到 AOI 广播");
      check(drain(peerClosedCh).isEmpty(), "已断线 peer 不得收到 AOI 广播");
    } finally {
      mainCh.finishAndReleaseAll();
      peerSameCh.finishAndReleaseAll();
      peerOtherSectorCh.finishAndReleaseAll();
      peerClosedCh.finishAndReleaseAll();
      peerBrokenCh.finishAndReleaseAll();
    }
  }

  private static Session buildTownSession(
      GameContext ctx,
      EmbeddedChannel channel,
      String id,
      String account,
      long accountId,
      CharacterDao.Character character,
      int serial,
      String stage,
      String sector,
      float x,
      float z) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    session.selectCharacter(character);
    session.playerSerial(serial);
    session.villageEntry(true);
    session.identityFrameSent(true);
    session.currentStage(stage);
    session.combatSector(sector);
    session.scenePosition(new float[] {x, 0f, z});
    session.sceneDirection(new float[] {0f, 0f, 1f});
    session.combatPlayerHp(1000.0);
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            serial, 1, 1, "player", x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, 7, false, true));
    ctx.sessions().add(session);
    return session;
  }

  @SuppressWarnings("unchecked")
  private static void populateDirtyCombatState(StageCombatState combat, Session owner)
      throws Exception {
    combat.statusEffect("OLD_CLASS_MOD", Map.of("AttackPower", 250.0), Long.MAX_VALUE);
    Field cooldownsField = StageCombatState.class.getDeclaredField("skillCooldownReadyMs");
    cooldownsField.setAccessible(true);
    ((Map<Long, Long>) cooldownsField.get(combat)).put(12345L, Long.MAX_VALUE);

    Field castsField = StageCombatState.class.getDeclaredField("casts");
    castsField.setAccessible(true);
    SkillCast casts = (SkillCast) castsField.get(combat);
    Field exGaugeField = SkillCast.class.getDeclaredField("exGauge");
    exGaugeField.setAccessible(true);
    exGaugeField.setDouble(casts, 300.0);
    Field exOwnerField = SkillCast.class.getDeclaredField("exGaugeOwner");
    exOwnerField.setAccessible(true);
    exOwnerField.setInt(casts, owner.characterId());

    Field blessingsField = StageCombatState.class.getDeclaredField("blessings");
    blessingsField.setAccessible(true);
    blessingsField.set(combat, new SkillBlessings(combat, owner));
  }

  @SuppressWarnings("unchecked")
  private static void assertCombatStateZeroResidue(
      StageCombatState combat,
      BuffTickScheduler buffScheduler,
      Session session,
      int cid,
      Database db,
      long nowMs)
      throws Exception {
    Field cooldownsField = StageCombatState.class.getDeclaredField("skillCooldownReadyMs");
    cooldownsField.setAccessible(true);
    check(((Map<?, ?>) cooldownsField.get(combat)).isEmpty(), "skillCooldownReadyMs 残留必须为 0");

    Field modifiersField = StageCombatState.class.getDeclaredField("modifiers");
    modifiersField.setAccessible(true);
    CombatModifiers modifiers = (CombatModifiers) modifiersField.get(combat);
    Map<String, Double> applied = modifiers.apply(Map.of("AttackPower", 10.0), nowMs);
    check(Double.valueOf(10.0).equals(applied.get("AttackPower")), "modifiers 残留必须为 0");

    Field castsField = StageCombatState.class.getDeclaredField("casts");
    castsField.setAccessible(true);
    SkillCast casts = (SkillCast) castsField.get(combat);
    check(casts.exGauge(cid) == 0.0, "casts.reset() 后 exGauge 必须清零");

    check(
        buffScheduler.activeBuffs(session.playerSerial(), nowMs).isEmpty(),
        "BuffTickScheduler 活跃 Buff 残留必须为 0");
    long remainingFloors =
        buffScheduler.activeFloors(nowMs).stream()
            .filter(f -> f.ownerSerial() == session.playerSerial())
            .count();
    check(remainingFloors == 0L, "BuffTickScheduler 地板效果残留必须为 0");

    check(Phase8GameplayRouter.serverAwakeningGauge(cid) == 0L, "觉醒槽内存态残留必须为 0");
    String saState =
        readString(db, "SELECT state FROM p12_special_attack_session WHERE character_id=" + cid);
    check("IDLE".equals(saState), "p12_special_attack_session 必须重置为 IDLE，实际=" + saState);
  }

  private static void assertRejectedZeroDirtyWrite(
      Database db,
      L003SafeZoneGate gate,
      Session session,
      int cid,
      String charName,
      RejectReason expected)
      throws Exception {
    int beforeClass = readInt(db, "SELECT class_id FROM game_character WHERE id=" + cid);
    int beforeLevel = readInt(db, "SELECT level FROM game_character WHERE id=" + cid);
    GuardedOutcome<String> outcome =
        gate.executeGuarded(
            db,
            session,
            cid,
            charName,
            conn -> {
              try (PreparedStatement ps =
                  conn.prepareStatement(
                      "UPDATE game_character SET class_id = 99, level = 999 WHERE id = ?")) {
                ps.setInt(1, cid);
                ps.executeUpdate();
              }
              return "SHOULD_NOT_COMMIT";
            });
    check(!outcome.committed(), "非安全态必须拒单: " + expected);
    check(outcome.decision().errorCode() != 0, "拒单必须返回非零错误码: " + expected);
    check(
        outcome.decision().reason() == expected,
        "预期拒单原因=" + expected + " 实际=" + outcome.decision().reason());
    check(
        readInt(db, "SELECT class_id FROM game_character WHERE id=" + cid) == beforeClass,
        "拒单后 class_id 不得发生脏写: " + expected);
    check(
        readInt(db, "SELECT level FROM game_character WHERE id=" + cid) == beforeLevel,
        "拒单后 level 不得发生脏写: " + expected);
  }

  private record TableCase(String insertSql, String cleanupSql, RejectReason reason) {}

  private static final class SafeFixtureBuilder {
    private final EmbeddedChannel channel;
    private final int cid;

    SafeFixtureBuilder(EmbeddedChannel channel, int cid) {
      this.channel = channel;
      this.cid = cid;
    }

    Session build() {
      Session s = new Session("safe-" + cid, channel, Stage.GAME);
      s.characterId(cid);
      s.playerSerial(cid);
      s.villageEntry(true);
      s.dungeonRunId(null);
      s.combatPlayerHp(1000.0);
      return s;
    }
  }

  private static void seedSchemaAndCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
              + "ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT, "
              + "DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0, "
              + "DefaultActionList TEXT, DefaultAction TEXT, DefaultStage TEXT, "
              + "EquipCategories TEXT DEFAULT 'WEAPON', BaseStatusId TEXT DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,ActionListId,StageDefaultActionId,VillageDefaultActionId,DefaultCustomizing_SelectedSkinColorIndex,DefaultActionList,DefaultAction,DefaultStage,EquipCategories,BaseStatusId) VALUES "
              + "(1,'WARRIOR','1','WarriorActionList','Stand','Stand',0,'WarriorActionList','Stand','TownA','WEAPON',''),"
              + "(2,'BERSERKER','2','BerserkerActionList','Stand','Stand',0,'BerserkerActionList','Stand','TownA','WEAPON','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData ("
              + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment ("
              + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,"
              + "source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + "instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail ("
              + "equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,"
              + "name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,"
              + "equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,"
              + "attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,"
              + "note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER NOT NULL,kind TEXT NOT NULL,"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
              + "PRIMARY KEY(instance_id,kind,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status("
              + "level INTEGER NOT NULL,status_key TEXT NOT NULL,factor REAL NOT NULL,"
              + "source TEXT NOT NULL,PRIMARY KEY(level,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_status_by_level("
              + "level INTEGER PRIMARY KEY,attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config("
              + "equip_id INTEGER PRIMARY KEY,panel_attack_power REAL NOT NULL,"
              + "source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment_visibility("
              + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(character_id,slot_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, EquipPosition TEXT, InventoryTab TEXT, "
              + "Grade TEXT, LimitLevel INTEGER DEFAULT 1, ClassType TEXT DEFAULT '', "
              + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT NULL, "
              + "EquipInfo_Status_value TEXT DEFAULT NULL, EquipInfo_BaseStatusId TEXT DEFAULT NULL, "
              + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipCategory TEXT DEFAULT 'WEAPON', "
              + "EquipInfo_LimitLevel INTEGER DEFAULT 1)");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,EquipPosition,InventoryTab,Grade,LimitLevel,ClassType) "
              + "VALUES (1,'OLD_WARRIOR_SWORD','MAIN_WEAPON','EQUIP','RARE',1,'WARRIOR')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
              + "SkillDetailInfo_MinLevelToLearn INTEGER DEFAULT 1, "
              + "SkillDetailInfo_MaxLevel INTEGER DEFAULT 10, SkillType TEXT DEFAULT 'ACTIVE', "
              + "IsCatalapisSkill TEXT DEFAULT 'false', UseEventOptionInPvp TEXT DEFAULT 'true')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS EventOptionInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT, "
              + "SkillLevelRange TEXT, EventOptionIds TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO Skill(row_id,Id,OwnerClassType,UsableClassTypeList) VALUES "
              + "(1,'SK_OLD_SLASH','WARRIOR',''),(2,'SK_NEW_RAGE','BERSERKER','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_skill ("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT, "
              + "catalapis_consume_count INTEGER DEFAULT 0, bonus_point INTEGER DEFAULT 0, "
              + "bonus_cooldown REAL DEFAULT 0, overclock_point INTEGER DEFAULT 0, "
              + "UNIQUE(character_id, skill_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_skill_event ("
              + "serial INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "skill_id TEXT NOT NULL, event_id TEXT NOT NULL, UNIQUE(character_id,skill_id,event_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_default ("
              + "scope TEXT, field_path TEXT, value_type TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_value ("
              + "scope TEXT, character_id INTEGER, field_path TEXT, value_type TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_identity ("
              + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE, "
              + "source TEXT NOT NULL DEFAULT 'test', created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing ("
              + "character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL, "
              + "color1_index INTEGER NOT NULL DEFAULT 0, color2_index INTEGER NOT NULL DEFAULT 0, "
              + "color3_index INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, part_type))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state ("
              + "character_id INTEGER PRIMARY KEY, skin_index INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_status_type ("
              + "status_key TEXT PRIMARY KEY, status_type TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO role_protocol_status_type VALUES "
              + "('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float'),('AttackSpeed','Float')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default ("
              + "status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES "
              + "('MaxHp','Int64','1000'),('MaxMp','Int64','500'),('AttackPower','Float','120.0')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS class_actor_status_default ("
              + "class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO class_actor_status_default VALUES "
              + "('WARRIOR','AttackPower','Float','120.0'),('BERSERKER','AttackPower','Float','180.0')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group ("
              + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER)");
      List<Integer> eqSlots = org.jfzr.protocol.RoleProtocolDefaults.equipmentGroupSlots();
      for (int i = 0; i < eqSlots.size(); i++) {
        st.execute(
            "INSERT OR REPLACE INTO role_protocol_equipment_group VALUES ("
                + i + "," + eqSlots.get(i) + ")");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_scene_step_enum (tier TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute(
          "INSERT OR REPLACE INTO vip_scene_step_enum VALUES "
              + "('NONE',0),('BRONZE',1),('SILVER',2),('GOLD',3),('PLATINUM',4),('DIAMOND',5)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule ("
              + "level INTEGER PRIMARY KEY, tier TEXT, sub INTEGER, min_point INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status ("
              + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip ("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_title_slot ("
              + "character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title ("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, title_id TEXT, "
              + "source_quest TEXT, expire_at INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition ("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title ("
              + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn ("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
              + "instance INTEGER NOT NULL DEFAULT 0, visible INTEGER NOT NULL DEFAULT 1, "
              + "PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye ("
              + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
              + "PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility ("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
              + "visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_hidden_equipment ("
              + "character_id INTEGER NOT NULL, selector INTEGER NOT NULL, "
              + "hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, selector))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker ("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state ("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, "
              + "PRIMARY KEY(character_id, tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy ("
              + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting ("
              + "key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting VALUES "
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
              + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement ("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES (1, 100.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision ("
              + "character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_quick_slot ("
              + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, "
              + "slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id,skill_tab,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat ("
              + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, status_key))");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES (0, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule ("
              + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70)");
      st.execute("INSERT OR REPLACE INTO fatigue_rule VALUES (1, 70)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue ("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
              + "base_spent INTEGER NOT NULL DEFAULT 0, "
              + "membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state ("
              + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_dye_point ("
              + "account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_fatigue_rule ("
              + "vip_step TEXT, step_level INTEGER, bonus INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression ("
              + "character_id INTEGER PRIMARY KEY, "
              + "skill_points INTEGER DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule VALUES "
              + "('novice_leave_level','1','test'),('novice_join_level','99','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild("
              + "character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
              + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,"
              + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
              + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
              + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
              + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
              + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
              + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      org.jfzr.data.dao.GuildDao.ensureLifecycleSchema(conn);
      st.execute(
          "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES (1,'gate_acc','')");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level) "
              + "VALUES (101,1,0,'HeroOne',1,60)");

      // Cross-system tables checked by L003SafeZoneGate
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_match_queue("
              + "character_id INTEGER PRIMARY KEY,player_name TEXT,mode TEXT,rating INTEGER,status TEXT,queued_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_room_member("
              + "room_serial INTEGER,character_id INTEGER,player_name TEXT,team INTEGER,slot_index INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_room_watcher("
              + "room_serial INTEGER,character_id INTEGER,player_name TEXT,joined_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_tournament_entry("
              + "season_id INTEGER,character_id INTEGER,player_name TEXT,state TEXT,updated_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry("
              + "zone_index INTEGER,guild_id INTEGER,character_id INTEGER,player_name TEXT,state TEXT,updated_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_auto_seat("
              + "character_id INTEGER PRIMARY KEY,account_id INTEGER,room_id INTEGER,seat INTEGER,state TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_member("
              + "raid_serial INTEGER,character_id INTEGER,account_id INTEGER,player_name TEXT,class_type INTEGER,level INTEGER,joined_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_join_requester("
              + "raid_serial INTEGER,character_id INTEGER,account_id INTEGER,player_name TEXT,region_id TEXT,level INTEGER,class_type INTEGER,requested_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS minigame_player("
              + "match_id INTEGER,character_id INTEGER,player_name TEXT,updated_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS auction_listings("
              + "listing_id INTEGER PRIMARY KEY,seller_id INTEGER,status TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS auction_bids("
              + "bid_id INTEGER PRIMARY KEY,listing_id INTEGER,bidder_id INTEGER,status TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_special_attack_session("
              + "character_id INTEGER PRIMARY KEY,state TEXT NOT NULL DEFAULT 'IDLE',"
              + "target_serial INTEGER NOT NULL DEFAULT 0,gauge_value INTEGER NOT NULL DEFAULT 0,"
              + "activated_at_ms INTEGER NOT NULL DEFAULT 0,expires_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "cooldown_until_ms INTEGER NOT NULL DEFAULT 0,trigger_count INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS minigame_match("
              + "match_id INTEGER PRIMARY KEY,party_id TEXT NOT NULL,mode_type INTEGER NOT NULL,"
              + "board_index INTEGER NOT NULL,state TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_instance("
              + "raid_serial INTEGER PRIMARY KEY,title TEXT NOT NULL,region_id TEXT NOT NULL,"
              + "leader_id INTEGER NOT NULL,leader_account_id INTEGER NOT NULL,"
              + "state TEXT NOT NULL,created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_trade_escrow("
              + "trade_id TEXT PRIMARY KEY,initiator_id INTEGER NOT NULL,partner_id INTEGER NOT NULL,"
              + "gold_a INTEGER NOT NULL DEFAULT 0,gold_b INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS economy_auction_escrow("
              + "oid INTEGER PRIMARY KEY,seller INTEGER NOT NULL,item_uid INTEGER NOT NULL UNIQUE,"
              + "item_id TEXT NOT NULL,qty INTEGER NOT NULL,price INTEGER NOT NULL,"
              + "expires INTEGER NOT NULL,item_row_id INTEGER NOT NULL,grade TEXT NOT NULL,"
              + "durability REAL NOT NULL,origin_uid INTEGER NOT NULL,tab INTEGER NOT NULL,"
              + "origin_slot INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_party_roster("
              + "party_id TEXT PRIMARY KEY,leader_id INTEGER NOT NULL,members_csv TEXT NOT NULL DEFAULT '',"
              + "mode TEXT NOT NULL DEFAULT 'PARTY',minigame_score INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL DEFAULT 'OPEN',updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l025_party_maze_run_lock("
              + "run_id TEXT PRIMARY KEY,party_serial INTEGER NOT NULL,stage_id TEXT NOT NULL,"
              + "maze_step INTEGER NOT NULL,branch_stage_id TEXT NOT NULL,boss_sector_id TEXT NOT NULL,"
              + "initial_sector_id TEXT NOT NULL,affix_buffs TEXT NOT NULL,member_ids TEXT NOT NULL,"
              + "status TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS track2_mail("
              + "id INTEGER PRIMARY KEY,owner INTEGER NOT NULL,milestone INTEGER NOT NULL,"
              + "title TEXT NOT NULL,message TEXT NOT NULL,sent_at INTEGER NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0,item TEXT NOT NULL DEFAULT '',"
              + "quantity INTEGER NOT NULL DEFAULT 0,is_read INTEGER NOT NULL DEFAULT 0,"
              + "claimed INTEGER NOT NULL DEFAULT 0,deleted INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS mail_attachments("
              + "attach_id INTEGER PRIMARY KEY,mail_id INTEGER NOT NULL,item_uid INTEGER NOT NULL,"
              + "origin_uid INTEGER NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,durability REAL NOT NULL,stack_count INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,state TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS trade_sessions("
              + "trade_id TEXT PRIMARY KEY,initiator_id INTEGER NOT NULL,partner_id INTEGER NOT NULL DEFAULT 0,"
              + "target_name TEXT NOT NULL,status TEXT NOT NULL,created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL)");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        base.keepAliveEnabled(),
        base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> frames = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + 6, "帧长度与载荷不匹配");
        byte[] body = new byte[length - 6];
        data.readBytes(body);
        frames.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return frames;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void execSqlStatements(Database db, String multiSql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String part : multiSql.split(";")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          st.execute(trimmed);
        }
      }
    }
  }

  private static int readInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "查询结果为空: " + sql);
      return rs.getInt(1);
    }
  }

  private static String readString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "查询结果为空: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
