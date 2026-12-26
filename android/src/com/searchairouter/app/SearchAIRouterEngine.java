package com.searchairouter.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thread-safe Tier 1 (HTTP) -> Tier 2 (WebView) round-robin rotation engine with cooldowns.
 */
public final class SearchAIRouterEngine {
    public interface EventListener {
        void onLogUpdated();
    }

    private final RouterConfig config;
    private final Map<String, ProviderAdapter> providers = new LinkedHashMap<>();
    private final Map<String, RouterModels.ProviderState> states = new LinkedHashMap<>();
    private final List<String> tier1 = new ArrayList<>();
    private final List<String> tier2 = new ArrayList<>();
    private int cursor1 = 0;
    private int cursor2 = 0;
    private final Deque<String> eventLog = new ArrayDeque<>();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private volatile EventListener listener;

    public SearchAIRouterEngine(RouterConfig config, List<ProviderAdapter> adapters) {
        this.config = config;
        for (ProviderAdapter a : adapters) {
            providers.put(a.config.name, a);
            states.put(a.config.name, new RouterModels.ProviderState(a.config.name, a.config.tier));
            if (a.config.tier == 1) tier1.add(a.config.name);
            else tier2.add(a.config.name);
        }
    }

    public void setEventListener(EventListener listener) {
        this.listener = listener;
    }

    public List<String> getProviderNames() {
        return new ArrayList<>(providers.keySet());
    }

    public synchronized String getRecentLogs() {
        StringBuilder sb = new StringBuilder();
        for (String line : eventLog) {
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    public synchronized void resetCooldowns() {
        for (RouterModels.ProviderState st : states.values()) {
            st.status = "HEALTHY";
            st.cooldownUntilMs = 0L;
            st.consecutiveFailures = 0;
            st.lastError = null;
        }
        recordEvent("cooldowns_reset all=true");
    }

    private void recordEvent(String msg) {
        String line = "[" + timeFmt.format(new Date()) + "] " + msg;
        synchronized (eventLog) {
            eventLog.addFirst(line);
            while (eventLog.size() > 60) eventLog.removeLast();
        }
        EventListener l = listener;
        if (l != null) l.onLogUpdated();
    }

    private static String shortReason(String s) {
        if (s == null) return "unknown";
        String clean = s.replace('\n', ' ').replace('\r', ' ').trim();
        return clean.length() > 100 ? clean.substring(0, 100) + "..." : clean;
    }

    private void refreshCooldownsLocked(long nowMs) {
        for (RouterModels.ProviderState st : states.values()) {
            if ("COOLDOWN".equals(st.status) && nowMs >= st.cooldownUntilMs) {
                st.status = "HEALTHY";
                st.cooldownUntilMs = 0L;
                recordEvent("provider_recovered provider=" + st.name + " tier=" + st.tier);
            }
        }
    }

    private List<String> buildCandidatesLocked(long nowMs, String preferred) {
        refreshCooldownsLocked(nowMs);
        List<String> ordered = new ArrayList<>();
        cursor1 = appendHealthyTierLocked(tier1, cursor1, ordered);
        cursor2 = appendHealthyTierLocked(tier2, cursor2, ordered);
        if (preferred != null && states.containsKey(preferred)
                && "HEALTHY".equals(states.get(preferred).status)) {
            ordered.remove(preferred);
            ordered.add(0, preferred);
        }
        return ordered;
    }

    private int appendHealthyTierLocked(List<String> names, int cursor, List<String> out) {
        if (names.isEmpty()) return cursor;
        int start = cursor % names.size();
        int nextCursor = cursor;
        boolean advanced = false;
        for (int off = 0; off < names.size(); off++) {
            int idx = (start + off) % names.size();
            String name = names.get(idx);
            if ("HEALTHY".equals(states.get(name).status)) {
                out.add(name);
                if (!advanced) {
                    nextCursor = (idx + 1) % names.size();
                    advanced = true;
                }
            }
        }
        return nextCursor;
    }

    private int computeRetryAfterLocked(long nowMs) {
        long earliest = Long.MAX_VALUE;
        for (RouterModels.ProviderState st : states.values()) {
            if ("COOLDOWN".equals(st.status) && st.cooldownUntilMs < earliest) {
                earliest = st.cooldownUntilMs;
            }
        }
        if (earliest == Long.MAX_VALUE) return config.defaultCooldownSeconds;
        return Math.max(1, (int) Math.round((earliest - nowMs) / 1000.0));
    }

    public RouterModels.ProviderResult routeRequest(String compiledPrompt, String preferred)
            throws RouterModels.AllProvidersExhaustedError {
        List<String> candidates;
        synchronized (this) {
            long now = System.currentTimeMillis();
            candidates = buildCandidatesLocked(now, preferred);
            if (candidates.isEmpty()) {
                throw new RouterModels.AllProvidersExhaustedError(computeRetryAfterLocked(now));
            }
        }

        int maxAttempts = Math.min(config.maxAttemptsPerRequest, candidates.size());
        for (int i = 0; i < maxAttempts; i++) {
            String name = candidates.get(i);
            ProviderAdapter adapter = providers.get(name);
            synchronized (this) {
                states.get(name).totalRequests++;
            }
            recordEvent("provider_selected provider=" + name + " tier=" + adapter.config.tier
                    + " attempt=" + (i + 1) + "/" + maxAttempts);
            try {
                RouterModels.ProviderResult res = adapter.generate(compiledPrompt);
                if (res.rawText == null || res.rawText.trim().isEmpty()) {
                    throw new RouterModels.EmptyResponseError(name, "Empty output");
                }
                synchronized (this) {
                    RouterModels.ProviderState st = states.get(name);
                    st.consecutiveFailures = 0;
                    st.lastError = null;
                }
                recordEvent("provider_success provider=" + name + " latency_ms=" + res.latencyMs);
                return res;
            } catch (RouterModels.ProviderError e) {
                int cooldownSec;
                if (e.cooldownOverride != null && e.cooldownOverride > 0) {
                    cooldownSec = e.cooldownOverride;
                } else if (e instanceof RouterModels.CaptchaDetectedError) {
                    cooldownSec = Math.max(config.captchaCooldownSeconds, adapter.config.cooldownSeconds);
                } else {
                    cooldownSec = adapter.config.cooldownSeconds;
                }
                synchronized (this) {
                    RouterModels.ProviderState st = states.get(name);
                    st.status = "COOLDOWN";
                    st.cooldownUntilMs = System.currentTimeMillis() + (cooldownSec * 1000L);
                    st.consecutiveFailures++;
                    st.totalFailures++;
                    st.lastError = e.getClass().getSimpleName() + ": " + e.reason;
                }
                recordEvent("provider_failed provider=" + name + " error=" + e.getClass().getSimpleName()
                        + " cooldown=" + cooldownSec + "s");
                if (i + 1 < maxAttempts) {
                    recordEvent("failover_retry from=" + name + " to=" + candidates.get(i + 1));
                }
            }
        }

        synchronized (this) {
            throw new RouterModels.AllProvidersExhaustedError(
                    computeRetryAfterLocked(System.currentTimeMillis()));
        }
    }

    public synchronized JSONObject getHealthSnapshot() {
        long now = System.currentTimeMillis();
        refreshCooldownsLocked(now);
        JSONArray arr = new JSONArray();
        int healthy = 0;
        for (RouterModels.ProviderState st : states.values()) {
            int rem = 0;
            if ("COOLDOWN".equals(st.status)) {
                rem = Math.max(0, (int) Math.round((st.cooldownUntilMs - now) / 1000.0));
            } else {
                healthy++;
            }
            try {
                arr.put(new JSONObject()
                        .put("name", st.name)
                        .put("tier", st.tier)
                        .put("status", st.status)
                        .put("cooldown_remaining_seconds", rem)
                        .put("consecutive_failures", st.consecutiveFailures)
                        .put("total_requests", st.totalRequests)
                        .put("total_failures", st.totalFailures)
                        .put("last_error", st.lastError == null ? JSONObject.NULL : st.lastError));
            } catch (Exception ignored) {}
        }
        String overall = healthy == 0 ? "exhausted" : (healthy < states.size() ? "degraded" : "ok");
        JSONObject out = new JSONObject();
        try {
            out.put("status", overall);
            out.put("healthy_providers", healthy);
            out.put("total_providers", states.size());
            out.put("providers", arr);
        } catch (Exception ignored) {}
        return out;
    }

    public void close() {
        for (ProviderAdapter a : providers.values()) {
            a.close();
        }
    }
}
