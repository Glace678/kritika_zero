// 【模块职责】端到端处理 0xE990 图鉴装备登记，在单事务内完成槽位校验、原子扣减、账本落盘、里程碑推进与版本递增。
// 【上下游】挂载到总路由或由离线/测试入口调用；依赖 L013ItemEligibilityValidator、UnifiedGameLedgerRepository 与 CollectionPassiveService。
// 【线程模型与不变量】全部写操作在同一 WriteTxn 内提交或整体回滚；仅在提交成功后显式失效账号被动缓存并推送面板。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更事务步骤、错误码或协议字段后运行 L013ItemCollectionRegisterTest 及既有图鉴回归。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l013.L013ItemEligibilityValidator.ValidatedSlotItem;
import org.jfzr.expansion.l013.L013ItemEligibilityValidator.ValidationException;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.CollectionPassiveService.Entry;
import org.jfzr.feature.EquipmentCollectionSupport.CategoryProgress;
import org.jfzr.feature.EquipmentCollectionSupport.MilestoneRule;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L013ItemCollectionRegisterHandler {
  public static final int OPCODE_REQUEST = 0xE990;
  public static final int OPCODE_REPLY = 0x39E2;
  private static final int OPCODE_SET_ITEM = 60812;
  private static final int MAX_ENVELOPE_BYTES = 4200;
  private static final Logger LOG =
      LoggerFactory.getLogger(L013ItemCollectionRegisterHandler.class);

  public record RegisterRequest(
      String collectionId,
      String itemHint,
      Category explicitCategory,
      String replacementHint,
      int tab,
      int slotIndex) {}

  public record RegisterResult(
      boolean accepted,
      String rejectReason,
      long accountId,
      String collectionId,
      Category category,
      long consumedItemUid,
      int remainingStack,
      CategoryProgress progress,
      List<String> grantedMilestones,
      long statusRevision,
      List<ValidatedSlotItem> consumedSlots) {

    public Packet toReplyPacket() {
      int status = accepted ? 0 : 1;
      int updateIndex = accepted ? 1 : 0;
      long hash = collectionId == null ? 0L : OpcodeHash.hash(collectionId);
      return buildReply(status, updateIndex, hash);
    }
  }

  private L013ItemCollectionRegisterHandler() {}

  public static boolean tryHandle(GameContext ctx, Session session, Packet packet) {
    if (ctx == null
        || session == null
        || packet == null
        || packet.opcode() != OPCODE_REQUEST
        || session.characterId() <= 0L
        || !ctx.database().solo().enabled()) {
      return false;
    }
    RegisterResult result =
        handlePacket(
            ctx.database(),
            ctx.config().resourceRoot(),
            session.characterId(),
            packet,
            0,
            null,
            Instant.now().getEpochSecond());
    ctx.sendPacket(session, result.toReplyPacket());
    if (result.accepted()) {
      pushConsumedSlots(ctx, session, result.consumedSlots());
      ActorEquipmentStatusSync.publish(ctx, session);
    }
    return true;
  }

  public static Packet dispatch(
      Database db, String resourceRoot, long characterId, Packet inputPacket) {
    return handlePacket(
            db,
            resourceRoot,
            characterId,
            inputPacket,
            0,
            null,
            Instant.now().getEpochSecond())
        .toReplyPacket();
  }

  public static RegisterResult handlePacket(
      Database db,
      String resourceRoot,
      long characterId,
      Packet inputPacket,
      int explicitMinEnhance,
      List<MilestoneRule> milestones,
      long nowSec) {
    RegisterRequest req;
    try {
      req = decode(inputPacket);
    } catch (ValidationException rejected) {
      return rejectedResult(rejected.reasonCode(), "");
    } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
      return rejectedResult("malformed_packet", "");
    }
    return register(db, resourceRoot, characterId, req, explicitMinEnhance, milestones, nowSec);
  }

  public static RegisterRequest decode(Packet inputPacket) {
    if (inputPacket == null || inputPacket.opcode() != OPCODE_REQUEST) {
      throw new ValidationException("invalid_opcode", "Expected opcode 0xE990");
    }
    PacketReader reader =
        new PacketReader(NativeRequestEnvelope.payload(inputPacket, 0, MAX_ENVELOPE_BYTES));
    String collectionId = QuestCodec.readString(reader);
    String w1 = QuestCodec.readString(reader);
    String w2 = QuestCodec.readString(reader);
    String w3 = QuestCodec.readString(reader);
    int tab = (int) reader.u32();
    int slot = (int) reader.u32();
    if (reader.remaining() != 0) {
      throw new ValidationException("trailing_bytes", "Unexpected trailing bytes in 0xE990");
    }
    return parseDecodedFields(collectionId, w1, w2, w3, tab, slot);
  }

  private static RegisterRequest parseDecodedFields(
      String collectionId, String w1, String w2, String w3, int tab, int slot) {
    if (collectionId == null || collectionId.isBlank()) {
      throw new ValidationException("invalid_collection_id", "Blank collection id");
    }
    Category category = null;
    String itemHint = w1 == null ? "" : w1.trim();
    if (w2 != null && !w2.isBlank()) {
      category = L013CollectionMetadata.tryParseCategory(w2);
      if (category == null) {
        throw new ValidationException("invalid_category", "Unknown collection category: " + w2);
      }
    } else if (!itemHint.isEmpty()) {
      Category maybeCategory = L013CollectionMetadata.tryParseCategory(itemHint);
      if (maybeCategory != null) {
        category = maybeCategory;
        itemHint = "";
      }
    }
    String replacement = w3 == null ? "" : w3.trim();
    return new RegisterRequest(collectionId.trim(), itemHint, category, replacement, tab, slot);
  }

  public static RegisterResult register(
      Database db,
      String resourceRoot,
      long characterId,
      RegisterRequest request,
      int explicitMinEnhance,
      List<MilestoneRule> milestones,
      long nowSec) {
    if (db == null || request == null) {
      return rejectedResult("invalid_argument", request == null ? "" : request.collectionId());
    }
    try {
      return executeRegister(
          db, resourceRoot, characterId, request, explicitMinEnhance, milestones, nowSec);
    } catch (ValidationException rejected) {
      LOG.debug(
          "[l013] rejected 0xE990 character={} collection={} reason={}",
          characterId,
          request.collectionId(),
          rejected.reasonCode());
      return rejectedResult(rejected.reasonCode(), request.collectionId());
    } catch (IllegalArgumentException | BusinessRejectionException rejected) {
      LOG.debug(
          "[l013] rejected 0xE990 character={} collection={} detail={}",
          characterId,
          request.collectionId(),
          rejected.getMessage());
      return rejectedResult("business_rejected", request.collectionId());
    } catch (SQLException ex) {
      LOG.warn(
          "[l013] txn rolled back for 0xE990 character={} collection={}: {}",
          characterId,
          request.collectionId(),
          ex.getMessage());
      return rejectedResult("transaction_failed", request.collectionId());
    }
  }

  private static RegisterResult executeRegister(
      Database db,
      String resourceRoot,
      long characterId,
      RegisterRequest request,
      int explicitMinEnhance,
      List<MilestoneRule> milestones,
      long nowSec)
      throws SQLException {
    Entry entry =
        L013CollectionMetadata.resolveEntry(
            resourceRoot, request.collectionId(), request.explicitCategory());
    int requiredEnhance =
        L013CollectionMetadata.requiredEnhanceLevel(resourceRoot, entry, explicitMinEnhance);
    RegisterResult committed;
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      committed =
          executeInTxn(
              connection, resourceRoot, characterId, request, entry, requiredEnhance, milestones, nowSec);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(committed.accountId());
    return committed;
  }

  private static RegisterResult executeInTxn(
      Connection connection,
      String resourceRoot,
      long characterId,
      RegisterRequest request,
      Entry entry,
      int requiredEnhance,
      List<MilestoneRule> milestones,
      long nowSec)
      throws SQLException {
    long accountId = resolveAccountId(connection, characterId);
    requireNotRegistered(connection, accountId, entry);
    L013ItemEligibilityValidator.verifyPrerequisiteRegistrations(connection, accountId, entry);
    List<ValidatedSlotItem> slots =
        L013ItemEligibilityValidator.validateAllTargets(
            connection, characterId, entry, request.tab(), request.slotIndex(), requiredEnhance);
    ValidatedSlotItem primary = slots.getFirst();
    verifyItemHint(request.itemHint(), primary.itemId());
    int remaining = consumeSlotsAndWriteLedger(connection, accountId, characterId, entry, slots, nowSec);
    insertAccountCollection(connection, accountId, entry);
    CategoryProgress progress =
        L013CollectionMetadata.computeProgress(connection, resourceRoot, accountId, entry.category());
    List<String> granted =
        L013CollectionMetadata.claimEligibleMilestonesInTxn(
            connection,
            resourceRoot,
            accountId,
            characterId,
            entry.category(),
            progress,
            milestones,
            nowSec);
    long revision =
        L013CollectionMetadata.bumpAccountStatusRevision(connection, accountId, characterId);
    return new RegisterResult(
        true,
        "",
        accountId,
        entry.id(),
        entry.category(),
        primary.itemUid(),
        remaining,
        progress,
        granted,
        revision,
        slots);
  }

  private static long resolveAccountId(Connection connection, long characterId) throws SQLException {
    if (characterId <= 0L) {
      throw new ValidationException("invalid_character", "Invalid character id: " + characterId);
    }
    long accountId =
        L013CollectionMetadata.scalar(
            connection, "SELECT account_id FROM game_character WHERE id=?", characterId);
    if (accountId <= 0L) {
      throw new ValidationException("unknown_character", "Character not found: " + characterId);
    }
    return accountId;
  }

  private static void requireNotRegistered(Connection connection, long accountId, Entry entry)
      throws SQLException {
    long existing =
        L013CollectionMetadata.scalar(
            connection,
            "SELECT count(*) FROM p4_account_collection"
                + " WHERE account_id=? AND category=? AND collection_id=?",
            accountId,
            entry.category().name(),
            entry.id());
    if (existing != 0L) {
      throw new ValidationException(
          "already_registered",
          "Collection already registered: " + entry.category().name() + ":" + entry.id());
    }
  }

  private static void verifyItemHint(String itemHint, String actualItemId) {
    if (itemHint != null && !itemHint.isBlank() && !itemHint.equals(actualItemId)) {
      throw new ValidationException(
          "item_hint_mismatch",
          "Request item hint " + itemHint + " does not match slot item " + actualItemId);
    }
  }

  private static int consumeSlotsAndWriteLedger(
      Connection connection,
      long accountId,
      long characterId,
      Entry entry,
      List<ValidatedSlotItem> slots,
      long nowSec)
      throws SQLException {
    boolean useUnifiedLedger =
        UnifiedGameLedgerRepository.enabled()
            && StockIdentity.hasIdentityColumns(connection)
            && L013CollectionMetadata.isForeignKeysEnabled(connection);
    UnifiedGameLedgerRepository ledger = null;
    if (useUnifiedLedger) {
      String requestKey =
          "l013:collection:" + accountId + ":" + entry.category().name() + ":" + entry.id();
      ledger = new UnifiedGameLedgerRepository(connection, OPCODE_REQUEST, requestKey);
    }
    int primaryRemaining = 0;
    for (int i = 0; i < slots.size(); i++) {
      ValidatedSlotItem slotItem = slots.get(i);
      int remaining = slotItem.stackCount() - 1;
      if (i == 0) {
        primaryRemaining = remaining;
      }
      if (ledger != null) {
        StockIdentity.owned(connection, characterId, slotItem.rowId());
      }
      applyInventoryConsumption(connection, characterId, slotItem);
      if (ledger != null) {
        StockIdentity.assertStack(
            connection, characterId, slotItem.itemUid(), slotItem.itemId(), remaining);
        String asset = UnifiedGameLedgerRepository.item(slotItem.itemId());
        ledger.consume(characterId, "item_collection", asset, slotItem.itemUid(), 1, remaining);
      } else {
        L013CollectionMetadata.recordFallbackConsumeLedger(
            connection, accountId, characterId, entry, slotItem, remaining, nowSec);
      }
    }
    return primaryRemaining;
  }

  private static void pushConsumedSlots(
      GameContext ctx, Session session, List<ValidatedSlotItem> consumedSlots) {
    if (consumedSlots == null || consumedSlots.isEmpty()) {
      return;
    }
    for (ValidatedSlotItem slot : consumedSlots) {
      try {
        ctx.sendPacket(
            session, buildSlotSyncPacket(ctx.database(), session.characterId(), slot.tab(), slot.slotIndex()));
      } catch (SQLException ex) {
        LOG.warn(
            "[l013] failed pushing SetItem(60812) character={} tab={} slot={}: {}",
            session.characterId(),
            slot.tab(),
            slot.slotIndex(),
            ex.getMessage());
      }
    }
  }

  private static Packet buildSlotSyncPacket(Database db, long characterId, int tab, int slotIndex)
      throws SQLException {
    String sql =
        "SELECT id, item_row_id, item_id, stack_count, option_choice"
            + " FROM character_inventory WHERE character_id=? AND slot_index=? AND tab=? AND equipped=0";
    try (Connection connection = db.open();
        PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setInt(3, tab);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new Packet(OPCODE_SET_ITEM, BackpackSender.buildEmpty(tab, slotIndex));
        }
        FeatureDb.InvRow row =
            new FeatureDb.InvRow(
                rs.getLong(1),
                slotIndex,
                tab,
                rs.getLong(2),
                rs.getString(3),
                rs.getInt(4),
                false,
                rs.getString(5));
        return new Packet(OPCODE_SET_ITEM, BackpackSender.buildCommittedDefinition(connection, row));
      }
    }
  }

  private static void applyInventoryConsumption(
      Connection connection, long characterId, ValidatedSlotItem slotItem) throws SQLException {
    String sql;
    if (slotItem.stackCount() == 1) {
      sql =
          "DELETE FROM character_inventory WHERE id=? AND character_id=?"
              + " AND tab=? AND slot_index=? AND item_id=? AND stack_count=? AND equipped=0";
    } else {
      sql =
          "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?"
              + " AND tab=? AND slot_index=? AND item_id=? AND stack_count=? AND equipped=0";
    }
    int affected =
        L013CollectionMetadata.exec(
            connection,
            sql,
            slotItem.rowId(),
            characterId,
            slotItem.tab(),
            slotItem.slotIndex(),
            slotItem.itemId(),
            slotItem.stackCount());
    if (affected != 1) {
      throw new ValidationException("inventory_conflict", "Concurrent inventory modification");
    }
  }

  private static void insertAccountCollection(Connection connection, long accountId, Entry entry)
      throws SQLException {
    int inserted =
        L013CollectionMetadata.exec(
            connection,
            "INSERT INTO p4_account_collection(account_id,category,collection_id) VALUES(?,?,?)",
            accountId,
            entry.category().name(),
            entry.id());
    if (inserted != 1) {
      throw new SQLException("Failed inserting p4_account_collection row");
    }
  }

  private static Packet buildReply(int status, int updateIndex, long collectionHash) {
    return new Packet(
        OPCODE_REPLY,
        new PacketWriter().u32(status).u32(updateIndex).u32(collectionHash).toByteArray());
  }

  private static RegisterResult rejectedResult(String reason, String collectionId) {
    return new RegisterResult(
        false, reason, 0L, collectionId, null, 0L, -1, null, List.of(), 0L, List.of());
  }
}
