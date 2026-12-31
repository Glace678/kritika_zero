// 【模块职责】验证 changePartyInfo 正整数 partySerial 强校验与 PartyWireDispatcher.tryReadWString 长度上限。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 直调与线协议分派，断言返回状态、回包及队伍状态不变。
// 【线程模型与不变量】单线程隔离夹具；异常输入不得修改既有队伍状态，超长 WString 在解包层静默拒绝且不抛异常。
// 【修改后的验证入口】编译 server.jar 后运行 org.jfzr.hardening.L139WireSerialAndBoundsTest 与 PartyLimitsAndFrameBudgetRegression。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L139WireSerialAndBoundsTest {
  public static void main(String[] args) {
    testDirectChangePartyInfoRejectsNonPositiveAndForeignSerial();
    testWireChangePartyInfoRejectsNonPositiveAndForeignSerial();
    testWireOversizedWStringRejectedAtDecodeLayer();
    System.out.println("PASS: L139WireSerialAndBoundsTest");
  }

  private record Fixture(
      PartyRuntimeService parties,
      Map<Integer, List<Packet>> rx,
      Session alice,
      Session bob,
      Session carol,
      int serialA,
      int serialB) {}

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

  private static Fixture createTwoPartiesFixture() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 1, "Alice");
    Session bob = makeSession(sessions, 2, "Bob");
    Session carol = makeSession(sessions, 3, "Carol");
    var resA = parties.createParty(alice, "AliceInit", "TownA", 101, "TownA", 1, 4, "", false);
    var resB = parties.createParty(bob, "BobInit", "TownA", 101, "TownA", 1, 4, "", false);
    check(resA.status() == Status.OK && resB.status() == Status.OK, "基线建队应成功");
    rx.clear();
    return new Fixture(
        parties, rx, alice, bob, carol, resA.party().partySerial(), resB.party().partySerial());
  }

  private static void testDirectChangePartyInfoRejectsNonPositiveAndForeignSerial() {
    Fixture f = createTwoPartiesFixture();
    int[] rejectedSerials = new int[] {0, -1, -999, f.serialB};
    for (int badSerial : rejectedSerials) {
      f.rx.clear();
      var res = f.parties.changePartyInfo(
          f.alice, badSerial, "Tampered", "TownB", 102, 2, 4, "pw", true);
      check(res.status() == Status.PARTY_NOT_FOUND && res.code() == 1
              && "PARTY_NOT_FOUND".equals(res.message()),
          "直调 changePartyInfo 应拒绝非法 partySerial=" + badSerial);
      assertResultBlock(
          f.rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 1, "PARTY_NOT_FOUND");
      check("AliceInit".equals(f.parties.getPartyInfo(f.serialA).title()),
          "被拒绝的直调不得修改己方队伍标题");
      check("BobInit".equals(f.parties.getPartyInfo(f.serialB).title()),
          "被拒绝的直调不得修改他人队伍标题");
    }

    f.rx.clear();
    var ok = f.parties.changePartyInfo(
        f.alice, f.serialA, "AliceValid", "TownA", 101, 2, 4, "", false);
    check(ok.status() == Status.OK && "AliceValid".equals(f.parties.getPartyInfo(f.serialA).title()),
        "直调携带自身真实正整数 partySerial 应正常更新");
    assertResultBlock(f.rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 0, "");
  }

  private static void testWireChangePartyInfoRejectsNonPositiveAndForeignSerial() {
    Fixture f = createTwoPartiesFixture();
    int[] rejectedSerials = new int[] {0, -1, -999, f.serialB};
    for (int badSerial : rejectedSerials) {
      f.rx.clear();
      Packet pkt = buildChangeInfoPacket(badSerial, "WireTamper", "TownB", 102, 2, 4, "pw", true);
      check(f.parties.handle(f.alice, pkt), "线协议应处理 changePartyInfo 帧");
      assertResultBlock(
          f.rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 1, "PARTY_NOT_FOUND");
      check("AliceInit".equals(f.parties.getPartyInfo(f.serialA).title()),
          "线协议拒绝后己方队伍标题保持不变: serial=" + badSerial);
      check("BobInit".equals(f.parties.getPartyInfo(f.serialB).title()),
          "线协议拒绝后他人队伍标题保持不变: serial=" + badSerial);
    }

    f.rx.clear();
    Packet validPkt = buildChangeInfoPacket(f.serialA, "WireValid", "TownA", 101, 3, 4, "", false);
    check(f.parties.handle(f.alice, validPkt), "合法线协议帧应被处理");
    assertResultBlock(f.rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 0, "");
    check("WireValid".equals(f.parties.getPartyInfo(f.serialA).title()),
        "线协议携带自身真实 partySerial 应更新标题");
  }

  private static void testWireOversizedWStringRejectedAtDecodeLayer() {
    Fixture f = createTwoPartiesFixture();
    int[] overCounts = new int[] {PartyModels.MAX_WSTRING_CHARS + 2, 600};
    for (int count : overCounts) {
      assertOversizedCreateRejected(f, count);
      assertOversizedChangeRejected(f, count);
    }

    // 600 字符级联检验 join 与 invite 路径：不抛异常、不产生业务副作用。
    f.rx.clear();
    PacketWriter joinW = new PacketWriter();
    writeRawWString(joinW, 600);
    check(f.parties.handle(f.carol, new Packet(PartyModels.OP_C2S_REQUEST_JOIN_PARTY, joinW.toByteArray())),
        "超长 join 报文应被安全拦截");
    assertIntResult(f.rx.get(3), PartyModels.OP_S2C_JOIN_PARTY_RESULT, 1);

    f.rx.clear();
    PacketWriter invW = new PacketWriter();
    writeRawWString(invW, 600);
    check(f.parties.handle(f.alice, new Packet(PartyModels.OP_C2S_INVITE, invW.toByteArray())),
        "超长 invite 报文应被安全拦截且不抛异常");
    check(f.rx.getOrDefault(3, List.of()).isEmpty(), "超长 invite 不得向目标下发邀请帧");

    // 恰好 MAX_WSTRING_CHARS + 1 (513 = 512 字符 + NUL) 应通过解包上限校验，交由业务长度校验返回 code=9。
    f.rx.clear();
    PacketWriter exact512Create = buildRawCreatePacket(PartyModels.MAX_WSTRING_CHARS + 1);
    check(f.parties.handle(f.carol,
            new Packet(PartyModels.OP_C2S_REQUEST_CREATE_PARTY, exact512Create.toByteArray())),
        "512 字符边界报文应通过解包层");
    assertResultBlock(
        f.rx.get(3), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 9, "INVALID_PARTY_INFO");
  }

  private static void assertOversizedCreateRejected(Fixture f, int count) {
    f.rx.clear();
    PacketWriter w = buildRawCreatePacket(count);
    check(f.parties.handle(f.carol, new Packet(PartyModels.OP_C2S_REQUEST_CREATE_PARTY, w.toByteArray())),
        "超长 createParty 报文应由解包层处理且不抛异常: count=" + count);
    assertResultBlock(
        f.rx.get(3), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 1, "MALFORMED_PACKET");
    check(f.parties.getMyPartyInfo(3) == null, "超长 createParty 不得创建队伍: count=" + count);
  }

  private static void assertOversizedChangeRejected(Fixture f, int count) {
    f.rx.clear();
    PacketWriter w = new PacketWriter().u32(f.serialA);
    writeRawWString(w, count);
    PartyModels.writeWString(w, "TownA");
    w.u32(101).u32(2).u32(4);
    PartyModels.writeWString(w, "");
    w.u8(0);
    check(f.parties.handle(f.alice,
            new Packet(PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO, w.toByteArray())),
        "超长 changePartyInfo 报文应由解包层处理且不抛异常: count=" + count);
    assertResultBlock(
        f.rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 1, "MALFORMED_PACKET");
    check("AliceInit".equals(f.parties.getPartyInfo(f.serialA).title()),
        "超长 changePartyInfo 不得修改队伍标题: count=" + count);
  }

  private static Packet buildChangeInfoPacket(
      int partySerial, String title, String region, int stageHash,
      int difficulty, int maxMembers, String password, boolean autoAccept) {
    PacketWriter w = new PacketWriter().u32(partySerial);
    PartyModels.writeWString(w, title);
    PartyModels.writeWString(w, region);
    w.u32(stageHash).u32(difficulty).u32(maxMembers);
    PartyModels.writeWString(w, password);
    w.u8(autoAccept ? 1 : 0);
    return new Packet(PartyModels.OP_C2S_REQUEST_CHANGE_PARTY_INFO, w.toByteArray());
  }

  private static PacketWriter buildRawCreatePacket(int titleCountIncludingNull) {
    PacketWriter w = new PacketWriter();
    writeRawWString(w, titleCountIncludingNull);
    PartyModels.writeWString(w, "TownA");
    w.u32(101).u32(1).u32(4);
    PartyModels.writeWString(w, "");
    w.u8(0);
    return w;
  }

  private static void writeRawWString(PacketWriter w, int countIncludingNull) {
    w.u16(countIncludingNull);
    int charCount = Math.max(0, countIncludingNull - 1);
    w.bytes("A".repeat(charCount).getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
  }

  private static void assertResultBlock(
      List<Packet> packets, int expectedOpcode, int expectedCode, String expectedReason) {
    check(packets != null && !packets.isEmpty(), "预期收到回包 opcode=0x" + Integer.toHexString(expectedOpcode));
    Packet matched = packets.stream()
        .filter(p -> p.opcode() == expectedOpcode)
        .findFirst()
        .orElse(null);
    check(matched != null, "缺少回包 opcode=0x" + Integer.toHexString(expectedOpcode));
    PacketReader r = new PacketReader(matched.body());
    int code = (int) r.u32();
    String reason = PartyModels.readWString(r);
    check(code == expectedCode && expectedReason.equals(reason),
        "回包字段不匹配: got=(" + code + "," + reason + ") expected=(" + expectedCode + "," + expectedReason + ")");
  }

  private static void assertIntResult(List<Packet> packets, int expectedOpcode, int expectedCode) {
    check(packets != null && !packets.isEmpty(), "预期收到整型回包 opcode=0x" + Integer.toHexString(expectedOpcode));
    Packet matched = packets.stream()
        .filter(p -> p.opcode() == expectedOpcode)
        .findFirst()
        .orElse(null);
    check(matched != null, "缺少整型回包 opcode=0x" + Integer.toHexString(expectedOpcode));
    int code = (int) new PacketReader(matched.body()).u32();
    check(code == expectedCode, "整型回包结果码不匹配: got=" + code + " expected=" + expectedCode);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
