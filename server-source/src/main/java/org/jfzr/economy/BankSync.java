// 【模块职责】解析银行操作并发布余额、页列表和移动回执。
// 【上游入口与下游输出】EconomyPacketRouter 分发给 BankService，更新银行及背包。
// 【线程模型与不变量】使用当前会话角色，服务确认后才发成功；读取不改变转账结果。
// 【安全修改指南（供人类与轻量 AI 阅读）】改操作码须对照原生结构，测试非法格与成功的源、目标数量。

package org.jfzr.economy;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankLedgerRows.BankItemStatusPreview;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Native BankSystem wire router (10 C2S opcodes -> 14 S2C responses) verified from JFZR.exe
 * BankSystem::*. BankChangeType enum (0x02bea840): REARRANGE(1), INPUT_ITEM(2), OUTPUT_ITEM(3),
 * MOVE(4), REMOVE(5), EXPIRED(6).
 */
public final class BankSync {
  private static final Logger log = LoggerFactory.getLogger(BankSync.class);
  private static final long NO_LOCK =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NEVER =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));
  private static final long UNIX_EPOCH_MICROS =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1970, 1, 1, 0, 0));

  private static final int OP_INIT_C2S = 0xE8DF, OP_INIT_S2C = 0x063B;
  private static final int OP_PUT_GOLD_C2S = 0xA1F5, OP_PUT_GOLD_S2C = 0x36F4;
  private static final int OP_TAKE_GOLD_C2S = 0xBD4D, OP_TAKE_GOLD_S2C = 0x6724;
  private static final int OP_PUT_ITEM_C2S = 0x8D61, OP_PUT_ITEM_S2C = 0x7ACE;
  private static final int OP_TAKE_ITEM_C2S = 0x6258, OP_TAKE_ITEM_S2C = 0x6E24;
  private static final int OP_MOVE_ITEM_C2S = 0x61E5, OP_MOVE_ITEM_S2C = 0xA97A;
  private static final int OP_REFRESH_C2S = 0xC9D5, OP_REFRESH_S2C = 0xD9CB;
  private static final int OP_REARRANGE_C2S = 0xE2A8, OP_REARRANGE_S2C = 0x2F14;
  private static final int OP_EXPAND_C2S = 0xE060, OP_EXPAND_S2C = 0x5863;
  private static final int OP_REMOVE_C2S = 0x1996, OP_REMOVE_S2C = 0x7D9C;

  private static final int OP_SET_CAPACITY = 0x91BA;
  private static final int OP_SET_GOLD = 0x9566;
  private static final int OP_SET_ITEM = 0x7167;
  private static final int OP_SET_PAGE_ITEMS = 0xF7A5;

  private BankSync() {}

  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if (op != OP_INIT_C2S
        && op != OP_PUT_GOLD_C2S
        && op != OP_TAKE_GOLD_C2S
        && op != OP_PUT_ITEM_C2S
        && op != OP_TAKE_ITEM_C2S
        && op != OP_MOVE_ITEM_C2S
        && op != OP_REFRESH_C2S
        && op != OP_REARRANGE_C2S
        && op != OP_EXPAND_C2S
        && op != OP_REMOVE_C2S) {
      return false;
    }
    if (!ctx.database().solo().enabled()) {
      return false;
    }

    int owner = clientSession == null ? 0 : clientSession.characterId();
    try {
      owner = EconomySession.owner(ctx, clientSession, true);
      var bank = new BankService(ctx.database());
      switch (op) {
        case OP_INIT_C2S -> initializeBank(ctx, clientSession, packet, owner, bank);
        case OP_PUT_GOLD_C2S -> depositGold(ctx, clientSession, packet, owner, bank);
        case OP_TAKE_GOLD_C2S -> withdrawGold(ctx, clientSession, packet, owner, bank);
        case OP_PUT_ITEM_C2S -> depositItem(ctx, clientSession, packet, owner, bank);
        case OP_TAKE_ITEM_C2S -> withdrawItem(ctx, clientSession, packet, owner, bank);
        case OP_MOVE_ITEM_C2S -> moveBankItem(ctx, clientSession, packet, owner, bank);
        case OP_REFRESH_C2S -> refreshBankPage(ctx, clientSession, packet, owner, bank);
        case OP_REARRANGE_C2S -> rearrangeBankPage(ctx, clientSession, packet, owner, bank);
        case OP_EXPAND_C2S -> expandBank(ctx, clientSession, packet, owner, bank);
        case OP_REMOVE_C2S -> removeBankItem(ctx, clientSession, packet, owner, bank);
      }
    } catch (IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException rejected) {
      sendError(ctx, clientSession, op);
    } catch (SQLException failure) {
      log.error(
          "Local bank SQL operation failed: opcode=0x{}, characterId={}",
          Integer.toHexString(op),
          owner,
          failure);
      sendError(ctx, clientSession, op);
    } catch (IllegalStateException failure) {
      log.error(
          "Local bank state operation failed: opcode=0x{}, characterId={}",
          Integer.toHexString(op),
          owner,
          failure);
      sendError(ctx, clientSession, op);
    } catch (Exception failure) {
      throw new IllegalStateException("Local bank operation failed", failure);
    }
    return true;
  }

  private static void initializeBank(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int cat = (int) packetReader.u32();
    var snap = bank.initializeSnapshot(owner, cat);
    var st = snap.state();
    var locks = bank.activeLocks(owner, cat);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(clientSession, setBankCapacity(cat, st.capacity(), st.totalItems()));
      ctx.sendPacket(clientSession, setBankGold(cat, st.gold()));
      ctx.sendPacket(
          clientSession,
          setBankPageItems(cat, 0, snap.pageCapacity(), snap.pageItems(), snap.statuses(), true));
      ctx.sendPacket(clientSession, initBankResult(0, cat, locks));
    }
  }

  private static void depositGold(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var currentPacketReader = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 8));
    int cat = (int) currentPacketReader.u32();
    long gold = currentPacketReader.u32();
    var res = bank.putGold(owner, cat, gold);
    if (EconomySession.same(clientSession, owner)) {
      GoldSender.send(ctx, clientSession, res.walletGold());
      ctx.sendPacket(clientSession, setBankGold(cat, res.bankGold()));
      ctx.sendPacket(clientSession, resultWithBlock(OP_PUT_GOLD_S2C, 0));
    }
  }

  private static void withdrawGold(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var localPacketReader = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 8));
    int cat = (int) localPacketReader.u32();
    long gold = localPacketReader.u32();
    var res = bank.takeGold(owner, cat, gold);
    if (EconomySession.same(clientSession, owner)) {
      GoldSender.send(ctx, clientSession, res.walletGold());
      ctx.sendPacket(clientSession, setBankGold(cat, res.bankGold()));
      ctx.sendPacket(clientSession, resultWithBlock(OP_TAKE_GOLD_S2C, 0));
    }
  }

  private static void depositItem(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader2 = new PacketReader(NativeRequestEnvelope.payload(packet, 25, 25));
    int fromTab = (int) packetReader2.u32(),
        fromSlot = (int) packetReader2.u32(),
        count = (int) packetReader2.u32();
    int toCat = (int) packetReader2.u32(),
        toPage = (int) packetReader2.u32(),
        toSlot = (int) packetReader2.u32();
    int transport = packetReader2.u8();
    if (transport > 1) {
      throw new IllegalArgumentException("Invalid IsTransportToAcBank flag");
    }

    var snap = bank.putItemWithSnapshot(owner, fromTab, fromSlot, count, toCat, toPage, toSlot);
    var res = snap.result();
    if (EconomySession.same(clientSession, owner)) {
      sendBagUpdateAfterDeposit(ctx, clientSession, owner, fromTab, fromSlot, res);
      ctx.sendPacket(
          clientSession,
          setBankItem(
              toCat,
              toPage,
              toSlot,
              res.bankBefore(),
              res.bankAfter(),
              snap.bankBeforeStatus(),
              snap.bankAfterStatus(),
              "INPUT_ITEM"));
      ctx.sendPacket(clientSession, resultWithBlock(OP_PUT_ITEM_S2C, 0));
    }
  }

  private static void sendBagUpdateAfterDeposit(
      GameContext ctx,
      Session clientSession,
      int owner,
      int fromTab,
      int fromSlot,
      BankService.DepositResult res) {
    if (res.bagAfter() == null) {
      ctx.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildEmpty(fromTab, fromSlot)));
      return;
    }
    if (res.bagDefinition() != null) {
      ctx.sendPacket(clientSession, new Packet(60812, res.bagDefinition()));
      return;
    }
    log.warn(
        "Bank deposit committed without single-slot bag snapshot (legacy blank grade): characterId={}, tab={}, slot={}",
        owner,
        fromTab,
        fromSlot);
  }

  private static void withdrawItem(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader3 = new PacketReader(NativeRequestEnvelope.payload(packet, 24, 24));
    int fromCat = (int) packetReader3.u32(),
        fromPage = (int) packetReader3.u32(),
        fromSlot = (int) packetReader3.u32(),
        count = (int) packetReader3.u32();
    int toTab = (int) packetReader3.u32(), toSlot = (int) packetReader3.u32();
    var snap = bank.takeItemWithSnapshot(owner, fromCat, fromPage, fromSlot, count, toTab, toSlot);
    var res = snap.result();
    if (EconomySession.same(clientSession, owner)) {
      if (res.bagDefinition() != null) {
        ctx.sendPacket(clientSession, new Packet(60812, res.bagDefinition()));
      } else {
        log.warn(
            "Bank withdraw committed without single-slot bag snapshot (legacy blank grade): characterId={}, tab={}, slot={}",
            owner,
            toTab,
            toSlot);
      }
      ctx.sendPacket(
          clientSession,
          setBankItem(
              fromCat,
              fromPage,
              fromSlot,
              res.bankBefore(),
              res.bankAfter(),
              snap.bankBeforeStatus(),
              snap.bankAfterStatus(),
              "OUTPUT_ITEM"));
      ctx.sendPacket(clientSession, resultWithBlock(OP_TAKE_ITEM_S2C, 0));
    }
  }

  private static void moveBankItem(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader4 = new PacketReader(NativeRequestEnvelope.payload(packet, 28, 28));
    int fromCat = (int) packetReader4.u32(),
        fromPage = (int) packetReader4.u32(),
        fromSlot = (int) packetReader4.u32(),
        count = (int) packetReader4.u32();
    int toCat = (int) packetReader4.u32(),
        toPage = (int) packetReader4.u32(),
        toSlot = (int) packetReader4.u32();
    var snap =
        bank.moveItemWithSnapshot(
            owner, fromCat, fromPage, fromSlot, count, toCat, toPage, toSlot);
    var res = snap.result();
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(
          clientSession,
          setBankItem(
              fromCat,
              fromPage,
              fromSlot,
              res.fromBefore(),
              res.fromAfter(),
              snap.fromBeforeStatus(),
              snap.fromAfterStatus(),
              "MOVE"));
      ctx.sendPacket(
          clientSession,
          setBankItem(
              toCat,
              toPage,
              toSlot,
              res.toBefore(),
              res.toAfter(),
              snap.toBeforeStatus(),
              snap.toAfterStatus(),
              "MOVE"));
      ctx.sendPacket(
          clientSession, new Packet(OP_MOVE_ITEM_S2C, new PacketWriter().u32(0).toByteArray()));
    }
  }

  private static void refreshBankPage(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader5 = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 8));
    int cat = (int) packetReader5.u32(), page = (int) packetReader5.u32();
    var snap = bank.pageSnapshot(owner, cat, page);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(
          clientSession,
          setBankPageItems(cat, page, snap.pageCapacity(), snap.items(), snap.statuses(), true));
      ctx.sendPacket(
          clientSession,
          new Packet(OP_REFRESH_S2C, new PacketWriter().u32(0).u32(page).toByteArray()));
    }
  }

  private static void rearrangeBankPage(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader6 = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 8));
    int cat = (int) packetReader6.u32(), page = (int) packetReader6.u32();
    var snap = bank.rearrangePageSnapshot(owner, cat, page);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(
          clientSession,
          setBankPageItems(cat, page, snap.pageCapacity(), snap.items(), snap.statuses(), true));
      ctx.sendPacket(
          clientSession,
          new Packet(OP_REARRANGE_S2C, new PacketWriter().u32(0).u32(cat).toByteArray()));
    }
  }

  private static void expandBank(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader7 = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int cat = (int) packetReader7.u32();
    var res = bank.expandWithWallet(owner, cat);
    if (EconomySession.same(clientSession, owner)) {
      GoldSender.send(ctx, clientSession, res.walletGold());
      ctx.sendPacket(
          clientSession,
          setBankCapacity(cat, res.state().capacity(), res.state().totalItems()));
      ctx.sendPacket(
          clientSession,
          new Packet(
              OP_EXPAND_S2C,
              new PacketWriter()
                  .u32(0)
                  .u32(cat)
                  .fieldTag("BlockExpiration")
                  .u16(Phase8EconomyCodec.DATETIME_TAG)
                  .u64(0L)
                  .toByteArray()));
    }
  }

  private static void removeBankItem(
      GameContext ctx, Session clientSession, Packet packet, int owner, BankService bank)
      throws Exception {
    var packetReader8 = new PacketReader(NativeRequestEnvelope.payload(packet, 16, 16));
    int cat = (int) packetReader8.u32(),
        page = (int) packetReader8.u32(),
        slot = (int) packetReader8.u32(),
        count = (int) packetReader8.u32();
    var snap = bank.removeItemWithSnapshot(owner, cat, page, slot, count);
    if (EconomySession.same(clientSession, owner)) {
      ctx.sendPacket(
          clientSession,
          setBankItem(
              cat,
              page,
              slot,
              snap.before(),
              snap.after(),
              snap.beforeStatus(),
              snap.afterStatus(),
              "REMOVE"));
      ctx.sendPacket(clientSession, resultWithBlock(OP_REMOVE_S2C, 0));
    }
  }

  private static void sendError(GameContext ctx, Session clientSession, int reqOp) {
    switch (reqOp) {
      case OP_INIT_C2S -> ctx.sendPacket(clientSession, initBankResult(1, 0));
      case OP_PUT_GOLD_C2S -> ctx.sendPacket(clientSession, resultWithBlock(OP_PUT_GOLD_S2C, 1));
      case OP_TAKE_GOLD_C2S -> ctx.sendPacket(clientSession, resultWithBlock(OP_TAKE_GOLD_S2C, 1));
      case OP_PUT_ITEM_C2S -> ctx.sendPacket(clientSession, resultWithBlock(OP_PUT_ITEM_S2C, 1));
      case OP_TAKE_ITEM_C2S -> ctx.sendPacket(clientSession, resultWithBlock(OP_TAKE_ITEM_S2C, 1));
      case OP_MOVE_ITEM_C2S ->
          ctx.sendPacket(
              clientSession, new Packet(OP_MOVE_ITEM_S2C, new PacketWriter().u32(1).toByteArray()));
      case OP_REFRESH_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(OP_REFRESH_S2C, new PacketWriter().u32(1).u32(0).toByteArray()));
      case OP_REARRANGE_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(OP_REARRANGE_S2C, new PacketWriter().u32(1).u32(0).toByteArray()));
      case OP_EXPAND_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(
                  OP_EXPAND_S2C,
                  new PacketWriter()
                      .u32(1)
                      .u32(0)
                      .fieldTag("BlockExpiration")
                      .u16(Phase8EconomyCodec.DATETIME_TAG)
                      .u64(0L)
                      .toByteArray()));
      case OP_REMOVE_C2S -> ctx.sendPacket(clientSession, resultWithBlock(OP_REMOVE_S2C, 1));
    }
  }

  public static Packet initBankResult(int result, int category) {
    return initBankResult(result, category, List.of());
  }

  public static Packet initBankResult(
      int result, int category, List<InventoryActionDao.BankItemLock> locks) {
    List<InventoryActionDao.BankItemLock> active = locks == null ? List.of() : locks;
    PacketWriter writer =
        new PacketWriter()
            .u32(result)
            .u32(category)
            .fieldTag("BankItemLockInfo")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(active.size());
    for (int i = 0; i < active.size(); i++) {
      InventoryActionDao.BankItemLock lock = active.get(i);
      writer
          .u32(lock.linearSlot())
          .fieldTag("item_second_" + i)
          .u16(Phase8EconomyCodec.DATETIME_TAG)
          .u64(toAppleMicros(lock.unlockAtMs()));
    }
    return new Packet(OP_INIT_S2C, writer.toByteArray());
  }

  private static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return NO_LOCK;
    }
    long maxDelta = (NEVER - UNIX_EPOCH_MICROS) / 1000L;
    return UNIX_EPOCH_MICROS + Math.min(epochMillis, maxDelta) * 1000L;
  }

  public static Packet setBankCapacity(int category, int capacity, int itemCount) {
    return new Packet(
        OP_SET_CAPACITY,
        new PacketWriter().u32(category).u32(capacity).u32(itemCount).toByteArray());
  }

  public static Packet setBankGold(int category, long gold) {
    if (gold > Integer.MAX_VALUE) {
      log.warn(
          "Clamping legacy bank gold above signed i32 max: category={}, gold={}",
          category,
          gold);
    }
    long clamped = Math.max(0L, Math.min(gold, Integer.MAX_VALUE));
    return new Packet(
        OP_SET_GOLD,
        new PacketWriter().u32(category).u32(clamped).toByteArray());
  }

  public static Packet setBankItem(
      int category,
      int page,
      int slot,
      BankService.BankItem oldItem,
      BankService.BankItem newItem,
      String changeType) {
    return setBankItem(
        category,
        page,
        slot,
        oldItem,
        newItem,
        BankItemStatusPreview.EMPTY,
        BankItemStatusPreview.EMPTY,
        changeType);
  }

  static Packet setBankItem(
      int category,
      int page,
      int slot,
      BankService.BankItem oldItem,
      BankService.BankItem newItem,
      BankItemStatusPreview oldStatus,
      BankItemStatusPreview newStatus,
      String changeType) {
    return new Packet(
        OP_SET_ITEM,
        new PacketWriter()
            .u32(category)
            .u32(page)
            .u32(slot)
            .fieldTag("OldItem")
            .bytes(encodeItem(oldItem, oldStatus))
            .fieldTag("NewItem")
            .bytes(encodeItem(newItem, newStatus))
            .bytes(RoleListBuilder.wstr(changeType))
            .toByteArray());
  }

  public static Packet setBankPageItems(
      int category, int page, int pageCapacity, List<BankService.BankItem> items, boolean isEnd) {
    return setBankPageItems(category, page, pageCapacity, items, Map.of(), isEnd);
  }

  static Packet setBankPageItems(
      int category,
      int page,
      int pageCapacity,
      List<BankService.BankItem> items,
      Map<Long, BankItemStatusPreview> statuses,
      boolean isEnd) {
    var bySlot = new BankService.BankItem[pageCapacity];
    for (var it : items) {
      if (it.slot() >= 0 && it.slot() < pageCapacity) {
        bySlot[it.slot()] = it;
      }
    }
    var statusMap = statuses == null ? Map.<Long, BankItemStatusPreview>of() : statuses;
    var packetWriter =
        new PacketWriter()
            .u32(category)
            .u32(page)
            .u32(pageCapacity)
            .fieldTag("Items")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(pageCapacity);
    for (int i = 0; i < pageCapacity; i++) {
      BankService.BankItem slotItem = bySlot[i];
      BankItemStatusPreview preview =
          slotItem == null ? BankItemStatusPreview.EMPTY : statusMap.get(slotItem.id());
      packetWriter.fieldTag("item_" + i).bytes(encodeItem(slotItem, preview));
    }
    packetWriter.u8(isEnd ? 1 : 0);
    return new Packet(OP_SET_PAGE_ITEMS, packetWriter.toByteArray());
  }

  private static byte[] encodeItem(BankService.BankItem it, BankItemStatusPreview preview) {
    if (it == null) {
      return NativeItemCodec.encode(InventoryItemBusiness.empty());
    }

    float currentDurability = (float) it.durability();
    Map<String, Float> status = preview == null ? Map.of() : preview.status();
    var map =
        NativeItemCodec.basic(
            ItemHash.of(it.itemId()),
            it.id(),
            it.stackCount(),
            it.grade() == null ? "" : it.grade(),
            currentDurability,
            currentDurability,
            status,
            NO_LOCK,
            NEVER);
    // The bank row has no catalog maximum; retain the existing preview fallback.
    map.put("EnhanceLevel", (long) it.enhanceLevel());
    if (preview != null && !preview.enhanceFactors().isEmpty()) {
      map.put("EnhanceFactors", floatEntries(preview.enhanceFactors()));
    }
    return NativeItemCodec.encode(map);
  }

  private static List<Map<String, Object>> floatEntries(Map<String, Float> lookup) {
    return new TreeMap<>(lookup)
        .entrySet().stream()
            .map(entry -> Map.<String, Object>of("Key", entry.getKey(), "Value", entry.getValue()))
            .toList();
  }

  private static Packet resultWithBlock(int opcode, int result) {
    return new Packet(
        opcode,
        new PacketWriter()
            .u32(result)
            .fieldTag("BlockExpiration")
            .u16(Phase8EconomyCodec.DATETIME_TAG)
            .u64(0L)
            .toByteArray());
  }
}
