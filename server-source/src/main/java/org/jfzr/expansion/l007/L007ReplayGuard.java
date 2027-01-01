/* 【模块职责】提供 L007 竞猜双层防重放网关：会话短窗指纹去重、64 位滑窗、时间桶持久化幂等键与分批 TTL 清理。
 * 【上游入口与下游输出】由 L007BettingRiskGateway 调用；独占懒建表及索引 l007_betting_idempotency 并写入/清理唯一键。
 * 【线程模型与不变量】会话去重窗与滑窗均按 Session 细粒度加锁，单会话指纹上限 64；库级幂等键占位与分批清理仅在写事务内执行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改短窗去重、时间桶或 TTL 清理后，运行 L007BettingCloseLockSecurityTest 与 L007ReplayGuardWraparoundTest。
 */

package org.jfzr.expansion.l007;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/** Dual-layer anti-replay guard: short-window fingerprint dedup + time-bucketed DB idempotency. */
public final class L007ReplayGuard {
  public static final int WINDOW_BITS = 256;
  public static final String IDEMPOTENCY_TABLE = "l007_betting_idempotency";
  public static final long DEFAULT_ENVELOPE_DEDUP_TTL_MS = 2_000L;
  public static final long DEFAULT_NONCE_BUCKET_MS = 5_000L;
  public static final long DEFAULT_NONCE_RETENTION_MS = 86_400_000L;
  public static final int DEFAULT_PURGE_BATCH_LIMIT = 500;
  public static final int MAX_SESSION_FINGERPRINTS = 64;

  private static final int WINDOW_WORDS = WINDOW_BITS / Long.SIZE;
  private static final int WRAPPED_BYTE_MAX_OFFSET = 128;
  private static final int MAX_PURGE_BATCH_LIMIT = 2_000;
  private static final String CREATE_IDEMPOTENCY_DDL =
      "CREATE TABLE IF NOT EXISTS "
          + IDEMPOTENCY_TABLE
          + " ("
          + "character_id INTEGER NOT NULL,"
          + "opcode INTEGER NOT NULL,"
          + "round_id INTEGER NOT NULL,"
          + "client_nonce TEXT NOT NULL,"
          + "envelope_seq INTEGER NOT NULL DEFAULT 0,"
          + "created_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, opcode, round_id, client_nonce))";
  private static final String CREATE_CREATED_AT_INDEX_DDL =
      "CREATE INDEX IF NOT EXISTS idx_l007_betting_idem_created_at ON "
          + IDEMPOTENCY_TABLE
          + " (created_at)";
  private static final String CREATE_ROUND_ID_INDEX_DDL =
      "CREATE INDEX IF NOT EXISTS idx_l007_betting_idem_round_id ON "
          + IDEMPOTENCY_TABLE
          + " (round_id)";
  private static final String CLAIM_NONCE_SQL =
      "INSERT OR IGNORE INTO "
          + IDEMPOTENCY_TABLE
          + " (character_id, opcode, round_id, client_nonce, envelope_seq, created_at)"
          + " VALUES (?, ?, ?, ?, ?, ?)";
  private static final String PURGE_EXPIRED_NONCES_SQL =
      "DELETE FROM "
          + IDEMPOTENCY_TABLE
          + " WHERE rowid IN ("
          + "SELECT rowid FROM "
          + IDEMPOTENCY_TABLE
          + " WHERE created_at < ? ORDER BY created_at ASC LIMIT ?)";

  private final LongSupplier wallClockMs;
  private final long envelopeDedupTtlMs;
  private final long nonceBucketMs;
  private final long nonceRetentionMs;
  private final Map<Session, SlidingWindow256> sessionWindows =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final Map<Session, TimedEnvelopeDedup> sessionDedupWindows =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final Map<Database, Boolean> schemaReady =
      Collections.synchronizedMap(new WeakHashMap<>());

  public L007ReplayGuard() {
    this(
        System::currentTimeMillis,
        DEFAULT_ENVELOPE_DEDUP_TTL_MS,
        DEFAULT_NONCE_BUCKET_MS,
        DEFAULT_NONCE_RETENTION_MS);
  }

  public L007ReplayGuard(LongSupplier wallClockMs) {
    this(
        wallClockMs,
        DEFAULT_ENVELOPE_DEDUP_TTL_MS,
        DEFAULT_NONCE_BUCKET_MS,
        DEFAULT_NONCE_RETENTION_MS);
  }

  public L007ReplayGuard(
      LongSupplier wallClockMs,
      long envelopeDedupTtlMs,
      long nonceBucketMs,
      long nonceRetentionMs) {
    this.wallClockMs = Objects.requireNonNull(wallClockMs, "wallClockMs");
    if (envelopeDedupTtlMs <= 0L) {
      throw new IllegalArgumentException("envelopeDedupTtlMs must be > 0");
    }
    if (nonceBucketMs <= 0L) {
      throw new IllegalArgumentException("nonceBucketMs must be > 0");
    }
    if (nonceRetentionMs < nonceBucketMs) {
      throw new IllegalArgumentException("nonceRetentionMs must be >= nonceBucketMs");
    }
    this.envelopeDedupTtlMs = envelopeDedupTtlMs;
    this.nonceBucketMs = nonceBucketMs;
    this.nonceRetentionMs = nonceRetentionMs;
  }

  /** Ensures l007_betting_idempotency and its indexes exist in an independent committed tx. */
  public void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(schemaReady.get(db))) {
      return;
    }
    synchronized (schemaReady) {
      if (Boolean.TRUE.equals(schemaReady.get(db))) {
        return;
      }
      stateDao.runAtomic(
          true,
          conn -> {
            try (Statement st = conn.createStatement()) {
              st.execute(CREATE_IDEMPOTENCY_DDL);
              st.execute(CREATE_CREATED_AT_INDEX_DDL);
              st.execute(CREATE_ROUND_ID_INDEX_DDL);
            }
            return null;
          });
      schemaReady.put(db, Boolean.TRUE);
    }
  }

  /** Layer 1: Validates a non-negative 64-bit sequence against the session's 256-bit window. */
  public boolean acceptSessionSeq(Session session, long seq) {
    if (session == null || seq < 0L) {
      return false;
    }
    SlidingWindow256 window = windowFor(session);
    return window.acceptMonotonic(seq);
  }

  /** Layer 1: Validates an 8-bit wrapping envelope sequence (0..255) against the signed window. */
  public boolean acceptEnvelopeByteSeq(Session session, int seqByte) {
    if (session == null || seqByte < 0 || seqByte > 255) {
      return false;
    }
    SlidingWindow256 window = windowFor(session);
    return window.acceptWrappedByte(seqByte);
  }

  /** Validates native envelope framing and applies per-session short-window fingerprint dedup. */
  public byte[] verifyEnvelopeWithWindow(
      Session session, Packet packet, int minBytes, int maxBytes) {
    if (session == null || packet == null) {
      return null;
    }
    byte[] body = EconomyEnvelope.body(session, packet, minBytes, maxBytes);
    if (body == null) {
      return null;
    }
    if (session.channel() != null) {
      byte[] raw = packet.body();
      int seqByte = Byte.toUnsignedInt(raw[raw.length - 3]);
      String fingerprint = buildPacketNonce(packet.opcode(), seqByte, body);
      long nowMs = wallClockMs.getAsLong();
      if (!dedupFor(session).accept(fingerprint, nowMs, envelopeDedupTtlMs)) {
        return null;
      }
    }
    return body;
  }

  /** Extracts the unsigned 8-bit envelope sequence when present, or -1 for local packets. */
  public static int extractEnvelopeSeq(Session session, Packet packet) {
    if (session == null || session.channel() == null || packet == null || packet.body() == null) {
      return -1;
    }
    byte[] raw = packet.body();
    if (raw.length < 3) {
      return -1;
    }
    return Byte.toUnsignedInt(raw[raw.length - 3]);
  }

  /** Layer 2: Atomically claims (character_id, opcode, round_id, client_nonce) inside a write tx. */
  public boolean claimPersistentNonceInTx(
      Connection conn,
      int characterId,
      int opcode,
      int roundId,
      String clientNonce,
      long envelopeSeq,
      long nowMillis)
      throws SQLException {
    if (conn == null
        || characterId <= 0
        || roundId <= 0
        || clientNonce == null
        || clientNonce.isBlank()) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(CLAIM_NONCE_SQL)) {
      ps.setInt(1, characterId);
      ps.setInt(2, opcode);
      ps.setInt(3, roundId);
      ps.setString(4, clientNonce);
      ps.setLong(5, envelopeSeq);
      ps.setLong(6, nowMillis);
      return ps.executeUpdate() == 1;
    }
  }

  /** Purges up to maxRows expired idempotency entries inside an existing write transaction. */
  public int purgeExpiredNoncesInTx(Connection conn, long nowMillis, int maxRows)
      throws SQLException {
    if (conn == null) {
      return 0;
    }
    long cutoff = nowMillis - nonceRetentionMs;
    if (cutoff <= 0L) {
      return 0;
    }
    int limit = Math.max(1, Math.min(maxRows, MAX_PURGE_BATCH_LIMIT));
    try (PreparedStatement ps = conn.prepareStatement(PURGE_EXPIRED_NONCES_SQL)) {
      ps.setLong(1, cutoff);
      ps.setInt(2, limit);
      return ps.executeUpdate();
    }
  }

  /** Purges up to maxRows expired idempotency entries in an independent write transaction. */
  public int purgeExpiredNonces(P12WaveStateDao stateDao, long nowMillis, int maxRows) {
    if (stateDao == null) {
      return 0;
    }
    ensureSchema(stateDao);
    return stateDao.runAtomic(true, conn -> purgeExpiredNoncesInTx(conn, nowMillis, maxRows));
  }

  /** Builds a deterministic packet nonce from opcode, envelope sequence, and payload body. */
  public static String buildPacketNonce(int opcode, int seq, byte[] body) {
    return "pkt:" + seq + ":" + sha256Hex8(opcode, seq, body);
  }

  /** Builds a time-bucketed packet nonce to avoid permanent collisions across 8-bit wraparound. */
  public String buildTimeBucketPacketNonce(int opcode, int seq, byte[] body, long nowMillis) {
    long bucket = Math.floorDiv(nowMillis, nonceBucketMs);
    return "pkt:" + seq + ":b" + bucket + ":" + sha256Hex8(opcode, seq, body);
  }

  private static String sha256Hex8(int opcode, int seq, byte[] body) {
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      sha.update((byte) (opcode >>> 8));
      sha.update((byte) opcode);
      sha.update((byte) seq);
      if (body != null) {
        sha.update(body);
      }
      return HexFormat.of().formatHex(sha.digest(), 0, 8);
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  /** Decodes stake amount from 0x30A2 BettingRequest body with upper-bound validation. */
  static long readBettingStake(byte[] body, long maxStake) {
    if (body == null || body.length < 8) {
      return 0L;
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    if (body.length == 8) {
      long rawStake = reader.u32();
      return rawStake > 0L && rawStake <= maxStake ? rawStake : 0L;
    }
    if (body.length != 12 && body.length != 16) {
      return 0L;
    }
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (tag16 != 0 || type16 != 0) {
      return 0L;
    }
    long stake = body.length == 12 ? reader.u32() : reader.u64();
    return stake > 0L && stake <= maxStake ? stake : 0L;
  }

  /** Clears in-memory anti-replay state for a session (for tests or explicit disconnect). */
  public void resetSession(Session session) {
    if (session != null) {
      sessionWindows.remove(session);
      sessionDedupWindows.remove(session);
    }
  }

  private SlidingWindow256 windowFor(Session session) {
    synchronized (sessionWindows) {
      return sessionWindows.computeIfAbsent(session, ignored -> new SlidingWindow256());
    }
  }

  private TimedEnvelopeDedup dedupFor(Session session) {
    synchronized (sessionDedupWindows) {
      return sessionDedupWindows.computeIfAbsent(session, ignored -> new TimedEnvelopeDedup());
    }
  }

  /** Bounded per-session short-window fingerprint deduplication cache with lazy TTL eviction. */
  private static final class TimedEnvelopeDedup {
    private final LinkedHashMap<String, Long> acceptedAt = new LinkedHashMap<>();

    synchronized boolean accept(String fingerprint, long nowMs, long ttlMs) {
      acceptedAt.entrySet().removeIf(entry -> nowMs - entry.getValue() >= ttlMs);
      if (acceptedAt.containsKey(fingerprint)) {
        return false;
      }
      if (acceptedAt.size() >= MAX_SESSION_FINGERPRINTS) {
        Iterator<Map.Entry<String, Long>> eldest = acceptedAt.entrySet().iterator();
        if (eldest.hasNext()) {
          eldest.next();
          eldest.remove();
        }
      }
      acceptedAt.put(fingerprint, nowMs);
      return true;
    }
  }

  /** Per-session 256-bit wrap-around sliding window supporting monotonic and 8-bit wrapped seqs. */
  private static final class SlidingWindow256 {
    private boolean initialized;
    private long highestSeq;
    private final long[] words = new long[WINDOW_WORDS];

    synchronized boolean acceptMonotonic(long seq) {
      if (!initialized) {
        initialized = true;
        highestSeq = seq;
        setBit(0);
        return true;
      }
      if (seq > highestSeq) {
        shiftLeft(seq - highestSeq);
        highestSeq = seq;
        setBit(0);
        return true;
      }
      long offset = highestSeq - seq;
      if (offset >= WINDOW_BITS || isBitSet((int) offset)) {
        return false;
      }
      setBit((int) offset);
      return true;
    }

    /** Accepts an 8-bit wrapped sequence using signed delta [-128, +127] (max backward offset 128). */
    synchronized boolean acceptWrappedByte(int seqByte) {
      int normalized = seqByte & 0xFF;
      if (!initialized) {
        initialized = true;
        highestSeq = normalized;
        setBit(0);
        return true;
      }
      int signedDelta = (byte) (normalized - ((int) highestSeq & 0xFF));
      if (signedDelta > 0) {
        shiftLeft(signedDelta);
        highestSeq += signedDelta;
        setBit(0);
        return true;
      }
      int offset = -signedDelta;
      if (offset > WRAPPED_BYTE_MAX_OFFSET || isBitSet(offset)) {
        return false;
      }
      setBit(offset);
      return true;
    }

    private void shiftLeft(long delta) {
      if (delta >= WINDOW_BITS) {
        Arrays.fill(words, 0L);
        return;
      }
      int shift = (int) delta;
      int wordShift = shift >>> 6;
      int bitShift = shift & 63;
      for (int i = WINDOW_WORDS - 1; i >= 0; i--) {
        int src = i - wordShift;
        if (src < 0) {
          words[i] = 0L;
          continue;
        }
        long value = words[src] << bitShift;
        if (bitShift != 0 && src > 0) {
          value |= words[src - 1] >>> (Long.SIZE - bitShift);
        }
        words[i] = value;
      }
    }

    private boolean isBitSet(int offset) {
      int wordIndex = offset >>> 6;
      int bitIndex = offset & 63;
      return (words[wordIndex] & (1L << bitIndex)) != 0L;
    }

    private void setBit(int offset) {
      int wordIndex = offset >>> 6;
      int bitIndex = offset & 63;
      words[wordIndex] |= (1L << bitIndex);
    }
  }
}
