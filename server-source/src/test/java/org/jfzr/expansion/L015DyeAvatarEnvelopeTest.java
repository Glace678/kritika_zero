// 【模块职责】验证 L015DyeAvatarEnvelopeHandler 的严格 CRC-16 尾帧验签、撤销/死亡守卫、本人 WearSync 与安全 AOI 0xA68F 广播。
// 【上游入口与下游输出】独立临时 SQLite 库、临时 XML 目录、反射 GameContext、SpatialAoiGrid.Scenes 与 Netty EmbeddedChannel 驱动处理器并校验回执、邻居包与落库。
// 【线程模型与不变量】每次运行使用独立临时目录并在 finally 中清理，不触碰正式数据库或生产资源；无论是否设置 legacyUplinks，NativeRequestEnvelope 始终严格拒收 0xAA55 假尾帧。
// 【安全修改指南（供人类与轻量 AI 阅读）】须分别以默认参数及 -Djfzr.test.legacyUplinks=true 运行本回归以确认两种模式下均全绿通过。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec;
import org.jfzr.expansion.l015.L015DyeAvatarEnvelopeHandler;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerEquipInfoBuilder;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L015DyeAvatarEnvelopeTest {
  private static final int OP_DYE_AVATAR = L015DyeAvatarEnvelopeHandler.OP_DYE_AVATAR;
  private static final int OP_DYE_RESULT = L015DyeAvatarEnvelopeHandler.OP_DYE_AVATAR_RESULT;
  private static final int OP_DYE_POINT_CHANGED = 44858;
  private static final int OP_SET_OTHER_PLAYER_EQUIPMENT =
      L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_EQUIPMENT;
  private static final int COLOR_A = 101;
  private static final int COLOR_B = 102;
  private static final int COLOR_LEGACY_MAGIC_SUFFIX = 0x55AA0001;
  private static final int COLOR_LEGACY_FIXTURE = 103;
  private static final int COLOR_AOI_A = 104;
  private static final int COLOR_AOI_B = 105;
  private static int assertions;

  private L015DyeAvatarEnvelopeTest() {}

  public static void main(String[] args) throws Exception {
    boolean legacyMode = Boolean.getBoolean("jfzr.test.legacyUplinks");
    Path dir = Files.createTempDirectory("l015-dye-envelope-");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      Path resourceRoot = writeXmlFixture(dir);
      ServerConfig config = buildConfig(dir.resolve("test.db"), resourceRoot.toString());
      db = new Database(config.databasePath(), SoloBalance.VANILLA);
      seedMinimalDb(db);
      ctx = constructContext(config, db);

      Session session = createSelectedSession(ctx, channel);
      verifyRealCrc16SuccessAndReplay(ctx, session, channel, db);
      verifyTamperedOversizedAndWrongOpcodeRejected(ctx, session, channel, db);
      verifyUnselectedSessionRejected(ctx, channel, db);
      verifyLegacyMagicPayloadSuffixEdgeCase(ctx, session, channel, db);
      verifyLegacyUplinkModeCompatibility(ctx, session, channel, db, legacyMode);
      verifyAoiBroadcastAfterDyeCommit(ctx, session, channel, db);
      verifyRevokedAndDeadSessionRejected(ctx, session, channel, db);

      System.out.printf(
          "PASS L015DyeAvatarEnvelopeTest legacyUplinks=%s assertions=%d%n",
          legacyMode, assertions);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(dir);
    }
  }

  private static void verifyRealCrc16SuccessAndReplay(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] rawBody = dyeBody(COLOR_A, COLOR_B);
    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x07, rawBody);

    // Baseline reproduction: direct PlayerEquipInfoBuilder.dyes fails on real CRC-16 trailer.
    boolean baselineFailed = false;
    try {
      PlayerEquipInfoBuilder.dyes(framed.body());
    } catch (IllegalArgumentException expected) {
      baselineFailed = true;
    }
    require(baselineFailed, "direct PlayerEquipInfoBuilder.dyes must reject real CRC-16 trailer");

    L015DyeAvatarEnvelopeHandler.apply(ctx, session, framed);
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(0)),
        "valid CRC-16 0xB566 must return 0xE237 Result=0");
    require(
        hasOpcode(frames, OP_DYE_POINT_CHANGED),
        "positive dye cost must emit DyePointCodec.changed (44858)");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "valid dye request must charge 7+11=18 points (100->82)");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_B)),
        "valid dye request must persist both color channels");

    // Replay identical colors: cost == 0, still returns Result=0, no extra charge, no 44858.
    Packet replay = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x08, rawBody);
    L015DyeAvatarEnvelopeHandler.apply(ctx, session, replay);
    List<FrameRecord> replayFrames = drainFrames(channel);
    require(
        resultCodes(replayFrames).equals(List.of(0)),
        "replaying same colors must return 0xE237 Result=0");
    require(
        !hasOpcode(replayFrames, OP_DYE_POINT_CHANGED),
        "zero-cost replay must not emit DyePointCodec.changed");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "zero-cost replay must leave points unchanged at 82");
  }

  private static void verifyTamperedOversizedAndWrongOpcodeRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] rawBody = dyeBody(COLOR_LEGACY_FIXTURE, COLOR_B);
    Packet valid = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x09, rawBody);

    // 1. Tampered CRC-16 byte
    byte[] tamperedBytes = Arrays.copyOf(valid.body(), valid.body().length);
    tamperedBytes[tamperedBytes.length - 1] ^= 0x01;
    L015DyeAvatarEnvelopeHandler.apply(ctx, session, new Packet(OP_DYE_AVATAR, tamperedBytes));
    List<FrameRecord> tamperedFrames = drainFrames(channel);
    require(
        resultCodes(tamperedFrames).equals(List.of(1)),
        "tampered CRC-16 must return 0xE237 Result=1");
    require(
        !hasOpcode(tamperedFrames, OP_DYE_POINT_CHANGED),
        "tampered CRC-16 must not emit DyePointCodec.changed");

    // 2. Bare payload without 3-byte trailer
    L015DyeAvatarEnvelopeHandler.apply(ctx, session, new Packet(OP_DYE_AVATAR, rawBody));
    require(
        resultCodes(drainFrames(channel)).equals(List.of(1)),
        "bare payload without trailer must return 0xE237 Result=1");

    // 3. Oversized payload (> 2048 bytes)
    byte[] oversizedPayload = new byte[2049];
    Packet oversized = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0A, oversizedPayload);
    L015DyeAvatarEnvelopeHandler.apply(ctx, session, oversized);
    require(
        resultCodes(drainFrames(channel)).equals(List.of(1)),
        "oversized payload must return 0xE237 Result=1");

    // 4. Wrong opcode
    Packet wrongOp = wrapRealCrc16(0x3F91, (byte) 0x0B, rawBody);
    L015DyeAvatarEnvelopeHandler.apply(ctx, session, wrongOp);
    require(
        resultCodes(drainFrames(channel)).equals(List.of(1)),
        "wrong opcode must return 0xE237 Result=1");

    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "rejected requests must not deduct dye points");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_B)),
        "rejected requests must not mutate persisted palette");
  }

  private static void verifyUnselectedSessionRejected(
      GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session unselected = new Session("l015-unselected", channel, Stage.GAME);
    unselected.account("l015user");
    unselected.accountId(1L);
    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0C, dyeBody(COLOR_LEGACY_FIXTURE, COLOR_B));

    L015DyeAvatarEnvelopeHandler.apply(ctx, unselected, framed);
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(1)),
        "unselected session must return 0xE237 Result=1");
    require(
        !hasOpcode(frames, OP_DYE_POINT_CHANGED),
        "unselected session must not emit DyePointCodec.changed");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "unselected session must not deduct dye points");
  }

  private static void verifyLegacyMagicPayloadSuffixEdgeCase(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    // Little-endian bytes of 0x55AA0001 end with 0xAA 0x55, colliding with legacy sentinel.
    byte[] magicSuffixBody = dyeBody(COLOR_A, COLOR_LEGACY_MAGIC_SUFFIX);
    require(
        magicSuffixBody[magicSuffixBody.length - 2] == (byte) 0xAA
            && magicSuffixBody[magicSuffixBody.length - 1] == (byte) 0x55,
        "edge-case stripped payload must end with 0xAA 0x55");

    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0D, magicSuffixBody);
    L015DyeAvatarEnvelopeHandler.apply(ctx, session, framed);
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(0)),
        "valid CRC-16 payload ending with 0xAA 0x55 must succeed via sentinel shield");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "edge-case color must charge 5 points (82->77)");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_LEGACY_MAGIC_SUFFIX)),
        "edge-case color must persist accurately without 3-byte truncation");
  }

  private static void verifyLegacyUplinkModeCompatibility(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db, boolean legacyMode)
      throws Exception {
    byte[] rawBody = dyeBody(COLOR_LEGACY_FIXTURE, COLOR_LEGACY_MAGIC_SUFFIX);
    byte[] aa55Body = Arrays.copyOf(rawBody, rawBody.length + 3);
    aa55Body[rawBody.length] = 0x01;
    aa55Body[rawBody.length + 1] = (byte) 0xAA;
    aa55Body[rawBody.length + 2] = (byte) 0x55;

    L015DyeAvatarEnvelopeHandler.apply(ctx, session, new Packet(OP_DYE_AVATAR, aa55Body));
    List<FrameRecord> frames = drainFrames(channel);
    // NativeRequestEnvelope always enforces strict CRC-16 validation, even with legacyUplinks=true.
    require(
        resultCodes(frames).equals(List.of(1)),
        "strict CRC-16 must reject 0xAA55 fixture with Result=1 (legacyUplinks=" + legacyMode + ")");
    require(
        !hasOpcode(frames, OP_DYE_POINT_CHANGED),
        "rejected 0xAA55 fixture must not emit DyePointCodec.changed");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "rejected 0xAA55 fixture must not deduct points");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_LEGACY_MAGIC_SUFFIX)),
        "rejected 0xAA55 fixture must leave persisted palette unchanged");
  }

  private static void verifyAoiBroadcastAfterDyeCommit(
      GameContext ctx, Session actor, EmbeddedChannel actorChannel, Database db) throws Exception {
    SpatialAoiGrid.Scenes aoiScenes = new SpatialAoiGrid.Scenes();
    actor.villageEntry(true);
    actor.currentStage("Village_Main");
    actor.combatSector("Plaza_1");
    actor.scenePosition(new float[] {0f, 0f, 0f});
    actor.combatPlayerHp(500.0);
    actor.sceneIdentity(
        new RoleBusinessFrames.Scene(
            1001, 1, 1, "PLAYER", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 1, true, true));
    ctx.sessions().add(actor);

    EmbeddedChannel nearChannel = new EmbeddedChannel();
    Session nearPeer =
        createPeerSession(ctx, "l015-near", nearChannel, 2002, 1002, "Village_Main", "Plaza_1", 100f);
    EmbeddedChannel farChannel = new EmbeddedChannel();
    Session farPeer =
        createPeerSession(ctx, "l015-far", farChannel, 2003, 1003, "Village_Main", "Plaza_1", 600f);
    EmbeddedChannel faultyChannel = new EmbeddedChannel();
    faultyChannel
        .pipeline()
        .addFirst(
            new ChannelOutboundHandlerAdapter() {
              @Override
              public void write(
                  ChannelHandlerContext chCtx, Object msg, ChannelPromise promise) {
                throw new IllegalStateException("simulated peer write failure");
              }
            });
    Session faultyPeer =
        createPeerSession(
            ctx, "l015-faulty", faultyChannel, 2004, 1004, "Village_Main", "Plaza_1", 50f);

    try {
      aoiScenes.update(actor);
      aoiScenes.update(nearPeer);
      aoiScenes.update(farPeer);
      aoiScenes.update(faultyPeer);

      Packet dyePacket = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0E, dyeBody(COLOR_AOI_A, COLOR_AOI_B));
      L015DyeAvatarEnvelopeHandler.apply(ctx, aoiScenes, actor, dyePacket);

      List<FrameRecord> actorFrames = drainFrames(actorChannel);
      require(
          resultCodes(actorFrames).equals(List.of(0)),
          "4-arg dye commit must return 0xE237 Result=0 even with faulty peer");
      require(
          hasOpcode(actorFrames, OP_DYE_POINT_CHANGED),
          "4-arg dye commit must emit DyePointCodec.changed (44858)");
      require(
          hasOpcode(actorFrames, 56648)
              && hasOpcode(actorFrames, 48117)
              && hasOpcode(actorFrames, 16326),
          "4-arg dye commit must emit WearSync frames (56648/48117/16326) to actor");
      require(
          !hasOpcode(actorFrames, OP_SET_OTHER_PLAYER_EQUIPMENT),
          "actor must NOT receive its own 0xA68F broadcast");
      require(
          queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 67L,
          "4-arg dye commit must deduct 4+6=10 points (77->67)");
      require(
          AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_AOI_A, 2, COLOR_AOI_B)),
          "4-arg dye commit must persist COLOR_AOI_A and COLOR_AOI_B");

      List<FrameRecord> nearFrames = drainFrames(nearChannel);
      require(
          nearFrames.size() == 1 && nearFrames.get(0).opcode() == OP_SET_OTHER_PLAYER_EQUIPMENT,
          "same-scene AOI neighbor must receive exactly one 0xA68F packet");
      verifyAoiEquipmentPalette(
          nearFrames.get(0).body(),
          "L015Hero",
          1001,
          "L015Avatar",
          new float[] {0.125f, 0.625f, 0.875f, 1.0f},
          new float[] {0.75f, 0.25f, 0.5f, 1.0f});

      require(
          drainFrames(farChannel).isEmpty(),
          "far AOI peer must not receive 0xA68F");
      require(
          drainFrames(faultyChannel).isEmpty(),
          "faulty peer must not receive 0xA68F");
    } finally {
      aoiScenes.forget(actor);
      aoiScenes.forget(nearPeer);
      aoiScenes.forget(farPeer);
      aoiScenes.forget(faultyPeer);
      nearChannel.finishAndReleaseAll();
      farChannel.finishAndReleaseAll();
      faultyChannel.finishAndReleaseAll();
    }
  }

  private static void verifyRevokedAndDeadSessionRejected(
      GameContext ctx, Session actor, EmbeddedChannel actorChannel, Database db) throws Exception {
    SpatialAoiGrid.Scenes aoiScenes = new SpatialAoiGrid.Scenes();
    EmbeddedChannel nearChannel = new EmbeddedChannel();
    Session nearPeer =
        createPeerSession(ctx, "l015-guard-near", nearChannel, 2005, 1005, "Village_Main", "Plaza_1", 80f);
    EmbeddedChannel revokedChannel = new EmbeddedChannel();
    Session revokedSession = createSelectedSession(ctx, revokedChannel);
    revokedSession.villageEntry(true);
    revokedSession.currentStage("Village_Main");
    revokedSession.combatSector("Plaza_1");
    revokedSession.scenePosition(new float[] {0f, 0f, 0f});
    revokedSession.revoke();

    try {
      aoiScenes.update(actor);
      aoiScenes.update(nearPeer);

      // 1. Revoked session with valid CRC-16 packet must be rejected
      Packet validPacket1 =
          wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0F, dyeBody(COLOR_A, COLOR_B));
      L015DyeAvatarEnvelopeHandler.apply(ctx, aoiScenes, revokedSession, validPacket1);
      List<FrameRecord> revokedFrames = drainFrames(revokedChannel);
      require(
          resultCodes(revokedFrames).equals(List.of(1)),
          "revoked session must receive 0xE237 Result=1");
      require(
          !hasOpcode(revokedFrames, OP_DYE_POINT_CHANGED),
          "revoked session must not emit DyePointCodec.changed");
      require(
          drainFrames(nearChannel).isEmpty(),
          "revoked session must not broadcast 0xA68F to AOI neighbors");
      require(
          queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 67L,
          "revoked session must not deduct dye points");

      // 2. Dead character (combatPlayerHp <= 0 with recorded MaxHp) must be rejected
      actor.villageEntry(false);
      actor.actorStatusValues(Map.of("MaxHp", 1000.0));
      actor.combatPlayerHp(0.0);
      Packet validPacket2 =
          wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x10, dyeBody(COLOR_A, COLOR_B));
      L015DyeAvatarEnvelopeHandler.apply(ctx, aoiScenes, actor, validPacket2);
      List<FrameRecord> deadFrames = drainFrames(actorChannel);
      require(
          resultCodes(deadFrames).equals(List.of(1)),
          "dead character must receive 0xE237 Result=1");
      require(
          !hasOpcode(deadFrames, OP_DYE_POINT_CHANGED),
          "dead character must not emit DyePointCodec.changed");
      require(
          drainFrames(nearChannel).isEmpty(),
          "dead character must not broadcast 0xA68F to AOI neighbors");
      require(
          queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 67L,
          "dead character must not deduct dye points");
      require(
          AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_AOI_A, 2, COLOR_AOI_B)),
          "revoked and dead requests must not mutate persisted palette");
    } finally {
      aoiScenes.forget(actor);
      aoiScenes.forget(nearPeer);
      nearChannel.finishAndReleaseAll();
      revokedChannel.finishAndReleaseAll();
    }
  }

  private static Session createPeerSession(
      GameContext ctx,
      String id,
      EmbeddedChannel channel,
      int charId,
      int serial,
      String stage,
      String sector,
      float posX) {
    Session peer = new Session(id, channel, Stage.GAME);
    peer.characterId(charId);
    peer.playerSerial(serial);
    peer.villageEntry(true);
    peer.currentStage(stage);
    peer.combatSector(sector);
    peer.scenePosition(new float[] {posX, 0f, 0f});
    ctx.sessions().add(peer);
    return peer;
  }

  private static void verifyAoiEquipmentPalette(
      byte[] body,
      String expectedPlayer,
      int expectedSerial,
      String expectedAvatarItem,
      float[] expectedChannel1Rgba,
      float[] expectedChannel2Rgba) {
    PacketReader reader = new PacketReader(body);
    require(expectedPlayer.equals(readWstr(reader)), "0xA68F PlayerId must match actor");
    require((int) reader.u32() == expectedSerial, "0xA68F Serial must match actorSerial");
    require(reader.u16() == 17592 && reader.u16() == 52878, "0xA68F EquipRenderInfo header");
    int count = (int) reader.u32();
    require(count >= 1, "0xA68F EquipRenderInfo must contain worn avatar");

    boolean foundAvatar = false;
    for (int i = 0; i < count; i++) {
      require(reader.u16() == OpcodeHash.hash16("item_first_" + i), "item_first_" + i);
      require(reader.u16() == OpcodeHash.hash16("pair"), "pair tag");
      int tab = reader.u16();
      int slot = reader.u16();
      require(reader.u16() == OpcodeHash.hash16("item_second_" + i), "item_second_" + i);
      require(reader.u16() == OpcodeHash.hash16("Apple::RenderItem"), "RenderItem tag");
      String itemId = readWstr(reader);
      if (!itemId.isEmpty()) {
        readWstr(reader); // OptionId
        reader.u32(); // EnhanceLevel
        readF32(reader); // Durability
        reader.u8(); // IsVisible
        reader.u8(); // IsBroken
        readWstr(reader); // GradeId
        readWstr(reader); // GivenName
        require(reader.u16() == OpcodeHash.hash16("ChannelColors"), "ChannelColors tag");
        require(reader.u16() == 14652, "ChannelColors array tag");
        int colorCount = (int) reader.u32();
        List<float[]> colors = new ArrayList<>(colorCount);
        for (int c = 0; c < colorCount; c++) {
          colors.add(
              new float[] {readF32(reader), readF32(reader), readF32(reader), readF32(reader)});
        }
        readWstr(reader); // PetInfoId
        reader.u32(); // PetExp
        if (tab == 1 && slot == 1 && expectedAvatarItem.equals(itemId)) {
          foundAvatar = true;
          require(colorCount == 3, "0xA68F avatar ChannelColors count must be 3 (channels 0..2)");
          require(
              Arrays.equals(colors.get(1), expectedChannel1Rgba),
              "0xA68F channel 1 RGBA must match newly dyed COLOR_AOI_A");
          require(
              Arrays.equals(colors.get(2), expectedChannel2Rgba),
              "0xA68F channel 2 RGBA must match newly dyed COLOR_AOI_B");
        }
      }
    }
    require(foundAvatar, "0xA68F EquipRenderInfo must include dyed avatar item");
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    require(codeUnits >= 1, "wstring codeUnits >= 1");
    byte[] bytes = reader.bytes(codeUnits * 2);
    return new String(bytes, 0, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static float readF32(PacketReader reader) {
    return Float.intBitsToFloat((int) reader.u32());
  }

  private static Session createSelectedSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("l015-selected", channel, Stage.GAME);
    session.account("l015user");
    session.accountId(1L);
    session.playerSerial(1001);
    var role = ctx.characters().findById(1L);
    require(role != null, "seeded character must exist");
    session.selectCharacter(role);
    return session;
  }

  private static byte[] dyeBody(int firstColor, int secondColor) {
    return new PacketWriter()
        .fieldTag("DyeAvatarInfos").u16(14652).u32(1)
        .fieldTag("item_0").fieldTag("7ce804c3ad055c82c36ff80e34bab0c5").u32(1).u32(1)
        .fieldTag("DyeChannelInfos").u16(52878).u32(2)
        .u32(1).u32(firstColor).u32(2).u32(secondColor)
        .toByteArray();
  }

  private static Packet wrapRealCrc16(int opcode, byte seq, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
      value = ((value << 1) ^ poly) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private record FrameRecord(int opcode, int firstU32, byte[] body) {}

  private static List<FrameRecord> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var out = new ArrayList<FrameRecord>();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      try {
        while (buf.isReadable()) {
          int at = buf.readerIndex();
          int size = buf.getUnsignedShortLE(at);
          require(size >= 6 && size <= buf.readableBytes(), "complete outbound frame");
          int opcode = buf.getUnsignedShortLE(at + 4);
          int firstU32 = size >= 10 ? buf.getIntLE(at + 6) : -1;
          byte[] body = new byte[size - FrameCodec.HEADER_LEN];
          buf.getBytes(at + FrameCodec.HEADER_LEN, body);
          out.add(new FrameRecord(opcode, firstU32, body));
          buf.skipBytes(size);
        }
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static List<Integer> resultCodes(List<FrameRecord> frames) {
    return frames.stream()
        .filter(f -> f.opcode() == OP_DYE_RESULT)
        .map(FrameRecord::firstU32)
        .toList();
  }

  private static boolean hasOpcode(List<FrameRecord> frames, int opcode) {
    return frames.stream().anyMatch(f -> f.opcode() == opcode);
  }

  private static Path writeXmlFixture(Path baseDir) throws IOException {
    Path resourceRoot = baseDir.resolve("res");
    Path dbDir = resourceRoot.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);

    String dyeXml =
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + colorXml(0, "(1.0,1.0,1.0,1.0)")
            + colorXml(COLOR_A, "(0.25,0.5,0.75,1.0)")
            + colorXml(COLOR_B, "(0.9,0.2,0.4,1.0)")
            + colorXml(COLOR_LEGACY_MAGIC_SUFFIX, "(0.1,0.8,0.3,1.0)")
            + colorXml(COLOR_LEGACY_FIXTURE, "(0.6,0.3,0.9,1.0)")
            + colorXml(COLOR_AOI_A, "(0.125,0.625,0.875,1.0)")
            + colorXml(COLOR_AOI_B, "(0.75,0.25,0.5,1.0)")
            + "</ColorInfoList></AvatarDyeColorInfo></Root>";
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), dyeXml);

    String guildXml =
        "<Root><GuildInfo>"
            + "<MaxLevel value=\"2\"/>"
            + "<XpTable><item value=\"0\"/><item value=\"100\"/></XpTable>"
            + "<ConnectionGainGuildXp value=\"10\"/>"
            + "<SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/>"
            + "<Skills><item><Id value=\"SoloGuildSkill\"/></item></Skills>"
            + "</GuildInfo></Root>";
    Files.writeString(dbDir.resolve("GuildInfo.xml"), guildXml);

    Path formulaDir = resourceRoot.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    Path repoFormulaDir = Path.of("resource-minimal/Common/Script/Formula");
    if (Files.isRegularFile(repoFormulaDir.resolve("PlayerStatus.lua"))
        && Files.isRegularFile(repoFormulaDir.resolve("UpdateStatus.lua"))) {
      Files.copy(repoFormulaDir.resolve("PlayerStatus.lua"), formulaDir.resolve("PlayerStatus.lua"));
      Files.copy(repoFormulaDir.resolve("UpdateStatus.lua"), formulaDir.resolve("UpdateStatus.lua"));
    } else {
      Files.writeString(
          formulaDir.resolve("PlayerStatus.lua"),
          "PlayerStatus = {};\n"
              + "PlayerStatus[\"DEFAULT\"] = {};\n"
              + "PlayerStatus[\"DEFAULT\"][\"MaxHp\"] = {};"
              + " PlayerStatus[\"DEFAULT\"][\"MaxHp\"].Basis = 100;"
              + " PlayerStatus[\"DEFAULT\"][\"MaxHp\"].Increment = 50;\n"
              + "PlayerStatus[\"DEFAULT\"][\"MaxMp\"] = {};"
              + " PlayerStatus[\"DEFAULT\"][\"MaxMp\"].Basis = 150;"
              + " PlayerStatus[\"DEFAULT\"][\"MaxMp\"].Increment = 20;\n"
              + "PlayerStatus[\"DEFAULT\"][\"AttackPower\"] = {};"
              + " PlayerStatus[\"DEFAULT\"][\"AttackPower\"].Basis = 10;"
              + " PlayerStatus[\"DEFAULT\"][\"AttackPower\"].Increment = 4;\n");
      Files.writeString(formulaDir.resolve("UpdateStatus.lua"), "");
    }
    return resourceRoot;
  }

  private static String colorXml(int colorIndex, String rgba) {
    return "<item><key value=\"" + colorIndex + "\"/><value value=\"" + rgba + "\"/></item>";
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedMinimalDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement s = conn.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70, membership_max INTEGER NOT NULL DEFAULT 30, reset_time TEXT NOT NULL DEFAULT '06:00')");
      s.execute("INSERT OR IGNORE INTO fatigue_rule VALUES(1, 70, 30, '06:00')");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT DEFAULT '', base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY, fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL, PRIMARY KEY(character_id, selector))");
      s.execute("CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      s.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT DEFAULT ''");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER, source TEXT, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER, inventory_tab TEXT, enabled INTEGER, required_unlock TEXT)");
      s.execute("INSERT OR IGNORE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT, PRIMARY KEY(character_id, equip_part))");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("INSERT OR IGNORE INTO DefaultStatusData VALUES(1,'MaxHp','Int64',''),(2,'MaxMp','Int',''),(3,'AttackPower','Float','')");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','99'),('novice_join_level','99')");
      s.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY, state TEXT DEFAULT 'NONE', left_at TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, grade TEXT DEFAULT 'UNKNOWN')");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
      s.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, skill_id))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
              + " Dyeable TEXT, EquipInfo_EquipPart TEXT, EquipInfo_PetInfoId TEXT DEFAULT '',"
              + " EquipInfo_EquipmentSetInfo TEXT DEFAULT '', EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',"
              + " EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '',"
              + " EquipInfo_BaseStatusId TEXT DEFAULT '', EquipInfo_MaxDurability REAL DEFAULT 100,"
              + " EquipInfo_EquipCategory TEXT DEFAULT '', EquipInfo_LimitLevel TEXT DEFAULT '1',"
              + " src_file TEXT DEFAULT '')");
      s.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " ClassType INTEGER, ActionListId TEXT, StageDefaultActionId TEXT,"
              + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER,"
              + " Scale TEXT, EquipCategories TEXT DEFAULT 'SWORD', BaseStatusId TEXT DEFAULT '')");
      s.execute(
          "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, ActionListId,"
              + " StageDefaultActionId, VillageDefaultActionId,"
              + " DefaultCustomizing_SelectedSkinColorIndex, Scale, EquipCategories, BaseStatusId)"
              + " VALUES(1, 'WARRIOR', 1, 'ACT_WARRIOR', 'IDLE', 'V_IDLE', 0, '(1,1,1)', 'SWORD', '')");
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, reported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, tutorial_id))");
      s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL DEFAULT 'test')");
      s.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT 'test')");
      s.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT DEFAULT '', SkillDetailInfo_MinLevelToLearn TEXT DEFAULT '1')");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER, part_type TEXT, mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER, source TEXT, PRIMARY KEY(character_id, part_type))");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT, field_path TEXT, value_type TEXT, value TEXT, PRIMARY KEY(scope, field_path))");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_value(scope TEXT, character_id INTEGER, field_path TEXT, value_type TEXT, value TEXT, PRIMARY KEY(scope, character_id, field_path))");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER)");
      s.execute("INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(0,22),(1,15),(2,15),(3,20)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT, status_type TEXT, value TEXT, PRIMARY KEY(class_id, status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_slot_index(slot_name TEXT PRIMARY KEY, slot_index INTEGER)");
      s.execute("INSERT OR IGNORE INTO equipment_slot_index VALUES('MAIN_WEAPON', 0)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      s.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
              + " character_id INTEGER, slot_key INTEGER, slot_index INTEGER,"
              + " item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_row_id INTEGER,"
              + " item_id TEXT, tab INTEGER, equipped INTEGER, grade TEXT DEFAULT 'NORMAL',"
              + " durability REAL DEFAULT 100.0, stack_count INTEGER DEFAULT 1,"
              + " enhance_level INTEGER DEFAULT 0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER,"
              + " instance INTEGER, visible INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, tab, slot))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER, tab INTEGER,"
              + " slot INTEGER, visible INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, tab, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER, channel INTEGER, color INTEGER, PRIMARY KEY(instance, channel))");
      s.execute("CREATE TABLE IF NOT EXISTS AvatarDyePaletteInfo(IsNormal TEXT, PaletteColorTable TEXT, RequiredDyePoint TEXT)");

      s.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l015user', 'test')");
      s.execute("INSERT INTO game_character(id, account_id, name, class_id, level, slot_index) VALUES(1, 1, 'L015Hero', 1, 60, 0)");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id, skill_points) VALUES(1, 0)");
      s.execute("INSERT INTO ItemInfo(row_id, Id, Grade, Dyeable, EquipInfo_EquipPart) VALUES(5841, 'L015Avatar', 'NORMAL', 'true', 'HEAD')");
      s.execute("INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_row_id, item_id, tab, equipped) VALUES(5841, 1, 1, 1, 5841, 5841, 'L015Avatar', 4, 1)");
      s.execute("INSERT INTO p3_worn(character_id, tab, slot, instance) VALUES(1, 1, 1, 5841)");
      s.execute("INSERT INTO account_dye_point(account_id, points) VALUES(1, 100)");
      s.execute(
          "INSERT INTO AvatarDyePaletteInfo(IsNormal, PaletteColorTable, RequiredDyePoint) VALUES"
              + "('true','" + COLOR_A + "','7'),"
              + "('true','" + COLOR_B + "','11'),"
              + "('true','" + COLOR_LEGACY_MAGIC_SUFFIX + "','5'),"
              + "('true','" + COLOR_LEGACY_FIXTURE + "','3'),"
              + "('true','" + COLOR_AOI_A + "','4'),"
              + "('true','" + COLOR_AOI_B + "','6')");
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      require(rs.next(), "missing row for query: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean passed, String message) {
    assertions++;
    if (!passed) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
