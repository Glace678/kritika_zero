// 【职责】定向回归测试 DyePointService.purchase（0xE036）活跃角色门禁与重放窗口去重契约。
// 【输入输出】独立临时 SQLite 库、EmbeddedChannel 与可控时钟 ReplayKeyWindow；校验回执帧与落盘记录。
// 【不变量】同窗口重复请求仅扣款与记账一次，无效或软删角色不得落盘或污染重放窗口缓存。
// 【修改指南】变更 0xE036 购点门禁、去重窗口或回执协议时同步补充边界断言。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DyePointPurchaseRegression {
  private static final int OP_DYE_CHANGED = 44858; // 0xAF3A
  private static final int OP_CASH_INFO = 61256;
  private static final int OP_DYE_RESULT = DyePointCodec.RESULT; // 0x2C29 (11305)
  private static final long PRODUCT_A = 201L;
  private static final long PRODUCT_B = 202L;
  private static int checks;

  private DyePointPurchaseRegression() {}

  private record WireFrame(int opcode, int resultCode) {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("dye-purchase-reg-");
    try {
      testNormalPurchaseAndSerialBoundaryReplay(work.resolve("serial.db"));
      testConcurrentReplayInWindow(work.resolve("concurrent.db"));
      testWindowExpiryAndDistinctProduct(work.resolve("expiry.db"));
      testActiveRoleGuardsAndWindowIsolation(work.resolve("guards.db"));
      testBusinessFailureRetryInSameWindow(work.resolve("retry.db"));
      System.out.println("PASS DyePointPurchaseRegression checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testNormalPurchaseAndSerialBoundaryReplay(Path dbPath) throws Exception {
    try (Database db = openSeededDb(dbPath);
        GameContext ctx = newGameContext(db, dbPath.resolveSibling("test.properties"))) {
      AtomicLong clockMs = new AtomicLong(2_500L);
      var window = new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = newSession("dye-serial", channel, "buyer", 7L, 1);
        Packet req = buyPacket(PRODUCT_A);

        // 用例 1：活跃归属角色首次购买成功
        DyePointService.purchase(ctx, session, req, window);
        List<WireFrame> firstFrames = drainFrames(channel);
        requireSuccessFrames(firstFrames, "用例1 首次购买应下发 0xAF3A、61256 与 0x2C29(0)");
        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 940L, "用例1 现金点应由 1000 扣减至 940");
        require(scalar(db, "SELECT points FROM account_dye_point WHERE account_id=7") == 10L, "用例1 染色点应增至 10");
        require(scalar(db, "SELECT COUNT(*) FROM dye_point_purchase WHERE account_id=7") == 1L, "用例1 应写入 1 条购点记录");
        require(scalar(db, "SELECT COUNT(*) FROM economy_cash_ledger_tx") == 1L, "用例1 应写入 1 条现金账本事务");
        String requestKey = scalarText(db, "SELECT request_key FROM economy_cash_ledger_tx LIMIT 1");
        require(requestKey != null && requestKey.startsWith("dye-e036:"), "用例1 request_key 应以 dye-e036: 开头: " + requestKey);

        // 用例 2：跨 3000ms 整除边界（2500ms -> 3500ms）但在 5500ms 窗口内串行重放
        clockMs.set(3_500L);
        DyePointService.purchase(ctx, session, req, window);
        List<WireFrame> replayFrames = drainFrames(channel);
        requireFailureOnlyFrame(replayFrames, "用例2 窗口内跨桶重放应仅返回单个 0x2C29(1)");
        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 940L, "用例2 重放不得重复扣款");
        require(scalar(db, "SELECT points FROM account_dye_point WHERE account_id=7") == 10L, "用例2 重放不得重复增点");
        require(scalar(db, "SELECT COUNT(*) FROM dye_point_purchase WHERE account_id=7") == 1L, "用例2 购点记录应保持 1 条");
        require(scalar(db, "SELECT COUNT(*) FROM economy_cash_ledger_tx") == 1L, "用例2 现金账本事务应保持 1 条");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void testConcurrentReplayInWindow(Path dbPath) throws Exception {
    try (Database db = openSeededDb(dbPath);
        GameContext ctx = newGameContext(db, dbPath.resolveSibling("test.properties"))) {
      AtomicLong clockMs = new AtomicLong(2_500L);
      var window = new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
      int workers = 4;
      List<EmbeddedChannel> channels = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        channels.add(new EmbeddedChannel());
      }
      try {
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(workers)) {
          for (int i = 0; i < workers; i++) {
            int idx = i;
            futures.add(pool.submit(() -> {
              Session session = newSession("dye-conc-" + idx, channels.get(idx), "buyer", 7L, 1);
              Packet req = buyPacket(PRODUCT_A);
              ready.countDown();
              go.await(3, TimeUnit.SECONDS);
              DyePointService.purchase(ctx, session, req, window);
              return null;
            }));
          }
          require(ready.await(3, TimeUnit.SECONDS), "用例3 并发线程未能就绪");
          go.countDown();
          for (Future<?> future : futures) {
            future.get(5, TimeUnit.SECONDS);
          }
        }
        int okCount = 0;
        int failCount = 0;
        for (EmbeddedChannel ch : channels) {
          List<WireFrame> frames = drainFrames(ch);
          if (frames.size() == 3) {
            requireSuccessFrames(frames, "用例3 唯一成功线程应下发完整成功帧序列");
            okCount++;
          } else {
            requireFailureOnlyFrame(frames, "用例3 其余并发重放线程应仅下发 0x2C29(1)");
            failCount++;
          }
        }
        require(okCount == 1 && failCount == workers - 1, "用例3 应恰好 1 次成功且其余全部失败: ok=" + okCount + " fail=" + failCount);
        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 940L, "用例3 并发重放仅扣款一次");
        require(scalar(db, "SELECT points FROM account_dye_point WHERE account_id=7") == 10L, "用例3 并发重放仅增点一次");
        require(scalar(db, "SELECT COUNT(*) FROM dye_point_purchase WHERE account_id=7") == 1L, "用例3 并发购点记录应仅 1 条");
        require(scalar(db, "SELECT COUNT(*) FROM economy_cash_ledger_tx") == 1L, "用例3 并发账本事务应仅 1 条");
      } finally {
        for (EmbeddedChannel ch : channels) {
          ch.finishAndReleaseAll();
        }
      }
    }
  }

  private static void testWindowExpiryAndDistinctProduct(Path dbPath) throws Exception {
    try (Database db = openSeededDb(dbPath);
        GameContext ctx = newGameContext(db, dbPath.resolveSibling("test.properties"))) {
      AtomicLong clockMs = new AtomicLong(2_500L);
      var window = new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = newSession("dye-expiry", channel, "buyer", 7L, 1);

        // 首次购买商品 A（花费 60，+10 点）
        DyePointService.purchase(ctx, session, buyPacket(PRODUCT_A), window);
        requireSuccessFrames(drainFrames(channel), "用例4 首次购买商品 A 应成功");

        // 窗口内（3500ms）购买不同商品 B（花费 100，+25 点）
        clockMs.set(3_500L);
        DyePointService.purchase(ctx, session, buyPacket(PRODUCT_B), window);
        requireSuccessFrames(drainFrames(channel), "用例4 窗口内购买不同商品 B 应成功");

        // 窗口过期后（5500ms >= 2500 + 3000）再次购买商品 A（花费 60，+10 点）
        clockMs.set(5_500L);
        DyePointService.purchase(ctx, session, buyPacket(PRODUCT_A), window);
        requireSuccessFrames(drainFrames(channel), "用例4 窗口过期后复购商品 A 应成功");

        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 780L, "用例4 三次正常购买后现金点应为 780");
        require(scalar(db, "SELECT points FROM account_dye_point WHERE account_id=7") == 45L, "用例4 三次正常购买后染色点应为 45");
        require(scalar(db, "SELECT COUNT(*) FROM dye_point_purchase WHERE account_id=7") == 3L, "用例4 购点记录应为 3 条");
        require(scalar(db, "SELECT COUNT(*) FROM economy_cash_ledger_tx") == 3L, "用例4 账本事务应为 3 条");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void testActiveRoleGuardsAndWindowIsolation(Path dbPath) throws Exception {
    try (Database db = openSeededDb(dbPath);
        GameContext ctx = newGameContext(db, dbPath.resolveSibling("test.properties"))) {
      require(ctx.characters().markDeleted("buyer", "Hero2"), "用例5 软删本账号角色 Hero2 应成功");
      AtomicLong clockMs = new AtomicLong(2_500L);
      var window = new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Packet req = buyPacket(PRODUCT_A);

        // 1) 未选角（characterId = 0）
        Session unselected = newSession("dye-unselected", channel, "buyer", 7L, 0);
        DyePointService.purchase(ctx, unselected, req, window);
        requireFailureOnlyFrame(drainFrames(channel), "用例5 未选角会话应返回单个 0x2C29(1)");

        // 2) 会话账号为空（account = null）
        Session nullAccount = newSession("dye-null-acct", channel, null, 7L, 1);
        DyePointService.purchase(ctx, nullAccount, req, window);
        requireFailureOnlyFrame(drainFrames(channel), "用例5 空账号会话应返回单个 0x2C29(1)");

        // 3) 跨账号角色（buyer 使用 other 的角色 id=3）
        Session crossAccount = newSession("dye-cross-acct", channel, "buyer", 7L, 3);
        DyePointService.purchase(ctx, crossAccount, req, window);
        requireFailureOnlyFrame(drainFrames(channel), "用例5 跨账号角色应返回单个 0x2C29(1)");

        // 4) 已软删角色（buyer 的 Hero2 id=2，delete_at IS NOT NULL）
        Session softDeleted = newSession("dye-deleted", channel, "buyer", 7L, 2);
        DyePointService.purchase(ctx, softDeleted, req, window);
        requireFailureOnlyFrame(drainFrames(channel), "用例5 软删角色应返回单个 0x2C29(1)");

        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 1000L, "用例5 被拒请求不得扣减现金点");
        require(scalar(db, "SELECT COUNT(*) FROM account_dye_point WHERE account_id=7") == 0L, "用例5 被拒请求不得写入染色点");
        require(scalar(db, "SELECT COUNT(*) FROM dye_point_purchase") == 0L, "用例5 被拒请求不得写入购点记录");
        require(countLedgerTx(db) == 0L, "用例5 被拒请求不得写入账本事务");

        // 切换回同账号活跃角色 Hero1（id=1）在同一时间戳立即购买同一商品，确认前置门禁未污染重放窗口
        Session activeRole = newSession("dye-active", channel, "buyer", 7L, 1);
        DyePointService.purchase(ctx, activeRole, req, window);
        requireSuccessFrames(drainFrames(channel), "用例5 切回活跃角色后购买同一商品应一次成功");
        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 940L, "用例5 活跃角色购买后现金点应为 940");
        require(scalar(db, "SELECT points FROM account_dye_point WHERE account_id=7") == 10L, "用例5 活跃角色购买后染色点应为 10");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void testBusinessFailureRetryInSameWindow(Path dbPath) throws Exception {
    try (Database db = openSeededDb(dbPath);
        GameContext ctx = newGameContext(db, dbPath.resolveSibling("test.properties"))) {
      sql(db, "UPDATE account SET cash_point=10 WHERE id=7");
      AtomicLong clockMs = new AtomicLong(2_500L);
      var window = new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = newSession("dye-retry", channel, "buyer", 7L, 1);
        Packet req = buyPacket(PRODUCT_A);

        // 首次余额不足（10 < 60）返回失败，不落盘 request_key
        DyePointService.purchase(ctx, session, req, window);
        requireFailureOnlyFrame(drainFrames(channel), "用例6 余额不足应返回单个 0x2C29(1)");
        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 10L, "用例6 余额不足不应扣款");
        require(countLedgerTx(db) == 0L, "用例6 余额不足不应写入账本事务");

        // 补足余额后在同一 3000ms 窗口内（3000ms）重试同一商品应成功
        sql(db, "UPDATE account SET cash_point=200 WHERE id=7");
        clockMs.set(3_000L);
        DyePointService.purchase(ctx, session, req, window);
        requireSuccessFrames(drainFrames(channel), "用例6 充值后窗口内重试同一商品应成功");
        require(scalar(db, "SELECT cash_point FROM account WHERE id=7") == 140L, "用例6 重试成功后现金点应为 140");
        require(scalar(db, "SELECT points FROM account_dye_point WHERE account_id=7") == 10L, "用例6 重试成功后染色点应为 10");
        require(scalar(db, "SELECT COUNT(*) FROM economy_cash_ledger_tx") == 1L, "用例6 重试成功后应写入 1 条账本事务");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static Database openSeededDb(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    sql(
        db,
        "PRAGMA journal_mode=WAL",
        "ALTER TABLE account ADD COLUMN bound_cash_point INT DEFAULT 0",
        "CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
            + "price INT,discount_price INT,product_type INT,enabled INT,is_cash_usable INT,"
            + "usable_class INT DEFAULT 0,sale_period_micros INTEGER DEFAULT 0,"
            + "limit_week TEXT DEFAULT '',limit_time TEXT DEFAULT '',"
            + "is_buyable_vip INT DEFAULT 0,account_max_quantity INT DEFAULT 0,"
            + "purchase_interval INT DEFAULT 0,limit_product_count INT DEFAULT 0,"
            + "sold_count INT DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY,points INT)",
        "CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY,points INT)",
        "CREATE TABLE IF NOT EXISTS dye_point_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "account_id INT,oid_product INT,cash_cost INT,points_added INT,"
            + "old_points INT,new_points INT)",
        "INSERT OR REPLACE INTO account(id,login,password_hash,cash_point)"
            + " VALUES(7,'buyer','',1000),(8,'other','',1000)",
        "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(1,7,0,'Hero1',1,5,NULL),(2,7,1,'Hero2',3,5,NULL),(3,8,0,'Hero3',3,5,NULL)",
        "INSERT OR REPLACE INTO direct_purchase_product(oid_product,price,discount_price,"
            + "product_type,enabled,is_cash_usable,usable_class,sale_period_micros,limit_week,"
            + "limit_time,is_buyable_vip,account_max_quantity,purchase_interval,"
            + "limit_product_count,sold_count)"
            + " VALUES(201,100,60,1,1,1,0,0,'','',0,0,0,0,0),"
            + "(202,100,0,1,1,1,0,0,'','',0,0,0,0,0)",
        "INSERT OR REPLACE INTO dye_point_product(oid_product,points) VALUES(201,10),(202,25)");
    return db;
  }

  private static GameContext newGameContext(Database db, Path configPath) throws Exception {
    if (!Files.exists(configPath)) {
      Files.writeString(configPath, "");
    }
    String previous = System.getProperty("jfzr.config");
    ServerConfig config;
    try {
      System.setProperty("jfzr.config", configPath.toString());
      config = ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session newSession(
      String id, EmbeddedChannel channel, String account, long accountId, int characterId) {
    Session session = new Session(id, channel, Stage.GAME);
    if (account != null) {
      session.account(account);
    }
    session.accountId(accountId);
    session.characterId(characterId);
    return session;
  }

  private static Packet buyPacket(long oidProduct) {
    return new Packet(DyePointCodec.REQUEST, new PacketWriter().u32(oidProduct).toByteArray());
  }

  private static List<WireFrame> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<WireFrame> frames = new ArrayList<>();
    ByteBuf buffer;
    while ((buffer = channel.readOutbound()) != null) {
      try {
        while (buffer.isReadable()) {
          int at = buffer.readerIndex();
          int size = buffer.getUnsignedShortLE(at);
          require(size >= 6 && size <= buffer.readableBytes(), "出站报文长度非法: " + size);
          int opcode = buffer.getUnsignedShortLE(at + 4);
          int resultCode = opcode == OP_DYE_RESULT && size >= 10 ? buffer.getIntLE(at + 6) : -1;
          frames.add(new WireFrame(opcode, resultCode));
          buffer.skipBytes(size);
        }
      } finally {
        buffer.release();
      }
    }
    return frames;
  }

  private static void requireSuccessFrames(List<WireFrame> frames, String message) {
    require(
        frames.size() == 3
            && frames.get(0).opcode() == OP_DYE_CHANGED
            && frames.get(1).opcode() == OP_CASH_INFO
            && frames.get(2).opcode() == OP_DYE_RESULT
            && frames.get(2).resultCode() == 0,
        message + " actual=" + frames);
  }

  private static void requireFailureOnlyFrame(List<WireFrame> frames, String message) {
    require(
        frames.size() == 1
            && frames.get(0).opcode() == OP_DYE_RESULT
            && frames.get(0).resultCode() == 1,
        message + " actual=" + frames);
  }

  private static long countLedgerTx(Database db) throws SQLException {
    long exists =
        scalar(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='economy_cash_ledger_tx'");
    return exists == 0L ? 0L : scalar(db, "SELECT COUNT(*) FROM economy_cash_ledger_tx");
  }

  private static long scalar(Database db, String query) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      require(rows.next(), "查询无结果: " + query);
      return rows.getLong(1);
    }
  }

  private static String scalarText(Database db, String query) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      require(rows.next(), "查询无结果: " + query);
      return rows.getString(1);
    }
  }

  private static void sql(Database db, String... statements) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
