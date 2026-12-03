(ns homevideo.cli
  "homevideo-process: turns ripped home video discs into videos in Immich.

  Settings come from the environment (the Deployment sets them), with
  command-line flags for running it by hand."
  (:require [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [homevideo.disc :as disc]
            [homevideo.iso :as iso]
            [homevideo.log :as log]
            [homevideo.worker :as worker])
  (:gen-class))

(defn- env [k default]
  (let [v (System/getenv k)]
    (if (str/blank? v) default v)))

(defn env-config []
  {:root (env "HOMEVIDEO_ROOT" "/data")
   :poll-seconds (parse-long (env "POLL_SECONDS" "60"))
   :preset (env "X264_PRESET" "slow")
   :crf (env "X264_CRF" "18")
   :audio-bitrate (env "AUDIO_BITRATE" "192k")
   :ffmpeg (env "FFMPEG" "ffmpeg")
   :ffprobe (env "FFPROBE" "ffprobe")
   :immich-url (env "IMMICH_URL" "")
   :immich-key-file (env "IMMICH_API_KEY_FILE" "/secrets/api-key")
   :album-prefix (env "IMMICH_ALBUM_PREFIX" "Home video ")
   :common-album (env "IMMICH_ALBUM" "Home videos")
   :tag (env "IMMICH_TAG" "home-video")
   :upload-hours (env "UPLOAD_HOURS" "")
   :upload-tz (env "UPLOAD_TZ" "UTC")
   ;; Files here (a mounted ConfigMap) override upload-hours and upload-tz
   ;; and are re-read as the worker runs.
   :settings-dir (env "SETTINGS_DIR" "/config")
   :failed-retries (parse-long (env "FAILED_RETRIES" "3"))
   :stt-url (env "STT_URL" "")
   :stt-api (env "STT_API" "wu-asr")
   :stt-model (env "STT_MODEL" "")
   :stt-language (env "STT_LANGUAGE" "")})

(def cli-options
  [["-r" "--root DIR" "The share's homevideo folder (HOMEVIDEO_ROOT)"]
   ["-o" "--once" "One pass, then exit"]
   ["-l" "--list IMAGE" "Print the files on a disc image (ISO 9660 or UDF) and its date, then exit"]
   ["-h" "--help"]])

(defn -main [& args]
  (let [{:keys [options summary errors]} (cli/parse-opts args cli-options)
        config (cond-> (env-config)
                 (:root options) (assoc :root (:root options)))]
    (cond
      errors (do (println (str/join \newline errors)) (System/exit 1))
      (:help options) (do (println summary) (System/exit 0))
      (:list options)
      (do (with-open [image (iso/open-image (:list options) false)]
            (println "created:" (str (disc/created image)))
            (doseq [[path extents] (sort-by key (disc/files image))]
              (println (format "%14d  %s  %s" (iso/total-bytes extents) path
                               (str/join " " (map (fn [[s n]] (str s "+" n)) extents)))))
            (let [files (disc/files image)
                  kind (disc/guess-kind files)
                  [_ recs] (disc/recordings nil kind image)]
              (println "kind:" kind)
              (doseq [r recs]
                (println "recording:" (:name r) (iso/total-bytes (:extents r)) "bytes"))))
          (shutdown-agents)
          (System/exit 0)))
    (log/info (str "homevideo-process watching " (:root config) "/inbox"
                   (when-not (str/blank? (:immich-url config))
                     (str ", uploading to " (:immich-url config)))
                   (when-not (str/blank? (:stt-url config))
                     (str ", transcribing with " (:stt-api config) " at " (:stt-url config)))))
    ;; A new start is usually a new version: give failed discs another go.
    (try (worker/retry-failed! config)
         (catch Exception e (log/error (str "retrying failed discs: " (.getMessage e)))))
    (if (:once options)
      (worker/run-once! config)
      (do (worker/make-dirs! config)
          (->> (for [[stage-name stage-fn] worker/stages]
                 (doto (Thread.
                        ^Runnable
                        (fn []
                          (loop []
                            (try
                              (stage-fn config)
                              (catch Throwable e
                                (log/error (str stage-name " pass failed: " (.getMessage e)))
                                (.printStackTrace e)))
                            (Thread/sleep (* 1000 (:poll-seconds config)))
                            (recur)))
                        (str "homevideo-" stage-name))
                   (.start)))
               doall
               (run! #(.join ^Thread %)))))
    (shutdown-agents)))
