package org.watermedia.api.player;
import java.nio.*;
import java.nio.file.*;
import org.watermedia.api.util.SampleType;
public final class PeerVolume {
    private static volatile int percent=100;
    private static final Path FILE=Path.of("config","waterpeer-volume.txt");
    static { initialize(); } private PeerVolume(){}
    public static void initialize(){try{if(Files.isRegularFile(FILE))percent=clamp(Integer.parseInt(Files.readString(FILE).trim()));}catch(Exception ignored){}}
    public static int get(){return percent;}
    public static int clamp(int v){return Math.max(0,Math.min(300,v));}
    public static synchronized void set(int v){v=clamp(v);if(v==percent)return;percent=v;try{Files.createDirectories(FILE.getParent());Files.writeString(FILE,Integer.toString(v));}catch(Exception ignored){}}
    public static ByteBuffer scale(ByteBuffer src,ByteBuffer target,SampleType type,int value){
        double gain=clamp(value)/100.0;
        ByteBuffer in=src.duplicate().order(ByteOrder.nativeOrder());
        target.clear();target.order(ByteOrder.nativeOrder());
        while(in.remaining()>=type.bytes())switch(type){
            case U8 -> target.put((byte)(Math.max(0,Math.min(255,Math.round(((in.get()&255)-128)*gain+128)))));
            case S16 -> target.putShort((short)Math.max(Short.MIN_VALUE,Math.min(Short.MAX_VALUE,Math.round(in.getShort()*gain))));
            case S32 -> target.putInt((int)Math.max(Integer.MIN_VALUE,Math.min(Integer.MAX_VALUE,Math.round(in.getInt()*gain))));
            case FLT -> target.putFloat((float)clip(in.getFloat()*gain));
            case DBL -> target.putDouble(clip(in.getDouble()*gain));
        }
        return target.flip();
    }
    private static double clip(double x){return Double.isFinite(x)?Math.max(-1,Math.min(1,x)):0;}
}
