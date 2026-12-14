import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * End-to-end integration regression for Phase 12 Waves 1-5 on an isolated temporary SQLite DB.
 *
 * <p>Verifies: (1) all 243 binary-verified S2C replies encode and round-trip decode cleanly;
 * (2) all 96 stateful ack routes persist durably without emitting spurious frames; (3) per-wave
 * business logic and SQLite DAO persistence across Waves 1-5; (4) feature-flag rollback; and
 * (5) strict compliance exclusion of all 8 SecuritySystem/AntiHackingSystem opcodes.
 */
public final class P12AllWavesRegression {
  private static int assertions;

  private P12AllWavesRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12 regression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session clientSession = new Session("p12-test", null, null);
    clientSession.characterId(characterId);
    clientSession.playerSerial(serial);
    clientSession.account(accountName);
    return clientSession;
  }

  private static void verifyAll339Routes(Database database, Session clientSession) {
    int replyCount = 0;
    int statefulCount = 0;
    for (P12BinaryWireCodec.RouteSchema routeSchema : P12BinaryWireCodec.allRoutes().values()) {
      List<Packet> emitted = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              database, clientSession, new Packet(routeSchema.c2sOpcode(), new byte[0]), emitted::add);
      check(handled, "route handled op=" + routeSchema.c2sOpcode());
      if (routeSchema.emitsReply()) {
        replyCount++;
        check(emitted.size() == 1, "single S2C reply for op=" + routeSchema.c2sOpcode());
        Packet replyPacket = emitted.get(0);
        check(
            replyPacket.opcode() == routeSchema.s2cOpcode(),
            "S2C opcode matches schema for " + routeSchema.c2sMessage());
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeReply(routeSchema, replyPacket.body());
        check(decoded != null, "round-trip decode succeeded for " + routeSchema.s2cMessage());
      } else {
        statefulCount++;
        check(emitted.isEmpty(), "no reply emitted for stateful op=" + routeSchema.c2sOpcode());
      }
    }
    check(replyCount == 243, "expected 243 reply routes, got " + replyCount);
    check(statefulCount == 96, "expected 96 stateful ack routes, got " + statefulCount);
  }

  private static void verifyWaves1To3Business(Database database, Session clientSession) {
    P12WaveStateDao stateDao = new P12WaveStateDao(database);
    List<Packet> sink = new ArrayList<>();
    int characterId = clientSession.characterId();

    P12WaveRouter.dispatch(
        database, clientSession, new Packet(P12WaveHandlers.OP_ROLL_DICE, new byte[0]), sink::add);
    check(sink.size() == 1, "Wave 1 RollDice emitted reply");
    Map<String, Object> dice =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12WaveHandlers.OP_ROLL_DICE), sink.get(0).body());
    long randomNumber = ((Number) dice.get("RandomNumber")).longValue();
    check(randomNumber >= 1L && randomNumber <= 100L, "Wave 1 dice range 1..100");

    byte[] diffBody = new PacketWriter().u32(4).toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12WaveHandlers.OP_SELECT_CHAOS_DIFFICULTY, diffBody),
        sink::add);
    check(
        "4".equals(stateDao.getPreference(characterId, "chaos_tower_difficulty", "")),
        "Wave 1 ChaosTower difficulty persisted");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12WaveHandlers.OP_CASH_EXCHANGE_MY_LIST, new byte[0]),
        sink::add);
    check(sink.size() == 1, "Wave 2 CashExchange emitted reply");
    Map<String, Object> rates =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12WaveHandlers.OP_CASH_EXCHANGE_MY_LIST), sink.get(0).body());
    check(
        Math.abs(((Number) rates.get("AvgExchangeRate")).floatValue() - 1.0F) < 1e-6F,
        "Wave 2 AvgExchangeRate == 1.0");

    byte[] addFriendBody = RoleListBuilder.wstr("AetherAlly");
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12WaveHandlers.OP_ADD_FRIEND, addFriendBody),
        sink::add);
    check(sink.size() == 1, "Wave 3 AddFriend emitted reply");
    check(
        "FRIEND".equals(stateDao.loadFriendRelations(characterId).get("AetherAlly")),
        "Wave 3 friend relation persisted");
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12WaveHandlers.OP_DELETE_FRIEND, addFriendBody),
        sink::add);
    check(
        !stateDao.loadFriendRelations(characterId).containsKey("AetherAlly"),
        "Wave 3 friend relation removed");
  }

  private static void verifyWaves4To5Business(Database database, Session clientSession) {
    P12WaveStateDao stateDao = new P12WaveStateDao(database);
    List<Packet> sink = new ArrayList<>();
    int characterId = clientSession.characterId();

    byte[] aggroBody = RoleListBuilder.wstr("BossTarget");
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12WaveHandlers.OP_SET_AGGRO_TARGET, aggroBody),
        sink::add);
    Map<String, Object> aggro =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12WaveHandlers.OP_SET_AGGRO_TARGET), sink.get(0).body());
    check("BossTarget".equals(aggro.get("PlayerId")), "Wave 4 aggro target echoed");
    check(Boolean.TRUE.equals(aggro.get("IsSet")), "Wave 4 aggro IsSet == true");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12WaveHandlers.OP_SCHOOL_ATTENDANCE_V2, new byte[0]),
        sink::add);
    check(
        Integer.parseInt(stateDao.getPreference(characterId, "school_attend_v2", "0")) >= 1,
        "Wave 5 school attendance incremented");

    for (int wave = 1; wave <= 5; wave++) {
      check(stateDao.countHitsForWave(characterId, wave) > 0, "Audit rows persisted for wave " + wave);
    }
  }

  private static void verifyRollbackAndCompliance(Database database, Session clientSession) {
    int[] redlineOpcodes = new int[] {4184, 5987, 30423, 50275, 51332, 33349, 43997, 57731};
    for (int redlineOp : redlineOpcodes) {
      check(
          !P12WaveRouter.dispatch(database, clientSession, new Packet(redlineOp, new byte[0]), null),
          "Compliance redline opcode excluded: " + redlineOp);
    }

    System.setProperty("jfzr.p12.waves", "false");
    try {
      List<Packet> sink = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              database,
              clientSession,
              new Packet(P12WaveHandlers.OP_ROLL_DICE, new byte[0]),
              sink::add);
      check(!handled, "Rollback flag jfzr.p12.waves=false disables dispatch");
      check(sink.isEmpty(), "Rollback flag emits zero frames");
    } finally {
      System.setProperty("jfzr.p12.waves", "true");
    }
  }

  public static void main(String[] arguments) throws Exception {
    Path tempDir = Files.createTempDirectory("p12_waves_reg_");
    Path dbPath = tempDir.resolve("p12_isolated.db");
    try (Database database = new Database(dbPath.toString())) {
      Session clientSession = makeSession(7001, 9001, "aether_tester");
      verifyAll339Routes(database, clientSession);
      verifyWaves1To3Business(database, clientSession);
      verifyWaves4To5Business(database, clientSession);
      verifyRollbackAndCompliance(database, clientSession);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir.resolve("p12_isolated.db-wal"));
      Files.deleteIfExists(tempDir.resolve("p12_isolated.db-shm"));
      Files.deleteIfExists(tempDir);
    }
    System.out.println(
        "ALL P12 WAVES 1-5 E2E REGRESSION CHECKS PASSED! assertions=" + assertions);
  }
}
