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
                    map.computeIfAbsent(key(x,y),k->new ArrayList<>(2)).add(z);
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
        try {
            return new StreamZoneParser(text).parseZones();
        } catch (IllegalArgumentException ex) {
            throw new SQLException("invalid navigation json: "+ex.getMessage(),ex);
        }
    }
    private static final class StreamZoneParser {
        private final String s;
        private final int n;
        private int i;
        private final Map<String,String> mapPool=new HashMap<>(32);
        private double[] px=new double[16], pz=new double[16], dp=new double[16];
        StreamZoneParser(String s) { this.s=s; this.n=s.length(); }
        List<Zone> parseZones() throws SQLException {
            skipWs();
            expect('{');
            List<Zone> result=null;
            skipWs();
            if (i<n && s.charAt(i)=='}') { i++; skipWs(); ensureEof(); return List.of(); }
            while (true) {
                skipWs();
                String key=str();
                skipWs();
                expect(':');
                if ("zones".equals(key)) {
                    result=readZonesArray();
                } else {
                    skipValue();
                }
                skipWs();
                if (i>=n) throw new IllegalArgumentException("unclosed root");
                char ch=s.charAt(i++);
                if (ch=='}') break;
                if (ch!=',') throw new IllegalArgumentException("expected , or }");
            }
            skipWs();
            ensureEof();
            return result==null ? List.of() : List.copyOf(result);
        }
        private void ensureEof() { if (i!=n) throw new IllegalArgumentException("trailing content"); }
        private void expect(char want) {
            if (i>=n || s.charAt(i)!=want) throw new IllegalArgumentException("expected "+want);
            i++;
        }
        private void skipWs() {
            while (i<n) {
                char c=s.charAt(i);
                if (c==' ' || c=='\t' || c=='\r' || c=='\n') i++; else break;
            }
        }
        private List<Zone> readZonesArray() throws SQLException {
            skipWs();
            if (i<n && s.charAt(i)=='n') { lit("null"); return List.of(); }
            expect('[');
            var out=new ArrayList<Zone>(1024);
            var pts=new ArrayList<Vec>(8);
            skipWs();
            if (i<n && s.charAt(i)==']') { i++; return out; }
            while (true) {
                Zone z=readZoneObject(pts);
                if (z!=null) out.add(z);
                skipWs();
                if (i>=n) throw new IllegalArgumentException("unclosed zones");
                char ch=s.charAt(i++);
                if (ch==']') return out;
                if (ch!=',') throw new IllegalArgumentException("expected , or ]");
            }
        }
        private Zone readZoneObject(ArrayList<Vec> pts) throws SQLException {
            skipWs();
            expect('{');
            String map=null;
            double surfaceY=Double.NaN, limit=Double.NaN, dragVal=Double.NaN;
            boolean hasY=false, hasLim=false, hasDrag=false, hasPoly=false, hasDepth=false;
            int polyLen=0, depthLen=0;
            skipWs();
            if (i<n && s.charAt(i)=='}') { i++; throw new SQLException("missing navigation field 2"); }
            while (true) {
                skipWs();
                String k=str();
                skipWs();
                expect(':');
                switch (k) {
                    case "map" -> { skipWs(); if (i>=n || s.charAt(i)!='"') throw new SQLException("missing navigation field 2"); String m=str(); map=mapPool.computeIfAbsent(m,x->x); }
                    case "surfaceY" -> { surfaceY=readRequiredDouble(3); hasY=true; }
                    case "limit" -> { limit=readRequiredDouble(4); hasLim=true; }
                    case "drag" -> { dragVal=readRequiredDouble(5); hasDrag=true; }
                    case "polygon" -> { polyLen=readPolygon(); hasPoly=true; }
                    case "depth" -> { depthLen=readDepths(); hasDepth=true; }
                    default -> skipValue();
                }
                skipWs();
                if (i>=n) throw new IllegalArgumentException("unclosed zone");
                char ch=s.charAt(i++);
                if (ch=='}') break;
                if (ch!=',') throw new IllegalArgumentException("expected , or }");
            }
            if (!hasPoly || !hasDepth) throw new SQLException("missing navigation polygon/depth");
            if (polyLen==0) return null;
            if (map==null) throw new SQLException("missing navigation field 2");
            if (!hasY) throw new SQLException("missing navigation field 3");
            if (!hasLim) throw new SQLException("missing navigation field 4");
            if (!hasDrag) throw new SQLException("missing navigation field 5");
            if (depthLen<polyLen) throw new SQLException("missing navigation field 7");
            pts.clear();
            for (int k=0; k<polyLen; k++) pts.add(new Vec(px[k], dp[k], pz[k]));
            return new Zone(map, pts, surfaceY, limit, dragVal);
        }
        private int readPolygon() throws SQLException {
            skipWs();
            if (i>=n || s.charAt(i)!='[') throw new SQLException("missing navigation polygon");
            i++;
            int count=0;
            skipWs();
            if (i<n && s.charAt(i)==']') { i++; return 0; }
            while (true) {
                skipWs();
                if (i>=n || s.charAt(i)!='[') throw new SQLException("missing navigation field 6");
                i++;
                double x=readRequiredDouble(6);
                skipWs();
                expect(',');
                double z=readRequiredDouble(8);
                skipWs();
                while (i<n && s.charAt(i)==',') { i++; skipValue(); skipWs(); }
                expect(']');
                if (count>=px.length) { px=Arrays.copyOf(px,px.length*2); pz=Arrays.copyOf(pz,pz.length*2); }
                px[count]=x; pz[count]=z; count++;
                skipWs();
                if (i>=n) throw new IllegalArgumentException("unclosed polygon");
                char ch=s.charAt(i++);
                if (ch==']') return count;
                if (ch!=',') throw new IllegalArgumentException("expected , or ]");
            }
        }
        private int readDepths() throws SQLException {
            skipWs();
            if (i>=n || s.charAt(i)!='[') throw new SQLException("missing navigation depth");
            i++;
            int count=0;
            skipWs();
            if (i<n && s.charAt(i)==']') { i++; return 0; }
            while (true) {
                double d=readRequiredDouble(7);
                if (count>=dp.length) dp=Arrays.copyOf(dp,dp.length*2);
                dp[count++]=d;
                skipWs();
                if (i>=n) throw new IllegalArgumentException("unclosed depth");
                char ch=s.charAt(i++);
                if (ch==']') return count;
                if (ch!=',') throw new IllegalArgumentException("expected , or ]");
            }
        }
        private double readRequiredDouble(int field) throws SQLException {
            skipWs();
            if (i>=n) throw new SQLException("missing navigation field "+field);
            char c=s.charAt(i);
            if (!(c=='-' || (c>='0' && c<='9'))) throw new SQLException("missing navigation field "+field);
            return readDouble();
        }
        private void skipValue() {
            skipWs();
            if (i>=n) throw new IllegalArgumentException("unexpected eof");
            char c=s.charAt(i);
            switch (c) {
                case '{' -> {
                    i++; skipWs();
                    if (i<n && s.charAt(i)=='}') { i++; return; }
                    while (true) {
                        skipWs(); str(); skipWs(); expect(':'); skipValue(); skipWs();
                        if (i>=n) throw new IllegalArgumentException("unclosed obj");
                        char ch=s.charAt(i++);
                        if (ch=='}') return;
                        if (ch!=',') throw new IllegalArgumentException("expected , or }");
                    }
                }
                case '[' -> {
                    i++; skipWs();
                    if (i<n && s.charAt(i)==']') { i++; return; }
                    while (true) {
                        skipValue(); skipWs();
                        if (i>=n) throw new IllegalArgumentException("unclosed arr");
                        char ch=s.charAt(i++);
                        if (ch==']') return;
                        if (ch!=',') throw new IllegalArgumentException("expected , or ]");
                    }
                }
                case '"' -> str();
                case 't' -> lit("true");
                case 'f' -> lit("false");
                case 'n' -> lit("null");
                default -> readDouble();
            }
        }
        private String str() {
            if (i>=n || s.charAt(i)!='"') throw new IllegalArgumentException("expected string");
            i++;
            int start=i;
            while (i<n) {
                char c=s.charAt(i);
                if (c=='"') { String r=s.substring(start,i); i++; return r; }
                if (c=='\\') break;
                if (c<0x20) throw new IllegalArgumentException("control char");
                i++;
            }
            var sb=new StringBuilder(s.substring(start,i));
            while (i<n) {
                char c=s.charAt(i++);
                if (c=='"') return sb.toString();
                if (c=='\\') {
                    if (i>=n) throw new IllegalArgumentException("eof in escape");
                    char e=s.charAt(i++);
                    switch (e) {
                        case '"', '\\', '/' -> sb.append(e);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (i+4>n) throw new IllegalArgumentException("bad unicode");
                            sb.append((char)Integer.parseInt(s,i,i+4,16));
                            i+=4;
                        }
                        default -> throw new IllegalArgumentException("bad escape");
                    }
                } else {
                    if (c<0x20) throw new IllegalArgumentException("control char");
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unclosed string");
        }
        private void lit(String word) {
            if (!s.regionMatches(i,word,0,word.length())) throw new IllegalArgumentException("bad literal");
            i+=word.length();
        }
        private double readDouble() {
            int start=i;
            boolean neg=false;
            if (i<n && s.charAt(i)=='-') { neg=true; i++; }
            long intPart=0;
            int digits=0;
            while (i<n) {
                char c=s.charAt(i);
                if (c>='0' && c<='9') { intPart=intPart*10+(c-'0'); digits++; i++; }
                else break;
            }
            if (digits==0) throw new IllegalArgumentException("bad number");
            if (digits<=15 && i<n && s.charAt(i)=='.') {
                int dot=i++;
                long frac=0;
                double scale=1.0;
                int fdigits=0;
                while (i<n) {
                    char c=s.charAt(i);
                    if (c>='0' && c<='9') {
                        if (fdigits<15) { frac=frac*10+(c-'0'); scale*=10.0; }
                        fdigits++; i++;
                    } else break;
                }
                if (fdigits==0) throw new IllegalArgumentException("bad fraction");
                if (i>=n || (s.charAt(i)!='e' && s.charAt(i)!='E')) {
                    if (digits+fdigits<=15) {
                        double val=intPart+(frac/scale);
                        return neg ? -val : val;
                    }
                    return Double.parseDouble(s.substring(start,i));
                }
                i=dot;
            } else if (digits<=15 && (i>=n || (s.charAt(i)!='.' && s.charAt(i)!='e' && s.charAt(i)!='E'))) {
                return neg ? -(double)intPart : (double)intPart;
            }
            if (i<n && s.charAt(i)=='.') {
                i++;
                int f=0;
                while (i<n && s.charAt(i)>='0' && s.charAt(i)<='9') { i++; f++; }
                if (f==0) throw new IllegalArgumentException("bad fraction");
            }
            if (i<n && (s.charAt(i)=='e' || s.charAt(i)=='E')) {
                i++;
                if (i<n && (s.charAt(i)=='+' || s.charAt(i)=='-')) i++;
                int e=0;
                while (i<n && s.charAt(i)>='0' && s.charAt(i)<='9') { i++; e++; }
                if (e==0) throw new IllegalArgumentException("bad exponent");
            }
            return Double.parseDouble(s.substring(start,i));
        }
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
