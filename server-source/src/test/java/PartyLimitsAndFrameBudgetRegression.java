import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PartyLimitsAndFrameBudgetRegression {
  public static void main(String[] args) {
    testCreateAndChangeRejectInvalidInputs();
    testWStringReadAndWriteBounds();
    testPaginationClampingAndOverflowSafety();
    testEncodePartyInfoListResultFrameBudget();
    testEncodePlayerListForInviteResultFrameBudget();
    testListPlayersForInviteTruncatesToMaxCandidates();
    testAdversarial1500CandidatesLimitsCacheAndCooldown();
    testUltraLongCandidateNamesFrameBudgetAndNullSkipping();
    testSameStagePrioritizationAndProfileCacheInvalidation();
    testWireCreatePartyRejectsOversizedWString();
    System.out.println("PASS: PartyLimitsAndFrameBudgetRegression");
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

  private static void testCreateAndChangeRejectInvalidInputs() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 1, "Alice");

    List<String> badTexts = List.of(
        "A".repeat(17_000),
        "A".repeat(PartyModels.MAX_TITLE_LENGTH + 1),
        "Hello\r\nWorld",
        "Bad\u0000Null",
        "Bad\u001FCtrl",
        "Bad\u007FDel",
        "Spoof\u202ERLO",
        "Spoof\u202ALRE",
        "Spoof\u2066LRI",
        "Spoof\u2069PDI",
        "Spoof\u200ELRM",
        "Spoof\u200FRLM");

    for (String bad : badTexts) {
      rx.clear();
      var res = parties.createParty(alice, bad, "TownA", 101, "TownA", 1, 4, "", false);
      check(res.status() == Status.INVALID_STATE && res.code() == 9,
          "createParty must reject bad title: len=" + bad.length());
      check(parties.getMyPartyInfo(1) == null, "rejected createParty must not mutate PartyState");
      assertResultBlock(rx.get(1), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 9, "INVALID_PARTY_INFO");
    }

    rx.clear();
    var badRegion = parties.createParty(
        alice, "Valid", "R".repeat(PartyModels.MAX_REGION_LENGTH + 1), 101, "TownA", 1, 4, "", false);
    check(badRegion.status() == Status.INVALID_STATE, "oversized region rejected");
    assertResultBlock(rx.get(1), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 9, "INVALID_PARTY_INFO");

    rx.clear();
    var badPassword = parties.createParty(
        alice, "Valid", "TownA", 101, "TownA", 1, 4, "P".repeat(PartyModels.MAX_PASSWORD_LENGTH + 1), false);
    check(badPassword.status() == Status.INVALID_STATE, "oversized password rejected");
    assertResultBlock(rx.get(1), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 9, "INVALID_PARTY_INFO");

    rx.clear();
    var badDiff = parties.createParty(alice, "Valid", "TownA", 101, "TownA", -1, 4, "", false);
    check(badDiff.status() == Status.INVALID_STATE, "negative difficulty rejected");
    assertResultBlock(rx.get(1), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 9, "INVALID_PARTY_INFO");

    // Valid null/empty fields and CJK/ASCII boundary values must succeed.
    var nullOk = parties.createParty(alice, null, null, 101, "TownA", 0, 4, null, false);
    check(nullOk.status() == Status.OK, "null title/region/password and difficulty=0 must succeed");
    int serial = nullOk.party().partySerial();

    String maxTitle = "队伍".repeat(32); // 64 UTF-16 chars
    String maxRegion = "R".repeat(PartyModels.MAX_REGION_LENGTH);
    String maxPass = "P".repeat(PartyModels.MAX_PASSWORD_LENGTH);
    var validEdit = parties.changePartyInfo(alice, serial, maxTitle, maxRegion, 101, 2, 4, maxPass, true);
    check(validEdit.status() == Status.OK, "boundary valid changePartyInfo must succeed");
    check(maxTitle.equals(parties.getPartyInfo(serial).title()), "title updated to boundary value");

    for (String bad : List.of("X".repeat(17_000), "Line\r\nBreak", "Bidi\u202EAttack")) {
      rx.clear();
      var editBad = parties.changePartyInfo(alice, serial, bad, "TownA", 101, 2, 4, "", false);
      check(editBad.status() == Status.INVALID_STATE && editBad.code() == 9,
          "changePartyInfo must reject bad title: len=" + bad.length());
      assertResultBlock(
          rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 9, "INVALID_PARTY_INFO");
      check(maxTitle.equals(parties.getPartyInfo(serial).title()),
          "rejected changePartyInfo must preserve existing title");
    }

    rx.clear();
    var editNegDiff = parties.changePartyInfo(alice, serial, "Ok", "TownA", 101, -5, 4, "", false);
    check(editNegDiff.status() == Status.INVALID_STATE, "changePartyInfo rejects negative difficulty");
    assertResultBlock(
        rx.get(1), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 9, "INVALID_PARTY_INFO");
  }

  private static void testWStringReadAndWriteBounds() {
    PacketWriter exactW = new PacketWriter();
    String exact512 = "K".repeat(PartyModels.MAX_WSTRING_CHARS);
    PartyModels.writeWString(exactW, exact512);
    check(exact512.equals(PartyModels.readWString(new PacketReader(exactW.toByteArray()))),
        "512-char wstring round-trips cleanly");

    // Raw oversized wire wstring (513 chars and 17000 chars) must fail readWString.
    for (int len : new int[] {PartyModels.MAX_WSTRING_CHARS + 1, 17_000}) {
      PacketWriter raw = new PacketWriter();
      raw.u16(len + 1);
      raw.bytes("A".repeat(len).getBytes(StandardCharsets.UTF_16LE));
      raw.u16(0);
      boolean threw = false;
      try {
        PartyModels.readWString(new PacketReader(raw.toByteArray()));
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "readWString must throw on oversized length " + len);
    }

    // writeWString must prevent u16 wraparound (> 0xFFFF) and truncate safely to MAX_WSTRING_CHARS.
    PacketWriter hugeW = new PacketWriter();
    PartyModels.writeWString(hugeW, "Z".repeat(70_000));
    String decodedHuge = PartyModels.readWString(new PacketReader(hugeW.toByteArray()));
    check(decodedHuge.length() == PartyModels.MAX_WSTRING_CHARS,
        "70000-char writeWString must truncate to MAX_WSTRING_CHARS without u16 wraparound");

    // Surrogate pair straddling MAX_WSTRING_CHARS must not leave a dangling high surrogate.
    String emoji = "\uD83D\uDE80";
    String boundarySurrogate = "A".repeat(PartyModels.MAX_WSTRING_CHARS - 1) + emoji;
    PacketWriter surrW = new PacketWriter();
    PartyModels.writeWString(surrW, boundarySurrogate);
    String decodedSurr = PartyModels.readWString(new PacketReader(surrW.toByteArray()));
    check(decodedSurr.length() == PartyModels.MAX_WSTRING_CHARS - 1
            && !Character.isHighSurrogate(decodedSurr.charAt(decodedSurr.length() - 1)),
        "writeWString must not split a UTF-16 surrogate pair");
  }

  private static void testPaginationClampingAndOverflowSafety() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));

    int totalParties = 35;
    for (int i = 1; i <= totalParties; i++) {
      Session leader = makeSession(sessions, i, "Leader" + i);
      var res = parties.createParty(
          leader, "Party-" + i, "TownA", 101, "TownA", 1, 4, "", false);
      check(res.status() == Status.OK, "party " + i + " created");
    }

    var directClamped = parties.listParties("TownA", 101, 0, 10_000);
    check(directClamped.size() == PartyModels.MAX_LIST_PER_PAGE,
        "direct listParties perPage=10000 must clamp to " + PartyModels.MAX_LIST_PER_PAGE
            + ", got " + directClamped.size());
    check(parties.listParties("TownA", 101, 0, 0).size() == 1, "perPage=0 clamps to 1");
    check(parties.listParties("TownA", 101, -5, 10).size() == 10, "negative pageIdx clamps to 0");
    check(parties.listParties("TownA", 101, Integer.MAX_VALUE, 10_000).isEmpty(),
        "extreme pageIdx must not overflow");

    Session viewer = makeSession(sessions, 999, "Viewer");
    rx.clear();
    PacketWriter listW = new PacketWriter().u32(10_000).u32(0).u8(0);
    PartyModels.writeWString(listW, "");
    listW.u32(0);
    PartyModels.writeWString(listW, "TownA");
    listW.u32(101);
    check(parties.handle(viewer, new Packet(PartyModels.OP_C2S_REQUEST_PARTY_INFO_LIST, listW.toByteArray())),
        "wire list request handled");

    List<Packet> viewerPackets = rx.getOrDefault(999, List.of());
    check(viewerPackets.size() == 1
            && viewerPackets.get(0).opcode() == PartyModels.OP_S2C_PARTY_INFO_LIST_RESULT,
        "expected single 0x1691 packet");
    Packet listPkt = viewerPackets.get(0);
    byte[] framed = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, listPkt.opcode(), listPkt.body());
    check(listPkt.body().length <= 65529 && framed.length == listPkt.body().length + 6,
        "wire list packet must fit FrameCodec limit");

    DecodedList decoded = decodePartyList(listPkt.body());
    check(decoded.entryCount == PartyModels.MAX_LIST_PER_PAGE && decoded.totalCount == totalParties,
        "wire perPage=10000 clamped to " + PartyModels.MAX_LIST_PER_PAGE
            + " while preserving totalCount=" + totalParties);
  }

  private static void testEncodePartyInfoListResultFrameBudget() {
    List<PartySnapshot> massivePage = new ArrayList<>();
    String title = "T".repeat(PartyModels.MAX_TITLE_LENGTH);
    String region = "R".repeat(PartyModels.MAX_REGION_LENGTH);
    String longStage = "Stage_".repeat(20);
    String longMember = "MemberName_".repeat(12);
    String longVillage = "Village_".repeat(15);

    for (int i = 0; i < 120; i++) {
      List<MemberSnapshot> members = new ArrayList<>();
      for (int m = 0; m < 4; m++) {
        int charId = i * 4 + m + 1;
        members.add(new MemberSnapshot(
            charId, 1000 + charId, longMember + charId, 1, 70, 5000L, 5000L, 1000, 1000,
            longVillage, false, false, "", 12345L, 999, 100));
      }
      massivePage.add(new PartySnapshot(
          i + 1, "RM" + i, title, region, 101, longStage, 3, 4, true, false,
          LootRule.FREE_FOR_ALL, members.get(0).characterId(), members.get(0).name(),
          false, 0, List.copyOf(members)));
    }

    Packet pkt = PartyModels.encodePartyInfoListResult(massivePage, massivePage.size(), 1);
    check(pkt.body().length <= PartyModels.MAX_LIST_FRAME_BYTES && pkt.body().length <= 65529,
        "encoded list body must stay within MAX_LIST_FRAME_BYTES, got " + pkt.body().length);

    byte[] wireFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, pkt.opcode(), pkt.body());
    check(wireFrame.length == pkt.body().length + 6, "FrameCodec.packetBuffer must succeed");

    DecodedList decoded = decodePartyList(pkt.body());
    check(decoded.entryCount > 0 && decoded.entryCount < massivePage.size(),
        "frame budget must truncate oversized page cleanly, entryCount=" + decoded.entryCount);
    check(decoded.totalCount == massivePage.size(),
        "totalCount must remain unchanged after frame-budget truncation");
  }

  private static void testEncodePlayerListForInviteResultFrameBudget() {
    Packet nullPkt = PartyModels.encodePlayerListForInviteResult(null);
    check(nullPkt.body().length == 8 && decodeInviteCandidateList(nullPkt.body()) == 0,
        "null candidate list must encode as valid 8-byte empty array");

    List<MemberSnapshot> massiveCandidates = new ArrayList<>();
    String longName = "InviteCandidateName_".repeat(12);
    String longVillage = "Village_".repeat(20);
    for (int i = 0; i < 200; i++) {
      int charId = i + 1;
      massiveCandidates.add(new MemberSnapshot(
          charId, 2000 + charId, longName + charId, 1, 70, 5000L, 5000L, 1000, 1000,
          longVillage, false, false, "", 12345L, 999, 100));
    }

    Packet pkt = PartyModels.encodePlayerListForInviteResult(massiveCandidates);
    check(pkt.body().length <= PartyModels.MAX_LIST_FRAME_BYTES && pkt.body().length <= 65529,
        "encoded invite list body must stay within MAX_LIST_FRAME_BYTES, got " + pkt.body().length);

    byte[] wireFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, pkt.opcode(), pkt.body());
    check(wireFrame.length == pkt.body().length + 6,
        "FrameCodec.packetBuffer must succeed for invite list");

    int decodedCount = decodeInviteCandidateList(pkt.body());
    check(decodedCount > 0 && decodedCount < massiveCandidates.size(),
        "frame budget must truncate oversized invite candidate list cleanly, count=" + decodedCount);
  }

  private static void testListPlayersForInviteTruncatesToMaxCandidates() {
    SessionManager sessions = new SessionManager();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true, (peer, pkt) -> {});
    Session requester = makeSession(sessions, 1, "Requester");
    int totalOthers = PartyModels.MAX_INVITE_CANDIDATES + 25;
    for (int i = 0; i < totalOthers; i++) {
      makeSession(sessions, 100 + i, "Candidate" + i);
    }

    List<MemberSnapshot> listed = parties.listPlayersForInvite(requester.characterId());
    check(listed.size() == PartyModels.MAX_INVITE_CANDIDATES,
        "listPlayersForInvite must truncate to MAX_INVITE_CANDIDATES="
            + PartyModels.MAX_INVITE_CANDIDATES + ", got " + listed.size());
  }

  private static void testAdversarial1500CandidatesLimitsCacheAndCooldown() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    AtomicInteger resolveCalls = new AtomicInteger();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(),
        null,
        null,
        null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        () -> clockNs.get() / 1_000_000L,
        s -> {
          resolveCalls.incrementAndGet();
          return new MemberProfile(
              "Hero_" + s.characterId(), 2, 70, 5000L, 5000L, 1000, 1000,
              10000L, 500, 200, 100, 0, false);
        },
        null,
        false);

    Session requester = makeSession(sessions, 1, "Requester");
    for (int i = 0; i < 1500; i++) {
      makeSession(sessions, 1000 + i, "Player" + i);
    }

    // First wire request under 1500 online candidates.
    check(parties.handle(requester,
            new Packet(PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, new byte[0])),
        "wire player list request handled");
    List<Packet> pkts = rx.getOrDefault(1, List.of());
    check(pkts.size() == 1 && pkts.get(0).opcode() == PartyModels.OP_S2C_PLAYER_LIST_FOR_INVITE_RESULT,
        "expected single 0xFE29 response");
    Packet firstPkt = pkts.get(0);
    check(firstPkt.body().length <= PartyModels.MAX_LIST_FRAME_BYTES
            && firstPkt.body().length <= 65529,
        "1500-candidate wire body must stay <= 60000 bytes, got " + firstPkt.body().length);
    byte[] framed = FrameCodec.packetBuffer(
        FrameCodec.HASH_NETSTREAM, firstPkt.opcode(), firstPkt.body());
    check(framed.length == firstPkt.body().length + 6, "FrameCodec.packetBuffer must succeed");
    int decodedCount = decodeInviteCandidateList(firstPkt.body());
    check(decodedCount == PartyModels.MAX_INVITE_CANDIDATES && decodedCount <= 200,
        "decoded candidate count must be bounded by MAX_INVITE_CANDIDATES, got " + decodedCount);
    int callsAfterFirst = resolveCalls.get();
    check(callsAfterFirst <= PartyModels.MAX_INVITE_CANDIDATES && callsAfterFirst > 0,
        "profileResolver calls must be capped <= " + PartyModels.MAX_INVITE_CANDIDATES
            + ", got " + callsAfterFirst);

    // Burst 10 more requests inside PLAYER_LIST_COOLDOWN_NS -> 0 additional resolver calls.
    for (int i = 0; i < 10; i++) {
      clockNs.addAndGet(50_000_000L); // +50ms (total +500ms < 1s cooldown)
      check(parties.handle(requester,
              new Packet(PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, new byte[0])),
          "throttled wire player list request handled");
    }
    check(resolveCalls.get() == callsAfterFirst,
        "cooldown window must prevent additional profileResolver calls, got "
            + resolveCalls.get() + " vs " + callsAfterFirst);

    // Advance past PLAYER_LIST_COOLDOWN_NS (1s) but still within PROFILE_CACHE_TTL_NS (5s).
    clockNs.addAndGet(PartyModels.PLAYER_LIST_COOLDOWN_NS);
    check(parties.handle(requester,
            new Packet(PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, new byte[0])),
        "post-cooldown wire player list request handled");
    check(resolveCalls.get() == callsAfterFirst,
        "profile TTL cache must absorb lookups within PROFILE_CACHE_TTL_NS, got "
            + resolveCalls.get() + " vs " + callsAfterFirst);

    // Advance past PROFILE_CACHE_TTL_NS (5s) -> resolver refreshes, still capped <= MAX_INVITE_CANDIDATES.
    clockNs.addAndGet(PartyModels.PROFILE_CACHE_TTL_NS + 1_000_000L);
    List<MemberSnapshot> refreshed = parties.listPlayersForInvite(requester.characterId());
    check(refreshed.size() == PartyModels.MAX_INVITE_CANDIDATES,
        "refreshed list must remain capped at MAX_INVITE_CANDIDATES");
    int callsAfterRefresh = resolveCalls.get();
    check(callsAfterRefresh == callsAfterFirst + PartyModels.MAX_INVITE_CANDIDATES,
        "expired profile cache should refresh bounded candidates, got delta="
            + (callsAfterRefresh - callsAfterFirst));
  }

  private static void testUltraLongCandidateNamesFrameBudgetAndNullSkipping() {
    String nearMaxName = "N".repeat(PartyModels.MAX_WSTRING_CHARS);
    String nearMaxVillage = "V".repeat(PartyModels.MAX_WSTRING_CHARS);
    List<MemberSnapshot> extreme = new ArrayList<>();
    for (int i = 0; i < 60; i++) {
      if (i % 7 == 0) {
        extreme.add(null);
      }
      extreme.add(new MemberSnapshot(
          i + 1, 3000 + i, nearMaxName, 3, 70, 5000L, 5000L, 1000, 1000,
          nearMaxVillage, false, false, "", 1000L, 100, 100));
    }
    Packet pkt = PartyModels.encodePlayerListForInviteResult(extreme);
    check(pkt.body().length <= PartyModels.MAX_LIST_FRAME_BYTES && pkt.body().length <= 65529,
        "extreme candidate list must stay <= MAX_LIST_FRAME_BYTES, got " + pkt.body().length);
    byte[] framed = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, pkt.opcode(), pkt.body());
    check(framed.length == pkt.body().length + 6,
        "FrameCodec.packetBuffer must succeed for extreme candidates");
    int decodedCount = decodeInviteCandidateList(pkt.body());
    check(decodedCount > 0 && decodedCount < 60,
        "extreme candidate list must truncate cleanly with matching array count, got " + decodedCount);
  }

  private static void testSameStagePrioritizationAndProfileCacheInvalidation() {
    SessionManager sessions = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicInteger resolveCalls = new AtomicInteger();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {},
        null,
        Map.of(),
        null,
        null,
        null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        () -> clockNs.get() / 1_000_000L,
        s -> {
          resolveCalls.incrementAndGet();
          return new MemberProfile(
              s.account(), 1, 50, 2000L, 2000L, 500, 500, 0L, 0, 0, 0, 0, false);
        },
        null,
        false);

    Session requester = makeSession(sessions, 1, "Requester");
    requester.currentStage("TownB");
    for (int i = 0; i < 120; i++) {
      Session other = makeSession(sessions, 100 + i, "Other" + i);
      other.currentStage("TownA");
    }
    for (int i = 0; i < 10; i++) {
      Session local = makeSession(sessions, 500 + i, "Local" + i);
      local.currentStage("TownB");
    }

    List<MemberSnapshot> listed = parties.listPlayersForInvite(requester.characterId());
    check(listed.size() == PartyModels.MAX_INVITE_CANDIDATES, "capped at MAX_INVITE_CANDIDATES");
    for (int i = 0; i < 10; i++) {
      check("TownB".equals(listed.get(i).villageId()),
          "same-stage candidates must be prioritized first at index " + i);
    }

    // Repeated invite lookup by name hits cached profiles instead of re-resolving sessions.
    parties.createParty(requester, "T", "TownB", 101, "TownB", 1, 4, "", false);
    parties.invite(requester, "Local0");
    int afterFirstLookup = resolveCalls.get();
    parties.invite(requester, "Local0");
    int afterSecondLookup = resolveCalls.get();
    check(afterSecondLookup == afterFirstLookup,
        "repeated findSessionByName within TTL must hit profile cache, delta="
            + (afterSecondLookup - afterFirstLookup));
  }

  private static void testWireCreatePartyRejectsOversizedWString() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService parties = new PartyRuntimeService(
        sessions,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt));
    Session alice = makeSession(sessions, 1, "Alice");

    int oversizedLen = PartyModels.MAX_WSTRING_CHARS + 1;
    PacketWriter rawCreate = new PacketWriter();
    rawCreate.u16(oversizedLen + 1);
    rawCreate.bytes("A".repeat(oversizedLen).getBytes(StandardCharsets.UTF_16LE));
    rawCreate.u16(0);
    PartyModels.writeWString(rawCreate, "TownA");
    rawCreate.u32(101).u32(1).u32(4);
    PartyModels.writeWString(rawCreate, "");
    rawCreate.u8(0);

    check(parties.handle(alice, new Packet(PartyModels.OP_C2S_REQUEST_CREATE_PARTY, rawCreate.toByteArray())),
        "oversized wire createParty frame must be handled");
    check(parties.getMyPartyInfo(alice.characterId()) == null,
        "rejected oversized wire createParty must not create a party");
    assertResultBlock(rx.get(1), PartyModels.OP_S2C_CREATE_PARTY_RESULT, 1, "MALFORMED_PACKET");
  }

  private static int decodeInviteCandidateList(byte[] body) {
    PacketReader r = new PacketReader(body);
    check(r.u16() == PartyModels.TAG_PLAYER_LIST_FIELD, "invite list field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "invite list array type");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(r.u16() == OpcodeHash.hash16("item_" + i), "sequential invite item_" + i + " tag");
      check(r.u16() == PartyModels.TAG_PLAYER_INFO_FOR_INVITE_TYPE, "invite candidate item type");
      PartyModels.readWString(r); // name
      r.u32(); // classType
      r.u32(); // level
      PartyModels.readWString(r); // villageId
    }
    check(r.remaining() == 0, "no trailing unread bytes in invite candidate list packet");
    return count;
  }

  private record DecodedList(int entryCount, int totalCount) {}

  private static DecodedList decodePartyList(byte[] body) {
    PacketReader r = new PacketReader(body);
    check(r.u16() == PartyModels.TAG_PARTY_LIST_FIELD, "list field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "list array type");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(r.u16() == OpcodeHash.hash16("item_" + i), "sequential item_" + i + " tag");
      check(r.u16() == PartyModels.TAG_PARTY_INFO_TYPE, "party info item type");
      skipPartyInfoFields(r);
    }
    int totalCount = (int) r.u32();
    check(r.remaining() == 0, "no trailing unread bytes in party list packet");
    return new DecodedList(count, totalCount);
  }

  private static void skipPartyInfoFields(PacketReader r) {
    r.u32(); // partySerial
    PartyModels.readWString(r); // title
    PartyModels.readWString(r); // region
    PartyModels.readWString(r); // stageId
    PartyModels.readWString(r); // difficulty
    int memberCount = (int) r.u32();
    r.u32(); // maxMemberCount
    r.u8();  // isMyParty
    check(r.u16() == PartyModels.TAG_PARTY_MEMBERS_FIELD, "members field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "members array type");
    check((int) r.u32() == memberCount, "member array count matches");
    for (int m = 0; m < memberCount; m++) {
      check(r.u16() == OpcodeHash.hash16("item_" + m), "member item tag");
      check(r.u16() == PartyModels.TAG_PARTY_MEMBER_TYPE, "member type tag");
      r.u32(); // actorSerial
      PartyModels.readWString(r); // name
      r.u32(); // classType
      r.u32(); // level
      r.u64(); // hp
      r.u64(); // maxHp
      r.u32(); // mp
      r.u32(); // maxMp
      r.u8();  // isLeader
      r.u8();  // ready
      PartyModels.readWString(r); // villageId
    }
    r.u8(); // hasPassword
    PartyModels.readWString(r); // benefitType
    r.u8(); // autoAccept
  }

  private static void assertResultBlock(
      List<Packet> packets, int expectedOpcode, int expectedCode, String expectedReason) {
    check(packets != null && packets.size() == 1, "expected 1 rejection packet");
    Packet pkt = packets.get(0);
    check(pkt.opcode() == expectedOpcode, "unexpected opcode: 0x" + Integer.toHexString(pkt.opcode()));
    PacketReader r = new PacketReader(pkt.body());
    int code = (int) r.u32();
    String reason = PartyModels.readWString(r);
    check(code == expectedCode && expectedReason.equals(reason),
        "expected code=" + expectedCode + " reason=" + expectedReason
            + ", got code=" + code + " reason=" + reason);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
