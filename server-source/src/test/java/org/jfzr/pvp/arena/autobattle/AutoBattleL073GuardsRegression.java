/* 【模块职责】验证 L073 自动对战四处定点防护：未领回执禁建/入房、非计分局零金币、账号级金币冷却/日上限与旧库降级、超时重置轮换 battle_nonce。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 与 RoomSql.cappedGold 断言落库与协议响应。
 * 【线程模型与不变量】单 JVM 串行执行，测试结束后恢复超时覆盖并清理临时目录，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 AutoBattleRooms 或 RoomSql 的 L073 守卫接线后运行本类 main。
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

public final class AutoBattleL073GuardsRegression {
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_STRONG = "Card_Strong";
  private static final String CARD_WEAK = "Card_Weak";
  private static final long COOLDOWN_STEP_MS = RoomSql.PAIR_RATING_COOLDOWN_MS + 5_000L;

  private AutoBattleL073GuardsRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("autobattle-l073-guards-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyPendingReceiptBlocksCreateAndJoin(work.resolve("pending-receipt.db"));
      verifyUnratedMatchGrantsZeroGold(work.resolve("unrated-zero-gold.db"));
      verifyAccountGoldCooldownAndDailyCap(work.resolve("account-gold-cap.db"));
      verifyLegacyCappedGoldFallbackWithoutAccountId(work.resolve("legacy-capped-gold.db"));
      verifyTimeoutResetRotatesBattleNonce(work.resolve("timeout-nonce.db"));
      System.out.println("PASS: AutoBattleL073GuardsRegression (5/5 passed)");
    } finally {
      RoomSql.setTimeoutOverridesForTest(0L, 0L);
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

  private static void verifyPendingReceiptBlocksCreateAndJoin(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      Session third = actor(301, 2003L, "ThirdC");

      createAndJoin(dao, owner, guest);
      playUntilBattleActive(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202") == 0,
          "guest must have 0 seats after owner dissolves room");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202") == 1,
          "guest must hold pending receipt");

      int thirdRoom = createRoom(dao, third, "ThirdRoom");
      applyRejected(dao, guest, OP_AUTOBATTLE_CREATE, createRoomBody("BlockedCreate"));
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202") == 0,
          "rejected create must leave 0 seats for guest");

      applyRejected(dao, guest, OP_AUTOBATTLE_JOIN, joinRoomBody(thirdRoom));
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202") == 0,
          "rejected join must leave 0 seats for guest");

      applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202") == 0,
          "pending receipt must be cleared after claim");

      int guestRoom = createRoom(dao, guest, "AllowedCreate");
      check(guestRoom > 0, "guest create must succeed after claiming receipt");
      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinRoomBody(thirdRoom));
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202 AND room_id=" + thirdRoom) == 1,
          "guest join must succeed after claiming receipt");
    }
  }

  private static void verifyUnratedMatchGrantsZeroGold(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoin(dao, owner, guest);

      for (int i = 0; i < 3; i++) {
        playAndClaim(dao, owner, guest);
        shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      }
      long ownerGoldAfter3 = scalarLong(db, "SELECT gold FROM game_character WHERE id=201");
      long guestGoldAfter3 = scalarLong(db, "SELECT gold FROM game_character WHERE id=202");
      check(ownerGoldAfter3 > 0 && guestGoldAfter3 > 0, "first 3 rated matches must grant gold");

      playUntilBattleActive(dao, owner, guest);
      Map<String, Object> ownerEnd = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      Map<String, Object> guestEnd = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      check(!Boolean.TRUE.equals(ownerEnd.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "unrated match must not set owner gold sync");
      check(!Boolean.TRUE.equals(guestEnd.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "unrated match must not set guest gold sync");

      check(scalarInt(db, "SELECT rated FROM p14_auto_battle_log ORDER BY battle_id DESC LIMIT 1") == 0,
          "4th match must be rated=0");
      check(scalarInt(db, "SELECT winner_reward_gold FROM p14_auto_battle_log ORDER BY battle_id DESC LIMIT 1") == 0,
          "unrated match winner_reward_gold must be 0");
      check(scalarInt(db, "SELECT loser_reward_gold FROM p14_auto_battle_log ORDER BY battle_id DESC LIMIT 1") == 0,
          "unrated match loser_reward_gold must be 0");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=201") == ownerGoldAfter3,
          "unrated match must not increase owner gold");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=202") == guestGoldAfter3,
          "unrated match must not increase guest gold");
    }
  }

  private static void verifyAccountGoldCooldownAndDailyCap(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      seedDistinctOpponents(db, 12);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session altMain = actor(202, 2002L, "GuestA");
      Session altSub = actor(203, 2002L, "GuestA");

      playSingleMatchAgainstOpponent(dao, altMain, actor(401, 3001L, "Opp1"));
      long gold202After1 = scalarLong(db, "SELECT gold FROM game_character WHERE id=202");
      check(gold202After1 > 0, "char 202 must earn gold on 1st match");

      // Within 60s cooldown, alt char 203 under same account 2002 must earn 0 gold.
      playSingleMatchAgainstOpponent(dao, altSub, actor(402, 3002L, "Opp2"));
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=203") == 0L,
          "alt char 203 must share 60s gold cooldown with char 202");

      // Complete 9 more gold-earning matches (>60s apart) across 202 and 203 to hit daily cap of 10.
      for (int idx = 3; idx <= 11; idx++) {
        shiftAllLogsBack(db, COOLDOWN_STEP_MS);
        Session currentAlt = (idx % 2 == 0) ? altMain : altSub;
        playSingleMatchAgainstOpponent(dao, currentAlt, actor(400 + idx, 3000L + idx, "Opp" + idx));
      }
      long gold202AtCap = scalarLong(db, "SELECT gold FROM game_character WHERE id=202");
      long gold203AtCap = scalarLong(db, "SELECT gold FROM game_character WHERE id=203");
      check(gold202AtCap > gold202After1 && gold203AtCap > 0,
          "both alts should have accumulated gold across 10 daily matches");

      // 11th rated match after cooldown must grant 0 gold to account 2002.
      shiftAllLogsBack(db, COOLDOWN_STEP_MS);
      playSingleMatchAgainstOpponent(dao, altMain, actor(412, 3012L, "Opp12"));
      check(scalarInt(db, "SELECT rated FROM p14_auto_battle_log ORDER BY battle_id DESC LIMIT 1") == 1,
          "11th match against distinct opponent must still be rated=1");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=202") == gold202AtCap,
          "11th match must grant 0 gold after shared daily 10-match cap");

      try (Connection conn = db.open()) {
        RoomSql sql = new RoomSql(conn);
        long nextUtcDay = System.currentTimeMillis() + 86_400_000L;
        check(sql.cappedGold(202, 160, nextUtcDay) == 160,
            "next UTC day must restore gold reward for char 202");
        check(sql.cappedGold(203, 160, nextUtcDay) == 160,
            "next UTC day must restore gold reward for char 203");
      }
    }
  }

  private static void verifyLegacyCappedGoldFallbackWithoutAccountId(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
      st.execute("INSERT INTO game_character(id,name) VALUES(901,'LegacyA'),(902,'LegacyB')");
      RoomSql.ensureBattleSchema(conn);
      RoomSql sql = new RoomSql(conn);
      long baseNow = 1_700_049_600_000L; // 2023-11-15 12:00:00 UTC
      for (int i = 0; i < 10; i++) {
        long settledAt = baseNow + i * COOLDOWN_STEP_MS;
        st.execute("INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
            + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
            + "winner_reward_gold,loser_reward_gold,settled_at,rated) VALUES"
            + "(1,'Stage_Alpha',901,902,901,902,'legacy',1,100,90,16,-16,160,50," + settledAt + ",1)");
      }
      long lastMatch = baseNow + 9 * COOLDOWN_STEP_MS;
      check(sql.cappedGold(901, 160, lastMatch + 10_000L) == 0,
          "legacy fallback must enforce 60s cooldown by character_id");
      check(sql.cappedGold(901, 160, lastMatch + COOLDOWN_STEP_MS) == 0,
          "legacy fallback must enforce daily 10-match cap by character_id");
      check(sql.cappedGold(901, 160, baseNow + 86_400_000L) == 160,
          "legacy fallback must restore gold on next UTC day");
    }
  }

  private static void verifyTimeoutResetRotatesBattleNonce(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoin(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      RoomSql.setTimeoutOverridesForTest(1L, 1L);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);

      String nonceBefore = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      check(nonceBefore != null && !nonceBefore.isEmpty(), "initial battle_nonce must be non-empty");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p14_auto_room SET phase_deadline_at="
            + (System.currentTimeMillis() - 1_000L) + " WHERE id=" + roomId);
      }

      applyRejected(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_STRONG, true));
      check("LOBBY".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "timeout reset must return room phase to LOBBY");
      check(scalarInt(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId) == 1,
          "timeout reset must reset round_no to 1");
      String nonceAfter = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      check(nonceAfter != null && !nonceAfter.isEmpty() && !nonceBefore.equals(nonceAfter),
          "timeout reset must rotate battle_nonce: before=" + nonceBefore + " after=" + nonceAfter);
    } finally {
      RoomSql.setTimeoutOverridesForTest(0L, 0L);
    }
  }

  private static void playSingleMatchAgainstOpponent(P12WaveStateDao dao, Session owner, Session opp) {
    createAndJoin(dao, owner, opp);
    playAndClaim(dao, owner, opp);
    applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);
  }

  private static void playAndClaim(P12WaveStateDao dao, Session owner, Session guest) {
    playUntilBattleActive(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
  }

  private static void playUntilBattleActive(P12WaveStateDao dao, Session owner, Session guest) {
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
  }

  private static int createAndJoin(P12WaveStateDao dao, Session owner, Session guest) {
    int roomId = createRoom(dao, owner, "GuardRoom");
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinRoomBody(roomId));
    return roomId;
  }

  private static int createRoom(P12WaveStateDao dao, Session owner, String title) {
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createRoomBody(title));
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    return roomId;
  }

  private static byte[] createRoomBody(String title) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(title)).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
  }

  private static byte[] joinRoomBody(int roomId) {
    return new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static void shiftAllLogsBack(Database db, long deltaMs) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE p14_auto_battle_log SET settled_at = settled_at - " + deltaMs);
    }
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    check(!isRejected(reply),
        "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static void applyRejected(P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    check(isRejected(reply),
        "expected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
  }

  private static boolean isRejected(Map<String, Object> reply) {
    Object result = reply.get("Result");
    return (result instanceof Number n && n.intValue() != 0) || Boolean.FALSE.equals(result);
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
      st.execute("INSERT INTO account(id,login) VALUES(2001,'OwnerA'),(2002,'GuestA'),(2003,'ThirdC')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),"
          + "(202,2002,0,'HeroGuest',50),"
          + "(203,2002,1,'HeroGuestAlt',50),"
          + "(301,2003,0,'HeroThird',50)");
    }
    return db;
  }

  private static void seedDistinctOpponents(Database db, int count) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (int i = 1; i <= count; i++) {
        long accId = 3000L + i;
        int charId = 400 + i;
        st.execute("INSERT INTO account(id,login) VALUES(" + accId + ",'Opp" + i + "')");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES("
            + charId + "," + accId + ",0,'HeroOpp" + i + "',50)");
      }
    }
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
