// 【模块职责】维护每会话/账号 64 槽 SHA-256 重放窗口、单调序号校验与 0xDCE6 不可逆调试器锁存状态机。
// 【上游入口与下游输出】接收 0xDCE6 与 0x35DF/0xA14C 遥测事件，输出 ReplayVerdict、hard 信号与强断指令。
// 【线程模型与不变量】按账号/会话状态对象加锁；debuggerLatched 一旦置位不可逆，锁存态重放立即触发强断。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止添加清零 debuggerLatched 的路径；修改后运行 L001RedTeamDefenseTest。

package org.jfzr.expansion.l001;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;

/**
 * Sticky {@code 0xDCE6 BeingDebugged} latch and bounded SHA-256 replay detector. Once a non-zero
 * debug flag latches an identity, replaying historical valid {@code 0x35DF}/{@code 0xA14C} packets
 * cannot clear the latch or dilute enforcement risk and immediately triggers forced disconnect.
 */
public final class DebuggerLatchAndReplayGuard {
  public static final int DEFAULT_FINGERPRINT_CAPACITY = 64;
  public static final int REPLAY_SIGNAL_WEIGHT = 65;
  public static final int LATCHED_HARD_WEIGHT = 100;
  private static final int MAX_IDENTITIES = 16_384;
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
    boolean debuggerLatched;
    long latchedAtMs = -1L;
    int latchedFlags;
  }

  private final int fingerprintCapacity;
  private final ConcurrentHashMap<String, IdentityState> states = new ConcurrentHashMap<>();

  public DebuggerLatchAndReplayGuard() {
    this(DEFAULT_FINGERPRINT_CAPACITY);
  }

  public DebuggerLatchAndReplayGuard(int fingerprintCapacity) {
    if (fingerprintCapacity <= 0) {
      throw new IllegalArgumentException("fingerprintCapacity must be positive");
    }
    this.fingerprintCapacity = fingerprintCapacity;
  }

  public int fingerprintCapacity() {
    return fingerprintCapacity;
  }

  public ReplayVerdict recordDebuggerReport(
      String identityKey, int debugFlags, long sequence, long nowMs) {
    validateIdentity(identityKey);
    IdentityState state = stateFor(identityKey);
    synchronized (state) {
      if (debugFlags != 0) {
        latchDebugger(state, debugFlags, nowMs);
        Signal hardSignal = new Signal(Signal.Kind.SEQUENCE, LATCHED_HARD_WEIGHT, debugFlags, 0, true);
        return new ReplayVerdict(false, true, state.latchedAtMs, true, "", hardSignal);
      }
      if (state.debuggerLatched) {
        Signal hardSignal =
            new Signal(Signal.Kind.SEQUENCE, LATCHED_HARD_WEIGHT, state.latchedFlags, 0, true);
        return new ReplayVerdict(false, true, state.latchedAtMs, true, "", hardSignal);
      }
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
    IdentityState state = stateFor(identityKey);
    synchronized (state) {
      boolean seqReplay = state.hasSequence && sequence <= state.lastAcceptedSequence;
      boolean digestReplay = state.fingerprintSet.contains(digest);
      boolean replayed = seqReplay || digestReplay;

      if (state.debuggerLatched) {
        Signal hardSignal =
            new Signal(Signal.Kind.SEQUENCE, LATCHED_HARD_WEIGHT, state.latchedFlags, 0, true);
        return new ReplayVerdict(replayed, true, state.latchedAtMs, true, digest, hardSignal);
      }
      if (replayed) {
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
    IdentityState state = states.get(identityKey);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      return state.debuggerLatched;
    }
  }

  public long latchedAtMs(String identityKey) {
    IdentityState state = states.get(identityKey);
    if (state == null) {
      return -1L;
    }
    synchronized (state) {
      return state.latchedAtMs;
    }
  }

  public int trackedFingerprintCount(String identityKey) {
    IdentityState state = states.get(identityKey);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.fingerprintSet.size();
    }
  }

  private void latchDebugger(IdentityState state, int debugFlags, long nowMs) {
    if (!state.debuggerLatched) {
      state.debuggerLatched = true;
      state.latchedAtMs = nowMs;
      state.latchedFlags = debugFlags;
    }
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

  private IdentityState stateFor(String identityKey) {
    IdentityState existing = states.get(identityKey);
    if (existing != null) {
      return existing;
    }
    if (states.size() >= MAX_IDENTITIES) {
      evictOneUnlatched();
    }
    return states.computeIfAbsent(identityKey, unused -> new IdentityState());
  }

  private void evictOneUnlatched() {
    Iterator<String> it = states.keySet().iterator();
    while (it.hasNext()) {
      String candidateKey = it.next();
      IdentityState candidate = states.get(candidateKey);
      if (candidate == null) {
        continue;
      }
      synchronized (candidate) {
        if (!candidate.debuggerLatched) {
          states.remove(candidateKey, candidate);
          return;
        }
      }
    }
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
