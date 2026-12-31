/* 【模块职责】签发、序列化、解码与验算按键狂点(0x4B53/0x9734)的服务端挑战采样协议。
 * 【上游入口与下游输出】供 P12MinigameEventService 生成挑战参数并复算权威得分；不直接操作数据库。
 * 【线程模型与不变量】纯无状态静态方法与不可变记录；校验长度、SHA-256 摘要、超时、nonce 与时间片单调间隔。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更采样格式或计分参数后运行 P12MinigameEventRegression。
 */

package org.jfzr.feature;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.social.community.SocialBody;

/** Server-authoritative challenge issuance, wire codec, and score verifier for Keypush. */
public final class P12KeypushChallenge {
  public static final long CHALLENGE_TTL_MS = 60_000L;
  public static final int SEQUENCE_LENGTH = 16;
  public static final int KEY_ALPHABET_SIZE = 4;
  public static final long MIN_KEY_INTERVAL_MS = 50L;
  public static final int MAX_SAMPLES = 200;
  public static final int POINTS_PER_HIT = 100;
  private static final int DIGEST_BYTES = 32;
  private static final int HEADER_BYTES = 12;
  private static final int SAMPLE_BYTES = 5;
  private static final String PARAMS_PREFIX = "v1:";
  private static final SecureRandom RNG = new SecureRandom();

  public record ChallengeSpec(long nonce, long expiresAt, int sequenceLength, String params) {}

  public record Sample(long offsetMs, int keyCode) {}

  public record Submission(long nonce, List<Sample> samples) {}

  private P12KeypushChallenge() {}

  public static ChallengeSpec issue(long nowMillis) {
    long nonce = nextNonZeroNonce();
    long expiresAt = Math.addExact(nowMillis, CHALLENGE_TTL_MS);
    int[] expected = expectedSequenceForSeed(nonce, SEQUENCE_LENGTH);
    return new ChallengeSpec(nonce, expiresAt, SEQUENCE_LENGTH, encodeParams(expected));
  }

  static void ensureColumns(Statement statement) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (ResultSet rows = statement.executeQuery("PRAGMA table_info(p12_minigame_state)")) {
      while (rows.next()) {
        columns.add(rows.getString("name"));
      }
    }
    if (!columns.contains("challenge_nonce")) {
      statement.execute(
          "ALTER TABLE p12_minigame_state ADD COLUMN challenge_nonce INTEGER NOT NULL DEFAULT 0");
    }
    if (!columns.contains("expires_at")) {
      statement.execute(
          "ALTER TABLE p12_minigame_state ADD COLUMN expires_at INTEGER NOT NULL DEFAULT 0");
    }
    if (!columns.contains("challenge_params")) {
      statement.execute(
          "ALTER TABLE p12_minigame_state ADD COLUMN challenge_params TEXT NOT NULL DEFAULT ''");
    }
  }

  public static int[] expectedSequenceForSeed(long seed, int length) {
    SocialBody.require(seed != 0L && length > 0 && length <= 64, "invalid keypush seed or length");
    byte[] seedBytes = new PacketWriter().u64(seed).u32(length).toByteArray();
    byte[] hash = sha256(seedBytes, 0, seedBytes.length);
    int[] sequence = new int[length];
    for (int i = 0; i < length; i++) {
      sequence[i] = (hash[i % hash.length] & 0xFF) % KEY_ALPHABET_SIZE;
    }
    return sequence;
  }

  public static byte[] encodeSubmission(long nonce, List<Sample> samples) {
    SocialBody.require(samples != null && samples.size() <= MAX_SAMPLES, "invalid keypush samples");
    PacketWriter writer = new PacketWriter();
    writer.u64(nonce);
    writer.u32(samples.size());
    for (Sample sample : samples) {
      SocialBody.require(
          sample != null && sample.offsetMs() >= 0L && sample.offsetMs() <= 0xFFFFFFFFL,
          "invalid keypush sample offset");
      SocialBody.require(
          sample.keyCode() >= 0 && sample.keyCode() < KEY_ALPHABET_SIZE,
          "invalid keypush sample key");
      writer.u32(sample.offsetMs());
      writer.u8(sample.keyCode());
    }
    byte[] payload = writer.toByteArray();
    byte[] digest = sha256(payload, 0, payload.length);
    return new PacketWriter().bytes(payload).bytes(digest).toByteArray();
  }

  public static Submission decodeSubmission(byte[] body) {
    int minBytes = HEADER_BYTES + DIGEST_BYTES;
    SocialBody.require(body != null && body.length >= minBytes, "invalid keypush challenge payload");
    PacketReader reader = new PacketReader(body);
    long nonce = reader.u64();
    long rawCount = reader.u32();
    SocialBody.require(rawCount >= 0L && rawCount <= MAX_SAMPLES, "keypush sample count out of range");
    int count = (int) rawCount;
    int expectedLength = HEADER_BYTES + count * SAMPLE_BYTES + DIGEST_BYTES;
    SocialBody.require(body.length == expectedLength, "keypush challenge payload length mismatch");
    List<Sample> samples = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      long offsetMs = reader.u32();
      int keyCode = reader.u8();
      SocialBody.require(keyCode >= 0 && keyCode < KEY_ALPHABET_SIZE, "invalid keypush key code");
      samples.add(new Sample(offsetMs, keyCode));
    }
    byte[] suppliedDigest = reader.bytes(DIGEST_BYTES);
    byte[] expectedDigest = sha256(body, 0, body.length - DIGEST_BYTES);
    SocialBody.require(
        MessageDigest.isEqual(suppliedDigest, expectedDigest), "keypush challenge digest mismatch");
    return new Submission(nonce, List.copyOf(samples));
  }

  public static int evaluateScore(
      long storedNonce,
      long expiresAt,
      String storedParams,
      Submission submission,
      long elapsedMs,
      long nowMillis) {
    SocialBody.require(storedNonce != 0L && expiresAt > 0L, "keypush challenge not initialized");
    SocialBody.require(nowMillis <= expiresAt, "keypush challenge expired");
    SocialBody.require(
        elapsedMs >= P12MinigameEventService.KEYPUSH_MIN_ELAPSED_MS,
        "keypush session elapsed time too short");
    SocialBody.require(submission.nonce() == storedNonce, "keypush challenge nonce mismatch");
    int[] expected = decodeParams(storedParams);
    int validHits = countValidHits(expected, submission.samples(), elapsedMs);
    long rawScore = (long) validHits * POINTS_PER_HIT;
    long rateCap =
        Math.multiplyExact(elapsedMs, P12MinigameEventService.KEYPUSH_MAX_SCORE_PER_SECOND)
            / 1_000L;
    long boundedScore = Math.min(rawScore, rateCap);
    return (int) Math.min(P12MinigameEventService.KEYPUSH_MAX_SCORE, boundedScore);
  }

  private static int countValidHits(int[] expected, List<Sample> samples, long elapsedMs) {
    int validHits = 0;
    long previousOffset = -1L;
    for (Sample sample : samples) {
      long offset = sample.offsetMs();
      SocialBody.require(offset >= 0L && offset <= elapsedMs, "keypush sample timestamp out of window");
      if (previousOffset >= 0L) {
        SocialBody.require(
            offset - previousOffset >= MIN_KEY_INTERVAL_MS, "keypush sample interval too short");
      }
      previousOffset = offset;
      if (sample.keyCode() == expected[validHits % expected.length]) {
        validHits++;
      }
    }
    return validHits;
  }

  private static long nextNonZeroNonce() {
    long nonce = 0L;
    while (nonce == 0L) {
      nonce = RNG.nextLong();
    }
    return nonce;
  }

  private static String encodeParams(int[] expected) {
    StringBuilder builder = new StringBuilder(PARAMS_PREFIX.length() + expected.length * 2 + 4);
    builder.append(PARAMS_PREFIX).append(expected.length).append(':');
    for (int i = 0; i < expected.length; i++) {
      if (i > 0) {
        builder.append(',');
      }
      builder.append(expected[i]);
    }
    return builder.toString();
  }

  private static int[] decodeParams(String params) {
    SocialBody.require(params != null && params.startsWith(PARAMS_PREFIX), "corrupt keypush challenge params");
    String rest = params.substring(PARAMS_PREFIX.length());
    int colon = rest.indexOf(':');
    SocialBody.require(colon > 0 && colon + 1 < rest.length(), "corrupt keypush challenge params");
    String[] parts = rest.substring(colon + 1).split(",");
    int declaredLen = parsePositiveInt(rest.substring(0, colon));
    SocialBody.require(parts.length == declaredLen, "keypush challenge sequence length mismatch");
    int[] sequence = new int[declaredLen];
    for (int i = 0; i < declaredLen; i++) {
      int code = parseNonNegativeInt(parts[i]);
      SocialBody.require(code < KEY_ALPHABET_SIZE, "corrupt keypush challenge key");
      sequence[i] = code;
    }
    return sequence;
  }

  private static int parsePositiveInt(String text) {
    int value = parseNonNegativeInt(text);
    SocialBody.require(value > 0 && value <= 64, "corrupt keypush challenge length");
    return value;
  }

  private static int parseNonNegativeInt(String text) {
    try {
      int value = Integer.parseInt(text);
      SocialBody.require(value >= 0, "negative keypush challenge value");
      return value;
    } catch (NumberFormatException ex) {
      throw new org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException(
          "corrupt keypush challenge number");
    }
  }

  private static byte[] sha256(byte[] data, int offset, int length) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(data, offset, length);
      return digest.digest();
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }
}
