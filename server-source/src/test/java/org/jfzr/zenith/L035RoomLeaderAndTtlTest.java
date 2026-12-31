// 【职责】回归验证 RoomInviteLobbyService 的非法指令不续期 TTL、空关卡谓词判空、房主独占踢人与原子移交。
// 【上下游】直接调用 RoomInviteLobbyService.act；覆盖边界状态与席位回收行为。
// 【不变量】失败请求不得刷新 TTL；非房主调用 kick/transfer 一律返回 LEADER_ONLY；回复不暴露角色/账号 ID。
// 【验证入口】编译 server-source/build.py 后运行 java org.jfzr.zenith.L035RoomLeaderAndTtlTest。
package org.jfzr.zenith;

import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;

public final class L035RoomLeaderAndTtlTest {
  private static final Predicate<String> STAGE = "Ep01Stage01"::equals;
  private static final long T0 = 1_000_000_000L;

  private static void need(boolean pass, String reason) {
    if (!pass) {
      throw new AssertionError(reason);
    }
  }

  private static void testNullKnownStagePredicate() {
    var svc = new RoomInviteLobbyService();
    var view = svc.act(202, "/room create Ep01Stage01", null, T0);
    need("UNKNOWN_STAGE".equals(view.status()), "null knownStage 应返回 UNKNOWN_STAGE，实际: " + view.status());
    need(svc.act(202, "/room status", STAGE, T0 + 1).status().equals("NO_ROOM"), "失败建房不得写入成员关系");
  }

  private static void testIllegalAndUnauthorizedCommandsDoNotExtendTtl() {
    var svc = new RoomInviteLobbyService();
    var created = svc.act(101, "/room create Ep01Stage01", STAGE, T0);
    need("CREATED".equals(created.status()), "建房应成功");
    String code = created.code();
    need("JOINED".equals(svc.act(102, "/room join " + code, STAGE, T0).status()), "成员2加入应成功");

    long nearExpiry = T0 + RoomInviteLobbyService.TTL - 1_000L;
    need("USAGE".equals(svc.act(101, "/room bogus", STAGE, nearExpiry).status()), "非法指令应返回 USAGE");
    need("USAGE".equals(svc.act(101, "/room status extra", STAGE, nearExpiry).status()), "多余参数 status 应返回 USAGE");
    need("USAGE".equals(svc.act(101, "/room ready maybe", STAGE, nearExpiry).status()), "非法 ready 参数应返回 USAGE");
    need("USAGE".equals(svc.act(101, "/room leave extra", STAGE, nearExpiry).status()), "多余参数 leave 应返回 USAGE");
    need("LEADER_ONLY".equals(svc.act(102, "/room launch", STAGE, nearExpiry).status()), "非房主 launch 应返回 LEADER_ONLY");
    need("LEADER_ONLY".equals(svc.act(102, "/room kick 1", STAGE, nearExpiry).status()), "非房主 kick 应返回 LEADER_ONLY");
    need("LEADER_ONLY".equals(svc.act(102, "/room transfer 2", STAGE, nearExpiry).status()), "非房主 transfer 应返回 LEADER_ONLY");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick 1", STAGE, nearExpiry).status()), "房主自踢应返回 INVALID_TARGET");
    need("INVALID_TARGET".equals(svc.act(101, "/room transfer 4", STAGE, nearExpiry).status()), "移交空席应返回 INVALID_TARGET");

    long pastOriginalTtl = T0 + RoomInviteLobbyService.TTL + 1L;
    var expired = svc.act(101, "/room status", STAGE, pastOriginalTtl);
    need("NO_ROOM".equals(expired.status()), "失败与越权请求不得续期 TTL，实际: " + expired.status());
  }

  private static void testValidCommandsRefreshTtl() {
    var svc = new RoomInviteLobbyService();
    var created = svc.act(101, "/room create Ep01Stage01", STAGE, T0);
    String code = created.code();
    svc.act(102, "/room join " + code, STAGE, T0);

    long t1 = T0 + RoomInviteLobbyService.TTL - 1_000L;
    need("STATUS".equals(svc.act(101, "/room status", STAGE, t1).status()), "合法 status 应成功");
    long t2 = T0 + RoomInviteLobbyService.TTL + 500L;
    need("READY_STATE".equals(svc.act(102, "/room ready on", STAGE, t2).status()), "status 续期后在原 TTL 后仍存活");

    long t3 = t2 + RoomInviteLobbyService.TTL - 1_000L;
    need("NOT_READY".equals(svc.act(101, "/room launch", STAGE, t3).status()), "房主合法 launch 鉴权通过应刷新 TTL");
    long t4 = t2 + RoomInviteLobbyService.TTL + 500L;
    need("STATUS".equals(svc.act(101, "/room status", STAGE, t4).status()), "launch 续期后房间应仍存活");
  }

  private static void testLeaderKickAndSeatReuse() {
    var svc = new RoomInviteLobbyService();
    var created = svc.act(101, "/room create Ep01Stage01", STAGE, T0);
    String code = created.code();
    svc.act(102, "/room join " + code, STAGE, T0 + 1);
    var joined3 = svc.act(103, "/room join " + code, STAGE, T0 + 2);
    long revBefore = joined3.revision();

    // 非房主任何 kick 均返回 LEADER_ONLY
    need("LEADER_ONLY".equals(svc.act(102, "/room kick 3", STAGE, T0 + 3).status()), "非房主踢人应被拒绝");
    need("LEADER_ONLY".equals(svc.act(102, "/room kick", STAGE, T0 + 3).status()), "非房主缺参踢人亦应返回 LEADER_ONLY");

    // 房主非法目标与缺参校验
    need("USAGE".equals(svc.act(101, "/room kick", STAGE, T0 + 4).status()), "缺参 kick 应返回 USAGE");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick 1", STAGE, T0 + 4).status()), "房主不能踢自己");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick 4", STAGE, T0 + 4).status()), "不能踢空席位");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick 0", STAGE, T0 + 4).status()), "席位 0 应返回 INVALID_TARGET");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick 5", STAGE, T0 + 4).status()), "席位 5 应返回 INVALID_TARGET");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick abc", STAGE, T0 + 4).status()), "非数字席位应返回 INVALID_TARGET");

    // 合法踢除 2 号席位（角色 102）
    long kickTime = T0 + RoomInviteLobbyService.TTL - 1_000L;
    var kicked = svc.act(101, "/room kick 2", STAGE, kickTime);
    need("KICKED".equals(kicked.status()), "房主踢除占座者应返回 KICKED");
    need(kicked.revision() == revBefore + 1, "成功踢除应递增 revision");
    need(kicked.seats().size() == 2, "踢除后房间应剩 2 席");
    need(kicked.seats().stream().noneMatch(s -> s.number() == 2), "2 号席位应已移除");
    need(!kicked.summary().contains("101") && !kicked.summary().contains("102"), "回复不得暴露角色 ID");

    // 被踢者立即脱离房间，且踢除空席/移交已踢席位均拒绝
    need("NO_ROOM".equals(svc.act(102, "/room status", STAGE, kickTime + 1).status()), "被踢成员查 status 必须返回 NO_ROOM");
    need("INVALID_TARGET".equals(svc.act(101, "/room kick 2", STAGE, kickTime + 2).status()), "重复踢已踢席位应返回 INVALID_TARGET");
    need("INVALID_TARGET".equals(svc.act(101, "/room transfer 2", STAGE, kickTime + 2).status()), "移交给已踢席位应返回 INVALID_TARGET");

    // 踢人成功应刷新 TTL，且空出的 2 号席位可被新玩家复用
    long afterOldTtl = T0 + RoomInviteLobbyService.TTL + 500L;
    var rejoined = svc.act(104, "/room join " + code, STAGE, afterOldTtl);
    need("JOINED".equals(rejoined.status()), "kick 续期后新玩家加入应成功");
    need(rejoined.seats().stream().anyMatch(s -> s.number() == 2), "空出的 2 号席位应被重新分配");

    // 房主离开后，剩余成员正常接任，不受已踢席位影响
    need("LEFT".equals(svc.act(101, "/room leave", STAGE, afterOldTtl + 1).status()), "房主离开应成功");
    var afterLeave = svc.act(103, "/room status", STAGE, afterOldTtl + 2);
    need("STATUS".equals(afterLeave.status()), "离开后剩余成员应可查状态");
    need(afterLeave.seats().stream().anyMatch(s -> s.number() == 3 && s.leader()), "3 号席位应按加入顺序接任房主");
  }

  private static void testAtomicLeaderTransfer() {
    var svc = new RoomInviteLobbyService();
    var created = svc.act(201, "/room create Ep01Stage01", STAGE, T0);
    String code = created.code();
    svc.act(202, "/room join " + code, STAGE, T0 + 1);
    var joined3 = svc.act(203, "/room join " + code, STAGE, T0 + 2);
    long revBefore = joined3.revision();

    // 非房主移交一律拒绝
    need("LEADER_ONLY".equals(svc.act(202, "/room transfer 3", STAGE, T0 + 3).status()), "非房主移交应返回 LEADER_ONLY");
    need("LEADER_ONLY".equals(svc.act(202, "/room transfer", STAGE, T0 + 3).status()), "非房主缺参移交应返回 LEADER_ONLY");

    // 房主移交给自己、空席位、越界席位、缺参
    need("USAGE".equals(svc.act(201, "/room transfer", STAGE, T0 + 4).status()), "缺参 transfer 应返回 USAGE");
    need("INVALID_TARGET".equals(svc.act(201, "/room transfer 1", STAGE, T0 + 4).status()), "房主不能移交给自己");
    need("INVALID_TARGET".equals(svc.act(201, "/room transfer 4", STAGE, T0 + 4).status()), "不能移交给空席位");
    need("INVALID_TARGET".equals(svc.act(201, "/room transfer 0", STAGE, T0 + 4).status()), "越界席位 0 应返回 INVALID_TARGET");
    need("INVALID_TARGET".equals(svc.act(201, "/room transfer 5", STAGE, T0 + 4).status()), "越界席位 5 应返回 INVALID_TARGET");

    // 原子移交给 3 号席位（角色 203）
    long transferTime = T0 + RoomInviteLobbyService.TTL - 1_000L;
    var transferred = svc.act(201, "/room transfer 3", STAGE, transferTime);
    need("TRANSFERRED".equals(transferred.status()), "房主移交应返回 TRANSFERRED");
    need(transferred.revision() == revBefore + 1, "成功移交应递增 revision");
    need(transferred.seats().stream().anyMatch(s -> s.number() == 3 && s.leader()), "3 号席位应成为新房主");
    need(transferred.seats().stream().anyMatch(s -> s.number() == 1 && !s.leader()), "原 1 号房主应立即失去房主标记");
    need(!transferred.summary().contains("201") && !transferred.summary().contains("203"), "移交回复不得暴露角色 ID");

    // 原房主立即失去特权
    long afterOldTtl = T0 + RoomInviteLobbyService.TTL + 500L;
    need("LEADER_ONLY".equals(svc.act(201, "/room kick 2", STAGE, afterOldTtl).status()), "原房主踢人必须被拒");
    need("LEADER_ONLY".equals(svc.act(201, "/room transfer 1", STAGE, afterOldTtl).status()), "原房主不得反向抢回房主");
    need("LEADER_ONLY".equals(svc.act(201, "/room launch", STAGE, afterOldTtl).status()), "原房主不得发起 launch");

    // 新房主拥有完整权限（且 transfer 已刷新 TTL）
    var kickOldLeader = svc.act(203, "/room kick 1", STAGE, afterOldTtl + 1);
    need("KICKED".equals(kickOldLeader.status()), "新房主应可踢除原房主");
    need("NO_ROOM".equals(svc.act(201, "/room status", STAGE, afterOldTtl + 2).status()), "被新房主踢除后原房主应返回 NO_ROOM");
  }

  public static void main(String[] args) {
    testNullKnownStagePredicate();
    testIllegalAndUnauthorizedCommandsDoNotExtendTtl();
    testValidCommandsRefreshTtl();
    testLeaderKickAndSeatReuse();
    testAtomicLeaderTransfer();
    System.out.println("L035RoomLeaderAndTtlTest PASSED");
  }
}
