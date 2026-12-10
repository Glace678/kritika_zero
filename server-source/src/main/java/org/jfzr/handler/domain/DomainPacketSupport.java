package org.jfzr.handler.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.InventoryTemplateSender;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.game.StarterQuestSync;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 游戏领域处理器共享支撑组件：封装受控回放帧过滤、角色与路线查询、分段下发与字节编解码工具。
 */
public final class DomainPacketSupport {
  private static final Logger log = LoggerFactory.getLogger(DomainPacketSupport.class);

  private final GameContext ctx;
  private final FeatureHandler features;
  private final QuestSync questSync;

  public DomainPacketSupport(GameContext context, FeatureHandler features, QuestSync questSync) {
    this.ctx = Objects.requireNonNull(context, "context");
    this.features = Objects.requireNonNull(features, "features");
    this.questSync = Objects.requireNonNull(questSync, "questSync");
  }

  public GameContext context() { return this.ctx; }
  public FeatureHandler features() { return this.features; }
  public QuestSync questSync() { return this.questSync; }

  /** 发送受控回放捕获帧，过滤任务快照、旧版装备及过期模板并动态重写阶段名。 */
  public void sendCapturedPacket(Session session, Packet packet) {
    if (packet.opcode() == 54262 || QuestCodec.ownsSnapshotOpcode(packet.opcode()) || packet.opcode() == 59898) {
      return;
    }
    Packet toSend = packet;
    if (packet.opcode() == 61962 && session.currentStage() != null) {
      toSend = new Packet(
          packet.opcode(),
          RoleListBuilder.replaceAllWStrings(
              packet.body(), this.ctx.stageInfos().setting("capture_stage"), session.currentStage()));
    }
    this.ctx.sendPacket(session, toSend);
  }

  /** 发送 {@link ServerFrameCatalog} 中按索引记录的单个参考帧。 */
  public void sendBusinessReference(Session session, int frameIndex) {
    GameBatch.Frame frame = new ServerFrameCatalog(this.ctx).frame(session, frameIndex);
    if (frame != null) {
      this.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
    }
  }

  /** 顺序发送指定区段内的全部配置帧。 */
  public void sendConfiguredFrames(Session session, StageInfoDao.Segment segment) {
    for (int index = segment.lo(); index <= segment.hi(); index++) {
      this.sendBusinessReference(session, index);
    }
  }

  /** 下发关卡帧段（{@code data} 走实时业务生成，其余走表驱动区段）。 */
  public void sendStageFrames(Session session, String segmentName) {
    if ("data".equals(segmentName)) {
      this.sendStageData(session, null);
    } else {
      StageInfoDao.Segment segment = this.ctx.stageInfos().frameSegment(session.currentStage(), segmentName);
      if (segment != null) {
        this.sendConfiguredFrames(session, segment);
      }
    }
  }

  /** 生成并下发关卡数据段（支持混沌之塔与常规副本）。 */
  public void sendStageData(Session session, StartStagePacket.Result startRequest) {
    StageBusinessFrames businessFrames = new StageBusinessFrames(this.ctx);
    var tower = session.stageRoom().combat().tower();
    if (tower != null) {
      CharacterDao.Character character = this.charOf(session);
      session.stageRoom().combat().bindCombat(
          this.ctx.database(),
          Path.of(this.ctx.config().effectiveResourceRoot()),
          session,
          tower.level(),
          character.level(),
          this.ctx.stageLicenses().difficulty(session.dungeonDifficulty()));
      this.ctx.sendPacket(session, tower.start(session, startRequest));
      this.ctx.sendPacket(session, tower.geometry(session));
      this.ctx.sendPacket(session, businessFrames.miscs(session));
      this.ctx.sendPacket(session, businessFrames.clock());
      return;
    }
    StageInfoDao.Segment segment = this.ctx.stageInfos().frameSegment(session.currentStage(), "data");
    if (segment != null) {
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        int opcode = ServerFrameCatalog.opcodeAt(index);
        if (opcode == 36249) {
          this.ctx.sendPacket(
              session,
              startRequest == null ? businessFrames.start(session) : businessFrames.start(session, startRequest));
        } else if (opcode == 7263) {
          this.ctx.sendPacket(session, businessFrames.miscs(session));
        } else if (opcode == 60229) {
          this.ctx.sendPacket(session, businessFrames.clock());
        } else if (opcode != 38903 && opcode != 56143 && opcode != 5389) {
          this.sendBusinessReference(session, index);
        }
      }
    } else {
      List<Packet> entryPackets =
          startRequest == null ? businessFrames.entryData(session) : businessFrames.entryData(session, startRequest);
      for (Packet packet : entryPackets) {
        this.ctx.sendPacket(session, packet);
      }
    }
  }

  /** 下发扇区级配置帧段。 */
  public void sendSectorFrames(Session session, String segmentName) {
    if ("clock".equals(segmentName)) {
      this.ctx.sendPacket(session, new StageBusinessFrames(this.ctx).clock());
    } else {
      StageInfoDao.Segment segment =
          this.ctx.stageInfos().sectorSegment(session.currentStage(), session.combatSector(), segmentName);
      if (segment != null) {
        this.sendConfiguredFrames(session, segment);
      }
    }
  }

  /** 查询关卡帧段索引数组（优先数据库绑定，缺失时按规则合成）。 */
  public int[] stageSegment(Session session, String segmentName) {
    String stageId = session != null && session.currentStage() != null && !session.currentStage().isBlank()
        ? session.currentStage()
        : this.ctx.stageInfos().setting("capture_stage");
    try {
      StageInfoDao.Segment segment = this.ctx.stageInfos().frameSegment(stageId, segmentName);
      if (segment != null) {
        log.info("[Game]   ★帧段取自库: {} / {} = #{}-#{}", stageId, segmentName, segment.lo(), segment.hi());
        return seqRange(segment.lo(), segment.hi());
      }
    } catch (RuntimeException ex) {
      log.warn("[Game]   帧段库查询失败: {}", ex.getMessage());
    }

    int[] synthesized = synthesizedSegment(stageId, segmentName);
    if (synthesized != null) {
      log.info("[Game]   ★帧段合成: {} / {} = {} 帧（公共帧 + 本关卡 PopInfo 内容）", stageId, segmentName, synthesized.length);
      return synthesized;
    }
    throw new IllegalStateException("No verified database frame binding: " + stageId + "/" + segmentName);
  }

  private static int[] synthesizedSegment(String stageId, String segmentName) {
    if (stageId == null || stageId.isBlank() || StageSegmentSynthesizer.requiresCapturedScene(stageId)) {
      return null;
    }
    if ("data".equals(segmentName)) {
      return StageSegmentSynthesizer.dataFrames();
    }
    if ("actor".equals(segmentName)) {
      return StageSegmentSynthesizer.actorFrames();
    }
    return null;
  }

  public static int[] seqRange(int lo, int hi) {
    int[] result = new int[Math.max(0, hi - lo + 1)];
    for (int i = 0; i < result.length; i++) {
      result[i] = lo + i;
    }
    return result;
  }

  /** 查询当前会话选中的角色记录。 */
  public CharacterDao.Character charOf(Session session) {
    try {
      return session.characterId() > 0 ? this.ctx.characters().findById((long) session.characterId()) : null;
    } catch (RuntimeException ex) {
      return null;
    }
  }

  /** 查询当前会话角色名。 */
  public String currentName(Session session) {
    CharacterDao.Character character = this.charOf(session);
    return character != null ? character.name() : null;
  }

  /** 判断当前角色是否已完成新手教程。 */
  public boolean isOldCharacter(Session session) {
    CharacterDao.Character character = this.charOf(session);
    if (character == null) {
      return false;
    }
    CharacterProgressDao.Progress progress = this.ctx.progress().find(character.id());
    return progress != null && progress.tutorialDone();
  }

  /** 刷新会话装备快照并下发穿戴外显帧。 */
  public boolean sendSetEquipment(Session session, CharacterDao.Character character, String reason) {
    if (character == null) {
      return false;
    }
    session.equipmentSnapshot(this.ctx.equipment().snapshot(character.id()));
    this.sendCapturedPacket(session, new ServerFrameCatalog(this.ctx).equipment(session, character));
    return true;
  }

  /** 进场后恢复角色的背包模板与物品实例。 */
  public void restoreInventoryAfterEntry(Session session) {
    int pendingCharId = session.pendingInventoryRestore();
    if (pendingCharId > 0) {
      session.pendingInventoryRestore(0);
      if (pendingCharId == session.characterId()) {
        InventoryTemplateSender.sendAll(this.ctx, this.features.db(), session, (long) pendingCharId);
        if (FeatureConfig.INV_TABLE_LOGIN) {
          this.features.pushInventory(session);
        }
        BackpackSender.sendAll(this.ctx, this.features.db(), session, (long) pendingCharId);
      }
    }
  }

  /** 注册当前阶段可接任务列表。 */
  public void registerAvailableQuests(Session session, boolean scanAll) {
    this.questSync.registerStageAvailable(session, scanAll);
  }

  /** 必要时恢复起始主线任务。 */
  public void acceptFirstMainQuestIfNeeded(Session session) {
    if (StarterQuestSync.eligibleTransition(this.ctx, session)) {
      this.questSync.restore(session);
    }
  }

  /** 解析角色进场目标路线（城镇或教程关）。 */
  public EntryRoute resolveEntryRoute(CharacterDao.Character character) {
    String villageId = this.ctx.stageInfos().setting("default_village");
    CharacterProgressDao.Progress progress = null;
    if (character != null) {
      progress = this.ctx.progress().find(character.id());
      if (progress != null && progress.currentVillage() != null && !progress.currentVillage().isBlank()) {
        villageId = progress.currentVillage();
      }
    }
    String routeMode = System.getProperty("jfzr.entryRoute", "tutorial");
    if ("village".equalsIgnoreCase(routeMode)) {
      log.info("[Game]   进场路线=village（强制）→ {}", villageId);
      return new EntryRoute(villageId, this.ctx.stageInfos().startingSector(villageId), true);
    }
    String tutorialStage =
        progress != null && progress.tutorialStage() != null && !progress.tutorialStage().isBlank()
            ? progress.tutorialStage()
            : (character != null ? this.ctx.defaultStageOf(character.classId()) : null);
    if ((!"stage".equalsIgnoreCase(routeMode) && progress != null && progress.tutorialDone())
        || (tutorialStage != null && !tutorialStage.isBlank())) {
      if ("stage".equalsIgnoreCase(routeMode)) {
        log.info("[Game]   进场路线=stage（强制）→ {}", tutorialStage);
        return new EntryRoute(tutorialStage, this.ctx.stageInfos().startingSector(tutorialStage), false);
      }
      boolean tutorialDone = progress != null && progress.tutorialDone();
      if (!tutorialDone) {
        log.info(
            "[Game]   进场路线=tutorial（教程未完成）→ 关卡 {}（角色 '{}' classId={} tutorial_stage={}）",
            tutorialStage,
            character == null ? "?" : character.name(),
            character == null ? -1 : character.classId(),
            progress == null ? "NULL" : progress.tutorialStage());
        return new EntryRoute(tutorialStage, this.ctx.stageInfos().startingSector(tutorialStage), false);
      }
      log.info(
          "[Game]   进场路线=tutorial（教程已完成）→ 城镇 {}（角色 '{}'）",
          villageId,
          character == null ? "?" : character.name());
      return new EntryRoute(villageId, this.ctx.stageInfos().startingSector(villageId), true);
    }
    throw new IllegalStateException("ClassInfo has no valid default stage");
  }

  /** 按诊断开关落盘非敏感上行帧原始十六进制。 */
  public void dumpUplink(int opcode, byte[] body) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames") || FramePrivacy.sensitive(opcode)) {
      return;
    }
    try {
      Path dir = Paths.get("docs", "uplink_dump");
      Files.createDirectories(dir);
      Path file = dir.resolve("uplink.jsonl");
      StringBuilder line = new StringBuilder(64 + body.length * 2);
      line.append("{\"op\":\"0x")
          .append(Integer.toHexString(opcode).toUpperCase())
          .append("\",\"len\":")
          .append(body.length)
          .append(",\"hex\":\"");
      for (byte b : body) {
        line.append(String.format("%02x", b & 0xFF));
      }
      line.append("\"}\n");
      Files.write(file, line.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (Throwable ignored) {
    }
  }

  public static String firstWString(byte[] body) {
    if (body != null && body.length >= 4) {
      try {
        int chars = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
        return chars > 0 && 2 + chars * 2 <= body.length
            ? new String(body, 2, chars * 2, StandardCharsets.UTF_16LE).replace("\u0000", "")
            : "";
      } catch (RuntimeException ignored) {
        return "";
      }
    }
    return "";
  }

  public static int readU32(byte[] buf, int offset) {
    return (buf[offset] & 0xFF)
        | ((buf[offset + 1] & 0xFF) << 8)
        | ((buf[offset + 2] & 0xFF) << 16)
        | ((buf[offset + 3] & 0xFF) << 24);
  }

  public static void writeU32(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
    out.write((value >>> 16) & 0xFF);
    out.write((value >>> 24) & 0xFF);
  }

  public static String readGateName(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    for (int offset = 0; offset + 2 <= body.length; offset++) {
      int len = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
      int asciiEnd = offset + 2 + len;
      if (len > 1 && asciiEnd <= body.length) {
        String ascii = new String(body, offset + 2, len, StandardCharsets.US_ASCII);
        if (ascii.startsWith("StageStartWarpGate") || ascii.startsWith("Warp")) {
          return ascii.replace("\u0000", "");
        }
      }
      int wideEnd = offset + 2 + len * 2;
      if (len > 1 && wideEnd <= body.length) {
        String wide = new String(body, offset + 2, len * 2 - 2, StandardCharsets.UTF_16LE);
        if (wide.startsWith("StageStartWarpGate") || wide.startsWith("Warp")) {
          return wide;
        }
      }
    }
    return "";
  }

  /** 角色进场路由目标描述。 */
  public record EntryRoute(String stage, String sector, boolean village) {}
}
