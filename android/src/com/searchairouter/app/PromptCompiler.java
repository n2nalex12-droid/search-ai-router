package com.searchairouter.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/**
 * Single-Shot Prompt Compiler enforcing character budgets, XML sections, and tool-call output rules.
 */
public final class PromptCompiler {
    private static final String TRUNCATION_MARKER = "...[truncated]";
    private final RouterConfig config;

    public PromptCompiler(RouterConfig config) {
        this.config = config;
    }

    public String compile(JSONObject request) {
        JSONArray messages = request.optJSONArray("messages");
        if (messages == null) messages = new JSONArray();
        JSONArray tools = request.optJSONArray("tools");
        JSONObject responseFormat = request.optJSONObject("response_format");
        boolean hasTools = tools != null && tools.length() > 0;
        boolean wantsJson = responseFormat != null && (
                "json_object".equals(responseFormat.optString("type"))
                        || "json_schema".equals(responseFormat.optString("type"))
        );

        List<String> systemParts = new ArrayList<>();
        List<JSONObject> convo = new ArrayList<>();

        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null) continue;
            String role = msg.optString("role", "user");
            if ("system".equals(role) || "developer".equals(role)) {
                String text = extractContent(msg.opt("content")).trim();
                if (!text.isEmpty()) systemParts.add(text);
            } else {
                convo.add(msg);
            }
        }

        String systemText = String.join("\n\n", systemParts);
        StringBuilder toolsSb = new StringBuilder();
        if (hasTools) {
            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) continue;
                JSONObject fn = t.optJSONObject("function");
                if (fn != null) {
                    if (toolsSb.length() > 0) toolsSb.append("\n");
                    toolsSb.append(fn.toString());
                }
            }
        }
        String toolsText = toolsSb.toString();
        String outputRules = buildOutputRules(hasTools, wantsJson);

        String latestText = "";
        List<String> historyLines = new ArrayList<>();
        if (!convo.isEmpty()) {
            latestText = formatMessage(convo.get(convo.size() - 1));
            int start = Math.max(0, convo.size() - 1 - config.maxHistoryMessages);
            for (int i = start; i < convo.size() - 1; i++) {
                historyLines.add(formatMessage(convo.get(i)));
            }
        }

        String compiled = assemble(systemText, historyLines, toolsText, latestText, outputRules);
        while (compiled.length() > config.maxPromptChars && !historyLines.isEmpty()) {
            historyLines.remove(0);
            compiled = assemble(systemText, historyLines, toolsText, latestText, outputRules);
        }

        if (compiled.length() > config.maxPromptChars) {
            int overhead = assemble(systemText, new ArrayList<>(), toolsText, "", outputRules).length();
            int remaining = config.maxPromptChars - overhead;
            if (remaining > TRUNCATION_MARKER.length() + 8) {
                latestText = truncate(latestText, remaining);
                compiled = assemble(systemText, new ArrayList<>(), toolsText, latestText, outputRules);
            }
        }
        return compiled;
    }

    private String formatMessage(JSONObject msg) {
        String role = msg.optString("role", "user");
        String text = extractContent(msg.opt("content"));
        if ("tool".equals(role)) {
            String label = msg.optString("name", msg.optString("tool_call_id", "result"));
            return "[TOOL(" + label + ")]: " + truncate(text, config.maxToolOutputChars);
        }
        return "[" + role.toUpperCase() + "]: " + text;
    }

    private static String extractContent(Object content) {
        if (content == null || content == JSONObject.NULL) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null && item.has("text")) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(item.optString("text"));
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    private static String buildOutputRules(boolean hasTools, boolean wantsJson) {
        if (hasTools) {
            return "Respond EXCLUSIVELY with a single valid raw JSON object (no markdown fences, no extra prose).\n"
                    + "To call one or more tools, return:\n"
                    + "{\"type\": \"tool_calls\", \"tool_calls\": [{\"name\": \"<fn_name>\", \"arguments\": {...}}]}\n"
                    + "To give a final answer without calling tools, return:\n"
                    + "{\"type\": \"message\", \"content\": \"<response>\"}";
        }
        if (wantsJson) {
            return "Respond EXCLUSIVELY with a single valid raw JSON object matching the requested structure.";
        }
        return "Provide a clear, direct, accurate answer to <USER_QUERY>.";
    }

    private static String assemble(
            String systemText,
            List<String> historyLines,
            String toolsText,
            String latestText,
            String outputRules
    ) {
        StringBuilder sb = new StringBuilder();
        if (!systemText.isEmpty()) {
            sb.append("<SYSTEM>\n").append(systemText).append("\n</SYSTEM>\n\n");
        }
        if (!historyLines.isEmpty()) {
            sb.append("<HISTORY>\n").append(String.join("\n", historyLines)).append("\n</HISTORY>\n\n");
        }
        if (!toolsText.isEmpty()) {
            sb.append("<TOOLS>\n").append(toolsText).append("\n</TOOLS>\n\n");
        }
        sb.append("<USER_QUERY>\n").append(latestText).append("\n</USER_QUERY>\n\n");
        sb.append("<OUTPUT_RULES>\n").append(outputRules).append("\n</OUTPUT_RULES>");
        return sb.toString();
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        if (maxChars <= TRUNCATION_MARKER.length() + 4) return text.substring(0, Math.max(0, maxChars));
        return text.substring(0, maxChars - TRUNCATION_MARKER.length()) + TRUNCATION_MARKER;
    }
}
