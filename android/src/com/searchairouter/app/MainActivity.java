package com.searchairouter.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Clean native dashboard for controlling and testing the local Search-AI Router on Android.
 */
public class MainActivity extends Activity {
    private static final int BG_DARK = Color.parseColor("#0F172A");
    private static final int CARD_BG = Color.parseColor("#1E293B");
    private static final int ACCENT = Color.parseColor("#38BDF8");
    private static final int GREEN = Color.parseColor("#22C55E");
    private static final int AMBER = Color.parseColor("#F59E0B");
    private static final int RED = Color.parseColor("#EF4444");
    private static final int TEXT_PRIMARY = Color.parseColor("#F8FAFC");
    private static final int TEXT_MUTED = Color.parseColor("#94A3B8");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusBadge;
    private TextView urlText;
    private TextView healthText;
    private TextView logText;
    private TextView testOutput;
    private EditText promptInput;
    private Button toggleBtn;

    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        startServiceIntent(RouterForegroundService.ACTION_START);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refreshTask);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refreshTask);
        super.onPause();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG_DARK);
        scroll.setFitsSystemWindows(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int statusBarPx = getStatusBarHeight();
        root.setPadding(dp(16), statusBarPx + dp(18), dp(16), dp(32));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? insets.getInsets(android.view.WindowInsets.Type.systemBars()).top
                    : insets.getSystemWindowInsetTop();
            int bottom = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
                    : insets.getSystemWindowInsetBottom();
            root.setPadding(dp(16), Math.max(statusBarPx, top) + dp(16), dp(16), Math.max(dp(24), bottom + dp(16)));
            return insets;
        });

        // Header
        TextView title = new TextView(this);
        title.setText("Search-AI Router");
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Local OpenAI-Compatible Backend • Zero Paid LLM Keys");
        subtitle.setTextColor(TEXT_MUTED);
        subtitle.setTextSize(13);
        subtitle.setPadding(0, dp(4), 0, dp(16));
        root.addView(subtitle);

        // Server Status Card
        LinearLayout statusCard = makeCard();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        statusBadge = new TextView(this);
        statusBadge.setText("● STOPPED");
        statusBadge.setTextColor(RED);
        statusBadge.setTextSize(14);
        statusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        statusRow.addView(statusBadge, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        toggleBtn = makeButton("Start Server", ACCENT, Color.parseColor("#0F172A"));
        toggleBtn.setOnClickListener(v -> {
            if (isServerRunning()) {
                startServiceIntent(RouterForegroundService.ACTION_STOP);
            } else {
                startServiceIntent(RouterForegroundService.ACTION_START);
            }
            handler.postDelayed(this::refreshUi, 350);
        });
        statusRow.addView(toggleBtn);
        statusCard.addView(statusRow);

        urlText = new TextView(this);
        urlText.setText("base_url: http://127.0.0.1:8000/v1\napi_key:  local-none\nmodel:    auto");
        urlText.setTextColor(TEXT_PRIMARY);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextSize(12);
        urlText.setPadding(0, dp(12), 0, dp(10));
        statusCard.addView(urlText);

        Button copyBtn = makeButton("Copy Base URL", Color.parseColor("#334155"), TEXT_PRIMARY);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Base URL", "http://127.0.0.1:8000/v1"));
                Toast.makeText(this, "Copied http://127.0.0.1:8000/v1", Toast.LENGTH_SHORT).show();
            }
        });
        statusCard.addView(copyBtn);
        root.addView(statusCard, cardParams());

        // Provider Health Card
        LinearLayout healthCard = makeCard();
        LinearLayout hHeader = new LinearLayout(this);
        hHeader.setOrientation(LinearLayout.HORIZONTAL);
        hHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView hTitle = makeSectionTitle("Provider Health (Tier 1 HTTP → Tier 2 WebView)");
        hHeader.addView(hTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button resetBtn = makeButton("Reset", Color.parseColor("#334155"), TEXT_PRIMARY);
        resetBtn.setOnClickListener(v -> {
            if (RouterForegroundService.activeEngine != null) {
                RouterForegroundService.activeEngine.resetCooldowns();
                refreshUi();
            }
        });
        hHeader.addView(resetBtn);
        healthCard.addView(hHeader);

        healthText = new TextView(this);
        healthText.setText("Waiting for router service...");
        healthText.setTextColor(TEXT_PRIMARY);
        healthText.setTypeface(Typeface.MONOSPACE);
        healthText.setTextSize(12);
        healthText.setPadding(0, dp(8), 0, 0);
        healthCard.addView(healthText);
        root.addView(healthCard, cardParams());

        // Quick Test Card
        LinearLayout testCard = makeCard();
        testCard.addView(makeSectionTitle("Quick Test (/v1/chat/completions)"));
        promptInput = new EditText(this);
        promptInput.setHint("Ask a question through the local router...");
        promptInput.setTextColor(TEXT_PRIMARY);
        promptInput.setHintTextColor(TEXT_MUTED);
        promptInput.setBackgroundColor(Color.parseColor("#0F172A"));
        promptInput.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.topMargin = dp(8);
        testCard.addView(promptInput, inputLp);

        Button sendBtn = makeButton("Send Test Prompt", ACCENT, Color.parseColor("#0F172A"));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(8);
        sendBtn.setOnClickListener(v -> runTestQuery());
        testCard.addView(sendBtn, btnLp);

        testOutput = new TextView(this);
        testOutput.setTextColor(TEXT_MUTED);
        testOutput.setTypeface(Typeface.MONOSPACE);
        testOutput.setTextSize(12);
        testOutput.setPadding(0, dp(10), 0, 0);
        testOutput.setText("Response will appear here.");
        testCard.addView(testOutput);
        root.addView(testCard, cardParams());

        // Event Log Card
        LinearLayout logCard = makeCard();
        logCard.addView(makeSectionTitle("Routing & Failover Log"));
        logText = new TextView(this);
        logText.setTextColor(TEXT_MUTED);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextSize(11);
        logText.setPadding(0, dp(8), 0, 0);
        logText.setText("No routing events yet.");
        logCard.addView(logText);
        root.addView(logCard, cardParams());

        scroll.addView(root);
        setContentView(scroll);
    }

    private void runTestQuery() {
        String q = promptInput.getText().toString().trim();
        if (q.isEmpty()) q = "Hello! Explain HTTP status 503 in one sentence.";
        final String query = q;
        testOutput.setTextColor(AMBER);
        testOutput.setText("Sending request to http://127.0.0.1:8000/v1/chat/completions ...");

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("http://127.0.0.1:8000/v1/chat/completions");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer local-none");

                JSONObject body = new JSONObject()
                        .put("model", "auto")
                        .put("messages", new JSONArray().put(new JSONObject()
                                .put("role", "user").put("content", query)));
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                BufferedReader br = new BufferedReader(new InputStreamReader(
                        code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                final String respStr = sb.toString();
                final int finalCode = code;
                handler.post(() -> {
                    testOutput.setTextColor(finalCode == 200 ? GREEN : RED);
                    testOutput.setText("HTTP " + finalCode + ":\n" + respStr);
                    refreshUi();
                });
            } catch (Exception e) {
                handler.post(() -> {
                    testOutput.setTextColor(RED);
                    testOutput.setText("Error: " + e.getMessage());
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void refreshUi() {
        boolean running = isServerRunning();
        statusBadge.setText(running ? "● RUNNING" : "● STOPPED");
        statusBadge.setTextColor(running ? GREEN : RED);
        toggleBtn.setText(running ? "Stop Server" : "Start Server");

        SearchAIRouterEngine engine = RouterForegroundService.activeEngine;
        if (engine != null) {
            JSONObject snap = engine.getHealthSnapshot();
            JSONArray providers = snap.optJSONArray("providers");
            StringBuilder sb = new StringBuilder();
            if (providers != null) {
                for (int i = 0; i < providers.length(); i++) {
                    JSONObject p = providers.optJSONObject(i);
                    if (p == null) continue;
                    String st = p.optString("status");
                    int rem = p.optInt("cooldown_remaining_seconds", 0);
                    sb.append("T").append(p.optInt("tier")).append(" ")
                            .append(p.optString("name"))
                            .append(" [").append(st);
                    if (rem > 0) sb.append(" ").append(rem).append("s");
                    sb.append("] req=").append(p.optInt("total_requests"))
                            .append(" fail=").append(p.optInt("total_failures"))
                            .append("\n");
                    if (!p.isNull("last_error")) {
                        String err = p.optString("last_error", "");
                        if (!err.isEmpty()) {
                            sb.append("   └ ").append(err.length() > 90 ? err.substring(0, 90) + "..." : err).append("\n");
                        }
                    }
                }
            }
            healthText.setText(sb.length() == 0 ? "No providers configured." : sb.toString().trim());
            String logs = engine.getRecentLogs();
            logText.setText(logs.isEmpty() ? "No routing events yet." : logs.trim());
        } else {
            healthText.setText("Server stopped.");
        }
    }

    private boolean isServerRunning() {
        return RouterForegroundService.activeServer != null
                && RouterForegroundService.activeServer.isRunning();
    }

    private void startServiceIntent(String action) {
        Intent i = new Intent(this, RouterForegroundService.class);
        i.setAction(action);
        if (RouterForegroundService.ACTION_START.equals(action)
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD_BG);
        bg.setCornerRadius(dp(12));
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        return lp;
    }

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(TEXT_PRIMARY);
        tv.setTextSize(14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private Button makeButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(textColor);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        return b;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int getStatusBarHeight() {
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            return getResources().getDimensionPixelSize(resId);
        }
        return dp(28);
    }
}
