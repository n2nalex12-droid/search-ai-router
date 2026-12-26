package com.searchairouter.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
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
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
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
import java.util.List;

/**
 * Search-AI Router v2.0 — Clean 4-tab Android app strictly separating:
 *   - 🤖 Agent  (Planner Sub-Agent + Unlimited AI Loop + Live HTML5 Game Preview)
 *   - 💬 Chat   (Real AI only + optional Web Fact Grounding)
 *   - 📚 Facts  (Pure DuckDuckGo IA + Wikipedia EN/HI — never pretends to be AI)
 *   - ⚙ Router (Local OpenAI-compatible server http://127.0.0.1:8000/v1 + Health + Logs)
 */
public class MainActivity extends Activity {
    private static final int BG_DARK = Color.parseColor("#0B1120");
    private static final int CARD_BG = Color.parseColor("#162032");
    private static final int SURFACE = Color.parseColor("#0F172A");
    private static final int ACCENT = Color.parseColor("#38BDF8");
    private static final int GREEN = Color.parseColor("#22C55E");
    private static final int AMBER = Color.parseColor("#F59E0B");
    private static final int RED = Color.parseColor("#EF4444");
    private static final int PURPLE = Color.parseColor("#A78BFA");
    private static final int TEXT_PRIMARY = Color.parseColor("#F8FAFC");
    private static final int TEXT_MUTED = Color.parseColor("#94A3B8");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AutonomousAgent agent = new AutonomousAgent();

    // Tabs
    private Button[] tabButtons;
    private LinearLayout[] tabPanels;
    private int activeTab = 0;

    // Header status
    private TextView headerStatus;

    // Tab 0: AI Agent
    private EditText agentGoalInput;
    private CheckBox agentGroundCheck;
    private Button[] stepBtns;
    private int selectedSteps = 0; // 0 = Unlimited ∞
    private Button agentRunBtn;
    private Button playGameBtn;
    private Button copyCodeBtn;
    private Button copyReportBtn;
    private TextView agentStatusText;
    private TextView agentPlanText;
    private TextView agentFeedText;
    private String latestHtmlArtifact = "";
    private String latestReport = "";

    // Tab 1: AI Chat
    private LinearLayout chatHistory;
    private EditText chatInput;
    private CheckBox chatGroundCheck;
    private Button chatRawBtn;
    private TextView chatMeta;
    private TextView chatLastBox;
    private boolean showRawJson = false;
    private String lastChatRaw = "";
    private String lastChatClean = "";

    // Tab 2: Facts / Wiki (non-AI)
    private EditText factInput;
    private TextView factStatus;
    private TextView factOutput;

    // Tab 3: Router / Server
    private TextView serverStatusBadge;
    private Button serverToggleBtn;
    private TextView healthText;
    private TextView logText;

    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshRouterStatus();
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

    @Override
    protected void onDestroy() {
        agent.stop();
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(BG_DARK);
        outer.setFitsSystemWindows(true);

        int statusBarPx = getStatusBarHeight();
        outer.setPadding(dp(12), statusBarPx + dp(10), dp(12), dp(8));
        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? insets.getInsets(android.view.WindowInsets.Type.systemBars()).top
                    : insets.getSystemWindowInsetTop();
            int bottom = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
                    : insets.getSystemWindowInsetBottom();
            outer.setPadding(dp(12), Math.max(statusBarPx, top) + dp(8), dp(12), Math.max(dp(8), bottom));
            return insets;
        });

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(2), 0, dp(2), dp(10));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        logoLp.rightMargin = dp(10);
        header.addView(logo, logoLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Search-AI Router v2");
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        headerStatus = new TextView(this);
        headerStatus.setText("● Starting AI Engine...");
        headerStatus.setTextColor(AMBER);
        headerStatus.setTextSize(11);
        titleCol.addView(headerStatus);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        outer.addView(header);

        // 4-Tab Bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable tbBg = new GradientDrawable();
        tbBg.setColor(CARD_BG);
        tbBg.setCornerRadius(dp(10));
        tabBar.setBackground(tbBg);

        String[] labels = {"Agent", "AI Chat", "Facts", "Router"};
        tabButtons = new Button[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            Button tb = new Button(this);
            tb.setText(labels[i]);
            tb.setAllCaps(false);
            tb.setTextSize(12);
            tb.setPadding(dp(4), dp(8), dp(4), dp(8));
            tb.setOnClickListener(v -> switchTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            tabBar.addView(tb, lp);
            tabButtons[i] = tb;
        }
        LinearLayout.LayoutParams tabBarLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBarLp.bottomMargin = dp(10);
        outer.addView(tabBar, tabBarLp);

        // Scrollable Content Area
        ScrollView scroll = new ScrollView(this);
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setPadding(0, 0, 0, dp(24));

        tabPanels = new LinearLayout[4];
        tabPanels[0] = buildAgentTab();
        tabPanels[1] = buildChatTab();
        tabPanels[2] = buildFactsTab();
        tabPanels[3] = buildRouterTab();

        for (LinearLayout p : tabPanels) {
            stack.addView(p);
        }
        scroll.addView(stack);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        setContentView(outer);
        switchTab(0);
    }

    private void switchTab(int idx) {
        activeTab = idx;
        for (int i = 0; i < tabPanels.length; i++) {
            tabPanels[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            boolean sel = i == idx;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(sel ? ACCENT : Color.TRANSPARENT);
            bg.setCornerRadius(dp(8));
            tabButtons[i].setBackground(bg);
            tabButtons[i].setTextColor(sel ? BG_DARK : TEXT_MUTED);
            tabButtons[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    // === TAB 0: REAL AI AUTONOMOUS AGENT ===
    private LinearLayout buildAgentTab() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout card = makeCard();
        card.addView(makeSectionTitle("Autonomous AI Agent (Planner + Executor)"));
        TextView hint = new TextView(this);
        hint.setText("Real AI only (Pollinations / LLM7 / WebView). Planner sub-agent sets the goal & steps; Executor decides every next prompt automatically.");
        hint.setTextColor(TEXT_MUTED);
        hint.setTextSize(11);
        hint.setPadding(0, dp(3), 0, dp(8));
        card.addView(hint);

        agentGoalInput = makeInput("e.g. Build a playable Snake game with touch controls");
        card.addView(agentGoalInput);

        agentGroundCheck = new CheckBox(this);
        agentGroundCheck.setText("Always verify with DuckDuckGo / Wikipedia facts first");
        agentGroundCheck.setTextColor(TEXT_MUTED);
        agentGroundCheck.setTextSize(11);
        agentGroundCheck.setChecked(false);
        card.addView(agentGroundCheck);

        LinearLayout stepsRow = new LinearLayout(this);
        stepsRow.setOrientation(LinearLayout.HORIZONTAL);
        stepsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = dp(4);
        TextView sLbl = new TextView(this);
        sLbl.setText("Steps: ");
        sLbl.setTextColor(TEXT_MUTED);
        sLbl.setTextSize(12);
        stepsRow.addView(sLbl);

        int[] stepVals = {0, 3, 5, 10};
        String[] stepLabels = {"∞ Auto", "3", "5", "10"};
        stepBtns = new Button[stepVals.length];
        for (int i = 0; i < stepVals.length; i++) {
            final int val = stepVals[i];
            Button sb = makeButton(stepLabels[i],
                    val == selectedSteps ? PURPLE : Color.parseColor("#24344D"),
                    val == selectedSteps ? BG_DARK : TEXT_PRIMARY);
            sb.setTextSize(11);
            sb.setPadding(dp(10), dp(4), dp(10), dp(4));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.rightMargin = dp(6);
            sb.setOnClickListener(v -> {
                selectedSteps = val;
                updateStepButtons(stepVals);
            });
            stepBtns[i] = sb;
            stepsRow.addView(sb, slp);
        }
        card.addView(stepsRow, srLp);

        agentRunBtn = makeButton("Start AI Agent", GREEN, BG_DARK);
        LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        runLp.topMargin = dp(10);
        agentRunBtn.setOnClickListener(v -> toggleAgent());
        card.addView(agentRunBtn, runLp);

        // Playable Game / HTML Preview & Copy buttons
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(8);

        playGameBtn = makeButton("▶ Play / Preview HTML", ACCENT, BG_DARK);
        playGameBtn.setVisibility(View.GONE);
        playGameBtn.setOnClickListener(v -> showHtmlPreviewDialog(latestHtmlArtifact));
        actionRow.addView(playGameBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        copyCodeBtn = makeButton("Copy Code", Color.parseColor("#24344D"), TEXT_PRIMARY);
        copyCodeBtn.setVisibility(View.GONE);
        copyCodeBtn.setOnClickListener(v -> copyToClipboard("HTML Artifact", latestHtmlArtifact));
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ccLp.leftMargin = dp(6);
        actionRow.addView(copyCodeBtn, ccLp);
        card.addView(actionRow, arLp);

        copyReportBtn = makeButton("Copy Final Report", Color.parseColor("#24344D"), TEXT_PRIMARY);
        copyReportBtn.setVisibility(View.GONE);
        copyReportBtn.setOnClickListener(v -> copyToClipboard("AI Agent Report", latestReport));
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crLp.topMargin = dp(6);
        card.addView(copyReportBtn, crLp);

        agentStatusText = new TextView(this);
        agentStatusText.setText("Idle — Ready. Enter any goal (e.g. build a game or research a topic).");
        agentStatusText.setTextColor(ACCENT);
        agentStatusText.setTextSize(12);
        agentStatusText.setTypeface(Typeface.DEFAULT_BOLD);
        agentStatusText.setPadding(0, dp(10), 0, dp(4));
        card.addView(agentStatusText);
        panel.addView(card, cardParams());

        // Plan Card
        LinearLayout planCard = makeCard();
        planCard.addView(makeSectionTitle("Planner Sub-Agent Plan"));
        agentPlanText = new TextView(this);
        agentPlanText.setText("No plan yet.");
        agentPlanText.setTextColor(TEXT_MUTED);
        agentPlanText.setTextSize(12);
        agentPlanText.setLineSpacing(dp(2), 1.15f);
        agentPlanText.setPadding(0, dp(6), 0, 0);
        agentPlanText.setTextIsSelectable(true);
        planCard.addView(agentPlanText);
        panel.addView(planCard, cardParams());

        // Execution Feed Card
        LinearLayout feedCard = makeCard();
        feedCard.addView(makeSectionTitle("Execution Log (Thoughts & Auto-Prompts)"));
        agentFeedText = new TextView(this);
        agentFeedText.setText("Steps will stream here live.");
        agentFeedText.setTextColor(TEXT_PRIMARY);
        agentFeedText.setTextSize(12);
        agentFeedText.setLineSpacing(dp(2), 1.18f);
        agentFeedText.setPadding(0, dp(6), 0, 0);
        agentFeedText.setTextIsSelectable(true);
        feedCard.addView(agentFeedText);
        panel.addView(feedCard, cardParams());

        return panel;
    }

    // === TAB 1: REAL AI CHAT ===
    private LinearLayout buildChatTab() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout card = makeCard();
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(makeSectionTitle("Real AI Chat"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        chatRawBtn = makeButton("Raw JSON", Color.parseColor("#24344D"), TEXT_PRIMARY);
        chatRawBtn.setTextSize(11);
        chatRawBtn.setOnClickListener(v -> {
            showRawJson = !showRawJson;
            chatRawBtn.setText(showRawJson ? "Clean Text" : "Raw JSON");
            if (!lastChatRaw.isEmpty()) {
                chatLastBox.setTypeface(showRawJson ? Typeface.MONOSPACE : Typeface.DEFAULT);
                chatLastBox.setText(showRawJson ? lastChatRaw : lastChatClean);
            }
        });
        top.addView(chatRawBtn);

        Button clr = makeButton("Clear", Color.parseColor("#24344D"), TEXT_PRIMARY);
        clr.setTextSize(11);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(6);
        clr.setOnClickListener(v -> {
            chatHistory.removeAllViews();
            lastChatRaw = "";
            lastChatClean = "";
            chatMeta.setText("");
            chatLastBox.setText("Ask any question to real zero-key AI.");
        });
        top.addView(clr, clp);
        card.addView(top);

        chatGroundCheck = new CheckBox(this);
        chatGroundCheck.setText("Ground answers with verified DDG/Wikipedia facts");
        chatGroundCheck.setTextColor(TEXT_MUTED);
        chatGroundCheck.setTextSize(11);
        chatGroundCheck.setChecked(true);
        card.addView(chatGroundCheck);

        chatHistory = new LinearLayout(this);
        chatHistory.setOrientation(LinearLayout.VERTICAL);
        chatHistory.setPadding(0, dp(6), 0, dp(4));
        card.addView(chatHistory);

        chatMeta = new TextView(this);
        chatMeta.setTextColor(ACCENT);
        chatMeta.setTextSize(11);
        card.addView(chatMeta);

        chatLastBox = new TextView(this);
        chatLastBox.setTextColor(TEXT_MUTED);
        chatLastBox.setTextSize(13);
        chatLastBox.setTextIsSelectable(true);
        chatLastBox.setPadding(0, dp(4), 0, dp(8));
        chatLastBox.setText("Ask any question to real zero-key AI.");
        card.addView(chatLastBox);

        chatInput = makeInput("Ask anything (Hindi or English)...");
        card.addView(chatInput);

        Button sendBtn = makeButton("Send to AI", ACCENT, BG_DARK);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = dp(8);
        sendBtn.setOnClickListener(v -> sendChatMessage());
        card.addView(sendBtn, sLp);

        panel.addView(card, cardParams());
        return panel;
    }

    // === TAB 2: FACTS / WIKIPEDIA (STRICTLY NON-AI) ===
    private LinearLayout buildFactsTab() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout card = makeCard();
        card.addView(makeSectionTitle("Facts & Wikipedia Lookup (Non-AI)"));
        TextView desc = new TextView(this);
        desc.setText("Alag rakha hai AI se! Direct DuckDuckGo Knowledge + Wikipedia (English & Hindi auto-detect). Places, dates & definitions ke liye best.");
        desc.setTextColor(TEXT_MUTED);
        desc.setTextSize(11);
        desc.setPadding(0, dp(3), 0, dp(8));
        card.addView(desc);

        factInput = makeInput("e.g. Kapurthala  or  कपूरथला");
        card.addView(factInput);

        Button lookupBtn = makeButton("Search Verified Facts", PURPLE, BG_DARK);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lLp.topMargin = dp(8);
        lookupBtn.setOnClickListener(v -> runFactLookup());
        card.addView(lookupBtn, lLp);

        factStatus = new TextView(this);
        factStatus.setTextColor(ACCENT);
        factStatus.setTextSize(11);
        factStatus.setPadding(0, dp(8), 0, dp(4));
        card.addView(factStatus);

        factOutput = new TextView(this);
        factOutput.setTextColor(TEXT_PRIMARY);
        factOutput.setTextSize(13);
        factOutput.setLineSpacing(dp(2), 1.2f);
        factOutput.setTextIsSelectable(true);
        factOutput.setText("Verified facts will appear here.");
        card.addView(factOutput);

        panel.addView(card, cardParams());
        return panel;
    }

    // === TAB 3: ROUTER / SERVER ===
    private LinearLayout buildRouterTab() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout statusCard = makeCard();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        serverStatusBadge = new TextView(this);
        serverStatusBadge.setText("● STOPPED");
        serverStatusBadge.setTextColor(RED);
        serverStatusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        serverStatusBadge.setTextSize(14);
        row.addView(serverStatusBadge, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        serverToggleBtn = makeButton("Start", ACCENT, BG_DARK);
        serverToggleBtn.setOnClickListener(v -> {
            startServiceIntent(isServerRunning() ? RouterForegroundService.ACTION_STOP : RouterForegroundService.ACTION_START);
            handler.postDelayed(this::refreshRouterStatus, 400);
        });
        row.addView(serverToggleBtn);
        statusCard.addView(row);

        TextView endpointInfo = new TextView(this);
        endpointInfo.setText("OpenAI Chat:  http://127.0.0.1:8000/v1/chat/completions\n"
                + "Facts API:    http://127.0.0.1:8000/v1/facts\n"
                + "API Key:      local-none  |  Model: auto");
        endpointInfo.setTextColor(TEXT_PRIMARY);
        endpointInfo.setTypeface(Typeface.MONOSPACE);
        endpointInfo.setTextSize(11);
        endpointInfo.setPadding(0, dp(10), 0, dp(8));
        statusCard.addView(endpointInfo);

        Button copyUrl = makeButton("Copy Base URL", Color.parseColor("#24344D"), TEXT_PRIMARY);
        copyUrl.setOnClickListener(v -> copyToClipboard("Base URL", "http://127.0.0.1:8000/v1"));
        statusCard.addView(copyUrl);
        panel.addView(statusCard, cardParams());

        LinearLayout healthCard = makeCard();
        LinearLayout hRow = new LinearLayout(this);
        hRow.setOrientation(LinearLayout.HORIZONTAL);
        hRow.setGravity(Gravity.CENTER_VERTICAL);
        hRow.addView(makeSectionTitle("AI Brain Pool Health"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button resetBtn = makeButton("Reset Cooldowns", Color.parseColor("#24344D"), TEXT_PRIMARY);
        resetBtn.setTextSize(11);
        resetBtn.setOnClickListener(v -> {
            if (RouterForegroundService.activeEngine != null) {
                RouterForegroundService.activeEngine.resetCooldowns();
                refreshRouterStatus();
            }
        });
        hRow.addView(resetBtn);
        healthCard.addView(hRow);

        healthText = new TextView(this);
        healthText.setTextColor(TEXT_PRIMARY);
        healthText.setTypeface(Typeface.MONOSPACE);
        healthText.setTextSize(11);
        healthText.setPadding(0, dp(8), 0, 0);
        healthText.setText("Waiting for service...");
        healthCard.addView(healthText);
        panel.addView(healthCard, cardParams());

        LinearLayout logCard = makeCard();
        logCard.addView(makeSectionTitle("Routing & Failover Log"));
        logText = new TextView(this);
        logText.setTextColor(TEXT_MUTED);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextSize(10);
        logText.setPadding(0, dp(6), 0, 0);
        logText.setText("No events yet.");
        logCard.addView(logText);
        panel.addView(logCard, cardParams());

        return panel;
    }

    // === ACTIONS ===
    private void updateStepButtons(int[] vals) {
        for (int i = 0; i < vals.length; i++) {
            boolean active = vals[i] == selectedSteps;
            setButtonBg(stepBtns[i], active ? PURPLE : Color.parseColor("#24344D"));
            stepBtns[i].setTextColor(active ? BG_DARK : TEXT_PRIMARY);
        }
    }

    private void toggleAgent() {
        if (agent.isRunning()) {
            agent.stop();
            agentRunBtn.setText("Start AI Agent");
            setButtonBg(agentRunBtn, GREEN);
            agentStatusText.setText("Stopping agent...");
            agentStatusText.setTextColor(AMBER);
            return;
        }
        String goal = agentGoalInput.getText().toString().trim();
        if (goal.isEmpty()) {
            goal = "Build a playable HTML5 Snake game with mobile touch buttons";
            agentGoalInput.setText(goal);
        }
        latestHtmlArtifact = "";
        latestReport = "";
        playGameBtn.setVisibility(View.GONE);
        copyCodeBtn.setVisibility(View.GONE);
        copyReportBtn.setVisibility(View.GONE);
        agentPlanText.setText("Planner Sub-Agent is thinking...");
        agentFeedText.setText("");

        agentRunBtn.setText("Stop Agent");
        setButtonBg(agentRunBtn, RED);

        final StringBuilder feed = new StringBuilder();
        agent.start(goal, selectedSteps, agentGroundCheck.isChecked(), new AutonomousAgent.Listener() {
            @Override
            public void onStatus(String status, boolean isWaiting, boolean isError) {
                handler.post(() -> {
                    agentStatusText.setText(status);
                    agentStatusText.setTextColor(isError ? RED : (isWaiting ? AMBER : ACCENT));
                });
            }

            @Override
            public void onPlanReady(String refinedGoal, String outputType, List<String> planTitles, String verifiedFactsPreview) {
                handler.post(() -> {
                    StringBuilder psb = new StringBuilder();
                    psb.append("Goal: ").append(refinedGoal).append("\n");
                    psb.append("Mode: ").append(outputType).append("\n");
                    for (int i = 0; i < planTitles.size(); i++) {
                        psb.append(i + 1).append(". ").append(planTitles.get(i)).append("\n");
                    }
                    if (verifiedFactsPreview != null && !verifiedFactsPreview.isEmpty()) {
                        String shortF = verifiedFactsPreview.length() > 280
                                ? verifiedFactsPreview.substring(0, 280) + "..."
                                : verifiedFactsPreview;
                        psb.append("\nGrounded Facts:\n").append(shortF);
                    }
                    agentPlanText.setText(psb.toString().trim());
                    agentPlanText.setTextColor(TEXT_PRIMARY);
                });
            }

            @Override
            public void onStepDone(int step, String maxLabel, String provider, String promptUsed, String thought, String result, boolean hasHtml) {
                handler.post(() -> {
                    feed.append("▸ Step ").append(step).append("/").append(maxLabel)
                            .append(" [").append(provider).append("]\n");
                    if (!thought.isEmpty()) feed.append("  Thought: ").append(thought).append("\n");
                    feed.append("  Prompt: ").append(promptUsed).append("\n");
                    String resShort = result.length() > 420 ? result.substring(0, 420) + "..." : result;
                    feed.append("  Result: ").append(resShort).append("\n");
                    if (hasHtml) feed.append("  🎮 Playable HTML5 artifact updated!\n");
                    feed.append("\n");
                    agentFeedText.setText(feed.toString().trim());
                });
            }

            @Override
            public void onHtmlArtifact(String htmlCode) {
                handler.post(() -> {
                    latestHtmlArtifact = htmlCode;
                    playGameBtn.setVisibility(View.VISIBLE);
                    copyCodeBtn.setVisibility(View.VISIBLE);
                });
            }

            @Override
            public void onComplete(String finalReport, int totalSteps, String finalHtml) {
                handler.post(() -> {
                    latestReport = finalReport;
                    if (finalHtml != null && !finalHtml.isEmpty()) {
                        latestHtmlArtifact = finalHtml;
                        playGameBtn.setVisibility(View.VISIBLE);
                        copyCodeBtn.setVisibility(View.VISIBLE);
                    }
                    copyReportBtn.setVisibility(View.VISIBLE);
                    agentRunBtn.setText("Start AI Agent");
                    setButtonBg(agentRunBtn, GREEN);
                    agentStatusText.setTextColor(GREEN);
                    agentStatusText.setText("✅ Completed (" + totalSteps + " step(s))");
                    agentFeedText.setText(finalReport + "\n\n---\n" + feed.toString().trim());
                });
            }

            @Override
            public void onError(String message) {
                handler.post(() -> {
                    agentRunBtn.setText("Start AI Agent");
                    setButtonBg(agentRunBtn, GREEN);
                    agentStatusText.setTextColor(RED);
                    agentStatusText.setText("Error");
                    agentFeedText.setText(message);
                });
            }
        });
    }

    private void sendChatMessage() {
        String userQ = chatInput.getText().toString().trim();
        if (userQ.isEmpty()) return;
        chatInput.setText("");
        final boolean ground = chatGroundCheck.isChecked();
        appendChatBubble("You", userQ, ACCENT, BG_DARK);
        chatMeta.setTextColor(AMBER);
        chatMeta.setText(ground ? "Checking facts & routing to Real AI..." : "Routing to Real AI...");
        chatLastBox.setTypeface(Typeface.DEFAULT);
        chatLastBox.setText("Thinking...");

        new Thread(() -> {
            String finalPrompt = userQ;
            if (ground) {
                List<HttpSearchProviders.FactLookupService.FactResult> facts =
                        HttpSearchProviders.FactLookupService.lookup(userQ);
                String factBlock = HttpSearchProviders.FactLookupService.formatForPrompt(facts);
                if (!factBlock.isEmpty()) {
                    if (factBlock.length() > 1400) factBlock = factBlock.substring(0, 1400);
                    finalPrompt = "Answer clearly using these verified facts when relevant (reply in the user's language):\n"
                            + "<VERIFIED_FACTS>\n" + factBlock + "\n</VERIFIED_FACTS>\n\nUser question: " + userQ;
                }
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL("http://127.0.0.1:8000/v1/chat/completions").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(65000);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer local-none");
                JSONObject body = new JSONObject()
                        .put("model", "auto")
                        .put("messages", new JSONArray().put(new JSONObject()
                                .put("role", "user").put("content", finalPrompt)));
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                BufferedReader br = new BufferedReader(new InputStreamReader(
                        code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String raw = sb.toString();

                String clean = raw;
                String modelLabel = "error";
                try {
                    JSONObject obj = new JSONObject(raw);
                    if (code == 200) {
                        modelLabel = obj.optString("model", "ai");
                        JSONArray ch = obj.optJSONArray("choices");
                        if (ch != null && ch.length() > 0) {
                            clean = ch.getJSONObject(0).getJSONObject("message").optString("content", "").trim();
                        }
                    } else if (obj.has("error")) {
                        clean = obj.getJSONObject("error").optString("message", raw);
                    }
                } catch (Exception ignored) {}

                final int fc = code;
                final String fClean = clean;
                final String fModel = modelLabel;
                handler.post(() -> {
                    lastChatRaw = raw;
                    lastChatClean = fClean;
                    chatMeta.setTextColor(fc == 200 ? GREEN : RED);
                    chatMeta.setText(fc == 200 ? "Answered via " + fModel : "HTTP " + fc + " (Wait for AI cooldown or use Facts tab)");
                    chatLastBox.setTypeface(showRawJson ? Typeface.MONOSPACE : Typeface.DEFAULT);
                    chatLastBox.setTextColor(fc == 200 ? TEXT_PRIMARY : RED);
                    chatLastBox.setText(showRawJson ? lastChatRaw : lastChatClean);
                    if (fc == 200) {
                        appendChatBubble(fModel, fClean, SURFACE, TEXT_PRIMARY);
                    }
                });
            } catch (Exception e) {
                handler.post(() -> {
                    chatMeta.setTextColor(RED);
                    chatMeta.setText("Error");
                    chatLastBox.setText(e.getMessage());
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void runFactLookup() {
        String q = factInput.getText().toString().trim();
        if (q.isEmpty()) q = "Kapurthala";
        final String query = q;
        factStatus.setText("Searching DuckDuckGo & Wikipedia (EN/HI auto)...");
        factOutput.setText("");

        new Thread(() -> {
            List<HttpSearchProviders.FactLookupService.FactResult> facts =
                    HttpSearchProviders.FactLookupService.lookup(query);
            final String text = HttpSearchProviders.FactLookupService.formatForDisplay(facts, query);
            handler.post(() -> {
                factStatus.setText("Found " + facts.size() + " verified source(s) — Pure data, no AI hallucination.");
                factOutput.setText(text);
            });
        }).start();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void showHtmlPreviewDialog(String html) {
        if (html == null || html.isEmpty()) return;
        Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(BG_DARK);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(12), getStatusBarHeight() + dp(8), dp(12), dp(8));
        top.setBackgroundColor(CARD_BG);
        TextView t = new TextView(this);
        t.setText("🎮 Live Preview (Sandboxed WebView)");
        t.setTextColor(TEXT_PRIMARY);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button close = makeButton("Close", RED, TEXT_PRIMARY);
        close.setOnClickListener(v -> d.dismiss());
        top.addView(close);
        wrap.addView(top);

        WebView wv = new WebView(this);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        wv.setWebViewClient(new WebViewClient());
        wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
        wrap.addView(wv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        d.setOnDismissListener(dialog -> {
            wv.stopLoading();
            wv.destroy();
        });
        d.setContentView(wrap);
        d.show();
    }

    private void refreshRouterStatus() {
        boolean running = isServerRunning();
        headerStatus.setText(running ? "● AI Router Ready (127.0.0.1:8000)" : "● Server Stopped");
        headerStatus.setTextColor(running ? GREEN : RED);
        if (serverStatusBadge != null) {
            serverStatusBadge.setText(running ? "● RUNNING" : "● STOPPED");
            serverStatusBadge.setTextColor(running ? GREEN : RED);
            serverToggleBtn.setText(running ? "Stop" : "Start");
        }
        SearchAIRouterEngine engine = RouterForegroundService.activeEngine;
        if (engine != null && healthText != null) {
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
                            .append(" fail=").append(p.optInt("total_failures")).append("\n");
                    if (!p.isNull("last_error")) {
                        String err = p.optString("last_error", "");
                        if (!err.isEmpty()) {
                            sb.append("   └ ").append(err.length() > 80 ? err.substring(0, 80) + "..." : err).append("\n");
                        }
                    }
                }
            }
            healthText.setText(sb.toString().trim());
            String logs = engine.getRecentLogs();
            logText.setText(logs.isEmpty() ? "No routing events yet." : logs.trim());
        }
    }

    private void appendChatBubble(String sender, String msg, int bgColor, int fgColor) {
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
        body.setText(msg);
        body.setTextColor(fgColor);
        body.setTextSize(13);
        body.setTextIsSelectable(true);
        body.setLineSpacing(dp(2), 1.15f);
        bubble.addView(body);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        chatHistory.addView(bubble, lp);
        while (chatHistory.getChildCount() > 12) chatHistory.removeViewAt(0);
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

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, "Copied " + label, Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD_BG);
        bg.setCornerRadius(dp(12));
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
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

    private EditText makeInput(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setTextColor(TEXT_PRIMARY);
        et.setHintTextColor(TEXT_MUTED);
        et.setTextSize(13);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SURFACE);
        bg.setCornerRadius(dp(8));
        et.setBackground(bg);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private Button makeButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(textColor);
        b.setAllCaps(false);
        setButtonBg(b, bgColor);
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        return b;
    }

    private void setButtonBg(Button b, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int getStatusBarHeight() {
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return resId > 0 ? getResources().getDimensionPixelSize(resId) : dp(28);
    }
}
