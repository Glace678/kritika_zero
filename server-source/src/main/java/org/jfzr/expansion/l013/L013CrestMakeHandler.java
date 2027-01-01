// 【模块职责】在独立 l013 包内实现按配方解析的 0xB7E4 纹章制作并原子发放至真实背包。
// 【上游入口与下游输出】接收 0xB7E4 报文或结构化制作请求；同事务扣材、写 character_inventory 并记复式账本。
// 【线程模型与不变量】全程在 WriteTxn 单事务内完成；绝不写入 p9_goods，满包/缺材/非法配方严格回滚。
// 【安全修改指南】改动扣材、发奖或回包编码后运行 L013CrestMakeClosureTest 验证 0xB7E4 -> 0x5B01 闭环。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l013.L013CrestRecipeResolver.ResolvedRecipe;
import org.jfzr.expansion.l013.L013ItemEligibilityValidator.ValidationException;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.InventoryTabIndex;

public final class L013CrestMakeHandler {
  public static final int OPCODE_MAKE_CREST_ITEM = 0xB7E4;
  public static final int OPCODE_MAKE_CREST_ITEM_REPLY = 0x2F0B;
  private static final int MAX_VALID_TAB = 12;
  private static final int MAX_SLOT_INDEX = 4096;
  private static final String LEDGER_SYSTEM_SINK = "crest_make";
  private static final String CANONICAL_UID_EXPR =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";

  private static final String SLOT_UNIQUENESS_SQL = """
      SELECT count(*) FROM character_inventory
      WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0
      """;

  public record MakeRequest(
      String recipeId,
      String targetGrade,
      int normalTab,
      int normalSlot,
      int advancedTab,
      int advancedSlot,
      String requestKey) {
    public static MakeRequest fromWire(Phase9Wire.Request request) {
      if (request == null || request.shape().opcode() != OPCODE_MAKE_CREST_ITEM) {
        throw new IllegalArgumentException("Expected 0xB7E4 MakeCrestItem wire request");
      }
      int tabA = InventoryTabIndex.of(request.text(0));
      int slotA = request.i(1);
      int tabB = InventoryTabIndex.of(request.text(2));
      int slotB = request.i(3);
      return new MakeRequest(null, null, tabA, slotA, tabB, slotB, null);
    }
  }

  public record MakeResult(
      boolean accepted,
      String createdItemId,
      String crestId,
      int targetTab,
      int targetSlot,
      long inventoryRowId,
      String reason) {}

  private record MaterialRow(
      long id, long itemUid, String itemId, int stackCount, int tab, int slot) {}

  private L013CrestMakeHandler() {}

  public static Packet handlePacket(
      Database db, String resourceRoot, long characterId, Packet inputPacket) {
    try {
      if (inputPacket == null) {
        return encodeReply(1, "");
      }
      Phase9Wire.Request decoded = Phase9Wire.decode(inputPacket);
      MakeRequest req = MakeRequest.fromWire(decoded);
      MakeResult outcome = makeCrest(db, resourceRoot, characterId, req);
      return encodeReply(0, outcome.createdItemId());
    } catch (IllegalArgumentException
        | IndexOutOfBoundsException
        | RewardInventory.Full
        | BusinessRejectionException denied) {
      return encodeReply(1, "");
    } catch (Exception internal) {
      throw new IllegalStateException("0xB7E4 crest make execution failed", internal);
    }
  }

  public static MakeResult makeCrest(
      Database db, String resourceRoot, long characterId, MakeRequest req) throws Exception {
    validateInputs(db, resourceRoot, characterId, req);
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      MakeResult result = executeInTransaction(connection, resourceRoot, characterId, req);
      tx.commit();
      return result;
    }
  }

  public static Packet encodeReply(int status, String createdItemId) {
    PacketWriter writer = new PacketWriter();
    writer.u32(status);
    Phase9Wire.wide(writer, createdItemId == null ? "" : createdItemId);
    return new Packet(OPCODE_MAKE_CREST_ITEM_REPLY, writer.toByteArray());
  }

  private static MakeResult executeInTransaction(
      Connection connection, String resourceRoot, long characterId, MakeRequest req)
      throws Exception {
    long accountId = requireAccountId(connection, characterId);
    MaterialRow normalMat = readMaterialRow(
        connection, characterId, req.normalTab(), req.normalSlot(), "Material_Crest_NormalGrowth*");
    MaterialRow advancedMat = readMaterialRow(
        connection,
        characterId,
        req.advancedTab(),
        req.advancedSlot(),
        "Material_Crest_AdvancedGrowth*");
    verifyNotEscrowLocked(connection, characterId, normalMat);
    verifyNotEscrowLocked(connection, characterId, advancedMat);
    ResolvedRecipe recipe = L013CrestRecipeResolver.resolve(
        connection,
        resourceRoot,
        accountId,
        req.recipeId(),
        req.targetGrade(),
        normalMat.itemId(),
        advancedMat.itemId());
    verifyMaterialQuantity(normalMat, recipe.normalRequired());
    verifyMaterialQuantity(advancedMat, recipe.advancedRequired());
    L013CrestRecipeResolver.ensureConsumeCapacity(connection, characterId, recipe);
    return commitMutations(connection, characterId, req, normalMat, advancedMat, recipe);
  }

  private static MakeResult commitMutations(
      Connection connection,
      long characterId,
      MakeRequest req,
      MaterialRow normalMat,
      MaterialRow advancedMat,
      ResolvedRecipe recipe)
      throws Exception {
    boolean trackLedger =
        UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection);
    UnifiedGameLedgerRepository ledger =
        trackLedger
            ? new UnifiedGameLedgerRepository(connection, OPCODE_MAKE_CREST_ITEM, req.requestKey())
            : null;
    long normalUid = trackLedger ? StockIdentity.owned(connection, characterId, normalMat.id()) : 0L;
    long advancedUid =
        trackLedger ? StockIdentity.owned(connection, characterId, advancedMat.id()) : 0L;
    consumeMaterial(connection, characterId, normalMat, recipe.normalRequired(), normalUid, ledger);
    consumeMaterial(
        connection, characterId, advancedMat, recipe.advancedRequired(), advancedUid, ledger);
    FeatureDb.InvRow granted = grantCrestToInventory(connection, characterId, recipe, ledger);
    return new MakeResult(
        true,
        recipe.productItemId(),
        recipe.crestId(),
        granted.tab(),
        granted.slot(),
        granted.id(),
        "OK");
  }

  private static void consumeMaterial(
      Connection connection,
      long characterId,
      MaterialRow material,
      int qty,
      long uid,
      UnifiedGameLedgerRepository ledger)
      throws SQLException {
    int remaining = material.stackCount() - qty;
    String sql = remaining == 0
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
            + " AND item_id=? AND equipped=0"
        : "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=?"
            + " AND stack_count=? AND item_id=? AND equipped=0";
    int updated = executeMaterialUpdate(connection, sql, remaining == 0, qty, material, characterId);
    if (updated != 1) {
      throw new IllegalArgumentException("Material stack changed concurrently");
    }
    if (ledger != null) {
      StockIdentity.assertStack(connection, characterId, uid, material.itemId(), remaining);
      ledger.consume(
          characterId,
          LEDGER_SYSTEM_SINK,
          UnifiedGameLedgerRepository.item(material.itemId()),
          uid,
          qty,
          remaining);
    }
  }

  private static int executeMaterialUpdate(
      Connection connection,
      String sql,
      boolean deleteRow,
      int qty,
      MaterialRow material,
      long characterId)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      int idx = 1;
      if (!deleteRow) {
        stmt.setInt(idx++, qty);
      }
      stmt.setLong(idx++, material.id());
      stmt.setLong(idx++, characterId);
      stmt.setInt(idx++, material.stackCount());
      stmt.setString(idx, material.itemId());
      return stmt.executeUpdate();
    }
  }

  private static FeatureDb.InvRow grantCrestToInventory(
      Connection connection,
      long characterId,
      ResolvedRecipe recipe,
      UnifiedGameLedgerRepository ledger)
      throws Exception {
    List<FeatureDb.InventoryChange> changes =
        RewardInventory.give(connection, characterId, recipe.productItemId(), 1);
    if (changes.size() != 1) {
      throw new IllegalStateException("Expected single inventory grant for crest");
    }
    FeatureDb.InvRow granted = changes.getFirst().item();
    if (granted.tab() != L013CrestRecipeResolver.CONSUME_TAB) {
      throw new IllegalStateException("Crest product must land in CONSUME_TAB");
    }
    if (ledger != null) {
      long productUid = StockIdentity.owned(connection, characterId, granted.id());
      StockIdentity.assertStack(
          connection, characterId, productUid, recipe.productItemId(), granted.count());
      ledger.grant(
          characterId,
          LEDGER_SYSTEM_SINK,
          UnifiedGameLedgerRepository.item(recipe.productItemId()),
          productUid,
          1,
          granted.count());
    }
    return granted;
  }

  private static void validateInputs(
      Database db, String resourceRoot, long characterId, MakeRequest req) {
    if (db == null || resourceRoot == null || resourceRoot.isBlank() || req == null) {
      throw new IllegalArgumentException("Missing crest make arguments");
    }
    if (characterId <= 0 || !db.solo().enabled()) {
      throw new IllegalArgumentException("Valid solo character required");
    }
    boolean validTabs = req.normalTab() >= 0
        && req.normalTab() < MAX_VALID_TAB
        && req.advancedTab() >= 0
        && req.advancedTab() < MAX_VALID_TAB;
    boolean validSlots = req.normalSlot() >= 0
        && req.normalSlot() < MAX_SLOT_INDEX
        && req.advancedSlot() >= 0
        && req.advancedSlot() < MAX_SLOT_INDEX;
    boolean distinct = req.normalTab() != req.advancedTab() || req.normalSlot() != req.advancedSlot();
    if (!validTabs || !validSlots || !distinct) {
      throw new IllegalArgumentException("Invalid or duplicate material tab/slot");
    }
  }

  private static long requireAccountId(Connection connection, long characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getLong(1) <= 0) {
          throw new IllegalArgumentException("Unknown character: " + characterId);
        }
        return rows.getLong(1);
      }
    }
  }

  private static MaterialRow readMaterialRow(
      Connection connection, long characterId, int tab, int slot, String pattern)
      throws SQLException {
    if (countSlotRows(connection, characterId, tab, slot) != 1) {
      throw new IllegalArgumentException("Missing or ambiguous material slot");
    }
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String uidExpr = hasSerialHi ? CANONICAL_UID_EXPR : "COALESCE(NULLIF(item_serial,0),id)";
    String sql =
        "SELECT id, "
            + uidExpr
            + ", item_id, stack_count FROM character_inventory"
            + " WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0"
            + " AND stack_count > 0 AND item_id GLOB ? AND coalesce(expire_time, '') = ''";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slot);
      stmt.setString(4, pattern);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Required growth material not found");
        }
        MaterialRow row =
            new MaterialRow(
                rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getInt(4), tab, slot);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous material slot");
        }
        return row;
      }
    }
  }

  private static void verifyNotEscrowLocked(
      Connection connection, long characterId, MaterialRow material) throws SQLException {
    checkTradeEscrow(connection, characterId, material);
    checkAuctionEscrow(connection, characterId, material);
    checkMailEscrow(connection, characterId, material);
  }

  private static void checkTradeEscrow(
      Connection connection, long characterId, MaterialRow material) throws SQLException {
    if (!TradeModels.tableExists(connection, "trade_escrow_items")) {
      return;
    }
    boolean locked =
        rowExists(
            connection,
            "SELECT 1 FROM trade_escrow_items WHERE state='HELD'"
                + " AND (item_uid=? OR origin_uid=? OR (owner_id=? AND tab=? AND origin_slot=?))"
                + " LIMIT 1",
            material.itemUid(),
            material.itemUid(),
            characterId,
            material.tab(),
            material.slot());
    if (locked) {
      throw new ValidationException("trade_locked", "Material is locked in active trade escrow");
    }
  }

  private static void checkAuctionEscrow(
      Connection connection, long characterId, MaterialRow material) throws SQLException {
    if (TradeModels.tableExists(connection, "auction_listings")
        && rowExists(
            connection,
            "SELECT 1 FROM auction_listings WHERE status='ACTIVE'"
                + " AND (item_uid=? OR origin_uid=? OR (seller_id=? AND tab=? AND origin_slot=?))"
                + " LIMIT 1",
            material.itemUid(),
            material.itemUid(),
            characterId,
            material.tab(),
            material.slot())) {
      throw new ValidationException(
          "auction_locked", "Material is locked in active auction listing");
    }
    if (TradeModels.tableExists(connection, "economy_auction_escrow")
        && rowExists(
            connection,
            "SELECT 1 FROM economy_auction_escrow"
                + " WHERE item_uid=? OR origin_uid=? OR (seller=? AND tab=? AND origin_slot=?)"
                + " LIMIT 1",
            material.itemUid(),
            material.itemUid(),
            characterId,
            material.tab(),
            material.slot())) {
      throw new ValidationException(
          "auction_locked", "Material is locked in economy_auction_escrow");
    }
  }

  private static void checkMailEscrow(
      Connection connection, long characterId, MaterialRow material) throws SQLException {
    if (!TradeModels.tableExists(connection, "mail_attachments")) {
      return;
    }
    if (rowExists(
        connection,
        "SELECT 1 FROM mail_attachments WHERE state='HELD'"
            + " AND (item_uid=? OR origin_uid=?) LIMIT 1",
        material.itemUid(),
        material.itemUid())) {
      throw new ValidationException("mail_locked", "Material is locked in mail attachment escrow");
    }
    if (!TradeModels.tableExists(connection, "track2_mail")) {
      return;
    }
    if (rowExists(
        connection,
        "SELECT 1 FROM mail_attachments a JOIN track2_mail m ON m.id=a.mail_id"
            + " WHERE a.state='HELD' AND m.owner=? AND m.claimed=0 AND m.deleted=0"
            + " AND a.tab=? AND a.origin_slot=? LIMIT 1",
        characterId,
        material.tab(),
        material.slot())) {
      throw new ValidationException(
          "mail_locked", "Material slot is locked in unclaimed mail escrow");
    }
  }

  private static boolean rowExists(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int countSlotRows(Connection connection, long characterId, int tab, int slot)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SLOT_UNIQUENESS_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slot);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void verifyMaterialQuantity(MaterialRow material, int required) {
    if (required <= 0 || material.stackCount() < required) {
      throw new IllegalArgumentException("Insufficient growth material: " + material.itemId());
    }
  }
}
