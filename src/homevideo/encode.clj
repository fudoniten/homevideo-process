(ns homevideo.encode
  "Encode one recording to an MP4 with ffmpeg, streaming it in on stdin.

  H.264 High + AAC with square pixels, which every browser and phone plays,
  so Immich serves the file as it is instead of transcoding a second copy.
  bwdif touches only the frames flagged interlaced, so progressive sources
  (VCD) pass through. CPU only: camcorder discs are SD, and x264 keeps up
  with real time on a couple of cores."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [homevideo.iso :as iso])
  (:import [java.io IOException]
           [java.time OffsetDateTime ZoneOffset]
           [java.time.format DateTimeFormatter]))

(def video-filter
  (str/join ","
            ["bwdif=mode=send_frame:parity=auto:deint=interlaced"
             ;; DVD's 720x480 is 4:3 or 16:9 by a flag, and not every
             ;; player honours the flag in an MP4.
             "scale=trunc(iw*sar/2)*2:ih"
             "setsar=1"]))

(defn- utc-stamp [^OffsetDateTime t]
  (.format (.withOffsetSameInstant t ZoneOffset/UTC)
           (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.000000'Z'")))

(defn ffmpeg-args
  [{:keys [ffmpeg preset crf audio-bitrate]} out-path title created]
  (concat
   [ffmpeg "-hide_banner" "-nostdin" "-loglevel" "error"
    "-fflags" "+genpts+discardcorrupt" "-err_detect" "ignore_err"
    "-analyzeduration" "100M" "-probesize" "100M"
    "-i" "pipe:0"
    "-map" "0:v:0" "-map" "0:a:0?"
    "-vf" video-filter
    "-c:v" "libx264" "-preset" preset "-crf" (str crf)
    "-profile:v" "high" "-pix_fmt" "yuv420p"
    "-c:a" "aac" "-b:a" audio-bitrate "-ac" "2"
    "-movflags" "+faststart"
    "-metadata" (str "title=" title)]
   (when created ["-metadata" (str "creation_time=" (utc-stamp created))])
   ["-f" "mp4" "-y" (str out-path)]))

(defn encode!
  "Stream `recording` out of `image` into ffmpeg, writing `out-path`.
  Returns ffmpeg's warnings (a damaged disc gives some, and still makes a
  video); throws if ffmpeg failed or wrote nothing."
  [config image {:keys [extents form2?]} out-path title created]
  (let [proc (-> (ProcessBuilder. ^java.util.List (vec (ffmpeg-args config out-path title created)))
                 (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)
                 (.start))
        warnings (atom [])
        drain (future
                (with-open [r (io/reader (.getErrorStream proc))]
                  (doseq [line (line-seq r)]
                    (when (< (count @warnings) 50)
                      (swap! warnings conj line)))))]
    (try
      (with-open [stdin (.getOutputStream proc)]
        (iso/copy-extents image extents form2? stdin))
      ;; ffmpeg may stop reading early (end of the stream, or it gave up);
      ;; its exit status says which.
      (catch IOException _ nil))
    (let [rc (.waitFor proc)
          _ @drain
          out (io/file out-path)]
      (when-not (and (zero? rc) (.exists out) (pos? (.length out)))
        (throw (ex-info (str "ffmpeg failed (" rc "): "
                             (str/join " | " (take-last 5 @warnings)))
                        {:type ::ffmpeg-failed :exit rc})))
      @warnings)))

(defn duration
  "Seconds, from ffprobe, or nil."
  [{:keys [ffprobe]} path]
  (try
    (let [proc (.start (ProcessBuilder. ^java.util.List
                                        [ffprobe "-v" "error" "-show_entries" "format=duration"
                                         "-of" "csv=p=0" (str path)]))
          out (str/trim (slurp (.getInputStream proc)))]
      (.waitFor proc)
      (/ (Math/round (* 100 (Double/parseDouble out))) 100.0))
    (catch Exception _ nil)))
