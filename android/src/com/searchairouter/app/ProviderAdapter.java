package com.searchairouter.app;

/**
 * Base contract for Tier 1 (HTTP) and Tier 2 (Android WebView) Search-AI provider adapters.
 */
public abstract class ProviderAdapter {
    public final RouterModels.ProviderConfig config;

    protected ProviderAdapter(RouterModels.ProviderConfig config) {
        this.config = config;
    }

    public abstract RouterModels.ProviderResult generate(String prompt) throws RouterModels.ProviderError;

    public void close() {}

    protected void checkHttpStatus(int statusCode, String bodyPreview) throws RouterModels.ProviderError {
        String preview = bodyPreview == null ? "" : bodyPreview.substring(0, Math.min(160, bodyPreview.length()));
        if (statusCode == 429) {
            throw new RouterModels.RateLimitError(config.name, "HTTP 429 rate limited: " + preview);
        }
        if (statusCode == 403 || statusCode == 503) {
            if (containsCaptcha(bodyPreview)) {
                throw new RouterModels.CaptchaDetectedError(config.name, "HTTP " + statusCode + " CAPTCHA/challenge detected");
            }
            throw new RouterModels.ProviderUnavailableError(config.name, "HTTP " + statusCode + " blocked/unavailable");
        }
        if (statusCode >= 400) {
            throw new RouterModels.ProviderUnavailableError(config.name, "HTTP " + statusCode + " error");
        }
    }

    protected boolean containsCaptcha(String text) {
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase();
        for (String ind : config.captchaIndicators) {
            if (lower.contains(ind.toLowerCase())) return true;
        }
        return false;
    }

    protected void assertNoCaptcha(String text, String context) throws RouterModels.CaptchaDetectedError {
        if (containsCaptcha(text)) {
            throw new RouterModels.CaptchaDetectedError(config.name, "CAPTCHA/anti-bot block in " + context);
        }
    }
}
