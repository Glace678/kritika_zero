/* 【模块职责】定向验证自走棋 0x3208 脱敏防窥探、0x92C8 正常布阵与服务端 battle_nonce 随机熵种子。
 * 【上游入口与下游输出】构造临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 断言协议回包与落库种子。
 * 【线程模型与不变量】单 JVM 串行执行，隔离临时目录，不触碰真实存档或外部资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 CardSelection.finish、RoomSql 或 computeSeed 后运行本类 main。
 */

package org.jfzr.hardening;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;

public final class L140DeckLeakAndSeedEntropyTest {
  private static final int CHANGE_POSITION = 0x92C8;
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Entropy";
  private static final String CARD_A = "Card_Melee_A";
  private static final String CARD_B = "Card_Range_B";
  private static final String CARD_C = "Card_Melee_C";
  private static final String CARD_D = "Card_Range_D";
  private static final Pattern HEX32 = Pattern.compile("^[0-9a-f]{32}$");

  private L140DeckLeakAndSeedEntropyTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l140-deck-leak-entropy-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyFinishMasksEnemyDeckAndAllowsMove(work.resolve("mask-move.db"));
      verifyBattleNonceLifecycleAndRotation(work.resolve("nonce-rotation.db"));
      verifyRepeatedIdenticalMatchesProduceUnpredictableSeeds(work.resolve("seed-entropy.db"));
      verifyLegacySchemaMigrationAndEmptyNonceFallback(work.resolve("legacy-migration.db"));
      System.out.println("PASS: L140DeckLeakAndSeedEntropyTest (4/4 passed)");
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

  private static void verifyFinishMasksEnemyDeckAndAllowsMove(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);

      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_C, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_D, true));

      Map<String, Object> firstFinish = applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      ContainerPayload ownerMine = (ContainerPayload) firstFinish.get("MyNewCardsPositions");
      ContainerPayload ownerEnemy = (ContainerPayload) firstFinish.get("EnemyNewCardsPositions");
      check(ownerMine != null && ownerMine.mapEntries().size() == 2,
          "first-locker MyNewCardsPositions must contain 2 cards");
      check(ownerEnemy != null && ownerEnemy.mapEntries().isEmpty(),
          "first-locker EnemyNewCardsPositions must be empty");
      check(Boolean.FALSE.equals(firstFinish.get("IsCanBattle")),
          "first-locker IsCanBattle must be false");
      check(Boolean.TRUE.equals(firstFinish.get("IsRoomOwner")),
          "first-locker IsRoomOwner must be true");

      Map<String, Object> secondFinish = applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      ContainerPayload guestMine = (ContainerPayload) secondFinish.get("MyNewCardsPositions");
      ContainerPayload guestEnemy = (ContainerPayload) secondFinish.get("EnemyNewCardsPositions");
      check(guestMine != null && guestMine.mapEntries().size() == 2,
          "second-locker MyNewCardsPositions must contain 2 cards");
      check(guestEnemy != null && guestEnemy.mapEntries().isEmpty(),
          "second-locker EnemyNewCardsPositions must be empty to prevent deck leak");
      check(Boolean.TRUE.equals(secondFinish.get("IsCanBattle")),
          "second-locker IsCanBattle must remain true");
      check(Boolean.FALSE.equals(secondFinish.get("IsRoomOwner")),
          "second-locker IsRoomOwner must be false");

      applyOk(dao, guest, CHANGE_POSITION, moveBody(5, 2, CARD_B));
      check("5,2".equals(scalar(db,
          "SELECT pos_x || ',' || pos_y FROM p14_auto_card WHERE character_id=202 AND card_id='" + CARD_B + "'")),
          "second-locker must be able to move cards via 0x92C8 in LOCKED state");

      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      check("POSITIONED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner must reach POSITIONED");
      check("POSITIONED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest must reach POSITIONED");
    }
  }

  private static void verifyBattleNonceLifecycleAndRotation(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createRoom(dao, owner);

      String nonceCreate = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceCreate, "create must generate 32-hex battle_nonce");

      byte[] listReq = new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray();
      Map<String, Object> listReply = applyOk(dao, owner, OP_AUTOBATTLE_ROOM_LIST, listReq);
      ContainerPayload roomInfos = (ContainerPayload) listReply.get("RoomInfos");
      check(roomInfos != null && roomInfos.arrayItems().size() == 1, "room list must return 1 room");
      String wireText = new String(roomInfos.arrayItems().getFirst(), StandardCharsets.ISO_8859_1);
      check(!wireText.contains(nonceCreate) && !listReply.toString().contains(nonceCreate),
          "room list must never expose battle_nonce");

      joinAndReady(dao, owner, guest, roomId);
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {0});
      String nonceUnready = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceUnready, "ready(false) must keep valid 32-hex battle_nonce");
      check(!nonceCreate.equals(nonceUnready), "ready(false) must rotate battle_nonce");

      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      String nonceLeave = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceLeave, "leave must keep valid 32-hex battle_nonce");
      check(!nonceUnready.equals(nonceLeave), "guest leave must rotate battle_nonce");

      joinAndReady(dao, owner, guest, roomId);
      playToBattleActive(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      String nonceSingleVote = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      check(nonceLeave.equals(nonceSingleVote),
          "single-side startNextRound vote must not rotate battle_nonce early");
      check("BATTLE_ACTIVE".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "single-side startNextRound vote must keep room in BATTLE_ACTIVE");
      check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId)),
          "single-side startNextRound vote must not advance round_no");
      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      String nonceNextRound = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceNextRound, "startNextRound must keep valid 32-hex battle_nonce");
      check(!nonceLeave.equals(nonceNextRound), "startNextRound must rotate battle_nonce");
      check("CARD_SELECT".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "dual startNextRound consensus must transition to CARD_SELECT");
      check("2".equals(scalar(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId)),
          "dual startNextRound consensus must advance round_no to 2");

      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      String nonceSettled = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceSettled, "endBattle must keep valid 32-hex battle_nonce");
      check(!nonceNextRound.equals(nonceSettled), "endBattle must rotate battle_nonce");
    }
  }

  private static void verifyRepeatedIdenticalMatchesProduceUnpredictableSeeds(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createRoom(dao, owner);
      joinRoom(dao, guest, roomId);

      List<AutoBattleRooms.PlacedCard> ownerDeck = List.of(
          new AutoBattleRooms.PlacedCard(CARD_A, 0, 0, 3, "MELEE"));
      List<AutoBattleRooms.PlacedCard> guestDeck = List.of(
          new AutoBattleRooms.PlacedCard(CARD_B, 0, 0, 3, "RANGE"));
      String zeroEntropySeed = AutoBattleRooms.resolveDeterministic(
          roomId, STAGE, 8, ownerDeck, guestDeck, 201, 202, 1000, 1000).seedHex();
      String compatSeed = AutoBattleRooms.resolveDeterministic(
          roomId, STAGE, 8, ownerDeck, guestDeck, 201, 202, 1000, 1000, "").seedHex();
      check(zeroEntropySeed.equals(compatSeed),
          "9-arg resolveDeterministic must stay compatible with empty-nonce 10-arg overload");

      Set<String> observedSeeds = new HashSet<>();
      for (int match = 1; match <= 4; match++) {
        applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
        applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
        playToBattleActive(dao, owner, guest);
        applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
        applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);

        String seedHex = scalar(db,
            "SELECT seed_hex FROM p14_auto_battle_log WHERE battle_id=" + match);
        checkHex32(seedHex, "settled seed_hex must be 32-char hex");
        check(!zeroEntropySeed.equals(seedHex),
            "settled seed_hex must differ from zero-entropy offline SHA-256");
        check(observedSeeds.add(seedHex),
            "repeated identical matches must produce distinct seed_hex values");
      }
    }
  }

  private static void verifyLegacySchemaMigrationAndEmptyNonceFallback(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p14_auto_room(
              id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND 2147483647),
              title TEXT NOT NULL,stage_id TEXT NOT NULL,owner_id INTEGER NOT NULL UNIQUE,
              cost INTEGER NOT NULL CHECK(cost=0),
              phase TEXT NOT NULL DEFAULT 'LOBBY',
              round_no INTEGER NOT NULL DEFAULT 1)
            """);
        st.execute("""
            CREATE TABLE p14_auto_seat(
              character_id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,
              room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,
              seat INTEGER NOT NULL CHECK(seat IN(0,1)),state TEXT NOT NULL,
              UNIQUE(room_id,seat),UNIQUE(room_id,account_id))
            """);
        st.execute("""
            CREATE TABLE p14_auto_card(
              character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,
              card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,
              PRIMARY KEY(character_id,card_id),UNIQUE(character_id,pos_x,pos_y))
            """);
        st.execute("INSERT INTO p14_auto_room(id,title,stage_id,owner_id,cost,phase,round_no)"
            + " VALUES(7,'LegacyRoom','" + STAGE + "',201,0,'BATTLE_ACTIVE',1)");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state)"
            + " VALUES(201,2001,7,0,'POSITIONED'),(202,2002,7,1,'POSITIONED')");
        st.execute("INSERT INTO p14_auto_card(character_id,card_id,pos_x,pos_y)"
            + " VALUES(201,'" + CARD_A + "',0,0),(202,'" + CARD_B + "',0,0)");
      }

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      List<AutoBattleRooms.PlacedCard> ownerDeck = List.of(
          new AutoBattleRooms.PlacedCard(CARD_A, 0, 0, 3, "MELEE"));
      List<AutoBattleRooms.PlacedCard> guestDeck = List.of(
          new AutoBattleRooms.PlacedCard(CARD_B, 0, 0, 3, "RANGE"));
      String zeroEntropySeed = AutoBattleRooms.resolveDeterministic(
          7, STAGE, 8, ownerDeck, guestDeck, 201, 202, 1000, 1000).seedHex();

      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      String settledSeed = scalar(db, "SELECT seed_hex FROM p14_auto_battle_log LIMIT 1");
      checkHex32(settledSeed, "legacy room settlement must record valid 32-hex seed");
      check(!zeroEntropySeed.equals(settledSeed),
          "legacy room with empty battle_nonce must not degrade to zero-entropy seed");
      String rotatedNonce = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=7");
      checkHex32(rotatedNonce, "legacy room must persist fresh 32-hex battle_nonce after settlement");
    }
  }

  private static void playToBattleActive(P12WaveStateDao dao, Session owner, Session guest) {
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
  }

  private static int createAndJoinReady(P12WaveStateDao dao, Session owner, Session guest) {
    int roomId = createRoom(dao, owner);
    joinAndReady(dao, owner, guest, roomId);
    return roomId;
  }

  private static int createRoom(P12WaveStateDao dao, Session owner) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("Room")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq);
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    return roomId;
  }

  private static void joinRoom(P12WaveStateDao dao, Session guest, int roomId) {
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
  }

  private static void joinAndReady(P12WaveStateDao dao, Session owner, Session guest, int roomId) {
    joinRoom(dao, guest, roomId);
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static byte[] moveBody(int x, int y, String cardId) {
    return new PacketWriter().u32(x).u32(y).bytes(RoleListBuilder.wstr(cardId)).toByteArray();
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
            <item><key value='%s'/><value><NpcId value='NpcC'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcD'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item><item><key value='2'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, CARD_C, CARD_D, STAGE);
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

  private static void checkHex32(String value, String message) {
    check(value != null && HEX32.matcher(value).matches(),
        message + ", got: " + value);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
