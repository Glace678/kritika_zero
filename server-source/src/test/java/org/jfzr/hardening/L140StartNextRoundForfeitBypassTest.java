/* 【模块职责】验证自走棋 StartNextRound(0xD121) 双端共识推进与多回合承诺态弃权守卫。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 与 onDisconnect 并断言落库状态。
 * 【线程模型与不变量】单 JVM 串行执行，不触碰真实存档或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 AutoBattleRooms 或 RoomSql 回合推进/弃权逻辑后运行本类 main。
 */

package org.jfzr.hardening;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;

public final class L140StartNextRoundForfeitBypassTest {
  private static final int KICK = 0x6162;
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";
  private static final String CARD_SEVEN = "Card_Seven";

  private L140StartNextRoundForfeitBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l140-autobattle-consensus-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyUnilateralNextRoundDoesNotWipeOrAdvance(work.resolve("unilateral.db"));
      verifyLeaveAfterUnilateralNextRoundForfeits(work.resolve("unilateral-leave.db"));
      verifyDisconnectAfterUnilateralNextRoundForfeits(work.resolve("unilateral-dc.db"));
      verifyDualConsensusAdvancesRoundAndUnlocksHighCost(work.resolve("dual-consensus.db"));
      verifyRound2ReadyStateGuardsAndForfeitOnLeave(work.resolve("round2-leave.db"));
      verifyRound2ReadyStateForfeitOnDisconnect(work.resolve("round2-dc.db"));
      verifyNextRoundPreconditionsRejected(work.resolve("preconditions.db"));
      verifyLegacyRoomColumnMigration(work.resolve("legacy-migration.db"));
      System.out.println("PASS: L140StartNextRoundForfeitBypassTest (8/8 passed)");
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

  private static void verifyUnilateralNextRoundDoesNotWipeOrAdvance(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      enterBattleActive(dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);

      check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
          "unilateral 0xD121 must keep round_no=1");
      check("BATTLE_ACTIVE".equals(scalar(db, "SELECT phase FROM p14_auto_room LIMIT 1")),
          "unilateral 0xD121 must keep phase=BATTLE_ACTIVE");
      check("202".equals(scalar(db, "SELECT next_round_actor_id FROM p14_auto_room LIMIT 1")),
          "unilateral 0xD121 must record actor vote");
      check("2".equals(scalar(db, "SELECT count(*) FROM p14_auto_card")),
          "unilateral 0xD121 must keep both decks intact");
      check("POSITIONED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "unilateral 0xD121 must keep owner POSITIONED");
      check("POSITIONED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "unilateral 0xD121 must keep guest POSITIONED");
    }
  }

  private static void verifyLeaveAfterUnilateralNextRoundForfeits(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterBattleActive(dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);

      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='forfeit'")),
          "leave after unilateral 0xD121 must record forfeit log");
      check(Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202")) < 1000,
          "leaver ELO must decrease");
      check(Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201")) > 1000,
          "staying owner ELO must increase");
      check("0".equals(scalar(db, "SELECT next_round_actor_id FROM p14_auto_room WHERE id=" + roomId)),
          "leave reset must clear next_round_actor_id");
    }
  }

  private static void verifyDisconnectAfterUnilateralNextRoundForfeits(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterBattleActive(dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      AutoBattleRooms.onDisconnect(dao, 202);

      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_DISCONNECT'")),
          "disconnect after unilateral 0xD121 must record FORFEIT_DISCONNECT log");
      check(Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202")) < 1000,
          "disconnected guest ELO must decrease");
      check("0".equals(scalar(db, "SELECT next_round_actor_id FROM p14_auto_room WHERE id=" + roomId)),
          "disconnect cleanup must clear next_round_actor_id");
    }
  }

  private static void verifyDualConsensusAdvancesRoundAndUnlocksHighCost(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      enterBattleActive(dao, owner, guest);

      applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);

      check("2".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
          "dual 0xD121 must increment round_no to 2");
      check("CARD_SELECT".equals(scalar(db, "SELECT phase FROM p14_auto_room LIMIT 1")),
          "dual 0xD121 must switch phase to CARD_SELECT");
      check("0".equals(scalar(db, "SELECT next_round_actor_id FROM p14_auto_room LIMIT 1")),
          "dual 0xD121 must reset next_round_actor_id to 0");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_card")),
          "dual 0xD121 must clear both decks");
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner seat must return to READY");
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest seat must return to READY");

      Map<String, Object> round2Select = applyOk(
          dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_SEVEN, true));
      check(Boolean.TRUE.equals(round2Select.get("Result")),
          "round 2 must allow selecting 7-cost card");
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check("0".equals(scalar(db, "SELECT next_round_actor_id FROM p14_auto_room LIMIT 1")),
          "EndBattle must clear stale next_round_actor_id");
    }
  }

  private static void verifyRound2ReadyStateGuardsAndForfeitOnLeave(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterRoundTwoReady(dao, owner, guest);

      assertRejected(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0},
          "owner unready in round 2 must be rejected");
      assertRejected(dao, guest, OP_AUTOBATTLE_READY, new byte[] {0},
          "guest unready in round 2 must be rejected");
      byte[] kickBody = new PacketWriter().bytes(RoleListBuilder.wstr("HeroGuest")).toByteArray();
      assertRejected(dao, owner, KICK, kickBody,
          "kick in round 2 must be rejected");

      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='forfeit'")),
          "leave in round 2 READY state must trigger forfeit");
      check(Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202")) < 1000,
          "round 2 leaver ELO must decrease");
    }
  }

  private static void verifyRound2ReadyStateForfeitOnDisconnect(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterRoundTwoReady(dao, owner, guest);

      AutoBattleRooms.onDisconnect(dao, 202);
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_DISCONNECT'")),
          "disconnect in round 2 READY state must trigger FORFEIT_DISCONNECT");
      check(Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202")) < 1000,
          "round 2 disconnected player ELO must decrease");
    }
  }

  private static void verifyNextRoundPreconditionsRejected(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);

      assertRejected(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY,
          "0xD121 before PHASE_BATTLE_ACTIVE must be rejected");

      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p14_auto_seat SET state='LOCKED' WHERE character_id=202");
      }
      assertRejected(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY,
          "0xD121 when opponent is not POSITIONED must be rejected");
    }
  }

  private static void verifyLegacyRoomColumnMigration(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p14_auto_room(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              title TEXT NOT NULL, stage_id TEXT NOT NULL,
              owner_id INTEGER NOT NULL UNIQUE, cost INTEGER NOT NULL)
            """);
        st.execute("""
            CREATE TABLE p14_auto_seat(
              character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,
              room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,
              seat INTEGER NOT NULL, state TEXT NOT NULL)
            """);
        st.execute("INSERT INTO p14_auto_room(id,title,stage_id,owner_id,cost) VALUES(1,'Legacy','Stage_Alpha',201,0)");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES(201,2001,1,0,'LOCKED')");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES(202,2002,1,1,'READY')");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      AutoBattleRooms.onDisconnect(dao, 202);
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'")),
          "legacy schema without phase/round_no must still forfeit on locked disconnect");
    }
  }

  private static int enterBattleActive(P12WaveStateDao dao, Session owner, Session guest) {
    int roomId = createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
    return roomId;
  }

  private static int enterRoundTwoReady(P12WaveStateDao dao, Session owner, Session guest) {
    int roomId = enterBattleActive(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
    return roomId;
  }

  private static int createAndJoinReady(P12WaveStateDao dao, Session owner, Session guest) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("Room")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq);
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    return roomId;
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static Map<String, Object> applyRaw(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    return reply;
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0 || Boolean.FALSE.equals(result);
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static void assertRejected(
      P12WaveStateDao dao, Session session, int opcode, byte[] body, String message) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0 || Boolean.FALSE.equals(result);
    check(rejected, message + ": " + reply);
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
      st.execute("INSERT INTO account(id,login) VALUES(2001,'OwnerA'),(2002,'GuestA')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),(202,2002,0,'HeroGuest',50)");
    }
    return db;
  }

  private static Path writeCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcA'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcB'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcC'/><AttackType value='MELEE'/><BattleCost value='7'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds>
            <item><key value='1'/><value value='5'/></item>
            <item><key value='2'/><value value='9'/></item>
          </MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, CARD_SEVEN, STAGE);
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
