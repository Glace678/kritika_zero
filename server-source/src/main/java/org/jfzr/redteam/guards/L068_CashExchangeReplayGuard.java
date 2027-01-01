// 【模块职责】封装点券交易所写信封单调序列号去重（对齐 P12EconomyService.verifyWriteEnvelope）与部分成交客户端幂等键防重放守卫。
// 【上游入口与下游输出】供 P12CashExchange 挂单/买单/撤单与部分成交事务 1 行接线调用；输出校验后业务载荷、固定幂等键或明确拒单。
// 【线程模型与不变量】会话序列映射基于 WeakHashMap 同步锁防泄漏；部分成交判重复用 L068_EconomyBoundaryAndReplayGuard.PartialFillReplayGuard，无阻塞 I/O。
// 【安全修改指南】严禁放宽单调序列校验或退回基于可变 remGold 的账本键；修改后执行 python3 server-source/build.py 并运行 L068_CashExchangeReplayFuzzTest。

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard.PartialFillReplayGuard;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard.ReplayVerdict;
import org.jfzr.session.Session;

/**
 * Zero-conflict replay defense capsule for P12CashExchange write endpoints (0xBB33 register,
 * 0xCB21 buy gold, 0x057A unregister/cancel) and partial-fill ledger idempotency.
 */
public final class L068_CashExchangeReplayGuard {
  public static final int ENVELOPE_TRAILER_BYTES = 3;
  public static final int SEQ_RING_SIZE = 256;
  public static final int MAX_FORWARD_SEQ_STEP = 127;
  public static final int REGISTER_MIN_OFFLINE_BYTES = 8;
  public static final int REGISTER_ONLINE_BYTES = 12;
  public static final int BUY_GOLD_BYTES = 16;
  public static final int UNREGISTER_BYTES = 8;

  private static final L068_CashExchangeReplayGuard SHARED =
      new L068_CashExchangeReplayGuard(
          L068_EconomyBoundaryAndReplayGuard.DEFAULT_REPLAY_TTL_MS,
          L068_EconomyBoundaryAndReplayGuard.DEFAULT_REPLAY_MAX_ENTRIES);

  private final Map<Session, Integer> lastEnvelopeSeq =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final PartialFillReplayGuard partialFillGuard;

  public record EnvelopeVerdict(
      boolean accepted, byte[] body, int sequence, String envelopeId, String reason) {
    public static EnvelopeVerdict accepted(byte[] body, int sequence, String envelopeId) {
      return new EnvelopeVerdict(true, body, sequence, envelopeId, "ok");
    }

    public static EnvelopeVerdict rejected(String reason) {
      return new EnvelopeVerdict(false, null, -1, "", reason);
    }
  }

  public L068_CashExchangeReplayGuard() {
    this(
        L068_EconomyBoundaryAndReplayGuard.DEFAULT_REPLAY_TTL_MS,
        L068_EconomyBoundaryAndReplayGuard.DEFAULT_REPLAY_MAX_ENTRIES);
  }

  public L068_CashExchangeReplayGuard(long partialReplayTtlMillis, int partialReplayMaxEntries) {
    this.partialFillGuard =
        new PartialFillReplayGuard(partialReplayTtlMillis, partialReplayMaxEntries);
  }

  public static L068_CashExchangeReplayGuard shared() {
    return SHARED;
  }

  /**
   * 1-line drop-in replacement for EconomyEnvelope.body(...) on cash exchange write endpoints,
   * aligned with P12EconomyService.verifyWriteEnvelope semantics.
   */
  public static byte[] verifyWriteEnvelope(
      Session clientSession, Packet packet, int minBytes, int maxBytes) {
    return SHARED.verifyEnvelope(clientSession, packet, minBytes, maxBytes);
  }

  /** 1-line drop-in for P12CashExchange.handleCashExchangeRegister (0xBB33). */
  public static byte[] verifyRegisterEnvelope(Session clientSession, Packet packet) {
    int length = resolveRegisterLength(clientSession, packet);
    return SHARED.verifyEnvelope(clientSession, packet, length, length);
  }

  /** 1-line drop-in for P12CashExchange.handleCashExchangeBuyGold (0xCB21). */
  public static byte[] verifyBuyGoldEnvelope(Session clientSession, Packet packet) {
    return SHARED.verifyEnvelope(clientSession, packet, BUY_GOLD_BYTES, BUY_GOLD_BYTES);
  }

  /** 1-line drop-in for P12CashExchange.handleCashExchangeUnregister / cancel (0x057A). */
  public static byte[] verifyUnregisterEnvelope(Session clientSession, Packet packet) {
    return SHARED.verifyEnvelope(clientSession, packet, UNREGISTER_BYTES, UNREGISTER_BYTES);
  }

  public byte[] verifyEnvelope(
      Session clientSession, Packet packet, int minBytes, int maxBytes) {
    EnvelopeVerdict verdict = verifyEnvelopeDetailed(clientSession, packet, minBytes, maxBytes);
    return verdict.accepted() ? verdict.body() : null;
  }

  public EnvelopeVerdict verifyRegisterEnvelopeDetailed(Session clientSession, Packet packet) {
    int length = resolveRegisterLength(clientSession, packet);
    return verifyEnvelopeDetailed(clientSession, packet, length, length);
  }

  public EnvelopeVerdict verifyBuyGoldEnvelopeDetailed(Session clientSession, Packet packet) {
    return verifyEnvelopeDetailed(clientSession, packet, BUY_GOLD_BYTES, BUY_GOLD_BYTES);
  }

  public EnvelopeVerdict verifyUnregisterEnvelopeDetailed(Session clientSession, Packet packet) {
    return verifyEnvelopeDetailed(clientSession, packet, UNREGISTER_BYTES, UNREGISTER_BYTES);
  }

  public EnvelopeVerdict verifyEnvelopeDetailed(
      Session clientSession, Packet packet, int minBytes, int maxBytes) {
    if (clientSession == null || packet == null) {
      return EnvelopeVerdict.rejected("null_session_or_packet");
    }
    byte[] body = EconomyEnvelope.body(clientSession, packet, minBytes, maxBytes);
    if (body == null) {
      return EnvelopeVerdict.rejected("invalid_economy_envelope");
    }
    if (clientSession.channel() == null) {
      return EnvelopeVerdict.accepted(body, -1, buildOfflineEnvelopeId(packet, body));
    }
    byte[] raw = packet.body();
    if (raw == null || raw.length < ENVELOPE_TRAILER_BYTES) {
      return EnvelopeVerdict.rejected("missing_envelope_trailer");
    }
    int seq = Byte.toUnsignedInt(raw[raw.length - ENVELOPE_TRAILER_BYTES]);
    String rejectReason = advanceSessionSequence(clientSession, seq);
    if (rejectReason != null) {
      return EnvelopeVerdict.rejected(rejectReason);
    }
    return EnvelopeVerdict.accepted(body, seq, buildOnlineEnvelopeId(packet, raw, seq));
  }

  public ReplayVerdict acquirePartialFill(
      long orderId, int buyerId, long requestSeq, String envelopeId, long nowMillis) {
    return partialFillGuard.tryAcquire(orderId, buyerId, requestSeq, envelopeId, nowMillis);
  }

  /**
   * Verifies and locks a fixed client-scoped partial-fill idempotency key. Throws
   * BusinessRejectionException on duplicate replay or invalid parameters so P12CashExchange
   * rolls back cleanly and replies with Result=1.
   */
  public String verifyPartialFillOrReject(
      long orderId, int buyerId, long requestSeq, String envelopeId, long nowMillis) {
    try {
      ReplayVerdict verdict =
          partialFillGuard.tryAcquire(orderId, buyerId, requestSeq, envelopeId, nowMillis);
      if (verdict.duplicate()) {
        throw new BusinessRejectionException(
            "Duplicate cash exchange partial-fill replay rejected: " + verdict.idempotencyKey());
      }
      return verdict.idempotencyKey();
    } catch (IllegalArgumentException invalid) {
      throw new BusinessRejectionException(
          "Invalid cash exchange partial-fill replay key: " + invalid.getMessage());
    }
  }

  public void releasePartialFill(String idempotencyKey) {
    partialFillGuard.release(idempotencyKey);
  }

  public int trackedPartialKeyCount() {
    return partialFillGuard.size();
  }

  public void resetSession(Session clientSession) {
    if (clientSession != null) {
      lastEnvelopeSeq.remove(clientSession);
    }
  }

  public void clear() {
    lastEnvelopeSeq.clear();
    partialFillGuard.clear();
  }

  public static String buildOnlineEnvelopeId(Packet packet, byte[] raw, int seq) {
    int opcode = packet == null ? 0 : packet.opcode() & 0xFFFF;
    int crc16 = 0;
    if (raw != null && raw.length >= 2) {
      crc16 = ((raw[raw.length - 2] & 0xFF) << 8) | (raw[raw.length - 1] & 0xFF);
    }
    return String.format("op%04x-seq%02x-crc%04x", opcode, seq & 0xFF, crc16);
  }

  private static String buildOfflineEnvelopeId(Packet packet, byte[] body) {
    int opcode = packet == null ? 0 : packet.opcode() & 0xFFFF;
    int hash = fnv1a32(body);
    return String.format("op%04x-local-%08x", opcode, hash);
  }

  private static int resolveRegisterLength(Session clientSession, Packet packet) {
    boolean offlineShort =
        clientSession != null
            && clientSession.channel() == null
            && packet != null
            && packet.bodyLength() == REGISTER_MIN_OFFLINE_BYTES;
    return offlineShort ? REGISTER_MIN_OFFLINE_BYTES : REGISTER_ONLINE_BYTES;
  }

  private String advanceSessionSequence(Session clientSession, int seq) {
    synchronized (lastEnvelopeSeq) {
      Integer prev = lastEnvelopeSeq.get(clientSession);
      if (prev != null) {
        int delta = (seq - prev) & 0xFF;
        if (delta == 0) {
          return "duplicate_write_envelope_seq";
        }
        if (delta > MAX_FORWARD_SEQ_STEP) {
          return "stale_write_envelope_seq";
        }
      }
      lastEnvelopeSeq.put(clientSession, seq);
      return null;
    }
  }

  private static int fnv1a32(byte[] data) {
    int hash = 0x811C9DC5;
    if (data == null) {
      return hash;
    }
    for (byte b : data) {
      hash ^= (b & 0xFF);
      hash *= 0x01000193;
    }
    return hash;
  }
}
