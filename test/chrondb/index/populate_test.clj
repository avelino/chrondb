(ns chrondb.index.populate-test
  "Tests for the startup index population guard.

  The bug these pin was measured on a live store on 2026-12-01: every process
  that opened a store re-indexed all 211.150 documents from scratch, because
  nothing recorded that the index had already been built. The pass never
  finished, so `open` never returned and the service never bound its port."
  (:require [clojure.test :refer [deftest testing is]]
            [chrondb.index.lucene :as lucene]
            [chrondb.index.protocol :as index]
            [chrondb.storage.git.core :as git]
            [chrondb.storage.protocol :as storage]
            [chrondb.test-helpers :as helpers]))

(defn- with-store
  "Calls `f` with a real git storage and a Lucene index over fresh temp
  directories, cleaning both up afterwards.

  A function rather than a macro so that neither clj-kondo nor a reader needs
  to be told how its bindings work."
  [f]
  (let [data-dir (helpers/create-temp-dir)
        index-dir (helpers/create-temp-dir)
        store (git/create-git-storage data-dir)
        idx (lucene/create-lucene-index index-dir)]
    (try
      (f store idx)
      (finally
        (try (.close idx) (catch Exception _ nil))
        (try (storage/close store) (catch Exception _ nil))
        (helpers/delete-directory index-dir)
        (helpers/delete-directory data-dir)))))

(defn- populate
  "One synchronous population pass, stamped with the storage's current head."
  [idx store]
  (lucene/ensure-index-populated
   idx store "main" {:async? false :head (git/head-commit-id store "main")}))

(deftest a-fresh-index-is-populated
  (testing "an index with no marker is built from storage"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (let [result (populate idx store)]
          (is (= :populated (:status result)))
          (is (= 1 (:indexed result))))))))

(deftest reopening-an-index-built-from-this-head-does-not-rebuild-it
  (testing "a second populate pass over an unchanged store is skipped"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (populate idx store)
        (let [again (populate idx store)]
          (is (= :up-to-date (:status again))
              "the index was rebuilt even though the store had not moved")
          (is (= (git/head-commit-id store "main") (:head again))))))))

(deftest a-moved-head-rebuilds-the-index
  (testing "a write since the last pass makes the index stale again"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (populate idx store)
        (storage/save-document store {:id "user:2" :name "Bob"} "main")
        (let [result (populate idx store)]
          (is (= :populated (:status result)))
          (is (= 2 (:indexed result))))))))

(deftest without-a-head-the-index-is-always-rebuilt
  (testing "a storage that cannot report a head gets the old unconditional pass"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (lucene/ensure-index-populated idx store "main" {:async? false :head nil})
        (let [again (lucene/ensure-index-populated
                     idx store "main" {:async? false :head nil})]
          (is (= :populated (:status again))
              "with no head to compare, skipping would risk serving a stale index"))))))

(deftest a-document-deleted-from-storage-leaves-the-index
  (testing "a rebuild drops index entries storage no longer has"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (storage/save-document store {:id "user:2" :name "Bob"} "main")
        (populate idx store)
        (storage/delete-document store "user:2" "main")
        (populate idx store)
        ;; What this proves: the index holds exactly the surviving document.
        ;; It does not probe `user:2` directly, because this search arity was
        ;; observed returning every indexed id regardless of the field and
        ;; value asked for, so an empty result for `user:2` would prove
        ;; nothing. A result set of exactly one id does.
        (is (= ["user:1"]
               (:ids (index/search-query idx {:field "id" :value "user:1"} "main" {:limit 10})))
            "a document removed from storage stayed in the index")))))

(deftest a-populated-index-still-answers-searches
  (testing "the guard does not skip a pass the index actually needed"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (populate idx store)
        (is (= ["user:1"]
               (:ids (index/search-query idx {:field "name" :value "Alice"} "main" {:limit 10}))))))))

(deftest the-marker-survives-reopening-the-index-directory
  (testing "the marker lives in the Lucene commit, not in memory"
    (let [data-dir (helpers/create-temp-dir)
          index-dir (helpers/create-temp-dir)
          store (git/create-git-storage data-dir)]
      (try
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (let [head (git/head-commit-id store "main")
              first-index (lucene/create-lucene-index index-dir)]
          (lucene/ensure-index-populated first-index store "main" {:async? false :head head})
          (.close first-index)
          ;; A new process opening the same index directory.
          (let [reopened (lucene/create-lucene-index index-dir)]
            (try
              (let [result (lucene/ensure-index-populated
                            reopened store "main" {:async? false :head head})]
                (is (= :up-to-date (:status result))
                    "a fresh process rebuilt an index that was already current"))
              (finally (.close reopened)))))
        (finally
          (try (storage/close store) (catch Exception _ nil))
          (helpers/delete-directory index-dir)
          (helpers/delete-directory data-dir))))))
