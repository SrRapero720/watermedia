# WATER PROTOCOL SPECIFICATION
`water://` is a URI scheme designed to efficiently retrieve media content from diferent sources without requesting
extra arguments on the current API.

## URI Structure
A `water://` URI consists of the following components:
```water://<source_type>/<media_id>```
- `<source_type>`: Indicates the type of source from which the media is to be retrieved. Supported source types are:
  - local: the current working directory of the application, e.g., `water://local/config/song.mp3` translates into `./config/song.mp3`
  - remote: fetchs the file from the remote server, e.g., `water://remote/xyz12345.mp4`, where `xyz12345` is the media ID on the remote server, it never uses paths.
  - global: fetchs the file from our global server, e.g., `water://global/abcd6789.jpg`, where `abcd6789` is the media ID in the global server.
  - virtual: a picture WATERMeDIA takes from a media that has no thumbnail, e.g., `water://virtual/<hash>-0-thumbnail`. See [Virtual thumbnails](#virtual-thumbnails).

- `<media_id>`: A unique identifier for the media content. The format of the media ID may vary depending on the source type.


## Examples
- Local File: `water://local/images/photo.png` retrieves the file `photo.png` from the `images` directory in the current working directory.
- Remote File: `water://remote/xyz12345.mp4` retrieves the media file with ID `xyz12345` from the remote server.
- Global File: `water://global/abcd6789.jpg` retrieves the media file with ID `abcd6789` from the global server.

## Virtual thumbnails
`MRL.Source.thumbnail()` gives a `water://virtual/<hash>-<index>-thumbnail` address when the platform brings no thumbnail for a
video or a sound, and it opens like any other link: `PlayerAPI.mrl(source.thumbnail())`.
- `<hash>` is the SHA-256 of the address of the MRL in lowercase hexadecimal, and `<index>` the position of the source in it.
- The picture is taken when the address is opened: a frame at 10% of a video, the first one of a live video, or the cover of a song. It is a PNG of up to 640x360.
- The MRL it comes from must be loaded in the same process, or the picture must still be in the cache, which never serves the one of a local file by itself. Otherwise it ends in `ERROR`, and tries again by itself once that MRL loads. A media without a picture ends in `ERROR` too.
- The whitelist and the blacklist judge the link of the media, so a blocked one has no thumbnail. Only the scheme and host of that link are stored with the picture.
- It expires with its MRL, or after 7 days (10 minutes for a live one) when the MRL never does. Reloading the MRL drops it.
- Do not save or send the address: ask the source for it each time.
- Images, sources of unknown type and installs without FFmpeg give `null` instead.

## Important Notes
Remote and Global source types do not support file paths; only media IDs are used to identify the content.

