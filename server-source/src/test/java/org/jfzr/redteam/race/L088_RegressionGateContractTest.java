// 【模块职责】独立哨兵测试，验证 R4 城镇/公会/账号归属守卫正负对照与 S2C 2884 协议字段契约差异。
// 【上游入口与下游输出】独立 main 入口；驱动 P12WaveRouter、PvpMatchService、StageRankingStore 与 P12BinaryWireCodec。
// 【线程模型与不变量】每组用例独占临时 SQLite，绝不弱化生产安全守卫，清晰区分 R4 夹具漂移与协议契约错配。
// 【安全修改指南（供人类与轻量 AI 阅读）】锁解除后校准基线回归或修复 S2C 2884 契约后必须重跑本类 main。
package org.jfzr.redteam.race;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L088_RegressionGateContractTest {
  private static final int OP_AUTOBATTLE_POSITIONED = 0x2EC2;
  private static final int S2C_END_BATTLE = 0x29F0;
  private static final int S2C_GOLD_SYNC = 9317;
  private static final int S2C_SEARCH_ARENA_RANK = 2884;
  private static final int S2C_LIST_ARENA_RANK = 53940;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_L088";
  private static final String CARD_A = "Card_L088_A";
  private static final String CARD_B = "Card_L088_B";

  private static int assertions = 0;

  private L088_RegressionGateContractTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l088-regression-gate-contract-");
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    try {
      Path resourceRoot = writeSyntheticAutoBattleCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());

      verifyBettingTownSceneGuard(work.resolve("betting.db"));
      verifySiegeGuildMembershipGuard(work.resolve("siege.db"));
      verifyAutoBattleActiveAccountOwnerGuard(work, work.resolve("autobattle.db"));
      verifyS2c2884ProtocolContractDrift(work.resolve("ranking.db"));

      System.out.println(
          "L088_RegressionGateContractTest PASSED (" + assertions + " assertions)");
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      restoreProperty("jfzr.resourceRoot", prevResourceRoot);
      deleteTree(work);
    }
  }

  private static void verifyBettingTownSceneGuard(Path dbPath) throws Exception {
    try (Database db = openSeededDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EconomyService.openBettingRound(dao, 8801, System.currentTimeMillis() + 60_000L, 0);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session online = onlineSession("l088-bet-online", channel, 101, 1001L, "AliceTown");
        byte[] p8 = new PacketWriter().u32(1).u32(100).toByteArray();
        byte[] p12 = new PacketWriter().u32(1).u32(0).u32(200).toByteArray();
        byte[] p16 = new PacketWriter().u32(1).u32(0).u64(300L).toByteArray();

        online.villageEntry(true);
        long goldBeforeTown = goldOf(db, 101);
        check(dispatchBettingResult(db, online, p8, 1) == 0,
            "villageEntry(true) accepts 8B+3B betting packet");
        check(dispatchBettingResult(db, online, p12, 2) == 0,
            "villageEntry(true) accepts 12B+3B betting packet");
        check(dispatchBettingResult(db, online, p16, 3) == 0,
            "villageEntry(true) accepts 16B+3B betting packet");
        check(goldOf(db, 101) == goldBeforeTown - 600L,
            "villageEntry(true) debits exact 600 gold across 8B/12B/16B stakes");

        online.villageEntry(false);
        long goldBeforeField = goldOf(db, 101);
        check(dispatchBettingResult(db, online, p8, 4) == 1,
            "villageEntry(false) rejects 8B+3B betting packet via R4 town guard");
        check(dispatchBettingResult(db, online, p12, 5) == 1,
            "villageEntry(false) rejects 12B+3B betting packet via R4 town guard");
        check(dispatchBettingResult(db, online, p16, 6) == 1,
            "villageEntry(false) rejects 16B+3B betting packet via R4 town guard");
        check(goldOf(db, 101) == goldBeforeField,
            "villageEntry(false) rejection leaves wallet gold untouched");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifySiegeGuildMembershipGuard(Path dbPath) throws Exception {
    try (Database db = openSeededDatabase(dbPath)) {
      seedGuildAndMember(db, 9001L, 1201);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      byte[] siegeBody = new PacketWriter().u32(1).u64(9001L).u8(0).toByteArray();

      Map<String, Object> nonMemberJoin =
          sendPvpBody(dao, 1202, "Outsider", PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeBody);
      check(Integer.valueOf(1).equals(nonMemberJoin.get("Result")),
          "non-member OP_JOIN_SIEGE_ENTRY rejected with Result=1");
      check(asInt(nonMemberJoin, "RoomNumber") == 0,
          "non-member OP_JOIN_SIEGE_ENTRY creates no siege room");

      Map<String, Object> memberJoin =
          sendPvpBody(dao, 1201, "SiegeHost", PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeBody);
      int siegeRoom = asInt(memberJoin, "RoomNumber");
      check(Integer.valueOf(0).equals(memberJoin.get("Result")) && siegeRoom > 0,
          "seeded guild member OP_JOIN_SIEGE_ENTRY returns Result=0 and positive RoomNumber");

      assertSiegeStrangerJoinRejected(dao, siegeRoom, 1299, "SiegeStranger", false);
      assertSiegeStrangerJoinRejected(dao, siegeRoom, 1299, "SiegeStranger", true);
    }
  }

  private static void assertSiegeStrangerJoinRejected(
      P12WaveStateDao dao, int roomSerial, int intruderId, String name, boolean watch)
      throws Exception {
    byte[] body = new PacketWriter().u32(roomSerial).u16(0).u8(watch ? 1 : 0).toByteArray();
    Map<String, Object> reply = sendPvpBody(dao, intruderId, name, PvpMatchService.OP_JOIN_ROOM, body);
    check("FAIL".equals(reply.get("Result")),
        "stranger OP_JOIN_ROOM(watch=" + watch + ") on siege room returns FAIL");
    long rows = queryLong(
        dao.database(),
        "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        roomSerial,
        intruderId);
    check(rows == 0L, "stranger OP_JOIN_ROOM(watch=" + watch + ") writes 0 pvp_room_member rows");
  }

  private static void verifyAutoBattleActiveAccountOwnerGuard(Path work, Path dbPath)
      throws Exception {
    try (Database db = openSeededDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      EmbeddedChannel ownerCh = new EmbeddedChannel();
      EmbeddedChannel guestCh = new EmbeddedChannel();
      Session owner = onlineSession("l088-ab-owner", ownerCh, 201, 2001L, "OwnerA");
      Session guest = onlineSession("l088-ab-guest", guestCh, 202, 2002L, "GuestA");
      try (GameContext ctx = openGameContext(work, db)) {
        ctx.sessions().add(owner);
        ctx.sessions().add(guest);
        preparePositionedBattle(dao, owner, guest);

        check(!ctx.sessions().isActiveAccountOwner(owner),
            "sessions().add() alone does not bind active account ownership");
        boolean rejected = P12WaveRouter.tryHandle(
            ctx, owner, signedPacket(OP_AUTOBATTLE_END, EMPTY));
        check(!rejected,
            "P12WaveRouter.tryHandle rejects OP_AUTOBATTLE_END before claimAccountOwnership");
        check(drainPackets(ownerCh).isEmpty() && drainPackets(guestCh).isEmpty(),
            "rejected OP_AUTOBATTLE_END emits 0 outbound frames");

        ctx.sessions().claimAccountOwnership(owner);
        ctx.sessions().claimAccountOwnership(guest);
        check(ctx.sessions().isActiveAccountOwner(owner),
            "claimAccountOwnership binds owner session as active account owner");
        check(ctx.sessions().isActiveAccountOwner(guest),
            "claimAccountOwnership binds guest session as active account owner");

        boolean handled = P12WaveRouter.tryHandle(
            ctx, owner, signedPacket(OP_AUTOBATTLE_END, EMPTY));
        check(handled,
            "P12WaveRouter.tryHandle handles OP_AUTOBATTLE_END after claimAccountOwnership");
        assertAutoBattleEndFrames(db, ownerCh, guestCh);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ownerCh.finishAndReleaseAll();
        guestCh.finishAndReleaseAll();
      }
    }
  }

  private static void assertAutoBattleEndFrames(
      Database db, EmbeddedChannel ownerCh, EmbeddedChannel guestCh) throws Exception {
    List<Packet> ownerFrames = drainPackets(ownerCh);
    List<Packet> guestFrames = drainPackets(guestCh);
    check(findPacket(ownerFrames, S2C_END_BATTLE) != null,
        "owner receives 0x29F0 EndBattle reply");
    check(findPacket(ownerFrames, S2C_GOLD_SYNC) != null,
        "owner receives gold sync packet (9317)");
    check(findPacket(guestFrames, S2C_END_BATTLE) != null,
        "online guest receives pushed 0x29F0 EndBattle");
    check(findPacket(guestFrames, S2C_GOLD_SYNC) != null,
        "online guest receives gold sync packet (9317)");
    check(queryLong(db, "SELECT COUNT(*) FROM p14_auto_battle_log") == 1L,
        "OP_AUTOBATTLE_END persists exactly 1 battle log");
  }

  private static void verifyS2c2884ProtocolContractDrift(Path dbPath) throws Exception {
    P12BinaryWireCodec.RouteSchema searchRoute =
        P12BinaryWireCodec.route(P12CombatStageService.OP_SEARCH_ARENA_RANK);
    check(searchRoute != null && searchRoute.s2cOpcode() == S2C_SEARCH_ARENA_RANK,
        "0x17F1 maps to S2C 2884");
    check(searchRoute.fields().size() == 12,
        "S2C 2884 route schema exposes 12 fields");

    Set<String> wireFields = new LinkedHashSet<>();
    for (P12BinaryWireCodec.FieldSpec field : searchRoute.fields()) {
      wireFields.add(field.name());
    }
    Set<String> writerKeys = invokeWriteRankEntryFieldsKeys(false);
    Set<String> missingInWire = new LinkedHashSet<>(writerKeys);
    missingInWire.removeAll(wireFields);
    check(missingInWire.equals(Set.of("UpdateDateTime")),
        "StageRankingStore.writeRankEntryFields vs S2C 2884 diff must isolate UpdateDateTime: "
            + missingInWire);

    P12BinaryWireCodec.RouteSchema listRoute =
        P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_ARENA_RANK);
    check(listRoute != null && listRoute.s2cOpcode() == S2C_LIST_ARENA_RANK,
        "0xF27F maps to S2C 53940");
    check(hasField(listRoute, "UpdateDateTime"),
        "list route S2C 53940 includes UpdateDateTime for contrast with S2C 2884");

    assertLive0x17F1DecodeMissingUpdateDateTime(dbPath, searchRoute);
    System.out.println(
        "[L088 Contract Report] S2C 2884 (0x17F1) fields=" + wireFields.size()
            + ", writerKeys=" + writerKeys.size()
            + ", missingInWire=" + missingInWire);
  }

  private static void assertLive0x17F1DecodeMissingUpdateDateTime(
      Path dbPath, P12BinaryWireCodec.RouteSchema searchRoute) throws Exception {
    try (Database db = openSeededDatabase(dbPath)) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        boolean recorded = StageRankingStore.recordArenaClear(
            dao, 101, "ArenaAce", 1, 70, 12, 95_000, 30_000L, 120_000L, true);
        check(recorded, "seed arena rank record for live 0x17F1 check");
        Session caller = offlineSession("l088-rank", 101, 1001L, "ArenaAce");
        List<Packet> replies = new ArrayList<>();
        P12WaveRouter.dispatch(
            db,
            caller,
            new Packet(
                P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr("arenaace")),
            replies::add);
        check(replies.size() == 1 && replies.get(0).opcode() == S2C_SEARCH_ARENA_RANK,
            "live 0x17F1 dispatch emits S2C 2884 reply");
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeReply(searchRoute, replies.get(0).body());
        check(asInt(decoded, "Result") == 0 && "ArenaAce".equals(decoded.get("PlayerId")),
            "live S2C 2884 decodes Result=0 and PlayerId=ArenaAce");
        check(!decoded.containsKey("UpdateDateTime"),
            "live S2C 2884 decode omits UpdateDateTime (root cause of NPE at regression:296)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static Set<String> invokeWriteRankEntryFieldsKeys(boolean isMonsterWave) throws Exception {
    Method method = StageRankingStore.class.getDeclaredMethod(
        "writeRankEntryFields",
        Map.class,
        StageRankingStore.StageRankEntry.class,
        int.class,
        boolean.class);
    method.setAccessible(true);
    Map<String, Object> captured = new LinkedHashMap<>();
    method.invoke(null, captured, null, 1, isMonsterWave);
    return captured.keySet();
  }

  private static boolean hasField(P12BinaryWireCodec.RouteSchema route, String fieldName) {
    for (P12BinaryWireCodec.FieldSpec field : route.fields()) {
      if (fieldName.equals(field.name())) {
        return true;
      }
    }
    return false;
  }

  private static int dispatchBettingResult(Database db, Session actor, byte[] payload, int seq) {
    byte[] wrapped = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, payload, seq);
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EconomyService.OP_BETTING_REQUEST, wrapped), sink::add);
    check(sink.size() == 1, "betting dispatch emits exactly 1 reply packet");
    var route = P12BinaryWireCodec.route(P12EconomyService.OP_BETTING_REQUEST);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, sink.get(0).body());
    return asInt(decoded, "Result");
  }

  private static Map<String, Object> sendPvpBody(
      P12WaveStateDao dao, int characterId, String name, int opcode, byte[] body) {
    Session session = offlineSession("l088-pvp-" + characterId, characterId, characterId, name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, characterId, session, new Packet(opcode, body), out);
    return out;
  }

  private static void preparePositionedBattle(P12WaveStateDao dao, Session owner, Session guest) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("L088Room")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    int roomId = asInt(applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq), "RoomNumber");
    check(roomId > 0, "auto-battle room created");
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyAutoBattleOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
    applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyAutoBattleOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyAutoBattleOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyAutoBattleOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_POSITIONED, EMPTY);
    applyAutoBattleOk(dao, guest, OP_AUTOBATTLE_POSITIONED, EMPTY);
    applyAutoBattleOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
  }

  private static Map<String, Object> applyAutoBattleOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = (result instanceof Number n && n.intValue() != 0)
        || Boolean.FALSE.equals(result);
    check(!rejected, "auto-battle op 0x" + Integer.toHexString(opcode) + " succeeded: " + reply);
    return reply;
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(cardId))
        .u8(select ? 1 : 0)
        .toByteArray();
  }

  private static Database openSeededDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES"
          + "(1001,'AliceTown'),(2001,'OwnerA'),(2002,'GuestA')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES"
          + "(101,1001,0,'AliceTown',50,100000),"
          + "(201,2001,0,'HeroOwner',50,50000),"
          + "(202,2002,0,'HeroGuest',50,50000)");
    }
    return db;
  }

  private static void seedGuildAndMember(Database db, long guildId, int characterId)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) "
          + "VALUES(" + guildId + ",'L088Guild'," + characterId + ",3,30,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) "
          + "VALUES(" + characterId + "," + guildId + ",'MASTER',1000)");
    }
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("ctx.db").toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
    }
  }

  private static Session offlineSession(String id, int charId, long accountId, String name) {
    Session session = new Session(id, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Session onlineSession(
      String id, EmbeddedChannel ch, int charId, long accountId, String name) {
    Session session = new Session(id, ch, Stage.GAME);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] out = Arrays.copyOf(payload, payload.length + 3);
    out[payload.length] = (byte) (seq & 0xFF);
    byte[] frame = new PacketWriter()
        .u16(FrameCodec.HEADER_LEN + out.length)
        .u16(FrameCodec.HASH_NETSTREAM)
        .u16(opcode)
        .bytes(payload)
        .u8(seq & 0xFF)
        .toByteArray();
    int crc = computeCrc16(frame);
    out[out.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    out[out.length - 1] = (byte) (crc & 0xFF);
    return out;
  }

  private static Packet signedPacket(int opcode, byte[] body) {
    return new Packet(opcode, wrapNativeEnvelope(opcode, body, 0));
  }

  private static int computeCrc16(byte[] frame) {
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 0xFF) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int shifted = crc << 1;
        crc = ((crc & 0x8000) == 0 ? shifted : (shifted ^ 0x8005)) & 0xFFFF;
      }
    }
    return crc;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        decodeChannelBuffer(buf, out);
      }
    }
    return out;
  }

  private static void decodeChannelBuffer(ByteBuf buf, List<Packet> out) {
    try {
      byte[] raw = new byte[buf.readableBytes()];
      buf.readBytes(raw);
      int pos = 0;
      while (pos + FrameCodec.HEADER_LEN <= raw.length) {
        int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
        int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
        byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
        out.add(new Packet(op, body));
        pos += len;
      }
    } finally {
      buf.release();
    }
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
  }

  private static Path writeSyntheticAutoBattleCatalog(Path root) throws Exception {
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

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = ?", charId);
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int asInt(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "expected numeric field " + key + " in " + map);
    return ((Number) value).intValue();
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L088_RegressionGateContractTest FAILED: " + label);
    }
  }
}
