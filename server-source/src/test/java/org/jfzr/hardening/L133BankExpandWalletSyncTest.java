// 【模块职责】验证银行扩容（0xE060）扣减金币后同步下发钱包余额帧、容量帧与结果帧。
// 【上游入口与下游输出】独立临时 SQLite + EmbeddedChannel -> BankSync.handle / BankService。
// 【线程模型与不变量】单 JVM 隔离夹具；扩容成功必按序下发钱包/容量/结果帧，失败回滚且不发钱包帧。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更银行扩容扣费或同步发包顺序后须重跑本回归。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L133BankExpandWalletSyncTest {
  private static final int OP_EXPAND_C2S = 0xE060;
  private static final int OP_EXPAND_S2C = 0x5863;
  private static final int OP_SET_CAPACITY = 0x91BA;
  private static final int OP_GOLD_SYNC = 9317;
  private static final int BLOCK_EXP_TAG = OpcodeHash.hash16("BlockExpiration");
  private static final int DATETIME_TAG = 30425;
  private static final int[] CRC_TABLE = crcTable();

  private L133BankExpandWalletSyncTest() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("l133-bank-expand-wallet-sync-");
    Files.createDirectories(work);
    Path dbPath = work.resolve("fixture.sqlite");
    Files.deleteIfExists(dbPath);
    Path resRoot = work.resolve("resources");
    Files.createDirectories(resRoot);

    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.resourceRoot", resRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");

    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openContext(config)) {
      var account = new AccountDao(ctx.database()).findOrCreate("l133_bank_acct", "");
      CharacterDao.Character actor =
          new CharacterDao(ctx.database()).create(account.id(), 0, "L133BankHero", 1);
      require(actor != null && actor.id() > 0, "创建测试角色失败");
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = createSession(ctx, channel, actor);
        verifyNormalExpandAndSyncOrder(ctx, channel, session, actor);
        verifyExactZeroRemainingWalletSync(ctx, channel, session, actor);
        verifyMaxCapacityRejectedWithoutWalletSync(ctx, channel, session, actor);
        verifyInsufficientGoldRollbackWithoutWalletSync(ctx, channel, session, actor);
        verifyInvalidCategoryRejectedWithoutWalletSync(ctx, channel, session, actor);
        verifyLegacyExpandCompatibility(ctx.database(), actor.id());
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("L133_BANK_EXPAND_WALLET_SYNC PASS");
  }

  private static void verifyNormalExpandAndSyncOrder(
      GameContext ctx, EmbeddedChannel channel, Session session, CharacterDao.Character actor)
      throws Exception {
    long charId = actor.id();
    setGold(ctx.database(), charId, 50_000L);
    Packet req = nativeExpandPacket(0, 1);
    require(BankSync.handle(ctx, session, req), "0xE060 应由 BankSync 处理");

    List<Packet> replies = drain(channel);
    require(replies.size() == 3, "扩容成功应下发 3 帧（钱包/容量/结果），实际=" + replies.size());
    assertGoldFrame(replies.get(0), actor.name(), 40_000L);
    assertCapacityFrame(replies.get(1), 0, 96, 0);
    assertExpandResultFrame(replies.get(2), 0, 0);
    require(queryGold(ctx.database(), charId) == 40_000L, "数据库钱包余额应精确扣减 10,000");
  }

  private static void verifyExactZeroRemainingWalletSync(
      GameContext ctx, EmbeddedChannel channel, Session session, CharacterDao.Character actor)
      throws Exception {
    long charId = actor.id();
    setGold(ctx.database(), charId, BankService.EXPAND_GOLD_COST);
    require(BankSync.handle(ctx, session, nativeExpandPacket(0, 2)), "余额恰好 10,000 时应处理");

    List<Packet> replies = drain(channel);
    require(replies.size() == 3, "余额归零边界也应下发 3 帧，实际=" + replies.size());
    assertGoldFrame(replies.get(0), actor.name(), 0L);
    assertCapacityFrame(replies.get(1), 0, 144, 0);
    assertExpandResultFrame(replies.get(2), 0, 0);
    require(queryGold(ctx.database(), charId) == 0L, "余额恰好扣完时数据库钱包应为 0");
  }

  private static void verifyMaxCapacityRejectedWithoutWalletSync(
      GameContext ctx, EmbeddedChannel channel, Session session, CharacterDao.Character actor)
      throws Exception {
    long charId = actor.id();
    setGold(ctx.database(), charId, 100_000L);
    int expectedCap = 144;
    long expectedWallet = 100_000L;
    int seq = 3;
    while (expectedCap < BankService.MAX_CAPACITY) {
      require(BankSync.handle(ctx, session, nativeExpandPacket(0, seq++)), "连续扩容应成功");
      expectedCap += BankService.EXPAND_STEP;
      expectedWallet -= BankService.EXPAND_GOLD_COST;
      List<Packet> stepReplies = drain(channel);
      require(stepReplies.size() == 3, "每次成功扩容均应下发 3 帧");
      assertGoldFrame(stepReplies.get(0), actor.name(), expectedWallet);
      assertCapacityFrame(stepReplies.get(1), 0, expectedCap, 0);
      assertExpandResultFrame(stepReplies.get(2), 0, 0);
    }
    require(expectedCap == BankService.MAX_CAPACITY, "应已达到上限 288");

    require(BankSync.handle(ctx, session, nativeExpandPacket(0, seq)), "满仓扩容应被接管并拒绝");
    List<Packet> rejected = drain(channel);
    require(rejected.size() == 1, "满仓拒绝仅应下发 1 帧 0x5863，实际=" + rejected.size());
    assertExpandResultFrame(rejected.get(0), 1, 0);
    require(queryGold(ctx.database(), charId) == expectedWallet, "满仓拒绝不得扣减钱包金币");
  }

  private static void verifyInsufficientGoldRollbackWithoutWalletSync(
      GameContext ctx, EmbeddedChannel channel, Session session, CharacterDao.Character actor)
      throws Exception {
    long charId = actor.id();
    setGold(ctx.database(), charId, BankService.EXPAND_GOLD_COST - 1L);
    require(BankSync.handle(ctx, session, nativeExpandPacket(1, 10)), "余额不足扩容应被接管并拒绝");

    List<Packet> rejected = drain(channel);
    require(rejected.size() == 1, "余额不足仅应下发 1 帧 0x5863，实际=" + rejected.size());
    assertExpandResultFrame(rejected.get(0), 1, 0);
    require(
        queryGold(ctx.database(), charId) == BankService.EXPAND_GOLD_COST - 1L,
        "余额不足事务应回滚，钱包不变");
    var state = new BankService(ctx.database()).initialize(charId, 1);
    require(state.capacity() == BankService.DEFAULT_CAPACITY, "余额不足事务回滚后容量应保持初始 48");
  }

  private static void verifyInvalidCategoryRejectedWithoutWalletSync(
      GameContext ctx, EmbeddedChannel channel, Session session, CharacterDao.Character actor)
      throws Exception {
    long charId = actor.id();
    setGold(ctx.database(), charId, 30_000L);
    require(BankSync.handle(ctx, session, nativeExpandPacket(99, 11)), "非法分类应被接管并拒绝");

    List<Packet> rejected = drain(channel);
    require(rejected.size() == 1, "非法分类仅应下发 1 帧 0x5863，实际=" + rejected.size());
    assertExpandResultFrame(rejected.get(0), 1, 0);
    require(queryGold(ctx.database(), charId) == 30_000L, "非法分类不得扣减钱包金币");
  }

  private static void verifyLegacyExpandCompatibility(Database db, long charId) throws Exception {
    setGold(db, charId, 25_000L);
    var bank = new BankService(db);
    BankService.BankState state = bank.expand(charId, 1);
    require(state.category() == 1, "兼容接口应返回正确 category");
    require(state.capacity() == 96, "兼容接口应返回扩容后容量 96");
    require(state.totalItems() == 0, "兼容接口应返回正确物品数");
    require(queryGold(db, charId) == 15_000L, "兼容接口应正确扣减 10,000 金币");
  }

  private static void assertGoldFrame(Packet packet, String expectedName, long expectedGold) {
    require(packet.opcode() == OP_GOLD_SYNC, "第 1 帧应为 GoldSender(9317)，实际=" + packet.opcode());
    Map<String, Object> fields = NativeScalarCodec.decode(packet);
    require(expectedName.equals(fields.get("PlayerId")), "GoldSender PlayerId 不匹配");
    require(
        Long.valueOf(FeatureConfig.GOLD_TYPE).equals(fields.get("Type")),
        "GoldSender Type 不匹配");
    require(
        Long.toString(expectedGold).equals(fields.get("Value")),
        "GoldSender Value 期望 " + expectedGold + "，实际=" + fields.get("Value"));
  }

  private static void assertCapacityFrame(
      Packet packet, int expectedCat, int expectedCap, int expectedItems) {
    require(packet.opcode() == OP_SET_CAPACITY, "第 2 帧应为 0x91BA，实际=" + packet.opcode());
    PacketReader reader = new PacketReader(packet.body());
    require(reader.u32() == expectedCat, "0x91BA category 不匹配");
    require(reader.u32() == expectedCap, "0x91BA capacity 不匹配");
    require(reader.u32() == expectedItems, "0x91BA itemCount 不匹配");
    require(reader.remaining() == 0, "0x91BA 不应包含多余字节");
  }

  private static void assertExpandResultFrame(
      Packet packet, int expectedResult, int expectedCat) {
    require(packet.opcode() == OP_EXPAND_S2C, "结果帧应为 0x5863，实际=" + packet.opcode());
    PacketReader reader = new PacketReader(packet.body());
    require(reader.u32() == expectedResult, "0x5863 Result 不匹配");
    require(reader.u32() == expectedCat, "0x5863 Category 不匹配");
    require(reader.u16() == BLOCK_EXP_TAG, "0x5863 BlockExpiration 字段标签不匹配");
    require(reader.u16() == DATETIME_TAG, "0x5863 DateTime 类型标签不匹配");
    require(reader.u64() == 0L, "0x5863 BlockExpiration ticks 不匹配");
    require(reader.remaining() == 0, "0x5863 不应包含多余字节");
  }

  private static Packet nativeExpandPacket(int category, int sequence) {
    byte[] payload = new PacketWriter().u32(category).toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (sequence & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                OP_EXPAND_C2S),
            OP_EXPAND_C2S >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_EXPAND_C2S, body);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] crcTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor) {
    Session session = new Session("l133-bank-session", channel, Stage.GAME);
    session.account("l133_bank_acct");
    session.accountId(actor.accountId());
    session.selectCharacter(actor);
    session.playerSerial(Math.toIntExact(actor.id()));
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void setGold(Database db, long charId, long gold) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, gold);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "角色记录缺失");
        return rs.getLong(1);
      }
    }
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "原生帧签名错误");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "原生帧长度错误");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
