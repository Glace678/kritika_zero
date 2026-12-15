/*
 * 【模块职责】表示旧写法跳过空 Buff 区段后的下一序号位置。
 * 【上游入口与下游输出】这是单字段历史类型，当前验证走 NpcSpawnCodec 的两类原生生成帧。
 * 【线程模型与不变量】不移动实际游标、不分配房间角色序号，记录值由调用者解释。
 * 【安全修改指南（供人类与轻量 AI 阅读）】若准备复用，先核对真实布局并跑 UniversalStageRegression，别据名称猜偏移。
 */
package org.jfzr.protocol;

public record NpcSpawnCodec$EmptyBuffs(int nextSerial) {}
