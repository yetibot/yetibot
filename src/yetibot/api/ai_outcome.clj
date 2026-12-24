(ns yetibot.api.ai-outcome
  "Closed wire-success/output-failure metadata. Never retains response text."
  (:require [clojure.string :as string]
            [yetibot.api.ai-diagnostics :as diagnostics]
            [yetibot.api.opencode :as opencode]
            [yetibot.core.util.ai-usage :as usage]
            [yetibot.util.ai-cost :as cost]))

(defn- google-finish [body]
  (get-in body [:candidates 0 :finishReason]))

(defn google-envelope?
  "A recognizable GenerateContent response, not an arbitrary HTTP 200 body."
  [body]
  (and (map? body)
       (or (sequential? (:candidates body))
           (map? (:promptFeedback body))
           (map? (:usageMetadata body)))))

(def messages
  {:output-limit
   (str "The provider reached its output limit. No complete answer was returned. "
        "Reasoning may consume the same generation budget. The request was "
        "consumed; it was not retried and the budget was not increased.")
   :no-answer
   (str "The provider returned no usable text answer. The response was received; "
        "the consumed request was not retried.")
   :unsupported-output
   (str "The provider returned unsupported output. No usable answer was returned; "
        "the consumed request was not retried.")
   :incomplete-output
   (str "The provider returned an incomplete response. No complete answer was "
        "returned; the consumed request was not retried.")})

(defn details [provider model body options]
  (let [response? (= "responses" (:api provider))
        google? (opencode/generate-content? provider)
        finish (if google? (google-finish body)
                 (get-in body [:choices 0 :finish_reason]))
        status (:status body)
        text? #(and (string? %) (not (string/blank? %)))
        present? (cond
                   response?
                   (->> (:output body) (filter #(= "message" (:type %)))
                        (mapcat :content) (filter #(= "output_text" (:type %)))
                        (some #(text? (:text %))))
                   google? (text? (opencode/google-text body))
                   :else (text? (get-in body [:choices 0 :message :content])))
        counters (cost/tokens body)]
    (merge
      (select-keys
        (diagnostics/context provider
          (cond response? "/responses" google? ":generateContent"
                :else "/chat/completions")
          {:model model} (::diagnostics/stage options :initial))
        [:provider :model :endpoint :stage])
      {:finish (get (if google?
                      {"STOP" :stop "MAX_TOKENS" :length
                       "SAFETY" :content-filter "RECITATION" :content-filter
                       "BLOCKLIST" :content-filter
                       "PROHIBITED_CONTENT" :content-filter
                       "SPII" :content-filter}
                      {"length" :length "stop" :stop "tool_calls" :tool-calls
                       "content_filter" :content-filter})
                    finish (if (nil? finish) :missing :other))
       :status (get {"completed" :completed "incomplete" :incomplete
                     "failed" :failed} status :other)
       :text-present (boolean present?)}
      (when (and (integer? (:max-output-tokens options))
                 (<= 1 (:max-output-tokens options) 262144))
        {:output-cap (:max-output-tokens options)})
      (into {}
            (keep (fn [[source target]]
                    (let [n (get counters source)]
                      (when (usage/counter? n) [target n]))))
            [[:input_tokens :input_count] [:output_tokens :output_count]
             [:reasoning_tokens :thinking_count]]))))

(defn fail! [code provider model body options]
  (let [record (assoc (details provider model body options) :output-error code)]
    (diagnostics/emit! (assoc record :phase :output))
    (throw (ex-info (get messages code)
                    {:ai/error true :ai/output-error code
                     :ai/response record :ai/cost (cost/turn provider model body)}))))

(defn invalid!
  "A malformed successful payload is not proof of a terminal provider
   outcome. Preserve its receipt without replaying it."
  [provider model body options]
  (let [record (details provider model body options)]
    (diagnostics/emit! (assoc record :failure :invalid-output))
    (throw (ex-info "The AI provider returned an invalid text response."
                    {:ai/error true :ai/response record
                     :ai/cost (cost/turn provider model body)}))))

(defn check! [provider model body options]
  (cond
    (and (opencode/generate-content? provider) (not (google-envelope? body)))
    (invalid! provider model body options)
    (or (= "length" (get-in body [:choices 0 :finish_reason]))
        (and (= "incomplete" (:status body))
             (= "max_output_tokens" (get-in body [:incomplete_details :reason])))
        (and (opencode/generate-content? provider)
             (= "MAX_TOKENS" (google-finish body))))
    (fail! :output-limit provider model body options)
    (and (= "responses" (:api provider))
         (contains? #{"incomplete" "failed"} (:status body)))
    (fail! :incomplete-output provider model body options)
    ;; A blocked prompt has no answer. Any other non-STOP finish (SAFETY,
    ;; RECITATION, BLOCKLIST, ...) never returns partial text as success.
    (and (opencode/generate-content? provider)
         (some? (get-in body [:promptFeedback :blockReason])))
    (fail! :no-answer provider model body options)
    ;; A missing finishReason is only an answerless response (no candidates);
    ;; a candidate without one never returns partial text as complete.
    (and (opencode/generate-content? provider)
         (not (or (= "STOP" (google-finish body))
                  (and (nil? (google-finish body))
                       (let [candidates (:candidates body)]
                         (or (nil? candidates)
                             (and (sequential? candidates)
                                  (empty? candidates))))))))
    (fail! :incomplete-output provider model body options)
    :else
    (diagnostics/emit-response! (assoc (details provider model body options)
                                      :phase :response))))
