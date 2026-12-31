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
      verifyOrphanSelfHealingDoesNotDeadlock(dbPath, resDir);
      verifyReassign0xCA0CAtomicallyClearsPending(dbPath);
      verifyDisassembly0x6F6BClearsPending(dbPath);
      verifySinglePendingConstraintAndOrphanAutoClean(dbPath);
      System.out.println("ALL REIDENTIFY PENDING CONFIRM REGRESSION CHECKS PASSED (8/8)!");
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
    System.out.println("PASS [1/8]: 0x39CA retired and unbound");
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
    System.out.println("PASS [2/8]: Lock+protector+eval 0xDAFF, atomic rollback, and 0x9F4C cancel");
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
    System.out.println("PASS [3/8]: Repeated staged 0xDAFF overwrite & relog 0x9F4C confirm=true");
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
    System.out.println("PASS [4/8]: 0xD73C ReidentifyAllInOne + 0x328C confirm compatibility");
  }

  private static void verifyOrphanSelfHealingDoesNotDeadlock(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openDb(dbPath)) {
      var svc = new RepairAndOptionService(db, resDir);
      // 1. Insert orphan pending row for deleted equipment 999991 + valid pending row for 5101.
      execSql(
          db,
          "INSERT INTO pending_reidentify_options("
              + "character_id,instance_id,candidate_options_json,locked_indices_json,"
              + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms) VALUES"
              + "(101,5101,'{\"AttackPower\":200.0,\"CriticalDamage\":88.0}','[]','','','Reidentify_AllGood_01',1000),"
              + "(101,999991,'{\"AttackPower\":999.0}','[]','','','Reidentify_AllGood_01',2000)");
      req(svc.confirmPendingReidentify(101L, null, false) == null,
          "confirm=false on orphan head must self-heal and return null");
      req(pendingCount(db, 101L, 999991L) == 0, "deleted-gear orphan must be cleaned on confirm=false");

      // Valid equipment 5101 is no longer blocked by the orphan head!
      var confirmed = svc.confirmPendingReidentify(101L, null, true);
      req(confirmed != null && confirmed.instance() == 5101L && confirmed.confirmed(),
          "valid equipment 5101 must confirm after orphan self-healing");
      req(totalPendingCount(db, 101L) == 0, "pending table must be empty after confirming 5101");

      // 2. Insert orphan row for deleted equipment 999992 and test confirm=true self-healing.
      execSql(
          db,
          "INSERT INTO pending_reidentify_options("
              + "character_id,instance_id,candidate_options_json,locked_indices_json,"
              + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms) VALUES"
              + "(101,999992,'{\"AttackPower\":777.0}','[]','','','Reidentify_AllGood_01',3000)");
      req(svc.confirmPendingReidentify(101L, null, true) == null,
          "confirm=true on orphan head must self-heal and return null");
      req(totalPendingCount(db, 101L) == 0, "deleted-gear orphan must be cleaned on confirm=true");

      // 3. Expired equipment orphan also self-heals on confirm=false and confirm=true.
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) "
              + "VALUES(5199,101,9,95199,101,'Weapon_Reid_01',0,9,1,0,0,'RARE',100.0,'p3:SDB-identify','2000-01-01 00:00:00')");
      execSql(
          db,
          "INSERT INTO pending_reidentify_options("
              + "character_id,instance_id,candidate_options_json,locked_indices_json,"
              + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms) VALUES"
              + "(101,5199,'{\"AttackPower\":555.0}','[]','','','Reidentify_AllGood_01',4000)");
      req(svc.confirmPendingReidentify(101L, null, false) == null,
          "confirm=false on expired-gear orphan must self-heal and return null");
      req(totalPendingCount(db, 101L) == 0, "expired-gear orphan must be cleaned");
    }
    System.out.println("PASS [5/8]: Orphan self-healing (deleted & expired) on confirm=false/true");
  }

  private static void verifyReassign0xCA0CAtomicallyClearsPending(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      execSql(db, "UPDATE character_inventory SET stack_count=10 WHERE id=5102");
      execSql(db, "UPDATE character_inventory SET stack_count=10 WHERE id=5103");
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        // Stage a pending candidate on weapon 5101 (tab 0, slot 0) with locked AttackPower=200.0.
        var staged =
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
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged) == 0, "staging before 0xCA0C must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "pending row must exist before 0xCA0C");

        // Send 0xCA0C (useItemSlotIndex=0 -> catalyst 5102 in tab 1 slot 0, targetItemSlotIndex=0 -> weapon 5101 in tab 0 slot 0).
        var reassignPayload = new PacketWriter().u32(0).u32(0).toByteArray();
        var reassignReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0xCA0C, reassignPayload));
        req(findOpcodeResult(reassignReplies, 0x6A3B) == 0, "0xCA0C must return 0x6A3B result=0");
        req(pendingCount(db, 101L, 5101L) == 0,
            "0xCA0C must atomically delete pending_reidentify_options for target gear");
        String statsAfterReassign = queryStats(db, 5101L);
        req(statsAfterReassign.equals("AttackPower=10.0;CriticalDamage=88.0;"),
            "0xCA0C must apply freshly rolled stats, got: " + statsAfterReassign);

        // Attempt to replay 0x9F4C(confirm=true) -> must not overwrite 0xCA0C stats with old candidate (AttackPower=200.0).
        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(queryStats(db, 5101L).equals(statsAfterReassign),
            "0x9F4C(confirm=true) after 0xCA0C must not roll back or apply stale candidate");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [6/8]: 0xCA0C atomically clears pending_reidentify_options");
  }

  private static void verifyDisassembly0x6F6BClearsPending(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      // Seed second equipment 5201 in bag (tab 0, slot 1) + disassembly recipe tables.
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(5201,101,1,95201,101,'Weapon_Reid_01',0,1,1,0,0,'RARE',100.0,'p3:SDB-identify')");
      execSql(
          db,
          "INSERT INTO equipment_instance_status VALUES"
              + "(5201,'STATUS','AttackPower',150.0,'p3:SDB-identify'),"
              + "(5201,'STATUS','CriticalRating',50.0,'p3:SDB-identify')");
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var staged =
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
                        1,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged) == 0, "staging on weapon 5201 before disassembly must succeed");
        req(pendingCount(db, 101L, 5201L) == 1, "pending row must exist for 5201 before disassembly");

        var disasmPayload =
            new PacketWriter()
                .fieldTag("ItemDisassembleInfos")
                .u16(Phase8EconomyCodec.ARRAY_TAG)
                .u32(1)
                .fieldTag("item_0")
                .u16(0x6F6B)
                .u32(0) // tab 0
                .u32(1) // slot 1 -> weapon 5201
                .u32(1) // stackCount 1
                .u32(Phase8EconomyCodec.DISASSEMBLY_EQUIPMENT)
                .toByteArray();
        var disasmReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x6F6B, disasmPayload));
        req(findOpcodeResult(disasmReplies, 0x4BD5) == 0, "0x6F6B disassembly must return 0x4BD5 result=0");
        req(pendingCount(db, 101L, 5201L) == 0,
            "0x6F6B disassembly must clear pending_reidentify_options for disassembled equipment");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [7/8]: 0x6F6B disassembly clears pending_reidentify_options");
  }

  private static void verifySinglePendingConstraintAndOrphanAutoClean(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      // Seed second valid equipment 5302 in bag (tab 0, slot 2).
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(5302,101,2,95302,101,'Weapon_Reid_01',0,2,1,0,0,'RARE',100.0,'p3:SDB-identify')");
      execSql(
          db,
          "INSERT INTO equipment_instance_status VALUES"
              + "(5302,'STATUS','AttackPower',160.0,'p3:SDB-identify'),"
              + "(5302,'STATUS','CriticalRating',60.0,'p3:SDB-identify')");
      // Insert an orphan pending row for deleted equipment 999993 to verify stageReidentifyTx auto-cleans orphans.
      execSql(
          db,
          "INSERT INTO pending_reidentify_options("
              + "character_id,instance_id,candidate_options_json,locked_indices_json,"
              + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms) VALUES"
              + "(101,999993,'{\"AttackPower\":333.0}','[]','','','Reidentify_AllGood_01',5000)");
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        // 1. Staging weapon 5101 must auto-clean orphan 999993 and succeed.
        var stageA =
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
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageA) == 0, "staging weapon A after orphan must succeed");
        req(pendingCount(db, 101L, 999993L) == 0, "stageReidentifyTx must auto-clean orphan row");
        req(pendingCount(db, 101L, 5101L) == 1, "weapon A must have active pending row");

        // 2. Attempting to stage weapon B (5302, slot 2) while weapon A is pending must be rejected without consuming materials.
        long catBefore = stackCount(db, 5102L);
        long lockBefore = stackCount(db, 5103L);
        var stageB =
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
                        2,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageB) == 1,
            "staging second valid equipment while first is pending must be rejected (result=1)");
        req(stackCount(db, 5102L) == catBefore && stackCount(db, 5103L) == lockBefore,
            "rejected second equipment staging must not consume materials");
        req(pendingCount(db, 101L, 5101L) == 1 && pendingCount(db, 101L, 5302L) == 0,
            "first equipment pending row must remain intact and second must not be inserted");

        // 3. Cancel weapon A, then staging weapon B must succeed!
        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(totalPendingCount(db, 101L) == 0, "cancelling weapon A clears pending table");
        var stageBAfterCancel =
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
                        2,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageBAfterCancel) == 0,
            "staging weapon B must succeed after weapon A is cancelled");
        req(pendingCount(db, 101L, 5302L) == 1, "weapon B must now have active pending row");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [8/8]: Single-pending constraint & orphan auto-cleanup in stageReidentifyTx");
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
    return findOpcodeResult(packets, 0x3234);
  }

  private static int findOpcodeResult(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static long totalPendingCount(Database db, long charId) throws Exception {
    try (Connection conn = db.open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(conn, "pending_reidentify_options")) {
        return 0L;
      }
    }
    return queryLong(db, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=" + charId);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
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
              + "EquipInfo_BaseStatusId TEXT DEFAULT '', Disassemblable TEXT DEFAULT 'true')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,64,0,'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, scope TEXT, tab_value INTEGER)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES"
              + "('EQUIPMENT_TAB','ROLE',0),('CONSUME_TAB','ROLE',1),('MATERIAL_TAB','ROLE',2)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DisassemblyOutput("
              + "row_id INTEGER PRIMARY KEY, _parent_row_id TEXT, _parent_table TEXT, "
              + "_ordinal TEXT, ItemId TEXT, QuantityRange TEXT)");
      st.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'Mat','')");
      st.execute("INSERT INTO DisassemblyOutput VALUES(1,'1','ItemDisassemblyInfo','0','Mat','(1,1)')");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_Reid_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'','','true'),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','false'),"
              + "(103,'Reidentify_Lock_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','false'),"
              + "(104,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','false'),"
              + "(105,'Reidentify_Eval_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_EVALUATION','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','false'),"
              + "(106,'Mat','MATERIAL_TAB','','1',0.0,'',NULL,NULL,'','','','','','','','RARE',999,0,'','','false'),"
              + "(107,'Event_Bind_EnhanceStone','MATERIAL_TAB','','1',0.0,'',NULL,NULL,'','','','','','','','RARE',999,0,'','','false')");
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
