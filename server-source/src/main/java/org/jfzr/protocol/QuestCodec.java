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

  private QuestCodec() {
  }

  public static boolean ownsSnapshotOpcode(int var0) {
    return var0 == 4227 || var0 == 15742 || var0 == 5389 || var0 == 38903;
  }

  public static byte[] notice(List<String> var0) {
    PacketWriter var1 = new PacketWriter().u32(960289610L).u32((long)var0.size());

    for (String var3 : var0) {
      var1.bytes(RoleListBuilder.wstr(var3));
    }

    return var1.toByteArray();
  }

  public static byte[] loginAccepted(String var0, String var1, QuestDao.Snapshot var2, byte[] var3) {
    return loginAccepted(var0, var1, var2);
  }

  public static byte[] loginAccepted(String var0, String var1, QuestDao.Snapshot var2) {
    return QuestBusinessPackets.login(var0, var1, var2);
  }

  public static List<String> readNotice(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    if (var1.remaining() >= 8 && var1.u32() == Integer.toUnsignedLong(960289610)) {
      long var2 = var1.u32();
      if (var2 > 8L) {
        throw new IllegalArgumentException("Quest notice limit exceeded");
      } else {
        ArrayList var4 = new ArrayList();

        for (int var5 = 0; (long)var5 < var2; var5++) {
          String var6 = readString(var1);
          if (var6.isEmpty() || var4.contains(var6)) {
            throw new IllegalArgumentException("Invalid notice id");
          }

          var4.add(var6);
        }

        if (var1.remaining() != 0) {
          throw new IllegalArgumentException("Trailing notice bytes");
        } else {
          return List.copyOf(var4);
        }
      }
    } else {
      throw new IllegalArgumentException("Invalid QuestsOnNoticeList header");
    }
  }

  public static QuestCodec.NoticeChange readNoticeChange(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    List var2 = readIds(var1, 23000);
    List var3 = readIds(var1, 58321);
    if (var1.remaining() != 0 && var1.remaining() != 3) {
      throw new IllegalArgumentException("Trailing notice change bytes");
    } else {
      return new QuestCodec.NoticeChange(var2, var3);
    }
  }

  private static List<String> readIds(PacketReader var0, int var1) {
    if (var0.remaining() >= 8 && var0.u16() == var1 && var0.u16() == 14652) {
      long var2 = var0.u32();
      if (var2 > 8L) {
        throw new IllegalArgumentException("Quest notice limit exceeded");
      } else {
        ArrayList var4 = new ArrayList();

        for (int var5 = 0; (long)var5 < var2; var5++) {
          String var6 = readString(var0);
          if (var6.isEmpty() || var4.contains(var6)) {
            throw new IllegalArgumentException("Invalid notice id");
          }

          var4.add(var6);
        }

        return List.copyOf(var4);
      }
    } else {
      throw new IllegalArgumentException("Invalid quest notice change field");
    }
  }

  public static String readString(PacketReader var0) {
    if (var0.remaining() < 2) {
      throw new IllegalArgumentException("Missing quest string length");
    } else {
      int var1 = var0.u16();
      if (var1 >= 1 && var1 <= 512 && var1 * 2 <= var0.remaining()) {
        byte[] var2 = var0.bytes(var1 * 2);
        if (var2[var2.length - 1] == 0 && var2[var2.length - 2] == 0) {
          String var3 = new String(var2, 0, var2.length - 2, StandardCharsets.UTF_16LE);
          if (var3.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Embedded quest string terminator");
          } else {
            return var3;
          }
        } else {
          throw new IllegalArgumentException("Unterminated quest string");
        }
      } else {
        throw new IllegalArgumentException("Invalid quest string length");
      }
    }
  }

  public static byte[] states(List<QuestDao.State> var0) {
    PacketWriter var1 = new PacketWriter().u16(57287).u16(52878).u32((long)var0.size());

    for (QuestDao.State var3 : var0) {
      var1.u32(Integer.toUnsignedLong(ItemHash.of(var3.questId())));
      var1.bytes(RoleListBuilder.wstr(var3.state()));
    }

    return var1.toByteArray();
  }

  public static byte[] completed(List<QuestDao.Completed> var0) {
    PacketWriter var1 = new PacketWriter().fieldTag("CompletedQuests").fieldTag("associative_array").u32((long)var0.size());

    for (int var2 = 0; var2 < var0.size(); var2++) {
      QuestDao.Completed var3 = (QuestDao.Completed)var0.get(var2);
      var1.bytes(RoleListBuilder.wstr(var3.questId()));
      var1.fieldTag("item_second_" + var2);
      var1.fieldTag("Apple::CompletedQuest").u16(1);
      writeCompletedTime(var1, var3.completedAt());
      var1.u64(0L);
    }

    return var1.toByteArray();
  }

  public static byte[] removed(String var0, String var1, boolean var2, Instant var3) {
    PacketWriter var4 = new PacketWriter()
      .bytes(RoleListBuilder.wstr(var0))
      .fieldTag("ChangedQuests")
      .fieldTag("array")
      .u32(1L)
      .fieldTag("item_0")
      .fieldTag("Apple::Protocol::FromServer::QuestSystem::ChangedQuestType")
      .bytes(RoleListBuilder.wstr(var1))
      .u32(var2 ? 4L : 5L)
      .u32(0L);
    if (var2) {
      writeCompletedTime(var4, var3);
    }

    return var4.u8(0).toByteArray();
  }

  private static void writeCompletedTime(PacketWriter var0, Instant var1) {
    long var2 = LocalDate.of(1400, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
    long var4 = Math.addExact(Math.multiplyExact(var1.getEpochSecond() - var2, 1000000L), (long)(var1.getNano() / 1000));
    var0.fieldTag("CompletedTime").fieldTag("Apple::DateTime").u64(var4);
  }

  public static byte[] active(String var0, QuestDao.Active var1, boolean var2) {
    return active(var0, var1, var2, var2 ? 481 : ("COMPLETABLE".equals(var1.state()) ? 483 : 385));
  }

  public static byte[] active(String var0, QuestDao.Active var1, boolean var2, int var3) {
    if (var2) {
      return genericNpcProgress(var0, var1, var1.objectives());
    } else {
      return "COMPLETABLE".equals(var1.state()) ? QuestBusinessPackets.ready(var0, var1) : genericActive(var0, var1, false);
    }
  }

  public static byte[] activeSnapshot(String var0, QuestDao.Active var1, int var2) {
    return genericActive(var0, var1, true);
  }

  public static byte[] playerOwned(byte[] var0, String var1) {
    PacketReader var2 = new PacketReader(var0);
    readString(var2);
    return new PacketWriter().bytes(RoleListBuilder.wstr(var1)).bytes(Arrays.copyOfRange(var0, var2.position(), var0.length)).toByteArray();
  }

  public static byte[] genericActive(String var0, QuestDao.Active var1, boolean var2) {
    return QuestBusinessPackets.active(var0, var1, var2);
  }

  public static byte[] genericNpcProgress(String var0, QuestDao.Active var1, List<QuestDao.Objective> var2) {
    if (var2.isEmpty()) {
      throw new IllegalArgumentException("Missing changed NPC condition");
    } else {
      byte[] var3 = genericActive(var0, new QuestDao.Active(var1.questId(), "ACCEPTED", var1.objectives(), var1.stages()), false);
      PacketReader var4 = new PacketReader(var3);
      readString(var4);
      var4.u32();
      var4.u32();
      var4.u16();
      var4.u16();
      readString(var4);
      var4.u32();
      put32(var3, var4.position(), 512);
      PacketReader var5 = new PacketReader(var3, var3.length - 9);
      if (var5.u16() == OpcodeHash.hash16("Changes") && var5.u16() == OpcodeHash.hash16("array") && var5.u32() == 0L) {
        PacketWriter var6 = new PacketWriter().bytes(Arrays.copyOf(var3, var3.length - 9)).fieldTag("Changes").fieldTag("array").u32((long)var2.size());

        for (int var7 = 0; var7 < var2.size(); var7++) {
          QuestDao.Objective var8 = (QuestDao.Objective)var2.get(var7);
          if (!var1.objectives().contains(var8) || var8.remaining() < 0 || var8.required() < var8.remaining()) {
            throw new IllegalArgumentException("Changed NPC objective does not match active snapshot");
          }

          var6.fieldTag("item_" + var7)
            .fieldTag("Apple::Protocol::FromServer::QuestSystem::ChangeType")
            .bytes(RoleListBuilder.wstr("Value"))
            .bytes(RoleListBuilder.wstr(""))
            .bytes(RoleListBuilder.wstr(var8.type()))
            .bytes(RoleListBuilder.wstr(var8.key()));

          for (int var9 = 0; var9 < 5; var9++) {
            var6.bytes(RoleListBuilder.wstr(""));
          }

          var6.u32((long)(var8.required() - var8.remaining())).u32((long)var8.required());
        }

        return var6.u8(0).toByteArray();
      } else {
        throw new IllegalArgumentException("Unexpected native progress tail");
      }
    }
  }

  private static byte[] npcStages(byte[] var0, String var1) {
    byte[] var2 = new PacketWriter().fieldTag("Stages").fieldTag("array").toByteArray();
    int var3 = indexOf(var0, var2);
    if (var3 >= 0 && indexOf(Arrays.copyOfRange(var0, var3 + var2.length, var0.length), var2) < 0) {
      PacketReader var4 = new PacketReader(var0, var3 + var2.length);
      long var5 = var4.u32();
      if (var5 > 4096L) {
        throw new IllegalArgumentException("Invalid NPC Stages size");
      } else {
        for (int var7 = 0; (long)var7 < var5; var7++) {
          readString(var4);
        }

        List var11 = var1 != null && !var1.isBlank() ? Arrays.asList(var1.split("\\|", -1)) : List.of();
        PacketWriter var8 = new PacketWriter().bytes(var2).u32((long)var11.size());

        for (String var10 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var11)) {
          if (var10.isBlank() || var10.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid approved quest stage");
          }

          var8.bytes(RoleListBuilder.wstr(var10));
        }

        return new PacketWriter()
          .bytes(Arrays.copyOf(var0, var3))
          .bytes(var8.toByteArray())
          .bytes(Arrays.copyOfRange(var0, var4.position(), var0.length))
          .toByteArray();
      }
    } else {
      throw new IllegalArgumentException("Missing or ambiguous NPC Stages container");
    }
  }

  public static QuestCodec.CompletionRequest readCompletion(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    String var2 = readString(var1);
    if (var1.remaining() == 0) {
      return new QuestCodec.CompletionRequest(var2, "", false);
    } else {
      String var3 = readString(var1);
      boolean var4 = var1.u8() != 0;
      if (var1.remaining() != 0 && var1.remaining() != 3) {
        throw new IllegalArgumentException("Invalid completion request tail");
      } else {
        return new QuestCodec.CompletionRequest(var2, var3, var4);
      }
    }
  }

  public static byte[] completionResult(String var0, int var1) {
    return new PacketWriter().u32((long)var1).bytes(RoleListBuilder.wstr(var0)).fieldTag("BlockExpiration").fieldTag("Apple::DateTime").u64(0L).toByteArray();
  }

  public static byte[] batchResult(String var0, int var1) {
    return new PacketWriter().u32((long)var1).bytes(RoleListBuilder.wstr(var0)).toByteArray();
  }

  private static void put32(byte[] var0, int var1, int var2) {
    for (int var3 = 0; var3 < 4; var3++) {
      var0[var1 + var3] = (byte)(var2 >>> 8 * var3);
    }
  }

  private static int indexOf(byte[] var0, byte[] var1) {
    label24:
    for (int var2 = 0; var2 <= var0.length - var1.length; var2++) {
      for (int var3 = 0; var3 < var1.length; var3++) {
        if (var0[var2 + var3] != var1[var3]) {
          continue label24;
        }
      }

      return var2;
    }

    return -1;
  }

  public static record CompletionRequest(String questId, String selectedItem, boolean direct) {
  }

  public static record NoticeChange(List<String> added, List<String> deleted) {
  }
}
