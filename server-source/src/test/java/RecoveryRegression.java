import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.protocol.*;

/** Checks bugs that compiling alone cannot detect in recovered source. */
public class RecoveryRegression {
  public static void main(String[] args) throws Exception {
    Class<?> calculator = Class.forName("org.jfzr.game.PlayerStatusCalculator");
    Method strip = calculator.getDeclaredMethod("stripComments", String.class);
    strip.setAccessible(true);
    String text = "actor:SetInt(\"MaxHp\", 10) -- comment\nlocal a='a\\\"--b'\n--[=[x\ny]=]\n";
    String result = (String)strip.invoke(null,text);
    if (result.length()!=text.length() || result.contains("comment") || !result.contains("\"MaxHp\"") || !result.contains("a\\\"--b")) throw new AssertionError("Lua scanner");
    Path scripts = Path.of(args[0], "Common/Script/Formula");
    int parsed=0;
    for (Path script : Files.list(scripts).filter(p->p.toString().endsWith(".lua")).toList()) {
      String input = new String(Files.readAllBytes(script), StandardCharsets.ISO_8859_1);
      String output = (String)strip.invoke(null,input);
      if (input.length()!=output.length()) throw new AssertionError(script);
      parsed++;
    }
    Method set = RoleBusinessFrames.class.getDeclaredMethod("set",Map.class,String.class,Object.class);
    set.setAccessible(true);
    Map<String,Object> inner=new HashMap<>(Map.of("Value",1L));
    Map<String,Object> outer=new HashMap<>(Map.of("Child",inner));
    set.invoke(null,outer,"Child.Value",7L);
    if (!inner.get("Value").equals(7L) || outer.containsKey("Value")) throw new AssertionError("nested scalar setter");
    byte[] payload=new byte[4096]; new Random(1).nextBytes(payload);
    var enc=SboxCryptor.forServerDownlink(0xF8F2F2F8);
    var dec=SboxCryptor.forClientUplink(0xF8F2F2F8);
    if (!Arrays.equals(payload,dec.decode(enc.encode(payload,0,payload.length),0,payload.length))) throw new AssertionError("Sbox");
    WhoAreYou.selfCheck();
    WorldStatusPush.selfCheck();
    // 0xD04F ToServer::TutorialSystem::SetTutorial wire layout (JFZR.exe 0x020D34A0):
    // PlayerId (wstring) + TutorialId (wstring) + optional 3-byte client uplink trailer.
    byte[] liveEmpty = HexFormat.of().parseHex("06006e6d1f758259a668615f00000100000011e975");
    var emptyReport = org.jfzr.game.TutorialProgressSync.parseReport(liveEmpty);
    if (emptyReport == null || !emptyReport.playerId().equals("\u6d6e\u751f\u5982\u68a6\u5f61") || !emptyReport.tutorialId().isEmpty()) {
      throw new AssertionError("0xD04F empty wstring decode");
    }
    byte[] validWithTrailer = new PacketWriter()
      .bytes(RoleListBuilder.wstr("\u6d6e\u751f\u5982\u68a6\u5f61"))
      .bytes(RoleListBuilder.wstr("Tutorial_NewSkillPopup"))
      .u8(0x11).u8(0xAA).u8(0x55)
      .toByteArray();
    var validReport = org.jfzr.game.TutorialProgressSync.parseReport(validWithTrailer);
    if (validReport == null || !validReport.playerId().equals("\u6d6e\u751f\u5982\u68a6\u5f61") || !validReport.tutorialId().equals("Tutorial_NewSkillPopup")) {
      throw new AssertionError("0xD04F valid report decode");
    }
    byte[] badTrailer = Arrays.copyOf(validWithTrailer, validWithTrailer.length + 1);
    if (org.jfzr.game.TutorialProgressSync.parseReport(badTrailer) != null) {
      throw new AssertionError("0xD04F trailing garbage must be rejected");
    }
    byte[] badNoNull = new PacketWriter().u16(1).u16(0x0041).bytes(RoleListBuilder.wstr("X")).toByteArray();
    if (org.jfzr.game.TutorialProgressSync.parseReport(badNoNull) != null) {
      throw new AssertionError("0xD04F missing terminator must be rejected");
    }
    System.out.println("PASS: Lua quoting/comments ("+parsed+" real formula scripts), nested scalar update, Sbox, handshake, WorldInfo and 0xD04F tutorial vectors");
  }
}
