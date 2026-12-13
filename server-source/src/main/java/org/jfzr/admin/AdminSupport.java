package org.jfzr.admin;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;

/** Small JSON writer and parameterized SQL helpers; table/column names are never supplied by the browser. */
public final class AdminSupport {
    private AdminSupport(){}
    public static void check(boolean ok,String code){if(!ok)throw new IllegalArgumentException(code);}
    public static String json(Object v){
        if(v==null)return "null";
        if(v instanceof Number || v instanceof Boolean)return v.toString();
        if(v instanceof Map<?,?> map){
            var j=new StringJoiner(",","{","}");
            map.forEach((k,value)->j.add(json(k.toString())+":"+json(value)));return j.toString();
        }
        if(v instanceof Iterable<?> sequence){
            var j=new StringJoiner(",","[","]");for(Object e:sequence)j.add(json(e));return j.toString();
        }
        var s=new StringBuilder("\"");
        for(char c:v.toString().toCharArray()){
            if(c=='"' || c=='\\')s.append('\\').append(c);
            else if(c<' ' || c=='<' || c=='>' || c=='&')s.append(String.format(Locale.ROOT,"\\u%04x",(int)c));
            else s.append(c);
        }
        return s.append('"').toString();
    }
    public static String sha(String value)throws GeneralSecurityException{
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
    static PreparedStatement prepare(Connection c,String sql,Object...args)throws SQLException{
        var q=c.prepareStatement(sql);
        try{for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);return q;}
        catch(SQLException ex){q.close();throw ex;}
    }
    public static int update(Connection c,String sql,Object...args)throws SQLException{
        try(var q=prepare(c,sql,args)){return q.executeUpdate();}
    }
    public static List<Map<String,Object>> rows(Connection c,String sql,Object...args)throws SQLException{
        List<Map<String,Object>> out=new ArrayList<>();
        try(var q=prepare(c,sql,args);var r=q.executeQuery()){
            var md=r.getMetaData();
            while(r.next()){
                Map<String,Object> row=new LinkedHashMap<>();
                for(int i=1;i<=md.getColumnCount();i++)row.put(md.getColumnLabel(i),r.getObject(i));
                out.add(row);
            }
        }
        return out;
    }
    public static long scalar(Connection c,String sql,Object...args)throws SQLException{
        try(var q=prepare(c,sql,args);var r=q.executeQuery()){
            check(r.next(),"not_found");return r.getLong(1);
        }
    }
    static long number(Map<String,String> input,String key,long low,long high){
        long n=Long.parseLong(input.getOrDefault(key,"0"));check(n>=low && n<=high,"range:"+key);return n;
    }
    static String text(Map<String,String> input,String key,int length){
        String s=input.getOrDefault(key,"").strip();
        check(!s.isBlank() && s.length()<=length && s.codePoints().noneMatch(Character::isISOControl),"field:"+key);
        return s;
    }
    public static long now(){return System.currentTimeMillis()/1000;}
    public record Cidr(int network,int mask) {
        static int bits(String address){
            String[] pcs=address.split("\\.",-1);check(pcs.length==4,"IPv4");
            int value=0;for(String part:pcs){
                check(part.matches("0|[1-9][0-9]{0,2}") && Integer.parseInt(part)<256,"IPv4");
                value=value<<8 | Integer.parseInt(part);
            }
            return value;
        }
        public static Cidr parse(String s){
            String[] pair=s.split("/",-1);check(pair.length<=2,"CIDR");
            int prefix=pair.length==2?Integer.parseInt(pair[1]):32;
            check(prefix>=1 && prefix<=32,"prefix");
            int mask=-1<<(32-prefix);
            return new Cidr(bits(pair[0])&mask,mask);
        }
        public boolean contains(String ip){
            try{return (bits(ip)&mask)==network;}
            catch(IllegalArgumentException ex){return false;}
        }
    }
}
