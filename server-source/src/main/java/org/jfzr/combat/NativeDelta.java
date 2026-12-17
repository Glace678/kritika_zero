// 【模块职责】解析 StatusDeltaInfo 数值与文本映射，保留加算、乘算和按等级选择的原标记。
// 【上游入口与下游输出】由 BlessingSdb 核验生产效果；只有经过独立规则校验的增量才可应用。
// 【线程模型与不变量】不可变配置，拒绝跨键、重复键和非有限值；未支持的类型绝不按普通加法处理。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增增量种类需同时覆盖原始二进制、XML、属性面板和伤害回归。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.util.Map;

record NativeDelta(String id, String type, String scope, Map<String, String> tags,
    Map<String, Double> values, int used) {
  static NativeDelta decode(ByteBuffer source, int key) {
    var reader = new NativeEffectReader(source);
    String name = reader.id(key);
    String kind = reader.wide();
    String mode = reader.wide();
    var strings = reader.dictionary(reader::wide, reader::wide);
    var numbers = reader.dictionary(reader::wide, reader::precise);
    return new NativeDelta(name, kind, mode, strings, numbers, reader.finish());
  }
}
