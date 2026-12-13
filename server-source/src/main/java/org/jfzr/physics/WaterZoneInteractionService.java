package org.jfzr.physics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

/** Per-room observations. Coordinates supplied by the authoritative geometry gate, never a client map id. */
public final class WaterZoneInteractionService {
    public record Zone(String map, List<Vec> vertices, double y, double limit, double drag) {
        public Zone {
            vertices=List.copyOf(vertices);
            if (map==null || map.isBlank() || vertices.size()<3 || vertices.size()>1024
                    || !Double.isFinite(y+limit+drag) || !(limit>0 && limit<=1.2) || drag<0 || drag>12)
                throw new IllegalArgumentException("invalid navigation zone");
        }
        public boolean contains(Vec p) {
            boolean inside=false;
            for (int i=0,j=vertices.size()-1; i<vertices.size(); j=i++) {
                Vec a=vertices.get(i),b=vertices.get(j);
                if ((a.z()>p.z())!=(b.z()>p.z())
                        && p.x()<(b.x()-a.x())*(p.z()-a.z())/(b.z()-a.z())+a.x()) inside=!inside;
            }
            return inside;
        }
        public double depth(Vec p) {
            // R2 exports exact terrain cells in SW, SE, NE, NW order.
            if (vertices.size()==4) {
                Vec a=vertices.get(0), b=vertices.get(1), c=vertices.get(2), d=vertices.get(3);
                if (a.z()==b.z() && b.x()==c.x() && c.z()==d.z() && d.x()==a.x()
                        && c.x()>a.x() && c.z()>a.z()) {
                    double u=(p.x()-a.x())/(c.x()-a.x()), v=(p.z()-a.z())/(c.z()-a.z());
                    return (1-v)*((1-u)*a.y()+u*b.y()) + v*((1-u)*d.y()+u*c.y());
                }
            }
            double numerator=0,denominator=0;
            for (Vec v:vertices) {
                double d=Math.max(1e-10,Math.pow(v.x()-p.x(),2)+Math.pow(v.z()-p.z(),2));
                numerator+=v.y()/d;
                denominator+=1/d;
            }
            return numerator/denominator;
        }
        public boolean wade(Vec p) {
            if (!contains(p) || p.y()>y+.15 || p.y()<y-limit-.15) return false;
            double depth=depth(p);
            return depth>0 && depth<=limit;
        }
    }
    public record Event(int serial, String state, String effect, Vec point, double depth, double energy) {}
    public record Sample(Vec point, Vec velocity, long time, long emitted, Zone zone) {}
    public static final class Grid {
        private final Map<String,Map<Long,List<Zone>>> buckets=new HashMap<>();
        public Grid(List<Zone> zones) {
            for(Zone z:zones) {
                var map=buckets.computeIfAbsent(z.map(),k->new HashMap<>());
                int x0=Integer.MAX_VALUE,x1=Integer.MIN_VALUE,z0=Integer.MAX_VALUE,z1=Integer.MIN_VALUE;
                for(Vec v:z.vertices()){
                    int x=cell(v.x()), y=cell(v.z());
                    x0=Math.min(x0,x);x1=Math.max(x1,x);z0=Math.min(z0,y);z1=Math.max(z1,y);
                }
                if((1L+x1-x0)*(1L+z1-z0)>16384)throw new IllegalArgumentException("navigation area too large");
                for(int x=x0;x<=x1;x++)for(int y=z0;y<=z1;y++)
                    map.computeIfAbsent(key(x,y),k->new ArrayList<>()).add(z);
            }
        }
        private static int cell(double v){
            if(Math.abs(v)>1e7)throw new IllegalArgumentException("navigation range");
            return (int)Math.floor(v/4);
        }
        private static long key(int x,int y){return ((long)x<<32) | Integer.toUnsignedLong(y);}
        Zone at(String id,Vec p){
            var m=buckets.get(id);
            if(m==null || Math.abs(p.x())>1e7 || Math.abs(p.z())>1e7)return null;
            var bucket=m.get(key(cell(p.x()),cell(p.z())));
            if(bucket!=null)for(Zone z:bucket)if(z.wade(p))return z;
            return null;
        }
    }
    private final Grid grid;
    private final Map<Integer, Sample> observations=new HashMap<>();
    private final Consumer<Event> publish;
    private final boolean drag;
    public WaterZoneInteractionService(List<Zone> zones,boolean drag,Consumer<Event> publish) {
        this(new Grid(zones),drag,publish);
    }
    WaterZoneInteractionService(Grid grid,boolean drag,Consumer<Event> publish) {
        this.grid=grid;
        this.drag=drag;
        this.publish=Objects.requireNonNull(publish);
    }

    public static List<Zone> load(Path file) throws SQLException,IOException {
        if (Files.size(file)>8_388_608) throw new IOException("oversized nav");
        String text=Files.readString(file);
        String query="""
            SELECT z.key,json_extract(z.value,'$.map'),json_extract(z.value,'$.surfaceY'),
              json_extract(z.value,'$.limit'),json_extract(z.value,'$.drag'),
              json_extract(p.value,'$[0]'),json_extract(z.value,'$.depth['||p.key||']'),json_extract(p.value,'$[1]')
            FROM json_each(?, '$.zones') z JOIN json_each(z.value,'$.polygon') p
            ORDER BY z.key,p.key
            """;
        var output=new ArrayList<Zone>();
        try (Connection c=DriverManager.getConnection("jdbc:sqlite::memory:");
             var q=c.prepareStatement(query)) {
            q.setString(1,text);
            try (var r=q.executeQuery()) {
                var points=new ArrayList<Vec>();
                int index=-1;String map="";double y=0,max=0,drag=0;
                while (r.next()) {
                    for (int i=3;i<=8;i++) if (!(r.getObject(i) instanceof Number))
                        throw new SQLException("missing navigation field "+i);
                    if (index!=r.getInt(1)) {
                        if (index!=-1) output.add(new Zone(map,points,y,max,drag));
                        points.clear();index=r.getInt(1);map=r.getString(2);
                        y=r.getDouble(3);max=r.getDouble(4);drag=r.getDouble(5);
                    }
                    points.add(new Vec(r.getDouble(6),r.getDouble(7),r.getDouble(8)));
                }
                if (index!=-1) output.add(new Zone(map,points,y,max,drag));
            }
        }
        return List.copyOf(output);
    }
    public Sample update(int actor,String map,Vec point,long now) {
        Sample old=observations.get(actor);
        if (old!=null && now<=old.time) return old;
        double seconds=old==null ? 0 : (now-old.time)*1e-9;
        Vec velocity=old==null || seconds>2 ? Vec.ZERO : point.minus(old.point).scale(1./seconds);
        Zone zone=grid.at(map,point);
        long last=old==null ? 0 : old.emitted;
        double depth=zone==null?0:zone.depth(point);
        boolean arriving=zone!=null && (old==null || old.zone==null || !zone.map.equals(old.zone.map));
        boolean leaving=zone==null && old!=null && old.zone!=null;
        boolean moving=velocity.planar()>.15 || velocity.y()<-3.5;
        long interval=velocity.planar()<3.5 ? 390_000_000L : 175_000_000L;
        if (arriving || leaving || (zone!=null && moving && now-last>=interval)) {
            String effect=leaving ? "" : FluidDragModel.effect(velocity,depth);
            publish.accept(new Event(actor,leaving?"exit":arriving?"enter":"step",effect,
                point,depth,FluidDragModel.energy(velocity,depth)));
            last=now;
        }
        if (zone!=null && drag) velocity=FluidDragModel.attenuate(velocity,depth,zone.drag,seconds);
        var state=new Sample(point,velocity,now,last,zone);
        observations.put(actor,state);
        return state;
    }
    public boolean canFish(int actor,long now) {
        Sample s=observations.get(actor);
        return s!=null && s.zone!=null && s.velocity.planar()<=.5 && now>=s.time && now-s.time<=5_000_000_000L;
    }
    public void forget(int actor) { observations.remove(actor); }
    public void clear() { observations.clear(); }
}
