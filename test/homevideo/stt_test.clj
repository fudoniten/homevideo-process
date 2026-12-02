(ns homevideo.stt-test
  (:require [clojure.test :refer [deftest is testing]]
            [homevideo.stt :as stt]))

(deftest subtitles
  (is (= (str "1\n00:00:01,500 --> 00:00:04,000\n你好\n\n"
              "2\n01:02:03,040 --> 01:02:05,000\n吃饭了吗\n\n")
         (stt/srt [{:start 1.5 :end 4 :text "你好"}
                   {:start 3723.04 :end 3725 :text "吃饭了吗"}]))))

(deftest reply-segments
  (testing "empty segments are dropped, text trimmed"
    (is (= [{:start 0.5 :end 2.0 :text "你好"}]
           (stt/segments {:segments [{:start 0.5 :end 2 :text " 你好 "}
                                     {:start 3 :end 4 :text ""}]}
                         10))))
  (testing "text without segments covers the clip"
    (is (= [{:start 0.0 :end 12.5 :text "你好"}]
           (stt/segments {:text "你好"} 12.5))))
  (is (= [] (stt/segments {:text "" :segments []} 3))))

(deftest fields
  (is (= [["segments" "true"]]
         (stt/request-fields {:api "wu-asr" :model "" :language ""})))
  (is (= [["segments" "true"] ["model" "sensevoice"]]
         (stt/request-fields {:api "wu-asr" :model "sensevoice"})))
  (is (= [["response_format" "verbose_json"] ["model" "large-v3"] ["language" "zh"]]
         (stt/request-fields {:api "openai" :model "large-v3"})))
  (is (thrown? clojure.lang.ExceptionInfo (stt/request-fields {:api "nope"}))))
