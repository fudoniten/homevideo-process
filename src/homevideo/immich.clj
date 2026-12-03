(ns homevideo.immich
  "Just enough of the Immich API (3.x) to upload a video, describe it, put
  it in albums and tag it. The API key needs asset.upload, asset.update,
  album.create, album.read and albumAsset.create; tagging also needs
  tag.create and tag.asset. Authentik (OAuth) login
  on the server doesn't matter: API keys are Immich's own."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Version HttpRequest
            HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.file Path]
           [java.security MessageDigest]
           [java.time Duration OffsetDateTime ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util UUID]))

(defn client
  "{:url :key}, with a shared HttpClient."
  [url key]
  {:url (str/replace url #"/+$" "")
   :key key
   :http (-> (HttpClient/newBuilder)
             (.version HttpClient$Version/HTTP_1_1)
             (.connectTimeout (Duration/ofSeconds 30))
             (.build))})

(defn- send! [{:keys [^HttpClient http]} ^HttpRequest req]
  (let [resp (.send http req (HttpResponse$BodyHandlers/ofString))
        body (.body resp)]
    {:status (.statusCode resp)
     :body (when-not (str/blank? body)
             (try (json/read-str body :key-fn keyword)
                  (catch Exception _ body)))}))

(defn call
  "A JSON API call; the parsed response, or throws on HTTP >= 300."
  [{:keys [url key] :as c} method path & [body]]
  (let [req (-> (HttpRequest/newBuilder (URI/create (str url "/api" path)))
                (.timeout (Duration/ofSeconds 60))
                (.header "x-api-key" key)
                (.header "Accept" "application/json")
                (.header "Content-Type" "application/json")
                (.method method (if (some? body)
                                  (HttpRequest$BodyPublishers/ofString (json/write-str body))
                                  (HttpRequest$BodyPublishers/noBody)))
                (.build))
        {:keys [status] :as resp} (send! c req)]
    (when (>= status 300)
      (throw (ex-info (str "Immich " method " " path ": HTTP " status " " (pr-str (:body resp)))
                      {:type ::http :status status :body (:body resp)})))
    (:body resp)))

(defn sha1-hex [file]
  (let [md (MessageDigest/getInstance "SHA-1")
        buf (byte-array (* 1024 1024))]
    (with-open [in (io/input-stream file)]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update md buf 0 n)
            (recur)))))
    (format "%040x" (BigInteger. 1 (.digest md)))))

(defn- iso-utc [^OffsetDateTime t]
  (.format (.withOffsetSameInstant t ZoneOffset/UTC) DateTimeFormatter/ISO_INSTANT))

(defn- multipart
  "A streamed multipart body: the form fields, then the file read from
  disk as it is sent."
  [boundary fields ^Path file filename]
  (let [part (fn [k v]
               (str "--" boundary "\r\nContent-Disposition: form-data; name=\"" k
                    "\"\r\n\r\n" v "\r\n"))
        head (str (apply str (map (fn [[k v]] (part k v)) fields))
                  "--" boundary "\r\nContent-Disposition: form-data; name=\"assetData\"; filename=\""
                  filename "\"\r\nContent-Type: video/mp4\r\n\r\n")
        tail (str "\r\n--" boundary "--\r\n")]
    (HttpRequest$BodyPublishers/concat
     (into-array java.net.http.HttpRequest$BodyPublisher
                 [(HttpRequest$BodyPublishers/ofString head)
                  (HttpRequest$BodyPublishers/ofFile file)
                  (HttpRequest$BodyPublishers/ofString tail)]))))

(defn- upload-once [{:keys [url key] :as c} file ^OffsetDateTime created legacy?]
  (let [f (io/file file)
        name (.getName f)
        stamp (iso-utc created)
        fields (cond-> [["fileCreatedAt" stamp]
                        ["fileModifiedAt" stamp]
                        ["filename" name]]
                 ;; Immich 2.x required these; 3.x dropped them.
                 legacy? (into [["deviceAssetId" (str "homevideo-" name)]
                                ["deviceId" "homevideo-process"]
                                ["metadata" "[]"]]))
        boundary (str (UUID/randomUUID))
        req (-> (HttpRequest/newBuilder (URI/create (str url "/api/assets")))
                ;; A long DVD title is a couple of GB, and Seattle is
                ;; across the overlay network.
                (.timeout (Duration/ofHours 6))
                (.header "x-api-key" key)
                (.header "Accept" "application/json")
                (.header "x-immich-checksum" (sha1-hex f))
                (.header "Content-Type" (str "multipart/form-data; boundary=" boundary))
                (.POST (multipart boundary fields (.toPath f) name))
                (.build))]
    (send! c req)))

(defn upload!
  "Upload a video. Returns {:id :status}, status \"created\" or
  \"duplicate\" (Immich already had a file with this checksum)."
  [c file created]
  (let [{:keys [status body]} (upload-once c file created false)
        {:keys [status body]} (if (and (= 400 status)
                                       (re-find #"deviceAssetId|deviceId" (pr-str body)))
                                (upload-once c file created true)
                                {:status status :body body})]
    (when (>= status 300)
      (throw (ex-info (str "Immich upload " (.getName (io/file file)) ": HTTP " status " " (pr-str body))
                      {:type ::http :status status :body body})))
    {:id (:id body) :status (or (:status body) "created")}))

(defn describe! [c asset-id description]
  (call c "PUT" (str "/assets/" asset-id) {:description description}))

(defn album!
  "The id of the album called `album-name`, made if it doesn't exist."
  [c album-name description]
  (or (some #(when (= album-name (:albumName %)) (:id %))
            (call c "GET" "/albums"))
      (:id (call c "POST" "/albums" {:albumName album-name :description description}))))

(defn add-to-album! [c album-id asset-ids]
  (call c "PUT" (str "/albums/" album-id "/assets") {:ids (vec asset-ids)}))

(defn tag!
  "The id of the tag called `tag-name`, made if it doesn't exist. Needs
  tag.create on the API key."
  [c tag-name]
  (:id (first (call c "PUT" "/tags" {:tags [tag-name]}))))

(defn tag-assets!
  "Needs tag.asset on the API key."
  [c tag-id asset-ids]
  (call c "PUT" (str "/tags/" tag-id "/assets") {:ids (vec asset-ids)}))
