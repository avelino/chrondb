(ns chrondb.storage.git.vacuum-test
  (:require [chrondb.config :as config]
            [chrondb.storage.git.core :as git-core]
            [chrondb.storage.git.vacuum :as vacuum]
            [chrondb.storage.protocol :as protocol]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import [java.io File]))

(def test-repo-path "data/vacuum-test-repo")

(def test-config
  {:git {:default-branch "main"
         :committer-name "Test User"
         :committer-email "test@example.com"
         :push-enabled false
         :pull-on-start false}
   :logging {:level :info
             :file "test.log"}
   :storage {:data-dir "data"}})

(defn- delete-directory [^File directory]
  (when (.exists directory)
    (doseq [file (reverse (file-seq directory))]
      (.delete file))))

(defn- clean-test-repo [f]
  (delete-directory (io/file test-repo-path))
  (with-redefs [config/load-config (constantly test-config)]
    (f))
  (delete-directory (io/file test-repo-path)))

(use-fixtures :each clean-test-repo)

(defn- fresh-storage []
  (git-core/create-git-storage test-repo-path))

(defn- set-config! [repo section subsection name value]
  (doto (.getConfig repo)
    (.setString section subsection name value)
    (.save)))

(defn- reset-sample-bucket!
  "Empties objects/17 and puts n fake loose objects in it, so the sample is
   deterministic instead of depending on where real objects happen to hash."
  [repo n]
  (let [bucket (io/file (.getDirectory repo) "objects" "17")]
    (delete-directory bucket)
    (.mkdirs bucket)
    (doseq [i (range n)]
      (spit (io/file bucket (format "%038d" i)) "x"))
    bucket))

(deftest auto-threshold-reads-gc-auto-from-the-repo
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (testing "unset gc.auto falls back to git's own 6700"
      (is (= 6700 (:gc-auto (vacuum/stats repo))))
      (is (= 27 (vacuum/auto-threshold repo))))
    (testing "an explicit value is honoured with git's arithmetic"
      (set-config! repo "gc" nil "auto" "512")
      (is (= 2 (vacuum/auto-threshold repo))))
    (testing "zero disables the gate"
      (set-config! repo "gc" nil "auto" "0")
      (is (= 0 (vacuum/auto-threshold repo)))
      (is (false? (vacuum/needs-vacuum? repo))))
    (testing "a negative value disables the gate"
      (set-config! repo "gc" nil "auto" "-1")
      (is (= 0 (vacuum/auto-threshold repo)))
      (is (false? (vacuum/needs-vacuum? repo))))
    (testing "a malformed value must not throw: this runs on the open path"
      (set-config! repo "gc" nil "auto" "banana")
      (is (= 6700 (:gc-auto (vacuum/stats repo))))
      (is (= 27 (vacuum/auto-threshold repo))))))

(deftest sample-loose-counts-the-17-bucket
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (testing "an absent bucket samples as zero, not nil"
      (delete-directory (io/file (.getDirectory repo) "objects" "17"))
      (is (= 0 (vacuum/sample-loose repo))))
    (testing "files are counted and subdirectories are not"
      (let [bucket (reset-sample-bucket! repo 2)]
        (.mkdirs (io/file bucket "subdir"))
        (is (= 2 (vacuum/sample-loose repo)))))))

(deftest needs-vacuum-compares-the-sample-against-the-threshold
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (set-config! repo "gc" nil "auto" "512")
    (testing "below the threshold of 2 the gate stays shut"
      (reset-sample-bucket! repo 1)
      (is (false? (vacuum/needs-vacuum? repo))))
    (testing "at the threshold it opens"
      (reset-sample-bucket! repo 2)
      (is (true? (vacuum/needs-vacuum? repo))))))

(deftest stats-is-complete-and-non-destructive
  (let [storage (fresh-storage)
        repo (:repository storage)
        before (count (file-seq (.getDirectory repo)))
        result (vacuum/stats repo)]
    (testing "every documented key is present"
      (is (= #{:loose-sample :loose-estimate :packs :gc-auto
               :threshold :needs-vacuum}
             (set (keys result)))))
    (testing "the estimate is the sample scaled by the 256 fanout"
      (is (= (* 256 (:loose-sample result)) (:loose-estimate result))))
    (testing "reading stats changes nothing on disk"
      (is (= before (count (file-seq (.getDirectory repo))))))))

;; --- vacuum! ---

(defn- ref-tips
  "Every ref in the repository mapped to its target SHA."
  [repo]
  (into {} (map (fn [r] [(.getName r) (str (.getObjectId r))])
                (.getRefsByPrefix (.getRefDatabase repo) ""))))

(defn- insert-dangling-blob!
  "Writes a blob that no ref reaches. Returns its ObjectId."
  [repo ^String content]
  (let [inserter (.newObjectInserter repo)]
    (try
      (let [id (.insert inserter org.eclipse.jgit.lib.Constants/OBJ_BLOB
                        (.getBytes content "UTF-8"))]
        (.flush inserter)
        id)
      (finally (.close inserter)))))

(defn- object-exists? [repo id]
  (let [reader (.newObjectReader repo)]
    (try (.has reader id) (finally (.close reader)))))

(defn- hold-gc-pid!
  "Creates and holds an exclusive lock on gc.pid, as a running vacuum does.
   Returns a close function."
  [repo]
  (let [f (io/file (.getDirectory repo) "gc.pid")
        _ (spit f "4242 testhost")
        raf (java.io.RandomAccessFile. f "rw")
        ch (.getChannel raf)
        lock (.tryLock ch)]
    (fn [] (.release lock) (.close ch) (.close raf) (.delete f))))

(defn- save-docs! [storage n]
  (doseq [i (range n)]
    (protocol/save-document
     storage {:id (str "audit:" i) :_table "audit" :n i} nil)))

(deftest vacuum-packs-without-losing-anything
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (save-docs! storage 40)
    (let [tips-before (ref-tips repo)
          result (vacuum/vacuum! repo)]
      (testing "it reports success and real work"
        (is (= :ok (:status result)))
        (is (pos? (:packs result)))
        (is (< (:loose-after result) (:loose-before result)))
        (is (<= (:bytes-after result) (:bytes-before result))))
      (testing "every ref tip survives, including refs/notes/chrondb"
        (is (= tips-before (ref-tips repo)))
        (is (contains? tips-before "refs/notes/chrondb")))
      (testing "the documents are still readable through chrondb"
        (is (= 40 (count (protocol/get-documents-by-prefix
                          storage "audit:" nil))))))))

(deftest vacuum-deletes-no-unreachable-object
  (testing "pruning is disarmed, so a dangling blob survives"
    (let [storage (fresh-storage)
          repo (:repository storage)]
      (save-docs! storage 10)
      (let [dangling (insert-dangling-blob! repo "orphan evidence")]
        (is (true? (object-exists? repo dangling)))
        (is (= :ok (:status (vacuum/vacuum! repo))))
        (is (true? (object-exists? repo dangling)))))))

(deftest second-vacuum-does-not-re-explode-loose-objects
  (testing "the gc.pruneexpire trap: the second run must not loosen objects"
    (let [storage (fresh-storage)
          repo (:repository storage)]
      (save-docs! storage 40)
      (vacuum/vacuum! repo)
      (let [loose-after-first (vacuum/sample-loose repo)
            second-result (vacuum/vacuum! repo)]
        (is (= :ok (:status second-result)))
        (is (<= (vacuum/sample-loose repo) loose-after-first))))))

(deftest vacuum-on-a-store-with-no-history-succeeds
  (testing "only the initial empty commit: nothing to pack is not an error"
    (let [storage (fresh-storage)
          repo (:repository storage)
          result (vacuum/vacuum! repo)]
      (is (= :ok (:status result)))
      (is (nat-int? (:packs result)))
      (is (nat-int? (:loose-after result))))))

(deftest vacuum-refuses-a-repository-with-no-filesystem
  (testing "a clear refusal, not a ClassCastException"
    (let [repo (org.eclipse.jgit.internal.storage.dfs.InMemoryRepository.
                (org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription. "mem"))]
      (is (= {:status :skipped :reason :unsupported-repository}
             (vacuum/vacuum! repo))))))

(deftest vacuum-skips-while-another-holds-gc-pid
  (testing "a live vacuum elsewhere means skip, never race on the object store"
    (let [storage (fresh-storage)
          repo (:repository storage)
          close! (hold-gc-pid! repo)]
      (try
        (is (= {:status :skipped :reason :in-progress} (vacuum/vacuum! repo)))
        (finally (close!))))))

(deftest stats-after-vacuum-reports-the-pack
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (save-docs! storage 40)
    (vacuum/vacuum! repo)
    (let [result (vacuum/stats repo)]
      (is (pos? (:packs result)))
      (is (false? (:needs-vacuum result))))))

(deftest vacuum-fails-loudly-when-the-store-is-not-writable
  (testing "it throws, and the store is still readable afterwards"
    (let [storage (fresh-storage)
          repo (:repository storage)
          pack-dir (doto (io/file (.getDirectory repo) "objects" "pack") (.mkdirs))]
      (save-docs! storage 10)
      ;; The new packfile has to be created here, so this is the directory that
      ;; actually makes the repack fail.
      (.setWritable pack-dir false)
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"vacuum failed"
                              (vacuum/vacuum! repo)))
        (finally (.setWritable pack-dir true)))
      (testing "no evidence was lost by the failed attempt"
        (is (= 10 (count (protocol/get-documents-by-prefix
                          storage "audit:" nil)))))
      (testing "the in-flight guard was released, so a retry is possible"
        (is (= :ok (:status (vacuum/vacuum! repo))))))))

;; --- maintenance config and the auto gate ---

(deftest configure-maintenance-seeds-the-mode
  (let [storage (fresh-storage)
        repo (:repository storage)
        config (.getConfig repo)]
    (testing "creating a store makes the knob discoverable"
      (is (= "off" (.getString config "chrondb" "vacuum" "mode"))))
    (testing "a second call writes nothing"
      (is (false? (vacuum/configure-maintenance! repo))))
    (testing "an operator's explicit mode is never clobbered"
      (set-config! repo "chrondb" "vacuum" "mode" "auto")
      (vacuum/configure-maintenance! repo)
      (is (= "auto" (.getString (.getConfig repo) "chrondb" "vacuum" "mode"))))))

(deftest gc-pruneexpire-is-deliberately-never-written
  (testing "JGit 6.7 overflows on it and breaks every other caller of .gc()"
    (let [storage (fresh-storage)
          repo (:repository storage)]
      (is (nil? (.getString (.getConfig repo) "gc" nil "pruneexpire"))))))

(deftest a-bare-gc-still-works-on-a-managed-store
  (testing "regression: backup/archive.clj:98 calls .gc() with no expire set"
    (let [storage (fresh-storage)
          repo (:repository storage)]
      (save-docs! storage 10)
      (is (some? (-> (org.eclipse.jgit.api.Git/wrap repo)
                     (.gc)
                     (.setAggressive false)
                     (.call)))))))

(deftest configure-maintenance-runs-on-open-not-only-on-create
  (testing "both production stores were opened and never created"
    (let [storage (fresh-storage)
          _ (protocol/close storage)
          repo-dir (io/file test-repo-path)]
      ;; simulate a store that predates this feature
      (let [stale (org.eclipse.jgit.storage.file.FileRepositoryBuilder/create repo-dir)]
        (doto (.getConfig stale)
          (.unsetSection "chrondb" "vacuum")
          (.save))
        (.close stale))
      (let [reopened (git-core/open-git-storage test-repo-path)
            config (.getConfig (:repository reopened))]
        (is (= "off" (.getString config "chrondb" "vacuum" "mode")))))))

(deftest auto-gate-is-disabled-by-default
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (save-docs! storage 20)
    (let [packs-before (:packs (vacuum/stats repo))]
      (is (= :disabled (:status (vacuum/maybe-auto-vacuum! repo))))
      (is (= packs-before (:packs (vacuum/stats repo)))))))

(deftest auto-gate-off-costs-nothing
  (testing "it runs on every idle resume, so off must not walk the object store"
    (let [storage (fresh-storage)
          repo (:repository storage)
          sampled (atom 0)]
      (save-docs! storage 20)
      (with-redefs [vacuum/sample-loose (fn [_] (swap! sampled inc) 0)]
        (vacuum/maybe-auto-vacuum! repo))
      (is (= 0 @sampled)))))

(deftest auto-gate-stays-shut-below-the-threshold
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (set-config! repo "chrondb" "vacuum" "mode" "auto")
    (set-config! repo "gc" nil "auto" "512")
    (with-redefs [vacuum/sample-loose (constantly 1)]
      (is (= :below-threshold (:status (vacuum/maybe-auto-vacuum! repo)))))))

(deftest auto-gate-runs-when-enabled-and-over-threshold
  (let [storage (fresh-storage)
        repo (:repository storage)]
    (save-docs! storage 40)
    (set-config! repo "chrondb" "vacuum" "mode" "auto")
    (set-config! repo "gc" nil "auto" "512")
    (with-redefs [vacuum/sample-loose (constantly 5)]
      (is (= :ok (:status (vacuum/maybe-auto-vacuum! repo)))))
    (is (pos? (:packs (vacuum/stats repo))))))

(deftest auto-gate-refuses-above-the-ceiling
  (testing "a neglected store is an operator decision, not a blocked open"
    (let [storage (fresh-storage)
          repo (:repository storage)]
      (save-docs! storage 20)
      (set-config! repo "chrondb" "vacuum" "mode" "auto")
      (set-config! repo "gc" nil "auto" "512")
      (set-config! repo "chrondb" "vacuum" "ceiling" "1")
      (with-redefs [vacuum/sample-loose (constantly 5)]
        (let [result (vacuum/maybe-auto-vacuum! repo)]
          (is (= :above-ceiling (:status result)))
          (is (= 1280 (:loose-estimate result)))
          ;; This used to assert only `string?`, which a lie satisfies: the
          ;; message told operators to run `chrondb vacuum <path>`, and no
          ;; chrondb CLI has ever had a `vacuum` subcommand. An instruction
          ;; is only useful if the command in it exists.
          (is (str/starts-with? (:command result) "git ")
              "the suggested command must be one that exists")
          (is (not (str/includes? (:command result) "chrondb vacuum"))
              "chrondb has no `vacuum` subcommand")
          (is (str/includes? (:command result) (.getPath (.getDirectory repo)))
              "the suggestion must name the repository to act on")))
      (testing "and it did not pack anything"
        (is (= 0 (:packs (vacuum/stats repo))))))))

(deftest auto-gate-never-throws
  (testing "it sits on the open path: a failure must not make the db unopenable"
    (let [repo (org.eclipse.jgit.internal.storage.dfs.InMemoryRepository.
                (org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription. "mem"))]
      (is (map? (vacuum/maybe-auto-vacuum! repo)))
      (is (keyword? (:status (vacuum/maybe-auto-vacuum! repo)))))))
