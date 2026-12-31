// 【模块职责】统一断线生命周期防御胶囊，按序、幂等且异常隔离地清理五类全局会话与玩法状态。
// 【上游入口与下游输出】供断线路由单行挂载调用；依次清理观战大厅、Buff调度、组队副本、无尽裂隙与房间邀请。
// 【线程模型与不变量】无状态工具类；各子服务自身加锁，单步异常仅记日志与错误清单，不阻断后续清理且支持重复调用。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更步骤或判定条件后须执行 L100_DisconnectLifecycleGuardTest 与 LongRunHeapThreadFdLeakSoakTest。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Self-contained disconnect lifecycle defense capsule for L100 state-retention findings.
 *
 * <p>Cleans up five global/service registries in a fixed, idempotent, exception-isolated order:
 * StageLobbyStateStore, BuffTickScheduler, PartyDungeonSync, EndlessRiftSessionService, and
 * RoomInviteLobbyService.
 */
public final class L100_DisconnectLifecycleGuard {
  private static final Logger log = LoggerFactory.getLogger(L100_DisconnectLifecycleGuard.class);

  private L100_DisconnectLifecycleGuard() {}

  public record CleanupReport(
      int characterId,
      int playerSerial,
      int partySerial,
      boolean stageLobbyCleaned,
      boolean buffSchedulerCleaned,
      boolean dungeonRunEnded,
      boolean endlessRiftCleaned,
      boolean roomLobbyCleaned,
      List<String> errors) {
    public boolean hasErrors() {
      return !errors.isEmpty();
    }
  }

  public static CleanupReport cleanupOnDisconnect(
      Session session,
      BuffTickScheduler buffScheduler,
      PartyDungeonSync dungeonSync,
      int partySerial,
      EndlessRiftSessionService endlessRift,
      RoomInviteLobbyService roomLobby,
      long nowMs) {
    int charId = session != null ? session.characterId() : 0;
    int playerSerial = session != null ? session.playerSerial() : 0;
    List<String> errors = new ArrayList<>();

    boolean stageLobbyCleaned = cleanStageLobby(charId, errors);
    boolean buffCleaned = cleanBuffScheduler(buffScheduler, playerSerial, errors);
    boolean dungeonEnded = cleanDungeonRun(dungeonSync, partySerial, errors);
    boolean riftCleaned = cleanEndlessRift(endlessRift, charId, errors);
    boolean roomCleaned = cleanRoomLobby(roomLobby, charId, nowMs, errors);

    return new CleanupReport(
        charId,
        playerSerial,
        partySerial,
        stageLobbyCleaned,
        buffCleaned,
        dungeonEnded,
        riftCleaned,
        roomCleaned,
        List.copyOf(errors));
  }

  private static boolean cleanStageLobby(int charId, List<String> errors) {
    if (charId <= 0) {
      return false;
    }
    try {
      StageLobbyStateStore.forgetSession(charId);
      return true;
    } catch (RuntimeException ex) {
      recordError("stage_lobby", charId, ex, errors);
      return false;
    }
  }

  private static boolean cleanBuffScheduler(
      BuffTickScheduler buffScheduler, int playerSerial, List<String> errors) {
    if (buffScheduler == null || playerSerial <= 0) {
      return false;
    }
    try {
      buffScheduler.removeActor(playerSerial);
      return true;
    } catch (RuntimeException ex) {
      recordError("buff_scheduler", playerSerial, ex, errors);
      return false;
    }
  }

  private static boolean cleanDungeonRun(
      PartyDungeonSync dungeonSync, int partySerial, List<String> errors) {
    if (dungeonSync == null || partySerial <= 0) {
      return false;
    }
    try {
      PartyDungeonSync.RunSnapshot snap = dungeonSync.snapshot(partySerial);
      if (snap == null) {
        return false;
      }
      if (!snap.completed() && !snap.memberVitals().isEmpty()) {
        return false;
      }
      dungeonSync.endRun(partySerial);
      return true;
    } catch (RuntimeException ex) {
      recordError("party_dungeon", partySerial, ex, errors);
      return false;
    }
  }

  private static boolean cleanEndlessRift(
      EndlessRiftSessionService endlessRift, int charId, List<String> errors) {
    if (endlessRift == null || charId <= 0) {
      return false;
    }
    try {
      endlessRift.disconnectSession(charId);
      return true;
    } catch (RuntimeException ex) {
      recordError("endless_rift", charId, ex, errors);
      return false;
    }
  }

  private static boolean cleanRoomLobby(
      RoomInviteLobbyService roomLobby, int charId, long nowMs, List<String> errors) {
    if (roomLobby == null || charId <= 0) {
      return false;
    }
    try {
      roomLobby.act(charId, "/room leave", ignored -> true, nowMs);
      return true;
    } catch (RuntimeException ex) {
      recordError("room_lobby", charId, ex, errors);
      return false;
    }
  }

  private static void recordError(
      String step, int key, RuntimeException ex, List<String> errors) {
    String detail = step + "(" + key + "): " + ex.getClass().getSimpleName() + ": " + ex.getMessage();
    errors.add(detail);
    log.warn("[L100Guard] disconnect cleanup failed step={} key={} error={}", step, key, ex.getMessage());
  }
}
