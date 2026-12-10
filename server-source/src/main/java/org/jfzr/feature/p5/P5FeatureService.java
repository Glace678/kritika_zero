package org.jfzr.feature.p5;

import org.jfzr.data.Database;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.p5.P5DecodeGuard;
import org.jfzr.protocol.p5.P5Messages;
import org.jfzr.protocol.p5.P5Opcodes;
import org.jfzr.protocol.p5.P5PacketCodec;
import org.jfzr.session.Session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * SQLite-backed business processor for all 12 Phase 5 C2S uplinks.
 * Enforces character ownership, transactional consistency, integer overflow prevention,
 * and native FromServer S2C packet emission.
 */
public final class P5FeatureService {

    public static final int DEFAULT_QUICK_SLOT_CAPACITY = 8;
    public static final int MAX_BLOCKLIST_ENTRIES = 100;
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");

    private record OwnedCharacter(
            int id,
            long accountId,
            String name,
            int classId,
            int level,
            long gold
    ) {
    }

    private P5FeatureService() {
    }

    public static boolean dispatchAuthenticated(
            GameContext context,
            Session session,
            P5Messages.C2SMessage message
    ) throws SQLException {
        Database database = context.database();
        P5FeatureSchema.ensureSchema(database);

        synchronized (database) {
            try (Connection conn = database.open()) {
            OwnedCharacter actor = loadOwnedCharacter(conn, session);
            if (actor == null) {
                return false;
            }

            switch (message) {
                case P5Messages.SetAutoConsumePetFoodRequest req ->
                        handleSetAutoConsumePetFood(context, session, conn, actor, req);
                case P5Messages.RequestItemLockStateRequest req ->
                        handleRequestItemLockState(context, session, conn, actor, req);
                case P5Messages.GetAvatarQuickSlotListRequest req ->
                        handleGetAvatarQuickSlotList(context, session, conn, actor, req);
                case P5Messages.RegistAvatarQuickSlotRequest req ->
                        handleRegistAvatarQuickSlot(context, session, conn, actor, req);
                case P5Messages.MarkingItemCollectionRequest req ->
                        handleMarkingItemCollection(context, session, conn, actor, req);
                case P5Messages.AddBlockingInfoRequest req ->
                        handleAddBlockingInfo(context, session, conn, actor, req);
                case P5Messages.DeleteBlockingInfoRequest req ->
                        handleDeleteBlockingInfo(context, session, conn, actor, req);
                case P5Messages.ChangeMemoRequest req ->
                        handleChangeMemo(context, session, conn, actor, req);
                case P5Messages.PutGoldIntoBankRequest req ->
                        handlePutGoldIntoBank(context, session, conn, actor, req);
                case P5Messages.TakeGoldOutOfBankRequest req ->
                        handleTakeGoldOutOfBank(context, session, conn, actor, req);
                case P5Messages.GetWorldBossInfoRequest ignored ->
                        handleGetWorldBossInfo(context, session, conn, actor);
                case P5Messages.PressInteractiveNpcRequest req ->
                        handlePressInteractiveNpc(context, session, conn, actor, req);
                }
                return true;
            }
        }
    }

    private static OwnedCharacter loadOwnedCharacter(Connection conn, Session session) throws SQLException {
        if (session == null || session.accountId() <= 0L || session.characterId() <= 0) {
            return null;
        }
        String sql = """
                SELECT id, account_id, name, class_id, level, gold
                FROM game_character
                WHERE id = ? AND account_id = ? AND delete_at IS NULL
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, session.characterId());
            ps.setLong(2, session.accountId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new OwnedCharacter(
                        rs.getInt("id"),
                        rs.getLong("account_id"),
                        rs.getString("name"),
                        rs.getInt("class_id"),
                        rs.getInt("level"),
                        rs.getLong("gold")
                );
            }
        }
    }

    // -------------------------------------------------------------------------
    // P5-01: Pet Auto-Consume Food
    // -------------------------------------------------------------------------
    private static void handleSetAutoConsumePetFood(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.SetAutoConsumePetFoodRequest req
    ) throws SQLException {
        String itemId = req.petFoodItemId();
        long nowSec = nowEpochSeconds();
        if (itemId.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM p5_pet_auto_food WHERE character_id = ?")) {
                ps.setInt(1, actor.id());
                ps.executeUpdate();
            }
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeSetAutoConsumePetFoodResponse(
                            new P5Messages.SetAutoConsumePetFoodResponse(P5Opcodes.RESULT_OK, "")
                    )
            );
            return;
        }

        if (!SAFE_IDENTIFIER.matcher(itemId).matches()) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeSetAutoConsumePetFoodResponse(
                            new P5Messages.SetAutoConsumePetFoodResponse(P5Opcodes.RESULT_INVALID_PARAMETER, "")
                    )
            );
            return;
        }

        String upsert = """
                INSERT INTO p5_pet_auto_food (character_id, pet_food_item_id, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(character_id) DO UPDATE SET
                    pet_food_item_id = excluded.pet_food_item_id,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, actor.id());
            ps.setString(2, itemId);
            ps.setLong(3, nowSec);
            ps.executeUpdate();
        }
        context.sendPacket(
                session,
                P5PacketCodec.encodeSetAutoConsumePetFoodResponse(
                        new P5Messages.SetAutoConsumePetFoodResponse(P5Opcodes.RESULT_OK, itemId)
                )
        );
    }

    // -------------------------------------------------------------------------
    // P5-02: Inventory / Equipment Item Lock State
    // -------------------------------------------------------------------------
    private static void handleRequestItemLockState(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.RequestItemLockStateRequest req
    ) throws SQLException {
        P5Messages.ChangItemLockInfo lockInfo = req.itemLockInfo();
        Long resolvedOid = resolveInventoryOid(conn, actor.id(), lockInfo.isEquiped(), lockInfo.tapIndex(), lockInfo.slotIndex());
        if (resolvedOid == null) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeRequestItemLockStateResponse(
                            new P5Messages.RequestItemLockStateResponse(P5Opcodes.RESULT_NOT_FOUND)
                    )
            );
            return;
        }

        long changeType = req.isItemLock() ? 1L : 2L;
        long nowSec = nowEpochSeconds();
        String upsert = """
                INSERT INTO p5_item_lock_state (
                    character_id, oid_item, is_equipped, tap_index, slot_index,
                    is_locked, lock_change_type, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(character_id, oid_item) DO UPDATE SET
                    is_equipped = excluded.is_equipped,
                    tap_index = excluded.tap_index,
                    slot_index = excluded.slot_index,
                    is_locked = excluded.is_locked,
                    lock_change_type = excluded.lock_change_type,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, actor.id());
            ps.setLong(2, resolvedOid);
            ps.setInt(3, lockInfo.isEquiped() ? 1 : 0);
            ps.setLong(4, lockInfo.tapIndex());
            ps.setLong(5, lockInfo.slotIndex());
            ps.setInt(6, req.isItemLock() ? 1 : 0);
            ps.setLong(7, changeType);
            ps.setLong(8, nowSec);
            ps.executeUpdate();
        }

        context.sendPacket(
                session,
                P5PacketCodec.encodeRequestItemLockStateResponse(
                        new P5Messages.RequestItemLockStateResponse(P5Opcodes.RESULT_OK)
                )
        );
        P5Messages.ChangeItemLockState stateDelta = new P5Messages.ChangeItemLockState(
                resolvedOid,
                req.isItemLock(),
                P5Messages.DateTimeWire.EPOCH,
                changeType
        );
        context.sendPacket(
                session,
                P5PacketCodec.encodeItemLockStateChangeList(
                        new P5Messages.ItemLockStateChangeListResponse(List.of(lockInfo), List.of(stateDelta))
                )
        );
    }

    private static Long resolveInventoryOid(
            Connection conn,
            int characterId,
            boolean isEquiped,
            long tapIndex,
            long slotIndex
    ) throws SQLException {
        if (isEquiped && tableExists(conn, "character_equipment") && tableExists(conn, "equipment_slot_map")) {
            String eqSql = """
                    SELECT ci.id, ci.item_serial, ci.item_serial_hi
                    FROM character_equipment ce
                    JOIN equipment_slot_map esm ON ce.slot = esm.slot
                    JOIN character_inventory ci ON ci.id = ce.instance_id
                    WHERE ce.character_id = ? AND esm.tab_index = ? AND esm.slot_index = ?
                    LIMIT 1
                    """;
            try (PreparedStatement ps = conn.prepareStatement(eqSql)) {
                ps.setInt(1, characterId);
                ps.setLong(2, tapIndex);
                ps.setLong(3, slotIndex);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return composeOidItem(rs.getLong("id"), rs.getLong("item_serial"), rs.getLong("item_serial_hi"));
                    }
                }
            }
        }

        String invSql = """
                SELECT id, item_serial, item_serial_hi
                FROM character_inventory
                WHERE character_id = ? AND equipped = ? AND tab = ? AND slot_index = ?
                ORDER BY id ASC
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(invSql)) {
            ps.setInt(1, characterId);
            ps.setInt(2, isEquiped ? 1 : 0);
            ps.setLong(3, tapIndex);
            ps.setLong(4, slotIndex);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return composeOidItem(rs.getLong("id"), rs.getLong("item_serial"), rs.getLong("item_serial_hi"));
                }
            }
        }
        return null;
    }

    private static long composeOidItem(long rowId, long serialLo, long serialHi) {
        long combined = ((serialHi & 0xFFFFFFFFL) << 32) | (serialLo & 0xFFFFFFFFL);
        return combined != 0L ? combined : rowId;
    }

    // -------------------------------------------------------------------------
    // P5-03 & P5-04: Avatar QuickSlot List & Registration
    // -------------------------------------------------------------------------
    private static void handleGetAvatarQuickSlotList(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.GetAvatarQuickSlotListRequest req
    ) throws SQLException {
        int startPreset = req.pageIndex() * req.countPerPage();
        int endPresetExclusive = startPreset + req.countPerPage();

        Map<Integer, Map<Integer, Long>> slots = new LinkedHashMap<>();
        String sql = """
                SELECT preset_index, equip_part, item_serial
                FROM p5_avatar_quick_slots
                WHERE character_id = ? AND preset_index >= ? AND preset_index < ?
                ORDER BY preset_index ASC, equip_part ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, actor.id());
            ps.setInt(2, startPreset);
            ps.setInt(3, endPresetExclusive);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int preset = rs.getInt("preset_index");
                    int part = rs.getInt("equip_part");
                    long serial = rs.getLong("item_serial");
                    slots.computeIfAbsent(preset, ignored -> new LinkedHashMap<>()).put(part, serial);
                }
            }
        }

        context.sendPacket(
                session,
                P5PacketCodec.encodeGetAvatarQuickSlotListResponse(
                        new P5Messages.GetAvatarQuickSlotListResponse(
                                P5Opcodes.RESULT_OK,
                                req.pageIndex(),
                                req.countPerPage(),
                                DEFAULT_QUICK_SLOT_CAPACITY,
                                slots
                        )
                )
        );
    }

    private static void handleRegistAvatarQuickSlot(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.RegistAvatarQuickSlotRequest req
    ) throws SQLException {
        if (req.index() < 0 || req.index() >= DEFAULT_QUICK_SLOT_CAPACITY) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeRegistAvatarQuickSlotResponse(
                            new P5Messages.RegistAvatarQuickSlotResponse(
                                    P5Opcodes.RESULT_INVALID_PARAMETER, req.index(), Map.of()
                            )
                    )
            );
            return;
        }

        boolean prevAuto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            long nowSec = nowEpochSeconds();
            for (P5Messages.SlotPair pair : req.registSlotInfos()) {
                if (pair.bagSlot() == -1) {
                    try (PreparedStatement del = conn.prepareStatement(
                            "DELETE FROM p5_avatar_quick_slots WHERE character_id = ? AND preset_index = ? AND equip_part = ?"
                    )) {
                        del.setInt(1, actor.id());
                        del.setInt(2, req.index());
                        del.setInt(3, pair.equipPart());
                        del.executeUpdate();
                    }
                    continue;
                }

                Long itemOid = resolveBagSlotOidForQuickSlot(conn, actor.id(), pair.bagSlot());
                if (itemOid == null) {
                    conn.rollback();
                    context.sendPacket(
                            session,
                            P5PacketCodec.encodeRegistAvatarQuickSlotResponse(
                                     new P5Messages.RegistAvatarQuickSlotResponse(
                                            P5Opcodes.RESULT_NOT_FOUND, req.index(), Map.of()
                                    )
                            )
                    );
                    return;
                }

                String upsert = """
                        INSERT INTO p5_avatar_quick_slots (
                            character_id, preset_index, equip_part, item_serial, bag_slot, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT(character_id, preset_index, equip_part) DO UPDATE SET
                            item_serial = excluded.item_serial,
                            bag_slot = excluded.bag_slot,
                            updated_at = excluded.updated_at
                        """;
                try (PreparedStatement ps = conn.prepareStatement(upsert)) {
                    ps.setInt(1, actor.id());
                    ps.setInt(2, req.index());
                    ps.setInt(3, pair.equipPart());
                    ps.setLong(4, itemOid);
                    ps.setInt(5, pair.bagSlot());
                    ps.setLong(6, nowSec);
                    ps.executeUpdate();
                }
            }

            Map<Integer, Long> registered = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT equip_part, item_serial FROM p5_avatar_quick_slots WHERE character_id = ? AND preset_index = ? ORDER BY equip_part ASC"
            )) {
                ps.setInt(1, actor.id());
                ps.setInt(2, req.index());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        registered.put(rs.getInt("equip_part"), rs.getLong("item_serial"));
                    }
                }
            }
            conn.commit();

            context.sendPacket(
                    session,
                    P5PacketCodec.encodeRegistAvatarQuickSlotResponse(
                            new P5Messages.RegistAvatarQuickSlotResponse(P5Opcodes.RESULT_OK, req.index(), registered)
                    )
            );
        } catch (SQLException ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(prevAuto);
        }
    }

    private static Long resolveBagSlotOidForQuickSlot(Connection conn, int characterId, int bagSlot)
            throws SQLException {
        String sql = """
                SELECT id, item_serial, item_serial_hi
                FROM character_inventory
                WHERE character_id = ? AND equipped = 0 AND slot_index = ?
                ORDER BY CASE WHEN tab IN (1, 3) THEN 0 ELSE 1 END, id ASC
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setInt(2, bagSlot);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return composeOidItem(rs.getLong("id"), rs.getLong("item_serial"), rs.getLong("item_serial_hi"));
                }
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // P5-05: Item Collection Bookmark
    // -------------------------------------------------------------------------
    private static void handleMarkingItemCollection(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.MarkingItemCollectionRequest req
    ) throws SQLException {
        String collectionId = req.collectionId();
        long hash = Integer.toUnsignedLong(ItemHash.of(collectionId));
        if (!SAFE_IDENTIFIER.matcher(collectionId).matches()) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeMarkingItemCollectionResponse(
                            new P5Messages.MarkingItemCollectionResponse(
                                    P5Opcodes.RESULT_INVALID_PARAMETER, false, hash
                            )
                    )
            );
            return;
        }

        String upsert = """
                INSERT INTO p5_collection_bookmarks (
                    character_id, collection_id, collection_hash, is_bookmarked, updated_at
                ) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(character_id, collection_id) DO UPDATE SET
                    collection_hash = excluded.collection_hash,
                    is_bookmarked = excluded.is_bookmarked,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, actor.id());
            ps.setString(2, collectionId);
            ps.setLong(3, hash);
            ps.setInt(4, req.isBookMark() ? 1 : 0);
            ps.setLong(5, nowEpochSeconds());
            ps.executeUpdate();
        }

        context.sendPacket(
                session,
                P5PacketCodec.encodeMarkingItemCollectionResponse(
                        new P5Messages.MarkingItemCollectionResponse(P5Opcodes.RESULT_OK, req.isBookMark(), hash)
                )
        );
    }

    // -------------------------------------------------------------------------
    // P5-06, P5-07, P5-08: Social Blocklist & Friend/Block Memo
    // -------------------------------------------------------------------------
    private static void handleAddBlockingInfo(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.AddBlockingInfoRequest req
    ) throws SQLException {
        String targetName = req.characterName().trim();
        P5Messages.BlockingInfoWire emptyInfo = new P5Messages.BlockingInfoWire(0L, 0L, targetName, "", 0, "");
        if (targetName.isEmpty() || targetName.equalsIgnoreCase(actor.name())) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeAddBlockingInfoResponse(
                            new P5Messages.AddBlockingInfoResponse(P5Opcodes.RESULT_INVALID_PARAMETER, emptyInfo)
                    )
            );
            return;
        }

        int targetCharId;
        int targetClassId;
        int targetLevel;
        String canonicalName;
        String findTarget = """
                SELECT id, name, class_id, level
                FROM game_character
                WHERE name = ? AND delete_at IS NULL
                ORDER BY id ASC
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(findTarget)) {
            ps.setString(1, targetName);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    context.sendPacket(
                            session,
                            P5PacketCodec.encodeAddBlockingInfoResponse(
                                    new P5Messages.AddBlockingInfoResponse(P5Opcodes.RESULT_NOT_FOUND, emptyInfo)
                            )
                    );
                    return;
                }
                targetCharId = rs.getInt("id");
                canonicalName = rs.getString("name");
                targetClassId = rs.getInt("class_id");
                targetLevel = rs.getInt("level");
            }
        }

        int currentCount = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM p5_social_block_list WHERE character_id = ? AND target_name <> ?"
        )) {
            ps.setInt(1, actor.id());
            ps.setString(2, canonicalName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    currentCount = rs.getInt(1);
                }
            }
        }
        if (currentCount >= MAX_BLOCKLIST_ENTRIES) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeAddBlockingInfoResponse(
                            new P5Messages.AddBlockingInfoResponse(P5Opcodes.RESULT_LIMIT_EXCEEDED, emptyInfo)
                    )
            );
            return;
        }

        String classCode = resolveClassCode(conn, targetClassId);
        String existingMemo = loadSavedMemo(conn, actor.id(), canonicalName);
        long oidBlock = (((long) actor.id()) << 32) | (targetCharId & 0xFFFFFFFFL);
        long nowSec = nowEpochSeconds();

        String upsert = """
                INSERT INTO p5_social_block_list (
                    character_id, target_name, oid_block, target_player_oid,
                    target_class_name, target_level, memo, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(character_id, target_name) DO UPDATE SET
                    target_class_name = excluded.target_class_name,
                    target_level = excluded.target_level,
                    memo = excluded.memo,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, actor.id());
            ps.setString(2, canonicalName);
            ps.setLong(3, oidBlock);
            ps.setLong(4, targetCharId);
            ps.setString(5, classCode);
            ps.setInt(6, targetLevel);
            ps.setString(7, existingMemo);
            ps.setLong(8, nowSec);
            ps.setLong(9, nowSec);
            ps.executeUpdate();
        }

        P5Messages.BlockingInfoWire wire = new P5Messages.BlockingInfoWire(
                oidBlock,
                targetCharId,
                canonicalName,
                classCode,
                targetLevel,
                existingMemo
        );
        context.sendPacket(
                session,
                P5PacketCodec.encodeAddBlockingInfoResponse(
                        new P5Messages.AddBlockingInfoResponse(P5Opcodes.RESULT_OK, wire)
                )
        );
    }

    private static void handleDeleteBlockingInfo(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.DeleteBlockingInfoRequest req
    ) throws SQLException {
        String targetName = req.characterName().trim();
        int deleted;
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM p5_social_block_list WHERE character_id = ? AND target_name = ?"
        )) {
            ps.setInt(1, actor.id());
            ps.setString(2, targetName);
            deleted = ps.executeUpdate();
        }
        long result = deleted > 0 ? P5Opcodes.RESULT_OK : P5Opcodes.RESULT_NOT_FOUND;
        context.sendPacket(
                session,
                P5PacketCodec.encodeDeleteBlockingInfoResponse(
                        new P5Messages.DeleteBlockingInfoResponse(result, targetName)
                )
        );
    }

    private static void handleChangeMemo(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.ChangeMemoRequest req
    ) throws SQLException {
        String targetName = req.characterName().trim();
        String memo = req.memo();
        if (targetName.isEmpty()) {
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeChangeMemoResponse(
                            new P5Messages.ChangeMemoResponse(P5Opcodes.RESULT_INVALID_PARAMETER, targetName, "")
                    )
            );
            return;
        }
        long nowSec = nowEpochSeconds();
        String upsert = """
                INSERT INTO p5_social_memos (character_id, target_name, memo, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(character_id, target_name) DO UPDATE SET
                    memo = excluded.memo,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, actor.id());
            ps.setString(2, targetName);
            ps.setString(3, memo);
            ps.setLong(4, nowSec);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE p5_social_block_list SET memo = ?, updated_at = ? WHERE character_id = ? AND target_name = ?"
        )) {
            ps.setString(1, memo);
            ps.setLong(2, nowSec);
            ps.setInt(3, actor.id());
            ps.setString(4, targetName);
            ps.executeUpdate();
        }

        context.sendPacket(
                session,
                P5PacketCodec.encodeChangeMemoResponse(
                        new P5Messages.ChangeMemoResponse(P5Opcodes.RESULT_OK, targetName, memo)
                )
        );
    }

    private static String resolveClassCode(Connection conn, int classId) throws SQLException {
        if (tableExists(conn, "class_template")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT class_code FROM class_template WHERE class_type = ? LIMIT 1"
            )) {
                ps.setInt(1, classId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String code = rs.getString("class_code");
                        if (code != null && !code.isBlank()) {
                            return code;
                        }
                    }
                }
            }
        }
        return "WARRIOR";
    }

    private static String loadSavedMemo(Connection conn, int characterId, String targetName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT memo FROM p5_social_memos WHERE character_id = ? AND target_name = ?"
        )) {
            ps.setInt(1, characterId);
            ps.setString(2, targetName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("memo");
                }
            }
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // P5-09 & P5-10: Bank Gold Deposit & Withdrawal
    // -------------------------------------------------------------------------
    private static void handlePutGoldIntoBank(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.PutGoldIntoBankRequest req
    ) throws SQLException {
        int scopedCharacterId = (req.bankCategory() == 1L) ? 0 : actor.id();
        long deposit = req.gold();
        boolean prevAuto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            long walletGold = queryCharacterWalletGold(conn, actor.id());
            if (walletGold < deposit) {
                conn.rollback();
                context.sendPacket(
                        session,
                        P5PacketCodec.encodePutGoldIntoBankResponse(
                                new P5Messages.PutGoldIntoBankResponse(
                                        P5Opcodes.RESULT_INSUFFICIENT_FUNDS, P5Messages.DateTimeWire.EPOCH
                                )
                        )
                );
                return;
            }
            long bankGold = queryBankGold(conn, actor.accountId(), scopedCharacterId, req.bankCategory());
            if (bankGold + deposit > P5DecodeGuard.MAX_GOLD_TRANSACTION) {
                conn.rollback();
                context.sendPacket(
                        session,
                        P5PacketCodec.encodePutGoldIntoBankResponse(
                                new P5Messages.PutGoldIntoBankResponse(
                                        P5Opcodes.RESULT_LIMIT_EXCEEDED, P5Messages.DateTimeWire.EPOCH
                                )
                        )
                );
                return;
            }

            long newWalletGold = walletGold - deposit;
            long newBankGold = bankGold + deposit;
            updateCharacterWalletGold(conn, actor.id(), newWalletGold);
            upsertBankGold(conn, actor.accountId(), scopedCharacterId, req.bankCategory(), newBankGold);
            conn.commit();

            context.sendPacket(
                    session,
                    P5PacketCodec.encodePutGoldIntoBankResponse(
                            new P5Messages.PutGoldIntoBankResponse(P5Opcodes.RESULT_OK, P5Messages.DateTimeWire.EPOCH)
                    )
            );
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeSetBankGoldResponse(
                            new P5Messages.SetBankGoldResponse(req.bankCategory(), newBankGold)
                    )
            );
            GoldSender.send(context, session, newWalletGold);
        } catch (SQLException ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(prevAuto);
        }
    }

    private static void handleTakeGoldOutOfBank(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.TakeGoldOutOfBankRequest req
    ) throws SQLException {
        int scopedCharacterId = (req.bankCategory() == 1L) ? 0 : actor.id();
        long withdrawal = req.gold();
        boolean prevAuto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            long bankGold = queryBankGold(conn, actor.accountId(), scopedCharacterId, req.bankCategory());
            if (bankGold < withdrawal) {
                conn.rollback();
                context.sendPacket(
                        session,
                        P5PacketCodec.encodeTakeGoldOutOfBankResponse(
                                new P5Messages.TakeGoldOutOfBankResponse(
                                        P5Opcodes.RESULT_INSUFFICIENT_FUNDS, P5Messages.DateTimeWire.EPOCH
                                )
                        )
                );
                return;
            }
            long walletGold = queryCharacterWalletGold(conn, actor.id());
            if (walletGold + withdrawal > P5DecodeGuard.MAX_GOLD_TRANSACTION) {
                conn.rollback();
                context.sendPacket(
                        session,
                        P5PacketCodec.encodeTakeGoldOutOfBankResponse(
                                new P5Messages.TakeGoldOutOfBankResponse(
                                        P5Opcodes.RESULT_LIMIT_EXCEEDED, P5Messages.DateTimeWire.EPOCH
                                )
                        )
                );
                return;
            }

            long newBankGold = bankGold - withdrawal;
            long newWalletGold = walletGold + withdrawal;
            upsertBankGold(conn, actor.accountId(), scopedCharacterId, req.bankCategory(), newBankGold);
            updateCharacterWalletGold(conn, actor.id(), newWalletGold);
            conn.commit();

            context.sendPacket(
                    session,
                    P5PacketCodec.encodeTakeGoldOutOfBankResponse(
                            new P5Messages.TakeGoldOutOfBankResponse(P5Opcodes.RESULT_OK, P5Messages.DateTimeWire.EPOCH)
                    )
            );
            context.sendPacket(
                    session,
                    P5PacketCodec.encodeSetBankGoldResponse(
                            new P5Messages.SetBankGoldResponse(req.bankCategory(), newBankGold)
                    )
            );
            GoldSender.send(context, session, newWalletGold);
        } catch (SQLException ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(prevAuto);
        }
    }

    private static long queryCharacterWalletGold(Connection conn, int characterId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
            ps.setInt(1, characterId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("gold") : 0L;
            }
        }
    }

    private static void updateCharacterWalletGold(Connection conn, int characterId, long newGold) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE game_character SET gold = ?, updated_at = datetime('now') WHERE id = ?"
        )) {
            ps.setLong(1, newGold);
            ps.setInt(2, characterId);
            ps.executeUpdate();
        }
    }

    private static long queryBankGold(Connection conn, long accountId, int scopedCharId, long category)
            throws SQLException {
        String sql = """
                SELECT gold FROM p5_bank_gold
                WHERE account_id = ? AND character_id = ? AND bank_category = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setInt(2, scopedCharId);
            ps.setLong(3, category);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("gold") : 0L;
            }
        }
    }

    private static void upsertBankGold(
            Connection conn,
            long accountId,
            int scopedCharId,
            long category,
            long gold
    ) throws SQLException {
        String upsert = """
                INSERT INTO p5_bank_gold (account_id, character_id, bank_category, gold, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(account_id, character_id, bank_category) DO UPDATE SET
                    gold = excluded.gold,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setLong(1, accountId);
            ps.setInt(2, scopedCharId);
            ps.setLong(3, category);
            ps.setLong(4, gold);
            ps.setLong(5, nowEpochSeconds());
            ps.executeUpdate();
        }
    }

    // -------------------------------------------------------------------------
    // P5-11: World Boss Info
    // -------------------------------------------------------------------------
    private static void handleGetWorldBossInfo(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor
    ) throws SQLException {
        int seasonIndex = 1;
        int bossLevel = 75;
        long weakness = 2L;
        long weakness2 = 4L;
        long currentHp = 3_425_000_000L;
        long totalDealt = 1_575_000_000L;
        String finishPlayerId = "";
        long finishGuildOid = 0L;
        long finishClassType = 0L;
        boolean isOvercome = false;
        long startEpoch = 1796774400L;
        long endEpoch = startEpoch + 7L * 86400L;

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM p5_world_boss_state ORDER BY season_index DESC LIMIT 1"
        );
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                seasonIndex = rs.getInt("season_index");
                bossLevel = rs.getInt("boss_level");
                weakness = rs.getLong("weakness");
                weakness2 = rs.getLong("weakness2");
                currentHp = rs.getLong("current_hp");
                totalDealt = rs.getLong("total_dealt_damage");
                finishPlayerId = rs.getString("finish_player_id");
                finishGuildOid = rs.getLong("finish_guild_oid");
                finishClassType = rs.getLong("finish_class_type");
                isOvercome = rs.getInt("is_overcome") != 0;
                startEpoch = rs.getLong("start_epoch");
                endEpoch = rs.getLong("end_epoch");
            }
        }

        long personalDealt = 0L;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT dealt_damage FROM p5_world_boss_contributions WHERE season_index = ? AND character_id = ?"
        )) {
            ps.setInt(1, seasonIndex);
            ps.setInt(2, actor.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    personalDealt = rs.getLong("dealt_damage");
                }
            }
        }

        String recordQuery = """
                INSERT INTO p5_world_boss_contributions (
                    season_index, character_id, dealt_damage, query_count, updated_at
                ) VALUES (?, ?, 0, 1, ?)
                ON CONFLICT(season_index, character_id) DO UPDATE SET
                    query_count = p5_world_boss_contributions.query_count + 1,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(recordQuery)) {
            ps.setInt(1, seasonIndex);
            ps.setInt(2, actor.id());
            ps.setLong(3, nowEpochSeconds());
            ps.executeUpdate();
        }

        long reportedDealt = personalDealt > 0L ? personalDealt : totalDealt;
        P5Messages.GetWorldBossInfoResponse resp = new P5Messages.GetWorldBossInfoResponse(
                seasonIndex,
                bossLevel,
                weakness,
                weakness2,
                currentHp,
                reportedDealt,
                new P5Messages.WorldBossPlayerDataWire(finishPlayerId, finishGuildOid, finishClassType, isOvercome),
                P5Messages.DateTimeWire.fromEpochSeconds(startEpoch),
                P5Messages.DateTimeWire.fromEpochSeconds(endEpoch)
        );
        context.sendPacket(session, P5PacketCodec.encodeGetWorldBossInfoResponse(resp));
    }

    // -------------------------------------------------------------------------
    // P5-12: Stage / Village Interactive NPC Activation
    // -------------------------------------------------------------------------
    private static void handlePressInteractiveNpc(
            GameContext context,
            Session session,
            Connection conn,
            OwnedCharacter actor,
            P5Messages.PressInteractiveNpcRequest req
    ) throws SQLException {
        String stageId = session.currentStage();
        if (stageId == null || stageId.isBlank()) {
            stageId = "Ep01Village01";
        }
        long activateOwner = session.playerSerial() > 0
                ? Integer.toUnsignedLong(session.playerSerial())
                : Integer.toUnsignedLong(actor.id());

        String upsert = """
                INSERT INTO p5_stage_interactive_npcs (
                    character_id, stage_id, npc_serial, activate_owner, press_count, updated_at
                ) VALUES (?, ?, ?, ?, 1, ?)
                ON CONFLICT(character_id, stage_id, npc_serial) DO UPDATE SET
                    activate_owner = excluded.activate_owner,
                    press_count = p5_stage_interactive_npcs.press_count + 1,
                    updated_at = excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, actor.id());
            ps.setString(2, stageId);
            ps.setLong(3, req.serial());
            ps.setLong(4, activateOwner);
            ps.setLong(5, nowEpochSeconds());
            ps.executeUpdate();
        }

        context.sendPacket(
                session,
                P5PacketCodec.encodePressInteractiveNpcResponse(
                        new P5Messages.PressInteractiveNpcResponse(
                                P5Opcodes.RESULT_OK,
                                req.serial(),
                                activateOwner
                        )
                )
        );
    }

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1"
        )) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static long nowEpochSeconds() {
        return System.currentTimeMillis() / 1000L;
    }
}
