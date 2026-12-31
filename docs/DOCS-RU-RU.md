# 🦆 ВВЕДЕНИЕ
WATERMeDIA представляет собой библиотеку с мультимедийным API для воспроизведения, декодирования, кодирования и
обработки видео, аудио и изображений. Если вы работали с _ExoPlayer_ или _VLCJ_, она покажется вам знакомой, но здесь
всё уже готово к работе: вам никогда не придётся возиться с буферами, плоскостями, порядком байтов или шагом данных
(stride).

Она разрешает медиассылки (YouTube, Twitch, прямые файлы и многое другое), декодирует их и передаёт
кадры вашему графическому движку (OpenGL, Vulkan, AWT, JavaFX), а звук вашему аудиодвижку
(OpenAL, Java Sound). Изображения и анимации проходят через наши собственные декодеры на чистой Java; видео и
аудио проходят через _FFmpeg_, который поставляется в сопутствующем моде _WATERMeDIA: Binaries_. Нужна Java
17 или новее.

Каждый пример в этом руководстве является фрагментом интеграции: переменные вроде `renderThread`,
`renderExecutor` или `mrl` берутся из вашего собственного кода.

# 🪁 СХЕМА ВЕРСИЙ
> [!IMPORTANT]
> Эта схема не распространяется на внутренний код

Каждое число говорит, что изменилось и может ли это что-то сломать.

**СХЕМА ПОВЫШЕНИЯ ВЕРСИИ**
``X.Y.Z-<channel>.W``
- ``X``: Полное переписывание: всё, что вы знаете о библиотеке, выброшено и пересобрано с нуля
- ``Y``: Ломающие изменения: рефакторинг, переименования и удаления API, которые могут сломать или точно сломают вашу
  реализацию
- ``Z``: Хотфиксы, патчи, улучшения, новые API и аннотации устаревания, ничего ломающего.
- ``<channel>``: Каналы ALPHA или BETA, релиз не использует этот суффикс версии
  - Примечание: иногда его намеренно опускают, потому что некоторые модлоадеры ломают с ним диапазоны версий.
- ``W``: Номер выпуска ALPHA или BETA, опускается на релизном канале

Это ГАРАНТИЯ того, что при повышении ``Z`` НЕ БУДЕТ НИКАКИХ ЛОМАЮЩИХ ИЗМЕНЕНИЙ, так что вы можете смело требовать
watermedia в диапазоне ``[3.0.1,3.1)``

# 🗺 СОДЕРЖАНИЕ
Выберите путь, который подходит под то, что вы создаёте.

## MINECRAFT: МОДДЕРЫ, ДОБАВЛЯЮЩИЕ ВИДЕО
1. [Подключение](#0-подключение): добавьте зависимость и соблюдайте диапазон версий.
2. [Программные ограничения](#11-программные-ограничения): поддерживаемые версии Minecraft и загрузчиков.
3. [Работа со ссылками](#2-работа-со-ссылками): превратите ссылку в медиаисточники.
4. [Создание плеера и управление им](#31-создание-плеера-и-управление-им).
5. [Выбор движков](#33-выбор-движков): OpenGL, Vulkan и OpenAL на собственных контекстах игры.
6. [Пространственный звук](#34-пространственный-звук): позиционные экраны, стереопары и динамики.
7. [Синхронное воспроизведение](#35-синхронное-воспроизведение): все плееры показывают один и тот же момент.
8. [Загрузка и скачивание файлов](#4-загрузка-и-скачивание-файлов): делитесь файлами через файловый сервер.

## ДЕСКТОПНЫЕ ПРИЛОЖЕНИЯ
1. [Подключение](#0-подключение): зависимости Gradle, библиотеки времени выполнения и [конфигурация](#02-конфигурация).
2. [Запуск](#1-запуск): запустите WATERMeDIA один раз и покажите экран загрузки.
3. [Работа со ссылками](#2-работа-со-ссылками) и [поиск](#23-поиск).
4. [Создание плеера и управление им](#31-создание-плеера-и-управление-им) и [аудиодорожки](#32-аудиодорожки-и-языки).
5. [Выбор движков](#33-выбор-движков): AWT, JavaFX, OpenGL или Vulkan, плюс OpenAL или Java Sound.
6. [Диагностика и примеры](#13-диагностика-и-примеры).

## ПРОГРАММНЫЕ ИНСТРУМЕНТЫ
Утилиты командной строки, боты, конвертеры и сервисы, которые работают без окна.

1. [Подключение](#0-подключение) и [запуск](#1-запуск): что нужно запускать, а что нет.
2. [Платформы](#22-платформы) и [поиск](#23-поиск): разрешайте ссылки и ищите через `PlatformAPI`, без всякого запуска.
3. [Скачивание](#42-скачивание): `NetRequest` с ограничением размера и проверкой скачанного.
4. [Чтение](#51-чтение) и [запись](#52-запись) медиа: изображения, анимации, видео и звук.
5. [Headless-движок](#33-выбор-движков): получайте декодированные кадры без графического контекста.
6. [Синхронное воспроизведение](#35-синхронное-воспроизведение): `ServerMediaPlayer` работает и на серверах.

## ИИ-АГЕНТЫ
Прочитайте разделы [запуск](#1-запуск), [публичные и внутренние пакеты](#12-публичные-и-внутренние-пакеты),
[работа со ссылками](#2-работа-со-ссылками), [создание плеера и управление им](#31-создание-плеера-и-управление-им) и
[выбор движков](#33-выбор-движков), прежде чем писать код интеграции. Эти правила обязательны:

- Используйте только публичные пакеты (`org.watermedia`, `api.codecs`, `api.network`, `api.platform`, `api.player`,
  `api.util`, без их подпакетов). Плееры и движки создаются только через `PlayerAPI`; классы движков запечатаны
  (sealed).
- Внутри Minecraft никогда не вызывайте `WaterMedia.start`: это делает загрузчик. В остальных случаях вызывайте его один
  раз на процесс и никогда из колбэка или рабочего потока WATERMeDIA. Остановки нет.
- Проверяйте `WaterMedia.loaded()` и нужную вам возможность (например, `CodecsAPI.ffmpegLoaded()`), а не считайте их
  доступными заранее.
- Разрешение асинхронно: опрашивайте `mrl.status()` из тика и никогда не вызывайте `mrl.await(...)` в игровом потоке или
  потоке рендеринга.
- `PlayerAPI.player(...)` может вернуть null. Освобождайте плеер, когда `start()` бросает исключение или хост убирает
  поверхность.
- Передавайте движки как поставщики (supplier), никогда не делите один движок между плеерами и оставьте владение ими
  плееру.
- Читайте `player.texture()` заново при каждой отрисовке, в потоке рендеринга; 0 означает, что рисовать нечего.
- Никогда не вызывайте `release()` из слушателя статуса или потока воспроизведения и освобождайте каждый плеер до
  уничтожения контекста OpenGL, Vulkan или OpenAL, который он использует.
- Исполнитель (executor) OpenGL работает в потоке GL, и его задачи нужно выполнять каждый кадр, а также ещё раз после
  `release()`. OpenAL требует, чтобы его контекст был текущим в каждом потоке, который управляет звуком. На Vulkan
  держите `queueLock()` вокруг своих собственных submit и present и никогда не вызывайте `vkDeviceWaitIdle`, пока
  существуют плееры.
- Слушатели статуса расходуются при переходе в `STOPPED`, `ENDED` или `ERROR`; чтобы продолжать слушать, зарегистрируйте
  слушатель заново из колбэка.
- Булевы методы управления возвращают `true`, когда вызов сработал, и `false`, когда он был отклонён; проверяйте
  результат, а не предполагайте.
- Время указывается в миллисекундах, громкость от 0 до 100, а скорость от -4 до 4, кроме 0.
- Закрывайте каждый `Demuxer`, `Muxer`, `Transmuxer`, `Decoder` и `Packet`, который взяли. До `close()` от `Muxer` нет
  готового файла; чтобы отбросить файл, вызовите `abort()`.
- На выделенных серверах доступны `ServerMediaPlayer`, `PlatformAPI`, загрузки через `NetworkAPI`, файловый сервер и
  кодеки изображений на чистой Java; плееры и движки там бросают исключение.
- Отказывайтесь от API `java.lang.reflect` любой ценой: вызывайте методы напрямую внутри
  `try {} catch (Throwable t) {}` или безопасной обёртки вызова. Если существующая реализация использует рефлексию,
  перепишите её на прямые вызовы методов.

# 0. ПОДКЛЮЧЕНИЕ
В Minecraft просто добавьте WATERMeDIA и _WATERMeDIA: Binaries_ как зависимости (см.
[Binaries и FFmpeg](#01-binaries-и-ffmpeg)) и объявите WATERMeDIA обязательной зависимостью в своём моде, в пределах
диапазонов из раздела [программные ограничения](#11-программные-ограничения); загрузчик предоставит их во время
выполнения.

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

В собственных Java-приложениях или Java-играх окружение должно предоставить:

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

| Движок | Дополнительные библиотеки времени выполнения |
| --- | --- |
| `GLEngine` | _LWJGL_ `lwjgl` и `lwjgl-opengl`, вместе с их нативными библиотеками |
| `VKEngine` | _LWJGL_ `lwjgl`, `lwjgl-vulkan` и `lwjgl-shaderc` (шейдеры компилируются во время выполнения), вместе с их нативными библиотеками (у `lwjgl-vulkan` нативные библиотеки есть только для macOS; Windows и Linux используют системный Vulkan) |
| `ALEngine` | _LWJGL_ `lwjgl` и `lwjgl-openal`, вместе с их нативными библиотеками |
| `JFXEngine` | Среда выполнения JavaFX 13+ |
| `AWTEngine`, `JSEngine`, `HeadlessGFXEngine` | Ничего дополнительного: их покрывает JDK |

- На Forge, NeoForge и Fabric WATERMeDIA включает _WATERCoNFIG_ как вложенный JAR, а остальные библиотеки уже
  поставляются с игрой.
- Автономный лаунчер скачивает недостающие библиотеки, когда они нужны, и использует только те, что совпадают с SHA-256,
  зафиксированным при сборке.
- Приложение, которое встраивает библиотеку, использует собственный classpath: то, что проект компилируется при
  разработке, ещё не значит, что установка Minecraft поставляет эти библиотеки.
- Binaries содержит _XZ_ внутри, а WATERMeDIA несёт биндинги _JavaCPP_ и _FFmpeg_.

Нативные библиотеки _FFmpeg_ покрывают эти платформы; изображения декодируются везде, где работает Java.

| Архитектура | Windows | Linux | macOS | Android |
| --- | --- | --- | --- | --- |
| x86_64 | ✅ | ✅ | ✅ | ⛔ |
| aarch64 | ✅ | ✅ | ✅ | ⛔ |

> [!WARNING]
> Нативных библиотек _FFmpeg_ для Android нет: изображения там по-прежнему декодируются, видео и аудио не
> воспроизводятся, а установленный Binaries проваливает запуск, если не включён `codecs.ffmpeg.disable`.

## 0.1 BINARIES И FFMPEG
> [!IMPORTANT]
> Аппаратному декодированию видео нужны GPU и драйвер, которые умеют декодировать этот кодек: NVIDIA (CUDA), Intel
> (QSV), AMD (AMF), Direct3D 11 или 12 на Windows, VideoToolbox на macOS, VAAPI, VDPAU или DRM на Linux, либо
> [Vulkan](#декодирование-через-vulkan). Всё остальное, как и GPU, который не справляется, декодирует программно, а с
> `codecs.ffmpeg.hardwareAccel = false` декодирование всегда программное.

> [!NOTE]
> Настраивается: `codecs.ffmpeg.disable`, `customPath`, `hardwareAccel`, `analyzeDuration`, `probeSize`,
> `cache` и `cacheMaxResponse`. Смотрите их комментарии в `config/watermedia.toml`.

_WATERMeDIA: Binaries_ загружается вместе с WATERMeDIA и подготавливает нативные библиотеки до сети, кодеков и плеера.

- Клиентам Minecraft он обязателен; выделенные серверы могут обойтись без него, поскольку там он ничего не
  подготавливает.
- Приложения, встраивающие Java API, тоже могут обойтись без него и сохранить декодирование изображений и резолверы
  платформ без нативного кода; они теряют декодирование видео и платформы, работающие через _yt-dlp_.
- Отключение _FFmpeg_ (`codecs.ffmpeg.disable`) пропускает извлечение.
- У Binaries нет API для запуска или остановки: нативные файлы остаются на месте всё время работы процесса.
- _yt-dlp_ и _BotGuard_ скачиваются при первом использовании и проверяются перед запуском. Системные свойства
  `watermedia.ytdlp.binary` и `watermedia.botguard.binary` позволяют указать вместо них ваши собственные исполняемые
  файлы.

Для своей сборки _FFmpeg_ (например, _GPL_ с _x264_) укажите в `codecs.ffmpeg.customPath` папку с её разделяемыми
библиотеками. Нужны все библиотеки, которые загружает WATERMeDIA, из одной сборки _FFmpeg_ 9: `avutil-61`,
`swresample-7`, `avcodec-63`, `avformat-63`, `swscale-10` и `avfilter-12` (файлы `.dll` в Windows, `libavutil.so.61`
или `libavutil.61.dylib` и т. д. в остальных системах). Дальше папка загружается одним из двух способов:

- Только библиотеки: они работают с биндингами _WATERMeDIA: Binaries_, так что компилировать ничего не нужно. Это
  работает в Windows и Linux, а сборке для Windows нужен Vulkan и все остальные её DLL в `PATH`.
- Полный нативный набор: библиотеки и все файлы `jniwm*` биндингов WATERMeDIA, собранные скриптами
  _WATERMeDIA: Binaries_. Он загружается сам на любой платформе, даже без Binaries.

Папка без какой-либо библиотеки или только с частью файлов `jniwm*` пропускается с предупреждением, и загружается
встроенная сборка. Сборки без сетевых патчей WATERMeDIA отказываются открывать ссылки, которым нужны cookie или вход
(см. [Доверие HTTPS и учётные данные](#25-доверие-https-и-учётные-данные)). WATERMeDIA проверяет целостность только у
встроенных нативных библиотек.

## 0.2 КОНФИГУРАЦИЯ
> [!NOTE]
> Каждое поле объясняется в своём комментарии, а значения выбираете вы. Каждый раздел этого руководства перечисляет
> поля, которые на него влияют.

WATERMeDIA записывает свои настройки в `config/watermedia.toml` в рабочей директории, с комментарием над каждым полем.
Значения по умолчанию работают сразу, поля, читаемые при запуске, применяются при следующем запуске, а если какой-то
бэкенд кажется недоступным, первым делом проверьте этот файл.

- `codecs.*`: _FFmpeg_, аппаратное декодирование и декодеры изображений.
- `player.*`: качество по умолчанию, кэши и списки сайтов.
- `platforms.*`: контент для взрослых, поиск и аккаунты платформ.
- `network.*`: файловый сервер и веб-запросы.

# 1. ЗАПУСК
На Forge, NeoForge и Fabric загрузчик запускает WATERMeDIA за вас: пропустите этот раздел.

**ПРИМЕР:**
```java
import org.watermedia.WaterMedia;

WaterMedia.start("My application", temporaryDirectory, workingDirectory, true);
boolean ready = WaterMedia.loaded(); // true ONCE EVERY MODULE FINISHED; CHECK THE CAPABILITY YOU NEED TOO
String module = WaterMedia.loading(); // MODULE CURRENTLY LOADING
int step = WaterMedia.step(); // CURRENT LOADING STEP
int steps = WaterMedia.steps(); // TOTAL LOADING STEPS
```

Она загружает в таком порядке:
- Конфигурацию (`watermedia.toml`)
- Binaries (только если его JAR присутствует)
- `NetworkAPI`
- `CodecsAPI`
- `PlayerAPI`

`steps()` равен 5 с Binaries и 4 без него. `loading()`, `step()` и `steps()` можно читать из любого потока для экрана
загрузки.

- `start` выполняется один раз на процесс: остановки нет, повторный `start` бросает исключение, а неудавшийся запуск
  нельзя повторить.
- При null временной директорией становится `<java.io.tmpdir>/watermedia`, а рабочей директорией текущая. Последний
  аргумент говорит, клиент ли это; на выделенных серверах Binaries, кодеки и плеер не запускаются.
- Если необязательная часть (файловый сервер, _FFmpeg_) падает, она остаётся выключенной, а загрузка продолжается:
  проверяйте то, что вам нужно, например `CodecsAPI.ffmpegLoaded()`.
- Любая другая ошибка (конфигурация, установленный Binaries) заставляет `start` бросить `IllegalStateException` с этой
  ошибкой в качестве причины, а `loaded()` остаётся false.
- Никогда не вызывайте `start` из потока или колбэка WATERMeDIA: он откажется работать.

Каждый API знает, загрузился ли его модуль:

- `PlayerAPI.mrl` бросает `IllegalStateException`, пока не запустится плеер, а на выделенных серверах всегда.
- `NetworkAPI.upload` бросает исключение, пока не запустится сеть или если ему передали что-то, кроме существующего
  файла; недоступный или неправильно настроенный сервер виден в возвращённом статусе.
- `PlatformAPI` не требует запуска: `register`, `fetch` и `search` работают всегда. Платформы, которые используют
  Binaries (YouTube, _yt-dlp_), падают с `PlatformException`, пока он не загрузится, а на выделенных серверах всегда;
  без JAR Binaries `fetch` возвращает null для их ссылок.
- Декодирование изображений на чистой Java через `CodecsAPI`, `ServerMediaPlayer`, `MathUtil` и `MathEases` не требуют
  запуска.

Плеер владеет движками, которые создают ваши поставщики. Передавайте поставщики, а не уже созданные движки: если
источника нет, ничего нативного не останется висеть. Контексты OpenGL, Vulkan и OpenAL принадлежат вам: освобождайте
каждый плеер до их уничтожения и создавайте новые движки, когда перезагружаете устройство или контекст. Нативные
библиотеки никогда не выгружаются и не меняют версию, пока работает JVM.

## 1.1 ПРОГРАММНЫЕ ОГРАНИЧЕНИЯ
### Заблокированные лаунчеры
WATERMeDIA не запускается в Minecraft, если игру запустил _TLauncher_, а в сообщении об ошибке указано, по каким
признакам его определили. Остатки старой установки лишь записывают предупреждение в лог, а встраивающие приложения эту
проверку пропускают.

### Совместимые версии
Forge, NeoForge и Fabric загружают WATERMeDIA на клиентах и выделенных серверах этих версий и отклоняют остальные:

| Minecraft | Forge | NeoForge | Fabric Loader |
| --- | --- | --- | --- |
| 1.18.2 | 40.3.10 или новее (40.x) | ⛔ | 0.14 или новее (0.x) |
| 1.19.2 | 43.5.0 или новее (43.x) | ⛔ | 0.14 или новее (0.x) |
| 1.20.1 | 47.4.2 или новее (47.x) | ⛔ | 0.14 или новее (0.x) |
| 1.21.1 | 52.1.1 или новее (52.x) | 21.1.0 или новее (21.1.x) | 0.14 или новее (0.x) |
| 1.21.11 | 61.0.5 или новее (61.x) | 21.11.0 или новее (21.11.x) | 0.14 или новее (0.x) |
| 26.1.2 | 64.x | 26.1.2.x | 0.14 или новее (0.x) |
| 26.2 | 65.x | 26.2.0.x | 0.14 или новее (0.x) |
| 26.3 | 66.x | 26.3.0.x | 0.14 или новее (0.x) |

- В Minecraft принимается Java от 17 до 25.
- WATERMeDIA и Binaries принимают друг друга от 3.0.0 до 3.1.0 (не включая); старые сборки 3.0.0 BETA отклоняются.
- Fabric не умеет требовать зависимость только на клиентах, поэтому там bootstrap сам требует Binaries на клиентах.

## 1.2 ПУБЛИЧНЫЕ И ВНУТРЕННИЕ ПАКЕТЫ
Публичный API составляют пакеты `org.watermedia`, `api.codecs`, `api.network`, `api.platform`, `api.player` и
`api.util`, без их подпакетов. Всё остальное внутреннее.

Доступ к внутренним пакетам ничем не закрыт, но, пожалуйста, используйте публичные точки входа, такие как
`PlayerAPI.player` и `PlatformAPI.fetch`, и не трогайте то, что за ними. Если вы участвуете в разработке,
`gradle javadocInventory` покажет публичные методы без документации.

## 1.3 ДИАГНОСТИКА И ПРИМЕРЫ
Логгеры проекта называются `watermedia` и `watermedia_binaries`; для диагностики выставьте этим именам уровень DEBUG.

- Логи показывают ссылки полностью, чтобы помогать при отладке, но скрывают секреты: пароли в ссылках, JWT-токены,
  `Authorization`, `Cookie`, сессию Minecraft и любую пару `key=value`, похожую на секрет. Отправка логов из приложения
  проходит через тот же фильтр.
- Повторяющаяся проблема (короткий буфер, отклонённая раскладка, падающий колбэк, отклонённая загрузка) попадает в лог
  только в первый раз в каждом движке, плеере, сервере или кэше. Медленные итерации подсчитываются и выводятся один раз
  в конце.
- _FFmpeg_ пишет свои строки в тот же лог с маркером `FFmpeg`, через тот же фильтр секретов.
- Каждое сообщение исключения и каждая строка ошибки содержат код вида `(wm_err:0720)`. Каждый код является
  константой `WaterMedia.ERR_*` и указывает на одно место в WATERMeDIA, поэтому приводите его в отчётах об ошибках;
  **Upload Logs** в приложении перечисляет найденные.
- То, что пошло не так, но не остановило работу, становится предупреждением, например `(wm_warn:4000)`, и ваш интерфейс
  может его показать: см. [ошибки и предупреждения](#54-ошибки-и-предупреждения).
- `-Dwatermedia.glchecks=true` включает проверки ошибок OpenGL при загрузке кадров.

`src/test/java/org/watermedia/ApiGuideExample.java` содержит компилируемые примеры для каждого движка и для синхронного
воспроизведения (часы и ведомый плеер), а примеры с кодеками выполняются в `ApiGuideExampleTest`. Если вы участвуете в
разработке, с `-Prequire_natives=true` тесты падают, а не пропускаются, когда нативных библиотек _FFmpeg_ нет.

# 2. РАБОТА СО ССЫЛКАМИ
> [!NOTE]
> Настраивается: `platforms.allowMatureContent`, `searchLimit`, `searchCleanupInterval`, `biliBiliCookie`,
> `player.mrlCleanupInterval`, `player.whitelist.*` и `player.blacklist.*`. Смотрите их комментарии в
> `config/watermedia.toml`.

MRL (Multimedia Resource Location) превращает любую ссылку в медиа, которое она содержит: один или несколько источников,
у каждого свои варианты качества, аудиодорожки и метаданные. Он разрешается в фоне и остаётся в кэше.

## 2.1 РАЗРЕШЕНИЕ ССЫЛОК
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

Прямая ссылка завершается ошибкой, если сервер отвечает статусом ошибки или ответом без медиа; плейлисты HLS
открываются как одно видео, а плейлисты IPTV как один источник на канал.

Почему ссылка получила `BLOCKED`, подскажет `mrl.exception()`: `MatureContentException`, если это контент для взрослых,
а он не разрешён; `WhitelistException`, если сайт не разрешён белым списком; `BlacklistException`, если сайт запрещён
чёрным списком. Списки сайтов проверяют только саму ссылку в том виде, в каком вы её написали, ещё до любой платформы
или запроса, поэтому серверы, с которых платформа отдаёт поток, никогда не проверяются, а ссылки `water://global`
проходят всегда.

Если платформа не даёт миниатюру, `thumbnail()` видео или песни возвращает ссылку `water://virtual`: при её открытии
берётся кадр на 10% видео, первый кадр прямого эфира или обложка песни, как картинка до 640x360. Она завершается в
`ERROR`, если у медиа нет изображения. Каждый раз запрашивайте ссылку у источника, а не сохраняйте её: она открывается,
только пока её MRL загружен или картинка есть в кэше. Без _FFmpeg_ это null.

## 2.2 ПЛАТФОРМЫ
Ссылки с этих платформ разрешаются из коробки:

- 📺 YouTube, Twitch, Kick, BiliBili, Odysee, D.tube, VidLii
- 🐦 Twitter (X), Bluesky, TikTok, Facebook, Instagram
- 🎵 SoundCloud, Newgrounds (фильмы, музыка и арт)
- 🖼️ Imgur, Lightshot, Medal, Streamable, Sendvid
- 📁 Google Drive, Dropbox, MediaFire
- 🔞 PornHub (только при включённом `platforms.allowMatureContent`)
- 🔗 Прямые ссылки на любое видео, музыку, изображение или плейлист, локальные файлы и
  [ссылки `water://`](#24-протокол-water)

YouTube, SoundCloud, Facebook и Instagram воспроизводятся через _yt-dlp_, которому нужен Binaries. BiliBili
воспроизводится до 480p или до 1080p (8K с VIP) с cookie вашей сессии в `platforms.biliBiliCookie`.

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

Любая другая ошибка вашей платформы тоже оформляется как `PlatformException`, а альбом или плейлист пропускает плохой
элемент, а не падает целиком.

## 2.3 ПОИСК
YouTube (с Binaries), Twitch, Kick и Imgur поддерживают поиск по ключевым словам, а ваша платформа присоединяется к ним,
если переопределит `search(query, limit)`.

```java
List<PlatformResult> results = PlatformAPI.search("lofi");   // RETURNS AT ONCE; THE LIST FILLS AS PLATFORMS ANSWER
boolean searching = PlatformAPI.searching("lofi");           // false ONCE EVERY PLATFORM ANSWERED; POLL BOTH FROM THE UI
for (final PlatformResult hit: results) {
    show(hit.title(), hit.thumbnail(), hit.platform().name()); // WHEN PICKED, PlayerAPI.mrl(hit.uri()) OPENS IT LIKE ANY LINK
}
List<PlatformResult> fresh = PlatformAPI.search("lofi", true); // ASK THE PLATFORMS AGAIN INSTEAD OF THE CACHE
```

Новый запрос заменяет предыдущий, а пока пользователь продолжает печатать, запрос немного ждёт следующего нажатия
клавиши. Twitch и Kick показывают только каналы в прямом эфире.

## 2.4 ПРОТОКОЛ WATER
```java
PlayerAPI.mrl("water://local/config/song.mp3");              // ./config/song.mp3, RESOLVED AGAINST THE WORKING DIRECTORY
PlayerAPI.mrl("water://remote/xyz12345");                    // A FILE ON YOUR FILE SERVER (SEE UPLOADING AND DOWNLOADING FILES)
PlayerAPI.mrl("water://global/abcd6789");                    // A FILE ON OUR GLOBAL SERVER
```

Ссылки remote и global содержат ID файла, выданный сервером, а не путь к папке. Ссылки `water://virtual` ведут на
миниатюры, которые WATERMeDIA делает сама (см. [разрешение ссылок](#21-разрешение-ссылок)): их даёт источник, никогда не
пишите их сами.

## 2.5 ДОВЕРИЕ HTTPS И УЧЁТНЫЕ ДАННЫЕ
HTTPS работает из коробки с сертификатами, которым Java уже доверяет, и эта проверка никогда не отключается.

Используете самоподписанный сертификат или собственный центр сертификации? Импортируйте его в truststore и укажите этот
truststore Java до запуска WATERMeDIA (в Minecraft добавьте те же опции `-D` в аргументы JVM лаунчера):

```shell
keytool -importcert -alias my-server -file my-server.crt -keystore my-truststore.jks -storepass changeit -noprompt
java -Djavax.net.ssl.trustStore=my-truststore.jks -Djavax.net.ssl.trustStorePassword=changeit -jar my-app.jar
```

- Пустой или повреждённый truststore не даёт _FFmpeg_ запуститься, поэтому видео остаётся выключенным, пока его не
  исправят.
- Собственная сборка _FFmpeg_ может проверять HTTPS своими сертификатами вместо сертификатов Java (сборка с _Schannel_
  доверяет хранилищу Windows). Без сетевых патчей WATERMeDIA она отказывается открывать ссылки, которым нужны cookie
  или вход, потому что могла бы отправить их на другой сервер.
- Заголовки входа и cookie (`Authorization`, `Cookie`, `X-WaterMedia-Token`) никогда не уходят вслед за редиректом на
  другой сервер, а редиректы ведут только на ссылки http или https.

# 3. ВОСПРОИЗВЕДЕНИЕ МЕДИА
> [!NOTE]
> Настраивается: `player.defaultQuality`, `player.cacheBudget`, `player.watertx.cache`, `player.watertx.cacheCodec` и
> `player.watertx.texturesBudget`. Смотрите их комментарии в `config/watermedia.toml`.

## 3.1 СОЗДАНИЕ ПЛЕЕРА И УПРАВЛЕНИЕ ИМ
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

`player` возвращает null, если источник ещё разрешается, такого индекса нет, бэкенд отсутствует или конструирование
бросает `Exception` (а вот `Error` пробрасывается дальше). Проверьте статус MRL, прежде чем повторять попытку. Здесь
списки сайтов проверяются ещё раз: если к этому моменту они отклоняют ссылку, её MRL получает статус `BLOCKED`.

- Поставщики вызываются только при необходимости, а изображения никогда не вызывают аудиопоставщик.
- Поставщик, возвращающий null, отключает этот вывод, например `() -> null` в качестве графического движка для
  воспроизведения только звука.
- Никогда не делите один движок между плеерами.

`TxMediaPlayer` воспроизводит поддерживаемые изображения и анимации, `FFMediaPlayer` воспроизводит аудио и видео через
_FFmpeg_, а `ServerMediaPlayer` представляет собой часы синхронизации без декодирования и нативных движков.

У всех трёх плееров одинаковые методы управления: они возвращают `true`, когда вызов сработал, и `false`, когда он был
отклонён (сейчас это невозможно, плеер уже освобождён или скорость вне диапазона). Настройки вывода ничего не
возвращают.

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

Вызывайте `speed(...)`, когда аудиоконтекст текущий: плеер берёт только ту скорость, которую принял аудиодвижок.

Текстура DDS (BC1, BC3 или BC7) уходит в GPU как есть на OpenGL и Vulkan, если GPU умеет её читать; на Vulkan
`VKContext.textureCompressionBC()` сообщает, включили ли вы её на своём устройстве. AWT и JavaFX её не показывают. С
установленным Binaries анимации и большие изображения (от 1024x1024) после первого раза хранятся в кэше именно так,
поэтому открываются без декодирования и занимают минимум в 4 раза меньше VRAM.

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

- Слушатель выполняется в том потоке, который вызвал изменение: в потоке воспроизведения, в тикере синхронизации или, у
  изображений, в потоке того, кто вызывает `status()`, `time()` или `texture()`.
- Он никогда не выполняется, пока удерживается блокировка плеера, и не выполняется в потоке, которого ждёт `release()`.
  `STOPPED` от `release()` приходит, когда всё уже освобождено, включая движки.

| Состояние плеера | Значение |
| --- | --- |
| `WAITING` | Создан и ждёт условий для запуска. |
| `LOADING` | Загружает или подготавливает медиа. |
| `BUFFERING` | Ждёт достаточного количества данных, чтобы продолжить. |
| `PLAYING` | Воспроизводит медиа. |
| `PAUSED` | На паузе и готов продолжить. |
| `STOPPED` | Остановлен и готов начать с начала. |
| `ENDED` | Дошёл до конца медиа. |
| `ERROR` | Воспроизведение столкнулось с ошибкой. |

`Status.allows(next)` сообщает, может ли пауза, продолжение, буферизация, завершение, остановка или ошибка перевести
статус прямо в `next`. Запуск, перемотка и перезапуск следуют своим правилам: `LOADING` заканчивается, когда открывается
пайплайн (или при остановке или ошибке), перемотка в `ENDED` или `STOPPED` перезапускает плеер, а у `STOPPED` нет прямых
переходов.

### Воспроизведение назад
```java
player.speed(-1.0f);                                         // SPEEDS FROM -4 UP TO 4, EXCEPT 0
```

- Медиа должно поддерживать перемотку (`canSeek()`), поэтому прямые эфиры никогда не идут назад. Отрицательная скорость,
  заданная до открытия источника, проверяется при открытии и возвращается к 1 с предупреждением, если это невозможно.
- Звук тоже идёт назад. Java Sound не умеет менять скорость, поэтому отказывает.
- `start()` начинает с конца. Дойдя до начала, плеер переходит в `ENDED` или, с `repeat(true)`, прыгает в конец. Без
  известной длительности нет конца, с которого можно начать: `ServerMediaPlayer` отклоняет `start()`, а остальные плееры
  идут вперёд со скоростью 1 и оставляют предупреждение.
- Если машина не справляется, кадры отбрасываются, а время идёт дальше.

## 3.2 АУДИОДОРОЖКИ И ЯЗЫКИ
Дублированные видео и файлы с несколькими аудиопотоками воспроизводят оригинальный звук (или звук файла по умолчанию),
если вы не попросите другой.

```java
player.audioLanguage("es-MX"); // PREFERRED FROM THE NEXT START; null CLEARS IT
for (final MediaPlayer.AudioTrack track: player.audioTracks()) {
    if ("es".equals(track.lang())) player.audioTrack(track); // SWITCHES RIGHT AWAY ON A RUNNING PLAYER
}
```

- Порядок выбора такой: то, что вы выбрали через `audioTrack(...)`, затем `audioLanguage(...)`, затем оригинал (или
  аудиопоток файла по умолчанию), а иначе первый поток. `es-MX` сначала ищет `es-MX`, затем `es-419`, `es` или `spa`.
  Без `audioLanguage(...)` играет оригинал, а не автоматический дубляж.
- `audioTracks()` перечисляет по одному `AudioTrack(track, stream, name, lang)` на каждый поток: сначала потоки
  основного файла, затем каждой отдельной дорожки. `track` равен `AudioTrack.MAIN` или индексу отдельной дорожки, а
  `stream` является индексом _FFmpeg_ внутри неё.
- Отдельная дорожка, которая ещё не воспроизводилась, показывается как одна запись `provisional()` (`stream` равен -1) с
  названием и языком от платформы, поэтому получение списка не открывает все дубляжи. Как только она заиграет, её
  заменят реальные потоки. Список неизменяемый, и его может читать любой поток.
- `audioTrack(track)` возвращает `true`, если выбор изменился. Работающий плеер перестраивает свой пайплайн на текущем
  времени (прямой эфир перескакивает к самому свежему моменту), а выбор сохраняется при смене качества и перезапусках.
  `audioTrack()` возвращает то, что играет сейчас. Плееры изображений, серверные плееры и плееры без звука ничего не
  перечисляют.

## 3.3 ВЫБОР ДВИЖКОВ
Vulkan идёт в первую очередь, а OpenGL остаётся поддерживаемым. Какой бэкенд использовать, решает ваш слой рендеринга.

| Фабрика | Обязательства хоста |
| --- | --- |
| `PlayerAPI.glEngine(renderThread, executor)` | Исполнитель работает в потоке контекста OpenGL: выполняйте его задачи каждый кадр и ещё раз после `release()`. Если оба аргумента null, контекстом должен владеть вызывающий поток. Никогда не переносите движок между контекстами. |
| `PlayerAPI.vkEngine(context)` | Передайте `VKContext`, который живёт дольше движка: держите `queueLock()` вокруг своих submit и present и выполняйте колбэки `retire(...)`, когда завершатся ваши кадры в полёте (все сразу, если устройство уходит). Чтобы декодировать на GPU, см. [Декодирование через Vulkan](#декодирование-через-vulkan). |
| `PlayerAPI.awtEngine(onFrame)` | Рисуйте опубликованное изображение из UI на AWT/Swing; при необходимости перенаправляйте необязательный колбэк в поток UI. |
| `PlayerAPI.jfxEngine(onFrame)` | Нужна среда выполнения JavaFX 13+; привяжите изображение движка к своему UI. Без неё фабрика бросает `IllegalStateException` вместо ошибки линковки. |
| `PlayerAPI.headlessEngine()` / `headlessEngine(preload)` | Захватывает кадры без графического контекста, удобно для тестов и обработки изображений. Как и любой движок, существует только на клиентах; выделенный сервер создаёт только часы `ServerMediaPlayer`. |
| `PlayerAPI.alEngine()` | Контекст OpenAL должен быть текущим в потоках, которые работают со звуком. |
| `PlayerAPI.alEngine(true)` | Тот же контракт OpenAL, воспроизведение через позиционные моно-синки (стереопары и дополнительные динамики). |
| `PlayerAPI.jsEngine()` | Устройство и линия Java Sound доступны; без позиционного звука. |

> [!IMPORTANT]
> **OpenGL:** для конвертации YUV и видео в оттенках серого на GPU нужен OpenGL 3.2 core (GLSL 150); без него кадры
> конвертируются в BGRA на CPU. Для загрузки прямо из потока декодирования нужен OpenGL 4.4 или `ARB_buffer_storage`;
> более старые драйверы загружают кадры в потоке рендеринга через два пиксельных буфера.

> [!IMPORTANT]
> **Vulkan:** `queue()` должна принимать задачи compute и transfer.
> - **Zero copy:** декодированные плоскости попадают на GPU без копирования на CPU, если устройство включает
>   `VK_EXT_external_memory_host` (`hostImportSupported()` возвращает true) и буфер плоскости выровнен по
>   `minImportedHostPointerAlignment()`; иначе плоскость копируется через staging-буфер.
> - **Аппаратная конвертация YUV:** 8-битные SDR-кадры NV12 и YUV 4:2:0, 4:2:2 и 4:4:4 с чётными размерами и без
>   основных цветов BT.2020 конвертируются аппаратно в сэмплере, если устройство включает `samplerYcbcrConversion`
>   (Vulkan 1.1, `ycbcrSampler()` возвращает true); все остальные раскладки используют вычислительный проход (compute
>   pass).
> - **Раскладки:** помимо 8-битных BGRA, RGBA, YUYV и UYVY, раскладке нужны форматы плоскостей с поддержкой
>   сэмплирования, линейной фильтрации и записи через transfer, иначе она откатывается на BGRA. RGB откатывается всегда.
> - **Декодирование на GPU:** см. [Декодирование через Vulkan](#декодирование-через-vulkan).

Движки запечатаны (sealed): вы предоставляете контексты и исполнители, а не собственные движки. Каждый движок сам
управляет своими текстурами, аудиоисточниками и буферами.

Все движки следуют одному и тому же жизненному циклу:

- `release()` идемпотентен, никогда не должен выполняться одновременно с плеером, который передаёт ему данные, и
  оставляет движок неактивным: `released()` равен true, а `texture()` возвращает 0.
- Плеер проверяет `supports(format, bits)` перед загрузкой и откатывается на 8-битный BGRA, если движок отказывается от
  раскладки.
- Загрузки никогда не бросают исключений: при сбое драйвера кадр отбрасывается с одной ошибкой в логе, а последний кадр
  остаётся на экране.
- Программные и headless-движки отдают ненулевое значение-заглушку (sentinel) вместо дескриптора GPU, поэтому
  сравнивайте дескриптор только с 0.
- `PixelFormat.planeWidth`, `planeHeight`, `texelBytes` и `frameBytes` вычисляют размер каждой плоскости движка,
  например, чтобы узнать, сколько памяти он использует. Они округляют вверх, как _FFmpeg_, поэтому нечётные размеры не
  теряют цветность.

Работа с цветом:

- Движки OpenGL и Vulkan конвертируют YUV с той матрицей (BT.601, BT.709 или BT.2020), диапазоном и положением
  цветности, которые объявляет каждое видео. Если видео ничего не объявляет, они угадывают, как _mpv_: BT.601 для
  SD-кадров (уже 1280 пикселей и высотой до 576 строк), иначе BT.709.
- HDR в PQ и HLG отображается как SDR: цвета BT.2020 переводятся в BT.709, а светлые участки сжимаются так, чтобы пик в
  1000 нит достигал белого.
- Движки на одном контексте или устройстве делят эту конвертацию, и она уходит вместе с последним из них. Освободите
  каждый движок и дайте его очистке выполниться (в исполнителе OpenGL или в `VKContext.retire`), прежде чем уничтожать
  контекст или устройство.
- Программные движки получают BGRA, который _FFmpeg_ конвертирует с объявленными матрицей и диапазоном, без tone mapping
  для HDR.

OpenAL требует, чтобы его контекст был текущим в каждом потоке плеера, включая тикер синхронизации. Java Sound не нужны
дополнительные блокировки, а когда аудиофрагмент не помещается в линию, он открывает линию пошире и отбрасывает то, что
ещё оставалось в старой.

> [!IMPORTANT]
> **OpenAL:** 4-, 6-, 7- и 8-канальному звуку на обычном движке нужен `AL_EXT_MCFORMATS` (пространственные движки сводят
> всё в стерео), моно- и стереосэмплам float и double нужны `AL_EXT_FLOAT32` и `AL_EXT_DOUBLE` (surround во float идёт
> вместе с `AL_EXT_MCFORMATS`), а часам, которые учитывают задержку вывода устройства, нужен `AL_SOFT_source_latency`;
> без них звук конвертируется в то, что устройство умеет воспроизводить.
> [Обработчикам окружения](#обработчики-окружения), которые используют EFX, нужен `ALC_EXT_EFX`.

Автономное приложение (при открытии JAR WATERMeDIA) использует Vulkan, если вы не выберете OpenGL, а если Vulkan
недоступен, именно этот запуск идёт на OpenGL, а ваш выбор не меняется. `-Dwatermedia.engine=opengl` или
`-Dwatermedia.engine=vulkan` принудительно задаёт движок на один запуск. Его настройки (движок, масштаб интерфейса,
CRT-эффект и звук клика) сохраняются в `config/app.properties`.

### Декодирование через Vulkan
По умолчанию `VKContext.deviceInfo()` возвращает null, и видео загружается из RAM. Переопределите его, описав, как вы
создали своё устройство (цепочка возможностей, переданная в `vkCreateDevice`, которую нельзя освобождать или менять,
пока живёт устройство, включённые расширения экземпляра и устройства и очереди, созданные для каждого семейства), и
_FFmpeg_ будет декодировать H.264, H.265 и AV1 через Vulkan Video без пересылки через RAM.

> [!IMPORTANT]
> Для декодирования через Vulkan нужны:
> - Экземпляр и устройство Vulkan 1.3 с включёнными `timelineSemaphore` и `synchronization2`.
> - `VK_KHR_video_queue`, `VK_KHR_video_decode_queue` и расширение декодирования для каждого ускоряемого кодека:
>   `VK_KHR_video_decode_h264`, `VK_KHR_video_decode_h265` или `VK_KHR_video_decode_av1`.
> - Свободные очереди на вашем устройстве или расширения внешней памяти и семафоров для двойника; оба варианта описаны
>   ниже.
> - Нативные библиотеки с Vulkan Video (`CodecsAPI.vulkanDecode()` возвращает true) и включённый
>   `codecs.ffmpeg.hardwareAccel`.

Тогда _FFmpeg_ декодирует в одном из двух мест:

- **Ваше устройство**, если у него есть свободные очереди для _FFmpeg_: очередь compute (она же принимает transfer),
  отличная от `queue()`, и очередь декодирования видео, причём `queue()` создана последней в `queueFamily()`. _FFmpeg_
  забирает все остальные очереди каждого семейства и отправляет в них работу из своих потоков, поэтому, пока существуют
  плееры, не трогайте эти очереди и не вызывайте `vkDeviceWaitIdle`; ожидайте собственную очередь (`vkQueueWaitIdle` под
  `queueLock()`).
- **Двойник**, если у вашего устройства нет таких очередей, но включены `VK_KHR_external_memory_win32` и
  `VK_KHR_external_semaphore_win32` на Windows или `VK_KHR_external_memory_fd` и `VK_KHR_external_semaphore_fd` на
  других системах. Движок создаёт второе устройство на том же GPU, _FFmpeg_ декодирует там, и каждое изображение
  импортируется в ваше устройство. Ваши очереди остаются только вашими.

В любом случае освобождайте каждый плеер до уничтожения устройства или его экземпляра.

> [!IMPORTANT]
> Видео в 4:2:2, 4:4:4 и 12 бит декодируется на GPU только через _libplacebo_, которая превращает любую декодированную
> раскладку в SDR RGBA (HDR проходит tone mapping). Ей нужны `hostQueryReset`, `runtimeDescriptorArray`,
> `shaderStorageImageArrayNonUniformIndexing` и `maintenance4` на декодирующем устройстве, а на вашем собственном
> устройстве ещё и вторая очередь в `queueFamily()`; двойник включает эти возможности сам, если GPU их поддерживает. Без
> _libplacebo_ на GPU декодируются только потоки 4:2:0 (8 и 10 бит), и движок конвертирует их своими шейдерами.

## 3.4 ПРОСТРАНСТВЕННЫЙ ЗВУК
Создайте движок через `PlayerAPI.alEngine(true)` до создания плеера; пространственный режим остаётся зафиксированным на
всё время его жизни. Стерео- и surround-звук сводится в стерео (моно остаётся моно) и воспроизводится через синки
(sinks), то есть позиционные моно-источники. Обычный `alEngine()` воспроизводит всё на одном источнике без позиции, а у
Java Sound пространственного звука нет (он возвращает `false`).

Движок стартует с одним основным синком на `Mix.MONO`, без позиции. Передайте `SpatialAudio`, чтобы разместить его в
мире, или `null`, чтобы вернуться к обычному воспроизведению без позиции и эффектов. Громкость, отключение звука,
скорость, пауза и `sync` доходят до каждого синка.

```java
import org.watermedia.api.player.SFXEngine.SpatialAudio;

final ALEngine audio = PlayerAPI.alEngine(true);
final SpatialAudio position = new SpatialAudio(
        blockX + 0.5, blockY + 0.5, blockZ + 0.5,
        8.0f, 64.0f, 1.0f, false, null);
audio.spatialAudio(position);
```

Создавайте, обновляйте и освобождайте движок в звуковом исполнителе хоста, когда его контекст OpenAL текущий.
Устройство, контекст и слушатель принадлежат вам, и они должны пережить плееры, которые их используют.

- `FFMediaPlayer` использует собственные потоки, поэтому контекст должен быть текущим для всего процесса. Хосты, которые
  делают его текущим только для отдельного потока (thread-local), не поддерживаются.
- Движок отклоняет чужой или отсутствующий контекст и никогда не переключает и не пересоздаёт ваш.
- Освобождайте плееры перед перезагрузкой устройства, а затем создавайте новые движки в новом контексте.
- `FFMediaPlayer.release()` останавливает свой пайплайн и дожидается его завершения перед удалением источника: вызывайте
  его до уничтожения контекста и никогда из колбэка этого пайплайна.

`SpatialAudio` отклоняет позиции, которые не помещаются во float OpenAL, расстояния, не удовлетворяющие
`0 < referenceDistance < maxDistance`, и отрицательный rolloff (0 отключает затухание). То, как звук затухает, решает
модель расстояния вашего хоста; API никогда не трогает ни её, ни слушателя, ни скорость источника, поэтому `maxDistance`
не всегда означает тишину.

### Синки: стереопары и дополнительные динамики
Одно декодирование обслуживает все синки, поэтому стереопара или дополнительный динамик не стоят ни второго скачивания,
ни второго декодирования. Каждый синк воспроизводит один `ALEngine.Mix`: `LEFT`, `RIGHT` или `MONO` (среднее). На
моно-медиа все миксы звучат одинаково, поэтому стереопара никогда не замолкает.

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

- Основной синк владеет `player.audioSource()`, ведёт часы и живёт столько же, сколько движок (его `release()`
  возвращает `false`). `player.sinks()` перечисляет основной первым; без пространственного движка OpenAL `sinks()` даёт
  пустой список, а `addSink(...)` даёт `null`.
- Каждый синк ставит в очередь одни и те же сэмплы, и управляются они вместе, поэтому стереопара остаётся выровненной с
  точностью до сэмпла. Добавление синка во время воспроизведения или смена микса на стерео-медиа заново выравнивает
  очереди по основному синку с крошечной паузой.
- У каждого синка свой `spatialAudio(...)`: адаптер окружения получает источник этого синка, а `sink.release()`
  сбрасывает его перед удалением источника. Освобождение плеера освобождает все синки.
- Добавляйте, изменяйте и освобождайте синки в звуковом исполнителе, когда контекст текущий; их запросам (`source()`,
  `mix()`, `spatialAudio()`, `released()`) он не нужен.
- Хост может использовать источник синка в своей звуковой системе и менять его усиление (gain), высоту тона (pitch) и
  позицию, но никогда не запускать, не ставить в очередь, не снимать с очереди и не удалять его. Новый синк стартует с
  усилением и высотой тона движка.

### Обработчики окружения
Последний аргумент `SpatialAudio` представляет собой необязательный `SpatialAudio.Environment`, который применяет ваши
собственные эффекты, например окклюзию или реверберацию, к каждому источнику OpenAL. Это дверь для модов
пространственного звука: напишите в своём моде небольшой адаптер, который передаёт им каждый источник, и загружайте его,
только когда такой мод установлен.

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

- Держите один стабильный экземпляр обработчика между обновлениями и вызывайте `spatialAudio(...)` из звукового
  исполнителя хоста, когда контекст текущий.
- Перед каждым `process` позиция восстанавливается, а фильтры и посылы (sends) источника очищаются, поэтому вы можете
  сдвигать `AL_POSITION`, но должны применять всё окружение при каждом вызове.
- Ограничивайте частоту обновлений на стороне хоста (а не досрочным выходом внутри обработчика) и распределяйте много
  плееров по разным тикам.
- Движок удаляет только свой источник и буферы, но никогда фильтры или слоты эффектов обработчика.
- Если `process` или `reset` бросает исключение, эффекты очищаются, а исключение идёт дальше; падающий `reset` не мешает
  удалить источник при освобождении.
- `auxOnly = true` просит выдавать только отражённый звук, но не глушит прямой путь: отключайте звук плеера, когда нужна
  полная тишина.
- Обработчик выполняется только при ваших обновлениях и никогда не из цикла декодирования. Базовому позиционированию EFX
  не нужен; обработчику, который использует EFX, нужно устройство с его поддержкой.

### Проверка
`SpatialAudioTest` и `ALSinkTest` проверяют пространственный звук и синки на реальном OpenAL: аргументы, затухание,
окружения, исключения, контексты, миксы и опустошение буфера (underrun). Им нужно устройство вывода OpenAL, а случаям с
декодированием ещё и нативные библиотеки _FFmpeg_.

## 3.5 СИНХРОННОЕ ВОСПРОИЗВЕДЕНИЕ
`PlayerAPI.serverPlayer()` создаёт `ServerMediaPlayer`: часы без медиа и движков, которые работают на обеих сторонах.
Они следят за временем (запуск, пауза, перемотка, скорость, повтор и конец), а каждое изменение увеличивает
`revision()`. Остальное за вами: кто управляет часами, как снимки доходят до клиентов и где вы сохраняете позицию.

```java
ServerMediaPlayer clock = PlayerAPI.serverPlayer();
clock.syncDuration(durationMs);
clock.start();
// ON EVERY SERVER TICK: SEND clock.snapshot() WITH YOUR OWN PACKET WHEN clock.revision() MOVED
MediaPlayer player = PlayerAPI.player(mrl, gfxSupplier, sfxSupplier);
player.sync(snapshot); // ON THE CLIENT, FOR EVERY SNAPSHOT RECEIVED
```

Плеер, получивший снимок через `sync(PlayerState)` (или `sync(ByteBuffer)` для закодированной формы), с этого момента
следует за часами. Каждые 50 мс он:

- Повторяет статус снимка: запуск, паузу и остановку. Снимок с `BUFFERING`, который бывает только у собранного вручную
  снимка, удерживается как пауза.
- Перенимает его повтор и скорость.
- Корректирует позицию через `seekQuick` (с ограничением частоты), когда `drift()` превышает `tolerance(ms)` (по
  умолчанию одна секунда).

Последний полученный снимок всегда побеждает, поэтому отправляйте их по порядку. `authority()` возвращает этот снимок,
`authorityTime()` оценивает, где часы находятся сейчас, а `following()` сообщает, следует ли плеер за часами. Коррекция
никогда не трогает скорость, пропускается во время загрузки или буферизации, а на повторяющемся медиа идёт кратчайшим
путём через цикл.

Команда, отданная плееру, который следует за часами, отменяется на следующем тике, поэтому передавайте команды
пользователя часам своими пакетами, а результат пусть принесёт снимок. Покадровый шаг отклоняется, а громкость,
отключение звука, масштабирование и пространственный звук всегда остаются локальными.

Часы держат свою позицию (ноль после `start()`), пока `syncDuration(ms)` или `live(true)` не скажет им, что играет.
Отправьте длительность один раз с клиента, который открыл источник (побеждает первое положительное значение), и
восстанавливайте сохранённую позицию через `syncTime(ms)` после `start()`, который начинает с нуля. Без длительности или
в прямом эфире перемотки нет (`canSeek()` равен false). `release()` замораживает позицию и оставляет часы в `STOPPED`:
отправьте этот последний снимок, прежде чем избавляться от часов, иначе у клиентов останется предыдущий. Освобождайте
каждый плеер, когда заканчивается его сессия.

В синхронизированной сессии клиенты до версии 3.0.5 отклоняют снимок с отрицательной скоростью или скоростью выше 4.

### Формат снимка
`MediaPlayer.PlayerState` представляет собой запись фиксированного размера в 27 байт в порядке big-endian (версия,
ревизия, статус, время, длительность, скорость, флаги). `PlayerState.read(ByteBuffer)` читает только эти байты при любом
порядке байтов буфера и оставляет остальное вашему транспорту; если снимок отклонён, позиция буфера не сдвигается. Сами
проверяйте, кто отправил каждый снимок: библиотека никого не идентифицирует.

## 3.6 ЧАСЫ ПЛЕЕРА
Каждый плеер работает на своих `DefaultClock`: это системные часы, которые поправляет звук. Если временем управляете вы,
например в монтажном редакторе, передайте его, и плеер будет ему следовать:

```java
player.clock(new SimpleClock(timeline::timeMs, timeline::speed)); // MILLISECONDS AND SPEED OF YOUR TIMELINE; SPEED 0 HOLDS THE PLAYER
player.clock(null);                                          // BACK TO ITS OWN DefaultClock
```

- Скорость 0 означает паузу, отрицательная воспроизводит назад, а расхождение больше `tolerance(ms)` становится
  перемоткой. Звук подстраивается под часы, а не управляет ими.
- С `repeat(true)` ваше время идёт по медиа по кругу. За его пределами остаётся последняя картинка, пока ваше время не
  вернётся, поэтому сам плеер никогда не заканчивает.
- Для `seek`, `pause` и `speed` нужно ещё и согласие часов, а `SimpleClock` отказывает, потому что только читает. Чтобы
  принимать эти команды, унаследуйте `MasterClock` и переопределите `seek`, `pause` и `speed`. Ваши часы могут выйти за
  4 или -4, но без звука.
- Медиа без перемотки, например прямой эфир, берёт от них только паузу.
- Плеер читает часы из любого потока, включая поток рендеринга: отвечайте быстро. Если они бросят исключение, плеер
  продолжит с последнего хорошего ответа и оставит предупреждение.
- `clock(...)` возвращает false, когда ничего не изменилось, у `ServerMediaPlayer`, у освобождённого плеера и пока плеер
  следует за сессией. В обратную сторону `sync(...)` бросает `IllegalStateException`, если часы ваши.

Чтобы экспортировать видео покадрово, плеер не нужен: вызовите `seek(ms)` у `Demuxer` и возьмите один `frame()` (см.
[чтение](#51-чтение)).

# 4. ЗАГРУЗКА И СКАЧИВАНИЕ ФАЙЛОВ
> [!WARNING]
> Сервер работает по обычному HTTP: если он смотрит в интернет, поставьте его за HTTPS-прокси. С токеном по умолчанию он
> отказывается запускаться где-либо, кроме `127.0.0.1`: задайте свой токен и меняйте его при каждом обновлении сервера,
> чтобы посторонние не могли загружать файлы.

> [!NOTE]
> Настраивается: `network.server`, `serverBindAddress`, `serverPort`, `remoteUrl`, `token`, `maxServerRequests`,
> `serverTimeout`, `maxUploadSize` и `maxStorageSize`. Смотрите их комментарии в `config/watermedia.toml`.

Необязательный файловый сервер хранит файлы, которые загружают ваши игроки, и делится ими со всеми через ссылки
`water://remote/<id>`. Чтобы им пользоваться:

1. Включите его через `network.server`: `DEDICATED` запускает его на выделенных серверах, `ALWAYS` ещё и на клиентах.
2. Откройте его порт наружу: сам сервер этого не делает.
3. Укажите в `network.remoteUrl` публичный адрес и порт сервера, на сервере и на каждом клиенте.
4. Задайте серверу и каждому клиенту один и тот же собственный `network.token`.

При запуске сервер проверяет свой порт: он должен быть свободен на `serverBindAddress`, а `network.remoteUrl` должен
отвечать с этого же сервера. Если проверка не проходит (порт занят или закрыт, неверный `remoteUrl`, роутер без NAT
loopback), сервер остаётся выключенным, а в логе указана причина.

Загруженные файлы попадают в `watermedia/files` в рабочей директории сервера; удаляйте их оттуда, чтобы освободить
место.

## 4.1 ЗАГРУЗКА
```java
NetworkAPI.UploadStatus status = NetworkAPI.upload(new File("clip.mp4"));
// LATER, FROM A TICK OR A UI TIMER
if (status.completed()) {
    URI link = status.uri(); // water://remote/<id>, READY FOR PlayerAPI.mrl
} else if (status.failed()) {
    String reason = status.error();
}
```

`NetworkAPI.upload` загружает в фоне и возвращает по одному `UploadStatus` на файл: `percentage()` и `displaySpeed()`
отслеживают передачу, `cancel()` останавливает её, а `error()` сообщает, почему загрузка не удалась.

`NetworkAPI.serverEnabled()` сообщает, запущен ли файловый сервер. Хост, на котором он работает, сразу получает true;
остальные в фоне опрашивают `network.remoteUrl` и получают false, пока сервер не ответит. Получив true, метод так и
возвращает true, поэтому вызывайте его из тика или таймера интерфейса, прежде чем предлагать загрузку.

## 4.2 СКАЧИВАНИЕ
> [!NOTE]
> Настраивается: `network.timeout`, `maxRedirects` и `maxTextBytes`. Смотрите их комментарии в `config/watermedia.toml`.

Воспроизводите удалённые файлы как любую другую ссылку: `PlayerAPI.mrl("water://remote/<id>")`. Для обычной работы с
HTTP `NetRequest` (в `org.watermedia.api.util`) отправляет один запрос с теми же правилами безопасности, что и
воспроизведение:

```java
try (NetRequest request = new NetRequest("https://example.com/pack.zip").httpsOnly().maxBytes(64L * 1024 * 1024)) {
    request.send();
    request.download(Path.of("pack.zip"), expectedSha256); // THE DIGEST IS MANDATORY
}
```

- `download(path, sha256)` записывает новый файл, проверяет его и удаляет, если что-то пошло не так.
- Каждый запрос отправляется один раз: настройте его, выполните `send()` и прочитайте ответ в одном и том же потоке.
- `text()` и `inputStream()` возвращают тело ответа с ошибочным статусом, а не бросают исключение, а `json(type)`
  разбирает его, если это JSON (null для любого другого типа); проверяйте `statusCode()`.

# 5. КОДЕКИ
> [!NOTE]
> Настраивается: `codecs.maxImageSourceSize`, `codecs.maxRegisteredSourceSize`, `codecs.png.failOnCorruptedData`,
> `codecs.png.useBKGDChunk`, `codecs.svg.maxSize` и `codecs.vp8.brokenTokens`. Смотрите их комментарии в
> `config/watermedia.toml`.

`CodecsAPI` читает, записывает и конвертирует медиа без плеера. Изображения используют наши кодеки на чистой Java, без
запуска и без _FFmpeg_; видео и звук проходят через _FFmpeg_, поэтому сначала проверьте `CodecsAPI.ffmpegLoaded()`.

| Формат | Чтение | Запись | На чём работает |
| --- | --- | --- | --- |
| PNG, APNG, GIF | ✅ | ✅ | Java |
| JPEG, WebP, SVG, Netpbm | ✅ | ⛔ | Java |
| DDS (BC1, BC3, BC7) | ✅ | ✅ | Java; для записи нужен Binaries |
| MP4, MOV, MKV, WebM | ✅ | ✅ | _FFmpeg_ |
| Ogg, MP3, M4A (только звук) | ✅ | ✅ | _FFmpeg_ |
| AVI, FLV, MPEG-TS и остальное, что знает _FFmpeg_ | ✅ | ⛔ | _FFmpeg_ |

`Muldex` это формат файла, например `Muldex.MP4`, а кодек это просто имя, например `Codec.H264`. `codecs()` перечисляет
всё, что несёт формат, а `decoders()` и `encoders()` только то, что эта установка умеет в нём читать и записывать.

## 5.1 ЧТЕНИЕ
### Изображения и анимации
```java
ImageData image = CodecsAPI.decode(bytes);                   // A byte[], A ByteBuffer, AN InputStream OR A Path
Frame first = image.frames().get(0);                         // A STILL PICTURE HAS ONLY THIS ONE
ByteBuffer pixels = first.pixels();                          // TIGHTLY PACKED; JPEG AND WEBP COME ROTATED TO THEIR EXIF ORIENTATION
long delayMs = first.durationMs();                           // HOW LONG IT STAYS ON SCREEN
PixelFormat format = image.format();                         // BGRA (GRAY FOR GRAYSCALE JPEGS)
boolean forever = image.repeat() == ImageData.REPEAT_FOREVER;

ImageData rgba = CodecsAPI.decode(bytes, PixelFormat.RGBA);  // ASK FOR BGRA, RGBA OR GRAY AND IT CONVERTS
```

- `decode` держит в памяти все кадры, до 512 MiB. Длинную анимацию проходите через `Demuxer`, он ниже.
- DDS отдаёт свои сжатые блоки для GPU, поэтому конвертировать его нельзя.
- Для некоторых форматов, которые `sniff` распознаёт как изображения (BMP, TIFF, AVIF...), декодера пока нет.

### Видео и звук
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

- Без `resample(...)` картинки приходят в размере и раскладке кодека, обычно YUV. `Resampler.frames(format)` меняет
  только раскладку, а с размером растягивает точно до него.
- После `seek(ms)` методы `frame()` и `samples()` продолжают ровно оттуда.
- Каждый кадр и блок ваш, его можно хранить. `frame(buffer)` пишет в ваш буфер, а `frame(old)` поверх кадра, который вам
  больше не нужен, и по возможности трогает только изменившееся.
- Читаете картинку и звук из одного `Demuxer`? Чередуйте их: то, что ждёт очереди, хранится до 32 MiB, а потом самое
  старое отбрасывается с предупреждением.
- `info().tracks()` перечисляет все дорожки. Обложка отмечена `cover()`, и `video()` никогда её не возвращает.
- Не меняйте `ByteBuffer` или `byte[]`, пока не закроется его `Demuxer`: он общий, а не скопированный. Поток идёт только
  вперёд, поэтому форматы, которым нужно вернуться назад, просят буфер или `Path`.

### В своих потоках
`frame()` и `samples()` делают всё в потоке, который их вызвал. Если у вас по потоку на дорожку, используйте пакеты:

```java
Demuxer demuxer = CodecsAPI.demuxer(source);
Decoder decoder = demuxer.decoder(demuxer.info().video());

// DEMUX THREAD
for (Packet packet; (packet = demuxer.packet()) != null; ) queues[packet.track().index()].put(packet);

// VIDEO THREAD
decoder.packet(queue.take());                                // CLOSES THE PACKET; null AT THE END GIVES WHAT THE CODEC HOLDS
for (IFrame frame; (frame = decoder.frame()) != null; ) draw(frame.download());
```

- Кто взял `Packet`, тот его и закрывает. `decoder.packet(...)` и `muxer.packet(...)` делают это за вас.
- `demuxer.select(tracks)` выбирает, что возвращает `packet()`, до первого чтения: по умолчанию главное видео и главный
  звук.
- После `demuxer.seek(ms)` пакеты начинаются с предыдущего ключевого кадра: вызовите `decoder.flush()` и пропустите то,
  что пришло раньше времени.
- `Decoder` переживает свой `Demuxer`, и закрываете его вы. Никогда не смешивайте `packet()` с `frame()` или
  `samples()`.
- Используйте каждый объект из одного потока за раз. `close()` можно вызвать из любого другого, он прервёт идущее
  чтение.

## 5.2 ЗАПИСЬ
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

- Объявите каждую дорожку до записи, не больше одной для видео и одной для звука; все форматы _FFmpeg_ принимают один
  звук. Кодек, которого формат не несёт, бросает `IllegalArgumentException`, а если эта установка не кодирует ни один из
  названных, `UnsupportedFormatException`.
- Картинки другого размера или раскладки и звук другой частоты конвертируются за вас. Кадры со временем сохраняют его,
  поэтому частота может меняться; время только растёт.
- Если ваш код упал на полпути, вызовите `abort()`: `close()` завершил бы файл с тем, что есть. Закрытие без единой
  записи бросает `IllegalStateException`, и файла не остаётся.
- Писать можно и в `OutputStream`, muxer закроет его сам.

### Настройки
```java
Encoding small = Encoding.DEFAULT.bitrate(2_000_000).effort(Encoding.Effort.SLOW).hardware(true);
Muxer muxer = CodecsAPI.muxer(Muldex.MP4, small, Path.of("clip.mp4"));
```

`Encoding` никогда не меняется: каждый вызов возвращает новый. `quality(0..100)` и `bitrate(bps)` исключают друг друга,
побеждает последний; также задаются `audioBitrate`, `fps` (максимум при перекодировании), `effort` (медленнее даёт
больше качества при том же размере), `hardware` (сначала пробует GPU), `lossless`, `alpha`, `repeat` и `metadata`.
Энкодер, который не умеет `lossless` или `alpha`, отказывает.

### Смена формата
```java
try (Transmuxer transmuxer = CodecsAPI.transmuxer(Path.of("in.mkv"), Muldex.MP4, Path.of("out.mp4"))) {
    transmuxer.video(Codec.H264, Codec.HEVC);                // OPTIONAL: ANY OTHER CODEC IS ENCODED INTO THE FIRST AVAILABLE
    boolean written = transmuxer.run();                      // BLOCKS; false AFTER abort(), WHICH LEAVES NO FILE
}
```

- Дорожка, которую новый формат может нести, копируется без потери качества, а остальное кодируется заново. Заданные
  `quality`, `bitrate` или `lossless` всегда перекодируют видео, а `audioBitrate` звук. MKV копирует почти всё.
- Между изображениями и видео (например, из GIF в MP4) всё кодируется заново.
- `run()` работает один раз, в вашем потоке. `progress()` (от 0 до 1), `encoder()` и `abort()` безопасны из любого
  другого.

## 5.3 СВОИ КОДЕКИ И ФОРМАТЫ
```java
Muldex clip = new Muldex("CLIP", "MYCODEC", Codec.OPUS);     // A NAME AND THE CODECS IT CARRIES
CodecsAPI.register("MYCODEC", MediaType.VIDEO, MyDecoder.class, MyEncoder.class);
CodecsAPI.register(clip, MediaType.VIDEO, "CLP1".getBytes(StandardCharsets.US_ASCII), ClipDemuxer.class, ClipMuxer.class);
```

- Регистрируйте их когда угодно, даже до запуска WATERMeDIA, с null вместо половины, которой у вас нет. Повторное имя
  бросает `IllegalArgumentException`.
- Классы публичные, с публичным конструктором: `(MediaInfo.Track)` у `Decoder`, `(MediaInfo.Track, Encoding)` у
  `Encoder`, `(ByteBuffer)` у `Demuxer` и `(OutputStream, Encoding)` у `Muxer`.
- `Demuxer` переопределяет `info()`, `read()` и `move(ms)`; `Muxer` переопределяет `write(...)`, `finish()` и
  `discard()`. Остальное (декодирование, переход к точному кадру, дорожки, предупреждения) уже готово.
- `sniff` отвечает вашим `MediaType`, и плееры тоже открывают ваш формат, даже без _FFmpeg_. Они читают его в память
  целиком, до `codecs.maxRegisteredSourceSize` для видео и звука и до `codecs.maxImageSourceSize` для изображений.
- С пустой сигнатурой он открывается, только когда вы просите: `CodecsAPI.demuxer(clip, source)`.

## 5.4 ОШИБКИ И ПРЕДУПРЕЖДЕНИЯ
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

| Ошибка | Когда |
| --- | --- |
| `UnsupportedFormatException` | Всё верно, но эта установка не может это прочитать или записать, например видео без _FFmpeg_. |
| `CodecException` | Данные повреждены или превышают лимит памяти. |
| `IOException` | Сбой _FFmpeg_, сети или диска. |
| `IllegalArgumentException`, `IllegalStateException` | Вызов неверный; сообщение говорит, какой нужен. |

`warnings()` у `Demuxer`, `Muxer`, `Transmuxer` и `MediaPlayer` это живой список только для чтения, который можно
обходить из любого потока; каждый код встречается в нём не больше одного раза:

| Код | Что случилось |
| --- | --- |
| `WARN_MUXER_ODD_SIZE` | Кодеку нужны чётные размеры, поэтому видео растянуто на пиксель. |
| `WARN_MUXER_DEPTH` | Кодек не может нести биты или HDR этого видео, и они теряются. |
| `WARN_DEMUXER_DROPPED` | Одну дорожку прочитали слишком далеко вперёд, и часть другой отброшена. |
| `WARN_DEMUXER_REWOUND` | Источник не смог перемотаться и продолжает с начала. |
| `WARN_DECODER_DAMAGED` | Повреждённые части медиа пропущены. |
| `WARN_PLAYER_CLOCK` | Ваши часы дали сбой, и плеер продолжает с их последнего ответа. |
| `WARN_PLAYER_REVERSE` | Медиа не может идти назад, поэтому идёт вперёд со скоростью 1. |
