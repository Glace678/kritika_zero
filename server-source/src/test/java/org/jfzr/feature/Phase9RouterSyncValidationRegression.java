// 【模块职责】验证 Phase9GameplayRouter 实时面板回推（含 0xE6AA 失败不回推）、0xE990 校验与 Phase9Replies.cardReply 只读查询。
// 【上游入口与下游输出】通过 GameContext + EmbeddedChannel 驱动 Phase9GameplayRouter.handle，并核验 0x221A 状态包与只读回包。
// 【线程模型与不变量】单线程独立临时 SQLite 与临时 XML 目录，不触碰生产库或 PlayerStatusCalculator。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更路由同步白名单、0xE990 背包校验或 cardReply 查询路径后须重跑本回归。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase9RouterSyncValidationRegression {
  private static final int OP_STATUS_SYNC = 0x221A;
  private static int assertions;

  private Phase9RouterSyncValidationRegression() {}

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static Packet wirePacket(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] current = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + current.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    current[current.length - 2] = (byte) (crc >>> 8);
    current[current.length - 1] = (byte) crc;
    return new Packet(op, current);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var out = new ArrayList<Packet>();
    for (ByteBuf buf = channel.readOutbound(); buf != null; buf = channel.readOutbound()) {
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        check(len == buf.readableBytes() + 6, "frame length mismatch");
        byte[] body = new byte[len - 6];
        buf.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static boolean hasOpcode(List<Packet> packets, int op) {
    return packets.stream().anyMatch(p -> p.opcode() == op);
  }

  private static Packet findOpcode(List<Packet> packets, int op) {
    return packets.stream().filter(p -> p.opcode() == op).findFirst().orElse(null);
  }

  private static int statusOf(Packet packet) {
    return ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("p9-router-sync-reg-");
    try {
      Path resRoot = prepareResources(tmp.resolve("res"));
      Path dbPath = tmp.resolve("router-sync.db");
      SoloBalance solo = SoloBalance.from(new Properties());
      try (Database db = new Database(dbPath.toString(), solo)) {
        seedDatabase(db);
        ServerConfig cfg = testConfig(dbPath, resRoot, solo);
        try (GameContext ctx = openTestContext(cfg, db, resRoot)) {
          var channel = new EmbeddedChannel();
          try {
            Session session = prepareSession(channel);
            verifyCollection0xE990(ctx, session, channel);
            verifyForceSyncAnd0xE6AAEdgeCases(ctx, session, channel);
          } finally {
            channel.finishAndReleaseAll();
          }
        }
      }
      verifyCardReplyReadOnly(tmp, resRoot, solo);
      System.out.println("PASS Phase9RouterSyncValidationRegression assertions=" + assertions);
    } finally {
      deleteTree(tmp);
    }
  }

  private static GameContext openTestContext(ServerConfig cfg, Database db, Path resRoot)
      throws Exception {
    var ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, org.jfzr.protocol.WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resRoot.toString()));
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static Session prepareSession(EmbeddedChannel channel) {
    Session session = new Session("p9-sync-test", channel, Stage.GAME);
    session.account("p9_tester");
    session.accountId(1);
    session.characterId(1);
    session.playerSerial(42001);
    session.equipmentSnapshot(new EquipmentSnapshot(1, List.of(), "p9-test-unarmed", Map.of()));
    return session;
  }

  private static Path prepareResources(Path root) throws Exception {
    Path minimal = Path.of("resource-minimal/Common/Script").toAbsolutePath().normalize();
    if (!Files.isDirectory(minimal)) {
      minimal = Path.of("../resource-minimal/Common/Script").toAbsolutePath().normalize();
    }
    check(Files.isDirectory(minimal), "resource-minimal/Common/Script must exist");
    Path dstScript = root.resolve("Common/Script");
    try (var walk = Files.walk(minimal)) {
      for (Path src : walk.toList()) {
        Path rel = minimal.relativize(src);
        Path dst = dstScript.resolve(rel);
        if (Files.isDirectory(src)) {
          Files.createDirectories(dst);
        } else {
          Files.copy(src, dst);
        }
      }
    }
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="PetEquipped"/><TargetItemIds><item value="Item_Pet_Eq"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetExpired"/><TargetItemIds><item value="Item_Pet_Exp"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="12.0"/></item></RewardStatus>
          </item>
          <item><Id value="PetFuture"/><TargetItemIds><item value="Item_Pet_Fut"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="15.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    StringBuilder forceXml = new StringBuilder("<allm><ForceInfo>");
    StringBuilder optionXml = new StringBuilder("<allm><ForceOptionInfo>");
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      String next = i < 7 ? "Force0" + (i + 1) : "";
      forceXml
          .append("<item><Id value=\"").append(id).append("\"/><NextForceId value=\"").append(next)
          .append("\"/><UnlockGold value=\"").append(i * 1000).append("\"/><ForceStatuses>")
          .append("<item><key value=\"AttackPower\"/><value><MaxValue value=\"100\"/></value></item>")
          .append("</ForceStatuses></item>");
      for (String tier : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        optionXml
            .append("<item><Id value=\"").append(id).append(tier)
            .append("\"/><MaxSelectStatusCount value=\"1\"/><StatusInfos>")
            .append("<item><StatusId value=\"AttackPower\"/><Probability value=\"1.0\"/>")
            .append("<DetailStatusInfos><item><Range value=\"(0,100)\"/><FluctuationProbabilities>")
            .append("<item><Value value=\"(10,10)\"/><Probability value=\"1.0\"/></item>")
            .append("</FluctuationProbabilities></item></DetailStatusInfos></item>")
            .append("</StatusInfos></item>");
      }
    }
    forceXml.append("</ForceInfo></allm>");
    optionXml.append("</ForceOptionInfo></allm>");
    StringBuilder cubeXml =
        new StringBuilder("<allm><PowerOfChaosInfo><MaxCubeCount value=\"5\"/><RandomCubeStatus>");
    for (int slot = 1; slot <= 5; slot++) {
      cubeXml
          .append("<item><key value=\"").append(slot).append("\"/><value>")
          .append("<item><Id value=\"CubeAttack_").append(slot).append("\"/><Range>")
          .append("<item><key value=\"MIDDLE\"/><value value=\"(10,10)\"/></item>")
          .append("</Range></item></value></item>");
    }
    cubeXml.append("</RandomCubeStatus></PowerOfChaosInfo></allm>");
    Files.writeString(dbDir.resolve("ForceInfo.xml"), forceXml.toString());
    Files.writeString(dbDir.resolve("ForceOptionInfo.xml"), optionXml.toString());
    Files.writeString(dbDir.resolve("PowerOfChaosInfo.xml"), cubeXml.toString());
    return root;
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS vip_effect_status("
            + "grade INTEGER, status_key TEXT, status_value REAL)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS p4_selected_title("
            + "character_id INTEGER, slot INTEGER, oid INTEGER)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS character_quest_title("
            + "oid INTEGER PRIMARY KEY, character_id INTEGER, title_id TEXT)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS quest_title_definition("
            + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
            + "character_id INTEGER, status_key TEXT, value INTEGER)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER PRIMARY KEY, grade INTEGER DEFAULT 0, expire_at INTEGER DEFAULT 0)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)");
    execSql(db, "INSERT INTO ClassInfo(ClassType,Id,BaseStatusId) VALUES (1,'WARRIOR','AttackPower')");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS DefaultStatusData("
            + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    execSql(
        db,
        "INSERT INTO DefaultStatusData(row_id,Key,StatusType,Range) VALUES"
            + " (1,'AttackPower','FLOAT','(0,9999999)'),"
            + " (2,'MaxHp','FLOAT','(1,9999999)'),"
            + " (3,'MaxMp','FLOAT','(1,9999999)'),"
            + " (4,'AttackSpeed','FLOAT','(0.1,5.0)')");
    execSql(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'p9_tester','')");
    execSql(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES (1,1,0,'SyncHero',1,60,50000)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL,"
            + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
            + " PRIMARY KEY(account_id,category,collection_id))");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,"
            + " slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
            + " equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT, tab INTEGER DEFAULT 0)");
    execSql(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time)"
            + " VALUES"
            + " (1,1,0,1001,'Item_Pet_Eq',1,1,''),"
            + " (1,2,1,1002,'Item_Pet_Exp',1,0,'1999-12-31 00:00:00'),"
            + " (1,3,2,1003,'Item_Pet_Fut',1,0,'2099-12-31 00:00:00')");
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES (1,'P9_Essence',10)");
  }

  private static void verifyCollection0xE990(
      GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    // 1. equipped=1 item must be rejected and NOT emit 0x221A
    session.actorStatusPublishedRevision(null);
    check(
        Phase9GameplayRouter.handle(
            ctx, session, wirePacket(0xE990, "PetEquipped", "", "", "", 0, 0)),
        "0xE990 equipped handled");
    List<Packet> eqOut = drain(channel);
    Packet eqReply = findOpcode(eqOut, 0x39E2);
    check(eqReply != null && statusOf(eqReply) == 1, "0xE990 rejects equipped=1 item");
    check(!hasOpcode(eqOut, OP_STATUS_SYNC), "0xE990 equipped=1 must not push 0x221A");

    // 2. expired item must be rejected and NOT emit 0x221A
    session.actorStatusPublishedRevision(null);
    check(
        Phase9GameplayRouter.handle(
            ctx, session, wirePacket(0xE990, "PetExpired", "", "", "", 0, 1)),
        "0xE990 expired handled");
    List<Packet> expOut = drain(channel);
    Packet expReply = findOpcode(expOut, 0x39E2);
    check(expReply != null && statusOf(expReply) == 1, "0xE990 rejects expired item");
    check(!hasOpcode(expOut, OP_STATUS_SYNC), "0xE990 expired must not push 0x221A");

    // 3. valid unequipped non-expired item succeeds and pushes 0x221A
    session.actorStatusPublishedRevision(null);
    check(
        Phase9GameplayRouter.handle(
            ctx, session, wirePacket(0xE990, "PetFuture", "", "", "", 0, 2)),
        "0xE990 valid handled");
    List<Packet> okOut = drain(channel);
    Packet okReply = findOpcode(okOut, 0x39E2);
    check(okReply != null && statusOf(okReply) == 0, "0xE990 accepts valid unequipped non-expired item");
    check(hasOpcode(okOut, OP_STATUS_SYNC), "0xE990 success must push 0x221A");
    check(
        scalar(ctx.database(), "SELECT count(*) FROM p4_account_collection WHERE collection_id='PetFuture'") == 1,
        "0xE990 persisted collection row");

    // 4. duplicate 0xE990 must return status=1 (checking boolean return) and NOT push 0x221A
    session.actorStatusPublishedRevision(null);
    check(
        Phase9GameplayRouter.handle(
            ctx, session, wirePacket(0xE990, "PetFuture", "", "", "", 0, 2)),
        "0xE990 duplicate handled");
    List<Packet> dupOut = drain(channel);
    Packet dupReply = findOpcode(dupOut, 0x39E2);
    check(dupReply != null && statusOf(dupReply) == 1, "0xE990 duplicate returns status=1");
    check(!hasOpcode(dupOut, OP_STATUS_SYNC), "0xE990 duplicate must not push 0x221A");
  }

  private static void verifyForceSyncAnd0xE6AAEdgeCases(
      GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    int f1 = (int) OpcodeHash.hash("Force01");
    int optLow = (int) OpcodeHash.hash("Force01_LOW");

    // 0x1259 failure -> no 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0x1259, 999999));
    List<Packet> unlockFail = drain(channel);
    check(statusOf(findOpcode(unlockFail, 0xA342)) == 1, "0x1259 invalid force status=1");
    check(!hasOpcode(unlockFail, OP_STATUS_SYNC), "0x1259 failure must not push 0x221A");

    // 0x1259 success -> pushes 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0x1259, f1));
    List<Packet> unlockOk = drain(channel);
    check(statusOf(findOpcode(unlockOk, 0xA342)) == 0, "0x1259 valid force status=0");
    check(hasOpcode(unlockOk, OP_STATUS_SYNC), "0x1259 success must push 0x221A");

    // 0xD652 failure (out-of-bounds cube) -> no 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0xD652, 99, 0, 0));
    List<Packet> cubeFail = drain(channel);
    check(!cubeFail.isEmpty() && statusOf(cubeFail.getFirst()) == 1, "0xD652 invalid cube status=1");
    check(!hasOpcode(cubeFail, OP_STATUS_SYNC), "0xD652 failure must not push 0x221A");

    // 0xD652 success -> pushes 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0xD652, 0, -1, 0));
    List<Packet> cubeOk = drain(channel);
    check(!cubeOk.isEmpty() && statusOf(cubeOk.getFirst()) == 0, "0xD652 valid cube status=0");
    check(hasOpcode(cubeOk, OP_STATUS_SYNC), "0xD652 success must push 0x221A");

    // 0x1192 failure (zero option) -> no 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0x1192, f1, 0));
    List<Packet> changeFail = drain(channel);
    check(!changeFail.isEmpty() && statusOf(changeFail.getFirst()) == 1, "0x1192 invalid option status=1");
    check(!hasOpcode(changeFail, OP_STATUS_SYNC), "0x1192 failure must not push 0x221A");

    // 0x1192 success -> pushes 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0x1192, f1, optLow));
    List<Packet> changeOk = drain(channel);
    check(!changeOk.isEmpty() && statusOf(changeOk.getFirst()) == 0, "0x1192 valid option status=0");
    check(hasOpcode(changeOk, OP_STATUS_SYNC), "0x1192 success must push 0x221A");

    // 0xE6AA success (one-way, null reply) -> NO reply packet, YES 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0xE6AA, f1));
    List<Packet> saveOk = drain(channel);
    check(!saveOk.isEmpty() && saveOk.getFirst().opcode() == OP_STATUS_SYNC,
        "0xE6AA success pushes 0x221A with no one-way reply");

    // 0xE6AA failure (duplicate save, no pending option, null reply) -> NO packets at all!
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0xE6AA, f1));
    List<Packet> saveDupFail = drain(channel);
    check(saveDupFail.isEmpty(), "0xE6AA duplicate failure must not push 0x221A");

    // 0xE6AA failure (unknown force hash, null reply) -> NO packets at all!
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0xE6AA, 999999));
    List<Packet> saveBadFail = drain(channel);
    check(saveBadFail.isEmpty(), "0xE6AA invalid force failure must not push 0x221A");

    // 0x389B failure (invalid tolerance type) -> no 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0x389B, 99));
    List<Packet> tolFail = drain(channel);
    check(statusOf(findOpcode(tolFail, 0xAE3A)) == 1, "0x389B invalid type status=1");
    check(!hasOpcode(tolFail, OP_STATUS_SYNC), "0x389B failure must not push 0x221A");

    // 0x389B success -> pushes 0x221A
    session.actorStatusPublishedRevision(null);
    Phase9GameplayRouter.handle(ctx, session, wirePacket(0x389B, 0));
    List<Packet> tolOk = drain(channel);
    check(statusOf(findOpcode(tolOk, 0xAE3A)) == 0, "0x389B valid type status=0");
    check(hasOpcode(tolOk, OP_STATUS_SYNC), "0x389B success must push 0x221A");
  }

  private static void verifyCardReplyReadOnly(Path tmp, Path resRoot, SoloBalance solo)
      throws Exception {
    Path roDbPath = tmp.resolve("card-ro.db");
    try (Database writable = new Database(roDbPath.toString(), solo)) {
      writable.applySchema();
      Phase9Endgame.install(writable);
      execSql(writable, "INSERT INTO account(id,login,password_hash) VALUES (1,'ro_user','')");
      execSql(
          writable,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES (1,1,0,'RoHero',1,60,0)");
      execSql(
          writable,
          "CREATE TABLE IF NOT EXISTS account_login_card(account_id INTEGER NOT NULL,"
              + " card_id TEXT NOT NULL, count INTEGER NOT NULL DEFAULT 0,"
              + " level INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
      execSql(
          writable,
          "CREATE TABLE IF NOT EXISTS account_login_redraw_card(account_id INTEGER NOT NULL,"
              + " oid_card INTEGER NOT NULL, card_hash INTEGER NOT NULL,"
              + " expiration_time INTEGER NOT NULL DEFAULT 0, redraw_count INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(account_id,oid_card))");
      execSql(writable, "INSERT INTO p9_traits(owner,k,v) VALUES (1,'points',77)");
      execSql(writable, "PRAGMA wal_checkpoint(TRUNCATE)");
    }
    check(roDbPath.toFile().setReadOnly(), "mark sqlite db read-only");
    try (Database readOnly = new Database(roDbPath.toString(), solo)) {
      var game = new Phase9Endgame(readOnly, 1L, resRoot.toString(), Clock.systemUTC());
      for (int op : new int[] {0x9510, 0xF3B8, 0x7151, 0x135B}) {
        Packet wire =
            switch (op) {
              case 0xF3B8 -> wirePacket(op, 0);
              default -> wirePacket(op, "Card_A", 1);
            };
        Phase9Wire.Request req = Phase9Wire.decode(wire);
        Packet encoded = Phase9Replies.encode(game, req, 1, 0, 0, new Phase9ResponseData());
        ByteBuffer tail =
            ByteBuffer.wrap(encoded.body(), encoded.bodyLength() - 12, 12)
                .order(ByteOrder.LITTLE_ENDIAN);
        check(tail.getInt() == 77, "cardReply read-only points=77 for 0x" + Integer.toHexString(op));
        check(tail.getInt() == 0 && tail.getInt() == 0, "cardReply trailing zeros");
      }
    } finally {
      roDbPath.toFile().setWritable(true);
    }
  }

  private static void deleteTree(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        p.toFile().setWritable(true);
        p.toFile().delete();
      });
    } catch (Exception ignored) {
    }
  }
}
