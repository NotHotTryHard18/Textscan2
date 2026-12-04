package io.github.phototext;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * An explicitly opt-in foreground service that helps Xiaomi/MIUI keep the
 * process hosting the accessibility overlay alive in the background.
 *
 * It neither reads nor captures the screen; the accessibility service still
 * takes a screenshot only when the user taps its visible floating button.
 * It cannot silently re-enable accessibility permission revoked by Android.
 */
public final class KeepAliveService extends Service {
    private static final String TAG = "TextscanKeepAlive";
    private static final String CHANNEL_ID = "textscan_floating_button_v1";
    private static final int NOTIFICATION_ID = 101;
    private static final String SETTINGS = "keep_alive";
    private static final String KEY_ENABLED = "enabled";
    private static final String ACTION_STOP = "io.github.phototext.STOP_KEEP_ALIVE";

    private static volatile boolean running = false;

    public static boolean isEnabled(Context context) {
        return context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false);
    }

    public static boolean isRunning() {
        return running;
    }

    /** Must be called from a foreground Activity after an explicit user choice. */
    public static void enable(Context context) {
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, true).apply();
        startIfEnabled(context);
    }

    /** Starts on subsequent Activity launches only if previously enabled. */
    public static void startIfEnabled(Context context) {
        if (!isEnabled(context)) return;
        try {
            Intent intent = new Intent(context, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Cannot start foreground service", e);
        }
    }

    public static void disable(Context context) {
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply();
        context.stopService(new Intent(context, KeepAliveService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager manager = (NotificationManager)
                getSystemService(NOTIFICATION_SERVICE);
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Плавающая кнопка Textscan",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Работа кнопки копирования текста поверх экрана");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            disable(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
            running = true;
        } catch (RuntimeException e) {
            Log.e(TAG, "Could not create foreground notification", e);
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, OverlayLauncherActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPending = PendingIntent.getActivity(this, 0, open, flags);

        Intent stop = new Intent(this, KeepAliveService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 1, stop, flags);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_crop)
                .setContentTitle("Текст с экрана работает")
                .setContentText("Поддержание плавающей кнопки в фоне")
                .setContentIntent(openPending)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        "Отключить", stopPending)
                .build();
    }

    @Override public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
