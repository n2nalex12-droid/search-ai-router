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
import java.nio.charset.StandardCharsets;

/**
 * Tier 1 fast HTTP Search-AI provider adapters (DuckDuckGo AI & Brave Search AI).
 */
public final class HttpSearchProviders {
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36";

    private HttpSearchProviders() {}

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

    public static final class DuckDuckGoProvider extends ProviderAdapter {
        public DuckDuckGoProvider(RouterModels.ProviderConfig config) {
            super(config);
        }

        private String fetchVqd() throws RouterModels.ProviderError {
            if (config.statusUrl == null || config.statusUrl.isEmpty()) return null;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(config.statusUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Origin", "https://duckduckgo.com");
                conn.setRequestProperty("Referer", "https://duckduckgo.com/");
                conn.setRequestProperty("x-vqd-accept", "1");
                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                checkHttpStatus(code, body);
                return conn.getHeaderField("x-vqd-4");
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "VQD timeout");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, "VQD error: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            String vqd = fetchVqd();
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(config.endpointUrl).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept", "text/event-stream, application/json");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Origin", "https://duckduckgo.com");
                conn.setRequestProperty("Referer", "https://duckduckgo.com/");
                if (vqd != null && !vqd.isEmpty()) {
                    conn.setRequestProperty("x-vqd-4", vqd);
                }

                JSONObject payload = new JSONObject();
                payload.put("model", config.modelHint == null ? "gpt-4o-mini" : config.modelHint);
                JSONArray msgs = new JSONArray();
                msgs.put(new JSONObject().put("role", "user").put("content", prompt));
                payload.put("messages", msgs);

                byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                checkHttpStatus(code, body);
                assertNoCaptcha(body, "HTTP response body");

                String parsed = parseDdgBody(body);
                if (parsed.isEmpty()) {
                    throw new RouterModels.EmptyResponseError(config.name, "Empty DuckDuckGo response");
                }
                assertNoCaptcha(parsed, "parsed answer");
                return new RouterModels.ProviderResult(config.name, config.tier, parsed, System.currentTimeMillis() - start);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "Request timeout");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, "Transport error: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private static String parseDdgBody(String body) {
            String trimmed = body.trim();
            if (trimmed.startsWith("{")) {
                try {
                    JSONObject obj = new JSONObject(trimmed);
                    for (String k : new String[]{"message", "content", "answer", "text"}) {
                        if (obj.has(k) && obj.opt(k) instanceof String && !obj.optString(k).trim().isEmpty()) {
                            return obj.optString(k).trim();
                        }
                    }
                } catch (Exception ignored) {}
            }
            StringBuilder out = new StringBuilder();
            for (String line : body.split("\\r?\\n")) {
                String s = line.trim();
                if (!s.startsWith("data:")) continue;
                String data = s.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                try {
                    JSONObject obj = new JSONObject(data);
                    if (obj.has("message")) out.append(obj.optString("message"));
                    else if (obj.has("content")) out.append(obj.optString("content"));
                } catch (Exception ignored) {}
            }
            return out.toString().trim();
        }
    }

    public static final class BraveProvider extends ProviderAdapter {
        public BraveProvider(RouterModels.ProviderConfig config) {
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
                conn.setConnectTimeout(config.timeoutSeconds * 1000);
                conn.setReadTimeout(config.timeoutSeconds * 1000);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept", "application/json, text/html;q=0.9");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Referer", "https://search.brave.com/");

                JSONObject payload = new JSONObject().put("q", prompt).put("query", prompt);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                checkHttpStatus(code, body);
                assertNoCaptcha(body, "HTTP response body");

                String parsed = parseBraveBody(body);
                if (parsed.isEmpty()) {
                    throw new RouterModels.EmptyResponseError(config.name, "Empty Brave response");
                }
                assertNoCaptcha(parsed, "parsed answer");
                return new RouterModels.ProviderResult(config.name, config.tier, parsed, System.currentTimeMillis() - start);
            } catch (RouterModels.ProviderError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new RouterModels.ProviderTimeoutError(config.name, "Request timeout");
            } catch (Exception e) {
                throw new RouterModels.ProviderUnavailableError(config.name, "Transport error: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private static String parseBraveBody(String body) {
            String trimmed = body.trim();
            if (trimmed.startsWith("{")) {
                try {
                    JSONObject obj = new JSONObject(trimmed);
                    for (String k : new String[]{"answer", "summary", "content", "message", "text"}) {
                        if (obj.has(k) && obj.opt(k) instanceof String && !obj.optString(k).trim().isEmpty()) {
                            return obj.optString(k).trim();
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (!trimmed.toLowerCase().contains("<html") && !trimmed.toLowerCase().contains("<!doctype")) {
                return trimmed;
            }
            return "";
        }
    }
}
