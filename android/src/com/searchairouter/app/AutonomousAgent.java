package com.searchairouter.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REAL AI Multi-Sub-Agent Engine (Zero Paid APIs / Zero Wikipedia Pretending to Be AI):
 *
 *  Phase 0 — Planner Sub-Agent:
 *      Asks the AI Brain to decompose the goal, decide whether web facts are needed
 *      (e.g., places like Kapurthala), detect if it's a playable game/HTML app ("code_html"),
 *      and build a concrete step plan.
 *
 *  Phase 1 — Fact Grounding Worker (Separate from AI!):
 *      ONLY runs if Planner requests facts (needs_facts=true). Queries DuckDuckGo IA,
 *      Wikipedia (EN/HI auto-detect), and DDG Lite to supply <VERIFIED_FACTS>.
 *
 *  Phase 2 — Executor + Self-Prompting Loop (Fixed Cap or Unlimited ∞):
 *      Each turn asks the AI Brain to produce JSON:
 *        { "status": "continue"|"done", "thought": "...", "result": "...",
 *          "artifact_html": "...optional runnable HTML5...",
 *          "next_step_prompt": "...AI decides the next prompt itself..." }
 *      If all AI providers hit free-tier cooldown (HTTP 503 + Retry-After), pauses with a
 *      live countdown and automatically resumes instead of falling back to Wikipedia!
 */
public final class AutonomousAgent {
    public interface Listener {
        void onStatus(String status, boolean isWaiting, boolean isError);
        void onPlanReady(String goal, String outputType, List<String> planTitles, String verifiedFactsPreview);
        void onStepDone(int step, String maxLabel, String provider, String promptUsed, String thought, String result, boolean hasHtml);
        void onHtmlArtifact(String htmlCode);
        void onComplete(String finalReport, int totalSteps, String finalHtml);
        void onError(String message);
    }

    private static final int UNLIMITED_SAFETY_CAP = 25;
    private static final Pattern HTML_FENCE_RE = Pattern.compile("```(?:html|HTML)\\s*\\n?(.*?)\\n?```", Pattern.DOTALL);
    private static final Pattern FULL_HTML_RE = Pattern.compile("(<(?:!DOCTYPE\\s+html|html)[\\s\\S]*?</html>)", Pattern.CASE_INSENSITIVE);

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    public boolean isRunning() {
        return running.get();
    }

    public void stop() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
        }
    }

    /**
     * @param maxSteps 0 = Unlimited (runs until AI returns status="done" or user taps Stop)
     */
    public void start(String rawGoal, int maxSteps, boolean alwaysGroundFacts, Listener listener) {
        if (running.getAndSet(true)) return;
        final String userGoal = rawGoal == null ? "" : rawGoal.trim();
        final boolean unlimited = maxSteps <= 0;
        final int effectiveCap = unlimited ? UNLIMITED_SAFETY_CAP : Math.max(1, maxSteps);
        final String maxLabel = unlimited ? "∞" : String.valueOf(effectiveCap);

        worker = new Thread(() -> {
            String latestHtml = "";
            List<StepRecord> history = new ArrayList<>();
            try {
                if (userGoal.isEmpty()) {
                    listener.onError("Please enter a goal for the AI Agent.");
                    return;
                }

                // === PHASE 0: PLANNER SUB-AGENT ===
                listener.onStatus("🧠 Planner Sub-Agent: creating plan & goal...", false, false);
                String plannerPrompt =
                        "You are the PLANNER Sub-Agent in an autonomous AI system.\n"
                        + "User request: " + userGoal + "\n\n"
                        + "Analyze carefully and reply EXCLUSIVELY with ONE valid raw JSON object (no markdown fences):\n"
                        + "{\n"
                        + "  \"goal\": \"<clear refined goal>\",\n"
                        + "  \"output_type\": \"code_html\" | \"research\" | \"general\",\n"
                        + "  \"needs_facts\": true | false,\n"
                        + "  \"fact_queries\": [\"<exact search query if factual lookup is needed>\"],\n"
                        + "  \"steps\": [\n"
                        + "    {\"title\": \"<short step title>\", \"prompt\": \"<specific task prompt for the AI executor>\"}\n"
                        + "  ]\n"
                        + "}\n"
                        + "Rules:\n"
                        + "- Use output_type=\"code_html\" whenever the user asks to build a game, app, calculator, webpage, or interactive UI (produce a single self-contained HTML5+CSS+JS file).\n"
                        + "- Set needs_facts=true for real-world places, people, history, or factual questions (e.g. Kapurthala, India).\n"
                        + "- Create 2 to 5 crisp logical steps.";

                AiCallResult planRes = callAiWithCooldownWait(plannerPrompt, listener, "Planner");
                if (!running.get()) return;
                if (!planRes.ok) {
                    listener.onError("Planner Sub-Agent failed: " + planRes.errorMessage);
                    return;
                }

                JSONObject planJson = ResponseParser.extractJsonObject(planRes.text);
                String refinedGoal = userGoal;
                String outputType = looksLikeHtmlTask(userGoal) ? "code_html" : "general";
                boolean needsFacts = alwaysGroundFacts || looksFactual(userGoal);
                List<String> factQueries = new ArrayList<>();
                List<String> planTitles = new ArrayList<>();
                List<String> planPrompts = new ArrayList<>();

                if (planJson != null) {
                    refinedGoal = planJson.optString("goal", userGoal).trim();
                    if (refinedGoal.isEmpty()) refinedGoal = userGoal;
                    String ot = planJson.optString("output_type", "").trim();
                    if ("code_html".equals(ot) || "research".equals(ot) || "general".equals(ot)) {
                        outputType = ot;
                    }
                    if (planJson.optBoolean("needs_facts", false)) needsFacts = true;
                    JSONArray fq = planJson.optJSONArray("fact_queries");
                    if (fq != null) {
                        for (int i = 0; i < Math.min(2, fq.length()); i++) {
                            String q = fq.optString(i, "").trim();
                            if (!q.isEmpty()) factQueries.add(q);
                        }
                    }
                    JSONArray stepsArr = planJson.optJSONArray("steps");
                    if (stepsArr != null) {
                        for (int i = 0; i < stepsArr.length(); i++) {
                            JSONObject s = stepsArr.optJSONObject(i);
                            if (s == null) continue;
                            String t = s.optString("title", "Step " + (i + 1)).trim();
                            String p = s.optString("prompt", "").trim();
                            if (!p.isEmpty()) {
                                planTitles.add(t);
                                planPrompts.add(p);
                            }
                        }
                    }
                }

                if (planTitles.isEmpty()) {
                    planTitles.add("Execute primary task");
                    planPrompts.add(userGoal);
                }
                if (needsFacts && factQueries.isEmpty()) {
                    factQueries.add(userGoal);
                }

                // === PHASE 1: OPTIONAL FACT GROUNDING WORKER (NOT AI!) ===
                String verifiedFacts = "";
                if (needsFacts && !"code_html".equals(outputType)) {
                    listener.onStatus("📚 Fact Worker: checking DuckDuckGo & Wikipedia...", false, false);
                    StringBuilder factSb = new StringBuilder();
                    for (String q : factQueries) {
                        if (!running.get()) return;
                        List<HttpSearchProviders.FactLookupService.FactResult> found =
                                HttpSearchProviders.FactLookupService.lookup(q);
                        String formatted = HttpSearchProviders.FactLookupService.formatForPrompt(found);
                        if (!formatted.isEmpty()) {
                            if (factSb.length() > 0) factSb.append("\n\n");
                            factSb.append(formatted);
                        }
                    }
                    verifiedFacts = factSb.toString().trim();
                }

                listener.onPlanReady(refinedGoal, outputType, planTitles, verifiedFacts);

                // === PHASE 2: EXECUTOR + SMART SELF-PROMPTING LOOP ===
                String currentTaskPrompt = planPrompts.get(0);
                for (int step = 1; step <= effectiveCap && running.get(); step++) {
                    listener.onStatus("⚙️ Step " + step + "/" + maxLabel + ": AI executing & planning next prompt...", false, false);

                    String execPrompt = buildExecutorPrompt(
                            refinedGoal, outputType, planTitles, verifiedFacts, history, latestHtml, currentTaskPrompt, step, maxLabel);

                    AiCallResult stepRes = callAiWithCooldownWait(execPrompt, listener, "Step " + step);
                    if (!running.get()) break;
                    if (!stepRes.ok) {
                        listener.onStatus("Step " + step + " error: " + stepRes.errorMessage, false, true);
                        if (history.isEmpty()) {
                            listener.onError("Executor failed: " + stepRes.errorMessage);
                            return;
                        }
                        break;
                    }

                    JSONObject stepJson = ResponseParser.extractJsonObject(stepRes.text);
                    String status = "done";
                    String thought = "";
                    String resultText = stepRes.text.trim();
                    String nextPrompt = "";
                    String htmlCandidate = "";

                    if (stepJson != null) {
                        status = stepJson.optString("status", "continue").trim().toLowerCase(Locale.US);
                        thought = stepJson.optString("thought", "").trim();
                        if (stepJson.has("result") && !stepJson.isNull("result")) {
                            resultText = stepJson.optString("result", "").trim();
                        }
                        if (stepJson.has("artifact_html") && !stepJson.isNull("artifact_html")) {
                            htmlCandidate = stepJson.optString("artifact_html", "").trim();
                        }
                        if (stepJson.has("next_step_prompt") && !stepJson.isNull("next_step_prompt")) {
                            nextPrompt = stepJson.optString("next_step_prompt", "").trim();
                        }
                    } else if (step < planPrompts.size()) {
                        status = "continue";
                    }

                    // Fallback HTML detector in case AI emitted raw HTML or fenced ```html``` block
                    if (htmlCandidate.isEmpty()) {
                        htmlCandidate = extractHtmlFallback(stepRes.text);
                        if (htmlCandidate.isEmpty()) {
                            htmlCandidate = extractHtmlFallback(resultText);
                        }
                    }
                    if (!htmlCandidate.isEmpty() && htmlCandidate.toLowerCase(Locale.US).contains("<html")) {
                        latestHtml = htmlCandidate;
                        listener.onHtmlArtifact(latestHtml);
                    } else if (!htmlCandidate.isEmpty() && htmlCandidate.toLowerCase(Locale.US).contains("<canvas")) {
                        latestHtml = wrapBodyHtml(refinedGoal, htmlCandidate);
                        listener.onHtmlArtifact(latestHtml);
                    }

                    if (resultText.isEmpty()) {
                        resultText = !latestHtml.isEmpty()
                                ? "Generated runnable HTML5 app/game (" + latestHtml.length() + " chars). Tap 'Play / Preview Game' to open!"
                                : "(Completed step)";
                    }

                    history.add(new StepRecord(step, stepRes.provider, currentTaskPrompt, thought, resultText));
                    listener.onStepDone(step, maxLabel, stepRes.provider, currentTaskPrompt, thought, resultText, !latestHtml.isEmpty());

                    if ("done".equals(status)) {
                        // Extra safeguard for game/code goals: ensure we actually have runnable HTML before stopping
                        if ("code_html".equals(outputType) && latestHtml.isEmpty() && step < effectiveCap) {
                            currentTaskPrompt = "Produce the COMPLETE single-file playable HTML5 document (<!DOCTYPE html>...</html>) with inline CSS and JavaScript in artifact_html so it runs immediately in Android WebView.";
                            continue;
                        }
                        break;
                    }

                    // Decide next prompt: prefer AI-generated next_step_prompt, else next planned step
                    if (!nextPrompt.isEmpty()) {
                        currentTaskPrompt = nextPrompt;
                    } else if (step < planPrompts.size()) {
                        currentTaskPrompt = planPrompts.get(step);
                    } else if ("code_html".equals(outputType) && latestHtml.isEmpty()) {
                        currentTaskPrompt = "Now output the complete, playable single-file HTML5+CSS+JS code in artifact_html and mark status=\"done\" when ready.";
                    } else {
                        break;
                    }
                }

                String finalReport = synthesizeFinalReport(refinedGoal, outputType, history, !latestHtml.isEmpty(), !running.get());
                listener.onComplete(finalReport, history.size(), latestHtml);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                String stoppedReport = synthesizeFinalReport(userGoal, "general", history, !latestHtml.isEmpty(), true);
                listener.onComplete(stoppedReport, history.size(), latestHtml);
            } catch (Exception e) {
                listener.onError("Agent error: " + e.getMessage());
            } finally {
                running.set(false);
            }
        });
        worker.start();
    }

    private String buildExecutorPrompt(
            String goal,
            String outputType,
            List<String> planTitles,
            String verifiedFacts,
            List<StepRecord> history,
            String latestHtml,
            String currentTask,
            int step,
            String maxLabel
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an Autonomous AI EXECUTOR Sub-Agent (Step ").append(step).append(" of ").append(maxLabel).append(").\n");
        sb.append("<GOAL>\n").append(goal).append("\n</GOAL>\n");
        sb.append("<OUTPUT_TYPE>").append(outputType).append("</OUTPUT_TYPE>\n");

        if (!planTitles.isEmpty()) {
            sb.append("<PLAN>\n");
            for (int i = 0; i < planTitles.size(); i++) {
                sb.append(i + 1).append(". ").append(planTitles.get(i)).append("\n");
            }
            sb.append("</PLAN>\n");
        }

        if (!verifiedFacts.isEmpty()) {
            String trimmedFacts = verifiedFacts.length() > 1800 ? verifiedFacts.substring(0, 1800) : verifiedFacts;
            sb.append("<VERIFIED_FACTS>\n").append(trimmedFacts).append("\n</VERIFIED_FACTS>\n");
        }

        if (!history.isEmpty()) {
            sb.append("<COMPLETED_STEPS>\n");
            int start = Math.max(0, history.size() - 3);
            for (int i = start; i < history.size(); i++) {
                StepRecord r = history.get(i);
                String shortRes = r.result.replace('\n', ' ');
                if (shortRes.length() > 280) shortRes = shortRes.substring(0, 280) + "...";
                sb.append("Step ").append(r.step).append(": ").append(shortRes).append("\n");
            }
            sb.append("</COMPLETED_STEPS>\n");
        }

        if (!latestHtml.isEmpty()) {
            String codeSnippet = latestHtml.length() > 2200
                    ? latestHtml.substring(0, 2200) + "\n...[truncated]..."
                    : latestHtml;
            sb.append("<CURRENT_HTML_ARTIFACT>\n").append(codeSnippet).append("\n</CURRENT_HTML_ARTIFACT>\n");
        }

        sb.append("<CURRENT_TASK>\n").append(currentTask).append("\n</CURRENT_TASK>\n\n");
        sb.append("STRICT OUTPUT RULES:\n");
        sb.append("Reply EXCLUSIVELY with ONE valid raw JSON object (no markdown fences before/after):\n");
        sb.append("{\n");
        sb.append("  \"status\": \"continue\" | \"done\",\n");
        sb.append("  \"thought\": \"<brief reasoning about progress>\",\n");
        sb.append("  \"result\": \"<clear human-readable result of this step; answer in the user's language>\",\n");
        if ("code_html".equals(outputType)) {
            sb.append("  \"artifact_html\": \"<COMPLETE runnable single-file HTML5 document <!DOCTYPE html>...</html> with mobile touch controls & inline CSS/JS when ready/updated, or empty string>\",\n");
        }
        sb.append("  \"next_step_prompt\": \"<the EXACT next prompt to run if status=continue, or empty string if done>\"\n");
        sb.append("}\n");
        if ("code_html".equals(outputType)) {
            sb.append("IMPORTANT: For games/apps, ALWAYS include touch/button controls so the user can play on an Android phone! When you have built and reviewed the full playable HTML5 game/app, set status=\"done\".\n");
        } else if (!verifiedFacts.isEmpty()) {
            sb.append("IMPORTANT: Ground your answer strictly on <VERIFIED_FACTS> for real-world facts (do NOT invent locations or facts!).\n");
        }
        return sb.toString();
    }

    /**
     * Calls the local AI router; if all REAL AI providers are on free-tier cooldown
     * (HTTP 503 + Retry-After), waits with a live countdown and retries cleanly.
     */
    private AiCallResult callAiWithCooldownWait(String prompt, Listener listener, String phase)
            throws InterruptedException {
        int retries = 0;
        while (running.get() && retries < 8) {
            AiCallResult res = callLocalAiRouter(prompt);
            if (res.ok) return res;

            if (res.httpCode == 503 && res.retryAfterSeconds > 0 && retries < 7) {
                int waitSec = Math.min(90, Math.max(2, res.retryAfterSeconds));
                for (int rem = waitSec; rem > 0 && running.get(); rem--) {
                    listener.onStatus("⏳ " + phase + ": AI cooldown — auto-resuming in " + rem + "s...", true, false);
                    Thread.sleep(1000);
                }
                retries++;
                continue;
            }
            return res;
        }
        return new AiCallResult(false, 0, 0, "stopped", "Stopped while waiting for AI.");
    }

    private AiCallResult callLocalAiRouter(String prompt) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:8000/v1/chat/completions");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(65000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer local-none");

            JSONObject body = new JSONObject()
                    .put("model", "auto")
                    .put("messages", new JSONArray().put(new JSONObject()
                            .put("role", "user").put("content", prompt)));
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            int retryAfter = 0;
            String raHeader = conn.getHeaderField("Retry-After");
            if (raHeader != null) {
                try {
                    retryAfter = Integer.parseInt(raHeader.trim());
                } catch (NumberFormatException ignored) {}
            }

            BufferedReader br = new BufferedReader(new InputStreamReader(
                    code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            String raw = sb.toString();

            if (code == 200) {
                JSONObject obj = new JSONObject(raw);
                String model = obj.optString("model", "auto");
                JSONArray choices = obj.optJSONArray("choices");
                String content = "";
                if (choices != null && choices.length() > 0) {
                    JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
                    if (msg != null && !msg.isNull("content")) {
                        content = msg.optString("content", "").trim();
                    }
                }
                return new AiCallResult(true, 200, 0, model, content);
            }
            String errMsg = raw;
            try {
                JSONObject errObj = new JSONObject(raw);
                if (errObj.has("error")) {
                    errMsg = errObj.getJSONObject("error").optString("message", raw);
                }
            } catch (Exception ignored) {}
            return new AiCallResult(false, code, retryAfter, "HTTP " + code, errMsg);
        } catch (Exception e) {
            return new AiCallResult(false, 0, 0, "error", e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean looksLikeHtmlTask(String goal) {
        String low = goal.toLowerCase(Locale.US);
        return low.contains("game") || low.contains("गेम") || low.contains("html")
                || low.contains("app") || low.contains("calculator") || low.contains("webpage")
                || low.contains("snake") || low.contains("tic tac") || low.contains("flappy")
                || low.contains("tetris") || low.contains("website");
    }

    private static boolean looksFactual(String goal) {
        String low = goal.toLowerCase(Locale.US);
        return low.contains("what is") || low.contains("where is") || low.contains("who is")
                || low.contains("about ") || low.contains("history") || low.contains("capital")
                || low.contains("कहां") || low.contains("कौन") || low.contains("क्या है")
                || goal.trim().split("\\s+").length <= 3;
    }

    private static String extractHtmlFallback(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher fm = HTML_FENCE_RE.matcher(text);
        if (fm.find()) return fm.group(1).trim();
        Matcher hm = FULL_HTML_RE.matcher(text);
        if (hm.find()) return hm.group(1).trim();
        return "";
    }

    private static String wrapBodyHtml(String title, String body) {
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>" + title.replace("<", "") + "</title></head>"
                + "<body style='margin:0;background:#0f172a;color:#fff;font-family:sans-serif;'>"
                + body + "</body></html>";
    }

    private static String synthesizeFinalReport(
            String goal, String outputType, List<StepRecord> history, boolean hasHtml, boolean stoppedEarly
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(stoppedEarly ? "⏹ Agent Stopped\n" : "✅ Goal Completed\n");
        sb.append("Goal: ").append(goal).append("\n");
        sb.append("Mode: ").append(outputType).append(" • Steps: ").append(history.size()).append("\n");
        if (hasHtml) {
            sb.append("🎮 Playable HTML5 artifact ready! Tap 'Play / Preview Game' below.\n");
        }
        sb.append("\n");
        if (!history.isEmpty()) {
            StepRecord last = history.get(history.size() - 1);
            sb.append("Final Result (via ").append(last.provider).append("):\n").append(last.result).append("\n");
        }
        return sb.toString().trim();
    }

    private static final class AiCallResult {
        final boolean ok;
        final int httpCode;
        final int retryAfterSeconds;
        final String provider;
        final String text;
        final String errorMessage;

        AiCallResult(boolean ok, int httpCode, int retryAfterSeconds, String provider, String payload) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.retryAfterSeconds = retryAfterSeconds;
            this.provider = provider;
            this.text = ok ? payload : "";
            this.errorMessage = ok ? "" : payload;
        }
    }

    private static final class StepRecord {
        final int step;
        final String provider;
        final String prompt;
        final String thought;
        final String result;

        StepRecord(int step, String provider, String prompt, String thought, String result) {
            this.step = step;
            this.provider = provider;
            this.prompt = prompt;
            this.thought = thought;
            this.result = result;
        }
    }
}
