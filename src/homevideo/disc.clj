(ns homevideo.disc
  "What the recordings on a disc are, by kind (the ripper's `kind` in
  disc.json):

    dvd-video   one per title set: VIDEO_TS/VTS_nn_1..9.VOB, in order
    vcd         one per MPEG track, track 2 on, from the raw sectors
    avchd       one per BDMV/STREAM/*.MTS or *.M2TS
    data-video  one per video file anywhere on the disc

  A kind of unknown or data-other (the ripper's listing can't see inside a
  UDF-only disc, so an AVCHD disc looks like data-other to it) is worked
  out here from the files.

  A recording is {:name :extents :form2?}; see homevideo.iso/copy-extents."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [homevideo.iso :as iso]
            [homevideo.udf :as udf]))

(def video-extensions
  #{"mpg" "mpeg" "m2v" "vob" "mts" "m2ts" "ts" "mp4" "m4v" "mov" "avi" "mod"
    "tod" "3gp" "wmv" "dv" "mkv" "flv" "dat"})

(def min-clip-bytes
  "Title sets and files smaller than this are menus, stills or stubs."
  (* 2 1024 1024))

(defn cue-tracks
  "[{:track n :mode \"MODE2/2352\" :start sector}] from a cue sheet."
  [cue-text]
  (->> (str/split-lines cue-text)
       (map str/trim)
       (reduce (fn [tracks line]
                 (let [[word a b] (str/split line #"\s+")]
                   (cond
                     (= word "TRACK")
                     (conj tracks {:track (parse-long a) :mode b})

                     (and (= word "INDEX") (= a "01") (seq tracks))
                     (let [[m s f] (map parse-long (str/split b #":"))]
                       (assoc-in tracks [(dec (count tracks)) :start]
                                 (+ (* (+ (* m 60) s) 75) f)))

                     :else tracks)))
               [])
       (filterv :start)))

(defn vcd-recordings
  "One recording per MPEG track (track 1 is the filesystem). `total` is
  the number of sectors in disc.bin."
  [tracks total]
  (vec (for [[{:keys [track start]} next-track]
             (map vector tracks (concat (rest tracks) [nil]))
             :when (> track 1)
             :let [end (or (:start next-track) total)
                   n (- end start)]
             :when (>= (* n iso/form2-data) min-clip-bytes)]
         {:name (format "track%02d" track)
          :extents [[start n]]
          :form2? true})))

(defn dvd-recordings [files]
  (->> files
       (keep (fn [[path extents]]
               (when-let [[_ vts part] (re-matches #"/VIDEO_TS/VTS_(\d\d)_([1-9])\.VOB" path)]
                 {:vts (parse-long vts) :part (parse-long part) :extents extents})))
       (group-by :vts)
       (sort-by key)
       (keep (fn [[vts parts]]
               (let [extents (vec (mapcat :extents (sort-by :part parts)))]
                 (when (>= (iso/total-bytes extents) min-clip-bytes)
                   {:name (format "title%02d" vts) :extents extents :form2? false}))))
       vec))

(defn- extension [path]
  (some-> (re-find #"\.([^./]+)$" path) second str/lower-case))

(defn- file-recordings [files pick?]
  (->> files
       (filter (fn [[path extents]]
                 (and (pick? path) (>= (iso/total-bytes extents) min-clip-bytes))))
       (sort-by key)
       (mapv (fn [[path extents]]
               {:name (-> path (str/replace #"^/" "")
                          (str/replace #"[^A-Za-z0-9]+" "-")
                          str/lower-case)
                :extents extents
                :form2? false}))))

(defn avchd-recordings [files]
  (file-recordings files #(re-matches #"/(PRIVATE/AVCHD/)?BDMV/STREAM/[^/]+\.M2?TS" %)))

(defn data-recordings [files]
  (file-recordings files #(and (video-extensions (extension %))
                               (not (str/includes? % "/VIDEO_TS/")))))

(defn guess-kind
  "For a disc the ripper couldn't classify: look at it ourselves."
  [files]
  (cond
    (some #(str/starts-with? % "/VIDEO_TS/") (keys files)) "dvd-video"
    (some #(str/includes? % "/BDMV/") (keys files)) "avchd"
    :else "data-video"))

(defn files
  "The disc's files: from its ISO 9660 filesystem, or from UDF when it has
  no ISO 9660 one or that one is empty (AVCHD camcorder discs)."
  [image]
  (let [iso-files (when (iso/pvd image) (iso/files image))]
    (cond
      (seq iso-files) iso-files
      (udf/udf? image) (udf/files image)
      iso-files iso-files
      :else (throw (ex-info "no ISO 9660 or UDF filesystem on this disc"
                            {:type ::no-filesystem})))))

(defn created
  "When the disc was finalized, from whichever filesystem has a date."
  [image]
  (or (iso/created image) (when (udf/udf? image) (udf/created image))))

(defn recordings
  "[kind recordings] for the disc in `dir`, open as `image`."
  [dir kind image]
  (if (= kind "vcd")
    (let [bin (io/file dir "disc.bin")]
      [kind (vcd-recordings (cue-tracks (slurp (io/file dir "disc.cue")))
                            (quot (.length bin) iso/raw-sector))])
    (let [files (files image)
          kind (if (#{"unknown" "data-other"} kind) (guess-kind files) kind)]
      [kind (case kind
              "dvd-video" (dvd-recordings files)
              "avchd" (avchd-recordings files)
              (data-recordings files))])))
