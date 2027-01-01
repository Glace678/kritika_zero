// 【模块职责】L071 房间大厅令牌吊销、队伍桥接建房与离线邀请池耗尽红队回归测试套件。
// 【上游入口与下游输出】独立 main 入口复现 RoomInviteLobbyService 三项基线缺陷并验证 L071_RoomLobbySecurityGuard 防护与正常流程。
// 【线程模型与不变量】使用确定性单调纳秒时钟，零数据库/网络依赖，覆盖异常拦截、正常对照与有界内存淘汰不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再编译并执行本类 main 方法。

package org.jfzr.redteam.fuzz;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.feature.room.RoomInviteLobbyService.View;
import org.jfzr.redteam.guards.L071_RoomLobbySecurityGuard;
import org.jfzr.redteam.guards.L071_RoomLobbySecurityGuard.Decision;

/** L071 房间大厅令牌吊销与邀请池零冲突防线回归测试。 */
public final class L071_RoomLobbySecurityTest {
  private static final Predicate<String> ANY_STAGE = stage -> stage != null && !stage.isBlank();
  private static final long BASE_NS = 10_000_000_000L;

  private L071_RoomLobbySecurityTest() {}

  public static void main(String[] args) {
    testTransferAndLockRevokesOldLeaderTokens();
    testLeaderLeaveRevokesOldLeaderTokens();
    testPartyBridgeCreateRoomDoesNotHijackExistingChatRoom();
    testOfflineGhostInviteFloodBlockedAndNormalPoolPreserved();
    testSenderRateLimitAndDisconnectCleanup();
    testBoundedMemoryAndExpirationEviction();
    testNormalRoomLifecycleEndToEnd();
    System.out.println("PASS: L071_RoomLobbySecurityTest (all security & functional cases passed)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  /** 缺陷 1a：房主移交后新房主 /room lock，复现原服务旧令牌仍可入房并验证胶囊立即拒绝 INVALID_INVITE。 */
  private static void testTransferAndLockRevokesOldLeaderTokens() {
    RoomInviteLobbyService svc = new RoomInviteLobbyService();
    L071_RoomLobbySecurityGuard guard = new L071_RoomLobbySecurityGuard();
    long now = BASE_NS;
    int oldLeader = 1001;
    int newLeader = 1002;
    int outsider = 1003;

    View created = svc.act(oldLeader, "/room create Stage01", ANY_STAGE, now);
    check("CREATED".equals(created.status()), "建房应返回 CREATED");
    long epoch1 = guard.onRoomCreated(created.code(), oldLeader, now);
    check(epoch1 == 1L, "初始房主纪元应为 1");

    View joined = svc.act(newLeader, "/room join " + created.code(), ANY_STAGE, now);
    check("JOINED".equals(joined.status()), "成员 B 加入房间应成功");

    View oldInvite = svc.issueInvite(oldLeader, outsider, now);
    check("INVITED".equals(oldInvite.status()), "旧房主签发邀请应成功");
    String staleToken = oldInvite.code();
    guard.recordIssuedToken(created.code(), staleToken, oldLeader, outsider, now);

    View transferred = svc.act(oldLeader, "/room transfer 2", ANY_STAGE, now + 10L);
    check("TRANSFERRED".equals(transferred.status()), "房主移交应成功");
    long epoch2 = guard.onLeaderTransferred(created.code(), newLeader, now + 10L);
    check(epoch2 == 2L, "移交后纪元应递增为 2");

    View locked = svc.act(newLeader, "/room lock", ANY_STAGE, now + 20L);
    check("LOCKED".equals(locked.status()), "新房主锁房应成功");

    // 胶囊校验：旧房主签发的令牌在移交锁房后必须立即返回 INVALID_INVITE
    Decision blocked = guard.consumeInviteToken(created.code(), staleToken, outsider, now + 30L);
    check(!blocked.allowed(), "移交后旧令牌必须被胶囊拒绝");
    check(
        L071_RoomLobbySecurityGuard.STATUS_INVALID_INVITE.equals(blocked.reason()),
        "旧令牌拒绝原因必须为 INVALID_INVITE，实际=" + blocked.reason());

    // 基线复现：未接线原服务仍放行旧令牌加入已锁定房间
    View baselineBypass = svc.act(outsider, "/room join " + staleToken, ANY_STAGE, now + 40L);
    check("JOINED".equals(baselineBypass.status()), "基线原服务应复现旧令牌绕过锁房缺陷");
  }

  /** 缺陷 1b：旧房主离房自动换主并锁房后，旧令牌必须同样失效。 */
  private static void testLeaderLeaveRevokesOldLeaderTokens() {
    RoomInviteLobbyService svc = new RoomInviteLobbyService();
    L071_RoomLobbySecurityGuard guard = new L071_RoomLobbySecurityGuard();
    long now = BASE_NS;
    int oldLeader = 2001;
    int successor = 2002;
    int outsider = 2003;

    View created = svc.act(oldLeader, "/room create Stage02", ANY_STAGE, now);
    guard.onRoomCreated(created.code(), oldLeader, now);
    svc.act(successor, "/room join " + created.code(), ANY_STAGE, now);

    View oldInvite = svc.issueInvite(oldLeader, outsider, now);
    String staleToken = oldInvite.code();
    guard.recordIssuedToken(created.code(), staleToken, oldLeader, outsider, now);

    View left = svc.act(oldLeader, "/room leave", ANY_STAGE, now + 10L);
    check("LEFT".equals(left.status()), "旧房主离房应成功");
    long epoch2 = guard.onLeaderLeft(created.code(), successor, now + 10L);
    check(epoch2 == 2L, "旧房主离房换主后纪元应递增为 2");

    View locked = svc.act(successor, "/room lock", ANY_STAGE, now + 20L);
    check("LOCKED".equals(locked.status()), "继任房主锁房应成功");

    Decision blocked = guard.verifyInviteToken(created.code(), staleToken, outsider, now + 30L);
    check(!blocked.allowed(), "旧房主离房后签发的旧令牌必须失效");
    check(
        L071_RoomLobbySecurityGuard.STATUS_INVALID_INVITE.equals(blocked.reason()),
        "离房换主后旧令牌应返回 INVALID_INVITE");

    View baselineBypass = svc.act(outsider, "/room join " + staleToken, ANY_STAGE, now + 40L);
    check("JOINED".equals(baselineBypass.status()), "基线原服务应复现离房换主未吊销旧令牌缺陷");
  }

  /** 缺陷 2：玩家已在聊天房时新建原生队伍，复现 ALREADY_IN_ROOM 返回旧房码并验证胶囊拒绝绑定。 */
  private static void testPartyBridgeCreateRoomDoesNotHijackExistingChatRoom() {
    RoomInviteLobbyService svc = new RoomInviteLobbyService();
    long now = BASE_NS;
    int playerA = 3001;
    int playerB = 3002;

    View chatRoom = svc.act(playerA, "/room create ChatVillage", ANY_STAGE, now);
    check("CREATED".equals(chatRoom.status()), "聊天建房应返回 CREATED");
    check(
        L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode(chatRoom.status(), chatRoom.code()),
        "CREATED 状态且房码非空应允许绑定");

    // 基线复现：玩家 A 仍在聊天房时触发 PartyState.bridgeCreateRoom 的 /room create
    View duplicate = svc.act(playerA, "/room create DungeonStage", ANY_STAGE, now + 10L);
    check("ALREADY_IN_ROOM".equals(duplicate.status()), "重复建房应返回 ALREADY_IN_ROOM");
    check(!duplicate.code().isEmpty(), "基线原服务在 ALREADY_IN_ROOM 时仍携带旧聊天房码");
    check(chatRoom.code().equals(duplicate.code()), "携带的房码为原有聊天房码");

    // 胶囊校验：ALREADY_IN_ROOM 及任何非 CREATED 状态或空码一律禁止绑定
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode(duplicate.status(), duplicate.code()),
        "ALREADY_IN_ROOM 严禁绑定到新队伍 roomCode");
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode(duplicate),
        "View 重载对 ALREADY_IN_ROOM 同样必须返回 false");
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode("RATE_LIMITED", chatRoom.code()),
        "RATE_LIMITED 状态严禁绑定");
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode("CREATED", ""),
        "空房码严禁绑定");
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode("CREATED", "   "),
        "空白房码严禁绑定");
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode("CREATED", null),
        "null 房码严禁绑定");
    check(
        !L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode(null, chatRoom.code()),
        "null 状态严禁绑定");

    // 正常对照：未处聊天房的玩家 B 建队建房返回 CREATED，允许绑定
    View freshPartyRoom = svc.act(playerB, "/room create DungeonStage", ANY_STAGE, now + 20L);
    check(
        L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode(
            freshPartyRoom.status(), freshPartyRoom.code()),
        "未在房间的玩家新建队伍房间应允许绑定");
  }

  /** 缺陷 3：256 房×16 离线目标耗尽 4,096 全局邀请池，验证胶囊 100% 拦截离线目标且不挤占正常配额。 */
  private static void testOfflineGhostInviteFloodBlockedAndNormalPoolPreserved() {
    reproduceBaselineGlobalPoolExhaustion(BASE_NS);
    verifyGuardBlocksOfflineFloodAndPreservesNormalPool(BASE_NS);
  }

  private static void reproduceBaselineGlobalPoolExhaustion(long now) {
    RoomInviteLobbyService baselineSvc = new RoomInviteLobbyService();
    int baselineIssued = 0;
    for (int roomIdx = 0; roomIdx < 256; roomIdx++) {
      int attacker = 40_000 + roomIdx;
      long t = now + (roomIdx / 200L) * Duration.ofSeconds(11).toNanos();
      View created = baselineSvc.act(attacker, "/room create StageA", ANY_STAGE, t);
      check("CREATED".equals(created.status()), "基线攻击房创建应成功 room=" + roomIdx);
      for (int slot = 0; slot < 16; slot++) {
        View inv = baselineSvc.issueInvite(attacker, 900_000 + roomIdx * 16 + slot, t);
        if ("INVITED".equals(inv.status())) {
          baselineIssued++;
        }
      }
    }
    check(baselineIssued == 4096, "基线应复现 256 房签发满 4,096 条离线幽灵邀请，实际=" + baselineIssued);
    long normalTime = now + Duration.ofSeconds(30).toNanos();
    View victimRoom = baselineSvc.act(50_001, "/room create StageA", ANY_STAGE, normalTime);
    check("CREATED".equals(victimRoom.status()), "受害者正常房间创建应成功");
    View victimDenied = baselineSvc.issueInvite(50_001, 50_002, normalTime);
    check("RATE_LIMITED".equals(victimDenied.status()), "基线全服配额耗尽后正常房间发邀应被拒绝");
  }

  private static void verifyGuardBlocksOfflineFloodAndPreservesNormalPool(long now) {
    RoomInviteLobbyService guardedSvc = new RoomInviteLobbyService();
    L071_RoomLobbySecurityGuard guard = new L071_RoomLobbySecurityGuard();
    int victimLeader = 50_001;
    int victimFriend = 50_002;
    Set<Integer> onlinePlayers = new HashSet<>(Set.of(victimLeader, victimFriend));
    IntPredicate isOnline = onlinePlayers::contains;

    int blockedGhosts = 0;
    int leakedGhosts = 0;
    for (int roomIdx = 0; roomIdx < 256; roomIdx++) {
      int attacker = 60_000 + roomIdx;
      long t = now + (roomIdx / 200L) * Duration.ofSeconds(11).toNanos();
      check("CREATED".equals(guardedSvc.act(attacker, "/room create StageA", ANY_STAGE, t).status()),
          "防护对照房创建应成功");
      for (int slot = 0; slot < 16; slot++) {
        int ghostTarget = 900_000 + roomIdx * 16 + slot;
        Decision d = guard.evaluateIssueInvite(attacker, ghostTarget, isOnline, t);
        if (!d.allowed()) {
          check(
              L071_RoomLobbySecurityGuard.STATUS_TARGET_OFFLINE.equals(d.reason()),
              "离线目标应返回 TARGET_OFFLINE");
          blockedGhosts++;
        } else {
          guardedSvc.issueInvite(attacker, ghostTarget, t);
          leakedGhosts++;
        }
      }
    }
    check(blockedGhosts == 4096 && leakedGhosts == 0, "4,096 次离线幽灵邀请必须 100% 拦截且 0 写入全局池");

    long normalTime = now + Duration.ofSeconds(30).toNanos();
    check("CREATED".equals(guardedSvc.act(victimLeader, "/room create StageA", ANY_STAGE, normalTime).status()),
        "正常玩家建房应成功");
    check(guard.canIssueInvite(victimLeader, victimFriend, isOnline, normalTime),
        "正常在线目标发邀必须被胶囊放行");
    check("INVITED".equals(guardedSvc.issueInvite(victimLeader, victimFriend, normalTime).status()),
        "正常房间邀请不应受离线洪泛影响");
  }

  /** 单发送者滑动窗速率限制、窗口恢复与断线退房清理验证。 */
  private static void testSenderRateLimitAndDisconnectCleanup() {
    long windowNs = Duration.ofSeconds(10).toNanos();
    L071_RoomLobbySecurityGuard guard =
        new L071_RoomLobbySecurityGuard(64, 64, 64, 3, windowNs, Duration.ofMinutes(2).toNanos(),
            Duration.ofMinutes(10).toNanos());
    RoomInviteLobbyService svc = new RoomInviteLobbyService();
    IntPredicate alwaysOnline = id -> id > 0;
    long now = BASE_NS;
    int leader = 7001;

    View room = svc.act(leader, "/room create StageRate", ANY_STAGE, now);
    check("CREATED".equals(room.status()), "限流测试建房应成功");

    check(guard.canIssueInvite(leader, 7002, alwaysOnline, now), "第 1 次在线邀请应放行");
    check(guard.canIssueInvite(leader, 7003, alwaysOnline, now + 1L), "第 2 次在线邀请应放行");
    check(guard.canIssueInvite(leader, 7004, alwaysOnline, now + 2L), "第 3 次在线邀请应放行");

    Decision rateLimited = guard.evaluateIssueInvite(leader, 7005, alwaysOnline, now + 3L);
    check(!rateLimited.allowed(), "第 4 次超出窗口上限必须被限流");
    check(
        L071_RoomLobbySecurityGuard.STATUS_RATE_LIMITED.equals(rateLimited.reason()),
        "限流拒绝原因应为 RATE_LIMITED");

    // 窗口过期后配额恢复
    check(
        guard.canIssueInvite(leader, 7005, alwaysOnline, now + windowNs + 1L),
        "滑动窗过期后应恢复发邀配额");

    // 断线清理：退房并清除发送者限流窗口
    View left = guard.onCharacterDisconnected(svc, leader, now + windowNs + 2L);
    check(left != null && "LEFT".equals(left.status()), "断线辅助方法应自动触发离房释放房间");
    View statusAfter = svc.act(leader, "/room status", ANY_STAGE, now + windowNs + 3L);
    check("NO_ROOM".equals(statusAfter.status()), "断线退房后角色不应再滞留原房间");
  }

  /** 胶囊内部有界上限与过期淘汰防内存泄漏验证。 */
  private static void testBoundedMemoryAndExpirationEviction() {
    long windowNs = Duration.ofSeconds(5).toNanos();
    long inviteTtlNs = Duration.ofSeconds(10).toNanos();
    long roomTtlNs = Duration.ofSeconds(20).toNanos();
    L071_RoomLobbySecurityGuard guard =
        new L071_RoomLobbySecurityGuard(32, 32, 32, 5, windowNs, inviteTtlNs, roomTtlNs);
    long now = BASE_NS;
    IntPredicate alwaysOnline = id -> true;

    for (int i = 1; i <= 400; i++) {
      String code = String.format("RM%04d", i);
      guard.onRoomCreated(code, i, now + i);
      guard.recordIssuedToken(code, "INV-TOK-" + i, i, i + 1000, now + i);
      guard.canIssueInvite(i, i + 1000, alwaysOnline, now + i);
    }
    check(guard.trackedRoomCount() <= 32, "房间纪元表必须严格受上限 32 约束");
    check(guard.trackedTokenCount() <= 32, "令牌表必须严格受上限 32 约束");
    check(guard.trackedSenderCount() <= 32, "发送者限流表必须严格受上限 32 约束");

    // 推进时钟超过全部 TTL 并触发定期驱逐
    long future = now + roomTtlNs + Duration.ofSeconds(5).toNanos();
    for (int i = 0; i < 260; i++) {
      guard.verifyInviteToken("RM0400", "INV-NONEXISTENT", 1, future + i);
    }
    check(guard.trackedRoomCount() == 0, "过期房间纪元条目应全部淘汰");
    check(guard.trackedTokenCount() == 0, "过期令牌条目应全部淘汰");
    check(guard.trackedSenderCount() == 0, "过期发送者限流窗口应全部淘汰");
  }

  /** 正常全流程对照：建房 -> 队伍绑定 -> 合法邀请 -> 移交 -> 新房主锁房并发邀 -> 入房 -> 退房。 */
  private static void testNormalRoomLifecycleEndToEnd() {
    RoomInviteLobbyService svc = new RoomInviteLobbyService();
    L071_RoomLobbySecurityGuard guard = new L071_RoomLobbySecurityGuard();
    Set<Integer> online = Set.of(8001, 8002, 8003);
    IntPredicate isOnline = online::contains;
    long now = BASE_NS;

    View created = svc.act(8001, "/room create StageMain", ANY_STAGE, now);
    check(
        L071_RoomLobbySecurityGuard.shouldBindPartyRoomCode(created),
        "正常建房应允许绑定队伍房码");
    guard.onRoomCreated(created.code(), 8001, now);

    // 1. 合法邀请 8002 加入
    check(guard.canIssueInvite(8001, 8002, isOnline, now + 10L), "合法在线邀请 8002 应放行");
    View inv1 = svc.issueInvite(8001, 8002, now + 10L);
    check("INVITED".equals(inv1.status()), "签发给 8002 的邀请应成功");
    guard.recordIssuedToken(created.code(), inv1.code(), 8001, 8002, now + 10L);

    Decision verify1 = guard.consumeInviteToken(created.code(), inv1.code(), 8002, now + 20L);
    check(verify1.allowed(), "8002 持合法令牌入房应通过核验");
    Decision replay1 = guard.consumeInviteToken(created.code(), inv1.code(), 8002, now + 21L);
    check(!replay1.allowed(), "已消费令牌重放必须拒绝");
    View join1 = svc.act(8002, "/room join " + inv1.code(), ANY_STAGE, now + 20L);
    check("JOINED".equals(join1.status()), "8002 应成功入房");

    // 2. 房主移交给 8002 并锁房，新房主签发邀请给 8003
    View transferred = svc.act(8001, "/room transfer 2", ANY_STAGE, now + 30L);
    check("TRANSFERRED".equals(transferred.status()), "移交房主应成功");
    guard.onLeaderTransferred(created.code(), 8002, now + 30L);
    View locked = svc.act(8002, "/room lock", ANY_STAGE, now + 40L);
    check("LOCKED".equals(locked.status()), "新房主锁房应成功");

    check(guard.canIssueInvite(8002, 8003, isOnline, now + 50L), "新房主邀请在线 8003 应放行");
    View inv2 = svc.issueInvite(8002, 8003, now + 50L);
    check("INVITED".equals(inv2.status()), "新房主签发邀请应成功");
    guard.recordIssuedToken(created.code(), inv2.code(), 8002, 8003, now + 50L);

    Decision verify2 = guard.consumeInviteToken(created.code(), inv2.code(), 8003, now + 60L);
    check(verify2.allowed(), "8003 持新房主令牌入房应通过核验");
    View join2 = svc.act(8003, "/room join " + inv2.code(), ANY_STAGE, now + 60L);
    check("JOINED".equals(join2.status()), "8003 应成功加入已锁房间");

    // 3. 成员依次退房，房间关闭
    check("LEFT".equals(svc.act(8001, "/room leave", ANY_STAGE, now + 70L).status()), "8001 退房成功");
    check("LEFT".equals(svc.act(8003, "/room leave", ANY_STAGE, now + 80L).status()), "8003 退房成功");
    check("LEFT".equals(svc.act(8002, "/room leave", ANY_STAGE, now + 90L).status()), "8002 退房成功");
    guard.onLeaderLeft(created.code(), 0, now + 90L);
    check(guard.currentLeaderEpoch(created.code(), now + 100L) == 0L, "空房关闭后纪元记录应清除");
  }
}
