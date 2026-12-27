package app.roam.pocket;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Foreground service that keeps the PRoot + Pi Roam runtime alive while the
 * app is backgrounded. It only ever shows sanitized, non-sensitive status.
 */
public class PocketService extends Service {
    public static final String ACTION_STOP = "app.roam.pocket.action.STOP_SERVER";
    private static final String CHANNEL_ID = "roam_runtime";
    private static final int NOTIF_ID = 1;

    // A package replacement kills even foreground services. Only resume a
    // previously live server; do not turn an update into a first launch.
    public static final class AfterUpdate extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
            if (!PocketRuntime.wasReadyBeforeUpdate(context)) return;
            try {
                context.startForegroundService(new Intent(context, PocketService.class));
            } catch (IllegalStateException | SecurityException denied) {
                // Background start disallowed: normal Activity startup still works.
            }
        }
    }

    private PocketRuntime runtime;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PocketRuntime.Listener listener = snapshot ->
            main.post(() -> updateNotification(snapshot));

    @Override
    public void onCreate() {
        super.onCreate();
        runtime = PocketRuntime.get(this);
        runtime.addListener(listener);
        createChannel();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Roam 本地服务", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("PRoot 与本地 Pi Roam 的运行状态");
        channel.setShowBadge(false);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(StatusSnapshot s) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, PocketService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String text = notificationText(s);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_roam)
                .setContentTitle("Roam")
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setOngoing(s.phase != StatusSnapshot.Phase.ERROR
                        && s.phase != StatusSnapshot.Phase.DEGRADED)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_roam), "停止", stopIntent).build());
        return b.build();
    }

    private static String notificationText(StatusSnapshot s) {
        switch (s.phase) {
            case READY:
                return "Pi Roam 运行中 · 127.0.0.1:" + s.port;
            case BOOTING:
                return s.payloadReady ? "正在准备运行环境…" : "正在准备 Roam 的运行环境…";
            case PROOT_STARTING:
                return "正在启动 Roam…";
            case STOPPING:
                return "正在停止本地服务…";
            case ERROR:
                return "启动异常：" + (s.errorCode == null ? "未知错误" : s.errorCode);
            case DEGRADED:
            default:
                return "本地服务已停止";
        }
    }

    private void updateNotification(StatusSnapshot s) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(s));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            runtime.stop();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        StatusSnapshot snapshot = runtime.getStatus();
        startForeground(NOTIF_ID, buildNotification(snapshot));
        // A healthy/fresh runtime starts or continues; a failed or paused
        // runtime waits for the explicit retry button instead of retrying on
        // every app reopen.
        if (snapshot.phase != StatusSnapshot.Phase.ERROR
                && snapshot.phase != StatusSnapshot.Phase.DEGRADED) {
            runtime.start();
            // Android may recreate the foreground service with a null intent
            // after a memory kill. ACTION_STOP above still opts out explicitly.
            return START_STICKY;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        runtime.removeListener(listener);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
