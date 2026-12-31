/* 【模块职责】统一校验核心经济写包原生信封，并提供会话级 8 位模滑动窗口与事务内短窗持久化防重放护栏。
 * 【上游入口与下游输出】供 TownShopSync、EconomyPacketRouter(0xBF00)、P12InventoryTransformService 与 P12EconomyService 调用；读写 economy_write_replay_guard。
 * 【线程模型与不变量】会话窗口按 Session 细粒度同步并支持 255->0 回绕；持久化去重键在调用方写事务内原子占位并随回滚撤销，离线夹具保持精确长度兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改窗口位图或 TTL 后运行 NativeRequestEnvelopeRegression、TownShopRejectionBoundaryRegression 与 P12ShopHardeningRegression。
 */

package org.jfzr.economy.zenith;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EconomyWriteReplayGuard {
  public static final int WINDOW_SIZE = 64;
  public static final String TTL_PROPERTY = "jfzr.economy.replayGuardTtlMs";
  public static final long DEFAULT_TTL_MS = 30_000L;
  private static final int PRUNE_INTERVAL = 64;

  private static final String CLAIM_SQL = """
      INSERT INTO economy_write_replay_guard
        (character_id, opcode, seq, payload_sha256, created_at_ms, expires_at_ms)
      VALUES (?, ?, ?, ?, ?, ?)
      ON CONFLICT(character_id, opcode, seq, payload_sha256) DO UPDATE SET
        created_at_ms = excluded.created_at_ms,
        expires_at_ms = excluded.expires_at_ms
      WHERE economy_write_replay_guard.expires_at_ms <= excluded.created_at_ms
      """;
  private static final String PRUNE_SQL =
      "DELETE FROM economy_write_replay_guard WHERE expires_at_ms <= ?";

  private static final Logger log = LoggerFactory.getLogger(EconomyWriteReplayGuard.class);
  private static final Map<Session, SlidingWindow64> SESSION_WINDOWS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final AtomicInteger CLAIM_COUNTER = new AtomicInteger();

  public enum RejectReason {
    INVALID_ENVELOPE,
    WINDOW_REPLAY,
    PERSISTENT_REPLAY
  }

  public record VerifiedEnvelope(
      boolean online, int opcode, int seq, byte[] payload, String payloadSha256) {}

  private EconomyWriteReplayGuard() {}

  public static VerifiedEnvelope verifyEnvelope(
      Session session, Packet packet, int minBytes, int maxBytes) {
    int characterId = session == null ? 0 : session.characterId();
    int opcode = packet == null ? 0 : packet.opcode();
    byte[] body = EconomyEnvelope.body(session, packet, minBytes, maxBytes);
    if (body == null) {
      logRejection(characterId, opcode, extractRawSeq(packet), RejectReason.INVALID_ENVELOPE);
      return null;
    }
    if (session.channel() == null) {
      return new VerifiedEnvelope(false, opcode, -1, body, "");
    }
    int seq = extractRawSeq(packet);
    if (seq < 0 || !windowFor(session).accept(seq)) {
      logRejection(characterId, opcode, seq, RejectReason.WINDOW_REPLAY);
      return null;
    }
    return new VerifiedEnvelope(true, opcode, seq, body, sha256Hex(body));
  }

  public static boolean claimPersistentInTx(
      Connection connection, long characterId, VerifiedEnvelope envelope) throws SQLException {
    return claimPersistentInTx(connection, characterId, envelope, System.currentTimeMillis());
  }

  public static boolean claimPersistentInTx(
      Connection connection, long characterId, VerifiedEnvelope envelope, long nowMillis)
      throws SQLException {
    if (envelope == null || !envelope.online()) {
      return true;
    }
    if (connection == null || characterId <= 0L || envelope.seq() < 0) {
      logRejection(characterId, envelope.opcode(), envelope.seq(), RejectReason.INVALID_ENVELOPE);
      return false;
    }
    LedgerSchema.ensureReplayGuard(connection);
    long expiresAt = Math.addExact(nowMillis, configuredTtlMs());
    int updated;
    try (PreparedStatement ps = connection.prepareStatement(CLAIM_SQL)) {
      ps.setLong(1, characterId);
      ps.setInt(2, envelope.opcode());
      ps.setInt(3, envelope.seq());
      ps.setString(4, envelope.payloadSha256());
      ps.setLong(5, nowMillis);
      ps.setLong(6, expiresAt);
      updated = ps.executeUpdate();
    }
    if (updated != 1) {
      logRejection(characterId, envelope.opcode(), envelope.seq(), RejectReason.PERSISTENT_REPLAY);
      return false;
    }
    if ((CLAIM_COUNTER.incrementAndGet() & (PRUNE_INTERVAL - 1)) == 0) {
      pruneExpiredInTx(connection, nowMillis);
    }
    return true;
  }

  public static long configuredTtlMs() {
    long value = Long.getLong(TTL_PROPERTY, DEFAULT_TTL_MS);
    return value > 0L ? value : DEFAULT_TTL_MS;
  }

  public static void resetSession(Session session) {
    if (session != null) {
      SESSION_WINDOWS.remove(session);
    }
  }

  private static void pruneExpiredInTx(Connection connection, long nowMillis) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(PRUNE_SQL)) {
      ps.setLong(1, nowMillis);
      ps.executeUpdate();
    }
  }

  private static SlidingWindow64 windowFor(Session session) {
    synchronized (SESSION_WINDOWS) {
      return SESSION_WINDOWS.computeIfAbsent(session, ignored -> new SlidingWindow64());
    }
  }

  private static int extractRawSeq(Packet packet) {
    if (packet == null || packet.body() == null || packet.body().length < 3) {
      return -1;
    }
    byte[] raw = packet.body();
    return Byte.toUnsignedInt(raw[raw.length - 3]);
  }

  private static String sha256Hex(byte[] payload) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(payload));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  private static void logRejection(long characterId, int opcode, int seq, RejectReason reason) {
    log.warn(
        "[EconomyReplayGuard] rejected character_id={} opcode=0x{} seq={} reason={}",
        characterId,
        Integer.toHexString(opcode).toUpperCase(Locale.ROOT),
        seq,
        reason.name());
  }

  private static final class SlidingWindow64 {
    private boolean initialized;
    private int highSeq;
    private long bitmap;

    synchronized boolean accept(int seqByte) {
      int normalized = seqByte & 0xFF;
      if (!initialized) {
        initialized = true;
        highSeq = normalized;
        bitmap = 1L;
        return true;
      }
      int delta = (byte) ((normalized - highSeq) & 0xFF);
      if (delta == 0) {
        return false;
      }
      if (delta > 0) {
        bitmap = delta >= WINDOW_SIZE ? 1L : ((bitmap << delta) | 1L);
        highSeq = normalized;
        return true;
      }
      int offset = -delta;
      if (offset >= WINDOW_SIZE || (bitmap & (1L << offset)) != 0L) {
        return false;
      }
      bitmap |= 1L << offset;
      return true;
    }
  }
}
