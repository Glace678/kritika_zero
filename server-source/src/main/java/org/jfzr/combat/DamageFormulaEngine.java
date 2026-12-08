package org.jfzr.combat;

import java.util.Map;
import java.util.Objects;

/** Server-owned ordinary PvE strike. Does not accept a client damage amount, critical bit or combo count. */
public final class DamageFormulaEngine {
    public record Actor(int level,boolean player,String rank,Map<String,Double> stats){
        public Actor {if(level<1)throw new IllegalArgumentException("level");rank=Objects.requireNonNull(rank);stats=Map.copyOf(stats);}
        double get(String key,double missing){
            double v=stats.getOrDefault(key,missing);
            if(!Double.isFinite(v))throw new IllegalArgumentException("Nonfinite "+key);
            return v;
        }
    }
    public record Attack(double powerRate,boolean backAttack,boolean guard,String elemental,String physical,
                         boolean superArmor,boolean counter,boolean reduce){
        public Attack(double power,boolean back,boolean guard){this(power,back,guard,"","",false,false,false);}
        public static final Attack ORDINARY=new Attack(1,false,false);
        public Attack {if(!Double.isFinite(powerRate)||powerRate<=0)throw new IllegalArgumentException("powerRate");}
    }
    public record Damage(long amount,boolean critical,boolean backAttack){}
    private static boolean superior(String r){return r.equals("ELITE")||r.equals("NAMED")||r.equals("CHAMPION");}
    private static double draw(double u){if(!Double.isFinite(u)||u<0||u>1)throw new IllegalArgumentException("RNG draw");return u;}
    private final FormulaTables tables;
    private final org.jfzr.balance.SingleplayerBalanceProfile profile;
    public DamageFormulaEngine(FormulaTables t){this(t,org.jfzr.balance.SingleplayerBalanceProfile.VANILLA);}
    public DamageFormulaEngine(FormulaTables t,org.jfzr.balance.SingleplayerBalanceProfile p){
        tables=Objects.requireNonNull(t);
        profile=Objects.requireNonNull(p);
    }
    /** The CN VerifyHitRating script calculates this curve, but its random graze/rejection branch
     * is commented out. Preserve the native always-contact policy rather than injecting extra misses. */
    public double hitChance(Actor a,Actor d){
        return tables.rating("HitRating",(long)a.get("HitRating",0),d.level)
            -(tables.rating("EvadeRating",(long)d.get("EvadeRating",0),a.level)+d.get("EvadeRatingProbabilityBonus",0)
              -a.get("ReduceDefenderEvadeRatingProbability",0))+a.get("MinusGrazeRate",0);
    }
    /** VerifyHitType stance and server-owned protection checks, independent of the graze curve. */
    public boolean canContact(String shield,String stance,String defence,String height,String effect){
        if("UNHITABLE".equals(shield)||("CATCHED".equals(defence)&&"CATCH".equals(effect)))return false;
        return switch(height){
            case "HIGH" -> !"DOWN".equals(stance);
            case "MIDDLE" -> !"AIR".equals(stance);
            case "MIDDLEONLY" -> !"AIR".equals(stance)&&!"DOWN".equals(stance);
            case "HIGHONLY" -> !"STAND".equals(stance)&&!"DOWN".equals(stance);
            case "LOWONLY" -> !"STAND".equals(stance)&&!"AIR".equals(stance);
            case "CATCHONLY" -> "CATCHED".equals(defence);
            case "NONE" -> false;default -> true;
        };
    }
    private static double attributes(double damage,Actor a,Actor d,String names,boolean elemental){
        if(names==null||names.isBlank())return damage;
        for(String attr:names.trim().split("\\s+")){
            if(attr.isEmpty()||attr.equalsIgnoreCase("none"))continue;
            String key=elemental?(a.player?"ElementalEnchant"+attr+"Level":"ElementalEnchantLevel"):"PhysicalEnchant"+attr+"Level";
            long lv=!elemental&&d.player?0:(long)a.get(key,0);
            double rate=elemental?Math.min(.1,a.get("ElementalEnchantDamageBonus",.003)):.003;
            damage+=Math.max(0,damage*(lv-(long)d.get("Resist_"+attr,0))*rate);
        }return damage;
    }
    public Damage roll(Actor a,Actor d,Attack attack,double spreadDraw,double criticalDraw){
        if(a.player==d.player)throw new IllegalArgumentException("PvE actors required");
        double power=a.get("AttackPower",0);
        if(power<=0)throw new IllegalArgumentException("Missing authoritative attack power");
        double armor=Math.max(0,d.get("Armor",0)),reduction=tables.rating("Armor",armor,a.level);
        boolean doom=a.get("IsDoomDesert",0)!=0||d.get("IsDoomDesert",0)!=0;
        if(doom)reduction=1-tables.armorBasis(a.level)/(armor+tables.armorBasis(a.level));
        else reduction=profile.armorReduction(a.level,armor,tables.armorBasis(a.level),reduction);
        double lo=Math.clamp(.7+.0002*a.get("HitRating",0)-a.get("DamageFloatingRange",0),.1,.95);
        double base=(1-reduction)*attack.powerRate*(power+a.get("TierAttackPower",0)*a.get("TierAdjustmentRate",1));
        double min=base*lo,amount=min+(base-min)*draw(spreadDraw);
        amount=attributes(attributes(amount,a,d,attack.elemental,true),a,d,attack.physical,false);
        double criticalRate;
        if(a.player){
            amount*=1+a.get("DamagePlusRate",0);if(Math.abs(d.get("DamageMinusRate",0))>1e-10)amount*=1-d.get("DamageMinusRate",0);
            String target=superior(d.rank)?"SuperiorMonster":d.rank.equals("BOSS")?"BossMonster":"";
            if(!target.isEmpty())amount=amount*(1+a.get("DamagePlusRateTo"+target,0))+a.get("DamagePlusTo"+target,0);
            amount+=(long)a.get("DamagePlus",0);
            if(attack.superArmor)amount*=1+a.get("DamagePlusRateToSuperArmor",0);
            if(attack.counter)amount*=1+a.get("DamagePlusRateForCounter",0);
            criticalRate=a.get("CriticalDamageRate",1.5)+a.get("CriticalDamageRatePlusToMonster",0)
                +(target.isEmpty()?0:a.get("CriticalDamageRatePlusTo"+target,0));
        }else{
            amount*=1-d.get("DamageMinusRate",0)-(a.rank.equals("NORMAL")?d.get("OverPowerPenaltyRate",0):0);
            String src=superior(a.rank)?"SuperiorMonster":a.rank.equals("BOSS")?"BossMonster":"";
            if(!src.isEmpty())amount=amount*(1-d.get("DamageMinusRateFrom"+src,0))-d.get("DamageMinusFrom"+src,0);
            amount-=(long)d.get("DamageMinus",0)+(doom?armor*.01:0);
            criticalRate=a.get("CriticalDamageRate",1.5)-d.get("CriticalDamageRateMinusFromMonster",0);
        }
        if(d.get("PlayerRageModeValue",0)>0)amount*=d.get("PlayerRageModeValue",0);
        if(d.player)amount=Math.floor(amount)<1?1:
            ((long)d.get("IceShield_RemainArmor",0)>=Math.floor(amount)-1?1:amount-(long)d.get("IceShield_RemainArmor",0));
        double chance=Math.clamp(tables.rating("CriticalRating",(long)a.get("CriticalRating",0),d.level)
            -tables.rating("EvadeCriticalRating",(long)d.get("EvadeCriticalRating",0),a.level)+a.get("CriticalBonusRate",0),0d,1d);
        boolean critical=draw(criticalDraw)<=chance;
        // Native GetDamage adds the extra portions, not the product of the full bonuses.
        double effCrit=profile.effectiveCriticalRate(criticalRate);
        double effBack=profile.effectiveBackAttackRate(a.get("BackAtkDmgRate",1.5));
        double multiplier=1+(critical?effCrit-1:0)+(attack.backAttack?effBack-1:0);
        double result=Math.max(1,amount*multiplier*(attack.reduce?.1:1))*(attack.guard?.01:1);
        if(!Double.isFinite(result)||result>Long.MAX_VALUE)throw new ArithmeticException("Damage out of range");
        return new Damage((long)Math.floor(result),critical,attack.backAttack);
    }
}
