/* 【模块职责】单事务总编排器，将安全区双检、V1/V2 券核销、技能与职业迁移、不兼容卸装与状态版本递增收口至单笔 BEGIN IMMEDIATE 事务。
 * 【上游入口与下游输出】由 L003ClassChangeEndpoint 默认绑定调用；事务提交成功后触发 L003PostCommitSync 下发本机刷新帧与城镇 AOI 广播。
 * 【线程模型与不变量】通过 L003CharacterLockTable 串行化同角色请求，仅由 L003ClassChangeAuthenticator 扣券一次，任一步骤异常整笔回滚且严禁提交后推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更事务顺序或错误码映射后必须运行 L003SingleTxOrchestratorTest 与全套 L003*Test。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l003.L003ClassChangeAuthenticator.AuthorizationReceipt;
import org.jfzr.expansion.l003.L003ClassChangeCodec.DecodedRequest;
import org.jfzr.expansion.l003.L003ClassChangeCodec.WireSchemaVersion;
import org.jfzr.expansion.l003.L003EquipmentCompatibilityService.UnequipResult;
import org.jfzr.expansion.l003.L003SafeZoneGate.GuardedOutcome;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.TxOutcome;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.session.Session;

public final class L003DefaultClassChangeService implements L003ClassChangeService {
  public static final int ERR_AUTH_BASE = 4000;
  public static final int ERR_INVENTORY_FULL = 4101;
  public static final int ERR_MIGRATION_BASE = 4200;
  public static final int ERR_LOCK_BUSY =
      ERR_MIGRATION_BASE + L003SkillMigrationEngine.Reason.LOCK_BUSY.ordinal() + 1;

  private static final L003DefaultClassChangeService SHARED = new L003DefaultClassChangeService();

  private final L003CharacterLockTable lockTable;
  private final long lockTimeoutMs;
  private final L003SafeZoneGate safeZoneGate;
  private final BuffTickScheduler buffScheduler;
  private final SpatialAoiGrid.Scenes aoi;
  private final VillagePositionStream villagePositions;

  private record CommittedBundle(
      AuthorizationReceipt auth,
      TxOutcome migration,
      UnequipResult unequip,
      byte[] consumedVoucherFrame) {}

  public L003DefaultClassChangeService() {
    this(new L003CharacterLockTable(), 0L, new L003SafeZoneGate(), null, null, null);
  }

  public L003DefaultClassChangeService(
      L003CharacterLockTable lockTable,
      long lockTimeoutMs,
      L003SafeZoneGate safeZoneGate,
      BuffTickScheduler buffScheduler,
      SpatialAoiGrid.Scenes aoi,
      VillagePositionStream villagePositions) {
    this.lockTable = Objects.requireNonNull(lockTable, "lockTable");
    if (lockTimeoutMs < 0L) {
      throw new IllegalArgumentException("Negative lockTimeoutMs: " + lockTimeoutMs);
    }
    this.lockTimeoutMs = lockTimeoutMs;
    this.safeZoneGate = Objects.requireNonNull(safeZoneGate, "safeZoneGate");
    this.buffScheduler = buffScheduler;
    this.aoi = aoi;
    this.villagePositions = villagePositions;
  }

  public static L003DefaultClassChangeService shared() {
    return SHARED;
  }

  public L003CharacterLockTable lockTable() {
    return lockTable;
  }

  @Override
  public ExecutionResult execute(GameContext context, Session session, DecodedRequest request)
      throws Exception {
    if (context == null || context.database() == null) {
      return ExecutionResult.rejected(
          L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE, "GameContext database is unavailable");
    }
    if (session == null || session.characterId() <= 0 || request == null) {
      return ExecutionResult.rejected(
          L003ClassChangeCodec.ERR_INVALID_SESSION, "Invalid session or request");
    }
    int characterId = session.characterId();
    L003CharacterLockTable.LockLease lease = lockTable.tryAcquire(characterId, lockTimeoutMs);
    if (lease == null) {
      return ExecutionResult.rejected(
          ERR_LOCK_BUSY, "Concurrent class change in progress for character " + characterId);
    }
    try (lease) {
      return executeUnderLock(context, session, characterId, request);
    }
  }

  private ExecutionResult executeUnderLock(
      GameContext context, Session session, int characterId, DecodedRequest request)
      throws SQLException {
    Database db = context.database();
    String characterName = resolveCharacterName(context, db, characterId);
    GuardedOutcome<CommittedBundle> outcome;
    try {
      outcome =
          safeZoneGate.executeGuarded(
              db,
              session,
              characterId,
              characterName,
              txConn -> executeInSingleTx(txConn, characterId, request));
    } catch (L003RejectionException rejected) {
      return ExecutionResult.rejected(
          ERR_AUTH_BASE + rejected.errorCode().ordinal() + 1, rejected.getMessage());
    } catch (InsufficientInventorySpaceException full) {
      return ExecutionResult.rejected(ERR_INVENTORY_FULL, full.getMessage());
    } catch (L003SkillMigrationEngine.Rejected rejected) {
      return ExecutionResult.rejected(
          ERR_MIGRATION_BASE + rejected.reason().ordinal() + 1, rejected.getMessage());
    }
    if (!outcome.committed()) {
      return ExecutionResult.rejected(
          outcome.decision().errorCode(), outcome.decision().detail());
    }
    L003PostCommitSync.afterCommit(context, session, buildSyncRequest(outcome.value()));
    return ExecutionResult.committedSuccess();
  }

  private static CommittedBundle executeInSingleTx(
      Connection txConn, int characterId, DecodedRequest request) throws SQLException {
    L003ClassChangeAuthenticator.Request authRequest = toAuthRequest(characterId, request);
    AuthorizationReceipt auth =
        L003ClassChangeAuthenticator.authenticateAndConsumeInTx(txConn, authRequest);
    byte[] consumedFrame = buildConsumedVoucherFrame(txConn, characterId, auth.consumedItem());
    TxOutcome migration = runMigrationInTx(txConn, characterId, auth);
    UnequipResult unequip = runUnequipInTx(txConn, characterId, auth.lineage().nextClassType());
    incrementStatusRevision(txConn, characterId);
    return new CommittedBundle(auth, migration, unequip, consumedFrame);
  }

  private static L003ClassChangeAuthenticator.Request toAuthRequest(
      int characterId, DecodedRequest request) {
    if (request.schemaVersion() == WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS
        || request.itemInstanceUid() > 0L) {
      return L003ClassChangeAuthenticator.Request.forItemUid(
          characterId, request.itemInstanceUid(), request.targetClassId());
    }
    return new L003ClassChangeAuthenticator.Request(
        characterId, request.tabIndex(), request.slotIndex(), request.targetClassId());
  }

  private static TxOutcome runMigrationInTx(
      Connection txConn, int characterId, AuthorizationReceipt auth) throws SQLException {
    var migrationReq =
        new L003SkillMigrationEngine.Request(
            characterId,
            auth.lineage().oldClassType(),
            auth.lineage().nextClassType(),
            null,
            null);
    try {
      return L003SkillMigrationEngine.executeInTxWithSync(txConn, migrationReq);
    } catch (SQLException | RuntimeException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new SQLException("L003 skill migration failed in single tx", ex);
    }
  }

  private static UnequipResult runUnequipInTx(
      Connection txConn, int characterId, int targetClassId) throws SQLException {
    try {
      return L003EquipmentCompatibilityService.unequipIncompatibleInTxn(
          txConn, characterId, targetClassId);
    } catch (SQLException | RuntimeException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new SQLException("L003 equipment compatibility unequip failed in single tx", ex);
    }
  }

  private static void incrementStatusRevision(Connection txConn, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(txConn, "p3_status_revision")) {
      return;
    }
    String sql =
        "INSERT INTO p3_status_revision(character_id, revision) VALUES (?, 1) "
            + "ON CONFLICT(character_id) DO UPDATE SET revision = revision + 1";
    try (PreparedStatement ps = txConn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  private static byte[] buildConsumedVoucherFrame(
      Connection txConn, int characterId, InventoryActionDao.ConsumedItem consumed)
      throws SQLException {
    if (consumed.remaining() <= 0) {
      return BackpackSender.buildEmpty(consumed.tab(), consumed.slot());
    }
    boolean hasOptionChoice =
        TradeModels.columnExists(txConn, "character_inventory", "option_choice");
    String optionExpr = hasOptionChoice ? "option_choice" : "''";
    String sql =
        "SELECT id, item_row_id, item_id, stack_count, "
            + optionExpr
            + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = txConn.prepareStatement(sql)) {
      ps.setLong(1, consumed.rowId());
      ps.setInt(2, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          return BackpackSender.buildEmpty(consumed.tab(), consumed.slot());
        }
        FeatureDb.InvRow row =
            FeatureDb.InvRow.fromBagResultSet(rows, consumed.tab(), consumed.slot());
        return BackpackSender.buildCommittedDefinition(txConn, row);
      }
    }
  }

  private L003PostCommitSync.SyncRequest buildSyncRequest(CommittedBundle bundle) {
    L003SkillMigrationEngine.Result mig = bundle.migration().result();
    return new L003PostCommitSync.SyncRequest(
        mig.oldClassCode(),
        mig.newClassCode(),
        mig.spBefore(),
        mig.spAfter(),
        mig.removedSkills(),
        mig.grantedSkills(),
        bundle.migration().clearedQuickSlots(),
        bundle.migration().newQuickSlots(),
        0,
        bundle.consumedVoucherFrame(),
        !bundle.unequip().unequippedItems().isEmpty(),
        null,
        buffScheduler,
        aoi,
        villagePositions,
        System.currentTimeMillis());
  }

  private static String resolveCharacterName(GameContext context, Database db, int characterId)
      throws SQLException {
    CharacterDao.Character character =
        context.characters() == null ? null : context.characters().findById((long) characterId);
    if (character != null) {
      return character.name();
    }
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT name FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getString(1) : "";
      }
    }
  }
}
