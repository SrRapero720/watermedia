package org.watermedia.integration;
import java.net.URI;
import java.util.Locale;
public final class MediaPolicy {
 private MediaPolicy(){}
 public static boolean youtube(URI u){if(u==null||u.getHost()==null||!("https".equalsIgnoreCase(u.getScheme())||"http".equalsIgnoreCase(u.getScheme())))return false; String h=u.getHost().toLowerCase(Locale.ROOT);return h.equals("youtube.com")||h.endsWith(".youtube.com")||h.equals("youtu.be")||h.equals("youtube-nocookie.com")||h.endsWith(".youtube-nocookie.com");}
 public static boolean youtube(String u){try{return u!=null&&youtube(URI.create(u));}catch(IllegalArgumentException e){return false;}}
 public static boolean googleVideo(URI u){if(u==null||u.getHost()==null||!"https".equalsIgnoreCase(u.getScheme()))return false;String h=u.getHost().toLowerCase(Locale.ROOT);return h.equals("googlevideo.com")||h.endsWith(".googlevideo.com");}
}