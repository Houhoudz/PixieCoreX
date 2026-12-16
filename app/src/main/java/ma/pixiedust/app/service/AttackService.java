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
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;

import ma.pixiedust.app.R;
import ma.pixiedust.app.ui.ScanActivity;

/**
 * Keeps the process (and the USB session, or a running crack) alive while a
 * long operation is in progress. One wake lock, one low-importance
 * notification, nothing else.
 */
public class AttackService extends Service {

    private static final String CHANNEL_ID = "pixie_attempt";
    private static final int NOTIFICATION_ID = 4001;
    private static final String ACTION_START = "ma.pixiedust.app.ATTEMPT_START";
    private static final String ACTION_STOP = "ma.pixiedust.app.ATTEMPT_STOP";
    private static final String EXTRA_CRACK = "ma.pixiedust.app.CRACK_MODE";

    /** SPECIAL_USE type value; safe to use as int even if compileSdk < 34. */
    private static final int FGS_TYPE_SPECIAL_USE = 0x40000000;

    private PowerManager.WakeLock wakeLock;

    /** USB capture / handshake attempt (existing behavior). */
    public static void start(Context context) {
        startInternal(context, false);
    }

    /** Offline crack. Uses a type that does not require a connected USB device. */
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
            // The operation still runs; it just loses the foreground priority.
        }
    }

    public static void stop(Context context) {
        try {
            context.startService(new Intent(context, AttackService.class).setAction(ACTION_STOP));
        } catch (Exception ignored) {
            // nothing to stop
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
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            releaseWakeLock();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(getString(R.string.service_title))
                .setContentText(getString(R.string.service_text))
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(PendingIntent.getActivity(
                        this, 0,
                        new Intent(this, ScanActivity.class),
                        PendingIntent.FLAG_IMMUTABLE))
                .build();

        // On START_STICKY restart intent is null; default to crack-safe type.
        boolean crackMode = intent == null || intent.getBooleanExtra(EXTRA_CRACK, false);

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
            // Android 12+ can refuse FGS start from the background; the operation continues.
        }

        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire(); // no timeout: released in onDestroy / STOP
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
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
}
