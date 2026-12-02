(ns homevideo.disc-test
  (:require [clojure.test :refer [deftest is testing]]
            [homevideo.disc :as disc]))

(def vcd-cue
  "FILE \"disc.bin\" BINARY
  TRACK 01 MODE2/2352
    FLAGS DCP
    INDEX 01 00:00:00
  TRACK 02 MODE2/2352
    FLAGS DCP
    INDEX 00 00:04:00
    INDEX 01 00:06:00
  TRACK 03 MODE2/2352
    INDEX 00 00:18:72
    INDEX 01 00:20:72
")

(deftest cue-sheet
  (is (= [{:track 1 :mode "MODE2/2352" :start 0}
          {:track 2 :mode "MODE2/2352" :start 450}
          {:track 3 :mode "MODE2/2352" :start 1572}]
         (disc/cue-tracks vcd-cue))))

(deftest vcd-tracks
  (testing "one recording per track after the first; the last runs to the end"
    (is (= [{:name "track02" :extents [[450 1122]] :form2? true}
            {:name "track03" :extents [[1572 1000]] :form2? true}]
           (disc/vcd-recordings (disc/cue-tracks vcd-cue) 2572))))
  (testing "tiny tracks are dropped"
    (is (= 1 (count (disc/vcd-recordings (disc/cue-tracks vcd-cue) 1600))))))

(def big (* 3 1024 1024))

(deftest dvd-title-sets
  (is (= [{:name "title01" :extents [[100 big] [200 big]] :form2? false}
          {:name "title03" :extents [[400 big]] :form2? false}]
         (disc/dvd-recordings
          {"/VIDEO_TS/VTS_01_2.VOB" [[200 big]]
           "/VIDEO_TS/VTS_01_1.VOB" [[100 big]]
           "/VIDEO_TS/VTS_01_0.VOB" [[50 big]]   ; menu
           "/VIDEO_TS/VTS_02_1.VOB" [[300 1000]] ; too small
           "/VIDEO_TS/VTS_03_1.VOB" [[400 big]]
           "/VIDEO_TS/VIDEO_TS.VOB" [[10 big]]}))))

(deftest avchd-and-data
  (let [files {"/PRIVATE/AVCHD/BDMV/STREAM/00001.MTS" [[10 big]]
               "/BDMV/STREAM/00002.MTS" [[20 big]]
               "/DCIM/CLIP0001.MOV" [[30 big]]
               "/DCIM/IMG0001.JPG" [[40 big]]}]
    (is (= ["bdmv-stream-00002-mts" "private-avchd-bdmv-stream-00001-mts"]
           (map :name (disc/avchd-recordings files))))
    (is (= ["bdmv-stream-00002-mts" "dcim-clip0001-mov" "private-avchd-bdmv-stream-00001-mts"]
           (map :name (disc/data-recordings files))))
    (is (= "avchd" (disc/guess-kind files)))
    (is (= "dvd-video" (disc/guess-kind {"/VIDEO_TS/VTS_01_1.VOB" []})))))
