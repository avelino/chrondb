(ns chrondb.lib.logging-env-test
  "When `CHRONDB_DB_LOGS` is read, and what it does when it is.

  The *when* is the whole point. The read used to sit directly in a `defonce`
  body, which runs at namespace load, and under GraalVM native-image namespaces
  are loaded when the image is BUILT. So the dylib shipped with whatever the
  build machine had set, which was nothing, and no value in the caller's
  environment could turn logging back on. Every `open` failure in the shared
  library came with no diagnostic at all, while the error text told the caller
  to go read a log that was never written."
  (:require [clojure.test :refer [deftest testing is]]
            [chrondb.lib.core :as core]
            [chrondb.util.logging :as log]))

(deftest the-environment-is-not-read-until-the-first-call
  (testing "building the initializer reads nothing"
    (let [reads (atom 0)
          initializer (#'core/env-logging-initializer
                       (fn [_] (swap! reads inc) nil))]
      (is (zero? @reads)
          "the read has to wait for the caller's process, or the native image bakes in the build machine's answer")
      @initializer
      (is (= 1 @reads) "and it does happen, once, on first use"))))

(deftest the-flag-turns-logging-on
  (let [captured (atom nil)]
    (with-redefs [log/init! (fn [config] (reset! captured config))]
      @(#'core/env-logging-initializer (constantly "1")))
    (is (= {:min-level :info} @captured))))

(deftest anything-else-leaves-logging-alone
  (testing "only an exact 1 counts, so a 0 cannot accidentally enable logs"
    (doseq [value [nil "" "0" "true" "yes" "2"]]
      (let [captured (atom :untouched)]
        (with-redefs [log/init! (fn [config] (reset! captured config))]
          @(#'core/env-logging-initializer (constantly value)))
        (is (= :untouched @captured)
            (str "CHRONDB_DB_LOGS=" (pr-str value) " must not reconfigure logging"))))))
