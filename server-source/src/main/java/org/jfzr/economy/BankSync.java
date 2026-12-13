package org.jfzr.economy;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Native BankSystem wire router (10 C2S opcodes -> 14 S2C responses) verified from JFZR.exe BankSystem::*.
 * BankChangeType enum (0x02bea840): REARRANGE(1), INPUT_ITEM(2), OUTPUT_ITEM(3), MOVE(4), REMOVE(5), EXPIRED(6).
 */
public final class BankSync {
    private static final long NO_LOCK = ChronoUnit.MICROS.between(LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(1900, 1, 1, 0, 0));
    private static final long NEVER = ChronoUnit.MICROS.between(LocalDateTime.of(1400, 1, 1, 0, 0), LocalDateTime.of(9999, 12, 31, 0, 0));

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

    public static boolean handle(GameContext ctx, Session s, Packet p) {
        int op = p.opcode();
        if (op != OP_INIT_C2S && op != OP_PUT_GOLD_C2S && op != OP_TAKE_GOLD_C2S
            && op != OP_PUT_ITEM_C2S && op != OP_TAKE_ITEM_C2S && op != OP_MOVE_ITEM_C2S
            && op != OP_REFRESH_C2S && op != OP_REARRANGE_C2S && op != OP_EXPAND_C2S && op != OP_REMOVE_C2S) {
            return false;
        }
        if (!ctx.database().solo().enabled()) return false;
        try {
            int owner = EconomySession.owner(ctx, s, true);
            var bank = new BankService(ctx.database());
            switch (op) {
                case OP_INIT_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 4, 4));
                    int cat = (int) r.u32();
                    var st = bank.initialize(owner, cat);
                    var items = bank.pageItems(owner, cat, 0);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, setBankCapacity(cat, st.capacity(), st.totalItems()));
                        ctx.sendPacket(s, setBankGold(cat, st.gold()));
                        ctx.sendPacket(s, setBankPageItems(cat, 0, Math.min(BankService.SLOTS_PER_PAGE, st.capacity()), items, true));
                        ctx.sendPacket(s, initBankResult(0, cat));
                    }
                }
                case OP_PUT_GOLD_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 8, 8));
                    int cat = (int) r.u32();
                    long gold = r.u32();
                    var res = bank.putGold(owner, cat, gold);
                    if (EconomySession.same(s, owner)) {
                        GoldSender.send(ctx, s, res.walletGold());
                        ctx.sendPacket(s, setBankGold(cat, res.bankGold()));
                        ctx.sendPacket(s, resultWithBlock(OP_PUT_GOLD_S2C, 0));
                    }
                }
                case OP_TAKE_GOLD_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 8, 8));
                    int cat = (int) r.u32();
                    long gold = r.u32();
                    var res = bank.takeGold(owner, cat, gold);
                    if (EconomySession.same(s, owner)) {
                        GoldSender.send(ctx, s, res.walletGold());
                        ctx.sendPacket(s, setBankGold(cat, res.bankGold()));
                        ctx.sendPacket(s, resultWithBlock(OP_TAKE_GOLD_S2C, 0));
                    }
                }
                case OP_PUT_ITEM_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 25, 25));
                    int fromTab = (int) r.u32(), fromSlot = (int) r.u32(), count = (int) r.u32();
                    int toCat = (int) r.u32(), toPage = (int) r.u32(), toSlot = (int) r.u32();
                    int transport = r.u8();
                    if (transport > 1) throw new IllegalArgumentException("Invalid IsTransportToAcBank flag");
                    var res = bank.putItem(owner, fromTab, fromSlot, count, toCat, toPage, toSlot);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, new Packet(60812, res.bagAfter() == null
                            ? BackpackSender.buildEmpty(fromTab, fromSlot)
                            : BackpackSender.buildDefinition(res.bagAfter(), res.bagAfter().count())));
                        ctx.sendPacket(s, setBankItem(toCat, toPage, toSlot, res.bankBefore(), res.bankAfter(), "INPUT_ITEM"));
                        ctx.sendPacket(s, resultWithBlock(OP_PUT_ITEM_S2C, 0));
                    }
                }
                case OP_TAKE_ITEM_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 24, 24));
                    int fromCat = (int) r.u32(), fromPage = (int) r.u32(), fromSlot = (int) r.u32(), count = (int) r.u32();
                    int toTab = (int) r.u32(), toSlot = (int) r.u32();
                    var res = bank.takeItem(owner, fromCat, fromPage, fromSlot, count, toTab, toSlot);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, new Packet(60812, BackpackSender.buildDefinition(res.bagAfter(), res.bagAfter().count())));
                        ctx.sendPacket(s, setBankItem(fromCat, fromPage, fromSlot, res.bankBefore(), res.bankAfter(), "OUTPUT_ITEM"));
                        ctx.sendPacket(s, resultWithBlock(OP_TAKE_ITEM_S2C, 0));
                    }
                }
                case OP_MOVE_ITEM_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 28, 28));
                    int fromCat = (int) r.u32(), fromPage = (int) r.u32(), fromSlot = (int) r.u32(), count = (int) r.u32();
                    int toCat = (int) r.u32(), toPage = (int) r.u32(), toSlot = (int) r.u32();
                    var res = bank.moveItem(owner, fromCat, fromPage, fromSlot, count, toCat, toPage, toSlot);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, setBankItem(fromCat, fromPage, fromSlot, res.fromBefore(), res.fromAfter(), "MOVE"));
                        ctx.sendPacket(s, setBankItem(toCat, toPage, toSlot, res.toBefore(), res.toAfter(), "MOVE"));
                        ctx.sendPacket(s, new Packet(OP_MOVE_ITEM_S2C, new PacketWriter().u32(0).toByteArray()));
                    }
                }
                case OP_REFRESH_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 8, 8));
                    int cat = (int) r.u32(), page = (int) r.u32();
                    var items = bank.pageItems(owner, cat, page);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, setBankPageItems(cat, page, BankService.SLOTS_PER_PAGE, items, true));
                        ctx.sendPacket(s, new Packet(OP_REFRESH_S2C, new PacketWriter().u32(0).u32(page).toByteArray()));
                    }
                }
                case OP_REARRANGE_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 8, 8));
                    int cat = (int) r.u32(), page = (int) r.u32();
                    var items = bank.rearrangePage(owner, cat, page);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, setBankPageItems(cat, page, BankService.SLOTS_PER_PAGE, items, true));
                        ctx.sendPacket(s, new Packet(OP_REARRANGE_S2C, new PacketWriter().u32(0).u32(cat).toByteArray()));
                    }
                }
                case OP_EXPAND_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 4, 4));
                    int cat = (int) r.u32();
                    var st = bank.expand(owner, cat);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, setBankCapacity(cat, st.capacity(), st.totalItems()));
                        ctx.sendPacket(s, new Packet(OP_EXPAND_S2C, new PacketWriter()
                            .u32(0).u32(cat)
                            .fieldTag("BlockExpiration").u16(Phase8EconomyCodec.DATETIME_TAG).u64(0L)
                            .toByteArray()));
                    }
                }
                case OP_REMOVE_C2S -> {
                    var r = new PacketReader(NativeRequestEnvelope.payload(p, 16, 16));
                    int cat = (int) r.u32(), page = (int) r.u32(), slot = (int) r.u32(), count = (int) r.u32();
                    var after = bank.removeItem(owner, cat, page, slot, count);
                    if (EconomySession.same(s, owner)) {
                        ctx.sendPacket(s, setBankItem(cat, page, slot, null, after, "REMOVE"));
                        ctx.sendPacket(s, resultWithBlock(OP_REMOVE_S2C, 0));
                    }
                }
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException rejected) {
            sendError(ctx, s, op);
        } catch (Exception e) {
            throw new IllegalStateException("Local bank operation failed", e);
        }
        return true;
    }

    private static void sendError(GameContext ctx, Session s, int reqOp) {
        switch (reqOp) {
            case OP_INIT_C2S -> ctx.sendPacket(s, initBankResult(1, 0));
            case OP_PUT_GOLD_C2S -> ctx.sendPacket(s, resultWithBlock(OP_PUT_GOLD_S2C, 1));
            case OP_TAKE_GOLD_C2S -> ctx.sendPacket(s, resultWithBlock(OP_TAKE_GOLD_S2C, 1));
            case OP_PUT_ITEM_C2S -> ctx.sendPacket(s, resultWithBlock(OP_PUT_ITEM_S2C, 1));
            case OP_TAKE_ITEM_C2S -> ctx.sendPacket(s, resultWithBlock(OP_TAKE_ITEM_S2C, 1));
            case OP_MOVE_ITEM_C2S -> ctx.sendPacket(s, new Packet(OP_MOVE_ITEM_S2C, new PacketWriter().u32(1).toByteArray()));
            case OP_REFRESH_C2S -> ctx.sendPacket(s, new Packet(OP_REFRESH_S2C, new PacketWriter().u32(1).u32(0).toByteArray()));
            case OP_REARRANGE_C2S -> ctx.sendPacket(s, new Packet(OP_REARRANGE_S2C, new PacketWriter().u32(1).u32(0).toByteArray()));
            case OP_EXPAND_C2S -> ctx.sendPacket(s, new Packet(OP_EXPAND_S2C, new PacketWriter()
                .u32(1).u32(0).fieldTag("BlockExpiration").u16(Phase8EconomyCodec.DATETIME_TAG).u64(0L).toByteArray()));
            case OP_REMOVE_C2S -> ctx.sendPacket(s, resultWithBlock(OP_REMOVE_S2C, 1));
        }
    }

    public static Packet initBankResult(int result, int category) {
        return new Packet(OP_INIT_S2C, new PacketWriter()
            .u32(result).u32(category)
            .fieldTag("BankItemLockInfo").u16(Phase8EconomyCodec.MAP_TAG).u32(0)
            .toByteArray());
    }

    public static Packet setBankCapacity(int category, int capacity, int itemCount) {
        return new Packet(OP_SET_CAPACITY, new PacketWriter().u32(category).u32(capacity).u32(itemCount).toByteArray());
    }

    public static Packet setBankGold(int category, long gold) {
        return new Packet(OP_SET_GOLD, new PacketWriter().u32(category).u32(Math.min(gold, 0xFFFFFFFFL)).toByteArray());
    }

    public static Packet setBankItem(int category, int page, int slot, BankService.BankItem oldItem, BankService.BankItem newItem, String changeType) {
        return new Packet(OP_SET_ITEM, new PacketWriter()
            .u32(category).u32(page).u32(slot)
            .fieldTag("OldItem").bytes(encodeItem(oldItem))
            .fieldTag("NewItem").bytes(encodeItem(newItem))
            .bytes(RoleListBuilder.wstr(changeType))
            .toByteArray());
    }

    public static Packet setBankPageItems(int category, int page, int pageCapacity, List<BankService.BankItem> items, boolean isEnd) {
        var bySlot = new BankService.BankItem[pageCapacity];
        for (var it : items) {
            if (it.slot() >= 0 && it.slot() < pageCapacity) bySlot[it.slot()] = it;
        }
        var w = new PacketWriter()
            .u32(category).u32(page).u32(pageCapacity)
            .fieldTag("Items").u16(Phase8EconomyCodec.ARRAY_TAG).u32(pageCapacity);
        for (int i = 0; i < pageCapacity; i++) {
            w.fieldTag("item_" + i).bytes(encodeItem(bySlot[i]));
        }
        w.u8(isEnd ? 1 : 0);
        return new Packet(OP_SET_PAGE_ITEMS, w.toByteArray());
    }

    private static byte[] encodeItem(BankService.BankItem it) {
        if (it == null) return NativeItemCodec.encode(InventoryItemBusiness.empty());
        var map = NativeItemCodec.basic(
            ItemHash.of(it.itemId()), it.id(), it.stackCount(),
            it.grade() == null ? "" : it.grade(), it.enhanceLevel(),
            (float) it.durability(), Map.of(), NO_LOCK, NEVER);
        return NativeItemCodec.encode(map);
    }

    private static Packet resultWithBlock(int opcode, int result) {
        return new Packet(opcode, new PacketWriter()
            .u32(result)
            .fieldTag("BlockExpiration").u16(Phase8EconomyCodec.DATETIME_TAG).u64(0L)
            .toByteArray());
    }
}
