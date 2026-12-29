package org.watermedia.integration.peer;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/** A capability-based, read-only media share and bounded, retrying range proxy. */
public final class PeerShare {
    private static final System.Logger LOG = System.getLogger("WaterPeer");
    private static final SecureRandom RNG = new SecureRandom();
    private static final String PREFIX = "/wmpeer/";
    private static final Pattern PATH = Pattern.compile("/wmpeer/[0-9a-f]{48}\\.([a-z0-9]{1,5})");
    private static final Map<String,String> TYPES = Map.ofEntries(
        Map.entry("mp4","video/mp4"), Map.entry("m4v","video/mp4"), Map.entry("mkv","video/x-matroska"),
        Map.entry("webm","video/webm"), Map.entry("mov","video/quicktime"), Map.entry("avi","video/x-msvideo"),
        Map.entry("mpg","video/mpeg"), Map.entry("mpeg","video/mpeg"), Map.entry("ts","video/mp2t"),
        Map.entry("mp3","audio/mpeg"), Map.entry("wav","audio/wav"), Map.entry("flac","audio/flac"),
        Map.entry("ogg","audio/ogg"), Map.entry("opus","audio/ogg"), Map.entry("m4a","audio/mp4"),
        Map.entry("aac","audio/aac"), Map.entry("png","image/png"), Map.entry("jpg","image/jpeg"),
        Map.entry("jpeg","image/jpeg"), Map.entry("gif","image/gif"), Map.entry("webp","image/webp"));
    private static final int CHUNK = 1024*1024, CACHE_CHUNKS = 24, WRITE_SIZE = 32*1024;
    private static final ConcurrentMap<ChunkKey,CompletableFuture<byte[]>> INFLIGHT = new ConcurrentHashMap<>();
    private static final Set<ChunkKey> SCHEDULED = ConcurrentHashMap.newKeySet();
    private static final ThreadPoolExecutor PREFETCH = new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(24),r->{Thread t=new Thread(r,"WaterPeer-prefetch");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private static final ConcurrentMap<String,Shared> SHARES = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String,Remote> REMOTES = new ConcurrentHashMap<>();
    private static final Map<URI,URI> PROXIES = new HashMap<>();
    private static final LinkedHashMap<ChunkKey,byte[]> CACHE = new LinkedHashMap<>(128,.75f,true);
    private static final LinkedHashMap<ChunkKey,Path> DISK = new LinkedHashMap<>(128,.75f,true);
    private static Path diskDir;
    private static final java.util.concurrent.atomic.LongAdder downloaded=new java.util.concurrent.atomic.LongAdder(), diskHits=new java.util.concurrent.atomic.LongAdder(), retries=new java.util.concurrent.atomic.LongAdder();
    private static long reportAt=System.nanoTime(), reportBytes;
    private static void report(){
        long now=System.nanoTime();double seconds=(now-reportAt)/1e9;if(seconds<5)return;
        long bytes=downloaded.sum();LOG.log(System.Logger.Level.INFO,String.format(Locale.ROOT,"Peer transfer: %.2f Mbit/s, disk hits=%d, retries=%d",(bytes-reportBytes)*8/seconds/1e6,diskHits.sum(),retries.sum()));reportAt=now;reportBytes=bytes;
    }
    private static byte[] diskRead(ChunkKey key,int expected){synchronized(DISK){Path p=DISK.get(key);if(p==null)return null;try{byte[] b=Files.readAllBytes(p);if(b.length==expected){diskHits.increment();return b;}}catch(IOException ignored){}DISK.remove(key);try{Files.deleteIfExists(p);}catch(IOException ignored){}return null;}}
    private static void diskWrite(ChunkKey key,byte[] b){synchronized(DISK){if(DISK.containsKey(key))return;Path p=null;try{if(diskDir==null)diskDir=Files.createTempDirectory("waterpeer-cache-");while(DISK.size()>=512){var it=DISK.entrySet().iterator();var old=it.next();Files.deleteIfExists(old.getValue());it.remove();}p=Files.createTempFile(diskDir,"chunk-",".bin");Files.write(p,b);DISK.put(key,p);}catch(IOException e){if(p!=null)try{Files.deleteIfExists(p);}catch(IOException ignored){}}}}
    private static void diskClear(){synchronized(DISK){for(Path p:DISK.values())try{Files.deleteIfExists(p);}catch(IOException ignored){}DISK.clear();if(diskDir!=null)try{Files.deleteIfExists(diskDir);}catch(IOException ignored){}diskDir=null;}}
    private static HttpServer host, proxy;
    private static Endpoint active;
    private static volatile Settings settings;
    private static volatile long nextSettings;
    private static volatile Endpoint cachedEndpoint;
    private static volatile long nextEndpoint;
    private static String lastEndpointReport;
    private record Settings(boolean enabled, String bind, int port) {}
    private record Endpoint(InetAddress addr,int port) {}
    private record Shared(Path path,long size,FileTime modified,Object key,String mime,URI uri) {}
    private record Remote(URI uri,long size,String mime,String etag, TransferPolicy policy) {
        Remote(URI uri,long size,String mime,String etag) {
            this(uri,size,mime,etag,new TransferPolicy());
        }
    }

    /** Conservative speculation on slow or failing links; never changes cache limits. */
    static final class TransferPolicy {
        private int window = 4;
        private int fastSamples;
        synchronized int window() { return window; }
        synchronized void failed() { window = 0; fastSamples = 0; }
        synchronized void success(long bytes,long nanos) {
            double mbps = bytes * 8000.0 / Math.max(1,nanos);
            if (mbps < 8) { window = 1; fastSamples = 0; }
            else if (mbps < 24) { window = 4; fastSamples = 0; }
            else if (++fastSamples >= 3) { window = Math.min(16, Math.max(4,window)*2); fastSamples = 0; }
        }
    }
    private record ChunkKey(URI uri,long index) {}
    private record Range(long first,long last,boolean partial) { long count(){return last-first+1;} }
    private PeerShare() {}

    private static final Path REGISTRY=Path.of("config","waterpeer-shares.properties");
    private static boolean initialized;
    public static synchronized void initialize(){
        if(initialized)return;initialized=true;config();
        ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"WaterPeer-restore");t.setDaemon(true);return t;});
        executor.scheduleWithFixedDelay(()->{try{restore();}catch(Exception e){LOG.log(System.Logger.Level.DEBUG,"Share restoration deferred",e);}},0,5,TimeUnit.SECONDS);
    }
    private static synchronized void restore()throws IOException{
        Endpoint e=endpoint();if(e==null||!Files.isRegularFile(REGISTRY))return;
        Properties entries=new Properties();try(InputStream in=Files.newInputStream(REGISTRY)){entries.load(in);}
        boolean any=false;
        for(String link:entries.stringPropertyNames()){
            if(SHARES.size()>=64)break;
            try{
                URI u=URI.create(link);if(!isPeer(u)||!u.getHost().equals(address(e.addr))||u.getPort()!=e.port||SHARES.containsKey(u.getRawPath()))continue;
                String[] fields=entries.getProperty(link).split("\\|",4);if(fields.length!=4)continue;
                Path p=Path.of(new String(Base64.getUrlDecoder().decode(fields[3]),java.nio.charset.StandardCharsets.UTF_8));
                if(!p.isAbsolute()||!p.toRealPath().equals(p)||!ext(p).equals(u.getRawPath().substring(u.getRawPath().lastIndexOf('.')+1)))continue;
                BasicFileAttributes a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if(!a.isRegularFile()||!Files.isReadable(p)||a.size()!=Long.parseLong(fields[0])||!a.lastModifiedTime().toString().equals(fields[1])||!Objects.toString(a.fileKey(),"").equals(new String(Base64.getUrlDecoder().decode(fields[2]),java.nio.charset.StandardCharsets.UTF_8)))continue;
                startHost(e);SHARES.put(u.getRawPath(),new Shared(p,a.size(),a.lastModifiedTime(),a.fileKey(),mime(u),u));any=true;
            }catch(Exception ignored){/* Missing or changed files must never silently become shared. */}
        }
        if(any)LOG.log(System.Logger.Level.INFO,"Restored existing authorized peer shares");
    }
    private static void persist(Shared shared)throws IOException{
        Properties entries=new Properties();if(Files.exists(REGISTRY))try(InputStream in=Files.newInputStream(REGISTRY)){entries.load(in);}
        Base64.Encoder enc=Base64.getUrlEncoder();var utf=java.nio.charset.StandardCharsets.UTF_8;
        String value=shared.size+"|"+shared.modified+"|"+enc.encodeToString(Objects.toString(shared.key,"").getBytes(utf))+"|"+enc.encodeToString(shared.path.toString().getBytes(utf));
        entries.setProperty(shared.uri.toString(),value);
        Files.createDirectories(REGISTRY.getParent());Path tmp=Files.createTempFile(REGISTRY.getParent(),"waterpeer-shares-",".tmp");
        try{try(OutputStream out=Files.newOutputStream(tmp)){entries.store(out,"Private authorized file links. Delete this file with Minecraft closed to revoke saved shares.");}
            try{Files.move(tmp,REGISTRY,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException x){Files.move(tmp,REGISTRY,StandardCopyOption.REPLACE_EXISTING);}
        }finally{Files.deleteIfExists(tmp);}
    }
    private static synchronized Settings config(){
        long now=System.nanoTime(); if(settings!=null && now-nextSettings<0)return settings;
        nextSettings=now+TimeUnit.SECONDS.toNanos(3);
        Path p=Path.of("config","waterpeer.properties"); Properties s=new Properties();
        try {
            if(!Files.exists(p)){ Files.createDirectories(p.getParent()); Files.writeString(p,"# WaterPeer multiplayer: auto prefers Tailscale, then a single eligible private LAN IPv4.\n# bind=tailscale restricts automatic selection to Tailscale. For ambiguous networks, set your own private IPv4.\n# TCP port must be reachable by other players; no public bind or router forwarding required for LAN/Tailscale.\n# Disable direct peer sharing with enabled=false; normal uploads are independent.\nenabled=true\nbind=auto\nport=25573\n",StandardOpenOption.CREATE_NEW); }
            try(InputStream in=Files.newInputStream(p)){s.load(in);}
            int port=Integer.parseInt(s.getProperty("port","25573").strip()); if(port<1024||port>65535)throw new IOException("Invalid port");
            String enabled=s.getProperty("enabled","true").strip();if(!enabled.equalsIgnoreCase("true")&&!enabled.equalsIgnoreCase("false"))throw new IOException("Invalid enabled setting");
            settings=new Settings(Boolean.parseBoolean(enabled),s.getProperty("bind","auto").strip(),port);
        } catch(Exception e){LOG.log(System.Logger.Level.WARNING,"Config invalid or unreadable; sharing disabled: "+e.getClass().getSimpleName()); settings=new Settings(false,"auto",25573);}
        return settings;
    }
    private static boolean privateIP(String ip){return PeerNetworkPolicy.privateIP(ip);}
    private static synchronized Endpoint endpoint(){
        long now=System.nanoTime();if(now-nextEndpoint<0)return cachedEndpoint;
        nextEndpoint=now+TimeUnit.SECONDS.toNanos(3);cachedEndpoint=null;
        Settings s=config();
        try {
            List<PeerNetworkPolicy.Candidate> candidates=new ArrayList<>();
            if(s.enabled){
                for(NetworkInterface ni:Collections.list(NetworkInterface.getNetworkInterfaces())){
                    boolean up=ni.isUp(),loopback=ni.isLoopback(),virtual=ni.isVirtual(),p2p=ni.isPointToPoint();
                    String name=ni.getName()+" "+ni.getDisplayName();
                    for(InetAddress a:Collections.list(ni.getInetAddresses()))if(a instanceof Inet4Address)candidates.add(new PeerNetworkPolicy.Candidate(a.getHostAddress(),name,up,loopback,virtual,p2p));
                }
            }
            var selected=PeerNetworkPolicy.select(s.enabled,s.bind,candidates);
            if(selected.address()!=null)cachedEndpoint=new Endpoint(InetAddress.getByName(selected.address()),s.port);
            String report=selected.reason()+(cachedEndpoint==null?"":" (TCP "+s.port+")");
            if(!report.equals(lastEndpointReport)){
                lastEndpointReport=report;
                LOG.log(cachedEndpoint==null&&s.enabled?System.Logger.Level.WARNING:System.Logger.Level.INFO,"Multiplayer setup: "+report+(cachedEndpoint==null&&s.enabled?"; check config/waterpeer.properties":""));
            }
        }catch(Exception e){LOG.log(System.Logger.Level.DEBUG,"Could not find sharing interface",e);}
        return cachedEndpoint;
    }
    public static boolean canHost(){return endpoint()!=null;}
    private static String ext(Path file)throws IOException{String n=file.getFileName().toString().toLowerCase(Locale.ROOT);int dot=n.lastIndexOf('.');String e=dot<0?"":n.substring(dot+1);if(!TYPES.containsKey(e))throw new IOException("Unsupported media file extension: "+e);return e;}
    public static String mime(URI uri){Matcher m=PATH.matcher(Objects.toString(uri.getRawPath(),""));return m.matches()?TYPES.get(m.group(1)):null;}
    public static boolean isProxy(URI uri){return uri!=null&&"http".equalsIgnoreCase(uri.getScheme())&&"127.0.0.1".equals(uri.getHost())&&uri.getPort()>=1024&&mime(uri)!=null&&uri.getRawQuery()==null&&uri.getRawFragment()==null&&uri.getRawUserInfo()==null;}
    public static boolean isPeer(URI uri){return uri!=null&&"http".equalsIgnoreCase(uri.getScheme())&&privateIP(uri.getHost())&&uri.getPort()>=1024&&uri.getPort()<=65535&&uri.getRawUserInfo()==null&&uri.getRawQuery()==null&&uri.getRawFragment()==null&&mime(uri)!=null;}
    public static boolean isPeer(String s){try{return s!=null&&isPeer(URI.create(s));}catch(IllegalArgumentException ex){return false;}}
    private static String token(){byte[] b=new byte[24];RNG.nextBytes(b);return HexFormat.of().formatHex(b);}
    private static String address(InetAddress a){return a.getHostAddress();}
    private static ExecutorService pool(String prefix){return new ThreadPoolExecutor(8,8,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(16),r->{Thread t=new Thread(r,prefix);t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());}
    private static HttpServer start(InetSocketAddress addr,HttpHandler handler,String name)throws IOException{
        HttpServer s=HttpServer.create(addr,32); s.createContext(PREFIX,handler); s.setExecutor(pool(name)); s.start(); return s;
    }
    private static synchronized void startHost(Endpoint e)throws IOException{
        if(host!=null){if(!e.equals(active))throw new IOException("Sharing address changed; restart Minecraft");return;}
        host=start(new InetSocketAddress(e.addr,e.port),PeerShare::serveHost,"WaterPeer-host");active=e;
        LOG.log(System.Logger.Level.INFO,"WaterPeer sharing on "+address(e.addr)+":"+e.port+" (private interface only)");
    }
    public static synchronized URI share(File file)throws IOException{
        Endpoint e=endpoint();if(e==null)throw new IOException("No unambiguous private IPv4 found; check config/waterpeer.properties");
        Path p=file.toPath().toRealPath();String ext=ext(p);BasicFileAttributes a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!a.isRegularFile()||a.size()<=0||!Files.isReadable(p))throw new IOException("Not a readable media file");
        restore();startHost(e);
        for(Shared old:SHARES.values())if(old.path.equals(p)&&same(old,a))return old.uri;
        if(SHARES.size()>=64)throw new IOException("Share limit (64) reached; close Minecraft and remove config/waterpeer-shares.properties to revoke all saved shares");
        String path=PREFIX+token()+"."+ext;
        URI u=URI.create("http://"+address(e.addr)+":"+e.port+path);
        Shared shared=new Shared(p,a.size(),a.lastModifiedTime(),a.fileKey(),TYPES.get(ext),u);
        persist(shared);SHARES.put(path,shared);
        LOG.log(System.Logger.Level.INFO,"Shared media, "+a.size()+" bytes; no upload performed");return u;
    }
    private static boolean same(Shared s,BasicFileAttributes a){return a.isRegularFile()&&a.size()==s.size&&a.lastModifiedTime().equals(s.modified)&&Objects.equals(a.fileKey(),s.key);}
    private static boolean unchanged(Shared s)throws IOException{return same(s,Files.readAttributes(s.path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS));}
    public static URI resolve(URI uri)throws IOException{
        if(!isPeer(uri))throw new IOException("Invalid peer URI");
        restore();Shared own=SHARES.get(uri.getRawPath());if(own!=null&&own.uri.equals(uri)){if(!unchanged(own))throw new IOException("Shared file changed");return own.path.toUri();}
        return proxyFor(uri);
    }
    static URI proxyFor(URI uri)throws IOException{
        synchronized(PeerShare.class){URI old=PROXIES.get(uri);if(old!=null)return old;if(PROXIES.size()>=64)throw new IOException("Peer playback limit reached; restart Minecraft");}
        Remote remote=probe(uri); // Never hold the share/config monitor during network IO.
        synchronized(PeerShare.class){
            URI old=PROXIES.get(uri);if(old!=null)return old;
            if(PROXIES.size()>=64)throw new IOException("Peer playback limit reached; restart Minecraft");
            if(proxy==null)proxy=start(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0),PeerShare::serveProxy,"WaterPeer-proxy");
            String suffix=uri.getRawPath().substring(uri.getRawPath().lastIndexOf('.'));
            String path=PREFIX+token()+suffix;REMOTES.put(path,remote);
            URI result=URI.create("http://127.0.0.1:"+proxy.getAddress().getPort()+path);PROXIES.put(uri,result);
            LOG.log(System.Logger.Level.INFO,"Peer stream ready, "+remote.size+" bytes; bounded range buffering enabled");return result;
        }
    }
    private static HttpURLConnection connection(URI uri)throws IOException{
        HttpURLConnection c=(HttpURLConnection)uri.toURL().openConnection(Proxy.NO_PROXY);c.setInstanceFollowRedirects(false);c.setConnectTimeout(6000);c.setReadTimeout(6000);c.setRequestProperty("Accept-Encoding","identity");return c;
    }
    private static Remote probe(URI uri)throws IOException{
        HttpURLConnection c=connection(uri);try{c.setRequestMethod("HEAD");if(c.getResponseCode()!=200)throw new IOException("Peer not reachable or file no longer shared (HTTP "+c.getResponseCode()+")");long size=c.getContentLengthLong();String type=c.getContentType();String etag=c.getHeaderField("ETag");if(size<=0||!Objects.equals(type,mime(uri))||!"bytes".equalsIgnoreCase(c.getHeaderField("Accept-Ranges"))||etag==null)throw new IOException("Peer did not return valid range metadata");return new Remote(uri,size,type,etag);}finally{c.disconnect();}
    }
    private static Range range(String value,long size){
        if(size<=0)return null;if(value==null)return new Range(0,size-1,false);
        if(!value.matches("bytes=[0-9]*-[0-9]*"))return null;
        try{String[] a=value.substring(6).split("-",-1);if(a[0].isEmpty()){long n=Long.parseLong(a[1]);return n>0?new Range(Math.max(0,size-n),size-1,true):null;}long first=Long.parseLong(a[0]);long last=a[1].isEmpty()?size-1:Math.min(size-1,Long.parseLong(a[1]));return first<size&&first<=last?new Range(first,last,true):null;}catch(NumberFormatException ex){return null;}
    }
    private static boolean method(HttpExchange x)throws IOException{String m=x.getRequestMethod();if(m.equals("GET")||m.equals("HEAD"))return true;x.getResponseHeaders().set("Allow","GET, HEAD");error(x,405);return false;}
    private static void error(HttpExchange x,int status)throws IOException{x.sendResponseHeaders(status,-1);}
    private static Range headers(HttpExchange x,long size,String type,String etag)throws IOException{
        Headers h=x.getResponseHeaders();h.set("Accept-Ranges","bytes");h.set("Content-Type",type);h.set("ETag",etag);h.set("Cache-Control","no-store");h.set("X-Content-Type-Options","nosniff");
        String ifMatch=x.getRequestHeaders().getFirst("If-Match");if(ifMatch!=null&&!ifMatch.equals(etag)){error(x,412);return null;}
        Range r=range(x.getRequestHeaders().getFirst("Range"),size);if(r==null){h.set("Content-Range","bytes */"+size);error(x,416);return null;}
        if(r.partial)h.set("Content-Range","bytes "+r.first+"-"+r.last+"/"+size);h.set("Content-Length",Long.toString(r.count()));
        x.sendResponseHeaders(r.partial?206:200,x.getRequestMethod().equals("HEAD")?-1:r.count());return r;
    }
    private static String etag(String path){return "\""+path.substring(PREFIX.length(),path.lastIndexOf('.'))+"\"";}
    private static void serveHost(HttpExchange x){try{
        if(!method(x))return;if(!config().enabled){error(x,403);return;}String path=x.getRequestURI().getRawPath();Shared s=SHARES.get(path);if(s==null||x.getRequestURI().getRawQuery()!=null){error(x,404);return;}
        if(!unchanged(s)){error(x,410);return;}
        try(FileChannel f=FileChannel.open(s.path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            if(f.size()!=s.size){error(x,410);return;}Range r=headers(x,s.size,s.mime,etag(path));if(r==null||x.getRequestMethod().equals("HEAD"))return;
            f.position(r.first);long left=r.count();byte[] buf=new byte[WRITE_SIZE];OutputStream out=x.getResponseBody();
            while(left>0){int n=f.read(ByteBuffer.wrap(buf,0,(int)Math.min(buf.length,left)));if(n<=0)throw new EOFException();out.write(buf,0,n);left-=n;}
        }
    }catch(IOException ignored){/* A seek normally closes the previous response. */}finally{x.close();}}
    private static void serveProxy(HttpExchange x){try{
        if(!method(x))return;Remote remote=REMOTES.get(x.getRequestURI().getRawPath());if(remote==null||x.getRequestURI().getRawQuery()!=null){error(x,404);return;}
        Range requested=range(x.getRequestHeaders().getFirst("Range"),remote.size);
        if(requested!=null&&!x.getRequestMethod().equals("HEAD")){
            long first=requested.first/CHUNK;
            try{chunk(remote,first);}catch(IOException e){LOG.log(System.Logger.Level.WARNING,"Peer data unavailable; retry playback or use server upload if configured");error(x,503);return;}
        }
        Range r=headers(x,remote.size,remote.mime,remote.etag);if(r==null||x.getRequestMethod().equals("HEAD"))return;
        long pos=r.first;OutputStream out=x.getResponseBody();while(pos<=r.last){long i=pos/CHUNK;byte[] b=chunk(remote,i);int off=(int)(pos%CHUNK);int n=(int)Math.min(b.length-off,r.last-pos+1);if(n<=0)throw new EOFException();
            for(int sent=0;sent<n;){int count=Math.min(WRITE_SIZE,n-sent);out.write(b,off+sent,count);sent+=count;}pos+=n;
            // Only prefetch after the consumer accepted bytes. Keep speculation bounded, including during seeks.
            if(pos<=r.last)prefetch(remote,i+1,Math.min(r.last/CHUNK,i+remote.policy.window()));}
    }catch(IOException ignored){/* FFmpeg may close on seek; only upstream retry failures are logged in chunk(). */}finally{x.close();}}
    private static void prefetch(Remote r,long first,long last){
        for(long i=first;i<=last;i++){
            if(r.policy.window()==0)return;
            final long index=i;ChunkKey key=new ChunkKey(r.uri,index);
            synchronized(CACHE){if(CACHE.containsKey(key))continue;} synchronized(DISK){if(DISK.containsKey(key))continue;}
            Runtime rt=Runtime.getRuntime();if(rt.maxMemory()-rt.totalMemory()+rt.freeMemory()<64L*1024*1024)return;
            if(INFLIGHT.containsKey(key)||!SCHEDULED.add(key))continue;
            try{PREFETCH.execute(()->{try{if(r.policy.window()>0)chunk(r,index);}catch(IOException ignored){}finally{SCHEDULED.remove(key);}});}catch(RejectedExecutionException ignored){SCHEDULED.remove(key);return;}
        }
    }
    private static byte[] chunk(Remote r,long index)throws IOException{
        ChunkKey key=new ChunkKey(r.uri,index);synchronized(CACHE){byte[] b=CACHE.get(key);if(b!=null)return b;}
        CompletableFuture<byte[]> future=new CompletableFuture<>();CompletableFuture<byte[]> existing=INFLIGHT.putIfAbsent(key,future);
        if(existing!=null){try{return existing.get();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException("Peer range interrupted");}catch(ExecutionException e){if(e.getCause() instanceof IOException io)throw io;throw new IOException(e.getCause());}}
        try{byte[] b; synchronized(CACHE){b=CACHE.get(key);}if(b==null)b=diskRead(key,(int)Math.min(CHUNK,r.size-index*CHUNK));if(b==null)b=fetchChunk(r,index,key);future.complete(b);return b;}
        catch(IOException|RuntimeException e){future.completeExceptionally(e);throw e;}finally{INFLIGHT.remove(key,future);}
    }
    private static byte[] fetchChunk(Remote r,long index,ChunkKey key)throws IOException{
        long first=index*CHUNK,last=Math.min(r.size-1,first+CHUNK-1);int expected=(int)(last-first+1);if(expected<=0)throw new EOFException();IOException failure=null;
        for(int attempt=0;attempt<3;attempt++){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Peer range interrupted");
            long started=System.nanoTime();
            HttpURLConnection c=connection(r.uri);boolean complete=false;try{
                c.setRequestProperty("Range","bytes="+first+"-"+last);c.setRequestProperty("If-Match",r.etag);
                if(c.getResponseCode()!=206||!Objects.equals(c.getHeaderField("Content-Range"),"bytes "+first+"-"+last+"/"+r.size)||c.getContentLengthLong()!=expected||!Objects.equals(c.getHeaderField("ETag"),r.etag))throw new IOException("Invalid or changed upstream range");
                byte[] b;try(InputStream in=c.getInputStream()){b=new byte[expected];int offset=0;while(offset<expected){int n=in.read(b,offset,expected-offset);if(n<0)throw new EOFException("Incomplete range");offset+=n;}}
                r.policy.success(b.length,System.nanoTime()-started);downloaded.add(b.length);diskWrite(key,b);report();synchronized(CACHE){Runtime rt=Runtime.getRuntime();long free=rt.maxMemory()-rt.totalMemory()+rt.freeMemory();int cap=free<128L*1024*1024?4:CACHE_CHUNKS;CACHE.put(key,b);while(CACHE.size()>cap)CACHE.remove(CACHE.keySet().iterator().next());}complete=true;return b;
            }catch(IOException ex){failure=ex;r.policy.failed();retries.increment();LOG.log(System.Logger.Level.WARNING,"Range retry "+(attempt+1)+"/3: "+ex.getClass().getSimpleName());}finally{if(!complete)c.disconnect();}
            if(attempt<2)try{Thread.sleep(150L*(attempt+1));}catch(InterruptedException ex){Thread.currentThread().interrupt();throw new InterruptedIOException("Peer range interrupted");}
        }
        LOG.log(System.Logger.Level.WARNING,"Peer range failed after retries at byte "+first+": "+failure.getClass().getSimpleName());throw failure;
    }
    public static synchronized void stop(){if(host!=null){host.stop(0);((ExecutorService)host.getExecutor()).shutdownNow();host=null;}if(proxy!=null){proxy.stop(0);((ExecutorService)proxy.getExecutor()).shutdownNow();proxy=null;}active=null;PREFETCH.getQueue().clear();SCHEDULED.clear();SHARES.clear();REMOTES.clear();PROXIES.clear();synchronized(CACHE){CACHE.clear();}diskClear();}
    static {Runtime.getRuntime().addShutdownHook(new Thread(PeerShare::stop,"WaterPeer-shutdown"));}
}
