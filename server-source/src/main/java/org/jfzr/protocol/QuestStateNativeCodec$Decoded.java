/*
 * 【模块职责】表示旧任务解码实现的取值和字段定位结果。
 * 【上游入口与下游输出】定义与旧 $Field 同目录；当前 QuestStateNativeCodec 返回 NativeWireCodec.Decoded。
 * 【线程模型与不变量】复制顶层容器并发布只读视图；不宣称嵌套值也已深复制。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改历史结构要先复查实际调用，跑 javac 与 QuestGuideWire，勿改现行返回类型。
 */
package org.jfzr.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record QuestStateNativeCodec$Decoded(
    int opcode, Map<String, Object> values, List<QuestStateNativeCodec$Field> fields) {
  public QuestStateNativeCodec$Decoded(
      int opcode, Map<String, Object> values, List<QuestStateNativeCodec$Field> fields) {
    values = Collections.unmodifiableMap(new LinkedHashMap(values));
    fields = List.copyOf(fields);
    this.opcode = opcode;
    this.values = values;
    this.fields = fields;
  }
}
