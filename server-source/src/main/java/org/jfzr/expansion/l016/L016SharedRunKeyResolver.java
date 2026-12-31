// 【模块职责】统一解析组队副本共享运行键（party:<serial>:<runId>）与单人回退运行键（solo:<dungeonRunId>）。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 调用，只读查询 PartyRuntimeService 与 Session 状态。
// 【线程模型与不变量】无状态纯只读解析器，不修改 PartyState 或 Session 任何可变字段，可在任意线程安全调用。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更键格式需同步核对 L016PartyConcurrentLootTest 与账本主键兼容。

package org.jfzr.expansion.l016;

import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.session.Session;

/** Resolves the authoritative shared dungeon run key for party or solo secret-room operations. */
public final class L016SharedRunKeyResolver {
  public record ResolvedRunKey(
      String sharedRunKey,
      boolean partyMode,
      int partySerial,
      String runId,
      String stageId,
      String sectorId) {}

  private L016SharedRunKeyResolver() {}

  public static String partyRunKey(int partySerial, String runId) {
    return "party:" + partySerial + ":" + runId;
  }

  public static String soloRunKey(String dungeonRunId) {
    return "solo:" + dungeonRunId;
  }

  public static ResolvedRunKey resolve(PartyRuntimeService partyService, Session session) {
    if (session == null || session.isRevoked() || session.characterId() <= 0) {
      return null;
    }
    ResolvedRunKey partyKey = resolvePartyRun(partyService, session.characterId());
    if (partyKey != null) {
      return partyKey;
    }
    return resolveSoloRun(session);
  }

  private static ResolvedRunKey resolvePartyRun(
      PartyRuntimeService partyService, int characterId) {
    if (partyService == null) {
      return null;
    }
    PartyModels.PartySnapshot party = partyService.getMyPartyInfo(characterId);
    if (party == null) {
      return null;
    }
    PartyDungeonSync sync = partyService.dungeonSync();
    if (sync == null) {
      return null;
    }
    PartyDungeonSync.RunSnapshot snap = sync.snapshot(party.partySerial());
    if (snap == null || snap.completed() || snap.runId() == null || snap.runId().isBlank()) {
      return null;
    }
    return new ResolvedRunKey(
        partyRunKey(party.partySerial(), snap.runId()),
        true,
        party.partySerial(),
        snap.runId(),
        snap.stageId() == null ? "" : snap.stageId(),
        snap.sectorId() == null ? "" : snap.sectorId());
  }

  private static ResolvedRunKey resolveSoloRun(Session session) {
    String soloRunId = session.dungeonRunId();
    if (soloRunId == null || soloRunId.isBlank()) {
      return null;
    }
    String stage = session.currentStage();
    String sector = session.combatSector();
    return new ResolvedRunKey(
        soloRunKey(soloRunId),
        false,
        0,
        soloRunId,
        stage == null ? "" : stage,
        sector == null ? "" : sector);
  }
}
