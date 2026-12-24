(ns yetibot.commands.zen
  "OpenCode Zen discovery and bounded, single-hop text inference."
  (:require [yetibot.api.ai :as api]
            [yetibot.api.mcp :as mcp]
            [yetibot.api.ai-diagnostics :as diagnostics]
            [yetibot.api.opencode :as opencode]
            [yetibot.commands.ai :as ai]
            [yetibot.core.hooks :refer [cmd-hook]]
            [yetibot.models.ai-model-tools :as models]
            [yetibot.models.ai-context :as context]
            [yetibot.models.ai-inspection :as inspection]
            [yetibot.models.ai-progress :as progress]
            [yetibot.models.ai-tool-trace :as trace]
            [yetibot.models.ai-tool-policy :as policy]
            [yetibot.util.ai-status :as status]
            [yetibot.util.ai-public :as public-result]
            [yetibot.util.ai-limits :as limits]
            [yetibot.util.ai-execution :as execution]
            [yetibot.models.ai-toolsets :as toolsets]))

(def usage
  (str "Usage: zen [--model <model>] [--toolset <name>] "
       "[--max-output-tokens <1..262144>] <prompt>\n"
       "zen models # discover available OpenCode Zen models"))

(defn usage-cmd
  "zen # show OpenCode Zen usage without making an inference request"
  [_] usage)

(defn- failure
  ([args unknown?] (failure args unknown? nil))
  ([args unknown? code] (failure args unknown? code nil))
  ([args unknown? code retry-seconds]
   (failure args unknown? code retry-seconds nil))
  ([args unknown? code retry-seconds fields]
   ;; Never reflect exception/provider prose, prompts, or credential-bearing IDs.
   (when-let [skip (:skip-next-n args)]
     (reset! skip (count (:next-cmds args))))
   (let [code (when (contains? progress/failure-labels code) code)
         http-status (diagnostics/status (:http_status fields))
         details (cond-> (merge (diagnostics/safe-error-fields fields)
                               {:provider "zen" :code (or code :unavailable)
                                :unknownOutcome (boolean unknown?)})
                   (integer? http-status) (assoc :http_status http-status))
         rejection (opencode/rejection-message code retry-seconds)
         message
         (cond
           unknown?
           (str "OpenCode Zen outcome could not be confirmed; "
                "do not repeat this paid request.")
           (= code :model-ineligible)
           (str "OpenCode Zen cannot use the selected model for text chat. "
                "This adapter requires an advertised Chat Completions, Responses, "
                "or Google GenerateContent API. No inference request was sent.")
           (= code :conversation-unavailable)
           "Could not read the conversation. No prompt was sent to the AI provider."
           (= code :invalid-arguments) usage
           rejection rejection
           (integer? http-status)
           (str "OpenCode Zen request failed (HTTP " http-status "). "
                (trace/failure-reason details {}) " Not retried.")
           (get progress/failure-labels code)
           (str "OpenCode Zen request failed: " (get progress/failure-labels code) ".")
           :else
           (str "OpenCode Zen request failed; a specific cause was not retained. "
                "Not retried."))]
     (public-result/reviewed
       {:result/value message
        :result/data {:isError true :unknownOutcome (boolean unknown?)
                      :error message}
        :result/public-error details}))))

(defn- exception-failure [args e]
  (let [data (ex-data e)
        diagnostic (:ai/diagnostic data)]
    (failure args false (:ai/error-code data) nil
             (assoc (diagnostics/safe-error-fields diagnostic)
                    :http_status (:status diagnostic)))))

(defn- provider! []
  (let [provider (api/provider (api/config) "zen")]
    (when-not (opencode/provider? provider)
      (api/fail "Configure the OpenCode Zen provider first." :configuration-unavailable))
    provider))

(defn models-cmd
  "zen models # discover all advertised OpenCode Zen model IDs"
  {:yb/cat #{:ai}}
  [{[_ options] :match :as args}]
  (try
    (when (and options (re-find #"\S" options))
      (api/fail "Usage: zen models" :invalid-arguments))
    (let [models (api/models (provider!))]
      (let [data {:provider "zen"
                  :models (mapv #(hash-map :id %) models)}]
        (inspection/reviewed
          {:result/value models :result/data data
           :result/collection-path [:models]}
          (:models data))))
    (catch Exception e
      (if (and execution/*request* (= :policy-denied (:ai/error-code (ex-data e))))
        (throw e)
        (exception-failure args e)))))

(defn- ask-prompt [{:keys [chat-source continuation-route] :as args} options]
  (try
    (let [_ (when execution/*command-capture* (execution/charge!))
          started (System/nanoTime)
          _ (when (or (:provider options) (:max-tool-calls options)
                      (:no-tools options))
              (api/fail usage :invalid-arguments))
          provider (provider!)
          _ (when-not (or (opencode/configured-key? (:key provider))
                          (:key-file provider))
              (api/fail "Configure the Zen API key first." :credentials-unavailable))
          config (merge (toolsets/select (mcp/config) (execution/inherited-toolset (:toolset options)))
                        (limits/effective options))
          _ (when continuation-route
              (execution/ensure-followup! continuation-route provider)
              (policy/authorize! (:toolset config) (policy/actor args)
                                 provider (:model continuation-route)))
          provider (if continuation-route
                     (execution/revalidate-free-followup!
                       continuation-route provider) provider)
          result (models/chat!
                   config
                   (cond-> {"action" "ask" "provider" "zen"
                            "prompt" (:prompt options)
                            "max_output_tokens" (:max-output-tokens config)}
                     (:model options) (assoc "model" (:model options)))
                   chat-source
                   #(let [messages (context/messages args (:prompt options))]
                      (when continuation-route
                        (execution/ensure-followup!
                          continuation-route provider))
                      messages))
          data (:structuredContent result)]
      (if (:isError result)
        (or (ai/native-output-failure args result)
            (failure args (:unknownOutcome result) (:error-code result)
                     (:retry-after-seconds result) (:structuredContent result)))
        (let [provider (cond-> provider
                         (and (not (:model options))
                              (or (nil? (:model provider))
                                  (:ai/free-default provider)))
                         (assoc :ai/verified-free true))
              prepared {:provider provider :model (:model data)
                        :actor (policy/actor args) :no-tools true
                        :toolset (get-in config [:toolset :name])
                        :max-output-tokens (:max-output-tokens config)
                        :caption? (empty? (:next-cmds args))}]
          (execution/remember-answer! "zen" prepared
            (status/caption prepared
              (ai/native-text-result result)
              (/ (- (System/nanoTime) started) 1000000.0))))))
    (catch Exception e (exception-failure args e))))

(defn prompt-cmd
  "zen <prompt> # ask the configured or automatic verified-free Zen default
   zen --model <id> <prompt> # explicitly select a Zen model, possibly paid
   zen --toolset <name> <prompt> # apply configured provider/model policy
   zen --max-output-tokens <1..262144> <prompt> # override generation budget"
  {:yb/cat #{:ai}}
  [{:keys [match] :as args}]
  (try (ask-prompt args (ai/parse-prompt match usage))
       (catch Exception _ (failure args false :invalid-arguments))))

(defmethod execution/run-followup "zen" [route args]
  (ask-prompt (assoc args :continuation-route route)
              (merge (select-keys route [:toolset :max-output-tokens])
                     {:model (:model route) :prompt (:match args)})))

(cmd-hook #"zen"
  #"^\s*$" usage-cmd
  #"(?s)^models(?:\s+(.*))?$" models-cmd
  #"(?s)^.+$" prompt-cmd)
