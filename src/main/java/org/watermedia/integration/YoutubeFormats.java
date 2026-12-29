package org.watermedia.integration;
import java.net.URI;
import java.util.*;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.Track;
/** Per-format headers and bounded same-language alternatives from one resolver response. */
public final class YoutubeFormats {
 private record Format(URI uri,String language,boolean audioOnly,HttpHeaders headers,String codec,String protocol,String client){}
 private record Entry(HttpHeaders headers,List<URI> alternatives){}
 private static final Map<URI,Entry> CACHE=new LinkedHashMap<>(128,.75f,true){protected boolean removeEldestEntry(Map.Entry<URI,YoutubeFormats.Entry> e){return size()>2048;}};
 private YoutubeFormats(){}
 private static Object get(Object o,String key)throws ReflectiveOperationException{return o==null?null:o.getClass().getMethod("get",String.class).invoke(o,key);}
 private static String str(Object o,String key)throws ReflectiveOperationException{Object v=get(o,key);return v==null||Boolean.TRUE.equals(v.getClass().getMethod("isJsonNull").invoke(v))?null:(String)v.getClass().getMethod("getAsString").invoke(v);}
 private static HttpHeaders headers(Object f)throws ReflectiveOperationException{
  Object o=get(f,"http_headers");HttpHeaders h=new HttpHeaders();if(o==null||!Boolean.TRUE.equals(o.getClass().getMethod("isJsonObject").invoke(o)))return h;
  for(Object e:(Set<?>)o.getClass().getMethod("entrySet").invoke(o)){Map.Entry<?,?> p=(Map.Entry<?,?>)e;String k=(String)p.getKey();String v=str(o,k);if(v!=null&&k.matches("[A-Za-z0-9-]+")&&!v.contains("\r")&&!v.contains("\n")&&!Set.of("host","range","content-length","connection","transfer-encoding","accept-encoding").contains(k.toLowerCase(Locale.ROOT)))h.set(k,v);}
  return h;
 }
 public static void capture(Object json){try{
  String page=str(json,"webpage_url");if(!MediaPolicy.youtube(page))return;Object array=get(json,"formats");if(!(array instanceof Iterable<?> formats))return;List<Format> list=new ArrayList<>();
  for(Object f:formats){try{URI u=URI.create(str(f,"url"));if(!MediaPolicy.googleVideo(u))continue;String ac=str(f,"acodec"),vc=str(f,"vcodec");boolean audio="none".equals(vc)&&ac!=null&&!"none".equals(ac);list.add(new Format(u,Objects.toString(str(f,"language"),""),audio,headers(f),Objects.toString(ac,""),Objects.toString(str(f,"protocol"),""),param(u,"c")));}catch(Exception ignored){}}
  synchronized(CACHE){for(Format f:list){List<URI> alts=new ArrayList<>();if(f.audioOnly){List<Format> choices=new ArrayList<>();for(Format other:list)if(other.audioOnly&&!other.uri.equals(f.uri)&&other.language.equalsIgnoreCase(f.language))choices.add(other);
   // Prefer different delivery/codec families over different bitrates of the same stream.
   Set<String> seen=new HashSet<>();seen.add(family(f));
   while(alts.size()<2&&!choices.isEmpty()){
    Format best=null;int score=Integer.MIN_VALUE;
    for(Format other:choices){int s=(!seen.contains(family(other))?16:0)+(!f.protocol.equals(other.protocol)?8:0)+(!f.client.equals(other.client)?4:0)+(!f.codec.equals(other.codec)?2:0)+(!param(f.uri,"itag").equals(param(other.uri,"itag"))?1:0);if(s>score){best=other;score=s;}}
    alts.add(best.uri);seen.add(family(best));URI selected=best.uri;choices.removeIf(x->x.uri.equals(selected));
   }
  }CACHE.put(f.uri,new Entry(f.headers,List.copyOf(alts)));}}
 }catch(Exception e){System.getLogger("WaterMedia").log(System.Logger.Level.DEBUG,"Could not record YouTube format metadata");}}
 private static String family(Format f){return f.protocol+"|"+f.client+"|"+f.codec;}
 private static String param(URI uri,String key){String q=uri.getRawQuery();if(q!=null)for(String p:q.split("&"))if(p.startsWith(key+"="))return p.substring(key.length()+1);return "";}
 public static HttpHeaders forUri(URI u,HttpHeaders fallback){if(!MediaPolicy.googleVideo(u))return fallback;Entry e; synchronized(CACHE){e=CACHE.get(u);}return e==null||e.headers.empty()?fallback:new HttpHeaders(fallback).merge(e.headers);}
 public static List<Track> alternatives(Track t){if(t==null||!MediaPolicy.googleVideo(t.uri()))return List.of();Entry e;synchronized(CACHE){e=CACHE.get(t.uri());}return e==null?List.of():e.alternatives.stream().map(u->new Track(t.name(),t.lang(),u)).toList();}
 public static Track alternate(Track t){var a=alternatives(t);return a.isEmpty()?null:a.get(0);}
}
