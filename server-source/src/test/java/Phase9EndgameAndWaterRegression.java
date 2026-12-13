import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.feature.*;
import org.jfzr.physics.*;
import org.jfzr.protocol.*;

/** Executes the production SQLite services, request parser, and backup/recovery code on new files only. */
public final class Phase9EndgameAndWaterRegression {
    private static final class TestClock extends Clock {
        private long sec=1_720_000_000L;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId z) { return Clock.fixed(instant(),z); }
        public Instant instant() { return Instant.ofEpochSecond(sec); }
    }
    interface Operation { void run() throws Exception; }
    private static int count;
    private static void check(boolean pass) {
        if (!pass) throw new AssertionError("Assertion "+(count+1));
        count++;
    }
    private static void rejects(Operation op) throws Exception {
        try { op.run(); } catch (IllegalArgumentException denied) { count++; return; }
        throw new AssertionError("Should reject "+(count+1));
    }

    static Packet request(int op,byte[] payload) {
        byte[] b=Arrays.copyOf(payload,payload.length+3);
        int crc=0;
        var header=new PacketWriter().u16(FrameCodec.HEADER_LEN+b.length).u16(FrameCodec.HASH_NETSTREAM).u16(op);
        for (byte v:header.bytes(payload).u8(0).toByteArray()) {
            crc ^= (v&255)<<8;
            for (int i=0;i<8;i++) crc=((crc<<1)^((crc&32768)!=0 ? 0x8005 : 0))&65535;
        }
        b[b.length-2]=(byte)(crc>>>8); b[b.length-1]=(byte)crc;
        return new Packet(op,b);
    }

    static void prepare(Path dir, Database db) throws Exception {
        Path sdb=Files.createDirectories(dir.resolve("Common/Database"));
        Files.writeString(sdb.resolve("PetCollectionInfo_CN.xml"),"""
            <allm><Collections><item><Id value="Pet1"/><TargetItemIds><item value="Pup"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="4.5"/></item></RewardStatus>
            </item></Collections></allm>""");
        Files.writeString(sdb.resolve("PlantInfo_CN.xml"),"""
            <allm><Objects><item><Id value="Plant_Drogon_Egg"/></item></Objects></allm>""");
        Files.writeString(sdb.resolve("RaidInfo_CN.xml"),"""
            <allm><RaidInfo><RegionInfos><item><key value="RgRd01"/><value><MaxMemberSize value="8"/>
            <StepInfos><item><key value="1"/><value><ClearLimitSeconds value="600"/><StageInfos>
            <item><key value="RgRd01_St01"/></item></StageInfos>
            </value></item></StepInfos></value></item></RegionInfos></RaidInfo></allm>""");
        db.applySchema();
        Phase9Endgame.install(db);
        Phase9Endgame.install(db);
        try (var c=db.open(); var s=c.createStatement()) {
            s.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'player',''),(20,'guest','')");
            s.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
                    +" VALUES(1,10,0,'A1',1,60,5000),(2,20,0,'B1',1,60,0)");
            s.execute("CREATE TABLE IF NOT EXISTS p4_account_collection(account_id,category,collection_id,"
                    +"PRIMARY KEY(account_id,category,collection_id))");
            s.execute("CREATE TABLE IF NOT EXISTS character_inventory(character_id,item_id,stack_count)");
            s.execute("INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(1,'Pup',1)");
            s.execute("CREATE TABLE ItemInfo(Id TEXT)");
            s.execute("INSERT INTO ItemInfo VALUES('Avatar_Green'),('Material_A'),('Event_Bind_EnhanceStone')");
        }
    }

    private static void water(Path dir,Phase9Endgame game,TestClock clock) throws Exception {
        Path nav=dir.resolve("water_zones_nav.json");
        Files.writeString(nav,"""
            {"version":1,"zones":[{"map":"test","polygon":[[0,0],[8,0],[8,8],[0,8]],
            "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.3,0.6,0.8,0.5]}]}""");
        var w=new ServerPhysicsWorld(true,List.of(),WaterZoneInteractionService.load(nav),true,e->{});
        rejects(()->game.prepare(w,4,0));
        w.observe(4,"test",new Vec(2,1,2),1L);
        var prep=Phase9GameplayRouter.dispatch(game,request(0x5A69,new byte[0]),w,4,2);
        check(prep.opcode()==0x99D6 && prep.bodyLength()==8 && prep.body()[0]==0);
        rejects(()->game.catchFish(w,4,5));
        clock.sec+=4;
        rejects(()->game.catchFish(w,5,4_000_000_000L));
        var caught=Phase9GameplayRouter.dispatch(game,request(0x1893,new byte[0]),w,4,4_000_000_000L);
        check(caught.opcode()==0x92AD && caught.bodyLength()==17 && caught.body()[0]==0);
        rejects(()->game.catchFish(w,4,4_000_000_001L));
        check(game.count("P9_Essence")==1);
        var bad=request(0x1893,new byte[0]);
        byte[] bytes=bad.body();bytes[2]^=1;
        rejects(()->Phase9GameplayRouter.dispatch(game,new Packet(0x1893,bytes),w,4,0));
        rejects(()->Phase9GameplayRouter.dispatch(game,request(0x402B,new byte[1]),w,4,0));
        rejects(()->Phase9GameplayRouter.dispatch(game,request(0x3C1B,new byte[0]),w,4,0));
        rejects(()->game.prepare(w,4,8_000_000_000L));
        System.out.println("PASS water, CRC, freshness, catch-once and opaque-structure refusal");
    }

    private static void lifecycle(Path dir, Database db, TestClock clock) throws Exception {
        var game=new Phase9Endgame(db,1,dir.toString(),clock);
        var other=new Phase9Endgame(db,2,dir.toString(),clock);
        rejects(()->other.collect("Pet1"));
        game.bookmark("Pet1",true);
        check(game.collect("Pet1"));
        check(!game.collect("Pet1"));
        check(CollectionPassiveService.bonuses(db,dir.toString(),1).get("AttackPower")==4.5);
        check(CollectionPassiveService.bonuses(db,dir.toString(),2).isEmpty());
        water(dir,game,clock);
        int force=(int)OpcodeHash.hash("Force01");
        rejects(()->game.activate(force,0));
        rejects(()->game.unlock((int)OpcodeHash.hash("Force03")));
        Packet response=Phase9GameplayRouter.dispatch(game,request(0x1259,new PacketWriter().u32(force).toByteArray()),
                null,0,0);
        check(response.opcode()==0xA342 && response.bodyLength()==8 && response.body()[0]==0);
        game.activate(force,0);
        game.change(force,(int)OpcodeHash.hash("Force01_LOW"));
        game.save(force);
        check(game.enhance(0)==1);
        rejects(()->game.enhance(0));
        rejects(()->game.sow("bad"));
        game.sow("Plant_Drogon_Egg");
        rejects(()->game.sow("Plant_Drogon_Egg"));
        rejects(()->game.harvest(0));
        game.explore(1,0);
        rejects(()->other.explore(1,0));
        rejects(()->game.returnPet(0));
        clock.sec+=601;
        game.harvest(0);
        check(game.returnPet(0)==1);
        rejects(()->game.harvest(0));
        rejects(()->game.returnPet(0));
        check(game.count("P9_Essence")==3);
        System.out.println("PASS collection passive, force, garden, pet ownership and read-after-commit");
        var market=game.market();
        check(market.size()==3 && market.equals(game.market()));
        var offer=market.stream().filter(o->o.item().equals("Material_A")).findFirst().orElseThrow();
        UUID receipt=UUID.randomUUID();
        rejects(()->other.buy(offer.id(),1,receipt));
        game.buy(offer.id(),2,receipt);
        rejects(()->game.buy(offer.id(),2,receipt));
        check(game.count(offer.item())==2);
        check(game.market().stream().anyMatch(o->o.id()==offer.id() && o.remaining()==10));
        clock.sec+=1800;
        check(game.market().stream().anyMatch(o->o.item().equals(offer.item()) && o.price()!=offer.price()));
        rejects(()->game.buy(offer.id(),1,UUID.randomUUID()));
        var rule=SoloRaidDirector.catalog(dir).get("RgRd01_St01");
        check(rule.members()==8 && rule.occupied(4,true)==4 && rule.occupied(4,false)==0);
        check(rule.share(800,8,true)==100 && rule.hpScale()<.25 && rule.attackScale()<.8);
        check(rule.phaseSupport(.2,600)>rule.phaseSupport(.5,0));
        System.out.println("PASS escrow, stale offers, nonce replay, low balance rollback, raid support");
    }

    private static int query(Path file) throws Exception {
        try (var c=DriverManager.getConnection("jdbc:sqlite:"+file);var stmt=c.createStatement();
             var row=stmt.executeQuery("SELECT n FROM p9_goods WHERE item='P9_Essence' AND owner=1")) {
            check(row.next());
            return row.getInt(1);
        }
    }
    private static void guard(Path file) throws Exception {
        check(query(file)==3);
        try (var g = new SaveGuardianService(file,2)) {
            check(!g.recoverIfNeeded());
            g.snapshot();
            Path second=g.snapshot();
            Path latest;
            try (var c=DriverManager.getConnection("jdbc:sqlite:"+file);var stmt=c.createStatement()) {
                stmt.execute("PRAGMA wal_autocheckpoint=0");
                try (var mode=stmt.executeQuery("PRAGMA journal_mode")) {
                    check(mode.next() && mode.getString(1).equalsIgnoreCase("wal"));
                }
                stmt.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                byte[] mainBefore = Files.readAllBytes(file);
                stmt.execute("BEGIN IMMEDIATE");
                stmt.executeUpdate("UPDATE p9_goods SET n=4 WHERE item='P9_Essence' AND owner=1");
                stmt.execute("COMMIT");
                check(Files.size(Path.of(file+"-wal"))>32);
                check(Arrays.equals(mainBefore,Files.readAllBytes(file)));
                check(query(file)==4);
                // Keep the writer open, with another uncommitted mutation invisible to online backup.
                stmt.execute("BEGIN IMMEDIATE");
                stmt.executeUpdate("UPDATE p9_goods SET n=9 WHERE item='P9_Essence' AND owner=1");
                latest=g.snapshot();
                check(Arrays.equals(mainBefore,Files.readAllBytes(file)));
                stmt.execute("ROLLBACK");
                check(query(file)==4);
                System.out.println("PASS live writer: committed 4 only in WAL; 9 uncommitted, bare DB unchanged");
            }
            try (var names=Files.list(second.getParent())) {
                check(names.filter(p->p.toString().endsWith(".idx")).count()==2);
            }
            Files.writeString(file,"deliberately truncated isolated test database");
            check(g.recoverIfNeeded());
            check(query(file)==4);
            Files.writeString(latest,"invalid index");
            Files.writeString(file,"second simulated partial write");
            check(g.recoverIfNeeded());
            check(query(file)==3);
            check(!g.recoverIfNeeded());
        }
        System.out.println("PASS online backup, rotation, corruption quarantine, verified latest and previous fallback");
    }
    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory("p9-only");
        Path file=dir.resolve("test.sqlite");
        Properties p=new Properties();
        p.setProperty("singleplayer.rebalance.enabled","true");
        try (var db=new Database(file.toString(),SoloBalance.from(p))) {
            prepare(dir,db);
            lifecycle(dir,db,new TestClock());
        }
        guard(file);
        count+=Phase9RoundTwoRegression.run();
        System.out.println("Phase9EndgameAndWaterRegression PASS assertions="+count);
    }
}
