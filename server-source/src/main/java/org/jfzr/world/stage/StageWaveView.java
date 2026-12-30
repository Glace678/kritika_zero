// 【模块职责】保存同一次关卡进入的不可变波次归属和清图快照。
// 【上游入口与下游输出】StageWaveRuntime 在事件循环中发布；结算和传送判断只读快照。
// 【线程模型与不变量】引用指向同一房间、角色、难度及进入代次，既有归属条件保持不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试同一场景正常重进与多批刷新；不要在读取快照时申请锁或查库。

package org.jfzr.world.stage;

import java.util.List;
import java.util.Set;
import org.jfzr.session.Session;

final class StageWaveView {
  private StageWaveView() {}

  record Binding(
      Session owner, int character, int player, String run, int difficulty, long entry, String stage,
      String sector, StageGraph definition, long started) {
    boolean matches(Session session) {
      return owner == session && character == session.characterId() && !session.villageEntry()
          && player == session.playerSerial() && run.equals(session.dungeonRunId())
          && difficulty == session.dungeonDifficulty()
          && entry == session.stageRoom().combat().sectorEntryGeneration() && stage.equals(session.currentStage())
          && sector.equals(session.combatSector());
    }
  }

  record ClearSnapshot(
      Binding binding,
      List<StageWaveEngine.Front> fronts,
      Set<String> scripted,
      boolean waiting,
      int remainingLocations) {
    boolean guarded() {
      var graph = binding.definition();
      return waiting || remainingLocations > 0 || !fronts.isEmpty()
          || !graph.defendedObjects().isEmpty() || graph.fatalPlayerDeaths() > 0
          || graph.sectorDeadlines().containsKey(binding.sector());
    }
  }
}
