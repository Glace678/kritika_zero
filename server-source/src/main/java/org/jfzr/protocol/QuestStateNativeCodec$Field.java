/*
 * 【模块职责】保存旧任务解码字段的名字、类型、偏移、字节数及值。
 * 【上游入口与下游输出】旧 $Wire 记录读到的字段；现原生任务路由使用 NativeWireCodec.Field。
 * 【线程模型与不变量】只记录包内元数据，不改变游标，本类型不验证字段来源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改结构先复查 $Wire 的记录点，跑 javac 与 QuestGuideWire。
 */
package org.jfzr.protocol;

public record QuestStateNativeCodec$Field(
    String name, String type, int offset, int bytes, Object value) {}
