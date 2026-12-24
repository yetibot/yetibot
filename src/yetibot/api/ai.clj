(ns yetibot.api.ai
  (:require [cheshire.core :as json]
            [clj-http.client :as client]
            [clojure.spec.alpha :as s]
            [clojure.string :as string]
            [yetibot.api.cloudflare :as cloudflare]
            [yetibot.api.opencode :as opencode]
            [yetibot.api.ai-stream :as stream]
            [yetibot.api.ai-diagnostics :as diagnostics]
            [yetibot.api.ai-outcome :as outcome]
            [yetibot.api.mcp :as mcp]
            [yetibot.api.gemma-tools :as gemma]
            [yetibot.core.config :refer [get-config]]
            [yetibot.core.util.xai :as xai]
            [yetibot.core.util.ai-usage :as usage]
            [yetibot.util.ai-config :as settings]
            [yetibot.util.ai-limits :as limits]
            [yetibot.util.ai-capacity :as capacity]
            [yetibot.util.ai-cost :as cost]
            [yetibot.util.ai-execution :as execution])
  (:import [java.io File FileInputStream]
           [java.net URI]
           [java.util UUID]))

(defn nonblank-string? [value]
  (and (string? value) (not (string/blank? value))))

(defn base-url? [value]
  (and (nonblank-string? value)
       (try
         (let [uri (URI. value)]
           (and (#{"http" "https"} (.getScheme uri))
                (some? (.getHost uri))
                (not (.getUserInfo uri))
                (not (.getQuery uri))
                (not (.getFragment uri))))
         (catch Exception _ false))))

(s/def ::name (s/and nonblank-string? #(not (re-find #"\s" %))))
(s/def ::url base-url?)
(s/def ::key nonblank-string?)
(s/def ::key-file
  #(and (nonblank-string? %) (.isAbsolute (File. ^String %))))
(s/def ::model nonblank-string?)
(s/def ::gateway-id #(and (string? %)
                          (re-matches #"[a-zA-Z0-9_-]{1,64}" %)))
(s/def ::tool-calling #(or (boolean? %) (contains? #{"true" "false"} %)))
(s/def ::tool-choice #{"standard" "omit"})
(s/def ::automatic-discovery boolean?)
(s/def ::api #{"chat-completions" "responses"})
(s/def ::native-tools
  (s/and (s/coll-of #{"web_search" "x_search"} :kind vector?)
         #(or (empty? %) (apply distinct? %))))
(s/def ::max-turns
  #(try
     (and (or (integer? %) (string? %))
          (<= 1 (Long/parseLong (str %)) 20))
     (catch Exception _ false)))
(s/def ::provider
  (s/and
    (s/keys :req-un [::name ::url]
            :opt-un [::key ::key-file ::model ::tool-calling ::tool-choice ::api
                     ::native-tools ::max-turns ::gateway-id
                     ::automatic-discovery])
    #(not (and (contains? % :key) (contains? % :key-file)))
    #(or (= "responses" (:api %))
         (not (or (seq (:native-tools %)) (contains? % :max-turns))))))

(defn responses? [provider]
  (= "responses" (:api provider)))

(def generate-content? opencode/generate-content?)

(defn endpoint
  "Actual inference URL. Zen GenerateContent uses a fixed known origin, or nil
   for an unsafe model ID."
  [provider model]
  (if (generate-content? provider)
    (opencode/google-endpoint provider model)
    (str (string/replace (:url provider) #"/+$" "")
         (if (responses? provider) "/responses" "/chat/completions"))))

(defn tool-calling? [provider]
  (not (contains? #{false "false"} (:tool-calling provider))))
(s/def ::providers
  (s/and (s/coll-of ::provider :kind vector? :min-count 1)
         #(apply distinct? (map :name %))))
(s/def ::default-provider ::name)
(s/def ::max-output-tokens
  #(try (boolean (limits/request! :max-output-tokens %))
        (catch Exception _ false)))
(s/def ::max-tool-calls
  #(try (boolean (limits/request! :max-tool-calls %))
        (catch Exception _ false)))
(s/def ::settings
  (s/and (s/keys :req-un [::providers]
                     :opt-un [::default-provider ::max-output-tokens
                              ::max-tool-calls])
         #(or (nil? (:default-provider %))
              (some (fn [provider] (= (:default-provider %) (:name provider)))
                    (:providers %)))))

(s/def ::config #(s/valid? ::settings (settings/ai %)))

(defn fail
  ([message] (fail message nil))
  ([message code]
   (throw (ex-info message (cond-> {:ai/error true}
                            code (assoc :ai/error-code code))))))

;; Store only the atomic choice, never provider records or credentials.
(defonce runtime-default (atom nil))

(defn config []
  (let [{:keys [value error]} (get-config ::config [:ai])]
    (when error
      ;; Spec error details can contain API keys. Never return or log them.
      (fail (if (= :not-found error)
              "AI is not configured. Configure ai.providers first."
              (str "AI configuration is invalid. Check provider names, "
                   "URLs and defaults.")) :configuration-unavailable))
    (let [config (settings/ai value)
          {:keys [provider model]} @runtime-default]
      (if-not provider config
        (do
          (when-not (some #(= provider (:name %)) (:providers config))
            (fail "Runtime AI provider is no longer configured. Reset ai default."))
          (-> config
              (assoc :default-provider provider)
              (update :providers
                      #(mapv (fn [p] (if (= provider (:name p))
                                       (dissoc (assoc p :model model)
                                               :ai/free-default) p)) %))))))))

(defn provider [config provider-name]
  (let [provider-name (or provider-name (:default-provider config)
                          (:name (first (:providers config))))]
    (or (some #(when (= provider-name (:name %)) %) (:providers config))
        (fail (str "Unknown AI provider. Use ai providers to list "
                   "available providers.") :configuration-unavailable))))

(defn grok-config
  "Current host Grok configuration; an absent shared config is not malformed.
   The xai.key fallback is local to Grok/source resolution, never a mutation."
  []
  (let [config (try (config)
                    (catch Exception e
                      (if (= :not-found (:error (get-config map? [:ai])))
                        {:providers []}
                        (throw e))))
        key (:key xai/config)]
    (if (and (not-any? #(= "grok" (:name %)) (:providers config))
             (nonblank-string? key))
      (update config :providers conj
              {:name "grok" :url "https://api.x.ai/v1" :key key
               :model "grok-4.7" :api "responses"
               :native-tools ["web_search" "x_search"]})
      config)))

(defn automatic-discovery? [provider]
  (not (false? (:automatic-discovery provider))))

(defn discovery-providers [config]
  (filterv automatic-discovery? (:providers config)))

(defn resolve-provider
  "Resolve only a selected request's credential (including metadata discovery).
   References and inline keys are mutually exclusive. Never echo file details."
  [provider]
  (if-not (contains? provider :key-file) provider
    (try
      (when (contains? provider :key) (throw (Exception.)))
      (let [file (File. ^String (:key-file provider))]
        (when-not (and (.isAbsolute file) (.isFile file) (.canRead file))
          (throw (Exception.)))
        (let [token (with-open [input (FileInputStream. file)]
                      (string/trim
                        (String. ^bytes (cloudflare/read-bytes input 8192)
                                 "UTF-8")))]
          (when-not (re-matches #"[\x21-\x7e]{1,8192}" token)
            (throw (Exception.)))
          (-> provider (dissoc :key-file) (assoc :key token))))
      (catch Exception _
        (fail "AI provider credentials are unavailable or invalid."
              :credentials-unavailable)))))

(defn- request [method provider path params & [progress stage]]
  (let [context (diagnostics/context provider path (:form-params params) stage)
        status (atom :unrecognized)
        zen-rejection (atom nil)]
    (try
      (let [provider (resolve-provider provider)
            gateway (when (cloudflare/provider-account provider)
                      (or (:gateway-id provider)
                          (when (string/starts-with?
                                  (str (get-in params [:form-params :model]))
                                  "@")
                            "default")))
            response (method
                      ;; Only host-derived fixed endpoints are absolute.
                      (if (string/starts-with? path "https://") path
                        (str (string/replace (:url provider) #"/+$" "") path))
                      (merge {:as (if progress :stream :json)
                              :throw-exceptions false
                              :conn-timeout 5000
                              :socket-timeout 120000
                              :redirect-strategy :none
                              :retry-handler (fn [& _] false)
                              :headers (cond->
                                         (merge
                                           {"Accept" (if progress
                                                       "text/event-stream"
                                                       "application/json")}
                                           (cloudflare/gateway-headers
                                             gateway))
                                         (:key provider)
                                         (assoc "Authorization"
                                                (str "Bearer "
                                                     (:key provider))))}
                             (when progress {:save-request true}) params))
            _ (reset! status (diagnostics/status (:status response)))
            read! (fn [body]
                    (when-not (<= 200 (:status response) 299)
                      (when (and (not progress)
                                 (= "zen" (:name provider))
                                 (opencode/provider? provider))
                        (reset! zen-rejection
                                (opencode/rejection (:status response) body
                                                    (:headers response))))
                      (throw
                        (ex-info
                          (str "AI provider " (:name provider)
                               " returned HTTP " (:status response) ".")
                          {:ai/error true :ai/failure :http
                           :ai/error-fields
                           (if progress
                             (diagnostics/stream-error-fields
                               body (get-in response [:request :http-req]))
                             (diagnostics/error-fields body))})))
                    (if progress
                      (stream/read-response
                        body (get-in response [:headers "content-type"])
                        (set (map :type (get-in params [:form-params :tools])))
                        (:callback progress) (:config progress))
                      body))]
        (if progress
          (cloudflare/consume-response response read!)
          (read! (:body response))))
      (catch Exception e
        (let [data (ex-data e)
              record (merge
                       context
                       {:failure (cond
                                   (= :http (:ai/failure data)) :http
                                   (and progress (integer? @status)
                                        (<= 200 @status 299)) :stream
                                   :else :transport)
                        :status @status}
                       (diagnostics/safe-error-fields (:ai/error-fields data)))]
          (diagnostics/emit! record)
          ;; Preserve human errors, but never retain the original exception.
          (throw
            (ex-info
              (if (:ai/error data) (.getMessage e)
                (str "Could not reach AI provider " (:name provider)
                     " or read its response."))
              (cond-> {:ai/error true :ai/diagnostic record}
                (:ai/error-code data) (assoc :ai/error-code (:ai/error-code data))
                @zen-rejection (assoc :ai/zen-rejection @zen-rejection)))))))))

(defn default-model
  ([provider] (default-model provider (constantly true)))
  ([provider allowed?]
   (if (= "zen" (:name provider))
     (opencode/default-model (if (and (:model provider) (not (:ai/free-default provider)))
                               provider (resolve-provider provider)) allowed?)
     (:model provider))))

(defn models [provider]
  ;; Resolve only this metadata request's provider. The request helper is
  ;; idempotent for an already-resolved provider; no other key-file is opened.
  (let [provider (resolve-provider provider)
        models
        (if (cloudflare/provider-account provider)
          (let [catalog (cloudflare/catalog provider)]
            (with-meta (mapv :id (:models catalog))
              {:catalog catalog
               :complete? (true? (:complete? (meta catalog)))}))
          (let [body (request client/get (opencode/catalog-provider provider)
                              "/models" {})
                data (:data body)]
            (when-not (and (sequential? data)
                           (every? #(nonblank-string? (:id %)) data))
              (fail (str "AI provider " (:name provider)
                         " returned an invalid model list.") :catalog-invalid))
            ;; Unknown envelopes cannot establish uniqueness. Listing and
            ;; explicit requests still work without this readiness signal.
            (with-meta (vec (sort (distinct (map :id data))))
              (cond->
                {:complete? (and (every? #{:data :object} (keys body))
                                 (or (nil? (:object body))
                                     (= "list" (:object body))))}
                (opencode/provider? provider)
                (assoc :catalog
                       {:source :opencode-zen
                        :models (mapv opencode/model-metadata data)})))))
        redactions {:secrets [(:key provider)]}]
    ;; Identity must survive redaction unchanged. Rewriting it would route a
    ;; nonexistent ID; retaining it could persist reflected Authorization.
    ;; Reject before returning either public model lists or cache observations.
    (when-not (every? #(and (not (re-find #"[\s\p{Cc}\p{Cf}]" %))
                           (= % (mcp/metadata-redact % redactions))) models)
      (fail "AI provider returned an unsafe model identity."))
    models))

(defn prepare-provider
  "Resolve a Zen model's supported text protocol before reserving inference."
  [provider model]
  (let [provider (resolve-provider provider)]
    (if (and (opencode/provider? provider)
             (not= model (::opencode/selected-model provider)))
      (try
        (let [catalog (:catalog (meta (models provider)))
              record (some #(when (= model (:id %)) %) (:models catalog))]
          (let [prepared (opencode/model-provider provider record)]
            (with-meta prepared (assoc (meta prepared) ::configured-signature
                                       (execution/provider-signature provider)))))
        (catch Exception e
          (let [data (ex-data e)
                diagnostic (:ai/diagnostic data)]
            (throw (ex-info
                     "Zen text model routing is unavailable. No inference was sent."
                     (cond-> {:ai/error true :ai/request-not-sent true
                              :ai/error-code (or (:ai/error-code data)
                                                 :routing-unavailable)}
                       diagnostic
                       (assoc :ai/diagnostic
                              (merge (diagnostics/safe-error-fields diagnostic)
                                     {:provider :zen :endpoint :models
                                      :status (diagnostics/status (:status diagnostic))
                                      :failure (if (contains? #{:http :transport}
                                                               (:failure diagnostic))
                                                 (:failure diagnostic) :unrecognized)}))))))))
      provider)))

(defn- cloudflare-messages [messages]
  ;; Workers AI schemas can reject OpenAI-standard null/text-parts content.
  ;; Flatten text only; never silently discard an image or an unknown part.
  (mapv (fn [{:keys [content] :as message}]
          (cond
            (nil? content) (assoc message :content "")
            (and (vector? content)
                 (every? #(and (map? %) (= "text" (:type %))
                               (string? (:text %))) content))
            (assoc message :content (string/join "\n" (map :text content)))
            :else message)) messages))

(defn- gemma-model? [provider model]
  (and (cloudflare/provider-account provider)
       (= "@cf/google/gemma-4-26b-a4b-it" model)
       (not (responses? provider))))

(defn- normalize-gemma
  "Normalize once, at the wire boundary, so replay uses the very same IDs.
   Structured calls are authoritative. Never interpret prose or other models."
  [provider model options body]
  (let [choice (get-in body [:choices 0])
        message (:message choice)]
    (if (and (gemma-model? provider model)
             (not (seq (:tool_calls message)))
             (gemma/control-output? (:content message)))
      (do
        (when-not (and (tool-calling? provider) (seq (:tools options))
                       (not= "none" (:tool_choice options))
                       (contains? #{nil "stop" "tool_calls"}
                                  (:finish_reason choice)))
          (gemma/unsupported!))
        (let [calls (gemma/parse-calls (:content message))]
          (assoc-in body [:choices 0 :message]
                    (assoc message :content nil :tool_calls
                           (mapv (fn [{:keys [name arguments]}]
                                   {:id (str "gemma-" (UUID/randomUUID))
                                    :type "function"
                                    :function
                                    {:name name
                                     :arguments
                                     (json/generate-string arguments)}})
                                 calls)))))
      body)))

(defn- native-xai-response [messages options]
  (let [cap (:max-output-tokens (limits/effective options))
        endpoint "https://api.x.ai/v1/responses"
        key (:key xai/config)
        ;; The original native first hop has no store/include/reasoning fields.
        ;; Keep that wire shape distinct from registry Responses requests.
        body (cond-> {:model "grok-4.7" :input messages :max_output_tokens cap}
               (not (:no-tools options)) (assoc :tools [{:type "web_search"} {:type "x_search"}]))
        response (usage/capture!
                   {:provider "xai" :model "grok-4.7" :operation "text" :endpoint endpoint
                    :output-cap {:field "max_output_tokens" :value cap} :secrets [key]}
                   #(client/post endpoint
                      {:headers {"Authorization" (str "Bearer " key)}
                       :content-type :json :body (json/generate-string body)
                       :as :json :throw-exceptions false
                       :conn-timeout 5000 :socket-timeout 120000
                       :redirect-strategy :none :retry-handler (fn [& _] false)})
                   (partial usage/xai-metrics "grok-4.7"))
        _ (when-not (<= 200 (:status response) 299)
            (fail "Native xAI text request failed."))
        actual-body (:body response)]
    (outcome/check! {:name "xai" :api "responses" :url "https://api.x.ai/v1"}
                    "grok-4.7" actual-body
                    (assoc options :max-output-tokens cap))
    actual-body))

(defn- native-item-text [item reasoning?]
  (let [content (if reasoning? (:content item)
                 (or (:content item) (get-in item [:message :content])))]
    (cond
      (string? content) content
      (sequential? content) (let [texts (keep #(when (map? %) (:text %)) content)]
                              (when (seq texts) (string/join "" texts)))
      (string? (:text item)) (:text item)
      (and reasoning? (string? (get-in item [:reasoning :text])))
      (get-in item [:reasoning :text]))))

(defn native-xai-first-text
  "Outcome-aware first native producer hop, retaining its legacy result shape.
   Transport usage is recorded once before validation and normalization."
  [prompt options]
  (let [input (if (and (sequential? prompt) (map? (first prompt))) prompt
                [{:role "user" :content prompt}])
        body (native-xai-response input options)
        extract (fn [type reasoning?]
                  (some #(when (= type (some-> (:type %) name))
                           (native-item-text % reasoning?)) (:output body)))
        text (extract "message" false)
        reasoning (extract "reasoning" true)]
    (when-not (or text reasoning)
      (outcome/fail! :no-answer {:name "xai" :api "responses" :url "https://api.x.ai/v1"}
                     "grok-4.7" body options))
    (let [usage (:usage body)
          input (or (:prompt_tokens usage) (:input_tokens usage) 0)
          output (or (:completion_tokens usage) (:output_tokens usage) 0)
          cost (/ (Math/round (* (+ (* input 0.000002) (* output 0.000006)) 1000000.0))
                  1000000.0)]
      (cond-> {:cost cost}
        text (assoc :text text)
        reasoning (assoc :reasoning reasoning)))))

(defn native-xai-text
  "App-owned continuation for the legacy native producer, not registry routing.
   Explicit no-tools is distinct from that producer's default vendor searches."
  [messages options]
  (let [body (native-xai-response messages options)
        text (some #(when (= "message" (some-> (:type %) name))
                      (native-item-text % false)) (:output body))]
    (assoc (select-keys body [:status :usage :incomplete_details])
           :status (or (:status body) "completed")
           :output [{:type "message" :content [{:type "output_text" :text text}]}])))

(defn chat
  "Request a provider turn, keeping encrypted Responses state client-side."
  [provider model messages options]
  (when (and (contains? options :max-output-tokens)
             (not (and (integer? (:max-output-tokens options))
                       (<= 1 (:max-output-tokens options) 262144))))
    (fail "AI output token limit must be an integer from 1 to 262144."))
  (let [options (merge (limits/effective options) options)
        provider (prepare-provider (if (execution/text-only?)
                                     (dissoc provider :native-tools) provider) model)
        _ (when-let [record (::capacity/model provider)]
            (when (= model (:id record))
              (capacity/check! record (:max-output-tokens options))))
        _ (when (and (opencode/provider? provider)
                     (not (opencode/configured-key? (:key provider))))
            (fail (str "OpenCode Zen requires an API key. Configure the "
                       "provider's key or key-file; model discovery is public.")))
        responses-api? (responses? provider)
        google? (generate-content? provider)
        url (endpoint provider model)
        _ (when-not url
            (throw (ex-info (str "Zen model cannot be routed to the Google "
                                 "GenerateContent API. No inference was sent.")
                            {:ai/error true :ai/request-not-sent true
                             :ai/error-code :model-ineligible})))
        progress (when (and responses-api? (fn? (:on-progress options)))
                   {:callback (:on-progress options)
                    :config (update (:progress-config options {}) :secrets
                                    #(conj (vec %) (:key provider)))})
        options (if responses-api?
                  (assoc options :tools
                         (if (= "none" (:tool_choice options)) []
                           (into (mapv #(hash-map :type %)
                                       (:native-tools provider))
                                 (map #(assoc (:function %) :type "function")
                                      (:tools options)))))
                  options)
        params (if responses-api?
                 (cond-> {:model model :input messages :store false
                          :include ["reasoning.encrypted_content"]}
                   (not (opencode/provider? provider))
                   (assoc :max_turns
                          (Long/parseLong
                            (str (or (:max-turns provider) 6)))))
                 {:model model
                  :messages (if (cloudflare/provider-account provider)
                              (cloudflare-messages messages) messages)})]
    (let [path (cond responses-api? "/responses" google? url
                     :else "/chat/completions")
          form (if google?
                 ;; Text-only adapter: no tools or sampling parameters.
                 (opencode/google-request messages (:max-output-tokens options))
                 (merge
                   (cond-> params
                     progress (assoc :stream true)
                     (:max-output-tokens options)
                     (assoc (cond
                              responses-api? :max_output_tokens
                              (or (cloudflare/provider-account provider)
                                  (opencode/provider? provider)) :max_tokens
                              :else :max_completion_tokens)
                            (:max-output-tokens options)))
                   (cond-> (select-keys options [:tools :tool_choice])
                     ;; Responses rejects tool_choice with no tools.
                     (or (= "omit" (:tool-choice provider))
                         (and responses-api? (empty? (:tools options))))
                     (dissoc :tool_choice)
                     ;; Stateless Workers AI rejects empty tool fields.
                     (and (cloudflare/provider-account provider)
                          (empty? (:tools options)))
                     (dissoc :tools :tool_choice))))
          body
          (try
            (usage/capture!
              {:provider (:name provider) :model model :operation "text"
               :secrets [(:key provider)]
               :endpoint url
               :provider-signature (execution/provider-signature provider)
               :output-cap (or (:max_output_tokens form) (:max_completion_tokens form)
                               (:max_tokens form)
                               (get-in form [:generationConfig :maxOutputTokens]))}
              (fn []
                (request
                  client/post provider
                  path
                  {:content-type :json
                   :form-params
                   form}
                  progress (::diagnostics/stage options :initial)))
              (partial cost/ledger-metrics provider model))
            (catch Exception e
              ;; A failed reservation is not a sent request. Only transport
              ;; failures/rejections carry the host's request diagnostic.
              (when (:ai/diagnostic (ex-data e))
                (cost/observe! provider model nil))
              (throw e)))]
      (cost/observe! provider model body)
      (outcome/check! provider model body options)
      (try
        (normalize-gemma provider model options body)
        (catch Exception _
          (outcome/fail! :unsupported-output provider model body options))))))

(defn message
  "Normalize only client-side function calls; native searches run at xAI."
  [provider body]
  (cond
    (generate-content? provider)
    {:role "assistant" :content (opencode/google-text body) :tool_calls []}
    (not (responses? provider))
    (get-in body [:choices 0 :message])
    :else
    (do
      (when-not (and (= "completed" (:status body))
                     (sequential? (:output body)))
        (fail "The AI provider returned an invalid Responses envelope."))
      {:role "assistant"
       :content (->> (:output body)
                     (filter #(= "message" (:type %)))
                     (mapcat :content)
                     (filter #(= "output_text" (:type %)))
                     (map :text)
                     (string/join ""))
       :tool_calls
       (mapv (fn [item]
               {:type "function" :id (:call_id item)
                :function (select-keys item [:name :arguments])})
             (filter #(= "function_call" (:type %)) (:output body)))})))

(defn continue-messages
  "Carry all Responses output, including opaque reasoning/search state, forward.
   Tool replies use call_id, which is distinct from a Responses item's id."
  [provider messages body replies]
  (if (responses? provider)
    (into (into messages (:output body))
          (map (fn [reply]
                 {:type "function_call_output" :call_id (:tool_call_id reply)
                  :output (:content reply)}) replies))
    (let [{:keys [content tool_calls]} (message provider body)]
      (into (conj messages {:role "assistant" :content content
                           :tool_calls tool_calls}) replies))))

(defn complete
  ([provider model messages] (complete provider model messages {}))
  ([provider model messages options]
   (cost/capture
     (fn []
       (let [options (merge (limits/effective options) options)
             provider (prepare-provider provider model)
             body (chat provider model messages options)
             accounting (cost/turn provider model body)
             text (try (:content (message provider body))
                       (catch Exception e
                         (throw (ex-info (.getMessage e)
                                         (assoc (ex-data e)
                                                :ai/cost accounting)))))]
         (when-not (nonblank-string? text)
           (if (or (responses? provider) (generate-content? provider)
                   (and (= "stop" (get-in body [:choices 0 :finish_reason]))
                        (map? (get-in body [:choices 0 :message]))
                        (contains? (get-in body [:choices 0 :message]) :content)
                        (or (nil? text) (string? text))))
             (outcome/fail! :no-answer provider model body options)
             (outcome/invalid! provider model body options)))
         {:result/value text
          :result/data (cond-> (dissoc body :ai/cost :ai/accounting)
                         (generate-content? provider) opencode/without-thoughts
                         accounting (assoc :ai/cost accounting))})))))
