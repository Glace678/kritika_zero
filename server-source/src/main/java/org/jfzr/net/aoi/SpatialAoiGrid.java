package org.jfzr.net.aoi;

import java.util.*;
import org.jfzr.session.*;

/** Per-instance identity is part of the key. Unknown or stale positions never create a new audience. */
public final class SpatialAoiGrid<T> {
    private record Space(String region,Object room) {}
    private record Loc(Space space,int x,int z,long cellKey) {}
    private final Map<Space,Map<Long,LinkedHashSet<T>>> spaces=new HashMap<>();
    private final Map<T,Loc> location=new HashMap<>();
    private final double width;
    public SpatialAoiGrid(double width){
        if(!(width>=1 && width<=2048))throw new IllegalArgumentException("cell width");
        this.width=width;
    }
    private static long pack(int x,int z){return ((long)x<<32)|Integer.toUnsignedLong(z);}
    public synchronized void put(T id,String region,Object room,double x,double z){
        if(region==null || !Double.isFinite(x+z) || Math.abs(x)>1e7 || Math.abs(z)>1e7){
            remove(id);return;
        }
        int cx=(int)Math.floor(x/width), cz=(int)Math.floor(z/width);
        long ck=pack(cx,cz);
        Loc cur=location.get(id);
        if(cur!=null && cur.cellKey==ck && cur.space.region.equals(region) && Objects.equals(cur.space.room,room))return;
        Space sp=(cur!=null && cur.space.region.equals(region) && Objects.equals(cur.space.room,room))?cur.space:new Space(region,room);
        remove(id);
        spaces.computeIfAbsent(sp,k->new HashMap<>()).computeIfAbsent(ck,k->new LinkedHashSet<>()).add(id);
        location.put(id,new Loc(sp,cx,cz,ck));
    }
    public synchronized void remove(T id){
        Loc old=location.remove(id);if(old==null)return;
        var grid=spaces.get(old.space);if(grid==null)return;
        var list=grid.get(old.cellKey);
        if(list!=null){
            list.remove(id);
            if(list.isEmpty()){
                grid.remove(old.cellKey);
                if(grid.isEmpty())spaces.remove(old.space);
            }
        }
    }
    public synchronized List<T> nearby(T id){
        Loc a=location.get(id);if(a==null)return List.of();
        var grid=spaces.get(a.space);if(grid==null)return List.of();
        ArrayList<T> out=new ArrayList<>(8);
        for(int x=a.x-1;x<=a.x+1;x++)for(int z=a.z-1;z<=a.z+1;z++){
            var list=grid.get(pack(x,z));
            if(list!=null)for(T peer:list)if(!Objects.equals(peer,id))out.add(peer);
        }
        return out;
    }
    public synchronized int size(){return location.size();}
    public static final class Scenes {
        private final SpatialAoiGrid<Session> grid=new SpatialAoiGrid<>(24);
        public void update(Session s){
            float[] p=s.scenePosition();
            if(p==null || p.length<3 || s.characterId()<=0 || !s.villageEntry()){
                grid.remove(s);return;
            }
            grid.put(s,s.currentStage(),s.combatSector(),p[0],p[2]);
        }
        public void forget(Session s){grid.remove(s);}
        public Collection<Session> candidates(Session s,SessionManager manager){
            if(!s.villageEntry() || s.scenePosition()==null)return manager.byStage(Stage.GAME);
            update(s);return grid.nearby(s);
        }
    }
}
