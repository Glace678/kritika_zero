// 【模块职责】维护每会话/账号 64 槽 SHA-256 重放窗口、单调序号校验与 0xDCE6 不可逆调试器锁存状态机。
// 【上游入口与下游输出】接收 0xDCE6 与 0x35DF/0xA14C 遥测事件，输出 ReplayVerdict、hard 信号与强断指令。
// 【线程模型与不变量】活跃窗口与已锁存身份分桶受 BoundedLruTtlMap 硬上限与 TTL 保护；锁存置位后回收 64 槽窗口且不可清零。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止添加清零已锁存身份的路径或 O(N) 全表遍历；修改后运行 L001RedTeamDefenseTest 与 L001StateBoundednessTest。

package org.jfzr.expansion.l001;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;

/**
 * Sticky {@code 0xDCE6 BeingDebugged} latch and bounded SHA-256 replay detector. Once a non-zero
 * debug flag latches an identity, its latch record is promoted to an independent bounded TTL table
 * and its heavyweight 64-slot replay window is reclaimed, preventing OOM and O(N^2) lock storms.
 */
public final class DebuggerLatchAndReplayGuard {
  public static final int DEFAULT_FINGERPRINT_CAPACITY = 64;
  public static final int REPLAY_SIGNAL_WEIGHT = 65;
  public static final int LATCHED_HARD_WEIGHT = 100;
  public static final int MAX_IDENTITIES = 16_384;
  public static final int MAX_LATCHED_IDENTITIES = 16_384;
  public static final long DEFAULT_ACTIVE_IDLE_TTL_MS = 30L * 60L * 1000L;
  public static final long DEFAULT_LATCHED_TTL_MS = 24L * 60L * 60L * 1000L;
  private static final HexFormat HEX = HexFormat.of();

  public record ReplayVerdict(
      boolean replayed,
      boolean debuggerLatched,
      long latchedAtMs,
      boolean forceDisconnect,
      String payloadSha256,
      Signal signal) {}

  private static final class IdentityState {
    final ArrayDeque<String> fingerprintOrder = new ArrayDeque<>();
    final HashSet<String> fingerprintSet = new HashSet<>();
    boolean hasSequence;
    long lastAcceptedSequence;
  }

  private record LatchedRecord(
      long latchedAtMs, int latchedFlags, boolean hasSequence, long lastAcceptedSequence) {}

  private final int fingerprintCapacity;
  private final BoundedLruTtlMap<String, IdentityState> activeStates;
  private final BoundedLruTtlMap<String, LatchedRecord> latchedIdentities;

  public DebuggerLatchAndReplayGuard() {
    this(DEFAULT_FINGERPRINT_CAPACITY);
  }

  public DebuggerLatchAndReplayGuard(int fingerprintCapacity) {
    this(
        fingerprintCapacity,
        MAX_IDENTITIES,
        DEFAULT_ACTIVE_IDLE_TTL_MS,
        MAX_LATCHED_IDENTITIES,
        DEFAULT_LATCHED_TTL_MS);
  }

  public DebuggerLatchAndReplayGuard(
      int fingerprintCapacity,
      int maxActiveIdentities,
      long activeIdleTtlMs,
      int maxLatchedIdentities,
      long latchedTtlMs) {
    if (fingerprintCapacity <= 0) {
      throw new IllegalArgumentException("fingerprintCapacity must be positive");
    }
    this.fingerprintCapacity = fingerprintCapacity;
    this.activeStates = new BoundedLruTtlMap<>(maxActiveIdentities, activeIdleTtlMs);
    this.latchedIdentities = new BoundedLruTtlMap<>(maxLatchedIdentities, latchedTtlMs);
  }

  public int fingerprintCapacity() {
    return fingerprintCapacity;
  }

  public int activeIdentityCount() {
    return activeStates.size();
  }

  public int latchedIdentityCount() {
    return latchedIdentities.size();
  }

  public long latchedOverflowEvictionCount() {
    return latchedIdentities.capacityEvictionCount();
  }

  public ReplayVerdict recordDebuggerReport(
      String identityKey, int debugFlags, long sequence, long nowMs) {
    validateIdentity(identityKey);
    LatchedRecord existingLatch = latchedIdentities.getIfFresh(identityKey, nowMs);
    if (existingLatch != null) {
      return latchedVerdict(false, existingLatch, "");
    }
    if (debugFlags != 0) {
      LatchedRecord created = promoteToLatched(identityKey, debugFlags, nowMs);
      return latchedVerdict(false, created, "");
    }
    IdentityState state = activeStates.getOrCreate(identityKey, nowMs, IdentityState::new);
    synchronized (state) {
      if (state.hasSequence && sequence <= state.lastAcceptedSequence) {
        Signal replaySignal = new Signal(Signal.Kind.SEQUENCE, REPLAY_SIGNAL_WEIGHT, 1, 0, false);
        return new ReplayVerdict(true, false, -1L, false, "", replaySignal);
      }
      state.hasSequence = true;
      state.lastAcceptedSequence = sequence;
      return new ReplayVerdict(false, false, -1L, false, "", Signal.OK);
    }
  }

  public ReplayVerdict inspectTelemetry(
      String identityKey, int opcode, long sequence, byte[] payloadBytes, long nowMs) {
    validateIdentity(identityKey);
    String digest = sha256Hex(opcode, payloadBytes);
    LatchedRecord latched = latchedIdentities.getIfFresh(identityKey, nowMs);
    if (latched != null) {
      boolean seqReplay = latched.hasSequence() && sequence <= latched.lastAcceptedSequence();
      return latchedVerdict(seqReplay, latched, digest);
    }
    IdentityState state = activeStates.getOrCreate(identityKey, nowMs, IdentityState::new);
    synchronized (state) {
      boolean seqReplay = state.hasSequence && sequence <= state.lastAcceptedSequence;
      boolean digestReplay = state.fingerprintSet.contains(digest);
      if (seqReplay || digestReplay) {
        Signal replaySignal = new Signal(Signal.Kind.SEQUENCE, REPLAY_SIGNAL_WEIGHT, 1, 0, false);
        return new ReplayVerdict(true, false, -1L, false, digest, replaySignal);
      }
      recordAcceptedPacket(state, sequence, digest);
      return new ReplayVerdict(false, false, -1L, false, digest, Signal.OK);
    }
  }

  public FairPlayEnforcementEngine.Decision assessWithEngine(
      FairPlayEnforcementEngine engine, long ownerId, long nowMs, ReplayVerdict verdict) {
    Objects.requireNonNull(engine, "engine");
    Objects.requireNonNull(verdict, "verdict");
    return engine.assessMonotonic(ownerId, nowMs, verdict.signal());
  }

  public boolean isDebuggerLatched(String identityKey) {
    return latchedIdentities.peek(identityKey) != null;
  }

  public long latchedAtMs(String identityKey) {
    LatchedRecord latched = latchedIdentities.peek(identityKey);
    return latched == null ? -1L : latched.latchedAtMs();
  }

  public int trackedFingerprintCount(String identityKey) {
    IdentityState state = activeStates.peek(identityKey);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.fingerprintSet.size();
    }
  }

  private LatchedRecord promoteToLatched(String identityKey, int debugFlags, long nowMs) {
    boolean hasSeq = false;
    long lastSeq = 0L;
    IdentityState removed = activeStates.remove(identityKey);
    if (removed != null) {
      synchronized (removed) {
        hasSeq = removed.hasSequence;
        lastSeq = removed.lastAcceptedSequence;
      }
    }
    LatchedRecord record = new LatchedRecord(nowMs, debugFlags, hasSeq, lastSeq);
    latchedIdentities.put(identityKey, record, nowMs);
    return record;
  }

  private static ReplayVerdict latchedVerdict(
      boolean replayed, LatchedRecord latched, String digest) {
    Signal hardSignal =
        new Signal(Signal.Kind.SEQUENCE, LATCHED_HARD_WEIGHT, latched.latchedFlags(), 0, true);
    return new ReplayVerdict(replayed, true, latched.latchedAtMs(), true, digest, hardSignal);
  }

  private void recordAcceptedPacket(IdentityState state, long sequence, String digest) {
    state.hasSequence = true;
    state.lastAcceptedSequence = sequence;
    if (state.fingerprintOrder.size() >= fingerprintCapacity) {
      String oldest = state.fingerprintOrder.removeFirst();
      state.fingerprintSet.remove(oldest);
    }
    state.fingerprintOrder.addLast(digest);
    state.fingerprintSet.add(digest);
  }

  private static void validateIdentity(String identityKey) {
    if (identityKey == null || identityKey.isBlank()) {
      throw new IllegalArgumentException("identityKey");
    }
  }

  static String sha256Hex(int opcode, byte[] payloadBytes) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update((byte) (opcode & 0xFF));
      md.update((byte) ((opcode >>> 8) & 0xFF));
      md.update((byte) ((opcode >>> 16) & 0xFF));
      md.update((byte) ((opcode >>> 24) & 0xFF));
      if (payloadBytes != null && payloadBytes.length > 0) {
        md.update(payloadBytes);
      }
      return HEX.formatHex(md.digest());
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }
}
