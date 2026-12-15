/*
 * 【模块职责】编解码任务列表、通知、条件状态与活跃任务变化。
 * 【上游入口与下游输出】QuestSync 发送 0xE9FA 活跃任务变化，QuestLoginSync 复用登录任务快照编码。
 * 【线程模型与不变量】只读 DAO 快照；协议字段不写完成标记，字符串以原生长度单位读写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增字段同步 QuestBusinessPackets，跑 QuestGuideWire 与 zenith_native_journey.py。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.dao.QuestDao;

public final class QuestCodec {
  public static final String STAGE02_QUEST = "Ep01Stage02_002";
  public static final int ACTIVE_CHANGED = 59898;
  public static final int NOTICE = 15742;
  public static final int NOTICE_TAG = 960289610;
  private static final String CAPTURED_TARGET = "WildBoar_Nbase_Named";

  private QuestCodec() {}

  public static boolean ownsSnapshotOpcode(int ownsSnapshotOpcodeIndex) {
    return ownsSnapshotOpcodeIndex == 4227
        || ownsSnapshotOpcodeIndex == 15742
        || ownsSnapshotOpcodeIndex == 5389
        || ownsSnapshotOpcodeIndex == 38903;
  }

  public static byte[] notice(List<String> entries) {
    PacketWriter packetWriter = new PacketWriter().u32(960289610L).u32((long) entries.size());

    for (String text : entries) {
      packetWriter.bytes(RoleListBuilder.wstr(text));
    }

    return packetWriter.toByteArray();
  }

  public static byte[] loginAccepted(
      String loginAcceptedKey,
      String inputLoginAcceptedKey,
      QuestDao.Snapshot inputSnapshot,
      byte[] payload) {
    return loginAccepted(loginAcceptedKey, inputLoginAcceptedKey, inputSnapshot);
  }

  public static byte[] loginAccepted(
      String loginAcceptedKey, String inputLoginAcceptedKey, QuestDao.Snapshot inputSnapshot) {
    return QuestBusinessPackets.login(loginAcceptedKey, inputLoginAcceptedKey, inputSnapshot);
  }

  public static List<String> readNotice(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    if (packetReader.remaining() >= 8 && packetReader.u32() == Integer.toUnsignedLong(960289610)) {
      long u32 = packetReader.u32();
      if (u32 > 8L) {
        throw new IllegalArgumentException("Quest notice limit exceeded");
      } else {
        ArrayList entries = new ArrayList();

        for (int index = 0; (long) index < u32; index++) {
          String currentString = readString(packetReader);
          if (currentString.isEmpty() || entries.contains(currentString)) {
            throw new IllegalArgumentException("Invalid notice id");
          }

          entries.add(currentString);
        }

        if (packetReader.remaining() != 0) {
          throw new IllegalArgumentException("Trailing notice bytes");
        } else {
          return List.copyOf(entries);
        }
      }
    } else {
      throw new IllegalArgumentException("Invalid QuestsOnNoticeList header");
    }
  }

  public static QuestCodec.NoticeChange readNoticeChange(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    List entries = readIds(packetReader, 23000);
    List currentEntries = readIds(packetReader, 58321);
    if (packetReader.remaining() != 0 && packetReader.remaining() != 3) {
      throw new IllegalArgumentException("Trailing notice change bytes");
    } else {
      return new QuestCodec.NoticeChange(entries, currentEntries);
    }
  }

  private static List<String> readIds(PacketReader packetReader, int offset) {
    if (packetReader.remaining() >= 8
        && packetReader.u16() == offset
        && packetReader.u16() == 14652) {
      long u32 = packetReader.u32();
      if (u32 > 8L) {
        throw new IllegalArgumentException("Quest notice limit exceeded");
      } else {
        ArrayList entries = new ArrayList();

        for (int index = 0; (long) index < u32; index++) {
          String currentString = readString(packetReader);
          if (currentString.isEmpty() || entries.contains(currentString)) {
            throw new IllegalArgumentException("Invalid notice id");
          }

          entries.add(currentString);
        }

        return List.copyOf(entries);
      }
    } else {
      throw new IllegalArgumentException("Invalid quest notice change field");
    }
  }

  public static String readString(PacketReader packetReader) {
    if (packetReader.remaining() < 2) {
      throw new IllegalArgumentException("Missing quest string length");
    } else {
      int u16 = packetReader.u16();
      if (u16 >= 1 && u16 <= 512 && u16 * 2 <= packetReader.remaining()) {
        byte[] currentBytes = packetReader.bytes(u16 * 2);
        if (currentBytes[currentBytes.length - 1] == 0
            && currentBytes[currentBytes.length - 2] == 0) {
          String text =
              new String(currentBytes, 0, currentBytes.length - 2, StandardCharsets.UTF_16LE);
          if (text.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Embedded quest string terminator");
          } else {
            return text;
          }
        } else {
          throw new IllegalArgumentException("Unterminated quest string");
        }
      } else {
        throw new IllegalArgumentException("Invalid quest string length");
      }
    }
  }

  public static byte[] states(List<QuestDao.State> stateList) {
    PacketWriter packetWriter =
        new PacketWriter().u16(57287).u16(52878).u32((long) stateList.size());

    for (QuestDao.State state : stateList) {
      packetWriter.u32(Integer.toUnsignedLong(ItemHash.of(state.questId())));
      packetWriter.bytes(RoleListBuilder.wstr(state.state()));
    }

    return packetWriter.toByteArray();
  }

  public static byte[] completed(List<QuestDao.Completed> completedList) {
    PacketWriter packetWriter =
        new PacketWriter()
            .fieldTag("CompletedQuests")
            .fieldTag("associative_array")
            .u32((long) completedList.size());

    for (int index = 0; index < completedList.size(); index++) {
      QuestDao.Completed currentCompleted = (QuestDao.Completed) completedList.get(index);
      packetWriter.bytes(RoleListBuilder.wstr(currentCompleted.questId()));
      packetWriter.fieldTag("item_second_" + index);
      packetWriter.fieldTag("Apple::CompletedQuest").u16(1);
      writeCompletedTime(packetWriter, currentCompleted.completedAt());
      packetWriter.u64(0L);
    }

    return packetWriter.toByteArray();
  }

  public static byte[] removed(
      String removedKey, String inputRemovedKey, boolean enabled, Instant instant) {
    PacketWriter packetWriter =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(removedKey))
            .fieldTag("ChangedQuests")
            .fieldTag("array")
            .u32(1L)
            .fieldTag("item_0")
            .fieldTag("Apple::Protocol::FromServer::QuestSystem::ChangedQuestType")
            .bytes(RoleListBuilder.wstr(inputRemovedKey))
            .u32(enabled ? 4L : 5L)
            .u32(0L);
    if (enabled) {
      writeCompletedTime(packetWriter, instant);
    }

    return packetWriter.u8(0).toByteArray();
  }

  private static void writeCompletedTime(PacketWriter packetWriter, Instant instant) {
    long toEpochSecond = LocalDate.of(1400, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
    long addExact =
        Math.addExact(
            Math.multiplyExact(instant.getEpochSecond() - toEpochSecond, 1000000L),
            (long) (instant.getNano() / 1000));
    packetWriter.fieldTag("CompletedTime").fieldTag("Apple::DateTime").u64(addExact);
  }

  public static byte[] active(String activeKey, QuestDao.Active inputActive, boolean enabled) {
    int protocolState;
    if (enabled) {
      protocolState = 481;
    } else {
      if ("COMPLETABLE".equals(inputActive.state())) {
        protocolState = 483;
      } else {
        protocolState = 385;
      }
    }
    return active(activeKey, inputActive, enabled, protocolState);
  }

  public static byte[] active(
      String activeKey, QuestDao.Active inputActive, boolean enabled, int activeIndex) {
    if (enabled) {
      return genericNpcProgress(activeKey, inputActive, inputActive.objectives());
    } else {
      return "COMPLETABLE".equals(inputActive.state())
          ? QuestBusinessPackets.ready(activeKey, inputActive)
          : genericActive(activeKey, inputActive, false);
    }
  }

  public static byte[] activeSnapshot(
      String activeSnapshotKey, QuestDao.Active inputActive, int activeSnapshotIndex) {
    return genericActive(activeSnapshotKey, inputActive, true);
  }

  public static byte[] playerOwned(byte[] payload, String playerOwnedKey) {
    PacketReader packetReader = new PacketReader(payload);
    readString(packetReader);
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(playerOwnedKey))
        .bytes(Arrays.copyOfRange(payload, packetReader.position(), payload.length))
        .toByteArray();
  }

  public static byte[] genericActive(
      String genericActiveKey, QuestDao.Active inputActive, boolean enabled) {
    return QuestBusinessPackets.active(genericActiveKey, inputActive, enabled);
  }

  public static byte[] genericNpcProgress(
      String genericNpcProgressKey,
      QuestDao.Active inputActive,
      List<QuestDao.Objective> objectiveList) {
    if (objectiveList.isEmpty()) {
      throw new IllegalArgumentException("Missing changed NPC condition");
    } else {
      byte[] currentGenericActive =
          genericActive(
              genericNpcProgressKey,
              new QuestDao.Active(
                  inputActive.questId(),
                  "ACCEPTED",
                  inputActive.objectives(),
                  inputActive.stages()),
              false);
      PacketReader packetReader = new PacketReader(currentGenericActive);
      readString(packetReader);
      packetReader.u32();
      packetReader.u32();
      packetReader.u16();
      packetReader.u16();
      readString(packetReader);
      packetReader.u32();
      put32(currentGenericActive, packetReader.position(), 512);
      PacketReader currentPacketReader =
          new PacketReader(currentGenericActive, currentGenericActive.length - 9);
      if (currentPacketReader.u16() == OpcodeHash.hash16("Changes")
          && currentPacketReader.u16() == OpcodeHash.hash16("array")
          && currentPacketReader.u32() == 0L) {
        PacketWriter packetWriter =
            new PacketWriter()
                .bytes(Arrays.copyOf(currentGenericActive, currentGenericActive.length - 9))
                .fieldTag("Changes")
                .fieldTag("array")
                .u32((long) objectiveList.size());

        for (int index = 0; index < objectiveList.size(); index++) {
          QuestDao.Objective currentObjective = (QuestDao.Objective) objectiveList.get(index);
          if (!inputActive.objectives().contains(currentObjective)
              || currentObjective.remaining() < 0
              || currentObjective.required() < currentObjective.remaining()) {
            throw new IllegalArgumentException(
                "Changed NPC objective does not match active snapshot");
          }

          packetWriter
              .fieldTag("item_" + index)
              .fieldTag("Apple::Protocol::FromServer::QuestSystem::ChangeType")
              .bytes(RoleListBuilder.wstr("Value"))
              .bytes(RoleListBuilder.wstr(""))
              .bytes(RoleListBuilder.wstr(currentObjective.type()))
              .bytes(RoleListBuilder.wstr(currentObjective.key()));

          for (int currentIndex = 0; currentIndex < 5; currentIndex++) {
            packetWriter.bytes(RoleListBuilder.wstr(""));
          }

          packetWriter
              .u32((long) (currentObjective.required() - currentObjective.remaining()))
              .u32((long) currentObjective.required());
        }

        return packetWriter.u8(0).toByteArray();
      } else {
        throw new IllegalArgumentException("Unexpected native progress tail");
      }
    }
  }

  private static byte[] npcStages(byte[] payload, String npcStagesKey) {
    byte[] currentPayload = new PacketWriter().fieldTag("Stages").fieldTag("array").toByteArray();
    int currentIndexOf = indexOf(payload, currentPayload);
    if (currentIndexOf >= 0
        && indexOf(
                Arrays.copyOfRange(payload, currentIndexOf + currentPayload.length, payload.length),
                currentPayload)
            < 0) {
      PacketReader packetReader = new PacketReader(payload, currentIndexOf + currentPayload.length);
      long u32 = packetReader.u32();
      if (u32 > 4096L) {
        throw new IllegalArgumentException("Invalid NPC Stages size");
      } else {
        for (int index = 0; (long) index < u32; index++) {
          readString(packetReader);
        }

        List entries =
            npcStagesKey != null && !npcStagesKey.isBlank()
                ? Arrays.asList(npcStagesKey.split("\\|", -1))
                : List.of();
        PacketWriter packetWriter =
            new PacketWriter().bytes(currentPayload).u32((long) entries.size());

        for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          if (text.isBlank() || text.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid approved quest stage");
          }

          packetWriter.bytes(RoleListBuilder.wstr(text));
        }

        return new PacketWriter()
            .bytes(Arrays.copyOf(payload, currentIndexOf))
            .bytes(packetWriter.toByteArray())
            .bytes(Arrays.copyOfRange(payload, packetReader.position(), payload.length))
            .toByteArray();
      }
    } else {
      throw new IllegalArgumentException("Missing or ambiguous NPC Stages container");
    }
  }

  public static QuestCodec.CompletionRequest readCompletion(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    String currentString = readString(packetReader);
    if (packetReader.remaining() == 0) {
      return new QuestCodec.CompletionRequest(currentString, "", false);
    } else {
      String localString = readString(packetReader);
      boolean enabled = packetReader.u8() != 0;
      if (packetReader.remaining() != 0 && packetReader.remaining() != 3) {
        throw new IllegalArgumentException("Invalid completion request tail");
      } else {
        return new QuestCodec.CompletionRequest(currentString, localString, enabled);
      }
    }
  }

  public static byte[] completionResult(String completionResultKey, int completionResultIndex) {
    return new PacketWriter()
        .u32((long) completionResultIndex)
        .bytes(RoleListBuilder.wstr(completionResultKey))
        .fieldTag("BlockExpiration")
        .fieldTag("Apple::DateTime")
        .u64(0L)
        .toByteArray();
  }

  public static byte[] batchResult(String batchResultKey, int batchResultIndex) {
    return new PacketWriter()
        .u32((long) batchResultIndex)
        .bytes(RoleListBuilder.wstr(batchResultKey))
        .toByteArray();
  }

  private static void put32(byte[] payload, int put32Index, int inputPut32Index) {
    for (int index = 0; index < 4; index++) {
      payload[put32Index + index] = (byte) (inputPut32Index >>> 8 * index);
    }
  }

  private static int indexOf(byte[] index, byte[] inputIndex) {
    label24:
    for (int currentIndex = 0; currentIndex <= index.length - inputIndex.length; currentIndex++) {
      for (int localIndex = 0; localIndex < inputIndex.length; localIndex++) {
        if (index[currentIndex + localIndex] != inputIndex[localIndex]) {
          continue label24;
        }
      }

      return currentIndex;
    }

    return -1;
  }

  public static record CompletionRequest(String questId, String selectedItem, boolean direct) {}

  public static record NoticeChange(List<String> added, List<String> deleted) {}
}
