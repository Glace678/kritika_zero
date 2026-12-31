// 【模块职责】验证 L013ExpansionFacade 的无受检异常快照构建、异常降级、自动账号解析与未受管协议透传。
// 【上游入口与下游输出】直接测试 L013ExpansionFacade 全部公开静态方法，使用隔离临时 SQLite 与 EmbeddedChannel。
// 【线程模型与不变量】所有测试数据均位于临时目录并在结束时清理；不修改存量共享源码或生产库。
// 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并运行本类 main 方法。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013BookmarkGuardHandler;
import org.jfzr.expansion.l013.L013CrestAdvancementHandler;
import org.jfzr.expansion.l013.L013CrestMakeHandler;
import org.jfzr.expansion.l013.L013ExpansionFacade;
import org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.CrestInfo;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.Snapshot;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec.ItemCollectionEntry;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L013ExpansionFacadeTest {
  private static int assertions;

  private L013ExpansionFacadeTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013ExpansionFacadeTest assertion failed: " + label);
    }
    assertions++;
  }

  private static void prepareResources(Path root) throws Exception {
    Path sdb = Files.createDirectories(root.resolve("Common/Database"));
    String petXml =
        "<allm><Collections>"
            + "<item><Id value=\"Pet_Facade_1\"/>"
            + "<TargetItemIds><item value=\"Item_Pet_Facade_1\"/></TargetItemIds></item>"
            + "<item><Id value=\"Pet_Facade_2\"/>"
            + "<TargetItemIds><item value=\"Item_Pet_Facade_2\"/></TargetItemIds></item>"
            + "</Collections></allm>";
    Files.writeString(sdb.resolve("PetCollectionInfo_CN.xml"), petXml);
    String crestXml =
        "<allm><Collections>"
            + "<item><Id value=\"Crest_Facade_A\"/></item>"
            + "</Collections></allm>";
    Files.writeString(sdb.resolve("CrestCollectionInfo_CN.xml"), crestXml);
  }

  private static void seedTestTables(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(7, 'facade_acc', 'x')");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(701, 7, 0, 'FacadeHero', 1, 70, 100000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER, category TEXT, collection_id TEXT,"
              + " PRIMARY KEY(account_id, category, collection_id))");
    }
    try (Connection conn = db.open();
        PreparedStatement psCol =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
                    + " VALUES(?,?,?)");
        PreparedStatement psTrait =
            conn.prepareStatement("INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(?,?,?)")) {
      psCol.setLong(1, 7L);
      psCol.setString(2, "CREST");
      psCol.setString(3, "Crest_Facade_A");
      psCol.executeUpdate();

      psCol.setLong(1, 7L);
      psCol.setString(2, "PET");
      psCol.setString(3, "Pet_Facade_1");
      psCol.executeUpdate();

      psTrait.setLong(1, 701L);
      psTrait.setString(2, "enhance:Crest_Facade_A");
      psTrait.setInt(3, 3);
      psTrait.executeUpdate();

      psTrait.setLong(1, 701L);
      psTrait.setString(2, "growth:Crest_Facade_A");
      psTrait.setInt(3, 2);
      psTrait.executeUpdate();
    }
  }

  private static Packet wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    byte[] crcInput =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(payload)
            .u8(0)
            .toByteArray();
    for (byte b : crcInput) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(opcode, framed);
  }

  private static Packet buildBookmarkPacket(String collectionId, int flag) {
    byte[] payload =
        new PacketWriter().bytes(RoleListBuilder.wstr(collectionId)).u8(flag).toByteArray();
    return wrapNativeEnvelope(L013ExpansionFacade.OP_BOOKMARK, payload);
  }

  private static Packet readOutboundPacket(EmbeddedChannel channel) {
    channel.runPendingTasks();
    ByteBuf buf = channel.readOutbound();
    if (buf == null) {
      return null;
    }
    try {
      int totalLen = buf.readUnsignedShortLE();
      buf.readUnsignedShortLE(); // netstream hash
      int opcode = buf.readUnsignedShortLE();
      byte[] body = new byte[totalLen - FrameCodec.HEADER_LEN];
      buf.readBytes(body);
      return new Packet(opcode, body);
    } finally {
      buf.release();
    }
  }

  private static void testPartialCrestSnapshotUnchecked(Path tmp) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    Database db = new Database(tmp.resolve("crest.db").toString(), solo);
    try {
      seedTestTables(db);
      Packet okPacket =
          L013ExpansionFacade.buildPartialCrestPacketUnchecked(
              db, 7L, 701L, "facade_acc", "FacadeHero");
      check(okPacket.opcode() == L013PartialCrestSnapshotBuilder.OPCODE, "0xA78D opcode");
      Snapshot decoded = L013PartialCrestSnapshotBuilder.decode(okPacket);
      check("facade_acc".equals(decoded.accountId()), "0xA78D accountName preserved");
      check("FacadeHero".equals(decoded.playerId()), "0xA78D playerName preserved");
      check(decoded.crestInfos().size() == 1, "0xA78D has 1 crest");
      CrestInfo info = decoded.crestInfos().getFirst();
      check(
          "Crest_Facade_A".equals(info.crestId())
              && info.unlockCount() == 1
              && info.enhanceLevel() == 3
              && info.growthStage() == 2,
          "0xA78D crest fields match DB");
    } finally {
      db.close();
    }

    // Closed DB must degrade gracefully to valid empty CrestInfos 0xA78D without throwing
    Packet degradedClosed =
        L013ExpansionFacade.buildPartialCrestPacketUnchecked(
            db, 7L, 701L, "facade_acc", "FacadeHero");
    Snapshot closedSnap = L013PartialCrestSnapshotBuilder.decode(degradedClosed);
    check(closedSnap.crestInfos().isEmpty(), "closed DB degrades to empty CrestInfos");
    check("facade_acc".equals(closedSnap.accountId()), "closed DB keeps accountName");

    // Null DB / invalid IDs / null strings must also degrade gracefully
    Packet degradedNull =
        L013ExpansionFacade.buildPartialCrestPacketUnchecked(null, -1L, 0L, null, null);
    Snapshot nullSnap = L013PartialCrestSnapshotBuilder.decode(degradedNull);
    check(nullSnap.crestInfos().isEmpty(), "null DB degrades to empty CrestInfos");
    check("".equals(nullSnap.accountId()) && "".equals(nullSnap.playerId()), "null names sanitized");
  }

  private static void testSyncItemCollectionUnchecked(Path tmp) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    Database db = new Database(tmp.resolve("sync.db").toString(), solo);
    try {
      seedTestTables(db);
      List<Packet> packets = L013ExpansionFacade.buildSyncItemCollectionPacketsUnchecked(db, 7L);
      check(!packets.isEmpty(), "0x9FB5 returns non-empty packet list");
      List<ItemCollectionEntry> entries = L013SyncItemCollectionCodec.decode(packets.getFirst());
      check(entries.size() == 2, "0x9FB5 contains both CREST and PET entries");
      check(
          entries.stream().anyMatch(e -> "PET:Pet_Facade_1".equals(e.storageKey()) && e.registered()),
          "0x9FB5 includes registered PET:Pet_Facade_1");
    } finally {
      db.close();
    }

    // Closed DB & invalid accountId must degrade gracefully to List.of()
    check(
        L013ExpansionFacade.buildSyncItemCollectionPacketsUnchecked(db, 7L).isEmpty(),
        "closed DB degrades 0x9FB5 to empty list");
    check(
        L013ExpansionFacade.buildSyncItemCollectionPacketsUnchecked(null, -5L).isEmpty(),
        "null DB degrades 0x9FB5 to empty list");
  }

  private static void testTryHandleOnlineAndAccountResolution(Path tmp) throws Exception {
    Path dbFile = tmp.resolve("online.db");
    Path resDir = tmp.resolve("res");
    prepareResources(resDir);

    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResAlt = System.getProperty("jfzr.resourceRoot");
    String prevFrame = System.getProperty("jfzr.frame.mode");
    String prevSolo = System.getProperty("jfzr.solo.enabled");
    try {
      System.setProperty("jfzr.db.path", dbFile.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      System.setProperty("jfzr.resourceRoot", resDir.toString());
      System.setProperty("jfzr.frame.mode", "framed");
      System.setProperty("jfzr.solo.enabled", "true");

      ServerConfig config = ServerConfig.load();
      Database onlineDb = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
      seedTestTables(onlineDb);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, onlineDb)) {
        L013ExpansionFacade.bookmarkGuard().clearRateLimit(7L);

        EmbeddedChannel channel = new EmbeddedChannel();
        try {
          Session session = new Session("l013-facade-test", channel, Stage.GAME);
          session.characterId(701); // accountId intentionally remains -1L to test auto-resolution

          // 1) Null / unmanaged opcodes must return false without sending packets
          check(!L013ExpansionFacade.tryHandleOnline(null, session, null), "null args return false");
          check(
              !L013ExpansionFacade.tryHandleOnline(ctx, session, new Packet(0x1259, new byte[0])),
              "unmanaged opcode 0x1259 returns false");
          check(
              !L013ExpansionFacade.tryHandleOnline(ctx, session, new Packet(0xFFFF, new byte[0])),
              "unmanaged opcode 0xFFFF returns false");
          check(readOutboundPacket(channel) == null, "unmanaged opcodes emit no reply");

          // 2) 0x12A6 with session.accountId() <= 0 resolves account_id via characterId=701
          check(session.accountId() <= 0L, "precondition: session accountId unset");
          Packet markByChar = buildBookmarkPacket("Pet_Facade_1", 1);
          check(
              L013ExpansionFacade.tryHandleOnline(ctx, session, markByChar),
              "0x12A6 handled via characterId fallback");
          Packet reply1 = readOutboundPacket(channel);
          check(
              reply1 != null && reply1.opcode() == L013BookmarkGuardHandler.OP_MARKING_ITEM_COLLECTION_S2C,
              "0x16D2 reply sent");
          PacketReader rr1 = new PacketReader(reply1.body());
          check(rr1.u32() == 0L, "0x16D2 status=0 on characterId fallback");
          check(rr1.u8() == 1, "0x16D2 bookmarked=1");
          check(rr1.u32() == OpcodeHash.hash("Pet_Facade_1"), "0x16D2 collection hash matches");
          check(
              L013BookmarkGuardHandler.listBookmarks(ctx.database(), 7L)
                  .equals(List.of("PET:Pet_Facade_1")),
              "bookmark persisted under resolved accountId=7");

          // 3) 0x12A6 with explicit session.accountId() > 0 works directly
          session.accountId(7L);
          Packet markByAccount = buildBookmarkPacket("Pet_Facade_2", 1);
          check(
              L013ExpansionFacade.tryHandleOnline(ctx, session, markByAccount),
              "0x12A6 handled via explicit session.accountId()");
          Packet reply2 = readOutboundPacket(channel);
          check(reply2 != null && new PacketReader(reply2.body()).u32() == 0L, "0x16D2 status=0");
          check(
              L013BookmarkGuardHandler.listBookmarks(ctx.database(), 7L)
                  .equals(List.of("PET:Pet_Facade_1", "PET:Pet_Facade_2")),
              "second bookmark persisted");

          // 4) Malformed 0x12A6 returns true and sends status=1 0x16D2 rejection frame
          Packet badBookmark = new Packet(L013ExpansionFacade.OP_BOOKMARK, new byte[] {1, 2});
          check(
              L013ExpansionFacade.tryHandleOnline(ctx, session, badBookmark),
              "malformed 0x12A6 still handled by facade");
          Packet badReply = readOutboundPacket(channel);
          check(
              badReply != null
                  && badReply.opcode() == L013BookmarkGuardHandler.OP_MARKING_ITEM_COLLECTION_S2C
                  && new PacketReader(badReply.body()).u32() == 1L,
              "malformed 0x12A6 returns status=1 0x16D2");

          // 5) 0xE990 and 0xB7E4 are routed and emit their expected reply opcodes
          Packet badRegister =
              new Packet(L013ItemCollectionRegisterHandler.OPCODE_REQUEST, new byte[] {0});
          check(
              L013ExpansionFacade.tryHandleOnline(ctx, session, badRegister),
              "0xE990 routed to L013ItemCollectionRegisterHandler");
          Packet regReply = readOutboundPacket(channel);
          check(
              regReply != null
                  && regReply.opcode() == L013ItemCollectionRegisterHandler.OPCODE_REPLY,
              "0xE990 emits 0x39E2 reply");

          Packet badMake = new Packet(L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM, new byte[] {0});
          check(
              L013ExpansionFacade.tryHandleOnline(ctx, session, badMake),
              "0xB7E4 routed to L013CrestMakeHandler");
          Packet makeReply = readOutboundPacket(channel);
          check(
              makeReply != null
                  && makeReply.opcode() == L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM_REPLY
                  && new PacketReader(makeReply.body()).u32() == 1L,
              "malformed 0xB7E4 emits status=1 0x2F0B reply");

          // 6) Verify wiring checklist signatures compile with zero checked exceptions
          verifyWiringSignaturesWithoutCheckedExceptions(ctx, session);

          // 7) 0x12A6 on closed DB catches SQLException and returns status=1 0x16D2
          ctx.database().close();
          Packet closedDbBookmark = buildBookmarkPacket("Pet_Facade_1", 0);
          check(
              L013ExpansionFacade.tryHandleOnline(ctx, session, closedDbBookmark),
              "0x12A6 on closed DB handled safely");
          Packet closedReply = readOutboundPacket(channel);
          check(
              closedReply != null
                  && closedReply.opcode() == L013BookmarkGuardHandler.OP_MARKING_ITEM_COLLECTION_S2C
                  && new PacketReader(closedReply.body()).u32() == 1L,
              "0x12A6 on closed DB returns status=1 0x16D2");
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevRes);
      restoreProperty("jfzr.resourceRoot", prevResAlt);
      restoreProperty("jfzr.frame.mode", prevFrame);
      restoreProperty("jfzr.solo.enabled", prevSolo);
    }
  }

  /**
   * Deliberately declares NO {@code throws} clause to guarantee that every wiring snippet in
   * {@code docs/expansion_wiring/L013_wiring.md} compiles cleanly inside checked-exception-free
   * callers such as {@code RoleBusinessFrames.byOpcode} and {@code Phase9GameplayRouter.handle}.
   */
  private static void verifyWiringSignaturesWithoutCheckedExceptions(
      GameContext ctx, Session clientSession) {
    Packet crestFrame =
        L013ExpansionFacade.buildPartialCrestPacketUnchecked(
            ctx.database(), clientSession.accountId(), clientSession.characterId(), "acc", "hero");
    check(crestFrame.opcode() == L013ExpansionFacade.OP_PARTIAL_CREST_SNAPSHOT, "wiring 0xA78D");

    List<Packet> syncFrames =
        L013ExpansionFacade.buildSyncItemCollectionPacketsUnchecked(
            ctx.database(), clientSession.accountId());
    check(!syncFrames.isEmpty(), "wiring 0x9FB5");

    boolean handled =
        L013ExpansionFacade.tryHandleOnline(
            ctx, clientSession, new Packet(0x0001, new byte[0]));
    check(!handled, "wiring tryHandleOnline passthrough");

    check(
        L013CrestAdvancementHandler.supports(L013ExpansionFacade.OP_ENHANCE_CREST)
            && L013CrestAdvancementHandler.supports(L013ExpansionFacade.OP_GROWTH_CREST)
            && L013CrestAdvancementHandler.supports(L013ExpansionFacade.OP_GROWTH_RESET_CREST),
        "wiring crest advancement opcodes consistent");
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort temp directory cleanup.
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l013-facade-test-");
    try {
      testPartialCrestSnapshotUnchecked(tmp);
      testSyncItemCollectionUnchecked(tmp);
      testTryHandleOnlineAndAccountResolution(tmp);
      System.out.println("L013ExpansionFacadeTest PASSED (" + assertions + " assertions)");
    } finally {
      deleteTree(tmp);
    }
  }
}
