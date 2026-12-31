// 【模块职责】端到端回归验证宠物远征(0xCCEF/0x54C1)与出战/乘骑(PetAndServantLifecycleService)双向互斥闭环。
// 【上游入口与下游输出】联动 Phase9GameplayRouter、Phase9WirePetGarden 与 PetAndServantLifecycleService，在独立临时 SQLite 库中核对拦截与恢复。
// 【线程模型与不变量】同宠物在远征、出战、乘骑三态间严格互斥；图鉴宠物 pet_serial=0 及伪造正数 serial 均不可绕过；不修改既有禁改文件。
// 【修改指南】验证入口：先运行 python3 server-source/build.py，再编译运行本类及 PetAndServantLifecycleRegression、Phase9PetExpeditionRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class PetExpeditionMutexRegression {
  private static final long ACCOUNT_ID = 10L;
  private static final long CHAR_ID = 1L;
  private static final long CONCRETE_SERIAL = 7001L;
  private static final long INV_SERIAL = 6002L;
  private static final long FORGED_SERIAL = 999999L;

  private static final class MutableClock extends Clock {
    long sec = 1_760_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  private record ExploreReply(int status, long serial, int petHash) {}

  private static int assertions;

  private PetExpeditionMutexRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p19-expedition-mutex-");
    Path dbFile = dir.resolve("mutex.sqlite");
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(dbFile.toString(), solo)) {
      seedDatabase(db);
      var game = new Phase9Endgame(db, CHAR_ID, dir.toString(), clock);
      var lifecycle = new PetAndServantLifecycleService(db);
      PetAndServantLifecycleService.ensureSchema(db);

      testCollectionOnlyExpeditionBlocksForgedSerialMount(db, game, lifecycle, clock);
      testConcretePetExpeditionAndAuthorizerHardening(db, game, lifecycle, clock);
      testSummonedAndRidingPetsExcludedFromExpedition(db, game, lifecycle, clock);
    }
    System.out.println("PetExpeditionMutexRegression PASS assertions=" + assertions);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Hero',1,60,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER,category TEXT,collection_id TEXT,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_ColOnly')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY,character_id INTEGER,slot_index INTEGER,"
              + "item_serial INTEGER DEFAULT 0,item_id TEXT,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,tab INTEGER DEFAULT 0)");
    }
  }

  private static void testCollectionOnlyExpeditionBlocksForgedSerialMount(
      Database db,
      Phase9Endgame game,
      PetAndServantLifecycleService lifecycle,
      MutableClock clock)
      throws Exception {
    // Dispatch collection-only pet (pet_serial = 0 in p9_explore_pet_binding)
    ExploreReply dispatch = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(dispatch.status == 0 && dispatch.serial == 0L, "collection-only pet dispatched with serial=0");
    check(dispatch.petHash == ItemHash.of("Pet_ColOnly"), "Pet_ColOnly dispatched");
    check(
        scalar(db, "SELECT pet_serial FROM p9_explore_pet_binding WHERE owner=1 AND pet_id='Pet_ColOnly'")
            == 0L,
        "binding stored pet_serial=0");

    // V3_EXPEDITION_PET_FORGED_SERIAL_MOUNT: forged positive serial must be rejected with PET_ON_EXPEDITION
    expectLifecycleError(
        () -> lifecycle.mountServant(CHAR_ID, "Pet_ColOnly", FORGED_SERIAL),
        Reason.PET_ON_EXPEDITION,
        "V3 forged serial mount on collection-only expedition pet blocked");

    // C4_PREMATURE_EXPEDITION_CLAIM: premature claim must still be rejected
    ExploreReply premature = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(premature.status != 0, "C4 premature claim rejected");

    // Advance clock, claim & unbind -> legacy collection-only pet can now be mounted
    clock.sec += 601;
    ExploreReply claimed = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(claimed.status == 0, "matured expedition claimed");
    check(scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0, "unbound after claim");

    ServantRideState mounted = lifecycle.mountServant(CHAR_ID, "Pet_ColOnly", 88888L);
    check(mounted.riding() && "Pet_ColOnly".equals(mounted.servantId()), "collection-only pet mounts when idle");
    lifecycle.dismountServant(CHAR_ID);
  }

  private static void testConcretePetExpeditionAndAuthorizerHardening(
      Database db,
      Phase9Endgame game,
      PetAndServantLifecycleService lifecycle,
      MutableClock clock)
      throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("DELETE FROM p4_account_collection WHERE account_id=10");
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Concrete')");
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_InvOnly')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_index,item_serial,item_id,stack_count,equipped,tab)"
              + " VALUES(10,1,0,6002,'Pet_InvOnly',1,0,6)");
    }
    lifecycle.hatchOrAdoptPet(CHAR_ID, CONCRETE_SERIAL, "Pet_Concrete");

    // Non-expedition forged serial rejection against p19_pet_instance and character_inventory
    expectLifecycleError(
        () -> lifecycle.mountServant(CHAR_ID, "Pet_Concrete", FORGED_SERIAL),
        Reason.SERVANT_NOT_AUTHORIZED,
        "forged serial rejected when p19_pet_instance exists");
    expectLifecycleError(
        () -> lifecycle.mountServant(CHAR_ID, "Pet_InvOnly", FORGED_SERIAL),
        Reason.SERVANT_NOT_AUTHORIZED,
        "forged serial rejected when character_inventory serial exists");

    // Real serials succeed when idle
    ServantRideState invRide = lifecycle.mountServant(CHAR_ID, "Pet_InvOnly", INV_SERIAL);
    check(invRide.riding() && invRide.servantSerial() == INV_SERIAL, "real inventory serial mounts");
    lifecycle.dismountServant(CHAR_ID);

    // Dispatch Pet_Concrete -> resolves real serial from p19_pet_instance & blocks summon + real/forged mount
    ExploreReply dispatch = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(
        dispatch.status == 0 && dispatch.serial == CONCRETE_SERIAL,
        "concrete pet dispatched with real p19_pet_instance serial");
    expectLifecycleError(
        () -> lifecycle.setSummoned(CHAR_ID, CONCRETE_SERIAL, true),
        Reason.PET_ON_EXPEDITION,
        "expedition pet cannot be summoned");
    expectLifecycleError(
        () -> lifecycle.mountServant(CHAR_ID, "Pet_Concrete", CONCRETE_SERIAL),
        Reason.PET_ON_EXPEDITION,
        "expedition pet cannot be mounted with real serial");
    expectLifecycleError(
        () -> lifecycle.mountServant(CHAR_ID, "Pet_Concrete", FORGED_SERIAL),
        Reason.SERVANT_NOT_AUTHORIZED,
        "forged serial rejected by authorizer even when sibling serial is on expedition");

    // Claim & unbind -> summon and mount succeed again
    clock.sec += 601;
    check(decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1))).status == 0, "concrete pet claimed");
    check(lifecycle.setSummoned(CHAR_ID, CONCRETE_SERIAL, true).summoned(), "summon succeeds after claim");
    lifecycle.setSummoned(CHAR_ID, CONCRETE_SERIAL, false);
    check(
        lifecycle.mountServant(CHAR_ID, "Pet_Concrete", CONCRETE_SERIAL).riding(),
        "mount succeeds after claim");
    lifecycle.dismountServant(CHAR_ID);
  }

  private static void testSummonedAndRidingPetsExcludedFromExpedition(
      Database db,
      Phase9Endgame game,
      PetAndServantLifecycleService lifecycle,
      MutableClock clock)
      throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("DELETE FROM p4_account_collection WHERE account_id=10");
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Concrete')");
    }

    // Summoned pet excluded from 0xCCEF
    lifecycle.setSummoned(CHAR_ID, CONCRETE_SERIAL, true);
    check(!lifecycle.canDispatchToExpedition(CHAR_ID, CONCRETE_SERIAL), "summoned pet cannot dispatch");
    ExploreReply deniedSummoned = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(deniedSummoned.status != 0, "0xCCEF rejects when only pet is summoned");
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0,
        "no binding created for summoned pet");
    lifecycle.setSummoned(CHAR_ID, CONCRETE_SERIAL, false);

    // Riding pet excluded from 0xCCEF
    lifecycle.mountServant(CHAR_ID, "Pet_Concrete", CONCRETE_SERIAL);
    check(!lifecycle.canDispatchToExpedition(CHAR_ID, CONCRETE_SERIAL), "riding pet cannot dispatch");
    ExploreReply deniedRiding = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(deniedRiding.status != 0, "0xCCEF rejects when only pet is riding");
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0,
        "no binding created for riding pet");

    // Dismount -> now idle -> 0xCCEF succeeds
    lifecycle.dismountServant(CHAR_ID);
    check(lifecycle.canDispatchToExpedition(CHAR_ID, CONCRETE_SERIAL), "idle pet can dispatch");
    ExploreReply accepted = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(accepted.status == 0 && accepted.serial == CONCRETE_SERIAL, "0xCCEF accepts dismounted pet");
    clock.sec += 601;
    check(decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1))).status == 0, "cleanup claim ok");
  }

  private static Packet envelope(int op, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  private static Packet send(Phase9Endgame game, int op, Object... fields) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatch(game, envelope(op, body), null, 1, CHAR_ID);
  }

  private static ExploreReply decodeExploreReply(Packet reply) {
    var reader = new PacketReader(reply.body());
    reader.u32();
    int status = (int) reader.u32();
    reader.u16();
    reader.u16();
    long serial = reader.u64();
    int petHash = (int) reader.u32();
    return new ExploreReply(status, serial, petHash);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static void expectLifecycleError(Runnable action, Reason expected, String label) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      check(
          ex.reason() == expected,
          label + ": expected " + expected + " but got " + ex.reason() + " (" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(" + expected + ") for: " + label);
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }
}
