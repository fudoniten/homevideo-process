(ns homevideo.cli
  "homevideo-process: turns ripped home video discs into videos in Immich.

  Settings come from the environment (the Deployment sets them), with
  command-line flags for running it by hand."
  (:require [clojure.string :as str]
            [clojure.tools.cli :as cli]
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
   :stt-url (env "STT_URL" "")
   :stt-api (env "STT_API" "wu-asr")
   :stt-model (env "STT_MODEL" "")
   :stt-language (env "STT_LANGUAGE" "")})

(def cli-options
  [["-r" "--root DIR" "The share's homevideo folder (HOMEVIDEO_ROOT)"]
   ["-o" "--once" "One pass, then exit"]
   ["-h" "--help"]])

(defn -main [& args]
  (let [{:keys [options summary errors]} (cli/parse-opts args cli-options)
        config (cond-> (env-config)
                 (:root options) (assoc :root (:root options)))]
    (cond
      errors (do (println (str/join \newline errors)) (System/exit 1))
      (:help options) (do (println summary) (System/exit 0)))
    (log/info (str "homevideo-process watching " (:root config) "/inbox"
                   (when-not (str/blank? (:immich-url config))
                     (str ", uploading to " (:immich-url config)))
                   (when-not (str/blank? (:stt-url config))
                     (str ", transcribing with " (:stt-api config) " at " (:stt-url config)))))
    (loop []
      (try
        (worker/run-once! config)
        (catch Exception e
          (log/error (str "pass failed: " (.getMessage e)))
          (.printStackTrace e)))
      (when-not (:once options)
        (Thread/sleep (* 1000 (:poll-seconds config)))
        (recur)))
    (shutdown-agents)))
