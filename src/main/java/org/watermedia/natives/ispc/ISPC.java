package org.watermedia.natives.ispc;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Loader;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.annotation.Cast;
import org.bytedeco.javacpp.annotation.Const;
import org.bytedeco.javacpp.annotation.Platform;

import java.nio.ByteBuffer;

/** JavaCPP bindings of the ISPC Texture Compressor ({@code ispc_texcomp.h}): BC1 to BC7, ETC1 and ASTC block encoders. */
@Platform(include = "ispc_texcomp.h", link = "ispc_texcomp")
public final class ISPC {
    // LOADS THE GLUE jniISPC, WHICH THE JAVACPP BUILDER GENERATES FROM THIS CLASS (TYPES AND METHODS KEEP THE C NAMES)
    static { Loader.load(); }

    private ISPC() {}

    // INTERNAL API
    // BC7 PROFILES FOR RGB INPUT (THE ALPHA CHANNEL IS IGNORED)
    public static native void GetProfile_ultrafast(final bc7_enc_settings settings);
    public static native void GetProfile_veryfast(final bc7_enc_settings settings);
    public static native void GetProfile_fast(final bc7_enc_settings settings);
    public static native void GetProfile_basic(final bc7_enc_settings settings);
    public static native void GetProfile_slow(final bc7_enc_settings settings);

    // BC7 PROFILES FOR RGBA INPUT
    public static native void GetProfile_alpha_ultrafast(final bc7_enc_settings settings);
    public static native void GetProfile_alpha_veryfast(final bc7_enc_settings settings);
    public static native void GetProfile_alpha_fast(final bc7_enc_settings settings);
    public static native void GetProfile_alpha_basic(final bc7_enc_settings settings);
    public static native void GetProfile_alpha_slow(final bc7_enc_settings settings);

    // BC6H PROFILES (RGB HDR)
    public static native void GetProfile_bc6h_veryfast(final bc6h_enc_settings settings);
    public static native void GetProfile_bc6h_fast(final bc6h_enc_settings settings);
    public static native void GetProfile_bc6h_basic(final bc6h_enc_settings settings);
    public static native void GetProfile_bc6h_slow(final bc6h_enc_settings settings);
    public static native void GetProfile_bc6h_veryslow(final bc6h_enc_settings settings);

    // ETC1 AND ASTC PROFILES
    public static native void GetProfile_etc_slow(final etc_enc_settings settings);
    public static native void GetProfile_astc_fast(final astc_enc_settings settings, final int block_width, final int block_height);
    public static native void GetProfile_astc_alpha_fast(final astc_enc_settings settings, final int block_width, final int block_height);
    public static native void GetProfile_astc_alpha_slow(final astc_enc_settings settings, final int block_width, final int block_height);

    // FILLS DST_SLICE WITH THE PIXELS OF SRC_TEX FROM (X, Y), REPEATING ITS LAST COLUMN AND ROW PAST THE EDGE
    // BPP IS 32 OR 64
    public static native void ReplicateBorders(final rgba_surface dst_slice, @Const final rgba_surface src_tex, final int x, final int y, final int bpp);

    // ENCODERS: WIDTH AND HEIGHT ARE MULTIPLES OF THE BLOCK SIZE AND THE BLOCKS COME OUT IN RASTER ORDER
    // INPUT IS 32 BITS PER PIXEL (BC1 IGNORES ITS ALPHA, BC4 READS ITS R, BC5 ITS R AND G), BC6H TAKES 64 OF HALF FLOATS
    // DST NEEDS 8 BYTES PER BLOCK FOR BC1, BC4 AND ETC1, AND 16 FOR THE OTHERS
    public static native void CompressBlocksBC1(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC1(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC2(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC2(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC3(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC3(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC4(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC4(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC4_SNORM(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC4_SNORM(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC5(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC5(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC5_SNORM(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst);
    public static native void CompressBlocksBC5_SNORM(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst);
    public static native void CompressBlocksBC6H(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst, final bc6h_enc_settings settings);
    public static native void CompressBlocksBC6H(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst, final bc6h_enc_settings settings);
    public static native void CompressBlocksBC7(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst, final bc7_enc_settings settings);
    public static native void CompressBlocksBC7(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst, final bc7_enc_settings settings);
    public static native void CompressBlocksETC1(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst, final etc_enc_settings settings);
    public static native void CompressBlocksETC1(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst, final etc_enc_settings settings);
    public static native void CompressBlocksASTC(@Const final rgba_surface src, @Cast("uint8_t*") final BytePointer dst, final astc_enc_settings settings);
    public static native void CompressBlocksASTC(@Const final rgba_surface src, @Cast("uint8_t*") final ByteBuffer dst, final astc_enc_settings settings);

    // NESTED TYPES
    /** Pixels of a texture or of a slice of it: {@code height} rows of {@code stride} bytes starting at {@code ptr}. */
    public static class rgba_surface extends Pointer {
        static { Loader.load(); }
        public rgba_surface() { super((Pointer) null); this.allocate(); }
        public rgba_surface(final Pointer p) { super(p); }
        private native void allocate();

        // THE STRUCT KEEPS ONLY THE ADDRESS: THE CALLER HOLDS THE PIXEL MEMORY WHILE THE SURFACE IS IN USE
        public native @Cast("uint8_t*") BytePointer ptr(); public native rgba_surface ptr(final BytePointer setter);
        public native int width(); public native rgba_surface width(final int setter);
        public native int height(); public native rgba_surface height(final int setter);
        public native int stride(); public native rgba_surface stride(final int setter);
    }

    /** BC7 encoder settings, filled by the {@code GetProfile_*} and {@code GetProfile_alpha_*} methods. */
    public static class bc7_enc_settings extends Pointer {
        static { Loader.load(); }
        public bc7_enc_settings() { super((Pointer) null); this.allocate(); }
        public bc7_enc_settings(final Pointer p) { super(p); }
        private native void allocate();

        // MODE_SELECTION HAS 4 ENTRIES AND REFINEITERATIONS 8
        public native @Cast("bool") boolean mode_selection(final int i); public native bc7_enc_settings mode_selection(final int i, final boolean setter);
        public native int refineIterations(final int i); public native bc7_enc_settings refineIterations(final int i, final int setter);
        public native @Cast("bool") boolean skip_mode2(); public native bc7_enc_settings skip_mode2(final boolean setter);
        public native int fastSkipTreshold_mode1(); public native bc7_enc_settings fastSkipTreshold_mode1(final int setter);
        public native int fastSkipTreshold_mode3(); public native bc7_enc_settings fastSkipTreshold_mode3(final int setter);
        public native int fastSkipTreshold_mode7(); public native bc7_enc_settings fastSkipTreshold_mode7(final int setter);
        public native int mode45_channel0(); public native bc7_enc_settings mode45_channel0(final int setter);
        public native int refineIterations_channel(); public native bc7_enc_settings refineIterations_channel(final int setter);
        public native int channels(); public native bc7_enc_settings channels(final int setter);
    }

    /** BC6H encoder settings, filled by the {@code GetProfile_bc6h_*} methods. */
    public static class bc6h_enc_settings extends Pointer {
        static { Loader.load(); }
        public bc6h_enc_settings() { super((Pointer) null); this.allocate(); }
        public bc6h_enc_settings(final Pointer p) { super(p); }
        private native void allocate();

        public native @Cast("bool") boolean slow_mode(); public native bc6h_enc_settings slow_mode(final boolean setter);
        public native @Cast("bool") boolean fast_mode(); public native bc6h_enc_settings fast_mode(final boolean setter);
        public native int refineIterations_1p(); public native bc6h_enc_settings refineIterations_1p(final int setter);
        public native int refineIterations_2p(); public native bc6h_enc_settings refineIterations_2p(final int setter);
        public native int fastSkipTreshold(); public native bc6h_enc_settings fastSkipTreshold(final int setter);
        // THE PROFILES TURN IT OFF (BC6H_UFLOAT). THE SIGNED ENCODER (BC6H_SFLOAT) IS UNFINISHED AND WRITES WRONG BLOCKS
        public native @Cast("bool") boolean is_signed(); public native bc6h_enc_settings is_signed(final boolean setter);
    }

    /** ETC1 encoder settings, filled by {@link ISPC#GetProfile_etc_slow}. */
    public static class etc_enc_settings extends Pointer {
        static { Loader.load(); }
        public etc_enc_settings() { super((Pointer) null); this.allocate(); }
        public etc_enc_settings(final Pointer p) { super(p); }
        private native void allocate();

        public native int fastSkipTreshold(); public native etc_enc_settings fastSkipTreshold(final int setter);
    }

    /** ASTC encoder settings, filled by the {@code GetProfile_astc_*} methods (blocks of up to 8x8). */
    public static class astc_enc_settings extends Pointer {
        static { Loader.load(); }
        public astc_enc_settings() { super((Pointer) null); this.allocate(); }
        public astc_enc_settings(final Pointer p) { super(p); }
        private native void allocate();

        public native int block_width(); public native astc_enc_settings block_width(final int setter);
        public native int block_height(); public native astc_enc_settings block_height(final int setter);
        public native int channels(); public native astc_enc_settings channels(final int setter);
        public native int fastSkipTreshold(); public native astc_enc_settings fastSkipTreshold(final int setter);
        public native int refineIterations(); public native astc_enc_settings refineIterations(final int setter);
    }
}
