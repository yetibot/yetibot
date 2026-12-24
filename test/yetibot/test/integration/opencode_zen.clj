(ns yetibot.test.integration.opencode-zen
  (:require [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.string :as string]
            [midje.sweet :refer [fact facts =>]]
            [yetibot.api.ai :as ai]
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

(fact "Google-native-only Zen models report unsupported text APIs, not missing configuration"
  (let [posts (atom 0)
        google {:id "gemini-4-neon" :type "chat"
                :modalities {:input ["text"] :output ["text"]}
                :limit {:context 1048576 :output 65536}
                :api {:generate-content {} :interactions {}}}]
    (with-redefs [ai/config (constantly settings)
                  mcp/config (constantly {:servers []})
                  http/get (fn [& _] {:status 200 :body {:data [google]}})
                  context/messages (fn [& _] (throw (AssertionError. "No context read")))
                  http/post (fn [& _] (swap! posts inc))]
      (let [[result error] (command-with-error
                             "zen --model gemini-4-neon private input | echo must-not-run")
            text (str (:value result))]
        @posts => 0
        (get-in result [:data :isError]) => true
        (get-in result [:data :unknownOutcome]) => false
        (:code error) => "model-ineligible"
        (string/includes? text "Chat Completions or Responses") => true
        (string/includes? text "No inference request was sent") => true
        (string/includes? text "Configure the zen") => false
        (string/includes? (str result) "private input") => false
        (string/includes? text "must-not-run") => false))))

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
