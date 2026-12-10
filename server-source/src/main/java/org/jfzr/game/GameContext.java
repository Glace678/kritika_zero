package org.jfzr.game;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import java.util.concurrent.RejectedExecutionException;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.crypto.SboxCryptorGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.GameplayMigration;
import org.jfzr.data.Locale;
import org.jfzr.data.RoleProtocolMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.FrameUidDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.PopStageDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.WeaponUidDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryCapacitySync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.InventoryItemMetadataSync;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.QuestEquipUnlockSnapshot;
import org.jfzr.protocol.QuestLoginSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleTemplates;
import org.jfzr.protocol.SkillBuilder;
import org.jfzr.protocol.StreamHash;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.protocol.WorldStatusPush;
import org.jfzr.net.KeepAliveScheduler;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameContext implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private final ServerConfig config;
  private final Database database;
  private final AccountDao accounts;
  private final CharacterDao characters;
  private final CharacterProgressionDao progression;
  private final CharacterProgressDao progressDao;
  private final CharacterTutorialDao tutorialDao;
  private final StageLicenseDao stageLicenseDao;
  private final SessionManager sessions = new SessionManager();
  private final OpcodeRegistry opcodes;
  private final FrameUidDao frameUids;
  private final InventoryDao inventories;
  private final FeatureHandler features;
  private final ClassSkillDao classSkills;
  private final WeaponUidDao weaponUids;
  private final StageInfoDao stageInfos;
  private final QuestDao questDao;
  private volatile QuestRuntimeDao stageQuestRuntime;
  private final PopStageDao popStageDao;
  private final EquipmentDao equipmentDao;
  private final PlayerStatusCalculator playerStatuses;
  private final FrameCodec frameCodec;
  private final LoginBusinessFrames loginFrames;
  private final Set<Integer> unhandledOpcodes = ConcurrentHashMap.newKeySet();
  private final Object FRAME_LOG_LOCK = new Object();
  private BufferedWriter frameLog;
  private static final Set<Integer> OTHER_ACTOR_OPCODES = Set.of(1477);
  private static final String OFFICIAL_ROLE = "\u6d6e\u751f\u5982\u68a6\u5f61";

  private GameContext(ServerConfig var1, Database var2) {
    this.config = var1;
    this.database = var2;
    NpcClassifier.bindResourceRoot(var1.effectiveResourceRoot());
    org.jfzr.protocol.WarpGateTable.bindResourceRoot(var1.effectiveResourceRoot());
    org.jfzr.protocol.WaveSpawner.bindResourceRoot(var1.effectiveResourceRoot());
    NpcClassifier.bindDatabase(var2);
    this.accounts = new AccountDao(var2);
    this.characters = new CharacterDao(var2);
    this.progression = new CharacterProgressionDao(var2);
    this.progressDao = new CharacterProgressDao(var2);
    this.tutorialDao = new CharacterTutorialDao(var2);
    this.stageLicenseDao = new StageLicenseDao(var2);
    this.opcodes = OpcodeRegistry.load();
    this.frameUids = new FrameUidDao(var2);
    this.inventories = new InventoryDao(var2);
    this.features = new FeatureHandler(this);
    this.classSkills = new ClassSkillDao(var2);
    this.weaponUids = new WeaponUidDao(var2);
    this.stageInfos = new StageInfoDao(var2);

    try {
      LinkedHashSet var3 = new LinkedHashSet();

      try (
        Connection var4 = var2.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT DISTINCT AcceptNpc FROM Quest WHERE AcceptNpc IS NOT NULL AND AcceptNpc <> '' UNION SELECT DISTINCT CompleteNpc FROM Quest WHERE CompleteNpc IS NOT NULL AND CompleteNpc <> ''"
        );
        ResultSet var6 = var5.executeQuery();
      ) {
        while (var6.next()) {
          var3.add(var6.getString(1));
        }
      }

      NpcClassifier.markQuestNpcs(var3);
    } catch (SQLException | RuntimeException var15) {
      log.warn("[ctx] \u6ce8\u5165\u4efb\u52a1 NPC \u540d\u5355\u5931\u8d25: {}", var15.getMessage());
    }

    this.questDao = new QuestDao(var2);
    this.popStageDao = new PopStageDao(var2);
    this.equipmentDao = new EquipmentDao(var2, var1.resourceRoot());
    InventoryItemBusiness.bind(var2, this.equipmentDao);
    this.playerStatuses = new PlayerStatusCalculator(var2, var1.resourceRoot());
    SkillBuilder.bindDao(this.classSkills);
    this.frameUids.ensureSchema();
    RoleTemplates.bindDatabase(var2);
    CreateReplyBuilder.bind(this);
    log.info("\u89d2\u8272\u8d44\u6599\u4f7f\u7528\u72ec\u7acb\u7f16\u7801\u5668\u4e0e\u6301\u4e45\u5316\u4e1a\u52a1\u6570\u636e");
    this.frameCodec = new FrameCodec(var1.frameMode() == ServerConfig.FrameMode.DUMP ? FrameCodec.Mode.DUMP : FrameCodec.Mode.FRAMED, var1.frameDumpLimit());
    this.loginFrames = new LoginBusinessFrames(this);
  }

  public static GameContext create(ServerConfig var0) {
    Locale.preloadAsync(var0.resourceRoot());
    Database var1 = new Database(var0.databasePath(), var0.soloBalance());
    var1.applySchema();
    org.jfzr.balance.SoloQuality.activate(var1);
    EquipmentMigration.apply(var1, var0.resourceRoot());
    GameplayMigration.apply(var1, var0.resourceRoot());
    FeatureSchema.apply(var1, var0.effectiveResourceRoot());
    GameContext var2 = new GameContext(var0, var1);
    WhoAreYou.selfCheck();
    WorldStatusPush.selfCheck();
    SboxCryptorGenerator.verify();
    if (!StreamHash.selfCheck()) {
      throw new IllegalStateException("StreamHash \u81ea\u68c0\u5931\u8d25");
    } else {
      log.info(
        "\u4e0a\u4e0b\u6587\u5c31\u7eea | \u5e27\u6a21\u5f0f={} | opcode \u8868={} \u6761 | WhoAreYou={}",
        new Object[]{var2.frameCodec.mode(), var2.opcodes.size(), WhoAreYou.describe(WhoAreYou.buildBody(1))}
      );
      return var2;
    }
  }

  public int frameUidOf(String var1) {
    return this.frameUids.frameUidOf(var1);
  }

  private void appendFrameHex(Session var0, int var1, byte[] var2) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames") || org.jfzr.protocol.FramePrivacy.sensitive(var1)) return;
    if (!Boolean.getBoolean("jfzr.trace.frames")) return;
    try {
      StringBuilder var3 = new StringBuilder(var2.length * 2 + 32);
      var3.append("op=0x").append(Integer.toHexString(var1).toUpperCase());
      var3.append(" bodyLen=").append(var2.length);
      var3.append(" body_hex=");
      var3.append(HexFormat.of().formatHex(var2));
      var3.append('\n');
      synchronized (FRAME_LOG_LOCK) {
        if (frameLog == null) {
          Files.createDirectories(Path.of("logs"));
          frameLog = Files.newBufferedWriter(Path.of("logs/frames_sent.hex"), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }

        frameLog.write(var3.toString());
        frameLog.flush();
      }
    } catch (Throwable var7) {
    }
  }

  public ServerConfig config() {
    return this.config;
  }

  public Database database() {
    return this.database;
  }

  QuestRuntimeDao stageQuestRuntime() {
    // GameHandler owns the first QuestSync before listener startup. Short-lived
    // QuestSync helpers (for example, level-up restore) must never rebuild this.
    QuestRuntimeDao current = this.stageQuestRuntime;
    if (current != null) return current;
    synchronized (this) {
      if (this.stageQuestRuntime == null) {
        this.stageQuestRuntime = new QuestRuntimeDao(this.database, true);
      }
      return this.stageQuestRuntime;
    }
  }

  public AccountDao accounts() {
    return this.accounts;
  }

  public CharacterDao characters() {
    return this.characters;
  }

  public CharacterProgressionDao progression() {
    return this.progression;
  }

  public CharacterProgressDao progress() {
    return this.progressDao;
  }

  public CharacterTutorialDao tutorials() {
    return this.tutorialDao;
  }

  public StageLicenseDao stageLicenses() {
    return this.stageLicenseDao;
  }

  public InventoryDao inventories() {
    return this.inventories;
  }

  public FeatureHandler features() {
    return this.features;
  }

  public ClassSkillDao classSkills() {
    return this.classSkills;
  }

  public WeaponUidDao weaponUids() {
    return this.weaponUids;
  }

  public StageInfoDao stageInfos() {
    return this.stageInfos;
  }

  public QuestDao quests() {
    return this.questDao;
  }

  public PopStageDao popStages() {
    return this.popStageDao;
  }

  public EquipmentDao equipment() {
    return this.equipmentDao;
  }

  public PlayerStatusCalculator playerStatuses() {
    return this.playerStatuses;
  }

  public SessionManager sessions() {
    return this.sessions;
  }

  public OpcodeRegistry opcodes() {
    return this.opcodes;
  }

  public FrameCodec frameCodec() {
    return this.frameCodec;
  }

  public LoginBusinessFrames loginFrames() {
    return this.loginFrames;
  }

  public Set<Integer> unhandledOpcodes() {
    return this.unhandledOpcodes;
  }

  public void recordUnhandledOpcode(int var1) {
    this.unhandledOpcodes.add(var1);
  }

  private Packet rewriteCashInfo(Session var1, Packet var2) {
    try {
      String var3 = var1 == null ? null : var1.account();
      if (var3 != null && !var3.isEmpty()) {
        long var4 = this.accounts().findOrCreate(var3, "").id();
        FeatureDb var6 = new FeatureDb(this.database());
        return new Packet(var2.opcode(), FeaturePackets.cashInfo(var6.cashPoint(var4), var6.boundCashPoint(var4)));
      } else {
        return var2;
      }
    } catch (RuntimeException var7) {
      return var2;
    }
  }

  public WriteBatchScope writeBatch(Session session) {
    return WriteBatchScope.open(session.channel());
  }

  /** Queue cross-channel writes before any session-sensitive frame processing. */
  private static boolean enqueueIfOffLoop(Session session, Runnable task) {
    if (session.channel().eventLoop().inEventLoop()) return false;
    try {
      session.channel().eventLoop().execute(() -> {
        if (session.channel().isActive()) task.run();
      });
    } catch (RejectedExecutionException stopped) {
      session.channel().close();
    }
    return true;
  }

  private static Packet detached(Packet packet) {
    return new Packet(packet.opcode(), packet.body() == null ? null : packet.body().clone());
  }

  public void sendPacket(Session var1, Packet var2) {
    this.sendPacket(var1, var2, false);
  }

  public void sendInventoryDefinition(Session var1, byte[] var2) {
    this.sendPacket(var1, new Packet(60812, var2), true);
  }

  private void sendPacket(Session var1, Packet var2, boolean var3) {
    if (var1 == null) return;
    if (!var1.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(var2);
      if (enqueueIfOffLoop(var1, () -> this.sendPacket(var1, copy, var3))) return;
    }
    if (!ProgressionSync.isCapturedExperience(this, var1, var2)) {
      var2 = NpcVitalSync.rewrite(this, var1, var2);
      var2 = ProgressionSync.rewrite(this, var1, var2);
      var2 = InventoryCapacitySync.rewrite(this, var1, var2);
      var2 = TownCombatPowerSync.rewrite(this, var2);
      var2 = QuestEquipUnlockSnapshot.rewrite(this, var1, var2);
      if (var2.opcode() == 61256) {
        var2 = this.rewriteCashInfo(var1, var2);
      }

      var2 = EquipmentSync.rewrite(var1, var2);
      var2 = TutorialProgressSync.rewrite(this, var1, var2);
      var2 = StageLicenseSync.rewrite(this, var1, var2);
      var2 = QuestLoginSync.rewrite(this, var1, var2);
      if (var2.opcode() == 16326) {
        try {
          var2 = new Packet(var2.opcode(), TutorialNoticeCodec.merge(var2.body(), this.features.db().suppressedTutorialNotices()));
        } catch (IllegalArgumentException var9) {
          log.warn("[TutorialNotice] appearance layout not rewritten: {}", var9.getMessage());
        }
      }

      if (var2.opcode() == 60812 && WireDiagnostics.frames()) {
        byte[] var4 = var2.body();
        long var5 = -1L;
        if (var4 != null && var4.length >= 279) {
          var5 = (long)var4[275] & 255L | ((long)var4[276] & 255L) << 8 | ((long)var4[277] & 255L) << 16 | ((long)var4[278] & 255L) << 24;
        }

        StringBuilder var7 = new StringBuilder();
        if (var4 != null) {
          for (int var8 = 0; var8 < var4.length && var8 < 24; var8++) {
            var7.append(String.format("%02x", var4[var8] & 255));
          }
        }

        log.info("[ed8c] len={} reason={} head={}", new Object[]{var4 == null ? -1 : var4.length, var5, var7});
      }

      if (!var3) {
        var2 = InventoryItemMetadataSync.rewrite(this, var1, var2);
      }

      if (var1.gate() == null || !var1.gate().intercept(var2.opcode(), var2.body())) {
        this.sendRaw(var1, var2);
      }
    }
  }

  public void sendRaw(Session var1, Packet var2) {
    if (!var1.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(var2);
      if (enqueueIfOffLoop(var1, () -> this.sendRaw(var1, copy))) return;
    }
    if (var2.opcode() == 7641) {
      QuestSync.beforeActor(this, var1);
    }

    var2 = ActorEquipmentStatusSync.rewriteCapturedStatus(var1, var2);
    if (!OTHER_ACTOR_OPCODES.contains(var2.opcode())) {
      int var3 = 0;
      if (var2.opcode() == 63236 && var2.body().length >= 8) {
        int var9 = CombatHandler.readU32Static(var2.body(), 0);
        int var11 = CombatHandler.readU32Static(var2.body(), 4);
        if (var1.baseNpcIds().isEmpty()) {
          var1.baseNpcIds(this.stageInfos.baseNpcs(var1.currentStage(), var1.combatSector()));
          var1.combatBossSector(this.stageInfos.bossSector(var1.currentStage(), var1.combatSector()));
        }

        var1.questNpc(var11, this.questDao.npcForPopInfo(var1.currentStage(), var1.combatSector(), var9));
        var3 = var11;
      } else if (var2.opcode() == 27988) {
        PacketReader var4 = new PacketReader(var2.body());

        for (int var5 = 0; var5 < 4; var5++) {
          QuestCodec.readString(var4);
        }

        var3 = (int)var4.u32();
      }

      var1.stageRoom().combat().noteFrame(var1, 0, var2.opcode(), var2.body());
      MonsterLootSync.noteSpawn(this, var1, var2);
      if (var3 != 0 && this.stageInfos.bossNpc(var1.currentStage(), var1.combatSector(), var1.questNpcId(var3))) {
        var1.stageRoom().combat().setBossSerial(var3);
      }

      byte[] var10 = var2.body();
      byte[] var7 = FrameCodec.packetBuffer(21984, var2.opcode(), var10);
      if (var1.cryptEnabled()) var1.enc().encodeInPlace(var7,4,var7.length-4);
      var1.countTx(var7.length);
      var1.countTxFrame();
      if (WireDiagnostics.frames()) {
        appendFrameHex(var1, var2.opcode(), var2.body());
        log.info(
          "[{}] \u53d1\u5e27 op=0x{} len={} body={} {}",
          new Object[]{
            var1,
            Integer.toHexString(var2.opcode()).toUpperCase(),
            var7.length,
            org.jfzr.protocol.FramePrivacy.preview(var2.opcode(), var10),
            var1.cryptEnabled() ? "(\u5df2\u52a0\u5bc6)" : "(\u660e\u6587)"
          }
        );
      }
      WriteBatchScope.write(var1.channel(), var7);
      ActorEquipmentStatusSync.afterPacket(this, var1, var2);
      ProgressionSync.afterPacket(this, var1, var2);
      GuildSync.afterPacket(this, var1, var2);
      TownCombatPowerSync.afterPacket(this, var1, var2);
      if (var2.opcode() == 7641) {
        InventoryCapacitySync.publish(this, var1);
      }
    }
  }

  private byte[] localizeIdentity(Session var1, byte[] var2) {
    if (var2 != null && var2.length >= 12) {
      String var3 = this.sessionLocalName(var1);
      if (var3 == null || var3.isEmpty() || "\u6d6e\u751f\u5982\u68a6\u5f61".equals(var3)) {
        return var2;
      } else {
        return indexOfWstr(var2, "\u6d6e\u751f\u5982\u68a6\u5f61") < 0
          ? var2
          : RoleListBuilder.replaceAllWStrings(var2, "\u6d6e\u751f\u5982\u68a6\u5f61", var3);
      }
    } else {
      return var2;
    }
  }

  private String sessionLocalName(Session var1) {
    try {
      int var2 = var1.characterId();
      if (var2 <= 0) {
        return null;
      } else {
        CharacterDao.Character var3 = this.characters.findById((long)var2);
        return var3 != null ? var3.name() : null;
      }
    } catch (RuntimeException var4) {
      return null;
    }
  }

  private static int indexOfWstr(byte[] var0, String var1) {
    if (var1 != null && !var1.isEmpty()) {
      int var2 = var1.length();
      int var3 = var2 + 1;

      for (int var4 = 0; var4 + 2 <= var0.length; var4++) {
        if ((var0[var4] & 255 | (var0[var4 + 1] & 255) << 8) == var3) {
          int var5 = var4 + 2;
          if (var5 + var2 * 2 <= var0.length) {
            boolean var6 = true;

            for (int var7 = 0; var7 < var2; var7++) {
              int var8 = var0[var5 + var7 * 2] & 255 | (var0[var5 + var7 * 2 + 1] & 255) << 8;
              if (var8 != var1.charAt(var7)) {
                var6 = false;
                break;
              }
            }

            if (var6) {
              return var4;
            }
          }
        }
      }

      return -1;
    } else {
      return -1;
    }
  }

  public void sendRaw(Session var1, byte[] var2) {
    if (!var1.channel().eventLoop().inEventLoop()) {
      byte[] copy = var2.clone();
      if (enqueueIfOffLoop(var1, () -> this.sendRaw(var1, copy))) return;
    }
    var1.countTx(var2.length);
    WriteBatchScope.write(var1.channel(), var2);
  }

  public void sendWorldStatus(Session var1) {
    String var2 = this.config.advertiseHost() + ":" + this.config.gatewayPort();
    byte[] var3 = WorldStatusPush.buildBody(this.config.worldName(), var2, this.config.worldStatusText());
    log.info(
      "[WorldStatus] \u63a8\u9001 WorldInfo: \u4e16\u754c\u540d='{}' \u7f51\u5173={} \u72b6\u6001={} body={}B",
      new Object[]{this.config.worldName(), var2, this.config.worldStatusText(), var3.length}
    );
    this.sendPacket(var1, new Packet(65389, var3));
  }

  public void sendWhoAreYou(Session var1, int var2) {
    if (enqueueIfOffLoop(var1, () -> this.sendWhoAreYou(var1, var2))) return;
    byte[] var3 = WhoAreYou.buildBody(var2, -118295816, -118295816, 4915326323185448665L);
    byte[] var4 = FrameCodec.assemble(21984, 37981, FrameCodec.tail(37981, var3));

    try {
      WhoAreYou.Parsed var5 = WhoAreYou.parse(var3);
      if (var5.gameServiceType() != var2 || var5.encKey() != -118295816 || var5.decKey() != -118295816) {
        throw new IllegalStateException("WhoAreYou \u81ea\u6821\u9a8c\u4e0d\u4e00\u81f4");
      }
    } catch (RuntimeException var6) {
      log.error("[\u63e1\u624b] WhoAreYou \u81ea\u68c0\u5931\u8d25\uff0c\u62d2\u7edd\u4e0b\u53d1\u5e76\u65ad\u5f00: {}", var6.getMessage());
      var1.channel().close();
      return;
    }

    log.info("[{}] \u4e0b\u53d1 WhoAreYou (\u660e\u6587) GST={} frame={}B {}", new Object[]{var1.stage().label(), var2, var4.length, WhoAreYou.describe(var3)});
    log.debug("[\u63e1\u624b] WhoAreYou \u6574\u5e27(\u660e\u6587) = {}", Hex.toHex(var4));
    var1.countTx(var4.length);
    var1.countTxFrame();
    var1.handshakeMeta(var2, 4915326323185448665L, var4);
    var1.channel().writeAndFlush(Unpooled.wrappedBuffer(var4)).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    var1.enableCrypt(-118295816, -118295816);
    var1.handshakeDone(true);
    this.assertCryptorStart(var1, -118295816, -118295816);
  }

  private void assertCryptorStart(Session var1, int var2, int var3) {
    if (var1.enc() instanceof SboxCryptor var4) {
      if (var4.keyInit() != var3) {
        log.error(
          "[\u63e1\u624b] \u2605\u4e0b\u884c\u52a0\u5bc6\u8d77\u70b9 {} != body DecKey 0x{} \u2014\u2014 \u9996\u5e27\u5c06\u9519\u4f4d",
          var4.keyInit(),
          Integer.toHexString(var3)
        );
      }
    } else {
      log.warn(
        "[\u63e1\u624b] \u4e0b\u884c\u52a0\u5bc6\u5668\u4e3a {}\uff08\u975e SboxCryptor\uff09\u2014\u2014 \u672c\u6b21\u672a\u542f\u7528\u6d41\u52a0\u5bc6",
        var1.enc().name()
      );
    }

    if (var1.dec() instanceof SboxCryptor var6) {
      if (var6.keyInit() != var2) {
        log.error(
          "[\u63e1\u624b] \u2605\u4e0a\u884c\u89e3\u5bc6\u8d77\u70b9 {} != body EncKey 0x{} \u2014\u2014 \u9996\u5e27\u5c06\u9519\u4f4d",
          var6.keyInit(),
          Integer.toHexString(var2)
        );
      }
    } else {
      log.warn(
        "[\u63e1\u624b] \u4e0a\u884c\u89e3\u5bc6\u5668\u4e3a {}\uff08\u975e SboxCryptor\uff09\u2014\u2014 \u672c\u6b21\u672a\u542f\u7528\u6d41\u89e3\u5bc6",
        var1.dec().name()
      );
    }
  }

  public int classIdOf(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try (
        Connection var2 = this.database.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT ClassType FROM ClassInfo WHERE Id = ? LIMIT 1");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (var4.next()) {
            String var5 = var4.getString(1);
            return var5 == null ? 0 : Integer.parseInt(var5.trim());
          }
        }
      } catch (Exception var13) {
        log.warn("\u67e5 ClassInfo \u5931\u8d25 classCode={}: {}", var1, var13.toString());
      }

      log.warn("ClassInfo \u4e2d\u65e0\u804c\u4e1a\u7801 {}\uff0cclassId \u8bb0 0", var1);
      return 0;
    } else {
      return 0;
    }
  }

  public String defaultStageOf(int var1) {
    String var2 = this.classCodeOf(var1);
    if (var2 != null && !var2.isBlank() && !"UNKNOWN".equals(var2)) {
      try (
        Connection var3 = this.database.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ci.DefaultStage FROM ClassInfo ci JOIN StageInfo t ON t.Id=ci.DefaultStage WHERE ci.Id=? ORDER BY ci.row_id,t.row_id LIMIT 1"
        );
      ) {
        var4.setString(1, var2);

        try (ResultSet var5 = var4.executeQuery()) {
          if (var5.next()) {
            String var6 = var5.getString(1);
            return var6 != null && !var6.isBlank() ? var6 : null;
          } else {
            return null;
          }
        }
      } catch (Exception var14) {
        log.warn("\u67e5 ClassInfo.DefaultStage \u5931\u8d25 classId={}: {}", var1, var14.toString());
        return null;
      }
    } else {
      return null;
    }
  }

  public void seedAppearanceFromFrames(long var1, String var3) {
    CharacterDao.Character var4 = this.characters.findById(var1);
    if (var4 != null && var4.name().equals(var3)) {
      RoleProtocolMigration.apply(this.database, this.config.resourceRoot());
      this.equipmentDao.ensureDefaults(var4.id(), var4.classId());
      log.info("[seed] Existing character business state initialized without captured identities: {}", var3);
    } else {
      throw new IllegalArgumentException("Unknown character identity");
    }
  }

  public String classCodeOf(int var1) {
    try (
      Connection var2 = this.database.open();
      PreparedStatement var3 = var2.prepareStatement("SELECT Id FROM ClassInfo WHERE ClassType = ? LIMIT 1");
    ) {
      var3.setString(1, String.valueOf(var1));

      try (ResultSet var4 = var3.executeQuery()) {
        if (var4.next()) {
          return var4.getString(1);
        }
      }
    } catch (Exception var13) {
      log.warn("\u67e5 ClassInfo \u5931\u8d25 classId={}: {}", var1, var13.toString());
    }

    log.warn("ClassInfo \u4e2d\u65e0 ClassType={}\uff0c\u804c\u4e1a\u7801\u56de\u9000\u4e3a UNKNOWN", var1);
    return "UNKNOWN";
  }

  public void startAutoAdvance(Session var1) {
    if (this.config.autoAdvanceEnabled()) {
      long var2 = (long)this.config.autoAdvanceSec();
      var1.channel()
        .eventLoop()
        .schedule(
          () -> {
            if (var1.channel().isActive()) {
              if (!var1.shutdownRequested()) {
                if (var1.switchChannelRequested()) {
                  log.info("[AutoAdvance] \u5ba2\u6237\u7aef\u5df2\u81ea\u884c\u8bf7\u6c42\u5207\u9891\u9053 \u2014\u2014 \u65e0\u9700\u63a8\u8fdb");
                } else {
                  Packet var4 = this.loginFrames.allowSwitchChannel(var1);
                  log.info(
                    "[AutoAdvance] \u2605\u5ba2\u6237\u7aef {}s \u5185\u672a\u8bf7\u6c42\u5207\u9891\u9053 \u2192 \u4e3b\u52a8\u4e0b\u53d1 AllowSwitchChannel(0x706C) \u5f15\u5bfc\u8fdb\u5165\u6e38\u620f\u670d",
                    var2
                  );
                  this.sendPacket(var1, var4);
                }
              }
            }
          },
          var2,
          TimeUnit.SECONDS
        );
    }
  }

  public void startKeepAlive(Session session) {
    if (!this.config.keepAliveEnabled() || !session.handshakeDone() || !session.cryptEnabled()) return;
    if (enqueueIfOffLoop(session, () -> this.startKeepAlive(session))) return;
    session.keepAliveStarted(true);
    // The existing keepalive is a transport message, not a gameplay burst. A scene gate
    // must not hold it behind pending world packets while the client is still loading.
    KeepAliveScheduler.start(session.channel(), this.config.keepAliveSec(),
        () -> this.sendRaw(session, new Packet(29539, new byte[0])));
  }

  @Override
  public void close() {
    log.info("\u5173\u95ed\u4e0a\u4e0b\u6587");
    synchronized (FRAME_LOG_LOCK) {
      if (frameLog != null) {
        try {
          frameLog.close();
        } catch (IOException var8) {
          log.warn("Frame log close failed", var8);
        } finally {
          frameLog = null;
        }
      }
    }
    this.features.close();
    this.database.close();
  }
}
