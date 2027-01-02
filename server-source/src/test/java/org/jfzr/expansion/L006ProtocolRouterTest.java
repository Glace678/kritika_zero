// 【模块职责】验证 L006 5 组协议的逐字节编解码往返、畸形包零异常拒绝与独立分发闭环。
// 【上游入口与下游输出】独立使用临时 SQLite 库驱动 L006Opcodes/L006WireCodec/L006PacketDispatcher 并交叉比对原生编解码器。
// 【线程模型与不变量】单 JVM 串行断言冷库零建表、未知 opcode 零副作用、所有 S2C 字节流与协议表 100% 字节一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006 编解码或分发逻辑后必须运行本测试确认全部用例通过。
package org.jfzr.expansion;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006Opcodes;
import org.jfzr.expansion.l006.L006PacketDispatcher;
import org.jfzr.expansion.l006.L006WireCodec;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannel;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannelsReply;
import org.jfzr.expansion.l006.L006WireCodec.DynamicAwaitingReply;
import org.jfzr.expansion.l006.L006WireCodec.FinalPlayerIdsReply;
import org.jfzr.expansion.l006.L006WireCodec.TournamentCancelReply;
import org.jfzr.expansion.l006.L006WireCodec.TournamentWinnerReply;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L006ProtocolRouterTest {
  private L006ProtocolRouterTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l006-router-test-");
    Path dbPath = workDir.resolve("l006.db");
    try {
      testOpcodeSupportAndUnknownRejection();
      testWireCodecByteExactRoundTrips();
      testMalformedC2sPayloadsRejectedSafely(dbPath);
      testEndToEndDispatcherWithSqlite(dbPath);
      testRealSnapshotSetPvpAwaitingRoundTrip(workDir);
      System.out.println("PASS: L006ProtocolRouterTest (all 5 suites passed)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(workDir.resolve("l006-snapshot.db"));
      Files.deleteIfExists(workDir);
    }
  }

  private static void testOpcodeSupportAndUnknownRejection() {
    int[] expected = {
      0x2F1A, 0x658E, 0x65F4, 0x6DB9, 0xF9C3
    };
    check(L006Opcodes.SUPPORTED_C2S.size() == 5, "exact 5 C2S opcodes");
    for (int opcode : expected) {
      check(L006PacketDispatcher.supports(opcode), "supports 0x" + Integer.toHexString(opcode));
      check(L006Opcodes.s2cForC2s(opcode) > 0, "has S2C mapping");
      check(!L006Opcodes.protocolName(opcode).isEmpty(), "has C2S protocol name");
      check(!L006Opcodes.protocolName(L006Opcodes.s2cForC2s(opcode)).isEmpty(), "has S2C name");
    }
    int[] unsupported = {-1, 0x0000, 0x0019, 0x1234, 0x8515, 0x9758, 0x2BB2, 0xDB71, 0xFFFF};
    for (int opcode : unsupported) {
      check(!L006PacketDispatcher.supports(opcode), "rejects unknown 0x" + Integer.toHexString(opcode));
    }
    check(L006Opcodes.TAG_PREV_FINAL_PLAYER_IDS == OpcodeHash.hash16("PrevFinalPlayerIds"),
        "PrevFinalPlayerIds tag hash");
    check(L006Opcodes.TYPE_PAIR == OpcodeHash.hash16("pair"), "pair type hash");
    check(L006Opcodes.TAG_CHANNELS == OpcodeHash.hash16("Channels"), "Channels tag hash");
    check(L006Opcodes.TYPE_ARRAY == OpcodeHash.hash16("array"), "array type hash");
  }

  private static void testWireCodecByteExactRoundTrips() {
    // 1. 0x8515 GetPvpTournamentFinalPlayerIds
    Packet finalIdsPkt = L006WireCodec.encodeFinalPlayerIds("RedChampion", "BlueChallenger");
    check(finalIdsPkt.opcode() == 0x8515, "0x8515 opcode");
    Packet p12FinalIds =
        P12BinaryWireCodec.encodeS2c(
            34069, Map.of("key", "RedChampion", "value", "BlueChallenger"));
    check(Arrays.equals(finalIdsPkt.body(), p12FinalIds.body()), "0x8515 byte-exact match P12");
    FinalPlayerIdsReply decodedFinalIds = L006WireCodec.decodeFinalPlayerIds(finalIdsPkt.body());
    check("RedChampion".equals(decodedFinalIds.key()), "0x8515 key round-trip");
    check("BlueChallenger".equals(decodedFinalIds.value()), "0x8515 value round-trip");
    Map<String, Object> p12DecodedFinal = P12BinaryWireCodec.decodeS2c(34069, finalIdsPkt.body());
    check("RedChampion".equals(p12DecodedFinal.get("key")), "0x8515 P12 decode key");
    check("BlueChallenger".equals(p12DecodedFinal.get("value")), "0x8515 P12 decode value");

    // 2. 0x9758 GetPvpTournamentWinner
    Packet winnerPkt = L006WireCodec.encodeTournamentWinner("GrandVictor");
    check(winnerPkt.opcode() == 0x9758, "0x9758 opcode");
    Packet p12Winner = P12BinaryWireCodec.encodeS2c(38744, Map.of("WinnerPlayerId", "GrandVictor"));
    check(Arrays.equals(winnerPkt.body(), p12Winner.body()), "0x9758 byte-exact match P12");
    TournamentWinnerReply decodedWinner = L006WireCodec.decodeTournamentWinner(winnerPkt.body());
    check("GrandVictor".equals(decodedWinner.winnerPlayerId()), "0x9758 winner round-trip");

    // 3. 0x2BB2 UpdatePvpTournamentCancel
    for (boolean cancel : new boolean[] {false, true}) {
      Packet cancelPkt = L006WireCodec.encodeTournamentCancel(cancel);
      check(cancelPkt.opcode() == 0x2BB2, "0x2BB2 opcode");
      Packet nativeCancel = NativeScalarCodec.encode(11186, Map.of("IsCancel", cancel));
      check(Arrays.equals(cancelPkt.body(), nativeCancel.body()), "0x2BB2 byte-exact NativeScalar");
      TournamentCancelReply decodedCancel = L006WireCodec.decodeTournamentCancel(cancelPkt.body());
      check(decodedCancel.isCancel() == cancel, "0x2BB2 bool round-trip");
      Map<String, Object> nativeDecoded = NativeScalarCodec.decode(cancelPkt);
      check(Boolean.valueOf(cancel).equals(nativeDecoded.get("IsCancel")), "0x2BB2 NativeScalar decode");
    }

    // 4. 0x3D6C PartialListPlayersDynamicInfo (real DynamicInfo overlay, no defaults)
    Map<String, Object> customDynamic = RoleProtocolDefaults.dynamic();
    customDynamic.put("GameLv", 70L);
    customDynamic.put("Gold", 500_000L);
    customDynamic.put("Fatigue", 120L);
    customDynamic.put("OidGuild", 8888L);
    customDynamic.put("IsAwaken", 1L);
    customDynamic.put("TierAttackPower", 12345L);
    for (boolean awaiting : new boolean[] {true, false}) {
      Packet dynPkt =
          L006WireCodec.encodePartialDynamicAwaiting("acc_hero", "HeroBlade", customDynamic, awaiting);
      check(dynPkt.opcode() == 0x3D6C, "0x3D6C opcode");
      DynamicAwaitingReply decodedDyn = L006WireCodec.decodePartialDynamicAwaiting(dynPkt.body());
      check("acc_hero".equals(decodedDyn.accountId()), "0x3D6C account round-trip");
      check("HeroBlade".equals(decodedDyn.playerId()), "0x3D6C player round-trip");
      check(decodedDyn.isPvpAwaiting() == awaiting, "0x3D6C IsPvpAwaiting round-trip");
      assertNonDefaultDynamicFields(dynPkt.body(), awaiting);

      // Verify Packet overlay overload preserves non-default fields when flipping awaiting flag
      Packet flipped = L006WireCodec.encodePartialDynamicAwaiting(dynPkt, !awaiting);
      assertNonDefaultDynamicFields(flipped.body(), !awaiting);
    }
    expectIllegalArgument(
        () -> L006WireCodec.encodePartialDynamicAwaiting("acc_hero", "HeroBlade", null, true),
        "null DynamicInfo rejected");
    expectIllegalArgument(
        () -> L006WireCodec.encodePartialDynamicAwaiting("acc_hero", "HeroBlade", Map.of(), true),
        "empty DynamicInfo rejected");
    expectIllegalArgument(
        () -> L006WireCodec.encodePartialDynamicAwaiting((RoleBusinessFrames.Snapshot) null, true),
        "null Snapshot rejected");
    expectIllegalArgument(
        () -> L006WireCodec.encodePartialDynamicAwaiting(new Packet(0x1234, new byte[0]), true),
        "wrong opcode base packet rejected");

    // 5. 0xDB71 GetAutoBattleChannels (empty & non-empty)
    Packet emptyChannelsPkt = L006WireCodec.encodeAutoBattleChannels(List.of());
    check(emptyChannelsPkt.opcode() == 0xDB71, "0xDB71 opcode");
    Packet p12EmptyCh = P12BinaryWireCodec.encodeS2c(56177, Map.of());
    byte[] nativeEmptyCh = NativeStructuredCodec.encode(56177, Map.of("Channels", List.of()));
    check(Arrays.equals(emptyChannelsPkt.body(), p12EmptyCh.body()), "0xDB71 empty matches P12");
    check(Arrays.equals(emptyChannelsPkt.body(), nativeEmptyCh), "0xDB71 empty matches NativeStructured");
    AutoBattleChannelsReply decodedEmpty = L006WireCodec.decodeAutoBattleChannels(emptyChannelsPkt.body());
    check(decodedEmpty.channels().isEmpty(), "0xDB71 empty decode");

    List<AutoBattleChannel> sampleChannels =
        List.of(
            new AutoBattleChannel("AUTO_CH_1", "12/100 rooms=6"),
            new AutoBattleChannel("AUTO_CH_2", "0/100 rooms=0"));
    Packet channelsPkt = L006WireCodec.encodeAutoBattleChannels(sampleChannels);
    verifyAutoBattleChannelsWireBytes(channelsPkt.body(), sampleChannels);
    AutoBattleChannelsReply decodedCh = L006WireCodec.decodeAutoBattleChannels(channelsPkt.body());
    check(decodedCh.channels().equals(sampleChannels), "0xDB71 non-empty round-trip");

    // 6. Strict S2C decoder rejects truncated/corrupted wire bytes
    expectIllegalArgument(() -> L006WireCodec.decodeFinalPlayerIds(new byte[] {1, 2}), "truncated 0x8515");
    expectIllegalArgument(() -> L006WireCodec.decodeTournamentWinner(new byte[] {5, 0, 65, 0}), "truncated 0x9758");
    expectIllegalArgument(() -> L006WireCodec.decodeTournamentCancel(new byte[] {2}), "invalid bool 0x2BB2");
    expectIllegalArgument(() -> L006WireCodec.decodeAutoBattleChannels(new byte[] {0, 0, 0, 0}), "bad hdr 0xDB71");
  }

  private static void verifyAutoBattleChannelsWireBytes(
      byte[] body, List<AutoBattleChannel> expected) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == 14449, "0xDB71 Channels field tag 14449");
    check(reader.u16() == 14652, "0xDB71 array type tag 14652");
    check(reader.u32() == expected.size(), "0xDB71 element count");
    for (int i = 0; i < expected.size(); i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "0xDB71 item_" + i + " tag");
      check(reader.u16() == 45978, "0xDB71 pair type tag 45978");
      int firstUnits = reader.u16();
      reader.bytes(firstUnits * 2);
      int secondUnits = reader.u16();
      reader.bytes(secondUnits * 2);
    }
    check(reader.remaining() == 0, "0xDB71 exact byte consumption");
  }

  private static void testMalformedC2sPayloadsRejectedSafely(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = newSession(1001, "acc_test");
      List<Packet> replies = new ArrayList<>();

      // Unknown opcode -> false, zero replies
      check(!L006PacketDispatcher.dispatch(dao, session, new Packet(0x1234, new byte[0]), replies::add),
          "unknown opcode returns false");
      // Null arguments -> false, zero exceptions
      check(!L006PacketDispatcher.dispatch((P12WaveStateDao) null, session, new Packet(0x2F1A, new byte[0]), replies::add),
          "null dao returns false");
      check(!L006PacketDispatcher.dispatch(dao, null, new Packet(0x2F1A, new byte[0]), replies::add),
          "null session returns false");
      check(!L006PacketDispatcher.dispatch(dao, session, null, replies::add),
          "null packet returns false");

      // Non-empty & oversized payloads on empty-body C2S opcodes
      byte[] trailing = new byte[] {0x01};
      byte[] oversized = new byte[L006WireCodec.MAX_C2S_BODY_BYTES + 128];
      for (int op : new int[] {0x2F1A, 0x658E, 0xF9C3}) {
        check(!L006PacketDispatcher.dispatch(dao, session, new Packet(op, trailing), replies::add),
            "reject trailing bytes on 0x" + Integer.toHexString(op));
        check(!L006PacketDispatcher.dispatch(dao, session, new Packet(op, oversized), replies::add),
            "reject oversized bytes on 0x" + Integer.toHexString(op));
      }

      // Invalid bool byte and multi-byte/oversized payloads on 0x65F4 & 0x6DB9
      for (int op : new int[] {0x65F4, 0x6DB9}) {
        check(!L006PacketDispatcher.dispatch(dao, session, new Packet(op, new byte[] {2}), replies::add),
            "reject bool=2 on 0x" + Integer.toHexString(op));
        check(!L006PacketDispatcher.dispatch(dao, session, new Packet(op, new byte[] {(byte) 0xFF}), replies::add),
            "reject bool=255 on 0x" + Integer.toHexString(op));
        check(!L006PacketDispatcher.dispatch(dao, session, new Packet(op, new byte[] {1, 0}), replies::add),
            "reject 2-byte payload on 0x" + Integer.toHexString(op));
        check(!L006PacketDispatcher.dispatch(dao, session, new Packet(op, oversized), replies::add),
            "reject oversized payload on 0x" + Integer.toHexString(op));
      }
      check(replies.isEmpty(), "rejected packets emitted zero replies");
    }
  }

  private static void testEndToEndDispatcherWithSqlite(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alpha = newSession(1001, "Alpha");
      Session ghost = newSession(1099, "Ghost");

      // 1. Cold DB read-only queries create zero tournament/autobattle tables
      Packet coldFinals = dispatchOne(dao, ghost, new Packet(0x2F1A, new byte[0]));
      FinalPlayerIdsReply coldFinalsDec = L006WireCodec.decodeFinalPlayerIds(coldFinals.body());
      check(coldFinalsDec.key().isEmpty() && coldFinalsDec.value().isEmpty(), "cold 0x8515 empty");

      Packet coldWinner = dispatchOne(dao, ghost, new Packet(0x658E, new byte[0]));
      check(L006WireCodec.decodeTournamentWinner(coldWinner.body()).winnerPlayerId().isEmpty(),
          "cold 0x9758 empty");

      Packet coldChannels = dispatchOne(dao, ghost, new Packet(0xF9C3, new byte[0]));
      AutoBattleChannelsReply coldChDec = L006WireCodec.decodeAutoBattleChannels(coldChannels.body());
      check(coldChDec.channels().size() == 1, "cold 0xDB71 has default channel");
      check("AUTO_CH_1".equals(coldChDec.channels().get(0).channelId()), "cold 0xDB71 channel id");
      check("0/100 rooms=0".equals(coldChDec.channels().get(0).channelStatus()), "cold 0xDB71 zero load");

      try (Connection conn = db.open()) {
        check(!tableExists(conn, "pvp_tournament_match"), "cold query created no tournament table");
        check(!tableExists(conn, "p14_auto_room"), "cold query created no autobattle table");
      }

      // 2. Seed tournament registration, cancel, finals match & winner
      long now = System.currentTimeMillis();
      PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
      check(PvpMatchService.applyTournament(dao, 1, 1001, "Alpha").success(), "Alpha apply");

      Packet ghostCancel = dispatchOne(dao, ghost, new Packet(0x65F4, new byte[] {1}));
      check(!L006WireCodec.decodeTournamentCancel(ghostCancel.body()).isCancel(),
          "unregistered cancel returns IsCancel=false");

      Packet alphaCancel = dispatchOne(dao, alpha, new Packet(0x65F4, new byte[] {1}));
      check(L006WireCodec.decodeTournamentCancel(alphaCancel.body()).isCancel(),
          "registered cancel returns IsCancel=true");

      // Seed finals match + winner directly for 0x2F1A & 0x658E end-to-end verification
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO pvp_tournament_match(season_id, round_number, slot_index, red_character_id, "
                + "red_player_name, blue_character_id, blue_player_name, room_serial, state, "
                + "winner_character_id, updated_at) "
                + "VALUES(1, 2, 1, 1001, 'Alpha', 1002, 'Beta', 77, 'SETTLED', 1001, " + now + ")");
        st.execute(
            "UPDATE pvp_tournament_entry SET state='WINNER', updated_at=" + now
                + " WHERE season_id=1 AND character_id=1001");
      }

      Packet liveFinals = dispatchOne(dao, alpha, new Packet(0x2F1A, new byte[0]));
      FinalPlayerIdsReply liveFinalsDec = L006WireCodec.decodeFinalPlayerIds(liveFinals.body());
      check("Alpha".equals(liveFinalsDec.key()) && "Beta".equals(liveFinalsDec.value()),
          "live 0x8515 finalist pair");

      Packet liveWinner = dispatchOne(dao, alpha, new Packet(0x658E, new byte[0]));
      check("Alpha".equals(L006WireCodec.decodeTournamentWinner(liveWinner.body()).winnerPlayerId()),
          "live 0x9758 winner");

      // 3. 0x6DB9 without GameContext / real snapshot must refuse to emit default poison 0x3D6C
      List<Packet> noCtxReplies = new ArrayList<>();
      check(
          !L006PacketDispatcher.dispatch(dao, alpha, new Packet(0x6DB9, new byte[] {1}), noCtxReplies::add),
          "0x6DB9 without real snapshot context must be rejected");
      check(noCtxReplies.isEmpty(), "0x6DB9 without real snapshot must emit zero 0x3D6C packets");

      // 4. Seed auto-battle rooms/seats -> 0xF9C3 returns live load in 0xDB71
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE p14_auto_room(room_id INTEGER PRIMARY KEY, title TEXT)");
        st.execute("CREATE TABLE p14_auto_seat(character_id INTEGER PRIMARY KEY, room_id INTEGER)");
        st.execute("INSERT INTO p14_auto_room VALUES(1,'R1'),(2,'R2')");
        st.execute("INSERT INTO p14_auto_seat VALUES(1001,1),(1002,1),(1003,2)");
      }
      Packet liveChannels = dispatchOne(dao, alpha, new Packet(0xF9C3, new byte[0]));
      AutoBattleChannelsReply liveChDec = L006WireCodec.decodeAutoBattleChannels(liveChannels.body());
      check(liveChDec.channels().size() == 1, "live 0xDB71 channel count");
      check("3/100 rooms=2".equals(liveChDec.channels().get(0).channelStatus()),
          "live 0xDB71 aggregated load");
    }
  }

  private static void testRealSnapshotSetPvpAwaitingRoundTrip(Path workDir) throws Exception {
    Path snapDbPath = workDir.resolve("l006-snapshot.db");
    Files.deleteIfExists(snapDbPath);
    try (Database setupDb = new Database(snapDbPath.toString())) {
      setupDb.applySchema();
      seedRealSnapshotCharacter(setupDb);
    }
    String previousResourceRoot = System.getProperty("jfzr.resourceRoot");
    Path minimalRes =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal").toAbsolutePath()
            : Path.of("../resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.resourceRoot", minimalRes.toString());
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (Database runtimeDb = new Database(snapDbPath.toString());
        GameContext ctx = ctor.newInstance(config, runtimeDb)) {
      P12WaveStateDao dao = new P12WaveStateDao(runtimeDb);
      Session alpha = newSession(1001, "Alpha");
      alpha.villageEntry(true);

      // 0x6DB9(true) -> 0x3D6C preserves all non-default real character fields + IsPvpAwaiting=1L
      List<Packet> onReplies = new ArrayList<>();
      check(
          L006PacketDispatcher.dispatch(ctx, alpha, new Packet(0x6DB9, new byte[] {1}), onReplies::add),
          "0x6DB9(true) handled with real GameContext snapshot");
      check(onReplies.size() == 1 && onReplies.get(0).opcode() == 0x3D6C, "0x6DB9(true) emitted 0x3D6C");
      assertNonDefaultDynamicFields(onReplies.get(0).body(), true);
      DynamicAwaitingReply onSummary = L006WireCodec.decodePartialDynamicAwaiting(onReplies.get(0).body());
      check("Alpha".equals(onSummary.accountId()), "0x3D6C AccountId matches session account");
      check("HeroBlade".equals(onSummary.playerId()), "0x3D6C PlayerId matches persisted character");
      check("1".equals(dao.getPreferenceReadOnly(1001, L006PacketDispatcher.PREF_PVP_AWAITING, "0")),
          "0x6DB9(true) persisted awaiting=1");

      // 0x6DB9(false) -> 0x3D6C preserves all non-default real character fields + IsPvpAwaiting=0L
      List<Packet> offReplies = new ArrayList<>();
      check(
          L006PacketDispatcher.dispatch(ctx, alpha, new Packet(0x6DB9, new byte[] {0}), offReplies::add),
          "0x6DB9(false) handled with real GameContext snapshot");
      check(offReplies.size() == 1 && offReplies.get(0).opcode() == 0x3D6C, "0x6DB9(false) emitted 0x3D6C");
      assertNonDefaultDynamicFields(offReplies.get(0).body(), false);
      check("0".equals(dao.getPreferenceReadOnly(1001, L006PacketDispatcher.PREF_PVP_AWAITING, "1")),
          "0x6DB9(false) persisted awaiting=0");

      // Unloaded character must NOT fall back to default GameLv=1L/Gold=0L 0x3D6C poison packet
      Session ghost = newSession(9999, "Ghost");
      List<Packet> ghostReplies = new ArrayList<>();
      check(
          !L006PacketDispatcher.dispatch(ctx, ghost, new Packet(0x6DB9, new byte[] {1}), ghostReplies::add),
          "0x6DB9 for unloaded character must be rejected");
      check(ghostReplies.isEmpty(), "unloaded character must emit zero 0x3D6C packets");
    } finally {
      if (previousResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", previousResourceRoot);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void assertNonDefaultDynamicFields(byte[] body, boolean expectedAwaiting) {
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(body);
    Map<String, Object> dynamic = (Map<String, Object>) decoded.values().get("DynamicInfo");
    check(dynamic != null, "decoded DynamicInfo must not be null");
    check(Long.valueOf(70L).equals(dynamic.get("GameLv")), "GameLv preserved as 70L");
    check(Long.valueOf(500_000L).equals(dynamic.get("Gold")), "Gold preserved as 500000L");
    check(Long.valueOf(120L).equals(dynamic.get("Fatigue")), "Fatigue preserved as 120L");
    check(Long.valueOf(8888L).equals(dynamic.get("OidGuild")), "OidGuild preserved as 8888L");
    check(Long.valueOf(1L).equals(dynamic.get("IsAwaken")), "IsAwaken preserved as 1L");
    check(Long.valueOf(12345L).equals(dynamic.get("TierAttackPower")), "TierAttackPower preserved as 12345L");
    Object awaitingVal = dynamic.get("IsPvpAwaiting");
    check(awaitingVal instanceof Long, "IsPvpAwaiting must be Long, got: " + awaitingVal);
    check(
        Long.valueOf(expectedAwaiting ? 1L : 0L).equals(awaitingVal),
        "IsPvpAwaiting expected " + (expectedAwaiting ? "1L" : "0L") + " got " + awaitingVal);
  }

  private static void seedRealSnapshotCharacter(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      String[] ddls = {
        "CREATE TABLE IF NOT EXISTS role_protocol_default ("
            + "scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL,"
            + " value TEXT NOT NULL, PRIMARY KEY (scope, field_path))",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity("
            + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE,"
            + " source TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing("
            + "character_id INTEGER NOT NULL, part_type TEXT NOT NULL,"
            + " mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL,"
            + " color2_index INTEGER NOT NULL, source TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, part_type))",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state("
            + "character_id INTEGER PRIMARY KEY, skin_index INTEGER NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_protocol_skill("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " skill_id TEXT NOT NULL, bonus_point INTEGER NOT NULL DEFAULT 0,"
            + " bonus_cooldown REAL NOT NULL DEFAULT 0, catalapis_consume_count INTEGER NOT NULL DEFAULT 0,"
            + " overclock_point INTEGER NOT NULL DEFAULT 0, UNIQUE(character_id, skill_id))",
        "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group("
            + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
            + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_tutorial_state("
            + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, tutorial_id))",
        "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy("
            + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_skill("
            + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL,"
            + " level INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, skill_id))",
        "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_value ("
            + "character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL,"
            + " value_type TEXT NOT NULL, value TEXT NOT NULL,"
            + " PRIMARY KEY (character_id, scope, field_path))",
        "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default ("
            + "status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, value TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_status_type ("
            + "status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL)",
        "INSERT OR IGNORE INTO role_protocol_status_type VALUES('MaxHp','Float'),('MaxMp','Float')",
        "CREATE TABLE IF NOT EXISTS class_actor_status_default ("
            + "class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)",
        "CREATE TABLE IF NOT EXISTS vip_scene_step_enum ("
            + "tier TEXT PRIMARY KEY, wire_value INTEGER)",
        "INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE', 0)",
        "CREATE TABLE IF NOT EXISTS character_title_slot ("
            + "character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS ClassInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT,"
            + " ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT,"
            + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0)",
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId,"
            + " ActionListId, StageDefaultActionId, VillageDefaultActionId,"
            + " DefaultCustomizing_SelectedSkinColorIndex) "
            + "VALUES(1, 'WARRIOR', '1', '', 'WARRIOR', 'Idle', 'VillageIdle', 0)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting ("
            + "setting_key TEXT PRIMARY KEY, setting_value TEXT NOT NULL, note TEXT)",
        "INSERT OR REPLACE INTO gameplay_setting VALUES"
            + "('inventory.default_expand_level','0','test'),"
            + "('fatigue.daily_base','150','test'),"
            + "('fatigue.vip_bonus','0','test'),"
            + "('fatigue.reset_hour','6','test')",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(0, 48, 0, 'GeneralInfo_CN.xml')",
        "CREATE TABLE IF NOT EXISTS fatigue_rule ("
            + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 150)",
        "INSERT OR REPLACE INTO fatigue_rule VALUES(1, 150)",
        "CREATE TABLE IF NOT EXISTS character_fatigue ("
            + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL DEFAULT '',"
            + " base_spent INTEGER NOT NULL DEFAULT 0,"
            + " membership_spent INTEGER NOT NULL DEFAULT 0, updated_at TEXT)",
        "CREATE TABLE IF NOT EXISTS guild_rule ("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)",
        "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level', '15', 'test'),"
            + "('novice_join_level', '1', 'test')",
        "CREATE TABLE IF NOT EXISTS game_guild ("
            + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL DEFAULT '',"
            + " promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER,"
            + " level INTEGER DEFAULT 1, capacity INTEGER DEFAULT 50,"
            + " hidden INTEGER DEFAULT 0, novice INTEGER DEFAULT 0,"
            + " notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '',"
            + " notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member ("
            + "guild_id INTEGER NOT NULL, character_id INTEGER PRIMARY KEY,"
            + " grade TEXT NOT NULL DEFAULT 'MEMBER', joined_at TEXT)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild ("
            + "character_id INTEGER PRIMARY KEY, state TEXT NOT NULL DEFAULT 'NONE',"
            + " updated_at TEXT NOT NULL DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS p12_progression_state ("
            + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL,"
            + " state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0,"
            + " updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, state_key))",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat ("
            + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
            + " value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (character_id, status_key))",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData("
            + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
        "INSERT OR IGNORE INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),(2,'MaxHp','Int64',''),(3,'Resist_Fire','Float','')",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
            + " character_id INTEGER, item_id TEXT, stack_count INTEGER, equipped INTEGER DEFAULT 0,"
            + " tab INTEGER DEFAULT 0, slot_index INTEGER DEFAULT 0, expire_time TEXT DEFAULT '',"
            + " item_row_id INTEGER DEFAULT 0, item_serial INTEGER DEFAULT 0,"
            + " item_serial_hi INTEGER DEFAULT 0, grade INTEGER DEFAULT 0,"
            + " durability INTEGER DEFAULT 0, enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER, membership_expire TEXT, vip_point INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status("
            + "status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule("
            + "level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_login_card("
            + "account_id INTEGER, card_id TEXT, count INTEGER, level INTEGER DEFAULT 0,"
            + " PRIMARY KEY(account_id, card_id))",
        "CREATE TABLE IF NOT EXISTS RandomCardInfo(Id TEXT, Grade TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)",
        "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
            + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
            + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
            + "level INT PRIMARY KEY, required_rating REAL)",
        "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(70, 1800.0)",
        "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
        "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN daily_time TEXT NOT NULL DEFAULT ''",
        "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(1, 'Alpha', 'test')",
        "INSERT OR REPLACE INTO game_character("
            + "id, account_id, slot_index, name, class_id, level, exp, gold, dia) "
            + "VALUES(1001, 1, 0, 'HeroBlade', 1, 70, 999999, 500000, 0)",
        "CREATE TABLE IF NOT EXISTS character_progression ("
            + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT)",
        "INSERT OR REPLACE INTO character_progression(character_id, skill_points, updated_at) "
            + "VALUES(1001, 25, '')",
        "INSERT OR REPLACE INTO character_fatigue(character_id, business_day, base_spent, membership_spent) "
            + "VALUES(1001, '2099-01-01', 30, 0)",
        "INSERT OR REPLACE INTO game_guild(id, guild_id, master_character_id, level, hidden, novice) "
            + "VALUES(8888, 'ApexGuild', 1001, 10, 0, 0)",
        "INSERT OR REPLACE INTO guild_member(guild_id, character_id, grade) "
            + "VALUES(8888, 1001, 'MASTER')",
        "INSERT OR REPLACE INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES(1001, '" + SpecialAttackStateService.AWAKENING_STATE_KEY + "', 'AWAKENED', 1, 1)",
        "INSERT OR REPLACE INTO character_quest_permanent_stat(character_id, status_key, value) "
            + "VALUES(1001, 'TierAttackPower', 12345)"
      };
      for (String sql : ddls) {
        st.execute(sql);
      }
      List<Integer> eqSlots = RoleProtocolDefaults.equipmentGroupSlots();
      for (int idx = 0; idx < eqSlots.size(); idx++) {
        st.execute(
            "INSERT OR IGNORE INTO role_protocol_equipment_group VALUES("
                + idx
                + ", "
                + eqSlots.get(idx)
                + ", 'test')");
      }
    }
  }

  private static Packet dispatchOne(P12WaveStateDao dao, Session session, Packet request) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = L006PacketDispatcher.dispatch(dao, session, request, replies::add);
    check(handled, "dispatcher handled 0x" + Integer.toHexString(request.opcode()));
    check(replies.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(request.opcode()));
    return replies.get(0);
  }

  private static Session newSession(int characterId, String account) {
    Session session = new Session("l006-" + characterId, null, Stage.GAME);
    session.account(account);
    session.characterId(characterId);
    return session;
  }

  private static boolean tableExists(Connection conn, String tableName) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
