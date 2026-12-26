package com.searchairouter.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resilient JSON extractor and OpenAI tool-call validator for chatty Search-AI responses.
 */
public final class ResponseParser {
    private static final Pattern CODE_FENCE = Pattern.compile("```(?:json|JSON)?\\s*\\n?(.*?)\\n?```", Pattern.DOTALL);
    private static final Pattern TRAILING_COMMA = Pattern.compile(",\\s*([}\\]])");

    private ResponseParser() {}

    public static JSONObject extractJsonObject(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) return null;
        String stripped = rawText.trim();

        JSONObject direct = tryParse(stripped);
        if (direct != null) return direct;

        Matcher m = CODE_FENCE.matcher(stripped);
        String fenced = m.find() ? m.group(1).trim() : stripped;
        if (!fenced.equals(stripped)) {
            JSONObject fromFence = tryParse(fenced);
            if (fromFence != null) return fromFence;
        }

        List<String> candidates = scanBalancedObjects(fenced);
        if (!fenced.equals(stripped)) {
            candidates.addAll(scanBalancedObjects(stripped));
        }
        candidates.sort(Comparator.comparingInt(String::length).reversed());
        for (String c : candidates) {
            JSONObject parsed = tryParse(c);
            if (parsed != null) return parsed;
        }
        return null;
    }

    private static JSONObject tryParse(String text) {
        try {
            return new JSONObject(text);
        } catch (Exception ignored) {}
        try {
            String repaired = TRAILING_COMMA.matcher(text).replaceAll("$1");
            return new JSONObject(repaired);
        } catch (Exception ignored) {}
        return null;
    }

    private static List<String> scanBalancedObjects(String text) {
        List<String> out = new ArrayList<>();
        int len = text.length();
        int i = 0;
        while (i < len) {
            if (text.charAt(i) != '{') {
                i++;
                continue;
            }
            int start = i;
            int depth = 0;
            boolean inStr = false;
            boolean escape = false;
            int j = i;
            boolean matched = false;
            while (j < len) {
                char ch = text.charAt(j);
                if (escape) {
                    escape = false;
                } else if (ch == '\\' && inStr) {
                    escape = true;
                } else if (ch == '"') {
                    inStr = !inStr;
                } else if (!inStr) {
                    if (ch == '{') depth++;
                    else if (ch == '}') {
                        depth--;
                        if (depth == 0) {
                            out.add(text.substring(start, j + 1));
                            i = j + 1;
                            matched = true;
                            break;
                        }
                    }
                }
                j++;
            }
            if (!matched) {
                i = start + 1;
            }
        }
        return out;
    }

    public static RouterModels.ParsedCompletion parse(String rawText, JSONArray tools) {
        String cleaned = rawText == null ? "" : rawText.trim();
        if (tools == null || tools.length() == 0) {
            return new RouterModels.ParsedCompletion(cleaned, null, "stop", null);
        }

        Set<String> allowed = new HashSet<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            if (fn != null && fn.has("name")) allowed.add(fn.optString("name"));
        }

        JSONObject extracted = extractJsonObject(cleaned);
        if (extracted == null) {
            return new RouterModels.ParsedCompletion(cleaned, null, "stop", "Failed to extract JSON object");
        }

        if ("message".equals(extracted.optString("type")) && extracted.has("content")) {
            return new RouterModels.ParsedCompletion(extracted.optString("content"), null, "stop", null);
        }

        JSONArray rawCalls = extracted.optJSONArray("tool_calls");
        if (rawCalls != null && rawCalls.length() > 0) {
            List<RouterModels.ParsedToolCall> valid = new ArrayList<>();
            for (int i = 0; i < rawCalls.length(); i++) {
                JSONObject item = rawCalls.optJSONObject(i);
                if (item == null) continue;
                String name = item.optString("name", "");
                if (!allowed.contains(name)) continue;
                Object args = item.opt("arguments");
                String argsJson = args == null ? "{}" : (args instanceof String ? (String) args : args.toString());
                String id = "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                valid.add(new RouterModels.ParsedToolCall(id, name, argsJson));
            }
            if (!valid.isEmpty()) {
                return new RouterModels.ParsedCompletion(null, valid, "tool_calls", null);
            }
            return new RouterModels.ParsedCompletion(cleaned, null, "stop", "No allowed tool names found");
        }

        if (extracted.has("content") && extracted.opt("content") instanceof String) {
            return new RouterModels.ParsedCompletion(extracted.optString("content"), null, "stop", null);
        }
        return new RouterModels.ParsedCompletion(cleaned, null, "stop", "Unmatched JSON schema");
    }
}
