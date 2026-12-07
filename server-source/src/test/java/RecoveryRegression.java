import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.protocol.*;

/** Checks bugs that compiling alone cannot detect in recovered source. */
public class RecoveryRegression {
  /** Isolated SQL regression. Starting at +15 here exercises a bounded case and is not a TCP playthrough. */
  private static void enhancementPityAndRollback(org.jfzr.balance.SoloBalance policy) throws Exception {
    Path dir=Files.createTempDirectory("local-gear-blessing-");Path file=dir.resolve("synthetic.db");
    try {
      var db=new org.jfzr.data.Database(file.toString(),policy);
      try(var c=db.open();var q=c.createStatement()){
        q.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER NOT NULL)");
        q.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,tab INTEGER,slot_index INTEGER,item_row_id INTEGER,item_id TEXT,stack_count INTEGER,equipped INTEGER,enhance_level INTEGER)");
        q.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,ItemLevel INTEGER,EquipInfo_EquipPart TEXT,EnhanceInfo_Enable TEXT)");
        q.execute("CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY,character_id INTEGER,misses INTEGER)");
        q.execute("INSERT INTO ItemInfo VALUES(1,75,'MAIN_WEAPON','true')");
        q.execute("INSERT INTO game_character VALUES(1,1000000)");
        q.execute("INSERT INTO character_inventory VALUES(101,1,0,0,1,'SyntheticBlade',1,0,15),(102,1,3,1,2,'Event_Bind_EnhanceStone',20,0,0)");
      }
      final String mat=org.jfzr.balance.EnhanceService.MATERIAL;
      var alwaysWorst=new Random(1){@Override public int nextInt(int b){return b-1;}};
      var svc=new org.jfzr.balance.EnhanceService(db,alwaysWorst);
      int tries=0;long gold=1000000;
      for(;tries<12;){
        var a=svc.apply(1,0,0,1,mat);tries++;
        if(a.item()!=101||a.fee()!=1285||a.gold()!=gold-a.fee()||a.materialTab()!=3||a.materialSlot()!=1)throw new AssertionError("identity, currency or material");
        gold=a.gold();
        if(a.improved()){
          if(a.level()!=16||a.losses()!=0||tries!=8)throw new AssertionError("deterministic +15 guarantee");
          break;
        }
        if(a.level()!=15||a.losses()!=tries)throw new AssertionError("a failure destroyed, demoted, or reset the item");
      }
      if(tries!=8)throw new AssertionError("worst-case guarantee missing");
      try(var c=db.open();var q=c.createStatement()){
        try(var row=q.executeQuery("SELECT stack_count FROM character_inventory WHERE id=102 AND character_id=1")){
          if(!row.next()||row.getInt(1)!=20-tries)throw new AssertionError("material debited incorrectly");
        }
        q.execute("UPDATE game_character SET gold=0 WHERE id=1");
      }
      boolean refused=false;try{svc.apply(1,0,0,1,mat);}catch(IllegalArgumentException expected){refused=true;}
      if(!refused)throw new AssertionError("unfunded enhancement was accepted");
      try(var c=db.open();var q=c.createStatement();var row=q.executeQuery("SELECT gear.enhance_level,m.stack_count,ch.gold,b.misses FROM character_inventory gear JOIN character_inventory m ON m.id=102 JOIN game_character ch ON ch.id=gear.character_id JOIN solo_enhance_blessing b ON b.instance_id=gear.id WHERE gear.id=101")){
        if(!row.next()||row.getInt(1)!=16||row.getInt(2)!=12||row.getLong(3)!=0||row.getInt(4)!=0)throw new AssertionError("rejected operation was not atomic");
      }
      System.out.println("PASS: isolated +15 gear: 7 non-destructive failures, guaranteed next success, exact gold/materials and rejected purchase rollback");
    } finally {for(String n:List.of("synthetic.db-wal","synthetic.db-shm","synthetic.db-journal","synthetic.db"))Files.deleteIfExists(dir.resolve(n));Files.deleteIfExists(dir);}
  }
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
    byte[] owned=FrameCodec.packetBuffer(21984,0x1234,payload);
    byte[] originalWire=owned.clone(); var encOld=SboxCryptor.forServerDownlink(721);
    var encNew=SboxCryptor.forServerDownlink(721);var decNew=SboxCryptor.forClientUplink(721);
    byte[] expectedBody=encOld.encode(owned,4,owned.length-4);
    encNew.encodeInPlace(owned,4,owned.length-4);
    if(!Arrays.equals(Arrays.copyOfRange(owned,4,owned.length),expectedBody)||!Arrays.equals(Arrays.copyOfRange(owned,0,4),Arrays.copyOf(originalWire,4))) throw new AssertionError("owned frame encryption mismatch");
    decNew.decodeInPlace(owned,4,owned.length-4);
    if(!Arrays.equals(owned,originalWire) || (owned[4]&255)!=0x34 || (owned[5]&255)!=0x12) throw new AssertionError("owned frame layout/round trip");
    var tick=new java.util.concurrent.atomic.AtomicLong(100);
    var transfers=new org.jfzr.session.AccountRegistry(java.time.Duration.ofNanos(10),2,tick::get);
    var first=transfers.issue("Local","SyntheticA");var second=transfers.issue("Local","SyntheticB");
    if(transfers.claim("Local","SyntheticB",first)||!transfers.claim("Local","SyntheticA",first)||transfers.claim("Local","SyntheticA",first))throw new AssertionError("ticket ownership/single use");
    tick.addAndGet(10);if(transfers.claim("Local","SyntheticB",second))throw new AssertionError("expired ticket");
    var sessions=java.util.stream.IntStream.range(0,3).mapToObj(i->new org.jfzr.session.Session("qa"+i,null,org.jfzr.session.Stage.GAME)).toList();
    java.util.stream.IntStream.range(0,3).parallel().forEach(i->{var st=sessions.get(i).stageRoom().combat();st.setBossSerial(77+i);st.setCurrentSectorQuiet(sessions.get(i),"Sector0"+(i+1));});
    if(sessions.get(0).stageRoom()==sessions.get(1).stageRoom())throw new AssertionError("room alias");
    sessions.get(0).leaveStageRoom();if(sessions.get(0).stageRoom().combat().bossSerial()!=0||sessions.get(1).stageRoom().combat().bossSerial()!=78||sessions.get(2).stageRoom().combat().bossSerial()!=79)throw new AssertionError("release isolation");
    var m=new org.jfzr.balance.RunMetrics();var weights=org.jfzr.balance.RunMetrics.Weights.load(Path.of(args[0]));
    m.kill(1);m.kill(100_000_000);m.hitTaken(true);var resultMetric=m.snapshot(weights);
    if(resultMetric.kills()!=2||resultMetric.deaths()!=1||resultMetric.score()!=110||!resultMetric.tier().equals("SS"))throw new AssertionError("local scoring formula");
    m.reset();if(m.snapshot(weights).score()!=0)throw new AssertionError("new run counter reset");
    var rules=org.jfzr.balance.SoloBalance.from(new java.util.Properties());
    if(rules.bonus("A",1,true).cash()!=48||org.jfzr.balance.SoloBalance.VANILLA.bonus("SS",150,true).gold()!=0||Math.abs(rules.equipment("AttackPower",5,100)-115)>.00001)throw new AssertionError("solo/vanilla separation");
    enhancementPityAndRollback(rules);
    var immutableSchemas=new java.util.HashMap<Integer,byte[]>();
    for(int op: NativeStructuredCodec.opcodes()) immutableSchemas.put(op,NativeStructuredCodec.encode(op,NativeStructuredCodec.absentState(op)));
    java.util.stream.IntStream.range(0,4).parallel().forEach(i->{
      for(int turn=0;turn<4;turn++)for(var e:immutableSchemas.entrySet()){
        int op=e.getKey();var body=NativeStructuredCodec.encode(op,NativeStructuredCodec.absentState(op));
        if(!Arrays.equals(body,e.getValue()))throw new AssertionError("schema concurrency");
        NativeStructuredCodec.decode(op,body);
      }
    });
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
