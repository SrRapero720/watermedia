# CodecsAPI: propuesta de rediseño v3 (base: 2026-12-16; revisada: 2026-12-25)

Borrador para evaluación; nada de lo descrito está implementado todavía. La v3 incorpora las respuestas del owner del
2026-12-16 y organiza el diseño por clase: árbol de paquetes (§1), flujo general (§2) y ficha por clase (§3). Desde la
actualización del 2026-12-25, BCn se codifica únicamente con ISPC y un DDS se trata como búfer directo (§5.2). Las
observaciones y respuestas textuales del owner figuran en el Anexo C. La marca `(hoy X)` indica qué pieza actual
reemplaza cada elemento propuesto.

## Índice

- [0. Resumen](#0-resumen)
- [1. Árbol de clases](#1-árbol-de-clases)
- [2. Cómo funciona](#2-cómo-funciona)
- [3. Clases](#3-clases) (`CodecsAPI`, `Muldex`, `Codec`/`Decoder`/`Encoder`, `Demuxer`, `Muxer`, `Transmuxer`, `Resampler`, `Encoding`, portadores, `MediaInfo`/`MediaMetadata`, fuentes/propiedad/errores, implementaciones)
- [4. Casos de uso](#4-casos-de-uso)
- [5. PlayerAPI sobre CodecsAPI](#5-playerapi-sobre-codecsapi)
- [6. Migración](#6-migración)
- [7. Fases](#7-fases)
- [8. Ideas sueltas](#8-ideas-sueltas)
- [9. Preguntas abiertas](#9-preguntas-abiertas)
- [10. Decisiones del owner](#10-decisiones-del-owner)
- [Anexo A: diagnóstico e inventario actual (2026-12-08)](#anexo-a-diagnóstico-e-inventario-actual-2026-12-08)
- [Anexo B: ReplayMod en CodecsAPI (2026-12-13)](#anexo-b-replaymod-en-codecsapi-2026-12-13)
- [Anexo C: observaciones y respuestas del owner, textuales](#anexo-c-observaciones-y-respuestas-del-owner-textuales)

## 0. Resumen

- **Una sola ruta simétrica.** Entrada: `Demuxer → Packet → Decoder → Frame/Samples`. Salida (inversa):
  `Frame/Samples → Encoder → Packet → Muxer`. Un `Muldex` (hoy `Container`) abre ambos sentidos.
- **Nomenclatura uniforme.** Los cuatro componentes de la ruta comparten los tres nombres `packet`, `frame` y `samples`:
  con argumento reciben datos; sin argumento los entregan.
- **Identidad única por codec.** Cada codec es un nombre (`String`) sin separación por tipo de medio: VP8 es el mismo
  identificador en WEBM y en WEBP. Los codecs y contenedores de terceros se registran por clase.
- **Tiempo y declaración de pistas.** Todas las marcas de tiempo se expresan en milisegundos (`ms`). Las pistas de un
  `Muxer` se declaran antes de escribir el primer dato.
- **Frames fuera de RAM.** Un frame puede residir fuera de la memoria principal (`VirtualFrame`, por ejemplo una imagen
  de Vulkan).
- **DDS (BCn) como búfer directo.** Un DDS no se demultiplexa ni se decodifica: su búfer pasa directo a la GPU.
  PlayerAPI lo emplea tanto para presentación como para caché. Codificar BCn exige los nativos ISPC, provistos
  exclusivamente por WaterMedia: Binaries.
- **Reproductores y miniaturas en PlayerAPI.** Se construyen sobre estas piezas con paridad completa respecto de
  `FFDecoder`.

## 1. Árbol de clases

Solo `org.watermedia.api.codecs` es API pública (`public_packages`); los subpaquetes son internos.

```
api/codecs/
├─ CodecsAPI           fachada: sniff, probe, decode, encode, openDemuxer, openMuxer, openTransmuxer, register
├─ Muldex              contenedor: nombre y codecs admitidos; abre su Demuxer y su Muxer       (hoy Container)
├─ Codec               constantes de nombres y base común de Decoder y Encoder     (hoy VideoCodec, AudioCodec)
├─ Decoder             Packet → IFrame o Samples (una instancia por pista)
├─ Encoder             IFrame o Samples → Packet (una instancia por pista)
├─ Demuxer             fuente → Packet, además de frame() y samples() integrados              (hoy ImageReader)
├─ Muxer               Packet → destino, además de frame() y samples() integrados                 (hoy Encoder)
├─ Transmuxer          cambia de contenedor: copia pistas compatibles y recodifica el resto  (hoy FFTranscoder)
├─ Resampler           convierte layout, tamaño, tipo, tasa y canales     (hoy ReaderFilter, DownscaleFilter)
├─ Encoding            ajustes de codificación, con Encoding.Effort de 10 niveles         (hoy Encoder.Video/Audio)
├─ Packet              unidad comprimida de una pista                                       (hoy BcReader.Block)
├─ IFrame              contrato común de un frame: tamaño, layout, tiempo y download()
├─ Frame               frame en RAM                                                      (hoy ReaderFilter.Frame)
├─ VirtualFrame        frame residente fuera de RAM (GPU)
├─ Samples             bloque de audio PCM
├─ ImageData           todos los frames de una fuente pequeña
├─ MediaInfo           contenedor, duración, pistas (MediaInfo.Track) y metadatos            (hoy ImageData.Scan)
├─ MediaMetadata       metadatos de cualquier medio                                          (hoy ImageMetadata)
├─ CodecException, UnsupportedFormatException
├─ common/             utilidades compartidas: Canvas, Limits, Lookahead, Tiff, Xmp
├─ png/                PngDemuxer, PngMuxer, PngDecoder, PngEncoder y records de chunks
├─ gif/                GifDemuxer, GifMuxer, GifDecoder, GifEncoder y records de bloques
├─ webp/               WebPDemuxer, VP8Decoder, VP8LDecoder (lossy/ y lossless/ como hoy)
├─ jpeg/               JpegDemuxer, JpegDecoder
├─ netpbm/             NetpbmDemuxer, NetpbmDecoder
├─ svg/                SvgDemuxer, SvgDecoder (parser y rasterizador como hoy)
├─ dds/                DdsHeader, DdsMuxer y BcEncoder (BC1, BC3 y BC7 con ISPC); sin Demuxer ni Decoder
└─ ffmpeg/
   ├─ FFDemuxer        cualquier contenedor soportado por FFmpeg
   ├─ FFMuxer          MP4, MOV, MKV, WEBM, OGG, MP3, M4A
   ├─ FFDecoder        un codec de FFmpeg por pista, con aceleración por hardware y Vulkan
   ├─ FFEncoder        un codec de FFmpeg por pista, con aceleración por hardware
   ├─ FFTransmuxer     copia paquetes conservando la base de tiempo nativa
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
                       └──────── Transmuxer: copia las pistas compatibles ─────────────────┘
```

Un DDS omite la ruta de entrada: sus bloques BCn ya están en el formato que muestrea la GPU, de modo que `decode`
entrega ese búfer directamente (§5.2).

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

Dos capas de uso sobre las mismas piezas:
- **Capa alta:** `demuxer.frame()` y `muxer.frame(frame)` decodifican y codifican en el hilo del llamador. Internamente
  opera en modo *pull*: el codec solicita paquetes a su `Demuxer`.
- **Capa baja:** `packet()` junto con un `Decoder` o `Encoder` por pista, orientada a quien gestiona sus propios hilos
  (por ejemplo, los reproductores). Opera en modo *push*: el hilo de demultiplexación reparte paquetes a las colas de
  los hilos de decodificación.
- **Adaptación:** `Resampler` interviene cuando no coinciden layout, tamaño, tipo de muestra, tasa o canales. `Muxer`
  lo aplica automáticamente.

Reglas de diseño para uso fiable (incluidos modelos de lenguaje sencillos):
1. Una sola ruta: la salida es exactamente la entrada invertida.
2. Tres nombres en los cuatro componentes: `packet`, `frame` y `samples`.
3. Los identificadores de codec son constantes de `Codec`, nunca literales de texto.
4. Sin parámetros `boolean` posicionales. `null` como argumento se admite únicamente en `register`, para indicar un
   sentido inexistente.
5. Los objetos devueltos se autodescriben (`record`) y pertenecen al llamador. La reutilización de búferes es opcional
   y explícita.
6. `null` como retorno significa «no hay más datos» o «se necesita más entrada». Todo tiempo se expresa en milisegundos
   y lo indica el nombre (`timeMs`).
7. Cada error indica qué método invocar (por ejemplo, `"OPUS es de sonido, usa samples()"`), acompañado de su código
   `wm_err`.
8. La API pública expone solo tipos del JDK y de `api/util` (ningún `AVFrame`, `AVCodec` ni `Pointer`).
9. Todo componente que recibe un flujo (`InputStream` / `OutputStream`) lo cierra al terminar. Los búferes solo se
   liberan de referencia.

Prueba de aceptación: entregar a Haiku únicamente `CodecsAPI.java` y pedirle implementar los casos de §4. Deben
compilar y pasar contra los fixtures. Esos mismos casos se incorporarán a `ApiGuideExample`.

## 3. Clases

### 3.1 CodecsAPI

| Verbo | Entrada | Salida | Estado actual |
|---|---|---|---|
| `sniff(src)` | fuente | `MediaType` | existe |
| `probe(src)` | fuente | `MediaInfo` | interno y disperso |
| `decode(src)` | fuente de imagen o video | `ImageData` | existe, solo imágenes |
| `encode(muldex, target, image)` | `IFrame` o `ImageData` | archivo | no existe |
| `openDemuxer([muldex,] src)` | fuente | `Demuxer` | `reader()`, solo imágenes |
| `openMuxer(muldex, [encoding,] target)` | `Path` u `OutputStream` | `Muxer` | `encoder(...)` |
| `openTransmuxer(src, muldex, [encoding,] target)` | fuente | `Transmuxer` | `FFTranscoder` interno |
| `register(name, kind, decoder, encoder)` | nombre, `MediaType` y dos clases | nada | no existe |
| `register(muldex, magic, demuxer, muxer)` | `Muldex`, firma y dos clases | nada | no existe |

Por «fuente» se entiende `byte[]`, `ByteBuffer`, `InputStream` o `Path`. Se mantienen además `ffmpegLoaded()`,
`ffmpegError()` y `vulkanDecode()`.

- `openDemuxer(src)` detecta el contenedor mediante `sniff`. `openDemuxer(Muldex.WEBP, src)` lo fuerza y falla si los
  bytes no corresponden a WebP.
- `decode` y `encode` son atajos de un solo paso sobre `openDemuxer` y `openMuxer`. `decode` conserva el límite de
  512 MiB.
- Para un DDS, `decode` devuelve su búfer sin decodificar y `openDemuxer` lo rechaza indicando que debe usarse
  `decode(src)` (§5.2).
- `sniff` recorre una tabla `{ tipo, offset, bytes }` en un bucle (hoy son más de 50 sentencias `if`). Los formatos que
  requieren lógica adicional (RIFF, `ftyp`, Ogg, MPEG-TS, SVG) mantienen su detección actual y cada contenedor
  registrado añade su firma.
- El Javadoc de la clase incluirá la tabla de §2, ya que los modelos sencillos suelen consultar solo la fachada.

### 3.2 Muldex

«Muldex» designa un multiplexor y demultiplexor en una sola unidad (término real de telecomunicaciones, poco habitual).
En multimedia suele llamarse «formato contenedor», por lo que su Javadoc lo definirá de forma explícita. Se modela como
una clase con constantes (decisión del owner) para que los mods puedan definir los suyos.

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

- `decoders()` y `encoders()` devuelven únicamente los codecs disponibles en la instalación actual (decisión del owner),
  permitiendo que el host desactive opciones antes de abrir un flujo (ReplayMod #10). `Muldex.DDS.encoders()` devuelve
  una lista vacía si faltan los nativos ISPC, y `decoders()` siempre está vacía porque un DDS no se decodifica (§5.2).
- Un `Muldex` se considera portador de video si admite al menos un codec de imagen/video; en ese caso exige declarar
  una pista de video al multiplexar (§3.5).
- Cuando el nombre de un `Muldex` coincide con el de un codec (`PNG`, `GIF`, `JPEG`, `NETPBM`, `SVG`, `MP3`), debe
  calificarse como `Codec.PNG`: dentro de la clase, `PNG` resuelve al campo `Muldex.PNG`.
- `AV2` aparece en `WEBM.encoders()` solo si se registra su encoder. FFmpeg (clon del 2026-12-10) no incluye AV2 y su
  muxer de WebM tampoco lo acepta (`libavformat/matroskaenc.c:1989`).
- Un contenedor que FFmpeg abre sin constante propia (FLV, AVI, MPEG-TS…) aparece en `info().muldex()` con el nombre
  reportado por FFmpeg. Puede demultiplexarse, pero multiplexarlo requiere contar con su constante.

Contenedores registrados por terceros:
- Un mod crea su instancia de `Muldex` y la registra junto con su firma, su `Demuxer` y su `Muxer` (§4, caso 10). APS
  sigue en espera de su especificación definitiva (owner, 2026-12-08).
- Con firma vacía (`new byte[0]`), el contenedor solo puede abrirse de forma explícita: `openDemuxer(muldex, src)`.
- El `Demuxer` registrado recibe `(ByteBuffer)` con el archivo completo dentro del límite de tamaño. El `Muxer`
  registrado recibe `(OutputStream, Encoding)`, y la clase base `Muxer` resuelve las pistas declaradas y sus encoders.
- Intentar registrar un nombre existente lanza `IllegalArgumentException`: ningún registro se sobrescribe (owner).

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

Funcionamiento:
- Un único nombre por formato de compresión, sin enumeraciones separadas por tipo (owner). El tipo de medio se indica
  en el registro (`MediaType.VIDEO` produce frames, tanto en imagen fija como en video; `MediaType.AUDIO` produce
  samples), de modo que `muxer.video(AV1, OPUS)` rechace `OPUS` antes de abrir el archivo.
- Los nombres se almacenan en mayúsculas y se comparan sin distinguir capitalización. Un nombre desconocido falla
  listando los valores válidos.
- `Decoder` es el espejo de `Encoder` (owner). Invocar el método del tipo incorrecto lanza `IllegalStateException`
  indicando el método apropiado.
- Las constantes residen en `Codec` porque identifican codecs. Además, dentro de un `enum`, declarar `WEBM(VP8)` con
  `VP8` definido después no compila (§10).

Registro (owner):
- `CodecsAPI.register(String name, MediaType kind, Class<? extends Decoder> decoder, Class<? extends Encoder> encoder)`:
  recibe una clase por sentido, o `null` en el sentido ausente. Si ambos son `null`, lanza `IllegalArgumentException`.
- Se valida al registrar: clase concreta con constructor público acorde a su sentido —`(MediaInfo.Track)` para
  `Decoder` y `(MediaInfo.Track, Encoding)` para `Encoder`—. Se instancia un objeto por pista.
- No se permiten sobrescrituras (owner): registrar un nombre con implementación propia de WaterMedia o ya registrado
  lanza `IllegalArgumentException`. Cada registro válido emite una entrada `INFO` con las clases asociadas.
- Se acepta registrar un nombre que también soporte FFmpeg; la implementación registrada actúa cuando FFmpeg no lo
  provee (deshabilitado o sin ese encoder en los nativos).

Resolución cuando un nombre posee varias implementaciones (por ejemplo, VP8 propio en WEBP y VP8 de FFmpeg en WEBM):
- `Muldex` propio de WaterMedia: solo codecs propios de WaterMedia y codecs registrados. FFmpeg nunca decodifica una
  imagen (owner, 2026-12-08), de modo que las imágenes siguen funcionando aunque FFmpeg esté desactivado o no haya
  cargado. BC1, BC3 y BC7 solo cuentan con `Encoder`, el único codec propio que depende de nativos (ISPC, §5.2).
- `Muldex` de FFmpeg: primero FFmpeg (nativo y con aceleración GPU) y, en su ausencia, codecs registrados.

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

Funcionamiento:
- `frame()` lee paquetes hasta obtener un frame de la pista principal de video. Los paquetes de audio leídos entretanto
  quedan en cola comprimidos para `samples()`, con un tope que descarta los más antiguos emitiendo un `WARN`. Las pistas
  no solicitadas no se decodifican.
- La pista principal es la mejor de cada tipo (`av_find_best_stream` en FFmpeg). Otras pistas (como idiomas adicionales)
  se leen con la capa baja mediante `decoder(track)` y `packet()`.
- `frame()` devuelve siempre un `Frame` en RAM en un búfer nuevo propiedad del llamador. `frame(ByteBuffer into)`
  decodifica sobre el búfer provisto: vía rápida para video y para `TxMediaPlayer`.
- Sin `resample(...)` se entrega el layout óptimo de cada decoder (owner) al tamaño de origen, y `Frame.format()` indica
  cuál es (`BGRA` en color, `GRAY` en JPEG en escala de grises). El audio sale en el PCM intercalado de origen.
- `seek(t)` posiciona en el keyframe anterior. Luego, `frame()` y `samples()` descartan lo anterior a `t`. En la capa
  baja, el llamador recibe desde el keyframe y realiza el descarte por su cuenta, como hacen hoy los reproductores.
- Los formatos propios de WaterMedia se dividen en `Demuxer` y `Decoder`: GIF (bloques y LZW), PNG (chunks y filtros
  con zlib) y WebP (RIFF con VP8, VP8L y ALPH). JPEG, SVG y Netpbm no admiten una separación limpia, por lo que su
  `Demuxer` entrega el archivo completo como un único paquete. DDS carece de ambos (§5.2).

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

Funcionamiento:
- Las pistas se declaran antes del primer dato (owner). La cabecera se escribe con el primer `frame`, `samples` o
  `packet`; declarar pistas después lanza `IllegalStateException`, igual que llamar a `frame` sin haber declarado
  `video(...)`.
- La lista de codecs actúa como *fallback* (owner): se selecciona el primero disponible.
  - Un nombre que el `Muldex` no admite o del tipo equivocado lanza `IllegalArgumentException` de inmediato.
  - Un nombre admitido pero no disponible en la instalación se omite. Si no queda ninguno, se lanza
    `UnsupportedFormatException` incluyendo la lista de `encoders()`.
  - Sin nombres explícitos se elige el primero disponible del `Muldex`. En WEBP corresponde a `VP8L`, sin pérdida (owner).
- Un `Muldex` que admite video exige pista de video (owner): solo video, o video con audio. Sin `video(...)`, el primer
  dato lanza `IllegalStateException` (p. ej., `"WEBM lleva video: declara video(...). Para solo sonido usa OGG, MP3 o M4A"`).
  En OGG, MP3 o M4A, `video(...)` lanza `IllegalArgumentException`, al igual que `audio(...)` en un `Muldex` de imagen.
- Se admite una pista de cada tipo, como en la versión actual.
- El tamaño declarado es el de salida. Todo frame con otro tamaño o layout pasa por `Resampler` (`SWS_AREA` en factores
  enteros, ReplayMod #3). El audio recibe el mismo tratamiento para tipo de muestra, tasa y canales.
- `Frame.of(pixels, width, height, format)` carece de tiempo: el `Muxer` asigna al frame `N` el instante exacto `N / fps`
  en su propia base de tiempo (ReplayMod #5). Un frame con `timeMs` produce ritmo variable; GIF y APNG emplean el
  `durationMs` de cada frame.
- `abort()` libera los recursos nativos, elimina el archivo `.part` y nunca lanza excepciones (ReplayMod #7). `close()`
  sin datos escritos sigue lanzando excepción.
- FFmpeg escribe primero en `<archivo>.part` y renombra al cerrar. Sobre un `OutputStream`, escribe en un archivo
  temporal y lo copia al cerrar, porque MP4 actualiza la cabecera al final.
- Manejo de dimensiones impares en codecs 4:2:0: pendiente en §9.

### 3.6 Transmuxer

```java
try (Transmuxer transmuxer = CodecsAPI.openTransmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.video(H264); // VIDEO IN ANOTHER CODEC IS RE-ENCODED TO H264
    transmuxer.run();       // BLOCKS. progress() FROM ANY THREAD, abort() TO STOP
}
```

- Nombre elegido por el owner. En la industria, *transmux* suele significar cambiar de contenedor sin recodificar; en
  esta API también recodifica las pistas que el destino no admite.
- `video(String...)` y `audio(String...)` expresan los codecs deseados. Una pista se copia si su codec figura en esa
  lista (o, si no hay lista, si el destino lo admite). De lo contrario, se recodifica al primer codec disponible de la
  lista o del `Muldex`.
- Un `Encoding` con `quality` o `bitrate` fuerza la recodificación de video aunque el codec coincida (caso de re-encode
  para YouTube, ReplayMod #13).
- `progress()` devuelve un valor entre `0` y `1`. Internamente conecta un `Demuxer` y un `Muxer`; la variante de FFmpeg
  copia los paquetes en su base de tiempo nativa, sin redondear a milisegundos.

### 3.7 Resampler

```java
try (Resampler resampler = Resampler.frames(PixelFormat.RGBA, 640, 360)) { Frame small = resampler.frame(frame); }
try (Resampler resampler = Resampler.samples(SampleType.S16, 48_000, 2)) { Samples pcm = resampler.samples(samples); }
```

- Convierte frames (layout y tamaño; `0` conserva la dimensión de origen) y muestras de audio (tipo, tasa y canales).
- Dos implementaciones (owner):
  - **Propia (Java):** reutiliza las conversiones de `DataTool` y el promedio por área de `DownscaleFilter`. Atiende a
    los `Muldex` de imagen y a todo el flujo cuando FFmpeg no está cargado.
  - **FFmpeg:** `swscale` (`SWS_AREA` en factores enteros, `SWS_BILINEAR` en los demás) y `swresample`.
- `Muxer` lo aplica automáticamente hacia la pista declarada; `demuxer.resample(...)`, hacia la salida solicitada.
- No existe resampler de audio propio hasta que exista un codec de audio propio de WaterMedia.

### 3.8 Encoding

```java
Encoding encoding = Encoding.DEFAULT.quality(90).effort(Encoding.Effort.SLOW).hardware();
try (Muxer muxer = CodecsAPI.openMuxer(Muldex.MP4, encoding, Path.of("clip.mp4"))) { ... }
```

| Ajuste | Efecto |
|---|---|
| `quality(0..100)` o `bitrate(bps)` | mutuamente excluyentes; prevalece el último |
| `audioBitrate(bps)` | tasa de bits objetivo para audio |
| `effort(Effort)` | tiempo que el encoder dedica a cada frame |
| `hardware()` | intenta `_nvenc`, `_qsv`, `_amf`, `_videotoolbox` y `_mf` antes que software, como `FFTranscoder` |
| `lossless()` | codificación sin pérdida; lanza `UnsupportedFormatException` si el encoder elegido no la soporta |
| `alpha()` | codificación con canal alfa; mismo comportamiento si no se soporta |
| `repeat(n)` | repeticiones en animaciones GIF, APNG o WebP |
| `metadata(MediaMetadata)` | título, autor, 360 y estéreo (ReplayMod #9) |

- Cada modificador devuelve una nueva instancia del `record` (a diferencia de la actual `ImageMetadata`, que es una clase
  mutable cuyos métodos devuelven `this` hasta invocar `frozen()`).
- `lossless()` forma parte del contrato (owner). Con los nativos LGPL lo satisface un codec sin pérdida (FFV1, sin
  medir). Con un FFmpeg GPL aportado por el usuario también lo soporta H.264 (`-qp 0` en x264). El soporte para FFmpeg
  externo se rastrea aparte (§7).

`Encoding.Effort` (owner: paridad con los niveles disponibles):
- Actualmente existen tres niveles (`FAST`, `BALANCED`, `BEST`, mapeados en x264 a `veryfast`, `medium` y `slow`). La
  pregunta de la v2 proponía añadir `ULTRAFAST` como cuarto nivel.
- Dado que la escala más granular y conocida es la de x264, se adoptan sus 10 nombres: `ULTRAFAST`, `SUPERFAST`,
  `VERYFAST`, `FASTER`, `FAST`, `MEDIUM`, `SLOW`, `SLOWER`, `VERYSLOW` y `PLACEBO`.
- Cada encoder proyecta estos 10 valores sobre su propia escala: x265 y Kvazaar usan los mismos nombres; NVENC, `p1` a
  `p7`; QSV, sus 7 presets; AMF, sus 3 modos; SVT-AV1, de `13` a `0`; libaom y libvpx, `cpu-used`; ProRes, su perfil.
  OpenH264 y Media Foundation carecen de escala e ignoran el ajuste, igual que hoy.
- `VERYFAST`, `MEDIUM` y `SLOW` equivalen respectivamente a `FAST`, `BALANCED` y `BEST` actuales. El valor por defecto
  es `VERYFAST`, que coincide con el que usa hoy `FFEncoder` para grabar.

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

- Todo se expresa en milisegundos (owner). Un remultiplexado manual con `Packet` redondea al milisegundo; el `Transmuxer`
  de FFmpeg evita ese paso.
- `Packet.side` transporta datos laterales (vacío cuando no hay). El canal alfa (`ALPH`) de un WebP con pérdida viaja
  allí junto al paquete VP8, de forma análoga al alfa de VP8/VP9 en WebM (`BlockAdditional`).
- `IFrame` sigue la convención de `IChunk` (`common/png`, `common/gif`).
- `VirtualFrame` (owner) representa un frame alojado fuera de RAM y permite que el consumidor acceda a su ubicación sin
  copiarlo. `download()` lo transfiere a RAM (operación costosa, no recomendada).
  - La implementación de Vulkan (`ffmpeg/VkFrame`) expone los datos que `VKEngine.picture(...)` lee hoy de `AVVkFrame`:
    imágenes, layout y semáforo con su valor.
  - `decoder.frame()` devuelve `IFrame`: un `Frame` en RAM o un `VirtualFrame` si el `Decoder` se abrió con destino GPU
    (hoy solo en PlayerAPI, con el dispositivo de su motor). `demuxer.frame()` devuelve siempre `Frame`.
  - `muxer.frame(IFrame)` acepta ambos; un `VirtualFrame` se descarga a RAM hasta que existan encoders que lean
    directamente de GPU.
- `Frame` sustituye a `ReaderFilter.Frame`, a los arreglos paralelos de `ImageData` (`frames[]`, `delays[]`) y a
  `BcReader.Block`: con `format()` igual a `BC1`, `BC3` o `BC7`, `pixels` contiene los bloques del archivo.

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

- Reemplaza a `ImageData.Scan`, `FFTranscoder.Info`/`VideoInfo`/`AudioInfo`, `FFDecoder.AudioStream` y a los getters de
  metadatos de `ImageReader` (`width()`, `frameCount()`, `name()`, etc.).
- `Track.config` almacena los bytes de inicialización del codec (SPS/PPS, cabecera Opus), necesarios al remultiplexar.
- `Track.alpha` indica si la imagen contiene algún píxel transparente; PlayerAPI lo utiliza para elegir entre BC1 y BC3
  (§5.2).
- Se referencia como `MediaInfo.Track` para no colisionar con `api/util/Track` (audio externo por `URI`).
- `MediaMetadata` (hoy `ImageMetadata`) unifica metadatos de imagen, audio y video, incorporando álbum, género, idioma y
  rotación. Las 21 constantes `METAKEY_*` de `CodecsAPI` se trasladan aquí. Se renombra porque ya no aplica solo a
  imágenes.

### 3.11 Fuentes, propiedad y errores

| Fuente | `Muldex` propio de WaterMedia | `Muldex` de FFmpeg |
|---|---|---|
| `byte[]`, `ByteBuffer` | `slice()` compartido, sin copia | AVIO propio sobre el búfer, con *seek* |
| `InputStream` | lectura completa, con límite | AVIO propio sin *seek* |
| `Path` | mapeo o lectura, con límite | protocolo `file` nativo, sin límite de 2 GiB |
| `URI` + `HttpHeaders` (interno, PlayerAPI) | no aplica | protocolos de FFmpeg |

- Una capa interna de fuentes unifica los tres accesos: primeros bytes para `sniff`, contenido completo para los
  `Demuxer` propios y lectura con *seek* para FFmpeg.
- ⚠ JavaCPP solo mantiene 10 instancias activas por clase de callback (véase el comentario de `FFDecoder.INTERRUPT`). El
  AVIO propio usa un único callback estático de lectura y otro de *seek*, con `opaque` apuntando a la fuente, igual que
  `INTERRUPT`.
- Si un formato requiere *seek* sobre un `InputStream` (por ejemplo, un MP4 con índice al final), falla indicando usar
  `ByteBuffer` o `Path`.

Propiedad de recursos (owner): quien recibe un flujo lo cierra.
- Cerrar un `Demuxer`, `Muxer` o `Transmuxer` cierra su flujo asociado. Los verbos de un solo paso (`sniff`, `probe`,
  `decode`, `encode`) lo cierran al concluir.
- Un `byte[]` o `ByteBuffer` solo se suelta: nunca se modifica ni se altera su posición.
- Cambia `sniff(InputStream)`, que hoy no cierra el flujo. Los bytes leídos ya se consumen y se pierden actualmente, por
  lo que el flujo dejaba de ser reutilizable.

| Error | Cuándo |
|---|---|
| `CodecException` | datos corruptos o fuera de presupuesto |
| `UnsupportedFormatException` | entrada válida pero no disponible: contenedor sin `Demuxer`, codec sin implementación o `lossless()` sin encoder capaz |
| `IOException` | fallo de FFmpeg o de disco, con la operación y el motivo nativo |
| `IllegalArgumentException`, `IllegalStateException` | uso incorrecto; el mensaje indica qué método invocar |

`NoSuchElementException` desaparece: el final de los datos se señaliza con `null`.

### 3.12 Implementaciones

| `Muldex` | `Demuxer` | `Decoder` | `Encoder` | `Muxer` |
|---|---|---|---|---|
| PNG | chunks, APNG | PNG (filtros y zlib) | PNG | PNG y APNG |
| GIF | bloques | GIF (LZW) | GIF | GIF |
| WEBP | RIFF | VP8L, VP8 con ALPH | VP8L ✗ | ✗ |
| JPEG | archivo entero | JPEG | ✗ | ✗ |
| NETPBM | archivo entero | NETPBM | ✗ | ✗ |
| SVG | archivo entero | SVG (rasterizador) | no aplica | no aplica |
| DDS | no aplica: búfer directo (§5.2) | no aplica | BC1, BC3, BC7 con ISPC ✗ | ✗ |
| MP4, MOV, MKV, WEBM, OGG, MP3, M4A y otros de FFmpeg | FFmpeg | FFmpeg y registrados | FFmpeg y registrados | FFmpeg |

`✗` = no existe actualmente. El objetivo «todos los codecs» (precepto 4) se cubre delegando audio y video en FFmpeg e
implementando imágenes de forma propia en Java. Los formatos de imagen sin codec y sus especificaciones (`docs/specs/`)
se listan en la sección `# NOTES` (antes `NOTEPAD`) de `CODE-MAP.md`.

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

`FFDecoder` se disuelve (owner: los reproductores gestionan `Demuxer` y decoders en sus propios hilos, con paridad al
100 %):
- `FFMediaPlayer` ejecuta sus hilos actuales sobre las nuevas piezas: demultiplexación (`demuxer.packet()` hacia las
  colas), video (`Decoder` → `FrameQueue` → motor), audio (`Decoder` → `Resampler` al `Pcm` del motor) y pista de audio
  externa mediante un segundo `Demuxer`.
- `TxMediaPlayer` realiza *streaming* con un `Demuxer` propio y su `Decoder`, manteniendo los frames en texturas bajo
  `player.watertx.texturesBudget`. Cuando recibe un DDS, sube su búfer directamente (§5.2).

| `FFDecoder` hoy | En v3 |
|---|---|
| `URI` + `HttpHeaders`, `inputOptions`, `Host.cached(uri)` (`NetworkCache`) | sobrecarga interna `openDemuxer(URI, HttpHeaders)` para PlayerAPI |
| Pista de audio separada por `URI` (`AudioChoice`, `Track`) | un segundo `Demuxer`; el reproductor sincroniza ambos |
| Pistas de audio por idioma (`audioStreams()`, `AudioStream`) | `MediaInfo.tracks()` con campo `language` |
| Decodificación por hardware (CUDA, QSV, D3D11VA, VAAPI…), bajada a RAM con `av_hwframe_transfer_data` | `Decoder` de FFmpeg, mismo comportamiento |
| Vulkan en el dispositivo del motor, con frames residentes en GPU (`Host.vulkan`, `Device`, libplacebo) | `Decoder` con destino GPU que devuelve `VirtualFrame` (`VkFrame`) |
| *Seek* con generaciones (`seek`, `floor`, `generation`), `hold`, `abort` | `Demuxer.seek` y `Decoder.flush`; las generaciones pasan a ser lógica del reproductor |
| Búfer por duración (`videoBuffered`, `holds`, `covers`), pistas dispersas, `demuxDied` | colas del reproductor (`PacketQueue` pasa a `api/player`) |
| HLS: `hls()` y relectura tras pausa prolongada | `Demuxer` de FFmpeg |
| Negociación de audio con el motor (`Host.audio`, `Pcm`) | `Resampler` hacia el `Pcm` del motor |
| Carátula (`videoCover`) | pista de imagen en `MediaInfo` |
| `Host.duration`, `opened`, `failed` | `info()` y las excepciones de `openDemuxer` |
| Callback de interrupción (único y estático por el límite de 10 instancias en JavaCPP) | `Demuxer` de FFmpeg, reutilizando el mismo callback estático |

### 5.2 BCn: presentación y caché

Un DDS es un búfer directo, sin demultiplexación ni decodificación (owner, 2026-12-25). La GPU muestrea los bloques BCn
tal como vienen en el archivo y PlayerAPI lo reutiliza como caché (owner):
- `CodecsAPI.decode(src)` lee la cabecera y el pie, y devuelve un `ImageData` cuyos `Frame` son vistas (`slice()`) del
  búfer de origen con `format()` igual a `BC1`, `BC3` o `BC7`. Un `Path` se mapea en memoria; solo un búfer del heap se
  copia una vez, porque la GPU exige memoria directa.
- Abrir y mostrar un DDS nunca requiere ISPC (owner, 2026-12-25).
- No existe decoder por software. Un motor sin soporte BCn (AWT, JavaFX) rechaza la imagen; `Resampler` y los encoders
  de otros formatos rechazan esos `Frame` con `UnsupportedFormatException`.

Codificar BCn sí exige los nativos ISPC, suministrados únicamente por WaterMedia: Binaries (owner, 2026-12-24):
- Comprenden el ISPC Texture Compressor y su capa JNI. Binaries los compila en su CI, los empaqueta en su jar y los
  instala al iniciar un cliente. `WaterMediaBinaries.pathOf(ISPC_ID)` devuelve su carpeta o `null` si no están.
- No es configurable: no hay opción en `watermedia.toml`, ni carpeta externa equivalente a `codecs.ffmpeg.customPath`, ni
  encoder alternativo en Java. `register` tampoco puede suplirlos porque `BC1`, `BC3` y `BC7` son nombres propios de
  WaterMedia y ningún registro se sobrescribe (§3.3).
- Son independientes de FFmpeg: siguen disponibles incluso con `codecs.ffmpeg.disable`.
- En ausencia de ellos (Binaries no instalado, jar compilado sin nativos, instalación fallida o biblioteca bloqueada por
  el sistema), `Muldex.DDS.encoders()` devuelve una lista vacía, escribir un DDS lanza `UnsupportedFormatException` y
  PlayerAPI omite la caché BCn operando como hoy con texturas BGRA. La ausencia se registra una sola vez en el log.

| Pieza | Función | Estado actual |
|---|---|---|
| Lectura de DDS | cabecera DX10, bloques intactos y pie `WMTC` con retardos de animación | `BcReader` y `DdsHeader` (siempre copian) |
| Encoder BC1, BC3, BC7 | `Frame` → bloques con ISPC; rellena lados a múltiplos de 4 repitiendo el borde (`ReplicateBorders`) | nativos y bindings (`natives/ispc/ISPC`) listos; falta `Encoder` |
| Escritura de DDS | `DdsMuxer`: cabecera, bloques y pie `WMTC` | no existe |
| Presentación | un motor compatible sube el búfer tal cual (`glCompressedTexSubImage2D`, `VK_FORMAT_BC*`) | `GFXEngine.supports` rechaza todo BCn (`TODO.md`) |
| Caché | primera vez: decodifica el origen, lo muestra y el encoder BCn guarda un DDS con `WMTC` en segundo plano; siguientes veces: mapea el DDS y sube el búfer sin decodificar ni reducir el GIF o WebP (solo en motores con soporte BCn) | no existe |

- Se prioriza la opción más óptima (owner: menor espacio y mayor rapidez). BC1 ocupa 0,5 bytes/píxel y es el más rápido
  de codificar, pero el de ISPC ignora el canal alfa. BC3 ocupa 1 byte/píxel, sigue siendo rápido y conserva alfa
  completo. BC7 ocupa lo mismo que BC3 con mejor calidad, pero es mucho más lento.
- PlayerAPI selecciona por fuente: BC1 cuando no hay píxeles transparentes (`Track.alpha` falso) y BC3 cuando los hay.
  Un GIF con fondo transparente se guarda en BC3 porque el BC1 de ISPC descarta el alfa de 1 bit. BC7 queda reservado a
  petición explícita.
- Medición del 2026-12-25 en un hilo (Ryzen 7 2700X) sobre `textures/banner.png` (3000×480), decodificado por la GPU:

  | Codec | Calidad | Velocidad | Frame 1080p |
  |---|--:|--:|--:|
  | BC1 | 43.4 dB | 296 Mpx/s | 7 ms |
  | BC3 | 44.6 dB | 240 Mpx/s | 9 ms |
  | BC7 `ultrafast` (sin alfa) | 49.8 dB | 32 Mpx/s | 65 ms |
  | BC7 `alpha_ultrafast` | 50.9 dB | 6 Mpx/s | 346 ms |

- VRAM: frente a los 4 bytes/píxel de BGRA, bajo `player.watertx.texturesBudget` caben 8 veces más frames en BC1 y 4
  veces más en BC3.
- La clave de caché combina fuente, tamaño de salida y codec (owner). Un cambio de LOD en caliente varía el tamaño y
  genera una nueva entrada.
- `BcReader` deja de ser un caso especial; `CodecsAPI` y `TxMediaPlayer` dejan de ignorar DDS.

### 5.3 Miniaturas

- Pertenecen a PlayerAPI (owner, 2026-12-15), que las arma sobre piezas de CodecsAPI: `Demuxer` por `URI`, *seek* al
  10 %, solo keyframes, un `Decoder` en un hilo y `Resampler` directo al tamaño solicitado. Para imágenes usa el
  `Demuxer` propio y el `Resampler`.
- Con la caché BCn activa, una animación ya vista no vuelve a decodificarse.
- La reducción de JPEG desde la DCT (§8) beneficiará directamente a este caso.

### 5.4 Hosts que controlan su propio tiempo

Cualquier aplicación que dibuja un reproductor dentro de su escena y gobierna su propia línea de tiempo: un editor de
video, un render *offline* que exporta a 60 fps aunque cada frame tarde 200 ms en dibujarse, o una repetición que se
pausa, acelera o retrocede. WATERMeDIA es independiente de Minecraft, por lo que las soluciones deben valer para
cualquier host; ReplayMod fue únicamente el caso que evidenció la necesidad (Anexo B).

Hoy:
- `MediaPlayer` avanza según el reloj de pared (`nowMs()`, `MediaPlayer.java:1023`). En modo seguidor corrige cuando
  supera la tolerancia (1 s por defecto) mediante *seek*, sin ajustar la velocidad.
- `FFMediaPlayer` descarta frames con un retraso mayor a 5 duraciones de frame (`MasterClock.java:407`) y nunca espera
  al host.

Con v3:
- **Render *offline* exacto:** no necesita PlayerAPI. El host abre un `Demuxer`, invoca `seek(t)` una vez y llama a
  `frame()` por cada frame de salida en su propio hilo. No se descarta nada y cada frame corresponde a su instante
  exacto. Para fuentes remotas (URL o plataforma) haría falta exponer `openDemuxer(URI, HttpHeaders)`, que permanece
  interno.
- **Tiempo del host en vivo (pausa, velocidad, saltos atrás):** el reproductor debería seguir el reloj del host en vez
  del reloj de pared (pregunta abierta en §9).
- **Silencio durante un render:** el host ya puede bajar el volumen de cada reproductor con la API actual.

## 6. Migración

| Hoy | Destino |
|---|---|
| `Container` (enum) | `Muldex` (clase con constantes) |
| `VideoCodec`, `AudioCodec` | constantes `String` en `Codec` |
| `CodecsAPI.reader(...)`, `ImageReader` | `CodecsAPI.openDemuxer(...)`, dividido en `Demuxer` y `Decoder` |
| `ImageReader.hasNext()` / `next()` → `ByteBuffer` | `frame()` → `Frame`, `null` al final |
| `ImageReader.reset()` | `seek(0)` |
| `ImageReader.scan()`, `width()`, `frameCount()`, `name()`… | `info()` |
| `ImageData.Scan`, `FFTranscoder.Info`/`VideoInfo`/`AudioInfo`, `FFDecoder.AudioStream` | `MediaInfo` |
| `ImageMetadata`, `CodecsAPI.METAKEY_*` | `MediaMetadata` y sus constantes |
| `ReaderFilter`, `DownscaleFilter`, `ReaderFilter.Frame` | `Resampler`, `Frame` |
| `BcReader`, `BcReader.Block`, `common/dds` | `CodecsAPI.decode(...)`, `Frame` en BC1/BC3/BC7 y `dds/` |
| `CodecsAPI.encoder(...)`, `Encoder`, `FFEncoder` | `CodecsAPI.openMuxer(...)`, `ffmpeg/FFMuxer` y un `Encoder` por pista |
| `Encoder.Video`, `Encoder.Audio` | `muxer.video(...)`, `muxer.audio(...)` y `Encoding` |
| `Encoder.video(frame, ptsUs)` | `muxer.frame(IFrame)` |
| `PngEncoder`, `GifEncoder`, `AnimationEncoder` | `png/` y `gif/`: `Muxer` y `Encoder` |
| `FFTranscoder` + `Job`, `FFTranscoder.Video`/`Audio` | `Transmuxer` y `Encoding` |
| `FFTranscoder.Effort` (3 niveles) | `Encoding.Effort` (10 niveles) |
| `readers/`, `common/png`, `common/gif` | un paquete por formato: `png/`, `gif/`, `webp/`, `jpeg/`, `netpbm/`, `svg/` |
| `FFDecoder` | `ffmpeg/FFDemuxer` y `ffmpeg/FFDecoder`, con hilos en `FFMediaPlayer` |
| `FrameQueue`, `PacketQueue` | `api/player` |
| `Placebo` | `ffmpeg/Placebo` |

Consumidores a adaptar: `FFMediaPlayer`, `TxMediaPlayer` (lector, filtros, `copyTo`), `VKEngine` (lee `VkFrame` en vez
de `AVVkFrame`), `MRL.sniffType`, `MediaDownloader` y `DownloadDialog` en la app, la documentación en 6 idiomas y su
wiki, y `ApiGuideExample`.

## 7. Fases

1. Nombres y portadores: `Codec`, `Muldex`, `Packet`, `IFrame`, `Frame`, `VirtualFrame`, `Samples`, `MediaInfo`,
   `MediaMetadata`, `Encoding`.
2. Fuentes: capa de fuente y AVIO propio (`FFSource`).
3. Demultiplexación y decodificación: formatos propios divididos en `Demuxer` y `Decoder`, DDS como búfer directo,
   `FFDemuxer`, `FFDecoder` y `probe`.
4. Multiplexación y codificación: `Muxer` de PNG, GIF y DDS (`BcEncoder` sobre nativos ISPC), `FFMuxer` con pistas
   declaradas, `Encoding`, `abort()` y `Transmuxer`.
5. `Resampler` propio y de FFmpeg.
6. Registro de codecs y contenedores.
7. Reproductores sobre las piezas nuevas con paridad completa: `FFMediaPlayer`, `TxMediaPlayer`, `VirtualFrame` en
   `VKEngine`, BCn en los motores gráficos, caché BCn y miniaturas.
8. Documentación en 6 idiomas, wiki, `ApiGuideExample`, `CODE-MAP.md` §6 y salida de `CodecsAPI` de la lista
   experimental.

Trabajo paralelo iniciado el 2026-12-16: permitir que el usuario utilice su propio FFmpeg (GPL o LGPL) junto con el
pegamento JNI de Binaries sin recompilar JNI (*según `CODE-MAP.md` §6.1, ya operativo en Windows y Linux; falta la
carga de bibliotecas desnudas en macOS*).

## 8. Ideas sueltas

- `byte[] CodecsAPI.encode(muldex, image)`: codificación a memoria para envío por red.
- `Muxer` con hilo propio y cola acotada para no bloquear el hilo de render (ReplayMod #6).
- `OutputStream` en vivo: MKV, MPEG-TS o MP4 fragmentado directo al flujo, sin archivo temporal.
- Salida nativa YUV y de 10, 12 o 16 bits en `Frame`. Requeriría matriz y rango junto al frame (`Colorimetry` reside hoy
  en `api/player`, observación de diseño sin decidir).
- Múltiples pistas del mismo tipo en un `Muxer` (p. ej., audio en varios idiomas).
- `Transmuxer` con redimensionado.
- `VirtualFrame` para hardware sin Vulkan (D3D11, CUDA) sin transferencia a RAM.
- `Demuxer` de solo keyframes para recorrer videos largos con rapidez.
- Subtítulos como texto (`MediaType.SUBTITLES` ya existe), carátula adjunta y forma de onda.
- Codecs de video con alfa o sin pérdida: FFV1 en MKV, ProRes 4444, VP9 `yuva420p`.
- Secuencias de imágenes: `encode` por frame a un directorio. (Nota: en `CODE-MAP.md` `# NOTES`, OpenEXR figura hoy entre
  los formatos descartados; añadirlo exigiría revertir esa decisión y definir un `PixelFormat` en coma flotante.)
- Reducción de JPEG a 1/2, 1/4 y 1/8 directamente desde la DCT, para miniaturas sin decodificación completa.
- KTX 2 como segundo formato de búfer directo (recogido en `CODE-MAP.md` `# NOTES`).

## 9. Preguntas abiertas

**Muxer**
- **Dimensiones impares.** En submuestreo 4:2:0 la crominancia se almacena a mitad de resolución, por lo que ancho y alto
  deben ser pares, y `FFEncoder` elige 4:2:0 siempre que el codec lo ofrece. Ejemplo: grabar una ventana de `1281×721`.
  Hoy `FFEncoder` (`FFEncoder.java:239`) y `FFTranscoder` (`FFTranscoder.java:485`) codifican `1282×722` y el escalador
  estira los `1281` píxeles a `1282` (deformación de 0,08 %). Con pistas declaradas, la decisión se toma en
  `muxer.video(1281, 721, ...)`:
  - a) Estirar, como hoy.
  - b) Recortar a `1280×720` (se pierde una columna y una fila).
  - c) Rellenar a `1282×722` repitiendo el borde (la imagen permanece exacta, sobrando un píxel por lado impar).
  - d) Rechazar con `IllegalArgumentException` para que el llamador decida.

  ReplayMod rechaza tamaños impares en su interfaz. Se recomienda **c**. ¿Cuál prefieres?

J-RAP: Decidi mejor que se estire como hoy, pero arrojando una advertencia en consola, conviene introducir una API para listar advertencias
usando ERR_CODES, de modo en que el dependiente pueda detectarlas, introducirlas en un switch-case y enviar mensajes personalizado en UI en lugar
de advertencias "escondidas en logs"

**PlayerAPI**
- **Reloj externo del host.** `MediaPlayer` avanza con el reloj de pared y ningún host puede indicarle «estamos en el
  segundo 12 a velocidad 0,5». ¿Conviene añadir `MediaPlayer.clock(LongSupplier timeMs)`? El reproductor seguiría ese
  reloj: pausa si no avanza, hace *seek* si retrocede y calcula la velocidad a partir de la diferencia. Serviría a
  editores, repeticiones y cualquier host con línea de tiempo (§5.4).
  
No me convence. Lo ideal es abstraer y convertir en API el MasterClock, dando un mayor control sobre el reloj.
dicho eso, hace falta oficializar (con test de implementacion y regresion) el soporte para la reproduccion inversa (Velocidad negativa)

Abstrayendo MasterClock, creando DefaultClock, SimpleClock(LongSupplier, FloatSupplier) y permitir implementaciones personalizadas, probando el soporte a velocidades negativas y mejorando el control del reloj da muchisimo mas alcance a los dependientes.

## 10. Decisiones del owner

| Fecha | Tema | Decisión | Sección |
|---|---|---|---|
| 2026-12-08 | Registro | Entra. El descarte previo respondía al estado experimental, no a una regla absoluta | §3.3 |
| 2026-12-08 | APS | No se implementa hasta completar su especificación | §3.2 |
| 2026-12-08 | FFmpeg e imágenes | FFmpeg nunca decodifica imágenes; WaterMedia provee esos codecs | §3.3 |
| 2026-12-15 | Codecs | Procesadores de datos sin división audio/video; nombres `String` compartidos entre registro y contenedor | §3.3 |
| 2026-12-15 | Mux y demux | El componente faltante. La salida es la entrada invertida, y el remultiplexado sigue el mismo camino | §2 |
| 2026-12-15 | Decoder | Espejo de `Encoder`, sin división por tipo | §3.3 |
| 2026-12-15 | Fallback | Varios codecs por preferencia, omitiendo los no disponibles; el contenedor lanza si no admite uno | §3.5 |
| 2026-12-15 | Disponibles | El contenedor lista únicamente los codecs disponibles | §3.2 |
| 2026-12-15 | Reproductores | Gestionan `Demuxer` y decoders en sus hilos, con paridad al 100 % | §5.1 |
| 2026-12-15 | Resamplers | Propios de WaterMedia o de FFmpeg | §3.7 |
| 2026-12-15 | Miniaturas | Pertenecen a PlayerAPI | §5.3 |
| 2026-12-15 | BCn | Un codec más, no un caso especial | §5.2 |
| 2026-12-16 | Muldex | Clase con constantes. «Muldex» es un término real | §3.2 |
| 2026-12-16 | Registro | Por sentido: `(name, kind, decoder, encoder)`, sin sobrescrituras | §3.3 |
| 2026-12-16 | Pistas | Declaradas. Un `Muldex` con video exige pista de video | §3.5 |
| 2026-12-16 | Tiempo | Todo en milisegundos (`ms`) | §3.9 |
| 2026-12-16 | GPU | `VirtualFrame extends IFrame` (descargable, pero pensada para que la GPU lea su ubicación directa) | §3.9 |
| 2026-12-16 | BCn | Codec en `api/codecs` usado por PlayerAPI como caché. Lo más óptimo primero. Tamaño de salida en la clave | §5.2 |
| 2026-12-16 | Nombre | `Transmuxer` | §3.6 |
| 2026-12-16 | Lossless | Entra, permitiendo aprovechar FFmpeg GPL aportado por el usuario | §3.8 |
| 2026-12-16 | Effort | Paridad con los niveles disponibles | §3.8 |
| 2026-12-16 | Layout | Óptimo por defecto | §3.4 |
| 2026-12-16 | Propiedad | Cerrar un componente cierra su flujo de entrada; los búferes solo se liberan de referencia | §3.11 |
| 2026-12-16 | Independencia | WATERMeDIA no depende de Minecraft; las soluciones sirven para cualquier host | §5.4 |
| 2026-12-24 | BCn | Codificar exige los binarios ISPC, provistos solo por WaterMedia: Binaries (no configurable) | §5.2 |
| 2026-12-25 | DDS | Abrirlo no exige ISPC. Formato sin demultiplexación ni decodificación (búfer directo) | §5.2 |

Interpretaciones propuestas para confirmar:
- «Lo más óptimo» en BCn: BC1 sin transparencia, BC3 con ella y BC7 solo a petición.
- «Búfer directo» en DDS: `decode` devuelve los bloques sin copia, `openDemuxer` lo rechaza y, al no haber decoder por
  software, un motor sin soporte BCn no lo muestra.
- «Paridad con los niveles disponibles»: los 10 nombres de x264 proyectados sobre la escala de cada encoder.
- «Layout óptimo»: el que el decoder entrega sin conversión (`BGRA` en color, `GRAY` en JPEG en escala de grises, como
  hoy).
- «Cerrarlo cierra su dato»: aplica también a los verbos de un solo paso, incluido `sniff`.
- `register` acepta `null` en el sentido ausente del codec o del contenedor.
- `ImageMetadata` se renombra a `MediaMetadata` porque ya no aplica solo a imágenes.

Restricciones de Java (verificadas con `javac`, 2026-12-15):
- `WEBM(VP8, VP9)` con constantes declaradas dentro del propio `enum` produce `illegal forward reference`; por eso viven
  en `Codec`.
- `PNG(PNG)` produce `self-reference in initializer`; por eso se escribe `Codec.PNG` (y se mantiene igual con `Muldex`
  como clase).
- Dos sobrecargas `register(String, Class<? extends Decoder>)` y `register(String, Class<? extends Encoder>)` causan
  `name clash` por *type erasure*. La firma con ambas clases en una sola llamada evita la colisión.

Compatibilidad con `CODE-MAP.md`: no se añaden flags a `Muldex` (idea descartada), `api/codecs` sigue sin importar
`api/player` y se conservan íntegras las APIs de chunks PNG y bloques GIF.

## Anexo A: diagnóstico e inventario actual (2026-12-08)

### A.1 Diagnóstico por precepto

| # | Precepto | Estado actual en el código |
|---|---|---|
| 1 | A prueba de errores de uso | `CodecsAPI.encoder(Container.PNG, file, new Encoder.Video(VideoCodec.PNG, 512, 512, RGBA, 1), null)`: el formato se repite dos veces, una imagen fija exige `fps` y sobra un `null`. `ImageReader.next()` devuelve un búfer reutilizado. `decode()` entrega `GRAY` únicamente para JPEG en escala de grises. `ImageData` utiliza arreglos paralelos (`frames[]`, `delays[]`). |
| 2 | A prueba de modelos sencillos | Tres patrones distintos de iteración: `ImageReader.hasNext()/next()` (lanza al final), `BcReader.next()` (`null` al final) y `FrameQueue.peek()/next()`. `Encoder.video` usa microsegundos; el resto, milisegundos. `decode(InputStream)` deja el flujo abierto; `encoder(OutputStream)` lo cierra. `sniff` devuelve `IMAGE` para formatos sin lector (BMP, TIFF, AVIF…). |
| 3 | Abstracción | No existe un tipo `Codec`. `VideoCodec.PNG` y `VideoCodec.GIF` figuran como «video». Hay tres descripciones de pista (`ImageData.Scan`, `FFTranscoder.VideoInfo/AudioInfo`, `FFDecoder.AudioStream`) y dos tipos `Video` de codificación (`Encoder.Video`, `FFTranscoder.Video`). `BcReader` no es un `ImageReader`. `ImageMetadata` solo cubre imágenes. Nada separa contenedor (mux/demux) de codec. |
| 4 | Todos los codecs | Decodificación pública: 6 formatos de imagen. Codificación: 6 codecs de video y 5 de audio en enums cerrados. FFmpeg decodifica todo lo demás, pero solo tras `FFDecoder` (exige un `Host` con 6 callbacks, solo admite `URI` y entrega `AVFrame`). |
| 5 | Registro | No existe. |
| 6 | Ergonomía (*sugar*) | `EnumSet.of(...)` y `EnumSet.noneOf(...)` en cada constante de `Container`. Más de 50 sentencias `if` con firmas `byte[]` en `sniff`. 21 constantes `METAKEY_*` en la fachada. |
| 7 | Casos de uso | Reproductor: cubierto (interno). Recodificación: `FFTranscoder` interno (`URI` → `Path`). Grabación: `FFEncoder` solo en software y en el hilo llamador. Extracción de frames de video, audio a PCM y `probe`: inexistentes en la API pública. |
| 8 | Entradas | `byte[]`, `ByteBuffer` e `InputStream` solo para imágenes. FFmpeg solo acepta `URI`. |

### A.2 Entradas: fuente codificada (demux, probe, transmux)

| Entrada | Hoy | Posible | Nota |
|---|---|---|---|
| `byte[]` | `decode` | todos los verbos | `ByteBuffer.wrap` |
| `ByteBuffer` (heap, directo, mapeado) | `decode`, `reader`, `sniff`, `BcReader`, `PngChunk.read` | todos los verbos | con *seek*, sin copia; tope de 2 GiB |
| `InputStream` | `decode` (lee todo, tope 512 MiB), `sniff` (4096 bytes), `PngChunk.read` | todos los verbos | sin *seek* |
| `Path` | no | todos los verbos | FFmpeg lo abre nativo, sin tope de 2 GiB |
| `URI` + `HttpHeaders` | `FFDecoder`, `FFTranscoder.Job`, `FFTranscoder.probe` (internos) | interno para PlayerAPI (reproductores y miniaturas) | http(s), file, hls, dash, rtmp, rtsp, udp, rtp |
| `Track` (audio separado por `URI`) | `FFDecoder.AudioChoice`, `FFTranscoder.Job.track` | interno | suministrado por las plataformas |
| `SeekableByteChannel` / `FileChannel` | no | opcional | *seek* genérico sin cargar en memoria |
| `MRL.Source` | solo reproductores | no | `api/codecs` nunca importa `api/player` (`CODE-MAP.md` §1) |

### A.3 Entradas: datos crudos (mux)

| Entrada | Hoy | Posible |
|---|---|---|
| Píxeles `ByteBuffer` + `PixelFormat` + ancho/alto | `Encoder.video(frame, ptsUs)`: 8 bits, todo layout crudo en FFmpeg (`GRAY`, `RGB`, `RGBA`, `BGRA`, `YUYV`, `UYVY`, `NV12`, `NV21`, `YUV420P/422P/444P`, `YUVA420P/422P/444P`); PNG y GIF: `RGBA`, `BGRA`, `RGB`, `GRAY` | `Frame` (con o sin tiempo), `ImageData` completo, `int[]` ARGB, 10/12/16 bits |
| PCM `ByteBuffer` + `SampleType` | `Encoder.audio(samples)`: `U8`, `S16`, `S32`, `FLT`, `DBL`, 1 a 8 canales, 4 000 a 384 000 Hz, intercalado | `Samples` (con su tiempo) |
| Paquetes comprimidos | no (solo dentro de `FFTranscoder`) | `Packet` para remultiplexado manual |
| Tiempo | `ptsUs` creciente por frame; el audio corre desde cero | sin tiempo (frame `N` en `N / fps`), o `timeMs` |

### A.4 Entradas: parámetros

| Parámetro | Hoy |
|---|---|
| Layout solicitado al decodificar | `PixelFormat`: `BGRA`, `RGBA` o `GRAY` (`null` = el del lector) |
| Filtros | `ReaderFilter`, `DownscaleFilter(scale \| w, h \| w, h, scale)` |
| Contenedor de salida | `Container`: `PNG`, `GIF` (propios); `MP4`, `MOV`, `MKV`, `WEBM`, `OGG`, `MP3`, `M4A` (FFmpeg). `WEBP`, `JPEG`, `NETPBM`, `SVG` solo decodificación |
| Codecs | `VideoCodec`: `PNG`, `GIF`, `H264`, `HEVC`, `AV1`, `VP8`, `VP9`, `PRORES`. `AudioCodec`: `PCM`, `OPUS`, `AAC`, `MP3`, `FLAC` |
| Pista de video (codificación) | `Encoder.Video(codec, width, height, format, fps 1..1000, quality 0..100, repeat)` |
| Pista de audio (codificación) | `Encoder.Audio(codec, sampleRate, channels, type, bitrate)` |
| Recodificación | `FFTranscoder.Video(codec o null = copiar, bitrate, fps, effort, hardware)`, `Audio(codec o null, bitrate)`, `Effort {FAST, BALANCED, BEST}`, título, autor |
| Elección de audio | `FFDecoder.AudioChoice(tracks, track, stream, language)` |
| *Seek* | `FFDecoder.seek(targetMs, precise)`, `ImageReader.reset()` |
| Configuración | `codecs.maxImageSourceSize`, `codecs.png.*`, `codecs.svg.maxSize`, `codecs.vp8.brokenTokens`, `codecs.ffmpeg.{disable, customPath, hardwareAccel, cache, cacheMaxResponse, analyzeDuration, probeSize}` |

### A.5 Salidas: datos decodificados

| Salida | Hoy | Posible |
|---|---|---|
| Todas las imágenes | `ImageData(frames[], format, width, height, delays[], duration, repeat)` | `ImageData` compuesto por `Frame` |
| Una imagen | `ByteBuffer` de `ImageReader.next()` (reutilizado) + `delay()`, copia parcial con `copyTo(dst, since)` | `Frame` propio del llamador |
| Bloques comprimidos | `BcReader.Block(blocks, delayMs)`: BC1, BC3, BC7 | `Frame` en BC1, BC3 o BC7 sobre el búfer de origen (§5.2) |
| Video | `AVFrame` en `FrameQueue.Slot` (interno). Vulkan: el frame permanece en GPU | `Frame` en `BGRA`, `RGBA`, `RGB`, `GRAY` o `VirtualFrame` |
| Audio | PCM convertido al `Pcm(type, channels)` del motor (interno) | `Samples` |
| Paquetes | `AVPacket` en `PacketQueue` (interno) | `Packet` |
| Miniatura | no | PlayerAPI (§5.3) |
| Otros | no | carátula adjunta, subtítulos como texto, forma de onda |

### A.6 Salidas: información

| Salida | Hoy | Posible |
|---|---|---|
| Tipo | `MediaType` de `sniff` (`IMAGE`, `VIDEO`, `AUDIO`, `SUBTITLES`, `UNKNOWN`) | igual, más los contenedores registrados |
| Forma de una animación | `ImageData.Scan(frameCount, delays, duration, repeat)` y getters en el lector (`width`, `height`, `pixelFormat`, `averageFps`, `variableFrameRate`, `name`) | un único `MediaInfo` |
| Pistas de un medio | `FFTranscoder.Info(durationMs, VideoInfo(codec, name, width, height, fps, bitrate), AudioInfo(codec, name, sampleRate, channels, bitrate))` (interno) | `MediaInfo.Track` |
| Metadatos | `ImageMetadata`: `title`, `description`, `authors`, `copyright`, `comments`, `creationTime`, `software`, `source` y `values()` (ICC, EXIF, XMP, orientación, repeticiones, 15 claves PNG, extensiones GIF) | `MediaMetadata` para audio y video (álbum, género, idioma, rotación) |
| Estado | `ffmpegLoaded()`, `ffmpegError()`, `vulkanDecode()` | `Muldex.decoders()`, `Muldex.encoders()`: disponibilidad en la instalación actual |

### A.7 Salidas: datos codificados y errores

| Salida | Hoy | Posible |
|---|---|---|
| Archivo `Path` | PNG/APNG y GIF directo; FFmpeg escribe `<file>.part` y renombra | igual |
| `OutputStream` | propios: directo; FFmpeg: archivo temporal copiado al cerrar | directo en contenedores que no actualizan cabecera (MKV, TS, MP4 fragmentado) |
| Memoria | no | `byte[]` (envío de imágenes por red) |
| Remultiplexado | `FFTranscoder.run()` a `Path`, `progress()` 0..1, `cancel()` | también a `OutputStream` |
| Piezas | records de chunks PNG y bloques GIF (`toBytes()`, `toChunk()`) | igual; se conservan íntegros (`CODE-MAP.md` §1) |

Errores actuales: `CodecException` (datos corruptos o sobre presupuesto), `UnsupportedFormatException` (válido pero no
soportado), `IOException` (FFmpeg o disco), `IllegalArgumentException`/`IllegalStateException` (uso incorrecto) y
`NoSuchElementException` (fin de `next()`).

## Anexo B: ReplayMod en CodecsAPI (2026-12-13)

Otra sesión sustituyó el encoder por CLI de FFmpeg de ReplayMod por `CodecsAPI.encoder` (borrador en 1.18.2, revertido).
ReplayMod no adopta WATERMeDIA (B.3), pero sirve como caso de referencia. Cada fila fue verificada contra el código de
ambos repositorios («Confirma» = ya estaba contemplado en la propuesta).

### B.1 Codificación

| # | Comportamiento actual de WATERMeDIA | Comportamiento de ReplayMod | En la propuesta |
|---|---|---|---|
| 1 | `Encoder.Video` solo acepta `quality` (CRF) | Presets «Custom Bitrate» con `-b:v %BITRATE%` (`RenderSettings.java:64`) | Confirma `Encoding.bitrate` (§3.8) |
| 2 | `quality` 100 equivale a CRF 12 en x264 y `FFEncoder` elige 4:2:0 siempre que el codec lo ofrece | «MKV - Lossless» usa `-qp 0` sin `pix_fmt`; FFmpeg selecciona 4:4:4 desde BGRA (`:70`) | `Encoding.lossless` (§3.8). ⚠ Los nativos LGPL usan OpenH264, sin CRF ni *lossless* |
| 3 | Un único tamaño de entrada y salida; el escalador usa `SWS_BILINEAR` | Antialiasing a 2×, 4× y 8× reducido con `-filter:v scale` (`:306`) | Tamaño declarado en `muxer.video(...)` con `SWS_AREA` en factores enteros (§3.5, §3.7) |
| 4 | x264 fijo en `veryfast` | `ultrafast` (Potato, Lossless), `medium` (Custom Bitrate), `slow` (YouTube) | `Encoding.Effort` de 10 niveles (§3.8) |
| 5 | `video(frame, ptsUs)` convierte µs a ticks de 90 kHz | El tiempo es el índice del frame (`VideoRenderer.java:812`) | Confirma `Frame.of(...)` sin tiempo: frame `N` en `N / fps` (§3.5) |
| 6 | Codifica en el hilo llamador | FFmpeg en otro proceso; el pool le reserva un núcleo (`Pipeline.java:49`). Renders 4K/8K 360 | `Muxer` con hilo propio (§8) y `Encoding.hardware` |
| 7 | `close()` sin frames borra el `.part` y lanza `IllegalStateException`. Cancelar a mitad deja un archivo válido truncado | `FFmpegWriter.abort()` e ignorado de errores tras abortar | `muxer.abort()` (§3.5) |
| 8 | Un lado impar aumenta un píxel y el escalador estira la imagen | La interfaz rechaza tamaños impares en presets `yuv420` (`GuiRenderSettings.java:445`) | Pregunta abierta en §9 |
| 9 | `Encoder` no escribe etiquetas; `FFTranscoder` escribe título y autor | Inyecta metadatos 360 y estéreo en el MP4 tras codificar (`MetadataInjector.java:61`) | `Encoding.metadata` (§3.8) |
| 10 | No existe consulta de disponibilidad de codificación | Ocultaría presets: nativos LGPL sin x264 o Binaries ausente | Confirma `Muldex.encoders()` (§3.2), solicitado también por el owner |
| 11 | `Container.PNG` escribe imagen o APNG. Sin EXR ni `PixelFormat` float | Secuencias PNG (`PNGWriter.java:64`) y EXR float con capa de profundidad (`EXRWriter.java`) | Idea en §8 (EXR descartado en `CODE-MAP.md` `# NOTES`) |
| 12 | Ningún codec de video con alfa en `Container` | «Include alpha» solo en PNG y EXR | `Encoding.alpha` (§3.8); codecs en §8 |
| 13 | `FFTranscoder.Video` recibe `bitrate` y `Effort`, sin `quality` | Re-encode de YouTube: `-preset slow -crf 16` (`YoutubeUploader.java:44`) | `Transmuxer` comparte `Encoding` (§3.6) |

Funcionó sin cambios: búferes directos BGRA leídos de OpenGL sin copia, MP4 con *faststart* y renombre del `.part`, y
`FFTranscoder` con `URI` `file:`.

Matizaciones a la evidencia recogida (fuente entre paréntesis):
- #3: `SWS_BILINEAR` no introduce *aliasing* al reducir. `libswscale` ensancha el filtro según el factor
  (`filterSize = 1 + sizeFactor * srcW / dstW`, `libswscale/utils.c:308`), por lo que a 1/8 suaviza en exceso.
  `SWS_AREA` calcula el promedio exacto que espera el *supersampling*.
- #5: a 60 fps con µs truncados, los saltos quedan en 1499, 1500 y 1501 ticks (cálculo sobre `FFEncoder.java:168`).
- #8: recortar por metadatos no permite lados impares en 4:2:0. H.264 y HEVC recortan en múltiplos de 2 píxeles en
  4:2:0 (inferencia a partir de las especificaciones: `CropUnitX = SubWidthC`).
- #9: el muxer de MP4 lee 360 y estéreo de `codecpar->coded_side_data` del flujo (no de los frames) y en modo MP4 exige
  `strict_std_compliance` en `unofficial` (`libavformat/movenc.c:3259-3273`). MKV los lee del mismo modo.

### B.2 Reproductores dentro de una repetición o render (base de §5.4)

| # | Comportamiento actual de WATERMeDIA | Comportamiento de ReplayMod |
|---|---|---|
| 14 | Los reproductores avanzan con `nowMs()` (`MediaPlayer.java:1023`). El modo seguidor corrige con `seekQuick` pasada la tolerancia (1 s por defecto, configurable con `tolerance(ms)`), sin ajustar velocidad | El host gobierna el tiempo: velocidad `0..N`, pausa y saltos atrás que reinician el mundo (`FullReplaySender.java:1039`) |
| 15 | `FFMediaPlayer` descarta frames con retraso superior a `skipThresholdMs` (5 duraciones de frame, `MasterClock.java:407`) y nunca hace esperar al render | El render avanza `1 / fps` de juego por frame de salida sin depender del reloj de pared. Activa FREX «Flawless Frames» en cada render |
| 16 | El audio de `ALEngine` no sigue las categorías de sonido de Minecraft | Silencia todas las categorías salvo MASTER durante el render (`VideoRenderer.java:394`) |

FREX y las categorías de sonido son propios de Minecraft, por lo que quedan fuera del core; §5.4 cubre el problema de
forma agnóstica para cualquier host.

### B.3 Adopción (por qué ReplayMod declinó)

- #17: al publicar, `gradle/common.gradle:70` escribe cada versión de `minecraftversions` en el `fabric.mod.json` del
  core como coincidencia exacta (1.18.2, 1.19.2, 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2 y 26.3). Fabric no carga
  WATERMeDIA en ninguna otra (p. ej., 1.20.4). ReplayMod publica unas 37 versiones, por lo que no encaja ni como
  dependencia opcional. `CODE-MAP.md` §4 documenta la coincidencia exacta como deliberada, así que no se replantea aquí.
- #18: WATERMeDIA exige Java 17 y Minecraft 1.18.2. La rama principal de ReplayMod sigue en 1.16.4 con Java 8 y da
  soporte desde 1.8.9 hasta 1.17.1, lo que le obligaría a mantener dos encoders.
- #19: el Javadoc de `CodecsAPI` marca `encoder` como experimental y desaconseja su uso por mods (`CodecsAPI.java:63`).
  Además, la compatibilidad entre la licencia DPS (no comercial) y la GPL-3.0 de ReplayMod sería una cuestión que
  *upstream* evaluaría (no constituye asesoramiento legal).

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
