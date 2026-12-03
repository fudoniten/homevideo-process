(ns homevideo.worker
  "The work, on the share's homevideo folder:

    inbox/<sha256>/     disc copies from homevideo-ingest (disc.iso or
                        disc.bin + disc.cue, disc.json, rip.log, ...)
    videos/<short id>/  what this makes: one MP4 per recording, and
                        clips.json saying what each is and where it went
    done/<sha256>       empty: this disc is finished (the rippers and the
                        ingest service won't take it again)
    failed/<sha256>/    a disc that couldn't be processed, with error.txt
                        and attempts. Each time the worker starts (a new
                        version deployed, say) it moves these back to
                        inbox/ for another go, up to FAILED_RETRIES
                        attempts in all; moving one back by hand works
                        too

  Three stages run side by side, each in its own loop: encoding every
  disc in the inbox, oldest first; uploading anything encoded and not yet
  in Immich; and transcribing any clip with no transcript yet (<short
  id>-NN.srt beside the MP4). None waits on another, so a long encode
  doesn't hold up the rest, and either service can be down. A disc's image is deleted once
  its clips are written: the original discs are the archive. The MP4s
  stay as a second copy of what is in Immich."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [homevideo.disc :as disc]
            [homevideo.encode :as encode]
            [homevideo.immich :as immich]
            [homevideo.iso :as iso]
            [homevideo.log :as log]
            [homevideo.stt :as stt])
  (:import [java.io File]
           [java.nio.file Files StandardCopyOption]
           [java.time Instant OffsetDateTime ZoneOffset]))

(defn- dir [config sub] (io/file (:root config) sub))

(defn- move! [^File from ^File to]
  (Files/move (.toPath from) (.toPath to)
              (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE])))

(defn delete-tree! [^File f]
  (when (.exists f)
    (when (.isDirectory f)
      (doseq [c (.listFiles f)] (delete-tree! c)))
    (.delete f)))

(defn read-json [f]
  (json/read-str (slurp f) :key-fn keyword))

(defn write-json!
  "Write `data` to `file` atomically (a reader never sees half of it)."
  [^File file data]
  (let [tmp (io/file (.getParentFile file) (str "." (.getName file) ".tmp"))]
    (spit tmp (with-out-str (json/pprint data :escape-unicode false :escape-slash false)))
    (move! tmp file)))

(defn update-info!
  "Read `file` (a clips.json), apply `f`, write it back, with no other
  stage's update in between: uploading and transcribing run side by side
  and each writes its own part."
  [^File file f]
  (locking (.intern (.getCanonicalPath file))
    (let [v (f (read-json file))]
      (write-json! file v)
      v)))

(defn now [] (str (.truncatedTo (Instant/now) java.time.temporal.ChronoUnit/SECONDS)))

;; ------------------------------------------------------------ encoding

(defn short-id
  "The 8-digit id on the sleeve, longer if another disc already has it."
  [config sha]
  (or (first (for [n (range 8 65 4)
                   :let [short (subs sha 0 n)
                         info (io/file (dir config "videos") short "clips.json")]
                   :when (or (not (.exists info))
                             (= sha (:sha256 (try (read-json info) (catch Exception _ nil)))))]
               short))
      sha))

(defn- parse-date [s]
  (when-not (str/blank? s)
    (try (OffsetDateTime/parse s)
         (catch Exception _
           (try (.atOffset (java.time.LocalDateTime/parse s) ZoneOffset/UTC)
                (catch Exception _ nil))))))

(defn process-disc!
  "Encode the disc in inbox/<sha>, then mark it done and drop the image."
  [config sha]
  (let [in (io/file (dir config "inbox") sha)
        meta (read-json (io/file in "disc.json"))
        kind (or (:kind meta) "unknown")
        raw? (.exists (io/file in "disc.bin"))
        image-file (io/file in (if raw? "disc.bin" "disc.iso"))
        short (short-id config sha)
        final (io/file (dir config "videos") short)
        work (io/file (dir config "videos") (str short ".partial"))
        [kind created clips]
        (with-open [image (iso/open-image image-file raw?)]
          (let [created (or (disc/created image) (parse-date (:volume_created meta)))
                [kind recs] (disc/recordings in kind image)]
            (when (empty? recs)
              (throw (ex-info (str "found no recordings on this " kind " disc") {})))
            (delete-tree! work)
            (.mkdirs work)
            [kind created
             (vec (for [[n rec] (map-indexed (fn [i r] [(inc i) r]) recs)]
                    (let [fname (format "%s-%02d.mp4" short n)
                          out (io/file work fname)
                          title (if (> (count recs) 1)
                                  (format "Disc %s, part %d" (subs sha 0 8) n)
                                  (str "Disc " (subs sha 0 8)))
                          _ (log/info (str short ": encoding " (:name rec) " as " fname))
                          t0 (System/nanoTime)
                          warnings (encode/encode! config image rec out title created)
                          secs (quot (- (System/nanoTime) t0) 1000000000)]
                      (log/info (str short ": " fname " done in " secs "s"))
                      {:file fname
                       :source (:name rec)
                       :duration (encode/duration config out)
                       :bytes (.length out)
                       :encode_seconds secs
                       :warnings (vec (take 10 warnings))})))]))]
    (write-json! (io/file work "clips.json")
                 {:sha256 sha
                  :short_id short
                  :kind kind
                  :recorded (some-> created str)
                  :date_source "disc volume creation date (when the disc was finalized)"
                  :disc meta
                  :clips clips
                  :encoded (now)
                  :encoder (select-keys config [:preset :crf :audio-bitrate])
                  :immich nil})
    (doseq [extra ["disc.json" "disc.map" "rip.log"]
            :let [src (io/file in extra)]
            :when (.exists src)]
      (io/copy src (io/file work extra)))
    (delete-tree! final)            ; an earlier run of the same disc
    (move! work final)
    ;; Done: the rippers and the ingest service now treat this disc as had.
    (.createNewFile (io/file (dir config "done") sha))
    (delete-tree! in)
    (log/info (str short ": " (count clips) " clip(s) in " final))))

(defn- attempts [^File disc-dir]
  (let [f (io/file disc-dir "attempts")]
    (or (when (.exists f) (parse-long (str/trim (slurp f)))) 0)))

(defn fail-disc! [config sha ^Throwable e]
  (let [from (io/file (dir config "inbox") sha)
        to (io/file (dir config "failed") sha)
        msg (str (.getSimpleName (class e)) ": " (.getMessage e))
        n (inc (attempts from))]
    (log/error (str (subs sha 0 8) ": failed (attempt " n "): " msg))
    (spit (io/file from "attempts") (str n "\n"))
    (delete-tree! to)
    (move! from to)
    (spit (io/file to "error.txt") (str msg "\n"))))

(defn retry-failed!
  "Move failed discs back to the inbox for another go, unless one has had
  `max-attempts` already. A disc that failed before attempts were counted
  counts as one."
  [config]
  (.mkdirs (dir config "inbox"))
  (doseq [^File d (.listFiles (dir config "failed"))
          :when (and (.isDirectory d) (re-matches #"[0-9a-f]{64}" (.getName d)))
          :let [sha (.getName d)
                n (max 1 (attempts d))]]
    (cond
      (.exists (io/file (dir config "done") sha))
      (log/info (str (subs sha 0 8) ": in failed/ but already done; leaving it"))

      (>= n (:failed-retries config))
      (log/info (str (subs sha 0 8) ": failed " n " time(s); not retrying (move it to inbox/ to try again)"))

      (.exists (io/file (dir config "inbox") sha))
      nil

      :else
      (do (spit (io/file d "attempts") (str n "\n"))
          (move! d (io/file (dir config "inbox") sha))
          (log/info (str (subs sha 0 8) ": retrying (failed " n " time(s) before)"))))))

(def sha-re #"[0-9a-f]{64}")

(defn encode-waiting! [config]
  (let [waiting (->> (.listFiles (dir config "inbox"))
                     (filter #(and (.isDirectory ^File %) (re-matches sha-re (.getName ^File %))))
                     (sort-by #(.lastModified ^File %)))]
    (doseq [^File d waiting
            :let [sha (.getName d)]]
      (if (.exists (io/file (dir config "done") sha))
        (do (log/info (str (subs sha 0 8) ": already done; removing the copy"))
            (delete-tree! d))
        (try
          (process-disc! config sha)
          (catch Exception e
            (.printStackTrace e)
            (fail-disc! config sha e)))))))

;; ------------------------------------------------------------ Immich

(defn- uploaded-assets
  "The assets already uploaded for a disc, as [{:file :id :status}].
  Accepts the map-by-file form an earlier worker wrote."
  [state]
  (let [a (:assets state)]
    (if (map? a)
      (vec (for [[f v] a] (assoc v :file (name f))))
      (vec a))))

(defn parse-hours
  "\"0-7\" as [0 7]: from the start of hour 0 to the start of hour 7. A
  window can wrap past midnight (\"22-6\"). Blank means no window."
  [s]
  (when-not (str/blank? s)
    (let [[_ a b] (or (re-matches #"\s*(\d{1,2})\s*-\s*(\d{1,2})\s*" s)
                      (throw (ex-info (str "UPLOAD_HOURS should look like 0-7, not " s) {})))
          [a b] [(parse-long a) (parse-long b)]]
      (when-not (and (<= 0 a 24) (<= 0 b 24) (not= a b))
        (throw (ex-info (str "UPLOAD_HOURS out of range: " s) {})))
      [a b])))

(defn in-window?
  "Whether `hour` (0-23) is inside the window [start end)."
  [[start end] hour]
  (if (< start end)
    (and (>= hour start) (< hour end))
    (or (>= hour start) (< hour end))))

(defonce ^:private window-state (atom nil))

(defn setting
  "A setting that can change while the worker runs: the file `name` in
  :settings-dir (a mounted ConfigMap, which the kubelet updates in place)
  if it exists, else the value from the environment at start."
  [config k name]
  (let [f (io/file (:settings-dir config) name)]
    (or (when (.isFile f)
          (try (str/trim (slurp f)) (catch Exception _ nil)))
        (get config k))))

(defn upload-allowed?
  "Whether uploads may start now: always, unless upload-hours sets a
  window (in upload-tz). Read on every call, so editing the ConfigMap
  takes effect without a restart. A setting that doesn't parse holds
  uploads back rather than letting them run at the wrong time. Logs when
  any of that changes."
  [config]
  (let [hours (setting config :upload-hours "upload-hours")
        tz (setting config :upload-tz "upload-tz")
        [allowed why] (try
                        (let [window (parse-hours hours)
                              zone (java.time.ZoneId/of (if (str/blank? tz) "UTC" tz))]
                          (if (nil? window)
                            [true nil]
                            (if (in-window? window (.getHour (java.time.ZonedDateTime/now zone)))
                              [true (str "inside upload hours (" hours " " zone ")")]
                              [false (str "outside upload hours (" hours " " zone "); uploads wait until then")])))
                        (catch Exception e
                          [false (str "upload hours setting is invalid, holding uploads: " (.getMessage e))]))]
    (when (not= [allowed why] @window-state)
      (reset! window-state [allowed why])
      (when why ((if allowed log/info log/warn) why)))
    allowed))

(defn- forbidden? [e]
  (= 403 (:status (ex-data e))))

(defonce ^:private warned (atom #{}))

(defn- warn-once [k msg]
  (when-not (@warned k)
    (swap! warned conj k)
    (log/warn msg)))

(defn- shared-places
  "The album every disc goes in and the tag on every clip, as
  {:album {:name :id} :tag {:name :id}}; either is nil when not configured
  or (the tag) when the API key may not make tags."
  [config c]
  {:album (when-not (str/blank? (:common-album config))
            {:name (:common-album config)
             :id (immich/album! c (:common-album config)
                                "Every clip from the family's home video discs, one album per disc beside this.")})
   :tag (when-not (str/blank? (:tag config))
          (try {:name (:tag config) :id (immich/tag! c (:tag config))}
               (catch clojure.lang.ExceptionInfo e
                 (if (forbidden? e)
                   (warn-once :tag (str "the Immich API key can't make tags (needs tag.create and"
                                        " tag.asset); not tagging with " (:tag config)))
                   (throw e))
                 nil)))})

(defn- file! [c short {:keys [album tag]} disc-album asset-ids]
  (immich/add-to-album! c disc-album asset-ids)
  (when album (immich/add-to-album! c (:id album) asset-ids))
  (when tag
    (try (immich/tag-assets! c (:id tag) asset-ids)
         (catch clojure.lang.ExceptionInfo e
           (if (forbidden? e)
             (warn-once :tag-asset (str "the Immich API key can't tag assets (needs tag.asset)"))
             (throw e))))))

(defn upload-disc!
  [config c shared ^File folder]
  (let [info-file (io/file folder "clips.json")
        info (read-json info-file)
        short (:short_id info)
        created (or (parse-date (:recorded info))
                    (OffsetDateTime/ofInstant (Instant/ofEpochMilli (.lastModified info-file))
                                              ZoneOffset/UTC))
        clips (:clips info)
        label (get-in info [:disc :label])
        save! (fn [state] (update-info! info-file #(assoc % :immich state)))
        state (assoc (or (:immich info) {})
                     :url (:immich-url config)
                     :assets (uploaded-assets (:immich info)))
        ;; The disc's album first, so clips show up in it as they arrive.
        state (if (:album_id state)
                state
                (let [album-name (str (:album-prefix config) short)
                      s (assoc state :album_id
                               (immich/album!
                                c album-name
                                (str "Disc " short ", " (:kind info) ", dated "
                                     (.toLocalDate created)
                                     " (when the disc was finalized). Ripped from the family's"
                                     " home video discs; write-up and transcript to follow.")))]
                  (log/info (str short ": album \"" album-name "\""))
                  (save! s)
                  s))
        ;; Clips uploaded before the shared album or tag was set up (or
        ;; renamed) go in now.
        state (let [had (select-keys state [:shared_album :tag])
                    want {:shared_album (get-in shared [:album :name])
                          :tag (get-in shared [:tag :name])}]
                (if (or (= had want) (empty? (:assets state)))
                  state
                  (do (file! c short shared (:album_id state) (map :id (:assets state)))
                      (log/info (str short ": " (count (:assets state)) " clip(s) filed under"
                                     (when (:shared_album want) (str " album \"" (:shared_album want) "\""))
                                     (when (:tag want) (str " tag \"" (:tag want) "\""))))
                      (doto (merge state want) save!))))]
    (loop [state state
           [[n clip] & more] (map-indexed (fn [i c] [(inc i) c]) clips)]
      (cond
        (nil? clip)
        (when-not (:complete state)
          (save! (assoc state :complete true :uploaded (now)))
          (log/info (str short ": all " (count clips) " clip(s) in Immich")))

        (some #(= (:file clip) (:file %)) (:assets state))
        (recur state more)

        ;; Checked before each clip: one that starts just before the
        ;; window closes still finishes.
        (not (upload-allowed? config))
        nil

        :else
        (let [_ (log/info (str short ": uploading " (:file clip) " to Immich"))
              t0 (System/nanoTime)
              ;; A second apart, in order, so the timeline shows them as
              ;; recorded.
              stamp (.plusSeconds created (dec n))
              {:keys [id status]} (immich/upload! c (io/file folder (:file clip)) stamp)
              desc (str "Home video disc " short
                        (when (> (count clips) 1)
                          (str ", part " n " of " (count clips)))
                        (when-not (str/blank? label)
                          (str " (disc label: " label ")")))
              _ (immich/describe! c id desc)
              _ (file! c short shared (:album_id state) [id])
              state (-> state
                        (update :assets conj {:file (:file clip) :id id :status status})
                        (assoc :shared_album (get-in shared [:album :name])
                               :tag (get-in shared [:tag :name])))]
          (log/info (str short ": " (:file clip) " -> asset " id " (" status ", "
                         (quot (- (System/nanoTime) t0) 1000000000) "s), dated " stamp
                         ", description \"" desc "\", albums \"" (:album-prefix config) short "\""
                         (when-let [a (get-in shared [:album :name])] (str " + \"" a "\""))
                         (when-let [t (get-in shared [:tag :name])] (str ", tag \"" t "\""))))
          (save! state)
          (recur state more))))))

(defn immich-client [config]
  (when-not (str/blank? (:immich-url config))
    (let [key (try (str/trim (slurp (:immich-key-file config)))
                   (catch Exception _
                     (log/warn (str "IMMICH_URL is set but " (:immich-key-file config)
                                    " can't be read; not uploading"))
                     nil))]
      (when-not (str/blank? key)
        (immich/client (:immich-url config) key)))))

(defonce ^:private backoffs (atom {}))

(defn- with-backoff!
  "Run `f` unless `stage` failed recently. When it fails (a service or the
  network down), wait longer each time, from a minute up to an hour;
  nothing is lost meanwhile."
  [stage what f]
  (let [{:keys [next delay] :or {next 0 delay 60000}} (get @backoffs stage)]
    (when (>= (System/currentTimeMillis) next)
      (try
        (f)
        (swap! backoffs dissoc stage)
        (catch Exception e
          (log/warn (str what " failed, retrying in " (quot delay 1000) "s: "
                         (.getSimpleName (class e)) ": " (.getMessage e)))
          (swap! backoffs assoc stage {:next (+ (System/currentTimeMillis) delay)
                                       :delay (min (* 2 delay) 3600000)}))))))

(defn- finished-discs
  "videos/<short id>/ folders with a clips.json, by name."
  [config]
  (->> (.listFiles (dir config "videos"))
       (filter (fn [^File d]
                 (and (.isDirectory d)
                      (not (str/ends-with? (.getName d) ".partial"))
                      (.exists (io/file d "clips.json")))))
       (sort-by #(.getName ^File %))))

(defn upload-encoded!
  "Upload every encoded disc not yet in Immich."
  [config]
  (when-let [c (immich-client config)]
    (with-backoff! :immich "Immich upload"
      #(let [discs (finished-discs config)
             shared (when (seq discs) (shared-places config c))]
         (doseq [d discs]
           (upload-disc! config c shared d))))))

;; ------------------------------------------------------------ transcripts

(defn transcribe-clip!
  "The :transcript entry for one clip, writing <clip>.srt beside it."
  [config c ^File folder clip]
  (let [mp4 (io/file folder (:file clip))
        base (str/replace (:file clip) #"\.mp4$" "")
        audio (File/createTempFile (str base "-") ".flac")]
    (try
      (if (= :no-audio (stt/extract-audio! config mp4 audio))
        {:none "no audio track" :at (now)}
        (let [t0 (System/nanoTime)
              {:keys [model segments]} (stt/transcribe! c audio (:duration clip))
              srt-name (str base ".srt")]
          (when (seq segments)
            (spit (io/file folder srt-name) (stt/srt segments) :encoding "UTF-8"))
          {:service (:api c)
           :model model
           :srt (when (seq segments) srt-name)
           :seconds (quot (- (System/nanoTime) t0) 1000000000)
           :at (now)
           :segments segments}))
      (finally (.delete audio)))))

(defn transcribe-disc!
  "Transcribe each clip of the disc in `folder` that has no transcript
  yet, saving clips.json after each one."
  [config c ^File folder]
  (let [info-file (io/file folder "clips.json")]
    (doseq [i (range (count (:clips (read-json info-file))))]
      ;; Read it again each time: the upload stage writes it too.
      (let [info (read-json info-file)
            clip (get-in info [:clips i])]
        (when-not (:transcript clip)
          (log/info (str (:short_id info) ": transcribing " (:file clip)))
          (let [t (try (transcribe-clip! config c folder clip)
                       (catch clojure.lang.ExceptionInfo e
                         ;; The service refused this clip (a 4xx), or
                         ;; ffmpeg couldn't read its sound: note it and go
                         ;; on. Anything else is the service or the
                         ;; network, and waits for the backoff.
                         (if (or (some-> (ex-data e) :status (< 500))
                                 (= ::stt/ffmpeg-failed (:type (ex-data e))))
                           {:error (.getMessage e) :at (now)}
                           (throw e))))]
            (update-info! info-file #(assoc-in % [:clips i :transcript] t))
            (log/info (str (:short_id info) ": " (:file clip) ": "
                           (cond (:error t) (str "refused: " (:error t))
                                 (:none t) (:none t)
                                 :else (str (count (:segments t)) " segment(s) in "
                                            (:seconds t) "s"))))))))))

(defn transcribe-encoded!
  "Transcribe every clip that has no transcript yet."
  [config]
  (when-let [c (stt/client config)]
    (with-backoff! :stt "Transcription"
      #(doseq [d (finished-discs config)]
         (transcribe-disc! config c d)))))

;; ------------------------------------------------------------ the loop

(defn make-dirs! [config]
  (doseq [sub ["inbox" "done" "failed" "videos"]]
    (.mkdirs (dir config sub))))

(defn run-once!
  "Every stage once, in order: for --once."
  [config]
  (make-dirs! config)
  (encode-waiting! config)
  (upload-encoded! config)
  (transcribe-encoded! config))

(def stages
  "The stages the worker runs side by side, each in its own loop, so a
  long encode doesn't hold up uploads or transcripts of discs already
  done."
  [["encode" encode-waiting!]
   ["upload" upload-encoded!]
   ["transcribe" transcribe-encoded!]])
