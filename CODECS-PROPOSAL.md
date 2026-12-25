# CodecsAPI: propuesta de rediseño v3 (2026-12-16)

Borrador para evaluar, nada está implementado. La v3 aplica tus respuestas del 2026-12-16 y ordena el documento por
clase: árbol (§1), cómo funciona (§2) y una ficha por clase (§3). Desde el 2026-12-25 BCn se codifica solo con ISPC y un
DDS es un búfer directo (§5.2). Tus observaciones y respuestas están textuales en el Anexo C. "(hoy X)" marca lo que
cada pieza reemplaza.

## 0. Resumen

- Una sola ruta en los dos sentidos. Entrada: `Demuxer → Packet → Decoder → Frame/Samples`. Salida: la misma al revés,
  `Frame/Samples → Encoder → Packet → Muxer`. Un `Muldex` (hoy `Container`) abre las dos.
- Los cuatro objetos de la ruta usan los mismos tres nombres: `packet`, `frame` y `samples`. Con argumento entra, sin
  argumento sale.
- Un codec es un nombre (`String`) sin división por tipo: VP8 es el mismo en WEBM y en WEBP. Codecs y formatos propios
  se registran por clase.
- El tiempo va siempre en ms. Las pistas de un Muxer se declaran antes del primer dato.
- Un frame puede vivir fuera de la RAM (`VirtualFrame`, por ejemplo una imagen de Vulkan).
- Un DDS (BCn) no se demuxea ni se decodifica: su búfer va directo a la GPU. PlayerAPI lo usa para mostrar y como caché.
  Codificar BCn exige los nativos ISPC, que solo da WaterMedia: Binaries.
- Reproductores y miniaturas viven en PlayerAPI sobre estas piezas, con paridad completa con `FFDecoder`.

## 1. Árbol de clases

Solo `org.watermedia.api.codecs` es API pública (`public_packages`). Los subpaquetes son internos.

```
api/codecs/
├─ CodecsAPI           fachada: sniff, probe, decode, encode, openDemuxer, openMuxer, openTransmuxer, register
├─ Muldex              formato: nombre y codecs que lleva, abre su Demuxer y su Muxer         (hoy Container)
├─ Codec               nombres de los codecs y base de Decoder y Encoder           (hoy VideoCodec, AudioCodec)
├─ Decoder             Packet → IFrame o Samples, uno por pista
├─ Encoder             IFrame o Samples → Packet, uno por pista
├─ Demuxer             fuente → Packet, más frame() y samples() que decodifican por ti        (hoy ImageReader)
├─ Muxer               Packet → destino, más frame() y samples() que codifican por ti         (hoy Encoder)
├─ Transmuxer          cambia el formato: copia las pistas que el destino lleva, recodifica el resto (hoy FFTranscoder)
├─ Resampler           convierte layout, tamaño, tipo, tasa y canales      (hoy ReaderFilter, DownscaleFilter)
├─ Encoding            ajustes de codificación, con Encoding.Effort de 10 niveles  (hoy Encoder.Video/Audio)
├─ Packet              una unidad comprimida de una pista                                     (hoy BcReader.Block)
├─ IFrame              lo común de un frame: tamaño, layout, tiempo y download()
├─ Frame               un frame en RAM                                                        (hoy ReaderFilter.Frame)
├─ VirtualFrame        un frame que vive en otro lado (GPU)
├─ Samples             un bloque de PCM
├─ ImageData           todos los frames de una fuente chica
├─ MediaInfo           formato, duración, pistas (MediaInfo.Track) y metadata                 (hoy ImageData.Scan)
├─ MediaMetadata       metadata de cualquier medio                                            (hoy ImageMetadata)
├─ CodecException, UnsupportedFormatException
├─ common/             piezas compartidas: Canvas, Limits, Lookahead, Tiff, Xmp
├─ png/                PngDemuxer, PngMuxer, PngDecoder, PngEncoder y los records de chunks
├─ gif/                GifDemuxer, GifMuxer, GifDecoder, GifEncoder y los records de bloques
├─ webp/               WebPDemuxer, VP8Decoder, VP8LDecoder (lossy/ y lossless/ como hoy)
├─ jpeg/               JpegDemuxer, JpegDecoder
├─ netpbm/             NetpbmDemuxer, NetpbmDecoder
├─ svg/                SvgDemuxer, SvgDecoder (parser y rasterizador como hoy)
├─ dds/                DdsHeader, DdsMuxer y BcEncoder (BC1, BC3 y BC7 con ISPC). Sin Demuxer ni Decoder
└─ ffmpeg/
   ├─ FFDemuxer        cualquier formato que FFmpeg abra
   ├─ FFMuxer          MP4, MOV, MKV, WEBM, OGG, MP3, M4A
   ├─ FFDecoder        un codec de FFmpeg por pista, con hardware y Vulkan
   ├─ FFEncoder        un codec de FFmpeg por pista, con hardware
   ├─ FFTransmuxer     copia paquetes con la base de tiempo nativa
   ├─ FFResampler      swscale y swresample
   ├─ FFSource         AVIO propio sobre byte[], ByteBuffer e InputStream
   ├─ VkFrame          VirtualFrame de Vulkan (AVVkFrame)
   └─ Placebo          conversión a RGBA en GPU con libplacebo (como hoy)

api/player/            recibe PacketQueue y FrameQueue (hoy en api/codecs/decoders), la caché BCn y las miniaturas
```

## 2. Cómo funciona

```
fuente ─▶ Demuxer ─▶ Packet ─▶ Decoder ─▶ IFrame / Samples ─▶ Resampler ─▶ Encoder ─▶ Packet ─▶ Muxer ─▶ destino
                       │                                                                   ▲
                       └──────── Transmuxer: copia la pista que el destino lleva ──────────┘
```

Un DDS se salta la ruta de entrada: sus bloques BCn ya son lo que la GPU muestrea, así que `decode` entrega ese búfer
tal cual (§5.2).

| Entrada | Salida |
|---|---|
| `CodecsAPI.openDemuxer(src)` | `CodecsAPI.openMuxer(muldex, target)` |
| `demuxer.info()` → `MediaInfo` con sus pistas | `muxer.video(...)`, `muxer.audio(...)`, `muxer.track(...)` declaran las pistas |
| `demuxer.packet()` → `Packet` | `muxer.packet(Packet)` |
| `demuxer.frame()` → `Frame` | `muxer.frame(IFrame)` |
| `demuxer.samples()` → `Samples` | `muxer.samples(Samples)` |
| `decoder.packet(Packet)`, luego `frame()` o `samples()` | `encoder.frame(IFrame)` o `samples(Samples)`, luego `packet()` |
| `Muldex.WEBM.decoders()` | `Muldex.WEBM.encoders()` |
| `CodecsAPI.decode(src)` → `ImageData` | `CodecsAPI.encode(muldex, target, image)` |

Dos capas sobre las mismas piezas:
- Capa alta: `demuxer.frame()` y `muxer.frame(frame)` decodifican y codifican por ti, en el hilo que llama. Por dentro
  es pull: el codec le pide paquetes a su Demuxer.
- Capa baja: `packet()` y un `Decoder` o `Encoder` por pista, para quien maneja sus hilos (los reproductores). Es push:
  el hilo de demux reparte paquetes a las colas de los hilos de decode.
- El `Resampler` va en medio cuando el layout, tamaño, tipo, tasa o canales no coinciden. El Muxer lo aplica solo.

Reglas para que un modelo sencillo no falle:
1. Una sola ruta: la salida es la entrada al revés.
2. Tres nombres en los cuatro objetos: `packet`, `frame`, `samples`.
3. Los nombres de codec son constantes de `Codec`, nunca literales.
4. Ningún `boolean` posicional. `null` como argumento solo en `register`, para el sentido que no existe.
5. Lo que se devuelve se describe solo (records) y es del llamador. Reusar búferes es opcional y explícito.
6. `null` como retorno es "no hay más" o "dame más". El tiempo va en ms y lo dice el nombre (`timeMs`).
7. Cada error dice qué llamar ("OPUS es de sonido, usa `samples()`"), con su `wm_err`.
8. Tipos públicos solo con JDK y `api/util` (ningún `AVFrame`, `AVCodec` o `Pointer`).
9. Lo que recibe un stream lo cierra. Un búfer solo se suelta.

Prueba de aceptación: darle a Haiku solo `CodecsAPI.java` y pedirle los casos de §4. Deben compilar y pasar contra
fixtures. Los mismos casos entran a `ApiGuideExample`.

## 3. Clases

### 3.1 CodecsAPI

| Verbo | Entrada | Salida | Hoy |
|---|---|---|---|
| `sniff(src)` | fuente | `MediaType` | existe |
| `probe(src)` | fuente | `MediaInfo` | interno y repartido |
| `decode(src)` | fuente con imagen o video | `ImageData` | existe, solo imágenes |
| `encode(muldex, target, image)` | `IFrame` o `ImageData` | archivo | no existe |
| `openDemuxer([muldex,] src)` | fuente | `Demuxer` | `reader()`, solo imágenes |
| `openMuxer(muldex, [encoding,] target)` | `Path` u `OutputStream` | `Muxer` | `encoder(...)` |
| `openTransmuxer(src, muldex, [encoding,] target)` | fuente | `Transmuxer` | `FFTranscoder` interno |
| `register(name, kind, decoder, encoder)` | nombre, `MediaType` y dos clases | nada | no existe |
| `register(muldex, magic, demuxer, muxer)` | `Muldex`, firma y dos clases | nada | no existe |

"Fuente" es `byte[]`, `ByteBuffer`, `InputStream` o `Path`. Aparte quedan `ffmpegLoaded()`, `ffmpegError()` y
`vulkanDecode()`.

- `openDemuxer(src)` detecta el formato con `sniff`. `openDemuxer(Muldex.WEBP, src)` lo fuerza y falla si los bytes no
  son WebP.
- `decode` y `encode` son atajos de un tiro sobre `openDemuxer` y `openMuxer`. `decode` mantiene el tope de 512 MiB.
- Con un DDS, `decode` devuelve su búfer sin decodificar nada y `openDemuxer` lo rechaza ("usa `decode(src)`", §5.2).
- `sniff` recorre una tabla `{ tipo, offset, bytes }` en un loop (hoy son más de 50 `if`). Los casos con lógica (RIFF,
  ftyp, Ogg, MPEG-TS, SVG) quedan como están, y cada formato registrado suma su firma.
- El Javadoc de clase lleva la tabla de §2, porque un modelo sencillo suele leer solo la fachada.

### 3.2 Muldex

Muldex es un multiplexor y demultiplexor en una pieza (término de telecomunicaciones, poco usado). En medios se dice
"formato contenedor", así que su Javadoc lo define. Es una clase con constantes (owner), así un mod agrega los suyos.

```java
import static org.watermedia.api.codecs.Codec.*;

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
            WEBM = new Muldex("WEBM", AV2, AV1, VP9, VP8, OPUS, VORBIS),
            OGG = new Muldex("OGG", OPUS, VORBIS, FLAC), MP3 = new Muldex("MP3", Codec.MP3), M4A = new Muldex("M4A", AAC);

    private final String name;
    private final List<String> codecs; // DECLARED ORDER IS THE DEFAULT PREFERENCE

    public Muldex(final String name, final String... codecs) { ... }

    public String name() { return this.name; }
    /** Returns the codecs this install can decode from this format, in preference order. */
    public List<String> decoders() { ... }
    /** Returns the codecs this install can encode into this format, in preference order. */
    public List<String> encoders() { ... }
}
```

- `decoders()` y `encoders()` dan solo lo disponible en esta instalación (owner), así un host apaga opciones antes de
  abrir (ReplayMod #10). `Muldex.DDS.encoders()` sale vacía sin los nativos ISPC, y `decoders()` siempre, porque un DDS
  no se decodifica (§5.2).
- Un Muldex lleva video si alguno de sus codecs es de imagen, y entonces exige pista de video al muxear (§3.5).
- Donde el nombre del Muldex coincide con el de un codec (PNG, GIF, JPEG, NETPBM, SVG, MP3) va `Codec.PNG`: dentro de
  la clase, `PNG` es el campo `Muldex.PNG`.
- AV2 aparece en `WEBM.encoders()` solo si alguien registra su encoder. FFmpeg no tiene AV2 (clone del 2026-12-10) y su
  muxer de WebM tampoco lo acepta (`libavformat/matroskaenc.c:1989`).
- Un formato que FFmpeg abre sin constante (FLV, AVI, MPEG-TS...) aparece en `info().muldex()` con el nombre que da
  FFmpeg. Se demuxea, pero muxearlo pide su constante.

Formatos propios:
- Un mod crea su `Muldex` y lo registra con su firma, su Demuxer y su Muxer (§4, caso 10). APS espera su spec
  (owner 2026-12-08).
- Sin firma (`new byte[0]`) el formato solo se abre forzado: `openDemuxer(muldex, src)`.
- El Demuxer registrado recibe `(ByteBuffer)` con el archivo completo, dentro del tope. El Muxer registrado recibe
  `(OutputStream, Encoding)`, y la base `Muxer` le resuelve las pistas declaradas y los encoders.
- Un nombre ya registrado da `IllegalArgumentException`, nada se sobreescribe (owner).

### 3.3 Codec, Decoder y Encoder

```java
/** Base of every codec implementation, and the names of the known codecs. */
public abstract class Codec implements Closeable {
    // PICTURES
    public static final String H264 = "H264", HEVC = "HEVC", AV1 = "AV1", AV2 = "AV2", VP8 = "VP8", VP9 = "VP9",
            PRORES = "PRORES", PNG = "PNG", GIF = "GIF", VP8L = "VP8L", JPEG = "JPEG", NETPBM = "NETPBM", SVG = "SVG",
            BC1 = "BC1", BC3 = "BC3", BC7 = "BC7";
    // SOUND
    public static final String OPUS = "OPUS", VORBIS = "VORBIS", AAC = "AAC", MP3 = "MP3", FLAC = "FLAC", PCM = "PCM";

    protected final MediaInfo.Track track;

    protected Codec(final MediaInfo.Track track) { this.track = track; }
}

/** Turns the packets of one track into pictures or sound. */
public abstract class Decoder extends Codec {
    protected Decoder(final MediaInfo.Track track) { super(track); }
    /** Feeds one packet, or null to drain what the codec holds at the end. */
    public abstract void packet(Packet packet) throws IOException;
    /** Returns the next picture, or null when it needs another packet. */
    public IFrame frame() throws IOException { /* ISE: "OPUS IS A SOUND CODEC, USE samples()" */ }
    /** Returns the next block of sound, or null when it needs another packet. */
    public Samples samples() throws IOException { /* ISE: "VP9 IS A PICTURE CODEC, USE frame()" */ }
    /** Drops what the codec holds, after a seek. */
    public abstract void flush();
}

/** Turns pictures or sound into the packets of one track. */
public abstract class Encoder extends Codec {
    protected final Encoding encoding;
    protected Encoder(final MediaInfo.Track track, final Encoding encoding) { super(track); this.encoding = encoding; }
    /** Feeds one picture, or null to drain at the end. */
    public void frame(IFrame frame) throws IOException { /* ISE, AS ABOVE */ }
    /** Feeds one block of sound, or null to drain at the end. */
    public void samples(Samples samples) throws IOException { /* ISE, AS ABOVE */ }
    /** Returns the next packet, or null when it needs more input. */
    public abstract Packet packet() throws IOException;
}
```

Cómo funciona:
- Un nombre por compresión, sin enums por tipo (owner). El tipo viaja en el registro (`MediaType.VIDEO` da frames, sea
  imagen fija o video, y `AUDIO` da samples), porque `muxer.video(AV1, OPUS)` debe rechazar `OPUS` antes de abrir nada.
- Nombres en mayúsculas, comparados sin importar mayúsculas. Un nombre desconocido falla con la lista de los válidos.
- El Decoder es el espejo del Encoder (owner). Un método del tipo equivocado lanza `IllegalStateException` con el
  método correcto.
- Las constantes viven en `Codec` porque son nombres de codec. Además, dentro de un enum, `WEBM(VP8)` con `VP8`
  declarado después no compila (§10).

Registro (owner):
- `CodecsAPI.register(String name, MediaType kind, Class<? extends Decoder> decoder, Class<? extends Encoder> encoder)`.
  Una clase por sentido, y `null` en el sentido que el codec no tiene. Los dos `null` dan `IllegalArgumentException`.
- Se valida al registrar: clase concreta con el constructor público de su sentido, `(MediaInfo.Track)` el Decoder y
  `(MediaInfo.Track, Encoding)` el Encoder. Una instancia por pista.
- Nada se sobreescribe (owner): un nombre con implementación de casa o ya registrado da `IllegalArgumentException`. Un
  INFO por registro con las clases.
- Un nombre que FFmpeg también tiene se acepta, y sirve donde FFmpeg no lo da (desactivado, o nativos sin ese encoder).

Resolución cuando un nombre tiene varias implementaciones (VP8: la de casa en WEBP, la de FFmpeg en WEBM):
- Muldex de casa: codecs de casa y registrados. FFmpeg nunca decodifica una imagen (owner 2026-12-08), así que con
  FFmpeg apagado o sin cargar las imágenes funcionan igual. BC1, BC3 y BC7 solo tienen Encoder, el único de casa con
  nativos (ISPC, §5.2).
- Muldex de FFmpeg: FFmpeg primero (nativo y con GPU), luego los registrados.

### 3.4 Demuxer

```java
/** Reads a source: its tracks, its packets, and decoded pictures and sound on demand. */
public abstract class Demuxer implements Closeable {
    public abstract MediaInfo info();
    /** Returns the next packet of any track, or null at the end. */
    public abstract Packet packet() throws IOException;
    /** Returns the next picture of the main video track, or null at the end. */
    public Frame frame() throws IOException { ... }
    /** Decodes the next picture of the main video track into your buffer, without allocating. */
    public Frame frame(ByteBuffer into) throws IOException { ... }
    /** Returns the next block of sound of the main audio track, or null at the end. */
    public Samples samples() throws IOException { ... }
    /** Returns a new decoder for one track, to run on your own thread. */
    public Decoder decoder(MediaInfo.Track track) { ... }
    /** Sets the output of frame() and samples(), before the first call. The demuxer closes it. */
    public void resample(Resampler resampler) { ... }
    /** Moves to timeMs, false when the source cannot seek. */
    public abstract boolean seek(long timeMs) throws IOException;
}
```

Cómo funciona:
- `frame()` lee paquetes hasta tener una imagen de la pista de video principal. Los paquetes de audio leídos mientras
  tanto esperan comprimidos para `samples()`, con un tope que descarta los más viejos con un WARN. Una pista que nunca
  pides no se decodifica.
- Pista principal: la mejor de cada tipo (`av_find_best_stream` en FFmpeg). Otra pista, como otro idioma, se lee con la
  capa baja: `decoder(track)` y `packet()`.
- `frame()` entrega siempre un `Frame` en RAM, con un búfer nuevo que es tuyo. `frame(ByteBuffer into)` decodifica sobre
  el tuyo, la vía rápida para video y para `TxMediaPlayer`.
- Sin `resample(...)` sale el layout óptimo de cada decoder (owner) a tamaño de origen, y el `Frame` dice cuál
  (`format()`): BGRA en color, GRAY en un JPEG gris. El audio sale en el PCM de origen intercalado.
- `seek(t)` cae en el keyframe anterior. Después, `frame()` y `samples()` descartan lo anterior a `t`. La capa baja
  recibe desde el keyframe y descarta por su cuenta, como hoy los reproductores.
- Los formatos de casa se parten en Demuxer y Decoder: GIF (bloques y LZW), PNG (chunks y filtros con zlib) y WebP (RIFF
  con VP8, VP8L y ALPH). JPEG, SVG y Netpbm no se separan limpio y su Demuxer entrega el archivo como un solo paquete.
  DDS no tiene ninguno de los dos (§5.2).

### 3.5 Muxer

```java
/** Writes a file: declared tracks first, then pictures, sound or packets. */
public abstract class Muxer implements Closeable {
    /** Declares the video track and returns it with the chosen codec, the first available of codecs. */
    public MediaInfo.Track video(int width, int height, float fps, String... codecs) { ... }
    /** Declares the audio track and returns it with the chosen codec. */
    public MediaInfo.Track audio(int sampleRate, int channels, String... codecs) { ... }
    /** Declares a track copied as is, fed through packet(). */
    public MediaInfo.Track track(MediaInfo.Track source) { ... }
    public void frame(IFrame frame) throws IOException { ... }
    public void samples(Samples samples) throws IOException { ... }
    public abstract void packet(Packet packet) throws IOException;
    /** Drops the file and frees the natives, never throws. */
    public abstract void abort();
    /** Finishes the file. */
    public abstract void close() throws IOException;
}
```

Cómo funciona:
- Las pistas se declaran antes del primer dato (owner). La cabecera se escribe con el primer `frame`, `samples` o
  `packet`, y declarar después da `IllegalStateException`. Un `frame` sin `video(...)` también.
- La lista de codecs es un fallback (owner): gana el primero disponible.
  - Un nombre que el Muldex no lleva, o del tipo equivocado, da `IllegalArgumentException` al momento.
  - Uno que lleva pero esta instalación no tiene se salta. Si no queda ninguno, `UnsupportedFormatException` con
    `encoders()`.
  - Sin nombres gana el primero disponible del Muldex. WEBP queda en VP8L, sin pérdida (owner).
- Un Muldex con video exige la pista de video (owner): video solo o video con audio. Sin `video(...)`, el primer dato
  da `IllegalStateException` ("WEBM lleva video: declara `video(...)`. Para solo sonido usa OGG, MP3 o M4A"). En OGG,
  MP3 o M4A, `video(...)` da `IllegalArgumentException`, igual que `audio(...)` en un Muldex de imagen.
- Una pista de cada tipo, como hoy.
- El tamaño declarado es el de salida. Un frame de otro tamaño o layout pasa por el Resampler (`SWS_AREA` en factores
  enteros, ReplayMod #3). El audio igual, con tipo, tasa y canales.
- `Frame.of(pixels, width, height, format)` no trae tiempo: el Muxer sella el frame N en N / fps exacto en su propia
  base de tiempo (ReplayMod #5). Un frame con `timeMs` da ritmo variable, y GIF y APNG usan el `durationMs` de cada uno.
- `abort()` libera los nativos, borra el `.part` y nunca lanza (ReplayMod #7). `close()` sin datos sigue lanzando.
- FFmpeg escribe `<archivo>.part` y renombra al cerrar. Con `OutputStream` escribe a un temporal y lo copia al cerrar,
  porque MP4 parcha la cabecera al final.
- Lados impares en un codec 4:2:0: pregunta en §9.

### 3.6 Transmuxer

```java
try (Transmuxer transmuxer = CodecsAPI.openTransmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.video(H264); // VIDEO IN ANOTHER CODEC IS RE-ENCODED TO H264
    transmuxer.run();       // BLOCKS. progress() FROM ANY THREAD, abort() TO STOP
}
```

- Nombre del owner. En la industria "transmux" es cambiar de contenedor sin recodificar. Este además recodifica la pista
  que el destino no puede llevar.
- `video(String...)` y `audio(String...)` dicen qué codecs quieres. Una pista se copia si su codec está en esa lista, o
  si no hay lista y el destino lo lleva. Si no, se recodifica al primero disponible de la lista o del Muldex.
- Un `Encoding` con `quality` o `bitrate` recodifica el video aunque el codec coincida (el re-encode de YouTube de
  ReplayMod #13).
- `progress()` va de 0 a 1. Por dentro es un Demuxer y un Muxer conectados. El de FFmpeg copia los paquetes con su base
  de tiempo nativa, sin pasar por ms.

### 3.7 Resampler

```java
try (Resampler resampler = Resampler.frames(PixelFormat.RGBA, 640, 360)) { Frame small = resampler.frame(frame); }
try (Resampler resampler = Resampler.samples(SampleType.S16, 48_000, 2)) { Samples pcm = resampler.samples(samples); }
```

- Convierte frames (layout y tamaño, 0 deja el de origen) y samples (tipo, tasa y canales).
- Dos implementaciones (owner):
  - Casa: las conversiones de `DataTool` y el promedio por área de `DownscaleFilter`. Sirve a los Muldex de imagen y a
    todo cuando FFmpeg no cargó.
  - FFmpeg: swscale (`SWS_AREA` en factores enteros, `SWS_BILINEAR` el resto) y swresample.
- El Muxer lo aplica solo hacia la pista declarada, y `demuxer.resample(...)` hacia lo que pides.
- No hay resampler de audio de casa hasta que exista un codec de audio de casa.

### 3.8 Encoding

```java
Encoding encoding = Encoding.DEFAULT.quality(90).effort(Encoding.Effort.SLOW).hardware();
try (Muxer muxer = CodecsAPI.openMuxer(Muldex.MP4, encoding, Path.of("clip.mp4"))) { ... }
```

| Ajuste | Qué hace |
|---|---|
| `quality(0..100)` o `bitrate(bps)` | se excluyen, gana el último |
| `audioBitrate(bps)` | bitrate del audio |
| `effort(Effort)` | tiempo que el encoder dedica a cada frame |
| `hardware()` | prueba `_nvenc`, `_qsv`, `_amf`, `_videotoolbox` y `_mf` antes del software, como `FFTranscoder` |
| `lossless()` | sin pérdida. `UnsupportedFormatException` si el encoder elegido no puede |
| `alpha()` | con transparencia, igual |
| `repeat(n)` | vueltas de una animación GIF, APNG o WebP |
| `metadata(MediaMetadata)` | título, autor, 360 y estéreo (ReplayMod #9) |

- Cada modificador devuelve otro record, igual que `ImageMetadata.title(String)`.
- `lossless()` entra (owner). Con los nativos LGPL lo cumple un codec sin pérdida (FFV1, no medido). Con un FFmpeg GPL
  del usuario también H.264 (`-qp 0` en x264). Que el usuario ponga su FFmpeg está en curso aparte (§7).

`Encoding.Effort` (owner: paridad con los niveles disponibles):
- Hoy hay tres: `FAST`, `BALANCED` y `BEST`, que en x264 son `veryfast`, `medium` y `slow`. La pregunta de la v2 sumaba
  `ULTRAFAST` como cuarto.
- La escala más fina y conocida es la de x264, así que la propuesta usa sus 10 nombres: `ULTRAFAST`, `SUPERFAST`,
  `VERYFAST`, `FASTER`, `FAST`, `MEDIUM`, `SLOW`, `SLOWER`, `VERYSLOW` y `PLACEBO`.
- Cada encoder los reparte sobre su escala: x265 y Kvazaar usan los mismos nombres, NVENC `p1` a `p7`, QSV sus 7
  presets, AMF sus 3 modos, SVT-AV1 `13` a `0`, libaom y libvpx su `cpu-used`, ProRes su perfil. OpenH264 y Media
  Foundation no tienen escala y la ignoran, como hoy.
- `VERYFAST`, `MEDIUM` y `SLOW` dan lo mismo que `FAST`, `BALANCED` y `BEST` hoy. Por defecto `VERYFAST`, lo que
  `FFEncoder` usa hoy para grabar.

### 3.9 Portadores: Packet, IFrame, Frame, VirtualFrame, Samples, ImageData

```java
/** One compressed unit of a track. */
public record Packet(MediaInfo.Track track, ByteBuffer data, ByteBuffer side, long timeMs, long durationMs, boolean key) {}

/** What every picture has, wherever it lives. */
public interface IFrame {
    int width(); int height(); PixelFormat format(); long timeMs(); long durationMs();
    /** Returns this picture in RAM, copying it when it lives elsewhere. */
    Frame download() throws IOException;
}

/** A picture in RAM, tightly packed in its format. */
public record Frame(ByteBuffer pixels, int width, int height, PixelFormat format, long timeMs, long durationMs) implements IFrame {
    /** Creates a picture without time: the muxer stamps it. */
    public static Frame of(ByteBuffer pixels, int width, int height, PixelFormat format) { ... }
    @Override public Frame download() { return this; }
}

/** A picture that lives outside RAM, such as a GPU image. Closing it gives it back to its pool. */
public interface VirtualFrame extends IFrame, Closeable {}

/** One block of interleaved PCM. */
public record Samples(ByteBuffer pcm, SampleType type, int channels, int sampleRate, long timeMs) {}

/** Every picture of a small source. */
public record ImageData(List<Frame> frames, int width, int height, PixelFormat format, long durationMs, int repeat) {}
```

- Todo en ms (owner). Un remux a mano con `Packet` redondea al ms. El Transmuxer de FFmpeg no pasa por aquí.
- `Packet.side` lleva datos laterales, vacío si no hay. El alfa (ALPH) de una WebP con pérdida viaja ahí junto al VP8,
  como el alfa de VP8 y VP9 en WebM (BlockAdditional).
- `IFrame` sigue la convención de `IChunk` (`common/png`, `common/gif`).
- `VirtualFrame` (owner): un frame que vive en otro lado. Le dice a quien lo muestra dónde mirar, sin copiarlo.
  `download()` lo copia a RAM y es lento, no recomendado.
  - El de Vulkan (`ffmpeg/VkFrame`) lleva lo que `VKEngine.picture(...)` lee hoy del `AVVkFrame`: las imágenes, su
    layout y el semáforo con su valor.
  - `decoder.frame()` da `IFrame`: un `Frame` en RAM, o un `VirtualFrame` si el Decoder se abrió con destino de GPU (hoy
    solo PlayerAPI, con el device de su engine). `demuxer.frame()` siempre da `Frame`.
  - `muxer.frame(IFrame)` acepta los dos. Un `VirtualFrame` se descarga, hasta que haya encoders que lean de la GPU.
- `Frame` reemplaza a `ReaderFilter.Frame`, a los arreglos paralelos de `ImageData` (`frames[]`, `delays[]`) y a
  `BcReader.Block`: con `format()` BC1, BC3 o BC7, `pixels` son los bloques del archivo.

### 3.10 MediaInfo y MediaMetadata

```java
/** What a source holds. */
public record MediaInfo(Muldex muldex, long durationMs, List<Track> tracks, MediaMetadata metadata) {
    /** Returns the main video track, or null. */
    public Track video() { ... }
    /** Returns the main audio track, or null. */
    public Track audio() { ... }

    /** One track: picture fields stay zero for sound and sound fields stay zero for pictures. */
    public record Track(int index, String codec, MediaType kind, int width, int height, PixelFormat format, boolean alpha,
                        float fps, int frameCount, int repeat, int sampleRate, int channels, long bitrate,
                        String language, ByteBuffer config) {}
}
```

- Reemplaza a `ImageData.Scan`, `FFTranscoder.Info/VideoInfo/AudioInfo`, `FFDecoder.AudioStream` y a los getters de
  `ImageReader` (`width()`, `frameCount()`, `name()`...).
- `Track.config` trae los bytes de arranque del codec (SPS/PPS, cabecera Opus), que un remux necesita.
- `Track.alpha` dice si la imagen tiene algún píxel transparente. PlayerAPI elige BC1 o BC3 con él (§5.2).
- Se escribe `MediaInfo.Track` porque `api/util/Track` (audio aparte por `URI`) ya existe.
- `MediaMetadata` (hoy `ImageMetadata`) sirve a audio y video con los mismos campos, y álbum, género, idioma y rotación
  entran como claves. Las 21 `METAKEY_*` de `CodecsAPI` pasan aquí. Cambia de nombre porque ya no es solo de imágenes.

### 3.11 Fuentes, propiedad y errores

| Fuente | Muldex de casa | Muldex de FFmpeg |
|---|---|---|
| `byte[]`, `ByteBuffer` | `slice()` compartido, sin copia | AVIO propio sobre el búfer, con seek |
| `InputStream` | se lee completo, con tope | AVIO propio sin seek |
| `Path` | se mapea o se lee, con tope | protocolo `file` nativo, sin tope de 2 GiB |
| `URI` + `HttpHeaders` (interno, PlayerAPI) | no | protocolos de FFmpeg |

- Una capa interna de fuente da a todos lo mismo: los primeros bytes para `sniff`, el contenido para los Demuxer de casa
  y lectura con seek para FFmpeg.
- ⚠ JavaCPP enlaza 10 instancias vivas por clase de callback (comentario de `FFDecoder.INTERRUPT`). El AVIO propio usa
  un callback estático de lectura y uno de seek, y `opaque` señala la fuente, como `INTERRUPT`.
- Un formato que necesita seek sobre un `InputStream` (MP4 con el índice al final) falla con "usa `ByteBuffer` o
  `Path`".

Propiedad (owner): lo que recibe un stream lo cierra.
- Cerrar un Demuxer, Muxer o Transmuxer cierra su stream. Los verbos de un tiro (`sniff`, `probe`, `decode`, `encode`)
  lo cierran al terminar.
- Un `byte[]` o `ByteBuffer` solo se suelta: nunca se modifica ni se mueve su posición.
- Cambia `sniff(InputStream)`, que hoy no cierra. Sus bytes leídos ya se pierden hoy, así que el stream no servía
  después.

| Error | Cuándo |
|---|---|
| `CodecException` | datos rotos o sobre presupuesto |
| `UnsupportedFormatException` | válido pero no disponible: formato sin Demuxer, codec sin implementación, `lossless()` sin encoder que pueda |
| `IOException` | FFmpeg o disco, con la operación y la razón nativa |
| `IllegalArgumentException`, `IllegalStateException` | mal uso. El mensaje dice qué llamar |

`NoSuchElementException` desaparece: el fin de datos es `null`.

### 3.12 Implementaciones

| Muldex | Demuxer | Decoder | Encoder | Muxer |
|---|---|---|---|---|
| PNG | chunks, APNG | PNG (filtros y zlib) | PNG | PNG y APNG |
| GIF | bloques | GIF (LZW) | GIF | GIF |
| WEBP | RIFF | VP8L, VP8 con ALPH | VP8L ✗ | ✗ |
| JPEG | archivo entero | JPEG | ✗ | ✗ |
| NETPBM | archivo entero | NETPBM | ✗ | ✗ |
| SVG | archivo entero | SVG (rasterizador) | no aplica | no aplica |
| DDS | no aplica, búfer directo (§5.2) | no aplica | BC1, BC3, BC7 con ISPC ✗ | ✗ |
| MP4, MOV, MKV, WEBM, OGG, MP3, M4A, y lo que FFmpeg abra | FFmpeg | FFmpeg y registrados | FFmpeg y registrados | FFmpeg |

✗ = no existe hoy. "Todos los codecs" (precepto 4) se cumple así: audio y video por FFmpeg, imágenes con codecs de casa.
Los formatos de imagen sin codec y sus specs (`docs/specs/`) están en el NOTEPAD de CODE-MAP.

## 4. Casos de uso

```java
import static org.watermedia.api.codecs.Codec.*;

// 1. IMAGE IN, PIXELS OUT
ImageData image = CodecsAPI.decode(bytes);
Frame first = image.frames().get(0);

// 2. FRAMES OF A VIDEO, ONE BY ONE
try (Demuxer demuxer = CodecsAPI.openDemuxer(Path.of("clip.mp4"))) {
    demuxer.seek(30_000);
    for (Frame frame; (frame = demuxer.frame()) != null;) draw(frame);
}

// 3. SOUND OF ANYTHING AS 16-BIT PCM
try (Demuxer demuxer = CodecsAPI.openDemuxer(stream)) {      // CLOSING IT CLOSES THE STREAM
    demuxer.resample(Resampler.samples(SampleType.S16, 48_000, 2));
    for (Samples samples; (samples = demuxer.samples()) != null;) play(samples);
}

// 4. WHAT IS INSIDE
MediaInfo info = CodecsAPI.probe(bytes);
String codec = info.video().codec();                        // "H264", OR A REGISTERED NAME

// 5. SAVE AN IMAGE
CodecsAPI.encode(Muldex.PNG, Path.of("logo.png"), first);

// 6. RECORD
try (Muxer muxer = CodecsAPI.openMuxer(Muldex.WEBM, Path.of("clip.webm"))) {
    muxer.video(1280, 720, 60, AV1, VP9, VP8);                // FIRST AVAILABLE WINS
    muxer.audio(48_000, 2, OPUS, VORBIS);
    muxer.frame(Frame.of(pixels, 1280, 720, PixelFormat.BGRA)); // FRAME N AT N / 60
    muxer.samples(samples);
}

// 7. CHANGE THE FORMAT, RE-ENCODE ONLY WHAT MP4 CANNOT CARRY
try (Transmuxer transmuxer = CodecsAPI.openTransmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.run();
}

// 8. PLAYER: DEMUX AND DECODE ON YOUR OWN THREADS
Demuxer demuxer = CodecsAPI.openDemuxer(source);
Decoder video = demuxer.decoder(demuxer.info().video());
// DEMUX THREAD: for (Packet p; (p = demuxer.packet()) != null;) queues[p.track().index()].put(p);
// VIDEO THREAD: video.packet(queue.take()); for (IFrame f; (f = video.frame()) != null;) present(f);

// 9. A CODEC OF YOUR OWN
CodecsAPI.register(AV2, MediaType.VIDEO, Av2Decoder.class, Av2Encoder.class); // FFMPEG HAS NO AV2 YET

// 10. A FORMAT OF YOUR OWN
public static final Muldex CLIP = new Muldex("CLIP", AV1, OPUS);
CodecsAPI.register(CLIP, "CLP1".getBytes(StandardCharsets.US_ASCII), ClipDemuxer.class, ClipMuxer.class);
```

## 5. PlayerAPI sobre CodecsAPI

### 5.1 Reproductores

`FFDecoder` se disuelve (owner: los reproductores manejan Demuxer y decoders en sus hilos, con paridad al 100 %).
- `FFMediaPlayer` corre sus hilos de hoy sobre las piezas nuevas: demux (`demuxer.packet()` a las colas), video
  (`Decoder` → `FrameQueue` → engine), audio (`Decoder` → `Resampler` al `Pcm` del motor) y la pista de audio aparte
  con un segundo Demuxer.
- `TxMediaPlayer` hace streaming con un Demuxer de casa y su Decoder, con frames en texturas bajo
  `player.watertx.texturesBudget`. De un DDS sube el búfer directo (§5.2).

| `FFDecoder` hoy | En v3 |
|---|---|
| `URI` + `HttpHeaders`, `inputOptions`, `Host.cached(uri)` (`NetworkCache`) | sobrecarga interna `openDemuxer(URI, HttpHeaders)` para PlayerAPI |
| Pista de audio aparte por `URI` (`AudioChoice`, `Track`) | un segundo Demuxer, el reproductor sincroniza los dos |
| Pistas de audio por idioma (`audioStreams()`, `AudioStream`) | `MediaInfo.tracks()` con `language` |
| Decode por hardware (CUDA, QSV, D3D11VA, VAAPI...), bajado a RAM con `av_hwframe_transfer_data` | Decoder de FFmpeg, igual |
| Vulkan en el device del engine, frames que quedan en GPU (`Host.vulkan`, `Device`, libplacebo) | Decoder con destino de GPU que da `VirtualFrame` (`VkFrame`) |
| Seek con generaciones (`seek`, `floor`, `generation`), `hold`, `abort` | `Demuxer.seek` y `Decoder.flush`. Las generaciones son lógica del reproductor |
| Búfer por duración (`videoBuffered`, `holds`, `covers`), pistas dispersas, `demuxDied` | colas del reproductor (`PacketQueue` pasa a `api/player`) |
| HLS: `hls()` y relectura tras una pausa larga | Demuxer de FFmpeg |
| Negociación de audio con el motor (`Host.audio`, `Pcm`) | `Resampler` al `Pcm` del motor |
| Carátula (`videoCover`) | una pista de imagen en `MediaInfo` |
| `Host.duration`, `opened`, `failed` | `info()` y las excepciones de `openDemuxer` |
| Callback de interrupción (uno estático, JavaCPP enlaza 10 instancias por clase) | Demuxer de FFmpeg, el mismo callback estático |

### 5.2 BCn: mostrar y caché

Un DDS es un búfer directo, sin demultiplexar ni decodificar (owner 2026-12-25). La GPU muestrea los bloques BCn como
vienen en el archivo, y PlayerAPI lo usa como caché (owner):
- `CodecsAPI.decode(src)` lee la cabecera y el pie, y devuelve un `ImageData` cuyos `Frame` son trozos (`slice()`) del
  búfer de origen, con `format()` BC1, BC3 o BC7. Un `Path` se mapea. Solo un búfer del heap se copia, una vez, porque
  la GPU pide memoria directa.
- Abrirlo y mostrarlo nunca exige ISPC (owner 2026-12-25).
- No hay decoder por software. Un engine sin BCn (AWT, JavaFX) rechaza la imagen, y el `Resampler` y los encoders de
  otros formatos rechazan esos `Frame` con `UnsupportedFormatException`.

Codificar BCn sí exige los nativos ISPC, que solo proporciona WaterMedia: Binaries (owner 2026-12-24):
- Son el ISPC Texture Compressor y su pegamento JNI. Binaries los compila en su CI, los lleva en su jar y los instala al
  iniciar un cliente. `WaterMediaBinaries.pathOf(ISPC_ID)` da su carpeta, o `null` si no hay.
- No es configurable: ni opción en `watermedia.toml`, ni carpeta propia como `codecs.ffmpeg.customPath`, ni un encoder
  de reemplazo en Java. `register` tampoco los suple, porque BC1, BC3 y BC7 son nombres de casa y nada se sobreescribe
  (§3.3).
- No dependen de FFmpeg: con `codecs.ffmpeg.disable` siguen disponibles.
- Sin ellos (Binaries ausente, un jar compilado sin los nativos, una instalación fallida o un sistema que bloquea la
  librería) `Muldex.DDS.encoders()` sale vacía, escribir un DDS da `UnsupportedFormatException` y PlayerAPI no guarda
  caché BCn, así que trabaja como hoy con texturas BGRA. El log lo dice una vez.

| Pieza | Qué hace | Hoy |
|---|---|---|
| Leer un DDS | cabecera DX10, los bloques tal cual y el pie `WMTC` con los delays de una animación | `BcReader` y `DdsHeader`, con una copia siempre |
| Encoder BC1, BC3, BC7 | `Frame` → bloques con ISPC. Completa los lados a múltiplos de 4 repitiendo el borde (`ReplicateBorders`) | nativos y bindings (`natives/ispc/ISPC`) listos, falta el `Encoder` |
| Escribir un DDS | `DdsMuxer`: cabecera, bloques y `WMTC` | no existe |
| Mostrar | un engine que soporta el formato sube el búfer tal cual (`glCompressedTexSubImage2D`, `VK_FORMAT_BC*`) | `GFXEngine.supports` rechaza todo BCn (`TODO.md`) |
| Caché | primera vez: decoder de origen, se muestra, y el encoder BCn guarda un DDS con `WMTC` en segundo plano. Siguiente vez: el DDS se mapea y su búfer va a la GPU, sin decodificar ni reducir el GIF o WebP. Solo con un engine que soporta BCn | no existe |

- El más óptimo primero (owner: menor espacio y rápido). BC1 ocupa medio byte por píxel y es el más rápido de
  codificar, pero el de ISPC ignora el alfa. BC3 ocupa un byte, es rápido y lleva alfa completo. BC7 ocupa lo mismo que
  BC3 con mejor calidad, pero es el más lento.
- PlayerAPI elige por fuente: BC1 sin píxeles transparentes (`Track.alpha` falso), BC3 con ellos. Un GIF con fondo
  transparente va en BC3, porque el BC1 de ISPC no escribe el alfa de un bit. BC7 queda para quien lo pida.
- Medido el 2026-12-25 en un hilo (Ryzen 7 2700X) con `textures/banner.png` de 3000x480, decodificado por la GPU:

  | Codec | Calidad | Velocidad | Un frame 1080p |
  |---|--:|--:|--:|
  | BC1 | 43.4 dB | 296 Mpx/s | 7 ms |
  | BC3 | 44.6 dB | 240 Mpx/s | 9 ms |
  | BC7 `ultrafast` (sin alfa) | 49.8 dB | 32 Mpx/s | 65 ms |
  | BC7 `alpha_ultrafast` | 50.9 dB | 6 Mpx/s | 346 ms |
- VRAM: contra 4 bytes de BGRA, bajo `player.watertx.texturesBudget` caben 8 veces más frames con BC1 y 4 veces más con
  BC3.
- La clave de la caché lleva fuente, tamaño de salida y codec (owner). Un cambio de LOD en caliente cambia el tamaño y
  falla la caché.
- Sale `BcReader` como clase especial, y `CodecsAPI` y `TxMediaPlayer` dejan de ignorar DDS.

### 5.3 Miniaturas

- Son de PlayerAPI (owner 2026-12-15). Las arma con piezas de CodecsAPI: Demuxer por `URI`, seek al 10 %, solo
  keyframes, un Decoder de un hilo y el Resampler directo al tamaño pedido. Una imagen usa su Demuxer de casa y el
  Resampler.
- Con la caché BCn una animación ya vista no se decodifica de nuevo.
- La reducción de JPEG desde la DCT (§8) sirve aquí.

### 5.4 Hosts que manejan su propio tiempo

Cualquier programa que dibuja un reproductor dentro de su escena y maneja su propio tiempo: un editor de video con
línea de tiempo, un render offline que exporta a 60 fps aunque cada frame tarde 200 ms en dibujarse, o una repetición
que se pausa, acelera o salta atrás. WATERMeDIA no depende de Minecraft, así que las soluciones son para cualquier host.
ReplayMod fue solo el caso que lo mostró (Anexo B).

Hoy:
- `MediaPlayer` avanza con el reloj de pared (`nowMs()`, `MediaPlayer.java:1016`). El modo seguidor corrige pasada la
  tolerancia (1 s por defecto) con un seek, sin ajustar velocidad.
- `FFMediaPlayer` descarta los frames atrasados más de 5 duraciones de frame (`MasterClock.java:407`) y nunca espera al
  host.

Con v3:
- Render offline exacto: no necesita PlayerAPI. El host abre un `Demuxer`, llama `seek(t)` una vez y `frame()` por cada
  frame de salida, en su hilo. Nada se descarta y cada frame cae en su tiempo. Una fuente remota (URL o plataforma)
  necesitaría `openDemuxer(URI, HttpHeaders)`, que hoy es interno.
- Tiempo del host en vivo (pausa, velocidad, saltos atrás): el reproductor tendría que seguir el reloj del host en lugar
  del reloj de pared. Pregunta en §9.
- Silencio durante un render: el host ya baja el volumen de cada reproductor con la API actual.

## 6. Migración

| Hoy | Destino |
|---|---|
| `Container` (enum) | `Muldex` (clase con constantes) |
| `VideoCodec`, `AudioCodec` | constantes `String` de `Codec` |
| `CodecsAPI.reader(...)`, `ImageReader` | `CodecsAPI.openDemuxer(...)`, cada lector partido en Demuxer y Decoder |
| `ImageReader.hasNext()` / `next()` → `ByteBuffer` | `frame()` → `Frame`, `null` al final |
| `ImageReader.reset()` | `seek(0)` |
| `ImageReader.scan()`, `width()`, `frameCount()`, `name()`... | `info()` |
| `ImageData.Scan`, `FFTranscoder.Info/VideoInfo/AudioInfo`, `FFDecoder.AudioStream` | `MediaInfo` |
| `ImageMetadata`, `CodecsAPI.METAKEY_*` | `MediaMetadata` y sus constantes |
| `ReaderFilter`, `DownscaleFilter`, `ReaderFilter.Frame` | `Resampler`, `Frame` |
| `BcReader`, `BcReader.Block`, `common/dds` | `CodecsAPI.decode(...)`, `Frame` en BC1, BC3 o BC7, y `dds/` |
| `CodecsAPI.encoder(...)`, `Encoder`, `FFEncoder` | `CodecsAPI.openMuxer(...)`, `ffmpeg/FFMuxer` y un `Encoder` por pista |
| `Encoder.Video`, `Encoder.Audio` | `muxer.video(...)`, `muxer.audio(...)` y `Encoding` |
| `Encoder.video(frame, ptsUs)` | `muxer.frame(IFrame)` |
| `PngEncoder`, `GifEncoder`, `AnimationEncoder` | `png/` y `gif/`: Muxer y Encoder |
| `FFTranscoder` + `Job`, `FFTranscoder.Video/Audio` | `Transmuxer` y `Encoding` |
| `FFTranscoder.Effort` (3 niveles) | `Encoding.Effort` (10 niveles) |
| `readers/`, `common/png`, `common/gif` | un paquete por formato: `png/`, `gif/`, `webp/`, `jpeg/`, `netpbm/`, `svg/` |
| `FFDecoder` | `ffmpeg/FFDemuxer` y `ffmpeg/FFDecoder`, con los hilos en `FFMediaPlayer` |
| `FrameQueue`, `PacketQueue` | `api/player` |
| `Placebo` | `ffmpeg/Placebo` |

Consumidores a adaptar: `FFMediaPlayer`, `TxMediaPlayer` (lector, filtros, `copyTo`), `VKEngine` (lee `VkFrame` en vez
de `AVVkFrame`), `MRL.sniffType`, `MediaDownloader` y `DownloadDialog` de la app, los docs en 6 idiomas con su wiki, y
`ApiGuideExample`.

## 7. Fases

1. Nombres y portadores: `Codec`, `Muldex`, `Packet`, `IFrame`, `Frame`, `VirtualFrame`, `Samples`, `MediaInfo`,
   `MediaMetadata`, `Encoding`.
2. Fuentes: capa de fuente y AVIO propio (`FFSource`).
3. Demux y decode: formatos de casa partidos en Demuxer y Decoder, DDS como búfer directo, `FFDemuxer` y `FFDecoder`,
   `probe`.
4. Mux y encode: Muxer PNG, GIF y DDS (Encoder BCn sobre los nativos ISPC), `FFMuxer` con pistas declaradas,
   `Encoding` y `abort()`, `Transmuxer`.
5. `Resampler` de casa y de FFmpeg.
6. Registro de codecs y de formatos.
7. Reproductores sobre las piezas nuevas con paridad completa: `FFMediaPlayer`, `TxMediaPlayer`, `VirtualFrame` en
   `VKEngine`, BCn en los engines, caché BCn y miniaturas.
8. Docs en 6 idiomas, wiki, `ApiGuideExample`, CODE-MAP §6, y `CodecsAPI` sale de la lista experimental.

Aparte, en curso desde el 2026-12-16: que el usuario use su propio FFmpeg (GPL o no) con el pegamento de Binaries, sin
compilar JNI. Lo lleva un agente.

## 8. Ideas sueltas

- `byte[] CodecsAPI.encode(muldex, image)`: encode a memoria, para mandar imágenes por red.
- Muxer con hilo propio y cola acotada, para no frenar el hilo de render (ReplayMod #6).
- `OutputStream` en vivo: MKV, MPEG-TS o MP4 fragmentado directo al stream, sin temporal.
- Salida nativa YUV y de 10, 12 o 16 bits en `Frame`. Necesita matriz y rango junto al frame, y `Colorimetry` vive en
  `api/player` (inferencia mía, no regla).
- Varias pistas del mismo tipo en un Muxer (audio en varios idiomas).
- Transmuxer con cambio de tamaño.
- `VirtualFrame` para hardware sin Vulkan (D3D11, CUDA), sin bajar a RAM.
- Demuxer de solo keyframes, para recorrer un video largo rápido.
- Subtítulos como texto (`MediaType.SUBTITLES` ya existe), carátula adjunta, forma de onda.
- Codecs de video con alfa o sin pérdida: FFV1 en MKV, ProRes 4444, VP9 `yuva420p`.
- Secuencias de imágenes: `encode` por frame a una carpeta. EXR y un `PixelFormat` float esperan su codec (NOTEPAD).
- JPEG a 1/2, 1/4 y 1/8 de tamaño desde la DCT, para miniaturas sin decodificar completo.
- KTX 2 como segundo formato de búfer directo (está en el NOTEPAD).

## 9. Preguntas

**Muxer**
- Lados impares. En 4:2:0 el color se guarda a la mitad de resolución, así que ancho y alto deben ser pares, y
  `FFEncoder` elige 4:2:0 cada vez que el codec lo ofrece. Ejemplo: grabar una ventana de 1281x721. Hoy `FFEncoder`
  (`FFEncoder.java:239`) y `FFTranscoder` (`:485`) codifican 1282x722 y el escalador estira los 1281 píxeles a 1282,
  una deformación del 0.08 %. Con pistas declaradas la decisión se toma en `muxer.video(1281, 721, ...)`:
  - a) Estirar, como hoy.
  - b) Recortar a 1280x720: se pierde una columna y una fila.
  - c) Rellenar a 1282x722 repitiendo el borde: la imagen queda exacta y sobra un píxel por lado impar.
  - d) Rechazar con `IllegalArgumentException` y que el llamador elija.

  ReplayMod rechaza los tamaños impares en su interfaz. Recomiendo c. ¿Cuál?

**PlayerAPI**
- `MediaPlayer` avanza con el reloj de pared, y un host no tiene forma de decirle "ahora es el segundo 12 y vas a
  velocidad 0.5". ¿Entra `MediaPlayer.clock(LongSupplier timeMs)`? El reproductor seguiría ese tiempo: pausa si no
  avanza, busca si salta atrás, y la velocidad sale de la diferencia. Sirve a editores, repeticiones y cualquier host
  con línea de tiempo (§5.4).

## 10. Decisiones del owner

| Fecha | Tema | Decisión | Dónde |
|---|---|---|---|
| 2026-12-08 | Registro | Entra. La idea descartada era por el estado experimental, no una regla absoluta | §3.3 |
| 2026-12-08 | APS | No se implementa hasta que su spec esté listo | §3.2 |
| 2026-12-08 | FFmpeg e imágenes | FFmpeg jamás decodifica imágenes, WATERMeDIA suple esos codecs | §3.3 |
| 2026-12-15 | Codecs | Procesadores de datos sin división por audio o video, nombres `String` compartidos por registro y formato | §3.3 |
| 2026-12-15 | Mux y demux | El componente que faltaba. La salida es la entrada al revés, y el remux igual | §2 |
| 2026-12-15 | Decoder | Espejo del Encoder, sin división | §3.3 |
| 2026-12-15 | Fallback | Varios codecs por preferencia, salta los no disponibles, y el formato lanza si no lleva uno | §3.5 |
| 2026-12-15 | Disponibles | El formato lista solo los codecs disponibles | §3.2 |
| 2026-12-15 | Reproductores | Manejan Demuxer y decoders en sus hilos, con paridad al 100 % | §5.1 |
| 2026-12-15 | Resamplers | De casa o de FFmpeg | §3.7 |
| 2026-12-15 | Miniaturas | Son de PlayerAPI | §5.3 |
| 2026-12-15 | BCn | Un codec más, no especial | §5.2 |
| 2026-12-16 | Muldex | Clase con constantes. "Muldex" es un término real | §3.2 |
| 2026-12-16 | Registro | Por sentido, `(name, kind, decoder, encoder)`, y nada se sobreescribe | §3.3 |
| 2026-12-16 | Pistas | Declaradas. Un Muldex con video exige video | §3.5 |
| 2026-12-16 | Tiempo | Todo en ms | §3.9 |
| 2026-12-16 | GPU | `VirtualFrame extends IFrame`, descargable pero pensado para que la GPU mire donde está | §3.9 |
| 2026-12-16 | BCn | Codec en `api/codecs` que PlayerAPI usa como caché. El más óptimo primero. Tamaño de salida en la clave | §5.2 |
| 2026-12-16 | Nombre | `Transmuxer` | §3.6 |
| 2026-12-16 | Lossless | Entra, así el usuario puede poner su FFmpeg GPL | §3.8 |
| 2026-12-16 | Effort | Paridad con los niveles disponibles | §3.8 |
| 2026-12-16 | Layout | Óptimo por defecto | §3.4 |
| 2026-12-16 | Propiedad | Cerrar algo cierra su dato de entrada, y los búferes solo se sueltan | §3.11 |
| 2026-12-16 | Agnóstico | WATERMeDIA no depende de Minecraft, las soluciones son para cualquier host | §5.4 |
| 2026-12-24 | BCn | Codificar exige los binarios ISPC. Solo los da WaterMedia: Binaries, no es configurable | §5.2 |
| 2026-12-25 | DDS | Abrirlo no exige ISPC. Formato sin demultiplexar ni decodificar: búfer directo | §5.2 |

Interpretaciones mías, a confirmar:
- "El más óptimo" en BCn: BC1 sin transparencia, BC3 con ella, BC7 solo a pedido.
- "Búfer directo" en DDS: `decode` devuelve los bloques sin copiarlos, `openDemuxer` lo rechaza, y sin decoder por
  software un engine que no soporta BCn no lo muestra.
- "Paridad con los niveles disponibles": los 10 nombres de x264, repartidos en la escala de cada encoder.
- "Layout óptimo": el que el decoder entrega sin convertir, BGRA en color y GRAY en un JPEG gris (como hoy).
- "Cerrarlo cierra su dato": también en los verbos de un tiro, `sniff` incluido.
- `register` recibe `null` en el sentido que el codec o el formato no tiene.
- `ImageMetadata` pasa a `MediaMetadata` porque ya no es solo de imágenes.

Restricciones de Java (probado con javac, 2026-12-15):
- `WEBM(VP8, VP9)` con las constantes en el propio enum da "illegal forward reference". Por eso viven en `Codec`.
- `PNG(PNG)` da "self-reference in initializer". Por eso `Codec.PNG`, que con `Muldex` como clase sigue igual.
- Dos sobrecargas `register(String, Class<? extends Decoder>)` y `register(String, Class<? extends Encoder>)` dan
  "name clash" por erasure. Tu forma, con las dos clases en una llamada, no choca.

Sin choque con CODE-MAP: no se agregan flags a `Muldex` (idea descartada), `api/codecs` sigue sin importar `api/player`,
y las piezas de chunks PNG y bloques GIF quedan completas.

## Anexo A: diagnóstico e inventario de hoy (2026-12-08)

### A.1 Diagnóstico por precepto

| # | Precepto | Lo que hace el código hoy |
|---|---|---|
| 1 | A prueba de tontos | `CodecsAPI.encoder(Container.PNG, file, new Encoder.Video(VideoCodec.PNG, 512, 512, RGBA, 1), null)`: el formato va dos veces, una imagen fija pide fps y sobra un `null`. `ImageReader.next()` devuelve un búfer que el lector reutiliza. `decode()` entrega GRAY solo para un JPEG gris. `ImageData` trae arreglos paralelos (`frames[]`, `delays[]`). |
| 2 | A prueba de modelos sencillos | Tres formas de iterar: `ImageReader.hasNext()/next()` (lanza al final), `BcReader.next()` (null al final), `FrameQueue.peek()/next()`. `Encoder.video` pide microsegundos, el resto usa milisegundos. `decode(InputStream)` deja el stream abierto, `encoder(OutputStream)` lo cierra. `sniff` dice IMAGE para formatos sin lector (BMP, TIFF, AVIF...). |
| 3 | Abstracción | No existe un tipo `Codec`. `VideoCodec.PNG` y `VideoCodec.GIF` son "video". Tres descripciones de pista (`ImageData.Scan`, `FFTranscoder.VideoInfo/AudioInfo`, `FFDecoder.AudioStream`), dos `Video` de encode (`Encoder.Video`, `FFTranscoder.Video`). `BcReader` no es un `ImageReader`. `ImageMetadata` solo sirve a imágenes. Ningún tipo separa formato (mux/demux) de codec. |
| 4 | Todos los codecs | Decode público: 6 formatos de imagen. Encode: 6 codecs de video y 5 de audio en enums cerrados. FFmpeg decodifica todo lo demás, pero solo detrás de `FFDecoder` (pide un `Host` de 6 callbacks, solo `URI`, entrega `AVFrame`). |
| 5 | Registro | No existe. |
| 6 | Sugar | `EnumSet.of(...)` y `EnumSet.noneOf(...)` en cada constante de `Container`. Más de 50 firmas `byte[]` con un `if` cada una en `sniff`. 21 `METAKEY_*` en la fachada. |
| 7 | Casos de uso | Reproductor: cubierto (interno). Recode: `FFTranscoder` interno, `URI` a `Path`. Grabación: `FFEncoder` solo software y en el hilo que llama. Frames de un video, audio a PCM y probe: no existen en la API pública. |
| 8 | Entradas | `byte[]`, `ByteBuffer` e `InputStream` solo para imágenes. FFmpeg solo recibe `URI`. |

### A.2 Entradas: fuente codificada (demux, probe, transmux)

| Entrada | Hoy | Posible | Nota |
|---|---|---|---|
| `byte[]` | `decode` | todos los verbos | `ByteBuffer.wrap` |
| `ByteBuffer` (heap, directo, mapeado) | `decode`, `reader`, `sniff`, `BcReader`, `PngChunk.read` | todos los verbos | con seek, sin copia. Tope de 2 GiB |
| `InputStream` | `decode` (lee todo, tope 512 MiB), `sniff` (4096 bytes), `PngChunk.read` | todos los verbos | sin seek |
| `Path` | no | todos los verbos | FFmpeg lo abre nativo, sin tope de 2 GiB |
| `URI` + `HttpHeaders` | `FFDecoder`, `FFTranscoder.Job`, `FFTranscoder.probe` (internos) | interno para PlayerAPI (reproductores y miniaturas) | http(s), file, hls, dash, rtmp, rtsp, udp, rtp |
| `Track` (audio separado por `URI`) | `FFDecoder.AudioChoice`, `FFTranscoder.Job.track` | interno | lo sirven las plataformas |
| `SeekableByteChannel` / `FileChannel` | no | opcional | seek genérico sin cargar a memoria |
| `MRL.Source` | solo reproductores | no | `api/codecs` nunca importa `api/player` (CODE-MAP §1) |

### A.3 Entradas: datos crudos (mux)

| Entrada | Hoy | Posible |
|---|---|---|
| Píxeles `ByteBuffer` + `PixelFormat` + ancho/alto | `Encoder.video(frame, ptsUs)`: 8 bits, todo layout crudo en FFmpeg (GRAY, RGB, RGBA, BGRA, YUYV, UYVY, NV12, NV21, YUV420P/422P/444P, YUVA420P/422P/444P). PNG y GIF: RGBA, BGRA, RGB, GRAY | `Frame` (con o sin tiempo), `ImageData` completo, `int[]` ARGB, 10/12/16 bits |
| PCM `ByteBuffer` + `SampleType` | `Encoder.audio(samples)`: U8, S16, S32, FLT, DBL, 1 a 8 canales, 4 000 a 384 000 Hz, intercalado | `Samples` (con su tiempo) |
| Paquetes comprimidos | no (solo dentro de `FFTranscoder`) | `Packet` para remux a mano |
| Tiempo | `ptsUs` creciente por frame, el audio corre desde cero | sin tiempo (frame N en N / fps), o `timeMs` |

### A.4 Entradas: parámetros

| Parámetro | Hoy |
|---|---|
| Layout pedido al decodificar | `PixelFormat` BGRA, RGBA o GRAY (null = el del lector) |
| Filtros | `ReaderFilter`, `DownscaleFilter(scale \| w, h \| w, h, scale)` |
| Formato de salida | `Container`: PNG, GIF (casa), MP4, MOV, MKV, WEBM, OGG, MP3, M4A (FFmpeg). WEBP, JPEG, NETPBM, SVG solo decode |
| Codecs | `VideoCodec`: PNG, GIF, H264, HEVC, AV1, VP8, VP9, PRORES. `AudioCodec`: PCM, OPUS, AAC, MP3, FLAC |
| Pista de video (encode) | `Encoder.Video(codec, width, height, format, fps 1..1000, quality 0..100, repeat)` |
| Pista de audio (encode) | `Encoder.Audio(codec, sampleRate, channels, type, bitrate)` |
| Recode | `FFTranscoder.Video(codec o null = copiar, bitrate, fps, effort, hardware)`, `Audio(codec o null, bitrate)`, `Effort {FAST, BALANCED, BEST}`, título, autor |
| Elección de audio | `FFDecoder.AudioChoice(tracks, track, stream, language)` |
| Seek | `FFDecoder.seek(targetMs, precise)`, `ImageReader.reset()` |
| Config | `codecs.maxImageSourceSize`, `codecs.png.*`, `codecs.svg.maxSize`, `codecs.vp8.brokenTokens`, `codecs.ffmpeg.{disable, customPath, hardwareAccel, cache, cacheMaxResponse, analyzeDuration, probeSize}` |

### A.5 Salidas: datos decodificados

| Salida | Hoy | Posible |
|---|---|---|
| Todas las imágenes | `ImageData(frames[], format, width, height, delays[], duration, repeat)` | `ImageData` hecho de `Frame` |
| Una imagen | `ByteBuffer` de `ImageReader.next()` (reutilizado) + `delay()`, copia parcial con `copyTo(dst, since)` | `Frame` propio del llamador |
| Bloques comprimidos | `BcReader.Block(blocks, delayMs)`: BC1, BC3, BC7 | `Frame` en BC1, BC3 o BC7 sobre el búfer de origen (§5.2) |
| Video | `AVFrame` en `FrameQueue.Slot` (interno). Vulkan: el frame queda en GPU | `Frame` en BGRA, RGBA, RGB, GRAY, o `VirtualFrame` |
| Audio | PCM convertido al `Pcm(type, channels)` del motor (interno) | `Samples` |
| Paquetes | `AVPacket` en `PacketQueue` (interno) | `Packet` |
| Miniatura | no | PlayerAPI (§5.3) |
| Otros | no | carátula adjunta, subtítulos como texto, forma de onda |

### A.6 Salidas: información

| Salida | Hoy | Posible |
|---|---|---|
| Tipo | `MediaType` de `sniff` (IMAGE, VIDEO, AUDIO, SUBTITLES, UNKNOWN) | igual, más los formatos registrados |
| Forma de una animación | `ImageData.Scan(frameCount, delays, duration, repeat)`, y en el lector `width`, `height`, `pixelFormat`, `averageFps`, `variableFrameRate`, `name` | un solo `MediaInfo` |
| Pistas de un medio | `FFTranscoder.Info(durationMs, VideoInfo(codec, name, width, height, fps, bitrate), AudioInfo(codec, name, sampleRate, channels, bitrate))` (interno) | `MediaInfo.Track` |
| Metadata | `ImageMetadata`: title, description, authors, copyright, comments, creationTime, software, source y `values()` (ICC, EXIF, XMP, orientación, loop, 15 claves PNG, extensiones GIF) | `MediaMetadata` para audio y video (álbum, género, idioma, rotación) |
| Estado | `ffmpegLoaded()`, `ffmpegError()`, `vulkanDecode()` | `Muldex.decoders()`, `Muldex.encoders()`: lo disponible en esta instalación |

### A.7 Salidas: datos codificados y errores

| Salida | Hoy | Posible |
|---|---|---|
| Archivo `Path` | PNG/APNG, GIF directo. FFmpeg escribe `<file>.part` y renombra | igual |
| `OutputStream` | casa: directo. FFmpeg: archivo temporal copiado al cerrar | directo en formatos que no parchan cabecera (MKV, TS, MP4 fragmentado) |
| Memoria | no | `byte[]` (mandar una imagen por red) |
| Remux | `FFTranscoder.run()` a `Path`, `progress()` 0..1, `cancel()` | también a `OutputStream` |
| Piezas | records de chunks PNG y bloques GIF (`toBytes()`, `toChunk()`) | igual, se quedan completos (CODE-MAP §1) |

Errores de hoy: `CodecException` (datos rotos o sobre presupuesto), `UnsupportedFormatException` (válido pero no
soportado), `IOException` (FFmpeg o disco), `IllegalArgumentException` / `IllegalStateException` (mal uso),
`NoSuchElementException` (fin de `next()`).

## Anexo B: ReplayMod en CodecsAPI (2026-12-13)

Otra sesión cambió el encoder por CLI de FFmpeg de ReplayMod por `CodecsAPI.encoder` (borrador en 1.18.2, revertido).
ReplayMod no adopta WATERMeDIA (B.3) y queda como referencia. Cada fila está verificada contra el código de los dos
repos. "Confirma" = la propuesta ya lo tenía.

### B.1 Codificación

| # | Lo que hace WATERMeDIA hoy | Lo que hace ReplayMod | En la propuesta |
|---|---|---|---|
| 1 | `Encoder.Video` solo recibe `quality` (CRF) | Presets "Custom Bitrate" con `-b:v %BITRATE%` (`RenderSettings.java:64`) | Confirma `Encoding.bitrate` (§3.8) |
| 2 | Quality 100 es CRF 12 en x264 y `FFEncoder` elige 4:2:0 cada vez que el codec lo ofrece | "MKV - Lossless" usa `-qp 0` sin `pix_fmt`, FFmpeg elige 4:4:4 desde BGRA (`:70`) | `Encoding.lossless` (§3.8). ⚠ Los nativos LGPL usan OpenH264, que no tiene CRF ni lossless |
| 3 | Un solo tamaño de entrada y salida. El escalador ya va de un tamaño a otro con `SWS_BILINEAR` | Antialiasing a 2x, 4x y 8x reducido con `-filter:v scale` (`:306`) | Tamaño declarado en `muxer.video(...)` con `SWS_AREA` en factores enteros (§3.5, §3.7) |
| 4 | x264 fijo en `veryfast` | `ultrafast` (Potato, Lossless), `medium` (Custom Bitrate), `slow` (YouTube) | `Encoding.Effort` de 10 niveles (§3.8) |
| 5 | `video(frame, ptsUs)` pasa µs a ticks de 90 kHz | El tiempo es el índice del frame (`VideoRenderer.java:812`) | Confirma `Frame.of(...)` sin tiempo, frame N en N / fps (§3.5) |
| 6 | Codifica en el hilo que llama | FFmpeg en otro proceso, el pool reserva un núcleo para él (`Pipeline.java:49`). Renders 4K/8K 360 | Muxer con hilo propio (§8) y `Encoding.hardware` |
| 7 | `close()` sin frames borra el `.part` y lanza `IllegalStateException`. Cancelar a mitad deja un archivo válido y truncado | `FFmpegWriter.abort()` y errores ignorados tras abortar | `muxer.abort()` (§3.5) |
| 8 | Un lado impar crece un píxel y el escalador estira la imagen | La interfaz rechaza tamaños impares en presets yuv420 (`GuiRenderSettings.java:445`) | Pregunta en §9 |
| 9 | `Encoder` no escribe tags. `FFTranscoder` escribe título y autor | Inyecta metadata 360 y estéreo en el MP4 tras codificar (`MetadataInjector.java:61`) | `Encoding.metadata` (§3.8) |
| 10 | Nada pregunta si esta instalación codifica X | Apagaría presets: nativos LGPL sin x264, Binaries ausente | Confirma `Muldex.encoders()` (§3.2), pedido también por el owner |
| 11 | `Container.PNG` escribe una imagen o APNG. Sin EXR ni `PixelFormat` float | Secuencias PNG (`PNGWriter.java:64`) y EXR float con capa de profundidad (`EXRWriter.java`) | Idea en §8. EXR ya está en el NOTEPAD |
| 12 | Ningún codec de video con alfa en `Container` | "Include alpha" solo en PNG y EXR | `Encoding.alpha` (§3.8), codecs en §8 |
| 13 | `FFTranscoder.Video` recibe `bitrate` y `Effort`, sin quality | Re-encode de YouTube: `-preset slow -crf 16` (`YoutubeUploader.java:44`) | `Transmuxer` con el mismo `Encoding` (§3.6) |

Funcionó tal cual: búferes directos BGRA de la lectura de GL sin copia, MP4 con faststart y renombre del `.part`, y
`FFTranscoder` con una `URI` `file:`.

Correcciones a la evidencia recibida (fuente entre paréntesis):
- #3: `SWS_BILINEAR` no produce aliasing al reducir. libswscale ensancha el filtro con el factor
  (`filterSize = 1 + sizeFactor * srcW / dstW`, `libswscale/utils.c:308`), así que a 1/8 suaviza de más. `SWS_AREA`
  da el promedio exacto que espera el supersampling.
- #5: a 60 fps con µs truncados los saltos quedan en 1499, 1500 y 1501 ticks (cálculo sobre `FFEncoder.java:168`).
- #8: recortar con metadata no da un lado impar en 4:2:0. H.264 y HEVC recortan en unidades de 2 píxeles en 4:2:0
  (inferencia mía desde las specs: `CropUnitX = SubWidthC`).
- #9: el muxer de MP4 lee 360 y estéreo de `codecpar->coded_side_data` del stream, no de los frames, y en modo MP4 pide
  `strict_std_compliance` en `unofficial` (`libavformat/movenc.c:3259-3273`). MKV los lee igual.

### B.2 Reproductores dentro de un replay o un render (base de §5.4)

| # | Lo que hace WATERMeDIA hoy | Lo que hace ReplayMod |
|---|---|---|
| 14 | Los reproductores avanzan con `nowMs()` (`MediaPlayer.java:1016`). El modo seguidor corrige con `seekQuick` pasada la tolerancia (1 s por defecto, `tolerance(ms)` la cambia), sin ajustar velocidad | El host maneja el tiempo: velocidad 0..N, pausa y saltos atrás que reinician el mundo (`FullReplaySender.java:1039`) |
| 15 | `FFMediaPlayer` descarta frames atrasados más de `skipThresholdMs` (5 duraciones de frame, `MasterClock.java:407`) y nunca hace esperar al render | Un render avanza 1 / fps de juego por frame de salida sin importar el reloj de pared. Enciende FREX "Flawless Frames" en cada render |
| 16 | El audio de `ALEngine` no sigue las categorías de sonido de Minecraft | Silencia todas las categorías menos MASTER durante el render (`VideoRenderer.java:394`) |

FREX y las categorías de sonido son de Minecraft, así que no entran al core. §5.4 cubre lo mismo para cualquier host.

### B.3 Adopción (por qué ReplayMod declinó)

- #17: al publicar, `gradle/common.gradle:70` escribe en el `fabric.mod.json` del core cada versión de
  `minecraftversions` como coincidencia exacta (1.18.2, 1.19.2, 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2 y 26.3). Fabric no
  carga WATERMeDIA en ninguna otra, por ejemplo 1.20.4. ReplayMod publica unas 37 versiones, así que ni como
  dependencia opcional encaja. CODE-MAP §4 marca la coincidencia exacta del core como deliberada, así que no lo
  pregunto.
- #18: WATERMeDIA pide Java 17 y Minecraft 1.18.2. El código principal de ReplayMod es 1.16.4 en Java 8 y soporta de
  1.8.9 a 1.17.1, así que mantendría dos encoders.
- #19: el Javadoc de `CodecsAPI` dice que `encoder` es experimental y que los mods no lo usen aún (`CodecsAPI.java:57`).
  La licencia DPS (no comercial) junto a la GPL-3.0 de ReplayMod es una pregunta que upstream haría. No es consejo legal.

## Anexo C: observaciones y respuestas del owner, textuales

### 2026-12-15, sobre la v1

Sobre el mapa de tipos (v1 §3.1):

> J-RAP: Los codecs no pueden ser distintos por si es audio o video, VP8 y VP9 se pueden usar en WEBM, y VP8 se usa en WEBP, los codecs son procesadores de datos.
> Lo mejor es CodecsAPI.register(String "VP8L", Class<? extends Codec.class> VP8LCodec.class), registrar codecs por clase
> Los containers son los que van listar los nombres de los codecs, se guardan en constantes String para usarse en el registry y en el Container
> El container en su constructor pide Container(...String validCodecs) de modo en que se puedan registrar como `WEBM(VP8, VP9, AV1, AV2)` (sugar sintax)
> Decoder (Abstract): en esencia no me gusta, El diseño NO es consistente con Encoder, por que dividir decoder en audio y video pero en cambio encoder es un solo paquete?
> Multiplexacion y Demultiplexacion: es el componente faltante, en lugar de container llamarlo Muldex
> El proceso puede ser
> var muxer = CodecsAPI.openMuxer(Muldex.WEBP, Framerate, OutputStream, Path) (Returns WebPMuxer)
> muxer.encoder("VP8L") // LOSSLESS DEFAULT
> muxer.encoder("AV2", "AV1", "VP9", "VP8", "FLAC") // SI FUERA WEBM, definir multiples codecs soportados se consideran "fallback", si no hay codecs de audio, no sale audio, si no hay codec de video, no hay video(? arrojar una excepcion por que no tiene sentido), si uno de los codecs no esta disponible salta al siguiente, podria quedar mejor si el Muldex devuelve los codecs soportados disponibles en lugar de todos los codecs soportados (incluyendo no disponibles)
> muxer.frame(Frame) // Primer frame
> muxer.samples(Samples)
> muxer.frame(Frame) // Segundo frame
> var demuxer = CodecsAPI.openDemuxer(Muldex.WEBP, InputStream|ByteBuffer);
> demuxer.frame() // Frame
> demuxer.sample() // Sample
> Lo mismo para Remux
> La consistencia es clave, el camino de salida tiene que ser "igual" al de entrada pero a la inversa, no aprendes dos caminos, si no el mismo alreves.
> Todo lo gestionaria el creador, FFMediaPlayer y TxMediaPlayer deben manejar los Demuxer/Muxer en sus hilos, decoder de audio en sus hilos y decoder de video en sus hilos.
> Otra opcion es en lugar de muxer.frame() sean los muldex providers de codecs, si el codec pide/recibe datos le pide a su muldex que le provea/los procese
> Ciertamente, el rewrite implica una paridad al 100% y una capa de abstraccion muchisimo mas endulzada para decodificar/codificar audio y video e imagenes siguiendo una misma ruta.
> Tambien hay que considerar los resamples (hechos en casa o nativos de FFMPEG)

Sobre la fachada (v1 §3.2):

> J-RAP: descartado thumbnail de CodecsAPI, eso lo debe proveer PlayersAPI, los thumbnails son propio de players, CodecsAPI solo codifica, cada cosa su scope.

Sobre `Container` (v1 §3.4):

> J-RAP: complementando al inicio, separar los codecs no es eficiente
> El multiplexor valida si el codec ingresado es (en WEBM) VP8, VP9. AV1 o AV2 como parte de su implementación (arrojando una excepcion si el codec no es soportado)

Por chat, el mismo día:

> Tambien considera a BCn en la propuesta, no como un "codec especial" si no como un codec mas del monton, implementado por PlayerAPI (decoder + display + encoder) y hotload de la cache usando el decoder bcn

Por chat, el 2026-12-15 tras la v2: tus ejemplos eran ilustrativos de sintaxis (FLAC en WEBM fue el primer codec de
audio que vino a la mente), y "Muldex" es un término real, poco popular.

### 2026-12-16, respuestas a las preguntas de la v2

Pregunta resumida, y tu respuesta tal cual.

- Muldex es un enum y un mod no le agrega constantes. ¿Abrir un formato registrado por nombre o volver `Muldex` una
  clase con constantes?
  > Clase con constantes
- ¿`register` con una clase por sentido o una sola con los dos? ¿Se mantiene la excepción al registrar sobre un nombre
  de casa?
  > Recibe por sentidos, ("name", kind, decoder.class, encoder.class), y si, la excepcion se mantiene, no se permite sobre-escribir registros
- ¿La primera entrada define la pista, o pistas declaradas al abrir?
  > Pistas declaradas
- ¿`encoder(...)` sin nombres de video da un archivo de solo audio?
  > No, si el muxer es video y audio, pero no hay video entonces es invalido, debe ser video sin audio o video con audio.
- ¿`Packet` en µs y `Frame`/`Samples` en ms, o todo en una unidad?
  > todo en una, ms.
- ¿Frames de GPU por un enganche interno solo para PlayerAPI?
  > VirtualFrame extends IFrame (frame de gpu o virtual almacenado en otro lado, descargable (no recomedable) pero optimo para apuntarle a vulkan donde mirar)
- ¿BCn en `api/codecs` con PlayerAPI mostrando y cacheando, o en `api/player`?
  > Por logica, BCn es un codec, PlayerAPI la usa como cache
- ¿Qué BCn entra primero?
  > La mas optima (menor espacio y rapida)
- ¿La caché a tamaño de salida o de origen?
  > tamaño de salida en la clave
- ¿`Remuxer` o `Transcoder`?
  > Transmuxer
- ¿Entra `lossless()` aunque en los nativos LGPL solo lo cumpla un codec sin pérdida?
  > si, asi el usuario puede meter sus binarios GPL
- ¿Lados impares: estirar, recortar, repetir el borde o rechazar?
  > No se como contestarte, necesito mas detalle de lo que estas preguntando
- ¿Tres o cuatro niveles de esfuerzo?
  > Fast y Ultrafast son 2 niveles, los otros dos cuales son? lo ideal seria partidad con la cantidad de niveles disponibles
- ¿Un solo layout por defecto?
  > Layout optimo por defecto
- ¿Vale la regla de cierre de streams de la v2?
  > No y es una regla muy mala que rompe el comportamiento, el Decoder/Encoder es Closeable, y cerrarlo tambien cierra su dato de entrada, excepto buffers, los cuales solo se derreferencian
- Reloj del host y modo determinista en PlayerAPI:
  > explica mejor estas preguntas, a lo que lei de 12.2 solo entendi que esto es una implementacion pensada exclusivamente en Minecraft, WaterMedia es Minecraft agnostic, implementa universalmente el modo de implementar cualquier forma.
- ¿Rangos de versiones de Minecraft por línea en `fabric.mod.json`?
  > que?
- Sobre los nativos LGPL:
  > Esto hay que corregirlo en una sesion nueva o que lo haga un agente, watermedia debe permitir que los usuarios puedan meter sus
  > paths de ffmpeg propios (gpl o no) y sin necesidad de compilar el pegamento con JNI de JavaCPP, asi evitamos tocar GPL

### 2026-12-24, sobre BCn

> En el plan de la codecsapi adapta la parte de los BCn mencionando que solo esta disponible si hay binarios ISPC y que solo los proporciona WaterMedia binaries (no configurable)

### 2026-12-25, sobre DDS

- ¿Abrir un `.dds` también debe exigir ISPC?
  > por supuesto que no, es una pregunta redundante que claramente la respuesra es no.
  > Pero hay que contemplarlo como un formato sin decodificación o demultiplexacion (buffer directo)
