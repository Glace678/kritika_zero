// 【模块职责】按 (run_id, floor, change_type) 对 0x73D2 (SyncChaosTower) 去重并填写真实赛季、领主与在线队伍。
// 【上游入口与下游输出】供 StageTowerSession 与 ChaosTower 清场/进层挂载；输出 0x73D2 协议包至 Netty 通道或回调。
// 【线程模型与不变量】内部去重表线程安全且按 runId 可清理；第 20 层 SYNC_CLEAR 对同一 run_id 严格仅发送 1 次。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 NativeStructuredCodec 线缆兼容；变更后运行 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.jfzr.combat.ChaosTower;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Deduplication guard and real-context builder for 0x73D2 (SyncChaosTower) frames.
 */
public final class L025SyncChaosTowerGuard {
  private static final int MAX_TRACKED_KEYS = 4096;

  public record PlayerSnapshot(
      long characterId, int playerSerial, String account, boolean active) {}

  public record SyncKey(String runId, int floor, int changeType) {
    public SyncKey {
      if (runId == null || runId.isBlank()) {
        throw new IllegalArgumentException("runId must not be blank");
      }
      if (floor < 1) {
        throw new IllegalArgumentException("floor must be >= 1");
      }
    }
  }

  public record SyncContext(
      String runId,
      int changeType,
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
      players = players == null ? List.of() : List.copyOf(players);
    }
  }

  public record EmitResult(
      boolean emitted, Packet packet, SyncContext context, String status) {}

  private final ConcurrentHashMap<SyncKey, Long> emittedKeys = new ConcurrentHashMap<>();

  public EmitResult emitIfAllowed(Session clientSession, SyncContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    return emitIfAllowed(ctx, packet -> deliverToSession(clientSession, packet));
  }

  public EmitResult emitIfAllowed(SyncContext ctx, Consumer<Packet> sink) {
    Objects.requireNonNull(ctx, "ctx");
    Objects.requireNonNull(sink, "sink");
    SyncKey key = new SyncKey(ctx.runId(), Math.max(1, ctx.floor()), ctx.changeType());
    trimIfOversized();
    Long previous = emittedKeys.putIfAbsent(key, System.currentTimeMillis());
    if (previous != null) {
      return new EmitResult(false, null, ctx, "DUPLICATE_SUPPRESSED");
    }
    Packet packet = buildPacket(ctx);
    sink.accept(packet);
    return new EmitResult(true, packet, ctx, "EMITTED");
  }

  public boolean hasEmitted(String runId, int floor, int changeType) {
    if (runId == null || runId.isBlank() || floor < 1) {
      return false;
    }
    return emittedKeys.containsKey(new SyncKey(runId, floor, changeType));
  }

  public void clearRun(String runId) {
    if (runId == null || runId.isBlank()) {
      return;
    }
    emittedKeys.keySet().removeIf(key -> runId.equals(key.runId()));
  }

  public static Packet buildPacket(SyncContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("Season", (long) Math.max(1, ctx.season()));
    info.put("BossType", (long) Math.max(0, ctx.bossType()));
    info.put("Difficulty", Integer.toUnsignedLong(Math.max(0, ctx.difficulty())));
    info.put("Floor", (long) Math.max(1, ctx.floor()));
    info.put("PlaySeconds", Math.min((long) Integer.MAX_VALUE, Math.max(0L, ctx.playSeconds())));
    info.put("BossHp", (long) Math.clamp(ctx.bossHp(), 0, Short.MAX_VALUE));
    info.put("Buffs", (long) Math.clamp(ctx.claimedBuffCount(), 0, Short.MAX_VALUE));
    info.put("LastFloorClearTime", Math.max(0L, ctx.lastFloorClearTime()));
    // NativeStructuredCodec marks Apple::ChaosTowerPlayerInfo as unsupported; wire map stays empty
    // while real online party members remain attached to SyncContext.players().
    info.put("Players", List.of());

    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("ChangeType", Integer.toUnsignedLong(Math.max(0, ctx.changeType())));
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

  private void trimIfOversized() {
    if (emittedKeys.size() < MAX_TRACKED_KEYS) {
      return;
    }
    long cutoff = System.currentTimeMillis() - 1_800_000L;
    emittedKeys.entrySet().removeIf(entry -> entry.getValue() < cutoff);
  }

  private static void deliverToSession(Session clientSession, Packet packet) {
    if (clientSession == null
        || clientSession.channel() == null
        || !clientSession.channel().isActive()) {
      return;
    }
    Runnable send = () -> writeSyncFrame(clientSession, packet);
    if (clientSession.channel().eventLoop().inEventLoop()) {
      send.run();
    } else {
      clientSession.channel().eventLoop().execute(send);
    }
  }

  private static void writeSyncFrame(Session clientSession, Packet packet) {
    if (!clientSession.channel().isActive()) {
      return;
    }
    byte[] body = packet.body();
    if (clientSession.gate() != null && clientSession.gate().intercept(packet.opcode(), body)) {
      return;
    }
    byte[] frame = FrameCodec.packetBuffer(21984, packet.opcode(), body);
    if (clientSession.cryptEnabled()) {
      clientSession.enc().encodeInPlace(frame, 4, frame.length - 4);
    }
    clientSession.countTx(frame.length);
    clientSession.countTxFrame();
    clientSession.channel().writeAndFlush(Unpooled.wrappedBuffer(frame));
  }
}
