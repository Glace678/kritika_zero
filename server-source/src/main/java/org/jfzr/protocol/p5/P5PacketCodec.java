package org.jfzr.protocol.p5;

import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

import java.util.ArrayList;
import java.util.Collections;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bidirectional wire serializer/deserializer for all 12 Phase 5 C2S uplinks and
 * 13 paired S2C responses, matching JFZR.exe vtable dispatch layouts 1:1.
 */
public final class P5PacketCodec {

    private P5PacketCodec() {
    }

    public static P5Messages.C2SMessage decodeChecked(int opcode, byte[] payload)
            throws P5DecodeGuard.GuardException {
        return decodeChecked(opcode, payload, false);
    }

    public static P5Messages.C2SMessage decodeChecked(int opcode, byte[] payload, boolean requireTrailer)
            throws P5DecodeGuard.GuardException {
        if (payload == null) {
            throw new P5DecodeGuard.GuardException(P5DecodeGuard.RejectCode.NULL_PAYLOAD, "Null payload");
        }
        if (payload.length > P5DecodeGuard.MAX_P5_PAYLOAD_BYTES) {
            throw new P5DecodeGuard.GuardException(
                    P5DecodeGuard.RejectCode.PAYLOAD_TOO_LARGE,
                    "Payload length " + payload.length + " exceeds cap"
            );
        }
        int normalized = opcode & 0xFFFF;
        PacketReader reader = new PacketReader(payload);

        P5Messages.C2SMessage decoded = switch (normalized) {
            case P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD -> {
                ensureMinPayload(payload, 2, "RequestSetAutoConsumePetFood");
                String itemId = P5DecodeGuard.readBoundedWString(
                        reader, "PetFoodItemId", 0, P5DecodeGuard.MAX_ID_CHARS, false
                );
                yield new P5Messages.SetAutoConsumePetFoodRequest(itemId);
            }
            case P5Opcodes.C2S_REQUEST_ITEM_LOCK_STATE -> {
                ensureMinPayload(payload, 14, "RequestItemLockState");
                P5DecodeGuard.expectStructHeader(reader, "ItemLockInfo", P5Opcodes.TYPE_CHANG_ITEM_LOCK_INFO);
                boolean isEquiped = P5DecodeGuard.readStrictBool8(reader, "ItemLockInfo.IsEquiped");
                long tapIndex = P5DecodeGuard.readUnsigned32(reader, "ItemLockInfo.TapIndex");
                long slotIndex = P5DecodeGuard.readUnsigned32(reader, "ItemLockInfo.SlotIndex");
                if (tapIndex > 16L || slotIndex > 512L) {
                    throw new P5DecodeGuard.GuardException(
                            P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                            "ItemLockInfo coordinates out of range: tap=" + tapIndex + ", slot=" + slotIndex
                    );
                }
                boolean isItemLock = P5DecodeGuard.readStrictBool8(reader, "IsItemLock");
                yield new P5Messages.RequestItemLockStateRequest(
                        new P5Messages.ChangItemLockInfo(isEquiped, tapIndex, slotIndex),
                        isItemLock
                );
            }
            case P5Opcodes.C2S_GET_AVATAR_QUICK_SLOT_LIST -> {
                ensureMinPayload(payload, 8, "GetAvatarQuickSlotList");
                int pageIndex = P5DecodeGuard.readSigned32(reader, "PageIndex");
                int countPerPage = P5DecodeGuard.readSigned32(reader, "CountPerPage");
                if (pageIndex < 0 || pageIndex > P5DecodeGuard.MAX_PAGE_INDEX
                        || countPerPage < 1 || countPerPage > P5DecodeGuard.MAX_PAGE_SIZE) {
                    throw new P5DecodeGuard.GuardException(
                            P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                            "Invalid pagination: pageIndex=" + pageIndex + ", countPerPage=" + countPerPage
                    );
                }
                yield new P5Messages.GetAvatarQuickSlotListRequest(pageIndex, countPerPage);
            }
            case P5Opcodes.C2S_REGIST_AVATAR_QUICK_SLOT -> {
                ensureMinPayload(payload, 12, "RegistAvatarQuickSlot");
                int presetIndex = P5DecodeGuard.readSigned32(reader, "Index");
                if (presetIndex < 0 || presetIndex >= P5DecodeGuard.MAX_QUICK_SLOT_CAPACITY) {
                    throw new P5DecodeGuard.GuardException(
                            P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                            "QuickSlot preset index out of range: " + presetIndex
                    );
                }
                int count = P5DecodeGuard.readBoundedContainerCount(
                        reader,
                        "RegistSlotInfos",
                        P5Opcodes.TYPE_ARRAY,
                        P5DecodeGuard.MAX_QUICK_SLOT_ITEMS
                );
                P5DecodeGuard.ensureMinRemaining(
                        reader, count * 12, P5DecodeGuard.RejectCode.TRUNCATED_FIELD, "RegistSlotInfos.items"
                );
                List<P5Messages.SlotPair> pairs = new ArrayList<>(count);
                for (int idx = 0; idx < count; idx++) {
                    P5DecodeGuard.expectStructHeader(reader, "item_" + idx, P5Opcodes.TYPE_PAIR);
                    int equipPart = P5DecodeGuard.readSigned32(reader, "first");
                    int bagSlot = P5DecodeGuard.readSigned32(reader, "second");
                    if (equipPart < 0 || equipPart > 64 || bagSlot < -1 || bagSlot > 512) {
                        throw new P5DecodeGuard.GuardException(
                                P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                                "SlotPair out of bounds: part=" + equipPart + ", bagSlot=" + bagSlot
                        );
                    }
                    pairs.add(new P5Messages.SlotPair(equipPart, bagSlot));
                }
                yield new P5Messages.RegistAvatarQuickSlotRequest(presetIndex, Collections.unmodifiableList(pairs));
            }
            case P5Opcodes.C2S_MARKING_ITEM_COLLECTION -> {
                ensureMinPayload(payload, 5, "MarkingItemCollection");
                String collectionId = P5DecodeGuard.readBoundedWString(
                        reader, "CollectionId", 1, P5DecodeGuard.MAX_ID_CHARS, false
                );
                boolean isBookMark = P5DecodeGuard.readStrictBool8(reader, "IsBookMark");
                yield new P5Messages.MarkingItemCollectionRequest(collectionId, isBookMark);
            }
            case P5Opcodes.C2S_REQUEST_ADD_BLOCKING_INFO -> {
                ensureMinPayload(payload, 4, "RequestAddBlockingInfo");
                String targetName = P5DecodeGuard.readBoundedWString(
                        reader, "CharacterName", 1, P5DecodeGuard.MAX_CHARACTER_NAME_CHARS, false
                );
                yield new P5Messages.AddBlockingInfoRequest(targetName);
            }
            case P5Opcodes.C2S_REQUEST_DELETE_BLOCKING_INFO -> {
                ensureMinPayload(payload, 4, "RequestDeleteBlockingInfo");
                String targetName = P5DecodeGuard.readBoundedWString(
                        reader, "CharacterName", 1, P5DecodeGuard.MAX_CHARACTER_NAME_CHARS, false
                );
                yield new P5Messages.DeleteBlockingInfoRequest(targetName);
            }
            case P5Opcodes.C2S_REQUEST_CHANGE_MEMO -> {
                ensureMinPayload(payload, 6, "RequestChangeMemo");
                String targetName = P5DecodeGuard.readBoundedWString(
                        reader, "CharacterName", 1, P5DecodeGuard.MAX_CHARACTER_NAME_CHARS, false
                );
                String memo = P5DecodeGuard.readBoundedWString(
                        reader, "Memo", 0, P5DecodeGuard.MAX_MEMO_CHARS, true
                );
                yield new P5Messages.ChangeMemoRequest(targetName, memo);
            }
            case P5Opcodes.C2S_PUT_GOLD_INTO_BANK -> {
                ensureMinPayload(payload, 8, "PutGoldIntoBank");
                long category = P5DecodeGuard.readUnsigned32(reader, "BankCategory");
                long gold = P5DecodeGuard.readUnsigned32(reader, "Gold");
                validateBankArgs(category, gold);
                yield new P5Messages.PutGoldIntoBankRequest(category, gold);
            }
            case P5Opcodes.C2S_TAKE_GOLD_OUT_OF_BANK -> {
                ensureMinPayload(payload, 8, "TakeGoldOutOfBank");
                long category = P5DecodeGuard.readUnsigned32(reader, "BankCategory");
                long gold = P5DecodeGuard.readUnsigned32(reader, "Gold");
                validateBankArgs(category, gold);
                yield new P5Messages.TakeGoldOutOfBankRequest(category, gold);
            }
            case P5Opcodes.C2S_GET_WORLD_BOSS_INFO -> new P5Messages.GetWorldBossInfoRequest();
            case P5Opcodes.C2S_PRESS_INTERACTIVE_NPC -> {
                ensureMinPayload(payload, 4, "PressInteractiveNpc");
                long serial = P5DecodeGuard.readUnsigned32(reader, "Serial");
                if (serial == 0L) {
                    throw new P5DecodeGuard.GuardException(
                            P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                            "Interactive NPC serial must be non-zero"
                    );
                }
                yield new P5Messages.PressInteractiveNpcRequest(serial);
            }
            default -> throw new P5DecodeGuard.GuardException(
                    P5DecodeGuard.RejectCode.UNSUPPORTED_OPCODE,
                    "Unsupported P5 C2S opcode: 0x" + Integer.toHexString(normalized)
            );
        };

        P5DecodeGuard.finishUplinkRead(normalized, payload, reader, requireTrailer);
        return decoded;
    }

    private static void ensureMinPayload(byte[] payload, int minBytes, String packetName)
            throws P5DecodeGuard.GuardException {
        if (payload.length < minBytes) {
            throw new P5DecodeGuard.GuardException(
                    P5DecodeGuard.RejectCode.PAYLOAD_TOO_SHORT,
                    packetName + " requires >= " + minBytes + " bytes, got " + payload.length
            );
        }
    }

    private static void validateBankArgs(long category, long gold) throws P5DecodeGuard.GuardException {
        if (category < 0L || category > P5DecodeGuard.MAX_BANK_CATEGORY) {
            throw new P5DecodeGuard.GuardException(
                    P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                    "BankCategory out of range: " + category
            );
        }
        if (gold < 1L || gold > P5DecodeGuard.MAX_GOLD_TRANSACTION) {
            throw new P5DecodeGuard.GuardException(
                    P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                    "Bank gold amount out of range: " + gold
            );
        }
    }

    // =========================================================================
    // C2S Wire Encoders (used by round-trip unit tests and client uplink builder)
    // =========================================================================

    public static byte[] encodeUplinkWithTrailer(int opcode, byte[] rawPayload, int seq) {
        int crc = P5DecodeGuard.computeClientUplinkCrc16(opcode, rawPayload, rawPayload.length, seq);
        PacketWriter writer = new PacketWriter();
        writer.bytes(rawPayload);
        writer.u8(seq & 0xFF);
        writer.u8((crc >>> 8) & 0xFF);
        writer.u8(crc & 0xFF);
        return writer.toByteArray();
    }

    public static Packet encodeC2S(P5Messages.C2SMessage message, Integer optionalSeq) {
        PacketWriter writer = new PacketWriter();
        switch (message) {
            case P5Messages.SetAutoConsumePetFoodRequest req ->
                    writer.bytes(RoleListBuilder.wstr(req.petFoodItemId()));
            case P5Messages.RequestItemLockStateRequest req -> {
                writeChangItemLockInfo(writer, "ItemLockInfo", req.itemLockInfo());
                writer.u8(req.isItemLock() ? 1 : 0);
            }
            case P5Messages.GetAvatarQuickSlotListRequest req -> {
                writer.u32(Integer.toUnsignedLong(req.pageIndex()));
                writer.u32(Integer.toUnsignedLong(req.countPerPage()));
            }
            case P5Messages.RegistAvatarQuickSlotRequest req -> {
                writer.u32(Integer.toUnsignedLong(req.index()));
                writer.fieldTag("RegistSlotInfos");
                writer.u16(P5Opcodes.TYPE_ARRAY);
                List<P5Messages.SlotPair> slots = req.registSlotInfos();
                writer.u32(slots.size());
                for (int idx = 0; idx < slots.size(); idx++) {
                    P5Messages.SlotPair pair = slots.get(idx);
                    writer.fieldTag("item_" + idx);
                    writer.u16(P5Opcodes.TYPE_PAIR);
                    writer.u32(Integer.toUnsignedLong(pair.equipPart()));
                    writer.u32(Integer.toUnsignedLong(pair.bagSlot()));
                }
            }
            case P5Messages.MarkingItemCollectionRequest req -> {
                writer.bytes(RoleListBuilder.wstr(req.collectionId()));
                writer.u8(req.isBookMark() ? 1 : 0);
            }
            case P5Messages.AddBlockingInfoRequest req ->
                    writer.bytes(RoleListBuilder.wstr(req.characterName()));
            case P5Messages.DeleteBlockingInfoRequest req ->
                    writer.bytes(RoleListBuilder.wstr(req.characterName()));
            case P5Messages.ChangeMemoRequest req -> {
                writer.bytes(RoleListBuilder.wstr(req.characterName()));
                writer.bytes(RoleListBuilder.wstr(req.memo()));
            }
            case P5Messages.PutGoldIntoBankRequest req -> {
                writer.u32(req.bankCategory());
                writer.u32(req.gold());
            }
            case P5Messages.TakeGoldOutOfBankRequest req -> {
                writer.u32(req.bankCategory());
                writer.u32(req.gold());
            }
            case P5Messages.GetWorldBossInfoRequest ignored -> {
                // Empty C2S body
            }
            case P5Messages.PressInteractiveNpcRequest req ->
                    writer.u32(req.serial());
        }
        byte[] raw = writer.toByteArray();
        byte[] finalBody = optionalSeq == null ? raw : encodeUplinkWithTrailer(message.opcode(), raw, optionalSeq);
        return new Packet(message.opcode(), finalBody);
    }

    // =========================================================================
    // S2C Wire Encoders & Decoders (13 responses)
    // =========================================================================

    public static Packet encodeSetAutoConsumePetFoodResponse(P5Messages.SetAutoConsumePetFoodResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.bytes(RoleListBuilder.wstr(resp.petFoodItemId()));
        return new Packet(P5Opcodes.S2C_SET_AUTO_CONSUME_PET_FOOD, writer.toByteArray());
    }

    public static P5Messages.SetAutoConsumePetFoodResponse decodeSetAutoConsumePetFoodResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        String itemId = P5DecodeGuard.readBoundedWString(reader, "PetFoodItemId", 0, P5DecodeGuard.MAX_ID_CHARS, false);
        return new P5Messages.SetAutoConsumePetFoodResponse(result, itemId);
    }

    public static Packet encodeRequestItemLockStateResponse(P5Messages.RequestItemLockStateResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        return new Packet(P5Opcodes.S2C_REQUEST_ITEM_LOCK_STATE, writer.toByteArray());
    }

    public static P5Messages.RequestItemLockStateResponse decodeRequestItemLockStateResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        return new P5Messages.RequestItemLockStateResponse(result);
    }

    public static Packet encodeItemLockStateChangeList(P5Messages.ItemLockStateChangeListResponse resp) {
        PacketWriter writer = new PacketWriter();
        List<P5Messages.ChangItemLockInfo> infos = resp.itemLockInfos();
        writer.fieldTag("ItemLockInfos");
        writer.u16(P5Opcodes.TYPE_ARRAY);
        writer.u32(infos.size());
        for (int idx = 0; idx < infos.size(); idx++) {
            writeChangItemLockInfo(writer, "item_" + idx, infos.get(idx));
        }

        List<P5Messages.ChangeItemLockState> states = resp.itemLockStates();
        writer.fieldTag("ItemLockStates");
        writer.u16(P5Opcodes.TYPE_ARRAY);
        writer.u32(states.size());
        for (int idx = 0; idx < states.size(); idx++) {
            P5Messages.ChangeItemLockState state = states.get(idx);
            writer.fieldTag("item_" + idx);
            writer.u16(P5Opcodes.TYPE_CHANGE_ITEM_LOCK_STATE);
            writer.u64(state.oidItem());
            writer.u8(state.isItemLock() ? 1 : 0);
            writeDateTime(writer, "ItemLockExpirationTime", state.expirationTime());
            writer.u32(state.lockChangeType());
        }
        return new Packet(P5Opcodes.S2C_ITEM_LOCK_STATE_CHANGE_LIST, writer.toByteArray());
    }

    public static P5Messages.ItemLockStateChangeListResponse decodeItemLockStateChangeList(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        int infoCount = P5DecodeGuard.readBoundedContainerCount(reader, "ItemLockInfos", P5Opcodes.TYPE_ARRAY, 128);
        List<P5Messages.ChangItemLockInfo> infos = new ArrayList<>(infoCount);
        for (int idx = 0; idx < infoCount; idx++) {
            P5DecodeGuard.expectStructHeader(reader, "item_" + idx, P5Opcodes.TYPE_CHANG_ITEM_LOCK_INFO);
            boolean eq = P5DecodeGuard.readStrictBool8(reader, "IsEquiped");
            long tap = P5DecodeGuard.readUnsigned32(reader, "TapIndex");
            long slot = P5DecodeGuard.readUnsigned32(reader, "SlotIndex");
            infos.add(new P5Messages.ChangItemLockInfo(eq, tap, slot));
        }
        int stateCount = P5DecodeGuard.readBoundedContainerCount(reader, "ItemLockStates", P5Opcodes.TYPE_ARRAY, 128);
        List<P5Messages.ChangeItemLockState> states = new ArrayList<>(stateCount);
        for (int idx = 0; idx < stateCount; idx++) {
            P5DecodeGuard.expectStructHeader(reader, "item_" + idx, P5Opcodes.TYPE_CHANGE_ITEM_LOCK_STATE);
            long oidItem = P5DecodeGuard.readSigned64(reader, "OidItem");
            boolean locked = P5DecodeGuard.readStrictBool8(reader, "IsItemLock");
            P5Messages.DateTimeWire exp = readDateTime(reader, "ItemLockExpirationTime");
            long changeType = P5DecodeGuard.readUnsigned32(reader, "LockChangeType");
            states.add(new P5Messages.ChangeItemLockState(oidItem, locked, exp, changeType));
        }
        return new P5Messages.ItemLockStateChangeListResponse(infos, states);
    }

    public static Packet encodeGetAvatarQuickSlotListResponse(P5Messages.GetAvatarQuickSlotListResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.u32(Integer.toUnsignedLong(resp.pageIndex()));
        writer.u32(Integer.toUnsignedLong(resp.countPerPage()));
        writer.u32(Integer.toUnsignedLong(resp.capacity()));

        Map<Integer, Map<Integer, Long>> outer = resp.avatarQuickSlots();
        writer.fieldTag("AvatarQuickSlots");
        writer.u16(P5Opcodes.TYPE_ASSOCIATIVE_ARRAY);
        writer.u32(outer.size());
        int outerIdx = 0;
        for (Map.Entry<Integer, Map<Integer, Long>> entry : outer.entrySet()) {
            writer.u32(Integer.toUnsignedLong(entry.getKey()));
            writer.fieldTag("item_second_" + outerIdx);
            writer.u16(P5Opcodes.TYPE_ASSOCIATIVE_ARRAY);
            Map<Integer, Long> inner = entry.getValue();
            writer.u32(inner.size());
            for (Map.Entry<Integer, Long> innerEntry : inner.entrySet()) {
                writer.u32(Integer.toUnsignedLong(innerEntry.getKey()));
                writer.u64(innerEntry.getValue());
            }
            outerIdx++;
        }
        return new Packet(P5Opcodes.S2C_GET_AVATAR_QUICK_SLOT_LIST, writer.toByteArray());
    }

    public static P5Messages.GetAvatarQuickSlotListResponse decodeGetAvatarQuickSlotListResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        int pageIndex = P5DecodeGuard.readSigned32(reader, "PageIndex");
        int countPerPage = P5DecodeGuard.readSigned32(reader, "CountPerPage");
        int capacity = P5DecodeGuard.readSigned32(reader, "Capacity");
        int outerSize = P5DecodeGuard.readBoundedContainerCount(
                reader, "AvatarQuickSlots", P5Opcodes.TYPE_ASSOCIATIVE_ARRAY, P5DecodeGuard.MAX_QUICK_SLOT_CAPACITY
        );
        Map<Integer, Map<Integer, Long>> outer = new LinkedHashMap<>();
        for (int outerIdx = 0; outerIdx < outerSize; outerIdx++) {
            int presetIndex = P5DecodeGuard.readSigned32(reader, "outerKey");
            int innerSize = P5DecodeGuard.readBoundedContainerCount(
                    reader,
                    "item_second_" + outerIdx,
                    P5Opcodes.TYPE_ASSOCIATIVE_ARRAY,
                    P5DecodeGuard.MAX_QUICK_SLOT_ITEMS
            );
            Map<Integer, Long> inner = new LinkedHashMap<>();
            for (int innerIdx = 0; innerIdx < innerSize; innerIdx++) {
                int equipPart = P5DecodeGuard.readSigned32(reader, "equipPart");
                long serial = P5DecodeGuard.readSigned64(reader, "itemSerial");
                inner.put(equipPart, serial);
            }
            outer.put(presetIndex, inner);
        }
        return new P5Messages.GetAvatarQuickSlotListResponse(result, pageIndex, countPerPage, capacity, outer);
    }

    public static Packet encodeRegistAvatarQuickSlotResponse(P5Messages.RegistAvatarQuickSlotResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.u32(Integer.toUnsignedLong(resp.index()));
        Map<Integer, Long> serials = resp.registSerialInfos();
        writer.fieldTag("RegistSerialInfos");
        writer.u16(P5Opcodes.TYPE_ASSOCIATIVE_ARRAY);
        writer.u32(serials.size());
        for (Map.Entry<Integer, Long> entry : serials.entrySet()) {
            writer.u32(Integer.toUnsignedLong(entry.getKey()));
            writer.u64(entry.getValue());
        }
        return new Packet(P5Opcodes.S2C_REGIST_AVATAR_QUICK_SLOT, writer.toByteArray());
    }

    public static P5Messages.RegistAvatarQuickSlotResponse decodeRegistAvatarQuickSlotResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        int index = P5DecodeGuard.readSigned32(reader, "Index");
        int size = P5DecodeGuard.readBoundedContainerCount(
                reader, "RegistSerialInfos", P5Opcodes.TYPE_ASSOCIATIVE_ARRAY, P5DecodeGuard.MAX_QUICK_SLOT_ITEMS
        );
        Map<Integer, Long> serials = new LinkedHashMap<>();
        for (int idx = 0; idx < size; idx++) {
            int part = P5DecodeGuard.readSigned32(reader, "part");
            long serial = P5DecodeGuard.readSigned64(reader, "serial");
            serials.put(part, serial);
        }
        return new P5Messages.RegistAvatarQuickSlotResponse(result, index, serials);
    }

    public static Packet encodeMarkingItemCollectionResponse(P5Messages.MarkingItemCollectionResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.u8(resp.isBookMark() ? 1 : 0);
        writer.u32(resp.collectionIdHash());
        return new Packet(P5Opcodes.S2C_MARKING_ITEM_COLLECTION, writer.toByteArray());
    }

    public static P5Messages.MarkingItemCollectionResponse decodeMarkingItemCollectionResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        boolean bookmarked = P5DecodeGuard.readStrictBool8(reader, "IsBookMark");
        long hash = P5DecodeGuard.readUnsigned32(reader, "CollectionIdHash");
        return new P5Messages.MarkingItemCollectionResponse(result, bookmarked, hash);
    }

    public static Packet encodeBlockingListResponse(long result, List<P5Messages.BlockingInfoWire> list) {
        PacketWriter writer = new PacketWriter();
        writer.u32(result);
        writer.fieldTag("BlockingLists");
        writer.u16(P5Opcodes.TYPE_ARRAY);
        List<P5Messages.BlockingInfoWire> items = list == null ? List.of() : list;
        writer.u32(items.size());
        for (int idx = 0; idx < items.size(); idx++) {
            P5Messages.BlockingInfoWire info = items.get(idx);
            writer.fieldTag("item_" + idx);
            writer.u16(P5Opcodes.TYPE_BLOCKING_INFO);
            writer.u64(info.oidFriendBlock());
            writer.u64(info.oidPlayer());
            writer.bytes(RoleListBuilder.wstr(info.characterName()));
            writer.bytes(RoleListBuilder.wstr(info.className()));
            writer.u32(Integer.toUnsignedLong(info.level()));
            writer.bytes(RoleListBuilder.wstr(info.memo()));
        }
        return new Packet(0x5D87, writer.toByteArray());
    }

    public static Packet encodeAddBlockingInfoResponse(P5Messages.AddBlockingInfoResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        P5Messages.BlockingInfoWire info = resp.blockingInfo();
        writer.fieldTag("BlockingInfo");
        writer.u16(P5Opcodes.TYPE_BLOCKING_INFO);
        writer.u64(info.oidFriendBlock());
        writer.u64(info.oidPlayer());
        writer.bytes(RoleListBuilder.wstr(info.characterName()));
        writer.bytes(RoleListBuilder.wstr(info.className()));
        writer.u32(Integer.toUnsignedLong(info.level()));
        writer.bytes(RoleListBuilder.wstr(info.memo()));
        return new Packet(P5Opcodes.S2C_REQUEST_ADD_BLOCKING_INFO, writer.toByteArray());
    }

    public static P5Messages.AddBlockingInfoResponse decodeAddBlockingInfoResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        P5DecodeGuard.expectStructHeader(reader, "BlockingInfo", P5Opcodes.TYPE_BLOCKING_INFO);
        long oidBlock = P5DecodeGuard.readSigned64(reader, "OidFriend_Block");
        long oidPlayer = P5DecodeGuard.readSigned64(reader, "OidPlayer");
        String charName = P5DecodeGuard.readBoundedWString(reader, "CharacterName", 0, P5DecodeGuard.MAX_CHARACTER_NAME_CHARS, false);
        String className = P5DecodeGuard.readBoundedWString(reader, "ClassName", 0, P5DecodeGuard.MAX_ID_CHARS, false);
        int level = P5DecodeGuard.readSigned32(reader, "Level");
        String memo = P5DecodeGuard.readBoundedWString(reader, "Memo", 0, P5DecodeGuard.MAX_MEMO_CHARS, true);
        return new P5Messages.AddBlockingInfoResponse(
                result,
                new P5Messages.BlockingInfoWire(oidBlock, oidPlayer, charName, className, level, memo)
        );
    }

    public static Packet encodeDeleteBlockingInfoResponse(P5Messages.DeleteBlockingInfoResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.bytes(RoleListBuilder.wstr(resp.characterName()));
        return new Packet(P5Opcodes.S2C_REQUEST_DELETE_BLOCKING_INFO, writer.toByteArray());
    }

    public static P5Messages.DeleteBlockingInfoResponse decodeDeleteBlockingInfoResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        String name = P5DecodeGuard.readBoundedWString(reader, "CharacterName", 0, P5DecodeGuard.MAX_CHARACTER_NAME_CHARS, false);
        return new P5Messages.DeleteBlockingInfoResponse(result, name);
    }

    public static Packet encodeChangeMemoResponse(P5Messages.ChangeMemoResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.bytes(RoleListBuilder.wstr(resp.characterName()));
        writer.bytes(RoleListBuilder.wstr(resp.memo()));
        return new Packet(P5Opcodes.S2C_REQUEST_CHANGE_MEMO, writer.toByteArray());
    }

    public static P5Messages.ChangeMemoResponse decodeChangeMemoResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        String name = P5DecodeGuard.readBoundedWString(reader, "CharacterName", 0, P5DecodeGuard.MAX_CHARACTER_NAME_CHARS, false);
        String memo = P5DecodeGuard.readBoundedWString(reader, "Memo", 0, P5DecodeGuard.MAX_MEMO_CHARS, true);
        return new P5Messages.ChangeMemoResponse(result, name, memo);
    }

    public static Packet encodePutGoldIntoBankResponse(P5Messages.PutGoldIntoBankResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writeDateTime(writer, "BlockExpiration", resp.blockExpiration());
        return new Packet(P5Opcodes.S2C_PUT_GOLD_INTO_BANK, writer.toByteArray());
    }

    public static P5Messages.PutGoldIntoBankResponse decodePutGoldIntoBankResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        P5Messages.DateTimeWire exp = readDateTime(reader, "BlockExpiration");
        return new P5Messages.PutGoldIntoBankResponse(result, exp);
    }

    public static Packet encodeTakeGoldOutOfBankResponse(P5Messages.TakeGoldOutOfBankResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writeDateTime(writer, "BlockExpiration", resp.blockExpiration());
        return new Packet(P5Opcodes.S2C_TAKE_GOLD_OUT_OF_BANK, writer.toByteArray());
    }

    public static P5Messages.TakeGoldOutOfBankResponse decodeTakeGoldOutOfBankResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        P5Messages.DateTimeWire exp = readDateTime(reader, "BlockExpiration");
        return new P5Messages.TakeGoldOutOfBankResponse(result, exp);
    }

    public static Packet encodeSetBankGoldResponse(P5Messages.SetBankGoldResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.bankCategory());
        writer.u32(resp.gold());
        return new Packet(P5Opcodes.S2C_SET_BANK_GOLD, writer.toByteArray());
    }

    public static P5Messages.SetBankGoldResponse decodeSetBankGoldResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long category = P5DecodeGuard.readUnsigned32(reader, "BankCategory");
        long gold = P5DecodeGuard.readUnsigned32(reader, "Gold");
        return new P5Messages.SetBankGoldResponse(category, gold);
    }

    public static Packet encodeGetWorldBossInfoResponse(P5Messages.GetWorldBossInfoResponse resp) {
        if (NativeStructuredCodec.opcodes().contains(P5Opcodes.S2C_GET_WORLD_BOSS_INFO)) {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("Index", resp.index());
            root.put("Level", resp.level());
            root.put("Weakness", resp.weakness());
            root.put("Weakness2", resp.weakness2());
            root.put("Hp", resp.hp());
            root.put("DealtDamage", resp.dealtDamage());

            Map<String, Object> finish = new LinkedHashMap<>();
            finish.put("PlayerId", resp.finishPlayer().playerId());
            finish.put("OidGuild", resp.finishPlayer().oidGuild());
            finish.put("ClassType", resp.finishPlayer().classType());
            finish.put("IsOvercome", resp.finishPlayer().isOvercome() ? 1 : 0);
            root.put("FinishPlayer", finish);

            root.put("StartTime", toDateMicros(resp.startTime()));
            root.put("EndTime", toDateMicros(resp.endTime()));
            return new Packet(
                    P5Opcodes.S2C_GET_WORLD_BOSS_INFO,
                    NativeStructuredCodec.encode(P5Opcodes.S2C_GET_WORLD_BOSS_INFO, root)
            );
        }
        PacketWriter writer = new PacketWriter();
        writer.u32(Integer.toUnsignedLong(resp.index()));
        writer.u32(Integer.toUnsignedLong(resp.level()));
        writer.u32(resp.weakness());
        writer.u32(resp.weakness2());
        writer.u64(resp.hp());
        writer.u64(resp.dealtDamage());
        writer.fieldTag("FinishPlayer");
        writer.u16(P5Opcodes.TYPE_WORLD_BOSS_PLAYER_DATA);
        writer.bytes(RoleListBuilder.wstr(resp.finishPlayer().playerId()));
        writer.u64(resp.finishPlayer().oidGuild());
        writer.u32(resp.finishPlayer().classType());
        writer.u8(resp.finishPlayer().isOvercome() ? 1 : 0);
        writeDateTime(writer, "StartTime", resp.startTime());
        writeDateTime(writer, "EndTime", resp.endTime());
        return new Packet(P5Opcodes.S2C_GET_WORLD_BOSS_INFO, writer.toByteArray());
    }

    public static P5Messages.GetWorldBossInfoResponse decodeGetWorldBossInfoResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        int index = P5DecodeGuard.readSigned32(reader, "Index");
        int level = P5DecodeGuard.readSigned32(reader, "Level");
        long weakness = P5DecodeGuard.readUnsigned32(reader, "Weakness");
        long weakness2 = P5DecodeGuard.readUnsigned32(reader, "Weakness2");
        long hp = P5DecodeGuard.readSigned64(reader, "Hp");
        long dealt = P5DecodeGuard.readSigned64(reader, "DealtDamage");
        P5DecodeGuard.expectStructHeader(reader, "FinishPlayer", P5Opcodes.TYPE_WORLD_BOSS_PLAYER_DATA);
        String playerId = P5DecodeGuard.readBoundedWString(reader, "PlayerId", 0, P5DecodeGuard.MAX_ID_CHARS, false);
        long oidGuild = P5DecodeGuard.readSigned64(reader, "OidGuild");
        long classType = P5DecodeGuard.readUnsigned32(reader, "ClassType");
        boolean isOvercome = P5DecodeGuard.readStrictBool8(reader, "IsOvercome");
        P5Messages.DateTimeWire start = readDateTime(reader, "StartTime");
        P5Messages.DateTimeWire end = readDateTime(reader, "EndTime");
        return new P5Messages.GetWorldBossInfoResponse(
                index,
                level,
                weakness,
                weakness2,
                hp,
                dealt,
                new P5Messages.WorldBossPlayerDataWire(playerId, oidGuild, classType, isOvercome),
                start,
                end
        );
    }

    public static Packet encodePressInteractiveNpcResponse(P5Messages.PressInteractiveNpcResponse resp) {
        PacketWriter writer = new PacketWriter();
        writer.u32(resp.result());
        writer.u32(resp.npcSerial());
        writer.u32(resp.activateOwner());
        return new Packet(P5Opcodes.S2C_PRESS_INTERACTIVE_NPC, writer.toByteArray());
    }

    public static P5Messages.PressInteractiveNpcResponse decodePressInteractiveNpcResponse(byte[] body)
            throws P5DecodeGuard.GuardException {
        PacketReader reader = new PacketReader(body);
        long result = P5DecodeGuard.readUnsigned32(reader, "Result");
        long npcSerial = P5DecodeGuard.readUnsigned32(reader, "NpcSerial");
        long activateOwner = P5DecodeGuard.readUnsigned32(reader, "ActivateOwner");
        return new P5Messages.PressInteractiveNpcResponse(result, npcSerial, activateOwner);
    }

    private static void writeChangItemLockInfo(
            PacketWriter writer,
            String fieldName,
            P5Messages.ChangItemLockInfo info
    ) {
        writer.fieldTag(fieldName);
        writer.u16(P5Opcodes.TYPE_CHANG_ITEM_LOCK_INFO);
        writer.u8(info.isEquiped() ? 1 : 0);
        writer.u32(info.tapIndex());
        writer.u32(info.slotIndex());
    }

    private static final LocalDateTime APPLE_EPOCH_BASE = LocalDateTime.of(1400, 1, 1, 0, 0, 0);

    private static void writeDateTime(PacketWriter writer, String fieldName, P5Messages.DateTimeWire dt) {
        writer.fieldTag(fieldName);
        writer.u16(P5Opcodes.TYPE_DATE_TIME);
        writer.u64(toDateMicros(dt));
    }

    private static P5Messages.DateTimeWire readDateTime(PacketReader reader, String fieldName)
            throws P5DecodeGuard.GuardException {
        P5DecodeGuard.expectStructHeader(reader, fieldName, P5Opcodes.TYPE_DATE_TIME);
        P5DecodeGuard.ensureMinRemaining(reader, 8, P5DecodeGuard.RejectCode.TRUNCATED_FIELD, fieldName + ".ticks");
        long micros = reader.u64();
        if (micros <= 0L) {
            return P5Messages.DateTimeWire.EPOCH;
        }
        LocalDateTime ldt = APPLE_EPOCH_BASE.plus(micros, ChronoUnit.MICROS);
        return new P5Messages.DateTimeWire(
                ldt.getYear(),
                ldt.getMonthValue(),
                ldt.getDayOfMonth(),
                ldt.getHour(),
                ldt.getMinute(),
                ldt.getSecond()
        );
    }

    private static long toDateMicros(P5Messages.DateTimeWire dt) {
        P5Messages.DateTimeWire safe = dt == null ? P5Messages.DateTimeWire.EPOCH : dt;
        int year = Math.max(1400, Math.min(9999, safe.year()));
        int month = Math.max(1, Math.min(12, safe.month()));
        int day = Math.max(1, Math.min(28, safe.day()));
        try {
            LocalDateTime target = LocalDateTime.of(
                    year,
                    month,
                    safe.day(),
                    Math.max(0, Math.min(23, safe.hour())),
                    Math.max(0, Math.min(59, safe.minute())),
                    Math.max(0, Math.min(59, safe.second()))
            );
            return Math.max(0L, ChronoUnit.MICROS.between(APPLE_EPOCH_BASE, target));
        } catch (RuntimeException ignored) {
            LocalDateTime fallback = LocalDateTime.of(year, month, day, 0, 0, 0);
            return Math.max(0L, ChronoUnit.MICROS.between(APPLE_EPOCH_BASE, fallback));
        }
    }
}
