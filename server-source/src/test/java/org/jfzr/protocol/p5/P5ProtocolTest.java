package org.jfzr.protocol.p5;

import org.jfzr.feature.p5.P5ProtocolRouter;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end round-trip wire codec, defensive bounds guard, session state-machine,
 * and SQLite persistence unit test suite for all 12 Phase 5 C2S uplinks.
 */
public final class P5ProtocolTest {

    private static final AtomicInteger ASSERTIONS = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        testNativeTypeTagHashes();
        testRoundTripCodecsAndCrc16();
        testDefensiveDecodeGuards();
        testEndToEndPersistenceAndSecurity();
        System.out.println("P5ProtocolTest PASS (" + ASSERTIONS.get() + " assertions)");
    }

    private static void testNativeTypeTagHashes() {
        assertEquals(P5Opcodes.TYPE_ARRAY, OpcodeHash.hash16("array"), "array tag");
        assertEquals(P5Opcodes.TYPE_ASSOCIATIVE_ARRAY, OpcodeHash.hash16("associative_array"), "associative_array tag");
        assertEquals(P5Opcodes.TYPE_PAIR, OpcodeHash.hash16("pair"), "pair tag");
        assertEquals(P5Opcodes.TYPE_DATE_TIME, OpcodeHash.hash16("Apple::DateTime"), "DateTime tag");
        assertEquals(P5Opcodes.TYPE_CHANG_ITEM_LOCK_INFO, OpcodeHash.hash16("Apple::ChangItemLockInfo"), "ChangItemLockInfo tag");
        assertEquals(P5Opcodes.TYPE_CHANGE_ITEM_LOCK_STATE, OpcodeHash.hash16("Apple::ChangeItemLockState"), "ChangeItemLockState tag");
        assertEquals(P5Opcodes.TYPE_BLOCKING_INFO, OpcodeHash.hash16("Apple::BlockingInfo"), "BlockingInfo tag");
        assertEquals(P5Opcodes.TYPE_WORLD_BOSS_PLAYER_DATA, OpcodeHash.hash16("Apple::WorldBossPlayerData"), "WorldBossPlayerData tag");
        assertEquals(12, P5ProtocolRouter.supportedOpcodes().size(), "12 supported P5 C2S opcodes");
    }

    private static void testRoundTripCodecsAndCrc16() throws Exception {
        List<P5Messages.C2SMessage> samples = List.of(
                new P5Messages.SetAutoConsumePetFoodRequest("PetFood_Deluxe_01"),
                new P5Messages.RequestItemLockStateRequest(new P5Messages.ChangItemLockInfo(true, 0L, 0L), true),
                new P5Messages.GetAvatarQuickSlotListRequest(0, 8),
                new P5Messages.RegistAvatarQuickSlotRequest(2, List.of(new P5Messages.SlotPair(1, 2), new P5Messages.SlotPair(2, 5))),
                new P5Messages.MarkingItemCollectionRequest("Sub_Normal_Character", true),
                new P5Messages.AddBlockingInfoRequest("ShadowBlade"),
                new P5Messages.DeleteBlockingInfoRequest("ShadowBlade"),
                new P5Messages.ChangeMemoRequest("ShadowBlade", "PvP Sparring Partner"),
                new P5Messages.PutGoldIntoBankRequest(0L, 125_000L),
                new P5Messages.TakeGoldOutOfBankRequest(0L, 50_000L),
                new P5Messages.GetWorldBossInfoRequest(),
                new P5Messages.PressInteractiveNpcRequest(4096L)
        );

        int seq = 1;
        for (P5Messages.C2SMessage msg : samples) {
            Packet rawPkt = P5PacketCodec.encodeC2S(msg, null);
            P5DecodeGuard.ValidationResult rawRes = P5ProtocolRouter.validateFrame(rawPkt.opcode(), rawPkt.body());
            assertTrue(rawRes.valid(), "Raw decode valid for opcode " + msg.opcode());
            assertEquals(msg, rawRes.decoded(), "Raw round-trip equality for opcode " + msg.opcode());

            Packet crcPkt = P5PacketCodec.encodeC2S(msg, seq++);
            P5DecodeGuard.ValidationResult crcRes = P5ProtocolRouter.validateFrame(crcPkt.opcode(), crcPkt.body());
            assertTrue(crcRes.valid(), "CRC-16 trailer decode valid for opcode " + msg.opcode());
            assertEquals(msg, crcRes.decoded(), "CRC-16 round-trip equality for opcode " + msg.opcode());

            byte[] corrupted = crcPkt.body().clone();
            corrupted[corrupted.length - 1] ^= 0x01;
            P5DecodeGuard.ValidationResult badCrc = P5ProtocolRouter.validateFrame(crcPkt.opcode(), corrupted);
            assertTrue(!badCrc.valid(), "Corrupted CRC-16 must fail");
            assertEquals(P5DecodeGuard.RejectCode.BAD_ENVELOPE_CHECKSUM, badCrc.code(), "Expected BAD_ENVELOPE_CHECKSUM");
        }
    }

    private static void testDefensiveDecodeGuards() {
        // 1. Null payload
        assertEquals(
                P5DecodeGuard.RejectCode.NULL_PAYLOAD,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD, null).code(),
                "Null payload rejected"
        );

        // 2. Unsupported opcode
        assertEquals(
                P5DecodeGuard.RejectCode.UNSUPPORTED_OPCODE,
                P5ProtocolRouter.validateFrame(0xFFFF, new byte[0]).code(),
                "Unsupported opcode rejected"
        );

        // 3. Oversized payload (> 2048 B)
        assertEquals(
                P5DecodeGuard.RejectCode.PAYLOAD_TOO_LARGE,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_GET_WORLD_BOSS_INFO, new byte[2049]).code(),
                "Oversized payload rejected"
        );

        // 4. Zero-length truncated frame on mandatory wstring packet
        assertEquals(
                P5DecodeGuard.RejectCode.PAYLOAD_TOO_SHORT,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD, new byte[0]).code(),
                "0-byte truncated payload rejected"
        );

        // 5. UTF-16LE zero unitsWithNull (missing NUL count)
        assertEquals(
                P5DecodeGuard.RejectCode.MALFORMED_UTF16,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD, new byte[]{0, 0}).code(),
                "UTF-16LE length 0 rejected"
        );

        // 6. UTF-16LE odd byte count truncation
        assertEquals(
                P5DecodeGuard.RejectCode.MALFORMED_UTF16,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD, new byte[]{3, 0, 'A', 0, 'B'}).code(),
                "Odd UTF-16LE truncated bytes rejected"
        );

        // 7. UTF-16LE missing NUL terminator
        assertEquals(
                P5DecodeGuard.RejectCode.MALFORMED_UTF16,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD, new byte[]{2, 0, 'A', 0, 'B', 0}).code(),
                "Missing NUL terminator rejected"
        );

        // 8. UTF-16LE unpaired high surrogate 0xD800
        assertEquals(
                P5DecodeGuard.RejectCode.MALFORMED_UTF16,
                P5ProtocolRouter.validateFrame(
                        P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD,
                        new byte[]{2, 0, 0x00, (byte) 0xD8, 0, 0}
                ).code(),
                "Unpaired surrogate rejected"
        );

        // 9. Embedded NUL injection inside string body
        assertEquals(
                P5DecodeGuard.RejectCode.EMBEDDED_NUL_OR_CONTROL,
                P5ProtocolRouter.validateFrame(
                        P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD,
                        new byte[]{3, 0, 'A', 0, 0, 0, 0, 0}
                ).code(),
                "Embedded NUL rejected"
        );

        // 10. Oversized string length prefix attack (e.g. 5000 chars)
        PacketWriter overStr = new PacketWriter();
        overStr.u16(5001);
        assertEquals(
                P5DecodeGuard.RejectCode.OVERSIZED_STRING,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_SET_AUTO_CONSUME_PET_FOOD, overStr.toByteArray()).code(),
                "Oversized UTF-16LE string prefix rejected before allocation"
        );

        // 11. Negative container element count (0xFFFFFFFF) on RegistAvatarQuickSlot
        PacketWriter negArr = new PacketWriter();
        negArr.u32(0L);
        negArr.fieldTag("RegistSlotInfos");
        negArr.u16(P5Opcodes.TYPE_ARRAY);
        negArr.u32(0xFFFFFFFFL);
        assertEquals(
                P5DecodeGuard.RejectCode.NEGATIVE_OR_OVERSIZED_CONTAINER,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_REGIST_AVATAR_QUICK_SLOT, negArr.toByteArray()).code(),
                "Negative array count rejected"
        );

        // 12. Oversized container count (0x7FFFFFFF) on RegistAvatarQuickSlot
        PacketWriter hugeArr = new PacketWriter();
        hugeArr.u32(0L);
        hugeArr.fieldTag("RegistSlotInfos");
        hugeArr.u16(P5Opcodes.TYPE_ARRAY);
        hugeArr.u32(0x7FFFFFFFL);
        assertEquals(
                P5DecodeGuard.RejectCode.NEGATIVE_OR_OVERSIZED_CONTAINER,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_REGIST_AVATAR_QUICK_SLOT, hugeArr.toByteArray()).code(),
                "Huge array count rejected without OOM"
        );

        // 13. Wrong struct fieldTag on RequestItemLockState
        PacketWriter badField = new PacketWriter();
        badField.u16(0x1234);
        badField.u16(P5Opcodes.TYPE_CHANG_ITEM_LOCK_INFO);
        badField.u8(1);
        badField.u32(0L);
        badField.u32(0L);
        badField.u8(1);
        assertEquals(
                P5DecodeGuard.RejectCode.WRONG_FIELD_TAG,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_REQUEST_ITEM_LOCK_STATE, badField.toByteArray()).code(),
                "Wrong field tag rejected"
        );

        // 14. Wrong struct typeTag on RequestItemLockState
        PacketWriter badType = new PacketWriter();
        badType.fieldTag("ItemLockInfo");
        badType.u16(0x9999);
        badType.u8(1);
        badType.u32(0L);
        badType.u32(0L);
        badType.u8(1);
        assertEquals(
                P5DecodeGuard.RejectCode.WRONG_TYPE_TAG,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_REQUEST_ITEM_LOCK_STATE, badType.toByteArray()).code(),
                "Wrong type tag rejected"
        );

        // 15. Invalid bool8 value (2)
        PacketWriter badBool = new PacketWriter();
        badBool.fieldTag("ItemLockInfo");
        badBool.u16(P5Opcodes.TYPE_CHANG_ITEM_LOCK_INFO);
        badBool.u8(2);
        badBool.u32(0L);
        badBool.u32(0L);
        badBool.u8(1);
        assertEquals(
                P5DecodeGuard.RejectCode.VALUE_OUT_OF_RANGE,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_REQUEST_ITEM_LOCK_STATE, badBool.toByteArray()).code(),
                "Non-boolean bool8 rejected"
        );

        // 16. Trailing garbage bytes (e.g. 2 trailing bytes instead of 0 or valid 3-byte CRC trailer)
        assertEquals(
                P5DecodeGuard.RejectCode.TRAILING_BYTES,
                P5ProtocolRouter.validateFrame(P5Opcodes.C2S_GET_WORLD_BOSS_INFO, new byte[]{1, 2}).code(),
                "Unexpected trailing bytes rejected"
        );
    }

    private static void testEndToEndPersistenceAndSecurity() throws Exception {
        try (P5TestFixture fx = P5TestFixture.create()) {
            P5ProtocolRouter.resetTelemetry();

            // A. Unauthenticated session attempt MUST be blocked with zero S2C output and zero DB mutation
            Packet unauthDeposit = P5PacketCodec.encodeC2S(new P5Messages.PutGoldIntoBankRequest(0L, 10_000L), 1);
            assertTrue(P5ProtocolRouter.handle(fx.context(), fx.unauthSession(), unauthDeposit), "Handled P5 opcode");
            assertEquals(0, fx.drainUnauthPackets().size(), "Unauth session receives 0 packets");
            assertEquals(1L, P5ProtocolRouter.unauthBlockedCount(), "Unauth counter incremented");

            // B. Cross-account character spoofing attempt (accountId 101 claiming characterId 2001 owned by 202)
            Session spoofed = new Session("spoof-1", fx.unauthChannel(), fx.authSession().stage());
            spoofed.accountId(101L);
            spoofed.characterId(2001);
            assertTrue(P5ProtocolRouter.handle(fx.context(), spoofed, unauthDeposit), "Spoofed session intercepted");
            assertEquals(0, fx.drainUnauthPackets().size(), "Spoofed session receives 0 packets");
            assertEquals(2L, P5ProtocolRouter.unauthBlockedCount(), "Spoofed session blocked");

            // C. Missing 3-byte [seq, crc16] trailer MUST be rejected on live P5ProtocolRouter.handle path
            Packet rawNoTrailer = P5PacketCodec.encodeC2S(new P5Messages.GetWorldBossInfoRequest(), null);
            long prevGuardRejects = P5ProtocolRouter.guardRejectedCount();
            assertTrue(P5ProtocolRouter.handle(fx.context(), fx.authSession(), rawNoTrailer), "Raw uplink intercepted");
            assertEquals(0, fx.drainAuthPackets().size(), "Raw uplink without CRC trailer receives 0 packets");
            assertEquals(prevGuardRejects + 1L, P5ProtocolRouter.guardRejectedCount(), "Guard rejected missing CRC trailer");

            // --- 1. Pet Auto-Consume Food (0xC452 -> 0xE215) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.SetAutoConsumePetFoodRequest("PetFood_Meat_03"), 2)
            ), "P5-01 handled");
            List<Packet> petOut = fx.drainAuthPackets();
            assertEquals(1, petOut.size(), "P5-01 emits 1 S2C packet");
            assertEquals(P5Opcodes.S2C_SET_AUTO_CONSUME_PET_FOOD, petOut.get(0).opcode(), "P5-01 S2C opcode");
            P5Messages.SetAutoConsumePetFoodResponse petResp =
                    P5PacketCodec.decodeSetAutoConsumePetFoodResponse(petOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, petResp.result(), "P5-01 result OK");
            assertEquals("PetFood_Meat_03", petResp.petFoodItemId(), "P5-01 echoed itemId");
            assertEquals("PetFood_Meat_03", querySingleString(
                    fx, "SELECT pet_food_item_id FROM p5_pet_auto_food WHERE character_id = 1001"
            ), "P5-01 persisted in SQLite");

            // --- 2. Item Lock State (0x3213 -> 0xECA2 + 0xC652) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(
                            new P5Messages.RequestItemLockStateRequest(
                                    new P5Messages.ChangItemLockInfo(true, 0L, 0L), true
                            ),
                            3
                    )
            ), "P5-02 handled");
            List<Packet> lockOut = fx.drainAuthPackets();
            assertEquals(2, lockOut.size(), "P5-02 emits 2 S2C packets");
            assertEquals(P5Opcodes.S2C_REQUEST_ITEM_LOCK_STATE, lockOut.get(0).opcode(), "P5-02 ack opcode");
            assertEquals(P5Opcodes.S2C_ITEM_LOCK_STATE_CHANGE_LIST, lockOut.get(1).opcode(), "P5-02 delta list opcode");
            assertEquals(
                    P5Opcodes.RESULT_OK,
                    P5PacketCodec.decodeRequestItemLockStateResponse(lockOut.get(0).body()).result(),
                    "P5-02 lock result OK"
            );
            P5Messages.ItemLockStateChangeListResponse delta =
                    P5PacketCodec.decodeItemLockStateChangeList(lockOut.get(1).body());
            long expectedWeaponOid = (12L << 32) | 9001L;
            assertEquals(expectedWeaponOid, delta.itemLockStates().get(0).oidItem(), "P5-02 weapon 64-bit OID");
            assertTrue(delta.itemLockStates().get(0).isItemLock(), "P5-02 locked=true");
            try (java.sql.Connection c = fx.database().openReadOnly()) {
                assertTrue(org.jfzr.feature.p5.P5FeatureService.isItemLocked(c, 1001L, 501L), "P5-02 locked guard detects weapon 501");
                assertTrue(!org.jfzr.feature.p5.P5FeatureService.isItemLocked(c, 1001L, 502L), "P5-02 unlocked armor 502 remains editable");
            }

            // --- 3 & 4. RegistAvatarQuickSlot (0x2483 -> 0x9031) & GetAvatarQuickSlotList (0x0F06 -> 0x0FBB) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(
                            new P5Messages.RegistAvatarQuickSlotRequest(
                                    1,
                                    List.of(new P5Messages.SlotPair(1, 2), new P5Messages.SlotPair(2, 5))
                            ),
                            4
                    )
            ), "P5-04 handled");
            List<Packet> regQsOut = fx.drainAuthPackets();
            assertEquals(1, regQsOut.size(), "P5-04 emits 1 S2C packet");
            P5Messages.RegistAvatarQuickSlotResponse regResp =
                    P5PacketCodec.decodeRegistAvatarQuickSlotResponse(regQsOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, regResp.result(), "P5-04 result OK");
            assertEquals((15L << 32) | 9101L, regResp.registSerialInfos().get(1), "P5-04 part 1 serial");
            assertEquals((15L << 32) | 9102L, regResp.registSerialInfos().get(2), "P5-04 part 2 serial");

            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.GetAvatarQuickSlotListRequest(0, 8), 5)
            ), "P5-03 handled");
            List<Packet> listQsOut = fx.drainAuthPackets();
            assertEquals(1, listQsOut.size(), "P5-03 emits 1 S2C packet");
            P5Messages.GetAvatarQuickSlotListResponse listResp =
                    P5PacketCodec.decodeGetAvatarQuickSlotListResponse(listQsOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, listResp.result(), "P5-03 result OK");
            assertEquals(2, listResp.avatarQuickSlots().get(1).size(), "P5-03 preset 1 contains 2 parts");

            // --- 5. MarkingItemCollection (0x12A6 -> 0x16D2) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.MarkingItemCollectionRequest("Sub_Normal_Character", true), 6)
            ), "P5-05 handled");
            List<Packet> colOut = fx.drainAuthPackets();
            assertEquals(1, colOut.size(), "P5-05 emits 1 S2C packet");
            P5Messages.MarkingItemCollectionResponse colResp =
                    P5PacketCodec.decodeMarkingItemCollectionResponse(colOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, colResp.result(), "P5-05 result OK");
            assertEquals(
                    Integer.toUnsignedLong(ItemHash.of("Sub_Normal_Character")),
                    colResp.collectionIdHash(),
                    "P5-05 hash matches ItemHash"
            );

            // --- 6, 7, 8. Friend/Social Blocklist & Memo (0xF391, 0xE95A, 0x2A79) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.AddBlockingInfoRequest("ShadowBlade"), 7)
            ), "P5-06 handled");
            List<Packet> addBlkOut = fx.drainAuthPackets();
            P5Messages.AddBlockingInfoResponse addBlkResp =
                    P5PacketCodec.decodeAddBlockingInfoResponse(addBlkOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, addBlkResp.result(), "P5-06 result OK");
            assertEquals("ShadowBlade", addBlkResp.blockingInfo().characterName(), "P5-06 blocked name");
            assertEquals("F_WARRIOR", addBlkResp.blockingInfo().className(), "P5-06 resolved class_code");
            assertEquals(70, addBlkResp.blockingInfo().level(), "P5-06 resolved level");

            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.ChangeMemoRequest("ShadowBlade", "Arena rival #1"), 8)
            ), "P5-08 handled");
            List<Packet> memoOut = fx.drainAuthPackets();
            P5Messages.ChangeMemoResponse memoResp =
                    P5PacketCodec.decodeChangeMemoResponse(memoOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, memoResp.result(), "P5-08 result OK");
            assertEquals("Arena rival #1", memoResp.memo(), "P5-08 memo echoed");
            assertEquals("Arena rival #1", querySingleString(
                    fx, "SELECT memo FROM p5_social_block_list WHERE character_id = 1001 AND target_name = 'ShadowBlade'"
            ), "P5-08 synced blocklist memo");
            var loadedBlocks = org.jfzr.feature.p5.P5FeatureService.loadBlockingList(fx.database(), 1001);
            assertEquals(1, loadedBlocks.size(), "P5-06/0x5D87 blocklist query returns persisted entry");
            assertEquals("ShadowBlade", loadedBlocks.get(0).characterName(), "P5-06/0x5D87 blocklist entry name");
            assertEquals("Arena rival #1", loadedBlocks.get(0).memo(), "P5-06/0x5D87 blocklist entry memo");
            byte[] emptyWire = P5PacketCodec.encodeBlockingListResponse(0L, List.of()).body();
            byte[] absentWire = NativeStructuredCodec.encode(0x5D87, NativeStructuredCodec.absentState(0x5D87));
            assertTrue(java.util.Arrays.equals(emptyWire, absentWire), "0x5D87 empty wire matches NativeStructuredCodec absentState");

            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.DeleteBlockingInfoRequest("ShadowBlade"), 9)
            ), "P5-07 handled");
            List<Packet> delBlkOut = fx.drainAuthPackets();
            P5Messages.DeleteBlockingInfoResponse delBlkResp =
                    P5PacketCodec.decodeDeleteBlockingInfoResponse(delBlkOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, delBlkResp.result(), "P5-07 delete result OK");

            // --- 9 & 10. PutGoldIntoBank (0xA1F5) & TakeGoldOutOfBank (0xBD4D) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.PutGoldIntoBankRequest(0L, 200_000L), 10)
            ), "P5-09 handled");
            List<Packet> putGoldOut = fx.drainAuthPackets();
            assertEquals(3, putGoldOut.size(), "P5-09 emits PutGoldIntoBank + SetBankGold + GoldSender");
            assertEquals(
                    P5Opcodes.RESULT_OK,
                    P5PacketCodec.decodePutGoldIntoBankResponse(putGoldOut.get(0).body()).result(),
                    "P5-09 result OK"
            );
            assertEquals(
                    200_000L,
                    P5PacketCodec.decodeSetBankGoldResponse(putGoldOut.get(1).body()).gold(),
                    "P5-09 bank gold = 200,000"
            );
            assertEquals(300_000L, querySingleLong(
                    fx, "SELECT gold FROM game_character WHERE id = 1001"
            ), "P5-09 wallet deducted to 300,000");

            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.TakeGoldOutOfBankRequest(0L, 75_000L), 11)
            ), "P5-10 handled");
            List<Packet> takeGoldOut = fx.drainAuthPackets();
            assertEquals(3, takeGoldOut.size(), "P5-10 emits TakeGoldOutOfBank + SetBankGold + GoldSender");
            assertEquals(
                    P5Opcodes.RESULT_OK,
                    P5PacketCodec.decodeTakeGoldOutOfBankResponse(takeGoldOut.get(0).body()).result(),
                    "P5-10 result OK"
            );
            assertEquals(
                    125_000L,
                    P5PacketCodec.decodeSetBankGoldResponse(takeGoldOut.get(1).body()).gold(),
                    "P5-10 bank gold = 125,000"
            );
            assertEquals(375_000L, querySingleLong(
                    fx, "SELECT gold FROM game_character WHERE id = 1001"
            ), "P5-10 wallet credited to 375,000");

            // Over-withdrawal attempt must fail atomically without modifying balances
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.TakeGoldOutOfBankRequest(0L, 999_999L), 12)
            ), "P5-10 over-withdrawal handled");
            List<Packet> failWithdrawOut = fx.drainAuthPackets();
            assertEquals(1, failWithdrawOut.size(), "Failed withdrawal emits only error ack");
            assertEquals(
                    P5Opcodes.RESULT_INSUFFICIENT_FUNDS,
                    P5PacketCodec.decodeTakeGoldOutOfBankResponse(failWithdrawOut.get(0).body()).result(),
                    "Insufficient funds code returned"
            );
            assertEquals(375_000L, querySingleLong(
                    fx, "SELECT gold FROM game_character WHERE id = 1001"
            ), "Wallet unchanged after failed withdrawal");

            // --- 11. GetWorldBossInfo (0xC356 -> 0xD479) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.GetWorldBossInfoRequest(), 13)
            ), "P5-11 handled");
            List<Packet> bossOut = fx.drainAuthPackets();
            assertEquals(1, bossOut.size(), "P5-11 emits 1 S2C packet");
            assertEquals(P5Opcodes.S2C_GET_WORLD_BOSS_INFO, bossOut.get(0).opcode(), "P5-11 S2C opcode");
            P5Messages.GetWorldBossInfoResponse bossResp =
                    P5PacketCodec.decodeGetWorldBossInfoResponse(bossOut.get(0).body());
            assertEquals(1, bossResp.index(), "P5-11 season index");
            assertEquals(75, bossResp.level(), "P5-11 boss level");
            if (NativeStructuredCodec.opcodes().contains(P5Opcodes.S2C_GET_WORLD_BOSS_INFO)) {
                Map<String, Object> decodedStructured =
                        NativeStructuredCodec.decode(P5Opcodes.S2C_GET_WORLD_BOSS_INFO, bossOut.get(0).body()).values();
                assertEquals(75, ((Number) decodedStructured.get("Level")).intValue(), "NativeStructuredCodec cross-check");
            }

            // --- 12. PressInteractiveNpc (0x29DD -> 0x64E7) ---
            assertTrue(P5ProtocolRouter.handle(
                    fx.context(),
                    fx.authSession(),
                    P5PacketCodec.encodeC2S(new P5Messages.PressInteractiveNpcRequest(8801L), 14)
            ), "P5-12 handled");
            List<Packet> npcOut = fx.drainAuthPackets();
            assertEquals(1, npcOut.size(), "P5-12 emits 1 S2C packet");
            P5Messages.PressInteractiveNpcResponse npcResp =
                    P5PacketCodec.decodePressInteractiveNpcResponse(npcOut.get(0).body());
            assertEquals(P5Opcodes.RESULT_OK, npcResp.result(), "P5-12 result OK");
            assertEquals(8801L, npcResp.npcSerial(), "P5-12 echoed serial");
            assertEquals(77001L, npcResp.activateOwner(), "P5-12 owner playerSerial");
            assertEquals(1L, querySingleLong(
                    fx, "SELECT press_count FROM p5_stage_interactive_npcs WHERE character_id = 1001 AND npc_serial = 8801"
            ), "P5-12 press_count persisted");

            assertEquals(0L, P5ProtocolRouter.errorCount(), "Zero router internal errors");
        }
    }

    private static String querySingleString(P5TestFixture fx, String sql) throws Exception {
        try (java.sql.Connection conn = fx.database().open();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "Expected row for query: " + sql);
            return rs.getString(1);
        }
    }

    private static long querySingleLong(P5TestFixture fx, String sql) throws Exception {
        try (java.sql.Connection conn = fx.database().open();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "Expected row for query: " + sql);
            return rs.getLong(1);
        }
    }

    private static void assertTrue(boolean condition, String label) {
        ASSERTIONS.incrementAndGet();
        if (!condition) {
            throw new AssertionError("Assertion failed: " + label);
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        ASSERTIONS.incrementAndGet();
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed [" + label + "]: expected <" + expected + "> but got <" + actual + ">");
        }
    }
}
