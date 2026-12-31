/* 【模块职责】提供 L007 竞猜双层防重放网关：会话级 256 位环回滑动窗口与事务内持久化幂等键。
 * 【上游入口与下游输出】由 L007BettingRiskGateway 调用；独占懒建表 l007_betting_idempotency 并写入唯一键。
 * 【线程模型与不变量】会话窗口按 Session 细粒度加锁，支持 64 位单调与 8 位环回序号；库级幂等键仅在写事务内原子占位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改窗口位运算或主键字段后，运行 L007BettingCloseLockSecurityTest 验证交替序号与重连重放。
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
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Dual-layer anti-replay guard: 256-bit session sliding window + persistent DB idempotency key. */
public final class L007ReplayGuard {
  public static final int WINDOW_BITS = 256;
  public static final String IDEMPOTENCY_TABLE = "l007_betting_idempotency";
  private static final int WINDOW_WORDS = WINDOW_BITS / Long.SIZE;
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
  private static final String CLAIM_NONCE_SQL =
      "INSERT OR IGNORE INTO "
          + IDEMPOTENCY_TABLE
          + " (character_id, opcode, round_id, client_nonce, envelope_seq, created_at)"
          + " VALUES (?, ?, ?, ?, ?, ?)";

  private static final AtomicLong NEXT_SESSION_TOKEN = new AtomicLong(1L);
  private static final AtomicLong NEXT_LOCAL_NONCE_SEQ = new AtomicLong(1L);

  private final Map<Session, SlidingWindow256> sessionWindows =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final Map<Database, Boolean> schemaReady =
      Collections.synchronizedMap(new WeakHashMap<>());

  /** Ensures l007_betting_idempotency exists in an independent committed transaction. */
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

  /** Layer 1: Validates an 8-bit wrapping envelope sequence (0..255) against the 256-bit window. */
  public boolean acceptEnvelopeByteSeq(Session session, int seqByte) {
    if (session == null || seqByte < 0 || seqByte > 255) {
      return false;
    }
    SlidingWindow256 window = windowFor(session);
    return window.acceptWrappedByte(seqByte);
  }

  /** Validates native envelope framing and checks the 8-bit sequence against the 256-bit window. */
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
      if (!acceptEnvelopeByteSeq(session, seqByte)) {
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

  /** Builds a deterministic packet nonce from opcode, envelope sequence, and payload body. */
  public static String buildPacketNonce(int opcode, int seq, byte[] body) {
    return "pkt:" + seq + ":" + hashPayload8(opcode, seq, body);
  }

  /**
   * Builds a non-colliding betting request nonce:
   * - Explicit clientNonce/requestKey in overrides takes precedence for persistent idempotency.
   * - Online sessions use connection-unique sessionToken + unwrapped monotonic seq so 8-bit seq
   *   wrap-around and reconnects never falsely collide.
   * - Offline/local sessions without envelope seq generate a unique per-request nonce so
   *   legitimate repeated same-amount bets within round quota succeed.
   */
  public String buildBettingRequestNonce(
      Session session, Packet packet, byte[] body, Map<String, Object> overrides) {
    String explicit = extractExplicitNonce(overrides);
    if (explicit != null) {
      return explicit;
    }
    int rawSeq = extractEnvelopeSeq(session, packet);
    if (rawSeq >= 0 && session != null) {
      SlidingWindow256 window = windowFor(session);
      long unwrappedSeq = window.lastAcceptedSeq();
      return "sess:"
          + window.sessionToken()
          + ":"
          + unwrappedSeq
          + ":"
          + hashPayload8(L007BettingRiskGateway.OP_BETTING_REQUEST, rawSeq, body);
    }
    long localSeq = NEXT_LOCAL_NONCE_SEQ.getAndIncrement();
    return "local:"
        + localSeq
        + ":"
        + hashPayload8(L007BettingRiskGateway.OP_BETTING_REQUEST, 0, body);
  }

  private static String extractExplicitNonce(Map<String, Object> overrides) {
    if (overrides == null) {
      return null;
    }
    Object raw = overrides.get("clientNonce");
    if (raw == null) {
      raw = overrides.get("requestKey");
    }
    if (raw instanceof String s && !s.isBlank()) {
      return s.trim();
    }
    return null;
  }

  private static String hashPayload8(int opcode, int seq, byte[] body) {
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

  /** Decodes stake amount from 0x30A2 BettingRequest body (scalar & native array) with bounds. */
  static long readBettingStake(byte[] body, long maxStake) {
    L007BettingWireDecoder.DecodedBettingRequest decoded = L007BettingWireDecoder.decode(body);
    if (decoded == null || decoded.stake() <= 0L || decoded.stake() > maxStake) {
      return 0L;
    }
    return decoded.stake();
  }

  /** Clears in-memory sliding window state for a session (for tests or explicit disconnect). */
  public void resetSession(Session session) {
    if (session != null) {
      sessionWindows.remove(session);
    }
  }

  private SlidingWindow256 windowFor(Session session) {
    synchronized (sessionWindows) {
      return sessionWindows.computeIfAbsent(session, ignored -> new SlidingWindow256());
    }
  }

  /** Per-session 256-bit wrap-around sliding window supporting monotonic and 8-bit wrapped seqs. */
  private static final class SlidingWindow256 {
    private final long sessionToken = NEXT_SESSION_TOKEN.getAndIncrement();
    private boolean initialized;
    private long highestSeq;
    private long lastAcceptedSeq;
    private final long[] words = new long[WINDOW_WORDS];

    long sessionToken() {
      return sessionToken;
    }

    synchronized long lastAcceptedSeq() {
      return lastAcceptedSeq;
    }

    synchronized boolean acceptMonotonic(long seq) {
      if (!initialized) {
        initialized = true;
        highestSeq = seq;
        lastAcceptedSeq = seq;
        setBit(0);
        return true;
      }
      if (seq > highestSeq) {
        shiftLeft(seq - highestSeq);
        highestSeq = seq;
        lastAcceptedSeq = seq;
        setBit(0);
        return true;
      }
      long offset = highestSeq - seq;
      if (offset >= WINDOW_BITS || isBitSet((int) offset)) {
        return false;
      }
      setBit((int) offset);
      lastAcceptedSeq = seq;
      return true;
    }

    synchronized boolean acceptWrappedByte(int seqByte) {
      int normalized = seqByte & 0xFF;
      if (!initialized) {
        initialized = true;
        highestSeq = normalized;
        lastAcceptedSeq = normalized;
        setBit(0);
        return true;
      }
      int signedDelta = (byte) (normalized - ((int) highestSeq & 0xFF));
      if (signedDelta > 0) {
        shiftLeft(signedDelta);
        highestSeq += signedDelta;
        lastAcceptedSeq = highestSeq;
        setBit(0);
        return true;
      }
      int offset = -signedDelta;
      if (offset >= WINDOW_BITS || isBitSet(offset)) {
        return false;
      }
      setBit(offset);
      lastAcceptedSeq = highestSeq - offset;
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
