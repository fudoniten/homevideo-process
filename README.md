# homevideo-process

Turns ripped home video discs into videos in Immich.

The pipeline:

1. A disc goes into a drive on a ripper host (nixos-config
   `services/disc-ripper`, on telly). The ripper copies the whole disc,
   ejects it, and uploads the copy to `homevideo-ingest` (thecitadel-infra
   `apps/homevideo`). The service puts it in `homevideo/inbox/<sha256>/` on
   the burg desktop share.
2. **This service** runs in the cluster with the share mounted. For each
   disc it pulls the recordings out of the image, deinterlaces them and
   encodes each one to H.264/AAC MP4. It writes the clips to
   `homevideo/videos/<short id>/`, marks the disc `done/<sha256>` and
   deletes the image. Then it uploads the clips to Immich, in one album per
   disc.

Next: transcription (Mandarin plus Hangzhouhua/Xiaoshanhua) and an
LLM-written title and summary for each disc.

## On the share

```
homevideo/
  inbox/<sha256>/      disc copies waiting: disc.iso (or disc.bin + disc.cue),
                       disc.json (kind, label, ...), disc.map, rip.log
  videos/<short id>/   <short id>-NN.mp4 per recording, clips.json, disc.json
  done/<sha256>        empty: the disc is finished; rippers won't send it again
  failed/<sha256>/     a disc that couldn't be read, with error.txt
                       (move it back to inbox/ to retry)
```

`clips.json` records what each clip came from, its duration, ffmpeg's
warnings for a damaged disc, and what was uploaded to Immich. Uploads
resume from it after a restart, and nothing is sent twice.

## What a recording is

The image is read in place with a small ISO 9660 reader
(`homevideo.iso`), and each recording is streamed into ffmpeg's stdin, so
nothing gets unpacked to disk.

| disc kind    | one clip per                                             |
|--------------|----------------------------------------------------------|
| `dvd-video`  | title set (`VIDEO_TS/VTS_nn_1..9.VOB`, in order)          |
| `vcd`        | MPEG track from track 2 on, read as raw Mode 2 Form 2 sectors |
| `avchd`      | `BDMV/STREAM/*.MTS`                                      |
| `data-video` | video file anywhere on the disc                          |
| `unknown`    | worked out from the files on the disc                    |

Clips are dated from the disc's volume creation time (when the disc was
finalized), with the disc's own UTC offset. That's the best date a disc
offers.

## Configuration

Read from the environment; the Deployment in thecitadel-infra sets these.

| variable              | default            |                                   |
|-----------------------|--------------------|-----------------------------------|
| `HOMEVIDEO_ROOT`      | `/data`            | the share's `homevideo` folder    |
| `POLL_SECONDS`        | `60`               |                                   |
| `X264_PRESET`         | `slow`             |                                   |
| `X264_CRF`            | `18`               |                                   |
| `AUDIO_BITRATE`       | `192k`             |                                   |
| `FFMPEG`, `FFPROBE`   | on `PATH`          | the image includes them           |
| `IMMICH_URL`          | unset: no upload   | `https://immich.sea.fudo.dev`     |
| `IMMICH_API_KEY_FILE` | `/secrets/api-key` | read on every pass                |
| `IMMICH_ALBUM_PREFIX` | `Home video `      | album name before the short id    |

The Immich API key needs `asset.upload`, `asset.update`, `album.create`,
`album.read` and `albumAsset.create`. Create it under the account that
should own the videos.

## Building and deploying

```sh
nix run github:fudoniten/nix-clj-helpers#update-clojure-deps-with-tests  # after changing deps.edn
nix flake check                     # unit tests
nix run .#deployContainer           # build the image, push to registry.burg.fudo.link
kubectl -n homevideo rollout restart deployment/homevideo-worker
```

The image is tagged `latest` and with the commit. The cluster runs
`latest` with `imagePullPolicy: Always`, so a restart picks up a new push.

## Development

```sh
nix develop .#dev
clojure -M:test
HOMEVIDEO_ROOT=/tmp/hv clojure -M:run --once
```
