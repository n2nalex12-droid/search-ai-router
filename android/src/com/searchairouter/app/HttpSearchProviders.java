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
 * Tier 1 fast HTTP Search-AI provider adapters (zero paid LLM APIs or keys):
 * 1. DuckDuckGo Lite HTML Search (POST lite.duckduckgo.com/lite/)
 * 2. Wikipedia Search + Summary API (en.wikipedia.org/w/api.php + REST summary)
 * 3. DuckDuckGo Instant Answer API (api.duckduckgo.com)
 */
public final class HttpSearchProviders {
    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36";
    private static final String WIKI_UA =
            "SearchAIRouter/1.0 (https://github.com/n2nalex12-droid/search-ai-router; contact: router@local)";

    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");
    private static final Pattern WS_RE = Pattern.compile("\\s+");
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
            char[] buf = new char[2048];
            int n;
            while ((n = br.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return sb.toString();
    }

    public static final class WikipediaProvider extends ProviderAdapter {
        public WikipediaProvider(RouterModels.ProviderConfig config) {
            super(config);
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            String query = extractCleanQuery(prompt);
            if (query.isEmpty()) {
                throw new RouterModels.EmptyResponseError(config.name, "Empty query");
            }
            HttpURLConnection conn = null;
            try {
                String enc = URLEncoder.encode(query, "UTF-8");
                String searchUrl = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch="
                        + enc + "&srlimit=2&format=json";
                conn = (HttpURLConnection) new URL(searchUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", WIKI_UA);
                conn.setRequestProperty("Accept", "application/json");

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                checkHttpStatus(code, body);
                conn.disconnect();
                conn = null;

                JSONObject data = new JSONObject(body);
                JSONArray hits = data.optJSONObject("query") == null
                        ? null
                        : data.optJSONObject("query").optJSONArray("search");
                if (hits == null || hits.length() == 0) {
                    throw new RouterModels.EmptyResponseError(config.name, "No search results for: " + query);
                }

                JSONObject first = hits.getJSONObject(0);
                String title = first.optString("title", "").trim();
                String snippet = stripHtml(first.optString("snippet", ""));

                // Try full REST summary first
                String extract = fetchSummary(title);
                String answer;
                if (extract != null && !extract.isEmpty()) {
                    answer = title + ": " + extract;
                } else if (!snippet.isEmpty()) {
                    answer = title + ": " + snippet;
                } else {
                    throw new RouterModels.EmptyResponseError(config.name, "Empty Wikipedia summary");
                }

                return new RouterModels.ProviderResult(
                        config.name, config.tier, answer, System.currentTimeMillis() - start);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "Wikipedia request timed out");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private String fetchSummary(String title) {
            if (title.isEmpty()) return "";
            HttpURLConnection conn = null;
            try {
                String slug = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20");
                String url = "https://en.wikipedia.org/api/rest_v1/page/summary/" + slug;
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", WIKI_UA);
                conn.setRequestProperty("Accept", "application/json");
                if (conn.getResponseCode() == 200) {
                    String body = readStream(conn.getInputStream());
                    JSONObject obj = new JSONObject(body);
                    return obj.optString("extract", "").trim();
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            return "";
        }
    }

    public static final class DuckDuckGoLiteProvider extends ProviderAdapter {
        public DuckDuckGoLiteProvider(RouterModels.ProviderConfig config) {
            super(config);
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            String query = extractCleanQuery(prompt);
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(config.endpointUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", MOBILE_UA);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                conn.setRequestProperty("Accept", "text/html");

                String form = "q=" + URLEncoder.encode(query, "UTF-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(form.getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                checkHttpStatus(code, body);
                assertNoCaptcha(body, "DuckDuckGo Lite HTML");

                List<String> snippets = new ArrayList<>();
                Matcher sm = DDG_SNIPPET_RE.matcher(body);
                while (sm.find() && snippets.size() < 4) {
                    String s = stripHtml(sm.group(1));
                    if (!s.isEmpty()) snippets.add(s);
                }
                List<String> titles = new ArrayList<>();
                Matcher tm = DDG_TITLE_RE.matcher(body);
                while (tm.find() && titles.size() < 4) {
                    titles.add(stripHtml(tm.group(1)));
                }

                if (snippets.isEmpty()) {
                    throw new RouterModels.EmptyResponseError(config.name, "No result snippets returned (rate limit or layout change)");
                }

                StringBuilder out = new StringBuilder();
                for (int i = 0; i < snippets.size(); i++) {
                    if (out.length() > 0) out.append("\n");
                    String t = i < titles.size() ? titles.get(i) : "";
                    if (!t.isEmpty()) {
                        out.append("• ").append(t).append(": ").append(snippets.get(i));
                    } else {
                        out.append("• ").append(snippets.get(i));
                    }
                }
                return new RouterModels.ProviderResult(
                        config.name, config.tier, out.toString(), System.currentTimeMillis() - start);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "DDG Lite timed out");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    public static final class DuckDuckGoInstantProvider extends ProviderAdapter {
        public DuckDuckGoInstantProvider(RouterModels.ProviderConfig config) {
            super(config);
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            String query = extractCleanQuery(prompt);
            HttpURLConnection conn = null;
            try {
                String url = "https://api.duckduckgo.com/?q=" + URLEncoder.encode(query, "UTF-8")
                        + "&format=json&no_html=1&skip_disambig=1";
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", MOBILE_UA);
                conn.setRequestProperty("Accept", "application/json");

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                checkHttpStatus(code, body);

                JSONObject data = new JSONObject(body);
                for (String key : new String[]{"Answer", "AbstractText", "Definition"}) {
                    String val = data.optString(key, "").trim();
                    if (!val.isEmpty()) {
                        return new RouterModels.ProviderResult(
                                config.name, config.tier, val, System.currentTimeMillis() - start);
                    }
                }
                JSONArray topics = data.optJSONArray("RelatedTopics");
                if (topics != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < Math.min(3, topics.length()); i++) {
                        JSONObject item = topics.optJSONObject(i);
                        if (item != null && item.has("Text")) {
                            String text = item.optString("Text", "").trim();
                            if (!text.isEmpty()) {
                                if (sb.length() > 0) sb.append("\n");
                                sb.append("• ").append(text);
                            }
                        }
                    }
                    if (sb.length() > 0) {
                        return new RouterModels.ProviderResult(
                                config.name, config.tier, sb.toString(), System.currentTimeMillis() - start);
                    }
                }
                throw new RouterModels.EmptyResponseError(config.name, "No instant answer for: " + query);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "DDG IA timed out");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }
}
