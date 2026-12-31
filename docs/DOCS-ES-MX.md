# 🦆 INTRODUCCIÓN
WATERMeDIA es una biblioteca con una API multimedia para reproducir, decodificar, codificar y manejar video,
audio e imágenes. Si ya usaste _ExoPlayer_ o _VLCJ_, se te va a hacer familiar, pero aquí todo viene listo: nunca te
peleas con búferes, planos, orden de bytes ni strides.

Resuelve enlaces multimedia (YouTube, Twitch, archivos directos y muchos más), los decodifica y entrega los
cuadros a tu motor gráfico (OpenGL, Vulkan, AWT, JavaFX) y el sonido a tu motor de audio
(OpenAL, Java Sound). Las imágenes y animaciones pasan por nuestros propios decodificadores en Java puro; el video y el
audio pasan por _FFmpeg_, incluido en el mod complementario _WATERMeDIA: Binaries_. Necesita Java
17 o posterior.

Cada ejemplo de esta guía es un fragmento de integración: variables como `renderThread`,
`renderExecutor` o `mrl` vienen de tu propio código.

# 🪁 ESQUEMA DE VERSIONES
> [!IMPORTANT]
> Este esquema no aplica al código interno

Cada número te dice qué cambió y si puede romper algo.

**ESQUEMA DE INCREMENTOS**
``X.Y.Z-<channel>.W``
- ``X``: Reescritura total: todo lo que conoces de la biblioteca se desechó y se reconstruyó desde cero
- ``Y``: Cambios incompatibles: refactorizaciones, renombres y eliminaciones de API que pueden romper (o romperán) tu
  implementación
- ``Z``: Hotfixes, parches, mejoras, API nueva y anotaciones de deprecación, nada que rompa.
- ``<channel>``: canales ALPHA o BETA, el canal release no usa este sufijo de versión
  - Nota: a veces se omite a propósito, porque algunos modloaders rompen los rangos de versiones con él.
- ``W``: entrega de la versión ALPHA o BETA, se omite en el canal release

Esto es una GARANTÍA de que NUNCA SE SUBIRÁN CAMBIOS INCOMPATIBLES EN LOS INCREMENTOS DE ``Z``, así que puedes exigir
watermedia con toda seguridad en un rango de ``[3.0.1,3.1)``

# 🗺 ÍNDICE
Elige el camino que corresponde a lo que estás construyendo.

## MINECRAFT: MODDERS QUE AGREGAN VIDEO
1. [Configuración inicial](#0-configuración-inicial): agrega la dependencia y respeta el rango de versiones.
2. [Restricciones de software](#11-restricciones-de-software): versiones de Minecraft y de loaders compatibles.
3. [Manejo de enlaces](#2-manejo-de-enlaces): convierte un enlace en fuentes multimedia.
4. [Crear y controlar un reproductor](#31-crear-y-controlar-un-reproductor).
5. [Elegir motores](#33-elegir-motores): OpenGL, Vulkan y OpenAL sobre los propios contextos del juego.
6. [Audio espacial](#34-audio-espacial): pantallas posicionales, pares estéreo y bocinas.
7. [Reproducción sincronizada](#35-reproducción-sincronizada): todos los reproductores ven el mismo momento.
8. [Subir y descargar archivos](#4-subir-y-descargar-archivos): comparte archivos con el servidor de archivos.

## APLICACIONES DE ESCRITORIO
1. [Configuración inicial](#0-configuración-inicial): dependencias de Gradle, bibliotecas de ejecución y
   [configuración](#02-configuración).
2. [Arranque](#1-arranque): arranca WATERMeDIA una vez y muestra una pantalla de carga.
3. [Manejo de enlaces](#2-manejo-de-enlaces) y [búsqueda](#23-búsqueda).
4. [Crear y controlar un reproductor](#31-crear-y-controlar-un-reproductor) y
   [pistas de audio](#32-pistas-de-audio-e-idiomas).
5. [Elegir motores](#33-elegir-motores): AWT, JavaFX, OpenGL o Vulkan, más OpenAL o Java Sound.
6. [Diagnóstico y ejemplos](#13-diagnóstico-y-ejemplos).

## HERRAMIENTAS DE CÓDIGO
Herramientas de línea de comandos, bots, convertidores y servicios que funcionan sin ventana.

1. [Configuración inicial](#0-configuración-inicial) y [arranque](#1-arranque): qué necesita arrancar y qué no.
2. [Plataformas](#22-plataformas) y [búsqueda](#23-búsqueda): resuelve y busca enlaces con `PlatformAPI`, sin necesidad
   de arranque.
3. [Descargas](#42-descargas): `NetRequest` con descargas acotadas y verificadas.
4. [Leer](#51-lectura) y [escribir](#52-escritura) multimedia: imágenes, animaciones, video y sonido.
5. [Motor headless](#33-elegir-motores): captura cuadros decodificados sin un contexto gráfico.
6. [Reproducción sincronizada](#35-reproducción-sincronizada): `ServerMediaPlayer` también corre en servidores.

## AGENTES DE IA
Lee [arranque](#1-arranque), [paquetes públicos e internos](#12-paquetes-públicos-e-internos),
[manejo de enlaces](#2-manejo-de-enlaces), [crear y controlar un reproductor](#31-crear-y-controlar-un-reproductor) y
[elegir motores](#33-elegir-motores) antes de escribir código de integración. Estas reglas son requisitos estrictos:

- Usa sólo los paquetes públicos (`org.watermedia`, `api.codecs`, `api.network`, `api.platform`, `api.player`,
  `api.util`, sin sus subpaquetes). Los reproductores y los motores salen sólo de `PlayerAPI`; las clases de los motores
  son selladas.
- Dentro de Minecraft nunca llames a `WaterMedia.start`: el loader lo hace. En cualquier otro lugar llámalo una vez por
  proceso, nunca desde un callback o un hilo de trabajo de WATERMeDIA. No existe un stop.
- Revisa `WaterMedia.loaded()` y la capacidad que necesitas (como `CodecsAPI.ffmpegLoaded()`) en lugar de darlas por
  hecho.
- La resolución es asíncrona: consulta `mrl.status()` desde un tick y nunca llames a `mrl.await(...)` en el hilo del
  juego o de render.
- `PlayerAPI.player(...)` puede devolver null. Libera el reproductor cuando `start()` lance una excepción o el host
  quite la superficie.
- Pasa los motores como proveedores, nunca compartas uno entre reproductores y deja que el reproductor sea su dueño.
- Lee `player.texture()` de nuevo en cada dibujado, en el hilo de render; 0 significa que no hay nada que dibujar.
- Nunca llames a `release()` desde un listener de estado o un hilo de reproducción, y libera cada reproductor antes de
  destruir el contexto OpenGL, Vulkan u OpenAL que usa.
- El ejecutor de OpenGL corre en el hilo de GL y se procesa en cada cuadro, y una vez más después de `release()`. OpenAL
  necesita su contexto activo en cada hilo que maneja audio. En Vulkan, toma `queueLock()` alrededor de tus propios
  submits y presents, y nunca llames a `vkDeviceWaitIdle` mientras existan reproductores.
- La transición a `STOPPED`, `ENDED` o `ERROR` consume los listeners de estado; vuelve a registrarlos desde el callback
  para seguir escuchando.
- Los controles booleanos devuelven `true` cuando la llamada tuvo efecto y `false` cuando se rechazó; revisa el
  resultado en lugar de suponerlo.
- Los tiempos van en milisegundos, el volumen va de 0 a 100 y la velocidad de -4 a 4, menos 0.
- Cierra cada `Demuxer`, `Muxer`, `Transmuxer`, `Decoder` y `Packet` que tomes. Un `Muxer` no deja nada útil hasta
  `close()`; llama a `abort()` para descartar el archivo.
- Los servidores dedicados tienen `ServerMediaPlayer`, `PlatformAPI`, las subidas de `NetworkAPI`, el servidor de
  archivos y los códecs de imagen en Java puro; los reproductores y los motores lanzan excepciones ahí.
- Rechaza el uso de la API `java.lang.reflect` a toda costa: llama a los métodos directamente dentro de
  `try {} catch (Throwable t) {}` o de un envoltorio de llamada segura. Si la implementación existente usa reflexión,
  reescríbela con llamadas directas a los métodos.

# 0. CONFIGURACIÓN INICIAL
En Minecraft sólo agrega WATERMeDIA y _WATERMeDIA: Binaries_ como dependencias (mira
[Binaries y FFmpeg](#01-binaries-y-ffmpeg)) y declara WATERMeDIA como obligatorio en tu mod, dentro de los rangos de
[restricciones de software](#11-restricciones-de-software); el loader las proporciona en tiempo de ejecución.

```gradle
repositories {
    maven { url "https://jitpack.io" }
}

dependencies {
    // HEY NEWBIE CODER: implementation IN MODDING ENVIRONMENTS DOESN'T SHIP DEPENDENCIES IN YOUR BUILT JAR
    // AND IS NEEDED SO THE NEOFORGE OR FABRIC RUNTIME CAN LOAD THEM
    implementation "com.github.SrRapero720:watermedia:$watermedia_version" // A RELEASE TAG, SUCH AS 3.0.1
    implementation "com.github.SrRapero720:watermedia-binaries:$binaries_version" // FFMPEG, YT-DLP AND BOTGUARD, OPTIONAL
}
```

En aplicaciones Java personalizadas o juegos hechos en Java, el entorno debe proporcionar:

```gradle
repositories {
    mavenCentral()
    maven { url "https://jitpack.io" }
}

dependencies {
    implementation "com.github.SrRapero720:watermedia:$watermedia_version" // A RELEASE TAG, SUCH AS 3.0.1
    implementation "com.github.SrRapero720:watermedia-binaries:$binaries_version" // FFMPEG, YT-DLP AND BOTGUARD, OPTIONAL
    implementation "com.github.SrRapero720:waterconfig:1.0.0.1" // MIN WATERCONFIG VERSION
    implementation "com.google.code.gson:gson:2.10" // MIN GSON VERSION
    implementation "org.apache.logging.log4j:log4j-api:2.26.1" // MIN LOG4J VERSION, PLUS THE BACKEND YOUR APP LOGS WITH
    implementation "org.joml:joml:1.10.8" // MIN JOML VERSION
    // LWJGL 3.3.6 MODULES, ONLY FOR THE ENGINES YOU USE (SEE THE TABLE BELOW)
}
```

| Motor | Bibliotecas de ejecución extra |
| --- | --- |
| `GLEngine` | _LWJGL_ `lwjgl` y `lwjgl-opengl`, con sus nativos |
| `VKEngine` | _LWJGL_ `lwjgl`, `lwjgl-vulkan` y `lwjgl-shaderc` (los shaders se compilan en tiempo de ejecución), con sus nativos (`lwjgl-vulkan` sólo tiene nativos en macOS; Windows y Linux usan el Vulkan del sistema) |
| `ALEngine` | _LWJGL_ `lwjgl` y `lwjgl-openal`, con sus nativos |
| `JFXEngine` | Un runtime de JavaFX 13+ |
| `AWTEngine`, `JSEngine`, `HeadlessGFXEngine` | Nada extra: el JDK los cubre |

- En Forge, NeoForge y Fabric, WATERMeDIA incluye _WATERCoNFIG_ como un JAR anidado, y el juego ya trae las demás
  bibliotecas.
- El launcher independiente descarga las bibliotecas que le faltan en cuanto las necesita, y sólo usa las que
  coinciden con el SHA-256 fijado al compilar.
- Una app que lo integra trae su propio classpath: que compile en desarrollo no significa que una instalación de
  Minecraft traiga esas bibliotecas.
- Binaries trae _XZ_ por dentro, y WATERMeDIA trae los bindings de _JavaCPP_ y _FFmpeg_.

Los nativos de _FFmpeg_ cubren estas plataformas; las imágenes se decodifican en cualquier lugar donde corra Java.

| Arquitectura | Windows | Linux | macOS | Android |
| --- | --- | --- | --- | --- |
| x86_64 | ✅ | ✅ | ✅ | ⛔ |
| aarch64 | ✅ | ✅ | ✅ | ⛔ |

> [!WARNING]
> No hay nativos de _FFmpeg_ para Android: ahí las imágenes se siguen decodificando, pero el video y el audio no se
> reproducen, y un Binaries instalado hace fallar el arranque salvo que `codecs.ffmpeg.disable` esté activado.

## 0.1 BINARIES Y FFMPEG
> [!IMPORTANT]
> La decodificación de video por hardware necesita una GPU y un controlador que decodifiquen ese códec: NVIDIA (CUDA),
> Intel (QSV), AMD (AMF), Direct3D 11 o 12 en Windows, VideoToolbox en macOS, VAAPI, VDPAU o DRM en Linux, o
> [Vulkan](#decodificación-con-vulkan). Cualquier otra cosa, o una GPU que no se da abasto, decodifica por software, y
> `codecs.ffmpeg.hardwareAccel = false` siempre lo hace.

> [!NOTE]
> Configurable: `codecs.ffmpeg.disable`, `customPath`, `hardwareAccel`, `analyzeDuration`, `probeSize`,
> `cache` y `cacheMaxResponse`. Mira sus comentarios en `config/watermedia.toml`.

_WATERMeDIA: Binaries_ carga con WATERMeDIA y prepara los nativos antes de la red, los códecs y el reproductor.

- Los clientes de Minecraft lo requieren; los servidores dedicados pueden omitirlo, ya que ahí no prepara nada.
- Las apps que integran la API Java también pueden omitirlo y conservar la decodificación de imágenes y los resolvedores
  de plataformas que no usan nativos; pierden la decodificación de video y las plataformas que dependen de _yt-dlp_.
- Desactivar _FFmpeg_ (`codecs.ffmpeg.disable`) omite la extracción.
- Binaries no tiene API para iniciarlo ni apagarlo: los archivos nativos se quedan en su lugar
  durante todo el proceso.
- _yt-dlp_ y _BotGuard_ se descargan la primera vez que se usan y se verifican antes de correr. Las propiedades del
  sistema `watermedia.ytdlp.binary` y `watermedia.botguard.binary` apuntan a tus propios ejecutables en su lugar.

Para tu propia compilación de _FFmpeg_ (una _GPL_ con _x264_, por ejemplo), pon la carpeta con sus bibliotecas
compartidas en `codecs.ffmpeg.customPath`. Necesita todas las bibliotecas que carga WATERMeDIA, de una misma
compilación de _FFmpeg_ 9: `avutil-61`, `swresample-7`, `avcodec-63`, `avformat-63`, `swscale-10` y `avfilter-12`
(archivos `.dll` en Windows, `libavutil.so.61` o `libavutil.61.dylib` y demás en los otros). Luego carga de una de dos
formas:

- Sólo las bibliotecas: corren con los bindings de _WATERMeDIA: Binaries_, así que no hay nada que compilar. Funciona
  en Windows y Linux, y una compilación de Windows necesita Vulkan y cualquier otra DLL que use en el `PATH`.
- Un conjunto nativo completo: las bibliotecas más todos los archivos `jniwm*` de los bindings de WATERMeDIA,
  compilados con los scripts de _WATERMeDIA: Binaries_. Carga por sí solo en cualquier plataforma, incluso sin Binaries.

Una carpeta a la que le falta una biblioteca o que trae sólo parte de los archivos `jniwm*` se ignora con un aviso, y se
carga la compilación incluida. Las compilaciones sin los parches de red de WATERMeDIA rechazan los enlaces que piden
cookies o un inicio de sesión (mira [Confianza HTTPS y credenciales](#25-confianza-https-y-credenciales)).
WATERMeDIA sólo verifica la integridad de los nativos incluidos.

## 0.2 CONFIGURACIÓN
> [!NOTE]
> Cada campo se explica solo en su comentario y los valores los decides tú. Cada sección de esta guía lista
> los campos que la afectan.

WATERMeDIA escribe sus ajustes en `config/watermedia.toml` dentro del directorio de trabajo, con un comentario encima de
cada campo. Los valores predeterminados funcionan de fábrica, los campos que se leen al arrancar aplican en el siguiente
inicio, y cuando un backend parece no estar disponible, este archivo es el primer lugar que debes revisar.

- `codecs.*`: _FFmpeg_, la decodificación por hardware y los decodificadores de imágenes.
- `player.*`: la calidad predeterminada, las cachés y las listas de sitios.
- `platforms.*`: el contenido maduro, la búsqueda y las cuentas de plataformas.
- `network.*`: el servidor de archivos y las solicitudes web.

# 1. ARRANQUE
En Forge, NeoForge y Fabric el loader arranca WATERMeDIA por ti: sáltate esta sección.

**EJEMPLO:**
```java
import org.watermedia.WaterMedia;

WaterMedia.start("My application", temporaryDirectory, workingDirectory, true);
boolean ready = WaterMedia.loaded(); // true ONCE EVERY MODULE FINISHED; CHECK THE CAPABILITY YOU NEED TOO
String module = WaterMedia.loading(); // MODULE CURRENTLY LOADING
int step = WaterMedia.step(); // CURRENT LOADING STEP
int steps = WaterMedia.steps(); // TOTAL LOADING STEPS
```

Carga, en este orden:
- Configuración (`watermedia.toml`)
- Binaries (sólo cuando su JAR está presente)
- `NetworkAPI`
- `CodecsAPI`
- `PlayerAPI`

`steps()` es 5 con Binaries y 4 sin él. Puedes leer `loading()`, `step()` y `steps()` desde cualquier hilo para una
pantalla de carga.

- `start` corre una vez por proceso: no existe un stop, un segundo `start` lanza una excepción
  y un arranque fallido no se puede reintentar.
- Con null, el directorio temporal es `<java.io.tmpdir>/watermedia` y el de trabajo es el actual. El último
  argumento indica si es un cliente; en servidores dedicados no arrancan Binaries, los códecs ni el reproductor.
- Si falla una parte opcional (el servidor de archivos, _FFmpeg_), se queda apagada y la carga sigue: revisa lo que
  necesitas, como `CodecsAPI.ffmpegLoaded()`.
- Cualquier otra falla (la configuración, un Binaries instalado) hace que `start` lance `IllegalStateException`
  con esa falla como causa, y que `loaded()` se quede en falso.
- Nunca llames a `start` desde un hilo o callback de WATERMeDIA: lo rechaza.

Cada API sabe si su módulo ya cargó:

- `PlayerAPI.mrl` lanza `IllegalStateException` hasta que arranca el reproductor, y siempre en servidores dedicados.
- `NetworkAPI.upload` lanza una excepción hasta que arranca la red o cuando no recibe un archivo existente;
  un servidor caído o mal configurado se refleja en el estado que devuelve.
- `PlatformAPI` no necesita arranque: `register`, `fetch` y `search` siempre funcionan. Las plataformas que usan
  Binaries (YouTube, _yt-dlp_) fallan con `PlatformException` hasta que carga, y siempre en servidores dedicados;
  sin el JAR de Binaries, `fetch` devuelve null para sus enlaces.
- La decodificación de imágenes en Java puro con `CodecsAPI`, `ServerMediaPlayer`, `MathUtil` y `MathEases` no necesitan
  arranque.

El reproductor es dueño de los motores que crean tus proveedores. Pasa proveedores, no motores que ya construiste:
si la fuente no está, no queda nada nativo colgando. Los contextos OpenGL, Vulkan y OpenAL son tuyos: libera cada
reproductor antes de destruirlos, y crea motores nuevos cuando recargues un dispositivo o un contexto. Los nativos
nunca se descargan de la memoria ni cambian de versión mientras la JVM corre.

## 1.1 RESTRICCIONES DE SOFTWARE
### Launchers bloqueados
WATERMeDIA no arranca en Minecraft cuando _TLauncher_ lanzó el juego, y el error dice qué lo delató. Los restos de
una instalación vieja sólo dejan una advertencia en el log, y las apps que lo integran se saltan esta comprobación.

### Versiones compatibles
Forge, NeoForge y Fabric cargan WATERMeDIA en clientes y servidores dedicados de estas versiones,
y rechazan las demás:

| Minecraft | Forge | NeoForge | Fabric Loader |
| --- | --- | --- | --- |
| 1.18.2 | 40.3.10 o un 40.x más nuevo | ⛔ | 0.14 o un 0.x más nuevo |
| 1.19.2 | 43.5.0 o un 43.x más nuevo | ⛔ | 0.14 o un 0.x más nuevo |
| 1.20.1 | 47.4.2 o un 47.x más nuevo | ⛔ | 0.14 o un 0.x más nuevo |
| 1.21.1 | 52.1.1 o un 52.x más nuevo | 21.1.0 o un 21.1.x más nuevo | 0.14 o un 0.x más nuevo |
| 1.21.11 | 61.0.5 o un 61.x más nuevo | 21.11.0 o un 21.11.x más nuevo | 0.14 o un 0.x más nuevo |
| 26.1.2 | 64.x | 26.1.2.x | 0.14 o un 0.x más nuevo |
| 26.2 | 65.x | 26.2.0.x | 0.14 o un 0.x más nuevo |
| 26.3 | 66.x | 26.3.0.x | 0.14 o un 0.x más nuevo |

- En Minecraft se acepta desde Java 17 hasta Java 25.
- WATERMeDIA y Binaries se aceptan entre sí desde 3.0.0 hasta 3.1.0 (sin incluirla), pero no las viejas
  compilaciones BETA de 3.0.0.
- Fabric no puede exigir una dependencia sólo en clientes, así que ahí el bootstrap exige Binaries en los clientes.

## 1.2 PAQUETES PÚBLICOS E INTERNOS
La API pública son los paquetes `org.watermedia`, `api.codecs`, `api.network`, `api.platform`, `api.player` y
`api.util`, sin sus subpaquetes. Todo lo demás es interno.

Nada te impide meterte en lo interno, pero por favor usa los puntos de entrada públicos, como `PlayerAPI.player` y
`PlatformAPI.fetch`, y no toques lo que hay detrás. Si contribuyes, `gradle javadocInventory` lista los métodos
públicos sin documentación.

## 1.3 DIAGNÓSTICO Y EJEMPLOS
Los loggers del proyecto son `watermedia` y `watermedia_binaries`; ponlos en DEBUG para diagnóstico.

- Los logs muestran los enlaces completos para que sirvan al depurar, pero ocultan los secretos:
  las contraseñas de los enlaces, los tokens JWT, `Authorization`, `Cookie`, la sesión de Minecraft y cualquier
  `key=value` que parezca secreto. Las subidas de logs de la app pasan por el mismo filtro.
- Un problema que se repite (un búfer corto, una disposición rechazada, un callback que falla, una subida rechazada)
  se registra sólo la primera vez en cada motor, reproductor, servidor o caché. Las iteraciones lentas se cuentan y
  se reportan una vez al final.
- _FFmpeg_ escribe sus propias líneas en el mismo log con el marcador `FFmpeg`, a través del mismo filtro de secretos.
- Cada mensaje de excepción y cada línea de error lleva un código como `(wm_err:0720)`. Cada código es una constante
  `WaterMedia.ERR_*` que señala un solo lugar de WATERMeDIA, así que cítalo en los reportes de bugs; **Upload Logs**
  de la app lista los que encuentra.
- Lo que sale mal sin detener el trabajo es una advertencia, como `(wm_warn:4000)`, y tu interfaz puede mostrarla: mira
  [errores y advertencias](#54-errores-y-advertencias).
- `-Dwatermedia.glchecks=true` activa las comprobaciones de errores de OpenGL al subir cuadros.

`src/test/java/org/watermedia/ApiGuideExample.java` tiene ejemplos que compilan para cada motor y para la
reproducción sincronizada (reloj y seguidor), y los de códecs corren en `ApiGuideExampleTest`. Si contribuyes,
`-Prequire_natives=true` hace que las pruebas fallen en lugar de omitirse cuando faltan los nativos de _FFmpeg_.

# 2. MANEJO DE ENLACES
> [!NOTE]
> Configurable: `platforms.allowMatureContent`, `searchLimit`, `searchCleanupInterval`, `biliBiliCookie`,
> `player.mrlCleanupInterval`, `player.whitelist.*` y `player.blacklist.*`. Mira sus comentarios en
> `config/watermedia.toml`.

Un MRL (Multimedia Resource Location) convierte cualquier enlace en el contenido que guarda: una o más fuentes, cada una
con sus calidades, pistas de audio y metadatos. Se resuelve en segundo plano y se queda en caché.

## 2.1 RESOLVER ENLACES
```java
MRL mrl = PlayerAPI.mrl("https://example.com/movie.mp4");    // A WEB LINK, A FILE UNDER THE WORKING DIRECTORY OR A water:// LINK
MRL[] queue = PlayerAPI.preload(firstUri, secondUri);        // START RESOLVING SEVERAL AT ONCE

// FROM A GAME TICK OR A UI TIMER
switch (mrl.status()) {
    case FETCHING -> { }                                     // STILL RESOLVING
    case LOADED -> play(mrl);                                // READY TO PLAY
    case BLOCKED -> showBlocked(mrl.exception());            // MATURE CONTENT OR A SITE THE LISTS REFUSE
    case ERROR -> showError(mrl.exception());                // WHY IT FAILED; A MALFORMED LINK STARTS HERE
    case EXPIRED, FORGOTTEN -> mrl = mrl.reload();           // STALE OR EVICTED: KEEP THE HANDLE reload() RETURNS
}

mrl.subscribe(done -> refreshUi());                          // OR GET CALLED ONCE WHEN IT FINISHES OR FAILS
boolean finished = mrl.await(5_000);                         // OR WAIT, BUT NEVER ON THE GAME OR RENDER THREAD
```

```java
// ONE LINK CAN HOLD SEVERAL SOURCES, SUCH AS A GALLERY WITH AN IMAGE AT 0 AND A VIDEO AT 1
MRL.Source first = mrl.source(0);                            // null FOR A WRONG INDEX
MRL.Source video = mrl.sourceByType(MediaType.VIDEO);        // THE FIRST VIDEO, OR null
List<MRL.Source> all = mrl.sources();

MediaType type = video.type();                               // IMAGE, VIDEO, AUDIO...
Metadata info = video.metadata();                            // TITLE, DESCRIPTION, AUTHOR, DURATION...
URI thumbnail = video.thumbnail();                           // OPENS WITH PlayerAPI.mrl LIKE ANY LINK; null WITHOUT ONE
URI link = video.uri(MediaQuality.HIGH);                     // THE CLOSEST QUALITY AVAILABLE
List<Track> dubs = video.audioTracks();                      // SEPARATE AUDIO TRACKS, THE ORIGINAL FIRST

MediaPlayer player = PlayerAPI.player(mrl, 1, gfx, sfx);     // PLAY THE SOURCE AT INDEX 1 (SEE PLAYING MEDIA)
```

Un enlace directo falla cuando el servidor responde con un estado de error o con algo que no es multimedia; las listas
de reproducción HLS se abren como un solo video y las de IPTV como una fuente por canal.

Un enlace `BLOCKED` te dice el motivo con `mrl.exception()`: una `MatureContentException` para contenido maduro mientras
no esté permitido, una `WhitelistException` para un sitio que la lista blanca no admite, o una `BlacklistException` para
un sitio que la lista negra prohíbe. Las listas de sitios sólo leen el enlace tal como lo escribiste, antes de que lo
toque cualquier plataforma o solicitud, así que los servidores desde donde transmite una plataforma nunca se revisan, y
los enlaces `water://global` siempre pasan.

Cuando la plataforma no trae miniatura, el `thumbnail()` de un video o una canción es un enlace `water://virtual`: al
abrirlo se toma un cuadro al 10% del video, el primero de un video en vivo o la carátula de la canción, como una imagen
de hasta 640x360. Termina en `ERROR` cuando el contenido no tiene imagen. Pídele el enlace a la fuente cada vez en lugar
de guardarlo, porque sólo abre mientras su MRL está cargado o su imagen sigue en la caché. Sin _FFmpeg_ es null.

## 2.2 PLATAFORMAS
Los enlaces de estas plataformas se resuelven de fábrica:

- 📺 YouTube, Twitch, Kick, BiliBili, Odysee, D.tube, VidLii
- 🐦 Twitter (X), Bluesky, TikTok, Facebook, Instagram
- 🎵 SoundCloud, Newgrounds (películas, música y arte)
- 🖼️ Imgur, Lightshot, Medal, Streamable, Sendvid
- 📁 Google Drive, Dropbox, MediaFire
- 🔞 PornHub (sólo con `platforms.allowMatureContent` activado)
- 🔗 Enlaces directos a cualquier video, música, imagen o lista de reproducción, archivos locales y
  [enlaces `water://`](#24-el-protocolo-water)

YouTube, SoundCloud, Facebook e Instagram se reproducen con _yt-dlp_, que requiere Binaries. BiliBili se reproduce hasta
480p, o hasta 1080p (8K con VIP) con tu cookie de sesión en `platforms.biliBiliCookie`.

```java
Platform.Resolution resolved = PlatformAPI.fetch(uri);       // THE RESOLUTION WITHOUT AN MRL, FOR TOOLS; null WHEN NO PLATFORM HANDLES THE LINK

// YOUR OWN SITE: CHECKED BEFORE THE BUILT-IN PLATFORMS, AND IT NEEDS NO STARTUP
PlatformAPI.register(new Platform() {
    @Override
    public String name() { return "MySite"; }

    @Override
    public Platform.Resolution resolve(final URI uri) throws PlatformException {
        if (!"mysite.com".equals(uri.getHost())) return null;            // NOT YOURS: THE NEXT PLATFORM TRIES
        if (isProfile(uri)) throw PlatformException.unsupported(this.name(), uri); // YOURS BUT NOTHING TO PLAY: MRL GOES ERROR
        if (isMature(uri)) throw new MatureContentException(this.name(), "Mature video"); // MRL GOES BLOCKED

        final Platform.Quality quality = new Platform.Quality(findVideo(uri), 1920, 1080); // REAL SIZE, 0 WHEN UNKNOWN
        final Platform.Source source = new Platform.Source(MediaType.VIDEO, null, null, null, List.of(quality), null, null);
        return new Platform.Resolution(null, source);                    // null EXPIRY: THE LINKS NEVER EXPIRE
    }
});
```

Cualquier otra falla de tu plataforma también es una `PlatformException`, y un álbum o una lista de reproducción salta
un elemento malo en lugar de fallar completo.

## 2.3 BÚSQUEDA
YouTube (con Binaries), Twitch, Kick e Imgur buscan por palabra clave, y tu plataforma se une a ellas sobrescribiendo
`search(query, limit)`.

```java
List<PlatformResult> results = PlatformAPI.search("lofi");   // RETURNS AT ONCE; THE LIST FILLS AS PLATFORMS ANSWER
boolean searching = PlatformAPI.searching("lofi");           // false ONCE EVERY PLATFORM ANSWERED; POLL BOTH FROM THE UI
for (final PlatformResult hit: results) {
    show(hit.title(), hit.thumbnail(), hit.platform().name()); // WHEN PICKED, PlayerAPI.mrl(hit.uri()) OPENS IT LIKE ANY LINK
}
List<PlatformResult> fresh = PlatformAPI.search("lofi", true); // ASK THE PLATFORMS AGAIN INSTEAD OF THE CACHE
```

Una búsqueda nueva reemplaza a la anterior, y mientras el usuario sigue escribiendo espera un momento a la siguiente
tecla. Twitch y Kick sólo listan canales en vivo.

## 2.4 EL PROTOCOLO WATER
```java
PlayerAPI.mrl("water://local/config/song.mp3");              // ./config/song.mp3, RESOLVED AGAINST THE WORKING DIRECTORY
PlayerAPI.mrl("water://remote/xyz12345");                    // A FILE ON YOUR FILE SERVER (SEE UPLOADING AND DOWNLOADING FILES)
PlayerAPI.mrl("water://global/abcd6789");                    // A FILE ON OUR GLOBAL SERVER
```

Los enlaces remotos y globales llevan el ID de archivo que dio el servidor, no la ruta de una carpeta. Los enlaces
`water://virtual` son las miniaturas que WATERMeDIA toma por su cuenta (mira [resolver enlaces](#21-resolver-enlaces)):
te los da una fuente, nunca los escribas tú.

## 2.5 CONFIANZA HTTPS Y CREDENCIALES
HTTPS funciona de fábrica con los certificados en los que Java ya confía, y esa revisión nunca se apaga.

¿Usas un certificado autofirmado o tu propia autoridad certificadora? Impórtalo en un truststore
y apunta Java hacia él antes de que arranque WATERMeDIA (en Minecraft, pon las mismas opciones `-D` en los argumentos
de JVM del launcher):

```shell
keytool -importcert -alias my-server -file my-server.crt -keystore my-truststore.jks -storepass changeit -noprompt
java -Djavax.net.ssl.trustStore=my-truststore.jks -Djavax.net.ssl.trustStorePassword=changeit -jar my-app.jar
```

- Un truststore vacío o dañado impide que _FFmpeg_ arranque, así que el video se queda apagado hasta que lo arregles.
- Una compilación personalizada de _FFmpeg_ puede revisar HTTPS con sus propios certificados en lugar de los de Java
  (una compilación con _Schannel_ confía en el almacén de Windows). Sin los parches de red de WATERMeDIA rechaza los
  enlaces que piden cookies o un inicio de sesión, ya que podría enviarlos a otro servidor.
- Los encabezados y cookies de inicio de sesión (`Authorization`, `Cookie`, `X-WaterMedia-Token`) nunca siguen una
  redirección hacia otro servidor, y las redirecciones sólo van a enlaces http o https.

# 3. REPRODUCCIÓN MULTIMEDIA
> [!NOTE]
> Configurable: `player.defaultQuality`, `player.cacheBudget`, `player.watertx.cache`, `player.watertx.cacheCodec` y
> `player.watertx.texturesBudget`. Mira sus comentarios en `config/watermedia.toml`.

## 3.1 CREAR Y CONTROLAR UN REPRODUCTOR
```java
MediaPlayer player = PlayerAPI.player(mrl, 0,
        () -> PlayerAPI.glEngine(renderThread, renderExecutor),
        PlayerAPI::jsEngine);
if (player == null) {
    throw new IllegalStateException("Source is unavailable or its backend failed");
}
try {
    if (!player.start()) throw new IllegalStateException("Player refused to start");
} catch (RuntimeException | Error failure) {
    player.release();
    throw failure;
}
```

`player` devuelve null cuando la fuente sigue resolviéndose, el índice no existe, falta el backend o la construcción
lanza una `Exception` (un `Error` sí se propaga). Revisa el estado del MRL antes de reintentar. Aquí se vuelven a
comprobar las listas de sitios, así que un enlace que ya rechacen deja su MRL en `BLOCKED`.

- Los proveedores sólo corren cuando hacen falta, y las imágenes nunca llaman al proveedor de audio.
- Un proveedor que devuelve null omite esa salida, como `() -> null` de motor gráfico para reproducir sólo audio.
- Nunca compartas un motor entre reproductores.

`TxMediaPlayer` reproduce imágenes y animaciones compatibles, `FFMediaPlayer` reproduce audio y video con _FFmpeg_, y
`ServerMediaPlayer` es un reloj de sincronización sin decodificación ni motores nativos.

Los tres reproductores comparten los controles: devuelven `true` cuando la llamada tuvo efecto y `false` cuando se
rechazó (no se puede en ese momento, ya se liberó o la velocidad está fuera de rango). Los ajustes de salida no
devuelven nada.

```java
// PLAY, PAUSE AND STOP
boolean started = player.start();                 // PLAYS FROM THE BEGINNING (THE END BACKWARDS); ALSO RESTARTS AN ENDED, STOPPED OR FAILED PLAYER
boolean startedPaused = player.startPaused();     // THE SAME, BUT LANDS PAUSED (SAFER THAN start() FOLLOWED BY pause())
boolean paused = player.pause();                  // false WHEN ALREADY PAUSED, ENDED, STOPPED OR FAILED; WHILE LOADING IT WAITS FOR THE PIPELINE
boolean resumed = player.resume();                // false UNLESS PAUSED
boolean pauseChanged = player.pause(wantPaused);  // pause() OR resume() FROM A FLAG, SUCH AS A CHECKBOX
boolean toggled = player.togglePlay();            // PAUSES, RESUMES, OR STARTS AN ENDED OR STOPPED PLAYER AGAIN
boolean stopped = player.stop();                  // STOPPED WITH time() AT 0; false WHEN ALREADY STOPPED OR NEVER STARTED

// MOVE THROUGH THE MEDIA (MILLISECONDS, CLAMPED TO THE DURATION)
boolean sought = player.seek(15_000);             // PRECISE; ON AN ENDED OR STOPPED PLAYER IT RESTARTS PAUSED AT THE TARGET
boolean soughtQuick = player.seekQuick(15_000);   // FASTER, LESS PRECISE ON VIDEO; THE SAME AS seek() ON IMAGES
boolean skipped = player.skipTime(-10_000);       // RELATIVE TO time(); NEGATIVE GOES BACK
boolean forwarded = player.forward();             // 5 SECONDS AHEAD (1 SECOND ON ANIMATIONS)
boolean rewound = player.rewind();                // 5 SECONDS BACK (1 SECOND ON ANIMATIONS)
boolean stepped = player.nextFrame();             // ONLY WHILE PAUSED AND NOT FOLLOWING A CLOCK
boolean steppedBack = player.previousFrame();     // ONLY WHILE PAUSED AND NOT FOLLOWING A CLOCK

// PLAYBACK OPTIONS
boolean speedChanged = player.speed(1.25f);       // -4 TO 4 EXCEPT 0; false ON LIVE STREAMS, JAVA SOUND OR A RATE THE AUDIO ENGINE REFUSES
boolean repeatChanged = player.repeat(true);      // false ONLY AFTER release()
boolean trackChanged = player.audioTrack(track);  // SEE AUDIO TRACKS AND LANGUAGES
boolean placed = player.spatialAudio(position);   // SEE SPATIAL AUDIO; false WITHOUT A SPATIAL OPENAL ENGINE

// OUTPUT SETTINGS: ALWAYS TAKEN, SO THEY RETURN NOTHING
player.volume(50);                                // 0 TO 100, CLAMPED; MUTE NEVER CHANGES IT
player.mute(true);
player.quality(MediaQuality.HIGH);                // THE CLOSEST AVAILABLE; HOT SWITCH ON VIDEO, NEXT START ON IMAGES
player.scale(1280, 720);                          // UPLOAD SIZE CAP PER AXIS, 0 FOR NO CAP
player.lod(MediaPlayer.LodLevel.FAR);             // UPLOAD SIZE BY DISTANCE: MAX 100%, CLOSE 75%, NEAR 50%, FAR 25%, FAR_AWAY 10%
player.displayTime(10_000);                       // A STILL IMAGE ENDS AFTER THIS AND NEVER LOOPS; 0 KEEPS IT UNTIL STOPPED
player.audioLanguage("es-MX");                    // PREFERRED AUDIO LANGUAGE FROM THE NEXT START

// WHAT THE MEDIA ALLOWS: ASK BEFORE SHOWING A CONTROL
boolean playable = player.canPlay();              // FROM THE FIRST SUCCESSFUL LOAD (FROM CREATION ON A CLOCK) UNTIL IT FAILS OR IS RELEASED
boolean seekable = player.canSeek();              // false UNTIL THE SOURCE OPENS, ON LIVE STREAMS AND ON STILL IMAGES
boolean speedable = player.canSpeed();            // A PURE QUERY, SAFE FROM ANY THREAD ON EVERY FRAME
boolean live = player.live();                     // false UNTIL THE SOURCE OPENS
boolean positional = player.spatial();            // POSITIONAL AUDIO IS AVAILABLE

// WHERE IT IS
MediaPlayer.Status status = player.status();      // ALSO playing(), paused(), buffering(), ended(), error()...
long time = player.time();                        // 0 BEFORE THE FIRST FRAME, THE DURATION ONCE ENDED (0 BACKWARDS)
long duration = player.duration();                // 0 WHEN UNKNOWN OR LIVE
int buffered = player.buffered();                 // 0 TO 100: REAL PROGRESS WHILE A VIDEO LOADS OR BUFFERS; IMAGES AND CLOCKS REPORT 100 OR 0
float fps = player.fps();                         // 0 UNTIL KNOWN
Throwable failure = player.exception();           // WHY IT LANDED IN ERROR
List<Warning> warnings = player.warnings();       // WHAT WENT WRONG WITHOUT STOPPING IT; EACH START EMPTIES IT
int width = player.width();                       // UPLOADED SIZE; sourceWidth() AND sourceHeight() GIVE THE NATIVE ONE
int height = player.height();

// DRAW: ON THE RENDER THREAD, READ FRESH ON EVERY FRAME
long texture = player.texture();                  // OPENGL TEXTURE NAME OR VULKAN VkImageView HANDLE; 0 MEANS NOTHING TO DRAW

// CLEAN UP WHEN THE HOST DROPS THE SURFACE, FAILED PLAYBACK INCLUDED
player.release();                                 // IDEMPOTENT, LEAVES status() AT STOPPED; NEVER FROM A LISTENER OR PLAYBACK THREAD
```

Llama a `speed(...)` con el contexto de audio activo: el reproductor sólo toma una velocidad que el motor de audio
aceptó.

Una textura DDS (BC1, BC3 o BC7) va a la GPU tal cual en OpenGL y Vulkan, cuando la GPU sabe leerla; en Vulkan,
`VKContext.textureCompressionBC()` dice si la activaste en tu dispositivo. AWT y JavaFX no la muestran. Con Binaries
instalado, las animaciones y las imágenes grandes (desde 1024x1024) se guardan así en la caché después de la primera
vez, así que abren sin decodificar y ocupan al menos 4 veces menos VRAM.

```java
final MediaPlayer.StatusListener playlist = new MediaPlayer.StatusListener() {
    @Override
    public void onStatus(final MediaPlayer source, final MediaPlayer.Status previous, final MediaPlayer.Status current) {
        // EVERY REAL TRANSITION, ONE AT A TIME AND IN ORDER; KEEP IT SHORT AND NEVER BLOCK
        if (current != MediaPlayer.Status.ENDED) return;
        source.onStatus(this); // ENDED, STOPPED AND ERROR CONSUME THE LISTENERS: REGISTER AGAIN TO KEEP HEARING
        source.start();        // RESTARTING HERE IS FINE; source.release() NEVER IS
    }
};
player.onStatus(playlist); // ADDING IT TWICE KEEPS IT ONCE
```

- Un listener corre en el hilo que causó el cambio: un hilo de reproducción, el ticker de sincronización o, en las
  imágenes, quien llame a `status()`, `time()` o `texture()`.
- Nunca corre mientras un candado del reproductor está tomado, ni en un hilo al que `release()` está esperando.
  El `STOPPED` de `release()` llega cuando todo ya se liberó, motores incluidos.

| Estado del reproductor | Significado |
| --- | --- |
| `WAITING` | Creado y esperando las condiciones para arrancar. |
| `LOADING` | Cargando o preparando el contenido. |
| `BUFFERING` | Esperando suficientes datos para continuar. |
| `PLAYING` | Reproduciendo el contenido. |
| `PAUSED` | En pausa y listo para reanudar. |
| `STOPPED` | Detenido y listo para empezar desde el principio. |
| `ENDED` | Llegó al final del contenido. |
| `ERROR` | La reproducción tuvo una falla. |

`Status.allows(next)` dice si una pausa, reanudación, almacenamiento en búfer, final, detención o falla puede pasar
directo a `next`. Arrancar, hacer seek y reiniciar siguen sus propias reglas: `LOADING` termina cuando se abre la
tubería (o con una detención o falla), un seek en `ENDED` o `STOPPED` lo reinicia,
y `STOPPED` no tiene movimiento directo.

### Reproducir hacia atrás
```java
player.speed(-1.0f);                                         // SPEEDS FROM -4 UP TO 4, EXCEPT 0
```

- El contenido debe permitir el seek (`canSeek()`), así que las transmisiones en vivo nunca van hacia atrás. Una
  velocidad negativa puesta antes de abrir la fuente se revisa al abrirla, y vuelve a 1 con una advertencia si no se
  puede.
- El sonido también suena hacia atrás. Java Sound no puede cambiar de velocidad, así que la rechaza.
- `start()` empieza por el final. Al llegar al principio el reproductor queda en `ENDED`, o salta al final con
  `repeat(true)`. Sin una duración conocida no hay final desde donde empezar: un `ServerMediaPlayer` rechaza `start()`,
  y los demás reproducen hacia adelante a 1 con una advertencia.
- Cuando el equipo no alcanza, se descartan cuadros y el tiempo sigue.

## 3.2 PISTAS DE AUDIO E IDIOMAS
Los videos doblados y los archivos con varios streams de audio reproducen su audio original (o el predeterminado del
archivo) a menos que pidas otro.

```java
player.audioLanguage("es-MX"); // PREFERRED FROM THE NEXT START; null CLEARS IT
for (final MediaPlayer.AudioTrack track: player.audioTracks()) {
    if ("es".equals(track.lang())) player.audioTrack(track); // SWITCHES RIGHT AWAY ON A RUNNING PLAYER
}
```

- El orden de elección es: lo que pediste con `audioTrack(...)`, luego `audioLanguage(...)`, luego el original (o el
  stream predeterminado del archivo) y, si no, el primero. `es-MX` elige primero `es-MX` y luego `es-419`, `es`
  o `spa`. Sin `audioLanguage(...)` suena el original, nunca un doblaje automático.
- `audioTracks()` lista un `AudioTrack(track, stream, name, lang)` por stream: primero los del archivo principal
  y luego los de cada pista separada. `track` es `AudioTrack.MAIN` o el índice de la pista separada,
  y `stream` es el índice de _FFmpeg_ dentro de ella.
- Una pista separada que todavía no ha sonado aparece como una sola entrada `provisional()` (`stream` vale -1) con el
  nombre y el idioma de la plataforma, así que listar no abre todos los doblajes. Cuando suena,
  sus streams reales la reemplazan. La lista es inmutable y cualquier hilo puede leerla.
- `audioTrack(track)` devuelve `true` cuando la elección cambió. Un reproductor que corre reconstruye su tubería en el
  tiempo actual (una transmisión en vivo salta a su borde en vivo), y la elección sobrevive a los cambios de
  calidad y a los reinicios. `audioTrack()` devuelve lo que suena ahora. Los reproductores de imágenes,
  de servidor y sin audio no listan nada.

## 3.3 ELEGIR MOTORES
Vulkan va primero y OpenGL sigue soportado. Qué backend usar lo decide tu capa de renderizado.

| Fábrica | Obligación del host |
| --- | --- |
| `PlayerAPI.glEngine(renderThread, executor)` | El ejecutor corre en el hilo del contexto OpenGL: ejecuta sus tareas en cada cuadro, y una vez más después de `release()`. Con ambos argumentos en null, el hilo que llama debe ser dueño del contexto. Nunca muevas un motor entre contextos. |
| `PlayerAPI.vkEngine(context)` | Pasa un `VKContext` que sobreviva al motor: toma `queueLock()` alrededor de tus submits y presents, y corre los callbacks de `retire(...)` cuando terminen tus cuadros en curso (todos si el dispositivo desaparece). Para decodificar en la GPU, mira [Decodificación con Vulkan](#decodificación-con-vulkan). |
| `PlayerAPI.awtEngine(onFrame)` | Dibuja la imagen publicada desde la interfaz AWT/Swing; pasa el callback opcional al hilo de interfaz cuando haga falta. |
| `PlayerAPI.jfxEngine(onFrame)` | Necesita un runtime de JavaFX 13+; enlaza la imagen del motor con tu interfaz. Sin él, la fábrica lanza `IllegalStateException` en lugar de un error de enlace. |
| `PlayerAPI.headlessEngine()` / `headlessEngine(preload)` | Captura cuadros sin contexto gráfico, útil para pruebas y procesamiento de imágenes. Como todo motor, sólo existe en clientes; un servidor dedicado sólo crea relojes `ServerMediaPlayer`. |
| `PlayerAPI.alEngine()` | El contexto OpenAL debe estar activo en los hilos de audio. |
| `PlayerAPI.alEngine(true)` | El mismo contrato de OpenAL, reproduciendo con sinks mono posicionales (pares estéreo y bocinas extra). |
| `PlayerAPI.jsEngine()` | Hay un dispositivo y una línea de Java Sound disponibles; sin audio posicional. |

> [!IMPORTANT]
> **OpenGL:** convertir video YUV y en escala de grises en la GPU necesita OpenGL 3.2 core (GLSL 150); sin él, los
> cuadros se convierten a BGRA en la CPU. Subir directo desde el hilo de decodificación necesita OpenGL 4.4 o
> `ARB_buffer_storage`; los controladores más viejos suben en el hilo de render con dos búferes de píxeles.

> [!IMPORTANT]
> **Vulkan:** `queue()` debe aceptar trabajo de cómputo y de transferencia.
> - **Copia cero:** los planos decodificados llegan a la GPU sin una copia en la CPU cuando el dispositivo activa
>   `VK_EXT_external_memory_host` (`hostImportSupported()` devuelve true) y el búfer del plano está alineado a
>   `minImportedHostPointerAlignment()`; si no, el plano se copia con un búfer de staging.
> - **Conversión YUV por hardware:** los cuadros SDR de 8 bits en NV12 y YUV 4:2:0, 4:2:2 y 4:4:4 con tamaños pares y
>   sin primarios BT.2020 se convierten en el hardware del sampler cuando el dispositivo activa `samplerYcbcrConversion`
>   (Vulkan 1.1, `ycbcrSampler()` devuelve true); cualquier otra disposición usa una pasada de cómputo.
> - **Disposiciones:** además de BGRA, RGBA, YUYV y UYVY de 8 bits, una disposición necesita formatos de plano que
>   soporten muestreo, filtrado lineal y escrituras de transferencia, o cae a BGRA. RGB siempre cae a BGRA.
> - **Decodificación en la GPU:** mira [Decodificación con Vulkan](#decodificación-con-vulkan).

Los motores son sellados: tú pones los contextos y los ejecutores, no motores propios. Cada motor administra sus
texturas, fuentes de audio y búferes.

Todo motor sigue el mismo ciclo de vida:

- `release()` es idempotente, nunca debe correr al mismo tiempo que el reproductor que lo alimenta, y deja el motor
  inerte: `released()` es verdadero y `texture()` devuelve 0.
- El reproductor revisa `supports(format, bits)` antes de subir y cae a BGRA de 8 bits cuando el motor rechaza una
  disposición.
- Las subidas nunca lanzan excepciones: una falla del controlador descarta el cuadro con un solo error en el log, y el
  último cuadro se queda en pantalla.
- Los motores de software y headless exponen un centinela distinto de cero en lugar de un identificador de GPU, así que
  compara el identificador sólo contra 0.
- `PixelFormat.planeWidth`, `planeHeight`, `texelBytes` y `frameBytes` dan el tamaño de cada plano de un motor, por
  ejemplo para saber cuánta memoria usa. Redondean hacia arriba como _FFmpeg_,
  así que los tamaños impares no pierden croma.

Manejo del color:

- Los motores OpenGL y Vulkan convierten el YUV con la matriz (BT.601, BT.709 o BT.2020), el rango y la posición del
  croma que declara cada video. Cuando no declara nada, lo deducen como _mpv_: BT.601 para cuadros SD (de menos de 1280
  píxeles de ancho y hasta 576 líneas de alto), BT.709 en los demás.
- El HDR en PQ y HLG se muestra como SDR, con los colores de BT.2020 llevados a BT.709 y las luces altas comprimidas
  para que un pico de 1000 nits llegue al blanco.
- Los motores de un mismo contexto o dispositivo comparten esa conversión, y desaparece con el último. Libera todos
  los motores y deja correr su limpieza (en el ejecutor de OpenGL o en `VKContext.retire`) antes de destruir
  el contexto o el dispositivo.
- Los motores de software reciben BGRA que _FFmpeg_ convierte con la matriz y el rango declarados, sin mapeo de tonos
  HDR.

OpenAL necesita su contexto activo en cada hilo del reproductor, incluido el ticker de sincronización. Java Sound no
necesita candados extra, y cuando un bloque de audio no cabe en la línea, abre una más ancha
y descarta lo que la vieja aún tenía.

> [!IMPORTANT]
> **OpenAL:** el audio de 4, 6, 7 y 8 canales necesita `AL_EXT_MCFORMATS` en un motor normal (los motores espaciales
> llevan todo a estéreo), las muestras float y double en mono y estéreo necesitan `AL_EXT_FLOAT32` y `AL_EXT_DOUBLE` (el
> float envolvente viene con `AL_EXT_MCFORMATS`), y un reloj que tome en cuenta la latencia de salida del dispositivo
> necesita `AL_SOFT_source_latency`; sin ellas, el audio se convierte a lo que el dispositivo reproduce. Los
> [procesadores de entorno](#procesadores-de-entorno) que usan EFX necesitan `ALC_EXT_EFX`.

La app independiente (al abrir el JAR de WATERMeDIA) usa Vulkan salvo que elijas OpenGL, y cuando no hay Vulkan,
esa vez arranca en OpenGL sin cambiar tu elección. `-Dwatermedia.engine=opengl` o `-Dwatermedia.engine=vulkan`
fuerza el motor para un solo inicio. Sus ajustes (motor, escala de la interfaz, efecto CRT y sonido de clic) se
guardan en `config/app.properties`.

### Decodificación con Vulkan
Por defecto, `VKContext.deviceInfo()` devuelve null y el video se sube desde la RAM. Sobrescríbelo con la forma en
que creaste tu dispositivo (la cadena de features que le diste a `vkCreateDevice`, que no puedes liberar ni cambiar
mientras viva el dispositivo, las extensiones de instancia y de dispositivo activadas y las colas creadas por
familia) y _FFmpeg_ decodifica H.264, H.265 y AV1 con Vulkan Video, sin pasar por la RAM.

> [!IMPORTANT]
> La decodificación con Vulkan necesita:
> - Una instancia y un dispositivo Vulkan 1.3 con `timelineSemaphore` y `synchronization2` activados.
> - `VK_KHR_video_queue`, `VK_KHR_video_decode_queue` y la extensión de decodificación de cada códec que quieras
>   acelerar: `VK_KHR_video_decode_h264`, `VK_KHR_video_decode_h265` o `VK_KHR_video_decode_av1`.
> - Colas de sobra en tu dispositivo, o las extensiones de memoria y semáforos externos para un gemelo; ambas opciones
>   se describen abajo.
> - Nativos con Vulkan Video (`CodecsAPI.vulkanDecode()` devuelve true) y `codecs.ffmpeg.hardwareAccel` activado.

Entonces _FFmpeg_ decodifica en uno de dos lugares:

- **Tu dispositivo**, cuando tiene colas de sobra para _FFmpeg_: una de cómputo (que también acepta transferencias)
  distinta de `queue()` y una de decodificación de video, con `queue()` creada al final en `queueFamily()`. _FFmpeg_
  toma todas las demás colas de cada familia y les envía trabajo desde sus hilos, así que mientras haya
  reproductores no las toques ni llames a `vkDeviceWaitIdle`; espera a tu cola (`vkQueueWaitIdle` bajo `queueLock()`).
- **Un gemelo**, cuando tu dispositivo no tiene esas colas pero activa `VK_KHR_external_memory_win32` y
  `VK_KHR_external_semaphore_win32` en Windows, o `VK_KHR_external_memory_fd` y `VK_KHR_external_semaphore_fd` en los
  demás. El motor crea un segundo dispositivo en la misma GPU, _FFmpeg_ decodifica ahí y cada imagen se importa a tu
  dispositivo. Tus colas siguen siendo sólo tuyas.

De cualquier forma, libera todos los reproductores antes de destruir el dispositivo o su instancia.

> [!IMPORTANT]
> Los videos 4:2:2, 4:4:4 y de 12 bits sólo se decodifican en la GPU con _libplacebo_, que convierte cualquier
> disposición decodificada a RGBA en SDR (con mapeo de tonos del HDR). Necesita `hostQueryReset`,
> `runtimeDescriptorArray`, `shaderStorageImageArrayNonUniformIndexing` y `maintenance4` en el dispositivo que
> decodifica y, en tu propio dispositivo, una segunda cola en `queueFamily()`; un gemelo activa esas features por su
> cuenta cuando la GPU las tiene. Sin _libplacebo_, sólo los streams 4:2:0 (de 8 y 10 bits) se decodifican en la GPU, y
> el motor los convierte con sus propios shaders.

## 3.4 AUDIO ESPACIAL
Crea el motor con `PlayerAPI.alEngine(true)` antes de construir el reproductor; el modo espacial queda fijo de por
vida. El audio estéreo y envolvente se mezcla a estéreo (el mono sigue en mono) y suena con sinks, que son
fuentes mono posicionales. El `alEngine()` normal reproduce todo en una sola fuente sin posición, y Java Sound no
tiene audio espacial (devuelve `false`).

El motor arranca con un solo sink primario en `Mix.MONO`, sin posición. Pasa un `SpatialAudio` para ubicarlo en el
mundo, o `null` para volver a la reproducción normal, sin posición ni efectos. El volumen, el silenciado,
la velocidad, la pausa y `sync` llegan a todos los sinks.

```java
import org.watermedia.api.player.SFXEngine.SpatialAudio;

final ALEngine audio = PlayerAPI.alEngine(true);
final SpatialAudio position = new SpatialAudio(
        blockX + 0.5, blockY + 0.5, blockZ + 0.5,
        8.0f, 64.0f, 1.0f, false, null);
audio.spatialAudio(position);
```

Crea, actualiza y libera el motor en el ejecutor de sonido del host, con su contexto OpenAL activo. El dispositivo,
el contexto y el oyente son tuyos, y deben sobrevivir a los reproductores que los usan.

- `FFMediaPlayer` usa sus propios hilos, así que el contexto debe estar activo para todo el proceso. No se admiten
  hosts que lo activen sólo por hilo (thread-local).
- El motor rechaza un contexto distinto o ausente, y nunca cambia ni recrea el tuyo.
- Libera los reproductores antes de recargar el dispositivo y luego crea motores nuevos en el contexto nuevo.
- `FFMediaPlayer.release()` detiene su tubería y espera a que termine antes de borrar la fuente: llámalo antes de
  destruir el contexto, nunca desde un callback de esa tubería.

`SpatialAudio` rechaza posiciones que no quepan en un float de OpenAL, cualquier cosa que no cumpla
`0 < referenceDistance < maxDistance` y un rolloff negativo (0 apaga la atenuación). Cómo atenúa depende del
modelo de distancia de tu host; la API nunca toca ese modelo, el oyente ni la velocidad de la fuente, así que
`maxDistance` no siempre significa silencio.

### Sinks: pares estéreo y bocinas extra
Una sola decodificación alimenta todos los sinks, así que un par estéreo o una bocina extra no cuestan una segunda
descarga ni decodificación. Cada sink reproduce una `ALEngine.Mix`: `LEFT`, `RIGHT` o `MONO` (el promedio). Con
contenido mono todas las mezclas suenan igual, así que un par estéreo nunca se queda callado.

```java
// A STEREO PICTURE: THE PRIMARY TURNS INTO THE LEFT EDGE AND A NEW SINK PLAYS THE RIGHT ONE
final ALEngine.Sink left = player.sinks().get(0);
left.mix(ALEngine.Mix.LEFT);
final ALEngine.Sink right = player.addSink(ALEngine.Mix.RIGHT);
left.spatialAudio(new SpatialAudio(leftX, y, z, 8.0f, 64.0f, 1.0f, false, environment));
right.spatialAudio(new SpatialAudio(rightX, y, z, 8.0f, 64.0f, 1.0f, false, environment));

// A SPEAKER BLOCK: ONE MORE SINK AT ITS OWN POSITION, RELEASED WHEN THE BLOCK GOES AWAY
final ALEngine.Sink speaker = player.addSink(ALEngine.Mix.MONO);
speaker.spatialAudio(new SpatialAudio(speakerX, speakerY, speakerZ, 8.0f, 64.0f, 1.0f, false, environment));
speaker.release();
```

- El sink primario es dueño de `player.audioSource()`, lleva el reloj y vive lo mismo que el motor (su `release()`
  devuelve `false`). `player.sinks()` lista primero al primario; sin un motor OpenAL espacial, `sinks()` da
  una lista vacía y `addSink(...)` da `null`.
- Todos los sinks encolan las mismas muestras y se controlan juntos, así que un par estéreo queda alineado
  muestra por muestra. Agregar un sink durante la reproducción, o cambiar una mezcla en contenido estéreo, realinea
  las colas con el primario, con una pausa mínima.
- Cada sink tiene su propio `spatialAudio(...)`: el adaptador de entorno recibe la fuente de ese sink, y
  `sink.release()` lo reinicia antes de borrar la fuente. Liberar el reproductor libera todos los sinks.
- Agrega, cambia y libera sinks en el ejecutor de sonido con el contexto activo; sus consultas (`source()`, `mix()`,
  `spatialAudio()`, `released()`) no lo necesitan.
- Un host puede usar la fuente de un sink en su sistema de sonido y cambiar su ganancia, tono y posición, pero nunca
  reproducirla, encolarla, desencolarla ni borrarla. Un sink nuevo arranca con la ganancia y el tono del motor.

### Procesadores de entorno
El último argumento de `SpatialAudio` es un `SpatialAudio.Environment` opcional que aplica tus propios efectos, como
oclusión o reverberación, a cada fuente OpenAL. Es la puerta para los mods de sonido espacial: escribe un adaptador
pequeño en tu mod que les pase cada fuente, y cárgalo sólo cuando ese mod esté presente.

```java
final SpatialAudio.Environment environment = new SpatialAudio.Environment() {
    @Override
    public void process(final int source, final SpatialAudio audio) {
        // EVERY spatialAudio(...) UPDATE: APPLY YOUR WHOLE ENVIRONMENT (EFX FILTERS AND SENDS) TO source
    }

    @Override
    public void reset(final int source) {
        // THE PROCESSOR IS REPLACED, REMOVED OR THE SINK IS RELEASED: REMOVE YOUR EFFECTS FROM source
    }
};
player.spatialAudio(new SpatialAudio(x, y, z, 8.0f, 64.0f, 1.0f, false, environment));
```

- Conserva una sola instancia estable del procesador entre actualizaciones, y llama a `spatialAudio(...)` desde el
  ejecutor de sonido del host con el contexto activo.
- Antes de cada `process` se restaura la posición y se limpian los filtros y envíos de la fuente, así que
  puedes mover `AL_POSITION`, pero debes aplicar el entorno completo en cada llamada.
- Limita la frecuencia de las actualizaciones en el host (no saliendo antes dentro del procesador) y reparte muchos
  reproductores entre varios ticks.
- El motor borra sólo su fuente y sus búferes, nunca los filtros ni las ranuras de efectos del procesador.
- Si `process` o `reset` lanzan una excepción, los efectos se limpian y la excepción se propaga; un `reset` que
  falla no impide que se borre la fuente al liberar.
- `auxOnly = true` pide una salida sólo de reflexiones, pero no silencia la ruta directa: silencia el reproductor
  cuando necesites silencio total.
- El procesador sólo corre en tus actualizaciones, nunca desde la decodificación. El posicionamiento básico
  no necesita EFX; un procesador que use EFX necesita un dispositivo que lo tenga.

### Verificación
`SpatialAudioTest` y `ALSinkTest` prueban el audio espacial y los sinks contra OpenAL real: argumentos, atenuación,
entornos, excepciones, contextos, mezclas y vaciados de búfer. Necesitan un dispositivo de salida OpenAL,
y los casos de decodificación también necesitan los nativos de _FFmpeg_.

## 3.5 REPRODUCCIÓN SINCRONIZADA
`PlayerAPI.serverPlayer()` construye un `ServerMediaPlayer`, un reloj sin contenido ni motores que corre en ambos
lados. Lleva la cuenta del tiempo (arranque, pausa, seek, velocidad, repetición y final) y cada cambio incrementa
`revision()`. Lo demás es tuyo: quién maneja el reloj, cómo llegan las instantáneas a los clientes
y dónde guardas la posición.

```java
ServerMediaPlayer clock = PlayerAPI.serverPlayer();
clock.syncDuration(durationMs);
clock.start();
// ON EVERY SERVER TICK: SEND clock.snapshot() WITH YOUR OWN PACKET WHEN clock.revision() MOVED
MediaPlayer player = PlayerAPI.player(mrl, gfxSupplier, sfxSupplier);
player.sync(snapshot); // ON THE CLIENT, FOR EVERY SNAPSHOT RECEIVED
```

Un reproductor al que le pasas una instantánea con `sync(PlayerState)` (o `sync(ByteBuffer)` para la forma codificada)
sigue al reloj desde entonces. Cada 50 ms:

- Refleja el estado de la instantánea: arranque, pausa y detención. Una instantánea en `BUFFERING`, que sólo trae una
  construida a mano, se mantiene como una pausa.
- Adopta su repetición y su velocidad.
- Corrige con un `seekQuick` (limitado en frecuencia) cuando `drift()` supera `tolerance(ms)`
  (un segundo por defecto).

La última instantánea recibida siempre gana, así que envíalas en orden. `authority()` devuelve esa instantánea,
`authorityTime()` estima dónde va el reloj ahora y `following()` dice si el reproductor sigue a uno.
La corrección nunca toca la velocidad, se omite mientras carga o almacena en búfer, y en contenido que se repite
toma el camino corto alrededor del ciclo.

Un control sobre un reproductor que sigue al reloj se deshace en el siguiente tick, así que manda los controles del
usuario al reloj con tus paquetes y deja que la instantánea traiga el resultado. El avance por cuadros se rechaza,
y el volumen, el silenciado, el escalado y el audio espacial siempre se quedan locales.

El reloj mantiene su posición (cero después de `start()`) hasta que `syncDuration(ms)` o `live(true)`
le dicen qué se reproduce. Envía la duración una vez desde un cliente que abrió la fuente (el primer valor positivo
gana), y restaura una posición guardada con `syncTime(ms)` después de `start()`, que arranca desde cero. Sin
duración, o en vivo, no se puede hacer seek (`canSeek()` es falso). `release()` congela la posición y lo deja en
`STOPPED`: envía esa última instantánea antes de soltarlo, o los clientes se quedan con la anterior. Libera cada
reproductor cuando termine su sesión.

En una sesión sincronizada, los clientes anteriores a 3.0.5 rechazan una instantánea con velocidad negativa o mayor
que 4.

### Formato de la instantánea
`MediaPlayer.PlayerState` es un record fijo de 27 bytes en big-endian (versión, revisión, estado, tiempo, duración,
velocidad, banderas). `PlayerState.read(ByteBuffer)` lee sólo esos bytes, sin importar el orden del búfer, y deja el
resto para tu transporte; cuando rechaza una instantánea, la posición del búfer no se mueve. Revisa tú mismo
quién envió cada instantánea: la biblioteca no identifica a nadie.

## 3.6 EL RELOJ DEL REPRODUCTOR
Cada reproductor corre con su propio `DefaultClock`: el reloj del sistema corregido por el sonido. Cuando el tiempo es
tuyo, como la línea de tiempo de un editor, entrégaselo y el reproductor lo sigue:

```java
player.clock(new SimpleClock(timeline::timeMs, timeline::speed)); // MILLISECONDS AND SPEED OF YOUR TIMELINE; SPEED 0 HOLDS THE PLAYER
player.clock(null);                                          // BACK TO ITS OWN DefaultClock
```

- Una velocidad de 0 es una pausa, una negativa reproduce hacia atrás y una diferencia mayor que `tolerance(ms)` es un
  seek. El sonido se ajusta al reloj en lugar de manejarlo.
- Con `repeat(true)` tu tiempo da la vuelta al contenido. Fuera de él queda la última imagen hasta que tu tiempo vuelva,
  así que el reproductor nunca termina por sí solo.
- `seek`, `pause` y `speed` también necesitan que el reloj las acepte, y `SimpleClock` las rechaza porque sólo lee.
  Extiende `MasterClock` y sobrescribe `seek`, `pause` y `speed` para tomar esas órdenes. Tu reloj puede pasar de 4 o
  de -4, sin sonido.
- Un contenido que no permite el seek, como uno en vivo, sólo toma de él la pausa.
- El reproductor lee el reloj desde cualquier hilo, incluido el de render: responde rápido. Si lanza una excepción, el
  reproductor sigue desde la última respuesta buena y deja una advertencia.
- `clock(...)` devuelve false cuando nada cambió, en un `ServerMediaPlayer`, en un reproductor liberado y mientras el
  reproductor sigue una sesión. Al revés, `sync(...)` lanza `IllegalStateException` con un reloj tuyo.

Para exportar un video cuadro por cuadro no necesitas un reproductor: haz `seek(ms)` en un `Demuxer` y toma un `frame()`
(mira [lectura](#51-lectura)).

# 4. SUBIR Y DESCARGAR ARCHIVOS
> [!WARNING]
> El servidor es HTTP plano: cuando quede expuesto a internet, ponlo detrás de un proxy HTTPS. Con el token
> predeterminado se niega a arrancar fuera de `127.0.0.1`: pon uno propio y cámbialo en cada actualización del
> servidor para que ningún extraño pueda subir archivos.

> [!NOTE]
> Configurable: `network.server`, `serverBindAddress`, `serverPort`, `remoteUrl`, `token`, `maxServerRequests`,
> `serverTimeout`, `maxUploadSize` y `maxStorageSize`. Mira sus comentarios en `config/watermedia.toml`.

El servidor de archivos opcional guarda los archivos que suben tus jugadores y los comparte con todos mediante enlaces
`water://remote/<id>`. Para usarlo:

1. Actívalo con `network.server`: `DEDICATED` lo corre en servidores dedicados, `ALWAYS` también en los clientes.
2. Abre su puerto hacia el exterior: el servidor no lo hace por sí solo.
3. Apunta `network.remoteUrl` a la dirección pública y el puerto del servidor, en el servidor y en cada cliente.
4. Dale al servidor y a cada cliente el mismo `network.token` personalizado.

Al arrancar, el servidor revisa su puerto: debe estar libre en `serverBindAddress`, y `network.remoteUrl` debe
responder desde este mismo servidor. Si una revisión falla (puerto ocupado o cerrado, `remoteUrl` equivocado, un
router sin NAT loopback), el servidor se queda apagado y el log dice por qué.

Los archivos subidos quedan en `watermedia/files` dentro del directorio de trabajo del servidor; bórralos ahí para
liberar espacio.

## 4.1 SUBIDAS
```java
NetworkAPI.UploadStatus status = NetworkAPI.upload(new File("clip.mp4"));
// LATER, FROM A TICK OR A UI TIMER
if (status.completed()) {
    URI link = status.uri(); // water://remote/<id>, READY FOR PlayerAPI.mrl
} else if (status.failed()) {
    String reason = status.error();
}
```

`NetworkAPI.upload` sube en segundo plano y devuelve un `UploadStatus` por archivo: `percentage()` y `displaySpeed()`
siguen la transferencia, `cancel()` la detiene y `error()` dice por qué falló una.

`NetworkAPI.serverEnabled()` dice si el servidor de archivos está arriba. El equipo que lo aloja recibe true de
inmediato; los demás consultan `network.remoteUrl` en segundo plano y reciben false hasta que el servidor responde. Una
vez en true se queda así, así que consúltalo desde un tick o un temporizador de la interfaz antes de ofrecer subidas.

## 4.2 DESCARGAS
> [!NOTE]
> Configurable: `network.timeout`, `maxRedirects` y `maxTextBytes`. Mira sus comentarios en `config/watermedia.toml`.

Reproduce los archivos remotos como cualquier otro enlace: `PlayerAPI.mrl("water://remote/<id>")`. Para trabajo HTTP
simple, `NetRequest` (en `org.watermedia.api.util`) envía una solicitud con las mismas reglas de seguridad que la
reproducción:

```java
try (NetRequest request = new NetRequest("https://example.com/pack.zip").httpsOnly().maxBytes(64L * 1024 * 1024)) {
    request.send();
    request.download(Path.of("pack.zip"), expectedSha256); // THE DIGEST IS MANDATORY
}
```

- `download(path, sha256)` escribe un archivo nuevo, lo verifica y lo borra cuando algo falla.
- Cada solicitud se envía una sola vez: configúrala, haz `send()` y lee su respuesta en un mismo hilo.
- `text()` e `inputStream()` devuelven el cuerpo de un estado de error en lugar de lanzar una excepción, y `json(type)`
  lo convierte cuando es JSON (null para cualquier otro tipo); revisa `statusCode()`.

# 5. CÓDECS
> [!NOTE]
> Configurable: `codecs.maxImageSourceSize`, `codecs.maxRegisteredSourceSize`, `codecs.png.failOnCorruptedData`,
> `codecs.png.useBKGDChunk`, `codecs.svg.maxSize` y `codecs.vp8.brokenTokens`. Mira sus comentarios en
> `config/watermedia.toml`.

`CodecsAPI` lee, escribe y convierte multimedia sin un reproductor. Las imágenes usan nuestros códecs en Java puro, sin
arranque ni _FFmpeg_; el video y el sonido pasan por _FFmpeg_, así que revisa primero `CodecsAPI.ffmpegLoaded()`.

| Formato | Lee | Escribe | Corre en |
| --- | --- | --- | --- |
| PNG, APNG, GIF | ✅ | ✅ | Java |
| JPEG, WebP, SVG, Netpbm | ✅ | ⛔ | Java |
| DDS (BC1, BC3, BC7) | ✅ | ✅ | Java; escribir necesita Binaries |
| MP4, MOV, MKV, WebM | ✅ | ✅ | _FFmpeg_ |
| Ogg, MP3, M4A (sólo sonido) | ✅ | ✅ | _FFmpeg_ |
| AVI, FLV, MPEG-TS y lo demás que conoce _FFmpeg_ | ✅ | ⛔ | _FFmpeg_ |

Un `Muldex` es un formato de archivo, como `Muldex.MP4`, y un códec es sólo un nombre, como `Codec.H264`. `codecs()`
lista lo que lleva un formato, mientras que `decoders()` y `encoders()` listan sólo lo que esta instalación puede leer y
escribir en él.

## 5.1 LECTURA
### Imágenes y animaciones
```java
ImageData image = CodecsAPI.decode(bytes);                   // A byte[], A ByteBuffer, AN InputStream OR A Path
Frame first = image.frames().get(0);                         // A STILL PICTURE HAS ONLY THIS ONE
ByteBuffer pixels = first.pixels();                          // TIGHTLY PACKED; JPEG AND WEBP COME ROTATED TO THEIR EXIF ORIENTATION
long delayMs = first.durationMs();                           // HOW LONG IT STAYS ON SCREEN
PixelFormat format = image.format();                         // BGRA (GRAY FOR GRAYSCALE JPEGS)
boolean forever = image.repeat() == ImageData.REPEAT_FOREVER;

ImageData rgba = CodecsAPI.decode(bytes, PixelFormat.RGBA);  // ASK FOR BGRA, RGBA OR GRAY AND IT CONVERTS
```

- `decode` guarda todos los cuadros en memoria, hasta 512 MiB. Para una animación larga recorre un `Demuxer`, más abajo.
- Un DDS da sus bloques comprimidos para la GPU, así que no se puede convertir.
- Algunos formatos que `sniff` reconoce como imágenes (BMP, TIFF, AVIF...) todavía no tienen decodificador.

### Video y sonido
```java
MediaType type = CodecsAPI.sniff(path);                      // IMAGE, VIDEO, AUDIO... FROM THE FIRST BYTES
MediaInfo info = CodecsAPI.probe(path);                      // FORMAT, LENGTH, TRACKS AND METADATA, WITHOUT DECODING
MediaInfo.Track video = info.video();                        // THE MAIN PICTURE, OR null; info.audio() IS THE MAIN SOUND
String codec = video.codec();                                // "H264"; ALSO width(), height(), fps(), language()...
String title = info.metadata().title();                      // null WHEN THE FILE HAS NONE
```

```java
try (Demuxer demuxer = CodecsAPI.demuxer(Path.of("clip.mp4"))) {
    demuxer.resample(Resampler.frames(PixelFormat.BGRA, 640, 360)); // OPTIONAL, BEFORE THE FIRST READ
    demuxer.seek(30_000);                                    // false WHEN THE SOURCE CAN'T
    for (Frame frame; (frame = demuxer.frame()) != null; ) draw(frame); // null ONLY AT THE REAL END
}

try (Demuxer demuxer = CodecsAPI.demuxer(stream)) {          // CLOSES THE STREAM TOO
    demuxer.resample(Resampler.samples(SampleType.S16, 48_000, 2));
    for (Samples samples; (samples = demuxer.samples()) != null; ) play(samples);
}
```

- Sin `resample(...)` las imágenes salen con el tamaño y la disposición del códec, casi siempre YUV.
  `Resampler.frames(format)` cambia sólo la disposición, y con un tamaño estira exactamente a ese tamaño.
- Después de `seek(ms)`, `frame()` y `samples()` continúan justo ahí.
- Cada cuadro y cada bloque es tuyo y puedes guardarlo. `frame(buffer)` escribe en tu propio búfer, y `frame(old)` sobre
  un cuadro que ya no necesitas, tocando sólo lo que cambió cuando puede.
- ¿Lees imagen y sonido del mismo `Demuxer`? Túrnalos: lo que espera su turno se guarda hasta 32 MiB, y después se
  descarta lo más viejo con una advertencia.
- `info().tracks()` lista todas las pistas. Una carátula es la que tiene `cover()`, y `video()` nunca la devuelve.
- No cambies un `ByteBuffer` o un `byte[]` hasta que cierre su `Demuxer`: se comparte, no se copia. Un stream sólo va
  hacia adelante, así que los formatos que necesitan volver piden un búfer o un `Path`.

### En tus propios hilos
`frame()` y `samples()` hacen todo en el hilo que los llama. Con un hilo por pista, usa los paquetes:

```java
Demuxer demuxer = CodecsAPI.demuxer(source);
Decoder decoder = demuxer.decoder(demuxer.info().video());

// DEMUX THREAD
for (Packet packet; (packet = demuxer.packet()) != null; ) queues[packet.track().index()].put(packet);

// VIDEO THREAD
decoder.packet(queue.take());                                // CLOSES THE PACKET; null AT THE END GIVES WHAT THE CODEC HOLDS
for (IFrame frame; (frame = decoder.frame()) != null; ) draw(frame.download());
```

- Quien toma un `Packet` lo cierra. `decoder.packet(...)` y `muxer.packet(...)` lo hacen por ti.
- `demuxer.select(tracks)` elige qué devuelve `packet()`, antes de la primera lectura: por defecto, el video y el sonido
  principales.
- Después de `demuxer.seek(ms)` los paquetes empiezan en el keyframe anterior: llama a `decoder.flush()` y salta lo que
  llegue antes de tiempo.
- Un `Decoder` sobrevive a su `Demuxer`, y lo cierras tú. Nunca mezcles `packet()` con `frame()` o `samples()`.
- Usa cada objeto desde un hilo a la vez. `close()` puede venir de cualquier otro y corta la lectura en curso.

## 5.2 ESCRITURA
```java
CodecsAPI.encode(Muldex.PNG, Path.of("logo.png"), Frame.of(pixels, 512, 512, PixelFormat.RGBA)); // ONE PICTURE
CodecsAPI.encode(Muldex.GIF, Path.of("clip.gif"), image);    // EVERY FRAME OF AN ImageData, WITH ITS DELAYS AND REPEATS

try (Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, Path.of("clip.webm"))) {
    muxer.video(1280, 720, 60, Codec.AV1, Codec.VP9, Codec.VP8); // THE FIRST ONE THIS INSTALL ENCODES
    muxer.audio(48_000, 2);                                  // WITHOUT NAMES THE FORMAT CHOOSES
    muxer.frame(Frame.of(pixels, 1280, 720, PixelFormat.BGRA)); // WITHOUT A TIME, FRAME N GOES AT N / 60
    muxer.samples(Samples.of(pcm, SampleType.S16, 48_000, 2)); // INTERLEAVED, 48 kHz AND 2 CHANNELS
}                                                            // close() FINISHES THE FILE, WHICH REPLACES THE OLD ONE ONLY NOW
```

- Declara cada pista antes de escribir, máximo una de video y una de sonido; todos los formatos de _FFmpeg_ aceptan
  sonido solo. Un códec que el formato no lleva lanza `IllegalArgumentException`, y `UnsupportedFormatException` cuando
  esta instalación no codifica ninguno de los que nombraste.
- Las imágenes de otro tamaño o disposición y el sonido de otra frecuencia se convierten por ti. Los cuadros con tiempo
  lo conservan, así que el ritmo puede variar; los tiempos sólo suben.
- Si tu código falla a la mitad, llama a `abort()`: `close()` terminaría el archivo con lo que tiene. Cerrar sin haber
  escrito nada lanza `IllegalStateException`, y no queda ningún archivo.
- También puedes escribir en un `OutputStream`, y el muxer lo cierra.

### Ajustes
```java
Encoding small = Encoding.DEFAULT.bitrate(2_000_000).effort(Encoding.Effort.SLOW).hardware(true);
Muxer muxer = CodecsAPI.muxer(Muldex.MP4, small, Path.of("clip.mp4"));
```

`Encoding` nunca cambia: cada llamada devuelve otro. `quality(0..100)` y `bitrate(bps)` se excluyen y gana el último;
también ajusta `audioBitrate`, `fps` (lo máximo que conserva una recodificación), `effort` (más lento da más calidad con
el mismo tamaño), `hardware` (prueba primero la GPU), `lossless`, `alpha`, `repeat` y `metadata`. Un codificador que no
puede con `lossless` o `alpha` lo rechaza.

### Cambiar de formato
```java
try (Transmuxer transmuxer = CodecsAPI.transmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.video(Codec.H264, Codec.HEVC);                // OPTIONAL: ANY OTHER CODEC IS ENCODED INTO THE FIRST AVAILABLE
    boolean written = transmuxer.run();                      // BLOCKS; false AFTER abort(), WHICH LEAVES NO FILE
}
```

- Una pista que el formato nuevo puede llevar se copia sin perder calidad, y lo demás se codifica otra vez. Poner
  `quality`, `bitrate` o `lossless` siempre recodifica el video, y `audioBitrate` el sonido. MKV copia casi cualquier
  cosa.
- Entre imágenes y video (de GIF a MP4, por ejemplo) todo se codifica otra vez.
- `run()` funciona una sola vez, en tu hilo. `progress()` (0 a 1), `encoder()` y `abort()` son seguros desde cualquier
  otro.

## 5.3 TUS PROPIOS CÓDECS Y FORMATOS
```java
Muldex clip = new Muldex("CLIP", "MYCODEC", Codec.OPUS);     // A NAME AND THE CODECS IT CARRIES
CodecsAPI.register("MYCODEC", MediaType.VIDEO, MyDecoder.class, MyEncoder.class);
CodecsAPI.register(clip, MediaType.VIDEO, "CLP1".getBytes(StandardCharsets.US_ASCII), ClipDemuxer.class, ClipMuxer.class);
```

- Regístralos cuando quieras, incluso antes de que arranque WATERMeDIA, con null en la mitad que no tengas. Un nombre
  repetido lanza `IllegalArgumentException`.
- Las clases son públicas, con un constructor público: `(MediaInfo.Track)` en un `Decoder`,
  `(MediaInfo.Track, Encoding)` en un `Encoder`, `(ByteBuffer)` en un `Demuxer` y `(OutputStream, Encoding)` en un
  `Muxer`.
- Un `Demuxer` sobrescribe `info()`, `read()` y `move(ms)`; un `Muxer` sobrescribe `write(...)`, `finish()` y
  `discard()`. Lo demás (decodificar, llegar al cuadro exacto, pistas, advertencias) ya viene hecho.
- `sniff` responde tu `MediaType`, y los reproductores también abren tu formato, incluso sin _FFmpeg_. Lo leen completo
  a memoria, hasta `codecs.maxRegisteredSourceSize` para video y sonido y `codecs.maxImageSourceSize` para imágenes.
- Con una firma vacía sólo se abre cuando lo pides: `CodecsAPI.demuxer(clip, source)`.

## 5.4 ERRORES Y ADVERTENCIAS
```java
try {
    ImageData image = CodecsAPI.decode(bytes);
} catch (UnsupportedFormatException unsupported) {
    // A VALID FILE THIS INSTALL CAN'T READ: FALL BACK TO ANOTHER DECODER
} catch (CodecException broken) {
    // A BROKEN OR OVERSIZED FILE
}

for (Warning warning: muxer.warnings()) switch (warning.code()) {
    case WaterMedia.WARN_MUXER_ODD_SIZE -> show("Use even sizes to keep the video from stretching");
    default -> show(warning.message());
}
```

| Error | Cuándo |
| --- | --- |
| `UnsupportedFormatException` | Es válido, pero esta instalación no puede leerlo o escribirlo, como un video sin _FFmpeg_. |
| `CodecException` | Datos rotos, o más grandes que el límite de memoria. |
| `IOException` | Falló _FFmpeg_, la red o el disco. |
| `IllegalArgumentException`, `IllegalStateException` | La llamada está mal; el mensaje dice cuál usar. |

`warnings()` de un `Demuxer`, un `Muxer`, un `Transmuxer` y un `MediaPlayer` es una lista viva de sólo lectura que
puedes recorrer desde cualquier hilo, con cada código máximo una vez:

| Código | Qué pasó |
| --- | --- |
| `WARN_MUXER_ODD_SIZE` | El códec necesita tamaños pares, así que el video se estira un pixel. |
| `WARN_MUXER_DEPTH` | El códec no puede llevar los bits o el HDR del video, así que los pierde. |
| `WARN_DEMUXER_DROPPED` | Una pista se leyó con demasiada ventaja, y se descartó parte de la otra. |
| `WARN_DEMUXER_REWOUND` | La fuente no permitió el seek, así que sigue desde su inicio. |
| `WARN_DECODER_DAMAGED` | Se saltaron partes dañadas del contenido. |
| `WARN_PLAYER_CLOCK` | Tu reloj falló, y el reproductor sigue desde su última respuesta. |
| `WARN_PLAYER_REVERSE` | El contenido no puede ir hacia atrás, así que va hacia adelante a 1. |
