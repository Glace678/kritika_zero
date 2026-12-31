/* 【模块职责】R2 过图强化胶囊：将 LoadingGate 过图白名单收紧至对齐主线的 7 条最小真子集并封堵 0xD20F/0x0B0C/0x943F 走私面。
 * 【上游入口与下游输出】在 GameHandler.java:L939（原生 blockOrDisconnectLoadingGate/blockDuringLoading 之后）单行接线；与 Session.gate() 协同且不覆盖其超时/溢出断连。
 * 【线程模型与不变量】按 Session 弱引用隔离并加锁同步，绝不跨会话串态；白名单恒为主线 8 条减去 0xD20F 的严格真子集，0xB685 永不放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改白名单或载荷校验后运行 python3 server-source/build.py 与 L056_R2_LoadingGateTightTest。
 */

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L056_R2_LoadingGateTightGuard {
  public static final String ENABLED_PROPERTY = "jfzr.l056.r2.loadingGateTight.enabled";

  public static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  public static final int OP_STAGE_LOAD_REPORT = 0x8D5C;
  public static final int OP_ACTORS_LOADED = 0x9033;
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_LOGOFF = 0x7B9C;

  public static final int OP_SYNC_PROGRESS = 0x0B0C;
  public static final int OP_RETURN_VILLAGE = 0x943F;

  public static final int OP_STAGE_ENTER_MID = 0xD20F;
  public static final int OP_REQUEST_SWITCH_CHANNEL = 0x1299;
  public static final int OP_GATEWAY_SELECTION_D102 = 0xD102;
  public static final int OP_GATEWAY_SELECTION_F707 = 0xF707;
  public static final int OP_SWITCH_CHANNEL = 0xB685;
  public static final int OP_LIST_PLAYERS = 0xE3BC;
  public static final int OP_GATEWAY_COMMAND = 0x97DB;

  public static final int SYNC_PROGRESS_PAYLOAD_BYTES = 4;
  public static final int MAX_SYNC_PROGRESS = 100;
  public static final int RETURN_VILLAGE_PAYLOAD_BYTES = 4;
  public static final int MAX_RETURN_VILLAGE_CODE = 16;

  /** 5 条无条件核心控制帧白名单（完全移除 0xD20F 及旧胶囊残留的 6 条网关/选角协议）。 */
  public static final Set<Integer> CORE_ALLOWLIST =
      Set.of(
          OP_STAGE_LOAD_REQUEST,
          OP_STAGE_LOAD_REPORT,
          OP_ACTORS_LOADED,
          OP_REQUEST_SERVER_TIME,
          OP_LOGOFF);

  /** 2 条条件校验协议白名单（0x0B0C 单调进度 + 0x943F 单次合法载荷原子回城）。 */
  public static final Set<Integer> CONDITIONAL_ALLOWLIST =
      Set.of(OP_SYNC_PROGRESS, OP_RETURN_VILLAGE);

  /** 7 条 R2 最小过图白名单（主线 OpcodeCatalog 8 条集合减去 0xD20F 的严格真子集）。 */
  public static final Set<Integer> TIGHT_ALLOWLIST =
      Set.of(
          OP_STAGE_LOAD_REQUEST,
          OP_STAGE_LOAD_REPORT,
          OP_ACTORS_LOADED,
          OP_REQUEST_SERVER_TIME,
          OP_LOGOFF,
          OP_SYNC_PROGRESS,
          OP_RETURN_VILLAGE);

  /** 显式剔除的高危重入与旧胶囊残留网关/选角协议（严禁出现在过图白名单中）。 */
  public static final Set<Integer> EXCLUDED_LEGACY_OPCODES =
      Set.of(
          OP_STAGE_ENTER_MID,
          OP_REQUEST_SWITCH_CHANNEL,
          OP_GATEWAY_SELECTION_D102,
          OP_GATEWAY_SELECTION_F707,
          OP_SWITCH_CHANNEL,
          OP_LIST_PLAYERS,
          OP_GATEWAY_COMMAND);

  private static final L056_R2_LoadingGateTightGuard SHARED =
      new L056_R2_LoadingGateTightGuard();

  public enum Decision {
    ALLOW,
    BLOCK,
    DEFER_NATIVE_TIMEOUT,
    DEFER_NATIVE_OVERFLOW
  }

  public record Verdict(Decision decision, String reasonCode, boolean nativeGateViolation) {
    public boolean allowed() {
      return decision == Decision.ALLOW;
    }
  }

  private static final class WindowState {
    int lastProgress = -1;
    boolean returnVillageConsumed;
  }

  private final Map<Session, WindowState> windows =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final AtomicLong blockedHits = new AtomicLong();

  public L056_R2_LoadingGateTightGuard() {}

  public static L056_R2_LoadingGateTightGuard shared() {
    return SHARED;
  }

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  public static boolean isInTightAllowlist(int opcode) {
    return TIGHT_ALLOWLIST.contains(opcode);
  }

  public long blockedHits() {
    return blockedHits.get();
  }

  public void clearSession(Session session) {
    if (session != null) {
      windows.remove(session);
    }
  }

  /** 供 GameHandler.java:L939 单行接线调用：返回 true 表示必须拦截当前包。 */
  public boolean shouldBlock(Session session, Packet packet) {
    return !evaluate(session, packet).allowed();
  }

  public Verdict evaluate(Session session, Packet packet) {
    if (session == null || !isEnabled()) {
      return allow("GUARD_BYPASSED");
    }
    if (packet == null) {
      blockedHits.incrementAndGet();
      return block("NULL_PACKET");
    }
    return evaluate(session, packet.opcode(), packet.body());
  }

  /** 与主线 Session.gate() 协同执行过图期最小白名单与载荷边界判决。 */
  public Verdict evaluate(Session session, int opcode, byte[] body) {
    if (session == null || !isEnabled()) {
      return allow("GUARD_BYPASSED");
    }
    LoadingGate gate = session.gate();
    if (gate == null) {
      return allow("GATE_ABSENT");
    }
    if (gate.overflowed()) {
      blockedHits.incrementAndGet();
      return new Verdict(Decision.DEFER_NATIVE_OVERFLOW, "NATIVE_GATE_OVERFLOWED", true);
    }
    if (gate.expired()) {
      blockedHits.incrementAndGet();
      return new Verdict(Decision.DEFER_NATIVE_TIMEOUT, "NATIVE_GATE_EXPIRED", true);
    }
    if (!gate.isOpen()) {
      windows.remove(session);
      return allow("GATE_CLOSED");
    }
    WindowState state = stateFor(session);
    synchronized (state) {
      return evaluateOpenGateLocked(session, state, opcode, body);
    }
  }

  private Verdict evaluateOpenGateLocked(
      Session session, WindowState state, int opcode, byte[] body) {
    if (opcode == OP_STAGE_ENTER_MID) {
      blockedHits.incrementAndGet();
      return block("STAGE_ENTER_MID_BLOCKED");
    }
    if (CORE_ALLOWLIST.contains(opcode)) {
      return allow("CORE_LOADING_ALLOWED");
    }
    if (opcode == OP_SYNC_PROGRESS) {
      return evaluateSyncProgressLocked(state, body);
    }
    if (opcode == OP_RETURN_VILLAGE) {
      return evaluateReturnVillageLocked(session, state, body);
    }
    blockedHits.incrementAndGet();
    return block("NON_WHITELIST_OPCODE_BLOCKED");
  }

  private Verdict evaluateSyncProgressLocked(WindowState state, byte[] body) {
    if (body == null || body.length != SYNC_PROGRESS_PAYLOAD_BYTES) {
      blockedHits.incrementAndGet();
      return block("SYNC_PROGRESS_INVALID_LENGTH");
    }
    int progress = readInt32Le(body);
    if (progress < 0 || progress > MAX_SYNC_PROGRESS) {
      blockedHits.incrementAndGet();
      return block("SYNC_PROGRESS_OUT_OF_RANGE");
    }
    if (progress < state.lastProgress) {
      blockedHits.incrementAndGet();
      return block("SYNC_PROGRESS_REGRESSED");
    }
    state.lastProgress = progress;
    return allow("SYNC_PROGRESS_ALLOWED");
  }

  private Verdict evaluateReturnVillageLocked(Session session, WindowState state, byte[] body) {
    String payloadError = validateReturnVillagePayload(body);
    if (payloadError != null) {
      blockedHits.incrementAndGet();
      return block(payloadError);
    }
    if (state.returnVillageConsumed) {
      blockedHits.incrementAndGet();
      return block("RETURN_VILLAGE_REPLAY_BLOCKED");
    }
    if (!isInValidDungeonContext(session)) {
      blockedHits.incrementAndGet();
      return block("RETURN_VILLAGE_OUTSIDE_DUNGEON");
    }
    closeDungeonContextAtomically(session);
    LoadingGate gate = session.gate();
    if (gate != null && !gate.isOpen() && !gate.expired() && !gate.overflowed()) {
      gate.open("L056-R2 ReturnVillage atomic fallback");
    }
    state.returnVillageConsumed = true;
    state.lastProgress = -1;
    return allow("RETURN_VILLAGE_ATOMIC_FALLBACK");
  }

  private static String validateReturnVillagePayload(byte[] body) {
    if (body == null || body.length == 0) {
      return "RETURN_VILLAGE_EMPTY_PAYLOAD";
    }
    if (body.length != RETURN_VILLAGE_PAYLOAD_BYTES) {
      return "RETURN_VILLAGE_MALFORMED_LENGTH";
    }
    int code = readInt32Le(body);
    if (code < 0 || code > MAX_RETURN_VILLAGE_CODE) {
      return "RETURN_VILLAGE_MALFORMED_PAYLOAD";
    }
    return null;
  }

  private static boolean isInValidDungeonContext(Session session) {
    if (session.villageEntry()) {
      return false;
    }
    String stage = session.currentStage();
    String runId = session.dungeonRunId();
    boolean hasStage = stage != null && !stage.isBlank();
    boolean hasRunId = runId != null && !runId.isBlank();
    return hasStage || hasRunId;
  }

  private static void closeDungeonContextAtomically(Session session) {
    session.leaveStageRoom();
    session.dungeonRunId(null);
    session.dungeonRunStartedAtMillis(0L);
    session.combatPlayerHp(-1.0);
    session.combatHits(0);
    session.clearWaveAckCounts();
    session.pendingSectorTail(null);
    session.pendingSectorName(null);
    session.pendingLoadEndBody(null);
    session.pendingReopenGate(null);
    session.changeSectorLoadEndSent(false);
    session.combatBossSector(false);
    session.sectorResetStage(null);
    session.clearedSectors().clear();
    session.villageEntry(true);
  }

  private static int readInt32Le(byte[] body) {
    return (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
  }

  private WindowState stateFor(Session session) {
    synchronized (windows) {
      return windows.computeIfAbsent(session, unused -> new WindowState());
    }
  }

  private static Verdict allow(String reasonCode) {
    return new Verdict(Decision.ALLOW, reasonCode, false);
  }

  private static Verdict block(String reasonCode) {
    return new Verdict(Decision.BLOCK, reasonCode, false);
  }
}
