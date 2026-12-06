package org.jfzr.game;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TutorialProgressSync {
  private static final Logger log = LoggerFactory.getLogger(TutorialProgressSync.class);

  private TutorialProgressSync() {
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 16326 && !var1.account().isBlank()) {
      try {
        PacketReader var3 = new PacketReader(var2.body());
        QuestCodec.readString(var3);
        String var4 = QuestCodec.readString(var3);
        CharacterDao.Character var5 = var0.characters().findByLoginAndName(var1.account(), var4);
        if (var5 == null) {
          return var2;
        } else {
          CharacterTutorialDao.State var6 = var0.tutorials().state(var5.id());
          byte[] var7 = TutorialNoticeCodec.synchronize(var2.body(), var6.managed(), var6.markers());
          log.info(
            "[tutorial-state] char={} name={} tutorialDone={} markers={} snapshot before selection/loading",
            new Object[]{var5.id(), var4, var6.tutorialDone(), var6.markers()}
          );
          return new Packet(var2.opcode(), var7);
        }
      } catch (IndexOutOfBoundsException | IllegalArgumentException var8) {
        log.warn("[tutorial-state] unsupported snapshot preserved: {}", var8.getMessage());
        return var2;
      }
    } else {
      return var2;
    }
  }

  public static void publishCompletion(GameContext var0, Session var1, String var2) {
    for (String var4 : var0.tutorials().derivedMarkers((long)var1.characterId())) {
      var0.sendPacket(var1, new Packet(62966, reportBody(var2, var4)));
      log.info("[tutorial-state] char={} completed marker={} synchronized on first village entry", var1.characterId(), var4);
    }
  }

  public static byte[] reportBody(String var0, String var1) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(var0)).bytes(RoleListBuilder.wstr(var1)).toByteArray();
  }

  public static Report parseReport(byte[] body) {
    if (body == null || body.length < 4) {
      return null;
    }
    try {
      PacketReader reader = new PacketReader(body);
      String playerId = readWideString(reader, 512);
      String tutorialId = readWideString(reader, 1024);
      int trailing = reader.remaining();
      if (trailing != 0 && trailing != 3) {
        return null;
      }
      return new Report(playerId, tutorialId);
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return null;
    }
  }

  private static String readWideString(PacketReader reader, int maxUnits) {
    if (reader.remaining() < 2) {
      throw new IllegalArgumentException("Missing string length");
    }
    int units = reader.u16();
    if (units < 1 || units > maxUnits || units * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid string length: " + units);
    }
    byte[] raw = reader.bytes(units * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Missing UTF-16LE terminator");
    }
    String text = new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
    if (text.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Embedded NUL terminator");
    }
    return text;
  }

  public static record Report(String playerId, String tutorialId) {
  }
}
