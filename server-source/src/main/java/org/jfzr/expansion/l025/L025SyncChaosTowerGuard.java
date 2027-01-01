// 【模块职责】按局状态机与强类型枚举守卫 0x73D2 (SyncChaosTower) 同步帧，确保先检通道、发包后落锁与有界 LRU 回收。
// 【上游入口与下游输出】供 StageTowerSession 与 ChaosTower 进层/祝福/清场挂载；输出 0x73D2 协议包至 Netty 通道或回调。
// 【线程模型与不变量】全局 LRU 锁仅保护 runId 索引且绝不包裹 I/O；单局 RunSyncState 串行化楼层单调与 ENTER->CLEAR 顺序。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 NativeStructuredCodec 线缆兼容；变更后运行 L025SyncChaosTowerGuardTest 与 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jfzr.combat.ChaosTower;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Deduplication guard, per-run state machine, and real-context builder for 0x73D2
 * (SyncChaosTower) frames.
 */
public final class L025SyncChaosTowerGuard {
  public static final int DEFAULT_MAX_TRACKED_RUNS = 1024;

  public enum ChangeType {
    SYNC_ENTER(ChaosTower.SYNC_ENTER),
    SYNC_BUFF(ChaosTower.SYNC_BUFF),
    SYNC_CLEAR(ChaosTower.SYNC_CLEAR);

    private final int code;

    ChangeType(int code) {
      this.code = code;
    }

    public int code() {
      return code;
    }

    public static ChangeType fromCode(int code) {
      return switch (code) {
        case ChaosTower.SYNC_ENTER -> SYNC_ENTER;
        case ChaosTower.SYNC_BUFF -> SYNC_BUFF;
        case ChaosTower.SYNC_CLEAR -> SYNC_CLEAR;
        default -> throw new IllegalArgumentException(
            "Unsupported ChaosTower changeType: " + code);
      };
    }
  }

  public enum DeliveryOutcome {
    SENT,
    INACTIVE_CHANNEL,
    GATE_INTERCEPTED,
    FAILED
  }

  private enum FloorStage {
    ENTERED,
    CLEARED
  }

  public record PlayerSnapshot(
      long characterId, int playerSerial, String account, boolean active) {}

  public record SyncKey(String runId, int floor, ChangeType changeType) {
    public SyncKey {
      if (runId == null || runId.isBlank()) {
        throw new IllegalArgumentException("runId must not be blank");
      }
      if (floor < 1) {
        throw new IllegalArgumentException("floor must be >= 1");
      }
      Objects.requireNonNull(changeType, "changeType");
    }

    public SyncKey(String runId, int floor, int changeType) {
      this(runId, floor, ChangeType.fromCode(changeType));
    }
  }

  public record SyncContext(
      String runId,
      ChangeType changeType,
      int season,
      int bossType,
      int difficulty,
      int floor,
      long playSeconds,
      int bossHp,
      int claimedBuffCount,
      long lastFloorClearTime,
      List<PlayerSnapshot> players) {
    public SyncContext {
      if (runId == null || runId.isBlank()) {
        throw new IllegalArgumentException("runId must not be blank");
      }
      Objects.requireNonNull(changeType, "changeType");
      if (floor < 1) {
        throw new IllegalArgumentException("floor must be >= 1");
      }
      players = players == null ? List.of() : List.copyOf(players);
    }

    public SyncContext(
        String runId, int changeType, int season, int bossType, int difficulty, int floor,
        long playSeconds, int bossHp, int claimedBuffCount, long lastFloorClearTime,
        List<PlayerSnapshot> players) {
      this(runId, ChangeType.fromCode(changeType), season, bossType, difficulty, floor,
          playSeconds, bossHp, claimedBuffCount, lastFloorClearTime, players);
    }
  }

  public record EmitResult(
      boolean emitted, Packet packet, SyncContext context, String status) {}

  private static final class RunSyncState {
    private int highestFloor;
    private final Map<Integer, FloorStage> floorStages = new HashMap<>();
    private final Set<SyncKey> emitted = new HashSet<>();
    private final Set<SyncKey> inFlight = new HashSet<>();

    synchronized String tryClaim(SyncKey key) {
      if (key.floor() < highestFloor) {
        return "OUT_OF_ORDER_REJECTED";
      }
      if (emitted.contains(key) || inFlight.contains(key)) {
        return "DUPLICATE_SUPPRESSED";
      }
      String stageRejection = validateStageTransition(key.floor(), key.changeType());
      if (stageRejection != null) {
        return stageRejection;
      }
      inFlight.add(key);
      return null;
    }

    private String validateStageTransition(int floor, ChangeType changeType) {
      FloorStage stage = floorStages.get(floor);
      return switch (changeType) {
        case SYNC_ENTER -> stage != null ? "DUPLICATE_SUPPRESSED" : null;
        case SYNC_BUFF -> stage == null ? "OUT_OF_ORDER_REJECTED" : null;
        case SYNC_CLEAR -> {
          if (stage == null) {
            yield "OUT_OF_ORDER_REJECTED";
          }
          yield stage == FloorStage.CLEARED ? "DUPLICATE_SUPPRESSED" : null;
        }
      };
    }

    synchronized void commit(SyncKey key) {
      inFlight.remove(key);
      emitted.add(key);
      if (key.floor() > highestFloor) {
        highestFloor = key.floor();
      }
      if (key.changeType() == ChangeType.SYNC_ENTER) {
        floorStages.putIfAbsent(key.floor(), FloorStage.ENTERED);
      } else if (key.changeType() == ChangeType.SYNC_CLEAR) {
        floorStages.put(key.floor(), FloorStage.CLEARED);
      }
    }

    synchronized void rollback(SyncKey key) {
      inFlight.remove(key);
    }

    synchronized boolean hasEmitted(SyncKey key) {
      return emitted.contains(key);
    }
  }

  private final int maxTrackedRuns;
  private final Object lruLock = new Object();
  private final LinkedHashMap<String, RunSyncState> runStates;

  public L025SyncChaosTowerGuard() {
    this(DEFAULT_MAX_TRACKED_RUNS);
  }

  public L025SyncChaosTowerGuard(int maxTrackedRuns) {
    if (maxTrackedRuns < 1) {
      throw new IllegalArgumentException("maxTrackedRuns must be >= 1");
    }
    this.maxTrackedRuns = maxTrackedRuns;
    this.runStates =
        new LinkedHashMap<>(64, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, RunSyncState> eldest) {
            return size() > L025SyncChaosTowerGuard.this.maxTrackedRuns;
          }
        };
  }

  public EmitResult emitIfAllowed(Session clientSession, SyncContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    if (!isChannelActive(clientSession)) {
      return new EmitResult(false, null, ctx, "CHANNEL_INACTIVE");
    }
    SyncKey key = new SyncKey(ctx.runId(), ctx.floor(), ctx.changeType());
    RunSyncState runState = getOrCreateRunState(ctx.runId());
    String rejection = runState.tryClaim(key);
    if (rejection != null) {
      return new EmitResult(false, null, ctx, rejection);
    }
    Packet packet = buildPacketOrRollback(ctx, runState, key);
    return deliverToSession(clientSession, ctx, packet, runState, key);
  }

  public EmitResult emitIfAllowed(SyncContext ctx, Consumer<Packet> sink) {
    Objects.requireNonNull(sink, "sink");
    return emitIfDelivered(
        ctx,
        packet -> {
          sink.accept(packet);
          return true;
        });
  }

  public EmitResult emitIfDelivered(SyncContext ctx, Predicate<Packet> sink) {
    Objects.requireNonNull(ctx, "ctx");
    Objects.requireNonNull(sink, "sink");
    SyncKey key = new SyncKey(ctx.runId(), ctx.floor(), ctx.changeType());
    RunSyncState runState = getOrCreateRunState(ctx.runId());
    String rejection = runState.tryClaim(key);
    if (rejection != null) {
      return new EmitResult(false, null, ctx, rejection);
    }
    boolean delivered = false;
    try {
      Packet packet = buildPacket(ctx);
      delivered = sink.test(packet);
      if (!delivered) {
        return new EmitResult(false, null, ctx, "DELIVERY_FAILED");
      }
      runState.commit(key);
      return new EmitResult(true, packet, ctx, "EMITTED");
    } finally {
      if (!delivered) {
        runState.rollback(key);
      }
    }
  }

  public boolean hasEmitted(String runId, int floor, int changeType) {
    ChangeType resolved = ChangeType.fromCode(changeType);
    return hasEmitted(runId, floor, resolved);
  }

  public boolean hasEmitted(String runId, int floor, ChangeType changeType) {
    Objects.requireNonNull(changeType, "changeType");
    if (runId == null || runId.isBlank() || floor < 1) {
      return false;
    }
    RunSyncState runState = findRunState(runId);
    if (runState == null) {
      return false;
    }
    return runState.hasEmitted(new SyncKey(runId, floor, changeType));
  }

  public void clearRun(String runId) {
    if (runId == null || runId.isBlank()) {
      return;
    }
    synchronized (lruLock) {
      runStates.remove(runId);
    }
  }

  public int trackedRunCount() {
    synchronized (lruLock) {
      return runStates.size();
    }
  }

  public static Packet buildPacket(SyncContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("Season", (long) Math.max(1, ctx.season()));
    info.put("BossType", (long) Math.max(0, ctx.bossType()));
    info.put("Difficulty", Integer.toUnsignedLong(Math.max(0, ctx.difficulty())));
    info.put("Floor", (long) ctx.floor());
    info.put("PlaySeconds", Math.min((long) Integer.MAX_VALUE, Math.max(0L, ctx.playSeconds())));
    info.put("BossHp", (long) Math.clamp(ctx.bossHp(), 0, Short.MAX_VALUE));
    info.put("Buffs", (long) Math.clamp(ctx.claimedBuffCount(), 0, Short.MAX_VALUE));
    info.put("LastFloorClearTime", Math.max(0L, ctx.lastFloorClearTime()));
    // NativeStructuredCodec marks Apple::ChaosTowerPlayerInfo as unsupported; wire map stays empty
    // while real online party members remain attached to SyncContext.players().
    info.put("Players", List.of());

    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("ChangeType", Integer.toUnsignedLong(ctx.changeType().code()));
    payload.put("Info", info);
    byte[] encoded = NativeStructuredCodec.encode(ChaosTower.OP_SYNC_CHAOS_TOWER, payload);
    return new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, encoded);
  }

  public static List<PlayerSnapshot> collectOnlinePlayers(Collection<Session> partySessions) {
    if (partySessions == null || partySessions.isEmpty()) {
      return List.of();
    }
    List<PlayerSnapshot> online = new ArrayList<>();
    for (Session member : partySessions) {
      if (member == null || member.characterId() <= 0) {
        continue;
      }
      boolean active = member.channel() != null && member.channel().isActive();
      if (active) {
        online.add(
            new PlayerSnapshot(
                member.characterId(), member.playerSerial(), member.account(), true));
      }
    }
    return List.copyOf(online);
  }

  private RunSyncState getOrCreateRunState(String runId) {
    synchronized (lruLock) {
      RunSyncState state = runStates.get(runId);
      if (state == null) {
        state = new RunSyncState();
        runStates.put(runId, state);
      }
      return state;
    }
  }

  private RunSyncState findRunState(String runId) {
    synchronized (lruLock) {
      return runStates.get(runId);
    }
  }

  private static boolean isChannelActive(Session clientSession) {
    return clientSession != null
        && clientSession.channel() != null
        && clientSession.channel().isActive();
  }

  private static Packet buildPacketOrRollback(
      SyncContext ctx, RunSyncState runState, SyncKey key) {
    try {
      return buildPacket(ctx);
    } catch (RuntimeException | Error ex) {
      runState.rollback(key);
      throw ex;
    }
  }

  private static EmitResult deliverToSession(
      Session clientSession, SyncContext ctx, Packet packet, RunSyncState runState, SyncKey key) {
    Channel channel = clientSession.channel();
    if (channel.eventLoop().inEventLoop()) {
      DeliveryOutcome outcome = writeSyncFrame(clientSession, packet, runState, key);
      return outcomeToEmitResult(outcome, packet, ctx);
    }
    try {
      channel.eventLoop().execute(() -> writeSyncFrame(clientSession, packet, runState, key));
      return new EmitResult(true, packet, ctx, "EMITTED");
    } catch (RuntimeException ex) {
      runState.rollback(key);
      return new EmitResult(false, null, ctx, "DELIVERY_FAILED");
    }
  }

  private static DeliveryOutcome writeSyncFrame(
      Session clientSession, Packet packet, RunSyncState runState, SyncKey key) {
    if (!isChannelActive(clientSession)) {
      runState.rollback(key);
      return DeliveryOutcome.INACTIVE_CHANNEL;
    }
    byte[] body = packet.body();
    if (clientSession.gate() != null && clientSession.gate().intercept(packet.opcode(), body)) {
      runState.rollback(key);
      return DeliveryOutcome.GATE_INTERCEPTED;
    }
    try {
      ChannelFuture future = flushEncodedFrame(clientSession, packet.opcode(), body);
      return finalizeChannelWrite(future, runState, key);
    } catch (RuntimeException ex) {
      runState.rollback(key);
      return DeliveryOutcome.FAILED;
    }
  }

  private static ChannelFuture flushEncodedFrame(
      Session clientSession, int opcode, byte[] body) {
    byte[] frame = FrameCodec.packetBuffer(21984, opcode, body);
    if (clientSession.cryptEnabled()) {
      clientSession.enc().encodeInPlace(frame, 4, frame.length - 4);
    }
    clientSession.countTx(frame.length);
    clientSession.countTxFrame();
    return clientSession.channel().writeAndFlush(Unpooled.wrappedBuffer(frame));
  }

  private static DeliveryOutcome finalizeChannelWrite(
      ChannelFuture future, RunSyncState runState, SyncKey key) {
    if (future.isDone()) {
      if (future.isSuccess()) {
        runState.commit(key);
        return DeliveryOutcome.SENT;
      }
      runState.rollback(key);
      return DeliveryOutcome.FAILED;
    }
    future.addListener(
        (ChannelFutureListener)
            completed -> {
              if (completed.isSuccess()) {
                runState.commit(key);
              } else {
                runState.rollback(key);
              }
            });
    return DeliveryOutcome.SENT;
  }

  private static EmitResult outcomeToEmitResult(
      DeliveryOutcome outcome, Packet packet, SyncContext ctx) {
    return switch (outcome) {
      case SENT -> new EmitResult(true, packet, ctx, "EMITTED");
      case INACTIVE_CHANNEL -> new EmitResult(false, null, ctx, "CHANNEL_INACTIVE");
      case GATE_INTERCEPTED -> new EmitResult(false, null, ctx, "GATE_INTERCEPTED");
      case FAILED -> new EmitResult(false, null, ctx, "DELIVERY_FAILED");
    };
  }
}
