// 【模块职责】验证 L006 5 组协议的逐字节编解码往返、畸形包零异常拒绝、子服务收敛与四类红队穿透防线。
// 【上游入口与下游输出】独立使用临时 SQLite 库驱动 L006PacketDispatcher 及其委托的四大 L006 子服务并比对原生编解码器。
// 【线程模型与不变量】单 JVM 串行断言冷库零建表、未知 opcode 零副作用、所有 S2C 字节流与协议表 100% 字节一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006 编解码或分发逻辑后必须运行本测试确认全部用例通过。
package org.jfzr.expansion;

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
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006AwaitingMutexGuard;
import org.jfzr.expansion.l006.L006Opcodes;
import org.jfzr.expansion.l006.L006PacketDispatcher;
import org.jfzr.expansion.l006.L006PvpAwaitingService;
import org.jfzr.expansion.l006.L006TournamentArchiveService;
import org.jfzr.expansion.l006.L006TournamentGuardService;
import org.jfzr.expansion.l006.L006WireCodec;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannel;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannelsReply;
import org.jfzr.expansion.l006.L006WireCodec.DynamicAwaitingReply;
import org.jfzr.expansion.l006.L006WireCodec.FinalPlayerIdsReply;
import org.jfzr.expansion.l006.L006WireCodec.TournamentCancelReply;
import org.jfzr.expansion.l006.L006WireCodec.TournamentWinnerReply;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L006ProtocolRouterTest {
  private L006ProtocolRouterTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l006-router-test-");
    Path dbPath = workDir.resolve("l006.db");
    Path redTeamDbPath = workDir.resolve("l006-redteam.db");
    try {
      testOpcodeSupportAndUnknownRejection();
      testWireCodecByteExactRoundTrips();
      testMalformedC2sPayloadsRejectedSafely(dbPath);
      testEndToEndDispatcherWithSqlite(dbPath);
      testRedTeamDefensesThroughDispatcher(redTeamDbPath);
      System.out.println("PASS: L006ProtocolRouterTest (all 5 suites passed)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(redTeamDbPath);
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

    // 4. 0x3D6C PartialListPlayersDynamicInfo (IsPvpAwaiting)
    for (boolean awaiting : new boolean[] {true, false}) {
      Packet dynPkt =
          L006WireCodec.encodePartialDynamicAwaiting(null, 1001, "acc_hero", "HeroBlade", awaiting);
      check(dynPkt.opcode() == 0x3D6C, "0x3D6C opcode");
      DynamicAwaitingReply decodedDyn = L006WireCodec.decodePartialDynamicAwaiting(dynPkt.body());
      check("acc_hero".equals(decodedDyn.accountId()), "0x3D6C account round-trip");
      check("HeroBlade".equals(decodedDyn.playerId()), "0x3D6C player round-trip");
      check(decodedDyn.isPvpAwaiting() == awaiting, "0x3D6C IsPvpAwaiting round-trip");
    }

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
      Session beta = newSession(1002, "Beta");
      Session ghost = newSession(1099, "Ghost");
      long baseTime = System.currentTimeMillis();

      // 1. Cold DB read-only queries create zero tournament/autobattle tables
      Packet coldFinals = dispatchOne(dao, ghost, new Packet(0x2F1A, new byte[0]), baseTime);
      FinalPlayerIdsReply coldFinalsDec = L006WireCodec.decodeFinalPlayerIds(coldFinals.body());
      check(coldFinalsDec.key().isEmpty() && coldFinalsDec.value().isEmpty(), "cold 0x8515 empty");

      Packet coldWinner = dispatchOne(dao, ghost, new Packet(0x658E, new byte[0]), baseTime);
      check(L006WireCodec.decodeTournamentWinner(coldWinner.body()).winnerPlayerId().isEmpty(),
          "cold 0x9758 empty");

      Packet coldChannels = dispatchOne(dao, ghost, new Packet(0xF9C3, new byte[0]), baseTime);
      AutoBattleChannelsReply coldChDec = L006WireCodec.decodeAutoBattleChannels(coldChannels.body());
      check(coldChDec.channels().size() == 4, "cold 0xDB71 returns 4 public catalog channels");
      check("101".equals(coldChDec.channels().get(0).channelId()), "cold 0xDB71 first channel id=101");
      check(coldChDec.channels().get(0).channelStatus().contains("players=0 rooms=0/50"),
          "cold 0xDB71 zero load");

      try (Connection conn = db.open()) {
        check(!tableExists(conn, "pvp_tournament_match"), "cold query created no tournament table");
        check(!tableExists(conn, "p14_auto_room"), "cold query created no autobattle table");
      }

      // 2. Seed tournament registration, guarded cancel, finals match & winner
      PvpMatchService.configureTournamentSchedule(
          dao, 1, "REGISTRATION", baseTime - 60_000L, baseTime + 300_000L, 2);
      check(PvpMatchService.applyTournament(dao, 1, 1001, "Alpha").success(), "Alpha apply");
      check(PvpMatchService.applyTournament(dao, 1, 1002, "Beta").success(), "Beta apply");

      Packet ghostCancel = dispatchOne(dao, ghost, new Packet(0x65F4, new byte[] {1}), baseTime);
      check(!L006WireCodec.decodeTournamentCancel(ghostCancel.body()).isCancel(),
          "unregistered cancel returns IsCancel=false");

      Packet alphaCancel = dispatchOne(dao, alpha, new Packet(0x65F4, new byte[] {1}), baseTime);
      check(L006WireCodec.decodeTournamentCancel(alphaCancel.body()).isCancel(),
          "registered cancel returns IsCancel=true");

      // Seed finals match + winner directly for 0x2F1A & 0x658E live fallback verification
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO pvp_tournament_match(season_id, round_number, slot_index, red_character_id, "
                + "red_player_name, blue_character_id, blue_player_name, room_serial, state, "
                + "winner_character_id, updated_at) "
                + "VALUES(1, 2, 1, 1001, 'Alpha', 1002, 'Beta', 77, 'SETTLED', 1001, "
                + baseTime + ")");
        st.execute(
            "UPDATE pvp_tournament_entry SET state='WINNER', updated_at=" + baseTime
                + " WHERE season_id=1 AND character_id=1001");
      }

      Packet liveFinals = dispatchOne(dao, alpha, new Packet(0x2F1A, new byte[0]), baseTime);
      FinalPlayerIdsReply liveFinalsDec = L006WireCodec.decodeFinalPlayerIds(liveFinals.body());
      check("Alpha".equals(liveFinalsDec.key()) && "Beta".equals(liveFinalsDec.value()),
          "live 0x8515 finalist pair fallback");

      Packet liveWinner = dispatchOne(dao, alpha, new Packet(0x658E, new byte[0]), baseTime);
      check("Alpha".equals(L006WireCodec.decodeTournamentWinner(liveWinner.body()).winnerPlayerId()),
          "live 0x9758 winner fallback");

      // 3. 0x6DB9 RequestSetPvpAwaiting -> persisted to l006_pvp_awaiting_state & triggers mutex guard
      Packet awaitOn = dispatchOne(dao, beta, new Packet(0x6DB9, new byte[] {1}), baseTime);
      DynamicAwaitingReply awaitOnDec = L006WireCodec.decodePartialDynamicAwaiting(awaitOn.body());
      check(awaitOnDec.isPvpAwaiting(), "0x6DB9 awaiting=true reflected in 0x3D6C");
      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "0x6DB9 persisted awaiting=1");
      check(!L006AwaitingMutexGuard.canEnterDungeon(dao, 1002), "awaiting blocks dungeon");
      check(!L006AwaitingMutexGuard.canInitiateTrade(dao, 1002), "awaiting blocks trade");

      Packet awaitOff =
          dispatchOne(dao, beta, new Packet(0x6DB9, new byte[] {0}), baseTime + 2_000L);
      DynamicAwaitingReply awaitOffDec = L006WireCodec.decodePartialDynamicAwaiting(awaitOff.body());
      check(!awaitOffDec.isPvpAwaiting(), "0x6DB9 awaiting=false reflected in 0x3D6C");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "0x6DB9 persisted awaiting=0");
      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1002), "unawaiting allows dungeon");

      // 4. Seed real auto-battle schema with public + hidden/test rooms -> 0xF9C3 filters strictly
      seedAutoBattleSchemaAndRooms(db);
      Packet liveChannels = dispatchOne(dao, alpha, new Packet(0xF9C3, new byte[0]), baseTime);
      AutoBattleChannelsReply liveChDec = L006WireCodec.decodeAutoBattleChannels(liveChannels.body());
      check(liveChDec.channels().size() == 4, "live 0xDB71 channel count");
      check("101".equals(liveChDec.channels().get(0).channelId()), "live 0xDB71 ch101 id");
      check(liveChDec.channels().get(0).channelStatus().contains("players=2 rooms=1/50"),
          "live 0xDB71 ch101 excludes TEST_/HIDDEN_/ghost rooms: "
              + liveChDec.channels().get(0).channelStatus());
    }
  }

  private static void testRedTeamDefensesThroughDispatcher(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long t0 = System.currentTimeMillis();

      verifyArchiveAndHallOfFameThroughDispatcher(db, dao, t0);
      verifyMidMatchCancelGuardThroughDispatcher(dao, t0);
      verifyAwaitingGuardsAndMutexThroughDispatcher(dao, t0);
      verifyAutoBattleAntiProbingThroughDispatcher(db, dao, t0);
    }
  }

  private static void verifyArchiveAndHallOfFameThroughDispatcher(
      Database db, P12WaveStateDao dao, long t0) {
    Session viewer = newSession(2001, "Viewer");
    PvpMatchService.configureTournamentSchedule(dao, 1, "FINALS", t0 - 60_000L, t0 + 60_000L, 2);
    L006TournamentArchiveService.freezeMatchSnapshot(
        db, 1, 2, 0, 2001L, "FrozenRed", 2002L, "FrozenBlue", 2, 1, t0);

    Packet frozenFinals = dispatchOne(dao, viewer, new Packet(0x2F1A, new byte[0]), t0);
    FinalPlayerIdsReply finalsDec = L006WireCodec.decodeFinalPlayerIds(frozenFinals.body());
    check("FrozenRed".equals(finalsDec.key()) && "FrozenBlue".equals(finalsDec.value()),
        "0x2F1A prioritizes frozen OID snapshot");

    L006TournamentArchiveService.archiveSeasonChampion(
        db, 1, 2001L, "FrozenChampionS1", 2, 0, t0, t0 + 10_000L);
    Packet inWindowWinner = dispatchOne(dao, viewer, new Packet(0x658E, new byte[0]), t0 + 5_000L);
    check("FrozenChampionS1".equals(
        L006WireCodec.decodeTournamentWinner(inWindowWinner.body()).winnerPlayerId()),
        "0x658E returns Hall of Fame champion within display window");

    Packet expiredWinner = dispatchOne(dao, viewer, new Packet(0x658E, new byte[0]), t0 + 20_000L);
    check(L006WireCodec.decodeTournamentWinner(expiredWinner.body()).winnerPlayerId().isEmpty(),
        "0x658E returns empty after Hall of Fame window expires without live winner");
  }

  private static void verifyMidMatchCancelGuardThroughDispatcher(P12WaveStateDao dao, long t0)
      throws Exception {
    Session finalist = newSession(2010, "FinalistA");
    PvpMatchService.configureTournamentSchedule(
        dao, 1, "REGISTRATION", t0 - 60_000L, t0 + 60_000L, 2);
    check(PvpMatchService.applyTournament(dao, 1, 2010, "FinalistA").success(), "FinalistA apply");

    // Advance phase to FINALS -> 0x65F4 must be rejected (IsCancel=false)
    PvpMatchService.configureTournamentSchedule(dao, 1, "FINALS", t0 - 60_000L, t0 + 60_000L, 2);
    Packet finalsCancel = dispatchOne(dao, finalist, new Packet(0x65F4, new byte[] {1}), t0);
    check(!L006WireCodec.decodeTournamentCancel(finalsCancel.body()).isCancel(),
        "mid-match FINALS 0x65F4 must return IsCancel=false");

    // Crown winner via L006TournamentGuardService -> 0x65F4 stays rejected even if phase reverts
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE pvp_tournament_entry SET state='QUALIFIED_FINALS' "
              + "WHERE season_id=1 AND character_id=2010");
    }
    check(L006TournamentGuardService.crownWinnerAtomic(dao, 1, 2, 2010, "FinalistA", t0).crowned(),
        "crown FinalistA");
    PvpMatchService.configureTournamentSchedule(
        dao, 1, "REGISTRATION", t0 - 60_000L, t0 + 60_000L, 2);
    Packet crownedCancel = dispatchOne(dao, finalist, new Packet(0x65F4, new byte[] {1}), t0);
    check(!L006WireCodec.decodeTournamentCancel(crownedCancel.body()).isCancel(),
        "crowned season 0x65F4 must return IsCancel=false");
  }

  private static void verifyAwaitingGuardsAndMutexThroughDispatcher(P12WaveStateDao dao, long t0) {
    Session outsider = newSession(2099, "Outsider");
    Session entrant = newSession(2020, "EntrantB");
    PvpMatchService.configureTournamentSchedule(
        dao, 1, "REGISTRATION", t0 - 60_000L, t0 + 60_000L, 4);
    check(PvpMatchService.applyTournament(dao, 1, 2020, "EntrantB").success(), "EntrantB apply");

    // 1. Non-participant 0x6DB9 must be rejected (consumed, zero 0x3D6C broadcast, not awaiting)
    List<Packet> outsiderReplies = new ArrayList<>();
    check(L006PacketDispatcher.dispatch(
        dao, outsider, new Packet(0x6DB9, new byte[] {1}), outsiderReplies::add, t0),
        "non-participant 0x6DB9 consumed by dispatcher");
    check(outsiderReplies.isEmpty(), "non-participant 0x6DB9 emits zero 0x3D6C replies");
    check(!L006PvpAwaitingService.isPvpAwaiting(dao, 2099), "non-participant not awaiting");
    check(L006AwaitingMutexGuard.canEnterDungeon(dao, 2099), "non-participant dungeon not blocked");

    // 2. Eligible participant 0x6DB9(true) succeeds and activates L006AwaitingMutexGuard
    Packet onReply = dispatchOne(dao, entrant, new Packet(0x6DB9, new byte[] {1}), t0);
    check(L006WireCodec.decodePartialDynamicAwaiting(onReply.body()).isPvpAwaiting(),
        "eligible 0x6DB9 emits IsPvpAwaiting=true");
    check(L006PvpAwaitingService.isPvpAwaiting(dao, 2020), "persisted in l006_pvp_awaiting_state");
    check(!L006AwaitingMutexGuard.canEnterDungeon(dao, 2020), "mutex blocks dungeon");
    check(!L006AwaitingMutexGuard.canInitiateTrade(dao, 2020), "mutex blocks trade");
    check(!L006AwaitingMutexGuard.canEnterAutoBattle(dao, 2020), "mutex blocks autobattle");

    // 3. Cooldown (<1500ms) rejected with zero broadcast; awaiting remains true
    List<Packet> cooldownReplies = new ArrayList<>();
    L006PacketDispatcher.dispatch(
        dao, entrant, new Packet(0x6DB9, new byte[] {0}), cooldownReplies::add, t0 + 500L);
    check(cooldownReplies.isEmpty(), "cooldown-rejected 0x6DB9 emits zero broadcast");
    check(L006PvpAwaitingService.isPvpAwaiting(dao, 2020), "awaiting unchanged during cooldown");

    // 4. 6 toggles per 60s window rate limit (toggle #1 already used at t0)
    boolean target = false;
    long ts = t0 + 2_000L;
    for (int toggle = 2; toggle <= 6; toggle++) {
      Packet pkt = dispatchOne(dao, entrant, new Packet(0x6DB9, new byte[] {(byte) (target ? 1 : 0)}), ts);
      check(L006WireCodec.decodePartialDynamicAwaiting(pkt.body()).isPvpAwaiting() == target,
          "toggle #" + toggle + " succeeded");
      target = !target;
      ts += 2_000L;
    }
    List<Packet> rateLimitedReplies = new ArrayList<>();
    L006PacketDispatcher.dispatch(
        dao, entrant, new Packet(0x6DB9, new byte[] {(byte) (target ? 1 : 0)}), rateLimitedReplies::add, ts);
    check(rateLimitedReplies.isEmpty(), "7th toggle in 60s window rejected by rate limit");

    // 5. Disconnect auto-unlock releases awaiting state
    L006AwaitingMutexGuard.onDisconnect(dao, 2020);
    check(!L006PvpAwaitingService.isPvpAwaiting(dao, 2020), "disconnect releases awaiting lock");
    check(L006AwaitingMutexGuard.canEnterDungeon(dao, 2020), "disconnect restores dungeon entry");
  }

  private static void verifyAutoBattleAntiProbingThroughDispatcher(
      Database db, P12WaveStateDao dao, long t0) throws Exception {
    seedAutoBattleSchemaAndRooms(db);
    Session probeUser = newSession(3001, "ProbeUser");
    Session validUser = newSession(3002, "ValidUser");

    // 1. Malicious 20-byte structured probe (unknown channelId=999) rejected with zero replies
    byte[] badChannelProbe = new PacketWriter()
        .u32(999).u32(0).u32(100_000).u32(1).u32(10).toByteArray();
    List<Packet> probeReplies = new ArrayList<>();
    check(!L006PacketDispatcher.dispatch(
        dao, probeUser, new Packet(0xF9C3, badChannelProbe), probeReplies::add, t0),
        "unknown channelId probe rejected");
    check(probeReplies.isEmpty(), "rejected probe emits zero replies");

    // 2. Valid 20-byte structured filter for channel 101 returns only public room load
    byte[] validFilter = new PacketWriter()
        .u32(101).u32(0).u32(100_000).u32(1).u32(10).toByteArray();
    Packet filteredReply = dispatchOne(dao, validUser, new Packet(0xF9C3, validFilter), t0);
    AutoBattleChannelsReply filteredDec =
        L006WireCodec.decodeAutoBattleChannels(filteredReply.body());
    check(filteredDec.channels().size() == 1, "filtered 0xDB71 returns 1 channel");
    check("101".equals(filteredDec.channels().get(0).channelId()), "filtered channelId=101");
    check(filteredDec.channels().get(0).channelStatus().contains("players=2 rooms=1/50"),
        "filtered channel excludes TEST_/GM_/HIDDEN_/PRIVATE_/ghost rooms");

    // 3. Immediate repeat by same character within 500ms is rate-limited
    List<Packet> spamReplies = new ArrayList<>();
    check(!L006PacketDispatcher.dispatch(
        dao, validUser, new Packet(0xF9C3, new byte[0]), spamReplies::add, t0),
        "rapid 0xF9C3 repeat within 500ms rejected by rate limiter");
    check(spamReplies.isEmpty(), "rate-limited 0xF9C3 emits zero replies");
  }

  private static void seedAutoBattleSchemaAndRooms(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, delete_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_auto_room("
              + "id INTEGER PRIMARY KEY, title TEXT, stage_id TEXT, owner_id INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_auto_seat("
              + "room_id INTEGER, seat INTEGER, character_id INTEGER, account_id INTEGER)");
      st.execute("DELETE FROM p14_auto_seat");
      st.execute("DELETE FROM p14_auto_room");
      st.execute("DELETE FROM game_character");

      st.execute(
          "INSERT INTO game_character VALUES"
              + "(1001, 1, 'Alpha', NULL),"
              + "(1002, 2, 'Beta', NULL),"
              + "(1003, 3, 'DeletedGhost', 1700000000000)");
      // Public room (ch101, 2 live players) + TEST_/HIDDEN_/GM_/PRIVATE_/ghost rooms
      st.execute(
          "INSERT INTO p14_auto_room VALUES"
              + "(1, 'PublicArena', 'RgCd01_St01', 1001),"
              + "(2, 'TEST_InternalRoom', 'RgCd01_St01', 1001),"
              + "(3, 'HIDDEN_DevRoom', 'RgCd01_St01', 1001),"
              + "(4, 'GM_SecretRoom', 'RgCd01_St01', 1001),"
              + "(5, 'PRIVATE_LockedRoom', 'RgCd01_St01', 1001),"
              + "(6, 'GhostRoom', 'RgCd01_St01', 1003)");
      st.execute(
          "INSERT INTO p14_auto_seat VALUES"
              + "(1, 0, 1001, 1), (1, 1, 1002, 2),"
              + "(2, 0, 1001, 1),"
              + "(3, 0, 1001, 1),"
              + "(4, 0, 1001, 1),"
              + "(5, 0, 1001, 1),"
              + "(6, 0, 1003, 3)");
    }
  }

  private static Packet dispatchOne(
      P12WaveStateDao dao, Session session, Packet request, long nowMs) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = L006PacketDispatcher.dispatch(dao, session, request, replies::add, nowMs);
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
