/*
 * 【模块职责】声明旧任务布局遍历器的字段回调接口。
 * 【上游入口与下游输出】旧 $Wire 的对象和数组遍历调用 apply；不是现行业务处理器。
 * 【线程模型与不变量】回调只推进传入的单包游标，不能当任务授权或结算。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改接口先核对 $Wire 调用，随后独立 javac 并跑 QuestGuideWire。
 */
package org.jfzr.protocol;

@FunctionalInterface
interface QuestStateNativeCodec$Structure {
  void apply(QuestStateNativeCodec$Wire questStateNativeCodecWire);
}
