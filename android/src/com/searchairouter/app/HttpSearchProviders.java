package com.searchairouter.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * STRICTLY SEPARATED PROVIDERS:
 *  - Real AI Brain Providers (generative reasoning, planning, coding, JSON):
 *      * PollinationsAIProvider (text.pollinations.ai/openai — zero key)
 *      * Llm7AIProvider (api.llm7.io/v1/chat/completions — zero key free tier)
 *      * Tier 2 WebView AI sites (Bing Copilot / Google AI Mode)
 *  - Fact Lookup / Search Providers (NO AI, strictly factual grounding & Wiki tab):
 *      * FactLookupService: DuckDuckGo Instant Answer + Wikipedia (en/hi auto-detect) + DDG Lite
 */
public final class HttpSearchProviders {
    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36";
    private static final String WIKI_UA =
            "SearchAIRouter/2.0 (https://github.com/n2nalex12-droid/search-ai-router; contact: router@local)";

    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");
    private static final Pattern WS_RE = Pattern.compile("\\s+");
    private static final Pattern RETRY_SEC_RE = Pattern.compile("retry\\s+(?:after|in)\\s+(\\d+)\\s*s", Pattern.CASE_INSENSITIVE);
    private static final Pattern DDG_SNIPPET_RE = Pattern.compile(
            "<td[^>]*class=['\"][^'\"]*result-snippet[^'\"]*['\"][^>]*>(.*?)</td>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern DDG_TITLE_RE = Pattern.compile(
            "<a[^>]*class=['\"][^'\"]*result-link[^'\"]*['\"][^>]*>(.*?)</a>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern USER_QUERY_RE = Pattern.compile(
            "<USER_QUERY>\\s*(?:\\[USER\\]:\\s*)?(.*?)\\s*</USER_QUERY>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private HttpSearchProviders() {}

    public static String extractCleanQuery(String compiledPrompt) {
        if (compiledPrompt == null) return "";
        Matcher m = USER_QUERY_RE.matcher(compiledPrompt);
        if (m.find()) {
            String q = m.group(1).trim();
            if (!q.isEmpty()) return q;
        }
        String trimmed = compiledPrompt.trim();
        return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
    }

    public static boolean containsDevanagari(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u0900' && c <= '\u097F') return true;
        }
        return false;
    }

    private static int parseRetrySeconds(String body, int fallback) {
        if (body == null) return fallback;
        Matcher m = RETRY_SEC_RE.matcher(body);
        if (m.find()) {
            try {
                int val = Integer.parseInt(m.group(1));
                if (val > 0 && val <= 3600) return val;
            } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static String stripHtml(String s) {
        if (s == null) return "";
        String noTags = TAG_RE.matcher(s).replaceAll(" ");
        String unesc = noTags
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#x27;", "'")
                .replace("&nbsp;", " ");
        return WS_RE.matcher(unesc).replaceAll(" ").trim();
    }

    private static String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    private static String extractOpenAiContent(String body) {
        try {
            JSONObject obj = new JSONObject(body);
            JSONArray choices = obj.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
                JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
                if (msg != null && !msg.isNull("content")) {
                    return msg.optString("content", "").trim();
                }
            }
            for (String k : new String[]{"message", "content", "response", "text"}) {
                String v = obj.optString(k, "").trim();
                if (!v.isEmpty()) return v;
            }
        } catch (Exception ignored) {}
        return "";
    }

    /**
     * Real Zero-Key AI Provider #1: Pollinations AI (OpenAI-compatible endpoint).
     * Handles HTTP 402/429 anonymous cooldown windows accurately via cooldownOverride.
     */
    public static final class PollinationsAIProvider extends ProviderAdapter {
        public PollinationsAIProvider(RouterModels.ProviderConfig config) {
            super(config);
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(config.endpointUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(Math.max(45000, config.timeoutSeconds * 1000));
                conn.setRequestProperty("User-Agent", MOBILE_UA);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Content-Type", "application/json");

                JSONObject payload = new JSONObject();
                payload.put("model", config.modelHint == null || config.modelHint.isEmpty() ? "openai-fast" : config.modelHint);
                JSONArray msgs = new JSONArray();
                msgs.put(new JSONObject().put("role", "user").put("content", prompt));
                payload.put("messages", msgs);

                byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (code == 402 || code == 429) {
                    int retry = parseRetrySeconds(body, 45);
                    throw new RouterModels.RateLimitError(config.name,
                            "Free AI cooldown (retry in " + retry + "s)", retry);
                }
                checkHttpStatus(code, body);
                assertNoCaptcha(body, "Pollinations AI response");

                String content = extractOpenAiContent(body);
                if (content.isEmpty() && !body.trim().startsWith("{")) {
                    content = body.trim();
                }
                if (content.isEmpty()) {
                    throw new RouterModels.EmptyResponseError(config.name, "Empty AI completion");
                }
                return new RouterModels.ProviderResult(
                        config.name, config.tier, content, System.currentTimeMillis() - start);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "AI request timed out");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    /**
     * Real Zero-Key AI Provider #2: LLM7 Anonymous Turbo Tier (gemma4/gpt-oss/mistral).
     * Each user's mobile IP gets its own free anonymous token allowance.
     */
    public static final class Llm7AIProvider extends ProviderAdapter {
        public Llm7AIProvider(RouterModels.ProviderConfig config) {
            super(config);
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(config.endpointUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(Math.max(40000, config.timeoutSeconds * 1000));
                conn.setRequestProperty("User-Agent", MOBILE_UA);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Content-Type", "application/json");

                JSONObject payload = new JSONObject();
                payload.put("model", config.modelHint == null || config.modelHint.isEmpty() ? "gpt-oss:20b" : config.modelHint);
                JSONArray msgs = new JSONArray();
                msgs.put(new JSONObject().put("role", "user").put("content", prompt));
                payload.put("messages", msgs);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (code == 429 || code == 402) {
                    int retry = Math.min(300, parseRetrySeconds(body, 60));
                    throw new RouterModels.RateLimitError(config.name,
                            "Free allowance limit (retry in " + retry + "s)", retry);
                }
                checkHttpStatus(code, body);
                String content = extractOpenAiContent(body);
                if (content.isEmpty()) {
                    throw new RouterModels.EmptyResponseError(config.name, "Empty LLM7 completion");
                }
                return new RouterModels.ProviderResult(
                        config.name, config.tier, content, System.currentTimeMillis() - start);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "LLM7 timed out");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    /**
     * SEPARATE Fact Lookup & Search Tool (NOT mixed into the AI Brain pool!).
     * Used ONLY for:
     *   1. The dedicated "Facts & Wiki" tab
     *   2. Optional grounding context fetched BEFORE the AI Brain answers factual questions
     */
    public static final class FactLookupService {
        private FactLookupService() {}

        public static final class FactResult {
            public final String source;
            public final String title;
            public final String text;

            public FactResult(String source, String title, String text) {
                this.source = source;
                this.title = title;
                this.text = text;
            }
        }

        public static List<FactResult> lookup(String rawQuery) {
            List<FactResult> results = new ArrayList<>();
            String query = rawQuery == null ? "" : rawQuery.trim();
            if (query.isEmpty()) return results;

            // 1. DuckDuckGo Instant Answer (accurate for places like Kapurthala, entities, definitions)
            FactResult ia = queryDdgInstant(query);
            if (ia != null) results.add(ia);

            // 2. Wikipedia (auto-detect Hindi Devanagari vs English!)
            String lang = containsDevanagari(query) ? "hi" : "en";
            FactResult wiki = queryWikipedia(query, lang);
            if (wiki != null) results.add(wiki);

            // 3. DuckDuckGo Lite web snippets
            FactResult ddg = queryDdgLite(query);
            if (ddg != null) results.add(ddg);

            return results;
        }

        public static String formatForPrompt(List<FactResult> facts) {
            if (facts == null || facts.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (FactResult f : facts) {
                sb.append("[").append(f.source);
                if (!f.title.isEmpty()) sb.append(" — ").append(f.title);
                sb.append("]: ").append(f.text).append("\n");
            }
            return sb.toString().trim();
        }

        public static String formatForDisplay(List<FactResult> facts, String query) {
            if (facts == null || facts.isEmpty()) {
                return "No verified facts found for \"" + query + "\".";
            }
            StringBuilder sb = new StringBuilder();
            for (FactResult f : facts) {
                sb.append("📌 ").append(f.source);
                if (!f.title.isEmpty()) sb.append(" — ").append(f.title);
                sb.append("\n").append(f.text).append("\n\n");
            }
            return sb.toString().trim();
        }

        private static FactResult queryDdgInstant(String query) {
            HttpURLConnection conn = null;
            try {
                String url = "https://api.duckduckgo.com/?q=" + URLEncoder.encode(query, "UTF-8")
                        + "&format=json&no_html=1&skip_disambig=1";
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", MOBILE_UA);
                if (conn.getResponseCode() != 200) return null;
                JSONObject data = new JSONObject(readStream(conn.getInputStream()));
                String heading = data.optString("Heading", "").trim();
                for (String key : new String[]{"Answer", "AbstractText", "Definition"}) {
                    String val = data.optString(key, "").trim();
                    if (!val.isEmpty()) {
                        return new FactResult("DuckDuckGo Knowledge", heading, val);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            return null;
        }

        private static FactResult queryWikipedia(String query, String lang) {
            HttpURLConnection conn = null;
            try {
                String base = "https://" + lang + ".wikipedia.org";
                String searchUrl = base + "/w/api.php?action=query&list=search&srsearch="
                        + URLEncoder.encode(query, "UTF-8") + "&srlimit=1&format=json";
                conn = (HttpURLConnection) new URL(searchUrl).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", WIKI_UA);
                if (conn.getResponseCode() != 200) return null;
                JSONObject data = new JSONObject(readStream(conn.getInputStream()));
                conn.disconnect();
                conn = null;

                JSONArray hits = data.optJSONObject("query") == null
                        ? null
                        : data.optJSONObject("query").optJSONArray("search");
                if (hits == null || hits.length() == 0) return null;

                JSONObject first = hits.getJSONObject(0);
                String title = first.optString("title", "").trim();
                String snippet = stripHtml(first.optString("snippet", ""));

                String slug = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20");
                conn = (HttpURLConnection) new URL(base + "/api/rest_v1/page/summary/" + slug).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", WIKI_UA);
                String extract = "";
                if (conn.getResponseCode() == 200) {
                    extract = new JSONObject(readStream(conn.getInputStream())).optString("extract", "").trim();
                }
                String text = !extract.isEmpty() ? extract : snippet;
                if (!text.isEmpty()) {
                    return new FactResult("Wikipedia (" + lang.toUpperCase() + ")", title, text);
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            return null;
        }

        private static FactResult queryDdgLite(String query) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL("https://lite.duckduckgo.com/lite/").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", MOBILE_UA);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                String form = "q=" + URLEncoder.encode(query, "UTF-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(form.getBytes(StandardCharsets.UTF_8));
                }
                if (conn.getResponseCode() != 200) return null;
                String body = readStream(conn.getInputStream());
                String low = body.toLowerCase();
                if (low.contains("captcha") || low.contains("anomaly")) return null;

                List<String> snippets = new ArrayList<>();
                Matcher sm = DDG_SNIPPET_RE.matcher(body);
                while (sm.find() && snippets.size() < 3) {
                    String s = stripHtml(sm.group(1));
                    if (!s.isEmpty()) snippets.add(s);
                }
                List<String> titles = new ArrayList<>();
                Matcher tm = DDG_TITLE_RE.matcher(body);
                while (tm.find() && titles.size() < 3) {
                    titles.add(stripHtml(tm.group(1)));
                }
                if (snippets.isEmpty()) return null;
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < snippets.size(); i++) {
                    if (out.length() > 0) out.append("\n");
                    String t = i < titles.size() ? titles.get(i) : "";
                    out.append("• ").append(t.isEmpty() ? "" : t + ": ").append(snippets.get(i));
                }
                return new FactResult("DuckDuckGo Web", query, out.toString());
            } catch (Exception ignored) {
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }
}
