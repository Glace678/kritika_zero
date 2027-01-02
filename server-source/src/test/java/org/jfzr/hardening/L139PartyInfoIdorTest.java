// 【模块职责】验证 onPartyInfo / getPartyInfoFor 的成员与招募可见性鉴权，以及跨队只读查询零写副作用。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 线协议与直调查询，断言回包、断线保留及 profileResolver 调用次数。
// 【线程模型与不变量】单线程隔离夹具配合可控时钟；队外查询不得泄露私密/副本队详情，也不得触发断线驱逐或外部档案查询。
// 【修改后的验证入口】编译 server.jar 后运行 org.jfzr.hardening.L139PartyInfoIdorTest 与 L139WireSerialAndBoundsTest。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L139PartyInfoIdorTest {
  private static final long GRACE_MS = 120_000L;

  public static void main(String[] args) {
    testOutsiderRejectedForPrivateAndInDungeonParties();
    testOutsiderQueryHasZeroSideEffectsOnDisconnectAndProfileResolver();
    testMemberInviteeAndPublicRecruitingQueriesSucceed();
    testInactiveOrUnauthenticatedSessionRejected();
    System.out.println("PASS: L139PartyInfoIdorTest (all 4 cases)");
  }

  private record Env(
      SessionManager sessions,
      PartyRuntimeService parties,
      Map<Integer, List<Packet>> rx,
      AtomicInteger profileCalls,
      AtomicLong clockNs,
      AtomicLong clockMs) {
    void advanceMs(long deltaMs) {
      clockMs.addAndGet(deltaMs);
      clockNs.addAndGet(deltaMs * 1_000_000L);
    }
  }

  private static Env createEnv() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicInteger profileCalls = new AtomicInteger();
    AtomicLong clockMs = new AtomicLong(10_000L);
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(),
        null,
        null,
        null,
        GRACE_MS,
        clockNs::get,
        clockMs::get,
        s -> {
          profileCalls.incrementAndGet();
          return new MemberProfile(
              s.account(), 1, 60, 1200L, 1200L, 600, 600, 100L, 10, 5, 100, 0, false);
        });
    return new Env(sm, parties, rx, profileCalls, clockNs, clockMs);
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.revoke();
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private static Packet buildPartyInfoReq(int partySerial) {
    return new Packet(
        PartyModels.OP_C2S_REQUEST_PARTY_INFO,
        new PacketWriter().u32(partySerial).toByteArray());
  }

  private static void assertEmptyPartyInfoPacket(List<Packet> packets, String ctx) {
    check(packets != null && !packets.isEmpty(), ctx + ": 预期收到 OP_S2C_PARTY_INFO_RESULT 回包");
    Packet pkt = packets.stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_PARTY_INFO_RESULT)
        .findFirst()
        .orElse(null);
    check(pkt != null, ctx + ": 缺少 OP_S2C_PARTY_INFO_RESULT 回包");
    PacketReader r = new PacketReader(pkt.body());
    r.u16();
    r.u16();
    int serial = (int) r.u32();
    String title = PartyModels.readWString(r);
    String region = PartyModels.readWString(r);
    String stageId = PartyModels.readWString(r);
    String diff = PartyModels.readWString(r);
    int count = (int) r.u32();
    r.u32();
    int isMyParty = r.u8();
    check(serial == 0 && title.isEmpty() && region.isEmpty() && stageId.isEmpty()
            && "0".equals(diff) && count == 0 && isMyParty == 0,
        ctx + ": 被拒回包应为空队伍帧，实际 serial=" + serial + " title=" + title + " count=" + count);
  }

  private static void assertNonEmptyPartyInfoPacket(
      List<Packet> packets, int expectedSerial, String expectedTitle, boolean expectedMine, String ctx) {
    check(packets != null && !packets.isEmpty(), ctx + ": 预期收到 OP_S2C_PARTY_INFO_RESULT 回包");
    Packet pkt = packets.stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_PARTY_INFO_RESULT)
        .findFirst()
        .orElse(null);
    check(pkt != null, ctx + ": 缺少 OP_S2C_PARTY_INFO_RESULT 回包");
    PacketReader r = new PacketReader(pkt.body());
    r.u16();
    r.u16();
    int serial = (int) r.u32();
    String title = PartyModels.readWString(r);
    PartyModels.readWString(r);
    PartyModels.readWString(r);
    PartyModels.readWString(r);
    int count = (int) r.u32();
    r.u32();
    int isMyParty = r.u8();
    check(serial == expectedSerial && expectedTitle.equals(title) && count > 0
            && isMyParty == (expectedMine ? 1 : 0),
        ctx + ": 合法回包字段不匹配 serial=" + serial + " title=" + title + " mine=" + isMyParty);
  }

  private static void testOutsiderRejectedForPrivateAndInDungeonParties() {
    Env env = createEnv();
    Session alice = makeSession(env.sessions, 1, "Alice");
    Session bob = makeSession(env.sessions, 2, "Bob");
    Session outsider = makeSession(env.sessions, 3, "Eve");

    // 1) 私密（带密码）队伍
    var privRes = env.parties.createParty(alice, "SecretRoom", "TownA", 101, "TownA", 2, 4, "pw123", false);
    check(privRes.status() == Status.OK, "创建私密队伍应成功");
    int privSerial = privRes.party().partySerial();

    env.rx.clear();
    env.profileCalls.set(0);
    check(env.parties.getPartyInfoFor(outsider, privSerial) == null, "队外直调私密队伍应返回 null");
    check(env.parties.handle(outsider, buildPartyInfoReq(privSerial)), "线协议应处理私密队伍查询帧");
    assertEmptyPartyInfoPacket(env.rx.get(3), "私密队伍队外查询");
    check(env.profileCalls.get() == 0, "私密队伍被拒查询不得触发 profileResolver");

    // 2) 公开（无密码）但已进入副本的队伍
    var pubRes = env.parties.createParty(bob, "DungeonRun", "TownA", 101, "TownA", 2, 4, "", true);
    check(pubRes.status() == Status.OK, "创建公开队伍应成功");
    int runSerial = pubRes.party().partySerial();
    check(env.parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(env.parties.startEnterWaiting(bob, 1).status() == Status.OK, "Bob 进入副本");
    check(env.parties.dungeonSync().hasActiveRun(runSerial), "队伍应处于副本中");

    env.rx.clear();
    env.profileCalls.set(0);
    check(env.parties.getPartyInfoFor(outsider, runSerial) == null, "队外直调副本中公开队伍应返回 null");
    check(env.parties.handle(outsider, buildPartyInfoReq(runSerial)), "线协议应处理副本中队伍查询帧");
    assertEmptyPartyInfoPacket(env.rx.get(3), "副本中公开队伍队外查询");
    check(env.profileCalls.get() == 0, "副本中队伍被拒查询不得触发 profileResolver");
  }

  private static void testOutsiderQueryHasZeroSideEffectsOnDisconnectAndProfileResolver() {
    Env env = createEnv();
    Session alice = makeSession(env.sessions, 1, "Alice");
    Session bob = makeSession(env.sessions, 2, "Bob");
    Session outsider = makeSession(env.sessions, 3, "Eve");

    int serial = env.parties.createParty(alice, "RaidParty", "TownA", 101, "TownA", 2, 4, "", true)
        .party().partySerial();
    check(env.parties.invite(alice, "Bob").status() == Status.OK, "邀请 Bob");
    check(env.parties.respondInvite(bob, 0).status() == Status.OK, "Bob 入队");
    check(env.parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(env.parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(env.parties.startEnterWaiting(alice, 1).status() == Status.OK, "进入副本");

    // Bob 断线并超过宽限期，尚未调用维护或本队查询
    dropSession(env.sessions, bob);
    env.parties.onDisconnect(bob);
    env.advanceMs(GRACE_MS + 5_000L);
    env.rx.clear();
    env.profileCalls.set(0);

    // 队外角色通过线协议探测他人队伍：应被拒，且不得驱逐 Bob、不得广播 LEAVE、不得调用 profileResolver
    check(env.parties.handle(outsider, buildPartyInfoReq(serial)), "线协议处理队外探测");
    assertEmptyPartyInfoPacket(env.rx.get(3), "队外探测副本队");
    check(env.profileCalls.get() == 0, "队外探测不得触发 profileResolver");
    check(env.parties.dungeonSync().disconnectedMembers(serial).containsKey(2),
        "队外探测不得驱逐他人队伍已超时断线成员");
    check(env.rx.getOrDefault(1, List.of()).stream()
            .noneMatch(p -> p.opcode() == PartyModels.OP_S2C_LEAVE),
        "队外探测不得向目标队伍广播 OP_S2C_LEAVE");

    // 本队成员 Alice 查询：应正常返回，并触发本队断线驱逐与 profileResolver 刷新
    env.rx.clear();
    PartySnapshot memberSnap = env.parties.getPartyInfoFor(alice, serial);
    check(memberSnap != null && memberSnap.members().size() == 1,
        "本队成员查询应触发本队超时断线清理并返回最新快照");
    check(env.profileCalls.get() > 0, "本队成员查询应正常触发 profileResolver 刷新");
    check(!env.parties.dungeonSync().disconnectedMembers(serial).containsKey(2),
        "本队成员查询后超时断线成员应被清理");
  }

  private static void testMemberInviteeAndPublicRecruitingQueriesSucceed() {
    Env env = createEnv();
    Session alice = makeSession(env.sessions, 1, "Alice");
    Session bob = makeSession(env.sessions, 2, "Bob");
    Session carol = makeSession(env.sessions, 3, "Carol");

    // 1) 公开招募队伍：队外角色可正常查询且保持纯只读（不调用 profileResolver）
    int pubSerial = env.parties.createParty(alice, "OpenRecruit", "TownA", 101, "TownA", 1, 4, "", true)
        .party().partySerial();
    env.rx.clear();
    env.profileCalls.set(0);
    check(env.parties.handle(carol, buildPartyInfoReq(pubSerial)), "队外查询公开招募队");
    assertNonEmptyPartyInfoPacket(env.rx.get(3), pubSerial, "OpenRecruit", false, "公开招募队外查询");
    check(env.profileCalls.get() == 0, "公开招募队外查询必须保持纯只读，不触发 profileResolver");

    // 2) 本队成员查询：正常返回且 isMyParty=true，并可触发本队 profileResolver
    env.rx.clear();
    env.profileCalls.set(0);
    check(env.parties.handle(alice, buildPartyInfoReq(pubSerial)), "本队成员线协议查询");
    assertNonEmptyPartyInfoPacket(env.rx.get(1), pubSerial, "OpenRecruit", true, "本队成员查询");
    check(env.profileCalls.get() > 0, "本队成员查询应正常刷新成员档案");

    // 3) 私密队伍 + 有效受邀者：受邀期间可只读查看，邀请过期后拒绝
    int privSerial = env.parties.createParty(bob, "VipOnly", "TownA", 101, "TownA", 2, 4, "secret", false)
        .party().partySerial();
    check(env.parties.invite(bob, "Carol").status() == Status.OK, "Bob 邀请 Carol");
    env.rx.clear();
    env.profileCalls.set(0);
    check(env.parties.handle(carol, buildPartyInfoReq(privSerial)), "有效受邀者查询私密队伍");
    assertNonEmptyPartyInfoPacket(env.rx.get(3), privSerial, "VipOnly", false, "有效受邀者查看私密队");
    check(env.profileCalls.get() == 0, "有效受邀者查询必须保持纯只读，不触发 profileResolver");

    // 推进时钟使邀请过期
    env.advanceMs((PartyModels.INVITE_TTL_NS / 1_000_000L) + 1_000L);
    env.rx.clear();
    check(env.parties.getPartyInfoFor(carol, privSerial) == null, "邀请过期后直调私密队伍应被拒");
    check(env.parties.handle(carol, buildPartyInfoReq(privSerial)), "邀请过期后线协议查询私密队伍");
    assertEmptyPartyInfoPacket(env.rx.get(3), "邀请过期后查询私密队");
    check(env.profileCalls.get() == 0, "邀请过期后被拒查询不得触发 profileResolver");
  }

  private static void testInactiveOrUnauthenticatedSessionRejected() {
    Env env = createEnv();
    Session alice = makeSession(env.sessions, 1, "Alice");
    int pubSerial = env.parties.createParty(alice, "OpenTown", "TownA", 101, "TownA", 1, 4, "", true)
        .party().partySerial();

    Session unauth = new Session("s-unauth", new EmbeddedChannel(), Stage.GATEWAY);
    unauth.account("Guest");
    unauth.characterId(0);

    Session revoked = makeSession(env.sessions, 9, "Revoked");
    revoked.revoke();

    env.profileCalls.set(0);
    check(env.parties.getPartyInfoFor(null, pubSerial) == null, "null 会话应被拒");
    check(env.parties.getPartyInfoFor(unauth, pubSerial) == null, "未登录会话应被拒");
    check(env.parties.getPartyInfoFor(revoked, pubSerial) == null, "已吊销会话应被拒");
    check(env.parties.getPartyInfoFor(alice, 0) == null, "非正整数 partySerial 应被拒");
    check(env.profileCalls.get() == 0, "非法会话与非法序号查询不得触发 profileResolver");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
