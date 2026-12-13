package org.jfzr.net.aoi;

import java.util.*;
import org.jfzr.session.*;

/** Per-instance identity is part of the key. Unknown or stale positions never create a new audience. */
public final class SpatialAoiGrid<T> {
    private record Cell(String region,Object room,int x,int z) {}
    private final Map<Cell,LinkedHashSet<T>> cells=new HashMap<>();
    private final Map<T,Cell> location=new HashMap<>();
    private final double width;
    public SpatialAoiGrid(double width){
        if(!(width>=1 && width<=2048))throw new IllegalArgumentException("cell width");
        this.width=width;
    }
    public synchronized void put(T id,String region,Object room,double x,double z){
        if(region==null || !Double.isFinite(x+z) || Math.abs(x)>1e7 || Math.abs(z)>1e7){
            remove(id);return;
        }
        Cell key=new Cell(region,room,(int)Math.floor(x/width),(int)Math.floor(z/width));
        if(key.equals(location.get(id)))return;
        remove(id);cells.computeIfAbsent(key,k->new LinkedHashSet<>()).add(id);location.put(id,key);
    }
    public synchronized void remove(T id){
        Cell old=location.remove(id);if(old==null)return;
        var list=cells.get(old);list.remove(id);if(list.isEmpty())cells.remove(old);
    }
    public synchronized List<T> nearby(T id){
        Cell a=location.get(id);if(a==null)return List.of();
        ArrayList<T> out=new ArrayList<>();
        for(int x=a.x-1;x<=a.x+1;x++)for(int z=a.z-1;z<=a.z+1;z++){
            var list=cells.get(new Cell(a.region,a.room,x,z));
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
