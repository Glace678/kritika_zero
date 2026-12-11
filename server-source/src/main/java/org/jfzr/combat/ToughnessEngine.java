package org.jfzr.combat;

import java.nio.file.Path;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SingleplayerBalanceProfile.FeedbackTuning;

/** Room-owned monotonic state machine. Opt-in solo-mode feedback, with an explicit off switch for original-mode verification. */
public final class ToughnessEngine {
    public enum HitType { BASIC, SKILL, CRASH, GRAB, EX }
    public record Policy(boolean enabled,double vulnerableMultiplier,double normalHpShare,
                         double namedHpShare,double bossHpShare,long fallbackBreakNanos,long immunityNanos,
                         FeedbackTuning feedback) {
        public Policy(boolean enabled,double vulnerable,double normal,double named,double boss,long reset,long immunity) {
            this(enabled,vulnerable,normal,named,boss,reset,immunity,FeedbackTuning.DEFAULT);
        }
        public Policy {
            Objects.requireNonNull(feedback);
            if(!Double.isFinite(vulnerableMultiplier+normalHpShare+namedHpShare+bossHpShare)
                || vulnerableMultiplier<1 || vulnerableMultiplier>2
                || normalHpShare<=0 || normalHpShare>1 || namedHpShare<=0 || namedHpShare>1
                || bossHpShare<=0 || bossHpShare>1 || fallbackBreakNanos<1 || immunityNanos<0)
                throw new IllegalArgumentException("Invalid toughness policy");
        }
        public static Policy configured() {
            return fromProfile(null);
        }
        public static Policy fromProfile(org.jfzr.balance.SingleplayerBalanceProfile profile) {
            var selected=profile==null ? SingleplayerBalanceProfile.fromProperties(
                System.getProperties(),SingleplayerBalanceProfile.DEFAULT_PHASE4) : profile;
            var f=selected.feedback();
            boolean enabled=selected.active() && f.enabled()
                && Boolean.parseBoolean(System.getProperty("jfzr.toughness.enabled","true"));
            return new Policy(enabled,selected.toughnessVulnerableMultiplier(),selected.toughnessNormalHpShare(),
                selected.toughnessNamedHpShare(),selected.toughnessBossHpShare(),f.resetMs()*1_000_000L,
                f.immunityMs()*1_000_000L,f);
        }
    }
    public record Snapshot(int serial,double maximum,double current,boolean armored,boolean broken,
                           long breakUntilNanos,long immuneUntilNanos,double damageMultiplier,boolean nativeGauge) { }
    public record Hit(long castId,int segment,double skillRate,double appliedDamage,String element,
                      String physical,HitType type,boolean serverBackAttack) { }
    private static final class Target {
        int serial;double maximum,current;boolean nativeGauge,broken;long breakUntil,immuneUntil,resetNanos,immunity;
        Map<String,String> values;
    }
    private final Map<Integer,Target> targets=new LinkedHashMap<>();
    private final LinkedHashMap<Integer,Snapshot> dirty=new LinkedHashMap<>();
    private final HitFeedbackValidator validator=new HitFeedbackValidator();
    private ToughnessCatalog catalog;private Database database;private Policy policy=Policy.configured();
    private long generation,basicSequence=1_000_000_000L;private boolean scheduled;
    private String difficulty="NORMAL";

    public synchronized void configure(Database db,Path resources,String difficulty) {
        configure(db, resources, difficulty, org.jfzr.balance.SingleplayerBalanceProfile.resolve(db.solo()));
    }
    public synchronized void configure(Database db,Path resources,String difficulty,org.jfzr.balance.SingleplayerBalanceProfile profile) {
        reset(); database=db;policy=Policy.fromProfile(profile);this.difficulty=Objects.requireNonNull(difficulty);
        if(policy.enabled() && db.solo().enabled()) catalog=new ToughnessCatalog(resources);
        else catalog=null;
    }
    public synchronized void reset() {
        targets.clear();dirty.clear();validator.reset();generation++;scheduled=false;
    }
    public synchronized int publishMillis() { return policy.feedback().publishMs(); }
    public synchronized boolean enabled() { return catalog!=null; }
    public synchronized long beginSchedule() {
        if(catalog==null || scheduled) return -1;
        scheduled=true;return generation;
    }
    public synchronized boolean sameGeneration(long expected) { return generation==expected; }
    public synchronized void scheduleStopped(long expected) { if(generation==expected) scheduled=false; }

    public synchronized void register(int serial,String npc,NpcCombatStatsResolver.Stats stats) {
        if(catalog==null || serial<=0 || targets.containsKey(serial)) return;
        Map<String,String> values=catalog.npc(database,npc);
        boolean nativeGauge="true".equalsIgnoreCase(values.get("UseThoughnessGauge"));
        if("false".equalsIgnoreCase(values.get("UseThoughnessGauge"))) return;
        double maximum=ToughnessCatalog.number(values,"MaxToughnessGauge",0);
        if(!catalog.hasUnit(stats.actor().level())) return;
        double unit=catalog.unit(stats.actor().level()); // Require the exact SDB level row; no invented level fallback.
        String rank=stats.actor().rank();
        double share="BOSS".equals(rank)?policy.bossHpShare():"NORMAL".equals(rank)?policy.normalHpShare():policy.namedHpShare();
        if(!nativeGauge || maximum<=0) { maximum=stats.maxHp()*share;nativeGauge=false; }
        if(!Double.isFinite(maximum) || maximum<=0 || unit<=0) return;
        double factor=ToughnessCatalog.number(values,"Difficult_"+difficulty+"_Tg_MaxGaugeRate",1);
        if(!Double.isFinite(factor) || factor<=0) return;
        var adjusted=new HashMap<>(values);
        double reset=ToughnessCatalog.number(values,"TG_Off_ResetTime",policy.fallbackBreakNanos()/1e9);
        reset*=ToughnessCatalog.number(values,"Difficult_"+difficulty+"_TgOff_ResetTimeRate",1);
        adjusted.put("TG_Off_ResetTime",Double.toString(reset));
        add(serial,maximum*factor,nativeGauge,Map.copyOf(adjusted),System.nanoTime());
    }
    void add(int serial,double maximum,boolean nativeGauge,Map<String,String> values,long now) {
        if(serial<=0 || !Double.isFinite(maximum) || maximum<=0) throw new IllegalArgumentException("Invalid target gauge");
        Target t=new Target();t.serial=serial;t.maximum=maximum;t.current=maximum;t.nativeGauge=nativeGauge;t.values=values;
        double seconds=ToughnessCatalog.number(values,"TG_Off_ResetTime",policy.fallbackBreakNanos()/1e9);
        double immunity=ToughnessCatalog.number(values,"TG_UnhitableTime",policy.immunityNanos()/1e9);
        if(seconds<=0 || seconds>120 || immunity<0 || immunity>120) throw new IllegalArgumentException("Invalid native TG duration");
        t.resetNanos=(long)(seconds*1e9);t.immunity=(long)(immunity*1e9);targets.put(serial,t);mark(t,now);
    }
    /** Explicit fixture API avoids writing the real database or requiring game assets. */
    public static ToughnessEngine fixture(Policy policy,int serial,double max,boolean nativeGauge,Map<String,String> fields) {
        if(serial<=0 || !Double.isFinite(max) || max<=0) throw new IllegalArgumentException("Invalid fixture");
        ToughnessEngine e=new ToughnessEngine();e.policy=policy;e.add(serial,max,nativeGauge,Map.copyOf(fields),0);return e;
    }
    public synchronized Snapshot snapshot(int serial,long now) {
        advance(now);Target t=targets.get(serial);return t==null?null:sample(t);
    }
    public synchronized double multiplier(int serial,long now) {
        Snapshot s=snapshot(serial,now);return s==null?1:s.damageMultiplier();
    }
    public synchronized boolean armored(int serial,long now,boolean fallback) {
        Snapshot s=snapshot(serial,now);return s==null?fallback:s.armored();
    }
    public synchronized void accepted(int serial,SkillCast.Contact contact,double damage,boolean back,long now) {
        long cast=contact==null?++basicSequence:contact.castId();
        int segment=contact==null?0:contact.segment();
        HitType type=contact==null?HitType.BASIC:trustedType(contact.skillId());
        hit(serial,new Hit(cast,segment,contact==null?1:contact.rate(),damage,
            contact==null?"":contact.element(),contact==null?"":contact.physical(),type,back),now,contact==null);
    }
    private static HitType trustedType(String skill) {
        // Overrides are operator-controlled verified skill IDs, not client flags or name heuristics.
        String value=System.getProperty("jfzr.toughness.skillType."+skill, P6SkillTags.forSkill(skill));
        try{return HitType.valueOf(value);}catch(IllegalArgumentException invalid){return HitType.SKILL;}
    }
    public synchronized boolean hit(int serial,Hit hit,long now) {
        return hit(serial,hit,now,false);
    }
    private boolean hit(int serial,Hit hit,long now,boolean issuedAsBasic) {
        advance(now);Target t=targets.get(serial);
        if(t==null || t.broken || now<t.immuneUntil || hit.type()==null
            || !Double.isFinite(hit.appliedDamage()+hit.skillRate()) || hit.appliedDamage()<=0 || hit.skillRate()<=0)
            return false;
        if(!validator.claim(hit.castId(),hit.segment(),serial,now,issuedAsBasic)) return false;
        if(hit.serverBackAttack() && "true".equalsIgnoreCase(t.values.get("TG_IgnoreBackAtkDmg"))) return false;
        double amount=t.nativeGauge?nativeLoss(t,hit):hit.appliedDamage()*typeFactor(hit.type());
        if(!Double.isFinite(amount) || amount<=0) return false;
        t.current=Math.max(0,t.current-amount);
        if(t.current==0) { t.broken=true;t.breakUntil=Math.addExact(now,t.resetNanos); }
        mark(t,now);return true;
    }
    private double typeFactor(HitType type) {
        var f=policy.feedback();
        return switch(type) { case CRASH->f.crash();case GRAB->f.grab();case EX->f.ex();default->1; };
    }
    private static double nativeLoss(Target t,Hit hit) {
        double amount=hit.skillRate()*100;
        amount*=ToughnessCatalog.number(t.values,"TG_ElementalDmgRate_"+hit.element().toUpperCase(Locale.ROOT),1);
        amount*=ToughnessCatalog.number(t.values,"TG_PhysicalDmgRate_"+hit.physical().toUpperCase(Locale.ROOT),1);
        double armor=ToughnessCatalog.number(t.values,"TG_SetArmor",0);
        if(armor>0) amount=Math.max(.1,amount-armor);
        double ignored=ToughnessCatalog.number(t.values,"TG_SetIgnoreLessDmg",0);
        if(ignored>0 && amount<=ignored) amount=0;
        double max=ToughnessCatalog.number(t.values,"TG_SetMaxDmg",0);
        if(max>0) amount=Math.min(amount,max);
        if(hit.type()==HitType.CRASH) amount*=ToughnessCatalog.number(t.values,"TG_SuperArmorCrashRate",1);
        return amount;
    }
    public synchronized void advance(long now) {
        for(Target t:targets.values()) if(t.broken && now>=t.breakUntil) {
            long restoredAt=t.breakUntil;t.current=t.maximum;t.broken=false;t.breakUntil=0;
            t.immuneUntil=Math.addExact(restoredAt,t.immunity);mark(t,now);
        }
    }
    public synchronized void phase(int serial,long now) {
        Target t=targets.get(serial);if(t==null)return;
        t.current=t.maximum;t.broken=false;t.breakUntil=0;t.immuneUntil=Math.addExact(now,t.immunity);mark(t,now);
    }
    public synchronized void remove(int serial) { targets.remove(serial);dirty.remove(serial); }
    public synchronized List<Snapshot> drain(long now) {
        advance(now);List<Snapshot> result=List.copyOf(dirty.values());dirty.clear();return result;
    }
    private Snapshot sample(Target t) {
        return new Snapshot(t.serial,t.maximum,t.current,!t.broken,t.broken,t.breakUntil,t.immuneUntil,
            t.broken?policy.vulnerableMultiplier():1,t.nativeGauge);
    }
    private void mark(Target t,long now) { dirty.put(t.serial,sample(t)); }
}
