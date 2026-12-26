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
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-key Autonomous Multi-Step Agent Loop running on top of the local OpenAI-compatible router.
 * Automatically decomposes a goal, queries /v1/chat/completions, analyzes each response to
 * generate the next follow-up prompt, feeds it back in, and synthesizes a clean final report.
 */
public final class AutonomousAgent {
    public interface Listener {
        void onStepUpdate(int step, int maxSteps, String phase, String promptUsed, String provider, String answer);
        void onComplete(String finalReport, int totalSteps);
        void onError(String message);
    }

    private static final Set<String> STOP_WORDS = new HashSet<>(Arrays.asList(
            "the", "and", "for", "that", "this", "with", "from", "are", "was", "were", "have", "has",
            "had", "not", "but", "what", "which", "who", "when", "where", "why", "how", "about", "into",
            "over", "after", "under", "between", "through", "during", "before", "their", "there", "these",
            "those", "than", "then", "also", "such", "some", "more", "most", "other", "only", "very",
            "been", "being", "will", "would", "could", "should", "can", "may", "might", "used", "using",
            "make", "made", "like", "many", "each", "both", "its", "his", "her", "our", "your", "they",
            "them", "one", "two", "three", "first", "second", "known", "called", "part", "well", "often",
            "often", "system", "systems", "based", "including", "include", "includes", "number", "time"
    ));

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

    public void start(String goal, int maxSteps, Listener listener) {
        if (running.getAndSet(true)) return;
        final String cleanGoal = goal == null ? "" : goal.trim();
        final int steps = Math.max(2, Math.min(8, maxSteps));

        worker = new Thread(() -> {
            try {
                if (cleanGoal.isEmpty()) {
                    listener.onError("Please enter a goal or topic for the agent.");
                    return;
                }

                Set<String> visitedQueries = new HashSet<>();
                List<StepRecord> records = new ArrayList<>();
                String currentPrompt = cleanGoal;

                for (int step = 1; step <= steps && running.get(); step++) {
                    String norm = currentPrompt.toLowerCase(Locale.US).trim();
                    visitedQueries.add(norm);

                    listener.onStepUpdate(step, steps, "SEARCHING", currentPrompt, "", "Sending prompt to local router...");
                    QueryResult res = callLocalRouter(currentPrompt);

                    if (!running.get()) break;

                    if (!res.ok) {
                        listener.onStepUpdate(step, steps, "ERROR", currentPrompt, "error", res.text);
                        if (records.isEmpty()) {
                            listener.onError("Step 1 failed: " + res.text);
                            return;
                        }
                        break;
                    }

                    records.add(new StepRecord(step, currentPrompt, res.model, res.text));
                    listener.onStepUpdate(step, steps, "DONE", currentPrompt, res.model, res.text);

                    if (step < steps) {
                        String nextPrompt = buildNextPrompt(cleanGoal, res.text, visitedQueries, step);
                        if (nextPrompt == null || nextPrompt.isEmpty()) {
                            break;
                        }
                        currentPrompt = nextPrompt;
                        Thread.sleep(600);
                    }
                }

                if (running.get() || !records.isEmpty()) {
                    String report = synthesizeReport(cleanGoal, records, !running.get());
                    listener.onComplete(report, records.size());
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                listener.onComplete("Agent stopped by user.", 0);
            } catch (Exception e) {
                listener.onError("Agent error: " + e.getMessage());
            } finally {
                running.set(false);
            }
        });
        worker.start();
    }

    private QueryResult callLocalRouter(String prompt) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:8000/v1/chat/completions");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(45000);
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
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            String raw = sb.toString();

            JSONObject obj = new JSONObject(raw);
            if (code == 200) {
                String model = obj.optString("model", "auto");
                JSONArray choices = obj.optJSONArray("choices");
                String content = "";
                if (choices != null && choices.length() > 0) {
                    JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
                    if (msg != null && !msg.isNull("content")) {
                        content = msg.optString("content", "").trim();
                    }
                }
                return new QueryResult(true, model, content.isEmpty() ? "(Empty response)" : content);
            } else {
                String errMsg = obj.has("error") ? obj.getJSONObject("error").optString("message", raw) : raw;
                return new QueryResult(false, "HTTP " + code, errMsg);
            }
        } catch (Exception e) {
            return new QueryResult(false, "error", e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Automatically derives the next focused follow-up prompt from the previous answer
     * by selecting salient unvisited terms/concepts paired with the original goal context.
     */
    private String buildNextPrompt(String goal, String prevAnswer, Set<String> visited, int stepIndex) {
        String[] tokens = prevAnswer.replaceAll("[^a-zA-Z0-9\\- ]", " ").split("\\s+");
        Map<String, Integer> freq = new LinkedHashMap<>();
        String goalLower = goal.toLowerCase(Locale.US);

        for (String tok : tokens) {
            if (tok.length() < 4) continue;
            String low = tok.toLowerCase(Locale.US);
            if (STOP_WORDS.contains(low)) continue;
            if (goalLower.contains(low)) continue;
            if (visited.contains(low)) continue;
            freq.put(tok, freq.getOrDefault(tok, 0) + 1);
        }

        // Prefer multi-occurrence or capitalized technical terms not yet queried
        String bestTerm = null;
        int bestScore = -1;
        for (Map.Entry<String, Integer> entry : freq.entrySet()) {
            String word = entry.getKey();
            int score = entry.getValue() * 2;
            if (Character.isUpperCase(word.charAt(0))) score += 2;
            String candidate = (word + " " + goal).toLowerCase(Locale.US).trim();
            if (visited.contains(candidate) || visited.contains(word.toLowerCase(Locale.US))) continue;
            if (score > bestScore) {
                bestScore = score;
                bestTerm = word;
            }
        }

        if (bestTerm != null) {
            visited.add(bestTerm.toLowerCase(Locale.US));
            String next = bestTerm + " " + shortGoal(goal);
            if (!visited.contains(next.toLowerCase(Locale.US))) {
                return next;
            }
        }

        // Deterministic fallback angles so the agent keeps exploring meaningfully
        String[] angles = {
                "architecture",
                "examples",
                "use cases",
                "advantages limitations",
                "security best practices"
        };
        for (String angle : angles) {
            String candidate = shortGoal(goal) + " " + angle;
            if (!visited.contains(candidate.toLowerCase(Locale.US))) {
                return candidate;
            }
        }
        return shortGoal(goal) + " step " + (stepIndex + 1);
    }

    private static String shortGoal(String goal) {
        String[] parts = goal.trim().split("\\s+");
        if (parts.length <= 4) return goal.trim();
        return parts[0] + " " + parts[1] + " " + parts[2] + " " + parts[3];
    }

    private static String synthesizeReport(String goal, List<StepRecord> records, boolean stoppedEarly) {
        StringBuilder sb = new StringBuilder();
        sb.append("Autonomous Research Summary\n");
        sb.append("Goal: ").append(goal).append("\n");
        sb.append("Steps completed: ").append(records.size());
        if (stoppedEarly) sb.append(" (stopped early)");
        sb.append("\n\n");

        for (StepRecord r : records) {
            sb.append(r.step).append(". ").append(r.prompt)
                    .append(" [via ").append(r.model).append("]\n");
            String summary = r.answer.replace('\n', ' ').trim();
            if (summary.length() > 360) {
                summary = summary.substring(0, 360) + "...";
            }
            sb.append("   ").append(summary).append("\n\n");
        }
        return sb.toString().trim();
    }

    private static final class QueryResult {
        final boolean ok;
        final String model;
        final String text;

        QueryResult(boolean ok, String model, String text) {
            this.ok = ok;
            this.model = model;
            this.text = text;
        }
    }

    private static final class StepRecord {
        final int step;
        final String prompt;
        final String model;
        final String answer;

        StepRecord(int step, String prompt, String model, String answer) {
            this.step = step;
            this.prompt = prompt;
            this.model = model;
            this.answer = answer;
        }
    }
}
