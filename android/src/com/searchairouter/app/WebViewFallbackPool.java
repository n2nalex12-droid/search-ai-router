package com.searchairouter.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tier 2 lazy headless Android WebView fallback pool replacing Playwright on mobile.
 * Bounded by a semaphore, blocks heavy image/font/media requests, detects CAPTCHAs immediately,
 * and tears down the WebView cleanly after every query.
 */
public final class WebViewFallbackPool {
    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Semaphore semaphore = new Semaphore(1);

    public WebViewFallbackPool(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static final class WebViewProvider extends ProviderAdapter {
        private final WebViewFallbackPool pool;

        public WebViewProvider(RouterModels.ProviderConfig config, WebViewFallbackPool pool) {
            super(config);
            this.pool = pool;
        }

        @Override
        public RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError {
            long start = System.currentTimeMillis();
            String text = pool.executePrompt(config, prompt);
            assertNoCaptcha(text, "WebView response");
            if (text == null || text.trim().isEmpty()) {
                throw new RouterModels.EmptyResponseError(config.name, "WebView extracted empty text");
            }
            return new RouterModels.ProviderResult(
                    config.name, config.tier, text.trim(), System.currentTimeMillis() - start);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    public String executePrompt(RouterModels.ProviderConfig cfg, String prompt)
            throws RouterModels.ProviderError {
        boolean acquired = false;
        final AtomicReference<WebView> webViewRef = new AtomicReference<>();
        try {
            acquired = semaphore.tryAcquire(cfg.timeoutSeconds, TimeUnit.SECONDS);
            if (!acquired) {
                throw new RouterModels.ProviderTimeoutError(cfg.name, "WebView pool busy timeout");
            }

            final CountDownLatch loadLatch = new CountDownLatch(1);
            final AtomicReference<String> currentUrl = new AtomicReference<>("");

            mainHandler.post(() -> {
                WebView wv = new WebView(appContext);
                WebSettings ws = wv.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setUserAgentString("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36");
                ws.setBlockNetworkImage(true);
                ws.setLoadsImagesAutomatically(false);
                wv.setWebViewClient(new WebViewClient() {
                    @Override
                    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                        String path = request.getUrl().getPath();
                        if (path != null) {
                            String lower = path.toLowerCase();
                            if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                                    || lower.endsWith(".webp") || lower.endsWith(".woff2") || lower.endsWith(".mp4")) {
                                return new WebResourceResponse("text/plain", "UTF-8",
                                        new ByteArrayInputStream(new byte[0]));
                            }
                        }
                        return super.shouldInterceptRequest(view, request);
                    }

                    @Override
                    public void onPageFinished(WebView view, String url) {
                        currentUrl.set(url == null ? "" : url);
                        loadLatch.countDown();
                    }
                });
                webViewRef.set(wv);
                String targetUrl = cfg.endpointUrl;
                String cleanQ = HttpSearchProviders.extractCleanQuery(prompt);
                if (targetUrl.contains("google.com/search")) {
                    try {
                        targetUrl = targetUrl + (targetUrl.contains("?") ? "&" : "?")
                                + "q=" + java.net.URLEncoder.encode(cleanQ, "UTF-8");
                    } catch (Exception ignored) {}
                }
                wv.loadUrl(targetUrl);
            });

            if (!loadLatch.await(Math.min(20, cfg.timeoutSeconds), TimeUnit.SECONDS)) {
                throw new RouterModels.ProviderTimeoutError(cfg.name, "WebView navigation timed out");
            }

            String navUrl = currentUrl.get().toLowerCase();
            for (String ind : cfg.captchaIndicators) {
                if (navUrl.contains(ind.toLowerCase())) {
                    throw new RouterModels.CaptchaDetectedError(cfg.name, "CAPTCHA detected in URL");
                }
            }

            if (!cfg.endpointUrl.contains("google.com/search")) {
                // Inject prompt into configured selector with up to 8s SPA hydration wait
                String cleanQ = HttpSearchProviders.extractCleanQuery(prompt);
                String quotedPrompt = JSONObject.quote(cleanQ);
                String quotedInput = JSONObject.quote(cfg.inputSelector);
                String quotedSubmit = JSONObject.quote(cfg.submitSelector);
                String injectJs = "(function(){"
                        + "var el=document.querySelector(" + quotedInput + ");"
                        + "if(!el) return 'NO_INPUT';"
                        + "el.focus();"
                        + "if('value' in el){ el.value=" + quotedPrompt + "; el.dispatchEvent(new Event('input',{bubbles:true})); }"
                        + "else { el.innerText=" + quotedPrompt + "; }"
                        + "var btn=document.querySelector(" + quotedSubmit + ");"
                        + "if(btn){ btn.click(); } else { el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true})); }"
                        + "return 'SUBMITTED';"
                        + "})()";

                String injectRes = "NO_INPUT";
                for (int tries = 0; tries < 16; tries++) {
                    injectRes = evalJs(webViewRef.get(), injectJs);
                    if (injectRes.contains("SUBMITTED")) break;
                    Thread.sleep(500);
                }
                if (!injectRes.contains("SUBMITTED")) {
                    throw new RouterModels.ProviderUnavailableError(cfg.name, "Input selector not found after 8s wait");
                }
            }

            // Poll response container until text stabilizes
            long deadline = System.currentTimeMillis() + (cfg.timeoutSeconds * 1000L);
            String lastText = "";
            int stableCount = 0;
            String quotedResp = JSONObject.quote(cfg.responseSelector);
            String pollJs = "(function(){"
                    + "var body=(document.body && document.body.innerText || '').toLowerCase();"
                    + "var nodes=document.querySelectorAll(" + quotedResp + ");"
                    + "var txt=nodes.length? (nodes[nodes.length-1].innerText||'') : '';"
                    + "return JSON.stringify({text:txt, bodySnippet:body.substring(0,800)});"
                    + "})()";

            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(500);
                String raw = evalJs(webViewRef.get(), pollJs);
                if (raw.isEmpty() || "null".equals(raw)) continue;
                String unquoted = unwrapJsString(raw);
                try {
                    JSONObject obj = new JSONObject(unquoted);
                    String snippet = obj.optString("bodySnippet", "").toLowerCase();
                    for (String ind : cfg.captchaIndicators) {
                        if (snippet.contains(ind.toLowerCase())) {
                            throw new RouterModels.CaptchaDetectedError(cfg.name, "CAPTCHA/block in WebView DOM");
                        }
                    }
                    String text = obj.optString("text", "").trim();
                    if (!text.isEmpty()) {
                        if (text.equals(lastText)) {
                            stableCount++;
                            if (stableCount >= 2) return text;
                        } else {
                            lastText = text;
                            stableCount = 0;
                        }
                    }
                } catch (RouterModels.CaptchaDetectedError e) {
                    throw e;
                } catch (Exception ignored) {}
            }

            if (!lastText.isEmpty()) return lastText;
            throw new RouterModels.ProviderTimeoutError(cfg.name, "Timed out waiting for WebView response");
        } catch (RouterModels.ProviderError e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RouterModels.ProviderUnavailableError(cfg.name, "Interrupted");
        } catch (Exception e) {
            throw new RouterModels.ProviderUnavailableError(cfg.name, "WebView error: " + e.getMessage());
        } finally {
            WebView wv = webViewRef.get();
            if (wv != null) {
                mainHandler.post(() -> {
                    try {
                        wv.stopLoading();
                        wv.destroy();
                    } catch (Exception ignored) {}
                });
            }
            if (acquired) semaphore.release();
        }
    }

    private String evalJs(WebView wv, String script) throws InterruptedException {
        if (wv == null) return "";
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>("");
        mainHandler.post(() -> wv.evaluateJavascript(script, val -> {
            result.set(val == null ? "" : val);
            latch.countDown();
        }));
        latch.await(5, TimeUnit.SECONDS);
        return result.get();
    }

    private static String unwrapJsString(String jsResult) {
        String s = jsResult.trim();
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
            try {
                return new JSONObject("{\"v\":" + s + "}").getString("v");
            } catch (Exception ignored) {}
        }
        return s;
    }
}
