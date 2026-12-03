(ns homevideo.udf
  "Read the UDF filesystem of a disc image in place, for discs with no ISO
  9660 one: AVCHD camcorder DVDs are UDF only (2.50, usually with a
  metadata partition). Same results as homevideo.iso: a map of upper-case
  paths to extents, [sector bytes], so recordings stream with
  iso/copy-extents.

  Covers what camcorders and burning software write: the anchor at sector
  256; type 1, metadata and virtual (VAT, for write-once discs written a
  bit at a time) partition maps; File Entries and Extended File Entries
  with short, long or embedded allocation descriptors; and allocation
  extent continuations. Not sparable partitions, which are for
  packet-written rewritable discs and don't turn up on camcorder discs."
  (:require [clojure.string :as str]
            [homevideo.iso :as iso])
  (:import [java.time LocalDateTime OffsetDateTime ZoneOffset]))

(def ^:const sector 2048)

(defn- u16 ^long [^bytes b i]
  (bit-or (iso/u8 b i) (bit-shift-left (iso/u8 b (inc i)) 8)))

(defn- u32 ^long [^bytes b i] (iso/u32le b i))

(defn- u64 ^long [^bytes b i]
  (+ (u32 b i) (bit-shift-left (u32 b (+ i 4)) 32)))

(defn- tag-id
  "The descriptor tag's identifier, or nil if `b` doesn't start with a
  valid tag (checksum over bytes 0-15, skipping byte 4)."
  [^bytes b]
  (when (>= (alength b) 16)
    (let [sum (reduce (fn [s i] (if (= i 4) s (+ s (iso/u8 b i)))) 0 (range 16))]
      (when (= (bit-and sum 0xff) (iso/u8 b 4))
        (u16 b 0)))))

(defn- read-block [image lba]
  (iso/read-sectors image lba 1))

(defn udf?
  "Whether the image has a UDF anchor at sector 256."
  [image]
  (= 2 (tag-id (read-block image 256))))

;; ------------------------------------------------------------ volume

(defn- volume-descriptors
  "The descriptors of the main volume descriptor sequence."
  [image]
  (let [avdp (read-block image 256)
        len (u32 avdp 16)
        loc (u32 avdp 20)]
    (loop [i 0 out []]
      (if (>= (* i sector) len)
        out
        (let [d (read-block image (+ loc i))
              id (tag-id d)]
          (cond
            (nil? id) out
            (= id 8) out                ; terminating descriptor
            :else (recur (inc i) (conj out [id d]))))))))

(defn- regid-name [^bytes b off]
  ;; A regid: flags byte, then 23 bytes of identifier.
  (str/replace (String. b (int (inc off)) 23 "ISO-8859-1") #"\u0000+$" ""))

(defn- partition-maps [^bytes lvd]
  (let [n (u32 lvd 268)]
    (loop [i 0 off 440 out []]
      (if (= i n)
        out
        (let [type (iso/u8 lvd off)
              len (iso/u8 lvd (inc off))]
          (recur (inc i) (+ off len)
                 (conj out
                       (case (int type)
                         1 {:type :physical :partition (u16 lvd (+ off 4))}
                         2 (let [id (regid-name lvd (+ off 4))]
                             {:type (cond (str/includes? id "Metadata") :metadata
                                          (str/includes? id "Sparable") :sparable
                                          (str/includes? id "Virtual") :virtual
                                          :else :unknown)
                              :id id
                              :partition (u16 lvd (+ off 38))
                              :metadata-file (u32 lvd (+ off 40))
                              :mirror-file (u32 lvd (+ off 44))})
                         {:type :unknown}))))))))

(defn- timestamp
  "A UDF timestamp (12 bytes) as an OffsetDateTime, or nil."
  [^bytes b off]
  (let [tz (u16 b off)
        year (u16 b (+ off 2))]
    (when (pos? year)
      (try
        (let [minutes (bit-and tz 0xfff)
              minutes (if (>= minutes 0x800) (- minutes 0x1000) minutes)
              offset (if (and (= 1 (bit-shift-right tz 12)) (not= minutes -2047))
                       (ZoneOffset/ofTotalSeconds (* 60 minutes))
                       ZoneOffset/UTC)]
          (OffsetDateTime/of (LocalDateTime/of (int year) (iso/u8 b (+ off 4)) (iso/u8 b (+ off 5))
                                               (iso/u8 b (+ off 6)) (iso/u8 b (+ off 7))
                                               (iso/u8 b (+ off 8)))
                             offset))
        (catch Exception _ nil)))))

;; ------------------------------------------------------------ files

(declare file-entry parse-file-entry read-runs)

(defn- last-written-sector
  "The last sector of the image that isn't all zeros, or nil."
  [image]
  (let [^java.io.RandomAccessFile raf (:raf image)
        total (quot (.length raf) sector)]
    (loop [end total]
      (when (pos? end)
        (let [start (max 0 (- end 256))
              ^bytes b (iso/read-sectors image start (- end start))
              hit (some (fn [s]
                          (let [off (* (- s start) sector)]
                            (when (some #(not (zero? (aget b (int %)))) (range off (+ off sector)))
                              s)))
                        (range (dec end) (dec start) -1))]
          (or hit (recur start)))))))

(defn- vat
  "The Virtual Allocation Table (UDF 2.00 and later) of the virtual
  partition over physical map `ref`: a vector of physical-partition
  blocks, indexed by virtual block. Its File Entry is the last sector
  written, or close to it."
  [vol ref]
  (let [image (:image vol)
        last-s (or (last-written-sector image)
                   (throw (ex-info "UDF: empty image, no VAT" {})))
        fe (some (fn [s]
                   (let [b (read-block image s)]
                     (when (and (#{261 266} (tag-id b)) (= 248 (iso/u8 b 27)))
                       (parse-file-entry vol b ref (str "sector " s)))))
                 (range last-s (max -1 (- last-s 32)) -1))
        _ (when-not fe
            (throw (ex-info "UDF: virtual partition, but no VAT near the end of the image" {})))
        ^bytes data (or (:embedded fe) (read-runs image (:extents fe)))
        header (u16 data 0)
        n (quot (- (min (alength data) (:size fe)) header) 4)]
    (vec (for [i (range n)] (u32 data (+ header (* 4 i)))))))

(defn- volume
  "What reading the filesystem needs: partition starts, the partition
  maps, and the File Set Descriptor's address."
  [image]
  (let [descs (volume-descriptors image)
        by-id (fn [id] (keep (fn [[i d]] (when (= i id) d)) descs))
        lvd (or (first (by-id 6)) (throw (ex-info "UDF: no logical volume descriptor" {})))
        starts (into {} (for [^bytes pd (by-id 5)] [(u16 pd 22) (u32 pd 188)]))
        pvd (first (by-id 1))
        vol {:image image
             :block (u32 lvd 212)
             :starts starts
             :maps (partition-maps lvd)
             :fsd {:lbn (u32 lvd 252) :ref (u16 lvd 256)}
             :created (when pvd (timestamp pvd 376))}]
    (when-not (= sector (:block vol))
      (throw (ex-info (str "UDF: block size " (:block vol) " not supported") {})))
    (when-let [bad (seq (remove (comp #{:physical :metadata :virtual} :type) (:maps vol)))]
      (throw (ex-info (str "UDF: partition type not supported: " (pr-str (map :id bad))) {})))
    ;; A metadata partition is a file in its physical partition; its
    ;; extents map metadata blocks to sectors. A virtual partition is
    ;; mapped block by block by the VAT, the last thing written.
    (assoc vol :maps
           (vec (for [m (:maps vol)]
                  (let [phys (some #(when (and (= :physical (:type %))
                                               (= (:partition m) (:partition %))) %)
                                   (:maps vol))
                        ref (.indexOf ^java.util.List (:maps vol) phys)]
                    (case (:type m)
                      :metadata
                      (assoc m :extents (:extents (file-entry vol {:ref ref :lbn (:metadata-file m)})))
                      :virtual
                      (assoc m :vat (vat vol ref))
                      m)))))))

(defn- physical-runs
  "[sector bytes] runs for `len` bytes at block `lbn` of partition `ref`."
  [{:keys [starts maps]} ref lbn len]
  (let [m (get maps ref)]
    (case (:type m)
      :physical [[(+ (get starts (:partition m)) lbn) len]]
      :metadata
      ;; Walk the metadata file's extents to the block, then take `len`
      ;; bytes from there, across extents if need be.
      (loop [[[s n] & more] (:extents m) skip (* lbn sector) want len out []]
        (cond
          (or (nil? s) (<= want 0)) out
          (>= skip n) (recur more (- skip n) want out)
          :else (let [take (min want (- n skip))]
                  (recur more 0 (- want take)
                         (conj out [(+ s (quot skip sector)) take])))))
      :virtual
      ;; Block by block through the VAT, into the physical partition,
      ;; joining blocks that land next to each other.
      (let [phys (some #(when (and (= :physical (:type %)) (= (:partition m) (:partition %))) %)
                       maps)
            base (get starts (:partition phys))]
        (reduce (fn [runs i]
                  (let [v (get (:vat m) (+ lbn i))
                        _ (when (or (nil? v) (= v 0xffffffff))
                            (throw (ex-info (str "UDF: virtual block " (+ lbn i) " not in the VAT") {})))
                        s (+ base v)
                        n (min sector (- len (* i sector)))
                        [ps pn] (peek runs)]
                    (if (and ps (= s (+ ps (quot pn sector))) (zero? (mod pn sector)))
                      (conj (pop runs) [ps (+ pn n)])
                      (conj runs [s n]))))
                []
                (range (quot (+ len (dec sector)) sector))))
      (throw (ex-info (str "UDF: partition reference " ref " has no map") {})))))

(defn- read-runs
  "The bytes of `runs`, concatenated."
  ^bytes [image runs]
  (let [out (java.io.ByteArrayOutputStream.)]
    (doseq [[s n] runs]
      (let [b (iso/read-sectors image s (quot (+ n (dec sector)) sector))]
        (.write out b 0 (int (min n (alength b))))))
    (.toByteArray out)))

(defn- read-block-at [vol {:keys [ref lbn]}]
  (read-runs (:image vol) (physical-runs vol ref lbn sector)))

(defn- allocation-descriptors
  "[{:ref :lbn :len :kind}] from `n` bytes of ADs at `off` in `b`, by
  type: 0 short (in the entry's own partition), 1 long. Follows
  continuation extents."
  [vol ^bytes b off n ad-type ref]
  (let [size (if (= ad-type 0) 8 16)]
    (loop [pos off end (+ off n) b b out []]
      (if (> (+ pos size) end)
        out
        (let [raw (u32 b pos)
              kind (bit-shift-right raw 30)
              len (bit-and raw 0x3fffffff)
              lbn (u32 b (+ pos 4))
              aref (if (= ad-type 0) ref (u16 b (+ pos 8)))]
          (cond
            (zero? len) out
            (= kind 3)                  ; continues in an Allocation Extent Descriptor
            (let [aed (read-block-at vol {:ref aref :lbn lbn})]
              (recur 24 (+ 24 (u32 aed 20)) aed out))
            :else (recur (+ pos size) end b
                         (conj out {:ref aref :lbn lbn :len len :kind kind}))))))))

(defn- parse-file-entry
  [vol ^bytes b ref where]
  (let [id (tag-id b)
        [ea-at base] (case id
                       261 [168 176]
                       266 [208 216]
                       (throw (ex-info (str "UDF: no file entry at " where
                                            " (tag " id ")") {})))
        l-ea (u32 b ea-at)
        l-ad (u32 b (+ ea-at 4))
        flags (u16 b 34)
        ad-type (bit-and flags 7)
        size (u64 b 56)
        start (+ base l-ea)]
    (merge {:dir? (= 4 (iso/u8 b 27)) :file-type (iso/u8 b 27) :size size}
           (if (= ad-type 3)
             {:embedded (java.util.Arrays/copyOfRange b (int start) (int (+ start (min l-ad size))))
              :extents []}
             (let [ads (allocation-descriptors vol b start l-ad ad-type ref)]
               {:extents (vec (for [{:keys [ref lbn len kind]} ads
                                    :when (zero? kind)
                                    run (physical-runs vol ref lbn len)]
                                run))})))))

(defn- file-entry
  "The File Entry (or Extended File Entry) at `icb`:
  {:dir? :size :extents [[sector bytes]] :embedded bytes-or-nil}.
  Only recorded extents count; an unrecorded one reads as zeros on a
  real drive and never holds video."
  [vol {:keys [ref] :as icb}]
  (parse-file-entry vol (read-block-at vol icb) ref (pr-str icb)))

(defn- d-string
  "A file identifier: compression id 8 (one byte a character) or 16
  (UTF-16BE), then the characters."
  [^bytes b off n]
  (when (pos? n)
    (case (iso/u8 b off)
      8 (String. b (int (inc off)) (int (dec n)) "ISO-8859-1")
      16 (String. b (int (inc off)) (int (dec n)) "UTF-16BE")
      (String. b (int (inc off)) (int (dec n)) "ISO-8859-1"))))

(defn- directory
  "[{:name :icb :dir?}] for the directory whose entry is `fe`."
  [vol fe]
  (let [^bytes data (or (:embedded fe) (read-runs (:image vol) (:extents fe)))
        end (min (alength data) (:size fe))]
    (loop [pos 0 out []]
      (if (> (+ pos 38) end)
        out
        (let [l-fi (iso/u8 data (+ pos 19))
              l-iu (u16 data (+ pos 36))
              chars (iso/u8 data (+ pos 18))
              next-pos (+ pos (bit-and (+ 38 l-iu l-fi 3) (bit-not 3)))]
          (if (not= 257 (tag-id (java.util.Arrays/copyOfRange data (int pos) (int (+ pos 16)))))
            out
            (recur next-pos
                   (if (or (bit-test chars 2) (bit-test chars 3)) ; deleted, parent
                     out
                     (conj out {:name (d-string data (+ pos 38 l-iu) l-fi)
                                :dir? (bit-test chars 1)
                                :icb {:lbn (u32 data (+ pos 24)) :ref (u16 data (+ pos 28))}})))))))))

(defn files
  "{\"/PATH/NAME.EXT\" [[sector bytes] ...]} for every file, upper case."
  [image]
  (let [vol (volume image)
        fsd (read-block-at vol (:fsd vol))
        _ (when-not (= 256 (tag-id fsd))
            (throw (ex-info "UDF: no file set descriptor" {})))
        root {:lbn (u32 fsd 404) :ref (u16 fsd 408)}]
    (loop [todo [["" root]] seen #{} out {}]
      (if-let [[prefix icb] (first todo)]
        (if (or (seen icb) (> (count seen) 100000))
          (recur (rest todo) seen out)
          (let [entries (for [e (directory vol (file-entry vol icb))
                              :when (not (str/blank? (:name e)))]
                          (assoc e :path (str prefix "/" (str/upper-case (:name e)))))]
            (recur (concat (rest todo) (for [e entries :when (:dir? e)] [(:path e) (:icb e)]))
                   (conj seen icb)
                   (into out (for [e entries :when (not (:dir? e))]
                               [(:path e) (:extents (file-entry vol (:icb e)))])))))
        out))))

(defn created
  "The volume's recording date (for a camcorder disc: when it was
  finalized), or nil."
  [image]
  (try (:created (volume image)) (catch Exception _ nil)))
