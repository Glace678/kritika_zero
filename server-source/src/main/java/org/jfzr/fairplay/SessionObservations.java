package org.jfzr.fairplay;

import java.util.*;
import java.security.GeneralSecurityException;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;

/** Session-local telemetry. A bounded, linked history is not a ban list or a permanent audit store. */
public final class SessionObservations {
    private static final class History {
        final Deque<Map<String,Object>> rows=new ArrayDeque<>();
        String head="0".repeat(64);
        long revision;
    }
    private static final Map<Database,History> TABLE=new WeakHashMap<>();
    private SessionObservations(){}

    public static synchronized void add(Database db,FairPlayEnforcementEngine.Decision d){
        if(d.signal().allowedEvent())return;
        var buffer=TABLE.computeIfAbsent(db,key->new History());
        var row=new LinkedHashMap<String,Object>();
        row.put("id",buffer.revision+1);
        row.put("at",d.at());row.put("owner",d.owner());row.put("category",d.signal().kind());
        row.put("observed",d.signal().observed());row.put("allowance",d.signal().allowed());
        row.put("verdict",d.grade());row.put("score",d.score());row.put("previous",buffer.head);
        try{
            buffer.head=AdminSupport.sha(AdminSupport.json(row));
        }catch(GeneralSecurityException e){
            throw new IllegalStateException("SHA-256 unavailable",e);
        }
        row.put("digest",buffer.head);
        if(buffer.rows.size()>=100)buffer.rows.removeLast();
        buffer.rows.addFirst(Collections.unmodifiableMap(row));
        buffer.revision++;
    }
    public static synchronized List<Map<String,Object>> list(Database db){
        var found=TABLE.get(db);return found==null?List.of():List.copyOf(found.rows);
    }
    public static synchronized long revision(Database db){
        var found=TABLE.get(db);return found==null?0:found.revision;
    }
}
