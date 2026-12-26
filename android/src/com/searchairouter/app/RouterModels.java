package com.searchairouter.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Core internal data models and exception hierarchy mirroring the Python router.
 */
public final class RouterModels {
    private RouterModels() {}

    public static class ProviderError extends Exception {
        public final String providerName;
        public final String reason;
        public final Integer cooldownOverride;

        public ProviderError(String providerName, String reason) {
            this(providerName, reason, null);
        }

        public ProviderError(String providerName, String reason, Integer cooldownOverride) {
            super("[" + providerName + "] " + reason);
            this.providerName = providerName;
            this.reason = reason;
            this.cooldownOverride = cooldownOverride;
        }
    }

    public static class CaptchaDetectedError extends ProviderError {
        public CaptchaDetectedError(String providerName, String reason) {
            super(providerName, reason);
        }
    }

    public static class RateLimitError extends ProviderError {
        public RateLimitError(String providerName, String reason) {
            super(providerName, reason);
        }

        public RateLimitError(String providerName, String reason, Integer cooldownOverride) {
            super(providerName, reason, cooldownOverride);
        }
    }

    public static class ProviderTimeoutError extends ProviderError {
        public ProviderTimeoutError(String providerName, String reason) {
            super(providerName, reason);
        }
    }

    public static class EmptyResponseError extends ProviderError {
        public EmptyResponseError(String providerName, String reason) {
            super(providerName, reason);
        }
    }

    public static class ProviderUnavailableError extends ProviderError {
        public ProviderUnavailableError(String providerName, String reason) {
            super(providerName, reason);
        }
    }

    public static class AllProvidersExhaustedError extends Exception {
        public final int retryAfterSeconds;

        public AllProvidersExhaustedError(int retryAfterSeconds) {
            super("All search-AI providers are temporarily unavailable or on cooldown. Retry after "
                    + Math.max(1, retryAfterSeconds) + "s.");
            this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        }
    }

    public static final class ProviderConfig {
        public final String name;
        public final String type;
        public final int tier;
        public final int timeoutSeconds;
        public final int cooldownSeconds;
        public final String endpointUrl;
        public final String statusUrl;
        public final String modelHint;
        public final String inputSelector;
        public final String submitSelector;
        public final String responseSelector;
        public final List<String> captchaIndicators;

        public ProviderConfig(
                String name,
                String type,
                int tier,
                int timeoutSeconds,
                int cooldownSeconds,
                String endpointUrl,
                String statusUrl,
                String modelHint,
                String inputSelector,
                String submitSelector,
                String responseSelector,
                List<String> captchaIndicators
        ) {
            this.name = name;
            this.type = type;
            this.tier = tier;
            this.timeoutSeconds = timeoutSeconds;
            this.cooldownSeconds = cooldownSeconds;
            this.endpointUrl = endpointUrl;
            this.statusUrl = statusUrl;
            this.modelHint = modelHint;
            this.inputSelector = inputSelector;
            this.submitSelector = submitSelector;
            this.responseSelector = responseSelector;
            this.captchaIndicators = captchaIndicators == null
                    ? Collections.emptyList()
                    : new ArrayList<>(captchaIndicators);
        }
    }

    public static final class ProviderResult {
        public final String providerName;
        public final int tier;
        public final String rawText;
        public final long latencyMs;

        public ProviderResult(String providerName, int tier, String rawText, long latencyMs) {
            this.providerName = providerName;
            this.tier = tier;
            this.rawText = rawText;
            this.latencyMs = latencyMs;
        }
    }

    public static final class ProviderState {
        public final String name;
        public final int tier;
        public String status = "HEALTHY";
        public long cooldownUntilMs = 0L;
        public int consecutiveFailures = 0;
        public int totalRequests = 0;
        public int totalFailures = 0;
        public String lastError = null;

        public ProviderState(String name, int tier) {
            this.name = name;
            this.tier = tier;
        }
    }

    public static final class ParsedToolCall {
        public final String id;
        public final String name;
        public final String argumentsJson;

        public ParsedToolCall(String id, String name, String argumentsJson) {
            this.id = id;
            this.name = name;
            this.argumentsJson = argumentsJson;
        }
    }

    public static final class ParsedCompletion {
        public final String content;
        public final List<ParsedToolCall> toolCalls;
        public final String finishReason;
        public final String warning;

        public ParsedCompletion(String content, List<ParsedToolCall> toolCalls, String finishReason, String warning) {
            this.content = content;
            this.toolCalls = toolCalls == null ? Collections.emptyList() : toolCalls;
            this.finishReason = finishReason;
            this.warning = warning;
        }
    }
}
