(ns homevideo.iso-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [homevideo.iso :as iso])
  (:import [java.io ByteArrayOutputStream File]
           [java.time OffsetDateTime]))

;; A tiny ISO 9660 image, built by hand: the PVD at sector 16, the root
;; directory at 18 holding VIDEO_TS/ (sector 19), whose two files are at
;; sectors 20 and 21.

(defn- put-u32 [^bytes b off v]
  ;; both-endian: little-endian first, then big-endian
  (dotimes [i 4]
    (aset-byte b (+ off i) (unchecked-byte (bit-shift-right v (* 8 i))))
    (aset-byte b (+ off 4 (- 3 i)) (unchecked-byte (bit-shift-right v (* 8 i))))))

(defn- record ^bytes [name lba size dir?]
  (let [nb (if (bytes? name) name (.getBytes ^String name "ISO-8859-1"))
        len (let [l (+ 33 (alength nb))] (if (odd? l) (inc l) l))
        b (byte-array len)]
    (aset-byte b 0 (unchecked-byte len))
    (put-u32 b 2 lba)
    (put-u32 b 10 size)
    (aset-byte b 25 (if dir? 2 0))
    (aset-byte b 32 (unchecked-byte (alength nb)))
    (System/arraycopy nb 0 b 33 (alength nb))
    b))

(defn- put-records [^bytes img sector recs]
  (reduce (fn [off ^bytes r]
            (System/arraycopy r 0 img off (alength r))
            (+ off (alength r)))
          (* sector 2048) recs))

(defn tiny-iso ^File []
  (let [img (byte-array (* 22 2048))
        pvd (* 16 2048)]
    (aset-byte img pvd 1)
    (System/arraycopy (.getBytes "CD001") 0 img (inc pvd) 5)
    (System/arraycopy (record (byte-array [0]) 18 2048 true) 0 img (+ pvd 156) 34)
    ;; creation date 2004-07-15 13:45:10 at UTC+8 (32 quarter hours)
    (System/arraycopy (.getBytes "2004071513451000") 0 img (+ pvd 813) 16)
    (aset-byte img (+ pvd 829) 32)
    (put-records img 18 [(record (byte-array [0]) 18 2048 true)
                         (record (byte-array [1]) 18 2048 true)
                         (record "VIDEO_TS" 19 2048 true)])
    (put-records img 19 [(record (byte-array [0]) 19 2048 true)
                         (record (byte-array [1]) 18 2048 true)
                         (record "VTS_01_1.VOB;1" 20 2048 false)
                         (record "VTS_01_0.IFO;1" 21 100 false)])
    (java.util.Arrays/fill img (* 20 2048) (* 21 2048) (byte 7))
    (let [f (File/createTempFile "tiny" ".iso")]
      (.deleteOnExit f)
      (io/copy img f)
      f)))

(deftest reads-the-filesystem
  (with-open [image (iso/open-image (tiny-iso) false)]
    (is (= {"/VIDEO_TS/VTS_01_1.VOB" [[20 2048]]
            "/VIDEO_TS/VTS_01_0.IFO" [[21 100]]}
           (iso/files image)))
    (is (= (OffsetDateTime/parse "2004-07-15T13:45:10+08:00")
           (iso/created image)))
    (testing "copy-extents streams the bytes of a file"
      (let [out (ByteArrayOutputStream.)]
        (iso/copy-extents image [[20 2048]] false out)
        (is (= 2048 (.size out)))
        (is (every? #(= 7 %) (.toByteArray out)))))))

(deftest no-filesystem
  (let [f (File/createTempFile "junk" ".iso")]
    (.deleteOnExit f)
    (io/copy (byte-array (* 20 2048)) f)
    (with-open [image (iso/open-image f false)]
      (is (nil? (iso/created image)))
      (is (thrown? clojure.lang.ExceptionInfo (iso/files image))))))

(deftest raw-form2-sectors
  (testing "Form 2 sectors give 2324 bytes each; Form 1 sectors are skipped"
    (let [sec (fn [form2? fill]
                (let [b (byte-array 2352 (byte fill))]
                  (aset-byte b 18 (if form2? 0x20 0))
                  b))
          f (File/createTempFile "vcd" ".bin")]
      (.deleteOnExit f)
      (with-open [o (io/output-stream f)]
        (doseq [s [(sec true 1) (sec false 2) (sec true 3)]] (.write o ^bytes s)))
      (with-open [image (iso/open-image f true)]
        (let [out (ByteArrayOutputStream.)]
          (iso/copy-extents image [[0 3]] true out)
          (is (= (* 2 2324) (.size out)))
          (is (= #{1 3} (set (.toByteArray out)))))))))
