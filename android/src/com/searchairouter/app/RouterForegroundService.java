package com.searchairouter.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import java.util.ArrayList;
import java.util.List;

/**
 * Foreground Service keeping the local OpenAI-compatible Search-AI Router running at 127.0.0.1:8000.
 */
public class RouterForegroundService extends Service {
    public static final String ACTION_START = "com.searchairouter.app.START";
    public static final String ACTION_STOP = "com.searchairouter.app.STOP";
    private static final String CHANNEL_ID = "search_ai_router_channel";
    private static final int NOTIFICATION_ID = 1001;

    public static volatile SearchAIRouterEngine activeEngine;
    public static volatile LocalOpenAIServer activeServer;
    public static volatile RouterConfig activeConfig;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRouter();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        ensureNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification("Starting on http://127.0.0.1:8000/v1"));
        startRouter();
        return START_STICKY;
    }

    private void startRouter() {
        if (activeServer != null && activeServer.isRunning()) return;
        RouterConfig cfg = RouterConfig.load(this);
        activeConfig = cfg;
        WebViewFallbackPool webPool = new WebViewFallbackPool(this);
        List<ProviderAdapter> adapters = new ArrayList<>();
        for (RouterModels.ProviderConfig p : cfg.providers) {
            if ("duckduckgo_lite".equals(p.type)) {
                adapters.add(new HttpSearchProviders.DuckDuckGoLiteProvider(p));
            } else if ("wikipedia".equals(p.type)) {
                adapters.add(new HttpSearchProviders.WikipediaProvider(p));
            } else if ("duckduckgo_ia".equals(p.type)) {
                adapters.add(new HttpSearchProviders.DuckDuckGoInstantProvider(p));
            } else {
                adapters.add(new WebViewFallbackPool.WebViewProvider(p, webPool));
            }
        }
        activeEngine = new SearchAIRouterEngine(cfg, adapters);
        PromptCompiler compiler = new PromptCompiler(cfg);
        activeServer = new LocalOpenAIServer(cfg.host, cfg.port, compiler, activeEngine);
        try {
            activeServer.start();
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification("Running: http://" + cfg.host + ":" + cfg.port + "/v1"));
            }
        } catch (Exception e) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification("Error: " + e.getMessage()));
            }
        }
    }

    private void stopRouter() {
        if (activeServer != null) {
            activeServer.stop();
            activeServer = null;
        }
        if (activeEngine != null) {
            activeEngine.close();
            activeEngine = null;
        }
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("Search-AI Router")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopRouter();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
