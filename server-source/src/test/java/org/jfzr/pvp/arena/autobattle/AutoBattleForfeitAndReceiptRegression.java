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
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class AutoBattleForfeitAndReceiptRegression {
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";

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
      verifyDeletedOwnerDoesNotSoftlockGuest(work.resolve("deleted-owner.db"));
      System.out.println("PASS: AutoBattleForfeitAndReceiptRegression (4/4 passed)");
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

  private static void verifyDeletedOwnerDoesNotSoftlockGuest(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoin(dao, owner, guest);

      // (a) Soft-delete owner; guest OP_AUTOBATTLE_LEAVE should purge zombie room and succeed.
      softDeleteCharacter(db, 201);
      Map<String, Object> kickReply = new HashMap<>();
      AutoBattleRooms.apply(dao, guest.characterId(), guest,
          new Packet(0x6162, new PacketWriter().bytes(RoleListBuilder.wstr("HeroOwner")).toByteArray()),
          kickReply);
      check(isRejected(kickReply), "guest kick on deleted-owner room must still reject");

      Map<Integer, String> leaveChanges = applyOkChanges(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      check("LEFT".equals(leaveChanges.get(202)), "leave changes must project guest LEFT");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + roomId)),
          "zombie room must be deleted on guest leave");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "zombie seats must be cascaded on guest leave");
      check("LEFT".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=202")),
          "guest session must project LEFT after zombie room leave");

      // (b) Second scenario: soft-delete owner; guest OP_AUTOBATTLE_CREATE should auto-unbind and create.
      restoreCharacter(db, 201);
      int zombieRoomId = createAndJoin(dao, owner, guest);
      softDeleteCharacter(db, 201);
      Map<String, Object> created = applyOk(dao, guest, OP_AUTOBATTLE_CREATE, createRoomReq("GuestRoom"));
      int newRoomId = ((Number) created.get("RoomNumber")).intValue();
      check(newRoomId > 0 && newRoomId != zombieRoomId, "guest must create a fresh room");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + zombieRoomId)),
          "zombie room must be deleted on guest create");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + newRoomId + " AND owner_id=202")),
          "guest new room must exist");
      check("ROOM_OPEN".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=202")),
          "guest session must project ROOM_OPEN after creating new room");

      // (c) Normal live-owner room remains protected by requireFree and normal leave.
      restoreCharacter(db, 201);
      applyOk(dao, owner, OP_AUTOBATTLE_JOIN, joinRoomReq(newRoomId));
      Map<String, Object> dupCreate = new HashMap<>();
      AutoBattleRooms.apply(dao, owner.characterId(), owner,
          new Packet(OP_AUTOBATTLE_CREATE, createRoomReq("Blocked")), dupCreate);
      check(isRejected(dupCreate), "seated guest in live-owner room must still be rejected by requireFree");
      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + newRoomId)),
          "live-owner room must remain open after guest leaves");
    }
  }

  private static int createAndJoin(P12WaveStateDao dao, Session owner, Session guest) {
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createRoomReq("Room"));
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinRoomReq(roomId));
    return roomId;
  }

  private static byte[] createRoomReq(String title) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(title)).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
  }

  private static byte[] joinRoomReq(int roomId) {
    return new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
  }

  private static void softDeleteCharacter(Database db, int characterId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET delete_at=1700000000000 WHERE id=" + characterId);
    }
  }

  private static void restoreCharacter(Database db, int characterId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET delete_at=NULL WHERE id=" + characterId);
    }
  }

  private static String settleAsGuestLeavingOwnerPending(
      Database db, P12WaveStateDao dao, Session owner, Session guest) throws Exception {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    Map<String, Object> guestEnd = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
    check(Boolean.FALSE.equals(guestEnd.get("IsRoomOwner")), "guest settlement reply IsRoomOwner");
    String pendingState = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201");
    check(pendingState.startsWith("SETTLED_PENDING:"),
        "owner must enter SETTLED_PENDING after guest settles, got: " + pendingState);
    return pendingState;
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
    check(!isRejected(reply), "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static Map<Integer, String> applyOkChanges(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    Map<Integer, String> changes =
        AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    check(!isRejected(reply), "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return changes;
  }

  private static boolean isRejected(Map<String, Object> reply) {
    Object result = reply.get("Result");
    return result instanceof Number n && n.intValue() != 0 || Boolean.FALSE.equals(result);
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
