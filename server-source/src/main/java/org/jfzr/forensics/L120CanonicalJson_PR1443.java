// 【模块职责】PR1443 规范化 JSON 薄适配层，统一委托加固版 L120CanonicalJson 执行序列化与严格解析。
// 【上游入口与下游输出】L120EvidenceBundleExporter 与 L120BundleIntegrity_PR1443 调用；输出确定性 UTF-8 JSON 或对象树。
// 【线程模型与不变量】无共享可变状态，线程安全；强制 32 层深度上限、16 MiB 体积上限、拒绝重复键与非有限浮点数。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此复制解析逻辑；修改后运行 L120EvidenceBundleExporterTest_PR1443 验证。

package org.jfzr.forensics;

import java.util.Map;

/** Deterministic Canonical JSON adapter delegating to hardened L120CanonicalJson. */
public final class L120CanonicalJson_PR1443 {
  private L120CanonicalJson_PR1443() {}

  public static String toJson(Object value) {
    return L120CanonicalJson.toCanonicalJson(value);
  }

  public static Object parse(String json) {
    return L120CanonicalJson.parse(json);
  }

  public static Map<String, Object> parseObject(String json) {
    return L120CanonicalJson.parseObject(json);
  }
}
