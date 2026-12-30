/* 【模块职责】验证自走棋单边锁卡断线判负与房主待领战报覆写保护。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 与 onDisconnect 并断言落库状态。
 * 【线程模型与不变量】单 JVM 串行执行，不触碰真实存档或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 AutoBattleRooms 断线、离房或回执领取逻辑后运行本类 main。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class AutoBattleForfeitAndReceiptRegression {
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";
  private static final String CARD_SEVEN = "Card_Seven";

  private AutoBattleForfeitAndReceiptRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("autobattle-forfeit-receipt-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyAsymmetricLockDisconnectForfeits(work.resolve("asymmetric.db"));
      verifyGuestDisconnectPreservesOwnerPendingReceipt(work.resolve("guest-disconnect.db"));
      verifyGuestLeavePreservesOwnerPendingReceipt(work.resolve("guest-leave.db"));
      verifyPrematureEndBattleRejected(work.resolve("premature-end.db"));
      verifyFullRoundStateAndRoomListIsPlaying(work.resolve("is-playing.db"));
      verifyMultiRoundCostProgression(work.resolve("multi-round.db"), work.resolve("res-multi"));
      verifyTeleportToVillageCleanup(work.resolve("teleport.db"));
      System.out.println("PASS: AutoBattleForfeitAndReceiptRegression (7/7 passed)");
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

  private static void verifyAsymmetricLockDisconnectForfeits(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      check("LOCKED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner must be LOCKED");
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest must remain READY");

      AutoBattleRooms.onDisconnect(dao, 202);

      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_DISCONNECT'")),
          "asymmetric lock disconnect must record forfeit battle log");
      int ownerRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201"));
      int guestRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202"));
      check(ownerRating > 1000, "owner ELO must increase on asymmetric disconnect forfeit");
      check(guestRating < 1000, "guest ELO must decrease on asymmetric disconnect forfeit");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guest seat must be removed");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner seat must reset to WAITING after forfeit disconnect");
    }
  }

  private static void verifyGuestDisconnectPreservesOwnerPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsGuestLeavingOwnerPending(db, dao, owner, guest);

      AutoBattleRooms.onDisconnect(dao, 202);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guest seat must be removed");
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "guest disconnect must preserve owner SETTLED_PENDING state");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'")),
          "guest disconnect after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      assertOwnerReceiptClaimed(db, receipt);
    }
  }

  private static void verifyGuestLeavePreservesOwnerPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsGuestLeavingOwnerPending(db, dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "leaving guest seat must be removed");
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "guest leave must preserve owner SETTLED_PENDING state");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='forfeit'")),
          "guest leave after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      assertOwnerReceiptClaimed(db, receipt);
    }
  }

  private static String settleAsGuestLeavingOwnerPending(
      Database db, P12WaveStateDao dao, Session owner, Session guest) throws Exception {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
    Map<String, Object> guestEnd = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
    check(Boolean.FALSE.equals(guestEnd.get("IsRoomOwner")), "guest settlement reply IsRoomOwner");
    String pendingState = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201");
    check(pendingState.startsWith("SETTLED_PENDING:"),
        "owner must enter SETTLED_PENDING after guest settles, got: " + pendingState);
    return pendingState;
  }

  private static void verifyPrematureEndBattleRejected(Path dbPath) throws Exception {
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
      applyRejected(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check("0".equals(scalar(db,
          "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_auto_battle_log'")),
          "premature EndBattle before 0xD72B must not create or write p14_auto_battle_log");
    }
  }

  private static void verifyFullRoundStateAndRoomListIsPlaying(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoinReady(dao, owner, guest);
      check(!roomListIsPlaying(dao, owner), "lobby room must report IsPlaying=0");

      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      check(roomListIsPlaying(dao, owner), "room after 0xEB5B must report IsPlaying=1");

      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      check(roomListIsPlaying(dao, owner), "room in BATTLE_ACTIVE must report IsPlaying=1");

      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check(!roomListIsPlaying(dao, owner), "room reset to LOBBY after settlement must report IsPlaying=0");
      applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
          "settled match must record 1 battle log");
    }
  }

  private static void verifyMultiRoundCostProgression(Path dbPath, Path multiRoot) throws Exception {
    String prev = System.getProperty("jfzr.resourceRoot");
    try {
      writeMultiRoundCatalog(multiRoot);
      System.setProperty("jfzr.resourceRoot", multiRoot.toString());
      try (Database db = openDatabase(dbPath)) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session owner = actor(201, 2001L, "OwnerA");
        Session guest = actor(202, 2002L, "GuestA");
        createAndJoinReady(dao, owner, guest);
        applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
        applyRejected(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_SEVEN, true));

        applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
        applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
        applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
        applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
        applyOk(dao, owner, POSITIONED, EMPTY);
        applyOk(dao, guest, POSITIONED, EMPTY);
        applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
        applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
        check("2".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
            "StartNextRound must increment round_no to 2");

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
        applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
        check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
            "EndBattle must reset round_no to 1");
      }
    } finally {
      System.setProperty("jfzr.resourceRoot", prev);
    }
  }

  private static void verifyTeleportToVillageCleanup(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      applyRejected(dao, owner, OP_AUTOBATTLE_TELEPORT_VILLAGE, EMPTY);
      createAndJoinReady(dao, owner, guest);
      Map<String, Object> teleported = applyOk(dao, owner, OP_AUTOBATTLE_TELEPORT_VILLAGE, EMPTY);
      check(Integer.valueOf(0).equals(teleported.get("Result")),
          "TeleportToVillage must return Result=0");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "TeleportToVillage by owner must leave 0 rooms");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "TeleportToVillage by owner must leave 0 seats");
    }
  }

  private static boolean roomListIsPlaying(P12WaveStateDao dao, Session session) {
    byte[] req = new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray();
    Map<String, Object> reply = applyOk(dao, session, OP_AUTOBATTLE_ROOM_LIST, req);
    ContainerPayload payload = (ContainerPayload) reply.get("RoomInfos");
    check(payload != null && payload.arrayItems().size() == 1, "expected 1 room in GetRoomList");
    SocialBody body = new SocialBody(new Packet(0, payload.arrayItems().getFirst()));
    body.bit();
    return body.bit();
  }

  private static void applyRejected(P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0 || Boolean.FALSE.equals(result);
    check(rejected, "expected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
  }

  private static void writeMultiRoundCatalog(Path root) throws Exception {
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
  }

  private static void assertOwnerReceiptClaimed(Database db, Map<String, Object> receipt) throws Exception {
    check(((Number) receipt.get("CurrentRound")).intValue() > 0, "claimed receipt must include CurrentRound");
    check(Boolean.TRUE.equals(receipt.get("IsRoomOwner")), "claimed receipt must set IsRoomOwner=true");
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
        "claiming pending receipt must not duplicate battle log");
    check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
        "owner seat must reset to WAITING after claiming receipt");
    check("ROOM_OPEN".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=201")),
        "owner session must project ROOM_OPEN after claiming receipt");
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
      st.execute("INSERT INTO account(id,login) VALUES(2001,'OwnerA'),(2002,'GuestA')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),(202,2002,0,'HeroGuest',50)");
    }
    return db;
  }

  private static Path writeSyntheticCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcA'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcB'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, STAGE);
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
