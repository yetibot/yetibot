(ns yetibot.api.ai-diagnostics
  "Closed, host-owned failure diagnostics. Never emit provider text."
  (:require [cheshire.core :as json]
            [taoensso.timbre :as log]
            [yetibot.api.cloudflare :as cloudflare]
            [yetibot.core.util.ai-usage :as usage])
  (:import [com.fasterxml.jackson.core JsonFactory JsonToken]
           [java.io ByteArrayInputStream InputStream]
           [java.util Locale]
           [java.util.concurrent ScheduledThreadPoolExecutor ThreadFactory
            TimeUnit]
           [org.apache.http.client.methods HttpUriRequest]))

(def ^:dynamic *call* nil)

(defn correlation []
  (cond-> {}
    (and (string? usage/*context-id*)
         (re-matches #"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
                     usage/*context-id*))
    (assoc :run-id usage/*context-id*)
    (and (integer? *call*) (<= 1 *call* 128)) (assoc :call *call*)))

(defn- tag [allowed value fallback]
  (if (or (keyword? value)
          (and (string? value) (<= (count value) 128)))
    (get allowed value fallback)
    fallback))

(defn- saturated-count [limit values]
  (if (sequential? values) (count (take limit values)) 0))

(defn context [provider path form stage]
  (let [input (or (:input form) (:messages form) (:contents form))
        items (cond
                (string? input) [{:type "message"}]
                (sequential? input) (take 256 input)
                :else [])
        kinds {"message" :message "reasoning" :reasoning
               "function_call" :function-call
               "function_call_output" :function-call-output
               "web_search_call" :web-search "x_search_call" :x-search}
        item-kind #(if (and (map? %) (nil? (:type %))
                           (contains? #{"system" "user" "assistant" "tool"
                                        "model"}
                                      (:role %)))
                     :message (tag kinds (:type %) :unrecognized))]
    {:stage (tag {:initial :initial :follow-up :follow-up
                  :delegation :delegation} stage :unrecognized)
     :endpoint (if (and (string? path) (<= (count path) 512)
                        (.endsWith ^String path ":generateContent"))
                 :generate-content
                 (tag {"/responses" :responses
                       "/chat/completions" :chat-completions
                       "/models" :models} path :unrecognized))
     :stream? (true? (:stream form))
     :provider (tag {"grok" :grok "xai" :grok "openai" :openai
                     "cloudflare" :cloudflare "zen" :zen}
                    (:name provider) :other)
     :model (tag {"grok-4.7" :grok "grok-4-1-fast-reasoning" :grok
                  "grok-4-1-fast-non-reasoning" :grok
                  "@cf/openai/gpt-oss-120b" :gpt-oss
                  "gpt-oss-120b" :gpt-oss}
                 (:model form) :other)
     :tool-count (saturated-count 64 (:tools form))
     :item-count (saturated-count 256 items)
     :tool-choice (if-not (contains? form :tool_choice) :omitted
                    (tag {"auto" :auto "none" :none "required" :required}
                         (:tool_choice form) :unrecognized))
     :item-types (vec (distinct (map item-kind items)))
     :opaque-state? (boolean
                      (some #(when (map? %)
                               (let [value (:encrypted_content %)]
                                 (and (string? value) (pos? (count value)))))
                            items))}))

(defn- field [value key]
  (when (map? value) (get value key (get value (name key)))))

(defn- scalar [value]
  (when (and (string? value) (<= (count value) 128)) value))

(defn- parameter [value]
  (let [value (scalar value)
        root (when value (first (.split ^String value "[.\\[]" 2)))]
    (tag {"tools" :tools "input" :input "messages" :messages
          "model" :model "max_tokens" :token-limit
          "max_completion_tokens" :token-limit
          "max_output_tokens" :token-limit "tool_choice" :tool-choice
          "temperature" :other "top_p" :other "stream" :other
          "store" :other "include" :other "max_turns" :other}
         root :unrecognized)))

(defn- message-category [value]
  ;; Skip oversized text entirely, not even a prefix. Only a host-owned keyword
  ;; escapes this function; never retain the text, captures, tool names or
  ;; codes.
  (when (and (string? value) (<= (count value) 1024))
    (let [text (.toLowerCase ^String value Locale/ROOT)]
      (cond
        (and (re-find #"type mismatch of [\x27\x22]/messages/[0-9]+/content"
                      text)
             (re-find (re-pattern
                        (str "'(?:array|null)' not in 'string'|"
                             "'string' not in 'null'")) text))
        :invalid-message-content
        (re-find
          (re-pattern
            (str "\\[invalid_client_tool_schema\\]|"
                 "\\btool parameter root must be an object type\\b"))
          text) :invalid-tool-schema
        (re-find
          (re-pattern
            (str "\\bmissing tool output\\b|"
                 "\\bno tool output found for (?:function|tool) call\\b"))
          text) :missing-tool-output
        (re-find #"\b(?:unsupported|unrecognized|unknown) parameter\b" text)
        :unsupported-parameter
        (re-find
          (re-pattern
            (str "\\b(?:context length exceeded|maximum context length|"
                 "context window exceeded|context limit exceeded)\\b"))
          text) :context-limit
        (re-find
          (re-pattern
            (str "\\b(?:model not found|model does not exist|"
                 "does not exist or you do not have access|"
                 "you do not have access to (?:this|the) model|"
                 "access to (?:this|the) model (?:is )?denied)\\b"))
          text) :model-access))))

(defn- candidate-fields [error]
  (let [message (field error :message)]
    {:error-class
     (tag {"invalid_request_error" :invalid-request
           "authentication_error" :authentication
           "permission_error" :model-access
           "rate_limit_error" :rate-limit "server_error" :server}
          (scalar (field error :type))
          (tag {"invalid-argument" :invalid-request}
               (scalar (field error :code)) :unrecognized))
     :error-code
     (tag {"invalid_function_parameters" :invalid-tool-schema
           "invalid_client_tool_schema" :invalid-tool-schema
           "invalid_tool_schema" :invalid-tool-schema
           "unsupported_parameter" :unsupported-parameter
           "unsupported_value" :unsupported-parameter
           "missing_tool_output" :missing-tool-output
           "context_length_exceeded" :context-limit
           "model_not_found" :model-access
           "permission_denied" :model-access
           "insufficient_quota" :model-access
           "rate_limit_exceeded" :rate-limit}
          (scalar (field error :code))
          (or (message-category (if (string? message) message
                                 (field error :error)))
              :unrecognized))
     :parameter (parameter (field error :param))}))

(declare shallow-json?)

(defn- decoded-error-body [body]
  ;; clj-http may leave non-2xx JSON undecoded despite :as :json. Do not alter
  ;; transport decoding: inspect only small, shallow error strings here.
  (if-not (string? body) body
    (try
      (when (<= (count body) 16384)
        (let [bytes (.getBytes ^String body "UTF-8")]
          (when (and (<= (alength bytes) 16384) (shallow-json? bytes))
            (json/parse-string body))))
      (catch Exception _ nil))))

(defn error-fields
  "Inspect one root/error map and the first three vector :errors entries only.
   Per candidate: type/code/param strings <=128 chars and one message (or error)
   string <=1024 UTF-16 units. No recursion, sequence realization or text
   output. Undecoded non-2xx JSON strings are limited to16KiB/depth8;
   successful response decoding remains unchanged."
  [body]
  (let [body (decoded-error-body body)
        error (field body :error)
        errors (field body :errors)
        candidates (cons (if (map? error) error body)
                         (when (vector? errors)
                           (subvec errors 0 (min 3 (count errors)))))
        fields (mapv candidate-fields candidates)]
    (into {}
          (for [key [:error-class :error-code :parameter]]
            [key (or (some #(let [value (get % key)]
                              (when (not= :unrecognized value) value)) fields)
                     :unrecognized)]))))

(defn safe-error-fields
  "Revalidate exception metadata; never merge arbitrary exception data."
  [fields]
  (into {}
        (for [[key allowed]
              {:error-class #{:invalid-request :authentication :model-access
                              :rate-limit :server}
               :error-code #{:invalid-tool-schema :unsupported-parameter
                             :invalid-message-content :missing-tool-output :context-limit :model-access
                             :rate-limit}
               :parameter #{:tools :input :messages :model :token-limit
                            :tool-choice :other}}]
          (let [value (when (map? fields) (get fields key))]
            [key (if (and (keyword? value) (contains? allowed value))
                   value :unrecognized)]))))

(defn- shallow-json? [bytes]
  ;; Check depth before materializing even a byte-bounded JSON document.
  (with-open [parser (.createParser (JsonFactory.) ^bytes bytes)]
    (loop [depth 0]
      (if-let [token (.nextToken parser)]
        (let [depth (cond
                      (contains? #{JsonToken/START_OBJECT
                                   JsonToken/START_ARRAY} token) (inc depth)
                      (contains? #{JsonToken/END_OBJECT
                                   JsonToken/END_ARRAY} token) (dec depth)
                      :else depth)]
          (if (> depth 8) false (recur depth)))
        true))))

(defonce ^:private abort-executor
  (doto
    (ScheduledThreadPoolExecutor.
      1
      (reify ThreadFactory
        (newThread [_ runnable]
          ;; No inherited thread locals or Clojure dynamic binding conveyance.
          (doto (Thread. nil runnable "ai-diagnostic-abort" 0 false)
            (.setDaemon true)))))
    (.setRemoveOnCancelPolicy true)))

(defn- schedule-abort [^HttpUriRequest owner]
  ;; Start before enqueueing an owner: schedule can otherwise retain its task
  ;; when ThreadFactory startup throws or returns nil.
  (.prestartCoreThread ^ScheduledThreadPoolExecutor abort-executor)
  (when (zero? (.getPoolSize ^ScheduledThreadPoolExecutor abort-executor))
    (throw (IllegalStateException. "Diagnostic abort worker unavailable.")))
  ;; Capture only this failed request's owner, never ambient request context.
  (.schedule ^ScheduledThreadPoolExecutor abort-executor
             ^Runnable (reify Runnable
                         (run [_] (.abort owner)))
             1000 TimeUnit/MILLISECONDS))

(defn stream-error-fields
  "Best-effort error inspection: 16 KiB, depth 8, abort after one second.
   Without an abortable owner, read only an exact in-memory byte stream.
   Caller owns abort-before-close cleanup. Never use for success bodies."
  ([body] (stream-error-fields body nil))
  ([body owner]
   (try
     (let [owner (when (instance? HttpUriRequest owner) owner)]
       (if (and (instance? InputStream body)
                (or owner (= ByteArrayInputStream (class body)))
                (not (.isInterrupted (Thread/currentThread))))
         (let [guard (when owner (schedule-abort owner))]
           (try
             (let [bytes (cloudflare/read-bytes body 16384 1000)]
               (if (shallow-json? bytes)
                 (error-fields
                   (json/parse-string (String. ^bytes bytes "UTF-8")))
                 (error-fields nil)))
             (finally
               (when guard (.cancel guard false)))))
         (error-fields nil)))
     (catch Exception _ (error-fields nil)))))

(defn status [value]
  (if (and (integer? value) (<= 100 value 599)) value :unrecognized))

(defn emit! [record]
  ;; No Throwable, exception text, provider objects or ambient request data.
  ;; A broken logging appender must not interfere with transport cleanup.
  (try (log/warn "ai-provider-diagnostic" (merge record (correlation)))
       (catch Exception _ nil)))

(defn emit-tool! [record]
  (try (log/warn "ai-tool-diagnostic" (merge record (correlation)))
       (catch Exception _ nil)))

(defn emit-response! [record]
  (try (log/info "ai-response-diagnostic" (merge record (correlation)))
       (catch Exception _ nil)))
