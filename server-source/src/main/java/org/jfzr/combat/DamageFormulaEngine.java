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
    public record Attack(double powerRate,boolean backAttack,boolean guard){
        public static final Attack ORDINARY=new Attack(1,false,false);
        public Attack {if(!Double.isFinite(powerRate)||powerRate<=0)throw new IllegalArgumentException("powerRate");}
    }
    public record Damage(long amount,boolean critical,boolean backAttack){}
    private static boolean superior(String r){return r.equals("ELITE")||r.equals("NAMED")||r.equals("CHAMPION");}
    private static double draw(double u){if(!Double.isFinite(u)||u<0||u>1)throw new IllegalArgumentException("RNG draw");return u;}
    private final FormulaTables tables;
    public DamageFormulaEngine(FormulaTables t){tables=Objects.requireNonNull(t);}
    public Damage roll(Actor a,Actor d,Attack attack,double spreadDraw,double criticalDraw){
        if(a.player==d.player)throw new IllegalArgumentException("PvE actors required");
        double power=a.get("AttackPower",0);
        if(power<=0)throw new IllegalArgumentException("Missing authoritative attack power");
        double reduction=tables.rating("Armor",Math.max(0,d.get("Armor",0)),a.level);
        double lo=Math.clamp(.7+.0002*a.get("HitRating",0)-a.get("DamageFloatingRange",0),.1,.95);
        double amount=(1-reduction)*attack.powerRate*power*(lo+(1-lo)*draw(spreadDraw));
        double criticalRate;
        if(a.player){
            amount*=(1+a.get("DamagePlusRate",0))*(1-d.get("DamageMinusRate",0));
            String target=superior(d.rank)?"SuperiorMonster":d.rank.equals("BOSS")?"BossMonster":"";
            if(!target.isEmpty())amount=amount*(1+a.get("DamagePlusRateTo"+target,0))+a.get("DamagePlusTo"+target,0);
            amount+=a.get("DamagePlus",0);
            criticalRate=a.get("CriticalDamageRate",1.5)+a.get("CriticalDamageRatePlusToMonster",0)
                +(target.isEmpty()?0:a.get("CriticalDamageRatePlusTo"+target,0));
        }else{
            amount*=1-d.get("DamageMinusRate",0)-(a.rank.equals("NORMAL")?d.get("OverPowerPenaltyRate",0):0);
            String src=superior(a.rank)?"SuperiorMonster":a.rank.equals("BOSS")?"BossMonster":"";
            if(!src.isEmpty())amount=amount*(1-d.get("DamageMinusRateFrom"+src,0))-d.get("DamageMinusFrom"+src,0);
            amount=Math.max(1,amount-d.get("DamageMinus",0));
            criticalRate=a.get("CriticalDamageRate",1.5)-d.get("CriticalDamageRateMinusFromMonster",0);
        }
        double chance=Math.clamp(tables.rating("CriticalRating",(long)a.get("CriticalRating",0),d.level)
            -tables.rating("EvadeCriticalRating",(long)d.get("EvadeCriticalRating",0),a.level)+a.get("CriticalBonusRate",0),0d,1d);
        boolean critical=draw(criticalDraw)<=chance;
        // Native GetDamage adds the extra portions, not the product of the full bonuses.
        double multiplier=1+(critical?Math.clamp(criticalRate,1,25)-1:0)
            +(attack.backAttack?a.get("BackAtkDmgRate",1.5)-1:0);
        double result=Math.max(1,amount*multiplier)*(attack.guard?.01:1);
        if(!Double.isFinite(result)||result>Long.MAX_VALUE)throw new ArithmeticException("Damage out of range");
        return new Damage((long)Math.floor(result),critical,attack.backAttack);
    }
}
