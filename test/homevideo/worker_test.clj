(ns homevideo.worker-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [homevideo.worker :as worker])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest upload-hours
  (is (nil? (worker/parse-hours "")))
  (is (= [0 7] (worker/parse-hours "0-7")))
  (is (= [22 6] (worker/parse-hours " 22 - 6 ")))
  (is (thrown? clojure.lang.ExceptionInfo (worker/parse-hours "midnight")))
  (is (thrown? clojure.lang.ExceptionInfo (worker/parse-hours "3-3")))
  (testing "0-7 is midnight up to 7 AM"
    (is (= [true true false false false]
           (map #(worker/in-window? [0 7] %) [0 6 7 12 23]))))
  (testing "a window across midnight"
    (is (= [true true true false false]
           (map #(worker/in-window? [22 6] %) [22 23 5 6 12])))))

(deftest settings-from-files
  (let [d (.toFile (Files/createTempDirectory "settings" (make-array FileAttribute 0)))
        config {:settings-dir (str d) :upload-hours "" :upload-tz "UTC"}]
    (testing "no file: the environment's value"
      (is (= "" (worker/setting config :upload-hours "upload-hours")))
      (is (worker/upload-allowed? config)))
    (testing "a file overrides it, trimmed, and is read again each time"
      (spit (io/file d "upload-hours") "0-24\n")
      (is (= "0-24" (worker/setting config :upload-hours "upload-hours")))
      (is (worker/upload-allowed? config)))
    (testing "a bad value holds uploads"
      (spit (io/file d "upload-hours") "nights")
      (is (not (worker/upload-allowed? config)))
      (spit (io/file d "upload-hours") "0-7")
      (spit (io/file d "upload-tz") "Mars/Olympus")
      (is (not (worker/upload-allowed? config))))))
