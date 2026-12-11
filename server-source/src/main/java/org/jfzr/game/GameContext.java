package org.jfzr.game;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloQuality;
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
import org.jfzr.net.KeepAliveScheduler;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.FramePrivacy;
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
import org.jfzr.protocol.SkillBuilder;
import org.jfzr.protocol.StreamHash;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.protocol.WorldStatusPush;
import org.jfzr.protocol.RoleTemplates;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameContext implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private static final Set<Integer> OTHER_ACTOR_OPCODES = Set.of(1477);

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
  private final ConcurrentHashMap<String, Integer> classIdCache = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, String> classCodeCache = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, Optional<String>> defaultStageCache = new ConcurrentHashMap<>();
  private final Object frameLogLock = new Object();
  private BufferedWriter frameLog;

  private GameContext(ServerConfig cfg, Database db) {
    this.config = cfg;
    this.database = db;
    NpcClassifier.bindResourceRoot(cfg.effectiveResourceRoot());
    WarpGateTable.bindResourceRoot(cfg.effectiveResourceRoot());
    WaveSpawner.bindResourceRoot(cfg.effectiveResourceRoot());
    NpcClassifier.bindDatabase(db);
    this.accounts = new AccountDao(db);
    this.characters = new CharacterDao(db);
    this.progression = new CharacterProgressionDao(db);
    this.progressDao = new CharacterProgressDao(db);
    this.tutorialDao = new CharacterTutorialDao(db);
    this.stageLicenseDao = new StageLicenseDao(db);
    this.opcodes = OpcodeRegistry.load();
    this.frameUids = new FrameUidDao(db);
    this.inventories = new InventoryDao(db);
    this.features = new FeatureHandler(this);
    this.classSkills = new ClassSkillDao(db);
    this.weaponUids = new WeaponUidDao(db);
    this.stageInfos = new StageInfoDao(db);

    try {
      Set<String> questNpcNames = new LinkedHashSet<>();
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT DISTINCT AcceptNpc FROM Quest WHERE AcceptNpc IS NOT NULL AND AcceptNpc <> '' UNION SELECT DISTINCT CompleteNpc FROM Quest WHERE CompleteNpc IS NOT NULL AND CompleteNpc <> ''");
          ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          questNpcNames.add(rs.getString(1));
        }
      }
      NpcClassifier.markQuestNpcs(questNpcNames);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[ctx] 注入任务 NPC 名单失败: {}", ex.getMessage());
    }

    this.questDao = new QuestDao(db);
    this.popStageDao = new PopStageDao(db);
    this.equipmentDao = new EquipmentDao(db, cfg.resourceRoot());
    InventoryItemBusiness.bind(db, this.equipmentDao);
    this.playerStatuses = new PlayerStatusCalculator(db, cfg.resourceRoot());
    this.sessions.onRemove(
        removed -> {
          if (removed != null && removed.characterId() > 0) {
            this.playerStatuses.evictCharacter(removed.characterId());
          }
        });
    SkillBuilder.bindDao(this.classSkills);
    this.frameUids.ensureSchema();
    RoleTemplates.bindDatabase(db);
    CreateReplyBuilder.bind(this);
    log.info("角色资料使用独立编码器与持久化业务数据");
    this.frameCodec =
        new FrameCodec(
            cfg.frameMode() == ServerConfig.FrameMode.DUMP
                ? FrameCodec.Mode.DUMP
                : FrameCodec.Mode.FRAMED,
            cfg.frameDumpLimit());
    this.loginFrames = new LoginBusinessFrames(this);
  }

  public static GameContext create(ServerConfig cfg) {
    Locale.preloadAsync(cfg.resourceRoot());
    Database db = new Database(cfg.databasePath(), cfg.soloBalance());
    db.applySchema();
    SoloQuality.activate(db);
    EquipmentMigration.apply(db, cfg.resourceRoot());
    GameplayMigration.apply(db, cfg.resourceRoot());
    FeatureSchema.apply(db, cfg.effectiveResourceRoot());
    GameContext ctx = new GameContext(cfg, db);
    WhoAreYou.selfCheck();
    WorldStatusPush.selfCheck();
    SboxCryptorGenerator.verify();
    if (!StreamHash.selfCheck()) {
      throw new IllegalStateException("StreamHash 自检失败");
    }
    log.info(
        "上下文就绪 | 帧模式={} | opcode 表={} 条 | WhoAreYou={}",
        ctx.frameCodec.mode(),
        ctx.opcodes.size(),
        WhoAreYou.describe(WhoAreYou.buildBody(1)));
    return ctx;
  }

  public int frameUidOf(String key) { return this.frameUids.frameUidOf(key); }
  public ServerConfig config() { return this.config; }
  public Database database() { return this.database; }
  public AccountDao accounts() { return this.accounts; }
  public CharacterDao characters() { return this.characters; }
  public CharacterProgressionDao progression() { return this.progression; }
  public CharacterProgressDao progress() { return this.progressDao; }
  public CharacterTutorialDao tutorials() { return this.tutorialDao; }
  public StageLicenseDao stageLicenses() { return this.stageLicenseDao; }
  public InventoryDao inventories() { return this.inventories; }
  public FeatureHandler features() { return this.features; }
  public ClassSkillDao classSkills() { return this.classSkills; }
  public WeaponUidDao weaponUids() { return this.weaponUids; }
  public StageInfoDao stageInfos() { return this.stageInfos; }
  public QuestDao quests() { return this.questDao; }
  public PopStageDao popStages() { return this.popStageDao; }
  public EquipmentDao equipment() { return this.equipmentDao; }
  public PlayerStatusCalculator playerStatuses() { return this.playerStatuses; }
  public SessionManager sessions() { return this.sessions; }
  public OpcodeRegistry opcodes() { return this.opcodes; }
  public FrameCodec frameCodec() { return this.frameCodec; }
  public LoginBusinessFrames loginFrames() { return this.loginFrames; }
  public Set<Integer> unhandledOpcodes() { return this.unhandledOpcodes; }
  public void recordUnhandledOpcode(int opcode) { this.unhandledOpcodes.add(opcode); }

  QuestRuntimeDao stageQuestRuntime() {
    QuestRuntimeDao current = this.stageQuestRuntime;
    if (current != null) return current;
    synchronized (this) {
      if (this.stageQuestRuntime == null) {
        this.stageQuestRuntime = new QuestRuntimeDao(this.database, true);
      }
      return this.stageQuestRuntime;
    }
  }

  private void appendFrameHex(int opcode, byte[] body) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames") || FramePrivacy.sensitive(opcode)) return;
    if (!Boolean.getBoolean("jfzr.trace.frames")) return;
    try {
      StringBuilder line = new StringBuilder(body.length * 2 + 32);
      line.append("op=0x").append(Integer.toHexString(opcode).toUpperCase());
      line.append(" bodyLen=").append(body.length).append(" body_hex=");
      line.append(HexFormat.of().formatHex(body)).append('\n');
      synchronized (frameLogLock) {
        if (frameLog == null) {
          Files.createDirectories(Path.of("logs"));
          frameLog =
              Files.newBufferedWriter(
                  Path.of("logs/frames_sent.hex"),
                  StandardCharsets.UTF_8,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.APPEND);
        }
        frameLog.write(line.toString());
        frameLog.flush();
      }
    } catch (Throwable ignored) {
    }
  }

  private Packet rewriteCashInfo(Session session, Packet pkt) {
    try {
      String login = session == null ? null : session.account();
      if (login != null && !login.isEmpty()) {
        long accountId = this.accounts().findOrCreate(login, "").id();
        FeatureDb fdb = new FeatureDb(this.database());
        return new Packet(
            pkt.opcode(),
            FeaturePackets.cashInfo(fdb.cashPoint(accountId), fdb.boundCashPoint(accountId)));
      }
      return pkt;
    } catch (RuntimeException ex) {
      return pkt;
    }
  }

  public WriteBatchScope writeBatch(Session session) {
    return WriteBatchScope.open(session.channel());
  }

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

  public void sendPacket(Session session, Packet packet) {
    this.sendPacket(session, packet, false);
  }

  public void sendInventoryDefinition(Session session, byte[] body) {
    this.sendPacket(session, new Packet(60812, body), true);
  }

  private void sendPacket(Session session, Packet packet, boolean skipMetaRewrite) {
    if (session == null) return;
    if (!session.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(packet);
      if (enqueueIfOffLoop(session, () -> this.sendPacket(session, copy, skipMetaRewrite))) return;
    }
    Packet current = packet;
    if (!ProgressionSync.isCapturedExperience(this, session, current)) {
      current = NpcVitalSync.rewrite(this, session, current);
      current = ProgressionSync.rewrite(this, session, current);
      current = InventoryCapacitySync.rewrite(this, session, current);
      current = TownCombatPowerSync.rewrite(this, current);
      current = QuestEquipUnlockSnapshot.rewrite(this, session, current);
      if (current.opcode() == 61256) {
        current = this.rewriteCashInfo(session, current);
      }
      current = EquipmentSync.rewrite(session, current);
      current = TutorialProgressSync.rewrite(this, session, current);
      current = StageLicenseSync.rewrite(this, session, current);
      current = QuestLoginSync.rewrite(this, session, current);
      if (current.opcode() == 16326) {
        try {
          current =
              new Packet(
                  current.opcode(),
                  TutorialNoticeCodec.merge(
                      current.body(), this.features.db().suppressedTutorialNotices()));
        } catch (IllegalArgumentException ex) {
          log.warn("[TutorialNotice] appearance layout not rewritten: {}", ex.getMessage());
        }
      }
      if (current.opcode() == 60812 && WireDiagnostics.frames()) {
        byte[] raw = current.body();
        long reason = -1L;
        if (raw != null && raw.length >= 279) {
          reason =
              (raw[275] & 255L)
                  | ((raw[276] & 255L) << 8)
                  | ((raw[277] & 255L) << 16)
                  | ((raw[278] & 255L) << 24);
        }
        StringBuilder head = new StringBuilder();
        if (raw != null) {
          for (int i = 0; i < raw.length && i < 24; i++) {
            head.append(String.format("%02x", raw[i] & 255));
          }
        }
        log.info("[ed8c] len={} reason={} head={}", raw == null ? -1 : raw.length, reason, head);
      }
      if (!skipMetaRewrite) {
        current = InventoryItemMetadataSync.rewrite(this, session, current);
      }
      if (session.gate() == null || !session.gate().intercept(current.opcode(), current.body())) {
        this.sendRaw(session, current);
      }
    }
  }

  public void sendRaw(Session session, Packet packet) {
    if (!session.channel().eventLoop().inEventLoop()) {
      Packet copy = detached(packet);
      if (enqueueIfOffLoop(session, () -> this.sendRaw(session, copy))) return;
    }
    if (packet.opcode() == 7641) {
      QuestSync.beforeActor(this, session);
    }
    Packet current = ActorEquipmentStatusSync.rewriteCapturedStatus(session, packet);
    if (!OTHER_ACTOR_OPCODES.contains(current.opcode())) {
      int spawnedSerial = 0;
      if (current.opcode() == 63236 && current.body().length >= 8) {
        int popIndex = CombatHandler.readU32Static(current.body(), 0);
        int npcSerial = CombatHandler.readU32Static(current.body(), 4);
        if (session.baseNpcIds().isEmpty()) {
          session.baseNpcIds(this.stageInfos.baseNpcs(session.currentStage(), session.combatSector()));
          session.combatBossSector(
              this.stageInfos.bossSector(session.currentStage(), session.combatSector()));
        }
        session.questNpc(
            npcSerial,
            this.questDao.npcForPopInfo(session.currentStage(), session.combatSector(), popIndex));
        spawnedSerial = npcSerial;
      } else if (current.opcode() == 27988) {
        PacketReader reader = new PacketReader(current.body());
        for (int i = 0; i < 4; i++) QuestCodec.readString(reader);
        spawnedSerial = (int) reader.u32();
      }

      session.stageRoom().combat().noteFrame(session, 0, current.opcode(), current.body());
      MonsterLootSync.noteSpawn(this, session, current);
      if (spawnedSerial != 0
          && this.stageInfos.bossNpc(
              session.currentStage(), session.combatSector(), session.questNpcId(spawnedSerial))) {
        session.stageRoom().combat().setBossSerial(spawnedSerial);
      }

      byte[] body = current.body();
      byte[] wire = FrameCodec.packetBuffer(21984, current.opcode(), body);
      if (session.cryptEnabled()) {
        session.enc().encodeInPlace(wire, 4, wire.length - 4);
      }
      session.countTx(wire.length);
      session.countTxFrame();
      if (WireDiagnostics.frames()) {
        appendFrameHex(current.opcode(), body);
        log.info(
            "[{}] 发帧 op=0x{} len={} body={} {}",
            session,
            Integer.toHexString(current.opcode()).toUpperCase(),
            wire.length,
            FramePrivacy.preview(current.opcode(), body),
            session.cryptEnabled() ? "(已加密)" : "(明文)");
      }
      WriteBatchScope.write(session.channel(), wire);
      ActorEquipmentStatusSync.afterPacket(this, session, current);
      ProgressionSync.afterPacket(this, session, current);
      GuildSync.afterPacket(this, session, current);
      TownCombatPowerSync.afterPacket(this, session, current);
      if (current.opcode() == 7641) {
        InventoryCapacitySync.publish(this, session);
      }
    }
  }

  public void sendRaw(Session session, byte[] rawBytes) {
    if (!session.channel().eventLoop().inEventLoop()) {
      byte[] copy = rawBytes.clone();
      if (enqueueIfOffLoop(session, () -> this.sendRaw(session, copy))) return;
    }
    session.countTx(rawBytes.length);
    WriteBatchScope.write(session.channel(), rawBytes);
  }

  public void sendWorldStatus(Session session) {
    String gwEndpoint = this.config.advertiseHost() + ":" + this.config.gatewayPort();
    byte[] body =
        WorldStatusPush.buildBody(
            this.config.worldName(), gwEndpoint, this.config.worldStatusText());
    log.info(
        "[WorldStatus] 推送 WorldInfo: 世界名='{}' 网关={} 状态={} body={}B",
        this.config.worldName(),
        gwEndpoint,
        this.config.worldStatusText(),
        body.length);
    this.sendPacket(session, new Packet(65389, body));
  }

  public void sendWhoAreYou(Session session, int gameServiceType) {
    if (enqueueIfOffLoop(session, () -> this.sendWhoAreYou(session, gameServiceType))) return;
    byte[] body = WhoAreYou.buildBody(gameServiceType, -118295816, -118295816, 4915326323185448665L);
    byte[] wire = FrameCodec.assemble(21984, 37981, FrameCodec.tail(37981, body));
    try {
      WhoAreYou.Parsed parsed = WhoAreYou.parse(body);
      if (parsed.gameServiceType() != gameServiceType
          || parsed.encKey() != -118295816
          || parsed.decKey() != -118295816) {
        throw new IllegalStateException("WhoAreYou 自校验不一致");
      }
    } catch (RuntimeException ex) {
      log.error("[握手] WhoAreYou 自检失败，拒绝下发并断开: {}", ex.getMessage());
      session.channel().close();
      return;
    }
    log.info(
        "[{}] 下发 WhoAreYou (明文) GST={} frame={}B {}",
        session.stage().label(),
        gameServiceType,
        wire.length,
        WhoAreYou.describe(body));
    log.debug("[握手] WhoAreYou 整帧(明文) = {}", Hex.toHex(wire));
    session.countTx(wire.length);
    session.countTxFrame();
    session.handshakeMeta(gameServiceType, 4915326323185448665L, wire);
    session
        .channel()
        .writeAndFlush(Unpooled.wrappedBuffer(wire))
        .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    session.enableCrypt(-118295816, -118295816);
    session.handshakeDone(true);
    this.assertCryptorStart(session, -118295816, -118295816);
  }

  private void assertCryptorStart(Session session, int encKey, int decKey) {
    if (session.enc() instanceof SboxCryptor encBox) {
      if (encBox.keyInit() != decKey) {
        log.error(
            "[握手] ★下行加密起点 {} != body DecKey 0x{} —— 首帧将错位",
            encBox.keyInit(),
            Integer.toHexString(decKey));
      }
    } else {
      log.warn("[握手] 下行加密器为 {}（非 SboxCryptor）—— 本次未启用流加密", session.enc().name());
    }
    if (session.dec() instanceof SboxCryptor decBox) {
      if (decBox.keyInit() != encKey) {
        log.error(
            "[握手] ★上行解密起点 {} != body EncKey 0x{} —— 首帧将错位",
            decBox.keyInit(),
            Integer.toHexString(encKey));
      }
    } else {
      log.warn("[握手] 上行解密器为 {}（非 SboxCryptor）—— 本次未启用流解密", session.dec().name());
    }
  }

  public int classIdOf(String classCode) {
    if (classCode == null || classCode.isBlank()) return 0;
    Integer cachedId = this.classIdCache.get(classCode);
    if (cachedId != null) return cachedId;
    try (Connection conn = this.database.openReadOnly();
        PreparedStatement ps =
            conn.prepareStatement("SELECT ClassType FROM ClassInfo WHERE Id = ? LIMIT 1")) {
      ps.setString(1, classCode);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String raw = rs.getString(1);
          int parsed = raw == null ? 0 : Integer.parseInt(raw.trim());
          this.classIdCache.put(classCode, parsed);
          return parsed;
        }
      }
    } catch (Exception ex) {
      log.warn("查 ClassInfo 失败 classCode={}: {}", classCode, ex.toString());
    }
    log.warn("ClassInfo 中无职业码 {}，classId 记 0", classCode);
    return 0;
  }

  public String classCodeOf(int classId) {
    String cachedCode = this.classCodeCache.get(classId);
    if (cachedCode != null) return cachedCode;
    try (Connection conn = this.database.openReadOnly();
        PreparedStatement ps =
            conn.prepareStatement("SELECT Id FROM ClassInfo WHERE ClassType = ? LIMIT 1")) {
      ps.setString(1, String.valueOf(classId));
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String found = rs.getString(1);
          if (found != null) {
            this.classCodeCache.put(classId, found);
            return found;
          }
        }
      }
    } catch (Exception ex) {
      log.warn("查 ClassInfo 失败 classId={}: {}", classId, ex.toString());
    }
    log.warn("ClassInfo 中无 ClassType={}，职业码回退为 UNKNOWN", classId);
    return "UNKNOWN";
  }

  public String defaultStageOf(int classId) {
    Optional<String> cachedStage = this.defaultStageCache.get(classId);
    if (cachedStage != null) return cachedStage.orElse(null);
    String code = this.classCodeOf(classId);
    if (code == null || code.isBlank() || "UNKNOWN".equals(code)) return null;
    try (Connection conn = this.database.openReadOnly();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT ci.DefaultStage FROM ClassInfo ci JOIN StageInfo t ON t.Id=ci.DefaultStage WHERE ci.Id=? ORDER BY ci.row_id,t.row_id LIMIT 1")) {
      ps.setString(1, code);
      try (ResultSet rs = ps.executeQuery()) {
        String stage = rs.next() ? rs.getString(1) : null;
        String normalized = (stage != null && !stage.isBlank()) ? stage : null;
        this.defaultStageCache.put(classId, Optional.ofNullable(normalized));
        return normalized;
      }
    } catch (Exception ex) {
      log.warn("查 ClassInfo.DefaultStage 失败 classId={}: {}", classId, ex.toString());
      return null;
    }
  }

  public void seedAppearanceFromFrames(long characterId, String expectedName) {
    CharacterDao.Character found = this.characters.findById(characterId);
    if (found != null && found.name().equals(expectedName)) {
      RoleProtocolMigration.apply(this.database, this.config.resourceRoot());
      this.equipmentDao.ensureDefaults(found.id(), found.classId());
      log.info("[seed] Existing character business state initialized without captured identities: {}", expectedName);
    } else {
      throw new IllegalArgumentException("Unknown character identity");
    }
  }

  public void startAutoAdvance(Session session) {
    if (this.config.autoAdvanceEnabled()) {
      long delaySec = this.config.autoAdvanceSec();
      session
          .channel()
          .eventLoop()
          .schedule(
              () -> {
                if (session.channel().isActive() && !session.shutdownRequested()) {
                  if (session.switchChannelRequested()) {
                    log.info("[AutoAdvance] 客户端已自行请求切频道 —— 无需推进");
                  } else {
                    Packet allow = this.loginFrames.allowSwitchChannel(session);
                    log.info(
                        "[AutoAdvance] ★客户端 {}s 内未请求切频道 → 主动下发 AllowSwitchChannel(0x706C) 引导进入游戏服",
                        delaySec);
                    this.sendPacket(session, allow);
                  }
                }
              },
              delaySec,
              TimeUnit.SECONDS);
    }
  }

  public void startKeepAlive(Session session) {
    if (!this.config.keepAliveEnabled() || !session.handshakeDone() || !session.cryptEnabled()) return;
    if (enqueueIfOffLoop(session, () -> this.startKeepAlive(session))) return;
    session.keepAliveStarted(true);
    KeepAliveScheduler.start(
        session.channel(),
        this.config.keepAliveSec(),
        () -> this.sendRaw(session, new Packet(29539, new byte[0])));
  }

  @Override
  public void close() {
    log.info("关闭上下文");
    this.sessions.closeAll();
    synchronized (frameLogLock) {
      if (frameLog != null) {
        try {
          frameLog.close();
        } catch (IOException ex) {
          log.warn("Frame log close failed", ex);
        } finally {
          frameLog = null;
        }
      }
    }
    this.features.close();
    this.database.close();
  }
}
