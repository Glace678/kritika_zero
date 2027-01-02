// 【职责】验证背包已穿戴槽位排除、保存箱非正堆叠 fail-closed 拒绝与丢弃提交后发包异常的自愈同步。
// 【上下游】隔离临时 SQLite 库 + 真实 FeatureDb / GameContext / InventoryActions，不触碰真实存档。
// 【不变量】equipped=1 不计入 usedSlots；stack<=0 抛异常且零写库；remove 提交后发包失败不伪造失败码 4 且不二次抛出。
// 【验证入口】构建 server.jar 后编译并运行 org.jfzr.hardening.L148BagStorageIntegrityTest。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.InventoryActions;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L148BagStorageIntegrityTest {
  private static int checks;

  private L148BagStorageIntegrityTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l148-bag-storage-integrity-");
    try {
      verifyUsedSlotsExcludesEquipped(root.resolve("used-slots.sqlite"));
      verifyAddStorageRejectsNonPositiveStack(root.resolve("storage-stack.sqlite"));
      verifyRemoveNormalAndPostCommitCompensation(root.resolve("remove-sync"));
      System.out.println("PASS L148BagStorageIntegrityTest checks=" + checks);
    } finally {
      deleteRecursively(root);
    }
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("L148BagStorageIntegrityTest failed: " + label);
    }
  }

  private static void verifyUsedSlotsExcludesEquipped(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        sql.execute("""
            CREATE TABLE character_inventory(
              id INTEGER PRIMARY KEY,
              character_id INTEGER NOT NULL,
              tab INTEGER NOT NULL,
              slot_index INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              stack_count INTEGER NOT NULL,
              equipped INTEGER NOT NULL DEFAULT 0,
              option_choice TEXT
            )
            """);
        sql.execute("""
            INSERT INTO character_inventory
              (id,character_id,tab,slot_index,item_row_id,item_id,stack_count,equipped,option_choice)
            VALUES
              (1, 501, 1, 0, 10, 'BagItemA', 1, 0, NULL),
              (2, 501, 1, 1, 11, 'BagItemB', 2, 0, NULL),
              (3, 501, 0, 0, 12, 'EquippedSword', 1, 1, NULL),
              (4, 501, 0, 1, 13, 'EquippedArmor', 1, 1, NULL),
              (5, 501, 1, -1, 14, 'HiddenSlotItem', 1, 0, NULL)
            """);
      }
      FeatureDb featureDb = new FeatureDb(db);
      int used = featureDb.usedSlots(501L);
      check(used == 2, "usedSlots 必须排除 equipped=1 与 slot_index<0，预期 2 实际 " + used);
    }
  }

  private static void verifyAddStorageRejectsNonPositiveStack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        sql.execute("""
            CREATE TABLE character_cash_storage(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              product_id TEXT,
              status TEXT NOT NULL,
              purchased_at TEXT DEFAULT '',
              claimed_at TEXT,
              tab TEXT NOT NULL,
              slot_index INTEGER NOT NULL,
              stack_count INTEGER NOT NULL
            )
            """);
      }
      FeatureDb featureDb = new FeatureDb(db);
      assertThrowsIllegalArgument(
          () -> featureDb.addStorage(601L, 1L, "Ore", "P0", "PURCHASE", 0),
          "addStorage(stack=0) 必须抛 IllegalArgumentException");
      assertThrowsIllegalArgument(
          () -> featureDb.addStorage(601L, 1L, "Ore", "P0", "PURCHASE", -3),
          "addStorage(stack=-3) 必须抛 IllegalArgumentException");
      check(
          featureDb.storageStoredCount(601L) == 0,
          "非法堆叠被拒后 character_cash_storage 必须零写入");

      long id = featureDb.addStorage(601L, 1L, "Ore", "P1", "PURCHASE", 4);
      check(id > 0, "合法正堆叠 addStorage 应返回有效自增 id");
      check(featureDb.storageStoredCount(601L) == 1, "合法写入后保存箱应有 1 条记录");
      var rows = featureDb.storage(601L, true);
      check(
          rows.size() == 1 && rows.getFirst().stackCount() == 4,
          "合法写入后 stack_count 应为 4，实际 " + rows);
    }
  }

  private static void verifyRemoveNormalAndPostCommitCompensation(Path workDir) throws Exception {
    Files.createDirectories(workDir);
    ServerConfig config = buildConfig(workDir.resolve("test.db"), resolveResourceRoot());
    Database db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    EmbeddedChannel normalChannel = new EmbeddedChannel();
    FlakyFirstWriteChannel flakyChannel = new FlakyFirstWriteChannel(1);
    EmbeddedChannel preCommitChannel = new EmbeddedChannel();
    try {
      seedRemoveDb(db);
      ctx = constructContext(config, db);
      InventoryActions actions = new InventoryActions(ctx);

      // Case A: 正常丢弃（提交成功并推送 60812，不发 64462）
      Session normalSession = makeSession("remove-normal", normalChannel, 1);
      actions.handle(normalSession, buildRemovePacket("BAG", 0, 2));
      List<Integer> normalOps = drainOpcodes(normalChannel);
      check(normalOps.contains(60812), "正常丢弃应下发 60812 物品变更包，实际: " + normalOps);
      check(!normalOps.contains(64462), "正常丢弃不应下发 64462 失败回执，实际: " + normalOps);
      check(querySlotCount(db, 1, 1, 0) == 0, "正常丢弃后槽 0 应已从数据库删除");

      // Case B: DB 已提交但首次发包抛异常 -> 不伪造失败码 4，触发安全同步 60812
      Session flakySession = makeSession("remove-flaky", flakyChannel, 1);
      actions.handle(flakySession, buildRemovePacket("BAG", 1, 1));
      List<Integer> flakyOps = drainOpcodes(flakyChannel);
      check(querySlotCount(db, 1, 1, 1) == 0, "提交后发包异常时槽 1 在 DB 中应已提交删除");
      check(!flakyOps.contains(64462), "提交后发包异常禁止伪造 64462 失败码 4，实际: " + flakyOps);
      check(flakyOps.contains(60812), "提交后发包异常应触发 60812 补偿同步，实际: " + flakyOps);
      check(flakySession.pendingInventoryRestore() == 0, "在线补偿成功后无需延迟恢复标记");

      // Case C: DB 已提交且通道断开（channel == null）-> 不二次抛出，标记延迟恢复
      Session disconnectedSession = makeSession("remove-disconnected", null, 1);
      actions.handle(disconnectedSession, buildRemovePacket("BAG", 2, 1));
      check(querySlotCount(db, 1, 1, 2) == 0, "断线场景下槽 2 在 DB 中应已提交删除");
      check(
          disconnectedSession.pendingInventoryRestore() == 1,
          "断线后重同步失败应设置 pendingInventoryRestore=1，实际: "
              + disconnectedSession.pendingInventoryRestore());

      // Case D: 提交前业务拒绝（空槽 NO_ITEM）-> 仍正常下发 64462 失败码 4
      Session rejectSession = makeSession("remove-reject", preCommitChannel, 1);
      actions.handle(rejectSession, buildRemovePacket("BAG", 2, 1));
      List<Integer> rejectOps = drainOpcodes(preCommitChannel);
      check(rejectOps.contains(64462), "提交前拒绝(NO_ITEM)仍应下发 64462，实际: " + rejectOps);
    } finally {
      normalChannel.finishAndReleaseAll();
      flakyChannel.finishAndReleaseAll();
      preCommitChannel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  private static Session makeSession(String id, EmbeddedChannel channel, int characterId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("l148_user");
    session.accountId(1L);
    session.characterId(characterId);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static Packet buildRemovePacket(String tabCode, int slot, int count) {
    PacketWriter writer = new PacketWriter();
    writer.u16(tabCode.length() + 1);
    writer.bytes(tabCode.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
    writer.u16(slot).u16(count);
    return new Packet(InventoryActionCodec.REMOVE_REQUEST, writer.toByteArray());
  }

  private static void assertThrowsIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    }
    throw new AssertionError("L148BagStorageIntegrityTest failed: " + label);
  }

  private static int querySlotCount(Database db, long characterId, int tab, int slot)
      throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT count(*) FROM character_inventory"
                    + " WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedRemoveDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT,"
              + " Discardable TEXT, Grade TEXT, EquipInfo_MaxDurability TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INT, slot_key INT, slot_index INT,"
              + " item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT,"
              + " origin TEXT, type_code INT, grade TEXT, durability REAL,"
              + " stack_count INT, equipped INT, tab INT, option_choice TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO inventory_tab_map(code,tab_value,scope)"
              + " VALUES('BAG',1,'COMMON')");
      sql.execute(
          "INSERT OR REPLACE INTO InventoryExtendLevelInfo"
              + " VALUES(1,16,0,'GeneralInfo_CN.xml')");
      sql.execute(
          "INSERT OR REPLACE INTO ItemInfo"
              + "(row_id,Id,InventoryTab,MaxStackCount,Discardable,Grade,EquipInfo_MaxDurability)"
              + " VALUES(1,'Ore','BAG',10,'true','LOW','100')");
      sql.execute(
          "INSERT INTO character_inventory("
              + "id,character_id,slot_index,slot_key,item_serial,item_serial_hi,item_id,"
              + "item_row_id,origin,type_code,grade,durability,stack_count,equipped,tab,option_choice)"
              + " VALUES"
              + " (101,1,0,0,101,0,'Ore',1,'LOW',100,'LOW',100,2,0,1,NULL),"
              + " (102,1,1,1,102,0,'Ore',1,'LOW',100,'LOW',100,1,0,1,NULL),"
              + " (103,1,2,2,103,0,'Ore',1,'LOW',100,'LOW',100,1,0,1,NULL)");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static String resolveResourceRoot() {
    Path cwd = Path.of("").toAbsolutePath();
    for (Path candidate :
        List.of(
            cwd.resolve("resource-minimal"),
            cwd.resolve("../resource-minimal"),
            cwd.resolve("../../resource-minimal"))) {
      if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.normalize().toString();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal from " + cwd);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    }
  }

  private static final class FlakyFirstWriteChannel extends EmbeddedChannel {
    private final AtomicInteger failuresRemaining;

    private FlakyFirstWriteChannel(int failCount) {
      this.failuresRemaining = new AtomicInteger(failCount);
    }

    @Override
    public ChannelFuture writeAndFlush(Object msg) {
      if (failuresRemaining.getAndDecrement() > 0) {
        if (msg instanceof ByteBuf buf) {
          buf.release();
        }
        throw new IllegalStateException("simulated transient send failure");
      }
      return super.writeAndFlush(msg);
    }
  }
}
