package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Metadata of any media: an image, an animation, a song or a video.
 *
 * <p>Common fields get explicit accessors. Format-specific, uncommon, private, or non-standard
 * metadata is exposed through {@link #values()} under the {@code METAKEY} constants.
 * String accessors return {@code null} when the value does not exist or is blank; collection
 * accessors return an empty immutable collection so callers can iterate without null checks.
 * <p>Mutation is not synchronized. Fluent mutators return this instance and reject changes to {@link #EMPTY}
 * and to the {@link #frozen()} snapshots demuxers hand out. Custom values use only JDK types (text, numbers,
 * {@code byte[]}, arrays, lists and maps of those), so every host can read them.
 */
public final class MediaMetadata {
    // METADATA KEYS: VALUES ARE JDK TYPES ONLY, SO EVERY HOST CAN READ THEM
    /** ICC colour profile, decompressed, as {@code byte[]}; published by PNG, JPEG and WebP. */
    public static final String METAKEY_ICC_PROFILE = "icc_profile";
    /** EXIF payload as {@code byte[]} starting at its TIFF header; published by PNG, JPEG and WebP. */
    public static final String METAKEY_EXIF = "exif";
    /** XMP packet as {@code byte[]}; published by PNG, JPEG and WebP. */
    public static final String METAKEY_XMP = "xmp";
    /** EXIF orientation already applied to the delivered pixels, as {@code Integer}; published by JPEG and WebP. */
    public static final String METAKEY_ORIENTATION = "orientation";
    /** Loop count exactly as the container declares it, as {@code Integer}; {@link ImageData#repeat()} carries the normalized plays. */
    public static final String METAKEY_LOOP_COUNT = "loop_count";

    /** PNG tEXt entries as {@code Map<String, List<String>>}, keyword to values. */
    public static final String PNG_METAKEY_TEXT = "png.text";
    /** PNG zTXt entries as {@code Map<String, List<String>>}, keyword to values. */
    public static final String PNG_METAKEY_COMPRESSED_TEXT = "png.compressed_text";
    /** PNG iTXt entries as {@code Map<String, List<String>>}, keyword to values. */
    public static final String PNG_METAKEY_INTERNATIONAL_TEXT = "png.international_text";
    /** PNG gAMA as {@code Double}, the encoding gamma. */
    public static final String PNG_METAKEY_GAMMA = "png.gamma";
    /** PNG cHRM as {@code double[8]}: white point, red, green and blue x/y pairs. */
    public static final String PNG_METAKEY_CHROMATICITIES = "png.chromaticities";
    /** PNG sRGB rendering intent as {@code Integer}. */
    public static final String PNG_METAKEY_SRGB = "png.srgb";
    /** PNG sBIT as {@code int[]}, one entry per channel. */
    public static final String PNG_METAKEY_SIGNIFICANT_BITS = "png.significant_bits";
    /** PNG cICP as {@code int[4]}: colour primaries, transfer function, matrix coefficients, full-range flag. */
    public static final String PNG_METAKEY_CICP = "png.cicp";
    /** PNG mDCV as {@code double[10]}: red, green, blue and white x/y pairs, then maximum and minimum luminance. */
    public static final String PNG_METAKEY_MASTERING_DISPLAY_COLOR_VOLUME = "png.mastering_display_color_volume";
    /** PNG cLLI as {@code double[2]} in cd/m²: maximum content light level and maximum frame-average light level. */
    public static final String PNG_METAKEY_CONTENT_LIGHT_LEVEL = "png.content_light_level";
    /** PNG pHYs as {@code long[3]}: pixels per unit on x and y, then the unit specifier. */
    public static final String PNG_METAKEY_PHYSICAL_PIXEL_DIMENSIONS = "png.physical_pixel_dimensions";
    /** PNG hIST as {@code int[]}, one frequency per palette entry. */
    public static final String PNG_METAKEY_HISTOGRAM = "png.histogram";
    /** PNG sPLT entries as {@code Map<String, int[]>}, palette name to its entries flattened as R, G, B, A, frequency. */
    public static final String PNG_METAKEY_SUGGESTED_PALETTES = "png.suggested_palettes";
    /** PNG tIME as {@code LocalDateTime}. */
    public static final String PNG_METAKEY_LAST_MODIFIED_TIME = "png.last_modified_time";
    /** Unknown PNG ancillary chunks as {@code Map<String, List<byte[]>>}, chunk type to raw payloads. */
    public static final String PNG_METAKEY_ANCILLARY_CHUNK = "png.ancillary_chunk";

    /** GIF application extensions as {@code Map<String, List<byte[]>>}, identifier plus authentication code to payloads. */
    public static final String GIF_METAKEY_APPLICATION_EXTENSION = "gif.application_extension";

    /** Whether the picture is a full 360 sphere, as {@code Boolean}. */
    public static final String METAKEY_SPHERICAL = "spherical";
    /** How both eyes share the picture, as text: {@code top_bottom} or {@code left_right}. */
    public static final String METAKEY_STEREO = "stereo";

    /** Read-only metadata without values. */
    public static final MediaMetadata EMPTY = new MediaMetadata(true);

    private final boolean readOnly;
    private String title;
    private String description;
    private final List<String> authors = new ArrayList<>();
    private String copyright;
    private final List<String> comments = new ArrayList<>();
    private String creationTime;
    private String software;
    private String source;
    private String album;
    private String genre;
    private String language;
    private int rotation;
    private final Map<String, Object> values = new LinkedHashMap<>();

    /** Creates empty, mutable metadata. */
    public MediaMetadata() {
        this(false);
    }

    private MediaMetadata(final boolean readOnly) {
        this.readOnly = readOnly;
    }

    // A READ-ONLY COPY; LISTS, THE VALUE MAP AND EVERY NESTED MAP OR LIST ARE COPIED, SCALARS AND ARRAYS ARE SHARED
    private MediaMetadata(final MediaMetadata source) {
        this.readOnly = true;
        this.title = source.title;
        this.description = source.description;
        this.authors.addAll(source.authors);
        this.copyright = source.copyright;
        this.comments.addAll(source.comments);
        this.creationTime = source.creationTime;
        this.software = source.software;
        this.source = source.source;
        this.album = source.album;
        this.genre = source.genre;
        this.language = source.language;
        this.rotation = source.rotation;
        for (final Map.Entry<String, Object> entry: source.values.entrySet()) this.values.put(entry.getKey(), freeze(entry.getValue()));
    }

    // PUBLIC API
    /** Returns a read-only snapshot of this metadata; later changes to this instance never reach it. */
    public MediaMetadata frozen() {
        return this.readOnly ? this : this.empty() ? EMPTY : new MediaMetadata(this);
    }

    /** Returns whether all normalized fields, lists and the custom-value map are empty. */
    public boolean empty() {
        return this.title() == null
                && this.description() == null
                && this.authors.isEmpty()
                && this.copyright() == null
                && this.comments.isEmpty()
                && this.creationTime() == null
                && this.software() == null
                && this.source() == null
                && this.album == null
                && this.genre == null
                && this.language == null
                && this.rotation == 0
                && this.values.isEmpty();
    }

    /** Returns the trimmed title, or null when absent. */
    public String title() {
        return clean(this.title);
    }

    /** Stores a trimmed title; null or blank clears it. Returns this instance. */
    public MediaMetadata title(final String value) {
        this.checkMutable();
        this.title = clean(value);
        return this;
    }

    /** Returns the trimmed description, or null when absent. */
    public String description() {
        return clean(this.description);
    }

    /** Stores a trimmed description; null or blank clears it. Returns this instance. */
    public MediaMetadata description(final String value) {
        this.checkMutable();
        this.description = clean(value);
        return this;
    }

    /** Returns authors in insertion order; a nonempty result is an unmodifiable view of the stored list. */
    public List<String> authors() {
        return this.authors.isEmpty() ? List.of() : Collections.unmodifiableList(this.authors);
    }

    /** Appends a trimmed nonblank author without deduplication; ignores null or blank. Returns this instance. */
    public MediaMetadata author(final String value) {
        this.checkMutable();
        final String clean = clean(value);
        if (clean != null) this.authors.add(clean);
        return this;
    }

    /** Returns the trimmed copyright notice, or null when absent. */
    public String copyright() {
        return clean(this.copyright);
    }

    /** Stores a trimmed copyright notice; null or blank clears it. Returns this instance. */
    public MediaMetadata copyright(final String value) {
        this.checkMutable();
        this.copyright = clean(value);
        return this;
    }

    /** Returns comments in insertion order; a nonempty result is an unmodifiable view of the stored list. */
    public List<String> comments() {
        return this.comments.isEmpty() ? List.of() : Collections.unmodifiableList(this.comments);
    }

    /** Appends a trimmed nonblank comment without deduplication; ignores null or blank. Returns this instance. */
    public MediaMetadata comment(final String value) {
        this.checkMutable();
        final String clean = clean(value);
        if (clean != null) this.comments.add(clean);
        return this;
    }

    /** Returns the trimmed creation-time text as supplied by the decoder, without parsing its date format. */
    public String creationTime() {
        return clean(this.creationTime);
    }

    /** Stores trimmed creation-time text without date parsing; null or blank clears it. Returns this instance. */
    public MediaMetadata creationTime(final String value) {
        this.checkMutable();
        this.creationTime = clean(value);
        return this;
    }

    /** Returns the trimmed creating-software identifier, or null when absent. */
    public String software() {
        return clean(this.software);
    }

    /** Stores a trimmed creating-software identifier; null or blank clears it. Returns this instance. */
    public MediaMetadata software(final String value) {
        this.checkMutable();
        this.software = clean(value);
        return this;
    }

    /** Returns the trimmed source description, or null when absent. */
    public String source() {
        return clean(this.source);
    }

    /** Stores a trimmed source description; null or blank clears it. Returns this instance. */
    public MediaMetadata source(final String value) {
        this.checkMutable();
        this.source = clean(value);
        return this;
    }

    /** Returns the trimmed album, or null when absent. */
    public String album() { return this.album; }

    /** Stores a trimmed album; null or blank clears it. Returns this instance. */
    public MediaMetadata album(final String value) {
        this.checkMutable();
        this.album = clean(value);
        return this;
    }

    /** Returns the trimmed genre, or null when absent. */
    public String genre() { return this.genre; }

    /** Stores a trimmed genre; null or blank clears it. Returns this instance. */
    public MediaMetadata genre(final String value) {
        this.checkMutable();
        this.genre = clean(value);
        return this;
    }

    /** Returns the trimmed language tag, or null when absent. */
    public String language() { return this.language; }

    /** Stores a trimmed language tag; null or blank clears it. Returns this instance. */
    public MediaMetadata language(final String value) {
        this.checkMutable();
        this.language = clean(value);
        return this;
    }

    /** Returns the clockwise turn the picture needs to show upright: 0, 90, 180 or 270. */
    public int rotation() { return this.rotation; }

    /** Stores the clockwise turn the picture needs, rounded to a quarter. Returns this instance. */
    public MediaMetadata rotation(final int degrees) {
        this.checkMutable();
        this.rotation = Math.round(Math.floorMod(degrees, 360) / 90f) % 4 * 90;
        return this;
    }

    /** Returns an unmodifiable custom-value map; nonempty results are live views and values are not copied. */
    public Map<String, Object> values() {
        return this.values.isEmpty() ? Map.of() : Collections.unmodifiableMap(this.values);
    }

    /** Returns the stored custom value, or null for a null, blank or unknown key; lookup does not trim keys. */
    public Object value(final String key) {
        return key == null || key.isBlank() ? null : this.values.get(key);
    }

    /**
     * Stores a custom value by reference, replacing any previous value for the unchanged key. Null or blank keys, null or
     * blank text and empty byte arrays, lists or maps are ignored and leave an existing entry in place. Returns this instance.
     */
    public MediaMetadata put(final String key, final Object value) {
        this.checkMutable();
        if (key == null || key.isBlank() || value == null) return this;
        if (value instanceof final String text && clean(text) == null) return this;
        if (value instanceof final byte[] bytes && bytes.length == 0) return this;
        if (value instanceof final List<?> list && list.isEmpty()) return this;
        if (value instanceof final Map<?, ?> map && map.isEmpty()) return this;
        this.values.put(key, value);
        return this;
    }

    // HELPERS
    private void checkMutable() {
        if (this.readOnly) throw new UnsupportedOperationException(DataTool.errCode(WaterMedia.ERR_MEDIAMETADATA_READ_ONLY) + "Failed to modify the MediaMetadata, it is read-only");
    }

    // UTILITY
    // READERS PUBLISH LIVE VIEWS OVER THEIR OWN MAPS AND LISTS; A SNAPSHOT COPIES THEM SO NEITHER SIDE CAN CHANGE THE OTHER
    private static Object freeze(final Object value) {
        if (value instanceof final Map<?, ?> map) {
            final Map<Object, Object> copy = new LinkedHashMap<>();
            for (final Map.Entry<?, ?> entry: map.entrySet()) copy.put(entry.getKey(), freeze(entry.getValue()));
            return Collections.unmodifiableMap(copy);
        }
        if (!(value instanceof final List<?> list)) return value;
        final List<Object> copy = new ArrayList<>(list.size());
        for (final Object entry: list) copy.add(freeze(entry));
        return Collections.unmodifiableList(copy);
    }

    // TRIMS A FILE STRING AND DROPS CONTROL CHARACTERS (TABS AND LINE FEEDS STAY), LINE AND PARAGRAPH SEPARATORS AND EVERY
    // BIDI CONTROL, SO A CRAFTED TITLE CANNOT CARRY TERMINAL ESCAPES, FORGE LOG LINES OR REORDER THE TEXT AROUND IT
    private static String clean(final String value) {
        if (value == null) return null;
        StringBuilder kept = null;
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            final boolean drop = (c < 0x20 && c != '\t' && c != '\n') || (c >= 0x7F && c <= 0x9F)
                    || c == 0x061C || c == 0x200E || c == 0x200F || (c >= 0x2028 && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069);
            if (drop && kept == null) kept = new StringBuilder(value.length()).append(value, 0, i);
            else if (!drop && kept != null) kept.append(c);
        }
        final String clean = (kept != null ? kept.toString() : value).trim();
        return clean.isEmpty() ? null : clean;
    }
}
