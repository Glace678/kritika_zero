// 【模块职责】作为 WT6 证据包的 Canonical JSON 薄适配层，统一委托 L120CanonicalJson 并提供 SHA-256/HMAC 原语。
// 【上游入口与下游输出】L120EvidenceBundleExporter_WT6 与 L120EvidenceBundleVerifier 调用本类完成编码、解析与摘要比对。
// 【线程模型与不变量】所有方法无状态且线程安全；强制 32 层深度上限、16 MiB 体积上限、拒绝重复键与非有限浮点数。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此复制解析逻辑，变更需同步运行 L120EvidenceBundleExporterTest_PR1437。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 规范化 JSON（Canonical JSON）编解码适配层与哈希工具，统一委托 L120CanonicalJson。 */
final class L120EvidenceBundleCanonicalJson {
  private static final HexFormat LOWER_HEX = HexFormat.of();

  private L120EvidenceBundleCanonicalJson() {}

  /** 将 Map/List/String/Number/Boolean/null 编码为确定性 Canonical JSON。 */
  static String encode(Object value) {
    return L120CanonicalJson.toCanonicalJson(value);
  }

  /** 严格解析 JSON 文本，委托加固版 L120CanonicalJson 拒绝重复键、超深嵌套与超限载荷。 */
  static Object parse(String text) {
    return L120CanonicalJson.parse(text);
  }

  /** 计算 UTF-8 字符串的 SHA-256 小写十六进制摘要。 */
  static String sha256Hex(String input) {
    return L120BundleIntegrity.sha256Hex(input.getBytes(StandardCharsets.UTF_8));
  }

  /** 计算 HmacSHA256 小写十六进制摘要。 */
  static String hmacSha256Hex(byte[] key, String input) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return LOWER_HEX.formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("HmacSHA256 unavailable", ex);
    }
  }

  /** 恒定时间摘要比对，避免时序侧信道。 */
  static boolean constantTimeEquals(String a, String b) {
    if (a == null || b == null) {
      return false;
    }
    return MessageDigest.isEqual(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }

  /** 检查 Map 是否包含白名单之外的键。 */
  static boolean hasUnknownKeys(Map<String, Object> map, Set<String> allowedKeys) {
    for (String key : map.keySet()) {
      if (!allowedKeys.contains(key)) {
        return true;
      }
    }
    return false;
  }

  /** 检查 Map 的键是否均在白名单内且值均为 String。 */
  static boolean hasInvalidStringEntries(Map<String, Object> map, Set<String> allowedKeys) {
    for (Map.Entry<String, Object> entry : map.entrySet()) {
      if (!allowedKeys.contains(entry.getKey()) || !(entry.getValue() instanceof String)) {
        return true;
      }
    }
    return false;
  }
}
