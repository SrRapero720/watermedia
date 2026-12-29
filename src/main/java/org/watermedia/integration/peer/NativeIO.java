package org.watermedia.integration.peer;
import java.net.URI;import org.bytedeco.javacpp.IntPointer;import org.watermedia.natives.ffmpeg.avutil.AVDictionary;import org.watermedia.natives.ffmpeg.global.avutil;
public final class NativeIO {
 public static IntPointer interrupt(IntPointer p,int v,URI u){return PeerShare.isProxy(u)&&v==1?p:p.put(v);}
 public static void options(AVDictionary o,URI u){if(!PeerShare.isProxy(u))return;String[] a={"seekable","1","request_size","2097152","short_seek_size","32768","multiple_requests","0","reconnect_streamed","0","reconnect_max_retries","2","reconnect_delay_total_max","5","rw_timeout","12000000","timeout","12000000"};for(int i=0;i<a.length;i+=2)avutil.av_dict_set(o,a[i],a[i+1],0);}
}
