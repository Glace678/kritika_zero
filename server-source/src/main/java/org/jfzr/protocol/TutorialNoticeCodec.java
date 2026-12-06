package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

public final class TutorialNoticeCodec {
  private TutorialNoticeCodec() {
  }

  public static byte[] merge(byte[] var0, Collection<String> var1) {
    if (var1.isEmpty()) {
      return var0;
    } else {
      TutorialNoticeCodec.Span var2 = tutorials(var0);
      LinkedHashSet var3 = new LinkedHashSet<>(var2.ids());

      for (String var5 : var1) {
        if (var5 == null || var5.isBlank() || var5.length() > 1023 || var5.indexOf(0) >= 0) {
          throw new IllegalArgumentException("Invalid tutorial notice id");
        }

        var3.add(var5);
      }

      if (var3.equals(var2.ids())) {
        return var0;
      } else {
        PacketWriter var7 = new PacketWriter().bytes(Arrays.copyOfRange(var0, 0, var2.countAt())).u32((long)var3.size());

        for (String var6 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var3)) {
          var7.bytes(RoleListBuilder.wstr(var6));
        }

        return var7.bytes(Arrays.copyOfRange(var0, var2.end(), var0.length)).toByteArray();
      }
    }
  }

  public static Set<String> read(byte[] var0) {
    return Set.copyOf(tutorials(var0).ids());
  }

  public static byte[] synchronize(byte[] var0, Collection<String> var1, Collection<String> var2) {
    TutorialNoticeCodec.Span var3 = tutorials(var0);
    LinkedHashSet var4 = new LinkedHashSet<>(var3.ids());
    var4.removeAll(var1);

    for (String var6 : var2) {
      if (var6 == null || var6.isBlank() || var6.length() > 1023 || var6.indexOf(0) >= 0) {
        throw new IllegalArgumentException("Invalid tutorial state marker");
      }

      var4.add(var6);
    }

    if (var4.equals(var3.ids())) {
      return var0;
    } else {
      PacketWriter var8 = new PacketWriter().bytes(Arrays.copyOfRange(var0, 0, var3.countAt())).u32((long)var4.size());

      for (String var7 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var4)) {
        var8.bytes(RoleListBuilder.wstr(var7));
      }

      return var8.bytes(Arrays.copyOfRange(var0, var3.end(), var0.length)).toByteArray();
    }
  }

  private static TutorialNoticeCodec.Span tutorials(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    QuestCodec.readString(var1);
    QuestCodec.readString(var1);

    for (String var5 : new String[]{"TitleSubGroupRewardStatus", "TitleSubGroupStepReward", "TitleSubGroupStepRewardEventOption"}) {
      tag(var1, var5);
      tag(var1, "associative_array");
      if (var1.u32() != 0L) {
        throw new IllegalArgumentException("Unsupported nonempty " + var5);
      }
    }

    tag(var1, "Tutorials");
    tag(var1, "array");
    int var7 = var1.position();
    long var8 = var1.u32();
    if (var8 > 4096L) {
      throw new IllegalArgumentException("Invalid tutorial count");
    } else {
      LinkedHashSet var9 = new LinkedHashSet();

      for (int var6 = 0; (long)var6 < var8; var6++) {
        var9.add(QuestCodec.readString(var1));
      }

      return new TutorialNoticeCodec.Span(var7, var1.position(), var9);
    }
  }

  private static void tag(PacketReader var0, String var1) {
    if (var0.u16() != OpcodeHash.hash16(var1)) {
      throw new IllegalArgumentException("Expected " + var1);
    }
  }

  private static record Span(int countAt, int end, Set<String> ids) {
  }
}
