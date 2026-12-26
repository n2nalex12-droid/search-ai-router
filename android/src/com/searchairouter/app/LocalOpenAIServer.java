package com.searchairouter.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded OpenAI-compatible HTTP/1.1 server running locally on 127.0.0.1:8000.
 */
public final class LocalOpenAIServer {
    private final String host;
    private final int port;
    private final PromptCompiler compiler;
    private final SearchAIRouterEngine router;
    private ServerSocket serverSocket;
    private ExecutorService executor;
    private volatile boolean running = false;

    public LocalOpenAIServer(String host, int port, PromptCompiler compiler, SearchAIRouterEngine router) {
        this.host = host;
        this.port = port;
        this.compiler = compiler;
        this.router = router;
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket(port, 32, InetAddress.getByName(host));
        executor = Executors.newCachedThreadPool();
        running = true;
        executor.execute(() -> {
            while (running) {
                try {
                    Socket client = serverSocket.accept();
                    executor.execute(() -> handleClient(client));
                } catch (IOException e) {
                    if (!running) break;
                }
            }
        });
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(60000);
            InputStream in = s.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.trim().isEmpty()) return;

            String[] parts = requestLine.trim().split("\\s+");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase();
            String path = parts[1].split("\\?")[0];

            int contentLength = 0;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException ignored) {}
                }
            }

            StringBuilder bodySb = new StringBuilder();
            if (contentLength > 0) {
                char[] buf = new char[contentLength];
                int readTotal = 0;
                while (readTotal < contentLength) {
                    int n = reader.read(buf, readTotal, contentLength - readTotal);
                    if (n == -1) break;
                    readTotal += n;
                }
                bodySb.append(buf, 0, readTotal);
            }

            OutputStream out = s.getOutputStream();
            if ("GET".equals(method) && "/health".equals(path)) {
                sendJson(out, 200, "OK", router.getHealthSnapshot().toString(), null);
                return;
            }
            if ("GET".equals(method) && "/v1/models".equals(path)) {
                sendJson(out, 200, "OK", buildModelsJson().toString(), null);
                return;
            }
            if ("POST".equals(method) && "/v1/chat/completions".equals(path)) {
                handleChatCompletions(out, bodySb.toString());
                return;
            }
            if ("POST".equals(method) && "/v1/facts".equals(path)) {
                handleFacts(out, bodySb.toString());
                return;
            }
            sendJson(out, 404, "Not Found",
                    "{\"error\":{\"message\":\"Route not found\",\"type\":\"invalid_request_error\"}}", null);
        } catch (Exception ignored) {}
    }

    private JSONObject buildModelsJson() throws Exception {
        long created = System.currentTimeMillis() / 1000L;
        JSONArray data = new JSONArray();
        data.put(new JSONObject().put("id", "auto").put("object", "model").put("created", created).put("owned_by", "search-ai-router"));
        data.put(new JSONObject().put("id", "search-ai-auto").put("object", "model").put("created", created).put("owned_by", "search-ai-router"));
        for (String name : router.getProviderNames()) {
            data.put(new JSONObject().put("id", "search-ai/" + name).put("object", "model").put("created", created).put("owned_by", name));
        }
        return new JSONObject().put("object", "list").put("data", data);
    }

    private void handleFacts(OutputStream out, String rawBody) throws Exception {
        String query = "";
        try {
            JSONObject req = new JSONObject(rawBody);
            query = req.optString("query", req.optString("q", "")).trim();
        } catch (Exception ignored) {}
        if (query.isEmpty()) {
            sendJson(out, 400, "Bad Request",
                    "{\"error\":{\"message\":\"Missing 'query' field\",\"type\":\"invalid_request_error\"}}", null);
            return;
        }
        java.util.List<HttpSearchProviders.FactLookupService.FactResult> facts =
                HttpSearchProviders.FactLookupService.lookup(query);
        JSONArray arr = new JSONArray();
        for (HttpSearchProviders.FactLookupService.FactResult f : facts) {
            arr.put(new JSONObject()
                    .put("source", f.source)
                    .put("title", f.title)
                    .put("text", f.text));
        }
        JSONObject resp = new JSONObject().put("query", query).put("facts", arr);
        sendJson(out, 200, "OK", resp.toString(), null);
    }

    private void handleChatCompletions(OutputStream out, String rawBody) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(rawBody);
        } catch (Exception e) {
            sendJson(out, 400, "Bad Request",
                    "{\"error\":{\"message\":\"Invalid JSON body\",\"type\":\"invalid_request_error\"}}", null);
            return;
        }

        String model = req.optString("model", "auto");
        boolean stream = req.optBoolean("stream", false);
        JSONArray tools = req.optJSONArray("tools");
        String compiled = compiler.compile(req);

        String preferred = null;
        if (!model.isEmpty() && !"auto".equals(model) && !"search-ai-auto".equals(model)) {
            String candidate = model.startsWith("search-ai/") ? model.substring(10) : model;
            if (router.getProviderNames().contains(candidate)) preferred = candidate;
        }

        RouterModels.ProviderResult result;
        try {
            result = router.routeRequest(compiled, preferred);
        } catch (RouterModels.AllProvidersExhaustedError e) {
            JSONObject err = new JSONObject().put("error", new JSONObject()
                    .put("message", e.getMessage())
                    .put("type", "service_unavailable")
                    .put("code", "providers_exhausted"));
            sendJson(out, 503, "Service Unavailable", err.toString(),
                    "Retry-After: " + e.retryAfterSeconds + "\r\n");
            return;
        }

        RouterModels.ParsedCompletion parsed = ResponseParser.parse(result.rawText, tools);
        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        long created = System.currentTimeMillis() / 1000L;
        String modelLabel = "search-ai/" + result.providerName;

        if (stream) {
            sendSseCompletion(out, id, created, modelLabel, parsed);
            return;
        }

        JSONObject msg = new JSONObject().put("role", "assistant");
        if (!parsed.toolCalls.isEmpty()) {
            msg.put("content", JSONObject.NULL);
            JSONArray tcArr = new JSONArray();
            for (RouterModels.ParsedToolCall tc : parsed.toolCalls) {
                tcArr.put(new JSONObject()
                        .put("id", tc.id)
                        .put("type", "function")
                        .put("function", new JSONObject()
                                .put("name", tc.name)
                                .put("arguments", tc.argumentsJson)));
            }
            msg.put("tool_calls", tcArr);
        } else {
            msg.put("content", parsed.content == null ? "" : parsed.content);
        }

        int promptTok = Math.max(1, (compiled.length() + 3) / 4);
        int compTok = Math.max(1, ((parsed.content == null ? 24 : parsed.content.length()) + 3) / 4);

        JSONObject resp = new JSONObject()
                .put("id", id)
                .put("object", "chat.completion")
                .put("created", created)
                .put("model", modelLabel)
                .put("choices", new JSONArray().put(new JSONObject()
                        .put("index", 0)
                        .put("message", msg)
                        .put("finish_reason", parsed.finishReason)))
                .put("usage", new JSONObject()
                        .put("prompt_tokens", promptTok)
                        .put("completion_tokens", compTok)
                        .put("total_tokens", promptTok + compTok));
        sendJson(out, 200, "OK", resp.toString(), null);
    }

    private void sendSseCompletion(
            OutputStream out, String id, long created, String modelLabel, RouterModels.ParsedCompletion parsed
    ) throws Exception {
        String headers = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        writeChunk(out, id, created, modelLabel, new JSONObject().put("role", "assistant"), null);
        if (!parsed.toolCalls.isEmpty()) {
            JSONArray deltas = new JSONArray();
            for (int i = 0; i < parsed.toolCalls.size(); i++) {
                RouterModels.ParsedToolCall tc = parsed.toolCalls.get(i);
                deltas.put(new JSONObject().put("index", i).put("id", tc.id).put("type", "function")
                        .put("function", new JSONObject().put("name", tc.name).put("arguments", tc.argumentsJson)));
            }
            writeChunk(out, id, created, modelLabel, new JSONObject().put("tool_calls", deltas), null);
        } else if (parsed.content != null && !parsed.content.isEmpty()) {
            writeChunk(out, id, created, modelLabel, new JSONObject().put("content", parsed.content), null);
        }
        writeChunk(out, id, created, modelLabel, new JSONObject(), parsed.finishReason);
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void writeChunk(
            OutputStream out, String id, long created, String model, JSONObject delta, String finishReason
    ) throws Exception {
        JSONObject payload = new JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", new JSONArray().put(new JSONObject()
                        .put("index", 0)
                        .put("delta", delta)
                        .put("finish_reason", finishReason == null ? JSONObject.NULL : finishReason)));
        out.write(("data: " + payload + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void sendJson(
            OutputStream out, int status, String reason, String body, String extraHeaders
    ) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + (extraHeaders == null ? "" : extraHeaders)
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }
}
