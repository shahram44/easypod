package com.example.easypod;

// ============================================================================
//  EasyPod — MainActivity (نسخهٔ اصلاح‌شده: EP-WEBVIEW-FIX1)
//  مسیر در پروژه: app/src/main/java/com/example/easypod/MainActivity.java
// ----------------------------------------------------------------------------
//  مبنا: کد رسمی نسخهٔ 1.2.4 (production)
//  تغییر: فقط منطق handleUrlNavigation() + افزودن isInternalHost()
//  اثر:   احراز هویت مرکزی (auth.easypood.ir) داخل WebView خود اپ باز می‌شود
//         و Chrome هرگز برای مراحل ورود/خروج اجرا نمی‌شود.
//         سایر میزبان‌های بیرونی مثل قبل در مرورگر خارجی باز می‌شوند.
//  بقیهٔ منطق (کوکی، Session، اعلان FCM، دانلود، دوربین/QR، Deep Link،
//  Splash) یک‌به‌یک مطابق نسخهٔ 1.2.4 است.
// ============================================================================

import android.Manifest;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import com.google.android.gms.tasks.Task;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "EasyPod_Main";

    private static final String API_BASE = "https://easypood.ir/cmms/api";
    private static final String APP_URL = "https://easypood.ir/cmms/";
    private static final String BASE_HOST = "https://easypood.ir/cmms";

    private static final int NOTIFICATION_PERMISSION_CODE = 100;
    private static final int FILE_CHOOSER_RESULT_CODE = 1;
    private static final int CAMERA_PERMISSION_CODE = 101;

    private static final long LOAD_TIMEOUT_MS = 20000;        // watchdog بارگذاری اولیه
    private static final long SPLASH_MIN_DISPLAY_MS = 3000;   // حداقل نمایش اسپلش
    private static final long POLLING_INTERVAL = 30000;       // فاصلهٔ polling اعلان‌ها
    private static final long FCM_SYNC_DELAY = 5000;          // تأخیر همگام‌سازی FCM پس از لود صفحه
    private static final long FCM_SYNC_MIN_INTERVAL = 120000; // حداقل فاصلهٔ ارسال توکن FCM
    private static final long PULL_REFRESH_TRIGGER_DP = 200;  // آستانهٔ pull-to-refresh

    private WebView webView;
    private ProgressBar progressBar;
    private SwipeRefreshLayout swipeRefresh;
    private LinearLayout errorLayout;
    private Button retryButton;
    private View splashOverlay;
    private View splashTimeoutBox;
    private Button splashRetryButton;
    private Handler splashHandler;
    private long splashShownAt;

    private SharedPreferences prefs;
    private ExecutorService executor;
    private Handler pollingHandler;
    private Runnable pollingRunnable;

    private String pendingNotificationLink;
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingCameraPermissionRequest;

    private int lastNotificationId = 0;
    private boolean isPollingActive = false;
    private boolean initialPageLoaded = false;
    private boolean splashHidden = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        hideStatusBar();
        Log.d(TAG, "🚀 MainActivity onCreate شروع شد");
        Log.d(TAG, "📱 SDK version: " + Build.VERSION.SDK_INT);
        Log.d(TAG, "📱 Device: " + Build.MANUFACTURER + " " + Build.MODEL);

        prefs = getSharedPreferences("easypod_prefs", MODE_PRIVATE);
        lastNotificationId = prefs.getInt("last_notification_id", 0);
        executor = Executors.newSingleThreadExecutor();

        webView = findViewById(R.id.webView);
        progressBar = findViewById(R.id.progressBar);
        swipeRefresh = findViewById(R.id.swipeRefresh);
        errorLayout = findViewById(R.id.errorLayout);
        retryButton = findViewById(R.id.retryButton);
        splashOverlay = findViewById(R.id.splashOverlay);
        splashTimeoutBox = findViewById(R.id.splashTimeoutBox);
        splashRetryButton = findViewById(R.id.splashRetryButton);

        splashHandler = new Handler(Looper.getMainLooper());
        splashShownAt = System.currentTimeMillis();
        setSplashOverlayVersion();

        if (splashRetryButton != null) {
            splashRetryButton.setOnClickListener(v -> retryInitialLoad());
        }

        startInitialLoadWatchdog();
        requestNotificationPermission();
        setupWebView();
        setupSwipeRefresh();
        setupRetryButton();
        handleNotificationIntent(getIntent());

        String initialDeepLink = extractDeepLinkUrl(getIntent());
        if (isNetworkAvailable()) {
            if (initialDeepLink != null) {
                Log.d(TAG, "🚀 باز کردن Deep Link اولیه: " + initialDeepLink);
                webView.loadUrl(initialDeepLink);
            } else {
                webView.loadUrl(APP_URL);
            }
        } else {
            showErrorPage();
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_PERMISSION_CODE);
        }
    }

    private void setupWebView() {
        Log.d(TAG, "🔧 setupWebView شروع");
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBuiltInZoomControls(false);
        settings.setSupportZoom(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrlNavigation(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUrlNavigation(Uri.parse(url));
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                Log.d(TAG, "📄 onPageStarted: " + url);
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setProgress(0);
                errorLayout.setVisibility(View.GONE);
                swipeRefresh.setEnabled(!isChatUrl(url));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                Log.d(TAG, "✅ onPageFinished: " + url);
                progressBar.setVisibility(View.GONE);
                swipeRefresh.setRefreshing(false);
                errorLayout.setVisibility(View.GONE);

                if (!initialPageLoaded) {
                    initialPageLoaded = true;
                    cancelInitialLoadWatchdog();
                }
                dismissSplashOverlayWhenReady();

                if (!isPollingActive) {
                    startPolling();
                }

                new Handler(Looper.getMainLooper()).postDelayed(
                        MainActivity.this::checkIfLoggedInAndSync, FCM_SYNC_DELAY);

                openPendingNotificationLink();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    Log.e(TAG, "❌ onReceivedError: " + error.getDescription());
                    showErrorPage();
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setProgress(newProgress);
                if (newProgress == 100) {
                    progressBar.setVisibility(View.GONE);
                }
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                Log.d(TAG, "🔔 onPermissionRequest صدا زده شد!");
                Log.d(TAG, "   Origin: " + request.getOrigin());
                Log.d(TAG, "   Resources: " + Arrays.toString(request.getResources()));

                boolean needCamera = false;
                boolean needAudio = false;
                for (String resource : request.getResources()) {
                    if ("android.webkit.resource.VIDEO_CAPTURE".equals(resource)) {
                        needCamera = true;
                    }
                    if ("android.webkit.resource.AUDIO_CAPTURE".equals(resource)) {
                        needAudio = true;
                    }
                }
                Log.d(TAG, "   نیاز به دوربین: " + needCamera + " | نیاز به میکروفن: " + needAudio);

                if (!needCamera) {
                    runOnUiThread(() -> {
                        try {
                            request.grant(request.getResources());
                        } catch (Exception e) {
                            Log.e(TAG, "خطا در grant: " + e.getMessage());
                        }
                    });
                    return;
                }

                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED) {
                    Log.d(TAG, "⚠️ دسترسی دوربین نداریم، درخواست از کاربر");
                    pendingCameraPermissionRequest = request;
                    ActivityCompat.requestPermissions(MainActivity.this,
                            new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION_CODE);
                } else {
                    Log.d(TAG, "✅ دسترسی دوربین داریم، grant می‌کنیم");
                    runOnUiThread(() -> {
                        try {
                            request.grant(request.getResources());
                            Log.d(TAG, "✅ grant موفق");
                        } catch (Exception e) {
                            Log.e(TAG, "❌ خطا در grant: " + e.getMessage());
                            try {
                                request.deny();
                            } catch (Exception ignored) {
                            }
                        }
                    });
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams fileChooserParams) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = fileChooserParams.createIntent();
                try {
                    startActivityForResult(intent, FILE_CHOOSER_RESULT_CODE);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            try {
                DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                request.setMimeType(mimetype);
                String cookies = CookieManager.getInstance().getCookie(url);
                request.addRequestHeader("cookie", cookies);
                request.addRequestHeader("User-Agent", userAgent);
                request.setDescription("در حال دانلود فایل...");
                request.setTitle(URLUtil.guessFileName(url, contentDisposition, mimetype));
                request.allowScanningByMediaScanner();
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                        URLUtil.guessFileName(url, contentDisposition, mimetype));
                DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                dm.enqueue(request);
                Toast.makeText(getApplicationContext(), "دانلود شروع شد...", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(getApplicationContext(), "خطا در دانلود", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void checkIfLoggedInAndSync() {
        if (webView == null) {
            return;
        }
        webView.evaluateJavascript(
                "(function() {"
                        + "   var navbarUser = document.querySelector('.navbar-user');"
                        + "   var loginForm = document.querySelector('form#loginFormSubmit');"
                        + "   var isLoggedIn = (navbarUser !== null) && (loginForm === null);"
                        + "   var userIdMeta = document.querySelector('meta[name=\"user-id\"]');"
                        + "   if (userIdMeta && userIdMeta.content && parseInt(userIdMeta.content) > 0) {"
                        + "       isLoggedIn = true;"
                        + "   }"
                        + "   return isLoggedIn ? 'YES' : 'NO';"
                        + "})()",
                (String result) -> {
                    boolean isLoggedIn = result != null && result.contains("YES");
                    if (isLoggedIn) {
                        syncFcmTokenWithServer();
                    }
                });
    }

    private void startPolling() {
        if (isPollingActive) {
            return;
        }
        isPollingActive = true;
        pollingHandler = new Handler(Looper.getMainLooper());
        Runnable runnable = new Runnable() {
            @Override
            public void run() {
                fetchNewNotifications();
                if (pollingHandler != null) {
                    pollingHandler.postDelayed(this, POLLING_INTERVAL);
                }
            }
        };
        pollingRunnable = runnable;
        pollingHandler.postDelayed(runnable, SPLASH_MIN_DISPLAY_MS);
    }

    private void stopPolling() {
        isPollingActive = false;
        if (pollingHandler != null && pollingRunnable != null) {
            pollingHandler.removeCallbacks(pollingRunnable);
        }
    }

    private void fetchNewNotifications() {
        if (isNetworkAvailable()) {
            lastNotificationId = Math.max(lastNotificationId, prefs.getInt("last_notification_id", 0));
            executor.execute(() -> {
                try {
                    URL url = new URL(API_BASE + "/notifications/since/" + lastNotificationId);
                    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("GET");
                    conn.setRequestProperty("Cookie", CookieManager.getInstance().getCookie(API_BASE));
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(10000);

                    int responseCode = conn.getResponseCode();
                    if (responseCode != 200) {
                        return;
                    }

                    BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                    StringBuilder response = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        response.append(line);
                    }
                    reader.close();
                    conn.disconnect();

                    JSONObject json = new JSONObject(response.toString());
                    if ("success".equals(json.optString("status"))) {
                        JSONArray data = json.optJSONArray("data");
                        if (data != null && data.length() != 0) {
                            for (int i = 0; i < data.length(); i++) {
                                JSONObject notif = data.getJSONObject(i);
                                int id = notif.getInt("id");
                                String title = notif.getString("title");
                                String message = notif.getString("message");
                                String link = notif.optString("link", "");
                                String icon = notif.optString("icon", "🔔");
                                runOnUiThread(() -> NotificationHelper.showNotification(
                                        MainActivity.this, id, icon + " " + title, message, link));
                                if (id > lastNotificationId) {
                                    lastNotificationId = id;
                                }
                            }
                            prefs.edit().putInt("last_notification_id", lastNotificationId).apply();
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }
    }

    private void syncFcmTokenWithServer() {
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener((Task<String> task) -> {
            if (!task.isSuccessful() || task.getResult() == null) {
                Log.e(TAG, "syncFcm: خطا", task.getException());
                return;
            }
            String token = task.getResult();
            long lastSyncTime = prefs.getLong("last_fcm_sync_time", 0L);
            long now = System.currentTimeMillis();
            if (now - lastSyncTime < FCM_SYNC_MIN_INTERVAL) {
                return;
            }
            TokenSender.send(getApplicationContext(), token);
            prefs.edit().putLong("last_fcm_sync_time", now).apply();
        });
    }

    private void handleNotificationIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String link = intent.getStringExtra("notification_link");
        if (link == null || link.trim().isEmpty()) {
            link = intent.getStringExtra("link");
        }
        if (link != null && !link.trim().isEmpty()) {
            pendingNotificationLink = link.trim();
        }
        try {
            String tappedId = intent.getStringExtra("notification_id");
            if (tappedId != null && !tappedId.trim().isEmpty()) {
                int idVal = Integer.parseInt(tappedId.trim());
                if (idVal > lastNotificationId) {
                    lastNotificationId = idVal;
                }
                if (idVal > prefs.getInt("last_notification_id", 0)) {
                    prefs.edit().putInt("last_notification_id", idVal).apply();
                }
            }
        } catch (NumberFormatException ignored) {
        }
    }

    // ==========================================================================
    //  EP-WEBVIEW-FIX1 — بخش اصلاح‌شده
    //  قبلی: فقط هاستِ دقیق "easypood.ir" داخلی بود؛ هر هاست دیگری (از جمله
    //        auth.easypood.ir) با openExternal() به مرورگر خارجی سپرده می‌شد و
    //        کل فرآیند ورود SSO در Chrome ادامه پیدا می‌کرد.
    //  جدید: دامنهٔ سازمانی + تمام زیردامنه‌ها ("*.easypood.ir") داخل WebView
    //        باز می‌شوند؛ میزبان‌های بیرونی مثل قبل خارجی می‌مانند.
    // ==========================================================================

    private boolean isInternalHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase();
        // دامنهٔ سازمانی + تمام زیردامنه‌ها (auth.easypood.ir و ...)
        return h.equals("easypood.ir") || h.endsWith(".easypood.ir");
    }

    public boolean handleUrlNavigation(Uri uri) {
        if (uri == null || uri.getScheme() == null) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase();
        if (scheme.equals("https") || scheme.equals("http")) {
            String host = uri.getHost();
            if (isInternalHost(host)) {
                return false; // بارگذاری داخل WebView خود اپلیکیشن
            }
            openExternal(uri); // میزبان‌های بیرونی → مرورگر خارجی (رفتار قبلی)
            return true;
        }
        if (!scheme.equals("tel") && !scheme.equals("sms") && !scheme.equals("smsto")
                && !scheme.equals("mailto") && !scheme.equals("geo")
                && !scheme.equals("whatsapp") && !scheme.equals("intent")
                && !scheme.equals("market")) {
            return false;
        }
        openExternal(uri);
        return true;
    }
    // ======================= پایان بخش اصلاح‌شده ==============================

    private void openExternal(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "برنامه‌ای برای باز کردن لینک پیدا نشد: " + uri);
            Toast.makeText(this, "برنامه‌ای برای باز کردن این لینک پیدا نشد", Toast.LENGTH_SHORT).show();
        }
    }

    private String extractDeepLinkUrl(Intent intent) {
        if (intent == null || intent.getData() == null) {
            return null;
        }
        Uri data = intent.getData();
        String scheme = data.getScheme();
        if (!"easypod".equalsIgnoreCase(scheme)) {
            return null;
        }
        String host = data.getHost();
        String path = data.getPath();
        if (host == null) {
            host = "";
        }
        String fullPath = (path == null || path.isEmpty()) ? "/" + host : "/" + host + path;
        return BASE_HOST + fullPath;
    }

    private void openPendingNotificationLink() {
        if (pendingNotificationLink == null || webView == null) {
            return;
        }
        String link = pendingNotificationLink;
        String targetUrl;
        if (link.startsWith("/")) {
            targetUrl = "https://easypood.ir" + link;
        } else if (link.startsWith(APP_URL)) {
            targetUrl = link;
        } else {
            pendingNotificationLink = null;
            return;
        }
        pendingNotificationLink = null;
        if (!targetUrl.equals(webView.getUrl())) {
            webView.loadUrl(targetUrl);
        }
    }

    private void setupSwipeRefresh() {
        swipeRefresh.setOnRefreshListener(() -> {
            if (!isNetworkAvailable()) {
                swipeRefresh.setRefreshing(false);
                showErrorPage();
            } else {
                webView.reload();
            }
        });
        try {
            int triggerPx = (int) (getResources().getDisplayMetrics().density * PULL_REFRESH_TRIGGER_DP);
            swipeRefresh.setDistanceToTriggerSync(triggerPx);
        } catch (Exception e) {
            Log.w(TAG, "setDistanceToTriggerSync failed: " + e.getMessage());
        }
        swipeRefresh.setColorSchemeResources(android.R.color.holo_blue_bright);
    }

    private void setupRetryButton() {
        retryButton.setOnClickListener(v -> {
            if (isNetworkAvailable()) {
                errorLayout.setVisibility(View.GONE);
                webView.loadUrl(APP_URL);
            } else {
                Toast.makeText(this, "هنوز اینترنت وصل نیست", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showErrorPage() {
        dismissSplashOverlay();
        errorLayout.setVisibility(View.VISIBLE);
        progressBar.setVisibility(View.GONE);
        swipeRefresh.setRefreshing(false);
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        NetworkInfo activeNetwork = cm.getActiveNetworkInfo();
        return activeNetwork != null && activeNetwork.isConnected();
    }

    private boolean isChatUrl(String url) {
        if (url == null) {
            return false;
        }
        try {
            String path = Uri.parse(url).getPath();
            return path != null && path.contains("/chat");
        } catch (Exception e) {
            return false;
        }
    }

    private void setSplashOverlayVersion() {
        try {
            TextView tv = findViewById(R.id.splashOverlayVersion);
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (tv != null && v != null && !v.isEmpty()) {
                tv.setText("EasyPod v" + v);
            }
        } catch (Exception ignored) {
        }
    }

    private void startInitialLoadWatchdog() {
        if (splashHandler != null) {
            splashHandler.removeCallbacksAndMessages(null);
        }
        splashHandler.postDelayed(() -> {
            if (!initialPageLoaded && !splashHidden) {
                Log.w(TAG, "⏳ بارگذاری اولیه بیش از ۲۰ ثانیه طول کشید");
                showLoadTimeoutUI();
            }
        }, LOAD_TIMEOUT_MS);
    }

    private void cancelInitialLoadWatchdog() {
        if (splashHandler != null) {
            splashHandler.removeCallbacksAndMessages(null);
        }
    }

    private void showLoadTimeoutUI() {
        if (splashTimeoutBox != null) {
            splashTimeoutBox.setVisibility(View.VISIBLE);
        }
    }

    private void dismissSplashOverlayWhenReady() {
        if (splashOverlay == null || splashHidden) {
            return;
        }
        long delay = SPLASH_MIN_DISPLAY_MS - (System.currentTimeMillis() - splashShownAt);
        if (delay > 0) {
            splashHandler.postDelayed(this::dismissSplashOverlay, delay);
        } else {
            dismissSplashOverlay();
        }
    }

    private void dismissSplashOverlay() {
        splashHidden = true;
        if (splashHandler != null) {
            splashHandler.removeCallbacksAndMessages(null);
        }
        if (splashTimeoutBox != null) {
            splashTimeoutBox.setVisibility(View.GONE);
        }
        if (splashOverlay != null) {
            splashOverlay.setVisibility(View.GONE);
        }
    }

    private void retryInitialLoad() {
        if (splashTimeoutBox != null) {
            splashTimeoutBox.setVisibility(View.GONE);
        }
        if (!isNetworkAvailable()) {
            Toast.makeText(this, "هنوز اینترنت وصل نیست", Toast.LENGTH_SHORT).show();
            return;
        }
        initialPageLoaded = false;
        startInitialLoadWatchdog();
        webView.reload();
    }

    private void hideStatusBar() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.statusBars());
                }
                return;
            }
            getWindow().getDecorView().setSystemUiVisibility(4100); // FULLSCREEN | IMMERSIVE_STICKY
        } catch (Exception e) {
            Log.w(TAG, "hideStatusBar error: " + e.getMessage());
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideStatusBar();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (isPollingActive && pollingHandler != null) {
            pollingHandler.postDelayed(pollingRunnable, POLLING_INTERVAL);
        } else if (isNetworkAvailable()) {
            startPolling();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (pollingHandler != null && pollingRunnable != null) {
            pollingHandler.removeCallbacks(pollingRunnable);
        }
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        if (executor != null) {
            executor.shutdown();
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNotificationIntent(intent);
        String deepLinkUrl = extractDeepLinkUrl(intent);
        if (deepLinkUrl != null && webView != null) {
            webView.loadUrl(deepLinkUrl);
        } else {
            openPendingNotificationLink();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Log.d(TAG, "📋 onRequestPermissionsResult: requestCode=" + requestCode);

        if (requestCode == NOTIFICATION_PERMISSION_CODE) {
            if (grantResults.length == 0 || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "برای دریافت اعلان‌های EasyPod، اجازهٔ اعلان را فعال کنید.",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }

        if (requestCode == CAMERA_PERMISSION_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Log.d(TAG, "✅ دسترسی دوربین داده شد");
                Toast.makeText(this, "✅ دسترسی دوربین فعال شد. اکنون می‌توانید QR اسکن کنید.",
                        Toast.LENGTH_LONG).show();
                if (pendingCameraPermissionRequest != null) {
                    final PermissionRequest req = pendingCameraPermissionRequest;
                    pendingCameraPermissionRequest = null;
                    runOnUiThread(() -> grantCameraRequest(req));
                }
            } else {
                Log.w(TAG, "❌ دسترسی دوربین رد شد");
                Toast.makeText(this, "برای اسکن QR، دسترسی دوربین لازم است. لطفاً از تنظیمات اپ آن را فعال کنید.",
                        Toast.LENGTH_LONG).show();
                if (pendingCameraPermissionRequest != null) {
                    final PermissionRequest req = pendingCameraPermissionRequest;
                    runOnUiThread(() -> {
                        try {
                            req.deny();
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
        }
    }

    private static void grantCameraRequest(PermissionRequest req) {
        try {
            req.grant(req.getResources());
            Log.d(TAG, "✅ grant پس از تأیید کاربر");
        } catch (Exception e) {
            Log.e(TAG, "❌ خطا در grant: " + e.getMessage());
            try {
                req.deny();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_RESULT_CODE) {
            if (filePathCallback == null) {
                return;
            }
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (!webView.canGoBack()) {
            super.onBackPressed();
        } else {
            webView.goBack();
        }
    }
}
