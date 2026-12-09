package rocks.zapfast;

import android.Manifest;
import android.app.NativeActivity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/**
 * ZapFast's activity. It is the same NativeActivity the native library runs
 * in, with one addition: the system's document picker and camera answer here,
 * and what they return is copied into the app's cache for the Rust side.
 */
public class MainActivity extends NativeActivity {
    static {
        // NativeActivity opens the library for itself, unregistered with this
        // class, so ART would never bind the native methods declared below.
        // Loading it here as well puts the same library in the class's list.
        System.loadLibrary("zapfast_android");
    }

    /** The request code the Rust side launches the document picker with. */
    public static final int PICK_CODE = 4381;

    /** The request code the camera answers with. */
    private static final int TAKE_CODE = 4382;

    /** The request code the microphone and notification permissions answer with. */
    private static final int RECORD_CODE = 4383;

    private static final String MESSAGE_CHANNEL = "messages";
    private static final String QUIET_CHANNEL = "messages-quiet";
    private static final String NOTIFICATION = "rocks.zapfast.NOTIFICATION";
    private static final String NOTIFICATION_ID = "rocks.zapfast.NOTIFICATION_ID";
    private static final String NOTIFICATION_ACCOUNT = "rocks.zapfast.ACCOUNT";
    private static final String NOTIFICATION_CHAT = "rocks.zapfast.CHAT";
    private static final String NOTIFICATION_MESSAGE = "rocks.zapfast.MESSAGE";

    /** Where the camera app writes the photo it is taking, if it can. */
    private static Uri captureTarget;

    /** Whether an in-app picker, the camera or a permission prompt is in front. */
    private static volatile boolean busy;

    /** Called once the chosen files are copied, on a worker thread. */
    public static native void onPicked(String[] paths);

    /** Whether the app should keep the link alive in the background. */
    static native boolean background();

    /** The Activity is in front again. */
    static native void foreground();

    /** The Activity is going away for good. */
    static native void destroyed();

    /** The Rust side calls this around its own pickers and the camera. */
    public static void setBusy(boolean value) {
        busy = value;
    }

    /** The Rust side calls this when delivery is no longer wanted. */
    public void stopLinkService() {
        LinkService.stop(this);
    }

    /** Called when a message notification opens this activity. */
    public static native void onNotificationOpened(
        int id, String account, String chat, String message);

    /** Puts text on the system clipboard, so another app can paste it. */
    public void copyText(String text) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("ZapFast", text));
        }
    }

    /** Reads the clipboard's text, if it holds any. */
    public String clipboardText() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return null;
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        return text == null ? null : text.toString();
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        createNotificationChannels();
        ArrayList<String> permissions = new ArrayList<>();
        // A voice message needs the microphone, which Android grants at
        // runtime. Without it AudioFlinger refuses every recording.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!permissions.isEmpty()) {
            busy = true;
            requestPermissions(permissions.toArray(new String[0]), RECORD_CODE);
        }
        openNotification(getIntent());
    }

    @Override
    protected void onResume() {
        foreground();
        LinkService.stop(this);
        super.onResume();
    }

    @Override
    protected void onPause() {
        if (!busy && background()) {
            try {
                LinkService.start(this);
            } catch (Exception error) {
                // Android 12+ can refuse a foreground service start; the app
                // still runs while visible.
            }
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (isChangingConfigurations()) {
            super.onDestroy();
            return;
        }
        super.onDestroy();
        LinkService.stop(this);
        // Saving waits on the backends, so it must not run on the thread
        // Android watches for ANRs. The process ends once it is done.
        new Thread(() -> {
            destroyed();
            android.os.Process.killProcess(android.os.Process.myPid());
        }, "zapfast-destroy").start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        busy = false;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openNotification(intent);
    }

    /** Opens the chat and message a notification names, once per launch intent. */
    private void openNotification(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(NOTIFICATION, false)) return;
        int id = intent.getIntExtra(NOTIFICATION_ID, 0);
        String account = intent.getStringExtra(NOTIFICATION_ACCOUNT);
        String chat = intent.getStringExtra(NOTIFICATION_CHAT);
        String message = intent.getStringExtra(NOTIFICATION_MESSAGE);
        intent.removeExtra(NOTIFICATION);
        if (account != null && chat != null) {
            onNotificationOpened(id, account, chat, message == null ? "" : message);
        }
    }

    /** Creates the audible and app-sound notification channels. */
    private void createNotificationChannels() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel messages = new NotificationChannel(
            MESSAGE_CHANNEL, "Messages", NotificationManager.IMPORTANCE_DEFAULT);
        messages.setDescription("New WhatsApp messages");
        messages.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        NotificationChannel quiet = new NotificationChannel(
            QUIET_CHANNEL, "Messages, app sounds", NotificationManager.IMPORTANCE_DEFAULT);
        quiet.setDescription("New WhatsApp messages with sounds chosen in ZapFast");
        quiet.setSound(null, null);
        quiet.enableVibration(false);
        quiet.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        manager.createNotificationChannel(messages);
        manager.createNotificationChannel(quiet);
    }

    /** Shows a native message notification whose click opens its own chat. */
    public boolean showNotification(
        int id,
        String title,
        String body,
        String picture,
        String account,
        String chat,
        String message,
        boolean systemSound
    ) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (!manager.areNotificationsEnabled()) return false;
            Intent intent = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(NOTIFICATION, true)
                .putExtra(NOTIFICATION_ID, id)
                .putExtra(NOTIFICATION_ACCOUNT, account)
                .putExtra(NOTIFICATION_CHAT, chat)
                .putExtra(NOTIFICATION_MESSAGE, message);
            PendingIntent opened = PendingIntent.getActivity(
                this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder notification = new Notification.Builder(
                this, systemSound ? MESSAGE_CHANNEL : QUIET_CHANNEL)
                .setSmallIcon(getResources().getIdentifier(
                    "ic_launcher", "mipmap", getPackageName()))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(opened)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(true);
            if (picture != null) {
                Bitmap image = BitmapFactory.decodeFile(picture);
                if (image != null) notification.setLargeIcon(image);
            }
            manager.notify(id, notification.build());
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    /** Withdraws a notification when its chat is read or the app is locked. */
    public void cancelNotification(int id) {
        getSystemService(NotificationManager.class).cancel(id);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_CODE) {
            deliver(picked(resultCode, data));
        } else if (requestCode == TAKE_CODE) {
            deliver(taken(resultCode, data));
        }
    }

    /** Opens Android's gallery-style Photo Picker for images and videos. */
    public void pickMedia() {
        Intent intent;
        if (Build.VERSION.SDK_INT >= 33) {
            intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
            intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 100);
        } else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        try {
            startActivityForResult(intent, PICK_CODE);
        } catch (Exception error) {
            // An OEM without the Photo Picker can still offer its documents UI.
            try {
                Intent fallback = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(fallback, PICK_CODE);
            } catch (Exception unavailable) {
                deliver(new ArrayList<>());
            }
        }
    }

    /** Opens the system camera, asking it to write a full-size photo. */
    public void takePhoto() {
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        captureTarget = null;
        try {
            ContentValues values = new ContentValues();
            values.put(
                MediaStore.Images.Media.DISPLAY_NAME,
                "zapfast-" + System.currentTimeMillis() + ".jpg"
            );
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            captureTarget = getContentResolver().insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            );
        } catch (Exception error) {
            captureTarget = null;
        }
        if (captureTarget != null) {
            intent.putExtra(MediaStore.EXTRA_OUTPUT, captureTarget);
            intent.addFlags(
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION
            );
        }
        try {
            startActivityForResult(intent, TAKE_CODE);
        } catch (Exception error) {
            if (captureTarget != null) {
                try {
                    // A camera that never opened leaves no empty gallery entry.
                    //noinspection ResultOfMethodCallIgnored
                    getContentResolver().delete(captureTarget, null, null);
                } catch (Exception ignored) {
                    // The wait must be answered either way.
                }
                captureTarget = null;
            }
            deliver(new ArrayList<>());
        }
    }

    /** Opens a file the app has already downloaded, in the app for its type. */
    public void openFile(String path) {
        final File file = new File(path);
        if (!file.isFile()) {
            runOnUiThread(() -> Toast.makeText(
                this, "The file is no longer here", Toast.LENGTH_LONG).show());
            return;
        }
        final Uri uri = ZapFastFiles.uriFor(file);
        runOnUiThread(() -> {
            try {
                String type = getContentResolver().getType(uri);
                Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(
                        uri,
                        type != null ? type : "application/octet-stream"
                    )
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(intent);
            } catch (Exception error) {
                // Not every file type has an app on the phone.
                Toast.makeText(
                    this, "No app can open this file", Toast.LENGTH_LONG).show();
            }
        });
    }

    /** The documents a picker answer names. */
    private ArrayList<Uri> picked(int resultCode, Intent data) {
        ArrayList<Uri> uris = new ArrayList<>();
        if (resultCode != RESULT_OK || data == null) return uris;
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        return uris;
    }

    /** The photo the camera wrote, copied out of MediaStore before it is dropped. */
    private ArrayList<Uri> taken(int resultCode, Intent data) {
        ArrayList<Uri> uris = new ArrayList<>();
        Uri target = captureTarget;
        if (resultCode != RESULT_OK) {
            if (target != null) {
                try {
                    //noinspection ResultOfMethodCallIgnored
                    getContentResolver().delete(target, null, null);
                } catch (Exception error) {
                    // The wait must be answered either way.
                }
                captureTarget = null;
            }
            return uris;
        }
        if (target != null) {
            uris.add(target);
        } else if (data != null && data.getExtras() != null) {
            // A camera that ignored EXTRA_OUTPUT hands back a small preview.
            Bitmap preview = (Bitmap) data.getExtras().get("data");
            if (preview != null) {
                uris.add(save(preview));
            }
        }
        return uris;
    }

    /**
     * Copies the answers into the cache and hands their paths to Rust, off
     * the main thread, since a large file must not block the window.
     */
    private void deliver(ArrayList<Uri> uris) {
        new Thread(() -> {
            String[] paths = new String[uris.size()];
            int written = 0;
            try {
                for (Uri uri : uris) {
                    String path = copy(uri);
                    if (path != null) {
                        paths[written++] = path;
                        if (captureTarget != null && captureTarget.equals(uri)) {
                            // The camera's copy is in the cache now; the
                            // gallery entry would only be a second, identical
                            // photo nobody took here. A failed copy keeps it:
                            // that one is the only copy of the photo there is.
                            try {
                                //noinspection ResultOfMethodCallIgnored
                                getContentResolver().delete(uri, null, null);
                            } catch (Exception error) {
                                // A kept gallery entry is better than a lost photo.
                            }
                            captureTarget = null;
                        }
                    }
                }
            } finally {
                if (written != paths.length) {
                    String[] kept = new String[written];
                    System.arraycopy(paths, 0, kept, 0, written);
                    paths = kept;
                }
                onPicked(paths);
            }
        }).start();
    }

    /** Copies one answered document into the cache and returns its path. */
    private String copy(Uri uri) {
        try {
            boolean file = "file".equals(uri.getScheme());
            String name = "picked";
            if (file) {
                name = new File(uri.getPath()).getName();
            } else {
                Cursor cursor = null;
                try {
                    cursor = getContentResolver().query(uri, null, null, null, null);
                    if (cursor != null && cursor.moveToFirst()) {
                        int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (index >= 0) {
                            String shown = cursor.getString(index);
                            if (shown != null && !shown.isEmpty()) name = shown;
                        }
                    }
                } catch (Exception error) {
                    // Some providers refuse a query; the stream can still open.
                } finally {
                    if (cursor != null) cursor.close();
                }
            }
            InputStream in = file
                ? new FileInputStream(uri.getPath())
                : getContentResolver().openInputStream(uri);
            if (in == null) return null;
            File target = cacheFile(name);
            try (InputStream source = in; OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = source.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return target.getAbsolutePath();
        } catch (Exception error) {
            return null;
        }
    }

    /** Writes a camera preview into the cache and returns its path. */
    private Uri save(Bitmap bitmap) {
        try {
            File target = cacheFile("zapfast-" + System.nanoTime() + ".jpg");
            try (OutputStream out = new FileOutputStream(target)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out);
            }
            return Uri.fromFile(target);
        } catch (Exception error) {
            return null;
        }
    }

    /** A fresh file in the cache, keeping the document's name and extension. */
    private File cacheFile(String name) {
        File dir = new File(getCacheDir(), "picked");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, System.nanoTime() + "-" + name.replace('/', '_'));
    }
}
