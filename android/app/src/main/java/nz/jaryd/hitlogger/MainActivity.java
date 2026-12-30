package nz.jaryd.hitlogger;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Shows the logger page and hands its rest timer to TimerService. */
public class MainActivity extends Activity implements TimerService.Listener {
    private static final String HOST = "jcolethornton.github.io";
    private static final String HOME = "https://" + HOST + "/workout_logger/";
    static volatile boolean visible = false;
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.setBackgroundColor(getColor(R.color.bg));
        web.addJavascriptInterface(new Bridge(), "HitNative");
        web.setWebViewClient(new Client());
        setContentView(web);
        web.loadUrl(HOME);
        TimerService.listener = this;
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        new Thread(this::fetchLatestPage).start();
        debugJs(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); debugJs(i); }
    @Override protected void onStart() { super.onStart(); visible = true; TimerService.clearDone(this); keepScreenOn(TimerService.endAt > 0); }
    @Override protected void onStop() { visible = false; super.onStop(); }
    @Override protected void onDestroy() {
        if (TimerService.listener == this) TimerService.listener = null;
        web.destroy();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("curView==='trends'&&(setView('log'),true)", r -> { if (!"true".equals(r)) moveTaskToBack(true); });
    }

    /** Timer changed from the notification: keep the page in step. */
    @Override
    public void onRestChanged(long endAt, String label) {
        runOnUiThread(() -> {
            keepScreenOn(endAt > 0);
            web.evaluateJavascript("window.onNativeRest&&onNativeRest(" + endAt + "," + JSONObject.quote(label) + ")", r -> { if (BuildConfig.DEBUG) android.util.Log.i("HitTest", "page told " + endAt + " -> " + r); });
        });
    }
    @Override public void onRestDone() { runOnUiThread(() -> keepScreenOn(false)); }

    private void keepScreenOn(boolean on) {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private class Bridge {
        @JavascriptInterface public void start(double endAt, String label) {
            TimerService.start(MainActivity.this, (long) endAt, label);
            runOnUiThread(() -> keepScreenOn(true));
        }
        @JavascriptInterface public void stop() {
            TimerService.stop(MainActivity.this);
            runOnUiThread(() -> keepScreenOn(false));
        }
        @JavascriptInterface public double endAt() { return TimerService.endAt; }
        @JavascriptInterface public String label() { return TimerService.label; }
    }

    private class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            if (!r.isForMainFrame() || !HOST.equals(u.getHost()) || !"/workout_logger/".equals(u.getPath())) return null;
            try { return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(page())); }
            catch (IOException e) { return null; }
        }
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            if (HOST.equals(r.getUrl().getHost())) return false;
            try { startActivity(new Intent(Intent.ACTION_VIEW, r.getUrl())); } catch (RuntimeException ignored) { }
            return true;
        }
        @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) { recreate(); return true; }
    }

    /* The page opens instantly from the phone; newer versions are fetched in the background for the next launch. */
    private File saved() { return new File(getFilesDir(), "index.html"); }

    private byte[] page() throws IOException {
        SharedPreferences p = getSharedPreferences("app", MODE_PRIVATE);
        if (p.getInt("version", 0) != BuildConfig.VERSION_CODE) {   // a new app carries its own newer page
            saved().delete();
            p.edit().putInt("version", BuildConfig.VERSION_CODE).apply();
        }
        try (InputStream in = saved().exists() ? new FileInputStream(saved()) : getAssets().open("index.html")) { return readAll(in); }
    }

    private void fetchLatestPage() {
        if (BuildConfig.DEBUG) return;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(HOME).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(8000); c.setUseCaches(false);
            if (c.getResponseCode() != 200) return;
            byte[] b = readAll(c.getInputStream());
            String s = new String(b, StandardCharsets.UTF_8);
            // must be a complete copy that knows how to use this app's timer
            if (!s.trim().endsWith("</html>") || !s.contains("HitNative")) return;
            File tmp = new File(getFilesDir(), "index.tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(b); }
            tmp.renameTo(saved());
        } catch (IOException ignored) { }   // no signal: keep the copy we have
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
        return o.toByteArray();
    }

    /** Test hooks, debug builds only: am start --es js "..." or --es press "Skip" */
    private void debugJs(Intent i) {
        String js = BuildConfig.DEBUG && i != null ? i.getStringExtra("js") : null;
        if (js != null) web.evaluateJavascript(js, r -> android.util.Log.i("HitTest", "js=" + r));
        String press = BuildConfig.DEBUG && i != null ? i.getStringExtra("press") : null;
        if (press == null) return;
        for (android.service.notification.StatusBarNotification n : getSystemService(android.app.NotificationManager.class).getActiveNotifications())
            if (n.getNotification().actions != null) for (android.app.Notification.Action x : n.getNotification().actions)
                if (press.contentEquals(x.title)) try { x.actionIntent.send(); android.util.Log.i("HitTest", "pressed " + press); } catch (android.app.PendingIntent.CanceledException e) { android.util.Log.e("HitTest", "press", e); }
    }
}
