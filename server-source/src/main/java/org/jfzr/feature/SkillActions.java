// 【模块职责】处理技能学习、技能栏与重置入口中的本地操作。
// 【上游入口与下游输出】GameHandler 传请求，SkillActionCodec 解包，SkillLearningDao 服务学习并返回 SP 变化。
// 【线程模型与不变量】当前角色所属和完整请求是前置；先提交学习再展示技能。
// 【安全修改指南（供人类与轻量 AI 阅读）】改学习规则要对照合法槽位、前置和现金点以外的 SP 来源。

package org.jfzr.feature;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.TreeSet;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SkillActions {
  private static final Logger log = LoggerFactory.getLogger(SkillActions.class);
  private final GameContext ctx;

  public SkillActions(GameContext inputCtx) {
    this.ctx = inputCtx;
  }

  private void publishLearnedSkills(
      Session clientSession,
      CharacterDao.Character currentCharacter,
      SkillLearningDao.Change change,
      int number) {
    SkillInstanceDao skillInstanceDao = new SkillInstanceDao(this.ctx.database());

    for (Entry entry : change.levels().entrySet()) {
      Map lookup =
          skillInstanceDao.value(
              currentCharacter.id(), (String) entry.getKey(), (Integer) entry.getValue());
      this.ctx.sendPacket(
          clientSession,
          new Packet(
              6821,
              ActorInventoryNativeCodec.encode(
                  6821,
                  Map.of(
                      "ActorSerial",
                      Integer.toUnsignedLong(clientSession.playerSerial()),
                      "Skills",
                      List.of(Map.of("Value", lookup)),
                      "RemovedEventOptionSerials",
                      List.of(),
                      "IsLearnSkill",
                      1L,
                      "SkillTabIndex",
                      (long) number))));
    }
  }

  public boolean onPacket(Session clientSession, Packet packet) {
    if (SkillResetSync.handle(this.ctx, clientSession, packet)) {
      return true;
    }

    if (packet.opcode() == 65242) {
      this.quickSlot(clientSession, packet);
      return true;
    }
    if (packet.opcode() != 63728 && packet.opcode() != 62357) {
      return false;
    }

    this.learnSkills(clientSession, packet);
    return true;
  }

  private void learnSkills(Session clientSession, Packet packet) {
    int number = 0;
    List<Integer> entries = new ArrayList<>();

    try {
      SkillActionCodec.Request request = SkillActionCodec.read(packet.opcode(), packet.body());
      number = request.tab();
      request.targets().forEach(target -> entries.add(target.hash()));
      requireLearnAllowed(clientSession);
      CharacterDao.Character currentCharacter =
          this.ctx.characters().findById((long) clientSession.characterId());
      if (currentCharacter == null) {
        throw new IllegalArgumentException("No selected character");
      }

      SkillLearningDao.Change change =
          new SkillLearningDao(this.ctx.database()).learn(currentCharacter.id(), request);
      publishLearnedSkills(clientSession, currentCharacter, change, number);
      this.ctx.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  currentCharacter.name(), 2, (long) change.newSp(), (long) change.oldSp(), 0)));
      this.ctx.sendPacket(
          clientSession, new Packet(16799, SkillActionCodec.result(0, entries, number)));
      clientSession.actorStatusPublishedRevision(null);
      ActorEquipmentStatusSync.publish(this.ctx, clientSession);
      log.info(
          "[skill-learn] char={} levels={} SP {} -> {}",
          new Object[] {currentCharacter.id(), change.levels(), change.oldSp(), change.newSp()});
    } catch (RuntimeException runtimeException) {
      int currentNumber =
          runtimeException instanceof SkillLearningDao.Rejected currentRejected
              ? currentRejected.result
              : 4;
      log.warn(
          "[skill-learn] char={} rejected: {}",
          clientSession.characterId(),
          runtimeException.getMessage());
      this.ctx.sendPacket(
          clientSession,
          new Packet(
              16799,
              SkillActionCodec.result(
                  currentNumber, entries, Math.max(0, Math.min(65535, number)))));
    }
  }

  private void requireLearnAllowed(Session clientSession) {
    if (!WearSync.selected(this.ctx, clientSession)) {
      throw new IllegalArgumentException("No owned character");
    }
    if (!clientSession.villageEntry()) {
      throw new IllegalArgumentException("Skill learning requires village state");
    }
    if (!SkillResetSync.hasLivingHp(clientSession.combatPlayerHp())) {
      throw new IllegalArgumentException("Skill learning requires living state");
    }
  }

  private void quickSlot(Session clientSession, Packet packet) {
    try {
      if (!WearSync.selected(this.ctx, clientSession)) {
        throw new IllegalArgumentException("No owned character");
      }

      var payload = org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 14, 266);
      PacketReader packetReader = new PacketReader(payload);
      int u32 = (int) packetReader.u32();
      String string = QuestCodec.readString(packetReader);
      int u16 = packetReader.u16();
      int currentU32 = (int) packetReader.u32();
      if (packetReader.remaining() != 0
          || u16 != 0
          || u32 < 0
          || u32 > 32
          || currentU32 < -1
          || currentU32 > 1) {
        throw new IllegalArgumentException("Invalid SetQuickSlot payload");
      }

      QuickSlotDao quickSlotDao = new QuickSlotDao(this.ctx.database());
      Map lookup = quickSlotDao.entries((long) clientSession.characterId());
      quickSlotDao.set((long) clientSession.characterId(), u32, u16, currentU32, string);
      Map currentLookup = quickSlotDao.entries((long) clientSession.characterId());
      TreeSet sortedMembers = new TreeSet();
      sortedMembers.addAll(lookup.keySet());
      sortedMembers.addAll(currentLookup.keySet());
      if (u32 > 0) {
        sortedMembers.add(u32);
      }

      for (int number : (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (sortedMembers)) {
        if (number == u32 || !Objects.equals(lookup.get(number), currentLookup.get(number))) {
          QuickSlotDao.Entry entry = (QuickSlotDao.Entry) currentLookup.get(number);
          this.ctx.sendPacket(
              clientSession,
              new Packet(
                  6267,
                  QuickSlotBuilder.build(
                      number,
                      entry == null ? "SKILL" : entry.type(),
                      entry == null ? "" : entry.command())));
        }
      }
    } catch (RuntimeException runtimeException) {
      if (!isRejectedQuickSlot(runtimeException)) {
        throw runtimeException;
      }

      log.debug("[quick-slot] Rejected selector for an authenticated character");
    }
  }

  private static boolean isRejectedQuickSlot(RuntimeException failure) {
    return failure instanceof IllegalArgumentException
        || failure instanceof IndexOutOfBoundsException
        || (failure instanceof IllegalStateException
            && failure.getCause() instanceof IllegalArgumentException);
  }
}
