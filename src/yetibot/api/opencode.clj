(ns yetibot.api.opencode
  "OpenCode Zen's catalog lives outside the OpenAI chat API base path."
  (:require [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.string :as string]
            [yetibot.util.ai-capacity :as capacity])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.net URI]))

(def api-key-placeholder "REPLACE_WITH_OPENCODE_ZEN_API_KEY")

(defn configured-key? [key]
  (and (string? key) (not (string/blank? key))
       (not= api-key-placeholder key)))

(defn provider? [{:keys [url]}]
  (try
    (let [uri (URI. url)]
      (and (= "https" (.getScheme uri))
           (= "opencode.ai" (.getHost uri))
           (#{-1 443} (.getPort uri))
           (not (.getUserInfo uri))
           (not (.getQuery uri))
           (not (.getFragment uri))
           (boolean
             (re-matches #"/(?:inference/openai|zen)/v1/?"
                         (.getPath uri)))))
    (catch Exception _ false)))

(defn rejection
  "Closed public classification, never vendor prose, credentials or headers."
  [status body headers]
  (when (#{403 429} status)
    (let [text (cond
                 (string? body) body
                 (map? body) (or (get-in body [:error :message])
                                (:message body) (:error body)))
          free-limit? (and (= 429 status) (string? text)
                           (<= (count text) 16384)
                           (re-find #"(?i)\bfree usage\b.{0,80}\blimit\b" text))
          retry (get headers "retry-after")
          seconds (when (and (string? retry)
                             (re-matches #"[0-9]{1,6}" retry))
                    (Long/parseLong retry))]
      (cond-> {:code (cond
                      free-limit? :zen-free-usage-limit
                      (= 403 status) :zen-access-denied
                      :else :zen-rate-limit)}
        (and seconds (<= 1 seconds 604800))
        (assoc :retry-after-seconds seconds)))))

(defn rejection-message [code retry-seconds]
  (when-let [message
             (case code
               :zen-free-usage-limit
               "OpenCode Zen rejected the request: free-usage limit (HTTP 429)."
               :zen-rate-limit "OpenCode Zen is rate-limited (HTTP 429)."
               :zen-access-denied
               (str "OpenCode Zen denied access (HTTP 403). "
                    "Free-tier access may require the OpenCode client.")
               nil)]
    (str message
         (when (and (integer? retry-seconds) (<= 1 retry-seconds 604800))
           (str " Upstream says retry after " retry-seconds " seconds."))
         " No paid fallback was used.")))

(defn catalog-provider [provider]
  ;; Never follow catalog-advertised URLs or redirect credentials to a new
  ;; origin. Legacy Zen URLs keep their existing /models endpoint.
  (if (provider? provider)
    (cond-> provider
      (not (configured-key? (:key provider))) (dissoc :key)
      (.startsWith (.getPath (URI. (:url provider))) "/inference/")
      (assoc :url "https://opencode.ai/inference/v1"))
    provider))

(defn- unavailable! []
  (throw (ex-info (str "Verified-free Zen models are unavailable. "
                       "No paid fallback was used.") {:ai/error true})))

(defn- zero-price? [value]
  (and (map? value) (= #{:price} (set (keys value)))
       (number? (:price value)) (zero? (:price value))))

(defn- free-side? [value]
  (and (map? value) (every? #{:price :cache} (keys value))
       (zero-price? (select-keys value [:price]))
       (or (not (contains? value :cache))
           (let [cache (:cache value)]
             (and (map? cache) (seq cache)
                  (every? #{:read :write} (keys cache))
                  (every? #(or (and (number? %) (zero? %))
                               (zero-price? %)) (vals cache)))))))

(defn free-model? [{:keys [id cost]}]
  (boolean
    (and (string? id) (re-matches #"[A-Za-z0-9@._:/-]{1,200}" id)
         (map? cost) (= #{:text} (set (keys cost)))
         (map? (:text cost))
         (= #{:input :output} (set (keys (:text cost))))
         (every? free-side? (vals (:text cost))))))

(defn- catalog-body [^InputStream stream started]
  (let [out (ByteArrayOutputStream.) buffer (byte-array 4096)]
    (loop [total 0]
      (when (or (.isInterrupted (Thread/currentThread))
                (> (- (System/nanoTime) started) 5000000000))
        (unavailable!))
      (let [n (.read stream buffer)]
        (if (neg? n)
          (.toString out "UTF-8")
          (do (when (> (+ total n) 524288) (unavailable!))
              (.write out buffer 0 n)
              (recur (+ total n))))))))

(defn- catalog-models
  "Bounded known-origin metadata, never an inference request or retry."
  [provider]
  (when-not (and (= "zen" (:name provider)) (provider? provider))
    (unavailable!))
  (try
    (let [provider (catalog-provider provider)
          started (System/nanoTime)
          response (http/get (str (string/replace (:url provider) #"/+$" "")
                                  "/models")
                     {:as :stream :throw-exceptions false
                      :conn-timeout 1500 :socket-timeout 1500
                      :connection-request-timeout 1000
                      :redirect-strategy :none :follow-redirects false
                      :retry-handler (fn [& _] false)
                      :headers (cond-> {"Accept" "application/json"}
                                 (:key provider)
                                 (assoc "Authorization"
                                        (str "Bearer " (:key provider))))})]
      (with-open [stream (:body response)]
        (when-not (and (= 200 (:status response))
                       (instance? InputStream stream)) (unavailable!))
        (let [models (:data (json/parse-string
                              (catalog-body stream started) true))]
          (when-not (and (vector? models) (<= (count models) 8192)
                         (every? #(and (map? %) (string? (:id %))) models)
                         (= (count models) (count (distinct (map :id models)))))
            (unavailable!))
          models)))
    (catch Exception _ (unavailable!))))

(defn free-models
  "Fresh catalog verification, not proof of inference entitlement. No retries."
  [provider]
  (->> (catalog-models provider) (filter free-model?) (map :id)
       (remove #(and (configured-key? (:key provider))
                     (string/includes? % (:key provider))))
       sort vec))

(defn generate-content? [provider]
  (= "generate-content" (:api provider)))

(defn google-model-id?
  "Path-safe model IDs only: no separators, dot segments, queries or controls."
  [model]
  (boolean (and (string? model)
                (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,199}" model)
                (not (string/includes? model "..")))))

(defn google-endpoint
  "Fixed known-origin GenerateContent URL, never a catalog base_url; nil when
   the provider or model ID cannot be routed safely. Like catalog-provider,
   only /inference/ configurations derive the /inference/ route: a legacy
   /zen/v1 configuration is never silently redirected."
  [provider model]
  (when (and (provider? provider)
             (.startsWith (.getPath (URI. ^String (:url provider))) "/inference/")
             (google-model-id? model))
    (str "https://opencode.ai/inference/google/v1beta/models/" model
         ":generateContent")))

(defn- unsupported-message! []
  (throw (ex-info (str "Zen GenerateContent accepts text conversation messages "
                       "only. No inference was sent.")
                  {:ai/error true :ai/request-not-sent true})))

(defn- message-text [{:keys [content]}]
  (cond
    (nil? content) ""
    (string? content) content
    (and (sequential? content)
         (every? #(and (map? %) (= "text" (:type %)) (string? (:text %)))
                 content))
    (string/join "\n" (map :text content))
    :else (unsupported-message!)))

(def leading-context-text
  "GenerateContent rejects contents that start with a model turn."
  "(earlier conversation context)")

(defn- coalesce
  "Adjacent same-role turns (piped input, chat threads) become one entry."
  [turns]
  (reduce (fn [contents [role text]]
            (let [part {:text text} previous (peek contents)]
              (if (= role (:role previous))
                (conj (pop contents) (update previous :parts conj part))
                (conj contents {:role role :parts [part]}))))
          [] turns))

(defn google-request
  "GenerateContent body for text turns. Never sends sampling parameters."
  [messages max-output-tokens]
  (let [turns (keep (fn [message]
                      (when-not (and (map? message) (nil? (:type message)))
                        (unsupported-message!))
                      ;; Text-only adapter: never silently drop prior calls.
                      ;; Only an absent or empty sequential tool_calls is text.
                      (when (or (let [calls (:tool_calls message)]
                                  (not (or (nil? calls)
                                           (and (sequential? calls)
                                                (empty? calls)))))
                                (some? (:function_call message)))
                        (unsupported-message!))
                      (let [role (get {"system" :system "developer" :system
                                       "user" "user" "assistant" "model"}
                                      (:role message))
                            text (message-text message)]
                        (when-not role (unsupported-message!))
                        (when-not (string/blank? text) [role text])))
                    messages)
        system (keep #(when (= :system (first %)) (second %)) turns)
        contents (coalesce (filter #(string? (first %)) turns))
        contents (if (= "model" (:role (first contents)))
                   (into [{:role "user" :parts [{:text leading-context-text}]}]
                         contents)
                   contents)]
    (when (empty? contents) (unsupported-message!))
    (cond-> {:contents contents}
      (seq system) (assoc :systemInstruction
                          {:parts (mapv #(hash-map :text %) system)})
      max-output-tokens (assoc :generationConfig
                               {:maxOutputTokens max-output-tokens}))))

(defn google-text
  "Visible answer text only; thought parts never leak into the answer."
  [body]
  (let [parts (get-in body [:candidates 0 :content :parts])]
    (when (sequential? parts)
      (->> parts
           (filter #(and (map? %) (not (:thought %)) (string? (:text %))))
           (map :text) (string/join "")))))

(defn without-thoughts
  "Retained response data without thought text."
  [body]
  (cond-> body
    (sequential? (:candidates body))
    (update :candidates
            (fn [candidates]
              (mapv (fn [candidate]
                      (if (sequential? (get-in candidate [:content :parts]))
                        (update-in candidate [:content :parts]
                                   #(filterv (fn [part] (not (and (map? part)
                                                                  (:thought part))))
                                             %))
                        candidate)) candidates)))))

(defn model-metadata
  "Closed text-adapter capabilities and USD/1M rates; never catalog URLs."
  [{:keys [id type modalities api cost] :as model}]
  (let [protocol (some #(when (map? (get api %)) (name %))
                       [:responses :chat-completions :generate-content])
        protocol (when (or (not= "generate-content" protocol)
                           (google-model-id? id)) protocol)
        text? (and (= "chat" type)
                   (some #{"text"} (:input modalities))
                   (some #{"text"} (:output modalities)))
        input (get-in cost [:text :input :price])
        output (get-in cost [:text :output :price])
        rate? #(and (number? %) (Double/isFinite (double %))
                    (<= 0 % 1000000))
        priced? (and (rate? input) (rate? output))]
    {:id id :interface (if (and text? protocol) :chat :model-specific)
     :task {:name (if text? "Text Generation" (or type "Unknown"))}
     :limits (into {}
               (keep (fn [[field remote]]
                       (when-let [n (capacity/token-count
                                      (get-in model [:limit remote]))]
                         [field {:value n :unit "tokens"
                                 :source (str "limit." (name remote))}])))
               [[:context_window :context] [:max_input_tokens :input]
                [:max_output_tokens :output]])
     :schema-summary
     {:api protocol
      :thinking_support
      (let [flag (get-in model [:capabilities :reasoning] (:reasoning model))]
        (cond (true? flag) "advertised"
              (false? flag) "not-advertised" :else "unknown"))
      :generation_budget "May include thinking, not just visible answer text."}
     :pricing (cond-> {:kind (cond (free-model? model) "free"
                                   (and priced? (pos? (+ input output))) "paid"
                                   :else "unknown")
                      :currency "USD" :unit "1M text tokens"
                      :base_rates true}
                priced? (assoc :input (bigdec input) :output (bigdec output)))}))

(defn model-provider [provider record]
  (when-not (and (= :chat (:interface record))
                 (or (not= "generate-content"
                           (get-in record [:schema-summary :api]))
                     (google-endpoint provider (:id record))))
    (throw (ex-info
             (str "Zen model needs a catalogued text Chat Completions, Responses, "
                  "or Google GenerateContent API. No inference was sent.")
             {:ai/error true :ai/request-not-sent true
              :ai/error-code :model-ineligible})))
  (when (and (:ai/verified-free provider)
             (not= "free" (get-in record [:pricing :kind])))
    (throw (ex-info
             "This conversation's model is no longer verified free. No inference was sent."
             {:ai/error true :ai/request-not-sent true})))
  ;; Retain closed model metadata; never follow a remote host/base_url.
  ;; The GenerateContent adapter is text-only: it never sends function tools.
  (cond-> (assoc provider :api (get-in record [:schema-summary :api])
                          ::selected-model (:id record) ::pricing (:pricing record)
                          ::capacity/model record)
    (= "generate-content" (get-in record [:schema-summary :api]))
    (assoc :tool-calling false)))

(defn model-prices
  "Public USD/1M text-token list rates. No credentials or advertised URLs.
   https://opencode.ai/console/models documents the catalog's pricing unit."
  []
  (let [rate? #(and (number? %) (Double/isFinite (double %))
                    (<= 0 % 1000000))]
    (into {}
      (keep
        (fn [{:keys [id cost]}]
          (let [input (get-in cost [:text :input :price])
                output (get-in cost [:text :output :price])]
            (when (and (string? id)
                       (re-matches #"[A-Za-z0-9@._:/-]{1,200}" id)
                       (rate? input) (rate? output))
              [id {:status "available" :currency "USD"
                   :unit "1M text tokens" :input input :output output
                   :base_rates true
                   :tiered
                   (boolean (some seq
                              (map #(get-in cost [:text % :overrides])
                                   [:input :output])))}]))))
      (catalog-models {:name "zen"
                       :url "https://opencode.ai/inference/openai/v1"}))))

;; Preference only; never credentials or file configuration. Every use is
;; revalidated against current prices, so expired offers cannot stick.
(defonce preferences (atom {}))

(defn default-model [provider allowed?]
  (when-not (provider? provider) (unavailable!))
  (if (and (:model provider) (not (:ai/free-default provider)))
    (if (allowed? (:model provider)) (:model provider)
      (throw (ex-info "Configured Zen model is not allowed." {:ai/error true})))
    (let [eligible (filterv allowed? (free-models provider))
          preferred (or (:model provider) (get @preferences "zen"))]
      (or (some #{preferred} eligible) (first eligible) (unavailable!)))))

(defn set-default! [provider model allowed?]
  (when-not (and (some #{model} (free-models provider)) (allowed? model))
    (unavailable!))
  (swap! preferences assoc "zen" model)
  {:provider "zen" :model model :runtime_only true :verified_free true})
