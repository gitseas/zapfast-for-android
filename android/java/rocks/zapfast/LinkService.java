package rocks.zapfast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/** Keeps the process out of Android's freezer while ZapFast is in the background. */
public final class LinkService extends Service {
    private static final String CHANNEL = "background";
    private static final int ID = 1;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, LinkService.class));
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, LinkService.class));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
            CHANNEL, "Background", NotificationManager.IMPORTANCE_MIN);
        channel.setDescription("Shown while ZapFast keeps your chats up to date");
        manager.createNotificationChannel(channel);
        int icon = getResources().getIdentifier("ic_launcher", "mipmap", getPackageName());
        if (icon == 0) {
            stopSelf();
            return START_NOT_STICKY;
        }
        PendingIntent open = PendingIntent.getActivity(
            this, 0, new Intent(this, MainActivity.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle("ZapFast")
            .setContentText("Running in the background")
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build();
        startForeground(ID, notification);
        return START_NOT_STICKY;
    }
}
