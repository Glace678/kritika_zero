// 【模块职责】验证 Phase9CollectionActivities 道具收藏资格校验（未穿戴、合法槽位、未过期/非法时间 fail-closed）与拒绝诊断。
// 【上下游】直接测试 Phase9CollectionActivities 辅助方法、Phase9Endgame.collect() 及 Phase9GameplayRouter 0xE990 链路。
// 【不变量】仅使用临时目录与隔离 SQLite 库；不修改生产库，保持“持有即收藏、不删除背包道具”语义。
// 【修改指南】扩展收藏准入条件或诊断码时同步补充正反例；运行前先执行 python3 server-source/build.py。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9CollectionEligibilityRegression {
  private static int assertions;

  private Phase9CollectionEligibilityRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Collection eligibility assertion failed: " + label);
    }
    assertions++;
  }

  private static Packet wirePacket(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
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

  private static int statusOf0x39E2(Packet reply, String expectedCollectionId) {
    check(reply != null && reply.opcode() == 0x39E2, "0xE990 reply opcode 0x39E2");
    PacketReader reader = new PacketReader(reply.body());
    int status = (int) reader.u32();
    reader.u32(); // Category
    long hash = reader.u32();
    check(reader.remaining() == 0, "0x39E2 body fully consumed");
    assertCollectionIdHash(hash, expectedCollectionId, "0x39E2");
    return status;
  }

  private static int statusOf0x16D2(Packet reply, int expectedEnabled, String expectedCollectionId) {
    check(reply != null && reply.opcode() == 0x16D2, "0x12A6 reply opcode 0x16D2");
    PacketReader reader = new PacketReader(reply.body());
    int status = (int) reader.u32();
    int enabled = reader.u8();
    long hash = reader.u32();
    check(reader.remaining() == 0, "0x16D2 body fully consumed");
    check(enabled == expectedEnabled, "0x16D2 enabled flag matches request");
    assertCollectionIdHash(hash, expectedCollectionId, "0x16D2");
    return status;
  }

  private static void assertCollectionIdHash(long actualHash, String collectionId, String label) {
    if (collectionId == null || collectionId.isEmpty()) {
      check(actualHash == 0L, label + " 空 collectionId 回落为 CollectionIdHash=0");
      return;
    }
    long expected = Integer.toUnsignedLong(ItemHash.of(collectionId));
    long wrongOpcodeHash = OpcodeHash.hash(collectionId);
    check(
        actualHash == expected,
        label + " CollectionIdHash 必须等于 ItemHash.of(" + collectionId + ")");
    check(
        actualHash != wrongOpcodeHash,
        label + " CollectionIdHash 不得等于 OpcodeHash.hash(" + collectionId + ")");
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        check(rs.next(), "scalar row exists: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void insertItem(
      Database db,
      long charId,
      String itemId,
      int slotIndex,
      int equipped,
      int stackCount,
      String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_id,stack_count,equipped,expire_time,tab) VALUES(?,1,?,1,?,?,?,?,0)")) {
      ps.setLong(1, charId);
      ps.setInt(2, slotIndex);
      ps.setString(3, itemId);
      ps.setInt(4, stackCount);
      ps.setInt(5, equipped);
      ps.setString(6, expireTime);
      ps.executeUpdate();
    }
  }

  private static void expectCollectRejected(
      Phase9Endgame game, Database db, String collectionId, String expectedReason)
      throws Exception {
    try {
      game.collect(collectionId);
      throw new AssertionError("Expected collect rejection for " + collectionId);
    } catch (IllegalArgumentException rejected) {
      check(
          rejected.getMessage() != null && rejected.getMessage().contains(expectedReason),
          "rejection message contains " + expectedReason + ", got: " + rejected.getMessage());
    }
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE collection_id=?",
                collectionId)
            == 0,
        "zero dirty write for " + collectionId);
  }

  private static Path prepareResources(Path root) throws Exception {
    Path sdb = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Col_Equipped"/><TargetItemIds><item value="Item_Equipped"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_NegSlot"/><TargetItemIds><item value="Item_NegSlot"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Expired"/><TargetItemIds><item value="Item_Expired"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Malformed"/><TargetItemIds><item value="Item_Malformed"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_EmptyStack"/><TargetItemIds><item value="Item_EmptyStack"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Missing"/><TargetItemIds><item value="Item_Missing"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_NullExpire"/><TargetItemIds><item value="Item_NullExpire"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_EmptyExpire"/><TargetItemIds><item value="Item_EmptyExpire"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_FutureExpire"/><TargetItemIds><item value="Item_FutureExpire"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_MixedPair"/>
            <TargetItemIds><item value="Item_NullExpire"/><item value="Item_Expired"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_DualRow"/><TargetItemIds><item value="Item_DualRow"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_WireValid"/><TargetItemIds><item value="Item_WireValid"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="5.0"/></item></RewardStatus>
          </item>
        </Collections></allm>""");
    return root;
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Hero',1,70,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER NOT NULL,category TEXT NOT NULL,collection_id TEXT NOT NULL,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + "option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void verifyHelperAndDirectCollect(Database db, Phase9Endgame game)
      throws Exception {
    insertItem(db, 1, "Item_Equipped", 0, 1, 1, null);
    insertItem(db, 1, "Item_NegSlot", -1, 0, 1, null);
    insertItem(db, 1, "Item_Expired", 1, 0, 1, "2020-01-01 00:00:00");
    insertItem(db, 1, "Item_Malformed", 2, 0, 1, "not-a-valid-timestamp");
    insertItem(db, 1, "Item_EmptyStack", 3, 0, 0, null);
    insertItem(db, 1, "Item_NullExpire", 4, 0, 1, null);
    insertItem(db, 1, "Item_EmptyExpire", 5, 0, 1, "");
    insertItem(db, 1, "Item_FutureExpire", 6, 0, 1, "2099-12-31 23:59:59");
    insertItem(db, 1, "Item_DualRow", 0, 1, 1, null);
    insertItem(db, 1, "Item_DualRow", 7, 0, 1, null);
    insertItem(db, 1, "Item_WireValid", 8, 0, 1, "2099-12-31 23:59:59");

    try (Connection conn = db.open()) {
      check(
          !Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_Equipped"),
          "equipped item ineligible");
      check(
          "equipped"
              .equals(Phase9CollectionActivities.diagnoseIneligibleItem(conn, 1, "Item_Equipped")),
          "diagnose equipped");

      check(
          !Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_NegSlot"),
          "slot_index=-1 ineligible");
      check(
          "invalid_slot"
              .equals(Phase9CollectionActivities.diagnoseIneligibleItem(conn, 1, "Item_NegSlot")),
          "diagnose invalid_slot");

      check(
          !Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_Expired"),
          "expired item ineligible");
      check(
          "expired_or_invalid_expire_time"
              .equals(Phase9CollectionActivities.diagnoseIneligibleItem(conn, 1, "Item_Expired")),
          "diagnose expired");

      check(
          !Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_Malformed"),
          "malformed expire_time fail-closed");
      check(
          "expired_or_invalid_expire_time"
              .equals(
                  Phase9CollectionActivities.diagnoseIneligibleItem(conn, 1, "Item_Malformed")),
          "diagnose malformed expire_time");

      check(
          !Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_EmptyStack"),
          "stack_count=0 ineligible");
      check(
          "empty_stack"
              .equals(
                  Phase9CollectionActivities.diagnoseIneligibleItem(conn, 1, "Item_EmptyStack")),
          "diagnose empty_stack");

      check(
          !Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_Missing"),
          "missing item ineligible");
      check(
          "missing_item"
              .equals(Phase9CollectionActivities.diagnoseIneligibleItem(conn, 1, "Item_Missing")),
          "diagnose missing_item");

      check(
          Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_NullExpire"),
          "NULL expire_time eligible");
      check(
          Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_EmptyExpire"),
          "empty expire_time eligible");
      check(
          Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_FutureExpire"),
          "future expire_time eligible");
      check(
          Phase9CollectionActivities.hasEligibleCollectionItem(conn, 1, "Item_DualRow"),
          "dual row with one valid bag copy eligible");
    }

    expectCollectRejected(game, db, "Col_Equipped", "equipped");
    expectCollectRejected(game, db, "Col_NegSlot", "invalid_slot");
    expectCollectRejected(game, db, "Col_Expired", "expired_or_invalid_expire_time");
    expectCollectRejected(game, db, "Col_Malformed", "expired_or_invalid_expire_time");
    expectCollectRejected(game, db, "Col_EmptyStack", "empty_stack");
    expectCollectRejected(game, db, "Col_Missing", "missing_item");
    expectCollectRejected(game, db, "Col_MixedPair", "expired_or_invalid_expire_time");

    check(game.collect("Col_NullExpire"), "collect NULL expire_time succeeds");
    check(!game.collect("Col_NullExpire"), "duplicate collect returns false");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id=?",
                "Item_NullExpire")
            == 1,
        "inventory item preserved after collect");

    check(game.collect("Col_EmptyExpire"), "collect empty expire_time succeeds");
    check(game.collect("Col_FutureExpire"), "collect future expire_time succeeds");
    check(game.collect("Col_DualRow"), "collect dual row succeeds");
  }

  private static void verifyWire0xE990(Database db, Phase9Endgame game) throws Exception {
    Packet equippedReply =
        Phase9GameplayRouter.dispatch(
            game,
            wirePacket(0xE990, "Col_Equipped", "Item_Equipped", "", "Item_Equipped", 0, 0),
            null,
            1,
            100L);
    check(
        statusOf0x39E2(equippedReply, "Col_Equipped") == 1,
        "0xE990 equipped returns status=1");

    Packet negSlotReply =
        Phase9GameplayRouter.dispatch(
            game,
            wirePacket(0xE990, "Col_NegSlot", "Item_NegSlot", "", "Item_NegSlot", 0, 0),
            null,
            1,
            101L);
    check(
        statusOf0x39E2(negSlotReply, "Col_NegSlot") == 1,
        "0xE990 slot_index=-1 returns status=1");

    Packet expiredReply =
        Phase9GameplayRouter.dispatch(
            game,
            wirePacket(0xE990, "Col_Expired", "Item_Expired", "", "Item_Expired", 0, 1),
            null,
            1,
            102L);
    check(
        statusOf0x39E2(expiredReply, "Col_Expired") == 1,
        "0xE990 expired returns status=1");

    Packet malformedReply =
        Phase9GameplayRouter.dispatch(
            game,
            wirePacket(0xE990, "Col_Malformed", "Item_Malformed", "", "Item_Malformed", 0, 2),
            null,
            1,
            103L);
    check(
        statusOf0x39E2(malformedReply, "Col_Malformed") == 1,
        "0xE990 malformed expire_time returns status=1");

    Packet emptyCollectReply =
        Phase9GameplayRouter.dispatch(
            game, wirePacket(0xE990, "", "Item_WireValid", "", "Item_WireValid", 0, 8), null, 1, 104L);
    check(
        statusOf0x39E2(emptyCollectReply, "") == 1,
        "0xE990 空 collectionId 被拒返回 status=1 且 CollectionIdHash=0");

    // 槽位失配：合法物品在 tab=0, slot=8，但请求传入不存在物品的 slot=99。
    Packet wrongSlotReply =
        Phase9GameplayRouter.dispatch(
            game,
            wirePacket(0xE990, "Col_WireValid", "Item_WireValid", "", "Item_WireValid", 0, 99),
            null,
            1,
            105L);
    check(
        statusOf0x39E2(wrongSlotReply, "Col_WireValid") == 1,
        "0xE990 槽位失配返回 status=1");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE collection_id='Col_WireValid'")
            == 0,
        "0xE990 槽位失配不得脏写 p4_account_collection");

    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xE990) == 6,
        "0xE990 denied counter incremented 6 times");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE collection_id IN"
                    + " ('Col_Equipped','Col_NegSlot','Col_Expired','Col_Malformed')")
            == 0,
        "zero dirty writes after 0xE990 rejections");

    Packet validReply =
        Phase9GameplayRouter.dispatch(
            game,
            wirePacket(0xE990, "Col_WireValid", "Item_WireValid", "", "Item_WireValid", 0, 8),
            null,
            1,
            106L);
    check(
        statusOf0x39E2(validReply, "Col_WireValid") == 0,
        "0xE990 valid item returns status=0");
    check(
        scalar(db, "SELECT accepted FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xE990) == 1,
        "0xE990 accepted counter incremented");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_account_collection WHERE account_id=10 AND"
                    + " collection_id='Col_WireValid'")
            == 1,
        "0xE990 valid item persisted to p4_account_collection");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND"
                    + " item_id='Item_WireValid'")
            == 1,
        "0xE990 valid item preserved in character_inventory");

    // 0x12A6 -> 0x16D2 图鉴收藏标记：正常与空串拒绝分支均使用 ItemHash（空串回落 0）。
    Packet bookmarkOk =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x12A6, "Col_WireValid", 1), null, 1, 107L);
    check(
        statusOf0x16D2(bookmarkOk, 1, "Col_WireValid") == 0,
        "0x12A6 合法图鉴收藏返回 status=0 且 CollectionIdHash=ItemHash");
    Packet bookmarkEmpty =
        Phase9GameplayRouter.dispatch(game, wirePacket(0x12A6, "", 1), null, 1, 108L);
    check(
        statusOf0x16D2(bookmarkEmpty, 1, "") == 1,
        "0x12A6 空 collectionId 被拒返回 status=1 且 CollectionIdHash=0");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("phase9-collection-eligibility-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("collection.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        Phase9Endgame game =
            new Phase9Endgame(
                db,
                1,
                resRoot.toString(),
                Clock.fixed(Instant.ofEpochSecond(1_730_000_000L), ZoneOffset.UTC));
        verifyHelperAndDirectCollect(db, game);
        verifyWire0xE990(db, game);
      }
      System.out.println("PASS Phase9CollectionEligibilityRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
