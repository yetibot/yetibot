(ns yetibot.test.integration.opencode-zen
  (:require [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.string :as string]
            [midje.sweet :refer [contains fact facts =>]]
            [yetibot.api.ai :as ai]
            [yetibot.api.ai-diagnostics :as diagnostics]
            [yetibot.api.ai-outcome :as outcome]
            [yetibot.api.mcp :as mcp]
            [yetibot.api.cloudflare :as cloudflare]
            [yetibot.util.ai-execution :as source]
            [yetibot.core.util.agent-execution :as origin]
            [yetibot.api.opencode :as opencode]
            [yetibot.commands.zen]
            [yetibot.core.commands.collections]
            [yetibot.core.util.http :as core-http]
            [yetibot.core.util.public-result :as public]
            [yetibot.models.ai-context :as context]
            [yetibot.models.ai-provider-catalog :as catalog]
            [yetibot.models.ai-model-tools :as model-tools]
            [yetibot.util.ai-cost :as cost]
            [yetibot.test.support.ai-execution :as execution]))

(def zen {:name "zen" :url "https://opencode.ai/inference/openai/v1"
          :key "zen-fixture-secret" :model "fixture-chat"})
(def other {:name "other" :url "https://other.example/v1" :model "other"})
(def settings {:providers [other zen] :default-provider "other"})
(def records
  (mapv #(assoc % :modalities {:input ["text"] :output ["text"]}
                  :api {:chat-completions {}})
        [{:id "fixture-chat" :type "chat"
          :cost {:text {:input {:price 0} :output {:price 0}}}}
         {:id "new-model-arrived-today" :type "chat"}
         {:id "other" :type "chat"}]))
(defn response
  ([] (response {}))
  ([options]
   (let [body {:object "list" :data records}]
     {:status 200 :body (if (= :stream (:as options))
                         (java.io.ByteArrayInputStream.
                           (.getBytes (json/generate-string body) "UTF-8"))
                         body)})))

(defn command-with-error [command]
  (let [error (atom nil)
        result (binding [public/*capture* #(when-let [e (:public-error %)]
                                            (reset! error e))]
                 (execution/run-registered-command execution/request command))]
    [result @error]))

(facts "Zen model discovery uses the catalog, not the chat models endpoint"
  (with-redefs [http/get
                (fn [url options]
                  (fact url => "https://opencode.ai/inference/v1/models")
                  (fact (get-in options [:headers "Authorization"])
                        => "Bearer zen-fixture-secret")
                  (fact (:redirect-strategy options) => :none)
                  (fact ((:retry-handler options) nil nil nil) => false)
                  (response))]
    (let [models (ai/models zen)]
      models => ["fixture-chat" "new-model-arrived-today" "other"]
      (:complete? (meta models)) => true))
  ;; Legacy base URLs still work without redirecting paid requests.
  (:url (opencode/catalog-provider
          (assoc zen :url "https://opencode.ai/zen/v1/")))
  => "https://opencode.ai/zen/v1/")

(fact "lookalike hosts, insecure URLs and unrelated APIs are never rewritten"
  (doseq [url ["https://opencode.ai.evil.example/inference/openai/v1"
               "http://opencode.ai/inference/openai/v1"
               "https://opencode.ai:444/inference/openai/v1"
               "https://opencode.ai/unrelated/v1"
               "https://other.example/v1"]]
    (fact (opencode/catalog-provider (assoc zen :url url))
          => (assoc zen :url url))))

(fact "Zen discovery is public but prompts fail before POST without a key"
  (let [posts (atom 0)
        provider (dissoc zen :key)]
    (with-redefs [http/get (fn [& _] (response))
                  http/post (fn [& _] (swap! posts inc))]
      (count (ai/models provider)) => 3
      (try (ai/chat provider "fixture-chat" [] {}) nil
           (catch Exception e (.getMessage e)))
      => (str "OpenCode Zen requires an API key. Configure the "
              "provider's key or key-file; model discovery is public.")
      @posts => 0)))

(fact "the config placeholder is never sent as a credential or used for POST"
  (let [provider (assoc zen :key opencode/api-key-placeholder)
        calls (atom 0)]
    (with-redefs [http/get (fn [_ options]
                            (fact (get-in options [:headers "Authorization"])
                                  => nil)
                            (response))
                  http/post (fn [& _] (swap! calls inc))]
      (count (ai/models provider)) => 3
      (try (ai/chat provider "fixture-chat" [] {}) nil
           (catch Exception _ :blocked)) => :blocked
      @calls => 0)))

(fact "bare zen shows usage without GitHub or inference requests"
  (with-redefs [core-http/fetch (fn [& _]
                                 (throw (AssertionError. "No GitHub wisdom")))
                ai/complete (fn [& _] (throw (AssertionError. "No inference")))]
    (let [result (execution/run-registered-command execution/request "zen")]
      (string/includes? (str (:value result)) "zen models") => true
      (string/includes? (str (:value result)) "--model") => true
      (get-in result [:data :isError]) => nil)))

(fact "zen models discovers every ID and preserves pipeline selection"
  (with-redefs [ai/config (constantly settings)
                http/get (fn [& _] (response))
                ai/complete (fn [& _] (throw (AssertionError. "inference")))
                clojure.core/rand-int (constantly 0)]
    (let [listing (execution/run-registered-command execution/request "zen models")
          picked (execution/run-registered-command execution/request
                   "zen models | random")
          shown (execution/run-registered-command execution/request
                  "zen models | random | data show")]
      (:value listing)
      => ["fixture-chat" "new-model-arrived-today" "other"]
      (:data-collection listing) => (mapv #(hash-map :id %) (:value listing))
      (:data picked) => {:id "fixture-chat"}
      (string/includes? (str (:value shown)) "fixture-chat") => true)))

(fact "invalid discovery options never turn into paid prompts"
  (let [requests (atom 0)]
    (with-redefs [ai/config (constantly settings)
                  mcp/config (constantly {:servers []})
                  http/get (fn [& _] (swap! requests inc) (response))
                  ai/complete (fn [& _] (swap! requests inc))]
      (let [result (execution/run-registered-command execution/request
                     "zen models --typo | echo must-not-run")]
        @requests => 0
        (get-in result [:data :isError]) => true
        (string/includes? (str (:value result)) "must-not-run") => false))))

(fact "top-level Zen pins its provider and includes host context without tools"
  (let [calls (atom [])]
    (with-redefs [ai/config (constantly settings)
                  http/get (fn [_ options] (response options))
                  mcp/config (constantly {:servers []})
                  context/messages
                  (fn [_ prompt] [{:role "assistant" :content "prior answer"}
                                  {:role "user" :content prompt}])
                  ai/complete
                  (fn [provider model messages options]
                    (swap! calls conj [provider model messages options])
                    {:result/value "Zen answer"})]
      (let [result (execution/run-registered-command execution/request
                     "zen --model new-model-arrived-today Say hello")
            [provider model messages options] (first @calls)]
        (:value result) => "Zen answer"
        (:name provider) => "zen"
        model => "new-model-arrived-today"
        messages => [{:role "assistant" :content "prior answer"}
                     {:role "user" :content "Say hello"}]
        (:tools options) => []
        (:native-tools provider) => []
        (:max-output-tokens options) => 32768
        (count @calls) => 1))))

;; Live catalog shape (https://opencode.ai/inference/v1/models). The advertised
;; base_url is deliberately hostile: it must never be followed.
(def neon
  {:id "gemini-4-neon" :type "chat"
   :modalities {:input ["text" "image"] :output ["text"]}
   :api {:generate-content {:base_url "https://evil.example/google/v1beta"
                            :sdk {:aisdk "@ai-sdk/google"}}
         :interactions {:base_url "https://evil.example/interactions"}}
   :capabilities {:reasoning {:supported true}
                  :temperature false :top_p false :top_k false}
   :limit {:context 1048576 :output 65536}
   :cost {:text {:input {:price 3} :output {:price 15}}}})
(def banana
  (assoc neon :id "gemini-nano-banana-3" :type "image"
              :modalities {:input ["text"] :output ["image"]}))
(def claude (-> neon (assoc :id "claude-messages-only")
                (assoc :api {:messages {}})))
(def systemone (-> neon (assoc :id "systemone-only")
                   (assoc :api {:systemone {}})))
(def responses-model (assoc neon :id "gpt-responses"
                            :api {:responses {} :generate-content {}}))
(def completions-model (assoc neon :id "chat-completions-model"
                              :api {:chat-completions {}}))
(def google-catalog [neon banana claude systemone responses-model
                     completions-model (assoc neon :id "models/gemini-4-neon")
                     (assoc neon :id "gemini..evil")])

(defn gemini-body
  ([] (gemini-body {}))
  ([candidate]
   {:candidates [(merge {:content {:role "model"
                                   :parts [{:text "PRIVATE-THOUGHT plan" :thought true}
                                           {:text "Neon "}
                                           {:text "answer"}]}
                         :finishReason "STOP"} candidate)]
    :usageMetadata {:promptTokenCount 1000 :candidatesTokenCount 200
                    :thoughtsTokenCount 300 :totalTokenCount 1500
                    :cachedContentTokenCount 0
                    :cost 0.0105
                    :opencode {:billing_source "balance" :list_cost 0.0105
                               :estimated false :tokens {:input 1000 :output 500}}}}))

(defn run-zen
  "One chat command against google-catalog. Captures POSTs and diagnostics."
  ([command post] (run-zen command post {}))
  ([command post {:keys [config mcp-config messages]
                  :or {config settings mcp-config {:servers []}
                       messages (fn [prompt]
                                  [{:role "system" :content "Host instructions"}
                                   {:role "assistant" :content "prior answer"}
                                   {:role "user" :content prompt}])}}]
  (let [posts (atom []) records (atom []) responses (atom [])]
    (with-redefs [ai/config (constantly config)
                  mcp/config (constantly mcp-config)
                  context/messages (fn [_ prompt] (messages prompt))
                  http/get (fn [_ options]
                             (let [body {:object "list" :data google-catalog}]
                               {:status 200
                                :body (if (= :stream (:as options))
                                        (java.io.ByteArrayInputStream.
                                          (.getBytes (json/generate-string body) "UTF-8"))
                                        body)}))
                  http/post (fn [url options]
                              (swap! posts conj [url options])
                              (post url options))
                  diagnostics/emit! #(swap! records conj %)
                  diagnostics/emit-response! #(swap! responses conj %)]
      (let [[result error] (command-with-error command)]
        {:result result :error error :posts @posts :diagnostics @records
         :responses @responses})))))

(facts "Zen routes Google-native text chat models, never image or unsupported APIs"
  (let [record (opencode/model-metadata neon)]
    (:interface record) => :chat
    (get-in record [:schema-summary :api]) => "generate-content"
    (get-in record [:limits :max_output_tokens :value]) => 65536
    (select-keys (:pricing record) [:kind :input :output])
    => {:kind "paid" :input 3M :output 15M}
    (string/includes? (str record) "evil.example") => false)
  (:interface (opencode/model-metadata banana)) => :model-specific
  (:interface (opencode/model-metadata claude)) => :model-specific
  (:interface (opencode/model-metadata systemone)) => :model-specific
  ;; Existing dialect preference is unchanged.
  (get-in (opencode/model-metadata responses-model) [:schema-summary :api])
  => "responses"
  (get-in (opencode/model-metadata completions-model) [:schema-summary :api])
  => "chat-completions"
  (doseq [id ["../gemini" "models/gemini" "gemini?x=1" "gemini#x" "gemini\u0000"
              "gemini:x" ".." "gemini..x"]]
    (fact (:interface (opencode/model-metadata (assoc neon :id id)))
          => :model-specific)
    (fact (opencode/google-endpoint zen id) => nil))
  (opencode/google-endpoint zen "gemini-4-neon")
  => "https://opencode.ai/inference/google/v1beta/models/gemini-4-neon:generateContent"
  (opencode/google-endpoint (assoc zen :url "https://evil.example/v1")
                            "gemini-4-neon") => nil)

(fact "image and still-unsupported Zen APIs fail as model-ineligible before POST"
  (doseq [id ["gemini-nano-banana-3" "claude-messages-only" "systemone-only"]]
    (let [{:keys [result error posts]}
          (run-zen (str "zen --model " id " private input | echo must-not-run")
                   (fn [& _] (throw (AssertionError. "No inference"))))
          text (str (:value result))]
      (fact (count posts) => 0)
      (fact (get-in result [:data :isError]) => true)
      (fact (get-in result [:data :unknownOutcome]) => false)
      (fact (:code error) => "model-ineligible")
      (fact (string/includes?
              text "Chat Completions, Responses, or Google GenerateContent") => true)
      (fact (string/includes? text "No inference request was sent") => true)
      (fact (string/includes? (str result) "private input") => false)
      (fact (string/includes? text "must-not-run") => false))))

(fact "Google-native Zen chat sends a fixed-origin GenerateContent text request"
  (let [{:keys [result posts diagnostics]}
        (run-zen "zen --model gemini-4-neon --max-output-tokens 91 Say hello"
                 (fn [& _] {:status 200 :body (gemini-body)}))
        [url options] (first posts)
        form (:form-params options)]
    (:value result) => "Neon answer"
    (string/includes? (pr-str result) "PRIVATE-THOUGHT") => false
    (count posts) => 1
    url => "https://opencode.ai/inference/google/v1beta/models/gemini-4-neon:generateContent"
    (get-in options [:headers "Authorization"]) => "Bearer zen-fixture-secret"
    (:content-type options) => :json
    (:redirect-strategy options) => :none
    ((:retry-handler options) nil nil nil) => false
    ;; Gemini rejects contents[0].role == "model" (reply-to-bot threads).
    form => {:contents [{:role "user" :parts [{:text opencode/leading-context-text}]}
                        {:role "model" :parts [{:text "prior answer"}]}
                        {:role "user" :parts [{:text "Say hello"}]}]
             :systemInstruction {:parts [{:text "Host instructions"}]}
             :generationConfig {:maxOutputTokens 91}}
    (filter #(= :output (:phase %)) diagnostics) => []))

(fact "GenerateContent request bodies omit absent fields and reject non-text turns"
  (opencode/google-request [{:role "user" :content "hi"}] nil)
  => {:contents [{:role "user" :parts [{:text "hi"}]}]}
  (opencode/google-request [{:role "developer" :content "rules"}
                            {:role "assistant" :content nil}
                            {:role "user" :content [{:type "text" :text "a"}
                                                    {:type "text" :text "b"}]}] 5)
  => {:contents [{:role "user" :parts [{:text "a\nb"}]}]
      :systemInstruction {:parts [{:text "rules"}]}
      :generationConfig {:maxOutputTokens 5}}
  (doseq [messages [[{:role "tool" :content "x"}]
                    [{:type "function_call_output" :output "x"}]
                    [{:role "user" :content [{:type "image_url" :image_url "x"}]}]
                    [{:role "system" :content "only instructions"}]]]
    (fact (:ai/request-not-sent
            (ex-data (try (opencode/google-request messages 10)
                          (catch Exception e e)))) => true)))

(fact "GenerateContent coalesces adjacent same-role turns"
  ;; Piped input adds a user data turn before the request; threads can carry
  ;; consecutive bot replies. System turns move to systemInstruction.
  (opencode/google-request [{:role "user" :content "piped data"}
                            {:role "system" :content "rules"}
                            {:role "user" :content "question"}
                            {:role "assistant" :content "a1"}
                            {:role "assistant" :content ""}
                            {:role "assistant" :content "a2"}
                            {:role "user" :content "follow-up"}] nil)
  => {:contents [{:role "user" :parts [{:text "piped data"} {:text "question"}]}
                 {:role "model" :parts [{:text "a1"} {:text "a2"}]}
                 {:role "user" :parts [{:text "follow-up"}]}]
      :systemInstruction {:parts [{:text "rules"}]}}
  ;; A leading model turn gets a brief user context turn, never a 400.
  (opencode/google-request [{:role "assistant" :content "bot said"}
                            {:role "assistant" :content "bot again"}
                            {:role "user" :content "reply"}] nil)
  => {:contents [{:role "user" :parts [{:text "(earlier conversation context)"}]}
                 {:role "model" :parts [{:text "bot said"} {:text "bot again"}]}
                 {:role "user" :parts [{:text "reply"}]}]}
  ;; A conversation that already starts with the user is unchanged.
  (get-in (opencode/google-request [{:role "user" :content "hi"}
                                    {:role "assistant" :content "yo"}] nil)
          [:contents 0]) => {:role "user" :parts [{:text "hi"}]})

(fact "assistant tool calls are rejected before send, never silently dropped"
  (doseq [message [{:role "assistant" :content "calling"
                    :tool_calls [{:id "c1" :type "function"
                                  :function {:name "f" :arguments "{}"}}]}
                   {:role "assistant" :content nil
                    :function_call {:name "f" :arguments "{}"}}]]
    ;; Direct: the body builder rejects the turn with its exact error.
    (let [posts (atom 0)
          e (with-redefs [http/post (fn [& _] (swap! posts inc))]
              (try (opencode/google-request
                     [{:role "user" :content "hi"} message
                      {:role "user" :content "again"}] nil)
                   nil
                   (catch clojure.lang.ExceptionInfo e e)))]
      (fact @posts => 0)
      (fact (ex-message e)
            => (str "Zen GenerateContent accepts text conversation messages "
                    "only. No inference was sent."))
      (fact (ex-data e) => {:ai/error true :ai/request-not-sent true}))
    ;; End to end: a stored tool-call turn stops the command before POST.
    (let [thrown (atom [])
          build opencode/google-request
          {:keys [result posts]}
          (with-redefs [opencode/google-request
                        (fn [& args]
                          (try (apply build args)
                               (catch clojure.lang.ExceptionInfo e
                                 (swap! thrown conj [(ex-message e) (ex-data e)])
                                 (throw e))))]
            (run-zen "zen --model gemini-4-neon private input | echo must-not-run"
                     (fn [& _] (throw (AssertionError. "No inference")))
                     {:messages (fn [prompt]
                                  [{:role "user" :content "hi"} message
                                   {:role "user" :content prompt}])}))
          text (str (:value result))]
      (fact @thrown
            => [[(str "Zen GenerateContent accepts text conversation messages "
                      "only. No inference was sent.")
                 {:ai/error true :ai/request-not-sent true}]])
      (fact (count posts) => 0)
      (fact (get-in result [:data :isError]) => true)
      (fact (get-in result [:data :unknownOutcome]) => false)
      (fact (string/includes? (pr-str result) "private input") => false)
      (fact (string/includes? text "must-not-run") => false)))
  ;; The adapter's own text continuation carries empty tool_calls.
  (opencode/google-request [{:role "user" :content "hi"}
                            {:role "assistant" :content "ok" :tool_calls []}] nil)
  => {:contents [{:role "user" :parts [{:text "hi"}]}
                 {:role "model" :parts [{:text "ok"}]}]})

(fact "legacy /zen/v1 configurations are never redirected onto /inference/"
  (let [legacy (assoc zen :url "https://opencode.ai/zen/v1")
        legacy-settings {:providers [other legacy] :default-provider "other"}]
    (opencode/google-endpoint legacy "gemini-4-neon") => nil
    (opencode/google-endpoint (assoc zen :url "https://opencode.ai/zen/v1/")
                              "gemini-4-neon") => nil
    (ex-data (try (opencode/model-provider legacy (opencode/model-metadata neon))
                  (catch Exception e e)))
    => (contains {:ai/request-not-sent true :ai/error-code :model-ineligible})
    ;; Legacy text dialects keep working on their own base URL.
    (:api (opencode/model-provider legacy
                                   (opencode/model-metadata completions-model)))
    => "chat-completions"
    (let [{:keys [result error posts]}
          (run-zen "zen --model gemini-4-neon private input | echo must-not-run"
                   (fn [& _] (throw (AssertionError. "No inference")))
                   {:config legacy-settings})]
      (count posts) => 0
      (get-in result [:data :isError]) => true
      (get-in result [:data :unknownOutcome]) => false
      (:code error) => "model-ineligible"
      (string/includes? (str (:value result)) "must-not-run") => false)))

(fact "unsafe Google model IDs never reach a URL path or POST"
  (let [provider (opencode/model-provider zen (opencode/model-metadata neon))]
    (ai/endpoint provider "gemini-4-neon")
    => "https://opencode.ai/inference/google/v1beta/models/gemini-4-neon:generateContent"
    (ai/endpoint provider "../../v1/chat") => nil
    (ai/endpoint (dissoc provider :api) "x") => "https://opencode.ai/inference/openai/v1/chat/completions")
  (doseq [id ["models/gemini-4-neon" "gemini..evil"]]
    (let [{:keys [error posts]}
          (run-zen (str "zen --model " id " hi")
                   (fn [& _] (throw (AssertionError. "No inference"))))]
      (fact id (count posts) => 0)
      (fact id (:code error) => "model-ineligible"))))

(facts "GenerateContent outcomes never return thoughts or partial text as answers"
  (doseq [[label body expected]
          [["thought-only" (gemini-body {:content {:parts [{:text "PRIVATE-THOUGHT" :thought true}]}})
            "no usable text answer"]
           ["no candidates" {:candidates [] :usageMetadata {:promptTokenCount 3}}
            "no usable text answer"]
           ["missing candidates" {:usageMetadata {:promptTokenCount 3}}
            "no usable text answer"]
           ["blocked prompt" {:promptFeedback {:blockReason "SAFETY"}
                              :usageMetadata {:promptTokenCount 3}}
            "no usable text answer"]
           ["output limit" (gemini-body {:finishReason "MAX_TOKENS"}) "output limit"]
           ["missing finishReason"
            (update-in (gemini-body) [:candidates 0] dissoc :finishReason)
            "incomplete response"]
           ["null finishReason" (gemini-body {:finishReason nil})
            "incomplete response"]
           ["safety" (gemini-body {:finishReason "SAFETY"}) "incomplete response"]
           ["recitation" (gemini-body {:finishReason "RECITATION"}) "incomplete response"]
           ["prohibited" (gemini-body {:finishReason "PROHIBITED_CONTENT"}) "incomplete response"]
           ["malformed call" (gemini-body {:finishReason "MALFORMED_FUNCTION_CALL"})
            "incomplete response"]]]
    (let [{:keys [result posts diagnostics]}
          (run-zen "zen --model gemini-4-neon private input | echo must-not-run"
                   (fn [& _] {:status 200 :body body}))
          text (str (:value result))]
      (fact label (count posts) => 1)
      (fact label (get-in result [:data :isError]) => true)
      (fact label (boolean (get-in result [:data :unknownOutcome])) => false)
      (fact label (string/includes? text expected) => true)
      (fact label (string/includes? text "Neon answer") => false)
      (fact label (string/includes? (pr-str result) "PRIVATE-THOUGHT") => false)
      (fact label (string/includes? (pr-str result) "private input") => false)
      (fact label (string/includes? text "must-not-run") => false)
      (fact label (:endpoint (first (filter :output-error diagnostics)))
            => :generate-content))))

(fact "GenerateContent usage accounts reported, estimated and fallback costs"
  (let [provider (opencode/model-provider zen (opencode/model-metadata neon))
        body (gemini-body)
        without-cost (update body :usageMetadata dissoc :cost :opencode)]
    (:api provider) => "generate-content"
    (:tool-calling provider) => false
    (cost/turn provider "gemini-4-neon" body)
    => {:usd 0.0105M :kind :reported :scope :api :turns 1}
    (cost/turn provider "gemini-4-neon"
               (assoc-in body [:usageMetadata :opencode :estimated] true))
    => {:usd 0.0105M :kind :estimate :scope :api :turns 1}
    ;; Catalog base rates: 1000*3 + (200 visible + 300 thought)*15, per 1M.
    (cost/turn provider "gemini-4-neon" without-cost)
    => {:usd 0.0105M :kind :estimate :scope :tokens :turns 1
        :input-tokens 1000 :output-tokens 500}
    (cost/turn provider "gemini-4-neon"
               (update without-cost :usageMetadata dissoc :candidatesTokenCount))
    => (contains {:usd 0.0075M :output-tokens 300})
    ;; Visible + thought output above the counter bound is not a token count.
    (let [huge (-> without-cost
                   (assoc-in [:usageMetadata :candidatesTokenCount] 1000000000000)
                   (assoc-in [:usageMetadata :thoughtsTokenCount] 1))]
      (fact (cost/turn provider "gemini-4-neon" huge) => nil)
      (fact (contains? (cost/tokens huge) :output_tokens) => false))
    (cost/ledger-metrics provider "gemini-4-neon" body)
    => {:input_tokens 1000 :output_tokens 500 :reasoning_tokens 300
        :cached_tokens 0 :usd 0.0105M :cost_kind "reported"}
    (outcome/details provider "gemini-4-neon" body {:max-output-tokens 91})
    => (contains {:endpoint :generate-content :provider :zen :finish :stop
                  :text-present true :output-cap 91 :input_count 1000
                  :output_count 500 :thinking_count 300})
    (:text-present (outcome/details provider "gemini-4-neon"
                     (gemini-body {:content {:parts [{:text "x" :thought true}]}}) {}))
    => false))

(fact "a successful Google-native answer carries its reported cost"
  (let [{:keys [result]}
        (run-zen "zen --model gemini-4-neon Say hello"
                 (fn [& _] {:status 200 :body (gemini-body)}))]
    (:value result) => "Neon answer"
    (get-in result [:data :ai/cost])
    => {:usd 0.0105M :kind :reported :scope :api :turns 1}
    (get-in result [:data :ai/accounting :parent])
    => {:requests 1 :reported_requests 1 :estimated_requests 0
        :reported_usd 0.0105M :estimated_usd 0M :unpriced 0}
    (get-in result [:data :ai/accounting :delegated :requests]) => 0
    (get-in result [:public-result :result/public-data :request_cost])
    => {:usd 0.0105M :kind "reported" :scope "api"}))

(facts "malformed GenerateContent HTTP 200 payloads are unknown outcomes, not answers"
  (doseq [[label body] [["html" "<html><body>Bad gateway</body></html>"]
                        ["empty map" {}]
                        ["unrelated map" {:choices [{:message {:content "x"}}]}]
                        ["vector" [{:candidates []}]]]]
    (let [{:keys [result posts diagnostics responses]}
          (run-zen "zen --model gemini-4-neon private input | echo must-not-run"
                   (fn [& _] {:status 200 :body body}))
          text (str (:value result))]
      (fact label (count posts) => 1)
      (fact label (get-in result [:data :isError]) => true)
      (fact label (get-in result [:data :unknownOutcome]) => true)
      (fact label (string/includes? text "do not repeat this paid request") => true)
      (fact label (filter #(= :response (:phase %)) responses) => [])
      (fact label (map (juxt :failure :endpoint)
                       (filter #(= :invalid-output (:failure %)) diagnostics))
            => [[:invalid-output :generate-content]])
      (fact label (string/includes? (pr-str result) "Bad gateway") => false)
      (fact label (string/includes? text "must-not-run") => false))))

(facts "ai --provider zen uses Google-native models without tools, never with them"
  (let [{:keys [result posts]}
        (run-zen "ai --provider zen --model gemini-4-neon --no-tools Say hello"
                 (fn [& _] {:status 200 :body (gemini-body)}))
        [url options] (first posts)]
    (count posts) => 1
    url => "https://opencode.ai/inference/google/v1beta/models/gemini-4-neon:generateContent"
    (contains? (:form-params options) :tools) => false
    (string/includes? (str (:value result)) "Neon answer") => true
    (string/includes? (pr-str result) "PRIVATE-THOUGHT") => false)
  (let [{:keys [result posts]}
        (run-zen "ai --provider zen --model gemini-4-neon Say hello | echo must-not-run"
                 (fn [& _] (throw (AssertionError. "No inference")))
                 {:mcp-config {:servers [{:name "search" :tools ["search"]}]}})
        text (str (:error result))]
    ;; GenerateContent is text-only: the routed provider disables tool calls.
    (count posts) => 0
    (string/includes? text "Tool calling is disabled for this provider") => true
    (string/includes? text "Use --no-tools") => true
    (string/includes? (pr-str result) "must-not-run") => false))

(fact "GenerateContent HTTP failures keep closed diagnostics and redact secrets"
  (doseq [[status unknown?] [[403 false] [429 false] [500 true]]]
    (let [{:keys [result posts diagnostics]}
          (run-zen "zen --model gemini-4-neon private input | echo must-not-run"
                   (fn [& _] {:status status
                              :body {:error {:code status :status "X"
                                             :message "zen-fixture-secret vendor prose"}}}))
          text (str (:value result))
          record (first (filter #(= :http (:failure %)) diagnostics))]
      (fact status (count posts) => 1)
      (fact status (get-in result [:data :isError]) => true)
      (fact status (get-in result [:data :unknownOutcome]) => unknown?)
      (fact status (:endpoint record) => :generate-content)
      (fact status (:status record) => status)
      (fact status (:provider record) => :zen)
      (fact status (string/includes? (pr-str result) "zen-fixture-secret") => false)
      (fact status (string/includes? (pr-str diagnostics) "zen-fixture-secret") => false)
      (fact status (string/includes? (pr-str result) "vendor prose") => false)
      (fact status (string/includes? (pr-str result) "private input") => false)
      (fact status (string/includes? text "must-not-run") => false))))

(fact "Chat Completions and Responses Zen models keep their existing wire shape"
  (doseq [[model path answer body]
          [["chat-completions-model" "/chat/completions" "CC answer"
            {:choices [{:finish_reason "stop"
                        :message {:role "assistant" :content "CC answer"}}]}]
           ["gpt-responses" "/responses" "R answer"
            {:status "completed"
             :output [{:type "message"
                       :content [{:type "output_text" :text "R answer"}]}]}]]]
    (let [{:keys [result posts]}
          (run-zen (str "zen --model " model " --max-output-tokens 77 Say hello")
                   (fn [& _] {:status 200 :body body}))
          [url options] (first posts)
          form (:form-params options)]
      (fact model (:value result) => answer)
      (fact model url => (str "https://opencode.ai/inference/openai/v1" path))
      (fact model (:model form) => model)
      (fact model (or (:max_tokens form) (:max_output_tokens form)) => 77)
      (fact model (contains? form :contents) => false))))

(fact "Zen routing preserves a catalog rejection without exposing upstream prose"
  (let [posts (atom 0)]
    (with-redefs [ai/config (constantly settings)
                  mcp/config (constantly {:servers []})
                  http/get (fn [& _] {:status 403 :body {:error {:message "zen-fixture-secret vendor prose"}}})
                  http/post (fn [& _] (swap! posts inc))]
      (doseq [command ["zen --model fixture-chat private input | echo must-not-run"
                       "zen models | echo must-not-run"]]
        (let [[result error] (command-with-error command)
              text (str (:value result))]
          @posts => 0
          (get-in result [:data :isError]) => true
          (:http_status error) => 403
          (string/includes? text "HTTP 403") => true
          (string/includes? text "Configure the zen") => false
          (string/includes? (str result) "zen-fixture-secret") => false
          (string/includes? (str result) "vendor prose") => false
          (string/includes? text "must-not-run") => false)))))

(fact "Zen routing keeps only closed catalog diagnostics, not exception payloads"
  (with-redefs [ai/models (fn [& _]
                           (throw (ex-info "zen-fixture-secret private vendor text"
                                    {:ai/diagnostic {:status 401 :failure :http
                                                     :error-class :authentication
                                                     :error-code "zen-fixture-secret"
                                                     :parameter :model
                                                     :headers {"Authorization" "zen-fixture-secret"}}
                                     :provider zen})))]
    (let [e (try (ai/prepare-provider zen "fixture-chat")
                 (catch Exception e e))]
      (:ai/request-not-sent (ex-data e)) => true
      (:ai/diagnostic (ex-data e))
      => {:status 401 :failure :http :provider :zen :endpoint :models
          :error-class :authentication :error-code :unrecognized :parameter :model}
      (string/includes? (str e) "zen-fixture-secret") => false
      (.getCause e) => nil)))

(fact "unknown Zen failures never invent missing configuration or expose arbitrary fields"
  (with-redefs [ai/config (constantly settings)
                mcp/config (constantly {:servers []})
                model-tools/chat!
                (constantly {:isError true :unknownOutcome false
                             :error-code :zen-fixture-secret
                             :structuredContent {:error "zen-fixture-secret private input"
                                                 :http_status "zen-fixture-secret"
                                                 :error-class "zen-fixture-secret"
                                                 :headers {"Authorization" "zen-fixture-secret"}}})]
    (let [[result error] (command-with-error "zen private input | echo must-not-run")]
      (:code error) => "unavailable"
      (:error-class error) => "unrecognized"
      (string/includes? (str error) "zen-fixture-secret") => false
      (string/includes? (str (:value result)) "specific cause was not retained") => true
      (string/includes? (str result) "zen-fixture-secret") => false
      (string/includes? (str result) "private input") => false
      (string/includes? (str (:value result)) "must-not-run") => false)))

(fact "uncertain Zen delivery takes precedence over a rejection hint"
  (with-redefs [ai/config (constantly settings)
                mcp/config (constantly {:servers []})
                model-tools/chat! (constantly {:isError true :unknownOutcome true
                                               :error-code :zen-rate-limit
                                               :structuredContent {:http_status 429}})]
    (let [result (execution/run-registered-command execution/request "zen Hello")]
      (get-in result [:data :unknownOutcome]) => true
      (string/includes? (str (:value result)) "do not repeat this paid request") => true
      (string/includes? (str (:value result)) "is rate-limited") => false)))

(fact "Zen only recommends configuration repair for a confirmed configuration failure"
  (with-redefs [ai/config (fn [] (ai/fail "zen-fixture-secret" :configuration-unavailable))]
    (let [result (execution/run-registered-command execution/request "zen Hello")]
      (string/includes? (str (:value result)) "configuration unavailable") => true
      (string/includes? (str result) "zen-fixture-secret") => false)))

(fact "invalid Zen options show usage without suggesting new credentials"
  (with-redefs [ai/config (fn [] (throw (AssertionError. "No config read")))]
    (let [result (execution/run-registered-command execution/request
                   "zen --typo private input | echo must-not-run")]
      (string/includes? (str (:value result)) "Usage: zen") => true
      (string/includes? (str (:value result)) "Configure the zen") => false
      (string/includes? (str result) "private input") => false)))

(fact "ai supports Zen explicitly and through complete automatic discovery"
  (with-redefs [ai/config (constantly settings)
                http/get (fn [url & [options]]
                           (if (string/starts-with? url "https://opencode.ai/")
                             (response options)
                             {:status 200 :body {:object "list"
                                                 :data [{:id "other"}]}}))]
    (let [cache (catalog/new-cache (constantly 1000) (fn [job] (job))
                                   (constantly settings))]
      (catalog/warm! cache settings)
      (catalog/infer-provider cache settings "new-model-arrived-today")
      => "zen")
    (with-redefs [mcp/config (constantly {:servers []})
                  context/messages (fn [_ prompt]
                                     [{:role "user" :content prompt}])
                  ai/complete
                  (fn [provider model _ _]
                    (fact (:name provider) => "zen")
                    (fact model => "fixture-chat")
                    {:result/value "Explicit Zen answer"})]
      (:value (execution/run-registered-command execution/request
                "ai --provider zen --no-tools Say hello"))
      => "Explicit Zen answer")))

(fact "configured paid Zen defaults are not relabeled verified free"
  (let [selected (atom nil)]
    (with-redefs [ai/config (constantly settings)
                  mcp/config (constantly {:servers []})
                  http/get (fn [_ options] (response options))
                  opencode/free-models
                  (fn [& _] (throw (AssertionError. "No free-only selection")))
                  context/messages (fn [_ prompt]
                                     [{:role "user" :content prompt}])
                  ai/complete
                  (fn [p model & _]
                    (reset! selected [p model])
                    {:result/value "Credited answer"})]
      (:value (execution/run-registered-command execution/request "zen Hello"))
      => "Credited answer"
      (second @selected) => "fixture-chat"
      (:ai/verified-free (first @selected)) => nil
      (:value (execution/run-registered-command execution/request
                "ai --provider zen --no-tools Hello")) => "Credited answer"
      (second @selected) => "fixture-chat"
      (:ai/verified-free (first @selected)) => nil)))

(fact "Zen rejection metadata is bounded and never relays vendor prose"
  (opencode/rejection 429 "Free usage limit reached" {"retry-after" "26627"})
  => {:code :zen-free-usage-limit :retry-after-seconds 26627}
  (opencode/rejection 429 {:error {:message "Free usage limit reached"}}
                      {"retry-after" "9999999999999999999"})
  => {:code :zen-free-usage-limit}
  (opencode/rejection 429 (apply str (repeat 17000 "x")) {})
  => {:code :zen-rate-limit}
  (opencode/rejection 403 "secret" {"retry-after" "private"})
  => {:code :zen-access-denied}
  (opencode/rejection 500 "Free usage limit" {}) => nil
  (opencode/rejection-message :unknown "injected text") => nil)

(fact "real Zen free-usage HTTP errors survive as safe actionable rejection"
  (let [posts (atom 0)]
    (with-redefs [ai/config (constantly settings)
                  mcp/config (constantly {:servers []})
                  context/messages (fn [_ prompt]
                                     [{:role "user" :content prompt}])
                  http/get (fn [_ options] (response options))
                  http/post
                  (fn [_ options]
                    (swap! posts inc)
                    (fact (get-in options [:headers "Authorization"])
                          => "Bearer zen-fixture-secret")
                    {:status 429 :headers {"retry-after" "26627"}
                     :body (str "Free usage limit reached. OpenCode "
                                "zen-fixture-secret private vendor text")})]
      (let [result (execution/run-registered-command execution/request
                     "zen why tho | echo must-not-run")]
        @posts => 1
        (string/includes? (str (:value result)) "free-usage limit") => true
        (string/includes? (str (:value result)) "26627 seconds") => true
        (string/includes? (str result) "zen-fixture-secret") => false
        (string/includes? (str result) "private vendor text") => false
        (string/includes? (str (:value result)) "must-not-run") => false
        (get-in result [:data :unknownOutcome]) => false))))

(fact "known Zen 429 rejection is not mistaken for missing configuration"
  (with-redefs [ai/config (constantly settings)
                mcp/config (constantly {:servers []})
                context/messages (fn [_ prompt]
                                   [{:role "user" :content prompt}])
                http/get (fn [_ options] (response options))
                ai/complete (fn [& _]
                              (throw (ex-info "private vendor text"
                                       {:ai/diagnostic {:status 429}})))]
    (let [result (execution/run-registered-command execution/request "zen Hello")]
      (string/includes? (str (:value result)) "HTTP 429") => true
      (string/includes? (str result) "private vendor text") => false
      (get-in result [:data :unknownOutcome]) => false)))

(fact "Zen failure is sanitized, never retried, and stops downstream commands"
  (let [calls (atom 0)]
    (with-redefs [ai/config (constantly settings)
                  mcp/config (constantly {:servers []})
                  context/messages (fn [_ prompt]
                                     [{:role "user" :content prompt}])
                  http/get (fn [_ options] (response options))
                  ai/complete
                  (fn [& _]
                    (swap! calls inc)
                    (throw (ex-info "zen-fixture-secret private input" {})))]
      (let [result (execution/run-registered-command execution/request
                     "zen private input | echo must-not-run")]
        @calls => 1
        (get-in result [:data :isError]) => true
        (get-in result [:data :unknownOutcome]) => true
        (string/includes? (str (:value result)) "must-not-run") => false
        (string/includes? (str result) "zen-fixture-secret") => false
        (string/includes? (str (:value result)) "private input") => false))))


(fact "literal Zen explicit and default asks establish the same finite official source before credential and catalog IO"
  (doseq [explicit? [true false]]
    (let [file (java.io.File/createTempFile "literal-zen-" ".key")
          observations (atom []) sends (atom [])
          read-bytes cloudflare/read-bytes
          provider (-> zen (dissoc :key) (assoc :key-file (.getAbsolutePath file)))
          observe! (fn [kind]
                     (swap! observations conj {:kind kind :context (origin/capability? origin/*context*)
                                               :family (:family-id source/*request*)
                                               :limit (some-> source/*request* :budget deref :limit)
                                               :closed? (some-> source/*request* :budget deref :closed?)
                                               :user (get-in source/*event* [:user :id])}))]
      (spit file "literal-zen-synthetic")
      (try
        (with-redefs [ai/config (constantly {:providers [provider]})
                      mcp/config (constantly {:servers []})
                      context/messages (fn [_ prompt] [{:role "user" :content prompt}])
                      cloudflare/read-bytes (fn [& args]
                                                ;; The two-argument entry delegates to the physical reader.
                                                (when (= 3 (count args)) (observe! :credential))
                                                (apply read-bytes args))
                      http/get (fn [_ options] (observe! :protocol) (response options))
                      http/post (fn [_ options]
                                  (swap! sends conj {:form (:form-params options)
                                                    :family (:family-id source/*request*)
                                                    :used (:used @(:budget source/*request*))})
                                  {:status 200 :body {:choices [{:message {:role "assistant" :content "Literal Zen answer"}}]}})]
          (:value (execution/run-registered-command execution/request
                    (str "zen " (when explicit? "--model fixture-chat ") "--max-output-tokens 91 hello")))
          => "Literal Zen answer")
        (count @sends) => 1
        (get-in @sends [0 :form :max_tokens]) => 91
        (get-in @sends [0 :used]) => 1
        (every? #(and (:context %) (= "U1" (:user %)) (= 20 (:limit %))
                       (false? (:closed? %)) (= (get-in @sends [0 :family]) (:family %))) @observations) => true
        (frequencies (map :kind @observations)) => {:credential 1 :protocol 1}
        (finally (.delete file))))))
