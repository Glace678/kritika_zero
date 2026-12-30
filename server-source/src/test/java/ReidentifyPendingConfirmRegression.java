// 【模块职责】回归验证锁词条重鉴定、保护石/评价卷原子扣减、SQLite待确认落库与重登确认/取消闭环。
// 【上游入口与下游输出】驱动 EconomyPacketRouter 0xDAFF/0xD73C/0x9F4C/0x328C，核对 equipment_instance_status 与 pending_reidentify_options。
// 【线程模型与不变量】使用临时 SQLite 库与独立资源目录；不改真实存档，验证失败整笔回滚与跨连接句柄持久化。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动重鉴定修饰、待确认表或路由绑定后必须全量重跑本回归。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ReidentifyPendingConfirmRegression {
  private static final int[] CRC_TABLE = crcTable();

  private static int[] crcTable() {
    int[] numbers = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      numbers[i] = v;
    }
    return numbers;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static byte[] buildReidentifyPayload(
      String itemId,
      String protectorId,
      long tab,
      int slot,
      String evalId,
      List<Map.Entry<Long, String>> changeOptions) {
    var pw =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(itemId))
            .bytes(RoleListBuilder.wstr(protectorId))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(evalId))
            .fieldTag("ChangeOptions")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Database openDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("reidentify-pending-confirm-");
    Path dbPath = tmpDir.resolve("reid.db");
    Path resDir = seedResources(tmpDir.resolve("res"));
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try {
      try (Database db = openDb(dbPath)) {
        db.applySchema();
        org.jfzr.data.EquipmentMigration.apply(db);
        seedDb(db);
      }
      verifyRetiredOpcode39CA(dbPath);
      verifyLockCancelAndAtomicRollback(dbPath);
      verifyReconnectConfirmAndOverwrite(dbPath);
      verifyAllInOneAnd328C(dbPath);
      verifyReassignNativeClearsPending(dbPath, resDir);
      verifyOrphanPendingSelfHealing(dbPath, resDir);
      System.out.println("ALL REIDENTIFY PENDING CONFIRM REGRESSION CHECKS PASSED (6/6)!");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
  }

  private static void verifyRetiredOpcode39CA(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        req(!EconomyPacketRouter.tryHandle(ctx, session, nativePacket(0x39CA, new byte[] {1})),
            "0x39CA must no longer be handled by EconomyPacketRouter");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [1/4]: 0x39CA retired and unbound");
  }

  private static void verifyLockCancelAndAtomicRollback(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        String originalStats = queryStats(db, 5101L);
        req(originalStats.equals("AttackPower=123.5;CriticalRating=45.0;"),
            "unexpected initial stats: " + originalStats);

        // 1. Atomic rollback when evaluation item is missing/invalid: catalyst, lock stone, protector untouched.
        var badReplies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01",
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "NonExistent_Eval",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(badReplies) == 1, "missing eval item must return 0x3234 result=1");
        req(stackCount(db, 5102L) == 5, "catalyst must roll back on missing eval");
        req(stackCount(db, 5103L) == 4, "lock stone must roll back on missing eval");
        req(stackCount(db, 5104L) == 3, "protector must roll back on missing eval");
        req(pendingCount(db, 101L, 5101L) == 0, "no pending row on rollback");

        // 2. Full modifier 0xDAFF (lock slot 0 AttackPower + protector + evaluation scroll).
        var stagedReplies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01",
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "Reidentify_Eval_01",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stagedReplies) == 0, "modifier 0xDAFF must return 0x3234 result=0");
        req(stackCount(db, 5102L) == 4, "catalyst decremented by 1");
        req(stackCount(db, 5103L) == 3, "lock stone decremented by 1");
        req(stackCount(db, 5104L) == 2, "protector decremented by 1");
        req(stackCount(db, 5105L) == 2, "evaluation scroll decremented by 1");
        req(pendingCount(db, 101L, 5101L) == 1, "pending_reidentify_options row persisted");
        req(originalStats.equals(queryStats(db, 5101L)),
            "equipment_instance_status must remain unchanged before confirm");
        String candidateJson = queryString(
            db, "SELECT candidate_options_json FROM pending_reidentify_options WHERE character_id=101 AND instance_id=5101");
        req(candidateJson.contains("\"AttackPower\":123.5"),
            "locked slot 0 AttackPower must keep exact original value 123.5: " + candidateJson);
        req(candidateJson.contains("\"CriticalDamage\":88.0"),
            "unlocked slot must roll from XML pool (CriticalDamage=88.0): " + candidateJson);

        // 3. Cancel via 0x9F4C (confirm=false) -> original stats preserved, pending row deleted, bag snapshot pushed.
        var cancelReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(cancelReplies.stream().anyMatch(p -> p.opcode() == 60812),
            "0x9F4C cancel must sync bag equipment snapshot (0xED8C)");
        req(pendingCount(db, 101L, 5101L) == 0, "0x9F4C cancel must delete pending row");
        req(originalStats.equals(queryStats(db, 5101L)),
            "0x9F4C cancel must preserve original equipment_instance_status");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [2/4]: Lock+protector+eval 0xDAFF, atomic rollback, and 0x9F4C cancel");
  }

  private static void verifyReconnectConfirmAndOverwrite(Path dbPath) throws Exception {
    // Session 1: Stage modifier 0xDAFF twice (second overwrites pending without polluting active stats), then disconnect!
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var first =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01",
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "Reidentify_Lock_01")))));
        req(findReidentifyResult(first) == 0, "first staged 0xDAFF (lock by itemId) must succeed");

        var second =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01",
                        "",
                        0L,
                        0,
                        "Reidentify_Eval_01",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(second) == 0, "repeated 0xDAFF while pending must overwrite cleanly");
        req(pendingCount(db, 101L, 5101L) == 1, "still exactly 1 pending row after overwrite");
        req(queryStats(db, 5101L).equals("AttackPower=123.5;CriticalRating=45.0;"),
            "active stats must stay unpolluted across repeated staged 0xDAFF");
      } finally {
        channel.finishAndReleaseAll();
      }
    }

    // Session 2 (brand new Database handle & GameContext simulating relog): confirm via 0x9F4C (confirm=true)!
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        req(pendingCount(db, 101L, 5101L) == 1, "pending row must survive DB handle close & reopen");
        var confirmReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(confirmReplies.stream().anyMatch(p -> p.opcode() == 60812),
            "0x9F4C confirm=true must push equipment snapshot");
        req(pendingCount(db, 101L, 5101L) == 0, "0x9F4C confirm=true must delete pending row");
        String afterConfirm = queryStats(db, 5101L);
        req(afterConfirm.equals("AttackPower=123.5;CriticalDamage=88.0;"),
            "confirmed stats must preserve locked AttackPower=123.5 and apply CriticalDamage=88.0, got: "
                + afterConfirm);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [3/4]: Repeated staged 0xDAFF overwrite & relog 0x9F4C confirm=true");
  }

  private static void verifyAllInOneAnd328C(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var replies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(replies) == 0, "0xD73C ReidentifyAllInOne must succeed with result=0");
        req(pendingCount(db, 101L, 5101L) == 1, "0xD73C must stage pending row");
        var confirmReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {1}));
        req(confirmReplies.stream().anyMatch(p -> p.opcode() == 60812),
            "0x328C confirm=true must push equipment snapshot");
        req(pendingCount(db, 101L, 5101L) == 0, "0x328C confirm=true must clear pending row");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/6]: 0xD73C ReidentifyAllInOne + 0x328C confirm compatibility");
  }

  private static void verifyReassignNativeClearsPending(Path dbPath, Path resDir) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      exec(db, "UPDATE character_inventory SET stack_count=10 WHERE id=5102");
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var staged =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(staged) == 0, "0xD73C stage before reassignNative must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "pending row must exist before reassignNative");
        exec(
            db,
            "UPDATE pending_reidentify_options SET candidate_options_json='{\"AttackPower\":999.0,\"CriticalDamage\":999.0}' "
                + "WHERE character_id=101 AND instance_id=5101");

        var optionService = new RepairAndOptionService(db, resDir);
        optionService.reassignNative(101L, 5101L, 5102L, 777L);
        req(pendingCount(db, 101L, 5101L) == 0, "reassignNative must atomically clear pending row");
        String afterReassign = queryStats(db, 5101L);
        req(afterReassign.equals("AttackPower=10.0;CriticalDamage=88.0;"),
            "reassignNative must apply new stats, got: " + afterReassign);

        var staleConfirm =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(staleConfirm.stream().anyMatch(p -> p.opcode() == 3695),
            "stale 0x9F4C confirm=true after reassignNative must be rejected");
        req(staleConfirm.stream().noneMatch(p -> p.opcode() == 60812),
            "stale 0x9F4C confirm=true must not push equipment snapshot");
        req(optionService.confirmPendingReidentify(101L, 5101L, true) == null,
            "direct confirmPendingReidentify after reassignNative must return null");
        req(afterReassign.equals(queryStats(db, 5101L)),
            "stale confirm=true must not overwrite stats written by reassignNative");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [5/6]: reassignNative atomically clears pending and rejects stale confirm=true");
  }

  private static void verifyOrphanPendingSelfHealing(Path dbPath, Path resDir) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      exec(db, "UPDATE character_inventory SET stack_count=10 WHERE id=5102");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(5201,101,1,95201,101,'Weapon_Reid_01',0,1,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5202,101,2,95202,101,'Weapon_Reid_01',0,2,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5203,101,3,95203,101,'Weapon_Reid_01',0,3,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5204,101,4,95204,101,'Weapon_Reid_01',0,4,1,0,0,'RARE',100.0,'p3:SDB-identify')");
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        // Stage valid pending on 5201 (slot 1), then head-of-line pending on 5202 (slot 2).
        req(findReidentifyResult(
                dispatchAndDrain(
                    ctx, session, channel,
                    nativePacket(0xD73C, buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 1, "", List.of()))))
            == 0, "stage valid 5201 must succeed");
        req(findReidentifyResult(
                dispatchAndDrain(
                    ctx, session, channel,
                    nativePacket(0xD73C, buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 2, "", List.of()))))
            == 0, "stage 5202 must succeed");
        req(pendingCount(db, 101L, 5201L) == 1 && pendingCount(db, 101L, 5202L) == 1,
            "both 5201 and 5202 must have pending rows");

        // Delete 5202 -> confirm=false must commit-delete orphan 5202 without touching valid 5201.
        exec(db, "DELETE FROM character_inventory WHERE id=5202");
        var cancelOrphan =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(cancelOrphan.stream().anyMatch(p -> p.opcode() == 3695),
            "orphan confirm=false must send cancel-reject notice");
        req(pendingCount(db, 101L, 5202L) == 0, "orphan 5202 must be removed on confirm=false");
        req(pendingCount(db, 101L, 5201L) == 1, "valid 5201 pending must remain intact after orphan cancel");

        // Stage head-of-line pending on 5203 (slot 3), delete 5203 -> confirm=true must commit-delete orphan 5203.
        req(findReidentifyResult(
                dispatchAndDrain(
                    ctx, session, channel,
                    nativePacket(0xD73C, buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 3, "", List.of()))))
            == 0, "stage 5203 must succeed");
        req(pendingCount(db, 101L, 5203L) == 1, "5203 pending row must exist");
        exec(db, "DELETE FROM character_inventory WHERE id=5203");
        var confirmOrphan =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(confirmOrphan.stream().anyMatch(p -> p.opcode() == 3695),
            "orphan confirm=true must be rejected after cleanup");
        req(confirmOrphan.stream().noneMatch(p -> p.opcode() == 60812),
            "orphan confirm=true must not push equipment snapshot");
        req(pendingCount(db, 101L, 5203L) == 0, "orphan 5203 must be removed on confirm=true");
        req(queryStats(db, 5203L).isEmpty(), "orphan 5203 must not receive any stats");
        req(pendingCount(db, 101L, 5201L) == 1, "valid 5201 pending must remain intact after orphan confirm=true");

        // Confirm valid 5201 -> proves no head-of-line deadlock!
        var confirmValid =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(confirmValid.stream().anyMatch(p -> p.opcode() == 60812),
            "valid 5201 confirm=true must succeed after orphan cleanup");
        req(pendingCount(db, 101L, 5201L) == 0, "valid 5201 pending must be cleared after confirm");
        req(queryStats(db, 5201L).equals("AttackPower=10.0;CriticalDamage=88.0;"),
            "valid 5201 stats must be applied cleanly");

        // Verify CraftingService.cleanupDeletedEquipment deletes pending_reidentify_options on craft consumption.
        req(findReidentifyResult(
                dispatchAndDrain(
                    ctx, session, channel,
                    nativePacket(0xD73C, buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 4, "", List.of()))))
            == 0, "stage 5204 must succeed");
        req(pendingCount(db, 101L, 5204L) == 1, "5204 pending row must exist before cleanup");
        var cleanupMethod =
            CraftingService.class.getDeclaredMethod(
                "cleanupDeletedEquipment", Connection.class, long.class, long.class);
        cleanupMethod.setAccessible(true);
        try (Connection conn = db.open()) {
          cleanupMethod.invoke(null, conn, 101L, 5204L);
        }
        req(pendingCount(db, 101L, 5204L) == 0,
            "CraftingService.cleanupDeletedEquipment must delete pending_reidentify_options row");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [6/6]: Orphan pending self-healing (confirm=false/true), unblocked valid confirm, and CraftingService cleanup");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static GameContext newContext(Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static Session loginSession(GameContext ctx, EmbeddedChannel channel) {
    var session = new Session("reid-test", channel, Stage.GAME);
    session.account("reid_tester");
    session.accountId(10L);
    session.selectCharacter(ctx.characters().findById(101));
    session.playerSerial(101);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    return session;
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    req(EconomyPacketRouter.tryHandle(ctx, session, uplink),
        "EconomyPacketRouter must handle 0x" + Integer.toHexString(uplink.opcode()));
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static int findReidentifyResult(List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == 0x3234) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static long stackCount(Database db, long id) throws Exception {
    return queryLong(db, "SELECT COALESCE((SELECT stack_count FROM character_inventory WHERE id=" + id + "), 0)");
  }

  private static long pendingCount(Database db, long charId, long instanceId) throws Exception {
    try (Connection conn = db.open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(conn, "pending_reidentify_options")) {
        return 0L;
      }
    }
    return queryLong(
        db,
        "SELECT count(*) FROM pending_reidentify_options WHERE character_id="
            + charId + " AND instance_id=" + instanceId);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT status_key, value FROM equipment_instance_status "
                    + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
                    + "ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void seedDb(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'reid_tester','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,10,0,'ReidHero',1,60,50000)");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
              + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
              + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
              + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
              + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_Reid_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(103,'Reidentify_Lock_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(104,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(105,'Reidentify_Eval_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_EVALUATION','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(5101,101,0,95101,101,'Weapon_Reid_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5102,101,0,95102,102,'Reidentify_AllGood_01',1,0,5,0,0,'RARE',0,''),"
              + "(5103,101,1,95103,103,'Reidentify_Lock_01',1,1,4,0,0,'RARE',0,''),"
              + "(5104,101,2,95104,104,'Reidentify_Protect_01',1,2,3,0,0,'RARE',0,''),"
              + "(5105,101,3,95105,105,'Reidentify_Eval_01',1,3,3,0,0,'RARE',0,'')");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify')");
    }
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails/><GoodOptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"CriticalDamage\"/>"
            + "<ValueRange value=\"(88, 88)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses>"
            + "</item></GoodOptionDetails></item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }
}
