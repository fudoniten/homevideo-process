(ns homevideo.worker-test
  (:require [clojure.test :refer [deftest is testing]]
            [homevideo.worker :as worker]))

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
