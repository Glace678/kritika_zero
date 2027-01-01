// 【模块职责】以账号粒度串行锁与单 SQLite 事务处理 0x2267 纹章强化、0xAA10 纹章成长与 0x70E6 付费成长重置。
// 【上游入口与下游输出】供 Phase9GameplayRouter 次日接线或独立调用；读写 L013CrestStore、触发 L013StatusRevisionHook 并输出原生回包。
// 【线程模型与不变量】同账号串行加锁且事务内 BEGIN IMMEDIATE，越级/负数/并发重放 100% 阻断且不扣材料、不写脏状态。
// 【安全修改指南】变更协议编码或事务步骤后须运行 L013CrestAdvancementTest 验证并发重放与二进制回包格式。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013CrestCurveTable.CrestMeta;
import org.jfzr.expansion.l013.L013CrestCurveTable.EnhanceCost;
import org.jfzr.expansion.l013.L013CrestCurveTable.GrowthCost;
import org.jfzr.expansion.l013.L013CrestStore.ConsumedMaterial;
import org.jfzr.expansion.l013.L013CrestStore.CrestState;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Atomic, serialized handler for L013 crest advancement opcodes (0x2267, 0xAA10, 0x70E6). */
public final class L013CrestAdvancementHandler {
  public static final int OP_ENHANCE_CREST = 0x2267;
  public static final int OP_GROWTH_CREST = 0xAA10;
  public static final int OP_GROWTH_RESET_CREST = 0x70E6;

  public static final int STATUS_OK = 0;
  public static final int STATUS_INVALID_REQUEST = 1;
  public static final int STATUS_NOT_OWNED = 2;
  public static final int STATUS_CAP_REACHED = 3;
  public static final int STATUS_INSUFFICIENT_RESOURCES = 4;
  public static final int STATUS_DUPLICATE_REPLAY = 5;

  public static final Set<Integer> SUPPORTED_OPCODES =
      Set.of(OP_ENHANCE_CREST, OP_GROWTH_CREST, OP_GROWTH_RESET_CREST);

  private static final Logger LOG = LoggerFactory.getLogger(L013CrestAdvancementHandler.class);
  private static final int[] EMPTY_DELTAS = new int[0];
  private static final ConcurrentHashMap<Long, ReentrantLock> ACCOUNT_LOCKS =
      new ConcurrentHashMap<>();

  public record DispatchResult(
      int status,
      String reason,
      Packet reply,
      int enhanceLevel,
      int[] slotGrowths,
      long statusRevision,
      L013StatusRevisionHook.SyncSignal syncSignal) {
    public boolean succeeded() {
      return status == STATUS_OK;
    }
  }

  private static final class RejectionException extends RuntimeException {
    final int status;

    RejectionException(int status, String message) {
      super(message);
      this.status = status;
    }
  }

  private record StepResult(
      CrestState after, int deltaEnhance, int deltaGrowthSum, int[] stepDeltas) {}

  private record TxOutcome(
      long accountId,
      String crestId,
      int enhanceLevel,
      int[] slotGrowths,
      int deltaEnhance,
      int deltaGrowthSum,
      int[] stepDeltas,
      long statusRevision) {}

  private L013CrestAdvancementHandler() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static void install(Database db) throws SQLException {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L013CrestStore.ensureSchema(conn);
      L013StatusRevisionHook.installTriggers(conn);
      tx.commit();
    }
  }

  /** Standard online entry point for next-day wiring inside Phase9GameplayRouter. */
  public static boolean handleOnline(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null || !supports(packet.opcode())) {
      return false;
    }
    if (!ctx.database().solo().enabled() || session.characterId() <= 0) {
      return false;
    }
    DispatchResult result =
        dispatch(
            ctx.database(),
            ctx.config().resourceRoot(),
            session.characterId(),
            packet,
            Clock.systemUTC(),
            null,
            ctx,
            session);
    if (result.reply() != null) {
      ctx.sendPacket(session, result.reply());
    }
    return true;
  }

  public static DispatchResult dispatch(
      Database db,
      String resourceRoot,
      long characterId,
      Packet packet,
      Clock clock,
      String requestKey) {
    return dispatch(db, resourceRoot, characterId, packet, clock, requestKey, null, null);
  }

  static DispatchResult dispatch(
      Database db,
      String resourceRoot,
      long characterId,
      Packet packet,
      Clock clock,
      String requestKey,
      GameContext gameContext,
      Session session) {
    if (db == null || packet == null || !supports(packet.opcode()) || characterId <= 0) {
      throw new IllegalArgumentException("Invalid L013 dispatch arguments");
    }
    Phase9Wire.Request request = Phase9Wire.decode(packet);
    int op = request.shape().opcode();
    String crestId = extractCrestId(op, request);
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;

    long lockKey = resolveLockKey(db, characterId);
    ReentrantLock lock = ACCOUNT_LOCKS.computeIfAbsent(lockKey, ignored -> new ReentrantLock(true));
    lock.lock();
    try {
      TxOutcome outcome =
          executeInTxn(db, resourceRoot, characterId, op, request, crestId, effectiveClock, requestKey);
      L013StatusRevisionHook.SyncSignal signal =
          L013StatusRevisionHook.afterCommit(
              outcome.accountId(),
              characterId,
              op,
              outcome.crestId(),
              outcome.statusRevision(),
              gameContext,
              session);
      Packet reply =
          encodeReply(
              request,
              STATUS_OK,
              outcome.crestId(),
              outcome.deltaEnhance(),
              outcome.deltaGrowthSum(),
              outcome.stepDeltas());
      return new DispatchResult(
          STATUS_OK,
          "OK",
          reply,
          outcome.enhanceLevel(),
          outcome.slotGrowths(),
          outcome.statusRevision(),
          signal);
    } catch (RejectionException rejected) {
      Packet reply = encodeReply(request, rejected.status, crestId, 0, 0, EMPTY_DELTAS);
      return new DispatchResult(
          rejected.status,
          rejected.getMessage(),
          reply,
          0,
          new int[L013CrestCurveTable.SLOT_COUNT],
          0L,
          null);
    } catch (IllegalArgumentException badArg) {
      int code = classifyIllegalArgument(badArg.getMessage());
      Packet reply = encodeReply(request, code, crestId, 0, 0, EMPTY_DELTAS);
      return new DispatchResult(
          code, badArg.getMessage(), reply, 0, new int[L013CrestCurveTable.SLOT_COUNT], 0L, null);
    } catch (SQLException sqlEx) {
      LOG.error("[l013] sqlite error op=0x{} char={}", Integer.toHexString(op), characterId, sqlEx);
      throw new IllegalStateException("L013 transaction failed", sqlEx);
    } finally {
      lock.unlock();
    }
  }

  private static TxOutcome executeInTxn(
      Database db,
      String resourceRoot,
      long characterId,
      int op,
      Phase9Wire.Request request,
      String crestId,
      Clock clock,
      String requestKey)
      throws SQLException {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L013CrestStore.ensureSchema(conn);
      long accountId = L013CrestStore.resolveAccountId(conn, characterId);
      if (accountId <= 0) {
        throw new RejectionException(STATUS_INVALID_REQUEST, "Unknown character: " + characterId);
      }
      CrestMeta meta = L013CrestCurveTable.resolveMeta(conn, resourceRoot, crestId);
      if (!L013CrestStore.ownsCrest(conn, accountId, characterId, meta.crestId())) {
        throw new RejectionException(STATUS_NOT_OWNED, "Crest not owned: " + meta.crestId());
      }
      CrestState before = L013CrestStore.loadState(conn, accountId, meta.crestId(), meta.starTier());
      long revBefore = L013StatusRevisionHook.readRevision(conn, characterId);
      long nowSec = clock.instant().getEpochSecond();
      StepResult step =
          switch (op) {
            case OP_ENHANCE_CREST -> handleEnhance(conn, characterId, request, meta, before, requestKey, nowSec);
            case OP_GROWTH_CREST -> handleGrowth(conn, characterId, request, meta, before, requestKey, nowSec);
            case OP_GROWTH_RESET_CREST -> handleReset(conn, characterId, meta, before, requestKey, nowSec);
            default -> throw new RejectionException(STATUS_INVALID_REQUEST, "Unsupported opcode");
          };
      long rev =
          L013StatusRevisionHook.ensureRevisionIncrementedInTxn(
              conn, accountId, characterId, revBefore);
      tx.commit();
      return new TxOutcome(
          accountId,
          meta.crestId(),
          step.after().enhanceLevel(),
          step.after().slotGrowths(),
          step.deltaEnhance(),
          step.deltaGrowthSum(),
          step.stepDeltas(),
          rev);
    }
  }

  private static StepResult handleEnhance(
      Connection conn,
      long characterId,
      Phase9Wire.Request request,
      CrestMeta meta,
      CrestState before,
      String requestKey,
      long nowSec)
      throws SQLException {
    if (before.enhanceLevel() >= meta.maxEnhanceLevel()) {
      throw new RejectionException(
          STATUS_CAP_REACHED,
          "Crest already at max enhance level: " + meta.maxEnhanceLevel());
    }
    EnhanceCost cost = L013CrestCurveTable.enhanceCost(meta.starTier(), before.enhanceLevel());
    List<Phase9Wire.Trace> traces = request.list(0);
    List<ConsumedMaterial> materials =
        L013CrestStore.consumeMaterials(
            conn, characterId, traces, cost.materialCount(), cost.materialGlob());
    long goldAfter = L013CrestStore.deductGold(conn, characterId, cost.goldCost());
    CrestState after =
        new CrestState(
            before.accountId(),
            before.crestId(),
            before.starTier(),
            cost.toLevel(),
            L013CrestStore.copySlots(before.slotGrowths()));
    L013CrestStore.saveState(conn, characterId, after, nowSec);
    String matSummary = "materials=" + cost.materialCount() + ":" + cost.materialGlob();
    L013CrestStore.recordAudit(
        conn, characterId, OP_ENHANCE_CREST, requestKey, before, after,
        cost.goldCost(), goldAfter, matSummary, materials, 0, 0L, nowSec);
    int deltaEnhance = after.enhanceLevel() - before.enhanceLevel();
    return new StepResult(after, deltaEnhance, 0, EMPTY_DELTAS);
  }

  private static StepResult handleGrowth(
      Connection conn,
      long characterId,
      Phase9Wire.Request request,
      CrestMeta meta,
      CrestState before,
      String requestKey,
      long nowSec)
      throws SQLException {
    int slot = request.i(1);
    int steps = request.i(2);
    if (slot < 0 || slot >= L013CrestCurveTable.SLOT_COUNT || steps <= 0 || steps > L013CrestCurveTable.MAX_GROWTH_BATCH) {
      throw new RejectionException(STATUS_INVALID_REQUEST, "Invalid growth slot or steps");
    }
    int currentSlotVal = before.slotGrowths()[slot];
    if (currentSlotVal + steps > meta.maxSlotGrowth()) {
      throw new RejectionException(
          STATUS_CAP_REACHED,
          "Growth slot " + slot + " exceeds max " + meta.maxSlotGrowth());
    }
    GrowthCost cost = L013CrestCurveTable.growthCost(meta.starTier(), slot, currentSlotVal, steps);
    long essenceAfter = L013CrestStore.deductEssence(conn, characterId, cost.essenceCount());
    long goldAfter = L013CrestStore.deductGold(conn, characterId, cost.goldCost());
    int[] nextSlots = L013CrestStore.copySlots(before.slotGrowths());
    nextSlots[slot] = cost.toGrowth();
    CrestState after =
        new CrestState(
            before.accountId(), before.crestId(), before.starTier(), before.enhanceLevel(), nextSlots);
    L013CrestStore.saveState(conn, characterId, after, nowSec);
    String matSummary = "P9_Essence=" + cost.essenceCount() + ",slot=" + slot;
    L013CrestStore.recordAudit(
        conn, characterId, OP_GROWTH_CREST, requestKey, before, after,
        cost.goldCost(), goldAfter, matSummary, List.of(), cost.essenceCount(), essenceAfter, nowSec);
    int[] stepDeltas = new int[steps];
    Arrays.fill(stepDeltas, 1);
    int deltaGrowthSum = cost.toGrowth() - currentSlotVal;
    return new StepResult(after, 0, deltaGrowthSum, stepDeltas);
  }

  private static StepResult handleReset(
      Connection conn,
      long characterId,
      CrestMeta meta,
      CrestState before,
      String requestKey,
      long nowSec)
      throws SQLException {
    if (before.totalGrowth() <= 0) {
      throw new RejectionException(STATUS_INVALID_REQUEST, "Crest has zero growth to reset");
    }
    long resetGold = meta.resetGoldCost();
    long goldAfter = L013CrestStore.deductGold(conn, characterId, resetGold);
    int[] zeroSlots = new int[L013CrestCurveTable.SLOT_COUNT];
    CrestState after =
        new CrestState(
            before.accountId(), before.crestId(), before.starTier(), before.enhanceLevel(), zeroSlots);
    L013CrestStore.saveState(conn, characterId, after, nowSec);
    L013CrestStore.recordAudit(
        conn, characterId, OP_GROWTH_RESET_CREST, requestKey, before, after,
        resetGold, goldAfter, "reset_growth", List.of(), 0, 0L, nowSec);
    return new StepResult(after, 0, 0, EMPTY_DELTAS);
  }

  private static Packet encodeReply(
      Phase9Wire.Request request,
      int status,
      String crestId,
      int deltaEnhance,
      int deltaGrowthSum,
      int[] stepDeltas) {
    int op = request.shape().opcode();
    String safeCrest = crestId == null ? "" : crestId;
    PacketWriter out = new PacketWriter();
    out.u32(status);
    Phase9Wire.wide(out, safeCrest);
    if (op == OP_ENHANCE_CREST) {
      out.u32(status == STATUS_OK ? deltaEnhance : 0);
    } else if (op == OP_GROWTH_CREST) {
      int[] deltas = (status == STATUS_OK && stepDeltas != null) ? stepDeltas : EMPTY_DELTAS;
      int total = status == STATUS_OK ? deltaGrowthSum : 0;
      out.u32(total);
      out.u32(deltas.length);
      out.fieldTag("DetailGrowthRate").u16(Phase8EconomyCodec.ARRAY_TAG).u32(deltas.length);
      for (int delta : deltas) {
        out.u32(delta);
      }
    }
    return new Packet(request.shape().response(), out.toByteArray());
  }

  private static String extractCrestId(int op, Phase9Wire.Request request) {
    String raw = request.text(op == OP_ENHANCE_CREST ? 1 : 0);
    return raw == null ? "" : raw;
  }

  private static long resolveLockKey(Database db, long characterId) {
    try (Connection conn = db.open()) {
      long accountId = L013CrestStore.resolveAccountId(conn, characterId);
      return accountId > 0 ? accountId : -characterId;
    } catch (SQLException ex) {
      return -characterId;
    }
  }

  private static int classifyIllegalArgument(String message) {
    if (message == null) {
      return STATUS_INVALID_REQUEST;
    }
    if (message.startsWith("Duplicate L013 request replay")) {
      return STATUS_DUPLICATE_REPLAY;
    }
    if (message.contains("Insufficient") || message.contains("Missing or invalid crest material") || message.contains("Material count mismatch")) {
      return STATUS_INSUFFICIENT_RESOURCES;
    }
    if (message.contains("exceeds cap") || message.contains("out of range")) {
      return STATUS_CAP_REACHED;
    }
    return STATUS_INVALID_REQUEST;
  }
}
