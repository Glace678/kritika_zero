package org.jfzr.protocol;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.QuestDao;

public final class NpcQuestHistoryCodec {
  public static final int REQUEST = 48017;
  public static final int RESPONSE = 3104;

  private NpcQuestHistoryCodec() {
  }

  public static NpcQuestHistoryCodec.Request read(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    String var2 = QuestCodec.readString(var1);
    if (!var2.isBlank() && var1.remaining() >= 8 && var1.u16() == OpcodeHash.hash16("CheckQuestIdHashes") && var1.u16() == OpcodeHash.hash16("array")) {
      long var3 = var1.u32();
      if (var3 <= 4096L && (long)var1.remaining() == var3 * 4L + 3L) {
        LinkedHashSet var5 = new LinkedHashSet();

        for (int var6 = 0; (long)var6 < var3; var6++) {
          var5.add((int)var1.u32());
        }

        return new NpcQuestHistoryCodec.Request(var2, Set.copyOf(var5));
      } else {
        throw new IllegalArgumentException("Invalid NPC quest history count/tail");
      }
    } else {
      throw new IllegalArgumentException("Invalid NPC quest history header");
    }
  }

  public static byte[] reply(NpcQuestHistoryCodec.Request var0, List<QuestDao.Completed> var1) {
    List var2 = var1.stream().filter(var1x -> var0.hashes().contains(ItemHash.of(var1x.questId()))).toList();
    return new PacketWriter().bytes(RoleListBuilder.wstr(var0.npcId())).bytes(QuestCodec.completed(var2)).toByteArray();
  }

  public static record Request(String npcId, Set<Integer> hashes) {
  }
}
