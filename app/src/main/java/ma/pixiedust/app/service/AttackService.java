package ma.pixiedust.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import java.util.Locale;

import ma.pixiedust.app.PixieApp;
import ma.pixiedust.app.R;
import ma.pixiedust.app.core.WpaCracker;
import ma.pixiedust.app.ui.CrackActivity;
import ma.pixiedust.app.ui.ScanActivity;

/**
 * Keeps the process alive while a long operation runs, and (in crack mode)
 * updates the notification every second with progress + ETA. When the crack
 * finishes, the same foreground service stays alive with a "result"
 * notification so the in-memory result is not lost; tapping it opens
 * CrackActivity, swiping it away stops the service.
 */
public class AttackService extends Service {

    private static final String CHANNEL_ID = "pixie_attempt";
    private static final int NOTIFICATION_ID = 4001;
    private static final String ACTION_START = "ma.pixiedust.app.ATTEMPT_START";
    private static final String ACTION_STOP = "ma.pixiedust.app.ATTEMPT_STOP";
    private static final String EXTRA_CRACK = "ma.pixiedust.app.CRACK_MODE";

    /** SPECIAL_USE type value; safe even if compileSdk < 34. */
    private static final int FGS_TYPE_SPECIAL_USE = 0x40000000;

    private PowerManager.WakeLock wakeLock;
    private boolean crackMode;
    private boolean resultShown;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!crackMode) {
                return;
            }
            updateCrackNotification();
            if (!resultShown) {
                handler.postDelayed(this, 1000L);
            }
        }
    };

    public static void start(Context context) {
        startInternal(context, false);
    }

    public static void startForCrack(Context context) {
        startInternal(context, true);
    }

    private static void startInternal(Context context, boolean crack) {
        Intent intent = new Intent(context, AttackService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CRACK, crack);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Exception ignored) {
        }
    }

    public static void stop(Context context) {
        try {
            context.startService(new Intent(context, AttackService.class).setAction(ACTION_STOP));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PixieDust:attempt");
            wakeLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // System restart after process kill: nothing left to keep alive.
        if (intent == null) {
            Notification n = buildStaticNotification();
            try {
                startForeground(NOTIFICATION_ID, n);
            } catch (Exception ignored) {
            }
            stopEverything();
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopEverything();
            return START_NOT_STICKY;
        }

        crackMode = intent.getBooleanExtra(EXTRA_CRACK, false);
        resultShown = false;

        Notification notification = crackMode
                ? buildCrackNotification(
                        getString(R.string.service_title),
                        getString(R.string.service_text), 0, true)
                : buildStaticNotification();

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, FGS_TYPE_SPECIAL_USE);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int type = crackMode
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                startForeground(NOTIFICATION_ID, notification, type);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception ignored) {
        }

        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire();
        }

        handler.removeCallbacks(ticker);
        if (crackMode) {
            handler.post(ticker);
        }
        return START_STICKY;
    }

    private void updateCrackNotification() {
        WpaCracker cracker = PixieApp.from(this).cracker();
        if (cracker == null) {
            return;
        }

        if (cracker.running) {
            resultShown = false;

            int perMille = cracker.total > 0
                    ? (int) Math.min(1000L, 1000L * cracker.tried / cracker.total) : 0;
            int progress = perMille / 10;
            String pct = String.format(Locale.US, "%.2f%%", perMille / 10.0);

            String title = getString(R.string.service_crack_title, pct);
            String text;
            if (cracker.speed > 1f) {
                long remaining = (long) ((cracker.total - cracker.tried) / cracker.speed);
                text = getString(R.string.crack_left, duration(remaining))
                        + " · "
                        + getString(R.string.crack_rate, num((long) cracker.speed));
            } else {
                text = getString(R.string.crack_ready);
            }

            notifyQuiet(buildCrackNotification(title, text, progress, true));
            return;
        }

        if (cracker.finished && !resultShown) {
            resultShown = true;
            handler.removeCallbacks(ticker);
            notifyQuiet(buildResultNotification(cracker));
        }
    }

    private void notifyQuiet(Notification n) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, n);
        } catch (Exception ignored) {
        }
    }

    private Notification buildStaticNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(getString(R.string.service_title))
                .setContentText(getString(R.string.service_text))
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(PendingIntent.getActivity(
                        this, 0,
                        new Intent(this, ScanActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    private Notification buildCrackNotification(String title, String text,
                                                int progress, boolean ongoing) {
        Intent open = new Intent(this, CrackActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(ongoing)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(content);
        if (ongoing) {
            b.setProgress(100, progress, false);
        }
        return b.build();
    }

    private Notification buildResultNotification(WpaCracker cracker) {
        boolean found = cracker.found && !cracker.password.isEmpty();
        String title;
        String text;
        String big;

        if (found) {
            title = getString(R.string.service_crack_found_title);
            text = getString(R.string.service_crack_found_text, cracker.password);
            big = text + "\n" + getString(R.string.service_crack_found_hint);
        } else if (!cracker.error.isEmpty()) {
            title = getString(R.string.service_crack_error_title);
            text = getString(R.string.service_crack_result_hint);
            big = text;
        } else if (cracker.cancelled) {
            title = getString(R.string.service_crack_stopped_title);
            text = getString(R.string.service_crack_result_hint);
            big = text;
        } else {
            title = getString(R.string.service_crack_done_title);
            text = getString(R.string.service_crack_done_text);
            big = text;
        }

        Intent open = new Intent(this, CrackActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        // Swiping the result notification stops the service.
        Intent stop = new Intent(this, AttackService.class).setAction(ACTION_STOP);
        PendingIntent delete = PendingIntent.getService(
                this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(big))
                .setOngoing(false)
                .setAutoCancel(false)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(content)
                .setDeleteIntent(delete)
                .build();
    }

    private void stopEverything() {
        handler.removeCallbacks(ticker);
        releaseWakeLock();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(ticker);
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.service_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private static String num(long value) {
        return String.format(Locale.US, "%,d", value);
    }

    private static String duration(long seconds) {
        if (seconds < 0) {
            return "--";
        }
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long rest = seconds % 60;
        if (hours > 0) {
            return hours + "h " + minutes + "m";
        }
        if (minutes > 0) {
            return minutes + "m " + rest + "s";
        }
        return rest + "s";
    }
}
