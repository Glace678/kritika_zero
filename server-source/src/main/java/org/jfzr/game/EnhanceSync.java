// 【模块职责】衔接原生强化请求、服务回执和装备背包通知。
// 【上游入口与下游输出】GameHandler 路由请求，EnhanceService 处理强化，0x18AE 发布强化结果。
// 【线程模型与不变量】按当前角色及装备目标处理；装备通知从结算后行读取，不据提示重算。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对普通、保护和降级三种已提交结果；提示不能与背包读回矛盾。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceItemCatalog;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.redteam.guards.L081_PostCommitSyncGuard;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EnhanceSync {
  private static final Logger log = LoggerFactory.getLogger(EnhanceSync.class);
  private static final int MAX_RUNE_ENTRIES = 8;
  private static final int EQUIPMENT_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final String MSG_REJECT = "强化条件不满足，请检查装备、金币、强化石或符文。";
  private static final String MSG_CAS_CONFLICT = "装备或强化材料状态已变动，请稍后重试。";
  private static final String MSG_DB_ERROR = "强化服务暂时异常，请稍后重试。";

  public record ConsumedRune(long inventoryId, int tab, int slot, String itemId, int usedCount, int remaining) {}

  public record RuneEnhanceResult(
      EnhanceService.Attempt attempt,
      int previousLevel,
      int chanceBps,
      int bonusBps,
      boolean protectedApplied,
      boolean downgraded,
      List<ConsumedRune> consumedRunes) {}

  private record ParsedRequest(
      int tab,
      int slot,
      int materialTab,
      int stone,
      String material,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag,
      boolean worn) {}

  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    if (packet.opcode() != 0xE61E) {
      return false;
    }
    if (!clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.combatPlayerHp() == 0) {
      return true;
    }
    ParsedRequest req = parseRequest(packet.body());
    if (req == null) {
      return true;
    }
    executeRequest(ctx, clientSession, req);
    return true;
  }

  private static ParsedRequest parseRequest(byte[] body) {
    if (body.length < 34 || body.length > 512) {
      return null;
    }
    try {
      var reader = new PacketReader(body);
      int tab = (int) reader.u32();
      int slot = (int) reader.u32();
      Map<Integer, Integer> runes = readRuneIndexes(reader);
      if (runes == null) {
        return null;
      }
      int stone = (int) reader.u32();
      int materialTab = (int) reader.u32();
      int targetScope = (int) reader.u32();
      int protectByte = reader.u8();
      if (protectByte > 1
          || materialTab < -1
          || materialTab >= InventoryTabIndex.TAB_COUNT
          || targetScope < -1
          || targetScope > 1) {
        return null;
      }
      String material = QuestCodec.readString(reader);
      int tail = reader.u8();
      if (tail > 1 || (reader.remaining() != 0 && reader.remaining() != 3)) {
        return null;
      }
      boolean worn = targetScope == 1 || tail == 1;
      return new ParsedRequest(tab, slot, materialTab, stone, material, runes, protectByte == 1, worn);
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return null;
    }
  }

  private static Map<Integer, Integer> readRuneIndexes(PacketReader reader) {
    int runeTag = reader.u16();
    int runeKind = reader.u16();
    // JFZR.exe (0x0143c590) uses std::map<uint32,int32> (52878); accept 14652 for legacy fixtures.
    if (runeTag != OpcodeHash.hash16("RuneIndexes") || (runeKind != 52878 && runeKind != 14652)) {
      return null;
    }
    long count = reader.u32();
    if (count < 0 || count > MAX_RUNE_ENTRIES) {
      return null;
    }
    Map<Integer, Integer> runes = new LinkedHashMap<>();
    int totalQty = 0;
    for (int i = 0; i < count; i++) {
      int runeSlot = (int) reader.u32();
      int qty = runeKind == 52878 ? (int) reader.u32() : 1;
      if (runeSlot < 0
          || qty < 1
          || qty > RuneEnhancement.MAX_BONUS_RUNES_PER_ATTEMPT
          || runes.containsKey(runeSlot)) {
        return null;
      }
      totalQty += qty;
      if (totalQty > RuneEnhancement.MAX_TOTAL_RUNES_PER_ATTEMPT) {
        return null;
      }
      runes.put(runeSlot, qty);
    }
    return Map.copyOf(runes);
  }

  private static void executeRequest(GameContext ctx, Session clientSession, ParsedRequest req) {
    int owner = clientSession.characterId();
    EnhanceService.Attempt attempt;
    List<ConsumedRune> consumedRunes = List.of();
    boolean downgraded;
    try {
      var grades = QuestGradeOrder.forContext(ctx);
      if (req.runeIndexes().isEmpty() && !req.protectFlag()) {
        var service = new EnhanceService(ctx.database(), ThreadLocalRandom.current(), grades);
        attempt = req.worn()
            ? service.applyWorn(owner, req.tab(), req.slot(), req.materialTab(), req.stone(), req.material())
            : service.apply(owner, req.tab(), req.slot(), req.materialTab(), req.stone(), req.material());
        downgraded = attempt.downgraded();
      } else {
        RuneEnhanceResult res = applyWithRunes(
            ctx.database(), owner, req.tab(), req.slot(), req.worn(), req.materialTab(),
            req.stone(), req.material(), req.runeIndexes(), req.protectFlag(),
            ThreadLocalRandom.current(), grades);
        attempt = res.attempt();
        consumedRunes = res.consumedRunes();
        downgraded = res.downgraded();
      }
    } catch (IllegalArgumentException ex) {
      // Send safe FAILED (1) 0x18AE frame without mutating gear/slots so the client unlocks its enhance UI.
      sendRejectedUnlock(ctx, clientSession, MSG_REJECT);
      return;
    } catch (IllegalStateException ex) {
      if (hasSqlCause(ex)) {
        log.error("[Enhance] local enhancement transaction database error char={}", owner, ex);
        sendRejectedUnlock(ctx, clientSession, MSG_DB_ERROR);
        throw ex;
      }
      log.warn(
          "[Enhance] concurrent CAS conflict char={} worn={} tab={} slot={}: {}",
          owner, req.worn(), req.tab(), req.slot(), ex.getMessage());
      sendRejectedUnlock(ctx, clientSession, MSG_CAS_CONFLICT);
      return;
    } catch (SQLException sqlFailure) {
      log.error("[Enhance] local enhancement transaction database error char={}", owner, sqlFailure);
      sendRejectedUnlock(ctx, clientSession, MSG_DB_ERROR);
      throw new IllegalStateException("Local enhancement transaction failed", sqlFailure);
    }
    publishCommittedAttempt(ctx, clientSession, owner, attempt, consumedRunes, downgraded);
  }

  private static void sendRejectedUnlock(GameContext ctx, Session clientSession, String message) {
    ctx.sendPacket(clientSession, buildEnhanceResultPacket(1, 0, 0));
    ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(message)));
  }

  private static boolean hasSqlCause(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof SQLException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static void publishCommittedAttempt(
      GameContext ctx,
      Session clientSession,
      int owner,
      EnhanceService.Attempt attempt,
      List<ConsumedRune> consumedRunes,
      boolean downgraded) {
    var inv = new FeatureDb(ctx.database()).inventory(owner);
    L081_PostCommitSyncGuard.runSafePostCommitPublish(
        "enhance.publishTarget",
        () -> L081_PostCommitSyncGuard.publishEnhanceTargetSafely(ctx, clientSession, attempt, inv),
        () -> {
          publishConsumedRunes(ctx, clientSession, consumedRunes, inv);
          publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);
          publishQuestChangesSafely(ctx, clientSession, owner, attempt.changedQuests());
        });
  }

  private static void publishQuestChangesSafely(
      GameContext ctx,
      Session clientSession,
      int owner,
      java.util.Set<String> changedQuests) {
    try {
      new QuestSync(ctx).publishCommittedQuestChanges(clientSession, owner, changedQuests);
    } catch (RuntimeException ex) {
      log.warn("[L081] enhance quest sync degraded after commit char={}: {}", owner, ex.toString());
    }
  }

  private static void publishConsumedRunes(
      GameContext ctx, Session clientSession, List<ConsumedRune> runes, List<FeatureDb.InvRow> inv) {
    for (ConsumedRune rune : runes) {
      publishBagSlot(ctx, clientSession, inv, rune.tab(), rune.slot());
    }
  }

  private static void publishBagSlot(
      GameContext ctx, Session session, List<FeatureDb.InvRow> inventory, int tab, int slot) {
    var stack = inventory.stream()
        .filter(row -> row.tab() == tab && row.slot() == slot && !row.equipped())
        .findFirst()
        .orElse(null);
    byte[] payload = stack == null
        ? BackpackSender.buildEmpty(tab, slot)
        : BackpackSender.buildDefinition(stack, stack.count());
    ctx.sendPacket(session, new Packet(60812, payload));
  }

  private static void publishMaterialAndResult(
      GameContext ctx, Session clientSession, EnhanceService.Attempt attempt,
      List<FeatureDb.InvRow> inv, boolean downgraded) {
    publishBagSlot(ctx, clientSession, inv, attempt.materialTab(), attempt.materialSlot());
    GoldSender.send(ctx, clientSession, attempt.gold());
    // Dated client enum registration: SUCCESS=0, FAILED=1, DESTROYED=2. Never send DESTROYED.
    ctx.sendPacket(
        clientSession,
        buildEnhanceResultPacket(attempt.improved() ? 0 : 1, attempt.losses(), attempt.level()));
    if (!attempt.improved()) {
      ctx.sendPacket(
          clientSession,
          new Packet(3695, RoleListBuilder.wstr(failureNotice(attempt, downgraded))));
    }
  }

  private static Packet buildEnhanceResultPacket(int resultCode, int losses, int level) {
    var packetWriter =
        new PacketWriter()
            .u32(resultCode)
            .fieldTag("RewardItems")
            .u16(14652)
            .u32(0)
            .fieldTag("BlockExpiration")
            .u16(30425)
            .u64(0)
            .u32(losses)
            .u32(level);
    return new Packet(0x18AE, packetWriter.toByteArray());
  }

  private static String percent(int basisPoints) {
    return String.format(java.util.Locale.ROOT, "%d.%02d%%", basisPoints / 100, basisPoints % 100);
  }

  /** 保留原有结果包字节布局；只有使用统一账本的未升级回执才有下一次的精确预报。 */
  public static String failureNotice(EnhanceService.Attempt attempt) {
    return failureNotice(attempt, false);
  }

  // Use the committed rune result; a normal miss does not by itself imply a downgrade.
  public static String failureNotice(EnhanceService.Attempt attempt, boolean downgraded) {
    if (attempt.improved()) {
      throw new IllegalArgumentException("No miss notice for a success");
    }
    String outcome = downgraded ? "装备保留，强化等级降至 +" + attempt.level() : "装备和原等级保留";
    String prefix = "强化未升级，" + outcome + "。祝福次数：" + attempt.losses();
    var pity = attempt.forecast();
    if (pity == null) {
      return prefix;
    }
    if (pity.guaranteed()) {
      return prefix + "。匠神充能：" + percent(pity.chargeBps()) + "，下一次必定成功。";
    }
    return prefix + "。匠神充能：" + percent(pity.chargeBps()) + "，下次成功率：" + percent(pity.chanceBps()) + "。";
  }

  // Only the caller owning the authenticated session can publish this committed mutation.
  public static void publishTarget(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      java.util.List<FeatureDb.InvRow> bag) {
    if (attempt.wornSlot() == null) {
      var row =
          bag.stream()
              .filter(invRow -> invRow.id() == attempt.item() && !invRow.equipped())
              .findFirst()
              .orElseThrow();
      ctx.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildDefinition(row, row.count())));
      return;
    }
    var snap = ctx.equipment().snapshot(clientSession.characterId());
    var entry = snap.item(attempt.wornSlot());
    if (entry == null || entry.inventoryId() != attempt.item()) {
      throw new IllegalStateException("Equipped item changed before publication");
    }

    var role = ctx.characters().findById(clientSession.characterId());
    if (role == null) {
      throw new IllegalStateException("Unknown equipment owner");
    }

    clientSession.equipmentSnapshot(snap);
    // The ordinary SetEquipmentSlots publication also recalculates player status and town combat
    // power.
    ctx.sendPacket(
        clientSession,
        EquipmentSync.delta(
            snap, role.name(), clientSession.playerSerial(), attempt.wornSlot(), true));
    clientSession.equipmentPublishedRevision(snap.revision());
  }

  public static RuneEnhanceResult applyWithRunes(
      Database db,
      long characterId,
      int tab,
      int slot,
      int stoneSlot,
      String stoneId,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag,
      RandomGenerator rng,
      List<String> questGrades)
      throws SQLException {
    return applyWithRunes(
        db, characterId, tab, slot, false, -1, stoneSlot, stoneId,
        runeIndexes, protectFlag, rng, questGrades);
  }

  public static RuneEnhanceResult applyWithRunes(
      Database db,
      long characterId,
      int tab,
      int slot,
      boolean worn,
      int materialTab,
      int stoneSlot,
      String stoneId,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag,
      RandomGenerator rng,
      List<String> questGrades)
      throws SQLException {
    if (db == null
        || characterId <= 0
        || tab < 0
        || (!worn && tab != EQUIPMENT_TAB)
        || slot < 0
        || stoneSlot < 0
        || stoneId == null
        || stoneId.isBlank()) {
      throw new IllegalArgumentException("Invalid rune enhance parameters");
    }
    try (Connection conn = db.open();
        var tx = new WriteTxn(conn)) {
      var result = RuneEnhancement.apply(
          conn, db.solo().enabled(), characterId, tab, slot, worn, materialTab,
          stoneSlot, stoneId, runeIndexes, protectFlag, rng, questGrades);
      tx.commit();
      return result;
    } catch (BusinessRejectionException ex) {
      throw new IllegalArgumentException("Stock identity rejected", ex);
    }
  }

  public static int runeBonusBps(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetPart)
      throws SQLException {
    return EnhanceService.resolveRuneBonusBps(
        conn, itemRowId, itemId, targetItemLevel, curEnh, targetPart);
  }

  public static boolean isProtectionItem(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetPart)
      throws SQLException {
    return EnhanceService.resolveProtectionItem(
        conn, itemRowId, itemId, targetItemLevel, curEnh, targetPart);
  }

  public static int runeBonusBps(String itemId) {
    return EnhanceItemCatalog.runeBonusBps(itemId);
  }

  public static boolean isProtectionItem(String itemId) {
    return EnhanceItemCatalog.isProtectionItem(itemId);
  }

  private EnhanceSync() {}
}
