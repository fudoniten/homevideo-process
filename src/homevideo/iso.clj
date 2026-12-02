(ns homevideo.iso
  "Read a disc image in place: the ISO 9660 filesystem of a DVD or data
  disc (disc.iso, 2048-byte sectors), or of the first track of a raw
  VCD read (disc.bin, 2352-byte sectors with 24 bytes of sync and headers
  before each 2048 bytes of Mode 2 Form 1 data).

  Nothing is unpacked: a recording is a list of extents, [lba size], and
  `copy-extents` streams them to wherever they are going (ffmpeg's stdin)."
  (:require [clojure.string :as str])
  (:import [java.io Closeable OutputStream RandomAccessFile]
           [java.time LocalDateTime OffsetDateTime ZoneOffset]
           [java.time.format DateTimeFormatter]))

(def ^:const sector 2048)
(def ^:const raw-sector 2352)
(def ^:const raw-header 24)
(def ^:const form2-data 2324)

(defrecord Image [^RandomAccessFile raf raw?]
  Closeable
  (close [_] (.close raf)))

(defn open-image
  "Open disc.iso (raw? false) or disc.bin (raw? true)."
  [path raw?]
  (->Image (RandomAccessFile. (str path) "r") raw?))

(defn- read-at
  "Up to n bytes at pos; shorter only at the end of the file."
  ^bytes [^RandomAccessFile raf pos n]
  (let [buf (byte-array n)]
    (.seek raf (long pos))
    (loop [off 0]
      (if (< off n)
        (let [r (.read raf buf off (- n off))]
          (if (neg? r)
            (java.util.Arrays/copyOf buf off)
            (recur (+ off r))))
        buf))))

(defn read-sectors
  "The 2048-byte data of `count` sectors from `lba`."
  ^bytes [{:keys [raf raw?]} lba count]
  (if-not raw?
    (read-at raf (* lba sector) (* count sector))
    (let [out (byte-array (* count sector))]
      (dotimes [i count]
        (let [data (read-at raf (+ (* (+ lba i) raw-sector) raw-header) sector)]
          (System/arraycopy data 0 out (* i sector) (alength data))))
      out)))

(defn u8 ^long [^bytes b i] (bit-and (aget b (int i)) 0xff))

(defn u32le ^long [^bytes b i]
  (bit-or (u8 b i)
          (bit-shift-left (u8 b (+ i 1)) 8)
          (bit-shift-left (u8 b (+ i 2)) 16)
          (bit-shift-left (u8 b (+ i 3)) 24)))

(defn- ascii [^bytes b start len]
  (String. b (int start) (int len) "ISO-8859-1"))

(defn pvd
  "The primary volume descriptor (sector 16), or nil if there is none."
  [image]
  (let [d (read-sectors image 16 1)]
    (when (and (>= (alength d) sector)
               (= 1 (u8 d 0))
               (= "CD001" (ascii d 1 5)))
      d)))

(def ^:private pvd-date (DateTimeFormatter/ofPattern "yyyyMMddHHmmss"))

(defn parse-volume-date
  "An ISO 9660 dec-datetime (17 bytes at `off`: 16 ASCII digits and a
  signed offset from UTC in 15-minute steps) as an OffsetDateTime, or nil."
  [^bytes d off]
  (let [digits (ascii d off 14)]
    (when (and (re-matches #"\d{14}" digits)
               (not (str/starts-with? digits "0000")))
      (try
        (let [quarter (aget d (int (+ off 16)))]
          (OffsetDateTime/of (LocalDateTime/parse digits pvd-date)
                             (ZoneOffset/ofTotalSeconds (* quarter 15 60))))
        (catch Exception _ nil)))))

(defn created
  "When the volume was created (for a camcorder disc: finalized), or nil."
  [image]
  (some-> (pvd image) (parse-volume-date 813)))

(defn- dir-records
  "Directory records in the `size` bytes of a directory's data, as maps."
  [^bytes data size]
  (loop [pos 0 out []]
    (if (>= pos (min size (alength data)))
      out
      (let [len (u8 data pos)]
        (if (zero? len)
          ;; Records never cross a sector boundary: skip to the next one.
          (recur (* sector (inc (quot pos sector))) out)
          (let [name-len (u8 data (+ pos 32))
                raw-name (java.util.Arrays/copyOfRange data (int (+ pos 33))
                                                       (int (+ pos 33 name-len)))]
            (recur (+ pos len)
                   (conj out {:lba (u32le data (+ pos 2))
                              :size (u32le data (+ pos 10))
                              :dir? (bit-test (u8 data (+ pos 25)) 1)
                              :raw-name raw-name}))))))))

(defn- record-name [^bytes raw-name]
  (when-not (and (= 1 (alength raw-name)) (< (aget raw-name 0) 2))
    (-> (String. raw-name "ISO-8859-1")
        (str/split #";")
        first
        (str/replace #"\.$" "")
        str/upper-case)))

(defn files
  "{\"/PATH/NAME.EXT\" [[lba size] ...]} for every file on the disc: upper
  case, version suffix dropped. A multi-extent file (over 4 GiB) has every
  extent, in order."
  [image]
  (let [d (or (pvd image)
              (throw (ex-info "no ISO 9660 filesystem (a UDF-only disc?)"
                              {:type ::no-filesystem})))
        root {:lba (u32le d (+ 156 2)) :size (u32le d (+ 156 10))}]
    (loop [todo [["" root]] seen #{} out {}]
      (if-let [[prefix {:keys [lba size]}] (first todo)]
        (if (seen lba)
          (recur (rest todo) seen out)
          (let [data (read-sectors image lba (quot (+ size (dec sector)) sector))
                entries (keep (fn [r] (when-let [n (record-name (:raw-name r))]
                                        (assoc r :path (str prefix "/" n))))
                              (dir-records data size))]
            (recur (concat (rest todo)
                           (for [e entries :when (:dir? e)] [(:path e) e]))
                   (conj seen lba)
                   (reduce (fn [m e]
                             (update m (:path e) (fnil conj []) [(:lba e) (:size e)]))
                           out
                           (remove :dir? entries)))))
        out))))

(defn total-bytes [extents]
  (reduce + 0 (map second extents)))

(defn copy-extents
  "Write the data of `extents` to `out`, in order.

  For a raw image, `form2?` reads Mode 2 Form 2 sectors (VCD video: 2324
  bytes each, which a 2048-byte read can't get), skipping the Form 1
  sectors among them, and each extent's size is a count of sectors.
  Otherwise sizes are bytes."
  [{:keys [^RandomAccessFile raf raw?]} extents form2? ^OutputStream out]
  (doseq [[lba size] extents]
    (if-not raw?
      (let [buf (byte-array (* 1024 1024))]
        (.seek raf (long (* lba sector)))
        (loop [left (long size)]
          (when (pos? left)
            (let [r (.read raf buf 0 (int (min left (alength buf))))]
              (when (pos? r)
                (.write out buf 0 r)
                (recur (- left r)))))))
      (let [sectors (if form2? size (quot (+ size (dec sector)) sector))
            batch 256]
        (loop [done 0]
          (when (< done sectors)
            (let [n (min batch (- sectors done))
                  buf (read-at raf (* (+ lba done) raw-sector) (* n raw-sector))
                  whole (quot (alength buf) raw-sector)]
              (dotimes [i whole]
                (let [base (* i raw-sector)]
                  (if form2?
                    (when (bit-test (u8 buf (+ base 18)) 5) ; submode: Form 2
                      (.write out buf (int (+ base raw-header)) (int form2-data)))
                    (.write out buf (int (+ base raw-header)) (int sector)))))
              (when (= whole n)
                (recur (+ done n))))))))))
