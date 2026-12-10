package org.jfzr.protocol.p5;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

/**
 * Strongly-typed immutable wire message records for all 12 Phase 5 C2S uplinks
 * and 13 paired S2C response packets.
 */
public final class P5Messages {

    private P5Messages() {
    }

    public sealed interface C2SMessage permits
            SetAutoConsumePetFoodRequest,
            RequestItemLockStateRequest,
            GetAvatarQuickSlotListRequest,
            RegistAvatarQuickSlotRequest,
            MarkingItemCollectionRequest,
            AddBlockingInfoRequest,
            DeleteBlockingInfoRequest,
            ChangeMemoRequest,
            PutGoldIntoBankRequest,
            TakeGoldOutOfBankRequest,
            GetWorldBossInfoRequest,
            PressInteractiveNpcRequest {
        int opcode();
    }

    public record DateTimeWire(int year, int month, int day, int hour, int minute, int second) {
        public static final DateTimeWire EPOCH = new DateTimeWire(1970, 1, 1, 0, 0, 0);

        public static DateTimeWire fromEpochSeconds(long epochSeconds) {
            if (epochSeconds <= 0L) {
                return EPOCH;
            }
            ZonedDateTime dt = Instant.ofEpochSecond(epochSeconds).atZone(ZoneOffset.UTC);
            return new DateTimeWire(
                    dt.getYear(),
                    dt.getMonthValue(),
                    dt.getDayOfMonth(),
                    dt.getHour(),
                    dt.getMinute(),
                    dt.getSecond()
            );
        }
    }

    public record ChangItemLockInfo(boolean isEquiped, long tapIndex, long slotIndex) {
    }

    public record ChangeItemLockState(
            long oidItem,
            boolean isItemLock,
            DateTimeWire expirationTime,
            long lockChangeType
    ) {
    }

    public record SlotPair(int equipPart, int bagSlot) {
    }

    public record BlockingInfoWire(
            long oidFriendBlock,
            long oidPlayer,
            String characterName,
            String className,
            int level,
            String memo
    ) {
    }

    public record WorldBossPlayerDataWire(
            String playerId,
            long oidGuild,
            long classType,
            boolean isOvercome
    ) {
    }

    // --- 1. Pet Auto-Consume Food ---
    public record SetAutoConsumePetFoodRequest(String petFoodItemId) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD;
        }
    }

    public record SetAutoConsumePetFoodResponse(long result, String petFoodItemId) {
    }

    // --- 2. Item Lock State ---
    public record RequestItemLockStateRequest(
            ChangItemLockInfo itemLockInfo,
            boolean isItemLock
    ) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_REQUEST_ITEM_LOCK_STATE;
        }
    }

    public record RequestItemLockStateResponse(long result) {
    }

    public record ItemLockStateChangeListResponse(
            List<ChangItemLockInfo> itemLockInfos,
            List<ChangeItemLockState> itemLockStates
    ) {
    }

    // --- 3. Avatar QuickSlot List Query ---
    public record GetAvatarQuickSlotListRequest(int pageIndex, int countPerPage) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_GET_AVATAR_QUICK_SLOT_LIST;
        }
    }

    public record GetAvatarQuickSlotListResponse(
            long result,
            int pageIndex,
            int countPerPage,
            int capacity,
            Map<Integer, Map<Integer, Long>> avatarQuickSlots
    ) {
    }

    // --- 4. Avatar QuickSlot Register ---
    public record RegistAvatarQuickSlotRequest(
            int index,
            List<SlotPair> registSlotInfos
    ) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_REGIST_AVATAR_QUICK_SLOT;
        }
    }

    public record RegistAvatarQuickSlotResponse(
            long result,
            int index,
            Map<Integer, Long> registSerialInfos
    ) {
    }

    // --- 5. Collection Bookmark ---
    public record MarkingItemCollectionRequest(
            String collectionId,
            boolean isBookMark
    ) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_MARKING_ITEM_COLLECTION;
        }
    }

    public record MarkingItemCollectionResponse(
            long result,
            boolean isBookMark,
            long collectionIdHash
    ) {
    }

    // --- 6. Add Blocking Info ---
    public record AddBlockingInfoRequest(String characterName) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_REQUEST_ADD_BLOCKING_INFO;
        }
    }

    public record AddBlockingInfoResponse(long result, BlockingInfoWire blockingInfo) {
    }

    // --- 7. Delete Blocking Info ---
    public record DeleteBlockingInfoRequest(String characterName) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_REQUEST_DELETE_BLOCKING_INFO;
        }
    }

    public record DeleteBlockingInfoResponse(long result, String characterName) {
    }

    // --- 8. Change Friend/Block Memo ---
    public record ChangeMemoRequest(String characterName, String memo) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_REQUEST_CHANGE_MEMO;
        }
    }

    public record ChangeMemoResponse(long result, String characterName, String memo) {
    }

    // --- 9 & 10. Bank Gold Deposit / Withdrawal ---
    public record PutGoldIntoBankRequest(long bankCategory, long gold) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_PUT_GOLD_INTO_BANK;
        }
    }

    public record PutGoldIntoBankResponse(long result, DateTimeWire blockExpiration) {
    }

    public record TakeGoldOutOfBankRequest(long bankCategory, long gold) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_TAKE_GOLD_OUT_OF_BANK;
        }
    }

    public record TakeGoldOutOfBankResponse(long result, DateTimeWire blockExpiration) {
    }

    public record SetBankGoldResponse(long bankCategory, long gold) {
    }

    // --- 11. World Boss Info ---
    public record GetWorldBossInfoRequest() implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_GET_WORLD_BOSS_INFO;
        }
    }

    public record GetWorldBossInfoResponse(
            int index,
            int level,
            long weakness,
            long weakness2,
            long hp,
            long dealtDamage,
            WorldBossPlayerDataWire finishPlayer,
            DateTimeWire startTime,
            DateTimeWire endTime
    ) {
    }

    // --- 12. Stage Interactive NPC ---
    public record PressInteractiveNpcRequest(long serial) implements C2SMessage {
        @Override
        public int opcode() {
            return P5Opcodes.C2S_PRESS_INTERACTIVE_NPC;
        }
    }

    public record PressInteractiveNpcResponse(
            long result,
            long npcSerial,
            long activateOwner
    ) {
    }
}
