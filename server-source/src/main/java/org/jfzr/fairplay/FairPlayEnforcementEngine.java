package org.jfzr.fairplay;

import java.util.*;
import java.sql.*;
import static org.jfzr.admin.AdminSupport.*;

/**
 * Deterministic scoring with an explicit boundary between a policy recommendation and operator action.
 * This class has no access to account records, channels, or identity bans.
 */
public final class FairPlayEnforcementEngine {
    public enum Grade { PASS, OBSERVE, CORRECT, QUARANTINE, AUTO_SUSPEND }
    public record Policy(double watch,double correct,double quarantine,double suspend,double halfLifeMs){
        public Policy{
            if(!(watch>0 && watch<correct && correct<quarantine && quarantine<suspend && suspend<=1000
                    && halfLifeMs>0 && Double.isFinite(halfLifeMs)))throw new IllegalArgumentException("policy");
        }
        public static Policy standard(){return new Policy(30,60,85,100,30000);}
        Grade grade(double score){
            return score>=suspend?Grade.AUTO_SUSPEND:score>=quarantine?Grade.QUARANTINE:
                    score>=correct?Grade.CORRECT:score>=watch?Grade.OBSERVE:Grade.PASS;
        }
    }
    public record Decision(long at,long owner,Signal signal,double score,Grade grade,boolean accept){}
    private long at=-1;
    private double score;
    private volatile Policy policy;
    public FairPlayEnforcementEngine(Policy p){configure(p);}
    public void configure(Policy p){policy=Objects.requireNonNull(p);}
    public synchronized Decision assess(long owner,long now,Signal s){
        if(owner<=0 || now<0 || now<at)throw new IllegalArgumentException("identity/clock");
        Policy p=policy;
        if(at>=0)score*=Math.pow(.5,(now-at)/p.halfLifeMs);
        at=now;score=Math.min(1000,score+s.weight());
        if(s.hard())score=Math.max(score,p.suspend);
        return new Decision(now,owner,s,score,p.grade(score),s.allowedEvent());
    }
    /** Test/observation store: caller owns the connection; schema does not grant mutation of player data. */
    public static void createJournal(Connection c)throws SQLException{
        update(c,"CREATE TABLE IF NOT EXISTS p9_fairplay_evidence(id INTEGER PRIMARY KEY,at INTEGER NOT NULL,"
                +"owner INTEGER NOT NULL,category TEXT NOT NULL,score REAL NOT NULL,verdict TEXT NOT NULL,"
                +"detail TEXT NOT NULL,previous TEXT NOT NULL,digest TEXT UNIQUE NOT NULL)");
        for(String operation:List.of("UPDATE","DELETE"))
            update(c,"CREATE TRIGGER IF NOT EXISTS p9_evidence_no_"+operation+" BEFORE "+operation
                    +" ON p9_fairplay_evidence BEGIN SELECT RAISE(ABORT,'append-only evidence');END");
    }
    public static void journal(Connection c,Decision d)throws Exception{
        if(d.signal.allowedEvent())return;
        var prev=rows(c,"SELECT digest FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1");
        String previous=prev.isEmpty()?"0".repeat(64):String.valueOf(prev.getFirst().get("digest"));
        String detail=json(List.of(d.signal.observed(),d.signal.allowed(),d.signal.hard()));
        String digest=sha(json(List.of(d.at,d.owner,d.signal.kind().name(),d.score,d.grade.name(),detail,previous)));
        update(c,"INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest)"
                +" VALUES(?,?,?,?,?,?,?,?)",d.at,d.owner,d.signal.kind().name(),d.score,d.grade.name(),detail,previous,digest);
    }
    public static boolean verifyJournal(Connection c)throws Exception{
        String prev="0".repeat(64);
        try(var s=c.createStatement();var rows=s.executeQuery("SELECT * FROM p9_fairplay_evidence ORDER BY id")){
            while(rows.next()){
                if(!prev.equals(rows.getString("previous")))return false;
                prev=sha(json(List.of(rows.getLong("at"),rows.getLong("owner"),rows.getString("category"),
                        rows.getDouble("score"),rows.getString("verdict"),rows.getString("detail"),prev)));
                if(!prev.equals(rows.getString("digest")))return false;
            }
        }
        return true;
    }
}
