/* 【模块职责】验证自走棋同对手 60 秒冷却、每日计分上限、弃权降级、账号对共享及旧库补列迁移。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply、onDisconnect 与 RoomSql.canScorePair 校验落库状态。
 * 【线程模型与不变量】单 JVM 串行执行，不触碰真实存档或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 RoomSql.canScorePair、persistOutcome 或 AutoBattleRooms 结算逻辑后运行本类 main。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class AutoBattleAntiFarmRegression {
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_STRONG = "Card_Strong";
  private static final String CARD_WEAK = "Card_Weak";
  private static final long COOLDOWN_STEP_MS = RoomSql.PAIR_RATING_COOLDOWN_MS + 5_000L;

  private AutoBattleAntiFarmRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("autobattle-antifarm-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyRapidNormalRematches(work.resolve("rapid-normal.db"));
      verifyForfeitAfterNormalAndRepeatForfeits(work.resolve("repeat-forfeit.db"));
      verifyDailyNormalMatchLimitAfterCooldown(work.resolve("daily-limit.db"));
      verifyAccountPairSharingAndDistinctOpponent(work.resolve("account-pair.db"));
      verifyLegacySchemaMigrationAndCharFallback(work.resolve("legacy-migration.db"));
      verifyAltSwapZeroSecondUnratedNoGold(work.resolve("alt-swap-zero-sec.db"));
      verifyAccountLevelGoldCooldownAndDailyCapAcrossAlts(work.resolve("account-gold-cap.db"));
      verifyLegacyNoAccountIdColumnGoldFallback(work.resolve("legacy-no-account-col.db"));
      System.out.println("PASS: AutoBattleAntiFarmRegression (8/8 passed)");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      try (var paths = Files.walk(work)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void verifyRapidNormalRematches(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoin(dao, owner, guest);

      playNormalMatchAndClaimReceipt(dao, owner, guest);

      int ratingAfter1 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      int guestRatingAfter1 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202");
      int winsAfter1 = scalarInt(db, "SELECT wins FROM p14_auto_rating WHERE character_id=201");
      int clearsAfter1 = scalarInt(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=201 AND state_key='autobattle_clears'");
      long ownerGoldAfter1 = scalarLong(db, "SELECT gold FROM game_character WHERE id=201");
      long guestGoldAfter1 = scalarLong(db, "SELECT gold FROM game_character WHERE id=202");
      check(ratingAfter1 > 1000 && guestRatingAfter1 < 1000, "1st normal match must update ELO");
      check(winsAfter1 == 1 && clearsAfter1 == 1, "1st normal match must record 1 win and 1 clear");
      check(ownerGoldAfter1 > 0 && guestGoldAfter1 > 0, "1st normal match must grant gold");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=1") == 1,
          "1st normal match must be marked rated=1");

      for (int i = 2; i <= 10; i++) {
        playNormalMatchAndClaimReceipt(dao, owner, guest);
      }

      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log") == 10,
          "all 10 matches must be logged");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=1") == 1,
          "only 1st rapid match may be rated=1");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=0"
          + " AND owner_rating_delta=0 AND guest_rating_delta=0") == 9,
          "matches 2..10 must record rated=0 and 0 rating delta");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") == ratingAfter1,
          "rapid rematches must not increase owner ELO");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202") == guestRatingAfter1,
          "rapid rematches must not decrease guest ELO");
      check(scalarInt(db, "SELECT wins FROM p14_auto_rating WHERE character_id=201") == 1,
          "rapid rematches must not increment owner wins");
      check(scalarInt(db, "SELECT losses FROM p14_auto_rating WHERE character_id=202") == 1,
          "rapid rematches must not increment guest losses");
      check(scalarInt(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=201 AND state_key='autobattle_clears'") == 1,
          "rapid rematches must not increment autobattle_clears");
      check(scalarInt(db, "SELECT clear_count FROM p12_autobattle_session WHERE character_id=201") == 1,
          "rapid rematches must not increment session clear_count");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=201") == ownerGoldAfter1,
          "cappedGold cooldown must remain intact for owner");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=202") == guestGoldAfter1,
          "cappedGold cooldown must remain intact for guest");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner must return to WAITING after claiming receipt");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest must return to WAITING after claiming receipt");
    }
  }

  private static void verifyForfeitAfterNormalAndRepeatForfeits(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoin(dao, owner, guest);

      playNormalMatchAndClaimReceipt(dao, owner, guest);
      int ownerAfterNormal = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      int guestAfterNormal = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202");

      triggerAsymmetricLockForfeit(dao, owner, guest, false);
      int ownerAfterFirstForfeit = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      int guestAfterFirstForfeit = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202");
      check(ownerAfterFirstForfeit > ownerAfterNormal && guestAfterFirstForfeit < guestAfterNormal,
          "1st forfeit immediately after normal match must still apply full ELO_K penalty");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log"
          + " WHERE seed_hex='forfeit' AND rated=1") == 1,
          "1st forfeit must be marked rated=1");

      for (int i = 2; i <= 10; i++) {
        joinRoom(dao, guest, roomId);
        if (i == 6) {
          shiftAllLogsBack(db, COOLDOWN_STEP_MS);
        }
        boolean disconnect = i > 6;
        triggerAsymmetricLockForfeit(dao, owner, guest, disconnect);
      }

      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log"
          + " WHERE seed_hex IN ('forfeit','FORFEIT_DISCONNECT') AND rated=1") == 1,
          "only 1st forfeit of the day may be rated=1");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log"
          + " WHERE seed_hex IN ('forfeit','FORFEIT_DISCONNECT') AND rated=0"
          + " AND owner_rating_delta=0 AND guest_rating_delta=0") == 9,
          "forfeits 2..10 must record rated=0 and 0 rating delta");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") == ownerAfterFirstForfeit,
          "repeat forfeits must not increase owner ELO");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202") == guestAfterFirstForfeit,
          "repeat forfeits must not decrease guest ELO");
      check(scalarInt(db, "SELECT wins FROM p14_auto_rating WHERE character_id=201") == 2,
          "repeat forfeits must not increment owner wins");
      check(scalarInt(db, "SELECT losses FROM p14_auto_rating WHERE character_id=202") == 2,
          "repeat forfeits must not increment guest losses");
    }
  }

  private static void verifyDailyNormalMatchLimitAfterCooldown(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoin(dao, owner, guest);

      playNormalMatchAndClaimReceipt(dao, owner, guest);
      int rating1 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);

      playNormalMatchAndClaimReceipt(dao, owner, guest);
      int rating2 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      check(rating2 > rating1, "2nd match after cooldown must increase ELO");
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);

      playNormalMatchAndClaimReceipt(dao, owner, guest);
      int rating3 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      check(rating3 > rating2, "3rd match after cooldown must increase ELO");
      check(scalarInt(db, "SELECT wins FROM p14_auto_rating WHERE character_id=201") == 3,
          "3 rated matches must record 3 wins");
      check(scalarInt(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=201 AND state_key='autobattle_clears'") == 3,
          "3 rated matches must record 3 autobattle_clears");

      long ownerGoldAfter3 = scalarLong(db, "SELECT gold FROM game_character WHERE id=201");
      long guestGoldAfter3 = scalarLong(db, "SELECT gold FROM game_character WHERE id=202");
      check(ownerGoldAfter3 > 0 && guestGoldAfter3 > 0, "first 3 rated matches must grant gold");

      shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      Map<String, Object> ownerEnd4 = playNormalMatchAndClaimReceipt(dao, owner, guest);

      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=1") == 3,
          "only first 3 matches today may be rated=1");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=0"
          + " AND owner_rating_delta=0 AND guest_rating_delta=0"
          + " AND winner_reward_gold=0 AND loser_reward_gold=0") == 1,
          "4th match today must degrade to rated=0 with 0 gold rewards");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=201") == ownerGoldAfter3,
          "4th match today must not grant gold to owner");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=202") == guestGoldAfter3,
          "4th match today must not grant gold to guest");
      check(!ownerEnd4.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "4th unrated match must not set STOCK_GOLD_SYNC_KEY");
      AutoBattleRooms.OpponentEndPush push4 =
          (AutoBattleRooms.OpponentEndPush) ownerEnd4.get(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
      check(push4 != null && !push4.goldSync(),
          "4th unrated match must not set OpponentEndPush.goldSync");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") == rating3,
          "4th match today must not change owner ELO");
      check(scalarInt(db, "SELECT wins FROM p14_auto_rating WHERE character_id=201") == 3,
          "4th match today must not increment wins");
      check(scalarInt(db, "SELECT losses FROM p14_auto_rating WHERE character_id=202") == 3,
          "4th match today must not increment losses");
      check(scalarInt(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=201 AND state_key='autobattle_clears'") == 3,
          "4th match today must not increment autobattle_clears");

      try (Connection conn = db.open()) {
        long nextUtcDay = System.currentTimeMillis() + 86_400_000L;
        check(RoomSql.canScorePair(conn, 201, 202, false, nextUtcDay),
            "next UTC day must reset daily pair limit");
      }
    }
  }

  private static void verifyAccountPairSharingAndDistinctOpponent(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guestMain = actor(202, 2002L, "GuestA");
      Session guestAlt = actor(203, 2002L, "GuestA");
      Session thirdAccount = actor(301, 2003L, "ThirdC");

      int roomId = createAndJoin(dao, owner, guestMain);
      playNormalMatchAndClaimReceipt(dao, owner, guestMain);
      int ratingAfter1 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");

      // Switch to alt character under same opponent account (2002) within 60s cooldown.
      applyOk(dao, guestMain, OP_AUTOBATTLE_LEAVE, EMPTY);
      joinRoom(dao, guestAlt, roomId);
      playNormalMatchAndClaimReceipt(dao, owner, guestAlt);
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") == ratingAfter1,
          "alt character on same account must share 60s cooldown");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=0") == 1,
          "alt cooldown match must be marked rated=0");

      // Advance past cooldown twice so account pair (2001, 2002) reaches 3 rated matches across alts.
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      playNormalMatchAndClaimReceipt(dao, owner, guestAlt);
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      playNormalMatchAndClaimReceipt(dao, owner, guestAlt);
      int ratingAtCap = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE rated=1") == 3,
          "account pair must reach 3 rated matches across alts");

      // 4th match after cooldown with original character 202 must still be capped by shared account pair.
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      applyOk(dao, guestAlt, OP_AUTOBATTLE_LEAVE, EMPTY);
      joinRoom(dao, guestMain, roomId);
      playNormalMatchAndClaimReceipt(dao, owner, guestMain);
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") == ratingAtCap,
          "original character on same account must share daily 3-match cap");

      // Distinct 3rd account (2003) immediately resumes normal scoring.
      applyOk(dao, guestMain, OP_AUTOBATTLE_LEAVE, EMPTY);
      joinRoom(dao, thirdAccount, roomId);
      playNormalMatchAndClaimReceipt(dao, owner, thirdAccount);
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") > ratingAtCap,
          "distinct 3rd account opponent must resume normal ELO scoring");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=301") < 1000,
          "distinct 3rd account opponent must receive ELO update");
      check(scalarInt(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=201 AND state_key='autobattle_clears'") == 4,
          "distinct 3rd account opponent must increment autobattle_clears");
    }
  }

  private static void verifyLegacySchemaMigrationAndCharFallback(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath); Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p14_auto_battle_log ("
              + "battle_id INTEGER PRIMARY KEY AUTOINCREMENT, room_id INTEGER NOT NULL,"
              + "stage_id TEXT NOT NULL, owner_id INTEGER NOT NULL, guest_id INTEGER NOT NULL,"
              + "winner_id INTEGER NOT NULL, loser_id INTEGER NOT NULL, seed_hex TEXT NOT NULL,"
              + "rounds INTEGER NOT NULL, owner_power INTEGER NOT NULL, guest_power INTEGER NOT NULL,"
              + "owner_rating_delta INTEGER NOT NULL, guest_rating_delta INTEGER NOT NULL,"
              + "winner_reward_gold INTEGER NOT NULL, loser_reward_gold INTEGER NOT NULL,"
              + "settled_at INTEGER NOT NULL)");
      long fixedNow = 1_700_049_600_000L; // 2023-11-15 12:00:00 UTC
      st.execute("INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
          + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
          + "winner_reward_gold,loser_reward_gold,settled_at) VALUES"
          + "(1,'Stage_Alpha',901,902,901,902,'legacy',1,100,90,16,-16,160,50," + fixedNow + ")");

      RoomSql.ensureBattleSchema(conn);
      RoomSql.ensureBattleSchema(conn);

      check(scalarInt(db, "SELECT rated FROM p14_auto_battle_log WHERE owner_id=901") == 1,
          "legacy row must default to rated=1 after migration");
      check(!RoomSql.canScorePair(conn, 902, 901, false, fixedNow + 10_000L),
          "character-pair fallback must enforce unordered 60s cooldown");
      check(RoomSql.canScorePair(conn, 902, 901, false, fixedNow + COOLDOWN_STEP_MS),
          "character-pair fallback must allow scoring after 60s cooldown");
      RoomSql sql = new RoomSql(conn);
      check(sql.cappedGold(901, 160, fixedNow + 10_000L) == 0,
          "orphan character fallback must enforce 60s gold cooldown");
      check(sql.cappedGold(901, 160, fixedNow + COOLDOWN_STEP_MS) == 160,
          "orphan character fallback must grant gold after 60s cooldown");
    }
  }

  private static void verifyAltSwapZeroSecondUnratedNoGold(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session ownerMain = actor(201, 2001L, "OwnerA");
      Session ownerAlt = actor(204, 2001L, "OwnerA");
      Session guestMain = actor(202, 2002L, "GuestA");
      Session guestAlt = actor(203, 2002L, "GuestA");

      createAndJoin(dao, ownerMain, guestMain);
      Map<String, Object> end1 = playNormalMatchAndClaimReceipt(dao, ownerMain, guestMain);
      check(Boolean.TRUE.equals(end1.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "1st rated match must trigger gold sync for owner");
      AutoBattleRooms.OpponentEndPush push1 =
          (AutoBattleRooms.OpponentEndPush) end1.get(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
      check(push1 != null && push1.goldSync(), "1st rated match must trigger gold sync for rival");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=201") > 0,
          "1st rated match must grant gold to ownerMain");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=202") > 0,
          "1st rated match must grant gold to guestMain");

      // 0s later: both accounts switch to alts and settle match 2.
      createAndJoin(dao, ownerAlt, guestAlt);
      Map<String, Object> end2 = playNormalMatchAndClaimReceipt(dao, ownerAlt, guestAlt);
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE owner_id=204 AND guest_id=203"
          + " AND rated=0 AND owner_rating_delta=0 AND guest_rating_delta=0"
          + " AND winner_reward_gold=0 AND loser_reward_gold=0") == 1,
          "0s alt-swap match must record rated=0 and 0 gold for both sides");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=204") == 0L,
          "ownerAlt must receive 0 gold on 0s alt-swap match");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=203") == 0L,
          "guestAlt must receive 0 gold on 0s alt-swap match");
      check(!end2.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "0s alt-swap match must not set STOCK_GOLD_SYNC_KEY");
      AutoBattleRooms.OpponentEndPush push2 =
          (AutoBattleRooms.OpponentEndPush) end2.get(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
      check(push2 != null && !push2.goldSync(),
          "0s alt-swap match must not set OpponentEndPush.goldSync");
    }
  }

  private static void verifyAccountLevelGoldCooldownAndDailyCapAcrossAlts(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session ownerMain = actor(201, 2001L, "OwnerA");
      Session ownerAlt = actor(204, 2001L, "OwnerA");
      Session oppB = actor(202, 2002L, "GuestA");
      Session oppC = actor(301, 2003L, "ThirdC");
      Session oppD = actor(401, 2004L, "FourthD");
      Session oppE = actor(501, 2005L, "FifthE");
      Session oppF = actor(601, 2006L, "SixthF");

      // Match 1: A1 (2001) vs B1 (2002) -> account 2001 gets gold (#1).
      int roomMain = createAndJoin(dao, ownerMain, oppB);
      playNormalMatchAndClaimReceipt(dao, ownerMain, oppB);
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=201") > 0,
          "ownerMain must receive gold on match 1");

      // 0s later: A2 (2001) vs C1 (2003) -> rated=1 and ELO updates, but A2 gets 0 gold (account 2001 60s cooldown),
      // while C1 (2003) still receives normal gold.
      int roomAlt = createAndJoin(dao, ownerAlt, oppC);
      Map<String, Object> endAltC = playNormalMatchAndClaimReceipt(dao, ownerAlt, oppC);
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE owner_id=204 AND guest_id=301"
          + " AND rated=1 AND winner_reward_gold=0 AND loser_reward_gold>0") == 1,
          "alt vs 3rd account within 60s must be rated=1 with 0 gold for alt and >0 gold for 3rd account");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=204") > 1000,
          "alt vs 3rd account within 60s must still update alt ELO");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=301") < 1000,
          "alt vs 3rd account within 60s must still update 3rd account ELO");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=204") == 0L,
          "alt must receive 0 gold during account-level 60s cooldown");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=301") > 0L,
          "3rd account must not be blocked from receiving gold");
      check(!endAltC.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "alt receiving 0 gold must not trigger actor gold sync");
      AutoBattleRooms.OpponentEndPush pushAltC =
          (AutoBattleRooms.OpponentEndPush) endAltC.get(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
      check(pushAltC != null && pushAltC.goldSync(),
          "3rd account receiving gold must trigger rival gold sync");

      // Leave both rooms so we can cleanly run 9 more gold-granting matches for account 2001 across A1/A2
      // (reaching 10 total gold-granting matches today across distinct opponents).
      applyOk(dao, oppB, OP_AUTOBATTLE_LEAVE, EMPTY);
      applyOk(dao, oppC, OP_AUTOBATTLE_LEAVE, EMPTY);

      Session[] owners = {ownerMain, ownerAlt, ownerMain, ownerAlt, ownerMain, ownerAlt, ownerMain, ownerAlt, ownerMain};
      int[] rooms = {roomMain, roomAlt, roomMain, roomAlt, roomMain, roomAlt, roomMain, roomAlt, roomMain};
      Session[] rivals = {oppB, oppB, oppC, oppC, oppD, oppD, oppD, oppE, oppE};
      for (int i = 0; i < owners.length; i++) {
        shiftAllLogsBack(db, COOLDOWN_STEP_MS);
        long ownerGoldBefore = scalarLong(db, "SELECT gold FROM game_character WHERE id=" + owners[i].characterId());
        joinRoom(dao, rivals[i], rooms[i]);
        playNormalMatchAndClaimReceipt(dao, owners[i], rivals[i]);
        long ownerGoldAfter = scalarLong(db, "SELECT gold FROM game_character WHERE id=" + owners[i].characterId());
        check(ownerGoldAfter > ownerGoldBefore,
            "account 2001 gold match #" + (i + 2) + " must grant gold before daily cap");
        applyOk(dao, rivals[i], OP_AUTOBATTLE_LEAVE, EMPTY);
      }

      // 11th match: even after 60s cooldown, switching to alt A2 against brand-new account F1 (2006),
      // account 2001 must receive 0 gold while F1 receives gold.
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      long altGoldBefore11 = scalarLong(db, "SELECT gold FROM game_character WHERE id=204");
      joinRoom(dao, oppF, roomAlt);
      Map<String, Object> end11 = playNormalMatchAndClaimReceipt(dao, ownerAlt, oppF);
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_battle_log WHERE owner_id=204 AND guest_id=601"
          + " AND rated=1 AND winner_reward_gold=0 AND loser_reward_gold>0") == 1,
          "11th match today must be rated=1 with 0 gold for account 2001 and >0 gold for new opponent");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=204") == altGoldBefore11,
          "account 2001 must receive 0 gold on 11th match across alts");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=601") > 0L,
          "brand-new opponent must still receive gold on account 2001's 11th match");
      check(!end11.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "11th capped match must not trigger actor gold sync");
      AutoBattleRooms.OpponentEndPush push11 =
          (AutoBattleRooms.OpponentEndPush) end11.get(AutoBattleRooms.OPPONENT_END_PUSH_KEY);
      check(push11 != null && push11.goldSync(),
          "new opponent must still trigger rival gold sync on account 2001's 11th match");
    }
  }

  private static void verifyLegacyNoAccountIdColumnGoldFallback(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
      st.execute("INSERT INTO game_character(id,name) VALUES(701,'LegacyHero'),(702,'LegacyRival')");
      RoomSql.ensureBattleSchema(conn);
      RoomSql sql = new RoomSql(conn);

      long dayStart = 1_700_006_400_000L; // 2023-11-15 00:00:00 UTC
      long firstSettled = dayStart + 3_600_000L;
      st.execute("INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
          + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
          + "winner_reward_gold,loser_reward_gold,settled_at,rated) VALUES"
          + "(1,'Stage_Alpha',701,702,701,702,'legacy-1',1,100,90,16,-16,160,50," + firstSettled + ",1)");

      check(sql.cappedGold(701, 160, firstSettled + 10_000L) == 0,
          "legacy DB without account_id must enforce 60s character-level gold cooldown");
      check(sql.cappedGold(701, 160, firstSettled + COOLDOWN_STEP_MS) == 160,
          "legacy DB without account_id must grant gold after 60s cooldown");

      long lastSettled = firstSettled;
      for (int i = 2; i <= RoomSql.DAILY_GOLD_MATCH_LIMIT; i++) {
        lastSettled = firstSettled + i * COOLDOWN_STEP_MS;
        int winnerId = (i % 2 == 0) ? 702 : 701;
        int loserId = (i % 2 == 0) ? 701 : 702;
        st.execute("INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
            + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
            + "winner_reward_gold,loser_reward_gold,settled_at,rated) VALUES"
            + "(1,'Stage_Alpha',701,702," + winnerId + "," + loserId + ",'legacy-" + i
            + "',1,100,90,16,-16,160,50," + lastSettled + ",1)");
      }
      check(sql.cappedGold(701, 160, lastSettled + COOLDOWN_STEP_MS) == 0,
          "legacy DB without account_id must enforce daily 10-match character-level gold cap");
      check(sql.cappedGold(701, 160, dayStart + 86_400_000L + 1_000L) == 160,
          "legacy DB without account_id must reset character-level daily gold cap next UTC day");
    }
  }

  private static Map<String, Object> playNormalMatchAndClaimReceipt(
      P12WaveStateDao dao, Session owner, Session guest) {
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_STRONG, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_WEAK, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
    Map<String, Object> ownerEnd = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
    Map<String, Object> guestEnd = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
    check(((Number) ownerEnd.get("CurrentRound")).intValue() > 0, "owner end reply missing CurrentRound");
    check(((Number) guestEnd.get("CurrentRound")).intValue() > 0, "guest receipt missing CurrentRound");
    return ownerEnd;
  }

  private static void triggerAsymmetricLockForfeit(
      P12WaveStateDao dao, Session owner, Session guest, boolean disconnect) {
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_STRONG, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    if (disconnect) {
      AutoBattleRooms.onDisconnect(dao, guest.characterId());
    } else {
      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
    }
  }

  private static int createAndJoin(P12WaveStateDao dao, Session owner, Session guest) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("AntiFarmRoom")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq);
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    joinRoom(dao, guest, roomId);
    return roomId;
  }

  private static void joinRoom(P12WaveStateDao dao, Session guest, int roomId) {
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
  }

  private static void shiftAllLogsBack(Database db, long deltaMs) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE p14_auto_battle_log SET settled_at = settled_at - " + deltaMs);
    }
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result);
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Database openDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES"
          + "(2001,'OwnerA'),(2002,'GuestA'),(2003,'ThirdC'),"
          + "(2004,'FourthD'),(2005,'FifthE'),(2006,'SixthF')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),"
          + "(204,2001,1,'HeroOwnerAlt',50),"
          + "(202,2002,0,'HeroGuest',50),"
          + "(203,2002,1,'HeroGuestAlt',50),"
          + "(301,2003,0,'HeroThird',50),"
          + "(401,2004,0,'HeroFourth',50),"
          + "(501,2005,0,'HeroFifth',50),"
          + "(601,2006,0,'HeroSixth',50)");
    }
    return db;
  }

  private static Path writeSyntheticCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcStrong'/><AttackType value='MELEE'/><BattleCost value='5'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcWeak'/><AttackType value='RANGE'/><BattleCost value='1'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_STRONG, CARD_WEAK, STAGE);
    Files.writeString(dir.resolve("AutoBattleInfo.xml"), xml);
    return root;
  }

  private static String scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private static int scalarInt(Database db, String sql) throws Exception {
    return Integer.parseInt(scalar(db, sql));
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    return Long.parseLong(scalar(db, sql));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
