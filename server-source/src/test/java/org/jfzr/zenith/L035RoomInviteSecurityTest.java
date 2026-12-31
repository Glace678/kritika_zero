// 【职责】验证 L035 房间邀请猜码限流、冷却恢复、目标角色一次性绑定令牌、私密锁、退房/过期核销与防建房轰炸。
// 【上下游】独立 main 入口直接驱动 RoomInviteLobbyService，断言公开命令与受控 Java API 安全契约。
// 【不变量】单线程确定性时钟推进，不依赖外部数据库或网络端口，不修改生产持久化状态。
// 【修改指南】通过 build.py 编译后运行 org.jfzr.zenith.L035RoomInviteSecurityTest 验证全部安全场景。
package org.jfzr.zenith;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;

public final class L035RoomInviteSecurityTest {
  private static final Predicate<String> ANY_STAGE = s -> true;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L035 校验失败: " + msg);
    }
  }

  private static int mapSize(RoomInviteLobbyService svc, String fieldName) throws Exception {
    Field f = RoomInviteLobbyService.class.getDeclaredField(fieldName);
    f.setAccessible(true);
    return ((Map<?, ?>) f.get(svc)).size();
  }

  private static void testJoinBruteForceRateLimitAndRecovery() {
    var svc = new RoomInviteLobbyService();
    long t = 1_000_000_000L;
    var created = svc.act(101, "/room create StageA", ANY_STAGE, t);
    check("CREATED".equals(created.status()), "房主建房应成功");
    String realCode = created.code();

    for (int i = 1; i < RoomInviteLobbyService.MAX_JOIN_FAILURES; i++) {
      var miss = svc.act(999, "/room join 22222" + (2 + i), ANY_STAGE, t + i);
      check("NOT_AVAILABLE".equals(miss.status()), "前 4 次猜码应返回 NOT_AVAILABLE，实际=" + miss.status());
    }
    var blocked = svc.act(999, "/room join 222229", ANY_STAGE, t + 10);
    check("RATE_LIMITED".equals(blocked.status()), "第 5 次错误猜码应立即触发 RATE_LIMITED");

    // 冷却期内即使提交真实有效房码，也必须在锁内直接返回 RATE_LIMITED 且不探测房间表。
    var duringCooldown = svc.act(999, "/room join " + realCode, ANY_STAGE, t + 100);
    check("RATE_LIMITED".equals(duringCooldown.status()), "冷却期内提交真实房码仍应返回 RATE_LIMITED");

    // 冷却结束后应恢复正常加入。
    long afterCooldown = t + 10 + RoomInviteLobbyService.JOIN_COOLDOWN_NS + 1;
    var recovered = svc.act(999, "/room join " + realCode, ANY_STAGE, afterCooldown);
    check("JOINED".equals(recovered.status()), "冷却结束后应恢复正常加入，实际=" + recovered.status());
  }

  private static void testTargetBoundOneTimeInviteTokenLifecycle() {
    var svc = new RoomInviteLobbyService();
    long t = 2_000_000_000L;
    var created = svc.createPrivate(101, "StageSecret", ANY_STAGE, t);
    check("CREATED".equals(created.status()), "createPrivate 应成功创建私密房");
    String roomCode = created.code();

    // 未持定向令牌直接用 6 位码加入私密房应被拒绝。
    var directAttempt = svc.act(999, "/room join " + roomCode, ANY_STAGE, t + 1);
    check("INVITE_REQUIRED".equals(directAttempt.status()),
        "私密房应拒绝公开 6 位码加入，实际=" + directAttempt.status());

    // 通过 Java API 为目标角色 202 签发一次性绑定令牌。
    var issued = svc.issueInvite(101, 202, t + 2);
    check("INVITED".equals(issued.status()) && issued.code().startsWith(RoomInviteLobbyService.INVITE_PREFIX),
        "issueInvite 应签发高熵前缀令牌");
    String token = issued.code();
    check(token.length() >= 24, "邀请令牌应具备高熵长度");

    // 跨号冒领：角色 999 截获令牌尝试加入应被拒绝。
    var hijacked = svc.act(999, "/room join " + token, ANY_STAGE, t + 3);
    check("NOT_AVAILABLE".equals(hijacked.status()), "跨号冒领应被拒绝，实际=" + hijacked.status());

    // 目标角色 202 正常使用令牌加入。
    var joined = svc.act(202, "/room join " + token, ANY_STAGE, t + 4);
    check("JOINED".equals(joined.status()) && roomCode.equals(joined.code()),
        "目标角色持有效令牌应成功加入私密房");

    // 令牌一次性核销：目标角色离房后重放旧令牌必须被拒绝。
    check("LEFT".equals(svc.act(202, "/room leave", ANY_STAGE, t + 5).status()), "角色 202 离房应成功");
    var replay = svc.act(202, "/room join " + token, ANY_STAGE, t + 6);
    check("NOT_AVAILABLE".equals(replay.status()), "已核销令牌重放必须被拒绝，实际=" + replay.status());

    // 通过命令 `/room invite <targetCharId>` 签发并验证过期拒绝。
    var cmdIssued = svc.act(101, "/room invite 203", ANY_STAGE, t + 7);
    check("INVITED".equals(cmdIssued.status()) && cmdIssued.code().startsWith(RoomInviteLobbyService.INVITE_PREFIX),
        "/room invite 命令应成功签发令牌");
    var expiredJoin = svc.act(
        203, "/room join " + cmdIssued.code(), ANY_STAGE, t + 7 + RoomInviteLobbyService.INVITE_TTL_NS + 1);
    check("NOT_AVAILABLE".equals(expiredJoin.status()), "过期令牌必须被拒绝，实际=" + expiredJoin.status());
  }

  private static void testLockToggleAndRoomCleanupDestroysTokens() throws Exception {
    var svc = new RoomInviteLobbyService();
    long t = 3_000_000_000L;
    var created = svc.act(301, "/room create StagePublic", ANY_STAGE, t);
    String code = created.code();

    // 开启私密锁后拒绝公开 6 位码加入；关闭私密锁后恢复公开加入。
    check("LOCKED".equals(svc.act(301, "/room lock", ANY_STAGE, t + 1).status()), "/room lock 应锁定房间");
    check("INVITE_REQUIRED".equals(svc.act(302, "/room join " + code, ANY_STAGE, t + 2).status()),
        "锁定后公开 6 位码应被拒绝");
    check("UNLOCKED".equals(svc.act(301, "/room lock off", ANY_STAGE, t + 3).status()),
        "/room lock off 应解除锁定");
    check("JOINED".equals(svc.act(302, "/room join " + code, ANY_STAGE, t + 4).status()),
        "解锁后公开 6 位码应可正常加入");
    check("LEADER_ONLY".equals(svc.act(302, "/room lock", ANY_STAGE, t + 5).status()),
        "非房主不可操作私密锁");

    // 房间解散时应同步销毁全部未核销令牌。
    var inv1 = svc.issueInvite(301, 303, t + 6);
    check("INVITED".equals(inv1.status()), "签发待核销令牌");
    check(mapSize(svc, "invites") == 1, "未核销令牌应为 1 条");
    svc.act(301, "/room leave", ANY_STAGE, t + 7);
    svc.act(302, "/room leave", ANY_STAGE, t + 8);
    check(mapSize(svc, "invites") == 0, "空房解散后应同步清空未核销令牌");
    check("NOT_AVAILABLE".equals(svc.act(303, "/room join " + inv1.code(), ANY_STAGE, t + 9).status()),
        "解散房间的旧令牌必须失效");

    // 房间 TTL 过期时也应同步销毁全部未核销令牌。
    var room2 = svc.createPrivate(401, "StageExpire", ANY_STAGE, t + 20);
    check("CREATED".equals(room2.status()), "创建过期验证房间");
    var inv2 = svc.issueInvite(401, 402, t + 21);
    check("INVITED".equals(inv2.status()), "签发过期房间令牌");
    long afterTtl = t + 21 + RoomInviteLobbyService.TTL + 1;
    check("NOT_AVAILABLE".equals(svc.act(402, "/room join " + inv2.code(), ANY_STAGE, afterTtl).status()),
        "房间 TTL 过期后关联令牌必须失效");
    check(mapSize(svc, "invites") == 0, "房间过期销毁后不应残留未核销令牌");
  }

  private static void testCreateFloodProtectionAndBoundedRateMaps() throws Exception {
    var svc = new RoomInviteLobbyService();
    long t = 4_000_000_000L;

    // 1. 单角色建房超频应返回 RATE_LIMITED，冷却窗口结束后恢复。
    for (int i = 0; i < RoomInviteLobbyService.MAX_CREATES_PER_WINDOW; i++) {
      var c = svc.act(501, "/room create StageLoop", ANY_STAGE, t + i * 10);
      check("CREATED".equals(c.status()), "单角色窗口内第 " + (i + 1) + " 次建房应成功");
      check("LEFT".equals(svc.act(501, "/room leave", ANY_STAGE, t + i * 10 + 1).status()), "离房应成功");
    }
    var actorLimited = svc.act(501, "/room create StageLoop", ANY_STAGE, t + 100);
    check("RATE_LIMITED".equals(actorLimited.status()), "单角色超频建房必须返回 RATE_LIMITED");
    long afterCreateWin = t + RoomInviteLobbyService.CREATE_WINDOW_NS + 200;
    check("CREATED".equals(svc.act(501, "/room create StageLoop", ANY_STAGE, afterCreateWin).status()),
        "建房冷却窗口结束后应恢复建房");

    // 2. 多角色并发建房轰炸必须在占满 MAX_ROOMS(FULL_SERVICE) 之前被 RATE_LIMITED 拦截。
    var floodSvc = new RoomInviteLobbyService();
    long ft = 5_000_000_000L;
    boolean hitRateLimit = false;
    for (int actor = 1; actor <= 2050; actor++) {
      var res = floodSvc.act(actor, "/room create StageFlood", ANY_STAGE, ft + actor);
      check(!"FULL_SERVICE".equals(res.status()), "防建房轰炸应在触发 FULL_SERVICE 前拦截");
      if ("RATE_LIMITED".equals(res.status())) {
        hitRateLimit = true;
        break;
      }
    }
    check(hitRateLimit, "多角色高频建房轰炸必须触发 RATE_LIMITED");

    // 3. 海量假角色 ID 猜码轰炸不得撑爆 joinFailures 限流表。
    for (int fakeActor = 10_000; fakeActor < 15_000; fakeActor++) {
      floodSvc.act(fakeActor, "/room join 222222", ANY_STAGE, ft + fakeActor);
    }
    int joinMapSize = mapSize(floodSvc, "joinFailures");
    check(joinMapSize <= 4096, "joinFailures 限流表必须有容量上限保护，实际=" + joinMapSize);
  }

  public static void main(String[] args) throws Exception {
    testJoinBruteForceRateLimitAndRecovery();
    testTargetBoundOneTimeInviteTokenLifecycle();
    testLockToggleAndRoomCleanupDestroysTokens();
    testCreateFloodProtectionAndBoundedRateMaps();
    System.out.println("PASS: L035RoomInviteSecurityTest");
  }
}
