/* 【模块职责】封装全周期 LoadingGate 强化防线胶囊，统一管控进图/切区/爬塔/回城过图门禁与超时 fail-closed 决策。
 * 【上游入口与下游输出】由路由层（StageLifecycleRouter/StageSectorRouter/TownServiceRouter）开闸，GameHandler 入口前置判决；不修改存量类。
 * 【线程模型与不变量】按 Session 弱引用隔离并加锁同步，绝不跨会话串态；超时 >20s 恒为 fail-closed，绝不静默放行任何业务包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改白名单或状态机后运行 L056_LoadingGateLifecycleTest 与 python3 server-source/build.py。
 */

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L056_LoadingGateHardeningGuard {
  public static final String ENABLED_PROPERTY = "jfzr.l056.loadingGateHardening.enabled";
  public static final String TIMEOUT_PROPERTY = "jfzr.l056.loadingGateTimeoutMs";
  public static final long DEFAULT_TIMEOUT_MS = 20_000L;
  public static final String TIMEOUT_ACTION_CODE = "TIMEOUT_DISCONNECT_OR_RESYNC";

  public static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  public static final int OP_STAGE_LOAD_REPORT = 0x8D5C;
  public static final int OP_ACTORS_LOADED = 0x9033;
  public static final int OP_SYNC_PROGRESS = 0x0B0C;
  public static final int OP_STAGE_ENTER_MID = 0xD20F;
  public static final int OP_RETURN_VILLAGE = 0x943F;
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_REQUEST_SWITCH_CHANNEL = 0x1299;
  public static final int OP_GATEWAY_SELECTION_D102 = 0xD102;
  public static final int OP_GATEWAY_SELECTION_F707 = 0xF707;
  public static final int OP_SWITCH_CHANNEL = 0xB685;
  public static final int OP_LIST_PLAYERS = 0xE3BC;
  public static final int OP_GATEWAY_COMMAND = 0x97DB;
  public static final int OP_LOGOFF = 0x7B9C;

  private static final int MAX_SYNC_PROGRESS = 100;

  /** 原版登录/切线/心跳/加载完成最小必要无条件控制帧白名单（已剔除 0xD20F，0x943F 与 0x0B0C 走显式条件校验）。 */
  public static final Set<Integer> CORE_LOADING_ALLOWLIST =
      Set.of(
          OP_STAGE_LOAD_REQUEST,
          OP_STAGE_LOAD_REPORT,
          OP_ACTORS_LOADED,
          OP_REQUEST_SERVER_TIME,
          OP_REQUEST_SWITCH_CHANNEL,
          OP_GATEWAY_SELECTION_D102,
          OP_GATEWAY_SELECTION_F707,
          OP_SWITCH_CHANNEL,
          OP_LIST_PLAYERS,
          OP_GATEWAY_COMMAND,
          OP_LOGOFF);

  public static final Set<Integer> COMPLETION_OPCODES =
      Set.of(OP_STAGE_LOAD_REQUEST, OP_ACTORS_LOADED);

  private static final L056_LoadingGateHardeningGuard SHARED =
      new L056_LoadingGateHardeningGuard(
          System::currentTimeMillis,
          Long.getLong(TIMEOUT_PROPERTY, DEFAULT_TIMEOUT_MS));

  public enum TransitionKind {
    INITIAL_STAGE_ENTER,
    SECTOR_CHANGE,
    TOWER_FLOOR,
    RETURN_VILLAGE
  }

  public enum Decision {
    ALLOW,
    ALLOW_AND_CLOSE,
    BLOCK_LOADING_GATE,
    EXPIRED_FORCE_RESYNC
  }

  public record Verdict(
      Decision decision,
      TransitionKind transitionKind,
      String reasonCode,
      boolean shouldCloseGate,
      boolean shouldForceDisconnectOrResync) {
    public boolean allowed() {
      return decision == Decision.ALLOW || decision == Decision.ALLOW_AND_CLOSE;
    }
  }

  private static final class WindowState {
    boolean open;
    boolean expired;
    long openedAtMillis;
    TransitionKind transitionKind;
    String reason = "";
    int lastProgress = -1;
    boolean returnVillageConsumed;
  }

  private final LongSupplier clockMillis;
  private final long timeoutMs;
  private final Map<Session, WindowState> windows =
      Collections.synchronizedMap(new WeakHashMap<>());

  public L056_LoadingGateHardeningGuard() {
    this(System::currentTimeMillis, Long.getLong(TIMEOUT_PROPERTY, DEFAULT_TIMEOUT_MS));
  }

  public L056_LoadingGateHardeningGuard(LongSupplier clockMillis, long timeoutMs) {
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    if (timeoutMs <= 0L) {
      throw new IllegalArgumentException("timeoutMs must be positive: " + timeoutMs);
    }
    this.timeoutMs = timeoutMs;
  }

  public static L056_LoadingGateHardeningGuard shared() {
    return SHARED;
  }

  public static boolean isHardeningEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  public long timeoutMs() {
    return timeoutMs;
  }

  /** 为指定过图周期开启强化门禁窗口，重置单调进度与一次性回城回退标记。 */
  public void openWindow(Session session, TransitionKind kind, String reason) {
    Objects.requireNonNull(kind, "transitionKind");
    if (session == null || !isHardeningEnabled()) {
      return;
    }
    WindowState state = stateFor(session);
    synchronized (state) {
      state.open = true;
      state.expired = false;
      state.openedAtMillis = clockMillis.getAsLong();
      state.transitionKind = kind;
      state.reason = reason == null ? kind.name() : reason;
      state.lastProgress = -1;
      state.returnVillageConsumed = false;
    }
  }

  /** 显式关闭门禁窗口（例如加载完成或重同步复位）。 */
  public void closeWindow(Session session, String reason) {
    if (session == null) {
      return;
    }
    WindowState state = findState(session);
    if (state == null) {
      return;
    }
    synchronized (state) {
      resetState(state);
    }
  }

  /** 清理会话门禁状态，用于断线、换角或强制重同步后释放上下文。 */
  public void clearSession(Session session) {
    if (session != null) {
      windows.remove(session);
    }
  }

  public boolean isWindowActive(Session session) {
    if (session == null || !isHardeningEnabled()) {
      return false;
    }
    WindowState state = findState(session);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      return state.open || state.expired;
    }
  }

  public boolean isWindowExpired(Session session) {
    if (session == null || !isHardeningEnabled()) {
      return false;
    }
    WindowState state = findState(session);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      refreshExpiryLocked(state);
      return state.expired;
    }
  }

  /**
   * 供 GameHandler.handlePacket() L512（Preparation.UNREGISTERED 分支）之前调用：
   * 只要会话处于过图窗口或已超时待重同步，即先于未注册 Opcode 审计直接拦截，阻止绕过门禁。
   */
  public boolean shouldBlockBeforeUnregisteredAudit(Session session) {
    if (session == null || !isHardeningEnabled()) {
      return false;
    }
    WindowState state = findState(session);
    if (state != null) {
      synchronized (state) {
        refreshExpiryLocked(state);
        if (state.open || state.expired) {
          return true;
        }
      }
    }
    return session.gate() != null && session.gate().isOpen();
  }

  public Verdict evaluate(Session session, Packet packet) {
    if (packet == null) {
      return new Verdict(Decision.BLOCK_LOADING_GATE, null, "NULL_PACKET", false, false);
    }
    return evaluate(session, packet.opcode(), packet.body());
  }

  /** 对过图窗口期内任意入站协议执行统一门禁判决。 */
  public Verdict evaluate(Session session, int opcode, byte[] body) {
    if (session == null || !isHardeningEnabled()) {
      return allow(null, "GUARD_BYPASSED");
    }
    WindowState state = findState(session);
    if (state == null) {
      return allow(null, "GATE_CLOSED");
    }
    synchronized (state) {
      if (!state.open && !state.expired) {
        return allow(null, "GATE_CLOSED");
      }
      refreshExpiryLocked(state);
      if (state.expired) {
        return new Verdict(
            Decision.EXPIRED_FORCE_RESYNC,
            state.transitionKind,
            TIMEOUT_ACTION_CODE,
            false,
            true);
      }
      return evaluateActiveWindowLocked(session, state, opcode, body);
    }
  }

  private Verdict evaluateActiveWindowLocked(
      Session session, WindowState state, int opcode, byte[] body) {
    TransitionKind kind = state.transitionKind;
    if (opcode == OP_STAGE_ENTER_MID) {
      return block(kind, "STAGE_ENTER_MID_SMUGGLE_BLOCKED");
    }
    if (COMPLETION_OPCODES.contains(opcode)) {
      resetState(state);
      return new Verdict(Decision.ALLOW_AND_CLOSE, kind, "LOADING_COMPLETION_UNLOCK", true, false);
    }
    if (CORE_LOADING_ALLOWLIST.contains(opcode)) {
      return allow(kind, "CORE_LOADING_CONTROL_FRAME");
    }
    if (opcode == OP_SYNC_PROGRESS) {
      return evaluateSyncProgressLocked(state, body);
    }
    if (opcode == OP_RETURN_VILLAGE) {
      return evaluateReturnVillageLocked(session, state);
    }
    return block(kind, "NON_WHITELIST_OPCODE_BLOCKED");
  }

  private Verdict evaluateSyncProgressLocked(WindowState state, byte[] body) {
    long progress = parseSyncProgress(body);
    if (progress < 0L || progress > MAX_SYNC_PROGRESS) {
      return block(state.transitionKind, "SYNC_PROGRESS_OUT_OF_RANGE");
    }
    if (progress <= state.lastProgress) {
      return block(state.transitionKind, "SYNC_PROGRESS_NON_MONOTONIC");
    }
    state.lastProgress = (int) progress;
    return allow(state.transitionKind, "SYNC_PROGRESS_MONOTONIC");
  }

  private Verdict evaluateReturnVillageLocked(Session session, WindowState state) {
    if (state.returnVillageConsumed || state.transitionKind == TransitionKind.RETURN_VILLAGE) {
      return block(state.transitionKind, "RETURN_VILLAGE_REPLAY_BLOCKED");
    }
    if (!isInValidDungeonContext(session)) {
      return block(state.transitionKind, "RETURN_VILLAGE_OUTSIDE_DUNGEON");
    }
    closeDungeonContextAtomically(session);
    state.returnVillageConsumed = true;
    state.transitionKind = TransitionKind.RETURN_VILLAGE;
    state.lastProgress = -1;
    return allow(TransitionKind.RETURN_VILLAGE, "RETURN_VILLAGE_ATOMIC_FALLBACK");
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

  private static long parseSyncProgress(byte[] body) {
    if (body == null || body.length < 4) {
      return -1L;
    }
    int raw =
        (body[0] & 0xFF)
            | ((body[1] & 0xFF) << 8)
            | ((body[2] & 0xFF) << 16)
            | ((body[3] & 0xFF) << 24);
    return Integer.toUnsignedLong(raw);
  }

  private void refreshExpiryLocked(WindowState state) {
    if (!state.open || state.expired) {
      return;
    }
    long elapsed = clockMillis.getAsLong() - state.openedAtMillis;
    if (elapsed > timeoutMs) {
      state.expired = true;
    }
  }

  private WindowState stateFor(Session session) {
    synchronized (windows) {
      return windows.computeIfAbsent(session, unused -> new WindowState());
    }
  }

  private WindowState findState(Session session) {
    synchronized (windows) {
      return windows.get(session);
    }
  }

  private static void resetState(WindowState state) {
    state.open = false;
    state.expired = false;
    state.openedAtMillis = 0L;
    state.transitionKind = null;
    state.reason = "";
    state.lastProgress = -1;
    state.returnVillageConsumed = false;
  }

  private static Verdict allow(TransitionKind kind, String reasonCode) {
    return new Verdict(Decision.ALLOW, kind, reasonCode, false, false);
  }

  private static Verdict block(TransitionKind kind, String reasonCode) {
    return new Verdict(Decision.BLOCK_LOADING_GATE, kind, reasonCode, false, false);
  }
}
