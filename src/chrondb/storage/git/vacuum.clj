(ns chrondb.storage.git.vacuum
  "Repository maintenance for the Git-backed store.

   ChronDB writes one commit per document and never packs, so a long-lived
   store accumulates loose objects that were never delta-compressed. This
   namespace provides the cheap gate that decides whether packing is worth
   doing, and the repack itself.

   Nothing here deletes anything."
  (:require [chrondb.util.locks :as locks]
            [chrondb.util.logging :as log]
            [clojure.java.io :as io])
  (:import [java.util Date]
           [org.eclipse.jgit.api Git]
           [org.eclipse.jgit.lib Repository]))

;; Git's own default for gc.auto, and the 256-way fanout of objects/??.
;; Sampling one bucket and scaling by the fanout is how `git gc --auto`
;; estimates the loose object count without stat'ing every object.
(def ^:private default-gc-auto 6700)
(def ^:private fanout 256)
(def ^:private sample-bucket "17")

(defn- parse-count
  "Parses a non-negative integer from Git config. Returns nil when the value is
   absent or malformed, so callers can fall back to a default: this runs on the
   store-open path, where a throw would make the database unopenable."
  [^String value]
  (when value
    (try
      (Long/parseLong (.trim value))
      (catch NumberFormatException _ nil))))

(defn- objects-dir
  "The repository's objects directory, or nil for a repository with no
   filesystem backing (in-memory and DFS repositories)."
  [^Repository repo]
  (when-let [dir (.getDirectory repo)]
    (io/file dir "objects")))

(defn- count-files
  "Number of plain files directly inside dir. Subdirectories do not count."
  [dir]
  (if (and dir (.isDirectory ^java.io.File dir))
    (count (filter (fn [^java.io.File f] (.isFile f))
                   (.listFiles ^java.io.File dir)))
    0))

(defn gc-auto
  "The repository's effective gc.auto, falling back to Git's default of 6700
   when unset or malformed."
  [^Repository repo]
  (or (parse-count (.getString (.getConfig repo) "gc" nil "auto"))
      default-gc-auto))

(defn auto-threshold
  "Loose objects in one fanout bucket above which a vacuum is worth running.

   Mirrors Git's own arithmetic, (gc.auto + 255) / 256. Returns 0 when gc.auto
   is zero or negative, which disables the gate entirely."
  [^Repository repo]
  (let [configured (gc-auto repo)]
    (if (pos? configured)
      (quot (+ configured (dec fanout)) fanout)
      0)))

(defn sample-loose
  "Loose objects in the objects/17 bucket.

   One bucket out of 256, which is the whole point: a full count stats every
   loose object, and on a neglected store that is the cost this gate exists to
   avoid."
  [^Repository repo]
  (count-files (some-> (objects-dir repo) (io/file sample-bucket))))

(defn pack-count
  "Number of packfiles in the repository."
  [^Repository repo]
  (let [dir (some-> (objects-dir repo) (io/file "pack"))]
    (if (and dir (.isDirectory ^java.io.File dir))
      (count (filter (fn [^java.io.File f]
                       (and (.isFile f) (.endsWith (.getName f) ".pack")))
                     (.listFiles ^java.io.File dir)))
      0)))

(defn needs-vacuum?
  "True when the sampled bucket has reached the gc.auto threshold."
  [^Repository repo]
  (let [threshold (auto-threshold repo)]
    (and (pos? threshold)
         (>= (sample-loose repo) threshold))))

(defn stats
  "Non-destructive snapshot of the store's packing state.

   Never calls GarbageCollectCommand.getStatistics, which stats every loose
   object."
  [^Repository repo]
  (let [sample (sample-loose repo)
        threshold (auto-threshold repo)]
    {:loose-sample sample
     :loose-estimate (* fanout sample)
     :packs (pack-count repo)
     :gc-auto (gc-auto repo)
     :threshold threshold
     :needs-vacuum (and (pos? threshold) (>= sample threshold))}))

;; --- the operation ---

;; Git dirs with a vacuum running in THIS process. The gc.pid lock covers other
;; processes; this covers two threads of our own without waiting on the OS lock.
(defonce ^:private in-flight (atom #{}))

(defn- loose-object-files
  "Every loose object in the repository, across all 256 fanout buckets.

   This stats every loose object, so it is only ever called from vacuum!, which
   is already about to rewrite them all. The gate uses sample-loose instead."
  [^Repository repo]
  (when-let [^java.io.File objects (objects-dir repo)]
    (->> (or (.listFiles objects) [])
         (filter (fn [^java.io.File d]
                   (and (.isDirectory d)
                        (re-matches #"[0-9a-f]{2}" (.getName d)))))
         (mapcat (fn [^java.io.File d]
                   (filter (fn [^java.io.File f] (.isFile f))
                           (or (.listFiles d) [])))))))

(defn- loose-footprint
  [^Repository repo]
  (let [files (loose-object-files repo)]
    {:count (count files)
     :bytes (reduce + 0 (map (fn [^java.io.File f] (.length f)) files))}))

(defn- gc-lock-held?
  "True when another process is running a gc on this repository."
  [^java.io.File git-dir]
  (let [pid-file (io/file git-dir "gc.pid")]
    (and (.exists pid-file)
         (locks/lock-held? pid-file))))

(defn- repack!
  [^Repository repo]
  (-> (Git/wrap repo)
      (.gc)
      ;; Expiring at the epoch is what disarms pruning: no loose object can be
      ;; older than 1970, so none is ever a prune candidate and the entire gain
      ;; comes from the repack plus dropping loose copies that made it into the
      ;; new pack. Do not "fix" this to a real date.
      (.setExpire (Date. 0))
      ;; From the second run onward these keep one generation of the previous
      ;; packs under objects/pack/preserved, which is the rollback path.
      ;; setPrunePreserved only discards that older generation of duplicates,
      ;; never an object the current pack does not already hold.
      (.setPreserveOldPacks true)
      (.setPrunePreserved true)
      (.setAggressive false)
      (.call)))

(defn vacuum!
  "Repacks the repository losslessly and drops the loose copies that the new
   pack now holds.

   Deletes no reachable object and no unreachable one: pruning is disarmed.
   Blocks for as long as the repack takes, which on a neglected store is
   minutes, and holds JGit's gc.pid for the duration.

   Returns {:status :ok ...} with before and after figures, or
   {:status :skipped :reason :in-progress | :unsupported-repository}.
   Throws ex-info with :type ::vacuum-failed when JGit fails."
  [^Repository repo]
  (if-let [^java.io.File git-dir (.getDirectory repo)]
    (let [guard-key (.getCanonicalPath git-dir)
          [previous _] (swap-vals! in-flight conj guard-key)]
      (if (contains? previous guard-key)
        {:status :skipped :reason :in-progress}
        (try
          (locks/clean-stale-gc-lock (.getPath git-dir))
          (if (gc-lock-held? git-dir)
            {:status :skipped :reason :in-progress}
            (let [before (loose-footprint repo)
                  started (System/currentTimeMillis)]
              (try
                (repack! repo)
                (catch Throwable e
                  (throw (ex-info (str "vacuum failed: " (.getMessage e))
                                  {:type ::vacuum-failed
                                   :git-dir guard-key}
                                  e))))
              (let [after (loose-footprint repo)]
                {:status :ok
                 :packs (pack-count repo)
                 :loose-before (:count before)
                 :loose-after (:count after)
                 :bytes-before (:bytes before)
                 :bytes-after (:bytes after)
                 :duration-ms (- (System/currentTimeMillis) started)})))
          (finally
            (swap! in-flight disj guard-key)))))
    {:status :skipped :reason :unsupported-repository}))

;; --- configuration and the automatic gate ---

;; Loose-object estimate above which the automatic path refuses and defers to an
;; operator. A first vacuum on a neglected store is an event of a different
;; order from every later one: measured at 332 s on a 12 GB store.
(def ^:private default-ceiling 50000)

(defn vacuum-mode
  "Either \"auto\" or \"off\". Defaults to off: a vacuum blocks for minutes and
   nothing should start one without being asked."
  [^Repository repo]
  (or (.getString (.getConfig repo) "chrondb" "vacuum" "mode") "off"))

(defn- ceiling
  [^Repository repo]
  (or (parse-count (.getString (.getConfig repo) "chrondb" "vacuum" "ceiling"))
      default-ceiling))

(defn configure-maintenance!
  "Seeds chrondb.vacuum.mode to off when the repository has no value for it,
   so the knob is discoverable in git config. An operator who chose auto keeps
   it: the key is only ever written when absent.

   Must be called on open as well as on create, because configure-repository
   only runs from create-repository and an existing store would otherwise never
   see a new setting.

   Deliberately does NOT write gc.pruneexpire. Setting it to never looks like
   the right way to stop a later gc from loosening packed objects again, but
   JGit cannot represent that value, verified on 7.8.0: GC.getExpireDate calls
   Instant.toEpochMilli on it and throws ArithmeticException: long overflow,
   which breaks every other caller of a bare .gc(), backup/archive.clj among
   them. vacuum! passes setExpire explicitly on each call instead, which is
   what actually disarms pruning and leaves unrelated callers alone.

   Returns true when something was written."
  [^Repository repo]
  (let [config (.getConfig repo)]
    (if (some? (.getString config "chrondb" "vacuum" "mode"))
      false
      (do
        (.setString config "chrondb" "vacuum" "mode" "off")
        (.save config)
        true))))

(defn maybe-auto-vacuum!
  "Runs a vacuum when the repository is configured for it and the loose object
   sample has crossed the gc.auto threshold.

   Never throws: this sits on the store-open path, where an exception would
   make the database unopenable. Returns a map whose :status is one of
   :disabled, :below-threshold, :above-ceiling, :error, or whatever vacuum!
   returned.

   Opening a store is not a rare event for every consumer. With mode off this
   costs one config read and touches no files."
  [^Repository repo]
  (try
    (if-not (= "auto" (vacuum-mode repo))
      {:status :disabled}
      (if-not (needs-vacuum? repo)
        {:status :below-threshold}
        (let [estimate (* fanout (sample-loose repo))
              limit (ceiling repo)]
          (if (> estimate limit)
            ;; Plain git, not a chrondb subcommand: no chrondb CLI has ever
            ;; had a `vacuum` command, and an instruction naming one sent
            ;; operators looking for something that does not exist.
            ;; `gc --no-prune` is what `repack!` does through JGit: repack and
            ;; drop the loose copies the new pack holds, deleting nothing.
            (let [command (str "git --git-dir=" (.getPath (.getDirectory repo)) " gc --no-prune")]
              (log/log-warn
               (str "Skipping automatic vacuum: about " estimate " loose objects "
                    "exceeds chrondb.vacuum.ceiling of " limit ". "
                    "This would block for minutes. Run it by hand: " command))
              {:status :above-ceiling
               :loose-estimate estimate
               :ceiling limit
               :command command})
            (vacuum! repo)))))
    (catch Throwable e
      {:status :error :message (.getMessage e)})))
