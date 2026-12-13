package org.jfzr.physics;

import java.util.*;
import java.sql.*;
import org.jfzr.data.Database;

/** Immutable index from trusted SDB rows, shared by all rooms belonging to one Database. */
public final class StagePreloadCache {
    public record Sector(String stage,String id,String map,boolean boss,int initialSpawns,int waves) {}
    private final Map<String,Map<String,Sector>> stages;
    private static final Map<Database,StagePreloadCache> INSTANCES=new WeakHashMap<>();
    private StagePreloadCache(Map<String,Map<String,Sector>> index){stages=index;}
    public static synchronized StagePreloadCache get(Database db) {
        return INSTANCES.computeIfAbsent(db,d->{
            try(var c=d.open()){return read(c);}
            catch(SQLException e){throw new IllegalStateException("P9 map index",e);}
        });
    }
    public static StagePreloadCache read(Connection c) throws SQLException {
        Map<String,Map<String,Sector>> index=new HashMap<>();
        String sql="""
            SELECT i.Id,s.Id,s.SectorPath,s.IsBossSector,s.row_id
              FROM Sector s JOIN StageInfo i ON i.row_id=CAST(s._parent_row_id AS INTEGER)
             WHERE s._parent_table='StageInfo' AND i.Id IS NOT NULL AND s.Id IS NOT NULL
             ORDER BY s.row_id
            """;
        var unique=new HashMap<String,String>();
        var ambiguous=new HashSet<String>();
        var counts=new HashMap<Long,int[]>();
        try(var q=c.createStatement();var r=q.executeQuery("SELECT name FROM sqlite_master"
                +" WHERE type='table' AND name IN ('PopInfo','PopGroupInfo','Sector','StageInfo','AdditionalNpcPopInfo','AdditionalNpcPopInfosType')")){
            var tables=new HashSet<String>();while(r.next())tables.add(r.getString(1));
            if(!tables.containsAll(List.of("Sector","StageInfo")))return new StagePreloadCache(Map.of());
            if(tables.contains("PopInfo"))tally(c,counts,"PopInfo",0);
            if(tables.containsAll(List.of("PopGroupInfo","AdditionalNpcPopInfo","AdditionalNpcPopInfosType")))
                tallyWaves(c,counts);
        }
        try(var q=c.createStatement();var r=q.executeQuery(sql)){
            while(r.next()){
                String path=r.getString(3);
                if(path==null || !path.toLowerCase(Locale.ROOT).endsWith(".exportedmap"))continue;
                String name=path.substring(Math.max(path.lastIndexOf('/'),path.lastIndexOf('\\'))+1,
                        path.length()-".exportedmap".length());
                String stage=unique.computeIfAbsent(r.getString(1),v->v), sector=unique.computeIfAbsent(r.getString(2),v->v);
                var room=index.computeIfAbsent(stage,key->new HashMap<>());
                String key=stage+'\0'+sector;
                if(ambiguous.contains(key))continue;
                int[] n=counts.getOrDefault(r.getLong(5),new int[2]);
                var info=new Sector(stage,sector,unique.computeIfAbsent(name,v->v),r.getBoolean(4)
                        || Boolean.parseBoolean(r.getString(4)),n[0],n[1]);
                Sector old=room.putIfAbsent(sector,info);
                if(old!=null && !info.map.equals(old.map)){room.remove(sector);ambiguous.add(key);}
            }
        }
        index.replaceAll((k,m)->Map.copyOf(m));
        return new StagePreloadCache(Map.copyOf(index));
    }
    private static void tallyWaves(Connection c,Map<Long,int[]> dest)throws SQLException{
        String waves="""
            SELECT CAST(CASE WHEN a._parent_table='Sector' THEN a._parent_row_id
                        ELSE t._parent_row_id END AS INTEGER),COUNT(*)
              FROM PopGroupInfo g JOIN AdditionalNpcPopInfo a ON a.row_id=CAST(g._parent_row_id AS INTEGER)
              LEFT JOIN AdditionalNpcPopInfosType t ON a._parent_table='AdditionalNpcPopInfosType'
                AND t.row_id=CAST(a._parent_row_id AS INTEGER) AND t._parent_table='Sector'
             WHERE g._parent_table='AdditionalNpcPopInfo' AND (a._parent_table='Sector' OR t.row_id IS NOT NULL)
             GROUP BY 1
             """;
        try(var q=c.createStatement();var r=q.executeQuery(waves)){
            while(r.next())dest.computeIfAbsent(r.getLong(1),k->new int[2])[1]=r.getInt(2);
        }
    }
    private static void tally(Connection c,Map<Long,int[]> dest,String table,int field)throws SQLException{
        try(var q=c.createStatement();var r=q.executeQuery("SELECT CAST(_parent_row_id AS INTEGER),count(*) FROM "
                +table+" WHERE _parent_table='Sector' GROUP BY 1")){
            while(r.next())dest.computeIfAbsent(r.getLong(1),k->new int[2])[field]=r.getInt(2);
        }
    }
    public Sector get(String stage,String sector) {
        if(stage==null || sector==null)return null;
        var m=stages.get(stage);return m==null?null:m.get(sector);
    }
    public List<Sector> all(){return stages.values().stream().flatMap(m->m.values().stream()).toList();}
}
