package app.tvhome.hogwarts;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.tv.TvContract;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import android.database.Cursor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;

/**
 * The castle home: the HTML prototype (assets/www, copied from hogwarts/ by build-castle.sh) in a full-screen WebView.
 * The remote's arrows and OK reach the page as ordinary key presses; Back goes up a section (or closes at the top);
 * the page opens apps through the TV bridge below.
 */
public class MainActivity extends Activity {

    private static final Map<String, String> APPS = new HashMap<>();   // the page's names for the dock apps -> packages
    static {
        APPS.put("netflix", "com.netflix.ninja");
        APPS.put("prime", "com.amazon.amazonvideo.livingroom");
        APPS.put("jiohotstar", "in.startv.hotstar");
        APPS.put("youtube", "com.google.android.youtube.tv");
        APPS.put("appletv", "com.apple.atve.androidtv.appletv");
        APPS.put("peacock", "com.peacocktv.peacockandroid");
        APPS.put("disney", "com.disney.disneyplus");
    }
    // Continue watching: the apps whose Watch Next entries the page shows, with the names it prints on the cards
    private static final Map<String, String> KEEP_APPS = new HashMap<>();
    static {
        KEEP_APPS.put("com.netflix.ninja", "Netflix");
        KEEP_APPS.put("com.amazon.amazonvideo.livingroom", "Prime Video");
        KEEP_APPS.put("com.peacocktv.peacockandroid", "Peacock");
        KEEP_APPS.put("com.disney.disneyplus", "Disney+");
    }
    private static final int KEEP_MAX = 5;
    private final List<String[]> keepLinks = new ArrayList<>();   // {package, intent uri} for each card the page was last given

    private static final int TCL_KEY_SETTINGS = 4077;          // the TCL remote's gear button, over infrared

    private WebView web;

    // Weather: Open-Meteo's current conditions for where the TV is (see findPlace), fetched every 15 minutes on a background thread.
    // The page only ever gets {c, f, code, cloud}: whole-degree temperatures, the WMO weather code and cloud cover.
    private volatile String weatherJson = "";
    private volatile int wxOverride = -1;             // adb: am start -n app.tvhome.hogwarts/.MainActivity --ei wxcode 63 (-1 = live)
    private Thread wxThread;
    private boolean isHome;                                // started as the home screen (tools/home castle)

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        isHome = getIntent().hasCategory(Intent.CATEGORY_HOME);
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) WebView.setWebContentsDebuggingEnabled(true);

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(true);                       // the page and its pictures live in file:///android_asset
        s.setAllowFileAccessFromFileURLs(false);          // ...but the page can't read other files,
        s.setAllowUniversalAccessFromFileURLs(false);     // or reach the network from script,
        s.setAllowContentAccess(false);                   // or open content:// data
        s.setGeolocationEnabled(false);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "TV");
        web.setWebChromeClient(new WebChromeClient() {   // the page's console (its frame-time reports) goes to logcat
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i("Castle", m.message());
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {        // nothing ever navigates away from the page
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }
        });
        setContentView(web);
        web.loadUrl("file:///android_asset/www/index.html");
        web.requestFocus();
        if (checkSelfPermission("android.permission.READ_TV_LISTINGS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] { "android.permission.READ_TV_LISTINGS" }, 1);   // Continue watching; once
        takeWxOverride(getIntent());
        startWeather();
    }

    private void takeWxOverride(Intent i) {
        if (i != null && i.hasExtra("wxplace")) {     // adb: --es wxplace "lat,lon" sets the weather's place; "auto" goes back to finding it
            String at = i.getStringExtra("wxplace");
            if ("auto".equals(at) || parsePlace(at) != null) {
                SharedPreferences.Editor ed = getSharedPreferences("weather", MODE_PRIVATE).edit();
                if ("auto".equals(at)) ed.remove("set").remove("found").remove("foundAt"); else ed.putString("set", at);
                ed.apply();
                if (wxThread != null) { wxThread.interrupt(); startWeather(); }
            }
        }
        if (i == null || !i.hasExtra("wxcode")) return;
        wxOverride = i.getIntExtra("wxcode", -1);
        web.evaluateJavascript("window.tvWeather && tvWeather()", null);
    }

    private void startWeather() {
        wxThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                boolean ok = fetchWeather();
                if (ok) runOnUiThread(() -> web.evaluateJavascript("window.tvWeather && tvWeather()", null));
                try { Thread.sleep(ok ? 15 * 60_000L : 2 * 60_000L); } catch (InterruptedException e) { return; }
            }
        }, "weather");
        wxThread.setDaemon(true);
        wxThread.start();
    }

    /** A small JSON reply over https, or null. */
    private static JSONObject getJson(String url) throws Exception {
        HttpsURLConnection c = (HttpsURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(10_000); c.setReadTimeout(10_000); c.setInstanceFollowRedirects(false); c.setUseCaches(false);
            if (c.getResponseCode() != 200) return null;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[4096]; int n;
                while ((n = in.read(b)) > 0) { buf.write(b, 0, n); if (buf.size() > 32_768) return null; }   // the replies are ~1 KB
            }
            return new JSONObject(buf.toString("UTF-8"));
        } finally {
            c.disconnect();
        }
    }

    /**
     * Where the weather is for, as {lat, lon}: the place set over adb (wxplace) if there is one, else roughly where the TV's
     * internet connection is (GeoJS, no key), looked up once a day. If a lookup fails, the last answer is used; null if there's none.
     */
    private double[] findPlace() {
        SharedPreferences p = getSharedPreferences("weather", MODE_PRIVATE);
        double[] set = parsePlace(p.getString("set", null));
        if (set != null) return set;
        double[] last = parsePlace(p.getString("found", null));
        long age = System.currentTimeMillis() - p.getLong("foundAt", 0);
        if (last != null && age >= 0 && age < 24 * 60 * 60_000L) return last;
        try {
            JSONObject g = getJson("https://get.geojs.io/v1/ip/geo.json");
            String at = g == null ? null : g.optString("latitude") + "," + g.optString("longitude");
            double[] now = parsePlace(at);
            if (now != null) {
                p.edit().putString("found", at).putLong("foundAt", System.currentTimeMillis()).apply();
                return now;
            }
        } catch (Exception e) {
            Log.w("Castle", "location: " + e);
        }
        return last;
    }

    /** "lat,lon" as numbers, or null if it isn't a place on Earth. */
    private static double[] parsePlace(String s) {
        if (s == null) return null;
        String[] a = s.split(",");
        if (a.length != 2) return null;
        try {
            double lat = Double.parseDouble(a[0].trim()), lon = Double.parseDouble(a[1].trim());
            return Math.abs(lat) <= 90 && Math.abs(lon) <= 180 ? new double[] { lat, lon } : null;   // (NaN fails both)
        } catch (NumberFormatException e) { return null; }
    }

    private boolean fetchWeather() {
        try {
            double[] at = findPlace();
            if (at == null) return false;
            JSONObject r = getJson(String.format(Locale.US, "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f"
                    + "&current=temperature_2m,weather_code,cloud_cover&timezone=auto", at[0], at[1]));   // to about 1 km
            if (r == null) return false;
            JSONObject cur = r.getJSONObject("current");
            double tc = cur.getDouble("temperature_2m");
            JSONObject o = new JSONObject();
            o.put("c", Math.round(tc));
            o.put("f", Math.round(tc * 9 / 5 + 32));
            o.put("code", cur.getInt("weather_code"));
            o.put("cloud", cur.optInt("cloud_cover", -1));
            weatherJson = o.toString();
            return true;
        } catch (Exception e) {
            Log.w("Castle", "weather: " + e);
            return false;
        }
    }

    private String readWeather() {
        String w = weatherJson;
        if (wxOverride < 0) return w;
        try {
            JSONObject o = w.isEmpty() ? new JSONObject().put("c", 12).put("f", 54) : new JSONObject(w);
            return o.put("code", wxOverride).put("cloud", 100).toString();
        } catch (Exception e) { return w; }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        web.evaluateJavascript("window.loadKeep && loadKeep()", null);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP)
                // up a section; at the top, close, unless this is the home screen (then there's nowhere to go back to)
                web.evaluateJavascript("window.tvBack ? tvBack() : false", handled -> { if (!"true".equals(handled) && !isHome) finish(); });
            return true;
        }
        // The remote's Settings (gear) button. Over infrared the TCL remote sends TCL's own key 4077, which the system passes
        // to the app on screen; the stock Google TV home (disabled) answered it with TCL's quick-settings bar, so the castle
        // does the same (2026-12-23). The standard Settings key, should one arrive, gets the same bar.
        if (e.getKeyCode() == TCL_KEY_SETTINGS || e.getKeyCode() == KeyEvent.KEYCODE_SETTINGS) {
            if (e.getAction() == KeyEvent.ACTION_UP && e.getRepeatCount() == 0) openSettings("quick");
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** Home pressed while we're the home screen: back to the castle. */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasCategory(Intent.CATEGORY_HOME)) { isHome = true; web.evaluateJavascript("window.tvHome && tvHome()", null); }
        takeWxOverride(intent);
    }

    @Override protected void onResume() {
        super.onResume(); web.onResume(); web.requestFocus();
        web.evaluateJavascript("window.loadKeep && loadKeep()", null);   // back from an app: refresh Continue watching
    }

    /**
     * Continue watching, from Android TV's Watch Next list (needs READ_TV_LISTINGS, granted over adb or at first start):
     * entries the apps above are part way through (CONTINUE) or have queued up next (NEXT), newest first, at most KEEP_MAX.
     */
    private synchronized String readKeep() {
        JSONArray out = new JSONArray();
        keepLinks.clear();
        if (checkSelfPermission("android.permission.READ_TV_LISTINGS") != PackageManager.PERMISSION_GRANTED) return out.toString();
        String[] cols = { "package_name", "title", "episode_title", "season_display_number", "episode_display_number",
                          "poster_art_uri", "thumbnail_uri", "intent_uri", "last_playback_position_millis", "duration_millis",
                          "watch_next_type", "last_engagement_time_utc_millis", "browsable" };
        Set<String> seen = new HashSet<>();
        try (Cursor c = getContentResolver().query(TvContract.WatchNextPrograms.CONTENT_URI, cols, null, null,
                                                     "last_engagement_time_utc_millis DESC")) {
            while (c != null && c.moveToNext() && out.length() < KEEP_MAX) {
                String pkg = c.getString(0), title = c.getString(1), link = c.getString(7);
                int type = c.isNull(10) ? 0 : c.getInt(10);
                if (!KEEP_APPS.containsKey(pkg) || title == null || link == null) continue;
                if (type != TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE && type != TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT) continue;
                if (!c.isNull(12) && c.getInt(12) == 0) continue;               // hidden by the app
                if (!seen.add(pkg + "\n" + title)) continue;                    // one card per show
                String sub = c.getString(2);
                String se = (c.getString(3) != null && c.getString(4) != null) ? "S" + c.getString(3) + " E" + c.getString(4) : null;
                long pos = c.isNull(8) ? 0 : c.getLong(8), dur = c.isNull(9) ? 0 : c.getLong(9);
                JSONObject o = new JSONObject();
                o.put("i", keepLinks.size());
                o.put("app", KEEP_APPS.get(pkg));
                o.put("title", title);
                o.put("sub", se != null ? (sub != null ? se + " · " + sub : se) : (sub != null ? sub : ""));
                o.put("img", c.getString(5) != null ? c.getString(5) : c.getString(6));
                o.put("p", dur > 0 ? Math.min(1.0, (double) pos / dur) : 0);
                o.put("next", type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT);
                out.put(o);
                keepLinks.add(new String[] { pkg, link });
            }
        } catch (Exception e) {
            Log.w("Castle", "Continue watching: " + e);
        }
        return out.toString();
    }

    /** Resume a Continue watching card in its own app. The link comes from that app's own Watch Next entry. */
    private void openKeep(int i) {
        String pkg, link;
        synchronized (this) {
            if (i < 0 || i >= keepLinks.size()) return;
            pkg = keepLinks.get(i)[0]; link = keepLinks.get(i)[1];
        }
        try {
            Intent in = Intent.parseUri(link, Intent.URI_INTENT_SCHEME);
            in.setSelector(null);
            in.setFlags(in.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            // only ever into the app that wrote the entry
            if (in.getComponent() != null && !pkg.equals(in.getComponent().getPackageName())) in.setComponent(null);
            in.setPackage(pkg);
            if (start(in)) return;
        } catch (Exception e) {
            Log.w("Castle", "Continue watching link: " + e);
        }
        Intent l = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (l == null) l = getPackageManager().getLaunchIntentForPackage(pkg);
        if (l == null || !start(l)) Toast.makeText(this, "Couldn't open " + KEEP_APPS.get(pkg), Toast.LENGTH_SHORT).show();
    }
    @Override protected void onPause() { web.onPause(); super.onPause(); }
    @Override protected void onDestroy() { if (wxThread != null) wxThread.interrupt(); web.destroy(); super.onDestroy(); }

    /** What the page can ask the TV to do. */
    private final class Bridge {
        @JavascriptInterface public void launch(String what) { runOnUiThread(() -> open(what)); }
        /** Continue watching cards, as JSON: [{i, app, title, sub, img, p, next}]. */
        @JavascriptInterface public String keep() { return readKeep(); }
        /** Current weather, as JSON {c, f, code, cloud}, or "" until the first fetch. */
        @JavascriptInterface public String weather() { return readWeather(); }
        @JavascriptInterface public void openKeep(int i) { runOnUiThread(() -> MainActivity.this.openKeep(i)); }
        /** The icons top right: "wifi", "inputs" or "settings". */
        @JavascriptInterface public void openSettings(String which) { runOnUiThread(() -> MainActivity.this.openSettings(which)); }
        /** A film's link: Peacock (peacocktv.com/deeplink) or JioHotstar (hotstar.com) opens it on that film (or just opens, if it can't). */
        @JavascriptInterface public void openFilm(String url) {
            runOnUiThread(() -> {
                String app;
                if (url.startsWith("https://www.peacocktv.com/")) app = "peacock";
                else if (url.startsWith("https://www.hotstar.com/")) app = "jiohotstar";
                else return;
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(APPS.get(app));
                if (!start(i)) open(app);
            });
        }
    }

    /** A settings page, by the page's name for it; anything unknown, or a page the TV can't open, falls back to the main Settings. */
    private void openSettings(String which) {
        Intent in = "quick".equals(which) ? new Intent("com.tcl.settings.action.QUICKSETTINGS")   // TCL's quick-settings bar along the bottom
                  : "wifi".equals(which) ? new Intent(Settings.ACTION_WIFI_SETTINGS)                  // Network & Internet
                  // TCL's Inputs panel (HDMI 1-4, AirPlay, Antenna), what the remote's Input key opens (2026-12-23; Accounts only spun)
                  : "inputs".equals(which) ? new Intent("com.tcl.suspension.action.main").setPackage("com.tcl.suspension")
                  : new Intent(Settings.ACTION_SETTINGS);
        if (!start(in) && !start(new Intent(Settings.ACTION_SETTINGS)))
            Toast.makeText(this, "Couldn't open Settings", Toast.LENGTH_SHORT).show();
    }

    private void open(String what) {
        if ("ps5".equals(what)) {                         // the PlayStation is an HDMI input, not an app
            if (!start(new Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(getString(R.string.ps5_input)))))
                Toast.makeText(this, "Couldn't switch to the PlayStation", Toast.LENGTH_SHORT).show();
            return;
        }
        String pkg = APPS.get(what);
        if (pkg == null) return;
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null || !start(i)) Toast.makeText(this, "Couldn't open " + what, Toast.LENGTH_SHORT).show();
    }

    private boolean start(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
