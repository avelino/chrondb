(ns chrondb.index.lucene
  (:require [chrondb.index.protocol :as protocol]
            [chrondb.storage.protocol :as storage]
            [clojure.string :as str]
            [chrondb.util.logging :as log])
  (:import [org.apache.lucene.store Directory FSDirectory LockObtainFailedException]
           [org.apache.lucene.analysis Analyzer]
           [org.apache.lucene.analysis.standard StandardAnalyzer]
           [org.apache.lucene.document Document StringField TextField Field$Store LongPoint DoublePoint NumericDocValuesField DoubleDocValuesField]
           [org.apache.lucene.index IndexWriter IndexWriterConfig IndexWriterConfig$OpenMode DirectoryReader Term IndexNotFoundException SegmentInfos]
           [org.apache.lucene.search IndexSearcher Query ScoreDoc TopDocs BooleanQuery$Builder BooleanClause$Occur MatchAllDocsQuery TermQuery WildcardQuery TermRangeQuery Sort SortField SortField$Type TopFieldCollector TopScoreDocCollector]
           [org.apache.lucene.queryparser.classic QueryParser ParseException]
           [java.nio.file Paths]))

(defn- normalize-field
  "Normalizes a field name for full-text search support."
  [field]
  (let [field-name (name field)]
    (if (str/ends-with? field-name "_fts")
      field-name
      (str field-name "_fts"))))

(defn- sanitize-sort-field
  [{:keys [field direction type]}]
  (let [sort-field (name field)
        direction (if (= :desc direction) :desc :asc)
        requested-type (keyword type)
        detected-type (cond
                        (and requested-type (not= requested-type :string)) requested-type
                        (or (= sort-field "age")
                            (= sort-field "price")
                            (= sort-field "count")
                            (= sort-field "score")
                            (= sort-field "timestamp")
                            (str/ends-with? sort-field "_id")
                            (str/ends-with? sort-field "_count")
                            (str/ends-with? sort-field "_score")) :long
                        :else :string)
        type detected-type]
    {:field sort-field
     :direction direction
     :type (keyword type)}))

(defn- sort-field->lucene
  [{:keys [field direction type]}]
  (let [reverse (= :desc direction)]
    (case type
      :score (SortField. SortField/FIELD_SCORE reverse)
      :doc   (SortField. SortField/FIELD_DOC reverse)
      :long  (SortField. field SortField$Type/LONG reverse)
      :double (SortField. field SortField$Type/DOUBLE reverse)
      (SortField. field SortField$Type/STRING reverse))))

(defn- build-sort
  [sort-descriptors]
  (when (seq sort-descriptors)
    (->> sort-descriptors
         (map sanitize-sort-field)
         (map sort-field->lucene)
         (into-array SortField)
         Sort.)))

(defn- parse-long-safe [s]
  (try
    (Long/parseLong s)
    (catch Exception _ nil)))

(defn- parse-double-safe [s]
  (try
    (Double/parseDouble s)
    (catch Exception _ nil)))

(defn- create-lucene-doc
  "Creates a Lucene Document from a Clojure map, using different analyzers."
  [doc _]
  (let [lucene-doc (Document.)]
    (.add lucene-doc (StringField. "id" (:id doc) Field$Store/YES))
    (doseq [[k v] (dissoc doc :id)]
      (when v
        (let [field-name (name k)
              field-value (str v)
              long-val (parse-long-safe field-value)
              double-val (when (nil? long-val)
                           (parse-double-safe field-value))]
          (.add lucene-doc (TextField. field-name field-value Field$Store/YES))

          (cond
            long-val
            (let [long-arr (long-array [long-val])]
              (.add lucene-doc (LongPoint. field-name long-arr))
              (.add lucene-doc (NumericDocValuesField. field-name long-val)))

            double-val
            (let [double-arr (double-array [double-val])]
              (.add lucene-doc (DoublePoint. field-name double-arr))
              (.add lucene-doc (DoubleDocValuesField. field-name double-val))))

          (when (or (= field-name "name")
                    (= field-name "description")
                    (= field-name "content")
                    (= field-name "text")
                    (= field-name "location")
                    (str/ends-with? field-name "_fts"))
            (.add lucene-doc (TextField. (normalize-field field-name) field-value Field$Store/YES))))))
    lucene-doc))

(defmulti ast->query (fn [_ clause] (:type clause)))

(def ^:dynamic *lucene-context* nil)

(defn- current-analyzer
  ([] (:default-analyzer *lucene-context*))
  ([preferred]
   (or preferred (:default-analyzer *lucene-context*))))

(defn- current-fts-analyzer []
  (:fts-analyzer *lucene-context*))

(defmethod ast->query :match-all
  [_ _]
  (MatchAllDocsQuery.))

(defmethod ast->query :term
  [_ {:keys [field value]}]
  (when (and field value)
    (TermQuery. (Term. field (str value)))))

(defmethod ast->query :wildcard
  [_ {:keys [field value]}]
  (when (and field value)
    (WildcardQuery. (Term. field (str/lower-case value)))))

(defmethod ast->query :fts
  [_ {:keys [field value analyzer]}]
  (let [normalized-field (normalize-field field)
        actual-analyzer (if (instance? org.apache.lucene.analysis.Analyzer analyzer)
                          analyzer
                          (current-fts-analyzer))
        parser (QueryParser. normalized-field (or actual-analyzer (current-analyzer)))]
    (.setAllowLeadingWildcard parser true)
    (try
      (.parse parser (str value))
      (catch Exception e
        (log/log-error (str "Error creating FTS query for field " normalized-field ": " (.getMessage e)))
        (throw e)))))

(defmethod ast->query :range
  [_ {:keys [field lower upper include-lower? include-upper? value-type]}]
  (case value-type
    :long (let [lower-val (if lower
                            (let [v (Long/parseLong (str lower))]
                              (if include-lower? v (inc v)))
                            Long/MIN_VALUE)
                upper-val (if upper
                            (let [v (Long/parseLong (str upper))]
                              (if include-upper? v (dec v)))
                            Long/MAX_VALUE)]
            (LongPoint/newRangeQuery field lower-val upper-val))
    :double (let [lower-val (if lower
                              (let [v (Double/parseDouble (str lower))]
                                (if include-lower? v (Math/nextUp v)))
                              Double/NEGATIVE_INFINITY)
                  upper-val (if upper
                              (let [v (Double/parseDouble (str upper))]
                                (if include-upper? v (Math/nextDown v)))
                              Double/POSITIVE_INFINITY)]
              (DoublePoint/newRangeQuery field lower-val upper-val))
    ;; Default: string-based TermRangeQuery
    (let [lower-str (when lower (str lower))
          upper-str (when upper (str upper))]
      (TermRangeQuery. field lower-str upper-str (boolean include-lower?) (boolean include-upper?)))))

(defmethod ast->query :exists
  [_ {:keys [field]}]
  ;; Use TermRangeQuery with open bounds to match any value
  ;; This works for both string and text fields, unlike DocValuesFieldExistsQuery
  ;; which only works for fields with doc values (numeric fields)
  (TermRangeQuery. field nil nil true true))

(defmethod ast->query :missing
  [_ {:keys [field]}]
  ;; Match all documents that do NOT have any value in the field
  (let [builder (BooleanQuery$Builder.)]
    (.add builder (MatchAllDocsQuery.) BooleanClause$Occur/MUST)
    (.add builder (TermRangeQuery. field nil nil true true) BooleanClause$Occur/MUST_NOT)
    (.build builder)))

(defmethod ast->query :boolean
  [ast {:keys [must should must-not filter]}]
  (let [builder (BooleanQuery$Builder.)]
    (doseq [clause must]
      (when-let [q (ast->query ast clause)]
        (.add builder q BooleanClause$Occur/MUST)))
    (doseq [clause should]
      (when-let [q (ast->query ast clause)]
        (.add builder q BooleanClause$Occur/SHOULD)))
    (doseq [clause must-not]
      (when-let [q (ast->query ast clause)]
        (.add builder q BooleanClause$Occur/MUST_NOT)))
    (doseq [clause filter]
      (when-let [q (ast->query ast clause)]
        (.add builder q BooleanClause$Occur/FILTER)))
    (.build builder)))

(defmethod ast->query :default
  [_ _]
  (MatchAllDocsQuery.))

(defn- normalize-clauses [clauses]
  (cond
    (nil? clauses) []
    (sequential? clauses) (vec clauses)
    :else [clauses]))

(defn- create-lucene-query
  [{:keys [clauses] :as ast}]
  (let [clauses (normalize-clauses clauses)]
    (if (seq clauses)
      (ast->query ast {:type :boolean :must clauses})
      (ast->query ast {:type :match-all}))))

(defn- normalize-query-opts [query-map opts]
  {:limit (or (:limit opts) (:limit query-map) 100)
   :offset (or (:offset opts) (:offset query-map) 0)
   :sort (or (:sort opts) (:sort query-map))
   :after (or (:after opts) (:after query-map))})

(defn- execute-query
  [^IndexSearcher searcher ^Query query {:keys [limit offset sort after]}]
  (let [limit (max 1 (or limit 100))
        offset (max 0 (or offset 0))
        lucene-sort (when sort (build-sort sort))
        after-score-doc (when (and after (map? after))
                          (let [doc (:doc after)
                                score (:score after)]
                            (log/log-info (str "Preparing search-after cursor with doc=" doc " (" (class doc) ") score=" score " (" (class score) ")"))
                            (when (and (number? doc) (number? score))
                              (ScoreDoc. (int doc) (float score)))))
        format-results (fn [top-docs]
                         (let [score-docs (.-scoreDocs top-docs)
                               ids (mapv (fn [^ScoreDoc sd]
                                           (.get (.doc searcher (.-doc sd)) "id"))
                                         score-docs)
                               next-cursor (last score-docs)]
                           (log/log-info (str "Query executed: found " (.-totalHits top-docs)
                                              " total hits, returning " (count ids) " IDs: " (pr-str ids)))
                           {:ids ids
                            :total (.-totalHits top-docs)
                            :limit limit
                            :offset offset
                            :sort sort
                            :next-cursor next-cursor}))]
    (log/log-info (str "Executing query: " query ", limit=" limit ", offset=" offset ", sort=" lucene-sort))
    (try
      (if after-score-doc
        (let [top-docs (if lucene-sort
                         (.searchAfter searcher after-score-doc query limit lucene-sort)
                         (.searchAfter searcher after-score-doc query limit))]
          (format-results top-docs))
        (let [collector (if lucene-sort
                          (TopFieldCollector/create lucene-sort (+ limit offset) Integer/MAX_VALUE)
                          (TopScoreDocCollector/create (+ limit offset) Integer/MAX_VALUE))]
          (.search ^IndexSearcher searcher query collector)
          (let [top-docs (.topDocs collector offset limit)]
            (format-results top-docs))))
      (catch Exception e
        (let [sw (java.io.StringWriter.)
              pw (java.io.PrintWriter. sw)]
          (.printStackTrace e pw)
          (log/log-error (str "Error executing search-query: " (.getMessage e) "\n" (.toString sw))))
        {:ids [] :total 0 :limit limit :offset offset :sort sort :next-cursor nil}))))

;; This function is currently unused but might be needed later
#_(defn- doc->map
    "Converts a Lucene Document back to a Clojure map by taking the 'id' field and looking up the original in storage.
   NOTE: This function is now UNUSED because the search will return only IDs."
    [^Document doc]
    {:id (.get doc "id")})

(defn- refresh-reader
  "Attempts to get a new IndexReader if the index has been modified."
  [^DirectoryReader reader ^IndexWriter writer]
  (let [new-reader (DirectoryReader/openIfChanged reader writer)]
    (if new-reader
      (do
        (.close reader)
        new-reader)
      reader)))

(defonce ^:private maintenance-task (atom nil))

(defn stop-index-maintenance-task
  "Stops the background maintenance task if it is running."
  []
  (when-let [task @maintenance-task]
    (future-cancel task)
    (reset! maintenance-task nil)))

(defn- ensure-searcher-updated!
  "Ensures the IndexSearcher attached to the LuceneIndex reflects the latest commits."
  [index]
  (let [reader-atom (:reader-atom index)
        searcher-atom (:searcher-atom index)
        ^IndexWriter writer (:writer index)]
    (when (and reader-atom searcher-atom writer)
      (try
        (if-let [^DirectoryReader current @reader-atom]
          (let [^DirectoryReader refreshed (refresh-reader current writer)]
            (when (and refreshed (not (identical? refreshed current)))
              (reset! reader-atom refreshed)
              (reset! searcher-atom (IndexSearcher. refreshed))))
          (when-let [^DirectoryReader initial (DirectoryReader/open writer)]
            (reset! reader-atom initial)
            (reset! searcher-atom (IndexSearcher. initial))))
        (catch Exception e
          (log/log-warn (str "Failed to refresh Lucene IndexSearcher: " (.getMessage e))))))))

(defn start-index-maintenance-task
  "Starts a background task that periodically commits and refreshes the Lucene index.
  The task wakes up every `interval-minutes` to ensure readers observe the latest writes."
  [index interval-minutes]
  (stop-index-maintenance-task)
  (let [interval-ms (-> (or interval-minutes 60)
                        (max 1)
                        (long)
                        (* 60 1000))
        task (future
               (try
                 (loop []
                   (Thread/sleep interval-ms)
                   (try
                     (when-let [^IndexWriter writer (:writer index)]
                       (.commit writer)
                       (ensure-searcher-updated! index)
                       (log/log-info "Lucene index maintenance cycle completed."))
                     (catch InterruptedException ie
                       (throw ie))
                     (catch Exception e
                       (log/log-error (str "Lucene index maintenance cycle failed: " (.getMessage e)))))
                   (recur))
                 (catch InterruptedException _
                   (log/log-info "Lucene index maintenance task interrupted."))
                 (catch Exception e
                   (log/log-error (str "Lucene index maintenance task stopped due to error: " (.getMessage e))))))]
    (reset! maintenance-task task)
    task))

(def ^:private head-marker-key
  "Commit userData key holding the storage head the index was built from."
  "chrondb.head")

(defn index-head
  "The storage head the index in `directory` was last built from, or nil when
  the index is empty or carries no marker.

  Read from the Lucene commit rather than from memory, because the question is
  asked by a process that has just started and has no memory of anything."
  [^Directory directory]
  (try
    (when-let [infos (SegmentInfos/readLatestCommit directory)]
      (get (.getUserData infos) head-marker-key))
    (catch IndexNotFoundException _ nil)
    (catch Exception e
      (log/log-warn (str "Could not read the Lucene index marker: " (.getMessage e)))
      nil)))

(defn- rebuild-index!
  "Replaces the whole index with `docs` in one Lucene commit, stamped with
  `head`.

  One commit, not one per document. The previous shape committed inside the
  per-document path and reopened a DirectoryReader each time without closing
  the old one, which made the pass quadratic in document count and left one
  compound-file segment per document: a store of 211.150 documents produced
  2.133 segment files a minute and never finished.

  `deleteAll` instead of a delete per document also fixes a silent one: a
  document removed from storage used to stay in the index forever, because
  nothing ever looked for index entries that storage no longer had."
  [^IndexWriter writer docs head]
  (.deleteAll writer)
  (let [indexed (reduce
                 (fn [n doc]
                   (if-let [doc-id (:id doc)]
                     (try
                       (.addDocument writer (create-lucene-doc doc nil))
                       (inc n)
                       (catch Exception e
                         (log/log-error (str "Failed to index document '" doc-id "': " (.getMessage e)))
                         n))
                     n))
                 0
                 docs)]
    ;; The marker goes into the same commit as the documents it describes, so a
    ;; crash midway leaves both the old documents and the old marker.
    (when head
      (.setLiveCommitData writer (.entrySet (java.util.HashMap. {head-marker-key head}))))
    (.commit writer)
    indexed))

(defn ensure-index-populated
  "Indexes existing documents from storage into the Lucene index.

  `:head` is the storage head, from `chrondb.storage.git.core/head-commit-id`.
  When it matches the marker the index already carries, the store has not moved
  and the pass is skipped. A nil `:head` means the caller could not tell, and
  the index is rebuilt: skipping on an unknown head would risk serving a stale
  index forever.

  Returns `{:status :up-to-date}` or `{:status :populated :indexed n}`, or a
  future of one when run asynchronously."
  ([index storage branch]
   (ensure-index-populated index storage branch {:async? true}))
  ([index storage branch {:keys [async? head] :or {async? true}}]
   (let [branch-name (or branch "main")
         populate! (fn []
                     (try
                       (let [current (index-head (:directory index))]
                         (if (and head current (= head current))
                           (do
                             (log/log-info
                              (str "Lucene index for branch '" branch-name
                                   "' is already built from " head ", skipping population."))
                             {:status :up-to-date :head head})
                           (let [docs (->> (storage/get-documents-by-prefix storage "" branch-name)
                                           (remove nil?)
                                           (vec))]
                             (log/log-info (str "Found " (count docs) " document(s) to index for branch '" branch-name "'."))
                             (let [indexed (rebuild-index! (:writer index) docs head)]
                               (ensure-searcher-updated! index)
                               (log/log-info (str "Lucene index population completed for branch '" branch-name "': "
                                                  indexed " document(s) indexed."))
                               {:status :populated :indexed indexed :head head}))))
                       (catch Exception e
                         (log/log-error (str "Error populating Lucene index for branch '" branch-name "': " (.getMessage e)))
                         (throw e))))]
     (if async?
       (future (populate!))
       (populate!)))))

(defrecord LuceneIndex [^Directory directory
                        ^Analyzer fts-analyzer
                        ^Analyzer default-analyzer
                        ^IndexWriter writer
                        reader-atom
                        searcher-atom]
  protocol/Index
  (index-document [_ doc]
    (try
      #_(log/log-info "Indexing document" {:id (:id doc) :branch (:branch doc)})
      (let [lucene-doc (create-lucene-doc doc nil)]
        (.addDocument writer lucene-doc)
        (.commit writer)
        (reset! reader-atom (DirectoryReader/open writer))
        (reset! searcher-atom (IndexSearcher. @reader-atom)))
      (catch Throwable e
        (log/log-error (str "Error indexing document" {:id (:id doc) :error (.getMessage e)})))))

  (delete-document [_ id]
    (try
      (.deleteDocuments writer (into-array Term [(Term. "id" id)]))
      (.commit writer)
      (let [current-reader @reader-atom
            new-reader (refresh-reader current-reader writer)]
        (when-not (identical? new-reader current-reader)
          (reset! reader-atom new-reader)
          (reset! searcher-atom (IndexSearcher. new-reader))))
      true
      (catch Exception e
        (log/log-error (str "Error deleting document " id ": " (.getMessage e)))
        false)))

  (search [_ field query-string branch]
    (log/log-info (str "Starting Lucene search - Field: " field ", Query: '" query-string "' Branch: " branch))
    (try
      (if-let [_ @reader-atom]
        (let [^IndexSearcher searcher @searcher-atom
              analyzer (if (str/ends-with? field "_fts") fts-analyzer default-analyzer)
              parser (QueryParser. field analyzer)
              max-results 100]
          (try
            ;; Configure parser to allow wildcards at the beginning (like *term)
            (.setAllowLeadingWildcard parser true)

            ;; Adjust the maximum number of clauses for queries with many wildcards
            (when (or (str/includes? query-string "*") (str/includes? query-string "?"))
              (try
                (let [max-clause-class (Class/forName "org.apache.lucene.search.BooleanQuery")
                      max-clause-method (.getDeclaredMethod max-clause-class "setMaxClauseCount" (into-array Class [Integer/TYPE]))]
                  (.invoke max-clause-method nil (object-array [4096])))
                (catch Exception e
                  (log/log-warn (str "Could not adjust MaxClauseCount: " (.getMessage e))))))

            (let [;; Normalize the search term
                  normalized-query (-> query-string
                                       (java.text.Normalizer/normalize java.text.Normalizer$Form/NFD)
                                       (str/replace #"[\p{InCombiningDiacriticalMarks}]" "")
                                       (str/lower-case))
                  _ (log/log-info (str "Normalized term: '" normalized-query "'"))

                  ;; Add wildcards as needed
                  lucene-term (cond
                                ;; If already has wildcards, keep as is
                                (or (str/includes? normalized-query "*")
                                    (str/includes? normalized-query "?"))
                                normalized-query

                                ;; If it's a short term, consider it as part of a word
                                (< (count normalized-query) 4)
                                (str "*" normalized-query "*")

                                ;; Otherwise, add * at the end for prefix search
                                :else (str normalized-query "*"))
                  _ (log/log-info (str "Term adapted for Lucene: '" lucene-term "'"))

                  ^Query lucene-query (.parse parser lucene-term)
                  ^TopDocs top-docs (.search searcher lucene-query max-results)]
              (log/log-info (str "Lucene query: " lucene-query " found: " (.-totalHits top-docs) " hits."))
              (mapv #(.get (.doc searcher (.-doc ^ScoreDoc %)) "id") (.-scoreDocs top-docs)))
            (catch ParseException pe
              (log/log-error (str "Error parsing FTS query: '" query-string "' on field '" field "' - " (.getMessage pe)))
              [])
            (catch Exception e
              (log/log-error (str "Error in Lucene search for query '" query-string "' on field '" field "': " (.getMessage e)))
              [])))
        (do (log/log-warn "IndexReader not available for search.")
            []))
      (catch IndexNotFoundException _
        (log/log-info "Lucene index not found, returning empty search.")
        [])
      (catch Exception e
        (log/log-error (str "Unexpected error trying to search the index: " (.getMessage e)))
        [])))

  (search-query [_ query-map _branch opts]
    (let [query-opts (normalize-query-opts query-map opts)
          context {:fts-analyzer fts-analyzer
                   :default-analyzer default-analyzer}]
      (try
        (if-let [_ @reader-atom]
          (let [^IndexSearcher searcher @searcher-atom
                lucene-query (binding [*lucene-context* context]
                               (create-lucene-query query-map))
                _ (log/log-info (str "Executing search-query with clauses " (:clauses query-map) " and opts " query-opts))
                result (execute-query searcher lucene-query query-opts)]
            (log/log-info (str "Lucene search produced IDs: " (:ids result) ", total=" (:total result)))
            {:ids (:ids result)
             :total (:total result)
             :limit (:limit result)
             :offset (:offset result)
             :sort (:sort result)
             :next-cursor (:next-cursor result)})
          {:ids [] :total 0 :limit 0 :offset 0})
        (catch Exception e
          (let [sw (java.io.StringWriter.)
                pw (java.io.PrintWriter. sw)]
            (.printStackTrace e pw)
            (log/log-error (str "Error executing search-query: " (.getMessage e) "\n" (.toString sw))))
          {:ids [] :total 0 :limit 0 :offset 0 :sort (:sort query-opts) :next-cursor nil}))))

  (close [_]
    (log/log-info "Closing Lucene index...")
    (try (.close writer) (catch Exception e (log/log-error (str "Error closing IndexWriter: " (.getMessage e)))))
    (try (.close ^DirectoryReader @reader-atom) (catch Exception e (log/log-error (str "Error closing DirectoryReader: " (.getMessage e)))))
    (try (.close directory) (catch Exception e (log/log-error (str "Error closing Directory: " (.getMessage e)))))
    (log/log-info "Lucene index closed.")))

(defn create-lucene-index
  "Creates a new instance of the LuceneIndex component, or nil on failure.

  The `Directory` is opened before the writer and closed again when anything
  after it fails. Returning nil while holding an open `Directory` leaked a
  file handle on every failed open, and a caller that retries leaks one more
  each time."
  [index-dir]
  (let [path (Paths/get index-dir (into-array String []))
        _ (log/log-info (str "Opening/creating Lucene index directory at: " path))
        directory (try
                    (FSDirectory/open path)
                    (catch Throwable e
                      (log/log-error (str "Failed to open the Lucene index directory '" index-dir
                                          "': " (.getMessage e)))
                      nil))]
    (when directory
      (try
        (let [;; Use StandardAnalyzer for both normal and FTS
              ;; We normalize terms manually during indexing and search
              standard-analyzer (StandardAnalyzer.)
              config (doto (IndexWriterConfig. standard-analyzer)
                       (.setOpenMode IndexWriterConfig$OpenMode/CREATE_OR_APPEND))
              writer (IndexWriter. directory config)
              reader (try (DirectoryReader/open writer)
                          (catch IndexNotFoundException _
                            (log/log-warn "Creating new Lucene index, as none was found.")
                            nil)
                          (catch Exception e
                            (log/log-error (str "Error opening initial DirectoryReader: " (.getMessage e)))
                            nil))
              searcher (when reader (IndexSearcher. reader))]
          (log/log-info "LuceneIndex instance created with StandardAnalyzer and manual accent normalization.")
          (->LuceneIndex directory standard-analyzer standard-analyzer writer (atom reader) (atom searcher)))
        ;; Named on its own because every other failure here is a broken index
        ;; and this one is a second process. Reporting it as "check that the
        ;; path is writable" sent an operator looking at permissions for an
        ;; hour while another ChronDB held the writer.
        (catch LockObtainFailedException e
          (log/log-error
           (str "Another process holds the Lucene index writer at '" index-dir
                "'. Lucene allows one writer per index, so a second ChronDB on "
                "the same index path cannot open it. Find the holder with "
                "`lsof +D " index-dir "`, or give each process its own index "
                "path. Lucene reported: " (.getMessage e)))
          (try (.close directory) (catch Exception _ nil))
          nil)
        (catch Throwable e
          (log/log-error (str "Failed to create LuceneIndex component in '" index-dir "': " (.getMessage e)))
          (try (.close directory) (catch Exception _ nil))
          nil)))))