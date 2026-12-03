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
   deletes the image. Then it uploads the clips to Immich. Each clip goes
   in its disc's album ("Home video <short id>") and in one album for every
   disc ("Home videos"), with the tag `home-video`. The worker also
   transcribes each clip with the speech-to-text service.
   Encoding, uploading and transcribing each run in their own loop, so
   none waits on another.

Next: an LLM-written title and summary for each clip and disc, from the
transcripts and a few frames.

## On the share

```
homevideo/
  inbox/<sha256>/      disc copies waiting: disc.iso (or disc.bin + disc.cue),
                       disc.json (kind, label, ...), disc.map, rip.log
  videos/<short id>/   <short id>-NN.mp4 per recording, <short id>-NN.srt
                       (its transcript), clips.json, disc.json
  done/<sha256>        empty: the disc is finished; rippers won't send it again
  failed/<sha256>/     a disc that couldn't be read, with error.txt and
                       attempts; retried each time the worker starts, up
                       to FAILED_RETRIES attempts (or move it back to
                       inbox/ by hand)
```

`clips.json` records what each clip came from, its duration, ffmpeg's
warnings for a damaged disc, what was uploaded to Immich, and each clip's
transcript (timed segments, the service and model). Uploads and
transcription resume from it after a restart, and nothing is sent twice.
The log has a line for each upload: the asset id, the date, the
description, the albums and the tag. Clips are dated from the disc, so
in Immich's timeline they sit at that date, not at today's.
To transcribe a clip again (say, with a better model), delete its
`transcript` entry.

## Transcription

Each clip's sound goes to the STT service as 16 kHz mono FLAC,
loudness-normalised. Two kinds of service work, set by `STT_API`:

- `wu-asr`: the FunASR server in thecitadel-infra
  `apps/speech-to-text` (`POST /transcribe`, `segments=true`).
  Fun-ASR-Nano follows Wu dialect; Whisper doesn't.
- `openai`: anything with OpenAI's `POST /v1/audio/transcriptions`, such
  as the Whisper server (`whisper-http.speech-to-text:10301`). Language
  defaults to `zh`.

When the service is down, transcription waits and retries (a minute,
doubling up to an hour). A clip the service refuses, or with no sound, is
noted in `clips.json` and skipped.

## What a recording is

The image is read in place, and each recording is streamed into ffmpeg's
stdin, so nothing gets unpacked to disk. There are two small filesystem
readers:
- `homevideo.iso` reads ISO 9660, which DVD-Video, VCD and most data
  discs have.
- `homevideo.udf` reads UDF, for discs with no ISO 9660 at all. AVCHD
  camcorder DVDs are like that: UDF 2.50, usually with a metadata
  partition, or a VAT if written a bit at a time.

`--list IMAGE` prints what the worker sees on a disc image: the files
with their extents, the date, the kind and the recordings. Use it to check
a disc before moving it out of `failed/`.

| disc kind    | one clip per                                             |
|--------------|----------------------------------------------------------|
| `dvd-video`  | title set (`VIDEO_TS/VTS_nn_1..9.VOB`, in order)          |
| `vcd`        | MPEG track from track 2 on, read as raw Mode 2 Form 2 sectors |
| `avchd`      | `BDMV/STREAM/*.MTS` or `*.M2TS`, on ISO 9660 or UDF      |
| `data-video` | video file anywhere on the disc                          |
| `unknown`, `data-other` | worked out from the files on the disc         |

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
| `IMMICH_ALBUM`        | `Home videos`      | the album every clip goes in      |
| `IMMICH_TAG`          | `home-video`       | the tag on every clip             |
| `UPLOAD_HOURS`        | unset: any time    | e.g. `0-7`: uploads start only from midnight to 7 AM (can wrap, `22-6`) |
| `UPLOAD_TZ`           | `UTC`              | the time zone for `UPLOAD_HOURS`, e.g. `America/Los_Angeles` |
| `SETTINGS_DIR`        | `/config`          | files `upload-hours` and `upload-tz` here override the two above, re-read as it runs |
| `FAILED_RETRIES`      | `3`                | attempts per disc before it stays in `failed/` |
| `STT_URL`             | unset: no transcripts | `http://wu-asr.speech-to-text:8000` |
| `STT_API`             | `wu-asr`           | or `openai`                       |
| `STT_MODEL`           | the service's      | `nano`, `sensevoice`, `large-v3`  |
| `STT_LANGUAGE`        | the service's (`zh` for openai) |                      |

Upload hours can change without a restart: the Deployment mounts the
`homevideo-worker-settings` ConfigMap at `/config`, and the worker reads
`upload-hours` and `upload-tz` from there before each upload. The kubelet
updates the files within a minute or so of a `kubectl edit`. A value that
doesn't parse holds uploads back, with a warning in the log.

The Immich API key needs `asset.upload`, `asset.update`, `album.create`,
`album.read` and `albumAsset.create`, plus `tag.create` and `tag.asset` for
the tag. Without those two, the worker logs a warning once and skips the
tag. It tags the clips once the key allows it. Create it under the account that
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
