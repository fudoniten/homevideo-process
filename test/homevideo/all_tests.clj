(ns homevideo.all-tests
  (:require [clojure.test :as t]
            [homevideo.disc-test]
            [homevideo.iso-test]
            [homevideo.stt-test]
            [homevideo.udf-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (t/run-tests 'homevideo.iso-test 'homevideo.disc-test 'homevideo.stt-test 'homevideo.udf-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
