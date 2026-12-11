package org.jfzr.protocol.p5;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Phase 5 (S03) verified native client-server opcodes extracted via read-only
 * PE32/RTTI/vtable analysis of JFZR.exe and allmCommonDLL_NoOpt.dll.
 */
public final class P5Opcodes {

    // 1. Pet System: ToServer/FromServer::InventorySystem::RequestSetAutoConsumePetFood
    public static final int C2S_SET_AUTO_CONSUME_PET_FOOD = 0xC452; // 50258
    public static final int S2C_SET_AUTO_CONSUME_PET_FOOD = 0xE215; // 57877

    // 2. Inventory Item Lock System: RequestItemLockState & ItemLockStateChangeList
    public static final int C2S_REQUEST_ITEM_LOCK_STATE = 0x3213;   // 12819
    public static final int S2C_REQUEST_ITEM_LOCK_STATE = 0xECA2;   // 60578
    public static final int S2C_ITEM_LOCK_STATE_CHANGE_LIST = 0xC652; // 50770

    // 3. Avatar QuickSlot Query: GetAvatarQuickSlotList
    public static final int C2S_GET_AVATAR_QUICK_SLOT_LIST = 0x0F06; // 3846
    public static final int S2C_GET_AVATAR_QUICK_SLOT_LIST = 0x0FBB; // 4027

    // 4. Avatar QuickSlot Save: RegistAvatarQuickSlot
    public static final int C2S_REGIST_AVATAR_QUICK_SLOT = 0x2483;  // 9347
    public static final int S2C_REGIST_AVATAR_QUICK_SLOT = 0x9031;  // 36913

    // 5. Item Collection Bookmark: CollectionSystem::MarkingItemCollection
    public static final int C2S_MARKING_ITEM_COLLECTION = 0x12A6;   // 4774
    public static final int S2C_MARKING_ITEM_COLLECTION = 0x16D2;   // 5842

    // 6. Social Blocklist Add: FriendSystem::RequestAddBlockingInfo
    public static final int C2S_REQUEST_ADD_BLOCKING_INFO = 0xF391; // 62353
    public static final int S2C_REQUEST_ADD_BLOCKING_INFO = 0x784B; // 30795

    // 7. Social Blocklist Remove: FriendSystem::RequestDeleteBlockingInfo
    public static final int C2S_REQUEST_DELETE_BLOCKING_INFO = 0x2A79; // 10873
    public static final int S2C_REQUEST_DELETE_BLOCKING_INFO = 0x5379; // 21369

    // 8. Social Friend/Block Memo Update: FriendSystem::RequestChangeMemo
    public static final int C2S_REQUEST_CHANGE_MEMO = 0xE95A;       // 59738
    public static final int S2C_REQUEST_CHANGE_MEMO = 0x798A;       // 31114

    // 9. Bank Gold Deposit: BankSystem::PutGoldIntoBank + SetBankGold
    public static final int C2S_PUT_GOLD_INTO_BANK = 0xA1F5;        // 41461
    public static final int S2C_PUT_GOLD_INTO_BANK = 0x36F4;        // 14068
    public static final int S2C_SET_BANK_GOLD = 0x9566;             // 38246

    // 10. Bank Gold Withdrawal: BankSystem::TakeGoldOutOfBank
    public static final int C2S_TAKE_GOLD_OUT_OF_BANK = 0xBD4D;     // 48461
    public static final int S2C_TAKE_GOLD_OUT_OF_BANK = 0x6724;     // 26404

    // 11. World Boss Rank & Progress Query: RankSystem::GetWorldBossInfo
    public static final int C2S_GET_WORLD_BOSS_INFO = 0xC356;       // 50006
    public static final int S2C_GET_WORLD_BOSS_INFO = 0xD479;       // 54393

    // 12. Stage/Village Interactive Mechanism Activation: ActorSystem::PressInteractiveNpc
    public static final int C2S_PRESS_INTERACTIVE_NPC = 0x29DD;     // 10717
    public static final int S2C_PRESS_INTERACTIVE_NPC = 0x64E7;     // 25831

    // Native AllM::Serializer::ISerializable 16-bit type tags (OpcodeHash.hash16)
    public static final int TYPE_ARRAY = 14652;                  // "array"
    public static final int TYPE_ASSOCIATIVE_ARRAY = 52878;      // "associative_array"
    public static final int TYPE_PAIR = 45978;                   // "pair"
    public static final int TYPE_DATE_TIME = 30425;              // "Apple::DateTime"
    public static final int TYPE_CHANG_ITEM_LOCK_INFO = 49322;   // "Apple::ChangItemLockInfo"
    public static final int TYPE_CHANGE_ITEM_LOCK_STATE = 10182; // "Apple::ChangeItemLockState"
    public static final int TYPE_BLOCKING_INFO = 25601;          // "Apple::BlockingInfo"
    public static final int TYPE_WORLD_BOSS_PLAYER_DATA = 27667; // "Apple::WorldBossPlayerData"

    // Native result codes observed in FromServer handlers
    public static final long RESULT_OK = 0L;
    public static final long RESULT_INVALID_PARAMETER = 1L;
    public static final long RESULT_NOT_FOUND = 2L;
    public static final long RESULT_INSUFFICIENT_FUNDS = 3L;
    public static final long RESULT_LIMIT_EXCEEDED = 4L;
    public static final long RESULT_ALREADY_EXISTS = 5L;
    public static final long RESULT_UNAUTHORIZED_STATE = 6L;

    private static final Set<Integer> SUPPORTED_UPLINK_OPCODES;

    static {
        Set<Integer> codes = new LinkedHashSet<>();
        codes.add(C2S_SET_AUTO_CONSUME_PET_FOOD);
        codes.add(C2S_REQUEST_ITEM_LOCK_STATE);
        codes.add(C2S_GET_AVATAR_QUICK_SLOT_LIST);
        codes.add(C2S_REGIST_AVATAR_QUICK_SLOT);
        codes.add(C2S_MARKING_ITEM_COLLECTION);
        codes.add(C2S_REQUEST_ADD_BLOCKING_INFO);
        codes.add(C2S_REQUEST_DELETE_BLOCKING_INFO);
        codes.add(C2S_REQUEST_CHANGE_MEMO);
        codes.add(C2S_PUT_GOLD_INTO_BANK);
        codes.add(C2S_TAKE_GOLD_OUT_OF_BANK);
        codes.add(C2S_GET_WORLD_BOSS_INFO);
        codes.add(C2S_PRESS_INTERACTIVE_NPC);
        SUPPORTED_UPLINK_OPCODES = Collections.unmodifiableSet(codes);
    }

    private P5Opcodes() {
    }

    public static Set<Integer> supportedUplinkOpcodes() {
        return SUPPORTED_UPLINK_OPCODES;
    }

    public static boolean isSupportedUplink(int opcode) {
        return SUPPORTED_UPLINK_OPCODES.contains(opcode & 0xFFFF);
    }
}
