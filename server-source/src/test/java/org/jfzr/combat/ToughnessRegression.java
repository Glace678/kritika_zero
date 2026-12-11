package org.jfzr.combat;

import java.nio.file.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;

/** Standalone CLI assertions use synthetic contacts and a disposable database clone only. */
public final class ToughnessRegression {
    private static int checks;
    private static void check(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static final ToughnessEngine.Policy POLICY=new ToughnessEngine.Policy(true,1.15,.45,.3,.2,1500,1000);
    private static ToughnessEngine.Hit hit(long cast,int part,double rate,double damage,ToughnessEngine.HitType type) {
        return new ToughnessEngine.Hit(cast,part,rate,damage,"Fire","Smash",type,false);
    }
    private static void lifecycle() {
        var e=ToughnessEngine.fixture(POLICY,8,200,true,Map.of());
        check(e.hit(8,hit(1,0,1,5,ToughnessEngine.HitType.BASIC),100),"first native hit");
        check(e.snapshot(8,100).current()==100,"native rate, not client damage");
        check(!e.hit(8,hit(1,0,1,999,ToughnessEngine.HitType.EX),110),"duplicate server contact");
        check(e.snapshot(8,110).current()==100,"no duplicate decrement");
        check(e.hit(8,hit(2,0,1,5,ToughnessEngine.HitType.CRASH),120),"break hit");
        check(e.snapshot(8,120).broken(),"broken");
        check(e.multiplier(8,120)==1.15,"vulnerability exposed");
        check(!e.hit(8,hit(3,0,1,5,ToughnessEngine.HitType.BASIC),140),"broken window not refreshed");
        check(e.snapshot(8,1619).broken(),"exact deadline minus one");
        check(!e.snapshot(8,1620).broken(),"exact deadline recovers without new damage");
        check(e.snapshot(8,1620).current()==200 && e.multiplier(8,1620)==1,"full recovery");
        check(!e.hit(8,hit(4,0,1,5,ToughnessEngine.HitType.BASIC),2000),"recovery immunity");
        check(e.hit(8,hit(4,0,1,5,ToughnessEngine.HitType.BASIC),2620),"immunity ends exactly");
        e.phase(8,2800);check(e.snapshot(8,2800).current()==200,"boss phase reset");
        check(!e.hit(8,hit(5,0,5,5,ToughnessEngine.HitType.EX),2801),"phase transition immune");
        e.remove(8);check(e.snapshot(8,3000)==null,"despawn releases target");
        e.reset();check(e.drain(4000).isEmpty(),"room/tower reset releases feedback");
    }
    private static void batch() {
        var e=ToughnessEngine.fixture(POLICY,1,1e9,false,Map.of());
        for(int i=2;i<=128;i++)e.add(i,1e9,false,Map.of(),0);
        for(int target=1;target<=128;target++) {
            check(e.hit(target,hit(100,0,1,10,ToughnessEngine.HitType.EX),1000),"AOE target accepted");
            check(!e.hit(target,hit(100,0,1,10,ToughnessEngine.HitType.EX),1000),"AOE duplicate ignored");
            check(e.snapshot(target,1000).current()==1e9-25,"EX coefficient");
        }
        check(e.drain(1000).size()==128,"coalesced one snapshot per target");
        check(e.drain(1000).isEmpty(),"no duplicate delta flush");
        var v=new HitFeedbackValidator();
        for(int i=1;i<=10000;i++)check(v.claim(i,0,1,i),"bounded trusted-token window");
        check(v.size()<=8192,"bounded token memory");
        check(!v.claim(1,0,1,10001),"retired server contact cannot reappear");
        check(v.claim(1,0,1,10002,true),"independent normal-attack identity namespace");
        v.reset();
        check(v.claim(1,0,1,10003),"new room can reuse the same identity");
        var profile=org.jfzr.balance.SingleplayerBalanceProfile.VANILLA;
        check(!ToughnessEngine.Policy.fromProfile(profile).enabled(),"vanilla disables solo feedback entirely");
        var p=new Properties();p.setProperty("singleplayer.rebalance.p6.feedback.publish-ms","37");
        p.setProperty("singleplayer.rebalance.p6.feedback.ex","3.0");
        var tuned=org.jfzr.balance.SingleplayerBalanceProfile.fromProperties(p,
            org.jfzr.balance.SingleplayerBalanceProfile.DEFAULT_PHASE4);
        check(tuned.feedback().publishMs()==37 && tuned.feedback().ex()==3,"profile controls cadence and EX cost");
        check("SKILL".equals(P6SkillTags.forSkill("P6_UNMAPPED_ID")),"unmapped skill uses ordinary fallback");
        check(!v.claim(0,0,1,0),"no client zero token");
        check(!v.claim(1,-1,1,0),"invalid segment");
        check(HitFeedbackValidator.behind(new EncounterGeometry.Pose(-1,0,1,0),
            new EncounterGeometry.Pose(0,0,1,0),2,-.5),"verified rear-facing geometry");
        check(!HitFeedbackValidator.behind(new EncounterGeometry.Pose(1,0,-1,0),
            new EncounterGeometry.Pose(0,0,1,0),2,-.5),"front is not rear");
        check(!HitFeedbackValidator.behind(null,new EncounterGeometry.Pose(0,0,1,0),2,-.5),"unknown pose");
        check(!HitFeedbackValidator.airborne(Double.NaN,1,2),"unknown height never earns air reward");
        check(HitFeedbackValidator.airborne(1,1.5,1),"known air reach");
        check(HitFeedbackValidator.travel(3,12,4)==13,"actual floor and vertical movement share one geometry budget");
        check(!Double.isFinite(HitFeedbackValidator.travel(0,Double.NaN,0)),"unknown vertical movement has no bonus");
    }
    private static void wire() {
        var e=ToughnessEngine.fixture(POLICY,91,200,true,Map.of());
        List<Packet> list=CombatFeedbackSync.frames(e.snapshot(91,0));
        check(list.size()==2,"two existing native message types");
        for(Packet p:list) {
            var decoded=NativeStructuredCodec.decode(p.opcode(),p.body());
            check(decoded.values().get("ActorSerial").equals(91L),"native actor identity round trip");
            check(java.util.Arrays.equals(NativeStructuredCodec.encode(p.opcode(),decoded.values()),p.body()),"native status byte round trip");
        }
    }
    private static void resources(Path root,Path dbpath) {
        var c=new ToughnessCatalog(root);
        check(c.unitCount()==149 && c.armorCount()==4 && c.gaugeCount()==1,"native table shapes");
        check(c.unit(1)==148 && c.unit(75)==133012,"native level unit values");
        try(Database db=new Database(dbpath.toString())) {
            var v=c.npc(db,"ActionNamed_Chrok");
            check("3000".equals(v.get("MaxToughnessGauge")),"authoritative native NPC maximum");
            check("15".equals(v.get("TG_Off_ResetTime")),"authoritative native recovery time");
        }
    }
    private static void vectors(Path out) throws Exception {
        List<String> rows=new ArrayList<>();
        rows.add("rate\tarmor\tignore\tcap\telement\tphysical\tcrash\texpected");
        for(int i=0;i<240;i++) {
            double rate=(i%12+1)*.25,armor=i%4*20,ignored=i%5*15,cap=i%3==0?0:125;
            double element=i%2==0?1.2:.8,physical=i%3==0?1.3:1,crash=i%7==0?2:1;
            var v=Map.of("TG_SetArmor",""+armor,"TG_SetIgnoreLessDmg",""+ignored,"TG_SetMaxDmg",""+cap,
                "TG_ElementalDmgRate_FIRE",""+element,"TG_PhysicalDmgRate_SMASH",""+physical,"TG_SuperArmorCrashRate",""+crash);
            var e=ToughnessEngine.fixture(POLICY,1,10000,true,v);
            e.hit(1,hit(i+1,0,rate,5,ToughnessEngine.HitType.CRASH),100);
            double actual=10000-e.snapshot(1,100).current();
            rows.add(rate+"\t"+armor+"\t"+ignored+"\t"+cap+"\t"+element+"\t"+physical+"\t"+crash+"\t"+actual);
        }
        Files.write(out,rows);
    }
    public static void main(String[] args) throws Exception {
        lifecycle();batch();wire();resources(Path.of(args[0]),Path.of(args[1]));vectors(Path.of(args[2]));
        System.out.println("toughness_checks="+checks+"; synthetic_host_only=true; windows_visual_verified=false");
    }
}
