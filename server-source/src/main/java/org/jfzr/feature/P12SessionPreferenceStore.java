/* 【模块职责】无损持久化并读回 0xDEDD(HUD偏移) 与 0x5C9F(玩家选项) 的原始二进制载荷。
 * 【上游入口与下游输出】供 P12EventSessionService 读写 p12_player_preferences 中的 session_pref_* 键。
 * 【线程模型与不变量】空载荷拒绝覆盖已有有效配置；Base64 前缀隔离历史 "SAVED" 占位符，解码异常不崩溃。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更编解码前缀或键名后运行 P12SessionPrefsAndMiscEventRegression。
 */

package org.jfzr.feature;

import java.util.Arrays;
import java.util.Base64;
import org.jfzr.data.dao.P12WaveStateDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Lossless raw-payload persistence helper for SessionSystem preference opcodes. */
public final class P12SessionPreferenceStore {
  public static final int MAX_RAW_PAYLOAD_BYTES = 65_536;
  public static final int MAX_PAYLOAD_BYTES = MAX_RAW_PAYLOAD_BYTES;
  private static final int MAX_BASE64_CHARS = ((MAX_RAW_PAYLOAD_BYTES + 2) / 3) * 4;
  private static final Logger log = LoggerFactory.getLogger(P12SessionPreferenceStore.class);
  private static final String PREFIX_BASE64 = "b64:";

  private P12SessionPreferenceStore() {}

  public static String preferenceKey(int opcode) {
    return "session_pref_" + Integer.toHexString(opcode);
  }

  /**
   * Unwraps a single narrow-string wire frame ({@code u16(len + 1) + bytes + u8(0)}) when present;
   * otherwise returns the raw bytes unchanged for backward compatibility with legacy records.
   */
  public static byte[] unwrapNarrowStringPayload(byte[] payload) {
    if (payload == null) {
      return new byte[0];
    }
    if (payload.length < 3) {
      return payload;
    }
    int declaredLen = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8);
    if (declaredLen == payload.length - 2 && payload[payload.length - 1] == 0) {
      return Arrays.copyOfRange(payload, 2, payload.length - 1);
    }
    return payload;
  }

  /**
   * Persists a non-empty raw payload as Base64. Empty, null, or oversized (> 64 KiB) payloads are
   * rejected without overwriting previously saved preferences.
   */
  public static boolean saveRawPayload(
      P12WaveStateDao stateDao, int characterId, int opcode, byte[] payload) {
    if (stateDao == null || characterId <= 0 || payload == null || payload.length == 0) {
      return false;
    }
    if (payload.length > MAX_RAW_PAYLOAD_BYTES) {
      log.warn(
          "Rejecting oversized session preference payload for key={} bytes={} max={}",
          preferenceKey(opcode),
          payload.length,
          MAX_RAW_PAYLOAD_BYTES);
      return false;
    }
    String encoded = PREFIX_BASE64 + Base64.getEncoder().encodeToString(payload);
    stateDao.putPreference(characterId, preferenceKey(opcode), encoded);
    return true;
  }

  /** Loads the previously persisted raw payload bytes, or an empty array if absent or invalid. */
  public static byte[] loadRawPayload(P12WaveStateDao stateDao, int characterId, int opcode) {
    if (stateDao == null || characterId <= 0) {
      return new byte[0];
    }
    String stored = stateDao.getPreferenceReadOnly(characterId, preferenceKey(opcode), "");
    if (stored == null || !stored.startsWith(PREFIX_BASE64)) {
      return new byte[0];
    }
    String base64 = stored.substring(PREFIX_BASE64.length());
    if (base64.isEmpty() || base64.length() > MAX_BASE64_CHARS) {
      if (base64.length() > MAX_BASE64_CHARS) {
        log.warn(
            "Ignoring oversized stored session preference payload for key={} base64Chars={}",
            preferenceKey(opcode),
            base64.length());
      }
      return new byte[0];
    }
    try {
      byte[] decoded = Base64.getDecoder().decode(base64);
      if (decoded.length > MAX_RAW_PAYLOAD_BYTES) {
        log.warn(
            "Ignoring oversized stored session preference payload for key={} bytes={} max={}",
            preferenceKey(opcode),
            decoded.length,
            MAX_RAW_PAYLOAD_BYTES);
        return new byte[0];
      }
      return decoded;
    } catch (IllegalArgumentException malformed) {
      log.warn("Ignoring malformed session preference payload for key={}", preferenceKey(opcode));
      return new byte[0];
    }
  }
}
