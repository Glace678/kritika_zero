package org.jfzr.combat;

import java.util.*;

/** Feedback uses server-issued contact identities; raw client damage/critical/back bits are never trusted. */
public final class HitFeedbackValidator {
    public record ContactId(long cast,int segment,int target) { }
    private final LinkedHashMap<ContactId,Long> seen=new LinkedHashMap<>();
    private static final long RETENTION=8_000_000_000L;
    private static final int LIMIT=8192;

    public synchronized boolean claim(long cast,int segment,int target,long now) {
        if(cast<=0 || segment<0 || target<=0) return false;
        var it=seen.entrySet().iterator();
        while(it.hasNext()) {
            var e=it.next();
            if(now-e.getValue()>=RETENTION) it.remove(); else break;
        }
        ContactId id=new ContactId(cast,segment,target);
        if(seen.containsKey(id)) return false;
        if(seen.size()>=LIMIT) seen.remove(seen.keySet().iterator().next());
        seen.put(id,now);return true;
    }
    public synchronized void reset() { seen.clear(); }
    public synchronized int size() { return seen.size(); }

    /** No position packet, missing orientation or unknown target height may manufacture a rear/air bonus. */
    public static boolean behind(EncounterGeometry.Pose attacker,EncounterGeometry.Pose defender,
                                 double maxDistance,double cosineLimit) {
        if(attacker==null || defender==null || maxDistance<=0 || !Double.isFinite(maxDistance)
            || !Double.isFinite(cosineLimit) || cosineLimit<-1 || cosineLimit>0) return false;
        double x=attacker.x()-defender.x(),z=attacker.z()-defender.z();
        double distance=Math.hypot(x,z), facing=Math.hypot(defender.dx(),defender.dz());
        double actorFacing=Math.hypot(attacker.dx(),attacker.dz());
        return Double.isFinite(distance+facing+actorFacing) && distance>.01 && distance<=maxDistance
            && facing>.01 && actorFacing>.01
            && (x*defender.dx()+z*defender.dz())/(distance*facing)<cosineLimit
            && x*attacker.dx()+z*attacker.dz()<0;
    }
    public static boolean airborne(double playerY,double targetY,double reach) {
        return Double.isFinite(playerY+targetY+reach) && reach>=0 && Math.abs(playerY-targetY)<=reach;
    }
}
