<!-- CODE-MAP V3 (Experimental) -->
<!-- FOR OWNER'S AI AGENTS: CODE-MAP is deprecated and not longer used in other projects, this file is intended for contributors and AI contributors -->
# PROJECT METADATA
Brand Project name is WATERMeDIA: Multimedia API, short name is WaterMedia and the id/slug is watermedia.
Multimedia API, uses own made decoders writen in JAVA and FFMPEG as Video Backend.
Project status and versioning (including version channel) is on @gradle.properties, as it states do not perform unexpected
breaking changes on the API. This project and CODE-MAP is writen in english to make easier to other devs and AI agents provide contributions.
This

# JAVACPP PRESSETS BACKLOG (FFMPEG)
The patches of `binaries/ffmpeg/` that go to FFmpeg, with their PRs (2026-12-26). These files are the only copy of the 9.0.3
backports: a later update is a new port from the branches of the PRs in `A:\dev\cpp\ffmpeg` (`tls-options-propagation` and
`hls-keepalive-redirect`).
- `ffmpeg-tls.patch` = PR [25472](https://code.ffmpeg.org/FFmpeg/FFmpeg/pulls/25472) as of b2f1c9d9b2, open. It leaves with
  the FFmpeg release that carries it.
- `ffmpeg-http-keepalive.patch` = PR [26456](https://code.ffmpeg.org/FFmpeg/FFmpeg/pulls/26456) as of 1ce1ac9cad, open, plus
  the 10 commits of FFmpeg master it builds on. It leaves with the FFmpeg release that carries it.
  - The two cookie commits of the PR only change what stays in one origin: `ffmpeg-headers.patch` still decides what crosses.
  - One gap FFmpeg master shares: a cancel during the `close_notify` of a dropped redirect connection is not seen, the
    request just finishes.
- `ffmpeg-tls-winstore.patch` = PR [25482](https://code.ffmpeg.org/FFmpeg/FFmpeg/pulls/25482), merged. It leaves with the next
  FFmpeg version (9.0.3 lacks it).
- `ffmpeg-mjpeg-hwaccel.patch`: its PR is to be opened (d677d160c2 of the branch `mjpeg-hwaccel-9.0.3`, applies clean on
  master, see NOTEPAD).
- `ffmpeg-headers.patch`: ours, never proposed. It has to stay between the other two, as the recipe applies them.

# FFMPEG BACKLOG

# EXPERIMENTAL
- BCn Encoding and Cache
  
# NOTES
I have to write the codecs for the next formats/containers:
- Their specs are in `docs/specs/` (retrieved 2026-12-08, each entry names its files). `CodecsAPI.sniff` answers IMAGE
  for every format below and none decodes through `CodecsAPI.decode` (a DDS gives its blocks). Grouped by estimated size:
- Encoders missing for formats that already have a decoder: JPEG (`jpeg-itu-t81.pdf`, `jpeg-jfif-1.02.pdf`), WebP
  (`webp-rfc9649.txt`, `vp8-rfc6386.txt`) and Netpbm (`netpbm-*.html`).
- Gaps inside the decoders stay in §6.2. For the JPEG ones: `jpeg-itu-t81.pdf` (lossless, arithmetic, hierarchical,
  12-bit) and `jpeg-adobe-5116-dct-filters.pdf` (CMYK).
- Not recognized by `sniff` today, for the owner to pick: TGA (`tga-2.0.txt`), ANI, MNG, JPEG XR, PCX.
- ⚠ `docs/specs/` holds third-party documents and some (ITU, Adobe, the JPEG XL draft) are not ours to redistribute. The
  owner committed them on 2026-12-20 (839896d2).
- Write the codecs for the next formats containers, specs are in `docs/specs/`
  - Prioritary:
    - ICO and CUR: a directory of DIB or PNG pictures. `ico-msdn-icons.html`.
    - TIFF: PackBits, LZW, Deflate, CCITT fax, JPEG in TIFF, BigTIFF. `tiff-6.0.pdf`, `tiff-photoshop-technotes.pdf`,`tiff-technote2-jpeg.html`, `tiff-bigtiff.html`.
    - Radiance HDR: RGBE with run-length rows. `radiance-hdr-filefmts.pdf`.
    - JPEG 2000 (JP2, J2K): wavelet and EBCOT. `jpeg2000-itu-t800.pdf` (06/2019, the 07/2024 edition needs an ITU login).
  - Considered in future updates (maybe even vibecoded by the lack of popularity):
    - PSD: the flattened composite, raw or PackBits. `psd-file-formats.html`. | This is popular but the layering is complex
    - BMP: DIB headers (core, info, V4, V5), RLE4, RLE8, bitfields. `bmp-*.md`.
    - DDS: `CodecsAPI.decode` hands out the BC1, BC3 and BC7 ones of DX10 arrays. Missing: BC2, BC4, BC5, BC6H and legacy headers. `dds-*.md`,`bc*.md`, `khronos-data-format-1.3.pdf`.
      - Doens't require decoding (for obvious reasons) but requires to be contemplated on the API as a "direct ram to gpu" format
    - KTX 1 and 2: container of GPU textures (BCn, ETC2, ASTC), KTX 2 adds BasisLZ, Zstandard and zlib supercompression. `ktx-1.0.html`, `ktx-2.0.html`, `khronos-data-format-1.3.pdf`.
    - AVIF: AV1 intra frames in ISOBMFF. `avif.html`, `av1-isobmff.html`, `av1-bitstream.pdf`.
  - Discarted: Shit containers
    - ICNS: Has no official spec.
    - FLIF: MANIAC entropy coding, abandoned by its authors for JPEG XL. `flif16.html`.
    - XCF: layers, tiles (RLE or zlib) and blend modes. `xcf.txt`.
    - QOI: `qoi-specification.pdf`.
    - OpenEXR: half and float pixels, RLE, ZIP, PIZ, PXR24, B44, DWA. `openexr-*.rst`.
    - HEIF and HEIC: HEVC intra frames in ISOBMFF. `hevc-itu-h265.pdf`. ⚠ ISO sells the container specs (ISO/IEC 23008-12:2025 and 14496-12:2026), not retrieved.
    - JPEG XL: ⚠ ISO sells the standard (ISO/IEC 18181-1:2024), only the 2019 committee draft and a 2025 overview are public. `jpegxl-*.pdf`.

# AI NOTES
Quick notes, pending tasks and reminders of the owner and the agents. The owner manages it.
- 3.1.0 (owner 2026-12-06):
  - Priority: finish `CodecsAPI`, so it leaves the experimental list of the note above.
  - Remove the `flashback` entry of `breaks` in `fabric.mod.json`. It brings JavaCPP 1.5.10, the last one that cannot run
    our bindings, so the two mods clash again (`wm_err:4021`) while that JavaCPP wins (§6.1 "Foreign JavaCPP").
- Relocation of `org.bytedeco`, half done: the FFmpeg bindings left it on 2026-12-26 (`natives/ffmpeg`, §11). The JavaCPP
  runtime stays there: relocating it takes a relocated JavaCPP jar for the core and for the glue, and new natives.
- FFmpeg `mjpegdec` patch needed (owner 2026-12-12): FFmpeg hands progressive and lossless JPEG frames to NVDEC and
  VA-API, which decode baseline only and fail them. Done as `binaries/ffmpeg/ffmpeg-mjpeg-hwaccel.patch`:
  the hwaccel formats are offered only to sequential frames, and the cached negotiation remembers that choice, so a
  stream mixing codings switches per frame. Checked on an RTX 5060 with a minimal MSVC build of 9.0.3: unpatched,
  progressive frames gave 0 of 5 and a mixed stream 3 of 5, patched all decode. The bundled natives carry it
  since Binaries 958998b (2026-12-23, FFmpeg Rebuild run 51308724498). Pending: the upstream PR.
  `FFDecoder.start` still routes around it (§6.4).
- FFmpeg stays on 9.0.3 (owner 2026-11-28: 9.1 lacks the fix of watermedia#280). The 9.1 port waits unpushed as
  `git am` patches of the presets fork in `A:\dev\cpp\ffmpeg-9.1-recipe`: they go into `binaries/ffmpeg` by hand.
- The 3.0.5 bump waits for the `CodecsAPI` rework (owner 2026-12-25). It stays staged in both repositories.
- Reply for watermedia#287, the owner posts it (fixed in 3.0.5, §6.1):

## SCRAPPED IDEAS
Ideas that were discarded, with the reason.
- Trimming the playback rate so a follower converges on its session: it reads as the video randomly running slow. A
  jump past `MediaPlayer.tolerance()` corrects it.
- Public `PlayerAPI.checkSite(URI)` for servers: noise (owner 2026-11-22), the site lists reach clients through the
  WaterConfig sync.
- A WaterFrames range or `breaks` entry in the core metadata: the owner archives the incompatible versions in the
  stores (2026-11-17).
- JSVG or Batik for SVG: the codec path stays free of `java.awt` (GLFW and AWT fight for the main thread on macOS).
- Just-in-time audio uploads: OpenAL stayed at one buffer and underran, and its replayed queue sounded slowed.
- An immortal pool of GL texture names: the owner wants real deletes (`GLEngine.orphanTexture`, `sweepOrphans`).
- Host callbacks in `GLEngine`: `Env` saves and restores the GL state around the engine's work.
- Lifecycle Definition and Status machinery (flags, snapshots, lazy holder, lifecycle lock): unreadable for the control
  it bought. `WaterMedia.start` walks a hardcoded module list.
- Flag fields on `Container` to route encoders: one `switch` with `FFEncoder` as the default.
- Path A sync (bridge, roles, lockstep): hosts would wire it badly. The library owns only the clock math, the host
  owns transport, permissions and persistence.
- A `NetRequest` Builder: one direct object (configure, `send()`, read).
- A global decode budget: decoded memory is bounded per read, hosts own decoder concurrency.
- Masking whole links in logs, or logging only their origin: it protected nothing and made debugging harder. Only the
  secrets inside a link are masked.
- A Discord embed for the release announcement: plain messages cut at 2000 characters (owner 2026-12-02).
- An FFmpeg install folder named by content hash: named by version (owner 2026-12-06), a rebuild repairs it in place.
- Copies of libva, libva-drm and libdrm for linux-arm64 (owner 2026-12-25): players on Linux ARM are rare and use
  desktop distributions, which bring the three.
- Dropping the bundled libdrm and updating the bundled libva (owner 2026-12-25, watermedia#287): the copies only load on
  a system that lacks its own (§6.1). There FFmpeg would not start without libdrm, and a newer libva would age again.

# MAP
Reference map of this repository for agents. Read it before every task and keep it current: a task that changes
behavior, API, layout or rules updates the matching section. Symbol names are exact, line numbers are omitted.
Each fact has one home, other sections point at it with `§n`.
Legend: ⚠ trap or hard rule, ↪ reuse pointer ("to do X use Y"), `(owner <date>)` a decision only the owner changes.

Where to look (task → section → entry point):

| Task | Section | Start at |
|---|---|---|
| Start the library or add a lifecycle module | §5 | `WaterMedia.start`, `X extends WaterMedia.Module` |
| Add or read a setting | §14, §5 | `WaterMediaConfig` nested classes (`@Spec.Field`) |
| Decode an image or animation | §6.1 | `CodecsAPI.decode`, or `CodecsAPI.demuxer` + `Demuxer.frame()` one by one |
| Classify unknown bytes or a MIME type | §6.1, §11 | `CodecsAPI.sniff`, `MediaType.of` / `ofExtension` |
| Write PNG/APNG/GIF/DDS or an FFmpeg container | §6.5 | `CodecsAPI.encode`, or `CodecsAPI.muxer` + `Muxer.video` / `audio` / `frame` / `samples` |
| Add an image format or a chunk type | §6.2, §6.3 | `XDemuxer` + `XDecoder` in `api/codecs/<format>`, `Registry` and `CodecsAPI.house`, `common/png` records |
| Add a format or codec from a mod | §6.1 | `CodecsAPI.register` |
| Copy or re-encode a media into a file | §6.5, §12.1 | `CodecsAPI.probe` + `CodecsAPI.transmuxer(...).run()`, the app's `MediaDownloader` |
| Open media and play it | §7.2, §7.1 | `PlayerAPI.mrl` → poll `MRL.status()` → `PlayerAPI.player` → `MediaPlayer` controls |
| Give a player a GPU or audio sink | §8 | `PlayerAPI.glEngine` / `vkEngine` / `alEngine`, the host implements `VKContext` |
| Synchronize players across hosts | §7.4 | `PlayerAPI.serverPlayer()`, `MediaPlayer.PlayerState.toBytes`, `MediaPlayer.sync` |
| Resolve a site URL or add a platform | §9 | `PlatformAPI.fetch` / `register`, implement `Platform`, `WebRequests.fetchJson` |
| Restrict which sites play | §7.1, §14 | `MediaPlayer.checkSite`, `player.whitelist` / `player.blacklist` |
| HTTP request, download, redirects | §10 | `NetRequest`, `HttpHeaders.defaults` |
| Upload a file to the WaterMedia file server | §10 | `NetworkAPI.upload` → `UploadStatus.uri()` |
| Parse M3U, HLS or IPTV playlists | §11 | `M3UTool.parse` / `fetch` / `master` |
| Pixel buffers: blend, scale, orient, premultiply | §11 | `DataTool.blendOver` / `scaleArea` / `orient` / `premultiply` |
| FFmpeg ↔ engine formats and native errors | §11 | `FFTool.pixels` / `avPixelFormat` / `sampleType` / `failure` |
| Threads, digests, bounded reads, shader includes | §11 | `ThreadTool.workerFactory`, `IOTool.sha256` / `readLimited` / `shader` |
| Raise an error or log a failure | §2, §15 | `DataTool.errCode(WaterMedia.ERR_X) + "Failed to ..."` |
| Change the desktop app | §12 | `BaseScreen` subclasses, `Element` widgets, draw through `Canvas` only |
| Build, natives, CI, release | §4 | `build.gradle`, `gradle/common.gradle`, `binaries/tools` |
| Write or find a test | §16 | mirrored package + `test/support` helpers |
| Check what is disabled or missing | §19 | gaps list, `TODO.md`, `PENDING.md` |

## 0. Project declarations

- **Changelog: YES.** `CHANGELOG.md` at the root (library) and `binaries/CHANGELOG.md` (companion mod). The
  `changelogText` expression in `gradle/common.gradle` (`takeWhile { !it.isEmpty() }`) cuts the file at the first empty
  line, so versions are separated by one blank line and entries never are.
- **Writing voice** of both changelogs, `README.md`, `docs/` and the wiki: simple, warm and direct.
  - No filler, no fact repeated across entries or sections, no "replacing the old X" tails (a relicense names only the
    new license, ⚙️ API migration notes may name what a new class replaces).
  - Each changelog stands alone, so the root and Binaries changelogs may share facts.
  - Native fixes stay out of the Binaries changelog: only the core says "Now requires _WATERMeDIA: Binaries_ X or
    newer" (owner 2026-12-02).
  - ⚙️ API entries never name internal packages (`org.watermedia.tools`, `org.watermedia.bootstrap`).
  - Inline `code` for identifiers, files, config keys and paths. _Italics_ for mods, launchers, external programs,
    libraries and license names (_WATERMeDIA: Binaries_, _FFmpeg_, _libplacebo_, _yt-dlp_, _Sodium_, _TLauncher_).
    OSes, graphics and audio APIs, loaders, platforms and formats stay plain.
  - The product is WATERMeDIA in prose and `WaterMedia` only in code.
  - ⚠ Never name a specific spatial sound or reverb mod in the docs, the wiki, a changelog, Javadoc or a comment
    (owner 2026-11-05, no publicity for one mod): `SpatialAudio.Environment` is the generic door for all of them and
    gets no adapter for a single mod.
- **Special rules of this project**
  - Two Gradle builds in one tree: the root build `watermedia` and the included build `binaries/` (a git submodule
    that includes the root back). Binaries sources (`binaries/src/main/java`) compile inside the core build but ship
    only in the Binaries shadow jar, the core jar excludes `org/watermedia/binaries/**`. `gradle build` builds and
    tests both and needs the host natives.
  - Public API = the packages in `public_packages` of `gradle.properties` (exact, no subpackages): `org.watermedia`,
    `api.codecs`, `api.network`, `api.platform`, `api.player`, `api.util`. `org.watermedia.tools` and
    `org.watermedia.bootstrap` are internal (Binaries uses them) and stay out of public API documentation reviews.
    ⚠ No `module-info.java`: nothing enforces the boundary at runtime.
  - `gradle javadocInventory` is the Javadoc check of the project and must report zero candidates (§2).
  - Ledgers: `PENDING.md` (gitignored, Spanish, ids `D*`, one line deleted per resolved item) and `TODO.md` (future
    3.x features).
  - Issue replies are short and natural, in the reporter's language.
  - The staged bump covers both builds: the `version`/`versiontype` lines of `gradle.properties` and
    `binaries/gradle.properties` plus `CHANGELOG.md` and `binaries/CHANGELOG.md` stay staged until the bump commit.
  - No native is committed (owner 2026-12-27). FFmpeg is compiled only when it or its recipe changes: `FFmpeg Rebuild`
    publishes the archives as the prerelease that `ffmpeg_natives` of `binaries/gradle.properties` names, and git keeps
    `binaries/tools/ffmpeg-manifest.properties`, written only by `RepackFFmpeg.java`. The Binaries CI compiles the ISPC
    ones before each build (§4). From 3.0.5 on, Binaries gets a release only to update FFmpeg.
  - The sources of FFmpeg are never committed nor added as a submodule (owner 2026-12-26): the recipe downloads its
    release, pinned by `ffmpeg_sha256`.
  - `LICENSE.md` and `binaries/LICENSE.md` are copies of upstream `SrRapero720/licenses`, never edited here. The
    Binaries copy carries no quick guide header, on purpose (owner 2026-12-07).
  - Documentation is `docs/DOCS-EN-US.md` (the source and the reference of every translation) plus `DOCS-ES-MX.md`,
    `DOCS-ES-AR.md` (keeps its idioms, never a reference), `DOCS-PT-BR.md`, `DOCS-RU-RU.md` and `DOCS-ZH-CN.md`,
    mirrored block for block: every doc change touches all six. ⚠ The GitHub wiki is built from these files by
    CI and never gets edited on its own (§18).
  - Docs and wiki headings are tight: the content sits right below the heading line and the blank line before a
    heading stays (owner 2026-11-07).
  - Docs prose wraps at 120 columns (CJK characters count as two): paragraphs, list items (continuation indented to
    the item text) and quotes (continuation keeps `> `). Headings, table rows and code blocks stay one line each,
    links and code spans never split. Chinese breaks at a space, or after full-width punctuation (，。；：、) only when
    a line has no space. `check-translations.ps1` warns about longer lines and
    `scripts/ai/wrap-docs.ps1 -Out <scratch>` reflows the paragraphs holding one into the scratch folder
    (copy the results with Write). ⚠ The owner's hand-wrapped paragraph under `0.2 CONFIGURATION` of `DOCS-EN-US.md`
    (121 and 124 columns) stays as written (owner 2026-11-05): its warning is expected and its reflow is never copied.

## 1. Project direction

- Keep the WaterMedia core independent of Minecraft/Mojang APIs. Host adapters and mixins belong to the consumers.
- Prioritize Vulkan development, with OpenGL as secondary. Graphics backend decisions belong to the rendering layer
  (`bootstrap/app/render/RenderSystem.java`).
- The Codecs API (`api/codecs`) implements image and animation formats house-made (PNG/APNG, GIF, WebP, JPEG, Netpbm,
  SVG), including the short audio an animation format may carry, never through external codec dependencies. Audio
  and video containers and codecs (MP4, MOV, MKV, WebM, Ogg) go through FFmpeg.
  ⚠ FFmpeg never decodes an image, not even as a fallback for a format without a reader (owner 2026-12-08).
- Keep the players (`api/player`) apart from the codecs: players own timing, sync, engines and controls. Codecs own
  containers, decoding and encoding, and never import `api/player`.
- Keep the PNG and GIF chunk/block serialization APIs (`api/codecs/common/png`, `api/codecs/common/gif`) whole, even
  the parts without callers: the PNG and GIF encoders and future writers use them.
- The standalone app (`bootstrap/app`) is a debugging utility, not API. Keep its UI vocabulary (`Element`, `Group`,
  `Parent`) and draw only through `Canvas`.
- APS (`docs/animated-picture-stream-spec.md`) is a draft. Never implement it until its spec is ready, and it is not
  (owner 2026-12-08).
- The version comes only from the jar manifest: `IOTool.jarVersion` reads `Implementation-Version` from the jar that
  loaded the class (found through the class's own resource URL, since a classpath-wide `META-INF/MANIFEST.MF` lookup
  answers with the first jar) and reports `unknown` from class folders. ⚠ Never add a version resource or a Gradle
  expansion for it. The `unknown` of IDE runs waits in `TODO.md`, never fixed unasked. The `version.cfg` inside the
  FFmpeg archives is unrelated and never extracted.
- License files (`META-INF/licenses/<dep>-LICENSE.txt`) exist only for bytes the jars ship or download: code shaded
  into a jar (JavaCPP, XZ), bundled assets (the JetBrains Mono font), natives inside the FFmpeg archives (FFmpeg,
  the JavaCPP JNI glue, libva/libdrm, the static Rockchip MPP and dav1d, libatomic, winpthreads) or the ISPC ones (the
  ISPC Texture Compressor with its DirectXTex ports and the ISPC standard library)
  and tools downloaded and run at runtime (yt-dlp, rustypipe-botguard). Host-provided libraries (gson, log4j, LWJGL,
  joml) and own code (WaterMedia, Binaries, `modloaders`, WaterConfig) get none.
  ↪ New dependency: classify it by Gradle configuration (shaded or nested against provided) and authorship first,
  copy the license text byte for byte from the artifact, and after a preset change read the `[packaged]` entries of
  each platform's `dependencies.txt` (written by `RebuildFFmpeg.ps1`) and its static libraries.

## 2. Code pattern (WaterMedia specific)

Only what this codebase adds to the generic code pattern.
- Java release 17. Sealed hierarchies: `MediaPlayer`, `GFXEngine`, `SWEngine`, `SFXEngine`, `CodecException`,
  `YtDlpPlatform`, `ExecutableBinary`, `SvgPaint`, `M3UTool.Playlist`.
- Section comments are one uppercase line each, in this order: header (`IT`, constants, static state, fields,
  constructors), `PUBLIC API` (only in the `public_packages`), `INTERNAL API`, `HELPERS`, `UTILITY`, `NESTED TYPES`,
  with topics such as `DEMUX THREAD` or `HELPERS: X` inside.
- Modules are the classes themselves: `WaterMediaConfig`, `WaterMediaBinaries`, `NetworkAPI`, `CodecsAPI` and
  `PlayerAPI` extend `WaterMedia.Module`, guard a public constructor with `private static final AtomicBoolean LOADED`
  (`compareAndSet(false, true)` or a coded ISE "Failed to load X, it is already loaded") and override
  `protected start(...)` (§5). Utility classes are `final` with `private X() {}` (`DataTool`, `PlatformAPI`,
  `RenderSystem`).
- Shared counters are guarded by the owning state monitor: read them under the lock and log outside it.
- Logging: `api` and `tools` static-import `LOGGER` from `WaterMedia`, `bootstrap/app` uses `WaterMedia.LOGGER`
  qualified, Binaries uses `WaterMediaBinaries.LOGGER` (`WaterMedia.logger(WaterMediaBinaries.ID)`).
  `WaterMedia.logger(id)` wraps Log4j and redacts every message, parameter and throwable through `DataTool.redact`.
  Static decoders pass a `boolean[] warned` latch where an instance would keep an `xWarned` field.
- Exceptions: `CodecException` at codec parse boundaries (`UnsupportedFormatException` for valid but unsupported
  input), `PlatformException(NAME, msg[, cause])` from platform handlers, `IOException` with the operation and
  native reason through `FFTool.failure(op, code)`. Records validate in static `read()`/`validate()`/`convert()`
  (PNG/GIF chunks, `PlayerState.read`, `DdsHeader.read`).
- Error messages (owner 2026-11-16): every exception or error built, `LOGGER.error` and `ThreadTool.safeCall`
  message of `src/main/java` reads `DataTool.errCode(WaterMedia.ERR_X) + "Failed to <verb> <object>"`, then
  optionally ` due to <cause>`, `: <values>` and `, <hint>` (`ERR_SERVER_STOP_BUSY` prints `(wm_err:0720) Failed to
  stop the file server due to active file uploads, try again!`). Never a numeric literal.
  - One constant per site, never shared: a new site declares a new `ERR_*` in the block of its class (§15).
  - Names are `ERR_` + the class prefix + the cause in a few words (`ERR_SERVER_NO_TOKEN`). The prefix is fixed per
    class: read it from the class block in `WaterMedia.java` (`ERR_CORE_` `WaterMedia`, `ERR_REQUEST_` `NetRequest`,
    `ERR_PLAYER_` `MediaPlayer`, `ERR_<PLATFORM>_` per web handler, `ERR_PNG_<CHUNK>_` per chunk class,
    `ERR_APP_<AREA>_` for the app, `ERR_BIN_` for Binaries). A `_LOG` suffix marks some `LOGGER.error` constants, such
    as the log beside a throw of the same event (`ERR_CORE_LOAD_MODULE_LOG` next to `ERR_CORE_LOAD_MODULE`).
  - `PlatformException(NAME, msg)` keeps its platform prefix, so the code follows it. `PlatformException.unsupported`
    is one site inside the factory. `safeCall` only forwards its caller's coded message. `LOGGER.warn/info/debug`
    carry no code.
- Javadoc: `gradle javadocInventory` parses `src`, `binaries/src`, `binaries/tools` and `modloaders/src` with javac
  and lists Javadoc on private or package-private declarations (enum constructors count as private, interface
  members as public), Javadoc without a description, and public methods without Javadoc in the main sources of the
  `public_packages` (overrides and the methods of local, anonymous or non-exported types are left out).
- Tests: methods carry no `test` prefix and `@Nested` groups no `Tests` suffix. A class with a single topic stays
  flat. Sections are `INTERNAL API` (hooks and probe `main`s), `UTILITY` and `NESTED TYPES`. Shared helpers live in
  `src/test/java/org/watermedia/test/support` (§16).

## 3. Repository layout

| Path | Content |
|---|---|
| `src/main/java/org/watermedia/` | `WaterMedia` (entry), `WaterMediaConfig` (TOML spec), `api/` (public API), `bootstrap/` (loader entry points, launcher, app), `tools/` (internal utilities), `natives/` (JavaCPP bindings written in the tree, §11) |
| `src/main/resources/` | `META-INF/mods.toml`, `META-INF/neoforge.mods.toml`, `fabric.mod.json`, `pack.mcmeta`, `icon.png` (window icon), `pack.png` (on-screen logo), `assets/watermedia/{shaders,font,textures,sounds,catalog}`, `META-INF/licenses/` (§17) |
| `src/test/` | Tests mirroring the main packages, child-JVM probes, `test/support` helpers, `resources` fixtures, `tools/` reference generators (§16) |
| `binaries/` | Submodule `SrRapero720/watermedia-binaries`, included build of "WaterMedia: Binaries": `src/main/java/org/watermedia/binaries` (module, provisioning, empty loader bootstraps), `ffmpeg/` (the FFmpeg recipe and its patches), `tools/` (rebuild and verification), its own submodule `ISPCTextureCompressor/` (§4 "ISPC natives"), `gradle/verification-metadata.xml`, own `settings.gradle`, `gradle.properties`, `jitpack.yml`, `CHANGELOG.md`, `README.md`, `LICENSE.md`, `.github/workflows`, `docs/assets` |
| `modloaders/` | Compile-only stubs of the Forge/NeoForge/Fabric loader classes the bootstraps touch (annotations, enums, methods that throw "Stub!"), never shipped |
| `gradle/common.gradle` | Shared Java/JUnit setup, loader range math, `processResources` expansion, jar manifest, `publishMods` validation, store description sync |
| `docs/` | `DOCS-EN-US.md` (API guide) and its five translations, `animated-picture-stream-spec.md` (APS draft spec), `specs/` (third-party format specs, see NOTEPAD), `assets/` (README icons) (§18) |
| `scripts/` | `BuildWiki.ps1` writes the wiki from `docs/` (§18). `ai/` holds the agent scripts (PowerShell 7): `check-translations.ps1`, `wrap-docs.ps1` (§0, §18) |
| `config/`, `run/` | `config/` holds gitignored runtime files of the app. `run/` is the working directory of the IntelliJ run configuration `WaterMedia App` (main `AppBootstrap`, `--enable-native-access=ALL-UNNAMED`, GraalVM 25, shortened classpath), its `config/` and `logs/` are gitignored |
| Root files | `CODE-MAP.md`, `CHANGELOG.md`, `TODO.md`, `PENDING.md` (gitignored), `WATER.md` (`water://` spec), `README.md`, `LICENSE.md` (DPS NC v1.0.1), `jitpack.yml` (JDK 25, custom `install`) |

Package map (`src/main/java/org/watermedia`):
- `api/codecs`: `CodecsAPI`, `Demuxer`, `Decoder`, `Encoder`, `Muxer`, `Transmuxer` (package-private `FrameTransmuxer`
  and `NativeTransmuxer`), `Resampler`, `Codec`, `Muldex`, `Encoding`, `IFrame`, `Frame`, `VirtualFrame`, `Samples`,
  `Packet`, `ImageData`, `MediaInfo`, `MediaMetadata`, `CodecException`, `UnsupportedFormatException`. ⚠ Every package
  below is internal, public classes included.
  - `common/`: `Registry`, `CanvasDecoder`, `Canvas`, `Limits`, `Lookahead`, `PartFile`, `Tiff`, `Xmp`, `png/*` (25 chunk
    records, `PngChunk`, `IChunk`, `ColorType`, `Zlib`), `gif/*` (4 block records, `IChunk`).
  - One package per format: `png/` and `gif/` (`X{Demuxer, Decoder, Encoder, Muxer}`), `jpeg/` and `netpbm/`
    (`X{Demuxer, Decoder}`), `svg/*` (`SvgDemuxer`, `SvgDecoder`, `SvgParser`, `SvgDocument`, `SvgNode`, `SvgPaint`,
    `SvgColor`, `SvgRasterizer`, `RenderState`, `Path`, `PathParser`, `Affine`), `webp/*` (`WebpDemuxer`,
    `WebpDecoder`, `AlphaDecoder`), `webp/lossless/*` (`VP8LosslessDecoder`, `HuffmanDecoder`, `HuffmanTable`,
    `BitReader`, `ColorCache`, `ColorTransform`, `LZ77`, `Predictor`), `webp/lossy/*` (`VP8LossyDecoder`,
    `VP8BoolDecoder`, `VP8Tables`), `dds/` (`DdsReader`, `DdsHeader`, `DdsMuxer`, `BcEncoder`, `Ispc`).
  - `ffmpeg/`: `FFSource`, `FFAbort`, `FFProbe`, `FFDemuxer`, `FFTrack`, `FFPacket`, `FFDecoder`, `FFFrame`, `VkFrame`,
    `VkPool`, `Placebo`, `FFResampler`, `FFCodecs`, `FFEncoder`, `FFMuxer`, `FFTransmuxer`.
- `api/player`: `PlayerAPI`, `MediaPlayer`, `FFMediaPlayer`, `TxMediaPlayer`, `ServerMediaPlayer`, `MRL`, `Thumbnails`,
  `Pipeline`, `PacketQueue`, `FrameQueue`, `FramePool`, `MasterClock`, `DefaultClock`, `SimpleClock`, `PlaybackClock`,
  `NetworkCache`, `TextureCache`, `GFXEngine`, `GLEngine`, `VKEngine`, `VKContext`, `HeadlessGFXEngine`, `SWEngine`,
  `AWTEngine`, `JFXEngine`, `SFXEngine`, `ALEngine`, `JSEngine`, `WhitelistException`, `BlacklistException`.
- `api/platform`: `PlatformAPI`, `Platform`, `PlatformResult`, `PlatformException`, `MatureContentException`,
  `internal/WaterPlatform`, `web/*` (21 handlers + `WebRequests`).
- `api/network`: `NetworkAPI`, `NetworkServer`. `api/util`: `NetRequest`, `HttpHeaders`, `MediaType`, `MediaQuality`,
  `PixelFormat`, `SampleType`, `Colorimetry`, `Metadata`, `Track`, `Warning`, `FloatSupplier`, `MathUtil`, `MathEases`.
- `bootstrap`: `AppBootstrap`, `DefensiveCheck`, `ForgeBootstrap`, `NeoBootstrap`, `FabricBootstrap`.
  - `app`: `WaterMediaApp`, `AppContext`, `AppConfig`, `AppEnvironment`, `Assets`, `WinFrame`, `ScreenManager`,
    `MediaSession`, `MediaCatalog`, `MediaDownloader`, `LogUploader`, `SystemInfo`, `CacheCleaner`, `ClickSound`.
  - `app/render`: `RenderSystem`, `RenderEngine`, `RenderBackend`, `opengl/OpenGLRenderBackend`,
    `vulkan/VulkanRenderBackend`. `app/element` (34 widgets and containers), `app/ui` (`AppTheme`, `Gravity`,
    `Spacing`, `PixelIcon`, `TextRenderer`), `app/screen` (17 screens and shell parts) (§12).
- `tools`: `DataTool`, `FFTool`, `IOTool`, `JSONTool`, `M3UTool`, `ThreadTool`, `Warnings`.
- `natives` (§11): `ispc/ISPC`, `ffmpeg/{avcodec, avfilter, avformat, avutil, swresample, swscale, global, presets}`.
- `binaries/src/main/java/org/watermedia/binaries`: `WaterMediaBinaries`, `NativeArchive`, `FFmpegBinaries`,
  `ISPCBinaries`, `ExecutableBinary`, `YtDlpBinary`, `BotGuardBinary`, `bootstrap/{Forge,Neo,Fabric}Bootstrap` (§5).

## 4. Build system, CI and release

### Gradle (root `build.gradle` + `gradle/common.gradle`, Gradle 9.6.1, Java release 17)
- `settings.gradle`: `include 'modloaders'`, `includeBuild('binaries')`, plugin versions read from `gradle.properties`.
- Configurations:
  - `include`: merged into the jar (`org.bytedeco:javacpp`, the runtime of the bindings in `natives`).
  - `jarJar`: nested under `META-INF/jarjar` (`com.github.SrRapero720:waterconfig:<waterconfig_version>`, loader range
    `waterconfig_range`). ⚠ Never resolve a version range in Gradle: a nested dependency gets an exact version plus
    `<artifact>_range` for the loaders (newer upstream metadata would break
    `binaries/gradle/verification-metadata.xml`).
  - `compileOnlyApi`: xz, `:modloaders`, gson, joml, log4j, LWJGL 3.3.6 modules, JavaFX 21 for the host classifier.
    Never packaged.
  - `launcher`: what the standalone launcher downloads (gson, joml, log4j, LWJGL + natives for every `lwjgl_platforms`
    entry, Vulkan natives only on macOS).
  - `foreignJavacpp`: JavaCPP 1.5.10 (`javacpp_foreign_version`), only for the probe that puts it before ours (§16).
  - `runtimeClasspath` and `testImplementation` extend `compileOnlyApi` + `include`. Tests also get the host LWJGL
    natives.
- Source sets: `main.java.srcDirs += binaries/src/main/java`. The `main`/`test` runtime classpath gets
  `binaries/build/resources/main` (built by the Binaries `:processResources`). `tools.java.srcDirs = src/test/tools`.
- Tasks:
  - `nestedJars`: rewraps the jarJar libs with an FML `GAMELIBRARY` manifest, `Automatic-Module-Name`, a generated
    `fabric.mod.json` and 1980 stamps, and writes `metadata.json`.
  - `bootstrapProperties`: launcher catalog (versions, nested file list, SHA-256 of every `launcher` jar) →
    `build/bootstrap/bootstrap.properties`.
  - `jar`: Main-Class `AppBootstrap`, merges `include`, excludes `META-INF/versions/`, `META-INF/maven/**/*.xml` and
    `org/watermedia/binaries/**`. `sourcesJar` has the same exclusion.
  - `javadocInventory` (§2, without `natives/ffmpeg`, whose Javadoc the parser takes from the FFmpeg headers) and
    `removeSemicolonSpace` (enhanced-for colons of `src`, `binaries/src` and `binaries/tools`, never the ternaries of
    counted `for` lines).
  - `test`: JUnit Platform, `maxHeapSize=test_max_heap`, `-XX:MaxDirectMemorySize=test_max_direct_memory`,
    `--enable-native-access=ALL-UNNAMED`, `--sun-misc-unsafe-memory-access=allow` on Java ≥ 23, properties
    `watermedia.test.requireNatives`, `org.lwjgl.system.stackSize`, `watermedia.test.classpath`.
  - `build` depends on `binaries:build`, `check` on `compileToolsJava`.
- `processResources` expands every gradle property, the computed loader ranges and `resourceValues` (`jars` list) into
  `mods.toml`, `neoforge.mods.toml`, `pack.mcmeta` and `fabric.mod.json`.
- Loader ranges (`common.gradle`): each `<name>versions` property lists ascending minimum versions. `ceiling(v, line)`
  increments the component that names the line and `range(...)` yields `[low,high)` intervals (merged when adjacent,
  `release=true` makes `X.Y.Z` an exact match and resumes at `X.Y.Z+1`). Outputs `<name>range` (Maven),
  `<name>depends` and `<name>breaks` (Fabric JSON predicates). Today: `forgerange=[40.3.10,41),...,[64,67)`,
  `neorange=[21.1.0,21.2),...,[26.3.0.0,26.3.1)`, `neofmlrange=[4,5),[10,13)`, `javarange=[17,26)`,
  `minecraftrange=[1.18.2],[1.19.2],...` (exact), `binariesrange=[3.0.5],[3.0.6,3.1)`, Binaries
  `watermediarange=[3.0.5],[3.0.6,3.1)`.
  - Forge 64, 65 and 66 are MC 26.1.2, 26.2 and 26.3. NeoForge 26.x mirrors the MC version and its FML major is 10
    (21.11, 26.1), 11 (26.2) or 12 (26.3): ⚠ a new NeoForge line may need a `neofmlversions` entry (read the loader
    dependency of the neoforge pom). NeoForge support starts at 1.21.1, NeoForge 1.20.1 loads as Forge.
  - ⚠ Companion minimums: the Binaries `watermediaversions` and the core's `binariesversions` are both 3.0.5, since the glue
    of the natives carries the package of the bindings (§11): neither half runs FFmpeg with an older other half. Raise both
    whenever a release changes a member the other half links (§5 "Binaries module"), and `binariesversions` alone when a
    core fix needs newer natives.
  - `openranges=true` (Binaries only) turns every game, loader and Java interval into one `[low, null)` span from its
    oldest minimum (Maven `[40.3.10,)`, Fabric `>=1.18.2`). Its loader lists keep only that minimum,
    `minecraftversions` and `javaversions` stay full because the stores publish them, and `watermediarange` stays
    closed. ⚠ The core keeps exact Minecraft matches and closed loader lines.
- `publishMods`: CurseForge (`curseforgeid`, `CURSEFORGE_TOKEN`, Minecraft + Java versions, client and server required,
  `requires('watermedia-binaries')`), Modrinth (`modrinthid`, `MODRINTH_TOKEN`) and GitHub (`publishGithub`: release of
  tag `version` in the `github` repository, `GITHUB_TOKEN`, `GITHUB_SHA` as commitish, the jar plus the sources jar,
  pre-release unless `RELEASE`). Type `ALPHA`/`BETA`/`STABLE` from `versiontype`. Validation: `RELEASE` needs `x.y.z`,
  pre-releases `x.y.z.w`. `publish_retries` is the plugin's `maxRetries`.
- Store descriptions (`common.gradle`, group `publishing`): `syncModrinthDescription` and `syncCurseforgeDescription`
  send `README.md` (Binaries: `binaries/README.md`) and fail on any answer from 300 up or a missing secret.
  ⚠ CurseForge has no public description API: the task uses the authors site editor's own call (unofficial, may
  change) with the cookies `CobaltSession` (`CURSEFORGE_SESSION`) and `AuthorsUser` (`CURSEFORGE_AUTHORS_USER`) of
  one browser session (401 without the first, 403 without the second, 500 when the second is malformed). The upload
  token gets 401 there, and the session cookie expires and opens the whole account.
- `announceDiscord` (root `build.gradle`, group `publishing`): see CI.
- `maven-publish` publication `watermedia`: only `jar` + `sourcesJar`, no POM dependencies and no Gradle module
  metadata (⚠ `components.java` would leak the `:modloaders` stubs and host libs to mods). JitPack serves it.
- `gradle.properties` holds every constant: identity (`version`, `versiontype`, `public_packages`, store ids), loader
  version lists, publishing (`publish_retries`, `discord_roles`, `binaries_github`), toolchain pins
  (`gradle_version`, `java_test_version`, `java_compat_version`, `java_release`), library versions, test runtime
  (`test_max_heap`, `test_max_direct_memory`, `test_lwjgl_stack`, `require_natives`) and `lwjgl_platforms`.

### Binaries build (`binaries/build.gradle`, own `settings.gradle` with `includeBuild('..')`)
- Plugins `java`, `maven-publish`, `com.gradleup.shadow`, mod-publish. `main.java.srcDirs = []` (the core compiles the
  sources), `tools.java.srcDirs = ['tools']`. Test classpath = `library` (`org.watermedia:watermedia`, substituted by
  the included build, `Usage.JAVA_API`) + `../build/classes/java/main`.
- ⚠ `check` compiles the `tools` source set, and the core's `build` runs the Binaries `build`: a library a tool
  imports needs its own `toolsCompileOnly` line (JavaCPP, XZ for Java, the core's classes for the FFmpeg and ISPC
  bindings), `implementation` only reaches `main`.
- `shadowJar` (the only distributed jar): the core's `org/watermedia/binaries/**` classes + `org.tukaani:xz` relocated
  to `org.watermedia.libs.xz`. `jar` is disabled. `processResources` adds `tools/ffmpeg-manifest.properties` under
  `META-INF`, the FFmpeg archives of `build/ffmpeg` and the ISPC archives and manifests it finds in `build/ispc`
  (`-Prequire_ispc=true` fails without the five platforms). Publication `binaries`: the `shadowJar` alone, artifactId `slug` (`watermedia-binaries`).
- `downloadFFmpeg` (before `processResources`, so the core's tests and app run it too) brings to `binaries/build/ffmpeg` the
  archives missing there or with another SHA-256 than the manifest, 105 MB the first time. ⚠ It declares no output: Gradle
  deletes what it finds in a declared one before the first run, local archives included.
- `binaries/gradle.properties`: id `watermedia_binaries`, `watermediaversions`, `openranges`, FFmpeg provenance
  (`ffmpeg_version` `9.0.3-1.5.14`, `ffmpeg_variant=lgpl`, SHA pins of FFmpeg, libxml2, OpenSSL, Vulkan headers, dav1d,
  JavaCPP, CMake, Meson, MSYS2 for the Windows ARM64 runner, the Microsoft JDK per platform and `xz_sha256` of the XZ for
  Java jar the packers use), the ISPC compiler (`ispc_version` and its SHA-256 per platform) and `require_ispc`.
- ⚠ The Binaries build reads the versions of its own artifacts from `binaries/gradle.properties`, never from
  `../gradle.properties`: CI's core can lag behind a Binaries pin.
- ⚠ A new core dependency (each `launcher` platform included) enters `binaries/gradle/verification-metadata.xml` by
  running from `binaries/`: `gradle --gradle-user-home <empty dir> --write-verification-metadata sha256 build`. A warm
  cache resolves a POM where clean CI fetches the `.module`.
- ⚠ Never run `clean` in `binaries/` while a Gradle daemon uses the JDK under `binaries/build/toolchains`.

### Native rebuild pipeline (`binaries/tools`, workflow `binaries/.github/workflows/ffmpeg-rebuild.yml`)
The recipe is `binaries/ffmpeg/cppbuild.sh` with its patches, derived from the JavaCPP Presets of bytedeco and cut down to
the six platforms (owner 2026-12-26: only the part WaterMedia uses, never the whole suite). It builds FFmpeg 9.0.3 under
the LGPL without a GPL variant, a fork or Maven. `NATIVE_REBUILD.md` lists what it builds and each patch. The workflow
runs only by `workflow_dispatch` (input `platform`: all or one of the six) and repacks only a run of all.
1. `SetupJava.ps1 -Platform <p>` (pinned Microsoft JDK of `java_test_version`), `SetupNativeTools.ps1` (CMake, Meson on
   Linux). The Windows ARM64 job installs MSYS2 first, its image has none.
2. `RebuildFFmpeg.ps1 -Platform <p> [-PrepareOnly|-VerifyOnly]`, inside the core because the glue comes from its bindings:
   - Downloads the pinned archives into `build/nr`, then `cppbuild.sh <p> prepare` unpacks and patches the sources in
     `build/nr/<p>`.
   - The JavaCPP parser writes the bindings again from the patched headers (`build/nr/glue-<p>/parsed`): any difference with
     `natives/ffmpeg` (its `presets` aside) stops the script before the compilation. ↪ That folder is also how the bindings
     move to another FFmpeg (`-PrepareOnly`, seconds of parser, no compiler).
   - `cppbuild.sh <p> build`, then JavaCPP compiles the six JNI libraries and copies next to them what they load.
   - The round trip of the TLS, headers, keep-alive and JPEG patches, the import-closure check, a smoke DASH fixture,
     `VerifyFFmpeg.java` (versions, Vulkan bindings, `libplacebo`, `libkvazaar`, `libdav1d`, the codecs
     `FFDecoder`/`FFEncoder` pick by name, the trimmed components absent, no OpenSSL inside libavutil, licenses) and
     `VerifyTLS.java` (HTTPS/HLS/DASH trust and header isolation) in clean JVMs → `build/rebuilt/<p>/` (`natives/`,
     `build.properties` with the SHA-256 of each native, of the recipe and of the bindings, `dependencies.txt`).
   ⚠ Windows builds from a copy of the checkout in `\w` on CI (Python resolves a `subst` drive back and Meson mixes both
   roots) and the script refuses a `build/nr/<p>` past 83 characters (MAX_PATH of MinGW `ar`).
3. Job `repack`: `java -cp build/xz.jar tools/RepackFFmpeg.java . build/rebuilt` (XZ for Java pinned by `xz_sha256`)
   verifies the six candidates, refuses other Java bindings on any of them, libavdevice or ALSA, and writes
   `ffmpeg-<platform>.zip.xz` (a ZIP of stored natives in one XZ stream: BCJ filter of the CPU, LZMA2 preset 9, 32 MiB
   dictionary) into `build/ffmpeg` and `ffmpeg-manifest.properties` (`compression=XZ`, SHA-256 per native and archive).
4. The same job publishes them as the prerelease `ffmpeg_natives` (tag `ffmpeg-<version>-r<n>`, which `building-release.yml`
   ignores). Job `prerelease` fails first when the tag exists. ↪ To use a new one: raise `ffmpeg_natives`, push, run the
   workflow, commit its manifest. ⚠ Never delete a prerelease, the commits that name it need it.
- Trims against the upstream recipe: AV1 decodes with dav1d 1.5.5 (no libaom), and speex, OpenCORE AMR, VisualOn AMR-WB,
  libwebp, FreeType, HarfBuzz and zimg are out, as the PNG, APNG, GIF, JPEG, WebP and Netpbm components WaterMedia
  replaces and the libvpx, OpenH264 and Opus decoders the native ones shadow. `random_seed.c` loses its OpenSSL fallback,
  so libcrypto lives only in libavformat. ⚠ The `png` and `mjpeg` decoders stay: video streams, cover art
  (`MediaInfo.Track.cover()`) and the decoders that select mjpeg (tiff, jpegls, mjpegb, thp...).
- Windows ARM64 (bytedeco PR 1827, clang of MSYS2 CLANGARM64): no NVENC, NVDEC, AMF or QSV, the rest as on the others,
  Vulkan, libplacebo and Kvazaar included. First built and verified on a real
  ARM64 Windows on 2026-12-27 (`FFmpeg Rebuild` run 52070357979).
- `ffmpeg-headers.patch` (option `header_origin`): libavformat sends `Authorization`, `Proxy-Authorization`,
  `Cookie`, `Cookie2`, `X-WaterMedia-Token` and a custom `Host` only to the original origin across redirects and
  nested HLS/DASH reads.
- `ffmpeg-tls.patch` (backport of FFmpeg PR 25472): `tls_verify` and `ca_file` reach every nested HTTP, HLS, DASH and RTSP
  tunnel connection.
- `ffmpeg-http-keepalive.patch` (backport of FFmpeg PR 26456, its changes are listed in its header): a request is resent
  once when a kept connection dies before any reply, a half-read reply is never reused, and a second kept connection serves
  the other host of a redirect, so an HLS segment googlevideo redirects costs one handshake instead of two. Every request
  starts from a clean state (end offset, compressed input, cookies by host), and a cancelled TLS read or handshake is never
  sent again.
- `ffmpeg-http-resume.patch` (own, no PR yet, option `reconnect_discard`): a body cut short by a server that has no ranges
  or ignores them is requested again and what was read is discarded. A reply of another length is refused.

### ISPC natives (`binaries/tools/BuildISPC.ps1`, workflow `binaries/.github/workflows/building-ispc.yml`)
- `binaries/ISPCTextureCompressor`: submodule of Binaries (owner 2026-12-24, before in the core), fork of
  `sarc-acl/ISPCTextureCompressor`, Intel's discontinued BCn, ETC1 and ASTC compressor. `update = none` in its
  `.gitmodules` keeps its 41 MB out of fresh clones, the core CI and JitPack: `git submodule update --init --checkout
  ISPCTextureCompressor` inside `binaries/` brings it, as the script does by itself.
- `BuildISPC.ps1 -Platform <p>` (minutes, on the platform's own OS and CPU): downloads the pinned ISPC compiler, JavaCPP
  and XZ for Java, compiles `ispc_texcomp` in a copy (`build/nr/ispc-<p>`) with the project file the fork keeps per
  system (Visual Studio 2022, `Makefile.linux`, Xcode), generates the glue `jniISPC` from `natives/ispc/ISPC` of the
  core (§11), checks that both import only each other and the system, runs `VerifyISPC.java` (no encoder writes past its
  output, BC1 to BC5 decode back) and `PackISPC.java` → `build/ispc/ispc-<p>/ispc-<platform>.{zip.xz,properties}`.
  - The Windows build links the static C++ runtime (`/MT`), macOS targets 11.0 and every install name is `@loader_path`.
  - ⚠ The glue is generated from `ISPC.java`: a change of its natives needs a new Binaries, and Binaries CI reads the
    class from the core's master, so the core goes first.
- `building-ispc.yml` runs it on the five platforms. `building-test.yml` and `building-release.yml` call it before their
  `build` job, which takes the archives into `build/ispc` and builds with `-Prequire_ispc=true`. By hand it only leaves
  the artifacts.
  - ⚠ A build or a release waits for its five runners. GitHub cancels a job no runner took in 15 minutes, which happens
    to the arm64 macOS one (`macos-15` and `macos-26` alike on 2026-12-25): re-run the failed job.
- ↪ A local build carries the platforms of `build/ispc`, none is fine: `gh run download <run> -p "ispc-*" -D build/ispc`
  (inside `binaries/`) brings the five of a run.
- ⚠ The JitPack jar of Binaries and the core CI have no ISPC natives.

### CI (`.github/workflows`)
- `build-test.yml` (push/PR on `master`, `3.0.x`): job `build` on ubuntu-22.04 (`gradle build --warning-mode fail`
  after `SetupJava.ps1` and the Linux media runtime packages) and job `native`, a matrix (linux x64/arm64, windows,
  x64/arm64, macOS x64/arm64, plus a Java 17 "compatibility" leg on Windows with `java_compat_version`) that runs
  `gradle test -Prequire_natives=true` with explicit `--tests` filters:
  - Native legs: `org.watermedia.api.player.FF*Test`, `api.player.Pipeline*Test`, `api.player.ColorimetryTest`,
    `api.player.StatusDeliveryTest`, `api.codecs.ffmpeg.*`, `api.codecs.dds.*`, `api.codecs.CodecsWriteTest`,
    `api.codecs.FFmpegLogRoutingTest`.
  - Compatibility leg: `org.watermedia.Bootstrap*Test`, `api.network.*`, `api.player.AWTEngineTest`,
    `SFXEngineTest`, `SpatialAudioTest`, `api.util.NetRequestTest`, `api.codecs.FFmpegLogRoutingTest`.
  - ⚠ Every job checks out with `submodules: recursive`: a gitlink without its `.gitmodules` entry, or pinned to a
    commit missing on GitHub (an unpushed or rebased submodule), fails the checkout of all of them.
  - The Linux media runtime step installs what the natives take from the system (`libudev1` on arm64, `libva2
    libva-drm2 libdrm2` on both, §6.1). ALSA, PulseAudio and xcb left with libavdevice, and OpenAL only tries its null
    driver (`ALSOFT_DRIVERS`).
  - ⚠ Renaming, moving or deleting a test class means updating these filters.
  - Both jobs set `ALSOFT_DRIVERS=null`, so OpenAL opens its null device and the `OpenALContext` cases run. A failed
    leg keeps its `hs_err_pid*.log` and test results as artifact `native-failure-<platform>`.
- `build-release.yml` (tags), one job per step over a single build: `build` (fails unless the tag is `version`, keeps
  `build/libs` as artifact `libs`) → `release` (`publishGithub`) → `curseforge` and `modrinth` (`publish<Store>` over
  the artifact, `-x jar -x sourcesJar`) → `<store>-description` after its own store's upload. A store that fails never
  holds the other back, and re-running a red description job never uploads again.
  - `curseforge` hands its upload result (`build/publishMods/publishCurseforge.json`, the only source of the file id
    while the file waits for approval) to `curseforge-file`, which attaches it to the GitHub release as
    `curseforge.json`.
  - `discord` (tags only) runs once `curseforge-file` and both description jobs succeed: `gradle announceDiscord`
    posts the release header mentioning `discord_roles`, the store and JitPack links of the core and of the latest
    `binaries_github` release (`mods.cf/f/<id>` from each `curseforge.json`) and both changelogs (the Binaries one
    only when its latest release is this version). The text goes in as many messages of 2000 characters as it
    needs, never cut inside an entry, and only the first one pings. A re-run repeats the parts already posted.
    ⚠ It fails when the latest Binaries is below `binariesversions`: tag Binaries first when both ship, then re-run
    `discord`. Run it locally with `DISCORD_WEBHOOK` to announce a release again.
  - `workflow_dispatch` (input `store`: `all`, `curseforge`, `modrinth`) skips the build and uploads and only syncs
    the descriptions from the README of the selected ref.
  - Jobs share `.github/actions/setup-build` (Gradle version, `SetupJava.ps1`, setup-gradle). Secrets:
    `CURSEFORGE_TOKEN`, `MODRINTH_TOKEN` (needs "Write projects"), `CURSEFORGE_SESSION` and
    `CURSEFORGE_AUTHORS_USER` (the authors site cookies, renew both together), `DISCORD_WEBHOOK` (core only).
- `FFmpeg Rebuild` and Binaries CI check out the core's master too: new bindings go to the core first, without callers, so
  both masters stay green until the natives that speak them exist. Then their manifest goes to Binaries and the imports that
  use them to the core, with the gitlink in the same commit.
- Binaries CI (`binaries/.github/workflows/building-*.yml`, push/PR on `master`, `3.0.x` and tags): checks out the core
  `SrRapero720/watermedia@master` and the Binaries revision into its `binaries/` folder, compiles the ISPC natives, then
  builds Binaries as root. `building-release.yml` mirrors the core release jobs (`-x shadowJar`) and never announces.
  - ⚠ Push order: core code, then Binaries, then the core gitlink (Binaries CI builds the core's master, core CI
    checks out the submodule). The prerelease a manifest names has to exist before any build runs. When the core needs new Binaries files (natives) and Binaries needs nothing new from the
    core, push Binaries first and put the gitlink in the same core commit.
- JitPack (`jitpack.yml` in each repository, JDK 25): ⚠ a custom `install` runs `publishToMavenLocal`, because the
  default command passes `-Pversion=<branch>-<hash>-1` and the `versiontype` check rejects it. JitPack serves the
  `org.watermedia` artifacts as `com.github.SrRapero720:<repository>:<ref>`. Binaries' `install` clones the core
  master into `/tmp/watermedia`, copies itself into its `binaries/` folder and publishes from there (it never builds
  alone). ⚠ A tag whose commit pins an unpushed Binaries gitlink fails as a JitPack `gitError`.

### Loader metadata (`src/main/resources`, twins in `binaries/src/main/resources`)
- `mods.toml` (Forge, `@Mod("watermedia")` scan), `neoforge.mods.toml`, `fabric.mod.json` (entry
  `org.watermedia.bootstrap.FabricBootstrap`, `jars` = nested libs), `pack.mcmeta`. The Binaries jar carries twin
  files with mod id `watermedia_binaries` requiring `watermedia`.
- Companion dependency: the Forge and NeoForge tomls of both jars mark it `side="CLIENT"`. On Fabric the core
  declares no `depends` on Binaries (`FabricBootstrap` requires it on clients, §5) and Binaries depends on
  `watermedia` with `environment: client`.
- Fabric `breaks` of the core: `watermedia_binaries` = the computed `binariesbreaks` (every version outside
  `binariesrange`) and `flashback` = `*` (§6.1 "Foreign JavaCPP", NOTEPAD).
- ⚠ `pack_format: 1` in both `pack.mcmeta` is intentional: the game evaluates it and only warns.
- ⚠ `neoforge.mods.toml` declares `iconFile` and `logoFile` together in both jars: NeoForge 26.2+ draws the mod list
  icon only from `iconFile` and, in development runs, opens on a loading warnings screen for a `logoFile` without
  `iconFile` or `bannerFile`. Older NeoForge lines only read `logoFile`. The core also sets `bannerFile` to the asset
  `watermedia:textures/banner.png` (a value with `:` is a resource location, a plain one a file at the jar root).
  Binaries has no banner and falls back to `logoFile`.

## 5. Lifecycle, configuration and bootstrap

### `WaterMedia` (`org/watermedia/WaterMedia.java`): static process state and module walker (no instances)
- Constants `ID="watermedia"`, `NAME`, `VERSION=IOTool.jarVersion()`, `USER_AGENT`, `BROWSER_AGENT` (Chrome UA whose
  major grows every two weeks), `LOGGER=logger(ID)`.
- Error codes: `ERR_UNKNOWN = 0` and one `public static final int ERR_*` per error site of the core (registry in
  §15). They are compile-time constants, so javac inlines them: a site never loads `WaterMedia`, and `AppBootstrap`,
  `IOTool` and `DataTool` keep no reference to it (the launcher runs before Log4j exists).
- `start(String name, Path tmp, Path cwd, boolean clientSide)` (static synchronized): `IllegalStateException` from an
  owned worker thread (`ThreadTool.workerThread()`) or on a second call, `IllegalArgumentException` on a blank name.
  Defaults: `tmp` → `<java.io.tmpdir>/watermedia`, `cwd` → current directory.
  - Constructs the hardcoded module list `WaterMediaConfig` → `WaterMediaBinaries` (only when
    `org/watermedia/binaries/WaterMediaBinaries.class` is visible) → `NetworkAPI` → `CodecsAPI` → `PlayerAPI`, writes
    the static environment, sets the volatile `started` flag, then runs every `module.start(name, tmp, cwd,
    clientSide)` on the calling thread.
  - A module that fails logs ERROR (`ERR_CORE_LOAD_MODULE_LOG`) and throws `IllegalStateException` "Failed to load
    WaterMedia module X" (`ERR_CORE_LOAD_MODULE`). ⚠ No stop or unload exists, a failed start cannot be retried in
    the same process.
- Memory model: the environment and `steps` are plain write-once statics published by the volatile `started` write.
  ⚠ Every reader checks `started` first, keep that order. `loading` and `done` stay volatile because the app splash
  polls them while `start` holds the class lock.
- Queries, safe from any thread: `loaded()` (`started && done == steps`), `loading()` (module simple name or null),
  `step()`, `steps()` (4 or 5, 0 before start). `name()`, `cwd()`, `tmp()` and `clientSide()` throw before start.
  `checkIsClientSideOrThrow(Class)` guards client-only constructors. `toId(path)` → `watermedia:path` (deprecated).
  `logger(name)` → the redacting logger (§2).
- ⚠ Each API checks its own state, never `WaterMedia.loaded()`: an `MRL` lookup (`PlayerAPI.mrl/preload`) throws
  until `MRL.session` exists (the player module started on a client) and `NetworkAPI.upload` until its volatile
  `uploads` exists.
  `ServerMediaPlayer` needs no load and works on servers.

### `WaterMedia.Module` (nested in `WaterMedia.java`)
- `public abstract static class Module` with only `protected abstract void start(String name, Path tmp, Path cwd,
  boolean clientSide) throws Exception` (once, on the starting thread, with the normalized environment). Subclasses
  own the `LOADED` constructor guard of §2. ⚠ Their constructors are public but only `WaterMedia.start` may call
  them: one called earlier makes `start` throw.
- Modules decide per side themselves. A part that can be missing (the file server, the FFmpeg load of `CodecsAPI`,
  the disk cache) logs and continues. Only escaping exceptions abort the load, as a failed FFmpeg install of
  Binaries does.
- ↪ New module: extend `WaterMedia.Module` with the `LOADED` guard and add `new X()` to the list in
  `WaterMedia.start`. `PlatformAPI` is not a module (nothing to load).

### `WaterMediaConfig` (`org/watermedia/WaterMediaConfig.java`): WaterConfig TOML spec `watermedia`
- File `config/watermedia.toml` under the WaterConfig path, library `me.srrapero720.waterconfig` (nested jar). Static
  tree `codecs`, `network`, `player`, `platforms` (instances of nested `@Spec(disableStatic=true)` classes). The key
  path is the TOML table path (`codecs.ffmpeg.disable`, `player.watertx.texturesBudget`). Annotations `@Spec.Field`,
  `@Comment`, `@NumberConditions`, `@StringConditions`, controls (SEEKBAR, DROPDOWN, PASSWORD, INPUT_FOLDER). Key
  table in §14.
- ⚠ Its settings stay public and writable (owner 2026-10-17): the leaf fields are non-final, the tree nodes final.
- `start(...)`: `WaterConfig.init()`, then `registerBlocking(WaterMediaConfig.class)` when no spec `watermedia`
  exists, else it waits on the existing spec monitor until loaded or FAILED and calls `refresh()` (one writer per
  process).
- ⚠ The host owns the WaterConfig folder (owner 2026-11-23): `start` never moves it, whatever `cwd` it gets. The
  default relative `config` resolves against the process directory, and a host that may run from another one sets it
  before the load, as the app does (§12.1). Never anchor it to `cwd` inside the library.

### Loader entry points (`bootstrap/`)
- `ForgeBootstrap` / `NeoBootstrap` (`@Mod("watermedia")` constructors): `DefensiveCheck.run(null)` then
  `WaterMedia.start("Forge"|"NeoForge", null, null, dist.isClient())`. NeoForge resolves the dist through
  `FMLLoader.getCurrent().getDist()` (FML 10+) with a reflective fallback to the static `getDist()` (FML ≤ 9).
- `FabricBootstrap.onInitialize()`: `DefensiveCheck.run(gameDir)`, a client without the mod `watermedia_binaries`
  throws `IllegalStateException` (`ERR_FABRIC_BINARIES_MISSING`), then `WaterMedia.start("Fabric", null, gameDir,
  client)`.
- A failure of `WaterMedia.start` is wrapped in a `RuntimeException` "Failed to start WaterMedia for <loader>: <cause
  message>" (`ERR_FABRIC_START`, `ERR_FORGE_START`, `ERR_NEOFORGE_START`). Binaries ships empty twin bootstraps so
  loaders recognize its jar as a mod.
- `DefensiveCheck.run(Path gameDir)`: refuses TLauncher on hard evidence only, with an `IllegalStateException`
  (`ERR_DEFENSIVE_TLAUNCHER`) listing the first `SHOWN_SIZE=4` items. ⚠ Not run by `AppBootstrap` or
  `WaterMedia.start`.
  - Evidence: the mod ids `tlskincape`/`tlauncher_custom_cape_skin` (read by reflection from the loaders' mod lists),
    8 named `org.tlauncher.*` classes probed across the class loaders, mixin resources, thread names and stack
    frames, JVM arguments and system properties matched by the regex `SIGNATURE` (class, library and module paths
    split per entry), up to `PARENT_DEPTH=5` parent processes. ⚠ `sun.java.command` is never matched, logged or
    shown: it holds the account name and token.
  - Leftovers in the game folder and the `.tlauncher/jvms` stores only WARN.
  - ⚠ `SIGNATURE` never matches ATLauncher, SKCraftLauncher, CustomSkinLoader, Legacy Launcher
    (`ru.turikhay.tlauncher.*`, `.tlauncher/legacy`), a bare `.tlauncher` or a folder merely named TLauncher. A new
    signature must be TLauncher-only and gets a match and a non-match case in `DefensiveCheckTest`.

### `AppBootstrap` (`bootstrap/AppBootstrap.java`): standalone launcher (`Main-Class`)
- `AppEnvironment` (`bootstrap/app`, record `type`, `home`, `app`, JDK only so the launcher loads it): the one place
  that decides where the app runs. `of(cwd, app)` has no side effects and `CURRENT` resolves it from the working
  directory and the jar or classes directory the app was loaded from. The answer is the same from the home, so the
  launcher and the app it starts there agree.
  - `Type.MINECRAFT` (owner 2026-11-22): a jar inside a `mods` folder (any letter case) always runs from the instance
    root (`mods/..`), where the game's `config/watermedia.toml` and `logs/` live.
  - `Type.DEVELOPMENT` (classes from a directory) keeps the working directory.
  - `Type.STANDALONE` (any other jar) keeps it too, or takes the folder of the jar when the working directory is
    read-only (`system32` after a shortcut launch). Neither writable → the working directory.
  - ↪ Read `AppEnvironment.CURRENT` for the app's folder or type, never `Path.of("")` or a check of your own.
- Launcher JVM: `prepare(home, app)` extracts the nested jars of `META-INF/jarjar/` into `<tmpdir>/watermedia/libs`,
  downloads the `Dependency` list of `dependencies(Properties)` from Maven Central (versions and SHA-256 pins from
  `bootstrap.properties`, ≤ `MAX_DOWNLOAD_BYTES=256 MiB`, atomic move), adds the extension jars named
  `watermedia_*`, `wm_*`, `waterm_*`, `wmedia_*` from the home and from the folder of the jar, then `relaunch(...)`
  a child `java ... -Dwatermedia.app=true -Dwatermedia.engine=<opengl|vulkan> AppBootstrap` started in the home, so
  `config/`, `logs/` and every relative path of the app live there.
- Exit code `RELAUNCH_EXIT=42` relaunches. Errors show the Swing `BootstrapWindow` (Relaunch/Close) unless headless.
- Child JVM (`-Dwatermedia.app` set): `WaterMediaApp.start(...)` with the `ServiceLoader<AppBootstrap.Extension>`
  loader (`interface Extension { default String name(); void load(); }`).
- Engine choice: `-Dwatermedia.engine` (`ENGINE_PROP`) > `<home>/config/app.properties` key `engine` > `vulkan`.
- ⚠ Runs before Log4j and Gson exist (plain `HttpURLConnection`, `System.out`).

### Binaries module (`binaries/src/main/java/org/watermedia/binaries`)
- `WaterMediaBinaries extends WaterMedia.Module`: `ID="watermedia_binaries"`, `NAME`, `LOGGER`, `FFMPEG_ID="ffmpeg"`,
  `ISPC_ID="ispc"`, `YTDLP_ID="yt-dlp"`, `BOTGUARD_ID="botguard"`, and the `ERR_BIN_*` constants of the module (§15).
  - `start()`: nothing on a dedicated server. A client registers the `yt-dlp` and `botguard` directories under `tmp`
    and, unless `codecs.ffmpeg.disable`, runs `FFmpegBinaries.start(<tmp>/ffmpeg)` eagerly (an `IOException` aborts
    the WaterMedia load). Then `ISPCBinaries.start(<tmp>/ispc)`: a failure logs `ERR_BIN_ISPC_LOG` and the load goes on.
  - `pathOf(id)` → directory or null. `pathOf(ISPC_ID)` null = no BCn encoder, and no setting changes it (owner
    2026-12-24). `binaryDir(id)` throws for an id without a registered folder (before the load and on a server).
- `FFmpegBinaries` (package-private): `start(dir)` checks `/META-INF/ffmpeg-manifest.properties` and installs
  `/libs/ffmpeg-<IOTool.platformClassifier()>.zip.xz`. A platform without an archive in the manifest → `IOException`.
- `ISPCBinaries` (package-private): `start(dir)` installs `/libs/ispc-<platform>.zip.xz` as
  `/META-INF/ispc-<platform>.properties` describes it, or logs a WARN and returns null when the jar has none for the
  platform.
- `NativeArchive` (package-private): the installer of both.
  - `install(name, dir, manifest, platform, resource)` reads the `version` and every `<platform>.native.<file>.sha256`
    of the manifest and calls `install(name, dir, version, hashes, archive)`.
  - Layout: `<tmp>/ffmpeg/<ffmpeg_version>-<platform>/` (as `9.0.3-1.5.14-windows`) and `<tmp>/ispc/<Binaries
    version>-<platform>/` (as `3.0.5-windows`, each release compiles its own) hold the natives plus `usage.date`. Every
    session with that version shares the folder. The platform is in the name because macOS gives one temporary folder to
    the x64 Java of Rosetta and to the arm64 one.
  - `install` (static synchronized, under the `.install.lock` file lock of `<tmp>/<id>`), in four phases:
    1. A native that matches its digest stays, anything else in the folder but `usage.date` is deleted. A file a
       session loaded cannot be deleted on Windows → `ERR_BIN_ARCHIVE_REPLACE`.
    2. The missing ones are read from the archive (a ZIP inside one XZ stream, decoded under a 64 MiB memory ceiling)
       into `<name>.part`, verified with `IOTool.verifySha256` and moved into place. The archive is not opened when
       nothing is missing.
    3. `usage.date` gets the ISO-8601 instant of this start.
    4. Every other entry of `<tmp>/<id>` whose `usage.date` is older than `UNUSED_MS` (30 days), unreadable or
       missing goes through `WaterMediaBinaries.sweep`.
  - ⚠ The digest of each native is the whole trust chain: the archive hash and size of the manifest are not read.
  - ⚠ The folder is named by the version, never by a hash (owner 2026-12-06): a rebuild that changes native bytes
    under the same version repairs the folder in place. On Windows that fails with `ERR_BIN_ARCHIVE_REPLACE` while a
    session of the other build runs, elsewhere the natives are replaced under it.
- `WaterMediaBinaries.sweep(path)` (package-private, never throws): deletes an old install unless one of its files
  cannot be opened for writing (Windows refuses the open of a loaded library or a running executable), so an install
  in use stays whole. ⚠ Other systems let a library in use be deleted: the process keeps what it mapped and only a
  later lazy load of another library fails.
- `ExecutableBinary` (sealed, permits `YtDlpBinary`, `BotGuardBinary`): `executable()` (public final synchronized,
  blocking) resolves in this order:
  1. A system-property override (`watermedia.ytdlp.binary`, `watermedia.botguard.binary`).
  2. The executable it already returned (hashed again).
  3. The cached release (`installed.properties`) checked against `latest()`: the cache stays when it equals
     `latest()` (version, origin, archive SHA-256) or the lookup fails.
  4. A download of `latest()` with `NetRequest.httpsOnly().maxBytes(512 MiB).deadline(180 s)` + `download(path,
     sha256)`, extracted, `makeExecutable`, published as a generation (`install-*` + `current` pointer). A resolve
     that reaches steps 3 or 4 also sweeps the `install-*` folders behind the current one.
  - `YtDlpBinary`: GitHub latest release + `SHA2-256SUMS`, so the first resolve of each resolver instance asks GitHub.
  - `BotGuardBinary` (`rustypipe-botguard`): local pin manifest `/META-INF/botguard-pins.properties` (fails closed,
    even with a cache), ZIP or `.tar.xz` extraction, `snapshot()` file.
- ⚠ Binaries links core members that must keep their semantics: `IOTool.{platform, platformClassifier,
  currentGeneration, publishGeneration, deleteTree, move, makeExecutable, sha256, requireSha256, verifySha256}`,
  `DataTool.errCode`, `JSONTool.parse(String, Class)`, `NetRequest` (constructor, `httpsOnly`, `maxBytes`, `deadline`,
  `maxRedirects`, timeouts, `send`, `download`, `text`, `statusCode`, `close`), `WaterMedia` (`logger`, `Module`) and
  `WaterMediaConfig`.

## 6. Codecs API (`api/codecs`)

Public API: the classes of `api/codecs` itself, no longer experimental (BCn encoding still is). Images work without
FFmpeg, videos and sound need `CodecsAPI.ffmpegLoaded()`. Players use the same classes. The parts: a source is a
`Demuxer`, its packets go to a `Decoder`, an `Encoder` makes packets and a `Muxer` writes them. A `Muldex` names the
format, a `Codec` the coding.

### 6.1 Surface
- `CodecsAPI` (module with a static API):
  - Sources are `byte[]`, `ByteBuffer` (from its position, which stays), `InputStream` or `Path`. A stream is
    closed by the call (or by its demuxer), except in `sniff`, which puts it back (⚠ it must support `mark`).
  - `demuxer([Muldex,] source)`: `house(...)` picks by magic bytes in order PNG, JPEG, GIF, WebP, DDS, Netpbm `P1`..`P7`,
    SVG, then the registered formats, and anything else goes to `FFDemuxer`. ⚠ A buffer is shared, not copied: keep its
    bytes unchanged until `close()`. House-made and registered formats read their file whole into memory (≤ 512 MiB).
  - `decode(source[, PixelFormat])` → `ImageData`, images only, in `BGRA`, `RGBA` or `GRAY` (null = their own layout).
    `MAX_IMAGE_BYTES = 512 MiB` bounds all the frames together. ⚠ Empirical (real fixtures need 261 MiB): never lower
    it without running the GIF suite.
  - ⚠ A DDS only goes through `decode` and `probe` (`DdsReader`): it gives its blocks for the GPU, refuses a layout, and
    `demuxer` refuses it. BC1/BC3/BC7 DX10 arrays with an optional `WMTC` footer of delays.
  - `probe(source)` → `MediaInfo` without decoding. `sniff(source)` → `MediaType` from the first `PROBE_SIZE=4096` bytes.
    ⚠ Many image formats sniff as IMAGE without a decoder here (BMP, TIFF, PSD, JP2, JXL, ICO, QOI, EXR, HEIF/AVIF...).
  - `muxer`, `encode`, `transmuxer`: §6.5.
  - `register(codec, kind, decoder, encoder)` and `register(Muldex, type, magic, demuxer, muxer)`, for mods, from any
    thread and before `WaterMedia.start`. Classes must be public and concrete with the public constructor the Javadoc
    names, and no name is taken twice (`Registry` below).
  - `ffmpegLoaded()`, `ffmpegError()`, `vulkanDecode()` (FFmpeg lists a `vulkan` hwdevice and
    `FFTool.vulkanBindings()` answers).
  - `start(...)`: nothing on a server, WARN without the Binaries class and without `codecs.ffmpeg.customPath`, else
    `startFFmpeg(installed)` (null without Binaries): honours `codecs.ffmpeg.disable`, sets the preload path from
    `customFolder`, links the libva of a Linux system (below), loads the six `FFMPEG_LIBRARIES` (avfilter included),
    refuses a mixed set, foreign bindings and incompatible custom builds, records `FFTool.bundled`, probes the hwdevice
    types, runs `FFTool.startTLS()` (WARN when not `FFTool.patched()`), logs the folder it loaded from, publishes
    `ffmpegLoaded`.
- libva and libdrm on Linux (watermedia#287): the ones of the system go first, on every architecture and with a custom
  build too.
  - Why: a VA driver exports `__vaDriverInit_1_<minor>` of the libva it was built with. Only a libva of that version or
    newer finds it, and only in the folder compiled into that libva. The bundled copy (x64 only, 2.14 of Ubuntu 22.04)
    misses the version on Debian 13 and both on Arch. FFmpeg asks for no version, it links the stable `libva.so.2`. ⚠
    `has no function __vaDriverInit_1_0` in the log names the last version that libva tried, never the one it needs.
  - How: the FFmpeg libraries carry no run path, so `startFFmpeg` loads `libavutil` before JavaCPP and the linker gives
    it the three libraries of the system. Then it registers `va@.2`, `drm@.2` and `va-drm@.2` through
    `Loader.loadLibrary`, or JavaCPP would still preload the bundled copies.
  - Without any of the three (a NixOS launcher exposes none) `libavutil` does not load, so a WARN is logged and JavaCPP
    preloads the bundled three: FFmpeg works without VA-API. ⚠ `libavutil` links the three by itself, so an archive
    without one of them gives such a system no FFmpeg at all, as on linux-arm64, which has no copies.
  - ⚠ The first libdrm of the process serves everyone: with the bundled one loaded, a Mesa driver that loads later uses
    it instead of its own.
  - Nobody compiles FFmpeg to match their libva: one `libavutil` ran on libva 2.14, 2.22 and 2.24. ⚠ Keep the recipe on
    the libva headers of Ubuntu 22.04 (2.14). With 2.21 or newer FFmpeg calls `vaMapBuffer2`, a function that an older
    libva of the system lacks. The price is VVC, the one VA-API codec that needs 2.22, which decodes in software.
- Custom FFmpeg (`codecs.ffmpeg.customPath`, owner goal 2026-12-16: users bring their own FFmpeg, GPL or not, without
  rebuilding the JNI glue, so WATERMeDIA never ships GPL code). `customFolder` returns the record `Custom(folder,
  bindings)` only with all six libraries under the compiled majors (`avutil-61.dll`, `libavutil.so.61`,
  `libavutil.61.dylib`) and every `jniwm*` binding of them or none. A missing library or partial bindings → WARN and the
  bundled build loads. The bindings are named `jniwm<library>`, so the `jni*` of a stock JavaCPP build never count. Two kinds:
  - Bare libraries (no `jniwm*`, Binaries required): the folder goes first on the preload path, then Binaries, and the
    bundled glue links to the library of each name already loaded (Windows by module name, Linux by soname
    `libavutil.so.61`). Proven with the stock BtbN `n9.0.2` GPL shared build (2026-12-16): its exports cover every
    import of the glue. ⚠ macOS ignores this kind: the glue loads `@loader_path/libavutil.61.dylib`, the copy beside
    it, whatever is loaded (fix in §19).
  - Complete native set (all six `jniwm*` too): the preload path is the folder alone, with or without Binaries, on every
    platform. Its glue must come from the bindings of the core (`RebuildFFmpeg.ps1`): the sets built from the stock JavaCPP
    presets, valid before 3.0.5, no longer bind. ⚠ Without the Binaries jar it is the only FFmpeg a client gets. With an
    installed Binaries on a platform it does not cover the Binaries module still fails the startup.
  - ⚠ JavaCPP takes a library that fails to load from the next folder of the path, mixing two builds: every library
    must come from one folder (`Loader.getLoadedLibraries()`, `ERR_CODECS_FFMPEG_MIXED`). Versions need the same major
    and a minor at least the compiled one (`ERR_CODECS_FFMPEG_CUSTOM` for the custom folder).
  - ⚠ `jniwmavutil` imports `av_vk_frame_alloc`, `av_vk_get_optional_*_extensions` and `av_vkfmt_from_pixfmt`: on
    Windows an avutil built without Vulkan fails the whole glue load. Linux binds lazily and only calls them when the
    build lists the `vulkan` hwdevice.
  - Unpatched natives (no `header_origin`, `tls_verify`/`ca_file` on http, `protocol_opts` on hls/dash): `startTLS`
    requires their `tls` protocol to verify by default (`ERR_FFTOOL_TLS_PATCHES` otherwise), nested HLS/DASH
    connections use the build's own store (_Schannel_ ignores `ca_file` and trusts the Windows store) and
    `FFSource.options` refuses credential headers (§6.4). `VKEngine.importPicture` trusts the pool export query
    only when `FFTool.bundled()`.
- Foreign JavaCPP: the jar merges `org.bytedeco.javacpp` without relocation, and Fabric loads every mod in one classloader,
  so the JavaCPP of a mod that bundles one can win those classes for the whole game (_Flashback_: 1.5.10, with FFmpeg
  6.1.1). The FFmpeg bindings are ours (`natives/ffmpeg`), never replaced.
  - Two FFmpeg share one JavaCPP because nothing of theirs has the same name: other packages, `avutil-61` against
    `avutil-58` and `jniwmavutil` against `jniavutil`. ⚠ JavaCPP keys what it loaded by file name: with the default
    `jniavutil` the second of the two to load got `UnsatisfiedLinkError`. Never drop the `library` of the presets.
  - ⚠ JavaCPP 1.5.10 and older forget that `library` on every struct and ask for `jniavutil`: `startFFmpeg` tests it on
    `AVFrame` and throws `ERR_CODECS_FFMPEG_FOREIGN` with the jar of that JavaCPP. 1.5.11 to 1.5.14 keep it.
  - Checked on Windows (2026-12-26) with FFmpeg 6.1.1-1.5.10 next to ours, in both load orders, under 1.5.11 and 1.5.14.
    Not in a real game with _Flashback_, whose `breaks` entry stays.
- Natives older than the headers of the bindings (a Binaries of another version) → `ERR_CODECS_FFMPEG_OUTDATED`: the
  versions they answer against the `FFMPEG_VERSIONS` javac inlined.
- FFmpeg log routing (nested `NativeLog`): FFmpeg's log goes to the WaterMedia logger under the `FFmpeg` marker,
  redacted like any line (ERROR and worse as ERROR, WARNING as WARN, INFO as DEBUG, since INFO names every URL it
  opens). The preset's C trampoline formats and filters each line natively, the callback only joins a thread's
  fragments and queues the line (`CAPACITY` 4096, then dropped and warned once) and one `FFmpeg-Log` daemon thread
  logs it.
  - ⚠ Log4j and the redaction never run on a native FFmpeg thread (a small stack on macOS). The level is QUIET
    while the callback swaps and from the shutdown hook `FFmpeg-Log-Quiet` on, so no decoder thread enters a dying VM.
  - ⚠ An earlier routing crashed JVMs on macOS ARM and Linux: never change it without `FFmpegLogRoutingTest` green
    on every platform of the CI native matrix.
- `Demuxer` (public abstract, one calling thread, `close()` from any): `info()` (readable after `close()`), then either
  `packet()` for your own decoders or `frame()`/`samples()`, never both (ISE). `select(tracks)` and `resample(...)` go
  before the first read, by default the main video and audio. `decoder(track)` outlives it and is yours to close.
  - `seek(ms)`: false when the source cannot. Pictures and sound resume exactly there, packets at the keyframe before.
  - `frame()` gives a new buffer, `frame(ByteBuffer)` writes into yours and `frame(Frame old)` reuses an old one: when it
    is one of the last `RECENT=16` it gave, only what changed since is written. ⚠ The caller must not have written on it.
  - Subclass hooks: `read` (⚠ null only at the real end, and its track is the very object of `info()`), `move`, `open`,
    `selected`, `interrupt`, `free`. What does not stop the read goes to `warnings()`.
- `Decoder` (public abstract, one track, one thread): `packet` (⚠ it closes the packet, null drains), then
  `frame()`/`samples()` until null, `flush()` after a seek. A damaged packet of an image throws `CodecException`, one of a
  video only costs what it held.
- `CanvasDecoder` (`common`, base of the house-made picture decoders): `compose()` paints the next picture on one reused
  direct buffer, `shown(...)` states its time and `changed(x, y, w, h)` the rectangles that differ.
  - `advance()`, then `frame(...)`/`peek()`/`copy(dst, since)`: `copy` writes only the reported rectangles when `dst`
    holds one of the last `HISTORY=16` pictures (`serial()`). It writes all of it otherwise, and also when a picture in
    between reported none or more than `MAX_CHANGES=4`, or when the row copies would cost as much.
  - ⚠ `peek()` is the canvas itself, valid until the next `advance()` and never written by the caller.
  - `wants()`: whether another packet lets it decode ahead. ↪ Feed while it holds, before `advance()`.
- Carriers: `IFrame` (`width`, `height`, `format`, `bits`, `color`, `timeMs`, `durationMs`, `download()`), in RAM a `Frame`
  (`NO_TIME`, `Frame.of`), outside it a `VirtualFrame` (⚠ close it, it holds pool memory). `Samples` (interleaved pcm,
  `count()` per channel), `Packet` (`data()` valid until `close()`), `MediaInfo` (`video()` is never a cover, a public
  class `Track`). `ImageData(frames, width, height, format, durationMs, repeat)`, `REPEAT_FOREVER=0`. It, `Frame` and
  `Samples` need no closing.
- `MediaMetadata`: normalized fields (`title`, `description`, `authors`, `copyright`, `comments`, `creationTime`,
  `software`, `source`, `album`, `genre`, `language`, `rotation`, texts trimmed and stripped of control and bidi
  characters) + the raw `values()` map. `frozen()` snapshot, `EMPTY`.
  - Its keys: `METAKEY_ICC_PROFILE/EXIF/XMP/ORIENTATION/LOOP_COUNT/SPHERICAL/STEREO`, 15 `PNG_METAKEY_*`,
    `GIF_METAKEY_APPLICATION_EXTENSION` (⚠ values are JDK types only).
- `Muldex` (a final class, equal by name, so mods add theirs): `codecs()` in order of preference, `decoders()` and
  `encoders()` = the ones this install can. `PNG{PNG}`, `GIF{GIF}`, `DDS{BC1,BC3,BC7}`, read-only `WEBP{VP8L,VP8}`,
  `JPEG`, `NETPBM`, `SVG`, and through FFmpeg `MP4{H264,HEVC,AV1,VP9,AAC,OPUS,MP3,FLAC}`, `MOV{H264,HEVC,PRORES,AAC,PCM}`,
  `MKV{H264,HEVC,AV1,VP8,VP9,PRORES,AAC,OPUS,VORBIS,MP3,FLAC,PCM}`, `WEBM{AV1,VP9,VP8,OPUS,VORBIS}`,
  `OGG{OPUS,VORBIS,FLAC}`, `MP3{MP3}`, `M4A{AAC}`.
- `Resampler`: `frames(format[, width, height])` or `samples(type, rate, channels)`, given to `Demuxer.resample` (which
  closes it) or used alone. Packed 8-bit pictures in RAM convert without FFmpeg (`DataTool.scaleArea`), the rest needs
  `FFResampler` (§6.4).
- Helpers (`common/`, `PartFile` in §6.5):
  - `Registry`: what implements each codec and format (house-made, FFmpeg, registered). `own(...)` = opens without FFmpeg,
    `decodes`/`encodes(muldex, codec)`, `demuxer`, `muxer`, `decoder`, `encoder`. ⚠ A house-made format never reaches
    FFmpeg, so images work without it. A mod may bring a codec FFmpeg knows: it is the fallback for when FFmpeg lacks it.
  - `Limits`: `MAX_DIM=16_384`, `MAX_PIXELS=1<<26`, `fits(w,h)`, `MAX_FRAMES=4_096` frames per pass, `delay(ms)`
    (the browser floor `≤10 ms → 100 ms` of every multi-frame animation).
  - `Canvas`: ARGB `int[]` compositing for animated decoders (`fill`, `save`/`restore` of a clipped rectangle,
    `write(...)` hands off only the clipped rectangle as little-endian BGRA).
  - `Lookahead<J, R>(depth, Work)`: frames decoded ahead on one static pool of `ThreadTool.baseThreads()` daemon
    threads `Codec-Lookahead-N`, lent only while idle (a job never queues for a thread). `depth(frameBytes) =
    min(MAX_DEPTH=4, threads, AHEAD_BYTES=64 MiB / frameBytes)`. `wants()`, `offer(job)`, `take()` (frame order),
    `pending()`, `clear()`, `close()`. ⚠ A `Work` touches only its job (source slice + scratch): locating,
    budgets, caps, composition and `changed(...)` stay on the decoder's thread in frame order.
  - `Tiff.orientation(byte[])`, `Xmp.read(metadata, bytes)`.
- Exceptions: `CodecException extends IOException` (sealed, malformed or over budget) permits
  `UnsupportedFormatException` (valid but unsupported). Hostile input ends as `CodecException` or decodes harmlessly
  (§15 "Hardening").

### 6.2 House-made image formats (`api/codecs/<format>`, an `XDemuxer` and an `XDecoder extends CanvasDecoder` each)
- The demuxer reads the header, the metadata and the frame count in its constructor, then gives one packet per frame
  without decoding a pixel. The decoder does the pixels, and also takes a whole file as one packet (a cover, a foreign
  container), of which the PNG one shows only the first picture.
  - A refused frame travels in its packet with its error, so the decoder throws it after the frames before it. A broken
    chunk or block walk ends the pass.
  - `move(ms)` always goes back to the first frame, each one depends on those before it. The base drops up to the target.
- Animated decoders (GIF, APNG, animated WebP) decode the packets fed ahead through `Lookahead` and compose them in
  order. Delays go through `Limits.delay`, a pass holds at most `Limits.MAX_FRAMES`, and the canvas is allocated on the
  first frame with data. An animation of one frame is a still image.
  ↪ Hand off the rectangle the previous disposal changed and the frame rectangle separately (one `Canvas.write`
  each, never their bounding box). The first frame of a pass writes the whole canvas.
- Every decoder gives BGRA, except a one-component JPEG, which gives GRAY. Other layouts go through `Resampler`.
- PNG (3rd edition + APNG): depths 1..16, every colour type, Adam7, gamma from `gAMA`/`sRGB`/`cICP`,
  optional bKGD flatten (`codecs.png.useBKGDChunk`), APNG dispose and blend modes.
  - Refusals: a CRC mismatch when `codecs.png.failOnCorruptedData`, a frame whose rows cannot inflate from its data
    (`ERR_PNGDEMUXER_FRAME_CORRUPTED`, before any allocation), more data than the frame needs, a misplaced critical
    chunk. An unknown critical chunk → `UnsupportedFormatException`. Malformed ancillary chunks are skipped.
  - Caps, each charged before its work: `MAX_ANCILLARY_CHUNKS=64`, `MAX_ANCILLARY_BYTES=4 MiB`,
    `MAX_TEXT_ENTRIES=256`, `MAX_TEXT_BYTES=4 MiB`, only the first iCCP.
  - Metadata: ancillary chunks map to `PNG_METAKEY_*` keys (unknown ones under `PNG_METAKEY_ANCILLARY_CHUNK`),
    while iCCP, eXIf and the XMP iTXt go to the shared `METAKEY_ICC_PROFILE`, `METAKEY_EXIF` and `METAKEY_XMP`.
  - ⚠ `fcTL`/`fdAT` sequence numbers are not enforced. The default image of an animated stream is skipped. After a
    frame that fails to decode, `PngDecoder` drops what it is fed until `flush()`.
- GIF (87a/89a): NETSCAPE/ANIMEXTS loop → repeat `n+1` (0 = forever), comments and application
  extensions → metadata (`MAX_METADATA_RECORDS=1_024`, `MAX_METADATA_BYTES=8 MiB`). LZW minimum code size 2..8. A
  stream that ends early paints only what it decoded, like browsers. Every error is a `CodecException`.
  - ⚠ Per-pass decode budget: LZW indices ≤ `MAX_PIXELS + 2 × frames × canvas` (`ERR_GIF_DECODER_BUDGET`),
    because a frame far larger than a tiny canvas would hide its work from the budget of `CodecsAPI.decode`.
- Netpbm: P1..P6 (maxval ≤ 65535 scaled to 8 bits) and P7 PAM tuple types `BLACKANDWHITE[_ALPHA]`,
  `GRAYSCALE[_ALPHA]`, `RGB[_ALPHA]`. Header caps 4 KiB plain / 64 KiB PAM. One image, no metadata.
- JPEG: baseline, extended sequential (8-bit) and progressive Huffman, 1 or 3 components. The demuxer walks every
  marker and checks each scan, the decoder reads the entropy data. Lossless, hierarchical, arithmetic, 12-bit, CMYK and
  DNL heights → `UnsupportedFormatException`.
  - Limits: `Limits.fits`, `MAX_FRAME_BYTES=512 MiB` working set, `MAX_SCANS=100`, `MAX_COMMENTS=64`,
    `MAX_ICC_BYTES=8 MiB`.
  - Metadata: EXIF, XMP, ICC (not applied), comments. ⚠ The EXIF orientation is applied to the pixels and
    `METAKEY_ORIENTATION` keeps the original value: do not rotate again.
- WebP: `VP8 ` (key frames only), `VP8L`, `VP8X` (+`ANIM`/`ANMF`, `ALPH`, `ICCP`, `EXIF`, `XMP`).
  - Limits: `Limits.fits`, `MAX_METADATA_BYTES=8 MiB`, zero-bit fill per pass `MAX_PASS_FILL_PIXELS`
    (`ERR_WEBP_DECODER_FILL_BUDGET`). The EXIF orientation (VP8X only) is applied at the hand-off, and the track states
    the size already turned (JPEG too).
  - ⚠ The `ANIM` background colour is never applied and every pass starts transparent. The first frame names the codec
    of the track, later ones may use the other.
  - Decoders, reusable instances: `webp/lossless/VP8LosslessDecoder` (public `MAX_FILL_PIXELS=1<<24`),
    `webp/lossy/VP8LossyDecoder` (RFC 6386 key frames, bit-exact with FFmpeg's VP8 decoder,
    `codecs.vp8.brokenTokens` tolerates bad partition sizes), `webp/AlphaDecoder`. ⚠ A returned array may be longer
    than the frame: consume `width * height`.
- SVG: `SvgParser` (StAX) → `SvgDocument` in the demuxer, `SvgRasterizer` (scanline, round joins and caps only) in the
  decoder. Output capped by `codecs.svg.maxSize` (default 512, never upscaled), settled when the demuxer opens.
  - Supported: `rect`/`circle`/`ellipse`/`line`/`polygon`/`polyline`/`path` (full `d` grammar), inherited fill,
    stroke, opacity, fill-rule, visibility and `currentColor`, inline `style`, linear gradients (a radial one becomes
    its average colour), viewBox and `preserveAspectRatio` meet or none.
  - ⚠ No `text`, `use`, `clipPath`, `mask`, `filter`, `pattern`, `image`, `<style>` blocks or classes, or dashes.
  - XXE is closed (external entities off, an empty resolver for DTDs) and every JDK entity, depth and attribute
    limit is pinned, because the defaults change between Java versions. Caps: `MAX_ELEMENTS=100_000`,
    `MAX_DOC_CHARS=16_000_000`, `MAX_DEPTH=512`, `MAX_EDGES=200_000` per shape, `MAX_CROSSINGS=6_000_000` per
    document.

### 6.3 Chunk and block serialization (`common/png`, `common/gif`): keep whole
- `PngChunk(length, type, data, crc)` record: `read(ByteBuffer[, expectedType])`, `read(InputStream)` (cap
  `MAX_CHUNK_BYTES=256 MiB`), `corrupted()`, `calculateCRC()`, `typeName()`, `isCritical()`, `isPublic()`,
  `isSafeToCopy()`, `crc32(...)`, `create(type, data)`, `write(ByteBuffer)`.
- Every PNG chunk class (25, `IHDR` to `FDAT`) is a record with `SIGNATURE`, static `read(ByteBuffer)` +
  `convert(PngChunk)` validators (except `IDAT`/`IEND`, serialization only, and `FDAT`, `convert` only), domain
  accessors (`GAMA.decodingExponent()`, `FCTL.validate(w,h)`, `FCTL.delayMs()`, `CICP.isHDR()`,
  `TIME.toLocalDateTime()`, `EXIF.orientation()`...) and `png.IChunk` `toBytes()`/`toChunk()` for writers.
  `ColorType` enum (ordinal = PNG colour type), `Zlib.inflate(input, maxBytes, what, tolerateTruncated)` bounded
  inflater.
- GIF: records `ScreenDescriptor`, `ImageDescriptor`, `GraphicExtension`, `ColorTable`, each with a static `read`
  and `gif.IChunk` `toBytes()`. Demuxers use `read`, encoders and muxers use `toBytes`.

### 6.4 FFmpeg reading (`api/codecs/ffmpeg`, `Placebo` and `VkPool` package-private)
- `FFSource.open(URI|Path|ByteBuffer|InputStream, ...)`: an input FFmpeg opened, the owner of its native parts and of
  the stream. `context()` changes with every `reopen()`. `streamed()` = an `InputStream`, which only goes forward.
  `fixed()` = a connection without ranges.
  - Buffers and streams go through Java callbacks that find their `Input` by a serial number, never by address. What
    they throw stays in `failure()`: ⚠ nothing thrown may cross the C of FFmpeg. They open only `crypto` and `data`, so
    a playlist in memory reaches neither disk nor network.
  - `FFAbort` is its switch, from any thread: `abort()` for good (it also closes the stream and wakes `waiter`),
    `interrupt()` for one read or seek, cleared by the next seek. ⚠ One static `INTERRUPT` callback reads the flag
    behind `opaque`: JavaCPP caps live callback instances at 10.
- `FFSource.options(options, input, headers)` sets how every address opens (player inputs, transmux, probe):
  - ⚠ Unpatched natives (`!FFTool.patched()`, a custom build) send every header to any server a redirect or a segment
    points at, so a source carrying one of `CREDENTIAL_HEADERS` (`Authorization`, `Proxy-Authorization`, `Cookie`,
    `Cookie2`, `X-WaterMedia-Token`, `Host`, the list of the header patch) throws `ERR_FFSOURCE_CREDENTIALS` (TikTok
    and a BiliBili with `biliBiliCookie` stop playing there).
  - `FFTool.configureTLS`, `analyzeduration`/`probesize` from config, `reconnect`, `reconnect_streamed`,
    `reconnect_delay_max=5`, `rtsp_transport=tcp`, `buffer_size` (32 MiB, only `udp` and `rtp` read it), `headers`
    only when the source has any (an empty value makes FFmpeg end the request head early).
  - ⚠ `FFTool.keepPosition` turns `reconnect_streamed` off once an input opened with a length and no ranges: asking again
    would start at byte 0 in the middle of the file. A cut while it still opens is not covered.
  - `timeout` and `rw_timeout` are both 10 s. ⚠ `timeout` is left out of `rtmp*` inputs, where it means the seconds
    to wait for an incoming connection and turns the input into a server.
  - `protocol_opts` gets `:reconnect=1:reconnect_discard=1:reconnect_delay_max=5` appended to the TLS policy, because the top-level
    `reconnect` never reaches the segment connections of HLS/DASH (watermedia#275). ⚠ No `reconnect_streamed` there:
    it would restart a segment served without ranges at byte 0. `reconnect_discard` (`ffmpeg-http-resume.patch`) resumes
    those: it asks for the segment again and drops what was read (`FFStreamingTest$Segments`). ⚠ This `reconnect` needs natives with the fix of
    watermedia#280 (n9.0.3), pinned by the same tests.
  - HLS requests share kept connections. `FFStreamingTest$Playlists` pins what `ffmpeg-http-keepalive.patch` resets
    between two of them: the end of a byte range and the rest of a playlist that failed.
  - `http_multiple=0`: `hls.c` waits for the reply of the next segment before it reads the current one, so a slow server
    stopped the demux with data at hand. Asking ahead saves no wait, the requests queue either way.
  - `seg_max_retry=2`: an HLS segment that fails to open is asked for twice more before the demuxer skips it.
  - `request_size` = `YOUTUBE_REQUEST_BYTES` (10 MiB) with `multiple_requests=1`, only when the host is `YOUTUBE_CDN`
    (`googlevideo.com`): YouTube paces a longer or open-ended range to about twice the bitrate (waterframes#313).
    Every other host keeps one open request, because each bounded range is a new request, which a file server out
    of slots answers with 503.
- `FFDemuxer(FFSource)` (owns the source, also when it fails): `info()` lists the main picture and sound first. The
  picture is FFmpeg's choice, or the largest variant of an HLS master, whose bitrates it does not know, and never a
  cover. `decoder(track, Target)`, `cut()`, `live()` (no length), `hls()`, `reopen()`. Its threads and queues are the
  ones of `Pipeline` (§7.5).
  - ⚠ Every stream nobody selected gets `AVDISCARD_ALL`, so an HLS master stops fetching the other renditions.
  - Times count from the start of the source. A jump of its clock (`JUMP_BACK_US`, `JUMP_AHEAD_US`) goes on where the
    track was, for the formats that restart it (HLS, MPEG-TS) and for a live one. In any other file a hole ahead is
    time that passed. `FFPacket.corrected()` tells the packets it moved.
  - ⚠ A read that an abort or a broken stream cut short throws, only the real end gives null.
  - `seek` lands on the keyframe before the target, sound alone on the target itself (`AVSEEK_FLAG_ANY`). MPEG-TS seeks
    by position, so `land` reads up to a keyframe and tries from further back while it is late.
  - ⚠ `seek(0)` goes through the stream whose index starts earliest (`first`) and a second before the start: through
    the picture, MP4 and Matroska leave out the sound that primes AAC and Opus. MPEG-TS and HLS do not take this route.
    HLS on MPEG-TS still loses the sound before its first picture (reopening on every repeat was turned down, 2026-12-30).
  - A `fixed()` source answers false to any target but 0, without moving, and `seek(0)` opens it again.
  - `reopen()` keeps the tracks of `info()` and finds them again by codec, language, size and place (`match`), since a
    playlist may list its streams in another order.
- `FFTrack` (a `MediaInfo.Track` with a copy of its `AVCodecParameters`, freed by a `Cleaner`, so it outlives the
  demuxer) turns ticks into time (`us`, `ms`), clamped so no crafted timestamp wraps a sum. VP8/VP9 alpha comes from
  the `alpha_mode` tag. `FFPacket` keeps FFmpeg's packet and exact timestamps. ↪ `FFPacket.retain()` to decode one
  twice.
- `FFDecoder` (one track, no clock and no thread of its own). `open(track)` = software into RAM. A `Target(virtual,
  hardware, threads, vulkan)` adds the GPU and leaves the pictures where they were decoded, `Device(ref, filters)` being
  the engine's. `floor(ms)`, from any thread, drops what ends before it, ahead of the GPU transfer.
- Codec selection: hardware order Vulkan on the engine's device or twin (only when `Device.filters()` or the format
  is YUV420P/YUVJ420P/YUV420P10LE), then CUDA, QSV, AMF, OHCODEC, D3D11VA, D3D12VA, VIDEOTOOLBOX, VAAPI, VDPAU, DRM,
  MEDIACODEC, VULKAN (own device, downloads), then software (`libdav1d` > `libaom-av1` for AV1, the bundled natives carry only dav1d). A hwaccel that
  fails its GPU→RAM transfers or runs too slow falls back to software (`codecs.ffmpeg.hardwareAccel` turns it off).
  A device error on a packet does it too: at once, resending what it took, when the device never gave a frame, or after
  `DEVICE_FAIL_LIMIT` in a row. `AVERROR_INVALIDDATA` never counts, a live stream joined between keyframes returns it.
  Seen on an Intel Arc 140V, whose driver refuses the frames of FFmpeg's Vulkan ProRes decoder.
  ⚠ Covers (`MediaInfo.Track.cover()`) and MJPEG streams whose profile is not baseline always decode in software: NVDEC
  and VA-API take baseline JPEG only, yet an FFmpeg without `ffmpeg-mjpeg-hwaccel.patch` hands them progressive frames,
  which fail with AVERROR_EXTERNAL.
- Pictures: `FFFrame` (FFmpeg's memory, read by plane `address`/`stride`, ⚠ a negative stride is stored upside down) and
  `VkFrame` (images on the Vulkan device they were decoded on). Both outlive the decoder and hold native or pool memory
  until `close()`.
  - `VkFrame`: between `lock()` and `unlock()` a reader waits each semaphore and states what it left with `update(...)`.
    `retain()` keeps the images out of the pool until the GPU read them, `fetch()` brings them to RAM.
  - `VkPool` numbers the pools behind `VkFrame.poolId()`, one per `FFDecoder` and per `Placebo`. ⚠ FFmpeg often gives a
    new pool the address of the freed one (measured 2026-12-30), and its Vulkan decoder owns `user_opaque` and `free` of
    the frames context, so never mark a pool there. The current pool is held until the next one, or the comparison by
    address would fail too.
- `Placebo`: `buffer → libplacebo → buffersink` graph on one decoder pool, rebuilt when the pool changes and after a
  seek (`OPTIONS`: HDR tone-mapped to SDR RGBA). A graph that fails gives back its frames as they were decoded.
  ⚠ Deinterlace is off on purpose: it makes `av_buffersink_get_frame` hang on interlaced input.
- `FFResampler`: `frame(...)` (any layout into an 8-bit one, ⚠ HDR is not tone mapped) and `samples(...)` (null gives
  what it still holds). Four channels are quad, as OpenAL expects.
- `FFProbe.probe(URI, headers, abort)` → `MediaInfo` with the bitrates of the main tracks. ⚠ What neither the stream nor
  the file size gives (HLS) is measured by reading some seconds of media over the network.
- `FFCodecs`: codec name ↔ FFmpeg id, what the natives decode, and the software encoders in order of preference (§6.5).

### 6.5 Writing (`Muxer`, `Encoder`, `Encoding`, `Transmuxer`)
- `Encoding` (public record, every setter returns another one, from `DEFAULT`): `quality`, `bitrate`, `audioBitrate`, `fps`, `effort`,
  `hardware`, `lossless`, `alpha`, `repeat`, `metadata`. Unset is -1 for `quality` (`DEFAULT_QUALITY=50`) and `repeat`,
  0 for the rest. `quality` and `bitrate` exclude each other. `Effort` = the x264 preset names, `VERYFAST` by default.
  - ⚠ An unset `repeat` keeps the plays of the source (`CodecsAPI.encode(ImageData)`, transmuxers). `Muxer` and
    `Encoder` turn it into 0 (forever) in their constructors, so a subclass never sees -1.
- `Muxer` (public abstract, synchronized, one calling thread plus `close()`/`abort()` from any): declare with
  `video(...)`, `audio(...)` or `track(source)` (a copy, when `carries` allows), at most one track of each kind, then
  feed `frame`/`samples` (encoded here) or `packet` (never both on one track). Hooks `begin`, `write`, `finish`,
  `discard`, `carries`.
  - With several codecs the first one available that keeps the `alpha`/`lossless` asked for wins. What the file cannot
    honor (depth, HDR, odd sides) goes to `warnings()`.
  - ⚠ An `IllegalArgumentException` of the encoder leaves the muxer usable. Any other failure marks it `failed`:
    `close()` then only drops the file, without throwing again. `close()` without data drops it and throws ISE.
  - ⚠ The encoder of `encoder(track)` belongs to whoever asked for it: it is never closed here.
- `Encoder` (public abstract): `frame`/`samples`, then `packet()` until null, and a null input drains. `timeUs(frame)`
  stamps in microseconds, one frame after the last for `NO_TIME`. ⚠ Negative or non-increasing times are refused. PNG,
  GIF and BCn hold one picture until the next time tells how long it lasts.
- `PartFile` (`common`, the target of every house-made or registered muxer on a `Path`): writes `<file>.part`, opened by
  the first byte. ⚠ `close()` names nothing, only `Muxer.close()` calls `commit()`, so `discard()` closing its stream
  never replaces a good file.
- `PngEncoder` + `PngMuxer` (`png`): RGBA/BGRA/RGB/GRAY 8-bit in, APNG when > 1 picture, frames cropped to the changed
  bounding box, adaptive filters. `effort` = the `Deflater` level (1, 3, 6 at `VERYFAST`, up to 9).
  - ⚠ The first picture settles the layout (one IHDR): RGBA with `alpha(true)`, else color after GRAY or alpha after RGB
    is lost with one WARN, or refused with `lossless`.
  - ⚠ The compressed pictures stay in memory until `finish()` (acTL needs the count), at most `MAX_BYTES` = 512 MiB.
- `GifEncoder` + `GifMuxer` (`gif`): GIF89a written as it comes, a local palette per frame (exact ≤ 256 colours or
  median-cut, Floyd-Steinberg dithering when `quality >= 50`), changed-region frames, 1-bit alpha, delays of 20 ms at
  least with the rounding carried over, NETSCAPE loop when animated and `repeat != 1`. Refuses `lossless` and more than
  65536 plays.
- `BcEncoder` + `DdsMuxer` (`dds`): BC1, BC3 or BC7 through `ISPC`, needs `Ispc.available()`. `effort` picks the BC7
  profile, an opaque picture takes the ones without alpha. Refuses `lossless`, and BC1 with `alpha`.
  - BC7 slices go to the idle shared codec threads. ⚠ Not from a `MIN_PRIORITY` thread, whose work stays on it.
  - The DDS is a DX10 array plus the `WMTC` footer with the delays (ms) when > 1 picture. `DdsMuxer(FileChannel, ...)`
    writes each picture as it comes and the header last, `DdsMuxer(OutputStream, ...)` holds them (≤ 512 MiB).
  - ⚠ `Ispc.available()` is false until `WaterMedia.loaded()`: JavaCPP reads its properties once, and an earlier call
    would leave FFmpeg without its folder.
- ↪ Caps of the three: `Limits.fits` in the encoder (what their own demuxers read back) and `Limits.MAX_FRAMES=4_096` in
  the muxer. Their packets only fit their own muxer, except BCn blocks.
- `FrameTransmuxer` (package-private `Transmuxer`, one side house-made or registered): every track goes through pictures
  and sound, the one behind in time first. Metadata and `repeat` of the source stay unless the caller set them.
  - `run()` once, false when aborted. ⚠ Nothing of the source is read before it. An abort during `muxer.close()` still
    drops the file (`Muxer.cancelled`, asked before the commit).
  - ⚠ Source times below 0 or repeated are moved 1 ms after the last. With an `fps` limit the duration of the source is
    dropped, or the last picture would be too short.
- `FFMuxer(Muldex, Path|OutputStream, Encoding)`: MP4/MOV/MKV/WEBM/OGG/MP3/M4A (`format`, M4A is `ipod`), needs
  `CodecsAPI.ffmpegLoaded()`. Writes `<file>.part` (or a temp file for streams) and moves it on `finish()`, with the
  index of the MP4 family in front. HEVC is tagged `hvc1` there, or Apple players do not open it.
  - `carries` lets MKV copy any codec its muxer names. ⚠ Packets of a house-made format and covers are never copied.
  - A packet made by hand that only states when it shows is held (`REORDER=16`) until the ones around it tell its decode
    time. The decode order always grows, whatever the source says.
- `FFEncoder(Track, Encoding, Muldex)`: one track. `track()` states what it really writes (size, depth, color, config).
  - Video encoders by preference (`FFCodecs.names`): H264 `libx264`→`libopenh264`, HEVC `libx265`→`libkvazaar`, AV1
    `libsvtav1`→`libaom-av1`, VP8 `libvpx`, VP9 `libvpx-vp9`, PRORES `prores_ks`. Audio: `pcm_s16le`, `libopus`, `aac`,
    `libmp3lame`, `flac`. `tune` maps `quality` and `effort` to the scale of each.
  - With `hardware`, the GPU encoders that take system memory frames are tried first (`<codec>_nvenc`, `_qsv`, `_amf`,
    `_videotoolbox`, `_mf`), but not for `lossless` or `alpha`. The first that opens wins. ⚠ No peak bitrate for
    `libsvtav1`, which refuses to open with one next to a bitrate.
  - 4:2:0, 10 bits for a deep or HDR track except in H264 and VP8. Odd sides grow by a pixel, `libkvazaar` ones to a
    multiple of 8. `alpha` lives in ProRes and, outside MP4, in VP8/VP9 (`transparent`).
  - The newest picture packet waits for the next one, which tells how long it lasts.
  - A hole of more than two encoder frames in the sound is written as silence, so what comes after stays in sync. ⚠ Past
    `MAX_SILENCE_SECONDS=600` it is only skipped: a crafted time would fill the disk.
- `FFTransmuxer(Source main, Source sound, Muldex, Encoding, Path file, OutputStream out)` (internal: the app's
  `MediaDownloader`, and `NativeTransmuxer` behind `CodecsAPI`): one media into one file, each track copied or decoded
  and encoded again, `sound` (nullable) from another source. One run per instance, on the calling thread.
  - `video(codecs...)`/`audio(codecs...)`: a source in one of them is copied, any other goes into the first available.
    `dropVideo()`, `dropAudio()`, `progressed(Runnable)` (five calls a second at most), `encoder()`, `warnings()`.
  - A quality, bitrate, `lossless`, lower `fps` or an `alpha` the copy would lose forces an encode. ⚠ Only an `FFTrack`
    is ever copied.
  - `run()` → true when written, false after `abort()`. ⚠ A read error other than the end fails the run, so a cut
    connection never leaves a short file that looks whole. A failed or aborted run leaves no file.
  - The rotation, HDR levels and pixel shape of the source reach an encode too, and its tags when the caller gives none.
    ⚠ A re-encoded VP9 loses its transparency, which FFmpeg's own decoder ignores. Copying keeps it.

## 7. Player API (`api/player`)

### 7.1 `MediaPlayer` (abstract sealed, permits `ServerMediaPlayer`, `FFMediaPlayer`, `TxMediaPlayer`)
- Constructors are package-private: create only through `PlayerAPI`. The MRL constructor checks the client side, a
  non-null MRL, the site lists, a non-null `mrl.source(index)` and at least one engine.
- ⚠ Every concrete constructor ends with `arm()`. The shared `MediaSync` ticker (`TICK_MS=50`, single daemon
  thread) ticks an armed player once it follows a session (`sync(...)`) or runs a `ServerMediaPlayer` clock.
- ⚠ A player owns its engines and `release()` releases them: never share one engine between players (§8.1).
- Status enum `WAITING, LOADING, BUFFERING, PLAYING, PAUSED, STOPPED, ENDED, ERROR`. ⚠ The `PlayerState` status byte
  is the ordinal, so a reorder bumps `PlayerState.VERSION`. `allows(next)` is the one transition map (no self-moves,
  STOPPED allows nothing). Starts, seeks and restarts take their own paths. Terminal: STOPPED, ENDED, ERROR.
- `onStatus(StatusListener)` (`onStatus(player, previous, current)`): delivery is ordered, outside the player locks, on
  the pipeline, caller or ticker thread. ⚠ Listeners are consumed (cleared) on a terminal transition: register again
  from the callback. ⚠ Never call `release()` from a listener.
- Controls (a boolean answers "did this call change this player's own state"): `start()`, `startPaused()` (legal
  from any status, restarts ENDED/STOPPED/ERROR), `pause()`, `resume()`, `pause(boolean)` (latched while LOADING),
  `stop()` (lands STOPPED at time 0, false on a never-started player), `togglePlay()`, `seek(ms)` (clamped, from
  ENDED/STOPPED restarts PAUSED at the target), `seekQuick(ms)`, `skipTime(delta)`, `forward()`/`rewind()` (±5 s, Tx
  1 s), `previousFrame()`/`nextFrame()` (refused while following), `speed(float)` in [-4, 4] but 0 (needs `canSpeed()`,
  a negative one also a source that seeks), `clock(MasterClock)` (§7.4), `repeat(boolean)`, `spatialAudio(SpatialAudio)`.
- Backwards (negative speed): `start()` goes from the end, the playback ENDS at 0 or jumps to the end with `repeat()`.
  Next and previous frame keep the order of the media. Accepted before the source opens: one that cannot (live, a
  still, no known end to start from) plays at 1x with `WARN_PLAYER_REVERSE` (`unreverse()`), as a session that turns live does.
- Setters: `volume(int 0..100)`, `mute(boolean)`, `quality(MediaQuality)` (FF switches hot, Tx on the next start),
  `scale(w, h)` (upload cap per axis, 0 = none), `lod(LodLevel)` (`MAX 100, CLOSE 75, NEAR 50, FAR 25, FAR_AWAY 10`
  %), `displayTime(ms)` (timed still), `tolerance(ms)`, `sync(...)`.
- `release()`: disarms, releases gfx then sfx, idempotent. ⚠ It may block: never from a callback or playback thread.
- Queries: `status()` + `waiting()/loading()/buffering()/paused()/playing()/stopped()/ended()/error()`, `time()`,
  `duration()`, `fps()`, `live()`, `canSeek()`, `canPlay()`, `canSpeed()`, `buffered()`, `width()/height()`
  (uploaded), `sourceWidth()/sourceHeight()` (native), `scaleWidth()/scaleHeight()`, `video()`, `audio()`,
  `audioSource()`, `spatial()`, `spatialAudio()`, `mrl()`, `source()`, `sourceIndex()`, `exception()` (first failure
  of the run), `warnings()` (live list of what did not stop it, emptied by the next run), `clock()`, `repeat()`, `speed()`, `volume()`, `mute()`, `quality()`, `lod()`, `displayTime()`. Sentinels
  `NO_SIZE=0`, `NO_TEXTURE=0L`, `NO_SOURCE=0`, `NO_DURATION=0L`.
  - ⚠ `texture()` (a GL texture name or a `VkImageView` handle, 0 = none) is read fresh on every draw, on the
    render thread.
- Audio: `audioLanguage(String)` (BCP 47, null = no preference and never the system locale, applies at the next
  open), `audioTracks()` (immutable `AudioTrack(track, stream, name, lang)` list, `track` = `AudioTrack.MAIN` (-1)
  or the index in `source().audioTracks()`), `audioTrack()`, `audioTrack(AudioTrack)` (hot switch on FF). Pick
  order: explicit pick > language > original/default > first. `sinks()` and `addSink(ALEngine.Mix)` delegate to a
  spatial `ALEngine`.
- Site lists (owner 2026-11-17): `static checkSite(URI)` judges a link against `player.blacklist` and
  `player.whitelist` by the host it was written with, never by the hosts a platform, playlist or redirect leads to.
  - Callers: `MRL.doLoad` before `PlatformAPI.fetch` (no request reaches a refused site) and the player constructor
    again (the config can change after an MRL resolved), where a refusal calls `MRL.block` and throws
    (`ERR_PLAYER_SITE_BLOCKED`). `PlayerAPI.player` asks first (`refuse(mrl)`) and returns null before it makes engines.
  - `MRL.get` reloads a BLOCKED MRL once the list (or `allowMatureContent`) that blocked it lets it through.
  - The blacklist wins: `BlacklistException` (`ERR_PLAYER_SITE_FORBIDDEN`), then `WhitelistException`
    (`ERR_PLAYER_SITE_NOT_ALLOWED`), both `IOException`s. A list is on with `enable` and something to judge by.
  - `water://global` always passes. `trustLocal` covers the rest of `water://`, `file:` without a host, `localhost`,
    `*.local` and loopback, private and link-local addresses.
  - A site covers its subdomains at a dot boundary, an address only itself and a range (`10.0.0.0/8`, IPv6 too) its addresses. An entry is read like a link, so a
    pasted URL or a port still names its site. `jar:` links are judged by the link they wrap.
  - ⚠ A `file:` path starting with two separators is a Windows share: its server is the host and is judged like any
    other, so the link is never local just for being a `file:`.
  - ⚠ Disguised hosts (an IPv4 as one number, hex, shortened or with leading zeros, a host keeping `@`, `%` or `?`,
    a host that names nothing, `*.ipv6-literal.net`) are forbidden by an active blacklist, never allowed by the
    whitelist and never local, because parsers and network stacks disagree on where they lead.
  - ⚠ Only bracketed literals and validated dotted quads reach `InetAddress`: the check never asks the DNS.
- Follower engine (`sync(PlayerState|ByteBuffer)`, `following()`, `authority()`, `authorityTime()`, `drift()`,
  `tolerance(ms)` default 1 s): the latest snapshot wins (no revision compare). The ticker mirrors the status,
  adopts `repeat` and `speed` before it starts the player (`adopt(...)`: any finite speed, the sound goes quiet when the
  engine cannot), and corrects the time when `|drift| > tolerance`. No rate trimming.
  - `Correction` (also used with a clock of the host, §7.4), measured the way the playback runs: behind, or with a target
    that stands still, `catchUp(...)` to where it is. Ahead of it, `seekTo(...)` to where the session will be when the seek
    lands (the flight of the last timed seek, capped at `LATENCY_MAX_MS` 5 s). ⚠ Both are precise on FF: a keyframe of
    a long group is further than the tolerance and was corrected again every second.
  - Cooldown `SEEK_COOLDOWN_NS` (1 s) counts from the landing of a seek, or from the request until it lands.
  - Hooks (package-private): `catchUp(ms)` and `guide(ms)`, which `FFMediaPlayer` serves without a request when it
    can (§7.5). The third correction in a row (less than `CHAIN_NS` 10 s apart) warns once per player.
  - A BUFFERING session holds the follower like a pause. A dormant follower is started once per dormancy:
    `queueStatus` clears `startIssued`, not a tick, as a short media can play whole between two of them.
    Without repeat it starts only with more left than the tolerance, or than half of a media shorter than it. Live or
    durationless sessions get no time correction. An ERROR player is never restarted.
- Subclass helpers: `launch(paused, seekMs)` (abstract), `holdStatus()`, `tick()`, `queueStatus(prev, next)` +
  `deliverStatus()`, `exception(Throwable)`, `resolveQuality(w, h)`, static `scaled(native, max, percent)`,
  `nowMs()`.

### 7.2 `PlayerAPI` (module with a static API)
- `mrl(String)` (an existing file relative to `WaterMedia.cwd()` → file URI, else `URI.create`), `mrl(URI)`,
  `preload(URI...)`: throw `IllegalStateException` before the load or on a server. A malformed or relative link
  yields an uncached MRL born in ERROR. ⚠ A string resolving to a Windows share (`\\server\share\x`) is never probed
  with the file system (that already connects to its server): it becomes the link `file://server/share/x`.
- `player(MRL, [int sourceIndex,] Supplier<GFXEngine>, Supplier<SFXEngine>)`: null when the source is missing,
  `MediaType.IMAGE` → `TxMediaPlayer` (the sfx supplier is never called), else `FFMediaPlayer` when
  `CodecsAPI.ffmpegLoaded()` or a mod registered a format (`Registry.registered()`, which then only plays those), else null (`ERR_PLAYERAPI_NO_BACKEND`). An `Exception` in construction releases the
  engines and returns null. `serverPlayer()` → `ServerMediaPlayer` (works on servers).
- Engine factories (client only): `glEngine(Thread renderThread, Executor renderEx)` (both null = calling-thread GL),
  `vkEngine(VKContext)`, `jfxEngine(Runnable onFrame)` (throws without JavaFX 13+), `awtEngine(Runnable)`,
  `headlessEngine([boolean preload])`, `alEngine([int buffers][, boolean spatial])`, `jsEngine([int bufferMs])`.
- `start(...)` (client only): `MRL.start()` then `NetworkCache.start(tmp.resolve("cache"))` (a failure is logged).

### 7.3 `MRL`: cached async resolution
- Statuses `FETCHING, LOADED, EXPIRED, ERROR, BLOCKED, FORGOTTEN` (`loaded()`, `failed()`, `regenerable()`,
  `disposable()`). `status()` flips LOADED → EXPIRED lazily after `Platform.Resolution.expires()`.
- Session: one MRL per URI, fixed pool `MRL-Loader` (`min(4, cpus)`), thumbnails on their own (see below). A sweep inside `doLoad()` forgets disposable
  entries once `player.mrlCleanupInterval` minutes passed (no timer: it runs on the next load). `reload()` returns
  the active handle, `subscribe(Consumer<MRL>)` fires once on completion or failure, `await(timeoutMs)` polls.
- `doLoad()`: `MediaPlayer.checkSite(uri)`, then `PlatformAPI.fetch(uri)`. A null answer → direct probe with
  `NetRequest.accept(ACCEPT_MEDIA)`:
  - HTTP ≥ 400 fails and document content types (HTML, CSS, JavaScript, JSON) are rejected.
  - M3U shapes are parsed with `M3UTool`: IPTV → one source per channel, an HLS master → one VIDEO source with its
    `ladder()` and `audioTracks()` (expires after `MASTER_TTL`, 30 min), any other HLS → one VIDEO source with the link.
  - Otherwise one source typed by `MediaType.of(contentType)` → `CodecsAPI.sniff(stream)` → `MediaType.ofExtension`.
  - Qualities are bucketed per `MediaQuality.of(width, height)`, one URL per bucket.
  - `MatureContentException`, `WhitelistException` and `BlacklistException` → BLOCKED, any other Throwable → ERROR.
- `MRL.Source(type, thumbnail, metadata, headers (frozen), qualities, audioTracks, subtitleTracks)`:
  `uri(MediaQuality)` (closest bucket), `qualityOf(URI)`. Accessors `uri()`, `status()`, `exception()`, `sources()`,
  `sourceCount()`, `source(int)`, `sourceByType(MediaType)`, `sourcesByType(MediaType)`.
- Virtual thumbnails (`Thumbnails`, package-private): a VIDEO or AUDIO source without a thumbnail of its platform gets
  `water://virtual/<sha256 of the MRL link>-<source index>-thumbnail`, when FFmpeg is loaded or its first bytes name a
  registered format. UNKNOWN sources (the channels of an IPTV list) get none: opening each would spend their provider's connections.
  - Nothing is taken until somebody asks: the address opens like any link, as an MRL that loads on the `Thumbnails` pool
    (`THREADS=2`) and waits for its origin through `subscribe`, never on a thread.
  - `generate(...)`: the cover of a song, else the picture at 10% of the media (its start when live), a keyframe alone
    first, on one CPU thread. Upright, at most 640x360, kept as PNG. `LIMIT_MS=15 s` in all, cut by `Thumbnails-Timer`.
  - Kept until the origin expires, else 7 days (10 minutes when live), in `NetworkCache` under `player.tx.cache` or in memory
    (`MEMORY_LIMIT=64`) when it is off or the server says `no-store`. The size and date of a local file retire it.
  - ⚠ The site lists judge the site of the origin, which is all that is stored of its link: the rest may carry a token.
  - ⚠ Without its origin in the session only a kept picture opens (`ERR_THUMBNAIL_ORPHAN`): never save the address, ask the source.

### 7.4 Clocks and synchronization
- `MasterClock` (public abstract: `timeMs()`, `speed()`, and `seek`, `pause`, `speed` orders that refuse by default): where a
  player reads its time from, set with `MediaPlayer.clock(MasterClock)` (null = its own). `DefaultClock` (final) is the one every
  player starts with, a face over its player that belongs to one at a time. `SimpleClock(LongSupplier, FloatSupplier)` only reads.
  - Any other clock belongs to the host and governs a source that seeks and has a duration: speed 0 holds, a difference past the tolerance
    is a seek, `repeat()` wraps its time, and out of the media the picture at that end stays without ENDED. The rest only take the pause.
  - No speed limit: past ±4x the sound is neither decoded nor heard. While it is held the picture follows to one frame, once
    per place, so a timeline scrubbed in pause updates.
  - Controls ask it first, and only for what changes something. ⚠ It is called from any thread, the render one included, with no
    player lock held. A failure leaves the last answer in charge (`WARN_PLAYER_CLOCK`).
  - ⚠ A session and a clock of the host exclude each other: `sync` throws `ERR_PLAYER_SYNC_CLOCK`, `clock` returns false.
- `PlaybackClock` (package-private, one per `FFMediaPlayer`, which moves it to the clock of the host with `follow(sec)`):
  ffplay-style pts drift, `time()`/`timeMs()` lock-free. A negative speed runs it backwards, and ENDED then rests at 0.
  - ⚠ Its state is one record (`Beat`) in one volatile field, and so is `ServerMediaPlayer.Segment`: apart, a reader paired a new
    field with an old one and saw the time jump by seconds.
  - ⚠ It never starts on its own: a start, a seek or a rebuffer leaves it BUFFERING, frozen where it resumes, until
    the player calls `land(ptsSec, epoch)` with the frames every stream has (→ PLAYING, or PAUSED when the pause
    intent is latched). A clock paused before it landed resumes into BUFFERING, never into PLAYING without frames.
  - `requestSeek(ms, precise, ahead)` opens a new epoch and freezes at the target. `consumeSeek()` → `Seek(targetMs,
    precise, ahead, epoch)`. `update(ptsSec, epoch)` only corrects a PLAYING clock with a frame of the current epoch.
  - `transition`/`exchange` accept only `Status.allows(next)` moves. `start(atSec)`, `reload()`, `requestSeek`, `land`,
    `halt()` and `reset()` own the rest.
  - `heldMs()` and `reread()` (a holding clock requests a precise seek to its frozen position, PAUSED → BUFFERING
    without a PLAYING in between).
- `ServerMediaPlayer` (`PlayerAPI.serverPlayer()`): a pure `System.nanoTime` clock, no engines, allowed on servers.
  - `syncDuration(ms)` (the first non-zero report wins for the lifetime), `syncTime(ms)`, `live(boolean)`,
    `snapshot()` → `PlayerState`, `revision()` (bumped by every clock mutation, never by `volume`/`mute`).
  - Held while `duration <= 0 && !live`. Non-repeat → ENDED at the duration (at 0 backwards), repeat wraps. A live session never
    ends or wraps, and `live(true)` turns a negative speed to 1x. Without a duration `start()` backwards is refused. Fed
    snapshots (`sync`), it mirrors them. It takes no `clock(...)`.
- `MediaPlayer.PlayerState(revision, status, time, duration, speed, repeat, live)` nested record: `BYTES=27`
  big-endian wire form (`VERSION=3`), `toBytes()`, `read(ByteBuffer)` (IAE on malformed, position advanced only
  after a full parse). `speed` is any finite value but 0. ⚠ A client before 3.0.5 rejects one out of (0, 4].
- Host contract: the transport is the host's. Poll `revision()` each server tick and send `snapshot()` when it moved
  (and to a joiner), feed `MediaPlayer.sync(...)` on the client, report the duration once from a client that opened
  the source.

### 7.5 `FFMediaPlayer`: audio/video/live through `Pipeline`
- `launch` (under `lifecycleLock`) starts one `FFThread-<n>-lifecycle` run: `clock.reset()`, LOADING, `open()`
  (`new Pipeline(...)` into the field `decoder`, `decoder.start()`, back once the source opened), then the consumption
  loop. The seek pending so far is its first generation, so a restart or a quality switch never reads from the beginning first.
- `Pipeline` (package-private, one per run, knows no clock): opens the inputs over the codecs API (§6) and decodes them. `FFMediaPlayer`
  drives it and implements its `Host` as `Callbacks`. An input is an `FFDemuxer`, or a registered format whole in memory
  (`codecs.maxRegisteredSourceSize`), found by its signature and only while a mod registered one it can open (`Registry.signature()`).
  - ⚠ That is one more request per HTTP input before FFmpeg opens it. It reads no more than the longest signature, because an endless source may send
    little else, and waits in `NetworkCache.head(...)`, which the interrupt of `abort()` cuts: a socket read on the reader itself ignores it.
  - Threads: a reader per input (the main one and a separate audio `Track`) and a decoder per track, alive until `stop()`.
    ⚠ Each input has its own reader so a slow or blocked one never starves the other (waterframes#313).
  - Picks at the open: audio is the picked origin, else (`AUTO`) the separate track whose `lang` best matches the language, else track 0
    (the platform's original), else the main input, which also covers a track that fails to open. `match(preference, tag)` compares BCP 47
    and ISO 639-2 (2 same tag, 1 same language). The cover is the picture only when there is nothing else (a song shows it on purpose).
    ⚠ `select(...)` leaves out every track nobody decodes, so an HLS master stops fetching the other renditions. Nothing to decode →
    `ERR_PIPELINE_NOTHING`.
  - `control` monitor: `seek(targetMs, precise, backward)` (any thread) opens generation + 1 and cuts a blocked read short,
    `floor(generation, ms)` drops what ends before it, before it leaves the GPU, `hold(boolean)` parks the readers of a paused player.
    What an older generation left is dropped wherever it is found.
  - Readers stop at `READ_AHEAD_MS=20 s` in more than 25 packets, or at 16 MiB of video or 8 MiB of audio. ⚠ `sparse`: a track of a shared
    input that stays empty while its sibling has enough (cover art, a late track) is not coming, so nobody waits for it.
  - The end of an input is a mark in its queue, and the reader parks until a seek. ⚠ A read an abort or a newer seek cut short is no end.
  - ⚠ A source that cannot go back answers false to a seek past 0: `restart(input)` opens it again and the floor drops up to the target.
  - ⚠ A codec that drained takes nothing until a `flush()`, whatever failed in between: without it every later packet throws.
- `PacketQueue`: `put` owns what it takes and never waits (the reader asks first), `take()` blocks. ⚠ `byteSize()` charges `ENTRY_BYTES` = 256
  per packet, which is what bounds a flood of empty ones (several GB of native memory from a small file without it).
- `FrameQueue<T>`: 3 pictures or 9 blocks of sound, `put` blocks while full. ⚠ It owns its frames: `next()` closes the head, so nothing of a slot
  is read after it.
- Seeks: `consumeSeek()` → `decoder.seek` (floor at the target when precise). An `ahead` seek (a follower `catchUp`,
  `nextFrame()`) within `CATCH_UP_MS=3 s` that `decoder.covers(target)` only raises `decoder.floor(target)` with no
  request, unless the engine already took sound past the target, which the flush loses. Either way `sfx.flush()` and the
  run is unsettled.
- Landing (while unsettled): it waits until every stream still coming has a frame and its cushion. Start = the later
  of the first picture and the first audible sound, what a stream has before it goes through the floor. Then
  `clock.land(start, epoch)` and the sfx plays.
  - ⚠ From the beginning (a run opened at 0, a seek to 0, a repeat) the start is the earlier one and nothing is
    dropped, so a stream that starts late joins when it starts. So is it when they start over `JOIN_MS=500` apart.
  - A follower `guide` past the seek target, within `GUIDE_RANGE_MS=10 s` of it, raises the floor to where the
    session is, so the seek lands on the session. ⚠ A decoder slower than the session never gets there: it stays BUFFERING.
- Playing: `drainAudio` (`sfx.upload`, clock = audible position `pts + duration - sfx.pendingMs()`), one video frame
  per iteration (a frame later than `skipThresholdMs` raises the floor to the clock,
  but one that lasts until after the clock with none due behind it shows however late it came, and never moves the clock). Video drives the clock only
  without audio. A picture shows up to `EARLY_MS=40` early. Sound the engine cannot play at this speed (`silent`) is not
  decoded (`decoder.mute(ms)`) and never reaches it.
- Backwards: a codec only goes forward, so a reader takes the span of packets before the last one (`PacketQueue.Span`, at least
  `SPAN_MS=2 s`, from a keyframe) and its decoder gives the frames from the last to the first while the ones after them show.
  - ⚠ The frames carry their time negated (`a..b` plays from `1-b` to `1-a`), and so does every time compared with them (`at(ms)`,
    `reversed`, floors included). `clock` and the public API always hold media time.
  - Pictures: in parts of `KEPT_BYTES=128 MiB`, the last one first, each from its keyframe, so a long group decodes its first pictures
    several times. One part shows while the next decodes. ⚠ They are copied to RAM already scaled (`Callbacks.keep` into `FramePool`,
    native memory), never kept as decoder frames: its pool would run out. A group over `SPAN_BYTES=64 MiB` only plays its start (kept on purpose).
  - ⚠ The clock reaches the decoder on every pass (`decoder.floor`): a part aimed at where the clock was arrives late whole. After a late one
    `aim(...)` starts where the clock will be, and two in a row keep one picture of every two (up to `MAX_STEP=8`).
    A part the clock passed whole while it decodes is left there.
  - Sound: parts of 2 s decoded from `SOUND_MARGIN_MS=250` before, reversed by sample frame. ⚠ Parts join on the exact sample of a block, and spans
    start on whole seconds, or raw sound clicks. The engine plays at the absolute speed.
  - ⚠ A track with nothing near is told by how far its reader got (`videoReadMs`, `audioReadMs`), reset by the seek itself: waiting for a sound
    that ended earlier filled the picture queue and locked both.
  - A change of direction is a seek to where the clock is, or to the other end when the run has not landed yet (`starting`).
- Clock of the host (§7.4), read once per pass in `followHost(...)`: what is heard over `SOUND_DRIFT_MS=80` from it starts over, never the clock.
  - Past ±4x a decoder too slow for a group only gives its keyframe (`decoder.rush(ms)`), and `unrush` reads again once it slows down (`leapt()`).
  - Past the end a running one plays out the last second. ⚠ A held one gets the last picture by a seek backwards from the end
    (`resting`), because the picture may end before the duration.
  - ⚠ There the clock stands, so sound later than the end is dropped (`over()`): left in the queue the media was never over.
- Video upload: Vulkan frames are sampled in place when `VKEngine.samples(frame)`, native planes go through
  `gfx.upload(planes, strides)`, or `sws_scale` converts (native output if supported, else BGRA). `gfx.format(...)`
  is issued again only on a format, bits, size or colour change, a refusal latches `uploadRefused`.
- Buffering, decided by the least buffered stream (never a seek, both streams wait): a stream with nothing queued while
  more is due for `STARVED_MS=300` rebuffers with a cushion of `CUSHION_MS=1 s` (2 s when another rebuffer happened in
  the last 30 s). A picture with packets but no frame for `BEHIND_MS=3 s` rebuffers with no cushion. ⚠ The sound never
  runs on over a frozen picture.
- End: a video stream that drained with zero decoded frames → ERROR (`ERR_FFPLAYER_NO_FRAMES`), stills honour
  `displayTime` (at 1x, never backwards), `repeat()` seeks to 0, or to the duration backwards when it is known, else ENDED. ⚠ `decoder.ended()` is read before the frame heads, because a
  decoder pushes its last frames before it says it is done.
- `quality(q)` or `audioTrack(AudioTrack)` on a live run → `switchSource()` (rebuilds the pipeline, VOD seeks back,
  LIVE restarts at the edge, as does a source that played backwards until its probe said it was live). `audioPick` survives quality switches and restarts.
- `pause(false)` after a hold of `REREAD_HOLD_MS` (10 s) or more on an HLS decoder that can seek resumes through
  `clock.reread()`, which reopens the segment and lands on the paused frame. ⚠ Without it a segment served 200
  chunked without ranges (as YouTube's) and cut while paused loses its rest plus the next segment (watermedia#275).
  An RTSP input held that long goes through `switchSource()` instead: nobody answered its server, which closed the session.
- `Callbacks` (`Pipeline.Host`): `cached(uri)` → `NetworkCache.readFile` (under `codecs.ffmpeg.cache` and
  `cacheMaxResponse`), `vulkan(codecId)` → the `VKEngine` decode device, `audio(...)` negotiates channels and type
  with the `SFXEngine` (exact → closest, type kept if supported, else S16), `opened`, `failed` → ERROR.
- `release()`: throws `IllegalStateException` from the lifecycle or decoder threads, delivers STOPPED last.
  `hwAccel()` is its only public extra. `live()` = the HLS probe result, else "opened with unknown duration".

### 7.6 `TxMediaPlayer`: still and animated images (no audio)
- `prepare(serial)` on the shared `TxPlayer-SingleFrame` pool: `TextureCache.open` (at `LodLevel.MAX`), else `fetch()`
  (`NetworkCache.read`, the whole file in RAM, cap `codecs.maxImageSourceSize` MB, `player.watertx.cache`) and
  `open(source)` (`CodecsAPI.demuxer`, resampled to BGRA when the engine declines the layout). A DDS goes to the GPU as
  its blocks (`CodecsAPI.decode`), and one without delays is a still. Then `applyTarget()` (`scaled(source, scale, lod)`),
  `gfx.format(...)` and one of three modes:
  1. Still → one upload. `displayTime(ms)` arms a passive clock that ends in ENDED, never loops.
  2. Frame textures when `1 < frameCount ≤ MAX_FRAME_TEXTURES=256`, `gfx.preload()` and the frames at the target size
     (4 bytes per pixel, or what blocks weigh) fit in `player.watertx.texturesBudget` MB → decoded at that size,
     `gfx.preload(frames)`, a passive clock read from the monotonic `nowMs()`. `texture()` picks the frame, ⚠ so the
     engine's frame and `fps()` follow only drawn frames, and `within()` folds the laps nobody looked at when the clock
     is paused or turned.
  3. Streaming (`TxPlayer-Stream` thread): a prefetch queue (at most `PREFETCH_MAX=6` frames within
     `PREFETCH_BUDGET_BYTES=64 MiB`, frames recycled through `Demuxer.frame(Frame)`), decode permits shared across
     players (`DECODE_PERMITS`), hot `scale`/`lod`, frame stepping while paused. Seek and repeat go through
     `Demuxer.seek`, or `reopen` when the source cannot. A frame count nobody states is found by decoding two frames.
- Backwards (`speed < 0`): mode 2 walks its clock the other way. Mode 3 hands the demuxer to `Rewind`, a second
  `TxPlayer-Stream` thread that decodes spans forward and queues them from the last frame to the first, with negated
  times as `Pipeline` does (`REWIND_BUDGET_BYTES=64 MiB`, `REWIND_MAX=256` frames).
  - ⚠ While `rewind != null` it owns `full`, `scaler` and the target size: `turnForward` takes them back, and only a
    seek may follow. `Rewind.close()` interrupts its thread, so whatever it reads has to survive an interrupt.
  - A still or an animation of unknown length calls `unreverse()` once loaded (1x with a warning).
- Host clock (`Host`, §7.4): modes 1 and 2 read it in `poll()` on whoever asks, mode 3 in `followHost()`. ⚠ A still only
  takes the pause from it: its display time runs at `ownSpeed()` and ends.
  - `governed` (length known, can seek) lets it decide the time, and it never ends the animation. `Correction` seeks past
    the tolerance, or at any distance when `lost` (nothing left to show there). A held clock pins the very frame.
- `TextureCache` (package-private): images kept in `NetworkCache` as the BCn blocks of the GPU (owner: BC7, else BC1
  opaque or BC3 transparent, `player.watertx.cacheCodec`). The first open shows the original and `make(...)` encodes on
  the one `TextureCache` thread (`MIN_PRIORITY`), the next one plays `Textures`, a `Demuxer` that reads its file frame by
  frame.
  - Kept: from 4 MiB of BGRA over all the frames, up to 128 MiB (owner) and `player.cacheBudget`, a known frame count, a
    local file or a stored HTTP body (never `no-store` nor `virtual`), an engine that supports the codec, and ISPC.
  - Key = the body (`NetworkCache.stamp`, or the date and size of a file), the `scale` limits, the codecs and the decoder
    settings. ⚠ Bump `VERSION` when what is written changes.
  - One job per key, stopped when the last player that wants it closes its handle (`making`). It decodes the file again, as
    the frames of a player come skipped or scaled, and at most 64 MiB of files wait.
  - ⚠ Blocks do not scale: another `scale` or LOD while streaming leaves them (`leave`). A file that stops reading is
    dropped and the original goes on from the same place, once per run (`original`).
  - ⚠ `Textures` reads through a `FileChannel`, never a mapping (Windows could not evict it), and reopens it after an
    interrupt, which closes the channel.
- Locks: `signals` (status writes, triggers), `clock` (passive clock pair, order `clock` → `signals`), `releaseLock`.
  `lifecycleSerial` makes stale passes unable to publish status.
  ⚠ `currentDelayMs` is written before `time`, so whoever sees the new time steps by the new delay.
- `canSeek()` = `playable && animated`. `duration()` = the known duration (a timed still reports its `displayTime`).
  `stop()` keeps the texture. `release()` throws from its own threads and after a 5 s wait for the image preparation.

### 7.7 `NetworkCache` (package-private, lives in `api/player`)
- `start(Path dir)`: loads `index.dat` (`VERSION=5`), one startup sweep deletes `*.part` and unindexed `wm_*.tmp`
  older than `SWEEP_GRACE_MS=60_000` (⚠ no periodic timer, younger ones may belong to another process).
- `read(uri, headers, accept, maxBytes, enabled)` → `CachedBytes(bytes, contentType, cached, expiresAt)`.
  `readFile(...)` → `CachedFile(path, cached, contentType)` or null for playlists, non-HTTP, uncacheable headers or
  a disabled cache. A bounded fetch fails (the caller then streams directly) without `Content-Length`, over
  `maxBytes`, on ICY streams or on a body shorter than its length. The first two and ICY are remembered (`refused`, the
  last 256) and answer null without another request until the limit grows.
- `head(uri, headers, bytes)`: the start of an HTTP body on a worker, never stored, empty on an error status. An interrupt ends the wait at once and the
  worker lets the connection go by itself, at the latest on its read timeout.
- What WaterMedia makes itself (thumbnails, `TextureCache`) lives in the same store under a `water://` key: `make(key,
  bytes, expiresAt)` / `made(key)`, or `part()` → `make(key, part, expiresAt)` / `madeFile(key)` for a large body, and
  `drop(key)`. ⚠ A `part` that `make` refuses is the caller's to delete.
  - `stamp(uri, headers, accept)` → `Stamp(name, size, expiresAt)` names the stored body, null without one. ⚠ The name
    holds the date of the file: two bodies of one address may share size and expiry.
  - ⚠ `commit` always replaces the body of a key in one move, also at the same size.
- Key = SHA-256 of the URI + header lines + `Accept`. Expiry from `Cache-Control`/`Pragma`/`Expires`, else `DEFAULT_TTL_MS=7
  days`. Access-ordered LRU evicted to `player.cacheBudget` MB after each write. The index is rewritten atomically
  on every mutation. Store failures never fail the download (`writeWarned` once).
- Transfers run on the cached pool `MediaCache` and callers wait with an interruptible `future.get()`. In-flight
  downloads are shared per key. ⚠ Never abort a transfer with `NetRequest.close()` or `disconnect()` (it waits on the
  stream lock the worker's read holds and can turn the cut into a clean EOF): an unshared transfer is aborted by
  interrupting its worker, a shared one never aborts because it fills the cache for others.

## 8. Engines (`api/player`)

### 8.1 `GFXEngine` (abstract sealed, permits `VKEngine`, `GLEngine`, `HeadlessGFXEngine`, `SWEngine`)
- State (volatile): `format`, `width`, `height`, `bits`, `color`, `released`, `framed`. `SENTINEL_TEXTURE=-1L` for
  backends without a handle. Public: `width()`, `height()`, `format()`, `bits()`, `released()`, `texture()`,
  `supports(PixelFormat[, int bits])` (default: raw formats at 8/10/12/16/32 bits. BC1, BC3 and BC7 only on `GLEngine` and `VKEngine`, whose
  device decides, and there is no software decoder for them),
  `preload()`, `release()` (final, test-and-set then `destroy()` once).
- Package-private driver API (single producer thread): final `format(fmt, w, h[, bits[, Colorimetry]])` → hook
  `apply(...)`, final `upload(ByteBuffer[] planes, int[] strides)` (direct buffers, strides in bytes, 0 = tight,
  planes stay valid until the second later upload returns) → hook `push`, `preload(ByteBuffer[])`, `frame(int)`,
  `alignment()`, `release(ByteBuffer)`. Statics `minBytes(stride, rowBytes, rows)`, `bitScale(bits)`,
  `constants(Colorimetry, ...)` (§8.4).
- ⚠ Order: `format` before the first `upload` and on every layout change, `preload(frames)` after `format`. `format`
  resets the layout, so issue it only on a layout change: SW engines show nothing until the next upload, GL and VK
  keep showing the last frame (GL drops its preloaded frame textures). Always handle a `format()` that returns
  false, and `push` never throws.
- ⚠ One GFX and one SFX engine per player, built by the suppliers of `PlayerAPI.player` and released by
  `MediaPlayer.release()`: never share an engine between players. Shared by design: `VKEngine.Kit` per `VkDevice`,
  `GLEngine.Kit` per context and `GLEngine.Hub` per render thread.
- ⚠ Sealed with package-private hooks: hosts cannot implement custom engines, and every factory enforces the client
  side. ↪ New engine: a `PlayerAPI` factory, a `permits` entry and the hooks `apply`, `push` and `destroy`.

### 8.2 `GLEngine` (`PlayerAPI.glEngine(renderThread, renderEx)`)
- ⚠ The executor must run on `renderThread` and be pumped every frame, including once after `release()`. Without a
  thread contract the calling thread must own the GL context. Programs belong to the context current at the first
  conversion layout: never move an engine between contexts.
- Upload path with a render thread: the producer `push` copies the planes into a persistent mapped ring
  (`RING_SLOTS=4`, `ARB_buffer_storage`) or snapshots client buffers, stores the latest-wins `pending` and calls
  `Hub.schedule(this)` (one `Hub` per render thread posts a single `drainAll` task per frame, on the executor of the
  engine that asks, so one with a wrong executor only fails itself). Render thread:
  `Env.save` → `renderSubmission` (texture sub-uploads) → `convertToRGBA()` (fullscreen quad into the RGBA8
  `managedTexture` through the per-context `Kit` program) → `Env.restore()` → `sweepOrphans()`.
- Without a thread contract (both nulls), or with the producer on `renderThread`, `push` renders at once through
  `NUM_PBOS=2` PBOs (no `pending`, no `Hub`, no ring).
- `Env` saves and restores exactly the GL state the engine touches, so host state caches stay truthful. ⚠ It asks for
  `GL.getCapabilities()` before any GL call: without a context that throws ISE, where a GL call would abort the JVM.
- Conversion kinds and shaders (`opengl/`): GRAY → `gray.frag`, NV12/NV21 → `nv.frag`, YUV420P/422P/444P →
  `yuv3.frag`, YUVA* → `yuva.frag`, YUYV/UYVY → `yuyv.frag` (`texelFetch` pairs). BGRA/RGBA/RGB upload directly.
  Uniform scheme `plane0..3`, `bitScale`, `uvSwap`, `outputWidth`, `colorimetry[4]`. A compile failure marks the kind
  in `Kit.failKinds`, `supports()` turns false and the producer converts to BGRA first.
- `supports`: BGRA/YUYV/UYVY at 8 bits only, RGB/RGBA at 8 or 16, BC1/BC3 with S3TC, BC7 with BPTC (macOS lacks it), every
  other raw format at any depth the base accepts.
  - ⚠ Blocks are declined until `probe()` runs on the render thread: at once when the engine is created there, else on
    its next tick. It writes `bptc` before `s3tc`, so ask for BC1 first and whoever sees it already knows about BC7.
- Frame-texture fast path: `preload()` is always true. `preload(ByteBuffer[])` (direct BGRA/RGBA/RGB/BCn only) uploads
  one texture per frame (one render task per frame from an off-thread caller, all at once on the render thread),
  `frame(i)` selects and `texture()` returns it. The VRAM budget check is in `TxMediaPlayer`.
- Deletion of exposed textures: `orphanTexture` zero-sizes the storage and queues the name in `ORPHANS`,
  `sweepOrphans` deletes the names bound on no unit (first 32 units). `GL_CHECKS = -Dwatermedia.glchecks` enables
  `glGetError` on the hot path.

### 8.3 `VKEngine` + `VKContext` (`PlayerAPI.vkEngine(VKContext)`)
- `VKContext` (public interface the host implements, `VulkanRenderBackend` is the reference): `vkInstance()`,
  `physicalDevice()`, `vkDevice()`, `queue()` + `queueFamily()`, `queueLock()`, `memoryProperties()`,
  `hostImportSupported()`, `minImportedHostPointerAlignment()`, `ycbcrSampler()`, `textureCompressionBC()` (default
  false = no BCn), `retire(Runnable)`, `deviceInfo()` (default null = no Vulkan Video) →
  `DeviceInfo(VkPhysicalDeviceFeatures2 features, List<String> instanceExtensions, deviceExtensions, int[] queueCounts)`.
  - ⚠ `queueLock()` is held by the engine around its submits and fence resets on the host queue and the fence poll
    of `texture()`: the host holds it for its own submits and presents.
  - ⚠ `retire(Runnable)`: the host runs the destroys after its in-flight frames and drains them at device teardown.
  - ⚠ With `deviceInfo()` (decoding on the host device) `queue()` must be the last queue created in its family, and
    the `features` chain must stay allocated.
- Host rules: release every player before destroying the device or instance (twin included), never touch FFmpeg's
  queues, never `vkDeviceWaitIdle` while players exist (use `vkQueueWaitIdle(queue)` under `queueLock`).
- Engine: `SLOTS=3` round-robin slots, each with a fence, command buffer, descriptor set, output image (RGBA, or the
  layout of a passthrough) and view. `texture()` (render thread, under `queueLock`) returns the newest completed
  slot's `VkImageView`, and the old view stays exposed until a new layout completes. `WAIT_TIMEOUT_NS=5 s` guards a
  wedged GPU (`failed` parks the engine and a release then leaks its objects with an ERROR).
- Upload routes chosen in `apply`:
  - Passthrough: BGRA, RGBA and the blocks of BC1/BC3/BC7 are copied into the output image as they are.
  - Compute conversion (`vulkan/convert.comp`, modes `MODE_GRAY=0, NV12=1, NV21=2, YUV3=3, YUVA=4, YUYV=5, UYVY=6,
    RGBA=7`, push block `PUSH_BYTES=96`).
  - YCbCr sampler conversion (`vulkan/ycbcr.comp`): only 8-bit NV12/YUV420P/422P/444P, SDR, not wide, with the
    right format features and even sizes where the subsampling needs them.
  - Planes arrive by zero-copy host-pointer import (`VK_EXT_external_memory_host`, buffer address and capacity
    multiples of `minAlign`) or by per-slot persistent staging buffers.
  - `importCache` keys the imports by base address and holds each buffer, so the garbage collector never frees one in
    use. ⚠ Native memory (`memAlignedAlloc`) needs `release(ByteBuffer)` before it is freed. Past `MAX_IMPORTS =
    (SLOTS + 1) * MAX_PLANES` the least recently used import goes. ⚠ That is exactly what `FFMediaPlayer` rotates
    with four planes: raise `PLANE_POOL_SETS` and every YUVA frame is imported again.
- `supports`: `RGB`, BC2 and BC5 never, BC1/BC3/BC7 with `textureCompressionBC()`, BGRA/RGBA/YUYV/UYVY at 8 bits only,
  others need SAMPLED+FILTER_LINEAR+TRANSFER_DST on the R/RG plane format. `convertBroken` (a shaderc failure) → only
  BGRA/RGBA and the blocks for the whole process.
- Hardware decode: `hwDevice(codecId)` (H264/HEVC/AV1, needs `CodecsAPI.vulkanDecode()`) builds once per `Kit` an
  FFmpeg Vulkan device context:
  - Route A "this device" when the host lends spare queues (own family minus its last queue, compute + transfer +
    decode operations, Vulkan 1.3, `timelineSemaphore` + `synchronization2`, `VK_KHR_video_decode_queue`).
  - Route B "twin" device on the same GPU (external memory and semaphore extensions). Twin frames are imported per
    decoder image through opaque handles. A failed twin step sets `twinBroken`: the engine never samples from the twin
    again, and the frame it held waits for a fence of the twin.
  - `placebo()`: the decoding device has the filter features (`hostQueryReset`, `runtimeDescriptorArray`,
    `shaderStorageImageArrayNonUniformIndexing`, `maintenance4`), a free graphics queue, and the natives have
    `libplacebo`.
  - `samples(VkFrame)` / `upload(VkFrame)` follow the `hwcontext_vulkan.h` protocol (`VkFrame.lock`, timeline
    semaphores, `VkFrame.update`, `unlock`). Frames the engine cannot sample are downloaded by the player.
  - A slot holds the frame it reads (`Slot.held`) until its fences signal: `recycle` (next use of the slot) and
    `waitAllIdle` give it back to the decoder's pool.
  - The engine references one pool at a time (`framesRef`, `framesPool`). A refused one is let go and stays refused by
    its number (`refusedPool`), checked and logged once. ⚠ Tell pools apart by `VkFrame.poolId()` (§6.4), never by
    address.
  - ⚠ The FFmpeg Vulkan bindings (`AVVulkanDeviceContext`, `AVVulkanFramesContext`, `AVVkFrame`, `av_vk_*`) live in
    `natives.ffmpeg.avutil` and `global.avutil`: no `avutil_vulkan` class exists.
- `Kit` (per `VkDevice`, refcounted): sampler, descriptor and pipeline layouts, lazily built compute pipelines,
  `ycbcrs` map, `formatFeatures` cache, `hwDevice`/`decodeOps`/`twin`. SPIR-V is compiled once per process with
  shaderc from `IOTool.shader(name)`. ⚠ Not implemented: the `preload`/`frame` fast path, so every animation streams.

### 8.4 Software and headless engines
- `SWEngine` (sealed, permits `AWTEngine`, `JFXEngine`): accepts only BGRA/RGBA 8-bit (the producer converts the
  rest), one direct BGRA surface reallocated per `apply`, `push` copies rows (RGBA swizzled) then `present()` and
  `onFrame` on the producer thread. `AWTEngine.image()` → `BufferedImage TYPE_INT_ARGB` (replaced on resize,
  ⚠ unsynchronized with the EDT). `JFXEngine.image()` → `Image` (a `WritableImage` over a `PixelBuffer`,
  premultiplied in place with `DataTool.premultiply`, `Platform.runLater(updateBuffer)`), `repaint()`.
- `HeadlessGFXEngine` (`PlayerAPI.headlessEngine([preload])`): records `uploadCount()`, `activeFrame()`,
  `preloadedFrames()`, `lastUpload()` (aliases the producer buffer). The inherited `texture()` returns the sentinel
  after the first upload or an accepted `preload(frames)` (only with `preload` true).
- `Colorimetry(Matrix matrix, boolean full, boolean cositedX, boolean cositedY, Transfer transfer, boolean wide)`
  (public record in `api/util`): `Matrix {BT601, BT709, BT2020, RGB}`, `Transfer {SDR, PQ, HLG}`, `SRGB`, `BT709`,
  `guess(format, w, h)` (`SRGB` for RGB, RGBA, BGRA and BCn, else BT.709 when `w ≥ 1280 || h > 576`, BT.601 below).
  `GFXEngine.constants(color, format, w, h, bits)` → 16 floats (range, matrix, chroma siting, transfer/wide) consumed
  by `colorimetry.glsl` (`ycbcr()`, `display()`: PQ/HLG → linear with SDR white 203 nits, BT.2020→709, a highlight
  knee from 0.75 to a 1000-nit peak, BT.1886 re-encode).

### 8.5 Audio engines
- `SFXEngine` (abstract sealed, permits `ALEngine`, `JSEngine`): `MIN/MAX_SAMPLE_RATE_HZ 4_000/384_000`, records
  `ChannelSupport(channels, Set<SampleType>)` and `SpatialAudio(x, y, z, referenceDistance, maxDistance, rolloff,
  auxOnly, Environment)` with `Environment.process(source, audio)` / `reset(source)` (host sound thread).
  - Public: `supportedChannels()`, `supportedTypes()`, `channelSupport(int)`, `closestChannelSupport(int)`,
    `source()`, `spatial()`, `spatialAudio([SpatialAudio])`, `sampleType()`, `channels()`, `sampleRate()`, `speed()`,
    `volume()`, `canSpeed()`, `released()`, `release()` (a `destroy()` that throws reverts the flag, so a release on
    the wrong OpenAL context can retry).
  - Driver API: final `format(type, channels, rate)`, `pause()`, `play()`, `speed(float)`, `volume(float)`, final
    `upload(ByteBuffer)` (direct, nonempty, whole frames: false when released or unconfigured, IAE
    `ERR_SFX_AUDIO_DATA` for a bad chunk, then false when the queue is full), `flush()`, `pendingMs()` (audible
    position = last pts + duration − pending).
- `ALEngine(buffers=DEFAULT_BUFFER_COUNT=8, spatial)`: needs the host's OpenAL context current on every mutating call
  (`ALC_EXT_thread_local_context` honoured). AL errors throw `IllegalStateException`. No device reload or listener
  API. Every source starts dry and listener-relative (`clearSpatial`), plain ones included.
  - Format table: mono/stereo U8/S16 (+FLT/DBL when the driver exposes them), 4/6/7/8 channels U8/S16/FLT with
    `AL_EXT_MCFORMATS` on a plain engine. Buffer queue with a duration FIFO, `AL_PITCH` speed, `pendingMs` via
    `AL_SOFT_source_latency` on the primary.
  - Sinks (spatial only): `ALEngine.Sink` (`source()`, `mix()`/`mix(Mix)`, `primary()`, `released()`,
    `spatialAudio([SpatialAudio])`, `release()`) and `ALEngine.Mix { MONO, LEFT, RIGHT }`. `sinks()` (immutable,
    primary first, empty when plain or released), `addSink(Mix)` (null when plain or released). The spatial table
    is mono + stereo: FFmpeg folds surround into stereo and each sink gets one side or `(L + R) / 2`.
  - Each sink owns its source and buffer pool, the FIFO is shared and popped by the primary. `push` queues on every
    sink or none. `align()` rebuilds every queue at the primary's `AL_SAMPLE_OFFSET` (used by `addSink`,
    `Sink.mix(Mix)` on a stereo decode, and `play()` when some sinks still play while others stopped). ⚠ `play()`
    reclaims processed buffers first (a STOPPED source replays its whole queue). The primary cannot be released
    alone.
- `JSEngine(bufferMs=DEFAULT_BUFFER_MS=300)`: Java Sound `SourceDataLine`, mono/stereo U8/S16 only, no speed, no
  native handle, non-blocking writes (`available() < len` → false), `MASTER_GAIN` volume. A chunk wider than the line
  buffer reopens the line at 2×len (dropping what it queued), and without a wider line the chunk is dropped
  (`dropWarned`). Kept as core API, the app uses OpenAL only.

## 9. Platforms API (`api/platform`)
- `Platform` interface: `name()`, `resolve(URI)` → `Resolution` | null (foreign host) | `PlatformException` (own host:
  an unsupported shape via `PlatformException.unsupported(NAME, uri)`, or any failure, interrupts included) |
  `MatureContentException` (when `platforms.allowMatureContent` is false). `default search(query, limit)` → empty.
  - Records `Resolution(Instant expires (null = never), List<Source> sources)`, `Source(MediaType type, URI
    thumbnail, Metadata metadata, HttpHeaders headers (frozen), List<Quality> qualities, List<Track> audioTracks,
    List<Track> subtitleTracks)`, `Quality(URI uri, int width, int height, float fps)` (0/0 = unknown, ⚠ report raw
    sizes, `MRL` buckets them). `PlatformResult(platform, title, thumbnail, uri)` = one search hit (raw page URL).
  - ⚠ `audioTracks` are separate audio inputs (one per language) listed with the original (or default) first: a
    player without a language preference plays index 0.
- `PlatformAPI` (static registry, no load needed): `fetch(URI)` probes CUSTOM newest first, then BUILTIN newest first
  (`YouTube` → `YtDlp` → `Newgrounds` → `DTube` → ... → `WaterPlatform`). The two yt-dlp handlers are enlisted only
  when the Binaries class is visible. `register(Platform)`/`unregister(Platform)` (permanent for the process, clears
  the search cache), `platforms()`.
  - Search: `search(query[[, limit], reSearch])` returns at once a live read-only list filled by 4
    `PlatformAPI-Search` workers (one task per platform, `SEARCH_TIMEOUT_MS=5_000`, per-platform limit `min(limit,
    platforms.searchLimit)`). Typing debounce of 300 ms when the query is ≥ 0.7 Jaro-Winkler similar to the previous
    one, LRU cache of 32 queries cleared every `platforms.searchCleanupInterval` minutes (0 = no cache),
    `searching(query)`, `searchHistory()` (10). Built-in search only in YouTube, Twitch, Kick and Imgur.
- `internal/WaterPlatform` (`water://` scheme, spec `WATER.md`): `local/<path>` → `WaterMedia.cwd()` file URI (⚠ `..`
  escapes cwd, a path that resolves to a Windows share throws `ERR_WATER_LOCAL_SHARE`), `remote/<id>` →
  `NetworkAPI.remoteUrl()/<id>`, `global/<id>` → `GLOBAL_SERVER` (`https://watermedia.srrapero720.me/`).
  `location(URI)` is the reusable translator.
- `web/WebRequests` (package-private): `fetchJson(NAME, uri|NetRequest, Class)` (status and body errors →
  `PlatformException`), `follow(URI)` (short links), `hls(playlist, headers)` (best-effort ladder via
  `M3UTool.master`), `ladder(playlist, master)` → `Ladder(qualities, audioTracks)` (fallback `Quality(playlist,0,0)`),
  `hostMatches(host, suffixes...)` (dot-boundary suffixes).
- ↪ Handler style (mirror `KickPlatform` or `TwitchPlatform`): `public final class XPlatform implements Platform`
  with `NAME`, `IT` and Gson-bound private records last. DEBUG logs each request, the raw parsed values and the
  resolved summary with its counts. WARN logs missing metadata and skipped or unrecognized URLs. A failure throws
  `PlatformException(NAME, message[, cause])`, whose constructor prefixes `NAME + ": "`: the message never repeats
  the platform name and says what failed, for which id or URL, the HTTP status and a cause hint. Mature content
  throws `MatureContentException(NAME, message)` (→ `MRL` BLOCKED). Relative HLS variants resolve against the master
  URL. Durations in seconds become ms.
- ↪ Expiry of signed CDN links: `DataTool.expiry(uri)`. Default headers: `HttpHeaders.defaults(uri)`. Safe URL
  parse: `DataTool.uri(String)`. Query map: `NetRequest.query(URI)`.
- Handlers (`web/`):
  - `YtDlpPlatform` (sealed base, permits `YouTubePlatform`. Hosts soundcloud, snd.sc, facebook, fb.watch,
    instagram, instagr.am): runs `yt-dlp -J` out of process (`PROCESS_TIMEOUT_SECONDS=120`), playlists skip bad
    items, age limit check, expiry `DataTool.expiry` else 4 h (live 30 min). One audio `Track` per `language`, each
    its best bitrate (a tie goes to the later format, yt-dlp lists the better last), ranked by yt-dlp's
    `language_preference` then bitrate. Untagged formats drop once any is tagged. `formats(media)` is the protected
    step a site leaves formats out through.
  - `YouTubePlatform` (youtube.com, youtu.be, search `ytsearchN:`): `--no-playlist` for video ids. A bot check is
    retried with a BotGuard `po_token` from `rustypipe-botguard` (under `botGuardLock`), then with `--force-ipv4`,
    which stays on (`ipv4`) while it gets links through and is not tried again once it was refused too
    (`ipv4Only`). YouTube flags whole IPv6 blocks. ⚠ FFmpeg still picks the address family of the media request.
    - ⚠ Direct (`https`) formats are capped for a session YouTube suspects (measured 2026-12-23, yt-dlp 2026.12.12,
      about one resolve in three, with or without a bot check before it): any request that ends past the first minute
      of media answers 403 (a full GET, the last 64 KiB), and a `pot` parameter lifts nothing. HLS segments are never
      refused. `formats` therefore leaves out a direct video whose height an HLS variant has, and the direct audio
      when the HLS renditions carry as many languages (fewer would lose dubs, so the direct ones stay). A height only
      direct formats have stays exposed to the cap.
    - HLS audio renditions report no bitrate: 234 (high) follows 233 (low) in yt-dlp's list and wins the tie. Their
      track names come from the manifest, which names each track in its own language: `YtDlpPlatform.single` cuts
      YouTube's mark after the name (` - dubbed`, ` - original`, and the ` original` of a direct format), so they read
      `Deutsch` and `American English` (owner 2026-12-23), gives a track YouTube names by its code (`bn`, `pa`) the
      JVM's name of that language in that language, and names no sole audio (`Default`).
    - ⚠ Without a JS runtime yt-dlp asks only its `visionos` client, which ignores the po_tokens the retry mints for
      `web`, `web_safari`, `mweb` and `tv`: the retry gets through on its fresh `visitor_data` alone.
  - `TwitchPlatform`: GQL with the public web client id, Usher HLS, clips, VOD, live. The mature classification is
    read first and fails closed. TTL 30 min. Search keeps live channels only.
  - `KickPlatform`: live and clips on `api/v2`, VODs only on `api/v1/video/<uuid>`, search on `api/search`. Search
    keeps live, unbanned channels only (its payload has no mature flag, so mature channels block on resolve).
  - `BiliBiliPlatform` (www, m., live., b23.tv: video BV/parts, bangumi ep/ss, live rooms): every API call carries a
    `buvid3`/`buvid4` device cookie, fetched per process and again after a failed call (⚠ without it the risk control
    answers HTTP 412), plus `platforms.biliBiliCookie` (sent alone when it already holds a `buvid3`). DASH video + the
    first DASH audio as `audioTracks`, live FLV through `platform=web`. No mature check. Live 10 min, video 90 min.
  - `NewgroundsPlatform`: portal movies (the `/portal/video/<id>` XHR JSON), audio, art galleries. The E/T/M/A
    rating blocks M and A. Solves the site-wide NG Guard argon2id/SHA-256 proof-of-work under `guardLock` (pure-Java
    argon2id + BLAKE2b). ⚠ The only handler that logs its resolved summaries at INFO.
  - `OdyseePlatform`: JSON-RPC proxy `resolve` → `get` `streaming_url`, video/audio/image files, reposts,
    livestreams through `api.odysee.live` HLS (30 min), NSFW tag check, paid claims fail. ⚠ The CDN needs the
    odysee.com Referer and answers transient 429s.
  - `TikTokPlatform` (page JSON, WAF proof-of-work solver, cookies per call), `BlueskyPlatform` (public XRPC, `at://`
    links too, HLS video, images as album, label check on the post, its author and a quoted post, 30 min),
    `ImgurPlatform` (API v3 client id, albums and galleries, `nsfw` check, search), `TwitterPlatform` (syndication
    endpoint, photos + progressive MP4s, age check), `DrivePlatform` (API key, fallback to the usercontent download
    with its virus-scan form), `PornHubPlatform` (blocks entirely when mature content is off), `SendvidPlatform`
    (polls the status up to 60 s), `MedalPlatform`, `DTubePlatform`, `StreamablePlatform`, `MediaFirePlatform`,
    `DropboxPlatform`, `VidLiiPlatform`, `LightshotPlatform`.
  - Test seams: `OdyseePlatform` and `YouTubePlatform` have a package-private constructor that takes their API
    endpoints (§16).

## 10. Network API (`api/network`) and `NetRequest`
- `NetworkAPI` (module with a static API): constants `PROTOCOL_WATER="water"`, `X_WATERMEDIA_TOKEN`,
  `X_WATERMEDIA_FILENAME`, `UPLOAD_THREADS=4`.
  - `upload(File...)`/`upload(File)` (validated up front, `ERR_NETWORK_UPLOAD_NOT_LOADED` until the module started)
    → `UploadStatus` (`totalBytes()`, `uploadedBytes()`, `speed()`, `id()`, `uri()` = `water://remote/<id>`,
    `completed()`, `failed()`, `error()`, `percentage()`, `displaySpeed()`, `cancel()`). ⚠ A cancelled status reads
    as failed with "Cancelled".
  - The upload POSTs `<remoteUrl>/upload` with `network.token`, filename and content-type headers, fixed-length
    streaming in 8 KiB chunks. `error()` is text for the user: `ERR_NETWORK_UPLOAD_UNREACHABLE` (refused, no route,
    unresolved or a connect timeout), `ERR_NETWORK_UPLOAD_NO_ANSWER` (connected and silent),
    `ERR_NETWORK_UPLOAD_SERVER_BUSY` (503). Only unexpected failures keep the exception's `toString()`.
  - `remoteUrl()` validates `network.remoteUrl` (http(s), trailing slash stripped, else ISE
    `ERR_NETWORK_REMOTE_URL`).
  - `start(...)`: the upload pool, then `NetworkServer.start(network.serverPort, cwd)` when `enable(client, server)`
    passes (`network.server` is `ALWAYS`, or `DEDICATED` on a non-client). A failure logs ERROR
    `ERR_NETWORK_SERVER_START` and uploads keep working.
  - `serverEnabled()`: true once `serverUp` is latched, by the local start or by a remote answer (never cleared).
    Otherwise it returns false and queues one probe `answers(remoteUrl())` on the upload pool (one in flight,
    `PROBE_RETRY_NS` 5 s between probes, WARN once per process for a silent or foreign remote). ⚠ A remote server
    is never known on the first call: callers poll it.
  - `answers(remote)` (package-private, shared with the port check): GET `<remote>/` with `PROBE_TIMEOUT_MS` 5 s and
    `PROBE_MAX_BYTES` 64. True only on HTTP 200 with the body `WaterMedia.NAME`.
- `NetworkServer` (package-private entry points `start`, `address`, `stop`): JDK `HttpServer` bound to
  `network.serverBindAddress:serverPort` (`127.0.0.1:25572`, ⚠ a non-loopback bind with the default token refuses to
  start). Storage `cwd/watermedia/files` with a `.server.lock` file lock and an `.upload-*` sweep.
  - Elastic `ThreadPoolExecutor` (core = `maxServerRequests`, exchange cap 3× slots → connection dropped), an
    admission filter answers `503` past `maxServerRequests` active requests, a per-exchange idle `Watchdog`
    (`serverTimeout`), `Connection: close` echoed for FFmpeg.
  - `POST /upload`: 405 other methods, 401 token, 400 filename or length, 411 no length, 413 over `maxUploadSize`
    (0 = unlimited), 507 over `maxStorageSize`. Stores `files/<8 lowercase alnum id>/<filename>` atomically and
    answers the id.
  - `GET|HEAD /<id>`: the first regular file of the directory, `Accept-Ranges`, one `bytes=` range → 206 (416 when
    unsatisfiable, malformed ranges ignored), `Content-Disposition` on full answers, 400 for a bad id, 404 for a
    missing one. `GET /` answers `WaterMedia.NAME`.
  - Port check (a fixed port only, port 0 skips both steps): before the storage is created, a probe `ServerSocket`
    binds and closes `serverBindAddress:port` (`ERR_SERVER_PORT_BUSY`). After `server.start()`,
    `NetworkAPI.answers(NetworkAPI.remoteUrl())` must be true, otherwise everything is released and it throws
    `ERR_SERVER_PORT_CLOSED` (a malformed `remoteUrl` throws its `ERR_NETWORK_REMOTE_URL`). ⚠ A router without NAT
    loopback fails the second step.
  - ⚠ The module never calls `stop()` and the JDK dispatcher inherits the daemon flag of the thread that started
    the server: started from `main`, it keeps the JVM alive after `main` returns (child-JVM probes call `stop()`).
- `NetRequest` (`api/util`): one object, no Builder: `new NetRequest(URI|String)`, fluent setters, `send()` returns
  the same object, then the response accessors. Not thread-safe.
  - Setters: `method`, `contentType`, `accept`, `referer`, `userAgent(WATERMEDIA|GENERIC)`, `header`, `headers`,
    `body(..., crossOrigin)`, `connectTimeout`, `readTimeout`, `maxRedirects`, `httpsOnly()`, `maxBytes(n)`,
    `deadline(ms)`. Defaults: GET, `ACCEPT_ANY`, timeouts from `network.timeout`, `network.maxRedirects`.
  - Manual redirect walk: http(s)-only hops, 303 → GET, a cross-origin hop strips `Authorization`,
    `Proxy-Authorization`, `Cookie`, `Cookie2` and `X-WaterMedia-Token`, and a `Referer` is derived per hop when the
    caller set none.
  - Response: `uri()`, `statusCode()` (200 for file/ftp), `contentType()`, `contentLength()`, `header`,
    `responseHeaders()`, `inputStream()` (the error stream from 400 up, readable once), `text()` (cap
    `network.maxTextBytes` or `maxBytes`, deadline), `json(Class)` (null unless a JSON content type),
    `download(Path, sha256)` (⚠ digest mandatory, `CREATE_NEW`, verified, deleted on failure), `close()`.
  - Statics `query(URI)` (decoded map, last value wins), `contentTypeOf(fileName)`, `ACCEPT_ANY`, `ACCEPT_MEDIA`,
    `ACCEPT_JSON`, `MIMETYPE_*`.
- `HttpHeaders`: ordered, case-insensitive, multi-valued. `defaults(URI)`, `set`, `add`, `merge`, `removeAll`,
  `value`, `values`, `has`, `empty`, `count`, `entries`, `toRawString()` (FFmpeg `headers` option), `freeze()`
  (mutators then throw, `Platform.Source`/`MRL.Source` freeze theirs). `Entry.toString()` prints the name only.

## 11. Utilities (`api/util` + `tools`)

### `api/util` (public)
- `MediaType {IMAGE, VIDEO, AUDIO, SUBTITLES, UNKNOWN}`: `of(mime)` (HLS/DASH/RealMedia → VIDEO, subtitle mimes
  incl. `application/x-subrip`), `mime(ext)`, `ofExtension(path)` (right-to-left extensions). No byte sniffing here
  (that is `CodecsAPI.sniff`).
- `MediaQuality {UNKNOWN(0), LOWEST(144), LOWER(240), LOW(360), LOWISH(480), MEDIUM(720), HIGH(1080), HIGHER(1440),
  HIGHEST(2160), ULTRA_8K(4320)}`: `height()`, `of(resolution)`, `of(width, height)` (smallest known dimension),
  `closest(Set, preferred)`.
- `PixelFormat`: raw `GRAY, RGB, RGBA, BGRA, YUYV, UYVY, NV12, NV21, YUV420P, YUV422P, YUV444P, YUVA420P, YUVA422P,
  YUVA444P`, compressed `BC1(8), BC2, BC3, BC5, BC7(16 bytes/block)`. `planes()`, `blockBytes()`, `compressed()`,
  `planeWidth(plane, w)`, `planeHeight(plane, h)`, `texelBytes(plane, bits)`, `frameBytes(w, h, bits)` (exact math).
- `SampleType {U8(1), S16(2), S32(4), FLT(4), DBL(8)}` + `bytes()`. `Metadata(title, description, postedAt,
  durationMs, author)`. `Track(name, lang, uri)`.
- `MathUtil` (`minutesToMs`, `clamp` int/long/float/double, `clip255`, `displayBytes`) and `MathEases` (29 easing
  constants, `apply(start, end, t)`, 65 536-entry sine table): usable before WaterMedia starts.

### `tools` (internal, used by Binaries)
- `DataTool`:
  - Byte reads (`startsWith`, `u16/u24/u32`, `megabytes`), lenient parsing (`parseInt/Long/Double`, `uri`, `expiry`,
    `equalsIgnoreCase`, `equalsAnyIgnoreCase`, `similarity` Jaro-Winkler), `sha256(byte[])`.
  - Pixels: `bgraToBuffer`, `blendOver` (exact against the integer division), `premultiply`, `orient`, `scalable`,
    `scaleArea`.
  - `errCode(int)`: takes a `WaterMedia.ERR_*` constant and returns the `"(wm_err:0720) "` prefix of an error
    message (padded to four digits, a wider code kept whole).
  - `redact(String)`: a link is never cut, only its secrets. It masks URI passwords, JWTs, `--accessToken`/`--session`,
    `Authorization`, cookies (any `...cookie` key), the rest of an `X-WaterMedia-Token` line, secret key/values and a
    bare `token` key of a config file, while `?token=` link parameters and compound keys (`nextPageToken`, `token_type`)
    stay. ⚠ A new secret shape goes into `redact` only: the loggers and the app's log upload both mask through it.
- `FFTool`: `Pixels(format, bits)` record + `BGRA`, `pixels(avPixFmt)`, `avPixelFormat(PixelFormat)`,
  `sampleType(av)`, `avSampleFormat(SampleType)`, `error(code)`, `failure(op, code)` → `IOException`, `isNull`,
  `string`, `parseVersion`, `keepPosition(context)`, `vulkanBindings()`, `bundled()` (the six libraries loaded from Binaries), `patched()`.
  - TLS: `startTLS()` requires the http, https, hls and dash transports, probes the patched
    `tls_verify`/`ca_file`/`header_origin`/`protocol_opts` options into `patched()` (natives without them must verify
    peers by default in their `tls` protocol, §6.1 "Custom FFmpeg") and exports
    the JVM trust anchors to `<tmp>/watermedia-ca-<hash>.pem` (hash = first 16 hex digits of the SHA-256 of its
    bytes, so every start with one truststore shares one file). A file that matches byte by byte is reused, anything
    else is rewritten in place without truncating first, so a bundle in use by another process never shrinks.
    `configureTLS(AVDictionary)` per input.
  - ⚠ It touches JavaCPP classes: call it only once natives exist, and `startTLS()` only after `WaterMedia.start`.
- `IOTool`: `os()`, `platform()`, `platformClassifier()` (names the FFmpeg zips), `web(URI)`, `closeQuietly`,
  `readLimited(in, maxBytes, expected, timeoutMs)`, `move` (atomic when the file system allows), `deleteTree`,
  `makeExecutable`, generations (`publishGeneration`, `currentGeneration`), digests (`sha256(Path)`, `requireSha256`,
  `verifySha256`), resources (`jarVersion([Class])`, `jarRead`, `jarOpenFile`, `shader(name)` with recursive
  `#include "x"` against the shaders root, no cycle guard). `BUFFER_SIZE=64 KiB`. ↪ Read jar assets only through
  `jarOpenFile`, `jarRead` or `shader`.
- `JSONTool`: shared Gson, `parse(JsonElement|String, Class)`, `write`, never-throwing accessors `obj(root,
  keys...)`, `arr`, `str`, `num`, `bool`, `intOr`, `longOr`.
- `M3UTool`: `parse(raw, source)` → sealed `Playlist` (`Master(variants, renditions)`, `Media(segments, live, vod,
  ...)`, `Iptv(channels)`), `fetch(uri[, headers])`, `master(uri, headers)` (null without one, never throws), `Master.ladder()` and
  `Master.audioTracks()` (the audio group of the best variant, empty when a variant carries it), records `Variant`,
  `Segment`, `Rendition`, `Channel`. ⚠ `resolve` takes entries relative to the source and refuses `jar:` and
  `water:`, and `file:` unless the playlist itself is a `file:`.
- `ThreadTool`: `thread(name, task)` (daemon, `name-N`), `factory(name, priority)`, `workerFactory(name, priority)`
  (marks owned workers, `workerThread()` lets `WaterMedia.start` refuse callbacks), `tryAcquire(Semaphore, timeout,
  unit)`, `join(Thread)` (uninterruptible, restores the flag), `sleep(ms)`, `processors()`, `baseThreads()`,
  `silentCall(SilentRunnable)` (swallows), `safeCall(SilentRunnable, Marker, log)` (logs ERROR with the given
  message).

### `natives` (internal, JavaCPP bindings written in the tree)
- `ffmpeg`: the bindings of FFmpeg 9.0.3 (owner 2026-12-26, before in a jar of Binaries under `org.bytedeco.ffmpeg`), without
  libavdevice, which never ships. The natives of Binaries carry their package in the glue: a change of any of them needs a
  new `FFmpeg Rebuild`.
  - `presets/*`: written by hand (from bytedeco, their license header stays). `@Platform` names the headers, the libraries
    with their major (`avutil@.61`, `avutil-61`) and the glue (`library = "jniwmavutil"`), and `map` tells the parser how to
    translate.
  - `global/*` (functions and constants) and one class per struct or callback: ⚠ written by the JavaCPP parser, never edited
    by hand, since `RebuildFFmpeg.ps1` writes them again and refuses any difference. To change one, change its preset.
  - ↪ They come from the patched headers (`AV_HWDEVICE_TYPE_V4L2REQUEST` is of a patch), and `ffversion.h` gives
    `avutil.FFMPEG_VERSION`.
- `ispc/ISPC`: bindings of `binaries/ISPCTextureCompressor/ispc_texcomp/ispc_texcomp.h`, written by hand in the form the
  JavaCPP parser gives (C names, `@Platform(include = "ispc_texcomp.h", link = "ispc_texcomp")`). The five structs are
  nested `Pointer` classes (`rgba_surface`, `bc7_enc_settings`, `bc6h_enc_settings`, `etc_enc_settings`,
  `astc_enc_settings`), the 13 `CompressBlocks*` encoders take the output as `BytePointer` or `ByteBuffer`, plus the
  `GetProfile_*` fillers and `ReplicateBorders`.
  - ⚠ No caller yet: `BcEncoder` of the codecs plan (`CODECS-PROPOSAL.md` §5.2) is its user. Binaries builds and
    installs the natives (§4 "ISPC natives", §5).
  - ↪ To load it: add `WaterMediaBinaries.pathOf(ISPC_ID)` to `java.library.path` (JavaCPP reads it on each load while
    `org.bytedeco.javacpp.pathsFirst` is `true`), then `Loader.load(ISPC.class)`. Checked on Windows after the FFmpeg
    start and with `codecs.ffmpeg.disable`. ⚠ `platform.preloadpath` is read once, by the first JavaCPP load.
  - ⚠ `new BytePointer(ByteBuffer)` is a native of JavaCPP itself: it throws `UnsatisfiedLinkError` until one JavaCPP
    glue is loaded (`Loader.load(ISPC.class)` or the FFmpeg start).
  - ⚠ `rgba_surface.ptr` keeps only an address: the caller holds the pixel memory while the surface is in use.
- What the library does (`ispc_texcomp.cpp` of the fork, pinned by the submodule):
  - BC1, BC3, BC6H, BC7, ETC1 and ASTC call the ISPC kernels. BC2 takes its colors from BC1. BC4, BC5 and the `_SNORM`
    ones are scalar C++ ports of DirectXTex that read 32 bit pixels (the header still says R8 and RG8).
  - ⚠ BC1 ignores the alpha: a picture with transparent pixels needs BC3 or BC7.
  - ⚠ `bc6h_enc_settings.is_signed(true)` picks an unfinished encoder that writes wrong blocks. The profiles turn it
    off.
  - Quality and speed on one thread of a Ryzen 7 2700X, 3000x480 picture decoded by the GPU (2026-12-25): BC1 43.4 dB at
    296 Mpx/s, BC3 44.6 dB at 240, BC7 `ultrafast` 49.8 dB at 32, `alpha_ultrafast` 50.9 dB at 6, BC6H `veryfast` 48.1
    dB at 48.
  - The commits of the fork that made it so (2026-12-24): 1e657de (BC2 and the signed encoders were missing from every
    build but CMake), 2c89000 (BC7 and BC6H ran a conformance test that wrote past its blocks and killed the process) and
    9d445c8 (BC1, BC2 and BC3 had a scalar port with wrong colors, 21 dB). They undo most of `sarc-acl` d35ab81:
    ⚠ a merge of that upstream must keep the kernels.
  - The ISPC targets differ per build file, so the sizes do too: Visual Studio `sse2,sse4,avx,avx2`, `Makefile.linux`
    `sse2,avx` on x64 and `neon-i32x4` on arm64, Xcode `sse2,avx` (ASTC `sse2` only) plus `neon-i32x4`.
  - Archives as shipped (both natives, KiB unpacked and packed): windows 2205 and 594, linux 1083 and 309, linux-arm64
    474 and 148, macos 971 and 269, macos-arm64 490 and 122.

## 12. Standalone app (`bootstrap/app`, internal)

### 12.1 Runtime
- `WaterMediaApp.start(Runnable task)` (render thread), in order:
  1. `WaterConfig.setPath(<home>/config)` (the app owns the folder of its config files, ⚠ `setPath` takes the
     config folder itself, not the home) → `AppConfig.register()`.
  2. `initWindow()` (GLFW, engine from `-Dwatermedia.engine` or `AppConfig.engine`, the window is rebuilt for GL
     when the Vulkan attach fails) → `TextRenderer` → `AppConfig.applyBoot` → `Assets.load` → `initShell()`
     (`RootScreen`, global error and exit dialogs).
  3. `LoadingScreen` frames while the thread `WaterMediaApp-Init` runs `WaterMedia.start("WaterMediaApp", null,
     AppEnvironment.CURRENT.home(), true)`.
  4. `catalog.load()`, `initScreens()` (`home`, `mrl`, `regions`, `player`, `multimedia`, `settings`), `task.run()`
     (the `AppBootstrap.Extension` SPI).
  5. `mainLoop()` (nested `FramePlan {IDLE, DIRECT, CACHE, COMPOSITE}` and `FrameLimiter` paced to the monitor
     refresh, `glfwWaitEventsTimeout` when idle) → `cleanup()`, which ends with `System.exit(0)`.
- Window: created undecorated (`GLFW_DECORATED` false) and `WinFrame` (Win32) adds the caption and resize styles
  itself (caption hit-test, snap, DPI reclamp). ⚠ Never set `GLFW_DECORATED` together with `WinFrame`.
- Hot swap GL↔VK (`requestEngineSwap` → `performEngineSwap` at the top of the loop): releases every player, disposes
  text and assets, destroys the window and rebuilds everything on the new backend.
- `AppContext` (implements `Executor`): window and input state, services (`catalog`, `media`, `sound`, `assets`,
  `upload`, `cleanup`, `download`), `execute(Runnable)` (render-thread queue + wake), `requestRender()`,
  `releaseAsync(name, runnable)` + `awaitPlayerRelease()` (blocking teardown off the render thread),
  `showError(...)`, static `clipboard()` / `clipboard(String)`.
  - ⚠ The UI works in logical pixels: size from `ctx.logicalWidth()/logicalHeight()` and read `mouseX/Y`, never
    `ctx.windowWidth/Height` (physical px, for the shell and the viewport). `Canvas.windowWidth()/windowHeight()`
    are logical.
  - ↪ `clipboard` is the app's only clipboard door. Only the launcher's Swing `BootstrapWindow` keeps an AWT copy.
- `AppConfig` (WaterConfig spec `app`, `config/app.properties`): `engine`, `scale`, `crt`, `sound` (§14).
  `apply(ctx)` applies live and swaps the engine only when the preference changed.
- Services: `Assets` (icon, banner, duck frames via AWT ImageIO before codecs exist), `ClickSound` (own OpenAL
  device), `MediaSession` (selected group/MRL/source/quality/player, `releasePlayer()` async), `MediaCatalog`
  (`catalog/uris.json`, `iptv.json`, `debug` entries only with DEBUG logging), `ScreenManager` (`register`,
  `navigate(name)` without a stack, `releaseMediaAll`).
- Dialog services `ctx.upload` (`LogUploader`) and `ctx.cleanup` (`CacheCleaner`, scan and wipe of
  `WaterMedia.tmp()/cache`): public volatile state (`visible`, `working`, `done`, `error`, `stage`) that
  `HomeScreen.onUpdate` binds every frame. `step()` runs the next stage on a worker thread that ends with the
  repaint callback. ⚠ `step()` checks `working` before `visible`, so a dialog reopened mid-stage shows that stage
  instead of resetting it under a second worker.
- `MediaDownloader` (`ctx.download`): the picks, probes and transcode of the download dialog. Picks and probe
  results belong to the render thread: the workers hand results back through the `Executor` it was built with.
  - `open(source, title, page, preferred)` resets the picks to the `SOURCE` preset, or restores the picks of the
    last started download (owner 2026-11-22, kept only while the app runs) before `normalize` fits them to the
    source.
  - Public picks the dialog writes: `container`, `quality`, `video`/`audio` (null = copy), `fps` (0 = source),
    `videoRate`/`audioRate` (slider 0..1), then `changed()`. `effort` and `hardware` need no `changed()`.
  - Presets (`normalize`): `SOURCE` copies both tracks into WEBM when both codecs were born in it, else MP4, else
    MKV. `COMPATIBILITY` is MP4 + H264/AAC at the best resolution up to 1080p and at most 60 fps: an H.264 or AAC track
    is copied, any other and an H.264 above 60 fps is encoded. `AUDIO` is the audio container of the source's codec. A
    codec the container refuses moves to the copy when it fits, else to `VIDEO_FALLBACK` or the first of `AUDIO_CODECS`.
    A copied video always has `fps` 0.
  - `videoAllowed`/`audioAllowed(codec)`: the container carries it and this install encodes it (`Registry.encodes`). Null
    asks for a copy (`copies`), which needs no encoder: MKV takes any, the rest no Vorbis and only 16-bit PCM.
  - The worker runs an `FFTransmuxer` (§6.5). ⚠ A rate in its `Encoding` forces an encode, so a copied track gets none.
  - Probes: one `FFProbe.probe` (§6.4) per picked resolution URI and one for the first audio track, cached per URI.
    ⚠ A running probe cannot be cancelled: its result is dropped when the source changed.
  - The slider bitrates never go above the source's (guessed when unknown: 0.07 bits per pixel, 64 kbps per
    channel). FLAC ignores its slider.
  - `start()` only when `ready()` (probes landed, a known length, every track copyable or encodable): the file goes to `<user.home>/Downloads`, else `<cwd>/downloads`, under a
    sanitized name the worker reserves with an empty file. `shutdown()` cancels and waits up to 3 s so the `.part`
    is deleted before exit.
  - ⚠ Pictures are never offered, a live media (length 0) never becomes `ready()`, and only the first audio track
    (the original language) is downloaded.
- `LogUploader` (dialog stages SCAN/UPLOAD/ISSUE = `stage` 1..3):
  - `AVAILABLE` only where `AppEnvironment.CURRENT.type()` is `MINECRAFT` or `DEVELOPMENT` (else the home tile reads
    `LOCKED`). ⚠ Nothing is simulated in a dev run: uploads reach mclo.gs and the issue page opens in the real
    browser.
  - `scan(cwd)` (the home, an instance root): `latest.log`, the newest `crash-reports/*.txt`, the newest
    `hs_err_pid*`, `logs/watermedia-app.log`, `watermedia.toml` and `app.properties`. A row past 10 MiB or 25 000
    lines reads `TOO LARGE`. It also keeps the jar names of `<cwd>/mods`.
  - `upload`: each row is masked by `DataTool.redact` and `maskUser`, then POSTed to `https://api.mclo.gs/1/log`.
    `maskUser` hides only the user name (the user folder of home paths, the user lines of an `hs_err`), and only
    in what is published.
  - ISSUE: `report()` (`SystemInfo.read(jars)`, seconds of PowerShell queries) runs while the user types `title`
    (`TITLE_LIMIT_CHARS` 80) and `description` (`DESCRIPTION_LIMIT_CHARS` 2000). `submit()` composes the body
    (description, alerts, suspected mods from `SUSPECT_MODS`, the `wm_err` codes found in the uploaded files, file
    links, environment, system properties), copies it to the clipboard and browses the issue link. The body rides
    in the link only while it fits `URL_LIMIT_CHARS` (8000).
  - A hidden dialog at stage 3 with no issue opened reopens as it was (a new scan would paste the same files twice).
- `SystemInfo`: record `(alerts, environment, codecs, system)` built by `read(jars)`. Alerts: NVIDIA Threaded
  Optimization (Windows, GL), an FFmpeg load failure, the `watermedia-youtube-extension` and
  `watermedia-platform-extension` jars. ↪ Tests build the record by hand.

### 12.2 Render stack (`app/render`)
- `RenderSystem` (static facade): `Engine {OPENGL, VULKAN}`, `chooseEngine`, `applyWindowHints`, `attach(window)`,
  `mediaEngineSupplier(Thread, Executor)` (GL or VK engine for players), `uiScale(float)`, and 1:1 delegates to
  `RenderEngine`. ↪ UI code never calls a backend.
- `RenderEngine`: backend-agnostic batcher (`MAX_VERTICES=8192`), logical px through `setupOrtho`, scissor and line
  width scaled by `uiScale`, SDF soft rects for glow and shadow, two offscreen layers for the cached tree
  (`beginCache/raiseCache/endCache/dropCache/drawCache`), `bindMediaTexture(long)` for 64-bit handles.
- `RenderBackend` interface (`init`, `cleanup`, `clear`, `viewport`, textures, `useProjection`, `draw(DrawMode,
  float[], count, textured)`, `clip`, `mediaEngineSupplier`, optional soft rects, layers and `beginFrame/present`).
  - `OpenGLRenderBackend`: GL 3.2 core, `opengl/ui.*` + `sdf.*` shaders, FBO layers, `-Dwatermedia.gldebug`.
  - `VulkanRenderBackend` (also the `VKContext`): device scored by discrete GPU and host import, a queue plan
    lending FFmpeg decode/compute/transfer queues, video decode extensions when available, swapchain FIFO, two
    frames in flight, `queueLock` around every submit, present and wait. ⚠ No validation layers.

### 12.3 Element toolkit (`app/element`, `app/ui`)
- `Element<T>` (self-typed fluent base): sizes `MAX_PARENT=-1`/`WRAP_CONTENT=-2`, `margin`, `padding`, `gravity`,
  `weight`, decor (`background`, `border`, `radius`, `glow`, `shadow`). Final pipeline `measure` → `layout` → `draw`
  with hooks `onMeasure` (set `contentWidth/Height`), `onLayout`, `onDraw`, `onUpdate`, `onPress/onDrag/onRelease`.
  Dispatch `dispatchClick/Hover/Press/Scroll/Key/Char`, `textInputActive()`, `clearFocus()`, `invalidate()`.
  - ⚠ `ctx` is null until attached: guard text measuring.
  - ⚠ `Group` routes keys and chars through hidden children too: a pane that hides blurs its inputs
    (`clearFocus()`, as `HomeScreen.ReportPane` does).
- Containers: `Group<T>` (children, reverse-order dispatch), `Parent.column()/row()` (weights, `spacing`),
  `ParentFrame` (overlay by gravity), `ParentScroll` (pointer events route only inside its viewport), `Box`.
- `Canvas` (the only draw surface): alpha and clip stacks, fills, strokes, glow, shadow, gradients, lines,
  `image(textureId, ...)`, `mediaImage(long handle, ...)` (player frames), `icon(name, ...)`, single-line `text*`
  through `TextRenderer`, `live(Consumer)` + `raise()` for painters over a cached tree.
  - `TextRenderer`: AWT glyph atlas of JetBrains Mono (`AppTheme.FONT_PLAIN`/`FONT_BOLD`). ⚠ One glyph per `char`
    (no surrogate pairs), no wrapping.
- Widgets: `Text`, `Button`, `IconButton`, `Icon`, `Image`, `Badge`, `KeyChip`, `StatusSquare`/`StatusText`,
  `SectionHead`, `ProgressBar`, `SeekBar`, `Switch`, `CheckBox`, `SegmentedControl`, `Stepper`, `Spinner`,
  `Dropdown`, `ListView<D>` + `ListRow` (virtualized when `rowHeight > 0`), `VideoSurface`, and:
  - `ChoiceGrid`: rows of choice buttons (`cells`, `locked`, `picked`, `onPick`). It never picks by itself.
  - `TextField`: single line, editing only at the end, binds no CTRL+V.
  - `TextArea`: multi-line with soft wrap, caret moves, own CTRL+V. `singleLine(true)` keeps one paragraph and never
    consumes ENTER. ⚠ No selection, copy, cut or undo, BMP only.
  - `Dialog`: modal scrim + bands. An ENTER/ESC release that no child took runs `onPrimary`/`onDismiss`. ⚠ Clicks
    in panel dead space reach the scrim unless `panel().consumeTouch(true)`.
  - ↪ Content taller than a dialog can offer must scroll or shrink by itself: a `ListView` at `WRAP_CONTENT` height
    clips to the offer and scrolls, fixed-height content is never squeezed and leaves the window.
  - ⚠ `value(v)` of `TextField`/`TextArea` never fires `onChange` (typing and `TextArea.insert` do).
- Tokens: `Theme` (spacing, heights, glow/shadow), `AppTheme` (colours, fonts, type ramp), `Spacing`, `Gravity`.
- ↪ New widget: `public final class X extends Element<X>`, fluent setters returning `this`, never override
  `measure/layout/draw`, draw only through `Canvas`, animations `invalidate()` from `onUpdate` until done. An
  ENTER/ESC that leaves the widget acts on RELEASE. An in-place edit acts on PRESS and swallows the paired release.

### 12.4 Screens (`app/screen`)
- `abstract BaseScreen extends Group<BaseScreen>`: lazy `build()`, `overlay()` for dialogs, hooks `onEnter`, `onExit`,
  `keybinds()` (⚠ return constant lists), `continuous()` (⚠ true repaints every frame, a screen holding text
  inputs ORs `textInputActive()` into it or the caret stops blinking), `under()`, `releaseMedia()`. Screens that
  override `dispatchKey` call `super` first and act on `GLFW_RELEASE`.
- `RootScreen` hosts `Background`, `TitleBar`, the center slot, `KeybindsBar` and the global dialogs, composites the
  tree and routes input.
- Screens: `HomeScreen` (its `enum Action` is the navigation vocabulary, it also mounts the upload and cleanup
  dialogs), `OpenMultimediaScreen` (URL, path or `PlatformAPI.search`, preview MRL, 30 s load wait),
  `MRLSelectorScreen` (group list with thumbnail players via `Previews`), `RegionSelectorScreen` (IPTV regions),
  `PlayerScreen` (`VideoSurface` + `CrtOverlay` + HUD, `PlayerAPI.player(selectedMRL, index,
  mediaEngineSupplier(...), PlayerAPI::alEngine)`, ⚠ not restored after an engine swap), `SettingsScreen` +
  `SettingsModel` (edits every WaterConfig spec reflectively, autosave, only the App spec has a live applier, opens
  from the home only with DEBUG logging), `LoadingScreen`.
- `DownloadDialog` (mounted by `WaterMediaApp.initShell` on the root overlay, so every screen shares it): it only
  binds `ctx.download` in `onUpdate`. Owner layout: one narrow panel (`PANEL_W` 460) of stacked sections inside a
  `ParentScroll`, each a `SectionHead` over a `ChoiceGrid` of three cells per row (Container, Resolution, Video
  codec, Audio codec, Frame rate, Compression, Encoder, and Presets with two per row) or a `SeekBar` (both
  bitrates), and the size line. ⚠ `AV2` is shown locked (`AV2_CELL`) until the natives bring an encoder.
- Upload dialog (`HomeScreen`): `Stepper` SCAN/UPLOAD/ISSUE. Stage 3 shows the nested `ReportPane` (title,
  description, counters, status line), which owns every ENTER of the stage so the dialog never submits on a plain
  one: only CTRL+ENTER or the button submits.
- Threading: all screen code runs on the render thread. Background work via `ThreadTool.thread` returns through
  `ctx.execute`/`ctx.requestRender`. MRL callbacks may only request a render.

## 13. Threads and locks (cross-cutting)

| Owner | Thread / executor | Purpose |
|---|---|---|
| `MediaPlayer` | `MediaSync` single daemon (NORM-2), 50 ms | Follower corrections and `ServerMediaPlayer` clocks |
| `MRL.Session` | `MRL-Loader` fixed `min(4, cpus)`, `Thumbnails` fixed 2 (NORM-1) | Async resolution, virtual thumbnails |
| `Thumbnails` | `Thumbnails-Timer` scheduled pool of 1 | Cuts a thumbnail past its limit |
| `NetworkCache` | `MediaCache` cached pool (NORM-1) | Downloads |
| `TxMediaPlayer` | `TxPlayer-SingleFrame` fixed `max(1, baseThreads)`, `TxPlayer-Stream` per animation, one more while it plays backwards | Image prepare, streaming decode |
| `TextureCache` | `TextureCache` pool of 1 (`MIN_PRIORITY`), gone after an idle minute | Image encode to BCn |
| `Lookahead` | `Codec-Lookahead` fixed `baseThreads` (NORM-1) | Frames decoded ahead |
| `FFMediaPlayer` | `FFThread-N-lifecycle`, `FFThread-N-hls-probe` | Consumption loop, HLS live/VOD probe |
| `Pipeline` | `FFThread-N-demux`, `-track`, `-video`, `-audio` | Read each input, decode each track |
| `CodecsAPI.NativeLog` | `FFmpeg-Log` daemon, `FFmpeg-Log-Quiet` shutdown hook | FFmpeg log lines |
| `NetworkAPI` | `NetworkAPI-Upload` fixed 4 | Uploads, server probes |
| `NetworkServer` | `NetworkServer` elastic pool, `NetworkServer-Deadline` scheduler | Requests, idle watchdogs |
| `PlatformAPI` | `PlatformAPI-Search` scheduled pool of 4 | Search probes |
| `YtDlpPlatform` | `<tool>-stdout/-stderr` per process | Process output drains |
| App | `WaterMediaApp-Init`, `WaterMedia-GlowPulse`, `WaterMedia-PlayerRelease` (chained), `LogUploader-*`, `CacheCleaner-*`, `MediaDownloader-*`, `WaterMedia-CacheSize`, `*-LoadTimeout`, `WaterMedia-ConfigSave` | Boot, repaint, teardown, dialogs, saves |

- Key locks: `MediaPlayer.tickLock` (armed/heard/TICKING) and the `statusEvents` monitor (ordered delivery),
  `PlaybackClock` `ReentrantLock` + `Condition` (mutations, reads are volatile), `FFMediaPlayer.lifecycleLock` and
  `releaseLock`, `Pipeline.control` (generation, direction, floor, hold), the `FrameQueue`, `PacketQueue` and `FramePool` monitors,
  `MRL` Session monitor + `loadLock`, `NetworkCache` store monitor, `GLEngine` `HUBS`, `KITS`, `ringLock` and the hub
  monitor, `VKEngine` engine monitor, `ctx.queueLock()` (shared with `VulkanRenderBackend`), `KITS`, `Kit.hwLock`
  and `VKEngine.class` (SPIR-V), `TxMediaPlayer` `clock` → `signals` (`signals` is taken inside `clock`, never the
  reverse), `releaseLock` and `DECODE_PERMITS`, `ALEngine`/`JSEngine` engine monitor (`ALEngine.Sink` calls lock
  their engine), `PlatformAPI.SEARCH_LOCK`, `YouTubePlatform.botGuardLock`, `NewgroundsPlatform.guardLock`,
  `BiliBiliPlatform.FINGERPRINT_LOCK`, `NetworkServer.Running` monitor + the `.server.lock` file lock,
  `ExecutableBinary.class` and `NativeArchive.class` + `.install.lock`.
- Atomics: the `LOADED` guards of the five modules, `NetworkAPI.PROBING`, `CodecsAPI.NativeLog.DROPPED`,
  `ServerMediaPlayer.revision` and `AppContext.renderRequested`. The rest is `volatile` or guarded by a lock.
- Thread rules: an engine is driven by one producer thread (FF lifecycle or Tx thread) and read on the render
  thread. `texture()` is render-thread only. `release()` never from playback threads or listeners. OpenAL calls
  need the original context current. GL needs the pumped render executor. `WaterMedia.start` never from an owned
  worker thread.

## 14. Configuration keys (`watermedia.toml`, defaults, where read)

| Key | Default (range) | Read by |
|---|---|---|
| `codecs.maxImageSourceSize` | 128 MB (≥ 1) | `TxMediaPlayer.fetch` (download cap) |
| `codecs.maxRegisteredSourceSize` | 256 MB (1..2047) | `Pipeline`, `Thumbnails` (videos and songs of a registered format, read whole into memory) |
| `codecs.png.failOnCorruptedData` / `useBKGDChunk` | true / false | `PngDemuxer` |
| `codecs.svg.maxSize` | 512 px (1..8192) | `SvgDemuxer` |
| `codecs.vp8.brokenTokens` | false | `VP8LossyDecoder` |
| `codecs.ffmpeg.disable` / `customPath` (folder of a user FFmpeg 9, bare libraries or a complete native set, §6.1) | false / "" | `CodecsAPI.start` / `startFFmpeg` (startup only) |
| `codecs.ffmpeg.hardwareAccel` | true | `FFDecoder.start` |
| `codecs.ffmpeg.trackPacketReads` | 3 (1..12) | Nothing, kept so config files load |
| `codecs.ffmpeg.cache` / `cacheMaxResponse` | true / 10 MB | `FFMediaPlayer.Callbacks.cached` |
| `codecs.ffmpeg.analyzeDuration` / `probeSize` | 7000 ms (0..60000) / 10 MB | `FFSource.probing` |
| `player.defaultQuality` | `HIGHER` | `MediaPlayer` field init |
| `player.mrlCleanupInterval` | 60.0 min (≥ 1) | `MRL` sweep |
| `player.cacheBudget` | 8192 MB | `NetworkCache` eviction |
| `player.watertx.cache` / `texturesBudget` | true / 32 MB (0..512, 0 = streaming) | `TxMediaPlayer`, and `cache` also `Thumbnails` and `TextureCache` |
| `player.watertx.cacheCodec` | `BC7` (`BC3`, `BC1`) | `TextureCache` |
| `player.whitelist.enable` / `sites` / `trustLocal` | false / `youtube.com`, `youtu.be`, `twitch.tv`, `imgur.com`, `kick.com` / true | `MediaPlayer.checkSite` (per MRL load and per player) |
| `player.blacklist.enable` / `sites` | false / empty | `MediaPlayer.checkSite` (per MRL load and per player) |
| `platforms.allowMatureContent` | false | mature checks in the web handlers |
| `platforms.searchCleanupInterval` / `searchLimit` | 15.0 min (≥ 0) / 2 (1..50) | `PlatformAPI` |
| `platforms.biliBiliCookie` | "" (password) | `BiliBiliPlatform` |
| `network.server` | `OFF` (`DEDICATED`, `ALWAYS`) | `NetworkAPI.start` (startup) |
| `network.serverBindAddress` / `serverPort` | `127.0.0.1` / 25572 (1..65535) | `NetworkServer.start` (startup, a fixed port must bind and answer through `remoteUrl`, §10) |
| `network.maxServerRequests` / `serverTimeout` | 8 (1..256) / 30000 ms (1000..600000) | `NetworkServer` (startup) |
| `network.maxStorageSize` / `maxUploadSize` | 1024 MB (≥ 1) / 8 MB (0 = unlimited) | `NetworkServer` (startup) |
| `network.remoteUrl` | `http://localhost:25572/` | `NetworkAPI.remoteUrl` (per use, the file server's startup check asks it, so it must lead back to this server) |
| `network.token` | `watermedia_default_token_change_it` | server start (refuses the default off loopback) and every upload |
| `network.timeout` / `maxRedirects` / `maxTextBytes` | 15000 ms (1000..600000) / 10 (0..50) / 16 MiB (≥ 1024) | `NetRequest` defaults, uploads, yt-dlp socket timeout |

- The Java field of `player.watertx` is `WaterMediaConfig.player.tx`.
- App (`config/app.properties`): `engine` (`vulkan` default), `scale` (0 auto, else 1..3), `crt` (true), `sound`
  (true).
- System properties: `watermedia.engine`, `watermedia.app` (child JVM flag), `watermedia.glchecks`,
  `watermedia.gldebug`, `watermedia.ytdlp.binary`, `watermedia.botguard.binary`, tests
  `watermedia.test.requireNatives`, `watermedia.test.classpath`, `watermedia.test.tmp`.

## 15. Logging, errors and hardening
- Redaction is universal (`WaterMedia.logger` → `DataTool.redact` on message, parameters and stack traces, tests
  `LoggerRedactionTest`). ⚠ Links are never censored (owner 2026-11-01), only the secrets inside them, each by its
  own shape. The one path mask happens at publication (`LogUploader.maskUser`, §12.1).
- Error policy by layer: codecs throw `CodecException`/`UnsupportedFormatException`, platforms `PlatformException`,
  players and engines `IllegalStateException` for lifecycle misuse and `IllegalArgumentException` for bad input.
  Engines log and drop bad frames instead of throwing (except `ALEngine` on AL errors). Status failures surface
  through `MediaPlayer.exception()` and the ERROR status.
- Error codes (`wm_err`, owner 2026-11-16, message form and naming in §2): `DataTool.errCode(WaterMedia.ERR_X)`
  writes the prefix and the app's log upload lists the codes it finds (§12.1).
  - Registry: the constants live in `WaterMedia.java` after the default paths: `ERR_UNKNOWN = 0` (reserved, no
    site), then one `// <PACKAGE> <first>-<last>` comment per range holding one `// Class first-last` comment per
    block over its constants. Each source file owns one block of its package range (nested types share it, and so do
    the demuxer and decoder, or the muxer and encoder, of a house-made format). Binaries declares its own in
    `WaterMediaBinaries.java` with the prefix `ERR_BIN_`.
  - Ranges and the next free block: root 1-99 (30), `tools` 100-399 (180), `api/util` 400-699 (490), `api/network`
    700-999 (770), `api/player` 1000-1999 (1340), `api/platform` 2000-3999 (2460), `api/codecs` 4000-7999 (6460),
    `bootstrap` and app 8000-8999 (8220), Binaries and extensions 9000-9999 (9130).
  - ↪ Read the block of a class from its `// Class first-last` comment in the registry file. A class added later
    sits after the last block of its range (`Pipeline` 1320-1339, `FFTransmuxer` 6370-6409, `MediaDownloader`
    8210-8219). `ThreadTool` owns no block (`safeCall` forwards its caller's code), and 4630-4639 and 5970-5999 are
    unused.
  - ⚠ A code whose site is gone stays in its block as `@Deprecated` and its number is never used again (public API). The
    blocks of the codec classes removed in the rework (`ImageReader`, `PngReader`, `FFTranscoder`...) hold only those.
  - New codes: a new site declares a new constant with the next unused value of its class block and the class
    prefix. A new class adds a `// Class first-last` comment with the next free block of its package (blocks hold
    about twice their sites, rounded up to a ten) and moves that package's "next" above. A folder outside these
    ranges needs a `RANGES` entry in the test.
  - `ErrorCodeInventoryTest` enforces it over the main sources of the core and Binaries: every site (`new
    ...Exception(`, `new ...Error(`, `LOGGER.error(`, `ThreadTool.safeCall(`) carries an `errCode(` of a declared
    constant, used by that site only, inside the range of its package and followed by `+ "Failed to`. No value or
    name repeats and every constant has its site, but `ERR_UNKNOWN` and the `@Deprecated` ones, which have none. ⚠ A
    numeric literal or a declaration with digit underscores (`4_750`) fails it.
  - ⚠ Tests that match an error message match its code too, so renumbering a site breaks them. `BootstrapProbe`
    needs the double-load message of a module to end with `is already loaded`.
- Warning codes (`wm_warn`): `WARN_*` in `WaterMedia.java`, by the same ranges but numbered apart. They are what did not
  stop the work: `Warnings.add(IT, code, message)` lists each in a `warnings()`, and `DataTool.warnCode` prints them.
- Hardening: decoder budgets (`CodecsAPI.MAX_IMAGE_BYTES`, `Limits`, per-format caps), allocation after
  validation, bounded inflate, XXE closed, hostile corpus `src/test/resources/pentest/*` (`PentestTest`, generator
  `MaliciousImages`), bounded downloads with mandatory SHA-256 (`NetRequest.download`, provisioning), HTTPS-only
  provisioning, cross-origin header stripping (Java and the FFmpeg patch), file-server token, size and storage
  limits, symlink refusal (`NOFOLLOW_LINKS`), TLauncher refusal, `DEFAULT_NETWORK_TOKEN` refused off loopback.
  ⚠ The test JVM needs heap and direct memory above `MAX_IMAGE_BYTES` (`test_max_heap`,
  `test_max_direct_memory`), else a bomb ends as OOM instead of proving the cap.

## 16. Tests (`src/test`)
- Layout: tests mirror the main packages (they reach package-private members) and share the helpers of
  `org.watermedia.test.support`. `ApiGuideExample` (root package, run by `ApiGuideExampleTest`) is the consumer
  example and uses public API only.
- ⚠ WaterMedia loads once per JVM. In-JVM tests use `MediaBootstrap.client()` / `ffmpegAvailable()` (one shared
  bootstrap in `tmp()`, a stored failure is thrown again on every call). A fresh lifecycle runs in a child JVM
  through `MediaBootstrap.runProbe(type, dir, scenario, omitBindings)`: the child must exit 0 and print
  `PROBE_OK <scenario>`, is killed at 45 s, and its failures carry its log. Jars after `omitBindings` go before its
  class path.
- Probes and scenarios (child JVMs):
  - `BootstrapProbe`: `server`, `client`, `native`, `native-failure`, `optional-failure`, `tls` (via
    `TLSLifecycleProbe.run`), `tls-empty`, `config`, `custom` (bare libraries), `custom-complete` (complete set
    with Binaries), `custom-incomplete`, `custom-bindings` (partial glue), `custom-broken`, `custom-stock`,
    `native-libva` (Linux only, reads `/proc/self/maps`),
    `native-foreign-javacpp` (JavaCPP 1.5.10 first on the class path) and `native-other-ffmpeg` (the names another FFmpeg
    leaves in `Loader.loadedLibraries`). `native`, `native-libva`, `tls`, `tls-empty` and the `custom*`
    ones load in `MediaBootstrap.tmp()` so they reuse its FFmpeg install, the rest in a `temp` folder of their
    `@TempDir`.
  - Custom FFmpeg scenarios: `BootstrapProcessTest.natives(kind, keep, broken)` fills
    `MediaBootstrap.tmp()/custom/<kind>` (`libraries`, `complete`, `incomplete`, `partial`, `broken`) with hard links
    to the bundled install (a copy only where links fail), so they cost no space, and replaces an entry whose size or
    date no longer matches its source. ⚠ Never put links to the install in a `@TempDir`: Windows refuses to delete a
    link of a DLL the test JVM has loaded. `custom-stock` runs only when the environment variable
    `WATERMEDIA_TEST_CUSTOM_FFMPEG` names a folder with a stock FFmpeg 9 shared build.
  - `WithoutBinariesProbe`: `server-no-binaries`, `client-no-binaries`, `client-custom-set` (the `complete` kind as
    the only FFmpeg of a client without Binaries).
  - `ServiceLifecycleProbe`: `platform`, `uploads`, `evicted`, `failed-probe`.
  - `AppConfigProbe`: `defaults`, `shared`, `malformed`, `override` (launched by `AppConfigTest`).
  - `FFAudioTracksTest.main` (`cdn`: the parent answers for `googlevideo.com` as the `http_proxy` FFmpeg reads).
  - `NetworkServerTest.main` (`storage-lock`), `NetworkAPITest.main` (`host`), `FFmpegLogRoutingTest.main` (`exit`).
  - `RegisteredFormatProbe` (`registered-no-ffmpeg`) and `ThumbnailsTest.main` (FFmpeg off): registered formats without
    FFmpeg. `IspcProbe`: `no-ffmpeg`, `early`, `missing`, `corrupt`, `failed-install`, `no-binaries` (one load of the
    ISPC natives per process). `WaterMediaConfigProbe`: `default`, `chosen`.
  - `PlatformSmokeTest` is a manual network harness with a `main`, not a JUnit test.
- Test seams in main code (`// TEST SEAM:` package-private constructors): `OdyseePlatform`, `YouTubePlatform`,
  `MediaDownloader(Executor, Path)`, `TextArea(Metrics, ScrollState)`.
- ⚠ Reflection by name: many tests read or reset private state through `getDeclaredField`/`getDeclaredMethod`
  (`NetworkAPI`, `NetworkServer`, `PlatformAPI`, `MRL`, `FFSource`, `FFEncoder`, `FFMuxer`, `FFMediaPlayer`, `TxMediaPlayer`,
  `ALEngine`, `GLEngine`, `VKEngine`, `RenderSystem`, `AppBootstrap`, `WaterMediaBinaries`), so a rename compiles and fails at
  run time. Grep the tests for the member before renaming it.
- Tests that touch shared state: `NetworkServerTest`, `NetworkAPITest` and `SiteListsTest` snapshot and restore the
  config fields they change. `LogUploaderTest` expects a test JVM that loads classes from a directory
  (`LogUploader.AVAILABLE`), scans the real working directory and reads the real system (`SystemInfo.read`).
  `HomeScreenTest` still starts the `WaterMedia-CacheSize` walk on its own thread. `VulkanRenderBackendTest` derives
  "the GPU offers decoding" with the same rule as `VulkanRenderBackend.createDeviceAndQueue`.
- Byte-exact checks: `PentestTest` (every refusal must start with the `(wm_err:NNNN)` of the check its fixture
  targets, an accepted file must decode or lose only the chunk under attack), `MaliciousImages` (the corpus
  generator, its `main` must reproduce every committed file byte for byte), `VP8LossyDecoderTest` (SHA-256 pins
  verified against FFmpeg's VP8 decoder), `FFStreamingTest$Segments` (pins the fix of watermedia#280),
  `FFStreamingTest$Playlists` (pins two fixes of FFmpeg PR 26456, fails on natives without them), `XCodecTest` and
  `XWriterTest` (what the codecs of 3.0 delivered before their rewrite, kept in `recorded/`: a wanted change of output
  edits its case there).
- ↪ Support helpers (`org.watermedia.test.support`), reuse them instead of hand-rolled latches, byte builders or
  contexts:
  - `Fixtures`: resource paths and constants (`MP4_H264`, `PNG_STATIC`, `GIF_ANIMATED`, `JPEG_GRAY`, `M3U_IPTV`...),
    `readAll`, `fileUri`, media generators (`wav`, `tone`, `level`, `dubbed`, `segment`, `transportSegments`, `webm`,
    `clip`, `covered`, `holed`, `rotated`, `sine`). `CountedMedia` writes media whose pictures and samples tell their own
    number, to know exactly what plays.
  - `MediaBootstrap` (above), `MediaProbe` (reads a written file back with libavformat), `PlayerWait`
    (`awaitStatus`, `awaitCondition`), `LogCapture` (TRACE capture of a named logger), `OpenALContext` (skips
    without OpenAL).
  - HTTP origins: `LocalHttp` (loopback `HttpServer`, `respond`, `respondRange`, `freePort`), `IdleOrigin`
    (keep-alive HTTP/1.1 that resets or goes silent on an idle connection, counts `requests`, `cuts` and
    `connections`), `RtspOrigin` (RTSP camera that closes a silent session), `Origin` (one body under every path: ranges, an endless feed, `hold(answered)`/`release` to park requests).
  - Pixels and bytes: `YuvFrames`, `ImageBytes` (PNG/RIFF builders, bit writer), `PamImage`, `PixelDiff`,
    `DdsFixture`, `BcBlocks` (decodes BCn), `Vp8BoolEncoder`, `RecordingBackend` (GPU-less `RenderBackend` that records calls).
  - Codecs: `PictureReader` (walks an image through its `Demuxer`), `CodecRoute`/`CodecRoutes` + `Recorded` (compare a
    demuxer and its decoder with `recorded/*.txt`), `ToyFormat` (formats a mod would register, counting what stays open and what decodes),
    `RegisteredFormats` (none or only the toy ones while it is open). ⚠ A registered format stays for the whole JVM and makes every HTTP input ask
    once more, so a test that counts requests or holds an origin says which case it is.
    `Timeline` is a host clock for the players.
- Fixtures (`src/test/resources`): `gif/`, `jpeg/` (`1.jpg` to `4.jpg` and `6.jpg` progressive, `7.jpg` baseline 4:2:0,
  `raw/*.pam` references), `png/` (+`raw/`), `webp/{lossless,lossy,animated}`, `netpbm/`, `svg/` (+`png/` renders),
  `mp4/fibonaccisongh264.mp4`, `m3u/iptv_sample.m3u8`, `pentest/{dds,gif,jpeg,netpbm,png,svg,webp}`, `recorded/`
  (results of the old codecs as text, plus the short clips they were taken from), `log4j2.xml`.
  `src/test/tools/GeneratePngReference.java` and `GenerateJpegReference.java` write the references (Java source
  launcher). ⚠ `.gitattributes` marks `pentest/**` and every `*.pam` `-text`: a byte-exact fixture without a zero
  byte in its first 8000 bytes is sniffed as text and rewritten to CRLF by a checkout with `core.autocrlf=true`.
- Conditions that skip a test:
  - Natives are optional unless `-Prequire_natives=true` (`watermedia.test.requireNatives`, set by the CI native
    matrix, §4). ⚠ Except the `BootstrapProcessTest` scenarios `native`, `tls` and `tls-empty`: They always need the
    host's bundled FFmpeg archive and fail on a platform without one.
  - GPU tests need a real GL or VK context (LWJGL stack `test_lwjgl_stack`).
    `VKEngineTest.Decoded.playerDecodesOnTheDevice` and `twinDecodesForADeviceWithoutQueues` are skipped with the
    Khronos validation layer installed (run with `VK_LOADER_LAYERS_DISABLE=~all~`). ⚠ No CI leg has a Vulkan device,
    so they only run on a dev machine.
  - OpenAL tests need a device or `ALSOFT_DRIVERS=null` (CI sets it, the dev machine has no audio device).
  - Symlink tests skip where `Files.createSymbolicLink` fails. `SiteListsTest.ShareStrings` and the share cases of
    `WaterPlatformTest` are Windows only. `FFAudioTracksTest` aborts its `Embedded` and `Separate` cases when no
    Java Sound line plays mono S16 at 48 kHz.
- Retries: `PlatformSearchTest.Discard.typedQueryWaitsForTheNextKey`, `FFControlContractTest.Loading.speedBeforeStart`
  and the rendering check of `FFHoldResumeTest.LongHold` are the clock-dependent cases that retry. Bracketed
  system-clock checks (`ServerMediaPlayerTest`, `FollowerClockTest`) need none.
- Test folder (owner 2026-12-06): `MediaBootstrap.ROOT` = `<java.io.tmpdir>/watermedia-test` is the one folder the
  tests keep. `MediaBootstrap.tmp()` claims a numbered folder of it (`0`, `1`...) with a `.lock` file lock held until
  the JVM exits, so a run alone always reuses `0` and its FFmpeg install. The claim deletes the folder's `cache`
  (its keys hold loopback ports another run can get again). A probe gets the folder of the JVM that started it.
  ⚠ Never give a test JVM a fresh `Files.createTempDirectory` as its WaterMedia `tmp` (86 MiB of FFmpeg each): a
  `@TempDir` is fine only for a load that extracts nothing.
- Binaries tests (`binaries/src/test/java`): `NativeProvisionTest` (checksums, trust pins, installs, the ISPC archives
  of the jar, overrides, generations, BotGuard archives) and `RepackToolTest` (runs `RepackFFmpeg.java` and
  `PackISPC.java` in a child JVM). Without ISPC natives in the build, the case that installs every archive is skipped.

## 17. Resources and assets
- Shaders `assets/watermedia/shaders/`: `colorimetry.glsl` (shared library, included), `opengl/convert.vert` +
  `gray|nv|yuv3|yuva|yuyv.frag` (`GLEngine`, GLSL 150 core), `opengl/ui.*`, `opengl/sdf.*` (`OpenGLRenderBackend`),
  `vulkan/convert.comp`, `vulkan/ycbcr.comp` (`VKEngine`, GLSL 450, shaderc at runtime), `vulkan/ui.*`,
  `vulkan/sdf.*` (`VulkanRenderBackend`). No precompiled SPIR-V.
- `font/jetbrainsmono-{semibold,extrabold}.ttf`, `textures/banner.png`, `textures/duck/00..07.png`,
  `sounds/duck.ogg`, `catalog/uris.json` (groups of `{name, uris[]}`), `catalog/iptv.json` (`{generatedAt,
  channels[]}`), `META-INF/licenses/javacpp-LICENSE.txt` and `jetbrainsmono-LICENSE.txt` (SIL OFL 1.1).
- Binaries resources: `libs/ffmpeg-{windows,windows-arm64,linux,linux-arm64,macos,macos-arm64}.zip.xz`,
  `libs/ispc-<platform>.zip.xz` with `META-INF/ispc-<platform>.properties` (from `build/ispc`, when compiled),
  `META-INF/botguard-pins.properties`, `META-INF/ffmpeg-manifest.properties` (from `tools/`, its archives from
  `build/ffmpeg`), 11 license texts under `META-INF/licenses/`, loader metadata.

## 18. Documentation map
- `docs/DOCS-EN-US.md`: the API guide (introduction, version schema, use-case indexes incl. hard rules for AI
  agents, 0 setup, 1 startup, 2 managing links, 3 playing media, 4 uploading and downloading files, 5 codecs).
  - Owner rules 2026-11-05: config fields are not explained there. Each area lists its fields in a `> [!NOTE]`
    pointing at their `watermedia.toml` comments, hardware needs go in `> [!IMPORTANT]`, and under a heading the
    order is warning, note, text.
  - Translations (§0) are block for block with byte-identical code blocks and anchors rewritten to the translated
    headings (GitHub rule: lowercase, keep letters, digits, `-` and `_`, spaces become `-`). ES-AR uses voseo and
    porteño idioms.
- GitHub wiki (`SrRapero720/watermedia.wiki`): built whole from `docs/DOCS-<LANG>.md` (owner 2026-12-27: one file per
  language, no clone in the project). `.github/workflows/wiki.yml` runs `scripts/BuildWiki.ps1` when a doc, the script or
  the workflow changes on `master`, and pushes the pages that changed. An edit made on the wiki itself is lost there.
  - Each numbered `#` heading starts a page, named after the English one (`1. STARTUP` is `<LANG>-1-Startup`). The text
    before `# 0` is `<LANG>-Home`. ⚠ Renaming an English `#` heading changes the URL of that page in every language.
  - Sidebars come from the `#` and `##` headings, in sentence case except the names in `$names`. A new language needs its
    row in `$languages`, both at the top of the script.
  - It fails, and publishes nothing, on a link to a missing heading or when a translation has other numbered sections.
  - Before pushing a doc change run `pwsh scripts/ai/check-translations.ps1` (byte-identical code blocks, heading levels,
    badges, links, no dashes or NUL bytes). `pwsh scripts/BuildWiki.ps1 -Out <empty folder>` previews the pages.
- `README.md`: landing page. Supported platforms and OSes are centered icon rows (`<p align="center"
  style="text-align: center;">` of `<img>` with `width`, `height`, `alt` and `title`): 128x128 pixel art from
  `docs/assets/` (platforms at 48 px, OSes at 64 px). `binaries/README.md` reads its own copies in
  `binaries/docs/assets/`. ⚠ Icons go by absolute `raw.githubusercontent.com/.../master/docs/assets/` links, since
  the stores receive the README as is: a new icon shows only after its push. ↪ A new platform adds its icon to the
  row.
- `WATER.md`: `water://` spec. `binaries/tools/NATIVE_REBUILD.md`: native rebuild, repack, ISPC build, reviewed CVEs.
  `TODO.md`: future features. `PENDING.md`: review ledger.

## 19. Known gaps and disabled code
- Disabled: libplacebo deinterlace (`Placebo.OPTIONS`), `@SuppressWarnings("deprecation")` on `VKEngine.twinStep`
  (`lock_queue`).
- Not implemented (by design, tracked in `TODO.md`): the VK `preload`/`frame` fast path, HDR tone mapping on
  software engines, AV2 downloads. Only `GLEngine` and `VKEngine` take BCn blocks, the software engines refuse them.
- Codec limits (§6.2): JPEG 12-bit/CMYK/arithmetic/lossless, SVG text/use/clip/mask/filter/radial, WebP ANIM
  background and VP8 scaling bits, PNG 16-bit output and ICC application, GIF LZW min code 1.
- Platform notes: the site lists judge only the link of an MRL, so `PlatformAPI.fetch`/`search` called directly,
  platform thumbnails that are not opened as an MRL and resolved sources are never checked. Mature checks exist only where the service exposes a flag.
  Sendvid and yt-dlp resolves can hold a loader thread for 60/120 s. Twitch persisted-query hashes rotate.
  The FFmpeg natives of macOS declare macOS 15.0 as their minimum (`LC_BUILD_VERSION`) because their rebuild sets no
  `MACOSX_DEPLOYMENT_TARGET`, and whether an older macOS loads them is untested. The ISPC ones declare 11.0.
- App notes: downloads write no subtitles and try a GPU encoder only when the download starts. `TextField` has no
  caret movement or selection. The other app limits are marked ⚠ in §12.
- Library notes: `GLEngine.drainOne` clears `pending` without a lock (possible lost frame, unverified).
  `FFTool.startTLS` never deletes a `watermedia-ca-*.pem`, so a truststore that changes (a JVM update) leaves its
  previous bundle in `tmp`. `codecs.ffmpeg.trackPacketReads` is a dead key. Bare libraries in `codecs.ffmpeg.customPath` are ignored on macOS (a
  complete set works): a fix copies the glue into a folder beside links to the user's dylibs, so `@loader_path`
  resolves to them (untested without a Mac).
- Loader notes: on Fabric an unrelocated JavaCPP of another mod can replace ours (§6.1 "Foreign JavaCPP"). Windows Smart App Control blocks the unsigned natives (watermedia#281: `UnsatisfiedLinkError` "An
  Application Control policy has blocked this file" on `jniavformat.dll`, now `jniwmavformat.dll`, `wm_err:4020`).
