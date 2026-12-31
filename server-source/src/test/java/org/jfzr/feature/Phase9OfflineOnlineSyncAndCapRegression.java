// 【模块职责】回归验证 Phase 9 在线离线结算金币封顶、历史物品兑现、会话防循环缓存、显式激活入口与 9317/0xED8C 增量回推。
// 【上游入口与下游输出】在独立临时 SQLite 库中构建 GameContext 与 EmbeddedChannel，调用 Phase9GameplayRouter 与 Phase9Offline 并断言库状态与下行帧。
// 【线程模型与不变量】严禁触碰正式库；单线程顺序验证事务提交后回推、幂等防重入与换角色隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 Phase9Offline 或 Phase9GameplayRouter 后运行 python3 server-source/build.py 并执行本回归类。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase9OfflineOnlineSyncAndCapRegression {
  private static final int OPCODE_GOLD_SYNC = 9317;
  private static final int OPCODE_INVENTORY_DEF = 0xED8C;
  private static int assertions;

  private static final class MutableClock extends Clock {
    long epochSec = 1_745_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSec);
    }
  }

  private Phase9OfflineOnlineSyncAndCapRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object raw;
    while ((raw = ch.readOutbound()) != null) {
      if (raw instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= FrameCodec.HEADER_LEN) {
            int len = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE(); // hash
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(buf.readableBytes(), Math.max(0, len - FrameCodec.HEADER_LEN));
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static Path resolveResourceRoot() {
    for (Path candidate :
        List.of(
            Path.of("resource-minimal").toAbsolutePath().normalize(),
            Path.of("../resource-minimal").toAbsolutePath().normalize())) {
      if (Files.isDirectory(candidate)) {
        return candidate;
      }
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize();
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1",
        39138,
        39136,
        39135,
        dbPath.toString(),
        resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "test",
        "COMFORTABLE",
        "127.0.0.1",
        "WARN",
        false,
        65389,
        false,
        false,
        "13",
        false,
        1,
        1,
        1,
        60,
        false,
        "",
        solo);
  }

  private static GameContext openTestGameContext(
      ServerConfig config, Database db, Path resourceRoot) throws Exception {
    var ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()));
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    Phase9Endgame.install(db);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
            + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
            + "InventoryTab TEXT DEFAULT 'MATERIAL', MaxPossessionLimit INTEGER DEFAULT 0, "
            + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT '', "
            + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', "
            + "EquipInfo_Status_value REAL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
            + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
            + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
            + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
            + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
            + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
            + "created_at INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
            + "name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map VALUES "
            + "(0,'ROLE','EQUIP','装备',''),(3,'ROLE','MATERIAL','材料','')");
    exec(db, "CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)");
    exec(db, "INSERT OR IGNORE INTO locale_text(key, zh) VALUES ('test_key', 'test_zh')");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,"
            + "CanSellTotheShop,MaxStackCount,InventoryTab,MaxPossessionLimit,EquipInfo_MaxDurability) "
            + "VALUES (9001,'Material_LegacyGem',10,'GOLD','NORMAL',1,'YES',10,'MATERIAL',0,100.0),"
            + "(9002,'Equip_SingleSlot',10,'GOLD','NORMAL',1,'YES',1,'EQUIP',0,100.0)");
    exec(
        db,
        "INSERT INTO account(id,login) VALUES"
            + "(1,'acc1'),(2,'acc2'),(3,'acc3'),(4,'acc4'),(5,'acc5'),(6,'acc6'),(7,'acc7')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(11,1,0,'NearCapHero',10,60,2147483600),"
            + "(12,2,0,'FullCapHero',10,60,2147483647),"
            + "(13,3,0,'NormalHero',10,60,5000),"
            + "(14,4,0,'FullBagHero',10,60,1000),"
            + "(15,3,1,'AltHero',10,60,2000),"
            + "(16,5,0,'RevokedHero',10,60,3000),"
            + "(17,6,0,'SupersededHero',10,60,4000),"
            + "(18,7,0,'LoadingGateHero',10,60,6000)");
    return db;
  }

  private static Session makeSession(
      GameContext ctx,
      String id,
      EmbeddedChannel ch,
      long accountId,
      String account,
      int characterId) {
    Session s = new Session(id, ch, Stage.GAME);
    s.accountId(accountId);
    s.account(account);
    s.characterId(characterId);
    s.playerSerial(characterId * 10);
    s.villageEntry(true);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static void verifyNearCapOnSessionActivated(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    EmbeddedChannel chInit = new EmbeddedChannel();
    try {
      Session sInit = makeSession(ctx, "p9-near-init", chInit, 1L, "acc1", 11);
      Phase9GameplayRouter.onSessionActivated(ctx, sInit, null, clock);
      List<Packet> initFrames = drainPackets(chInit);
      check(initFrames.isEmpty(), "first-time init sends no gold or inventory sync packets");
    } finally {
      chInit.finishAndReleaseAll();
    }

    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(11,'Material_LegacyGem',3)");
    clock.epochSec = t0 + 1800L; // 30 minutes = 300 theoretical gold, cap allows 47
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = makeSession(ctx, "p9-near-cap", ch, 1L, "acc1", 11);
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=11") == 2147483647L,
          "near-cap gold caps accurately at 2147483647");
      check(
          scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=11")
              == t0 + 1800L,
          "near-cap last_settle_at advances to now");
      check(
          scalar(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=11 AND item_id='Material_LegacyGem'")
              == 3L,
          "near-cap redeems Material_LegacyGem x3 into character_inventory");
      var summary = Phase9GameplayRouter.sessionActiveSummary(s, 11);
      check(
          summary != null
              && summary.settlement().goldGranted() == 47L
              && summary.redeemedGoodsCount() == 3,
          "near-cap summary reports goldGranted=47 and redeemedGoodsCount=3");

      List<Packet> frames = drainPackets(ch);
      List<Packet> goldFrames =
          frames.stream().filter(p -> p.opcode() == OPCODE_GOLD_SYNC).toList();
      List<Packet> invFrames =
          frames.stream().filter(p -> p.opcode() == OPCODE_INVENTORY_DEF).toList();
      check(goldFrames.size() == 1, "near-cap emits exactly one 9317 gold sync packet");
      Map<String, Object> decodedGold = NativeScalarCodec.decode(goldFrames.getFirst());
      check(
          "2147483647".equals(decodedGold.get("Value")),
          "9317 gold sync value matches capped DB gold 2147483647");
      check(invFrames.size() == 1, "near-cap emits 0xED8C inventory sync packet for redeemed stack");

      // Idempotency: calling onSessionActivated and handle again emits no duplicate sync packets
      clock.epochSec = t0 + 3600L;
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(drainPackets(ch).isEmpty(), "repeat onSessionActivated is idempotent with 0 sync frames");
      check(
          Phase9GameplayRouter.handle(ctx, s, wirePacket(0x402B), null, clock),
          "subsequent handle succeeds after onSessionActivated");
      List<Packet> handleFrames = drainPackets(ch);
      check(
          handleFrames.stream()
              .noneMatch(
                  p -> p.opcode() == OPCODE_GOLD_SYNC || p.opcode() == OPCODE_INVENTORY_DEF),
          "subsequent handle emits no duplicate gold or inventory sync packets");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyFullCapHandleNoLoop(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    try (Connection conn = db.open()) {
      Phase9Offline.touchAndSettleOnSessionActive(conn, 12L, t0);
    }
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(12,'Material_LegacyGem',2)");
    clock.epochSec = t0 + 1800L;

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = makeSession(ctx, "p9-full-cap", ch, 2L, "acc2", 12);
      check(
          Phase9GameplayRouter.handle(ctx, s, wirePacket(0x402B), null, clock),
          "full-cap first handle succeeds without rollback loop");
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=12") == 2147483647L,
          "full-cap gold remains 2147483647");
      check(
          scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=12")
              == t0 + 1800L,
          "full-cap watermark advances to now");
      check(
          scalar(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=12 AND item_id='Material_LegacyGem'")
              == 2L,
          "full-cap still redeems Material_LegacyGem x2");
      var summary = Phase9GameplayRouter.sessionActiveSummary(s, 12);
      check(
          summary != null
              && summary.settlement().goldGranted() == 0L
              && summary.redeemedGoodsCount() == 2,
          "full-cap summary reports goldGranted=0 and redeemedGoodsCount=2");

      List<Packet> firstFrames = drainPackets(ch);
      check(
          firstFrames.stream().noneMatch(p -> p.opcode() == OPCODE_GOLD_SYNC),
          "full-cap with goldGranted=0 does not emit redundant 9317 gold packet");
      check(
          firstFrames.stream().filter(p -> p.opcode() == OPCODE_INVENTORY_DEF).count() == 1L,
          "full-cap with redeemed goods emits 0xED8C inventory packet");

      // Second handle hits SESSION_SETTLEMENT cache and does not re-enter settlement
      clock.epochSec = t0 + 3600L;
      exec(db, "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES(12,'Material_LegacyGem',1)");
      check(
          Phase9GameplayRouter.handle(ctx, s, wirePacket(0x402B), null, clock),
          "full-cap second handle accepted");
      check(
          scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=12")
              == t0 + 1800L,
          "second handle hits cache without re-running settlement transaction");
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=12 AND item='Material_LegacyGem'") == 1L,
          "second handle does not re-run legacy goods redemption in same session");
      List<Packet> secondFrames = drainPackets(ch);
      check(
          secondFrames.stream()
              .noneMatch(
                  p -> p.opcode() == OPCODE_GOLD_SYNC || p.opcode() == OPCODE_INVENTORY_DEF),
          "second handle emits no duplicate sync packets");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyNormalSyncAndCharacterSwitch(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    try (Connection conn = db.open()) {
      Phase9Offline.touchAndSettleOnSessionActive(conn, 13L, t0);
      Phase9Offline.touchAndSettleOnSessionActive(conn, 15L, t0);
    }
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(13,'Material_LegacyGem',4)");
    clock.epochSec = t0 + 1800L;

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = makeSession(ctx, "p9-normal-switch", ch, 3L, "acc3", 13);
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=13") == 5300L,
          "normal 30-min offline grants 300 gold");
      List<Packet> frames13 = drainPackets(ch);
      List<Packet> gold13 = frames13.stream().filter(p -> p.opcode() == OPCODE_GOLD_SYNC).toList();
      check(gold13.size() == 1, "normal settlement pushes 9317 gold packet");
      check(
          "5300".equals(NativeScalarCodec.decode(gold13.getFirst()).get("Value")),
          "9317 gold packet matches DB gold 5300");
      check(
          frames13.stream().filter(p -> p.opcode() == OPCODE_INVENTORY_DEF).count() == 1L,
          "normal settlement pushes 0xED8C packet for redeemed goods");

      // Switch character on same session -> must settle character 15 independently
      s.characterId(15);
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=15") == 2300L,
          "character switch on same session settles new character independently");
      List<Packet> frames15 = drainPackets(ch);
      List<Packet> gold15 = frames15.stream().filter(p -> p.opcode() == OPCODE_GOLD_SYNC).toList();
      check(gold15.size() == 1, "switched character receives its own 9317 gold sync packet");
      check(
          "2300".equals(NativeScalarCodec.decode(gold15.getFirst()).get("Value")),
          "switched character 9317 gold value equals 2300");
      check(
          frames15.stream().noneMatch(p -> p.opcode() == OPCODE_INVENTORY_DEF),
          "switched character with no redeemed goods receives no 0xED8C packet");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyFullBagRollbackExcludesInventoryPush(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    try (Connection conn = db.open()) {
      Phase9Offline.touchAndSettleOnSessionActive(conn, 14L, t0);
      int cap = InventoryCapacityDao.capacity(conn, 14L, 0);
      for (int slot = 0; slot < cap; slot++) {
        exec(
            db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES(14,"
                + slot
                + ","
                + slot
                + ","
                + (9000 + slot)
                + ",0,'Equip_SingleSlot',9002,'NORMAL',100.0,1,0,0)");
      }
    }
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(14,'Equip_SingleSlot',2)");
    clock.epochSec = t0 + 600L; // 10 min = 100 gold

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = makeSession(ctx, "p9-fullbag", ch, 4L, "acc4", 14);
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=14") == 1100L,
          "full bag still grants 100 offline gold");
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=14 AND item='Equip_SingleSlot'") == 2L,
          "full bag preserves unredeemed p9_goods");
      List<Packet> frames = drainPackets(ch);
      check(
          frames.stream().filter(p -> p.opcode() == OPCODE_GOLD_SYNC).count() == 1L,
          "full bag emits 9317 gold packet");
      check(
          frames.stream().noneMatch(p -> p.opcode() == OPCODE_INVENTORY_DEF),
          "rolled-back SAVEPOINT batch emits zero 0xED8C packets");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyRevokedSessionBlocked(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    try (Connection conn = db.open()) {
      Phase9Offline.touchAndSettleOnSessionActive(conn, 16L, t0);
    }
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(16,'Material_LegacyGem',2)");
    clock.epochSec = t0 + 1800L;

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = makeSession(ctx, "p9-revoked", ch, 5L, "acc5", 16);
      s.revoke();
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=16") == 3000L,
          "revoked session does not mutate gold");
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=16 AND item='Material_LegacyGem'") == 2L,
          "revoked session does not redeem p9_goods");
      check(
          Phase9GameplayRouter.sessionActiveSummary(s, 16) == null,
          "revoked session does not populate sessionActiveSummary");
      check(drainPackets(ch).isEmpty(), "revoked session emits zero outbound frames");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyInactiveOwnerBlocked(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    try (Connection conn = db.open()) {
      Phase9Offline.touchAndSettleOnSessionActive(conn, 17L, t0);
    }
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(17,'Material_LegacyGem',2)");
    clock.epochSec = t0 + 1800L;

    EmbeddedChannel chOld = new EmbeddedChannel();
    EmbeddedChannel chNew = new EmbeddedChannel();
    try {
      Session sOld = makeSession(ctx, "p9-old-owner", chOld, 6L, "acc6", 17);
      Session sNew = makeSession(ctx, "p9-new-owner", chNew, 6L, "acc6", 17);
      check(
          !ctx.sessions().isActiveAccountOwner(sOld) && ctx.sessions().isActiveAccountOwner(sNew),
          "new session takes over active account ownership");
      Phase9GameplayRouter.onSessionActivated(ctx, sOld, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=17") == 4000L,
          "superseded session does not mutate gold");
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=17 AND item='Material_LegacyGem'") == 2L,
          "superseded session does not redeem p9_goods");
      check(
          Phase9GameplayRouter.sessionActiveSummary(sOld, 17) == null,
          "superseded session does not populate sessionActiveSummary");
      check(drainPackets(chOld).isEmpty(), "superseded session emits zero outbound frames");
    } finally {
      chOld.finishAndReleaseAll();
      chNew.finishAndReleaseAll();
    }
  }

  private static void verifyLoadingGateBlocksThenRecovers(
      GameContext ctx, Database db, MutableClock clock) throws Exception {
    long t0 = clock.epochSec;
    try (Connection conn = db.open()) {
      Phase9Offline.touchAndSettleOnSessionActive(conn, 18L, t0);
    }
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(18,'Material_LegacyGem',2)");
    clock.epochSec = t0 + 1800L;

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = makeSession(ctx, "p9-loading-gate", ch, 7L, "acc7", 18);
      check(s.gate().open("test_loading") && s.gate().isOpen(), "loading gate opens for test");
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=18") == 6000L,
          "loading gate open blocks gold mutation");
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=18 AND item='Material_LegacyGem'") == 2L,
          "loading gate open blocks p9_goods redemption");
      check(
          Phase9GameplayRouter.sessionActiveSummary(s, 18) == null,
          "loading gate open does not write SESSION_SETTLEMENT cache");
      List<Packet> blockedFrames = drainPackets(ch);
      check(
          blockedFrames.stream().noneMatch(p -> p.opcode() == OPCODE_GOLD_SYNC),
          "loading gate open emits zero 0x2465 gold packets");
      check(
          blockedFrames.stream().noneMatch(p -> p.opcode() == OPCODE_INVENTORY_DEF),
          "loading gate open emits zero 0xED8C inventory packets");

      s.gate().close(s, null, "test_loading_done");
      check(!s.gate().isOpen(), "loading gate closes cleanly");
      Phase9GameplayRouter.onSessionActivated(ctx, s, null, clock);
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=18") == 6300L,
          "after loading gate closes, onSessionActivated grants 300 offline gold");
      check(
          scalar(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=18 AND item_id='Material_LegacyGem'")
              == 2L,
          "after loading gate closes, onSessionActivated redeems Material_LegacyGem x2");
      var summary = Phase9GameplayRouter.sessionActiveSummary(s, 18);
      check(
          summary != null
              && summary.settlement().goldGranted() == 300L
              && summary.redeemedGoodsCount() == 2,
          "after loading gate closes, summary records goldGranted=300 and redeemedGoodsCount=2");
      List<Packet> recoveredFrames = drainPackets(ch);
      check(
          recoveredFrames.stream().filter(p -> p.opcode() == OPCODE_GOLD_SYNC).count() == 1L,
          "after loading gate closes, emits one 0x2465 gold sync packet");
      check(
          recoveredFrames.stream().filter(p -> p.opcode() == OPCODE_INVENTORY_DEF).count() == 1L,
          "after loading gate closes, emits one 0xED8C inventory sync packet");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-offline-sync-cap-reg-");
    Path dbPath = dir.resolve("test.db");
    Path resourceRoot = resolveResourceRoot();
    try (Database db = openSeededDb(dbPath)) {
      ServerConfig config = testConfig(dbPath, resourceRoot, db.solo());
      MutableClock clock = new MutableClock();
      try (GameContext ctx = openTestGameContext(config, db, resourceRoot)) {
        verifyNearCapOnSessionActivated(ctx, db, clock);
        verifyFullCapHandleNoLoop(ctx, db, clock);
        verifyNormalSyncAndCharacterSwitch(ctx, db, clock);
        verifyFullBagRollbackExcludesInventoryPush(ctx, db, clock);
        verifyRevokedSessionBlocked(ctx, db, clock);
        verifyInactiveOwnerBlocked(ctx, db, clock);
        verifyLoadingGateBlocksThenRecovers(ctx, db, clock);
      }
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS: Phase9OfflineOnlineSyncAndCapRegression (" + assertions + " assertions)");
  }
}
