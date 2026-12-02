(ns homevideo.stt
  "Speech to text for a clip: pull its audio out with ffmpeg, send it to
  the STT service, and get back timed segments.

  Two kinds of service:

    wu-asr   the FunASR server in the speech-to-text namespace
             (POST /transcribe with segments=true). Fun-ASR-Nano follows
             Wu dialect (Hangzhouhua, Xiaoshanhua); Whisper doesn't.
    openai   anything with OpenAI's POST /v1/audio/transcriptions,
             such as the Whisper server on whisper-http:10301."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.net URI]
           [java.net.http HttpClient HttpClient$Version HttpRequest
            HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util UUID]))

(defn client
  "nil when STT_URL isn't set."
  [{:keys [stt-url stt-api stt-model stt-language]}]
  (when-not (str/blank? stt-url)
    {:url (str/replace stt-url #"/+$" "")
     :api (if (str/blank? stt-api) "wu-asr" stt-api)
     :model stt-model
     :language stt-language
     :http (-> (HttpClient/newBuilder)
               (.version HttpClient$Version/HTTP_1_1)
               (.connectTimeout (Duration/ofSeconds 30))
               (.build))}))

;; ------------------------------------------------------------ audio

(defn audio-args
  "ffmpeg arguments for the clip's first audio track as 16 kHz mono FLAC,
  loudness-normalised: camcorder sound is quiet and hissy."
  [ffmpeg in out]
  [ffmpeg "-hide_banner" "-nostdin" "-loglevel" "error" "-y"
   "-i" (str in) "-map" "0:a:0" "-vn"
   "-af" "loudnorm" "-ac" "1" "-ar" "16000" "-c:a" "flac" (str out)])

(defn extract-audio!
  "Write the clip's audio to `out`. Returns :no-audio for a clip without
  any sound, else nil; throws if ffmpeg fails otherwise."
  [{:keys [ffmpeg]} in ^File out]
  (let [proc (-> (ProcessBuilder. ^java.util.List (audio-args ffmpeg in out))
                 (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)
                 (.start))
        err (slurp (.getErrorStream proc))
        rc (.waitFor proc)]
    (cond
      (and (zero? rc) (pos? (.length out))) nil
      (re-find #"(?i)matches no streams|does not contain any stream" err) :no-audio
      :else (throw (ex-info (str "ffmpeg audio extraction failed (" rc "): " (str/trim err))
                            {:type ::ffmpeg-failed})))))

;; ------------------------------------------------------------ the call

(defn- multipart [boundary fields ^File file]
  (let [part (fn [[k v]]
               (str "--" boundary "\r\nContent-Disposition: form-data; name=\"" k
                    "\"\r\n\r\n" v "\r\n"))
        head (str (apply str (map part fields))
                  "--" boundary "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                  (.getName file) "\"\r\nContent-Type: audio/flac\r\n\r\n")
        tail (str "\r\n--" boundary "--\r\n")]
    (HttpRequest$BodyPublishers/concat
     (into-array java.net.http.HttpRequest$BodyPublisher
                 [(HttpRequest$BodyPublishers/ofString head)
                  (HttpRequest$BodyPublishers/ofFile (.toPath file))
                  (HttpRequest$BodyPublishers/ofString tail)]))))

(defn request-fields
  "The form fields for one request, by kind of service."
  [{:keys [api model language]}]
  (let [given (fn [k v] (when-not (str/blank? v) [[k v]]))]
    (case api
      "wu-asr" (concat [["segments" "true"]]
                       (given "model" model)
                       (given "language" language))
      "openai" (concat [["response_format" "verbose_json"]
                        ["model" (if (str/blank? model) "whisper-1" model)]
                        ;; Auto-detect flips to Japanese or Korean on noisy
                        ;; audio.
                        ["language" (if (str/blank? language) "zh" language)]])
      (throw (ex-info (str "STT_API must be wu-asr or openai, not " api) {})))))

(defn- path [{:keys [api]}]
  (if (= api "openai") "/v1/audio/transcriptions" "/transcribe"))

(defn segments
  "The reply's segments as [{:start :end :text}] in seconds, without empty
  ones. A reply with text and no segments becomes one segment covering
  `duration`."
  [reply duration]
  (let [segs (->> (:segments reply)
                  (map (fn [s] {:start (double (:start s))
                                :end (double (:end s))
                                :text (str/trim (str (:text s)))}))
                  (remove #(str/blank? (:text %)))
                  vec)]
    (if (and (empty? segs) (not (str/blank? (:text reply))))
      [{:start 0.0 :end (double (or duration 0)) :text (str/trim (:text reply))}]
      segs)))

(defn transcribe!
  "Send `audio` to the service. Returns {:model :segments}. Throws ex-info
  with :status on an HTTP error."
  [{:keys [^HttpClient http url] :as c} ^File audio duration]
  (let [boundary (str (UUID/randomUUID))
        req (-> (HttpRequest/newBuilder (URI/create (str url (path c))))
                ;; Fun-ASR on the P2000 is slower than real time on a long
                ;; clip.
                (.timeout (Duration/ofHours 2))
                (.header "Accept" "application/json")
                (.header "Content-Type" (str "multipart/form-data; boundary=" boundary))
                (.POST (multipart boundary (request-fields c) audio))
                (.build))
        resp (.send http req (HttpResponse$BodyHandlers/ofString))
        status (.statusCode resp)
        body (.body resp)]
    (when (>= status 300)
      (throw (ex-info (str "STT " (path c) ": HTTP " status " " (subs body 0 (min 300 (count body))))
                      {:type ::http :status status})))
    (let [reply (json/read-str body :key-fn keyword)]
      {:model (or (:model reply) (:model c))
       :segments (segments reply duration)})))

;; ------------------------------------------------------------ subtitles

(defn- stamp [secs]
  (let [ms (Math/round (* 1000.0 (double secs)))]
    (format "%02d:%02d:%02d,%03d"
            (quot ms 3600000) (mod (quot ms 60000) 60) (mod (quot ms 1000) 60) (mod ms 1000))))

(defn srt
  "SubRip text for the segments."
  [segs]
  (apply str
         (map-indexed (fn [i {:keys [start end text]}]
                        (str (inc i) "\n" (stamp start) " --> " (stamp end) "\n" text "\n\n"))
                      segs)))
