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
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.economy.SalvageFormulas;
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
      verifyArmorCatalystRejectedOnWeapon(dbPath);
      verifyEvaluationItemFailClosedAndRollback(dbPath);
      verifyNormalPoolVsGoodPool(dbPath);
      verifyImmediateApplyWithoutProtector(dbPath);
      verifyProtectorStagedCancelAndRelogConfirm(dbPath);
      verifyAllInOneWithProtectorAnd328C(dbPath);
      System.out.println("ALL REIDENTIFY PENDING CONFIRM REGRESSION CHECKS PASSED (7/7)!");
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
    System.out.println("PASS [1/7]: 0x39CA retired and unbound");
  }

  private static void verifyArmorCatalystRejectedOnWeapon(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        resetWeaponStats(db);
        String originalStats = queryStats(db, 5101L);
        long armorBefore = stackCount(db, 5107L);
        long lockBefore = stackCount(db, 5103L);
        long protectBefore = stackCount(db, 5104L);

        for (Packet bad :
            List.of(
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Reidentify_Armor_01", "", 0L, 0, "", List.of())),
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Reidentify_Armor_01", "Reidentify_Protect_01", 0L, 0, "", List.of())),
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_Armor_01",
                        "",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))))) {
          var replies = dispatchAndDrain(ctx, session, channel, bad);
          if (bad.opcode() == 0xD73C) {
            req(findReidentifyResult(replies) == -1,
                "rejected 0xD73C must not emit 0x3234");
            var errDecoded = findReidentifyAllInOneResult(replies);
            req(errDecoded != null && errDecoded.result() == 1,
                "armor catalyst on weapon 0xD73C must return 0xE45E result=1");
          } else {
            req(findReidentifyResult(replies) == 1,
                "armor catalyst on weapon 0xDAFF must return 0x3234 result=1");
          }
          req(stackCount(db, 5107L) == armorBefore, "armor catalyst must roll back on reject");
          req(stackCount(db, 5103L) == lockBefore, "lock stone must roll back on reject");
          req(stackCount(db, 5104L) == protectBefore, "protector must roll back on reject");
          req(originalStats.equals(queryStats(db, 5101L)),
              "equipment stats must remain unchanged on catalyst part mismatch");
          req(pendingCount(db, 101L, 5101L) == 0, "no pending row on catalyst part mismatch");
        }
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [2/7]: Armor catalyst rejected on weapon across 0xD73C and 0xDAFF");
  }

  private static void verifyEvaluationItemFailClosedAndRollback(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        resetWeaponStats(db);
        String originalStats = queryStats(db, 5101L);
        long catBefore = stackCount(db, 5102L);
        long lockBefore = stackCount(db, 5103L);
        long protectBefore = stackCount(db, 5104L);
        long evalBefore = stackCount(db, 5105L);

        // 1. Owned evaluation scroll must still be rejected fail-closed with full rollback.
        var evalReplies =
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
        req(findReidentifyResult(evalReplies) == 1,
            "evaluation scroll must fail-closed with 0x3234 result=1");
        req(stackCount(db, 5102L) == catBefore, "catalyst must roll back on evaluation reject");
        req(stackCount(db, 5103L) == lockBefore, "lock stone must roll back on evaluation reject");
        req(stackCount(db, 5104L) == protectBefore, "protector must roll back on evaluation reject");
        req(stackCount(db, 5105L) == evalBefore, "evaluation scroll must not be consumed");
        req(pendingCount(db, 101L, 5101L) == 0, "no pending row on evaluation reject");
        req(originalStats.equals(queryStats(db, 5101L)), "stats unchanged on evaluation reject");

        // 2. Missing protector must roll back catalyst and lock stone atomically.
        var badProtectReplies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01",
                        "NonExistent_Protect",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(badProtectReplies) == 1,
            "missing protector must return 0x3234 result=1");
        req(stackCount(db, 5102L) == catBefore, "catalyst must roll back on missing protector");
        req(stackCount(db, 5103L) == lockBefore, "lock stone must roll back on missing protector");
        req(pendingCount(db, 101L, 5101L) == 0, "no pending row on missing protector");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [3/7]: Evaluation scroll fail-closed & missing protector atomic rollback");
  }

  private static void verifyNormalPoolVsGoodPool(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        resetWeaponStats(db);
        String originalStats = queryStats(db, 5101L);

        // 1. Normal REIDENTIFY_ALL + protector on 0xD73C rolls OptionDetails (MaxHp), never GoodOptionDetails.
        var stagedNormal =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Reidentify_All_01", "Reidentify_Protect_01", 0L, 0, "", List.of())));
        req(findReidentifyResult(stagedNormal) == -1,
            "normal catalyst + protector 0xD73C must not emit 0x3234");
        var stagedNormalDecoded = findReidentifyAllInOneResult(stagedNormal);
        req(stagedNormalDecoded != null && stagedNormalDecoded.result() == 0,
            "normal catalyst + protector 0xD73C must succeed with 0xE45E result=0");
        req(pendingCount(db, 101L, 5101L) == 1, "protector 0xD73C must stage pending row");
        String normalJson = queryString(
            db, "SELECT candidate_options_json FROM pending_reidentify_options WHERE character_id=101 AND instance_id=5101");
        req(normalJson.contains("\"MaxHp\":50.0") && !normalJson.contains("CriticalDamage"),
            "normal catalyst must only roll OptionDetails pool: " + normalJson);
        dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {0}));
        req(pendingCount(db, 101L, 5101L) == 0, "0x328C cancel must delete pending row");
        req(originalStats.equals(queryStats(db, 5101L)), "cancel must preserve original stats");

        // 2. Normal REIDENTIFY_ALL without protector on 0xD73C applies OptionDetails immediately.
        var immediateNormal =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Reidentify_All_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(immediateNormal) == -1,
            "normal catalyst without protector 0xD73C must not emit 0x3234");
        var immediateNormalDecoded = findReidentifyAllInOneResult(immediateNormal);
        req(immediateNormalDecoded != null && immediateNormalDecoded.result() == 0,
            "normal catalyst without protector 0xD73C must succeed with 0xE45E result=0");
        req(pendingCount(db, 101L, 5101L) == 0, "no pending row without protector");
        String afterNormal = queryStats(db, 5101L);
        req(afterNormal.equals("AttackPower=10.0;MaxHp=50.0;"),
            "normal catalyst must apply OptionDetails immediately, got: " + afterNormal);

        // 3. Good REIDENTIFY_ALL_GOOD without protector on 0xD73C applies GoodOptionDetails immediately.
        var immediateGood =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(immediateGood) == -1,
            "good catalyst without protector 0xD73C must not emit 0x3234");
        var immediateGoodDecoded = findReidentifyAllInOneResult(immediateGood);
        req(immediateGoodDecoded != null && immediateGoodDecoded.result() == 0,
            "good catalyst without protector 0xD73C must succeed with 0xE45E result=0");
        req(pendingCount(db, 101L, 5101L) == 0, "no pending row without protector");
        String afterGood = queryStats(db, 5101L);
        req(afterGood.equals("AttackPower=10.0;CriticalDamage=88.0;"),
            "good catalyst must apply GoodOptionDetails immediately, got: " + afterGood);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/7]: Normal catalyst uses OptionDetails pool; good catalyst uses GoodOptionDetails");
  }

  private static void verifyImmediateApplyWithoutProtector(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        resetWeaponStats(db);

        // 1. Lock stone without protector on 0xDAFF applies immediately, pushes 60812, and cannot be rolled back.
        var lockImmediate =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_All_01",
                        "",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(lockImmediate) == 0,
            "lock without protector 0xDAFF must return 0x3234 result=0");
        long bagPackets = lockImmediate.stream().filter(p -> p.opcode() == 60812).count();
        req(bagPackets >= 3,
            "lock without protector must push consumed items + updated equipment 60812 snapshot, got: "
                + bagPackets);
        req(pendingCount(db, 101L, 5101L) == 0,
            "lock without protector must not create pending_reidentify_options row");
        String afterLock = queryStats(db, 5101L);
        req(afterLock.equals("AttackPower=123.5;MaxHp=50.0;"),
            "locked slot 0 must stay 123.5 and unlocked must apply OptionDetails immediately, got: "
                + afterLock);

        for (int op : List.of(0x9F4C, 0x328C)) {
          var cancelReplies =
              dispatchAndDrain(ctx, session, channel, nativePacket(op, new byte[] {0}));
          req(cancelReplies.stream().anyMatch(p -> p.opcode() == 3695),
              "confirm=false without pending row must emit 3695 reject notice");
          req(afterLock.equals(queryStats(db, 5101L)),
              "confirm=false must not roll back immediately applied stats");
        }

        // 2. Plain 0xD73C without protector applies immediately, emits 0xE45E (not 0x3234), and logs 0xD73C in ledger.
        long txD73cBefore = ledgerTxCount(db, 0xD73C);
        long txDaffBefore = ledgerTxCount(db, 0xDAFF);
        var plainD73c =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(plainD73c) == -1, "plain 0xD73C must NOT emit 0x3234");
        var plainD73cDecoded = findReidentifyAllInOneResult(plainD73c);
        req(plainD73cDecoded != null && plainD73cDecoded.result() == 0,
            "plain 0xD73C must return 0xE45E result=0");
        req(plainD73cDecoded.item().serial() == 5101L,
            "plain 0xD73C 0xE45E must carry weapon serial 5101");
        req(plainD73c.stream().filter(p -> p.opcode() == 60812).count() == 2,
            "plain 0xD73C must push catalyst + equipment 60812 snapshot");
        req(hasBagSlotPacket(plainD73c, 1, 0) && hasBagSlotPacket(plainD73c, 0, 0),
            "plain 0xD73C must push both consumed catalyst (tab=1,slot=0) and target equipment (tab=0,slot=0) 0xED8C");
        req(plainD73c.stream().anyMatch(p -> p.opcode() == 0x2465),
            "plain 0xD73C must push gold 0x2465");
        req(ledgerTxCount(db, 0xD73C) == txD73cBefore + 1,
            "plain 0xD73C must increment economy_ledger_tx for reason_opcode=0xD73C");
        req(ledgerTxCount(db, 0xDAFF) == txDaffBefore,
            "plain 0xD73C must NOT record economy_ledger_tx under 0xDAFF");
        req(pendingCount(db, 101L, 5101L) == 0, "plain 0xD73C must not stage pending row");
        String afterD73c = queryStats(db, 5101L);
        req(afterD73c.equals("AttackPower=10.0;CriticalDamage=88.0;"),
            "plain 0xD73C must apply immediately, got: " + afterD73c);
        var cancelD73c =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {0}));
        req(cancelD73c.stream().anyMatch(p -> p.opcode() == 3695),
            "0x328C confirm=false after plain 0xD73C must emit 3695 reject notice");
        req(afterD73c.equals(queryStats(db, 5101L)),
            "0x328C confirm=false must not roll back plain 0xD73C stats");

        // 3. Lock-stone-only (no protector) 0xD73C applies immediately, pushes target equipment 0xED8C + 0xE45E, and journals both catalyst & lock stone.
        resetWeaponStats(db);
        long catDebitBefore = ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_All_01");
        long lockDebitBefore = ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_Lock_01");
        var lockOnlyD73c =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Reidentify_All_01",
                        "",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(lockOnlyD73c) == -1,
            "lock-only 0xD73C must NOT emit 0x3234");
        var lockOnlyDecoded = findReidentifyAllInOneResult(lockOnlyD73c);
        req(lockOnlyDecoded != null && lockOnlyDecoded.result() == 0,
            "lock-only 0xD73C must return 0xE45E result=0");
        req(lockOnlyDecoded.item().serial() == 5101L,
            "lock-only 0xD73C 0xE45E must carry weapon serial 5101");
        req(lockOnlyD73c.stream().filter(p -> p.opcode() == 60812).count() == 3,
            "lock-only 0xD73C must push catalyst + lock stone + target equipment 60812 snapshot");
        req(hasBagSlotPacket(lockOnlyD73c, 1, 4)
                && hasBagSlotPacket(lockOnlyD73c, 1, 1)
                && hasBagSlotPacket(lockOnlyD73c, 0, 0),
            "lock-only 0xD73C must push consumed catalyst (1,4), lock stone (1,1), and target equipment (0,0) 0xED8C");
        req(lockOnlyD73c.stream().anyMatch(p -> p.opcode() == 0x2465),
            "lock-only 0xD73C must push gold 0x2465");
        req(pendingCount(db, 101L, 5101L) == 0,
            "lock-only 0xD73C must not leave pending_reidentify_options row");
        String afterLockD73c = queryStats(db, 5101L);
        req(afterLockD73c.equals("AttackPower=123.5;MaxHp=50.0;"),
            "lock-only 0xD73C must immediately update unlocked stat while preserving locked AttackPower, got: "
                + afterLockD73c);
        req(ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_All_01") == catDebitBefore + 1,
            "lock-only 0xD73C must record catalyst debit in economy_double_entry_journal under 0xD73C");
        req(ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_Lock_01") == lockDebitBefore + 1,
            "lock-only 0xD73C must record lock stone debit in economy_double_entry_journal under 0xD73C");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [5/7]: No-protector 0xDAFF (with lock) and 0xD73C apply immediately without rollback");
  }

  private static void verifyProtectorStagedCancelAndRelogConfirm(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        resetWeaponStats(db);
        String originalStats = queryStats(db, 5101L);
        long catBefore = stackCount(db, 5102L);
        long lockBefore = stackCount(db, 5103L);
        long protectBefore = stackCount(db, 5104L);

        // 1. Lock slot 0 + protector on 0xDAFF stages pending without modifying active stats.
        long daffCatDebitBefore = ledgerDebitCount(db, 0xDAFF, "ITEM:Reidentify_AllGood_01");
        long daffLockDebitBefore = ledgerDebitCount(db, 0xDAFF, "ITEM:Reidentify_Lock_01");
        long daffProtDebitBefore = ledgerDebitCount(db, 0xDAFF, "ITEM:Reidentify_Protect_01");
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
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stagedReplies) == 0, "modifier 0xDAFF must return 0x3234 result=0");
        req(!hasBagSlotPacket(stagedReplies, 0, 0),
            "protected staged 0xDAFF must NOT prematurely push target equipment 0xED8C");
        req(ledgerDebitCount(db, 0xDAFF, "ITEM:Reidentify_AllGood_01") == daffCatDebitBefore + 1,
            "protected 0xDAFF must journal catalyst debit under 0xDAFF");
        req(ledgerDebitCount(db, 0xDAFF, "ITEM:Reidentify_Lock_01") == daffLockDebitBefore + 1,
            "protected 0xDAFF must journal lock stone debit under 0xDAFF");
        req(ledgerDebitCount(db, 0xDAFF, "ITEM:Reidentify_Protect_01") == daffProtDebitBefore + 1,
            "protected 0xDAFF must journal protector debit under 0xDAFF");
        req(stackCount(db, 5102L) == catBefore - 1, "catalyst decremented by 1");
        req(stackCount(db, 5103L) == lockBefore - 1, "lock stone decremented by 1");
        req(stackCount(db, 5104L) == protectBefore - 1, "protector decremented by 1");
        req(pendingCount(db, 101L, 5101L) == 1, "pending_reidentify_options row persisted");
        req(originalStats.equals(queryStats(db, 5101L)),
            "equipment_instance_status must remain unchanged before confirm");
        String candidateJson = queryString(
            db, "SELECT candidate_options_json FROM pending_reidentify_options WHERE character_id=101 AND instance_id=5101");
        req(candidateJson.contains("\"AttackPower\":123.5"),
            "locked slot 0 AttackPower must keep exact original value 123.5: " + candidateJson);
        req(candidateJson.contains("\"CriticalDamage\":88.0"),
            "unlocked slot must roll from GoodOptionDetails (CriticalDamage=88.0): " + candidateJson);

        // 2. Cancel via 0x9F4C (confirm=false) preserves original stats and deletes pending row.
        var cancelReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(cancelReplies.stream().anyMatch(p -> p.opcode() == 60812),
            "0x9F4C cancel must sync bag equipment snapshot (0xED8C)");
        req(pendingCount(db, 101L, 5101L) == 0, "0x9F4C cancel must delete pending row");
        req(originalStats.equals(queryStats(db, 5101L)),
            "0x9F4C cancel must preserve original equipment_instance_status");

        // 3. Stage twice with protector (second overwrites pending without polluting active stats), then relog!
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
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(second) == 0, "repeated protected 0xDAFF while pending must overwrite cleanly");
        req(pendingCount(db, 101L, 5101L) == 1, "still exactly 1 pending row after overwrite");
        req(originalStats.equals(queryStats(db, 5101L)),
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
    System.out.println("PASS [6/7]: Protector-gated 0xDAFF staging, 0x9F4C cancel, overwrite & relog confirm=true");
  }

  private static void verifyAllInOneWithProtectorAnd328C(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        resetWeaponStats(db);
        String originalStats = queryStats(db, 5101L);
        long d73cCatDebitBefore = ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_AllGood_01");
        long d73cProtDebitBefore = ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_Protect_01");
        var replies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Reidentify_AllGood_01", "Reidentify_Protect_01", 0L, 0, "", List.of())));
        req(findReidentifyResult(replies) == -1, "0xD73C success must NOT emit 0x3234");
        req(!hasBagSlotPacket(replies, 0, 0),
            "protected staged 0xD73C must NOT prematurely push target equipment 0xED8C");
        req(ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_AllGood_01") == d73cCatDebitBefore + 1,
            "protected 0xD73C must journal catalyst debit under 0xD73C");
        req(ledgerDebitCount(db, 0xD73C, "ITEM:Reidentify_Protect_01") == d73cProtDebitBefore + 1,
            "protected 0xD73C must journal protector debit under 0xD73C");
        var okDecoded = findReidentifyAllInOneResult(replies);
        req(okDecoded != null && okDecoded.result() == 0,
            "0xD73C ReidentifyAllInOne with protector must succeed with 0xE45E result=0");
        req(okDecoded.item().serial() == 5101L,
            "0xD73C 0xE45E RequestedItem must carry reidentified weapon serial 5101");
        req(pendingCount(db, 101L, 5101L) == 1, "protected 0xD73C must stage pending row");
        req(originalStats.equals(queryStats(db, 5101L)),
            "protected 0xD73C must not mutate active stats before confirm");
        var confirmReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {1}));
        req(confirmReplies.stream().anyMatch(p -> p.opcode() == 60812),
            "0x328C confirm=true must push equipment snapshot");
        req(pendingCount(db, 101L, 5101L) == 0, "0x328C confirm=true must clear pending row");
        String afterConfirm = queryStats(db, 5101L);
        req(afterConfirm.equals("AttackPower=10.0;CriticalDamage=88.0;"),
            "0x328C confirm=true must apply GoodOptionDetails stats, got: " + afterConfirm);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [7/7]: Protected 0xD73C ReidentifyAllInOne + 0x328C confirm compatibility");
  }

  private static void resetWeaponStats(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute("DELETE FROM equipment_instance_status WHERE instance_id=5101");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify')");
      if (org.jfzr.economy.TradeModels.tableExists(conn, "pending_reidentify_options")) {
        st.execute("DELETE FROM pending_reidentify_options WHERE character_id=101 AND instance_id=5101");
      }
    }
  }

  private static void verifyCaseAReassignInvalidatesPending(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      resetWeapon5101(db, 123.5, 45.0);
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
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged) == 0, "Case A: stage 0xDAFF must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "Case A: pending bookmark must exist before 0xCA0C");

        var svc = new RepairAndOptionService(db, resDir);
        svc.reassignNative(101L, 5101L, 5106L, 42L);
        String afterReassign = queryStats(db, 5101L);
        req(afterReassign.equals("AttackPower=7.0;Defense=12.0;"),
            "Case A: 0xCA0C must write normal pool stats, got: " + afterReassign);
        req(pendingCount(db, 101L, 5101L) == 0,
            "Case A: 0xCA0C must atomically clear pending_reidentify_options in same txn");
        req(svc.confirmPendingReidentify(101L, null, true) == null,
            "Case A: confirm=true after 0xCA0C must return null");
        req(queryStats(db, 5101L).equals(afterReassign),
            "Case A: stats must not roll back to old bookmark");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [5/10]: Case A 0xCA0C atomically invalidates pending bookmark");
  }

  private static void verifyCaseBUnmodifiedDaffAtomicClear(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      resetWeapon5101(db, 123.5, 45.0);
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
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged) == 0, "Case B: stage 0xDAFF must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "Case B: pending row must exist");

        var svc = new RepairAndOptionService(db, resDir);
        svc.reidentifyBag(101L, 0, 0, "Reidentify_Normal_01", 99L);
        req(pendingCount(db, 101L, 5101L) == 0,
            "Case B: unmodified reidentifyBag must clear pending in single txn without clearPendingIfExists");
        req(svc.confirmPendingReidentify(101L, null, true) == null,
            "Case B: confirm=true after unmodified 0xDAFF must return null");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [6/10]: Case B unmodified 0xDAFF clears pending in same transaction");
  }

  private static void verifyCaseCOrphanHeadSelfHeal(Path dbPath) throws Exception {
    verifyOrphanHeadBranch(dbPath, true);
    verifyOrphanHeadBranch(dbPath, false);
    System.out.println("PASS [7/10]: Case C orphan head self-heals on confirm=true/false without overwriting gear A");
  }

  private static void verifyOrphanHeadBranch(Path dbPath, boolean confirmFlag) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      resetWeapon5101(db, 123.5, 45.0);
      insertWeapon5201(db, 200.0, 30.0);
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var stageA =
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
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageA) == 0, "Case C: stage gear A must succeed");
        Thread.sleep(5L);
        var stageB =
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
                        1,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageB) == 0, "Case C: stage gear B must succeed");
        req(pendingCount(db, 101L, 5101L) == 1 && pendingCount(db, 101L, 5201L) == 1,
            "Case C: both gear A and gear B must have pending rows");

        // 模拟边界外离包（如丢弃/存仓/寄售）：直接从 character_inventory 删除装备 B
        execSql(db, "DELETE FROM character_inventory WHERE id=5201 AND character_id=101");

        byte flagByte = confirmFlag ? (byte) 1 : (byte) 0;
        var healReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {flagByte}));
        req(healReplies.stream().anyMatch(p -> p.opcode() == 3695),
            "Case C (confirm=" + confirmFlag + "): must send 3695 stale notice");
        req(healReplies.stream().noneMatch(p -> p.opcode() == 60812),
            "Case C (confirm=" + confirmFlag + "): must not push 60812 when clearing orphan head");
        req(pendingCount(db, 101L, 5201L) == 0,
            "Case C (confirm=" + confirmFlag + "): orphan 5201 must be deleted and committed");
        req(pendingCount(db, 101L, 5101L) == 1,
            "Case C (confirm=" + confirmFlag + "): gear A pending row must stay intact");
        req(queryStats(db, 5101L).equals("AttackPower=123.5;CriticalRating=45.0;"),
            "Case C (confirm=" + confirmFlag + "): gear A stats must not be silently overwritten");

        // 第二次 confirm=true 应正常应用装备 A 的候选词条并清零队列
        var applyA =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(applyA.stream().anyMatch(p -> p.opcode() == 60812),
            "Case C: second 0x9F4C confirm=true must apply gear A and push 60812");
        req(pendingCount(db, 101L, 5101L) == 0, "Case C: gear A pending row must be cleared");
        req(queryStats(db, 5101L).equals("AttackPower=123.5;CriticalDamage=88.0;"),
            "Case C: gear A candidate options must be applied, got: " + queryStats(db, 5101L));
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyCaseDBaselineDriftRejected(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      resetWeapon5101(db, 123.5, 45.0);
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
                        "Reidentify_Protect_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged) == 0, "Case D: stage 0xDAFF must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "Case D: pending row must exist");

        // 模拟暂存后原词条被外部途径修改
        execSql(
            db,
            "UPDATE equipment_instance_status SET value=999.0 "
                + "WHERE instance_id=5101 AND status_key='AttackPower' AND source='p3:SDB-identify'");

        var replies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {1}));
        req(replies.stream().anyMatch(p -> p.opcode() == 3695),
            "Case D: baseline drift must send 3695 notice");
        req(replies.stream().noneMatch(p -> p.opcode() == 60812),
            "Case D: baseline drift must not push 60812");
        req(pendingCount(db, 101L, 5101L) == 0,
            "Case D: drifted pending row must be deleted and committed");
        req(queryStats(db, 5101L).equals("AttackPower=999.0;CriticalRating=45.0;"),
            "Case D: active stats must remain 999.0 and not be overwritten by stale candidate");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [8/10]: Case D baseline drift rejects overwrite and clears stale pending");
  }

  private static void verifyCaseEDisassembleAndCraftCleanup(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openDb(dbPath);
        GameContext ctx = newContext(db)) {
      insertWeapon5201(db, 200.0, 30.0);
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var stageDis =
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
                        1,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageDis) == 0, "Case E: stage gear for disassemble must succeed");
        req(pendingCount(db, 101L, 5201L) == 1, "Case E: pending row must exist before disassemble");

        var disassemble = new DisassembleService(db, new SalvageFormulas(resDir), new Random(1L));
        disassemble.execute(101L, List.of(new DisassembleService.Slot(0, 1)));
        req(pendingCount(db, 101L, 5201L) == 0,
            "Case E: DisassembleService.execute must delete pending_reidentify_options");

        // 合成消耗装备清理验证
        insertWeapon5201(db, 210.0, 35.0);
        var stageCraft =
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
                        1,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stageCraft) == 0, "Case E: stage gear for craft must succeed");
        req(pendingCount(db, 101L, 5201L) == 1, "Case E: pending row must exist before craft");

        var crafting = new CraftingService(db, resDir);
        crafting.craft(101L, "Test_Craft_Npc", 1, 1, 0.0);
        req(pendingCount(db, 101L, 5201L) == 0,
            "Case E: CraftingService.craft consuming gear must delete pending_reidentify_options");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [9/10]: Case E DisassembleService and CraftingService clean pending rows");
  }

  private static void verifyCaseFLegacySchemaUpgrade(Path legacyDbPath, Path resDir)
      throws Exception {
    try (Database db = openDb(legacyDbPath)) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedDb(db);
      // 模拟不含 baseline_options_json 列的旧结构表与历史暂存行
      execSql(
          db,
          "CREATE TABLE pending_reidentify_options("
              + "character_id INTEGER NOT NULL,"
              + "instance_id INTEGER NOT NULL,"
              + "candidate_options_json TEXT NOT NULL,"
              + "locked_indices_json TEXT NOT NULL,"
              + "protector_item_id TEXT NOT NULL DEFAULT '',"
              + "evaluation_item_id TEXT NOT NULL DEFAULT '',"
              + "catalyst_item_id TEXT NOT NULL DEFAULT '',"
              + "created_at_ms INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id, instance_id))");
      execSql(
          db,
          "INSERT INTO pending_reidentify_options VALUES("
              + "101, 5101, '{\"AttackPower\":123.5,\"CriticalDamage\":88.0}', '[0]', "
              + "'Reidentify_Protect_01', '', 'Reidentify_AllGood_01', 1000)");

      var svc = new RepairAndOptionService(db, resDir);
      var confirmed = svc.confirmPendingReidentify(101L, null, true);
      req(confirmed != null
              && confirmed.status() == RepairAndOptionService.PendingConfirmStatus.APPLIED,
          "Case F: legacy row without baseline_options_json must confirm cleanly");
      try (Connection conn = db.open()) {
        req(org.jfzr.economy.TradeModels.columnExists(
                conn, "pending_reidentify_options", "baseline_options_json"),
            "Case F: baseline_options_json column must be auto-added");
      }
      req(queryStats(db, 5101L).equals("AttackPower=123.5;CriticalDamage=88.0;"),
          "Case F: legacy row candidate options must be applied");

      // 升级后的表再次 savePending 应写入非空 baseline_options_json
      svc.reidentifyWithModifiers(
          101L,
          0,
          0,
          "Reidentify_AllGood_01",
          new RepairAndOptionService.ReidentifyModifiers("Reidentify_Protect_01", "", Map.of(0, "AttackPower")),
          77L);
      String baselineJson =
          queryString(
              db,
              "SELECT baseline_options_json FROM pending_reidentify_options "
                  + "WHERE character_id=101 AND instance_id=5101");
      req(baselineJson.contains("\"AttackPower\":123.5")
              && baselineJson.contains("\"CriticalDamage\":88.0"),
          "Case F: newly staged row must persist baseline_options_json, got: " + baselineJson);
      var cancelled = svc.confirmPendingReidentify(101L, null, false);
      req(cancelled != null
              && cancelled.status() == RepairAndOptionService.PendingConfirmStatus.CANCELLED,
          "Case F: upgraded row cancel must return CANCELLED");
    }
    System.out.println("PASS [10/10]: Case F legacy pending_reidentify_options schema auto-upgrades cleanly");
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void resetWeapon5101(Database db, double atk, double crit) throws Exception {
    execSql(db, "DELETE FROM pending_reidentify_options");
    execSql(
        db,
        "DELETE FROM equipment_instance_status WHERE instance_id=5101 AND source='p3:SDB-identify'");
    execSql(
        db,
        "INSERT INTO equipment_instance_status VALUES"
            + "(5101,'STATUS','AttackPower'," + atk + ",'p3:SDB-identify'),"
            + "(5101,'STATUS','CriticalRating'," + crit + ",'p3:SDB-identify')");
    execSql(db, "UPDATE character_inventory SET stack_count=20 WHERE id IN (5102,5103,5104,5105,5106)");
  }

  private static void insertWeapon5201(Database db, double atk, double crit) throws Exception {
    execSql(db, "DELETE FROM character_inventory WHERE id=5201");
    execSql(db, "DELETE FROM equipment_instance_status WHERE instance_id=5201");
    execSql(db, "DELETE FROM pending_reidentify_options WHERE instance_id=5201");
    execSql(
        db,
        "INSERT INTO character_inventory("
            + "id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,"
            + "stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
            + "(5201,101,1,95201,107,'Weapon_CraftMat_01',0,1,1,0,0,'RARE',100.0,'p3:SDB-identify')");
    execSql(
        db,
        "INSERT INTO equipment_instance_status VALUES"
            + "(5201,'STATUS','AttackPower'," + atk + ",'p3:SDB-identify'),"
            + "(5201,'STATUS','CriticalRating'," + crit + ",'p3:SDB-identify')");
    execSql(db, "UPDATE character_inventory SET stack_count=20 WHERE id IN (5102,5103,5104,5105,5106)");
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

  private static P12ConditionalS2cCodec.ItemResultData findReidentifyAllInOneResult(
      List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE) {
        return P12ConditionalS2cCodec.decodeItemResult(
            P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE, p.body());
      }
    }
    return null;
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

  private static long ledgerTxCount(Database db, int opcode) throws Exception {
    try (Connection conn = db.open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(conn, "economy_ledger_tx")) {
        return 0L;
      }
    }
    return queryLong(
        db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + opcode);
  }

  private static long ledgerDebitCount(Database db, int opcode, String assetType) throws Exception {
    try (Connection conn = db.open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(conn, "economy_double_entry_journal")) {
        return 0L;
      }
      try (var ps =
          conn.prepareStatement(
              "SELECT count(*) FROM economy_double_entry_journal "
                  + "WHERE reason_opcode=? AND asset_type=? AND side=-1")) {
        ps.setInt(1, opcode);
        ps.setString(2, assetType);
        try (var rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }
  }

  private static boolean hasBagSlotPacket(List<Packet> packets, int tab, int slot) {
    for (Packet p : packets) {
      if (p.opcode() == 60812) {
        var values = ActorInventoryNativeCodec.decode(60812, p.body()).values();
        Object tabVal = values.get("TabIndex");
        Object slotVal = values.get("SlotIndex");
        if (tabVal instanceof Number t
            && slotVal instanceof Number s
            && t.intValue() == tab
            && s.intValue() == slot) {
          return true;
        }
      }
    }
    return false;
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
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, scope TEXT, tab_value INTEGER)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES"
              + "('EQUIPMENT_TAB','ROLE',0),('CONSUME_TAB','ROLE',1),('MATERIAL_TAB','ROLE',2)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      st.execute("DELETE FROM ItemDisassemblyInfo");
      st.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'Mat','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DisassemblyOutput("
              + "row_id INTEGER PRIMARY KEY, _parent_row_id TEXT, _parent_table TEXT, "
              + "_ordinal TEXT, ItemId TEXT, QuantityRange TEXT)");
      st.execute("DELETE FROM DisassemblyOutput");
      st.execute("INSERT INTO DisassemblyOutput VALUES(1,'1','ItemDisassemblyInfo','0','Mat_Crafted_01','(1,1)')");
      st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
      st.execute("DELETE FROM FixedNpcInfo");
      st.execute("INSERT INTO FixedNpcInfo VALUES('Test_Craft_Npc','ShopInfo',1)");
      st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INTEGER)");
      st.execute("DELETE FROM ShopInfo");
      st.execute("INSERT INTO ShopInfo VALUES(1,'Test_Craft_Shop',1)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_Reid_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'','','true'),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(103,'Reidentify_Lock_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(104,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(105,'Reidentify_Eval_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_EVALUATION','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(106,'Reidentify_All_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(107,'Reidentify_Armor_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ARMOR','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(5101,101,0,95101,101,'Weapon_Reid_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5102,101,0,95102,102,'Reidentify_AllGood_01',1,0,10,0,0,'RARE',0,''),"
              + "(5103,101,1,95103,103,'Reidentify_Lock_01',1,1,10,0,0,'RARE',0,''),"
              + "(5104,101,2,95104,104,'Reidentify_Protect_01',1,2,10,0,0,'RARE',0,''),"
              + "(5105,101,3,95105,105,'Reidentify_Eval_01',1,3,3,0,0,'RARE',0,''),"
              + "(5106,101,4,95106,106,'Reidentify_All_01',1,4,10,0,0,'RARE',0,''),"
              + "(5107,101,5,95107,107,'Reidentify_Armor_01',1,5,5,0,0,'RARE',0,'')");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify'),"
              + "(5110,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5111,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5112,'STATUS','AttackPower',123.5,'p3:SDB-identify')");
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
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(
        dbDir.resolve("ShopInfoList.xml"),
        "<root><item><item value=\"/Database/TestCraftShop.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("TestCraftShop.xml"),
        "<root><item><item><Id value=\"Test_Craft_Shop\"/><CraftItems><item>"
            + "<key value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Mat_Crafted_01\"/><OutputItemStackCount value=\"1\"/>"
            + "<Order value=\"1\"/><RequiredGold value=\"0\"/>"
            + "<RequiredLevelRange value=\"(1, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 999999)\"/>"
            + "<RequiredItems><item><key value=\"Weapon_CraftMat_01\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"MaxHp\"/>"
            + "<ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses>"
            + "</item></OptionDetails><GoodOptionDetails><item>"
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
