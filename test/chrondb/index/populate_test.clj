(ns chrondb.index.populate-test
  "What `ensure-index-populated` guarantees after one pass.

  These tests exist because the behaviour they pin was once catastrophically
  wrong in a way no test noticed: the pass committed once per document and
  reopened a reader per document without closing the last, so on a real store
  it produced thousands of segment files a minute and never finished."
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

(defn- populate [idx store]
  (lucene/ensure-index-populated idx store "main" {:async? false}))

(deftest a-fresh-index-is-populated
  (testing "every document storage holds reaches the index"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (storage/save-document store {:id "user:2" :name "Bob"} "main")
        (let [result (populate idx store)]
          (is (= :populated (:status result)))
          (is (= 2 (:indexed result))))))))

(deftest a-second-pass-does-not-duplicate-documents
  (testing "the rebuild replaces the index instead of appending to it"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (populate idx store)
        (let [again (populate idx store)]
          (is (= 1 (:indexed again)))
          ;; The count below is what `deleteAll` buys: without it a second
          ;; pass would leave two copies of user:1 in the index.
          (is (= 1 (count (:ids (index/search-query idx "name" "Alice" 10))))))))))

(deftest a-document-deleted-from-storage-leaves-the-index
  (testing "a rebuild drops index entries storage no longer has"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (storage/save-document store {:id "user:2" :name "Bob"} "main")
        (populate idx store)
        (storage/delete-document store "user:2" "main")
        (let [result (populate idx store)]
          (is (= 1 (:indexed result))
              "the deleted document must not be indexed again")
          ;; What this proves: the index holds exactly the surviving document.
          ;; It does not probe `user:2` directly, because this search arity was
          ;; observed returning every indexed id regardless of the field and
          ;; value asked for, so an empty result for `user:2` would prove
          ;; nothing. A result set of exactly one id does.
          (is (= ["user:1"] (:ids (index/search-query idx "name" "Alice" 10)))))))))

(deftest a-populated-index-still-answers-searches
  (testing "the single commit leaves a searcher that sees it"
    (with-store
      (fn [store idx]
        (storage/save-document store {:id "user:1" :name "Alice"} "main")
        (populate idx store)
        (is (seq (:ids (index/search-query idx "name" "Alice" 10)))
            "a committed rebuild must be visible to the reader")))))
