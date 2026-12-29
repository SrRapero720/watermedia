package org.watermedia.api.player;
import java.net.URI;import java.nio.*;import java.nio.file.*;import java.util.*;import org.watermedia.integration.MediaPolicy;import org.watermedia.integration.peer.PeerShare;
public final class PersonalAudio {
 static final Path FILE=Path.of("config","watermedia-local-tracks.properties"); static final Properties tracks=new Properties(); static {try(var in=Files.newInputStream(FILE)){tracks.load(in);}catch(Exception ignored){}}
 static final ThreadLocal<ByteBuffer> buffers=new ThreadLocal<>();
 public static boolean local(URI u){return u!=null&&(PeerShare.isPeer(u)||"file".equalsIgnoreCase(u.getScheme()));}
 public static boolean local(String s){try{return local(URI.create(s));}catch(Exception e){return false;}}
 public static boolean enhanced(String s){return local(s)||MediaPolicy.youtube(s);}
 public static boolean upload(SFXEngine e,ByteBuffer b,MediaPlayer p){int g=PeerVolume.get();var t=e.sampleType();if(g==100||p.mrl()==null||!enhanced(p.mrl().uri().toString())||t==null||b.remaining()%t.bytes()!=0)return e.upload(b);ByteBuffer out=buffers.get();if(out==null||out.capacity()<b.remaining()){out=ByteBuffer.allocateDirect(b.remaining());buffers.set(out);}return e.upload(PeerVolume.scale(b,out,t,g));}
 public static synchronized void remember(MediaPlayer p,MediaPlayer.AudioTrack t){if(t==null||p.mrl()==null||!local(p.mrl().uri()))return;tracks.setProperty(p.mrl().uri().toString(),t.track()+","+t.stream()+","+Objects.toString(t.lang(),""));try{Files.createDirectories(FILE.getParent());Path tmp=FILE.resolveSibling(FILE.getFileName()+".tmp");try(var out=Files.newOutputStream(tmp)){tracks.store(out,"Local audio choices");}Files.move(tmp,FILE,StandardCopyOption.REPLACE_EXISTING);}catch(Exception ignored){}}
 public static synchronized MediaPlayer.AudioTrack restore(MediaPlayer.AudioTrack t,MediaPlayer p){if(t!=null||p.mrl()==null||!local(p.mrl().uri()))return t;try{String[] a=tracks.getProperty(p.mrl().uri().toString()).split(",",-1);return new MediaPlayer.AudioTrack(Integer.parseInt(a[0]),Integer.parseInt(a[1]),null,a[2].isEmpty()?null:a[2]);}catch(Exception e){return null;}}
 public static String label(MediaPlayer.AudioTrack t,MediaPlayer p){if(p==null||p.mrl()==null||!local(p.mrl().uri()))return t.name();String l=Objects.toString(t.lang(),"und");try{l=Locale.forLanguageTag(l).getISO3Language();}catch(Exception ignored){}if(l.isBlank())l="und";return l.toUpperCase(Locale.ROOT)+(t.name()==null?" — #"+(t.stream()+1):" — "+t.name());}
 public static int volume(int old,String url){return enhanced(url)?PeerVolume.get():old;} public static int limit(int old,String url){return enhanced(url)?300:old;}
 public static int commit(int value,int old,String url){if(!enhanced(url))return value;PeerVolume.set(value);return old;}
 public static int height(int old,MediaPlayer p){return p!=null&&p.mrl()!=null&&local(p.mrl().uri())&&p.sourceHeight()>0?p.sourceHeight():old;}
}
