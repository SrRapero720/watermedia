![WATERMeDIA banner](https://raw.githubusercontent.com/SrRapero720/watermedia/master/src/main/resources/assets/watermedia/textures/banner.png)

<p align="center" style="text-align: center;">
<a href="https://www.curseforge.com/minecraft/mc-mods/watermedia"><img src="https://cf.way2muchnoise.eu/watermedia.svg?badge_style=for_the_badge" alt="CurseForge downloads"></a>
<a href="https://www.curseforge.com/minecraft/mc-mods/watermedia/files"><img src="https://img.shields.io/curseforge/v/869524?style=for-the-badge&label=CURSEFORGE&labelColor=2d2d2d&color=e04e14" alt="CurseForge"></a>
<a href="https://modrinth.com/mod/watermedia"><img src="https://img.shields.io/modrinth/v/watermedia?style=for-the-badge&logo=modrinth&label=MODRINTH&color=1bd96a" alt="Modrinth"></a>
<br><br>
<a href="https://jitpack.io/#SrRapero720/watermedia"><img src="https://img.shields.io/jitpack/version/com.github.SrRapero720/watermedia?style=for-the-badge&label=JITPACK&color=34495e" alt="JitPack"></a>
<a href="https://discord.gg/VsVZPUWWYr"><img src="https://img.shields.io/discord/486853064284831744?style=for-the-badge&logo=discord&logoColor=white&label=DISCORD&color=7289DA" alt="Discord"></a>
</p>

<h1 style="color: #EB622B;"><strong>📕 OVERVIEW</strong></h1>

WATERMeDIA is a multimedia library with a well designed API: it plays videos, music, live streams, pictures and
animations, and decodes and encodes them, rendering with OpenGL and Vulkan and playing sound through OpenAL.
Pictures go through our own pure-Java decoders and everything else through _FFmpeg_, bundled in the companion mod
[_WATERMeDIA: Binaries_](https://www.curseforge.com/minecraft/mc-mods/watermedia-binaries). Nothing to compile or
install, just plug and play.

Supports Forge, NeoForge and Fabric on every Minecraft version from 1.18.2 to 26.3 that runs on Java 17 or newer,
on clients and dedicated servers. It also runs outside Minecraft: opening the jar launches a full media player, and
any Java app can embed the API.

<h1 style="color: #EB622B;"><strong>🛠️ FEATURES</strong></h1>
Depends on the mod you're using and only works when its developer wires it in. Ask its author.

- 🎬 Videos and music play with _FFmpeg_ 9, bundled in _WATERMeDIA: Binaries_ for Windows and Linux (x64,
  ARM64) and macOS (Intel, Apple Silicon)
- 🖼️ Our own pure-Java picture decoders: PNG, APNG, JPEG, GIF, WebP (animated too), SVG and Netpbm. Safe by
  design, they use far less CPU and VRAM, and many animations can play at once without stuttering the game
- ⚡ Hardware video decoding on NVIDIA, AMD, Intel and macOS, falling back to software when the GPU struggles
- 🌋 Vulkan rendering next to OpenGL, ready for Minecraft 26.x. On Vulkan, H.264, H.265 and AV1 videos decode and
  draw right on the GPU, never touching RAM
- 🌈 HDR and 10, 12 and 16-bit videos look natural on regular screens, and every video keeps its real colors, from
  old SD clips to wide-color videos and phone or webcam recordings
- 💾 Disk cache for videos and pictures: fast and reliable loads that save bandwidth
- 📡 Live streams (HLS and DASH) and IPTV playlists, which open as a channel list
- 🌐 Support for popular online platforms (YouTube, Twitch, Kick, BiliBili, TikTok, Twitter (X) and more), with
  safeguards for mature content where the platform exposes it
- 🖥️ Runs on dedicated servers. Install it there only when the mod using WATERMeDIA requires it server-side; it
  brings an optional file server that shares uploaded media with players through `water://remote/` links
- 🗣️ Videos with a separate audio track play in sync, unlocking higher qualities on platforms like YouTube. Dubbed
  videos play their original language, or the one you prefer, and you can switch languages while watching\*
- 🎚️ Pick the quality, change the speed, seek precisely, loop, and lower the resolution of distant screens to save
  VRAM\*
- 🔊 Positional audio that fades with distance. Stereo screens can play each side from its own edge, and extra
  speakers can play a screen's sound anywhere without loading it twice\*
- ⏱️ Synchronized playback through a server clock, so everyone watches the same moment\*
- 🔍 Search videos by keyword on YouTube, Twitch, Kick and Imgur\*
- ⏪ Playback backwards, sound included\*
- 🖼️ Thumbnails for videos and songs whose platform brings none\*
- 🎥 Record videos with sound to MP4, MOV, MKV, WebM, Ogg, MP3 and M4A, save pictures and animations as PNG, APNG and
  GIF, and change files from one format to another\*
- 🔒 HTTPS media checks certificates, and tokens, passwords and login data never reach the logs

<h1 style="color: #EB622B;"><strong>🌐 SUPPORTED PLATFORMS</strong></h1>
Supports direct links to static files from file buckets and all next platforms:

<p align="center" style="text-align: center;">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/youtube2.png" width="48" height="48" alt="YouTube" title="YouTube">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/twitch.png" width="48" height="48" alt="Twitch" title="Twitch">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/kick.png" width="48" height="48" alt="Kick" title="Kick">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/bilibili.png" width="48" height="48" alt="BiliBili" title="BiliBili">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/odysee.png" width="48" height="48" alt="Odysee" title="Odysee">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/dtube2.png" width="48" height="48" alt="D.Tube" title="D.Tube">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/vidlee.png" width="48" height="48" alt="VidLii" title="VidLii">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/twitter.png" width="48" height="48" alt="Twitter (X)" title="Twitter (X)">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/bluesky.png" width="48" height="48" alt="Bluesky" title="Bluesky">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/tiktok2.png" width="48" height="48" alt="TikTok" title="TikTok">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/facebook.png" width="48" height="48" alt="Facebook" title="Facebook">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/instagram.png" width="48" height="48" alt="Instagram" title="Instagram">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/soundcloud.png" width="48" height="48" alt="SoundCloud" title="SoundCloud">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/newgrounds2.png" width="48" height="48" alt="Newgrounds" title="Newgrounds">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/imgur.png" width="48" height="48" alt="Imgur" title="Imgur">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/lightshot2.png" width="48" height="48" alt="Lightshot" title="Lightshot">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/medal.png" width="48" height="48" alt="Medal" title="Medal">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/streamable.png" width="48" height="48" alt="Streamable" title="Streamable">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/sendvid.png" width="48" height="48" alt="Sendvid" title="Sendvid">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/googoodrive.png" width="48" height="48" alt="Google Drive" title="Google Drive">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/dropbox.png" width="48" height="48" alt="Dropbox" title="Dropbox">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/mediafire.png" width="48" height="48" alt="MediaFire" title="MediaFire">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/porkhub.png" width="48" height="48" alt="PornHub" title="PornHub">
</p>

<h1 style="color: #EB622B;"><strong>🧩 MODS USING WATERMeDIA</strong></h1>

<table width="100%" style="width: 100%">
  <tr><th>Mod</th><th>Author</th><th>Link</th></tr>
  <tr><td>🖼️ WaterFrames</td><td>SrRapero720</td><td><a href="https://mods.cf/834607">CurseForge</a></td></tr>
  <tr><td>📺 WaterVision</td><td>SrRapero720</td><td><a href="https://mods.cf/1167473">CurseForge</a></td></tr>
  <tr><td>🧱 FancyMenu</td><td>Keksuccino</td><td><a href="https://mods.cf/367706">CurseForge</a></td></tr>
  <tr><td>🖼️ LittlePictureFrames</td><td>CreativeMD</td><td><a href="https://mods.cf/435557">CurseForge</a></td></tr>
  <tr><td>🏺 Vista</td><td>MehVahdJukaar</td><td><a href="https://mods.cf/1368607">CurseForge</a></td></tr>
  <tr><td>⏪ WaterFrames: Backported Edition</td><td>Toshayo</td><td><a href="https://mods.cf/1178892">CurseForge</a></td></tr>
  <tr><td>📽️ Holographic Renderers</td><td>Mysticpasta1</td><td><a href="https://mods.cf/532110">CurseForge</a></td></tr>
  <tr><td>📽️ BBS CML Edition</td><td>McHorse</td><td><a href="https://mods.cf/1392794">CurseForge</a></td></tr>
  <tr><td>💻 Conditional Videos</td><td>MateoF024</td><td><a href="https://mods.cf/1521845">CurseForge</a></td></tr>
  <tr><td>⏯️ Owleaf PlayBack</td><td>Owleaf_Studio</td><td><a href="https://mods.cf/1224054">CurseForge</a></td></tr>
</table>

<h3 style="color: #EB622B;"><strong>🏅 Special mentions</strong></h3>

- VideoPlayer (not maintained)

<h1 style="color: #EB622B;"><strong>📦 WATERMeDIA: BINARIES</strong></h1>

_FFmpeg_ natives and a few extra shared libraries ship in the companion mod
[_WATERMeDIA: Binaries_](https://www.curseforge.com/minecraft/mc-mods/watermedia-binaries). Its sources live in [Github](https://github.com/SrRapero720/watermedia-binaries).

- Minecraft requires it for a better experience on client-side, server-side is optional
- Standalone apps is up to the developer

<h2 align="center" style="color: #EB622B; text-align: center;"><strong>⚡ SUPPORTED OS</strong></h2>
<p align="center" style="text-align: center;">
<br>
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/windows64.png" width="64" height="64" alt="Windows x64" title="Windows x64">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/mac64.png" width="64" height="64" alt="macOS Intel" title="macOS Intel">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/macarm.png" width="64" height="64" alt="macOS Apple Silicon" title="macOS Apple Silicon">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/linux64.png" width="64" height="64" alt="Linux x64" title="Linux x64">
<img src="https://raw.githubusercontent.com/SrRapero720/watermedia/master/docs/assets/linuxarm.png" width="64" height="64" alt="Linux ARM" title="Linux ARM">
<br>
Windows ARM64 works too. Android isn't supported.
</p>

<h1 style="color: #EB622B;"><strong>🎮 CREATE YOUR SERVER AT LOW PRICES</strong></h1>

KineticHosting, our partners in hosting solutions, are great to make a server and start sharing multimedia with
your friends with all the mods listed above.

![KineticHosting sponsor](https://i.imgur.com/GPwmO5S.png)

<h1 style="color: #EB622B;"><strong>⁉️ FAQ</strong></h1>

- **¿Does WATERMeDIA run on servers?**
  - *Yes, since 3.0 it loads on dedicated servers. WATERMeDIA: Binaries is optional there*
- **¿Do I still need VLC?**
  - *No. VLC was replaced by FFmpeg, bundled in WATERMeDIA: Binaries, and uninstalling VLC is safe*
- **¿Why do videos stutter?**
  - *Turn hardware decoding off in `config/watermedia.toml`*
- **¿Can I use my own FFmpeg?**
  - *Yes, put the folder of your FFmpeg 9 build (GPL ones too) in `codecs.ffmpeg.customPath`*
- **¿Why are some videos blocked?**
  - *Mature content is blocked by default, and the site whitelist or blacklist can leave a site out; see FOR USERS*
- **¿Why does the game stop at startup with TLauncher?**
  - *TLauncher is not supported, and the game stops when it's detected*
- **¿Where do I report bugs?**
  - *On [GitHub Issues](https://github.com/SrRapero720/watermedia/issues) or [Discord](https://discord.gg/VsVZPUWWYr)*

<h1 style="color: #EB622B;"><strong>🙋 FOR USERS</strong></h1>

WATERMeDIA keeps its settings in `config/watermedia.toml`, inside your game folder (or your server folder on a
dedicated server). It's created on the first launch with a comment above every field. Edit it while the game is
closed, and your changes apply the next time it starts. Each name below is a `[section]` plus a field:
`player.cacheBudget` is `cacheBudget` under `[player]`.

<h2 style="color: #EB622B;"><strong>📤 ENABLE THE FILE SERVER</strong></h2>
This feature lets players upload their own multimedia (videos, images, audio) using your server as a file storage, shareable using `water://remote/<id>` across all mods that uses WATERMeDIA as a dependency.

**THIS SERVER IS DISABLED BY DEFAULT**, you must enable it on the configuration file inside your game instance folder.

**YOU MUST OPEN A NEW PORT**, default port is 25572, on singleplayer worlds you have to open in your NAT a port from your public IP and share it on the configuration file to everyone that wants join your local world.

On dedicated hosting like **KineticHosting** (easier on their panel) or any other hosting, you must open a port in the control panel, if your host only gives you random ports, you can change the default port of watermedia in the configuration file.

<h3 style="color: #EB622B;"><strong>⚡ HOW TO ENABLE IT</strong></h3>
On the server or your local config, set these fields in `config/watermedia.toml`, with your server's public IP or domain in `remoteUrl`:
   
```toml
   [network]
       # use ALWAYS to have the server in singleplayer or OFF to disable it
     server = "DEDICATED" 
       # Highly recomended to use the server address to ensure port availability
     serverBindAddress = "0.0.0.0" # your server IP or your public IP
       # File server port
     serverPort = 25572 # If the port is closed, server will crash when is turned on
       # Access token to upload and download files, this MUST be on your server and your modpack config file
     token = "a-long-secret-only-you-know" # this prevents scrappers and bots, update it with your modpack updates.

       # THIS IS THE PART YOU MUST CHANGE TO ALL THE PLAYERS, MODPACK CONFIG
     remoteUrl = "http://play.example.com:25572/" # Address that points to your file server, same as your server IP or host, the numbers after the colon is the port
     
   ```
<h3 style="color: #EB622B;"><strong>ℹ IMPORTANT</strong></h3>
- The server won't start for outside players while `token` keeps its default value. Change it on every server
  update to keep strangers from uploading.
- When it starts, the server checks its port: it must be free, and `remoteUrl` must answer from that same server.
  If the port is closed or the address is wrong, it stays off and the log says why.
- Each upload can weigh up to 8 MB (`maxUploadSize`, 0 means no limit) and all of them together up to 1024 MB
  (`maxStorageSize`).
- Uploaded files land in `watermedia/files` inside the server folder; delete them there to free space.
- It speaks plain HTTP, so put it behind your own HTTPS proxy when it faces the internet.
- `server = "ALWAYS"` also runs it from your own game, for worlds you host yourself.

<h2 style="color: #EB622B;"><strong>🖥️ STANDALONE APP</strong></h2>

The WATERMeDIA jar is also a desktop media player. With Java 17 or newer installed, double click it, or run
`java -jar watermedia-<version>.jar` from a terminal.

- **Play media** opens any link or file path, or searches by keyword. The sample tiles try links from every
  supported platform, and **Television** opens live TV channels by region.
- Keep _WATERMeDIA: Binaries_ in the same folder to play videos and music; without it, only pictures and animations
  play.
- The first launch downloads a few libraries, so it needs internet that time.
- It draws with Vulkan and falls back to OpenGL when Vulkan fails. Write `engine=OPENGL` in `config/app.properties`
  to always use OpenGL.
- **Cleanup cache** empties the media cache, the same one your game uses.

<h3 style="color: #EB622B;"><strong>🐞 BUG REPORTS AND LOGS</strong></h3>

Something broke in your game? Open the app from your Minecraft `mods` folder and pick **Upload Logs** (`U`):

1. It finds your `latest.log`, the newest crash report, the newest JVM crash file (`hs_err_pid`) and your WATERMeDIA
   config files.
2. It hides tokens, passwords, login data and your user name in folder paths, then uploads the files to
   [mclo.gs](https://mclo.gs).
3. Write a title and tell what happened. The issue page opens with the report already filled in, and a copy stays
   in your clipboard in case the page comes up empty.

Files over 10 MB or 25,000 lines don't upload, so share those by hand. You can always send `logs/latest.log` and the
`crash-reports` folder from your game folder on [GitHub Issues](https://github.com/SrRapero720/watermedia/issues) or
[Discord](https://discord.gg/VsVZPUWWYr).

<h2 style="color: #EB622B;"><strong>💾 CONFIGURE CACHE SIZE</strong></h2>

Downloaded videos and pictures stay on disk, so they load faster next time and save bandwidth. They live in
`watermedia/cache` inside your system's temporary folder (`%TEMP%` on Windows, `/tmp` on Linux), and deleting it
while the game is closed is safe.

- `player.cacheBudget`: disk space for the whole cache, in MB (8192 by default). Once it's full, the oldest files
  leave first.
- `codecs.ffmpeg.cacheMaxResponse`: the biggest video or music file it keeps, in MB (10 by default). Bigger files
  stream every time.
- `player.watertx.cache` and `codecs.ffmpeg.cache`: set them to `false` to stop caching pictures or videos.
- `player.watertx.cacheCodec`: how animations and large pictures are kept for the GPU. `BC7` looks best, `BC3` saves
  faster at the same size and `BC1` takes half the space, for images without transparency.
- `player.watertx.texturesBudget`: video memory for smooth animations, in MB (32 by default). Set it to 0 when your
  GPU runs short on VRAM.

<h2 style="color: #EB622B;"><strong>🚦 WHITELIST, BLACKLIST AND MATURE CONTENT</strong></h2>

Choose which sites can play under `[player.whitelist]` and `[player.blacklist]`:

```toml
[player.whitelist]
  enable = true
  sites = ["youtube.com", "youtu.be", "192.168.0.1"]
  trustLocal = true

[player.blacklist]
  enable = true
  sites = ["pornhub.com"]

[platforms]
  allowMatureContent = true
```

- `whitelist`: once `enable` is `true`, only links from its `sites` play. It stays off while `sites` is empty and
  `trustLocal` is `false`.
- `trustLocal`: also plays what you host yourself: `water://local` and `water://remote` links, local files,
  `localhost`, local network IPs and `.local` names.
- `blacklist`: once `enable` is `true`, links from its `sites` never play, even when the whitelist allows them.
- `water://global` links always play, and no list can block them.
- Both lists start off. The whitelist already names YouTube, Twitch, Imgur and Kick, sites that mark their mature
  content.
- A config file from an older version doesn't get these tables by itself: copy them from the example above.
- `sites` takes hostnames, IPs or IP ranges, like `website.com`, `192.168.0.1` or `192.168.0.0/16`. Only the hostname of a
  pasted link counts, never its path.
- `website.com` covers the whole site, subdomains included (`some.website.com`, `another.website.com`), while
  `some.website.com` covers only that subdomain and never `website.com` itself.
- Only the link you paste is checked: short links need their own entry (`youtu.be` next to `youtube.com`), and the
  servers a site streams from need none.
- `allowMatureContent`: mature videos and streams stay blocked until you set it to `true`. It works where the
  platform marks them, such as Kick, Twitch or Twitter (X), and PornHub needs it to play at all. To allow mature
  streams and still keep a site out, add that site to the blacklist, as in the example above.

<h1 style="color: #EB622B;"><strong>💻 FOR DEVELOPERS</strong></h1>

Two classes do the work: `MRL` (Multimedia Resource Location) resolves a link into its sources, qualities and
metadata, and `MediaPlayer` plays it through the engines you pick (`GLEngine`, `VKEngine`, `ALEngine` and more).

```java
MRL mrl = PlayerAPI.mrl(URI.create("https://imgur.com/gallery/snow-ducks-YcDd9x"));

// IN A TICK-LOOP METHOD
if (mrl.status() == MRL.Status.LOADED) {
    MediaPlayer player = PlayerAPI.player(mrl,
            () -> PlayerAPI.glEngine(renderThread, renderExecutor),
            () -> PlayerAPI.alEngine());
}
```

- `PlayerAPI`: media playback and display
- `PlatformAPI`: web platform support for loading and searching media
- `NetworkAPI`: host and remote storage for private media
- `CodecsAPI`: reads, writes and converts media without a player, with our own picture and animation codecs and
  _FFmpeg_ for video and sound

The full API guide lives on the [wiki](https://github.com/SrRapero720/watermedia/wiki) in
[English](https://github.com/SrRapero720/watermedia/wiki/EN-US-Home),
[Español (México)](https://github.com/SrRapero720/watermedia/wiki/ES-MX-Home),
[Español (Argentina)](https://github.com/SrRapero720/watermedia/wiki/ES-AR-Home),
[Português (Brasil)](https://github.com/SrRapero720/watermedia/wiki/PT-BR-Home),
[Русский](https://github.com/SrRapero720/watermedia/wiki/RU-RU-Home) and
[简体中文](https://github.com/SrRapero720/watermedia/wiki/ZH-CN-Home). Artifacts are on
[JitPack](https://jitpack.io/#SrRapero720/watermedia).

<h1 style="color: #EB622B;"><strong>💰 DONATIONS</strong></h1>

Thank you for using WATERMeDIA! 🫶 Every donation, big or small, helps us keep it free, updated and growing with
every new Minecraft version.

[![Support me on Patreon](https://img.shields.io/badge/Patreon-F96854?style=for-the-badge&logo=patreon&logoColor=white)](https://patreon.com/SrRapero720)
[![Support me via Paypal](https://img.shields.io/badge/PayPal-00457C?style=for-the-badge&logo=paypal&logoColor=white)](https://paypal.me/SrRapero720)
[![Support me on Ko-Fi](https://img.shields.io/badge/Ko--fi-F16061?style=for-the-badge&logo=ko-fi&logoColor=white)](https://ko-fi.com/srrapero720)
[![Support me via Revolut](https://img.shields.io/badge/REVOLUT-DONATE%20DIRECTLY-191C1F?style=for-the-badge&logo=revolut&logoColor=black&labelColor=ffffff)](https://revolut.me/srrap720)

> Please consider donating to the [_FFmpeg_ developers](https://www.ffmpeg.org/donations.html) too. Every video
> WATERMeDIA plays goes through their work, and this project wouldn't exist without them.

<h1 style="color: #EB622B;"><strong>⚖️ LICENSE</strong></h1>

WATERMeDIA and _WATERMeDIA: Binaries_ are under the
[_Defensive Public Source (Non-Commercial) License v1.0.1_](https://github.com/SrRapero720/watermedia/blob/master/LICENSE.md).
Copyright SrRapero720 (https://github.com/SrRapero720).

Permitted non-commercial usage (included and not limited to modpacks or server packs). Commercial use is forbidden;
contact us to use WATERMeDIA for commercial purposes.

The third-party libraries both mods ship keep their own licenses; read them in the
[WATERMeDIA](https://github.com/SrRapero720/watermedia) and
[_WATERMeDIA: Binaries_](https://github.com/SrRapero720/watermedia-binaries) repositories before redistributing.
