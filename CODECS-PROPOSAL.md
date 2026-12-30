# CodecsAPI: plan del rediseño v4 (2026-12-28)

Único plan del rework, sale en 3.0.5. Nada está implementado todavía. Describe cómo será. La v3 completa, con anexos,
mediciones, ideas sueltas y respuestas textuales del owner, está en el commit `2ac03f2b`. `(hoy X)` marca lo que cada
pieza reemplaza y `(owner)` una decisión de J-RAP.

## 0. Resumen

- **Una sola ruta.** Entrada: `Demuxer → Packet → Decoder → Frame/Samples`. Salida: la misma al revés. Un `Muldex` (hoy
  `Container`) abre las dos.
- **Tres nombres.** `packet`, `frame` y `samples`. Con argumento entra, sin argumento sale. En un `Demuxer` el argumento
  de `frame(...)` es dónde escribir.
- **Un codec es un nombre** (`String`), sin división por tipo. Codecs y formatos propios se registran por clase.
- **Todo el tiempo en ms.** Las pistas de un `Muxer` se declaran antes del primer dato.
- **Frames fuera de la RAM** con `VirtualFrame`.
- **DDS (BCn) es un búfer directo a la GPU**, sin demultiplexar ni decodificar.
- **Advertencias con código `WARN_*`**, que el host lee y muestra en su UI (§3.12).
- **Reloj del reproductor como API** (§5.4) y **reproducción inversa** (§5.5).
- Las clases experimentales de hoy se eliminan al final. Es una excepción a la regla de no quitar API pública en un
  `RELEASE`, porque su Javadoc avisa que pueden romperse (owner).

## 1. Árbol de clases

Solo `org.watermedia.api.codecs`, `api.player` y `api.util` son API pública. Los subpaquetes son internos.

```
api/codecs/
├─ CodecsAPI           fachada: sniff, probe, decode, encode, demuxer, muxer, transmuxer, register
├─ Muldex              formato: nombre y codecs que lleva                                     (hoy Container)
├─ Codec               nombres de los codecs y base de Decoder y Encoder           (hoy VideoCodec, AudioCodec)
├─ Decoder             Packet → IFrame o Samples, uno por pista
├─ Encoder             IFrame o Samples → Packet, uno por pista
├─ Demuxer             fuente → Packet, más frame() y samples()                               (hoy ImageReader)
├─ Muxer               Packet → destino, más frame() y samples()                                  (hoy Encoder)
├─ Transmuxer          cambia de formato: copia lo compatible, recodifica el resto           (hoy FFTranscoder)
├─ Resampler           layout, tamaño, tipo, tasa y canales               (hoy ReaderFilter, DownscaleFilter)
├─ Encoding            ajustes de codificación                                        (hoy Encoder.Video/Audio)
├─ Packet              una unidad comprimida de una pista                                (hoy BcReader.Block)
├─ IFrame, Frame, VirtualFrame    lo común de un frame, el de RAM y el de GPU
├─ Samples             un bloque de PCM
├─ ImageData           todos los frames de una fuente chica
├─ MediaInfo           formato, duración, pistas y metadata                                (hoy ImageData.Scan)
├─ MediaMetadata       metadata de cualquier medio                                         (hoy ImageMetadata)
├─ CodecException, UnsupportedFormatException
├─ common/             Canvas, Limits, Lookahead, Tiff, Xmp
├─ png/ gif/ webp/ jpeg/ netpbm/ svg/      Demuxer y Decoder de cada formato, y Muxer y Encoder de PNG y GIF
├─ dds/                DdsHeader, DdsMuxer y BcEncoder
└─ ffmpeg/             FFDemuxer, FFMuxer, FFDecoder, FFEncoder, FFTransmuxer, FFResampler, FFPacket, FFSource,
                       VkFrame y Placebo

api/player/            MasterClock, DefaultClock y SimpleClock. Internos: PacketQueue, FrameQueue, caché BCn y miniaturas
api/util/              Warning, FloatSupplier y Colorimetry                             (hoy interna en api/player)
```

## 2. Cómo funciona

```
fuente ─▶ Demuxer ─▶ Packet ─▶ Decoder ─▶ IFrame / Samples ─▶ Resampler ─▶ Encoder ─▶ Packet ─▶ Muxer ─▶ destino
                       │                                                                   ▲
                       └──────────── Transmuxer: copia las pistas compatibles ─────────────┘
```

| Entrada | Salida |
|---|---|
| `CodecsAPI.demuxer(src)` | `CodecsAPI.muxer(muldex, target)` |
| `demuxer.info()` con sus pistas | `muxer.video(...)`, `muxer.audio(...)`, `muxer.track(...)` |
| `demuxer.packet()` | `muxer.packet(Packet)` |
| `demuxer.frame()`, `demuxer.samples()` | `muxer.frame(IFrame)`, `muxer.samples(Samples)` |
| `decoder.packet(Packet)`, luego `frame()` o `samples()` | `encoder.frame(IFrame)` o `samples(Samples)`, luego `packet()` |
| `Muldex.WEBM.decoders()` | `Muldex.WEBM.encoders()` |
| `CodecsAPI.decode(src)` | `CodecsAPI.encode(muldex, target, image)` |

- **Capa alta:** `demuxer.frame()` y `muxer.frame(frame)` hacen todo en el hilo que llama.
- **Capa baja:** `packet()` y un `Decoder` o `Encoder` por pista, para quien maneja sus hilos, como los reproductores. Los
  dan `demuxer.decoder(track)` y `muxer.encoder(track)`.

Reglas:
1. La salida es la entrada al revés, con los mismos tres nombres.
2. Los codecs se nombran con las constantes de `Codec`.
3. Ningún `boolean` posicional. `null` como argumento solo en `register` (sentido que no existe) y al vaciar un codec.
4. Lo que se devuelve se describe solo y es del llamador. Reutilizar búferes es explícito.
5. `null` como retorno es "no hay más" o "dame más".
6. Cada error dice qué llamar, con su `wm_err`.
7. Los tipos públicos usan solo el JDK y `api/util`.
8. Quien recibe un stream o un `Packet` lo cierra, también si falla al abrir. Un búfer solo se suelta, y uno de entrada
   se lee durante la llamada, sin mover su posición.
9. Un objeto se usa desde un hilo a la vez. `close()` se puede llamar desde cualquiera: corta la lectura en curso, espera a
   que la llamada termine y libera. Cada `Decoder` y `Packet` es independiente de su `Demuxer` y se cierra aparte.
10. Los tiempos cuentan desde el inicio de la fuente. Uno desconocido es `NO_TIME`.

Prueba de aceptación: Haiku recibe solo `CodecsAPI.java` y escribe los casos de §4, que deben compilar y pasar.

## 3. Clases

### 3.1 CodecsAPI

| Verbo | Salida |
|---|---|
| `sniff(src)` | `MediaType` |
| `probe(src)` | `MediaInfo` |
| `decode(src[, format])` | `ImageData` de una imagen, con el tope de 512 MiB de hoy. `format` es `BGRA`, `RGBA` o `GRAY` |
| `encode(muldex, [encoding,] target, image)` | archivo desde un `IFrame` o `ImageData` |
| `demuxer([muldex,] src)` | `Demuxer`. Con `muldex` fuerza el formato |
| `muxer(muldex, [encoding,] target)` | `Muxer` sobre `Path` u `OutputStream` |
| `transmuxer(src, muldex, [encoding,] target)` | `Transmuxer` |
| `register(name, kind, decoder, encoder)` | registra un codec |
| `register(muldex, type, magic, demuxer, muxer)` | registra un formato. `sniff` devuelve su `type` |

- Fuente es `byte[]`, `ByteBuffer`, `InputStream` o `Path`. Siguen `ffmpegLoaded()`, `ffmpegError()` y `vulkanDecode()`.
- Con un DDS, `decode` devuelve su búfer y `demuxer` lo rechaza ("usa `decode(src)`"). Con un video, `decode` falla con "usa
  `demuxer(src)`".
- `sniff` recorre una tabla `{ tipo, offset, bytes }`. RIFF, ftyp, Ogg, MPEG-TS y SVG conservan su lógica.

### 3.2 Muldex

```java
/** A file format: the codecs it carries, opened by its demuxer and its muxer. */
public final class Muldex {
    // HOUSE-MADE
    public static final Muldex PNG = new Muldex("PNG", Codec.PNG), GIF = new Muldex("GIF", Codec.GIF),
            WEBP = new Muldex("WEBP", VP8L, VP8), JPEG = new Muldex("JPEG", Codec.JPEG),
            NETPBM = new Muldex("NETPBM", Codec.NETPBM), SVG = new Muldex("SVG", Codec.SVG),
            DDS = new Muldex("DDS", BC1, BC3, BC7);
    // FFMPEG
    public static final Muldex MP4 = new Muldex("MP4", H264, HEVC, AV1, VP9, AAC, OPUS, Codec.MP3, FLAC),
            MOV = new Muldex("MOV", H264, HEVC, PRORES, AAC, PCM),
            MKV = new Muldex("MKV", H264, HEVC, AV1, VP8, VP9, PRORES, AAC, OPUS, VORBIS, Codec.MP3, FLAC, PCM),
            WEBM = new Muldex("WEBM", AV1, VP9, VP8, OPUS, VORBIS),
            OGG = new Muldex("OGG", OPUS, VORBIS, FLAC), MP3 = new Muldex("MP3", Codec.MP3), M4A = new Muldex("M4A", AAC);

    public Muldex(final String name, final String... codecs) { ... } // DECLARED ORDER IS THE DEFAULT PREFERENCE
    public String name() { ... }
    /** Returns every codec the format carries, available here or not. */
    public List<String> codecs() { ... }
    /** Returns the codecs this install can decode from this format, in preference order. */
    public List<String> decoders() { ... }
    /** Returns the codecs this install can encode into this format, in preference order. */
    public List<String> encoders() { ... }
}
```

- `decoders()` y `encoders()` dan solo lo disponible en esta instalación (owner). La del sentido que el formato no tiene va
  vacía, como `WEBP.encoders()` o `DDS.decoders()` (§5.2). Dos `Muldex` son iguales por su nombre.
- Se multiplexa PNG, APNG, GIF y DDS con código propio. WEBP, JPEG, NETPBM y SVG solo se leen. El resto va por FFmpeg.
- Un formato de FFmpeg solo ofrece codecs que los nativos conocen. AV2 no está en la API, porque aún no lo conocen (owner). La
  app conserva su celda `AV2` bloqueada.
- `VORBIS` solo se lee, porque los nativos solo traen el encoder experimental de FFmpeg.
- APS espera su especificación (owner).
- Un formato que FFmpeg abre sin constante (FLV, AVI, MPEG-TS) aparece en `info().muldex()`. Se lee, pero no se escribe.
- Formatos de terceros: el `Demuxer` registrado recibe `(ByteBuffer)` y el `Muxer` `(OutputStream, Encoding)`. Con firma
  vacía solo se abre forzado. Un nombre repetido da `IllegalArgumentException` (owner).
- Los reproductores abren un formato registrado, sea imagen o video (owner). Leen la fuente completa, con tope, así que no
  sirve para streaming ni en vivo.

### 3.3 Codec, Decoder y Encoder

```java
/** Base of every codec implementation, and the names of the known codecs. */
public abstract class Codec implements Closeable {
    // PICTURES
    public static final String H264 = "H264", HEVC = "HEVC", AV1 = "AV1", VP8 = "VP8", VP9 = "VP9",
            PRORES = "PRORES", PNG = "PNG", GIF = "GIF", VP8L = "VP8L", JPEG = "JPEG", NETPBM = "NETPBM", SVG = "SVG",
            BC1 = "BC1", BC3 = "BC3", BC7 = "BC7";
    // SOUND
    public static final String OPUS = "OPUS", VORBIS = "VORBIS", AAC = "AAC", MP3 = "MP3", FLAC = "FLAC", PCM = "PCM";

    protected MediaInfo.Track track;
    protected Codec(final MediaInfo.Track track) { this.track = track; }
    /** Returns the track. The one of an encoder carries its config from the start. */
    public final MediaInfo.Track track() { return this.track; }
    /** Returns whether a codec is picture or sound, null for an unknown name. */
    public static MediaType kind(final String codec) { ... }
}

/** Turns the packets of one track into pictures or sound. */
public abstract class Decoder extends Codec {
    /** Feeds one packet, which the decoder closes once used, or null to drain what the codec holds at the end. */
    public abstract void packet(Packet packet) throws IOException;
    /** Returns the next picture, or null when it needs another packet. */
    public IFrame frame() throws IOException { ... }
    /** Returns the next block of sound, or null when it needs another packet. */
    public Samples samples() throws IOException { ... }
    /** Drops what the codec holds, after a seek. */
    public abstract void flush();
}

/** Turns pictures or sound into the packets of one track. */
public abstract class Encoder extends Codec {
    protected final Encoding encoding;
    /** Feeds one picture, or null to drain at the end. */
    public void frame(IFrame frame) throws IOException { ... }
    /** Feeds one block of sound, or null to drain at the end. */
    public void samples(Samples samples) throws IOException { ... }
    /** Returns the next packet, or null when it needs more input. */
    public abstract Packet packet() throws IOException;
}
```

- Los nombres no distinguen mayúsculas, y uno desconocido falla con la lista de los válidos.
- El método del tipo equivocado da `IllegalStateException` con el correcto.
- Un `Decoder` acepta varios paquetes antes de `frame()`. Así GIF, PNG y WebP conservan su decode adelantado de hasta 4
  frames en otros hilos (`Lookahead`). Cierra cada paquete cuando ya nadie lee sus datos, a más tardar en `flush()` o `close()`.
- Un paquete dañado cuesta sus frames y deja una advertencia. No detiene la lectura, como hoy.
- `register(name, kind, decoder, encoder)` recibe las dos clases juntas (owner), y `null` en el que falta, con mínimo uno
  (owner). Se valida el constructor público al registrar: `(MediaInfo.Track)` o `(MediaInfo.Track, Encoding)`.
- Se puede registrar antes de `WaterMedia.start`, como en `PlatformAPI`.
- Varias implementaciones de un nombre: un formato de casa usa las de casa y las registradas. Uno de FFmpeg usa FFmpeg
  primero y luego las registradas. FFmpeg nunca decodifica un archivo de imagen (owner), pero sí el video MJPEG o PNG y las
  carátulas JPEG o PNG de un medio, como hoy.
- Un codec sin constante lleva el nombre de FFmpeg en mayúsculas, por ejemplo `MPEG2VIDEO`.

### 3.4 Demuxer

```java
/** Reads a source: its tracks, its packets, and decoded pictures and sound on demand. */
public abstract class Demuxer implements Closeable {
    public abstract MediaInfo info();
    /** Picks the tracks packet() returns, before the first read. By default, the main video and audio. */
    public void select(MediaInfo.Track... tracks) { ... }
    /** Returns the next packet of the selected tracks, or null at the end. */
    public abstract Packet packet() throws IOException;
    /** Returns the next picture of the main video track, or null at the end. */
    public Frame frame() throws IOException { ... }
    /** Decodes the next picture into your buffer, without allocating. */
    public Frame frame(ByteBuffer into) throws IOException { ... }
    /** Decodes the next picture over a frame you no longer need, writing only what changed when it can. */
    public Frame frame(Frame old) throws IOException { ... }
    /** Returns the next block of sound of the main audio track, or null at the end. */
    public Samples samples() throws IOException { ... }
    /** Returns a new decoder for one track, to run on your own thread. */
    public Decoder decoder(MediaInfo.Track track) { ... }
    /** Sets the output of frame() and samples(), before the first call. The demuxer closes it. */
    public void resample(Resampler resampler) { ... }
    /** Moves to timeMs, false when the source cannot seek. */
    public abstract boolean seek(long timeMs) throws IOException;
    /** Returns what went wrong without stopping the read. */
    public List<Warning> warnings() { ... }
}
```

- `frame(Frame old)` reemplaza a `ImageReader.copyTo` y es público (owner). Si `old` es uno de los últimos 16 frames
  de ese `Demuxer`, incluidos los de `frame(ByteBuffer)`, escribe solo las zonas que cambiaron. Si no, o con un `Resampler`,
  escribe todo. El llamador no debe haber modificado sus píxeles ni usar `old` después. Los 16 se recuerdan con referencias
  débiles, para no retener su memoria.
- Los paquetes de la otra pista leídos mientras se busca un frame o un bloque de audio esperan comprimidos, con un tope. Al
  pasarlo, el video descarta desde lo más viejo hasta el siguiente keyframe, con advertencia.
- Mezclar `packet()` con `frame()` o `samples()` en el mismo `Demuxer` da `IllegalStateException`. Sin esa pista, `frame()` y
  `samples()` dan `null`.
- `null` es solo el final real. Una lectura cortada da `IOException`: el reproductor la trata como final, igual que hoy, y el
  `Transmuxer` como fallo, para no dejar un archivo incompleto que parezca bueno.
- Las pistas son las de `info()` durante toda la lectura, aunque FFmpeg reabra la fuente o aparezcan otras después.
- La pista principal es la mejor de cada tipo. Las demás se leen por la capa baja.
- Sin `resample(...)` sale el layout óptimo del decoder a tamaño de origen (owner).
- `seek(t)` cae en el keyframe anterior y `frame()` y `samples()` descartan lo anterior a `t`. La capa baja lo descarta por
  su cuenta.
- GIF, PNG y WebP se parten en `Demuxer` y `Decoder`, y solo su primer frame es keyframe. JPEG, SVG y Netpbm entregan el
  archivo como un paquete.

### 3.5 Muxer

```java
/** Writes a file: declared tracks first, then pictures, sound or packets. */
public abstract class Muxer implements Closeable {
    /** Declares the video track and returns it with the chosen codec, the first available of codecs. */
    public MediaInfo.Track video(int width, int height, float fps, String... codecs) { ... }
    /** Declares a video track of more than 8 bits or HDR. The short form is 8-bit BT.709. */
    public MediaInfo.Track video(int width, int height, float fps, int bits, Colorimetry color, String... codecs) { ... }
    /** Declares the audio track and returns it with the chosen codec. */
    public MediaInfo.Track audio(int sampleRate, int channels, String... codecs) { ... }
    /** Declares a track copied as is, fed through packet(). */
    public MediaInfo.Track track(MediaInfo.Track source) { ... }
    /** Returns the encoder of a declared track, to run on your own thread and feed packet(). */
    public Encoder encoder(MediaInfo.Track track) { ... }
    public void frame(IFrame frame) throws IOException { ... }
    public void samples(Samples samples) throws IOException { ... }
    /** Writes one packet and closes it. */
    public abstract void packet(Packet packet) throws IOException;
    /** Returns what the file could not honor. */
    public List<Warning> warnings() { ... }
    /** Drops the file and frees the natives, never throws. */
    public abstract void abort();
    /** Drains the encoders and finishes the file. */
    public final void close() throws IOException { ... }
    /** Writes what goes after the last packet. */
    protected abstract void finish() throws IOException;
}
```

- Declarar una pista tras el primer dato, o escribir sin declararla, da `IllegalStateException`. Mezclar `packet()` con
  `frame()` o `samples()` en una pista, también.
- El encoder abre al declarar, así que ahí sale cualquier rechazo. La cabecera se escribe con el primer dato, con el `config`
  de cada encoder.
- Gana el primer codec disponible de la lista (owner). Uno que el formato no lleva da `IllegalArgumentException`. Si ninguno
  está disponible, `UnsupportedFormatException` con `encoders()`. Sin nombres gana el primero disponible del `Muldex`.
- MP4, MOV, MKV y WEBM aceptan solo audio (owner). PNG, GIF y DDS exigen imagen.
- Una pista de cada tipo. `track(...)` cuenta como declarar la suya.
- El tamaño declarado es el de salida y el `Resampler` se aplica solo.
- **Lados impares** en un codec que los pide pares: se estira un píxel, como hoy, y `muxer.video(...)` deja la advertencia
  `WaterMedia.WARN_MUXER_ODD_SIZE` antes de grabar (owner).
- `Frame.of(...)` no trae tiempo y el frame N va en N / fps exacto. Con `timeMs` el ritmo es variable y debe crecer. Un `fps`
  de 23.976, 29.97 o 59.94 se escribe como su fracción de 1001.
- Un frame dura hasta el siguiente. El último, su `durationMs`, o 1 / fps si no la trae.
- El audio cuenta muestras desde el primer `timeMs`. Un hueco de más de dos frames del codec se llena con silencio.
- 10 bits y HDR se declaran con la forma larga de `video(...)` (owner). Un codec que no puede da 8 bits BT.709 con
  advertencia. Un frame distinto de lo declarado se convierte.
- `close()` sin ningún dato escrito da `IllegalStateException` y no deja archivo, como hoy. Para descartar se usa `abort()`.
- FFmpeg escribe `<archivo>.part` y renombra al cerrar. Con `OutputStream` usa un temporal.

### 3.6 Transmuxer

```java
try (Transmuxer transmuxer = CodecsAPI.transmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.video(H264); // VIDEO IN ANOTHER CODEC IS RE-ENCODED TO H264
    transmuxer.run();       // BLOCKS. progress() FROM ANY THREAD, abort() TO STOP
}
```

- Copia una pista si su codec está en la lista pedida, o si no hay lista y el destino lo lleva. Si no, la recodifica. MKV
  copia cualquier codec que FFmpeg acepte en él, aunque no esté en su `Muldex`, como hoy.
- Valida el destino al crearse y abre las fuentes en `run()`, para que `abort()` también corte la apertura. `run()` devuelve
  `false` tras `abort()`, y entonces no deja archivo.
- Un `Encoding` con `quality` o `bitrate` siempre recodifica el video.
- El de FFmpeg copia los paquetes con su base de tiempo nativa. También tiene `warnings()`.
- `encoder()` da el nombre del encoder abierto, por ejemplo `h264_nvenc`, y el tope de fps va en `Encoding` (owner). Abrir una `URI`
  con `HttpHeaders` y tomar el audio de otra `URI` quedan internos, para la app.
- Nunca copia una pista entre un formato de casa y uno de FFmpeg: la recodifica, porque sus paquetes no son iguales.

### 3.7 Resampler

```java
try (Resampler resampler = Resampler.frames(PixelFormat.RGBA, 640, 360)) { Frame small = resampler.frame(frame); }
try (Resampler resampler = Resampler.samples(SampleType.S16, 48_000, 2)) { Samples pcm = resampler.samples(samples); }
```

- `Resampler.frames(format)` cambia solo el layout. `resampler.frame(frame, ByteBuffer into)` escribe en un búfer del
  llamador, y con él los reproductores escalan sin reservar memoria por frame.
- `samples(null)` entrega lo que queda al final y `flush()` lo descarta tras un seek. El `Demuxer` y el `Muxer` lo hacen solos.
- Convierte de YUV a RGB según `color()`.
- De casa: `DataTool` y el promedio por área, para imágenes y para cuando FFmpeg no cargó. Solo frames `BGRA`, `RGBA` y `GRAY`.
- De FFmpeg: swscale (`SWS_AREA` en factores enteros, `SWS_BILINEAR` el resto) y swresample.

### 3.8 Encoding

| Ajuste | Qué hace |
|---|---|
| `quality(0..100)` o `bitrate(bps)` | se excluyen, gana el último |
| `audioBitrate(bps)` | bitrate del audio |
| `fps(max)` | tope de fps al recodificar |
| `effort(Effort)` | tiempo que el encoder dedica a cada frame |
| `hardware()` | prueba los encoders de GPU antes del software |
| `lossless()`, `alpha()` | `UnsupportedFormatException` si el encoder elegido no puede |
| `repeat(n)` | vueltas de una animación |
| `metadata(MediaMetadata)` | título, autor, 360 y estéreo |

- Es un record inmutable y cada ajuste devuelve otro. Parte de `Encoding.DEFAULT`, con calidad 50 y repetición sin fin, como hoy.
- `Encoding.Effort` usa los 10 nombres de x264, de `ULTRAFAST` a `PLACEBO`, y cada encoder los reparte en su escala. Por defecto
  `VERYFAST`, lo que se usa hoy al grabar.

### 3.9 Packet, frames y Samples

```java
/** One compressed unit of a track. Whoever takes it closes it. */
public class Packet implements Closeable {
    public Packet(MediaInfo.Track track, ByteBuffer data, long timeMs, long durationMs, boolean key) { ... }
    public MediaInfo.Track track() { ... }
    /** Returns the compressed bytes, read-only and valid until close(). */
    public ByteBuffer data() { ... }
    public long timeMs() { ... }
    /** Returns when it must be decoded, timeMs() unless the codec reorders its pictures. */
    public long decodeMs() { ... }
    public long durationMs() { ... }
    public boolean key() { ... }
    @Override public void close() { }
}

/** What every picture has, wherever it lives. */
public interface IFrame {
    int width(); int height(); PixelFormat format(); long timeMs(); long durationMs();
    /** Returns the bits each sample spans in the buffer: 8, 10, 12, 16, or 32 for float. */
    int bits();
    /** Returns how its values map to color: matrix, range and HDR transfer. */
    Colorimetry color();
    /** Returns this picture in RAM, copying it when it lives elsewhere. */
    Frame download() throws IOException;
}

/** A picture in RAM, tightly packed in its format. */
public record Frame(ByteBuffer pixels, int width, int height, PixelFormat format, int bits, Colorimetry color,
                    long timeMs, long durationMs) implements IFrame {
    public static final long NO_TIME = Long.MIN_VALUE; // -1 IS A REAL TIME: SOUND CAN START BEFORE ZERO
    /** Creates an 8-bit sRGB picture without time: the muxer stamps it. */
    public static Frame of(ByteBuffer pixels, int width, int height, PixelFormat format) { ... }
}

/** A picture that lives outside RAM, such as a GPU image. Closing it gives it back to its pool. */
public interface VirtualFrame extends IFrame, Closeable {}

/** One block of interleaved PCM. */
public record Samples(ByteBuffer pcm, SampleType type, int channels, int sampleRate, long timeMs) {
    /** Creates a block without time, which follows the previous one. */
    public static Samples of(ByteBuffer pcm, SampleType type, int channels, int sampleRate) { ... }
}

/** Every picture of a small source. */
public record ImageData(List<Frame> frames, int width, int height, PixelFormat format, long durationMs, int repeat) {}
```

- `Packet` es una clase para que `FFPacket` guarde su `AVPacket` sin copiarlo, con sus datos laterales y su tiempo exacto. Un
  record no se puede extender.
- El alfa de una WebP con pérdida viaja en una subclase interna de `webp/`.
- Un paquete que no es de FFmpeg se copia una vez al entrar a un codec de FFmpeg, que exige relleno al final.
- `decoder.packet(p)` y `muxer.packet(p)` lo cierran, también si fallan (owner). Quien descarta un paquete lo cierra.
- `bits()` y `color()` son públicos, para que un video de 10 bits o HDR en YUV se convierta bien (owner). P010 da 16, porque
  sus muestras llegan desplazadas. La precisión real va en `Track.bits`.
- El orden de canales es el de FFmpeg, salvo 4 canales, que siempre son cuadrafónicos (FL FR BL BR), como hoy.
- Un segundo constructor de `Packet` recibe `decodeMs`.
- Un layout de FFmpeg sin `PixelFormat` sale en `BGRA`, o en `RGBA` de 16 bits si la fuente es profunda.
- `Colorimetry.SRGB` es el color de las imágenes, de `Frame.of` y de DDS, con la matriz nueva `RGB`. Su cálculo para los shaders
  (`constants(...)`), los pesos y los códigos del shader se quedan internos, en `GFXEngine`.
- `FFMediaPlayer` recibe un `VirtualFrame` interno sobre el `AVFrame`, con sus planos y sin copia. Solo se empaqueta en
  `download()` y en `demuxer.frame()`.
- `VkFrame` da a `VKEngine` las imágenes, el recorte, el layout y el semáforo que hoy lee de `AVVkFrame`, y recibe de vuelta
  semáforo, layout, acceso y familia. El engine toma su propia referencia y la suelta cuando la GPU termina.
- `FrameQueue` es dueña de sus frames: cierra cada `VirtualFrame` al consumirlo, saltarlo, vaciarse o liberarse.
- `demuxer.decoder(track)` y `demuxer.frame()` siempre dan `Frame` en RAM. Solo la apertura interna de PlayerAPI da `VirtualFrame`.

### 3.10 MediaInfo y MediaMetadata

```java
/** What a source holds. */
public record MediaInfo(Muldex muldex, long durationMs, List<Track> tracks, MediaMetadata metadata) {
    /** Returns the main video track, or null. */
    public Track video() { ... }
    /** Returns the main audio track, or null. */
    public Track audio() { ... }

    /** One track: picture fields stay zero for sound and sound fields stay zero for pictures. */
    public record Track(int index, String codec, MediaType kind, int width, int height, PixelFormat format, int bits,
                        Colorimetry color, boolean alpha, boolean cover, float fps, int frameCount, int repeat, int sampleRate,
                        int channels, long bitrate, String language, ByteBuffer config) {}
}
```

- `video()` da la pista de imagen principal, sea video o imagen, pero nunca una carátula. Las carátulas están en `tracks()`.
- `Track.config` son los bytes de arranque del codec y `Track.cover` marca una carátula. `Track.alpha` dice si la pista puede
  llevar transparencia, porque saber si la usa exige decodificarla.
- `Track.video(...)` y `Track.audio(...)` crean una con lo mínimo, para formatos registrados. Un componente nuevo en estos
  records conserva el constructor anterior.
- `Track.bitrate` es 0 si la fuente no lo declara. Solo el `probe` interno por `URI`, el de la app, lo mide leyendo.
- `MediaMetadata` suma álbum, género, idioma y rotación, y recibe las `METAKEY_*`. Es mutable, así que `MediaInfo` y
  `Encoding` guardan su copia `frozen()`.

### 3.11 Fuentes, propiedad y errores

| Fuente | Formato de casa | Formato de FFmpeg |
|---|---|---|
| `byte[]`, `ByteBuffer` | compartido, sin copia | AVIO propio con seek |
| `InputStream` | se lee completo, con tope | AVIO propio sin seek |
| `Path` | se lee completo, con tope | protocolo `file`, sin tope |
| `URI` + `HttpHeaders` (interno, PlayerAPI) | no | protocolos de FFmpeg |

- `Path` no se mapea: en Windows el archivo quedaría bloqueado después de `close()`.
- ⚠ JavaCPP enlaza 10 instancias por clase de callback. El AVIO usa un callback estático de lectura y uno de seek.
- Un formato que necesita seek sobre un `InputStream` falla con "usa `ByteBuffer` o `Path`".
- Cerrar un objeto cierra su stream, como decidió el owner, y abrirlo con fallo también. `probe`, `decode` y `encode` lo
  cierran al terminar.
- `sniff(InputStream)` no lo cierra: lee la firma y lo devuelve a su posición (owner). Exige `markSupported()`, y si no,
  `IllegalArgumentException` con "envuélvelo en `BufferedInputStream`".

| Error | Cuándo |
|---|---|
| `CodecException` | datos rotos o sobre presupuesto |
| `UnsupportedFormatException` | válido pero no disponible |
| `IOException` | FFmpeg o disco, con la operación y la razón nativa |
| `IllegalArgumentException`, `IllegalStateException` | mal uso |

### 3.12 Advertencias

```java
/** Something that did not stop the work but the user may want to know. code is a WaterMedia.WARN_* constant. */
public record Warning(int code, String message) {}

for (final Warning warning: muxer.warnings()) switch (warning.code()) {
    case WaterMedia.WARN_MUXER_ODD_SIZE -> ui.show("Usa un tamaño par para no deformar el video");
    default -> ui.show(warning.message());
}
```

- La tienen `Demuxer`, `Muxer`, `Transmuxer` y `MediaPlayer`. Devuelve una vista `unmodifiableList` de la lista viva (owner):
  WaterMedia agrega y quita códigos según cambian los ajustes. Se puede recorrer desde cualquier hilo.
- Cada código está una sola vez en la lista mientras aplique, y la misma línea va al log con `(wm_warn:NNNN)`.
- Las `WARN_*` van aparte de las `ERR_*`, que siguen siendo solo fallos (owner). Llevan su propia prueba de inventario, y
  `LogUploader` las lista en su propia sección.
- En `MediaPlayer` la lista se vacía al iniciar otra reproducción.
- Entran solo las que el usuario nota o puede corregir. Hoy ningún `LOGGER.warn` lleva código, así que cada una que entre
  recibe el suyo. El resto sigue solo en el log.

## 4. Casos de uso

```java
// 1. IMAGE IN, PIXELS OUT
Frame first = CodecsAPI.decode(bytes).frames().get(0);

// 2. FRAMES OF A VIDEO, ONE BY ONE
try (Demuxer demuxer = CodecsAPI.demuxer(Path.of("clip.mp4"))) {
    demuxer.seek(30_000);
    for (Frame frame; (frame = demuxer.frame()) != null;) draw(frame);
}

// 3. SOUND OF ANYTHING AS 16-BIT PCM
try (Demuxer demuxer = CodecsAPI.demuxer(stream)) {      // CLOSING IT CLOSES THE STREAM
    demuxer.resample(Resampler.samples(SampleType.S16, 48_000, 2));
    for (Samples samples; (samples = demuxer.samples()) != null;) play(samples);
}

// 4. WHAT IS INSIDE
String codec = CodecsAPI.probe(bytes).video().codec();      // "H264", OR A REGISTERED NAME

// 5. SAVE AN IMAGE
CodecsAPI.encode(Muldex.PNG, Path.of("logo.png"), first);

// 6. RECORD
try (Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, Path.of("clip.webm"))) {
    muxer.video(1280, 720, 60, AV1, VP9, VP8);                // FIRST AVAILABLE WINS
    muxer.audio(48_000, 2, OPUS, VORBIS);
    muxer.frame(Frame.of(pixels, 1280, 720, PixelFormat.BGRA)); // FRAME N AT N / 60
    muxer.samples(samples);
}

// 7. CHANGE THE FORMAT, RE-ENCODE ONLY WHAT MP4 CANNOT CARRY
try (Transmuxer transmuxer = CodecsAPI.transmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.run();
}

// 8. DEMUX AND DECODE ON YOUR OWN THREADS
Demuxer demuxer = CodecsAPI.demuxer(source);
Decoder video = demuxer.decoder(demuxer.info().video());
demuxer.select(video.track());
// DEMUX THREAD: for (Packet p; (p = demuxer.packet()) != null;) queue.put(p); queue.put(END);
// VIDEO THREAD: Packet p = queue.take(); video.packet(p == END ? null : p); // null DRAINS THE LAST PICTURES
//               for (IFrame f; (f = video.frame()) != null;) present(f);
// AT THE END: CLOSE THE PACKETS LEFT IN THE QUEUE, video AND demuxer

// 9. A CODEC AND A FORMAT OF YOUR OWN
CodecsAPI.register("QOI", MediaType.IMAGE, QoiDecoder.class, QoiEncoder.class);
CodecsAPI.register(CLIP, MediaType.VIDEO, "CLP1".getBytes(StandardCharsets.US_ASCII), ClipDemuxer.class, ClipMuxer.class);

// 10. A PLAYER ON THE TIME OF THE HOST
player.clock(new SimpleClock(timeline::timeMs, timeline::speed));
```

## 5. PlayerAPI

### 5.1 Reproductores

`FFDecoder` se disuelve y los reproductores manejan `Demuxer` y decoders en sus hilos, con paridad al 100 % (owner).

| `FFDecoder` hoy | Será |
|---|---|
| `URI`, `HttpHeaders`, `inputOptions`, `Host.cached(uri)` | `demuxer(URI, HttpHeaders)` interno |
| Audio aparte por `URI` | un segundo `Demuxer`, el reproductor sincroniza |
| Pistas por idioma | `MediaInfo.tracks()` con `language` |
| Hardware bajado a RAM | `Decoder` de FFmpeg, igual |
| Vulkan en el device del engine, libplacebo | `Decoder` con destino de GPU, que da `VkFrame` |
| Seek con generaciones, `hold`, `abort` | `Demuxer.seek` y `Decoder.flush`. Las generaciones quedan en el reproductor |
| Búfer por duración, pistas dispersas, `demuxDied` | `PacketQueue` y `FrameQueue`, en `api/player` |
| HLS, relectura tras pausa larga, reconexión de segmentos | `FFDemuxer`, con las mismas opciones |
| Negociación de audio (`Host.audio`, `Pcm`) | `Resampler` al `Pcm` del motor |
| Carátula | pista de imagen en `MediaInfo` |
| `Host.duration`, `opened`, `failed` | `info()` y las excepciones de `demuxer` |

`TxMediaPlayer` usa un `Demuxer` de casa con `frame(Frame old)`, y de un DDS sube el búfer directo.

### 5.2 BCn

- `decode(src)` de un DDS da `Frame` en BC1, BC3 o BC7 que son trozos del búfer de origen. Un búfer del heap se copia una
  vez, porque la GPU pide memoria directa. No exige ISPC (owner).
- Un engine que soporta el formato lo sube tal cual. AWT y JavaFX lo rechazan, porque no hay decoder por software.
- **Codificar exige los nativos ISPC**, que solo da WaterMedia: Binaries y no es configurable (owner). Sin ellos
  `Muldex.DDS.encoders()` sale vacía y no hay caché. No dependen de FFmpeg.
- `BcEncoder` completa los lados a múltiplos de 4 repitiendo el borde. `DdsMuxer` escribe cabecera, bloques y el pie `WMTC`
  con los delays.
- **Caché:** la primera vez se decodifica, se muestra y se guarda un DDS en segundo plano. Después se lee a memoria directa y va a la
  GPU. La clave lleva fuente, tamaño de salida y codec (owner). Solo se guarda el tamaño de `lod` máximo. Con uno menor se
  decodifica y escala como hoy.
- Solo se codifica lo que cabe en 128 MiB (owner) y en `player.cacheBudget`, comprobado antes. 300 frames de 1080p en BC7 son 627 MB
  y no se guardan. `texturesBudget` cuenta los bytes reales del formato.
- No se guarda nada si la fuente trae `no-store` o la caché está apagada. Vale también para las miniaturas.
- Un DDS de varias capas sin pie `WMTC` no trae tiempos y se muestra fijo en la primera.
- `VKContext` suma `textureCompressionBC()`, `false` por defecto, porque solo el host sabe si activó BCn en su device.
- PlayerAPI guarda en BC7. Si la GPU no lo soporta, usa BC1 sin transparencia y BC3 con ella (owner). BC7 y BC3 ocupan 4 veces
  menos que BGRA, y BC1 8.
- `player.watertx.cacheCodec` en `watermedia.toml` cambia el codec por defecto: `BC7`, `BC3` o `BC1` (owner). Con `BC1`, una imagen
  con transparencia usa BC3. Es un enum propio, y la transparencia se comprueba en los píxeles al codificar.
- ⚠ BC7 con transparencia es lento: unos 104 s de un hilo para 300 frames a 1080p. Se codifica en segundo plano y con baja
  prioridad, y mientras tanto se muestra el original.

### 5.3 Miniaturas

Son una dirección virtual, sin tipos ni métodos nuevos (owner). `MRL.Source.thumbnail()` la da cuando la plataforma no trae
miniatura, y el dependiente la abre como cualquier enlace.

```java
MRL thumb = PlayerAPI.mrl(source.thumbnail());          // water://virtual/<mrlhash>-<index>-thumbnail
MediaPlayer player = PlayerAPI.player(thumb, gfx, sfx); // A STILL IMAGE, LIKE THE ONES OF YOUTUBE
```

- La imagen se genera al pedirla, no al cargar el MRL. Sale como fuente `IMAGE` desde la caché en disco.
- `mrlhash` es el SHA-256 de la dirección del MRL, e `index` la posición de la fuente. No se usa un hash de la fuente, porque
  sus enlaces firmados cambian en cada recarga y en cada cliente.
- La llevan las fuentes `VIDEO` y `AUDIO`. Una `IMAGE` ya se muestra sola. Una `UNKNOWN`, como un canal IPTV sin logo, no la
  lleva, porque abrir cada canal gasta conexiones del proveedor.
- Video: keyframe más cercano al 10 %, o el primero si es en vivo. Audio: su carátula.
- Se guarda en PNG, de hasta 640x360, con un `Demuxer`, un `Decoder` de un hilo y el `Resampler`.
- Vence con el MRL de origen. Si ese no vence, a los 7 días de la caché, o a los 10 minutos si es en vivo.
- El MRL `virtual` se carga y recarga en su propio grupo de 2 hilos, con tope de tiempo. Nunca ocupa `MRL-Loader`, que tiene 4
  como mucho. Un origen vencido se recarga con `subscribe`, sin esperar bloqueado.
- `virtual` no se juzga como sitio: se aplican las listas al enlace de origen, que se guarda junto a la imagen. Uno bloqueado o
  desconocido no da miniatura.
- Si el MRL de origen no está cargado en este proceso y la imagen no está en caché, queda en `ERROR`, y se reintenta cuando el
  origen carga. Si el medio no tiene imagen también queda en `ERROR`, con una línea `DEBUG` y sin código. La dirección no se
  debe guardar: se pide a la fuente cada vez.
- La imagen se lee por su clave de `NetworkCache`, que renueva su uso. Si el archivo ya no está, se genera otra vez.
- `reload()` del origen borra sus miniaturas. En un archivo local la clave suma su tamaño y su fecha.
- Sin FFmpeg, `thumbnail()` sigue dando `null`.
- Cambia el comportamiento de `thumbnail()`: hoy da `null` en esos casos. Va en el changelog, en `WATER.md` y en los docs.
- `MRLSelectorScreen` prueba primero una miniatura de la plataforma o una fuente `IMAGE`, y después una sola `virtual`. Hoy
  las recorre todas, y un álbum sin carátulas abriría cada canción.

### 5.4 Reloj

`MasterClock` se abstrae y pasa a ser API (owner).

```java
/** Where a player reads its time from. The player calls it from any thread, the render one included. */
public abstract class MasterClock {
    /** Returns the media time in milliseconds. */
    public abstract long timeMs();
    /** Returns how fast that time runs: 1 is normal, 0 is held and a negative one runs backwards. */
    public abstract float speed();
    /** Asks to move to timeMs, false when this clock refuses. */
    public boolean seek(final long timeMs) { return false; }
    /** Asks to hold or resume, false when this clock refuses. */
    public boolean pause(final boolean paused) { return false; }
    /** Asks for another speed, false when this clock refuses. */
    public boolean speed(final float speed) { return false; }
}

public final class DefaultClock extends MasterClock { ... }  // THE SYSTEM CLOCK, CORRECTED BY THE SOUND, AS TODAY
public final class SimpleClock extends MasterClock {         // THE HOST OWNS THE TIME
    public SimpleClock(final LongSupplier timeMs, final FloatSupplier speed) { ... }
}
```

- `player.clock(MasterClock)` lo asigna y `player.clock()` lo lee. Por defecto cada reproductor crea su `DefaultClock`, y
  `clock(null)` vuelve a él. Un `DefaultClock` que ya usa otro reproductor se rechaza. `ServerMediaPlayer` no acepta relojes.
- El JDK no trae `FloatSupplier`, así que se agrega como interfaz funcional en `api/util`.
- **Con cualquier reloj que no sea `DefaultClock` manda el host.** El reproductor lo sigue: velocidad 0 es pausa, y una
  diferencia mayor que `tolerance()` es un seek, con la misma corrección de `sync` (espera entre seeks, latencia y
  `catchUp`). Sin ella, una fuente lenta buscaría sin parar.
- El audio se ajusta al reloj en vez de corregirlo: a más de 80 ms descarta o retrasa bloques. Si el motor no alcanza la
  velocidad, calla.
- `seek`, `pause` y `speed` del reproductor hacen dos comprobaciones (owner): si el medio lo soporta (`canSeek()`,
  `canSpeed()`) y si el reloj lo acepta. Además conservan su contrato público de hoy: `true` significa que la llamada cambió
  algo. `pause()` en uno ya pausado o terminado da `false`, y `seek` en uno terminado lo reabre en pausa y da `true`.
- Con `repeat`, el tiempo del host da la vuelta con `floorMod`. Fuera del medio queda el último frame, y el reproductor sigue
  cuando el reloj vuelve. Los seeks internos (repetición, calidad, relectura) nunca le piden nada al reloj.
- En vivo o sin `canSeek()`, el reloj del host solo decide la pausa.
- Si el reloj lanza una excepción o da `NaN`, se conserva el último valor y se registra una vez.
- `SimpleClock` rechaza las órdenes, porque solo lee. Un reloj propio las acepta sobrescribiendo esos métodos.
- `DefaultClock` limita la velocidad de -4 a 4. Un reloj propio no tiene límite (owner), para arrastrar la línea de tiempo o
  avanzar por saltos.
- Fuera de -4x a 4x el audio calla y no se decodifica. Vuelve en su posición al bajar (owner).
- Cuando el decoder no alcanza esa velocidad, se muestran solo los keyframes más cercanos a la hora del reloj.
- No se combina con `sync(...)`: `clock(...)` devuelve `false` mientras el reproductor sigue una sesión.
- Estado, seeks, épocas y esperas de hilos salen de `MasterClock` a una clase interna. Un reloj propio no puede romperlos.
- Un render offline exacto no necesita reproductor: `demuxer.seek(t)` y un `frame()` por frame de salida.

### 5.5 Reproducción inversa

Hoy no existe: `speed(float)` acepta de 0 a 4, sin el 0. Se construye y se cubre con pruebas (owner).

- `speed(float)` acepta de -4 a 4 con `DefaultClock`, y `PlayerState` cualquier valor finito, sin el 0.
- Una velocidad negativa exige `canSeek()`, así que no aplica en vivo. Antes de abrir se acepta y se comprueba al abrir: si la
  fuente no puede, vuelve a 1x con advertencia. Lo mismo si la sesión pasa a ser en vivo.
- `start()` hacia atrás parte del final. Al llegar al inicio, el reproductor termina (`ENDED`), o salta al final con `repeat`.
  Sin duración conocida no hay final al que saltar: termina, y `start()` hacia atrás se rechaza.
- Un seguidor aplica cualquier velocidad de su sesión, en silencio fuera de -4x a 4x o si su motor no puede.
- Un codec solo decodifica hacia adelante. Se decodifica el tramo desde su keyframe, se guarda y se muestra al revés
  mientras otro hilo prepara el anterior.
- Los frames guardados tienen un tope de memoria. Un tramo que no cabe se decodifica por partes, empezando por el final. Un
  tramo de 5 s en 1080p a 60 fps ocuparía unos 900 MB en NV12.
- Si el equipo no alcanza, se descartan frames y el reloj sigue, como hoy hacia adelante.
- `TxMediaPlayer` recorre sus texturas al revés cuando están todas en la GPU. En streaming usa los mismos tramos.
- El audio suena al revés (owner): se decodifica el tramo, se invierten sus muestras sin mezclar los canales, y el motor lo
  reproduce a la velocidad absoluta.
- ⚠ En una sesión sincronizada, un cliente anterior a 3.0.5 rechaza un `PlayerState` con velocidad negativa o mayor que 4.

## 6. Migración

| Hoy | Destino |
|---|---|
| `Container`, `VideoCodec`, `AudioCodec` | `Muldex` y constantes de `Codec` |
| `CodecsAPI.reader(...)`, `ImageReader` | `demuxer(...)`, `Demuxer` y `Decoder` |
| `ImageReader.next()`, `copyTo`, `reset()` | `frame()`, `frame(Frame old)`, `seek(0)` |
| `ImageData.Scan`, `FFTranscoder.Info`, `FFDecoder.AudioStream` | `MediaInfo` |
| `ImageMetadata`, `METAKEY_*` | `MediaMetadata` |
| `ReaderFilter`, `DownscaleFilter` | `Resampler` |
| `BcReader`, `common/dds` | `decode(...)` y `dds/` |
| `CodecsAPI.encoder(...)`, `Encoder.Video/Audio`, `FFEncoder` | `muxer(...)`, `Encoding`, `FFMuxer` y `FFEncoder` por pista |
| `PngEncoder`, `GifEncoder`, `AnimationEncoder` | `png/` y `gif/` |
| `FFTranscoder` | `Transmuxer` |
| `FFDecoder` | `FFDemuxer`, `ffmpeg/FFDecoder` y los hilos en `FFMediaPlayer` |
| `FrameQueue`, `PacketQueue` | `api/player` |
| `Colorimetry` | `api/util`, pública |
| `MasterClock` | `MasterClock` abstracta, `DefaultClock` y la clase interna de estado |
| `WaterMedia.ERR_*` sin uso | se quedan `@Deprecated`, por ser API estable, en una lista de retiradas que acepta `ErrorCodeInventoryTest`. Su número no se reutiliza, y las clases nuevas estrenan códigos |

Se adaptan `FFMediaPlayer`, `TxMediaPlayer`, `VKEngine`, `MRL`, `ServerMediaPlayer`, la app (`MediaDownloader`,
`DownloadDialog`, `MRLSelectorScreen`), los docs en 6 idiomas, la wiki, `README.md`, `TODO.md`, `gradle.properties` (un comentario)
y `ApiGuideExample`. Los records de chunks PNG y bloques GIF se conservan.

En las pruebas se adaptan las de `api/codecs` y `api/player`, `MediaDownloaderTest` y las clases de apoyo de `test/support`.
⚠ `WithoutBinariesProbe` llama a `reader` por reflexión y `BootstrapProbe` espera un código de `FFDecoder`: compilan aunque
estén rotos, así que se migran a mano.

## 7. Fases

1. Los `Encoder` e `ImageData` de hoy pasan a `LegacyEncoder` y `LegacyImageData`, porque chocan con los nuevos. Después, las
   clases base, `Muldex`, `Packet`, frames, `Samples`, `MediaInfo`, `MediaMetadata`, `Encoding`, `Warning`, registro y fuentes.
2. `Resampler`, demuxers y decoders de casa, lectura de DDS, `FFDemuxer`, `FFDecoder`, `probe`, y `decode` y `sniff` nuevos.
3. Muxers, encoders y `Transmuxer`.
4. Reloj en los tres modos de `TxMediaPlayer` y en `FFMediaPlayer`, y los reproductores y la app sobre las piezas nuevas.
5. Reproducción inversa.
6. `BcEncoder`, `DdsMuxer`, BCn en los engines, su caché y las miniaturas.
7. Borrar lo viejo, docs, wiki, CODE-MAP, changelog, y `CodecsAPI` sale de la lista experimental.

Lo viejo convive con lo nuevo hasta la fase 7, salvo `decode` y `sniff`, que cambian en la 2. Cada fase compila, pasa la suite y va en commits separados.

Comprobación:
- Antes de borrar se comparan ambas rutas: mismos píxeles y audio, sin perder velocidad ni memoria.
- Reloj e inversa llevan pruebas de implementación y de regresión con video, solo audio y animaciones.
- CI de las seis plataformas en verde antes del bump.

## 8. Lo que la implementación debe cubrir

Detalles que salieron al cotejar el plan con el código, por fase.

**Fase 1, fuentes**
- El `AVIOContext` usa los dos callbacks estáticos con un registro `opaque → fuente`, liberado tras `avformat_close_input`.
  Responde a `AVSEEK_SIZE`, ignora `AVSEEK_FORCE`, devuelve `AVERROR_EOF` al final y nunca 0. Su búfer sale de `av_malloc`.
- Esos callbacks atrapan todo `Throwable`, lo guardan y devuelven un `AVERROR`, y la llamada de Java lo relanza como causa. Una
  excepción que cruza el C de FFmpeg puede tumbar la JVM.
- Si la apertura falla, FFmpeg ya soltó su contexto: el `AVIOContext`, su búfer y el registro se liberan aparte.
- Cerrar o abortar también cierra el `InputStream`, porque la bandera de FFmpeg no despierta un `read()` de Java.
- El registro es seguro entre hilos, porque los mods cargan en paralelo.
- `MRL.sniffType` envuelve su stream en `BufferedInputStream` antes de `sniff`.

**Fase 2, lectura**
- Una WebP animada mezcla frames `VP8` y `VP8L` en una misma pista. Un solo `Decoder` atiende los dos sobre un `Canvas`.
- `Demuxer` y `Decoder` de casa comparten por dentro las zonas cambiadas que usa `frame(Frame old)`.
- `FFPacket` guarda el `time_base` de su stream junto a `pts` y `dts`.
- `Track.config` lleva 64 bytes de relleno en cero al pasar a `extradata`.
- `AV_CODEC_ID_MJPEG` es `Codec.JPEG`. Una carátula WebP o GIF usa el decoder de casa, porque FFmpeg se compila sin ellos.
- `FFDemuxer` conserva `abort()` desde otro hilo, `AVDISCARD_ALL` en las pistas que nadie lee, la reapertura cuando falla un
  seek y la detección de HLS y en vivo.
- `FFDecoder` descarta lo anterior a un seek preciso antes de bajarlo de la GPU y antes de libplacebo.
- La apertura interna recibe una señal de aborto creada antes, para que `stop()` corte una apertura bloqueada, como hoy.
- `FFDemuxer` tiene un `interrupt()` interno: un seek corta la lectura en curso sin terminarla, y el siguiente lo limpia.
- `FFDemuxer` resta `start_time` a los tiempos y lo suma al buscar. También corrige los saltos de reloj de HLS y MPEG-TS, y
  marca esos paquetes para que el reproductor no salte frames por su tiempo.
- Con solo audio elegido, el seek usa `AVSEEK_FLAG_ANY`. Sin él, un WebM cae hasta 10 s antes.
- Las pistas de FFmpeg guardan una copia propia de `AVCodecParameters` y su base de tiempo. `Track` no alcanza para abrir PCM,
  Opus o AAC. Una pista hecha a mano falla nombrando el dato que falta.
- Si FFmpeg responde `EAGAIN`, el paquete o frame espera en una cola interna y se reenvía. No se pierde.
- `FFDecoder` vacía el codec de video antes de liberarlo, como hoy.

**Fase 3, escritura**
- `FFMuxer` y `FFTransmuxer` copian los datos laterales del stream (rotación, HDR), la proporción de píxel y el tag `hvc1`.
- `FFEncoder` pide `AV_CODEC_FLAG_GLOBAL_HEADER` cuando el formato lo exige, y `FFTool` suma el mapeo inverso con bits.
- `FFTransmuxer` acepta un aviso de progreso interno, porque la app solo redibuja cuando se lo piden. La app fija qué `Effort`
  usa cada uno de sus tres niveles.

**Fase 4, reloj y reproductores**
- `FFDecoder` se abre por una entrada interna con el device de Vulkan del engine y libplacebo. `VkFrame` lleva también los
  contextos de frames y de device, con sus bloqueos, y retiene el pool mientras vivan las vistas importadas.
- El reproductor consulta el reloj del host también mientras está en pausa, para notar cuándo reanuda.
- `sync(...)` y `clock(...)` se excluyen en los dos sentidos. `sync(...)` no devuelve nada, así que con un reloj puesto da
  `IllegalStateException`.
- Una pausa que viene del reloj ejecuta lo mismo que `pause()`: pausa el audio, y tras 10 s relee HLS o reabre RTSP.
- `TxMediaPlayer` en streaming descarta frames cuando va tarde, algo que hoy no hace.
- El reproductor lee el reloj sin tener tomado ningún candado propio.

**Fase 5, inversa**
- `ALEngine.pendingMs()` se escala por la velocidad absoluta, y en inversa la posición audible se calcula al revés.
- `JSEngine` no cambia de velocidad, así que con él `speed(...)` también rechaza la inversa.
- El tope de descarte, el atraso, `guide`, `catchUp` y el tiempo restante se miden en el sentido de la reproducción. Se prueba
  con un seguidor a -1x cerca de 0.
- `ServerMediaPlayer` y `MediaPlayer.authorityTime` usan `Math.floorMod`, terminan en 0 sin `repeat` y parten del final si
  arrancan hacia atrás en 0.
- Los frames guardados nunca son del pool del decoder, que se agotaría: se bajan a RAM ya escalados.
- Cada tramo de audio se decodifica con un poco de margen antes, para que no suene un corte en la unión.

**Fase 6, BCn**
- ISPC recibe RGBA, así que se convierte desde BGRA.
- `GLEngine` comprueba S3TC y BPTC por separado, porque OpenGL 4.1 de macOS no trae BC7. Lo hace en el hilo de render, y hasta
  entonces `supports(BCn)` es `false`. `VKEngine` suma los formatos BCn.
- La caché usa el SHA-256 del origen, tamaño, codec y ajustes, cuenta en `player.cacheBudget` y se escribe en `.part`.
- ISPC se carga antes de crear su primer puntero cuando FFmpeg está apagado, por ruta absoluta desde `pathOf(ISPC_ID)`. Hoy
  nada lo carga, y `preloadpath` no se toca. Un fallo deja `DDS.encoders()` vacía. Se comprueba antes que JavaCPP sea el nuestro.
- Las pruebas de ISPC se omiten donde no hay nativos: Windows ARM64 y el CI del core.

**En cada fase:** los filtros `--tests` de `.github/workflows/build-test.yml` siguen a los paquetes nuevos.

## 9. Pendientes

Ninguno abierto. Los resueltos se quedan aquí con su sección:

| Punto | Respuesta | Sección |
|---|---|---|
| `VirtualFrame` en RAM y Caso 8 | `demuxer.decoder(track)` siempre da `Frame` en RAM (owner) | §3.9 |
| `Colorimetry` pública | `Colorimetry.SRGB`, y `constants(...)` interno en `GFXEngine` (owner) | §3.9 |
| 10 bits y HDR al grabar | se declaran en `muxer.video(...)` y se conservan si el codec puede (owner) | §3.5 |
| `register` antes de `WaterMedia.start` | permitido (owner) | §3.3 |
| `Muxer.close()` sin datos | `IllegalStateException`, sin archivo (owner) | §3.5 |
| Miniaturas | dirección `water://virtual/...`, con el índice de la fuente (owner) | §5.3 |
| Carga y pruebas de ISPC | carga propia, y las pruebas se omiten sin nativos | §8, fase 6 |
| Nombres de los `open*` | `demuxer(...)`, `muxer(...)` y `transmuxer(...)` (owner) | §3.1 |
| Formatos registrados en los reproductores | sí, imagen y video (owner) | §3.2 |
