/*
 * 【模块职责】携带消耗品处理需要的当前和上限 HP、MP。
 * 【上游入口与下游输出】ConsumableResourceSync 生成该记录，ReviveSync 构造复活投影。
 * 【线程模型与不变量】四个 double 值随不可变记录传递，无连接、线程锁或字段钳制。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试当前值与最大值的顺序；记录本身不判定能否使用道具。
 */
package org.jfzr.data.dao;

public record ConsumableUseDao$Resources(double hp, double mp, double maxHp, double maxMp) {}
