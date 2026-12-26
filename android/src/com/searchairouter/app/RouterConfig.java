package com.searchairouter.app;

import android.content.Context;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Default & YAML-backed configuration loader for the Android Search-AI Router.
 */
public final class RouterConfig {
    public String host = "127.0.0.1";
    public int port = 8000;
    public int maxPromptChars = 12000;
    public int maxHistoryMessages = 12;
    public int maxToolOutputChars = 2000;
    public int maxAttemptsPerRequest = 6;
    public int defaultCooldownSeconds = 300;
    public int captchaCooldownSeconds = 600;
    public final List<RouterModels.ProviderConfig> providers = new ArrayList<>();

    public static RouterConfig load(Context context) {
        RouterConfig cfg = new RouterConfig();
        // Parse server/compiler/router scalars from assets/config.yaml if present
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(context.getAssets().open("config.yaml"), "UTF-8"))) {
            String section = "";
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                if (!line.startsWith(" ") && trimmed.endsWith(":")) {
                    section = trimmed.substring(0, trimmed.length() - 1);
                    continue;
                }
                int colon = trimmed.indexOf(':');
                if (colon <= 0) continue;
                String key = trimmed.substring(0, colon).trim();
                String val = trimmed.substring(colon + 1).trim().replace("\"", "");
                if ("server".equals(section)) {
                    if ("host".equals(key)) cfg.host = val;
                    else if ("port".equals(key)) cfg.port = parseInt(val, cfg.port);
                } else if ("compiler".equals(section)) {
                    if ("max_prompt_chars".equals(key)) cfg.maxPromptChars = parseInt(val, cfg.maxPromptChars);
                    else if ("max_history_messages".equals(key)) cfg.maxHistoryMessages = parseInt(val, cfg.maxHistoryMessages);
                    else if ("max_tool_output_chars".equals(key)) cfg.maxToolOutputChars = parseInt(val, cfg.maxToolOutputChars);
                } else if ("router".equals(section)) {
                    if ("max_attempts_per_request".equals(key)) cfg.maxAttemptsPerRequest = parseInt(val, cfg.maxAttemptsPerRequest);
                    else if ("default_cooldown_seconds".equals(key)) cfg.defaultCooldownSeconds = parseInt(val, cfg.defaultCooldownSeconds);
                    else if ("captcha_cooldown_seconds".equals(key)) cfg.captchaCooldownSeconds = parseInt(val, cfg.captchaCooldownSeconds);
                }
            }
        } catch (Exception ignored) {
            // Fall back to safe defaults above.
        }

        List<String> commonIndicators = Arrays.asList(
                "captcha", "verify you are human", "unusual traffic",
                "cf-challenge", "challenge-platform", "recaptcha", "hcaptcha", "/sorry/index"
        );

        cfg.providers.add(new RouterModels.ProviderConfig(
                "pollinations_ai", "pollinations_ai", 1, 50, 45,
                "https://text.pollinations.ai/openai",
                null,
                "openai-fast",
                "", "", "",
                commonIndicators
        ));

        cfg.providers.add(new RouterModels.ProviderConfig(
                "llm7_gpt_oss", "llm7_ai", 1, 45, 60,
                "https://api.llm7.io/v1/chat/completions",
                null,
                "gpt-oss:20b",
                "", "", "",
                commonIndicators
        ));

        cfg.providers.add(new RouterModels.ProviderConfig(
                "llm7_mistral", "llm7_ai", 1, 45, 60,
                "https://api.llm7.io/v1/chat/completions",
                null,
                "mistral-Nemo-Instruct-2407",
                "", "", "",
                commonIndicators
        ));

        cfg.providers.add(new RouterModels.ProviderConfig(
                "bing_copilot", "bing_copilot", 2, 35, cfg.captchaCooldownSeconds,
                "https://copilot.microsoft.com/",
                null,
                null,
                "textarea#userInput, textarea[placeholder*='Message'], div[contenteditable='true']",
                "button[type='submit'], button[aria-label*='Submit'], button[aria-label*='Send']",
                "div[data-content='ai-message'], cib-message-group[source='bot'], .ac-textBlock",
                commonIndicators
        ));

        cfg.providers.add(new RouterModels.ProviderConfig(
                "google_ai", "google_ai", 2, 35, cfg.captchaCooldownSeconds,
                "https://www.google.com/search?udm=50",
                null,
                null,
                "textarea[name='q'], textarea[aria-label*='Ask'], div[contenteditable='true']",
                "button[type='submit'], button[aria-label*='Search'], button[aria-label*='Send']",
                "div[data-attrid='ai_overview'], div.WaaZC, div[data-subtree='aim'], div#search",
                commonIndicators
        ));

        return cfg;
    }

    private static int parseInt(String val, int fallback) {
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
