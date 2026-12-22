/* 【模块职责】定义仅用于阶段诊断的旧格式与开发上行诊断名称及其现有分派备注。
 * 【上游入口与下游输出】ClientUplinkTable 冻结合并；不替代房间或角色的正式处理器。
 * 【线程模型与不变量】定义只读；顺序编号保留原目录遍历顺序。
 * 【安全修改指南】只在有对应处理路径证据时修改去向或备注。
 */

package org.jfzr.protocol;

import java.util.List;

final class DiagnosticUplinkDefinitions {
  static final List<UplinkDefinition> ROWS = List.of(
      new UplinkDefinition(17, 0x66DC, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "53B: u32 serial + u32 idx + u32 hash + f32x4 + ...；移动/朝向同步，官方广播给他人"),
      new UplinkDefinition(18, 0xB308, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "16B: u32 serial + u32 2 + u32 hash + u32；动作/状态同步"),
      new UplinkDefinition(19, 0x09DA, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "17B: u32 serial + u32 hash + wstr(如 3\"-1\") + ...；状态变更(ChangeStatus)"),
      new UplinkDefinition(20, 0x1379, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "27B: u32 serial + f32 x + f32 y + f32 z + f32x2；位置上报"),
      new UplinkDefinition(21, 0x3EEC, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "60B: u32 serial + u32 0x79 + u32 hash + f32xN；技能动作同步(SkillActionSync)"),
      new UplinkDefinition(22, 0x1E82, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "263B: u32 magic 0xCE8E35FB + u32 count + count x 记录；战斗同步"),
      new UplinkDefinition(23, 0x1699, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "7B: u32 serial + u24；actor 通知"),
      new UplinkDefinition(24, 0x7171, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "23B: u32 serial + u32 2 + u32 hash + f32 x2；状态增量(StartStatusDelta)"),
      new UplinkDefinition(25, 0x00F1, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "11B: u32 serial + u32 4 + u24；serial 级通知"),
      new UplinkDefinition(26, 0x2CCA, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "85B: u32 magic 0x393C9441 + u32 count + u32 hash + serial x3 + ...；批量(3 actor)"),
      new UplinkDefinition(27, 0x8D5C, ClientUplinkTable.RECORD,
          "(无名/结构还原)",
          "Stage-load telemetry; GameHandler also routes this opcode to the stage-loaded acknowledgement."),
      new UplinkDefinition(252, 0x084B, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::UiMemoryProfile",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(253, 0x0BE1, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::TotalMemoryProfile",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(254, 0x0C98, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::Cheat",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(255, 0x1659, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::LuaAndSoundMemoryProfile",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(256, 0x1CDE, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::FileBufferMemoryProfile",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(257, 0x55C3, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::RequestWatchMode",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(258, 0x88D2, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::CheatOptionList",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(259, 0xB0DA, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::CheatCommandList",
          "P12 dev_env_telemetry"),
      new UplinkDefinition(260, 0xC323, ClientUplinkTable.RECORD,
          "ToServer::DevEnvSystem::CacheMemoryProfile",
          "P12 dev_env_telemetry"));

  private DiagnosticUplinkDefinitions() {}
}
