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
import android.widget.ImageView;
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
    private TextView providerMeta;
    private EditText promptInput;
    private Button toggleBtn;
    private Button rawToggleBtn;
    private LinearLayout chatContainer;
    private final AutonomousAgent agent = new AutonomousAgent();
    private EditText agentGoalInput;
    private TextView agentStatusText;
    private TextView agentOutputText;
    private Button agentRunBtn;
    private Button[] stepBtns;
    private int selectedSteps = 4;
    private String lastAgentReport = "";
    private String lastRawJson = "";
    private String lastCleanAnswer = "";
    private boolean showRawJson = false;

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

        // Header with custom logo
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(0, 0, 0, dp(16));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        logoLp.rightMargin = dp(12);
        headerRow.addView(logo, logoLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Search-AI Router");
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Autonomous Agent + OpenAI Backend • Zero Paid Keys");
        subtitle.setTextColor(TEXT_MUTED);
        subtitle.setTextSize(12);
        titleCol.addView(subtitle);

        headerRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(headerRow);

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

        // Autonomous Multi-Step Agent Card
        LinearLayout agentModeCard = makeCard();
        agentModeCard.addView(makeSectionTitle("⚡ Autonomous Agent Mode (Auto-Loop)"));

        TextView agentDesc = new TextView(this);
        agentDesc.setTextColor(TEXT_MUTED);
        agentDesc.setTextSize(12);
        agentDesc.setPadding(0, dp(4), 0, dp(8));
        agentDesc.setText("Ek goal do — ye khud step-by-step agla prompt banayega, router se answer lega, aur final summary tayyar karega.");
        agentModeCard.addView(agentDesc);

        agentGoalInput = new EditText(this);
        agentGoalInput.setHint("Goal (e.g. How Kubernetes architecture works)");
        agentGoalInput.setTextColor(TEXT_PRIMARY);
        agentGoalInput.setHintTextColor(TEXT_MUTED);
        agentGoalInput.setBackgroundColor(Color.parseColor("#0F172A"));
        agentGoalInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        agentModeCard.addView(agentGoalInput);

        LinearLayout stepsRow = new LinearLayout(this);
        stepsRow.setOrientation(LinearLayout.HORIZONTAL);
        stepsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = dp(8);

        TextView stepsLbl = new TextView(this);
        stepsLbl.setText("Steps: ");
        stepsLbl.setTextColor(TEXT_MUTED);
        stepsLbl.setTextSize(12);
        stepsRow.addView(stepsLbl);

        int[] choices = {2, 4, 6, 8};
        stepBtns = new Button[choices.length];
        for (int i = 0; i < choices.length; i++) {
            final int val = choices[i];
            Button sb = makeButton(String.valueOf(val),
                    val == selectedSteps ? ACCENT : Color.parseColor("#334155"),
                    val == selectedSteps ? Color.parseColor("#0F172A") : TEXT_PRIMARY);
            sb.setTextSize(11);
            sb.setPadding(dp(10), dp(4), dp(10), dp(4));
            LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sblp.rightMargin = dp(6);
            sb.setOnClickListener(v -> {
                selectedSteps = val;
                updateStepButtons(choices);
            });
            stepBtns[i] = sb;
            stepsRow.addView(sb, sblp);
        }
        agentModeCard.addView(stepsRow, srLp);

        LinearLayout agentBtnRow = new LinearLayout(this);
        agentBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams abrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        abrLp.topMargin = dp(8);

        agentRunBtn = makeButton("Start Autonomous Agent", GREEN, Color.parseColor("#0F172A"));
        agentRunBtn.setOnClickListener(v -> toggleAutonomousAgent());
        agentBtnRow.addView(agentRunBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        Button copyReportBtn = makeButton("Copy", Color.parseColor("#334155"), TEXT_PRIMARY);
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crLp.leftMargin = dp(6);
        copyReportBtn.setOnClickListener(v -> {
            if (lastAgentReport.isEmpty()) {
                Toast.makeText(this, "No report yet", Toast.LENGTH_SHORT).show();
                return;
            }
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Agent Report", lastAgentReport));
                Toast.makeText(this, "Copied final report", Toast.LENGTH_SHORT).show();
            }
        });
        agentBtnRow.addView(copyReportBtn, crLp);
        agentModeCard.addView(agentBtnRow, abrLp);

        agentStatusText = new TextView(this);
        agentStatusText.setTextColor(ACCENT);
        agentStatusText.setTextSize(12);
        agentStatusText.setTypeface(Typeface.DEFAULT_BOLD);
        agentStatusText.setPadding(0, dp(8), 0, dp(4));
        agentStatusText.setText("Idle — Ready to run autonomously.");
        agentModeCard.addView(agentStatusText);

        agentOutputText = new TextView(this);
        agentOutputText.setTextColor(TEXT_PRIMARY);
        agentOutputText.setTextSize(12);
        agentOutputText.setLineSpacing(dp(2), 1.18f);
        agentOutputText.setTextIsSelectable(true);
        agentOutputText.setText("Step-by-step autonomous prompts, provider answers, and final synthesis will appear here.");
        agentModeCard.addView(agentOutputText);
        root.addView(agentModeCard, cardParams());

        // Chat Assistant Card (Clean Readable Output)
        LinearLayout testCard = makeCard();
        LinearLayout chatHeader = new LinearLayout(this);
        chatHeader.setOrientation(LinearLayout.HORIZONTAL);
        chatHeader.setGravity(Gravity.CENTER_VERTICAL);
        chatHeader.addView(makeSectionTitle("Chat (Readable Output)"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        rawToggleBtn = makeButton("Raw JSON", Color.parseColor("#334155"), TEXT_PRIMARY);
        rawToggleBtn.setTextSize(11);
        rawToggleBtn.setOnClickListener(v -> {
            showRawJson = !showRawJson;
            rawToggleBtn.setText(showRawJson ? "Clean Text" : "Raw JSON");
            if (!lastRawJson.isEmpty()) {
                testOutput.setTypeface(showRawJson ? Typeface.MONOSPACE : Typeface.DEFAULT);
                testOutput.setText(showRawJson ? lastRawJson : lastCleanAnswer);
                testOutput.setTextColor(TEXT_PRIMARY);
            }
        });
        chatHeader.addView(rawToggleBtn);

        Button clearBtn = makeButton("Clear", Color.parseColor("#334155"), TEXT_PRIMARY);
        clearBtn.setTextSize(11);
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearLp.leftMargin = dp(6);
        clearBtn.setOnClickListener(v -> {
            chatContainer.removeAllViews();
            lastRawJson = "";
            lastCleanAnswer = "";
            providerMeta.setText("");
            testOutput.setText("Ask anything below to start chatting.");
            testOutput.setTextColor(TEXT_MUTED);
        });
        chatHeader.addView(clearBtn, clearLp);
        testCard.addView(chatHeader);

        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(0, dp(8), 0, dp(4));
        testCard.addView(chatContainer);

        providerMeta = new TextView(this);
        providerMeta.setTextColor(ACCENT);
        providerMeta.setTextSize(11);
        providerMeta.setPadding(0, dp(4), 0, dp(2));
        testCard.addView(providerMeta);

        testOutput = new TextView(this);
        testOutput.setTextColor(TEXT_MUTED);
        testOutput.setTextSize(14);
        testOutput.setLineSpacing(dp(2), 1.15f);
        testOutput.setPadding(0, dp(2), 0, dp(8));
        testOutput.setText("Ask anything below to start chatting.");
        testOutput.setTextIsSelectable(true);
        testCard.addView(testOutput);

        promptInput = new EditText(this);
        promptInput.setHint("Type your question (e.g. Explain REST API)...");
        promptInput.setTextColor(TEXT_PRIMARY);
        promptInput.setHintTextColor(TEXT_MUTED);
        promptInput.setBackgroundColor(Color.parseColor("#0F172A"));
        promptInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.topMargin = dp(6);
        testCard.addView(promptInput, inputLp);

        Button sendBtn = makeButton("Send", ACCENT, Color.parseColor("#0F172A"));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(8);
        sendBtn.setOnClickListener(v -> runTestQuery());
        testCard.addView(sendBtn, btnLp);
        root.addView(testCard, cardParams());

        // How to Connect Any Agent App Card
        LinearLayout agentCard = makeCard();
        agentCard.addView(makeSectionTitle("Connect Any OpenAI-Compatible Agent"));
        TextView guideText = new TextView(this);
        guideText.setTextColor(TEXT_MUTED);
        guideText.setTextSize(12);
        guideText.setLineSpacing(dp(2), 1.2f);
        guideText.setPadding(0, dp(6), 0, dp(8));
        guideText.setText(
                "Ye app ek local AI backend server hai. Kisi bhi OpenAI-compatible agent app "
                + "(Termux, Cursor, Cline, Continue, Python/JS script) mein ye settings daalo:\n"
                + "• Base URL: http://127.0.0.1:8000/v1\n"
                + "• API Key:  local-none\n"
                + "• Model:    auto"
        );
        agentCard.addView(guideText);
        Button copyCurlBtn = makeButton("Copy curl Command", Color.parseColor("#334155"), TEXT_PRIMARY);
        copyCurlBtn.setOnClickListener(v -> {
            String cmd = "curl http://127.0.0.1:8000/v1/chat/completions -H \"Content-Type: application/json\" "
                    + "-H \"Authorization: Bearer local-none\" -d '{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"What is HTTP 503?\"}]}'";
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("curl", cmd));
                Toast.makeText(this, "Copied curl command", Toast.LENGTH_SHORT).show();
            }
        });
        agentCard.addView(copyCurlBtn);
        root.addView(agentCard, cardParams());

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

    private void updateStepButtons(int[] choices) {
        for (int i = 0; i < choices.length; i++) {
            boolean active = choices[i] == selectedSteps;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? ACCENT : Color.parseColor("#334155"));
            bg.setCornerRadius(dp(8));
            stepBtns[i].setBackground(bg);
            stepBtns[i].setTextColor(active ? Color.parseColor("#0F172A") : TEXT_PRIMARY);
        }
    }

    private void toggleAutonomousAgent() {
        if (agent.isRunning()) {
            agent.stop();
            agentRunBtn.setText("Start Autonomous Agent");
            setButtonBg(agentRunBtn, GREEN);
            agentStatusText.setTextColor(AMBER);
            agentStatusText.setText("Stopping agent...");
            return;
        }

        String goal = agentGoalInput.getText().toString().trim();
        if (goal.isEmpty()) {
            goal = "How HTTP/2 multiplexing works";
            agentGoalInput.setText(goal);
        }

        final StringBuilder feed = new StringBuilder();
        lastAgentReport = "";
        agentRunBtn.setText("Stop Agent");
        setButtonBg(agentRunBtn, RED);
        agentStatusText.setTextColor(AMBER);
        agentStatusText.setText("Starting autonomous loop (" + selectedSteps + " steps)...");
        agentOutputText.setText("");

        agent.start(goal, selectedSteps, new AutonomousAgent.Listener() {
            @Override
            public void onStepUpdate(int step, int maxSteps, String phase, String promptUsed, String provider, String answer) {
                handler.post(() -> {
                    agentStatusText.setTextColor("ERROR".equals(phase) ? RED : AMBER);
                    agentStatusText.setText("Step " + step + "/" + maxSteps + " • " + phase + " • Prompt: " + promptUsed);
                    if ("DONE".equals(phase) || "ERROR".equals(phase)) {
                        String snippet = answer.replace('\n', ' ').trim();
                        if (snippet.length() > 260) snippet = snippet.substring(0, 260) + "...";
                        feed.append("▸ Step ").append(step).append("/").append(maxSteps)
                                .append(" [").append(provider).append("]\n")
                                .append("  Auto-Prompt: ").append(promptUsed).append("\n")
                                .append("  Result: ").append(snippet).append("\n\n");
                        agentOutputText.setText(feed.toString().trim());
                        refreshUi();
                    }
                });
            }

            @Override
            public void onComplete(String finalReport, int totalSteps) {
                handler.post(() -> {
                    lastAgentReport = finalReport;
                    agentRunBtn.setText("Start Autonomous Agent");
                    setButtonBg(agentRunBtn, GREEN);
                    agentStatusText.setTextColor(GREEN);
                    agentStatusText.setText("Completed " + totalSteps + " autonomous step(s).");
                    agentOutputText.setText(finalReport + "\n\n---\n" + feed.toString().trim());
                    refreshUi();
                });
            }

            @Override
            public void onError(String message) {
                handler.post(() -> {
                    agentRunBtn.setText("Start Autonomous Agent");
                    setButtonBg(agentRunBtn, GREEN);
                    agentStatusText.setTextColor(RED);
                    agentStatusText.setText("Agent error");
                    agentOutputText.setText(message);
                    refreshUi();
                });
            }
        });
    }

    private void setButtonBg(Button b, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
    }

    private void runTestQuery() {
        String q = promptInput.getText().toString().trim();
        if (q.isEmpty()) q = "What is HTTP 503?";
        final String query = q;
        promptInput.setText("");
        appendChatBubble("You", query, Color.parseColor("#0EA5E9"), Color.parseColor("#0F172A"));
        providerMeta.setText("Routing through Tier 1 HTTP → Tier 2 WebView...");
        testOutput.setTypeface(Typeface.DEFAULT);
        testOutput.setTextColor(AMBER);
        testOutput.setText("Thinking...");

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

                String parsedText = respStr;
                String modelLabel = "";
                try {
                    JSONObject obj = new JSONObject(respStr);
                    if (finalCode == 200) {
                        modelLabel = obj.optString("model", "auto");
                        JSONArray choices = obj.optJSONArray("choices");
                        if (choices != null && choices.length() > 0) {
                            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
                            if (msg != null && !msg.isNull("content")) {
                                parsedText = msg.optString("content", "").trim();
                            }
                        }
                    } else if (obj.has("error")) {
                        parsedText = obj.getJSONObject("error").optString("message", respStr);
                    }
                } catch (Exception ignored) {}

                final String cleanText = parsedText.isEmpty() ? "(Empty response)" : parsedText;
                final String finalModel = modelLabel.isEmpty() ? "assistant" : modelLabel;
                final String meta = finalCode == 200
                        ? "Answered via " + finalModel + " • HTTP 200"
                        : "Error • HTTP " + finalCode;

                handler.post(() -> {
                    lastRawJson = respStr;
                    lastCleanAnswer = cleanText;
                    providerMeta.setTextColor(finalCode == 200 ? ACCENT : RED);
                    providerMeta.setText(meta);
                    testOutput.setTypeface(showRawJson ? Typeface.MONOSPACE : Typeface.DEFAULT);
                    testOutput.setTextColor(finalCode == 200 ? TEXT_PRIMARY : RED);
                    testOutput.setText(showRawJson ? lastRawJson : lastCleanAnswer);
                    if (finalCode == 200) {
                        appendChatBubble(finalModel, cleanText, Color.parseColor("#0F172A"), TEXT_PRIMARY);
                    }
                    refreshUi();
                });
            } catch (Exception e) {
                handler.post(() -> {
                    providerMeta.setTextColor(RED);
                    providerMeta.setText("Connection Error");
                    testOutput.setTextColor(RED);
                    testOutput.setText("Error: " + e.getMessage());
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void appendChatBubble(String sender, String message, int bgColor, int fgColor) {
        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(10));
        bubble.setBackground(bg);

        TextView head = new TextView(this);
        head.setText(sender);
        head.setTextColor(fgColor);
        head.setTextSize(10);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setAlpha(0.75f);
        bubble.addView(head);

        TextView body = new TextView(this);
        body.setText(message);
        body.setTextColor(fgColor);
        body.setTextSize(13);
        body.setTextIsSelectable(true);
        body.setLineSpacing(dp(2), 1.15f);
        bubble.addView(body);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        chatContainer.addView(bubble, lp);
        while (chatContainer.getChildCount() > 12) {
            chatContainer.removeViewAt(0);
        }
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
