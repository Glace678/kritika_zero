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
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

public final class EnhanceSync {
  private static final int MAX_RUNE_ENTRIES = 8;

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
      int stoneTab,
      int stone,
      String material,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag) {}

  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    if (packet.opcode() != 0xE61E) {
      return false;
    }
    if (!clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.combatPlayerHp() == 0) {
      return true;
    }
    if (!ctx.database().solo().enabled()) {
      sendEnhanceResult(ctx, clientSession, 1, 0, 0);
      ctx.sendPacket(
          clientSession,
          new Packet(3695, RoleListBuilder.wstr("当前为原版模式，未开启单机强化服务。")));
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
      int stoneTab = (int) reader.u32();
      reader.u32();
      int protectByte = reader.u8();
      if (protectByte > 1) {
        return null;
      }
      String material = QuestCodec.readString(reader);
      if (reader.u8() != 0 || (reader.remaining() != 0 && reader.remaining() != 3)) {
        return null;
      }
      return new ParsedRequest(tab, slot, stoneTab, stone, material, runes, protectByte == 1);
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
    try {
      int owner = clientSession.characterId();
      var grades = QuestGradeOrder.forContext(ctx);
      EnhanceService.Attempt attempt;
      List<ConsumedRune> consumedRunes = List.of();
      boolean downgraded = false;
      if (req.runeIndexes().isEmpty() && !req.protectFlag()) {
        attempt = new EnhanceService(ctx.database(), ThreadLocalRandom.current(), grades)
            .apply(owner, req.tab(), req.slot(), req.stoneTab(), req.stone(), req.material());
      } else {
        RuneEnhanceResult res = applyWithRunes(
            ctx.database(), owner, req.tab(), req.slot(), req.stoneTab(), req.stone(), req.material(),
            req.runeIndexes(), req.protectFlag(), ThreadLocalRandom.current(), grades);
        attempt = res.attempt();
        consumedRunes = res.consumedRunes();
        downgraded = res.downgraded();
      }
      var inv = new FeatureDb(ctx.database()).inventory(owner);
      publishTarget(ctx, clientSession, attempt, inv);
      publishConsumedRunes(ctx, clientSession, consumedRunes, inv);
      publishMaterialAndResult(ctx, clientSession, attempt, inv, downgraded);
      new QuestSync(ctx).publishCommittedQuestChanges(clientSession, owner, attempt.changedQuests());
    } catch (IllegalArgumentException ex) {
      ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("强化条件不满足，请检查装备、金币、强化石或符文。")));
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Local enhancement transaction failed", sqlFailure);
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

  private static void sendEnhanceResult(
      GameContext ctx, Session clientSession, int resultCode, int losses, int level) {
    // Dated client enum registration: SUCCESS=0, FAILED=1, DESTROYED=2. Never send DESTROYED.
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
    ctx.sendPacket(clientSession, new Packet(0x18AE, packetWriter.toByteArray()));
  }

  private static void publishMaterialAndResult(
      GameContext ctx, Session clientSession, EnhanceService.Attempt attempt,
      List<FeatureDb.InvRow> inv, boolean downgraded) {
    publishBagSlot(ctx, clientSession, inv, attempt.materialTab(), attempt.materialSlot());
    GoldSender.send(ctx, clientSession, attempt.gold());
    sendEnhanceResult(
        ctx, clientSession, attempt.improved() ? 0 : 1, attempt.losses(), attempt.level());
    if (!attempt.improved()) {
      ctx.sendPacket(
          clientSession,
          new Packet(3695, RoleListBuilder.wstr(failureNotice(attempt, downgraded))));
    }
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
        db,
        characterId,
        tab,
        slot,
        EnhanceService.UNSPECIFIED_TAB,
        stoneSlot,
        stoneId,
        runeIndexes,
        protectFlag,
        rng,
        questGrades);
  }

  public static RuneEnhanceResult applyWithRunes(
      Database db,
      long characterId,
      int tab,
      int slot,
      int stoneTab,
      int stoneSlot,
      String stoneId,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag,
      RandomGenerator rng,
      List<String> questGrades)
      throws SQLException {
    if (db == null
        || !db.solo().enabled()
        || characterId <= 0
        || tab < 0
        || slot < 0
        || stoneSlot < 0
        || !EnhanceService.isValidStoneTab(stoneTab)
        || !EnhanceService.MATERIAL.equals(stoneId)) {
      throw new IllegalArgumentException("Invalid rune enhance parameters");
    }
    try (Connection conn = db.open();
        var tx = new WriteTxn(conn)) {
      var result = RuneEnhancement.apply(conn, characterId, tab, slot, stoneTab, stoneSlot, stoneId,
          runeIndexes, protectFlag, rng, questGrades);
      tx.commit();
      return result;
    } catch (BusinessRejectionException ex) {
      throw new IllegalArgumentException("Stock identity rejected", ex);
    }
  }

  private static final Map<String, Integer> RUNE_BONUS_BPS =
      Map.ofEntries(
          Map.entry("GoldRune", 2500),
          Map.entry("SuperGoldRune", 2500),
          Map.entry("Event_Bind_GoldRune", 2500),
          Map.entry("Event_GoldRune_20130630", 2500),
          Map.entry("CN_Cash_GoldRune_01_Bind", 2500),
          Map.entry("CN_Cash_GoldRune_01_ACBind", 2500),
          Map.entry("PurpleRune", 1500),
          Map.entry("PurpleRune_Bind", 1500),
          Map.entry("SuperPurpleRune", 1500),
          Map.entry("Event_Bind_PurpleRune", 1500),
          Map.entry("Event_PurpleRune_20130630", 1500),
          Map.entry("BlueRune", 1000),
          Map.entry("BlueRune_Bind", 1000),
          Map.entry("SuperBlueRune", 1000),
          Map.entry("Event_Bind_BlueRune", 1000),
          Map.entry("Event_BlueRune_20130630", 1000),
          Map.entry("GreenRune", 600),
          Map.entry("SuperGreenRune", 600),
          Map.entry("Event_Bind_GreenRune", 600),
          Map.entry("Event_GreenRune_20130630", 600),
          Map.entry("Event_FriendEventGreenRune", 600),
          Map.entry("WhiteRune", 300),
          Map.entry("SuperWhiteRune", 300),
          Map.entry("Event_Bind_WhiteRune", 300),
          Map.entry("Event_WhiteRune_20130630", 300),
          Map.entry("Event_FriendEventWhiteRune", 300),
          Map.entry("CN_FatigueSeed_WhiteRune_01_Bind", 300));

  private static final Set<String> PROTECTION_ITEMS =
      Set.of(
          "Cash_Enhance_DestroyShiled_Rune",
          "Cash_Enhance_DestroyShiled_Rune_A",
          "Cash_Enhance_DestroyShiled_Rune_B",
          "Event_Bind_ProtectScroll",
          "Enhance_DestroyShield",
          "Enhance_DestroyShield_Bind",
          "Enhance_DestroyShield_ACBind",
          "Enhance_DestroyShiled_All_7Days_Bind",
          "CN_Enhance_DestroyShield_Nor_01",
          "CN_Enhance_DestroyShield_Nor_01_Bind",
          "CN_Enhance_Super_DestroyShield_01_Bind",
          "CN_Enhance_Super_DestroyShield_01_ACBind",
          "CN_Enhance_Super_DestroyShield_02_Bind",
          "Prevent_EnhanceExpand_Fuse",
          "Prevent_EnhanceExpand_Fuse_Bind",
          "Prevent_EnhanceExpand_Fuse_ACBind",
          "Prevent_Expand_75_Fuse",
          "Prevent_Expand_75_Fuse_Bind",
          "Prevent_Expand_75_Fuse_ACBind",
          "Prevent_Expand_Heaven_Fuse",
          "Prevent_Expand_Heaven_Fuse_Bind",
          "Prevent_Expand_Heaven_Fuse_ACBind");

  public static int runeBonusBps(String itemId) {
    if (itemId == null) {
      return 0;
    }
    return RUNE_BONUS_BPS.getOrDefault(itemId, 0);
  }

  public static boolean isProtectionItem(String itemId) {
    return itemId != null && PROTECTION_ITEMS.contains(itemId);
  }

  private EnhanceSync() {}
}
