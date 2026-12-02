(ns homevideo.log
  "Timestamped lines on stdout, for kubectl logs."
  (:import [java.time Instant]
           [java.time.temporal ChronoUnit]))

(defn- line [level msg]
  (locking *out*
    (println (str (.truncatedTo (Instant/now) ChronoUnit/SECONDS)) level msg)
    (flush)))

(defn info [msg] (line "INFO" msg))
(defn warn [msg] (line "WARN" msg))
(defn error [msg] (line "ERROR" msg))
