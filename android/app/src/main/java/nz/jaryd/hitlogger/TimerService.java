package nz.jaryd.hitlogger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

/** Runs the rest countdown outside the page: live notification, then a chime and buzz whatever app is open. */
public class TimerService extends Service {
    interface Listener { void onRestChanged(long endAt, String label); void onRestDone(); }

    static volatile long endAt = 0;
    static volatile String label = "Rest";
    static volatile Listener listener;

    private static final String TAG = "HitTimer", CH_RUN = "rest_running", CH_DONE = "rest_done";
    private static final String START = "start", ADD = "add", STOP = "stop";
    private static final int ID_RUN = 1, ID_DONE = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable finish = this::finishRest;
    private PowerManager.WakeLock wake;
    private MediaPlayer player;
    private AudioFocusRequest focus;

    static void start(Context c, long end, String text) {
        Log.i(TAG, "page start " + end + " was " + endAt);
        endAt = end; label = text;
        try { c.startForegroundService(new Intent(c, TimerService.class).setAction(START).putExtra("end", end).putExtra("label", text)); }
        catch (RuntimeException e) { Log.w(TAG, "could not start", e); }
    }
    static void stop(Context c) {
        clearDone(c);
        if (endAt == 0) return;   // already finished; let the chime play out
        endAt = 0;
        try { c.startService(new Intent(c, TimerService.class).setAction(STOP)); }
        catch (RuntimeException e) { Log.w(TAG, "could not stop", e); }
    }
    static void clearDone(Context c) { c.getSystemService(NotificationManager.class).cancel(ID_DONE); }

    @Override
    public void onCreate() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel run = new NotificationChannel(CH_RUN, "Rest countdown", NotificationManager.IMPORTANCE_DEFAULT);
        run.setSound(null, null); run.enableVibration(false); run.setShowBadge(false);
        run.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        NotificationChannel done = new NotificationChannel(CH_DONE, "Rest finished", NotificationManager.IMPORTANCE_HIGH);
        done.setSound(null, null); done.enableVibration(false);   // chime and buzz are played below
        done.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(run); nm.createNotificationChannel(done);
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hitlogger:rest");
        wake.setReferenceCounted(false);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        String action = i == null || i.getAction() == null ? STOP : i.getAction();
        Log.i(TAG, "command " + action + " endAt=" + endAt);
        if (START.equals(action)) { endAt = i.getLongExtra("end", 0); label = i.getStringExtra("label"); }
        else if (ADD.equals(action) && endAt > 0) { endAt += 15000; tellPage(); }
        else if (STOP.equals(action)) { boolean fromButton = endAt > 0; endAt = 0; if (fromButton) tellPage(); }

        // must go foreground promptly after startForegroundService, even if it is about to stop
        if (START.equals(action) || endAt > 0) showRunning();
        handler.removeCallbacks(finish);
        if (endAt > 0) {
            long left = Math.max(0, endAt - System.currentTimeMillis());
            releaseSound(); clearDone(this);
            wake.acquire(left + 10000);
            handler.postDelayed(finish, left);
        } else if (player == null) end();
        return START_REDELIVER_INTENT;
    }

    private void tellPage() { Listener l = listener; Log.i(TAG, "changed from notification: " + endAt + " page=" + (l != null)); if (l != null) l.onRestChanged(endAt, label); }

    private void showRunning() {
        Notification.Builder b = new Notification.Builder(this, CH_RUN)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(label)
            .setContentText("Next set when this hits zero")
            .setWhen(endAt).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STOPWATCH)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp())
            .addAction(new Notification.Action.Builder(null, "+15s", command(ADD, 1)).build())
            .addAction(new Notification.Action.Builder(null, "Skip", command(STOP, 2)).build());
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        Bundle live = new Bundle();
        live.putBoolean("android.requestPromotedOngoing", true);   // Live Update chip on Android 16+
        b.addExtras(live);
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID_RUN, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(ID_RUN, b.build());
    }

    private void finishRest() {
        endAt = 0;
        Log.i(TAG, "rest done, app visible=" + MainActivity.visible);
        Listener l = listener; if (l != null) l.onRestDone();
        if (!MainActivity.visible) {
            getSystemService(NotificationManager.class).notify(ID_DONE, new Notification.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_timer).setContentTitle("Rest done — go").setContentText("Time for your next set")
                .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openApp()).setAutoCancel(true).setTimeoutAfter(120000).build());
        }
        Vibrator v = getSystemService(Vibrator.class);
        if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 200, 80, 200}, -1));
        chime();
    }

    private void chime() {
        // media sound: goes to headphones when connected, and briefly lowers music instead of pausing it
        AudioAttributes attrs = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        AudioManager am = getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build();
        am.requestAudioFocus(focus);
        player = MediaPlayer.create(this, R.raw.chime, attrs, am.generateAudioSessionId());
        if (player == null) { Log.w(TAG, "chime unavailable"); releaseSound(); end(); return; }
        player.setOnCompletionListener(p -> { Log.i(TAG, "chime played"); releaseSound(); if (endAt == 0) end(); });
        player.setOnErrorListener((p, a, b) -> { Log.w(TAG, "chime error " + a); releaseSound(); if (endAt == 0) end(); return true; });
        player.start();
    }

    private void releaseSound() {
        if (player != null) { player.release(); player = null; }
        if (focus != null) { getSystemService(AudioManager.class).abandonAudioFocusRequest(focus); focus = null; }
    }

    private void end() {
        if (wake.isHeld()) wake.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private PendingIntent openApp() {
        return PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private PendingIntent command(String action, int code) {
        return PendingIntent.getService(this, code, new Intent(this, TimerService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override public void onDestroy() { handler.removeCallbacks(finish); releaseSound(); if (wake.isHeld()) wake.release(); endAt = 0; }
    @Override public IBinder onBind(Intent i) { return null; }
}
