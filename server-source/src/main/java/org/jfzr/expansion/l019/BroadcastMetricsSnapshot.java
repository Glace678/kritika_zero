// 【模块职责】承载 L019 零阻塞广播总线的无锁累计可观测指标快照。
// 【上游入口与下游输出】由 ServerPushEventBroadcaster.metricsSnapshot() 构造输出，供运维审计与回归测试读取。
// 【线程模型与不变量】不可变值对象，快照字段反映读取瞬间的 LongAdder 累计值，各计数字段非负。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整字段后同步更新 ServerPushEventBroadcaster 与 L019ServerPushEventBroadcasterTest。
package org.jfzr.expansion.l019;

public record BroadcastMetricsSnapshot(
    long attempted,
    long enqueued,
    long written,
    long skippedIneligible,
    long skippedOnLoopRecheck,
    long droppedUnwritable,
    long droppedRejected) {}
