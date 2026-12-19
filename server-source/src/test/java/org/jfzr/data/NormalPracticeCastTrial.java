package org.jfzr.data;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class NormalPracticeCastTrial {
  static final String TARGET = "RgEvent_Training02";
  static final String START = "Sector01";

  public static void main(String[] args) throws Exception {
    Path source = Path.of(args[0]).toRealPath();
    Path output = Path.of(args[1]).toRealPath();
    Path original = Path.of(args[2]).toRealPath();
    String digest = org.jfzr.world.quest.QuestXmlCorpus.digest(source);
    String expectedSeed = "46f543883b09ebea2d2de9dfe7cb9350d66c265a71ecd413ccb2831642be865e";
    need(expectedSeed.equals(digest), "unapproved static projection");
    need(!output.startsWith(original) && output.getFileName().toString().startsWith("owned-loop-"),
        "not a private scratch directory");
    try (var entries = Files.list(output)) {
      need(entries.findAny().isEmpty(), "scratch must begin empty");
    }
    Path dbFile = output.resolve("test-only.db");
    Files.copy(source, dbFile);
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", Path.of(args[3]).toRealPath().toString());
    System.setProperty("jfzr.frame.mode", "framed");
    try (var database = new Database(dbFile.toString())) {
      setup(database, original);
    }
    var config = ServerConfig.load();
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (var game = ctor.newInstance(config, new Database(dbFile.toString(), config.soloBalance()))) {
      if (Boolean.getBoolean("fixture.changeArchiveAfterBoot")) {
        System.setProperty("jfzr.p14.practiceNativeSdb", output.resolve("absent-after-preflight").toString());
        System.out.println("changed archive configuration after startup preflight");
      }
      var handler = new GameHandler(game);
      var channel = new EmbeddedChannel();
      try {
        var session = seat(game, channel);
        trial(game, handler, session, channel);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void setup(Database database, Path original) throws Exception {
    database.applySchema();
    try (var connection = database.open(); var statement = connection.createStatement()) {
      statement.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      if (Boolean.getBoolean("fixture.drift")) {
        need(statement.executeUpdate("UPDATE StageInfo SET StartingDirection='(0.00,0.00,1.00)' "
            + "WHERE Id='RgEvent_Training02'") == 1, "test-only mismatched pose projection");
      }
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/quest_auxiliary_defaults.sql", "/inventory_capacity_defaults.sql", "/promotion_defaults.sql")) {
        try (var in = NormalPracticeCastTrial.class.getResourceAsStream(resource)) {
          for (var text : Database.splitStatements(new String(in.readAllBytes(), StandardCharsets.UTF_8))) {
            statement.execute(text);
          }
        }
      }
      try (var in = NormalPracticeCastTrial.class.getResourceAsStream("/stage_difficulty_enum.tsv");
          var insert = connection.prepareStatement("INSERT OR IGNORE INTO stage_difficulty_enum VALUES(?,?,?)")) {
        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        for (String line : text.lines().filter(x -> !x.isBlank() && !x.startsWith("#")
            && !x.startsWith("name\t")).toList()) {
          String[] col = line.split("\t", 3);
          insert.setString(1, col[0]);
          insert.setInt(2, Integer.parseInt(col[1]));
          insert.setString(3, col[2]);
          insert.executeUpdate();
        }
      }
    }
    StageLicenseRulesImporter.apply(database, original.toString());
    DungeonReturnMigration.apply(database);
    ProgressionMigration.apply(database, original.toString());
    LauncherMigration.apply(database);
    SkillGrowthMigration.apply(database);
    SkillActionsMigration.apply(database);
    SessionValuesMigration.apply(database, original.toString());
    EquipmentMigration.apply(database, original.toString());
    EquipmentActionMigration.apply(database);
    RoleProtocolMigration.apply(database, original.toString());
    ClassActorStatusMigration.apply(database, original.toString());
    LoginLifecycleMigration.apply(database);
    StageCombatPowerMigration.apply(database, original.toString());
    NpcVitalMigration.apply(database, original.toString());
    VipEffectsMigration.apply(database, original.toString());
    PetInventoryMigration.apply(database);
    GuildMigration.apply(database, original.toString());
    org.jfzr.feature.FeatureSchema.apply(database);
  }

  private static Session seat(GameContext game, EmbeddedChannel channel) throws Exception {
    var account = game.accounts().findOrCreate("owned-restart-test", "");
    var role = game.characters().create(account.id(), 0, "RestartProof", 28);
    try (var db = game.database().open();
        var write = db.prepareStatement("UPDATE game_character SET level=? WHERE id=?")) {
      write.setInt(1, Integer.getInteger("fixture.level", 3));
      write.setLong(2, role.id());
      need(write.executeUpdate() == 1, "anonymous saved eligible-level fixture");
    }
    role = game.characters().findById(role.id());
    game.classSkills().ensureInitialSkills(role.id(), "F_WARRIOR");
    var session = new Session("owned-restart-test", channel, Stage.GAME);
    session.account("owned-restart-test");
    session.accountId(account.id());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private static Packet start(boolean restart) {
    return new Packet(0xD20F, new PacketWriter().u32(ItemHash.of(TARGET)).u32(1).u8(0)
        .bytes(RoleListBuilder.wstr("")).u8(restart ? 1 : 0).u8(0).u8(0).u8(0).u32(0).u32(0).toByteArray());
  }

  private static void trial(GameContext game, GameHandler handler, Session session,
      EmbeddedChannel channel) throws Exception {
    int level = Integer.getInteger("fixture.level", 3);
    int reason = level >= 3 ? 15 : 9;
    boolean canEnter = game.stageLicenses().allowed(session.characterId(), TARGET, "NORMAL");
    need(canEnter == (level >= 3), "origin level-license boundary");
    var oldRoom = session.stageRoom();
    var oldRun = session.dungeonRunId();
    handler.onPacket(session, start(false));
    var frames = outbound(channel);
    boolean shouldOpen = level >= 3 && Boolean.getBoolean("fixture.success");
    if (shouldOpen) {
      need(frames.stream().anyMatch(packet -> packet.opcode() == 0x8D99), "no real entry frame");
      need(TARGET.equals(session.currentStage()) && !session.villageEntry()
          && !java.util.Objects.equals(oldRun, session.dungeonRunId()), "room binding");
      handler.onPacket(session, new Packet(0xFE97, new PacketWriter().u32(0x4ACF6D32).toByteArray()));
      frames = outbound(channel);
      var pose = session.scenePosition();
      need(frames.stream().anyMatch(packet -> packet.opcode() == 0x1DD9)
          && frames.stream().anyMatch(packet -> packet.opcode() == 0x9F65), "identity/load-end missing");
      need(frames.stream().noneMatch(packet -> packet.opcode() == 0x6D54 || packet.opcode() == 0xF704)
          && session.stageRoom().combat().aliveSerials().length == 0, "invented actors");
      need(pose != null && Math.abs(pose[0] - 15.776660) < 1e-5
          && Math.abs(pose[1]) < 1e-5 && Math.abs(pose[2] - 43.204510) < 1e-5,
          "not authored spawn");
      var dir = session.sceneDirection();
      need(dir != null && java.util.Arrays.equals(dir, new float[] {1f, 0f, .02f}), "not authored direction");
      System.out.printf("pid=%d normal=0xD20F/0x8D99/0xFE97/0x1DD9/0x9F65 pose=%s live=0%n",
          ProcessHandle.current().pid(), java.util.Arrays.toString(pose));
      cast(game, handler, session, channel);
      var practiceRoom = session.stageRoom();
      handler.onDisconnect(session);
      need(session.stageRoom() != practiceRoom, "owner room must detach");
      channel.advanceTimeBy(2500, java.util.concurrent.TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      need(outbound(channel).isEmpty(), "disconnected owner received delayed frames");
      return;
    }
    var failure = frames.stream().filter(p -> p.opcode() == 0x050D).findFirst().orElseThrow();
    var expected = org.jfzr.protocol.StageLicenseCodec.failure("RestartProof", reason);
    need(java.util.Arrays.equals(failure.body(), expected), "ordinary entry refusal reason");
    need(frames.stream().noneMatch(p -> p.opcode() == 0x8D99), "unexpected practice binding");
    need(session.villageEntry() && "Ep01Village01".equals(session.currentStage())
        && session.stageRoom() == oldRoom && java.util.Objects.equals(session.dungeonRunId(), oldRun),
        "refusal changed room/run/scene");
    System.out.printf("pid=%d level=%d license=%s failure=0x050D/%d noRoomMutation=true%n",
        ProcessHandle.current().pid(), level, canEnter, reason);
  }

  private static void cast(GameContext game, GameHandler handler, Session session,
      EmbeddedChannel channel) throws Exception {
    try (var db = game.database().open();
        var sel = db.prepareStatement("SELECT level,source FROM character_skill"
            + " WHERE character_id=? AND skill_id='F_DoubleSlash'")) {
      sel.setLong(1, session.characterId());
      try (var row = sel.executeQuery()) {
        need(row.next() && row.getInt(1) == 1
            && java.util.Set.of("Skill.initial", "initial").contains(row.getString(2)),
            "skill not granted by normal initial DAO");
        System.out.printf("learned F_DoubleSlash level=%d source=%s%n", row.getInt(1), row.getString(2));
      }
    }
    double max = session.actorStatusValues().getOrDefault("MaxMp", 0d);
    double before = session.combatPlayerMp();
    need(max > 0 && (before == -1 || before == max), "authoritative spawned mana");
    byte[] body = ordinaryCastBody();
    need(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "production-envelope test required");
    need(org.jfzr.protocol.NativeRequestEnvelope.payload(new Packet(0xA99E, body), 18, 2048).length == 18,
        "known local native sender");
    handler.onPacket(session, new Packet(0xA99E, body));
    var report = outbound(channel);
    var mp = report.stream().filter(packet -> packet.opcode() == 0x221A).map(packet ->
        org.jfzr.protocol.StatusBundleCodec.parse(packet.body())).filter(bundle -> bundle.values().containsKey(
            org.jfzr.protocol.StatusBundleCodec.statusKey("Mp"))).toList();
    double after = session.combatPlayerMp();
    need(session.stageRoom().combat().aliveSerials().length == 0, "no synthetic actor or target");
    if (Boolean.getBoolean("fixture.paid")) {
      double cost = Math.ceil(.06 * max);
      need(max == 190 && cost == 12 && after == 178 && mp.size() == 1,
          "missing real authorized mana debit");
      var bundle = mp.getFirst();
      need(bundle.serial() == session.playerSerial()
          && bundle.values().get(org.jfzr.protocol.StatusBundleCodec.statusKey("Mp")) == after,
          "non-authoritative owner or MP status frame");
      System.out.printf("ordinaryCastPaid 0xA99E->0x221A max=%.0f paid=%.0f after=%.0f targets=0%n",
          max, cost, after);
    } else {
      need(mp.isEmpty() && after == before, "failure changed actual mana");
      System.out.printf("stockEnvelopeReached max=%.0f mpFrame=0 targets=0%n", max);
    }
  }

  private static byte[] ordinaryCastBody() {
    byte[] payload = new PacketWriter().u32(ItemHash.of("F_DoubleSlash")).fieldTag("Param")
        .u16(org.jfzr.protocol.Phase8EconomyCodec.MAP_TAG).u32(0).u16(0).f32(0).u8(40).toByteArray();
    var full = java.nio.ByteBuffer.allocate(6 + payload.length + 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    full.putShort((short) full.capacity()).putShort((short) org.jfzr.protocol.FrameCodec.HASH_NETSTREAM);
    full.putShort((short) 0xA99E).put(payload);
    int checksum = checksum(full.array(), full.position());
    full.order(java.nio.ByteOrder.BIG_ENDIAN).putShort((short) checksum);
    return java.util.Arrays.copyOfRange(full.array(), 6, full.capacity());
  }

  private static int checksum(byte[] frame, int length) {
    int value = 0;
    for (int index = 0; index < length; index++) {
      value ^= (frame[index] & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int polynomial = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ polynomial) & 65535;
      }
    }
    return value;
  }

  private static List<Packet> outbound(EmbeddedChannel channel) {
    var entries = new ArrayList<Packet>();
    for (ByteBuf buffer = channel.readOutbound(); buffer != null; buffer = channel.readOutbound()) {
      try {
        int bytes = buffer.readUnsignedShortLE();
        buffer.readUnsignedShortLE();
        int opcode = buffer.readUnsignedShortLE();
        need(buffer.readableBytes() == bytes - 6, "unexpected frame bytes");
        byte[] body = new byte[buffer.readableBytes()];
        buffer.readBytes(body);
        entries.add(new Packet(opcode, body));
      } finally {
        buffer.release();
      }
    }
    return entries;
  }

  private static void need(boolean yes, String reason) {
    if (!yes) {
      throw new AssertionError(reason);
    }
  }
}
