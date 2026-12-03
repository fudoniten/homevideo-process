(ns homevideo.udf-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [homevideo.disc :as disc]
            [homevideo.iso :as iso]
            [homevideo.udf :as udf])
  (:import [java.io ByteArrayOutputStream File]
           [java.time OffsetDateTime]))

;; A UDF 2.50 image built by hand, the way AVCHD camcorder discs are laid
;; out: no ISO 9660 at all, a metadata partition (in two pieces) holding
;; the file set, the directories and the file entries, and the video in
;; the physical partition.
;;
;;   sector 256         anchor -> volume descriptors at 32..35
;;   300..              physical partition 0
;;     lbn 0  (300)     metadata file entry: metadata blocks 0-1 at lbn
;;                      10-11 (310-311), blocks 2-4 at lbn 20-22 (320-322)
;;   metadata 0 (310)   file set descriptor, root at metadata 1
;;   metadata 1 (311)   root directory entry, its data at metadata 2
;;   metadata 2 (320)   root directory: BDMV/ at metadata 3
;;   metadata 3 (321)   BDMV/ as an extended entry, directory embedded:
;;                      00000.m2ts (a UTF-16 name) at metadata 4
;;   metadata 4 (322)   00000.m2ts: long ADs to lbn 100 (400, 6144 bytes)
;;                      and lbn 150 (450, 1000 bytes)

(def ^:const S 2048)

(defn- put16 [^bytes b off v]
  (aset-byte b off (unchecked-byte v))
  (aset-byte b (inc off) (unchecked-byte (bit-shift-right v 8))))

(defn- put32 [^bytes b off v]
  (dotimes [i 4] (aset-byte b (+ off i) (unchecked-byte (bit-shift-right v (* 8 i))))))

(defn- put-bytes [^bytes b off ^bytes src]
  (System/arraycopy src 0 b off (alength src)))

(defn- tag!
  "Set a descriptor tag's id and checksum at `off`."
  [^bytes b off id]
  (put16 b off id)
  (put16 b (+ off 2) 3)
  (aset-byte b (+ off 4) 0)
  (aset-byte b (+ off 4)
             (unchecked-byte (reduce + (map #(bit-and (aget b (+ off %)) 0xff)
                                            (remove #{4} (range 16)))))))

(defn- block [] (byte-array S))

(defn- fid
  "A File Identifier Descriptor; name nil for the parent entry."
  ^bytes [name dir? lbn]
  (let [nb (when name
             (if (re-find #"[a-z]" name)
               (let [u (.getBytes ^String name "UTF-16BE")]
                 (byte-array (cons (byte 16) (seq u))))
               (byte-array (cons (byte 8) (seq (.getBytes ^String name "ISO-8859-1"))))))
        l-fi (if nb (alength nb) 0)
        len (bit-and (+ 38 l-fi 3) (bit-not 3))
        b (byte-array len)]
    (put16 b 16 1)
    (aset-byte b 18 (unchecked-byte (cond-> 0 dir? (bit-or 2) (nil? name) (bit-or 8))))
    (aset-byte b 19 (unchecked-byte l-fi))
    (put32 b 20 S)
    (put32 b 24 lbn)
    (put16 b 28 1)                      ; in the metadata partition
    (when nb (put-bytes b 38 nb))
    (tag! b 0 257)
    b))

(defn- cat-bytes ^bytes [& arrays]
  (let [o (ByteArrayOutputStream.)]
    (doseq [^bytes a arrays] (.write o a 0 (alength a)))
    (.toByteArray o)))

(defn- file-entry
  "A File Entry (tag 261), or an Extended one (266); `ads` are the
  allocation descriptor bytes, `ad-type` 0 short, 1 long, 3 embedded."
  ^bytes [extended? file-type size ad-type ^bytes ads]
  (let [b (block)
        base (if extended? 216 176)
        ea (if extended? 208 168)]
    (aset-byte b 27 (unchecked-byte file-type))
    (put16 b 34 ad-type)
    (put32 b 56 size)
    (put32 b (+ ea 4) (alength ads))
    (put-bytes b base ads)
    (tag! b 0 (if extended? 266 261))
    b))

(defn- short-ad ^bytes [len lbn]
  (let [b (byte-array 8)] (put32 b 0 len) (put32 b 4 lbn) b))

(defn- long-ad ^bytes [len lbn ref]
  (let [b (byte-array 16)] (put32 b 0 len) (put32 b 4 lbn) (put16 b 8 ref) b))

(defn metadata-image ^File []
  (let [img (byte-array (* 460 S))
        at (fn [sector ^bytes b] (put-bytes img (* sector S) b))
        avdp (doto (block) (put32 16 (* 4 S)) (put32 20 32) (tag! 0 2))
        pvd (block)
        _ (doto pvd
            (put16 376 (bit-or 0x1000 480))   ; local time, UTC+8
            (put16 378 2017) (aset-byte 380 5) (aset-byte 381 11)
            (aset-byte 382 12) (aset-byte 383 15) (aset-byte 384 30)
            (tag! 0 1))
        pd (doto (block) (put16 22 0) (put32 188 300) (put32 192 160) (tag! 0 5))
        lvd (block)
        regid (.getBytes "*UDF Metadata Partition" "ISO-8859-1")]
    (doto lvd
      (put32 212 S)
      (put32 248 S) (put32 252 0) (put16 256 1)
      (put32 264 70) (put32 268 2))
    ;; map 0: type 1, partition 0
    (aset-byte lvd 440 1) (aset-byte lvd 441 6) (put16 lvd 442 1) (put16 lvd 444 0)
    ;; map 1: metadata partition on partition 0, metadata file at lbn 0
    (aset-byte lvd 446 2) (aset-byte lvd 447 64)
    (put-bytes lvd (+ 446 5) regid)
    (put16 lvd (+ 446 36) 1) (put16 lvd (+ 446 38) 0) (put32 lvd (+ 446 40) 0)
    (tag! lvd 0 6)
    (at 256 avdp) (at 32 pvd) (at 33 pd) (at 34 lvd) (at 35 (doto (block) (tag! 0 8)))
    ;; the metadata file, in two pieces
    (at 300 (file-entry false 250 (* 5 S) 0 (cat-bytes (short-ad (* 2 S) 10) (short-ad (* 3 S) 20))))
    ;; metadata 0: file set descriptor
    (at 310 (doto (block) (put32 400 S) (put32 404 1) (put16 408 1) (tag! 0 256)))
    ;; metadata 1: root directory, data at metadata 2
    (let [dir (cat-bytes (fid nil true 1) (fid "BDMV" true 3))]
      (at 311 (file-entry false 4 (alength dir) 0 (short-ad (alength dir) 2)))
      (at 320 dir))
    ;; metadata 3: BDMV/, extended entry with the directory embedded
    (let [dir (cat-bytes (fid nil true 1) (fid "00000.m2ts" false 4))]
      (at 321 (file-entry true 4 (alength dir) 3 dir)))
    ;; metadata 4: the video, two extents in the physical partition
    (at 322 (file-entry false 5 (+ (* 3 S) 1000) 1
                        (cat-bytes (long-ad (* 3 S) 100 0) (long-ad 1000 150 0))))
    (java.util.Arrays/fill img (* 400 S) (* 403 S) (byte 5))
    (java.util.Arrays/fill img (* 450 S) (+ (* 450 S) 1000) (byte 6))
    (let [f (File/createTempFile "udf" ".iso")]
      (.deleteOnExit f)
      (io/copy img f)
      f)))

(deftest metadata-partition
  (with-open [image (iso/open-image (metadata-image) false)]
    (is (nil? (iso/pvd image)) "no ISO 9660 here")
    (is (udf/udf? image))
    (is (= {"/BDMV/00000.M2TS" [[400 (* 3 S)] [450 1000]]}
           (udf/files image)))
    (is (= (OffsetDateTime/parse "2017-05-11T12:15:30+08:00")
           (udf/created image)))
    (testing "through disc/: falls back to UDF and streams the file"
      (is (= (udf/files image) (disc/files image)))
      (is (= (udf/created image) (disc/created image)))
      (let [out (ByteArrayOutputStream.)]
        (iso/copy-extents image (get (disc/files image) "/BDMV/00000.M2TS") false out)
        (is (= (+ (* 3 S) 1000) (.size out)))
        (is (= #{5 6} (set (.toByteArray out))))))))

(deftest not-udf
  (with-open [image (iso/open-image (homevideo.iso-test/tiny-iso) false)]
    (is (not (udf/udf? image)))))

(deftest data-other-gets-looked-at
  (testing "an AVCHD disc the ripper called data-other is found to be avchd"
    (is (= "avchd" (disc/guess-kind {"/BDMV/STREAM/00000.M2TS" [[1 1]]})))))
