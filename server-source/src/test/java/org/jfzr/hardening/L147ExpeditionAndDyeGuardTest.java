// 【模块职责】L147 专项回归测试：验证远征目录加载校验、染色直购角色/会话门禁与 AvatarDyes 死代码清理。
// 【上游入口与下游输出】驱动 StockPetExpeditions.load/loadAuto、DyePointService.purchase 与 AvatarDyes 反射核验。
// 【线程模型与不变量】所有测试数据完全隔离于临时目录与 SQLite 库，退出前关闭 GameContext/Database/Channel 并清理目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 StockPetExpeditions、DyePointService 或 AvatarDyes 后运行本测试。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.StockPetExpeditions;
import org.jfzr.feature.StockPetInspector;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L147ExpeditionAndDyeGuardTest {
  private static final int PRODUCT_ID = 41;
  private static final int OP_DYE_CHANGED = 44858;
  private static final int OP_CASH_INFO = 61256;
  private static int assertions;

  private L147ExpeditionAndDyeGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l147-exp-dye-guard-");
    try {
      verifyStockPetExpeditionValidation(work.resolve("expedition"));
      verifyDyePurchaseSessionAndRoleGate(work.resolve("dye"));
      verifyAvatarDyesDeadCodeRemoved();
      System.out.println("L147ExpeditionAndDyeGuardTest PASS assertions=" + assertions);
    } finally {
      deleteRecursively(work);
    }
  }

  private static void verifyStockPetExpeditionValidation(Path base) throws Exception {
    Path validDir = base.resolve("valid-zero-cost");
    String[] validDigests =
        writeExpeditionFixture(
            validDir,
            "<item><key value=\"NORMAL\"/><value value=\"0\"/></item>"
                + "<item><key value=\"HIGH\"/><value value=\"3\"/></item>",
            "<item><key value=\"Table_A1\"/><value>"
                + "<item><ItemId value=\"Reward_A1\"/><Count value=\"2\"/><Probability value=\"0.5\"/>"
                + "<IsSpecial value=\"false\"/><IsShowing value=\"true\"/></item>"
                + "</value></item>",
            "<item><key value=\"1\"/><value>"
                + "<Duration value=\"120\"/><!-- 분 -->"
                + "<NeedCharm value=\"0\"/><RewardTableId value=\"Table_A1\"/><Name value=\"AREA_1\"/>"
                + "</value></item>");
    StockPetExpeditions.Catalog catalog =
        StockPetExpeditions.load(validDir, validDigests[0], validDigests[1]);
    check(catalog.specialClaimCost("NORMAL") == 0, "0 消耗档位必须保留允许");
    check(catalog.specialClaimCost("HIGH") == 3, "正数消耗档位加载正确");
    check(catalog.area(1).needCharm() == 0, "NeedCharm=0 必须保留允许");
    StockPetInspector.Summary summary = StockPetInspector.validate(catalog);
    check(summary.areaCount() == 1 && summary.claimCostCount() == 2, "合法目录通过 StockPetInspector 校验");
    check(StockPetExpeditions.loadAuto(validDir).hasArea(1), "loadAuto 加载合法目录成功");

    verifyRejectedFixture(
        base.resolve("neg-cost"),
        "<item><key value=\"HIGH\"/><value value=\"-1\"/></item>",
        "<item><key value=\"Table_A1\"/><value>"
            + "<item><ItemId value=\"Reward_A1\"/><Count value=\"1\"/><Probability value=\"1.0\"/>"
            + "</item></value></item>",
        "<item><key value=\"1\"/><value><Duration value=\"60\"/><!-- 분 -->"
            + "<NeedCharm value=\"0\"/><RewardTableId value=\"Table_A1\"/><Name value=\"A1\"/></value></item>",
        "负值 claimCosts 必须拒绝");

    verifyRejectedFixture(
        base.resolve("neg-charm"),
        "<item><key value=\"HIGH\"/><value value=\"1\"/></item>",
        "<item><key value=\"Table_A1\"/><value>"
            + "<item><ItemId value=\"Reward_A1\"/><Count value=\"1\"/><Probability value=\"1.0\"/>"
            + "</item></value></item>",
        "<item><key value=\"1\"/><value><Duration value=\"60\"/><!-- 분 -->"
            + "<NeedCharm value=\"-5\"/><RewardTableId value=\"Table_A1\"/><Name value=\"A1\"/></value></item>",
        "负值 NeedCharm 必须拒绝");

    verifyRejectedFixture(
        base.resolve("empty-reward-table"),
        "<item><key value=\"HIGH\"/><value value=\"1\"/></item>",
        "<item><key value=\"Table_A1\"/><value></value></item>",
        "<item><key value=\"1\"/><value><Duration value=\"60\"/><!-- 분 -->"
            + "<NeedCharm value=\"0\"/><RewardTableId value=\"Table_A1\"/><Name value=\"A1\"/></value></item>",
        "区域引用空奖励表必须拒绝");

    verifyRejectedFixture(
        base.resolve("empty-areas"),
        "<item><key value=\"HIGH\"/><value value=\"1\"/></item>",
        "<item><key value=\"Table_A1\"/><value>"
            + "<item><ItemId value=\"Reward_A1\"/><Count value=\"1\"/><Probability value=\"1.0\"/>"
            + "</item></value></item>",
        "",
        "空 Areas 目录必须拒绝");
  }

  private static void verifyRejectedFixture(
      Path dir, String costsXml, String rewardsXml, String areasXml, String label) throws Exception {
    String[] digests = writeExpeditionFixture(dir, costsXml, rewardsXml, areasXml);
    expectThrows(
        IllegalArgumentException.class,
        () -> StockPetExpeditions.load(dir, digests[0], digests[1]),
        label + " (load)");
    expectThrows(
        IllegalArgumentException.class,
        () -> StockPetExpeditions.loadAuto(dir),
        label + " (loadAuto)");
  }

  private static void verifyDyePurchaseSessionAndRoleGate(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("dye.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    Database db = null;
    GameContext ctx = null;
    try {
      db = new Database(dbPath.toString(), solo);
      seedDyePurchaseSchema(db);
      ctx = constructContext(buildConfig(dbPath, dir.toString(), solo), db);
      verifyUnselectedAndInvalidCharactersBlocked(ctx, db, channels);
      verifyRevokedAndSupersededSessionBlocked(ctx, db, channels);
      verifyActiveSelectedCharacterPurchaseSucceeds(ctx, db, channels);
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
    }
  }

  private static void verifyUnselectedAndInvalidCharactersBlocked(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    EmbeddedChannel ch = newChannel(channels);
    Session s = new Session("l147-unselected", ch, Stage.GAME);
    s.account("alice");
    s.accountId(11L);
    s.characterId(-1);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);

    assertPurchaseRejected(ctx, db, s, ch, "未选角会话直购染色点必须拒绝");

    s.characterId(102); // soft-deleted character belonging to alice
    assertPurchaseRejected(ctx, db, s, ch, "软删除角色会话直购染色点必须拒绝");

    s.characterId(201); // active character belonging to bob (cross-account)
    assertPurchaseRejected(ctx, db, s, ch, "跨账号角色会话直购染色点必须拒绝");

    ctx.sessions().remove(s);
  }

  private static void verifyRevokedAndSupersededSessionBlocked(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    EmbeddedChannel unregisteredCh = newChannel(channels);
    Session unregistered = new Session("l147-unregistered", unregisteredCh, Stage.GAME);
    unregistered.account("alice");
    unregistered.accountId(11L);
    unregistered.characterId(101);
    assertPurchaseRejected(ctx, db, unregistered, unregisteredCh, "未持有账号活跃所有权的会话直购必须拒绝");

    EmbeddedChannel oldCh = newChannel(channels);
    Session oldSession = new Session("l147-old", oldCh, Stage.GAME);
    oldSession.account("alice");
    oldSession.accountId(11L);
    oldSession.characterId(101);
    ctx.sessions().add(oldSession);
    ctx.sessions().claimAccountOwnership(oldSession);

    EmbeddedChannel newCh = newChannel(channels);
    Session newSession = new Session("l147-new", newCh, Stage.GAME);
    newSession.account("alice");
    newSession.accountId(11L);
    newSession.characterId(101);
    ctx.sessions().add(newSession);
    Session evicted = ctx.sessions().claimAccountOwnership(newSession);
    check(evicted == oldSession, "新会话顶号后返回旧会话引用");

    assertPurchaseRejected(ctx, db, oldSession, oldCh, "被顶号但尚未显式 revoke 的旧会话直购必须拒绝");
    oldSession.revoke();
    assertPurchaseRejected(ctx, db, oldSession, oldCh, "已 revoke 的旧会话直购必须拒绝");

    ctx.sessions().remove(oldSession);
    ctx.sessions().remove(newSession);
  }

  private static void verifyActiveSelectedCharacterPurchaseSucceeds(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    EmbeddedChannel ch = newChannel(channels);
    Session active = new Session("l147-active", ch, Stage.GAME);
    active.account("alice");
    active.accountId(11L);
    active.characterId(101);
    active.playerSelected(true);
    ctx.sessions().add(active);
    ctx.sessions().claimAccountOwnership(active);

    DyePointService.purchase(ctx, active, purchasePacket(PRODUCT_ID));
    List<Packet> packets = drainPackets(ch);
    check(packets.size() == 3, "正常直购应发送 3 个回执包 (changed + cashInfo + result)");
    check(packets.get(0).opcode() == OP_DYE_CHANGED, "第 1 包为染色点变更 0xAF3A");
    check(packets.get(1).opcode() == OP_CASH_INFO, "第 2 包为点券余额 61256");
    check(packets.get(2).opcode() == DyePointCodec.RESULT, "第 3 包为购买结果 0x2C29");
    check(new PacketReader(packets.get(2).body()).u32() == 0L, "正常直购结果码必须为 0");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=11") == 24L, "正常直购扣减 6 点券 (30->24)");
    check(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=11") == 7L, "正常直购发放 7 染色点");
    check(queryLong(db, "SELECT count(*) FROM dye_point_purchase WHERE account_id=11") == 1L, "正常直购记录 1 条账单");

    ctx.sessions().remove(active);
  }

  private static void assertPurchaseRejected(
      GameContext ctx, Database db, Session session, EmbeddedChannel ch, String label)
      throws Exception {
    long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=11");
    long dyeBefore = queryLong(db, "SELECT coalesce(max(points),0) FROM account_dye_point WHERE account_id=11");
    long rowsBefore = queryLong(db, "SELECT count(*) FROM dye_point_purchase WHERE account_id=11");

    DyePointService.purchase(ctx, session, purchasePacket(PRODUCT_ID));
    List<Packet> packets = drainPackets(ch);
    check(packets.size() == 1, label + ": 仅发送 1 个失败结果包");
    check(packets.get(0).opcode() == DyePointCodec.RESULT, label + ": 回执 opcode 为 0x2C29");
    check(new PacketReader(packets.get(0).body()).u32() == 1L, label + ": 失败结果码必须为 1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=11") == cashBefore, label + ": 0 扣点券");
    check(
        queryLong(db, "SELECT coalesce(max(points),0) FROM account_dye_point WHERE account_id=11")
            == dyeBefore,
        label + ": 0 增染色点");
    check(
        queryLong(db, "SELECT count(*) FROM dye_point_purchase WHERE account_id=11") == rowsBefore,
        label + ": 0 写入购买账单");
  }

  private static void verifyAvatarDyesDeadCodeRemoved() {
    expectThrows(
        NoSuchFieldException.class,
        () -> AvatarDyes.class.getDeclaredField("EXPIRE_FILTER_CLAUSE"),
        "AvatarDyes.EXPIRE_FILTER_CLAUSE 死代码常量必须已删除");
    expectThrows(
        NoSuchMethodException.class,
        () -> AvatarDyes.class.getDeclaredMethod("hasInventoryExpireTimeColumn", Connection.class),
        "AvatarDyes.hasInventoryExpireTimeColumn 死代码方法必须已删除");
  }

  private static Packet purchasePacket(int productId) {
    return new Packet(DyePointCodec.REQUEST, new PacketWriter().u32(productId).toByteArray());
  }

  private static String[] writeExpeditionFixture(
      Path dir, String costsXml, String rewardsXml, String areasXml) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    String regXml =
        """
        <allm><DatabaseList>
          <PetExplorationInfoPath type="resource" value="/Database/PetExplorationInfo.xml"/>
        </DatabaseList></allm>
        """;
    String petXml =
        "<allm><PetExplorationInfo type=\"Apple::Sdb::PetExplorationInfo\">"
            + "<RepeatFactor value=\"2\"/>"
            + "<ReceiveSpecialRewardNeedItem value=\"Item_Pet_Special_Ticket\"/>"
            + "<ReceiveSpecialRewardNeedItemCount>"
            + costsXml
            + "</ReceiveSpecialRewardNeedItemCount>"
            + "<RewardTable>"
            + rewardsXml
            + "</RewardTable>"
            + "<Areas>"
            + areasXml
            + "</Areas>"
            + "</PetExplorationInfo></allm>";
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    return new String[] {sha256Hex(regBytes), sha256Hex(petBytes)};
  }

  private static String sha256Hex(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static void seedDyePurchaseSchema(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY, points INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY, discount_price INTEGER,"
            + " price INTEGER NOT NULL, enabled INTEGER NOT NULL, is_cash_usable INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS dye_point_purchase(account_id INTEGER, oid_product INTEGER, cash_cost INTEGER,"
            + " points_added INTEGER, old_points INTEGER, new_points INTEGER)",
        "INSERT INTO account(id, login, password_hash, cash_point) VALUES"
            + " (11, 'alice', '', 30), (22, 'bob', '', 30)",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, delete_at) VALUES"
            + " (101, 11, 0, 'AliceHero', 1, 60, NULL),"
            + " (102, 11, 1, 'AliceDeleted', 1, 60, '2026-01-01 00:00:00'),"
            + " (201, 22, 0, 'BobHero', 1, 60, NULL)",
        "INSERT INTO dye_point_product(oid_product, points) VALUES (41, 7)",
        "INSERT INTO direct_purchase_product(oid_product, discount_price, price, enabled, is_cash_usable)"
            + " VALUES (41, 6, 10, 1, 1)");
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          decodeFrames(buf, out);
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void decodeFrames(ByteBuf buf, List<Packet> out) {
    byte[] bytes = new byte[buf.readableBytes()];
    buf.readBytes(bytes);
    int pos = 0;
    while (pos + FrameCodec.HEADER_LEN <= bytes.length) {
      int frameLen = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
      if (frameLen < FrameCodec.HEADER_LEN || pos + frameLen > bytes.length) {
        break;
      }
      int op = (bytes[pos + 4] & 0xFF) | ((bytes[pos + 5] & 0xFF) << 8);
      byte[] body = new byte[frameLen - FrameCodec.HEADER_LEN];
      System.arraycopy(bytes, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
      out.add(new Packet(op, body));
      pos += frameLen;
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), resourceRoot,
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError("FAIL " + label + ": unexpected " + caught, caught);
    }
    throw new AssertionError("FAIL " + label + ": expected " + expected.getSimpleName());
  }

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static void deleteRecursively(Path root) {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                if (!p.toFile().delete() && Files.exists(p)) {
                  p.toFile().deleteOnExit();
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
