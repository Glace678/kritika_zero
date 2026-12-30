// 【模块职责】验证 Phase9CollectionActivities.collect 与 0xE990 路由的穿戴、槽位与过期准入校验。
// 【上下游】直接驱动 Phase9Endgame.collect 与 Phase9GameplayRouter.dispatch 操作隔离 SQLite 夹具。
// 【不变量】已穿戴、负槽位、过期或非法时间戳道具一律拒收且不写图鉴；合规道具持有即收藏且不扣减背包。
// 【修改后的验证入口】编译后以 java -ea org.jfzr.feature.Phase9CollectionEligibilityRegression 运行。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class Phase9CollectionEligibilityRegression {
  private static final String PAST = "2000-01-01 00:00:00";
  private static final String FUTURE = "2099-12-31 23:59:59";
  private static final String MALFORMED = "not-a-timestamp";
  private static int assertions;

  private interface Op {
    void run() throws Exception;
  }

  private Phase9CollectionEligibilityRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p9-collection-eligibility-");
    Properties properties = new Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db =
        new Database(tempDir.resolve("regression.db").toString(), SoloBalance.from(properties))) {
      prepareFixture(tempDir, db);
      var game = new Phase9Endgame(db, 1L, tempDir.toString(), Clock.systemUTC());
      verifyRejections(db, game);
      verifyValidCollections(db, game);
      verifyMixedOwnershipAndMultiItem(db, game);
      System.out.println(
          "PASS Phase9CollectionEligibilityRegression assertions=" + assertions);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void prepareFixture(Path dir, Database db) throws Exception {
    Path sdb = Files.createDirectories(dir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="ColEquipped"/><TargetItemIds><item value="ItemEquipped"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus></item>
          <item><Id value="ColNegSlot"/><TargetItemIds><item value="ItemNegSlot"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus></item>
          <item><Id value="ColExpired"/><TargetItemIds><item value="ItemExpired"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus></item>
          <item><Id value="ColMalformed"/><TargetItemIds><item value="ItemMalformed"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="10.0"/></item></RewardStatus></item>
          <item><Id value="ColNullExpire"/><TargetItemIds><item value="ItemNullExpire"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus></item>
          <item><Id value="ColEmptyExpire"/><TargetItemIds><item value="ItemEmptyExpire"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="6.0"/></item></RewardStatus></item>
          <item><Id value="ColFutureExpire"/><TargetItemIds><item value="ItemFutureExpire"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="7.0"/></item></RewardStatus></item>
          <item><Id value="ColMixed"/><TargetItemIds><item value="ItemMixed"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="8.0"/></item></RewardStatus></item>
          <item><Id value="ColMultiPartial"/><TargetItemIds><item value="ItemNullExpire"/><item value="ItemEquipped"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="9.0"/></item></RewardStatus></item>
        </Collections></allm>
        """);
    db.applySchema();
    Phase9Endgame.install(db);
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES(1,10,0,'Hero1',1,60,1000)",
        "CREATE TABLE IF NOT EXISTS p4_account_collection("
            + "account_id INTEGER,category TEXT,collection_id TEXT,"
            + "PRIMARY KEY(account_id,category,collection_id))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_index INTEGER,"
            + "item_id TEXT,stack_count INTEGER,equipped INTEGER,expire_time TEXT)",
        "INSERT INTO character_inventory(character_id,slot_index,item_id,stack_count,equipped,expire_time) VALUES"
            + "(1,0,'ItemEquipped',1,1,NULL),"
            + "(1,-1,'ItemNegSlot',1,0,NULL),"
            + "(1,1,'ItemExpired',1,0,'" + PAST + "'),"
            + "(1,2,'ItemMalformed',1,0,'" + MALFORMED + "'),"
            + "(1,3,'ItemNullExpire',1,0,NULL),"
            + "(1,4,'ItemEmptyExpire',1,0,''),"
            + "(1,5,'ItemFutureExpire',1,0,'" + FUTURE + "'),"
            + "(1,6,'ItemMixed',1,1,NULL),"
            + "(1,7,'ItemMixed',1,0,'" + FUTURE + "')");
  }

  private static void verifyRejections(Database db, Phase9Endgame game) throws Exception {
    rejects(() -> game.collect("ColEquipped"), "equipped item must be rejected");
    Packet equippedWire = dispatchCollect(game, "ColEquipped");
    check(equippedWire.opcode() == 0x39E2 && equippedWire.body()[0] == 1, "0xE990 equipped rejected");

    rejects(() -> game.collect("ColNegSlot"), "negative slot_index item must be rejected");
    Packet negSlotWire = dispatchCollect(game, "ColNegSlot");
    check(negSlotWire.opcode() == 0x39E2 && negSlotWire.body()[0] == 1, "0xE990 neg slot rejected");

    rejects(() -> game.collect("ColExpired"), "expired item must be rejected");
    Packet expiredWire = dispatchCollect(game, "ColExpired");
    check(expiredWire.opcode() == 0x39E2 && expiredWire.body()[0] == 1, "0xE990 expired rejected");

    rejects(() -> game.collect("ColMalformed"), "malformed expire_time must fail closed");
    check(
        scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=10") == 0,
        "no collection rows written for rejected items");
  }

  private static void verifyValidCollections(Database db, Phase9Endgame game) throws Exception {
    check(game.collect("ColNullExpire"), "NULL expire_time permanent item must succeed");
    check(!game.collect("ColNullExpire"), "duplicate collection must return false");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='ItemNullExpire'")
            == 1,
        "hold-to-collect must not consume inventory item");

    Packet emptyWire = dispatchCollect(game, "ColEmptyExpire");
    check(emptyWire.opcode() == 0x39E2 && emptyWire.body()[0] == 0, "0xE990 empty expire_time succeeds");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE account_id=10 AND collection_id='ColEmptyExpire'")
            == 1,
        "empty expire_time row persisted");

    check(game.collect("ColFutureExpire"), "future expire_time bag item must succeed");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE account_id=10 AND collection_id='ColFutureExpire'")
            == 1,
        "future expire_time row persisted");
  }

  private static void verifyMixedOwnershipAndMultiItem(Database db, Phase9Endgame game)
      throws Exception {
    check(game.collect("ColMixed"), "mixed equipped + valid bag item must succeed");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='ItemMixed'")
            == 2,
        "mixed inventory rows preserved");

    rejects(() -> game.collect("ColMultiPartial"), "multi-item with one equipped target must be rejected");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE account_id=10 AND collection_id='ColMultiPartial'")
            == 0,
        "multi-item rejection must not write collection");
  }

  private static Packet dispatchCollect(Phase9Endgame game, String collectionId) throws Exception {
    var payload =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(collectionId))
            .bytes(RoleListBuilder.wstr(""))
            .bytes(RoleListBuilder.wstr(""))
            .bytes(RoleListBuilder.wstr(""))
            .u32(0)
            .u32(0);
    return Phase9GameplayRouter.dispatch(game, buildRequest(0xE990, payload.toByteArray()), null, 0, 0);
  }

  private static Packet buildRequest(int op, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(op, body);
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar query returned no row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean pass, String message) {
    if (!pass) {
      throw new AssertionError("Failed: " + message);
    }
    assertions++;
  }

  private static void rejects(Op op, String message) throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected rejection: " + message);
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
