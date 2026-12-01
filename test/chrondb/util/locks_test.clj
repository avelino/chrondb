(ns chrondb.util.locks-test
  (:require [chrondb.test-helpers :as helpers]
            [chrondb.util.locks :as locks]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io RandomAccessFile]))

(def ^:private ten-minutes-ms 600000)

(defn- age-file!
  "Backdates the file past the 60s stale-lock timeout."
  [^java.io.File f]
  (.setLastModified f (- (System/currentTimeMillis) ten-minutes-ms))
  f)

(defn- held-lock-file
  "Creates an old lock file and holds an exclusive OS lock on it.
   Returns [file close-fn]. The lock is held by this JVM, which is the same
   situation a concurrent vacuum creates for a second process."
  [dir ^String name]
  (let [f (doto (io/file dir name) (spit "") (age-file!))
        raf (RandomAccessFile. f "rw")
        ch (.getChannel raf)
        lock (.tryLock ch)]
    [f (fn []
         (.release lock)
         (.close ch)
         (.close raf))]))

(deftest held-lock-is-never-removable-even-when-old
  (let [dir (helpers/create-temp-dir)]
    (try
      (let [[f close!] (held-lock-file dir "packed-refs.lock")]
        (try
          (testing "an old but held lock must not be removable"
            (is (true? (locks/stale-lock? f)))
            (is (true? (locks/lock-held? f)))
            (is (false? (locks/can-safely-remove-lock? f {}))))
          (testing "force? still overrides"
            (is (true? (locks/can-safely-remove-lock? f {:force? true}))))
          (testing "clean-stale-locks spares it"
            (is (= 0 (locks/clean-stale-locks dir)))
            (is (.exists f)))
          (finally (close!))))
      (finally (helpers/delete-directory dir)))))

(deftest orphaned-old-lock-is-removable
  (let [dir (helpers/create-temp-dir)]
    (try
      (let [f (doto (io/file dir "orphan.lock") (spit "") (age-file!))]
        (is (true? (locks/can-safely-remove-lock? f {})))
        (is (= 1 (locks/clean-stale-locks dir)))
        (is (not (.exists f))))
      (finally (helpers/delete-directory dir)))))

(deftest fresh-unheld-lock-is-removable
  (testing "not held means orphaned, removable even before the stale timeout"
    (let [dir (helpers/create-temp-dir)]
      (try
        (let [f (doto (io/file dir "fresh.lock") (spit ""))]
          (is (false? (locks/stale-lock? f)))
          (is (true? (locks/can-safely-remove-lock? f {}))))
        (finally (helpers/delete-directory dir))))))

(deftest check-held-false-skips-the-held-check
  (testing "callers that know no other process is running keep the old behavior"
    (let [dir (helpers/create-temp-dir)]
      (try
        (let [[f close!] (held-lock-file dir "opt-out.lock")]
          (try
            (is (true? (locks/can-safely-remove-lock? f {:check-held? false})))
            (finally (close!))))
        (finally (helpers/delete-directory dir))))))

(deftest gc-pid-is-invisible-to-find-lock-files
  (testing "documents why clean-stale-gc-lock has to exist at all"
    (let [dir (helpers/create-temp-dir)]
      (try
        (spit (io/file dir "gc.pid") "12345 somehost")
        (is (empty? (locks/find-lock-files dir)))
        (is (= 0 (locks/clean-stale-locks dir)))
        (finally (helpers/delete-directory dir))))))

(deftest clean-stale-gc-lock-removes-orphan-and-spares-held
  (let [dir (helpers/create-temp-dir)]
    (try
      (testing "an orphaned gc.pid is removed"
        (let [f (doto (io/file dir "gc.pid") (spit "12345 somehost") (age-file!))]
          (is (= 1 (locks/clean-stale-gc-lock dir)))
          (is (not (.exists f)))))
      (testing "a held gc.pid is spared: another vacuum is running"
        (let [[f close!] (held-lock-file dir "gc.pid")]
          (try
            (is (= 0 (locks/clean-stale-gc-lock dir)))
            (is (.exists f))
            (finally (close!)))))
      (finally (helpers/delete-directory dir)))))

(deftest clean-stale-gc-lock-handles-absent-and-nil
  (testing "no gc.pid, and a nil path, are both zero rather than an error"
    (let [dir (helpers/create-temp-dir)]
      (try
        (is (= 0 (locks/clean-stale-gc-lock dir)))
        (is (= 0 (locks/clean-stale-gc-lock nil)))
        (finally (helpers/delete-directory dir))))))

(deftest clean-all-chrondb-locks-counts-the-gc-lock
  (let [data (helpers/create-temp-dir)
        index (helpers/create-temp-dir)]
    (try
      (doto (io/file data "gc.pid") (spit "1 host") (age-file!))
      (doto (io/file data "packed-refs.lock") (spit "") (age-file!))
      (doto (io/file index "write.lock") (spit "") (age-file!))
      (is (= 3 (locks/clean-all-chrondb-locks data index)))
      (finally (helpers/delete-directory data)
               (helpers/delete-directory index)))))
