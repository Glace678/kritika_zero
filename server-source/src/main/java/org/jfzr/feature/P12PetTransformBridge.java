/* 【模块职责】单事务桥接 5 条宠物变换与洗属性协议(0xF6D6/0xF92D/0x0EC0/0x27CF/0xB1D5)、0xC452 自动喂食口粮设置并暴露只读投影。
 * 【上游入口与下游输出】P12InventoryTransformService 委托调用；经 P12WaveStateDao.runAtomic 扣费/扣材料并调用 PetAndServantLifecycleService.*InTx 及 PetFoodSelection 落库。
 * 【线程模型与不变量】无共享可变业务状态；独立 DDL 提交后才进入业务事务，任何校验或资源失败整事务回滚并置 Result=1，绝不写假计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动解包、规则或落库后运行 P12PetTransformBridgeRegression、PetAutoFeedRegression、PetAndServantLifecycleRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntBinaryOperator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.economy.zenith.PetFoodSelection;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedResult;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedStatus;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedTickResult;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-transaction bridge for {@code 0xF6D6} (EvolvePet), {@code 0xF92D} (TransferPetTalent),
 * {@code 0x0EC0} (RestorePetShape), {@code 0x27CF} (ChangePetShape), {@code 0xB1D5}
 * (ChangePetStatusPercentage), and {@code 0xC452} (SetAutoPetFood). Costs and percentage bounds
 * come from {@link LifecycleRules} (note: {@code resource-minimal/} has no static XML tables for
 * these costs or bounds).
 */
public final class P12PetTransformBridge {
  private static final int MAX_SHAPE_ID_CHARS = 128;
  private static final int MIN_EVOLVE_BYTES = 8;
  private static final int MAX_EVOLVE_BYTES = 8 + 4 + MAX_SHAPE_ID_CHARS * 2;
  private static final int TALENT_BYTES = 16;
  private static final int SINGLE_SERIAL_BYTES = 8;
  private static final int MIN_CHANGE_SHAPE_BYTES = 12;
  private static final int MAX_CHANGE_SHAPE_BYTES = 8 + 4 + MAX_SHAPE_ID_CHARS * 2;
  public static final String STOCK_PET_PROJECTION_SYNC_KEY = "_p12StockPetProjectionSync";
  public static final int OP_AUTO_FEED_TICK = P12InventoryTransformService.OP_SET_AUTO_PET_FOOD;
  private static final Logger LOG = LoggerFactory.getLogger(P12PetTransformBridge.class);
  private static final CopyOnWriteArrayList<PetProjectionSyncListener> PROJECTION_LISTENERS =
      new CopyOnWriteArrayList<>();
  private static final AtomicBoolean MISSING_CONSUMER_WARNED = new AtomicBoolean(false);
  private static final AtomicLong UNCONSUMED_PROJECTION_DROPS = new AtomicLong(0L);
  private static final String PET_TRANSFORM_LEDGER_SINK = "pet_transform";
  private static final int MIN_AUTO_PET_FOOD_BYTES = 4;
  private static final int MAX_AUTO_PET_FOOD_BYTES = 516;
  private static final Map<Database, Boolean> SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final IntBinaryOperator DEFAULT_ROLLER =
      (min, max) -> ThreadLocalRandom.current().nextInt(min, max + 1);

  private static volatile LifecycleRules activeRules = LifecycleRules.defaultRules();
  private static volatile IntBinaryOperator percentageRoller = DEFAULT_ROLLER;

  private P12PetTransformBridge() {}

  @FunctionalInterface
  public interface PetProjectionSyncListener {
    void onProjectionUpdated(int charId, int opCode, PetProjection projection);
  }

  private record EvolveReq(long petSerial, String newShapeId) {}
  private record TalentReq(long sourcePetSerial, long targetPetSerial) {}
  private record ShapeReq(long petSerial, String newShapeId) {}
  private record PetSlot(int tab, int slot) {}
  private record TalentOutcome(PetSlot slot, PetInstance targetPet) {}
  private record StackRow(long rowId, int tab, int slot, int stackCount) {}
  private record CostReceipt(boolean goldSpent, List<InventorySlotSync> syncedSlots) {}
  private record TxOutcome<T>(T value, CostReceipt receipt) {}

  public static boolean registerProjectionListener(PetProjectionSyncListener listener) {
    return listener != null && PROJECTION_LISTENERS.addIfAbsent(listener);
  }

  public static boolean unregisterProjectionListener(PetProjectionSyncListener listener) {
    return listener != null && PROJECTION_LISTENERS.remove(listener);
  }

  public static int registeredProjectionListenerCount() {
    return PROJECTION_LISTENERS.size();
  }

  public static long unconsumedProjectionDropCount() {
    return UNCONSUMED_PROJECTION_DROPS.get();
  }

  public static boolean hasWarnedMissingProjectionListener() {
    return MISSING_CONSUMER_WARNED.get();
  }

  public static void resetProjectionListenersForTest() {
    PROJECTION_LISTENERS.clear();
    MISSING_CONSUMER_WARNED.set(false);
    UNCONSUMED_PROJECTION_DROPS.set(0L);
  }

  public static Optional<PetProjection> extractProjectionFromOverrides(
      Map<String, Object> overrides) {
    if (overrides == null) {
      return Optional.empty();
    }
    Object raw = overrides.get(STOCK_PET_PROJECTION_SYNC_KEY);
    return raw instanceof PetProjection projection ? Optional.of(projection) : Optional.empty();
  }

  public static Optional<PetProjection> publishPetProjection(
      P12WaveStateDao dao,
      int characterId,
      long petSerial,
      int opCode,
      Map<String, Object> overrides) {
    Optional<PetProjection> loaded = loadPetProjection(dao, characterId, petSerial);
    if (loaded.isEmpty()) {
      return Optional.empty();
    }
    PetProjection projection = loaded.get();
    if (overrides != null) {
      overrides.put(STOCK_PET_PROJECTION_SYNC_KEY, projection);
    }
    dispatchProjectionUpdate(characterId, opCode, projection);
    return loaded;
  }

  public static LifecycleRules rules() { return activeRules; }
  public static void setRulesForTest(LifecycleRules r) { activeRules = r != null ? r : LifecycleRules.defaultRules(); }
  public static void resetRulesForTest() { activeRules = LifecycleRules.defaultRules(); }
  public static void setPercentageRollerForTest(IntBinaryOperator r) { percentageRoller = r != null ? r : DEFAULT_ROLLER; }
  public static void resetPercentageRollerForTest() { percentageRoller = DEFAULT_ROLLER; }

  public static byte[] encodeEvolvePetRequest(long petSerial) {
    return new PacketWriter().u64(petSerial).toByteArray();
  }

  public static byte[] encodeEvolvePetRequest(long petSerial, String newShapeId) {
    if (newShapeId == null || newShapeId.isEmpty()) {
      return encodeEvolvePetRequest(petSerial);
    }
    return new PacketWriter().u64(petSerial).bytes(RoleListBuilder.wstr(newShapeId)).toByteArray();
  }

  public static byte[] encodeTransferPetTalentRequest(long sourcePetSerial, long targetPetSerial) {
    return new PacketWriter().u64(sourcePetSerial).u64(targetPetSerial).toByteArray();
  }

  public static byte[] encodeRestorePetShapeRequest(long petSerial) { return encodeEvolvePetRequest(petSerial); }

  public static byte[] encodeChangePetShapeRequest(long petSerial, String targetShapeId) {
    return new PacketWriter().u64(petSerial).bytes(RoleListBuilder.wstr(targetShapeId == null ? "" : targetShapeId)).toByteArray();
  }

  public static byte[] encodeChangePetStatPctRequest(long petSerial) { return encodeEvolvePetRequest(petSerial); }

  public static Optional<PetProjection> loadActivePetProjection(P12WaveStateDao dao, int characterId) {
    PetAndServantLifecycleService svc = readonlyLifecycle(dao, characterId);
    return svc == null ? Optional.empty() : svc.getActivePetProjection(characterId);
  }

  public static Optional<PetProjection> loadPetProjection(P12WaveStateDao dao, int characterId, long petSerial) {
    PetAndServantLifecycleService svc = petSerial > 0L ? readonlyLifecycle(dao, characterId) : null;
    return svc == null ? Optional.empty() : svc.getPetProjection(characterId, petSerial);
  }

  public static AutoFeedTickResult tickSummonedPetSatietyAndAutoFeed(
      P12WaveStateDao dao, int characterId, int satietyLoss) {
    return tickSummonedPetSatietyAndAutoFeed(
        dao,
        characterId,
        satietyLoss,
        PetAndServantLifecycleService.DEFAULT_AUTO_FEED_SATIETY_GAIN,
        0L);
  }

  public static AutoFeedTickResult tickSummonedPetSatietyAndAutoFeed(
      P12WaveStateDao dao, int characterId, int satietyLoss, int satietyGain, long expGain) {
    return tickSummonedPetSatietyAndAutoFeed(dao, characterId, satietyLoss, satietyGain, expGain, null);
  }

  public static AutoFeedTickResult tickSummonedPetSatietyAndAutoFeed(
      P12WaveStateDao dao,
      int characterId,
      int satietyLoss,
      int satietyGain,
      long expGain,
      Map<String, Object> overrides) {
    if (dao == null || dao.database() == null || characterId <= 0 || satietyLoss < 0) {
      return new AutoFeedTickResult(
          new AutoFeedResult(AutoFeedStatus.NO_ACTIVE_PET, Optional.empty(), Optional.empty()),
          List.of());
    }
    ensurePetSchemaCommitted(dao);
    PetAndServantLifecycleService svc = new PetAndServantLifecycleService(dao.database(), activeRules);
    AutoFeedTickResult result =
        dao.runAtomic(
            true,
            conn ->
                svc.tickSummonedPetSatietyAndAutoFeedInTx(
                    conn, characterId, satietyLoss, satietyGain, expGain));
    if (result.autoFeed().status() == AutoFeedStatus.FED && result.autoFeed().pet().isPresent()) {
      PetProjection projection = PetProjection.from(result.autoFeed().pet().get());
      if (overrides != null) {
        if (!result.syncedSlots().isEmpty()) {
          overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, result.syncedSlots());
        }
        overrides.put(STOCK_PET_PROJECTION_SYNC_KEY, projection);
      }
      dispatchProjectionUpdate(characterId, OP_AUTO_FEED_TICK, projection);
    }
    return result;
  }

  public static void handleEvolvePet(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    byte[] payload = unwrapBody(session, packet, MIN_EVOLVE_BYTES, MAX_EVOLVE_BYTES);
    EvolveReq req = decodeEvolveRequest(payload);
    if (req == null || !canExecute(dao, characterId, session)) {
      rejectEvolve(overrides);
      return;
    }
    TxOutcome<PetInstance> out = runSafeTx(dao, characterId, conn -> evolveTx(conn, characterId, req, activeRules));
    if (out == null) {
      rejectEvolve(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("EvolveType", out.value().evolveStage());
    overrides.put("RdbSerial", out.value().petSerial());
    publishSyncKeys(
        overrides,
        out.receipt(),
        PetProjection.from(out.value()),
        characterId,
        P12InventoryTransformService.OP_EVOLVE_PET);
  }

  public static void handleTransferPetTalent(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    byte[] payload = unwrapBody(session, packet, TALENT_BYTES, TALENT_BYTES);
    TalentReq req = decodeTalentRequest(payload);
    if (req == null || !canExecute(dao, characterId, session)) {
      rejectTransferTalent(overrides);
      return;
    }
    TxOutcome<TalentOutcome> out =
        runSafeTx(dao, characterId, conn -> transferTalentTx(conn, characterId, req, activeRules.transformRules()));
    if (out == null) {
      rejectTransferTalent(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("InvenTab", out.value().slot().tab());
    overrides.put("SlotIndex", out.value().slot().slot());
    PetProjection projection =
        out.value().targetPet() != null ? PetProjection.from(out.value().targetPet()) : null;
    publishSyncKeys(
        overrides,
        out.receipt(),
        projection,
        characterId,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT);
  }

  public static void handleRestorePetShape(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    byte[] payload = unwrapBody(session, packet, SINGLE_SERIAL_BYTES, SINGLE_SERIAL_BYTES);
    long petSerial = decodeSingleSerial(payload);
    if (petSerial <= 0L || !canExecute(dao, characterId, session)) {
      overrides.put("Result", 1);
      return;
    }
    finishSimple(
        runSafeTx(dao, characterId, conn -> restoreShapeTx(conn, characterId, petSerial, activeRules.transformRules())),
        overrides,
        characterId,
        P12InventoryTransformService.OP_RESTORE_PET_SHAPE);
  }

  public static void handleChangePetShape(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    byte[] payload = unwrapBody(session, packet, MIN_CHANGE_SHAPE_BYTES, MAX_CHANGE_SHAPE_BYTES);
    ShapeReq req = decodeChangeShapeRequest(payload);
    if (req == null || !canExecute(dao, characterId, session)) {
      overrides.put("Result", 1);
      return;
    }
    finishSimple(
        runSafeTx(dao, characterId, conn -> changeShapeTx(conn, characterId, req, activeRules.transformRules())),
        overrides,
        characterId,
        P12InventoryTransformService.OP_CHANGE_PET_SHAPE);
  }

  public static void handleChangePetStatPct(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    byte[] payload = unwrapBody(session, packet, SINGLE_SERIAL_BYTES, SINGLE_SERIAL_BYTES);
    long petSerial = decodeSingleSerial(payload);
    if (petSerial <= 0L || !canExecute(dao, characterId, session)) {
      rejectStatPct(overrides);
      return;
    }
    TxOutcome<PetInstance> out =
        runSafeTx(dao, characterId, conn -> rerollStatPctTx(conn, characterId, petSerial, activeRules.transformRules()));
    if (out == null) {
      rejectStatPct(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("NewPercentage", out.value().statusPercentage());
    publishSyncKeys(
        overrides,
        out.receipt(),
        PetProjection.from(out.value()),
        characterId,
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT);
  }

  private static TxOutcome<PetInstance> evolveTx(
      Connection conn, int characterId, EvolveReq req, LifecycleRules rules) throws SQLException {
    if (req.newShapeId() != null && !rules.transformRules().isShapeAllowed(req.newShapeId())) {
      throw new BusinessRejectionException("Disallowed pet evolution shape ID: " + req.newShapeId());
    }
    PetInstance current = requireOwnedIdlePet(conn, characterId, req.petSerial());
    int nextStage = current.evolveStage() + 1;
    EvolveRule rule = rules.evolveRuleForStage(nextStage).orElse(null);
    if (nextStage > rules.maxEvolveStage() || rule == null || current.level() < rule.requiredLevel()) {
      throw new BusinessRejectionException("Pet evolution requirements not met");
    }
    CostReceipt receipt =
        deductCosts(
            conn,
            characterId,
            P12InventoryTransformService.OP_EVOLVE_PET,
            rule.goldCost(),
            rule.materialItemId(),
            rule.materialCount());
    PetInstance updated = PetAndServantLifecycleService.evolvePetInTx(
        conn, characterId, req.petSerial(), req.newShapeId(), rules, nowSec());
    return new TxOutcome<>(updated, receipt);
  }

  private static TxOutcome<TalentOutcome> transferTalentTx(
      Connection conn, int characterId, TalentReq req, TransformRules rules) throws SQLException {
    requireConfiguredTransformCost(
        rules,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
        rules.talentTransferGoldCost(),
        rules.talentTransferMaterialCount());
    PetInstance source = requireOwnedIdlePet(conn, characterId, req.sourcePetSerial());
    requireOwnedIdlePet(conn, characterId, req.targetPetSerial());
    if (source.talentId() == null || source.talentId().isBlank()) {
      throw new BusinessRejectionException("Source pet has no talent to transfer");
    }
    CostReceipt receipt =
        deductCosts(
            conn,
            characterId,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            rules.talentTransferGoldCost(),
            rules.talentTransferMaterialItemId(),
            rules.talentTransferMaterialCount());
    PetAndServantLifecycleService.transferPetTalentInTx(
        conn, characterId, req.sourcePetSerial(), req.targetPetSerial(), nowSec());
    PetInstance updatedTarget =
        PetAndServantLifecycleService.getPetInTx(conn, characterId, req.targetPetSerial())
            .orElse(null);
    return new TxOutcome<>(
        new TalentOutcome(resolvePetInventorySlot(conn, characterId, req.targetPetSerial()), updatedTarget),
        receipt);
  }

  private static TxOutcome<PetInstance> restoreShapeTx(
      Connection conn, int characterId, long petSerial, TransformRules rules) throws SQLException {
    requireConfiguredTransformCost(
        rules,
        P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
        rules.restoreShapeGoldCost(),
        rules.restoreShapeMaterialCount());
    PetInstance current = requireOwnedIdlePet(conn, characterId, petSerial);
    String original = current.originalShapeId() == null ? "" : current.originalShapeId();
    if (original.equals(current.shapeId())) {
      throw new BusinessRejectionException("Pet already in original shape");
    }
    CostReceipt receipt =
        deductCosts(
            conn,
            characterId,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            rules.restoreShapeGoldCost(),
            rules.restoreShapeMaterialItemId(),
            rules.restoreShapeMaterialCount());
    return new TxOutcome<>(
        PetAndServantLifecycleService.restorePetShapeInTx(conn, characterId, petSerial, nowSec()), receipt);
  }

  private static TxOutcome<PetInstance> changeShapeTx(
      Connection conn, int characterId, ShapeReq req, TransformRules rules) throws SQLException {
    requireConfiguredTransformCost(
        rules,
        P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
        rules.changeShapeGoldCost(),
        rules.changeShapeMaterialCount());
    if (!rules.isShapeAllowed(req.newShapeId())) {
      throw new BusinessRejectionException("Disallowed pet shape ID: " + req.newShapeId());
    }
    PetInstance current = requireOwnedIdlePet(conn, characterId, req.petSerial());
    if (req.newShapeId().equals(current.shapeId())) {
      throw new BusinessRejectionException("Pet already has target shape");
    }
    CostReceipt receipt =
        deductCosts(
            conn,
            characterId,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            rules.changeShapeGoldCost(),
            rules.changeShapeMaterialItemId(),
            rules.changeShapeMaterialCount());
    PetInstance updated = PetAndServantLifecycleService.changePetShapeInTx(
        conn, characterId, req.petSerial(), req.newShapeId(), nowSec());
    return new TxOutcome<>(updated, receipt);
  }

  private static TxOutcome<PetInstance> rerollStatPctTx(
      Connection conn, int characterId, long petSerial, TransformRules rules) throws SQLException {
    requireConfiguredTransformCost(
        rules,
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
        rules.rerollStatGoldCost(),
        rules.rerollStatMaterialCount());
    requireOwnedIdlePet(conn, characterId, petSerial);
    int rolled = percentageRoller.applyAsInt(rules.minStatusPercentage(), rules.maxStatusPercentage());
    if (rolled < rules.minStatusPercentage() || rolled > rules.maxStatusPercentage()) {
      throw new BusinessRejectionException("Rolled percentage out of bounds");
    }
    CostReceipt receipt =
        deductCosts(
            conn,
            characterId,
            P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
            rules.rerollStatGoldCost(),
            rules.rerollStatMaterialItemId(),
            rules.rerollStatMaterialCount());
    PetInstance updated = PetAndServantLifecycleService.changePetStatusPercentageInTx(
        conn, characterId, petSerial, rolled, rules, nowSec());
    return new TxOutcome<>(updated, receipt);
  }

  private static void requireConfiguredTransformCost(
      TransformRules rules, int opcode, long goldCost, int materialCount) {
    if (!rules.isCostAuthorized(goldCost, materialCount)) {
      String reason =
          "Pet transform cost not configured (fail-closed) for op=0x"
              + Integer.toHexString(opcode).toUpperCase();
      LOG.warn(reason);
      throw new BusinessRejectionException(reason);
    }
  }

  private static PetAndServantLifecycleService readonlyLifecycle(P12WaveStateDao dao, int characterId) {
    if (dao == null || dao.database() == null || characterId <= 0) {
      return null;
    }
    if (dao.usesBatchEngine()) {
      dao.flush();
    }
    return new PetAndServantLifecycleService(dao.database(), activeRules);
  }

  private static <T> TxOutcome<T> runSafeTx(
      P12WaveStateDao dao, int characterId, P12WaveStateDao.SqlWriteWork<TxOutcome<T>> work) {
    ensurePetSchemaCommitted(dao);
    try {
      return dao.runAtomic(true, conn -> {
        requireStockTablesAndOwner(conn, characterId);
        try {
          return work.execute(conn);
        } catch (LifecycleException rejected) {
          throw new BusinessRejectionException(rejected.getMessage());
        }
      });
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  private static boolean isOnlineTownAlive(Session session) {
    if (session == null) {
      return false;
    }
    if (session.channel() == null) {
      return true;
    }
    return session.villageEntry() && session.characterId() > 0 && session.combatPlayerHp() > 0.0;
  }

  private static byte[] unwrapBody(Session session, Packet packet, int minBytes, int maxBytes) {
    if (!isOnlineTownAlive(session) || packet == null) {
      return null;
    }
    return EconomyEnvelope.body(session, packet, minBytes, maxBytes);
  }

  private static boolean canExecute(P12WaveStateDao dao, int characterId, Session session) {
    if (dao == null || dao.database() == null || characterId <= 0 || session == null) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      return TradeModels.tableExists(conn, "game_character")
          && TradeModels.tableExists(conn, "character_inventory");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect stock tables for pet transform", failure);
    }
  }

  private static void ensurePetSchemaCommitted(P12WaveStateDao dao) {
    Database db = dao.database();
    if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
      return;
    }
    dao.runAtomic(true, conn -> { PetAndServantLifecycleService.ensureSchema(conn); return null; });
    SCHEMA_READY.put(db, Boolean.TRUE);
  }

  private static void requireStockTablesAndOwner(Connection conn, int characterId) throws SQLException {
    boolean ready = TradeModels.tableExists(conn, "game_character")
        && TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.tableExists(conn, "p19_pet_instance")
        && StockLedgerRows.hasStockCharacter(conn, characterId);
    if (!ready) {
      throw new BusinessRejectionException("Missing stock tables or character owner");
    }
  }

  private static PetInstance requireOwnedIdlePet(Connection conn, int characterId, long petSerial)
      throws SQLException {
    PetInstance pet = PetAndServantLifecycleService.getPetInTx(conn, characterId, petSerial)
        .orElseThrow(() -> new BusinessRejectionException("Pet not owned by character"));
    if (PetAndServantLifecycleService.isPetInExpeditionInTx(
        conn, characterId, pet.petId(), petSerial)) {
      throw new BusinessRejectionException("Pet is bound to an active expedition");
    }
    return pet;
  }

  private static CostReceipt deductCosts(
      Connection conn, int characterId, int opcode, long goldCost, String itemId, int itemCount)
      throws SQLException {
    boolean ledgerActive =
        (goldCost > 0L || itemCount > 0)
            && UnifiedGameLedgerRepository.enabled()
            && StockIdentity.hasIdentityColumns(conn);
    UnifiedGameLedgerRepository journal =
        ledgerActive ? new UnifiedGameLedgerRepository(conn, opcode, null) : null;
    boolean goldSpent = false;
    if (goldCost > 0L) {
      long[] after = StockLedgerRows.adjustCharacterWallet(conn, characterId, -goldCost, 0L);
      if (journal != null) {
        StockIdentity.assertWallet(conn, characterId, after[0], after[1]);
        journal.consume(characterId, PET_TRANSFORM_LEDGER_SINK, "GOLD", 0L, goldCost, after[0]);
      }
      goldSpent = true;
    }
    return new CostReceipt(goldSpent, deductMaterial(conn, characterId, itemId, itemCount, journal));
  }

  private static List<InventorySlotSync> deductMaterial(
      Connection conn,
      int characterId,
      String itemId,
      int needed,
      UnifiedGameLedgerRepository journal)
      throws SQLException {
    if (needed <= 0) {
      return List.of();
    }
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Material item ID not configured");
    }
    List<InventorySlotSync> synced = new ArrayList<>();
    int remaining = needed;
    for (StackRow stack : loadMaterialStacks(conn, characterId, itemId)) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      long uid = journal != null ? StockIdentity.owned(conn, characterId, stack.rowId()) : 0L;
      applyStackDeduction(conn, characterId, stack, take);
      if (journal != null) {
        int remainingAfter = stack.stackCount() - take;
        StockIdentity.assertStack(conn, characterId, uid, itemId, remainingAfter);
        journal.consume(
            characterId,
            PET_TRANSFORM_LEDGER_SINK,
            UnifiedGameLedgerRepository.item(itemId),
            uid,
            take,
            remainingAfter);
      }
      synced.add(new InventorySlotSync(stack.tab(), stack.slot(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient pet transform material: " + itemId);
    }
    return List.copyOf(synced);
  }

  private static String materialExpireClause(Connection conn) throws SQLException {
    return StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time")
        ? " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))"
        : "";
  }

  private static List<StackRow> loadMaterialStacks(Connection conn, int characterId, String itemId)
      throws SQLException {
    String tabExpr = StockLedgerRows.hasColumn(conn, "character_inventory", "tab")
        ? "tab" : String.valueOf(PetAndServantLifecycleService.PET_MATERIAL_TAB);
    String expireClause = materialExpireClause(conn);
    String sql = "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory "
        + "WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0 AND stack_count > 0"
        + expireClause + " ORDER BY slot_index ASC, id ASC";
    List<StackRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new StackRow(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return rows;
  }

  private static void applyStackDeduction(Connection conn, int characterId, StackRow stack, int take)
      throws SQLException {
    String expireClause = materialExpireClause(conn);
    boolean deleteAll = take == stack.stackCount();
    String sql = deleteAll
        ? "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0 AND stack_count = ?" + expireClause
        : "UPDATE character_inventory SET stack_count = stack_count - ? WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0 AND stack_count >= ?" + expireClause;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (!deleteAll) {
        ps.setInt(idx++, take);
      }
      ps.setLong(idx++, stack.rowId());
      ps.setInt(idx++, characterId);
      ps.setInt(idx, deleteAll ? stack.stackCount() : take);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent material modification conflict");
      }
    }
  }

  private static PetSlot resolvePetInventorySlot(Connection conn, int characterId, long petSerial)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    boolean hasSerial = StockLedgerRows.hasColumn(conn, "character_inventory", "item_serial");
    String tabExpr = hasTab ? "tab" : String.valueOf(PetAndServantLifecycleService.PET_TAB);
    String matchSql = hasSerial
        ? "(id = ? OR ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = ?)"
        : "id = ?";
    String sql = "SELECT " + tabExpr + ", slot_index FROM character_inventory WHERE character_id = ? AND "
        + matchSql + " ORDER BY id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, petSerial);
      if (hasSerial) {
        ps.setLong(3, petSerial);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new PetSlot(rs.getInt(1), rs.getInt(2));
        }
      }
    }
    return new PetSlot(PetAndServantLifecycleService.PET_TAB, 0);
  }

  private static EvolveReq decodeEvolveRequest(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    long petSerial = new PacketReader(body).u64();
    if (petSerial <= 0L) {
      return null;
    }
    if (body.length == 8) {
      return new EvolveReq(petSerial, null);
    }
    if (P12WireDecoders.nextWideStringOffset(body, 8) != body.length) {
      return null;
    }
    String shape = P12WireDecoders.tryReadWideStringAt(body, 8);
    if (shape.isEmpty()) {
      return new EvolveReq(petSerial, null);
    }
    if (!PetAndServantLifecycleService.isValidShapeId(shape)) {
      return null;
    }
    return new EvolveReq(petSerial, shape);
  }

  private static TalentReq decodeTalentRequest(byte[] body) {
    if (body == null || body.length != 16) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    long source = reader.u64();
    long target = reader.u64();
    return source > 0L && target > 0L && source != target ? new TalentReq(source, target) : null;
  }

  private static ShapeReq decodeChangeShapeRequest(byte[] body) {
    if (body == null || body.length <= 8) {
      return null;
    }
    long petSerial = new PacketReader(body).u64();
    if (petSerial <= 0L || P12WireDecoders.nextWideStringOffset(body, 8) != body.length) {
      return null;
    }
    String shape = P12WireDecoders.tryReadWideStringAt(body, 8);
    return PetAndServantLifecycleService.isValidShapeId(shape) ? new ShapeReq(petSerial, shape) : null;
  }

  private static long decodeSingleSerial(byte[] body) {
    if (body == null || body.length != 8) {
      return -1L;
    }
    long serial = new PacketReader(body).u64();
    return serial > 0L ? serial : -1L;
  }

  private static void finishSimple(
      TxOutcome<PetInstance> out, Map<String, Object> overrides, int characterId, int opCode) {
    if (out == null) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put("Result", 0);
    publishSyncKeys(overrides, out.receipt(), PetProjection.from(out.value()), characterId, opCode);
  }

  private static void publishSyncKeys(
      Map<String, Object> overrides,
      CostReceipt receipt,
      PetProjection projection,
      int characterId,
      int opCode) {
    if (receipt.goldSpent()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!receipt.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, receipt.syncedSlots());
    }
    if (projection != null) {
      overrides.put(STOCK_PET_PROJECTION_SYNC_KEY, projection);
      dispatchProjectionUpdate(characterId, opCode, projection);
    }
  }

  private static void dispatchProjectionUpdate(
      int characterId, int opCode, PetProjection projection) {
    if (projection == null) {
      return;
    }
    if (PROJECTION_LISTENERS.isEmpty()) {
      UNCONSUMED_PROJECTION_DROPS.incrementAndGet();
      if (MISSING_CONSUMER_WARNED.compareAndSet(false, true)) {
        LOG.warn(
            "No PetProjectionSyncListener registered; pet projection update "
                + "(charId={}, op=0x{}, petSerial={}) was not consumed by upstream sync",
            characterId,
            Integer.toHexString(opCode).toUpperCase(),
            projection.petSerial());
      }
      return;
    }
    for (PetProjectionSyncListener listener : PROJECTION_LISTENERS) {
      try {
        listener.onProjectionUpdated(characterId, opCode, projection);
      } catch (RuntimeException failure) {
        LOG.warn(
            "PetProjectionSyncListener threw exception for charId={}, op=0x{}, petSerial={}",
            characterId,
            Integer.toHexString(opCode).toUpperCase(),
            projection.petSerial(),
            failure);
      }
    }
  }

  private static void rejectEvolve(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("EvolveType", 0);
    overrides.put("RdbSerial", 0L);
  }

  private static void rejectTransferTalent(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("InvenTab", 0);
    overrides.put("SlotIndex", 0);
  }

  private static void rejectStatPct(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("NewPercentage", 0);
  }

  private static long nowSec() { return System.currentTimeMillis() / 1000L; }

  static void handleSetAutoPetFood(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] payload =
        unwrapBody(clientSession, packet, MIN_AUTO_PET_FOOD_BYTES, MAX_AUTO_PET_FOOD_BYTES);
    if (payload == null) {
      rejectAutoPetFood(overrides);
      return;
    }
    if (isExplicitClearFrame(payload)) {
      boolean cleared = PetFoodSelection.clear(stateDao, characterId);
      if (!cleared) {
        rejectAutoPetFood(overrides);
        return;
      }
      overrides.put("Result", 0);
      overrides.put("PetFoodItemId", "");
      return;
    }
    String foodId = P12WireDecoders.tryReadWideStringAt(payload, 0);
    if (foodId.isEmpty()
        || payload.length != foodId.length() * 2 + 4
        || readI16(payload, payload.length - 2) != 0
        || !PetFoodSelection.select(stateDao, characterId, foodId)) {
      rejectAutoPetFood(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("PetFoodItemId", foodId);
  }

  private static boolean isExplicitClearFrame(byte[] payload) {
    if (payload.length != MIN_AUTO_PET_FOOD_BYTES) {
      return false;
    }
    int codeUnits = readU16(payload, 0);
    int trailing = readI16(payload, 2);
    return (codeUnits == 0 || codeUnits == 1) && trailing == 0;
  }

  private static void rejectAutoPetFood(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("PetFoodItemId", "");
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static int readI16(byte[] body, int offset) {
    return (short) ((body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8));
  }
}
