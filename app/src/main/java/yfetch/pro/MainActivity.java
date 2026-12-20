package yfetch.pro;


import android.Manifest;
import android.annotation.SuppressLint;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.view.View;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

public class MainActivity extends AppCompatActivity {
    private WebView webView;
    private SwipeRefreshLayout refreshLayout;
    private com.google.android.gms.ads.AdView adView;
    private com.google.android.gms.ads.rewarded.RewardedAd rewardedAd;
    private boolean rewardedLoading = false;
    private com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd rewardedInterstitialAd;
    private boolean rewardedInterstitialLoading = false;
    private com.google.android.gms.ads.nativead.NativeAd currentNativeAd;
    private int downloadNotifId = 9000;
    private ValueCallback<Uri[]> fileChooserCallback;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    // Photo Picker contracts (used only to build the intent and parse the result)
    private final androidx.activity.result.contract.ActivityResultContract<PickVisualMediaRequest, ?> pickSingleContract =
        new ActivityResultContracts.PickVisualMedia();
    private final androidx.activity.result.contract.ActivityResultContract<PickVisualMediaRequest, ?> pickMultipleContract =
        new ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK_ITEMS);
    private androidx.activity.result.contract.ActivityResultContract<PickVisualMediaRequest, ?> pickerContract;
    // Max photos/videos selectable at once when the page allows multiple files (must be 2..100).
    private static final int MAX_PICK_ITEMS = 30;
    private PermissionRequest pendingWebPermissionRequest;
    // true while the system FILE picker (PDF/DOCX) is open instead of the Photo Picker
    private boolean docPickerMode = false;

    // Pending download details (queued while rewarded ad is shown)
    private String pendingDlUrl;
    private String pendingDlUserAgent;
    private String pendingDlContentDisposition;
    private String pendingDlMimeType;
    private long pendingDlContentLength;

    /**
     * A blob:/data: download. The bytes are grabbed from the page IMMEDIATELY (before the
     * rewarded ad), because pages usually revoke blob URLs seconds after the click and the
     * ad takes longer than that. The file is saved once BOTH the ad is done AND bytes are in.
     */
    private static class PendingBlob {
        final int id;
        final int notifId;
        String mime;
        String disposition;
        String sourceUrl;
        // Bytes are streamed to a cache file (not RAM) so large videos (mp4) don't run out of memory.
        java.io.File file;
        java.io.OutputStream out;
        void append(byte[] b, int off, int len) throws java.io.IOException {
            if (out != null) out.write(b, off, len);
        }
        void closeOut() {
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
            out = null;
        }
        void discard() {
            closeOut();
            try { if (file != null) file.delete(); } catch (Throwable ignored) {}
        }
        boolean dataReady = false;
        boolean adDone = false;
        boolean finished = false;
        String error = null;
        PendingBlob(int id, int notifId) { this.id = id; this.notifId = notifId; }
    }
    private final java.util.concurrent.ConcurrentHashMap<Integer, PendingBlob> pendingBlobs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private int blobSeq = 0;

    private static final String START_URL = "https://yfetch.nnadigideon17.workers.dev";
    private static final String HOST = "yfetch.nnadigideon17.workers.dev";
    private static final int REQ_PERMISSIONS = 4242;
    private static final String REWARDED_AD_UNIT_ID = "ca-app-pub-9769231127538087/1162656976";
    private static final String REWARDED_INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-9769231127538087/1151255826";
    private static final String NATIVE_AD_UNIT_ID = "ca-app-pub-9769231127538087/5145544685";
    private static final String DOWNLOAD_CHANNEL_ID = "git2app_downloads";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Swap from splash theme back to the normal app theme before drawing the WebView.
        setTheme(R.style.AppTheme);
        super.onCreate(savedInstanceState);
        // Force status bar and navigation bar to solid black on every generated app.
        getWindow().setStatusBarColor(0xFF000000);
        getWindow().setNavigationBarColor(0xFF000000);
        // Use light (white) icons on the black bars.
        try {
            View decor = getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        } catch (Throwable ignored) {}
        setContentView(R.layout.activity_main);
        refreshLayout = findViewById(R.id.refresh);
        webView = findViewById(R.id.webview);
        // Only trigger pull-to-refresh when the WebView is actually at the top,
        // so normal scrolling never gets hijacked into a reload.
        refreshLayout.setOnRefreshListener(() -> webView.reload());
        webView.getViewTreeObserver().addOnScrollChangedListener(() -> {
            refreshLayout.setEnabled(webView.getScrollY() == 0);
        });

        // notifications disabled
        createDownloadNotificationChannel();
        requestRuntimePermissions();
        registerFileChooser();
        adView = findViewById(R.id.adView);
        com.google.android.gms.ads.MobileAds.initialize(this, initStatus -> {
            if (adView != null) {
                try {
                    adView.loadAd(new com.google.android.gms.ads.AdRequest.Builder().build());
                } catch (Throwable ignored) {}
            }
            loadRewardedAd();
            loadRewardedInterstitialAd();
            loadNativeAd();
        });

        // JS bridge so blob:/data: downloads can be handed to native code
        webView.addJavascriptInterface(new Git2AppDownloadBridge(), "Git2AppDownload");

        // Native handler for any download the WebView triggers (content-disposition, <a download>, etc.)
        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            if (url == null) return;
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                queueBlobDownloadWithReward(url, mimetype, contentDisposition);
                return;
            }
            queueDownloadWithReward(url, userAgent, contentDisposition, mimetype, contentLength);
        });

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " YFetchProApp/2.2");
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    pendingWebPermissionRequest = request;
                    request.grant(request.getResources());
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback, FileChooserParams params) {
                if (fileChooserCallback != null) fileChooserCallback.onReceiveValue(null);
                fileChooserCallback = filePathCallback;
                try {
                    // Uploads are limited to photos/videos: use the system Photo Picker
                    // (no storage permission needed). On devices without it, AndroidX falls
                    // back to the system document picker automatically.
                    String[] accept = params.getAcceptTypes();
                    boolean multiple = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;

                    // PDF / DOCX / other documents: open the system FILE picker instead of Photos.
                    java.util.ArrayList<String> docMimes = documentMimeTypesFor(accept);
                    if (docMimes != null) {
                        docPickerMode = true;
                        pickerContract = null;
                        Intent docIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        docIntent.addCategory(Intent.CATEGORY_OPENABLE);
                        docIntent.setType("*/*");
                        docIntent.putExtra(Intent.EXTRA_MIME_TYPES, docMimes.toArray(new String[0]));
                        if (multiple) docIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        fileChooserLauncher.launch(docIntent);
                        return true;
                    }
                    docPickerMode = false;
                    pickerContract = multiple ? pickMultipleContract : pickSingleContract;
                    PickVisualMediaRequest req = new PickVisualMediaRequest.Builder()
                        .setMediaType(visualMediaTypeFor(accept))
                        .build();
                    Intent intent = pickerContract.createIntent(MainActivity.this, req);
                    fileChooserLauncher.launch(intent);
                    return true;
                } catch (Exception e) {
                    fileChooserCallback = null;
                    return false;
                }
            }

        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri uri = req.getUrl();
                String scheme = uri.getScheme();
                if ("tel".equals(scheme) || "mailto".equals(scheme) || "sms".equals(scheme) || "geo".equals(scheme) || "intent".equals(scheme)) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) {}
                    return true;
                }
                String host = uri.getHost();
                if (host != null && (host.equals(HOST) || host.endsWith("." + HOST))) {
                    return false;
                }
                try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) {}
                return true;
            }
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) { }
            @Override
            public void onPageFinished(WebView view, String url) {
                if (refreshLayout != null) refreshLayout.setRefreshing(false);
                // Force a mobile-friendly viewport; don't block scroll or overscroll.
                String viewportJs = "(function(){try{"
                    + "var m=document.querySelector('meta[name=viewport]');"
                    + "if(!m){m=document.createElement('meta');m.name='viewport';document.head.appendChild(m);} "
                    + "m.setAttribute('content','width=device-width,initial-scale=1,maximum-scale=5,viewport-fit=cover');"
                    + "var s=document.getElementById('__git2app_fix');"
                    + "if(!s){s=document.createElement('style');s.id='__git2app_fix';"
                    + "s.innerHTML='html,body{-webkit-text-size-adjust:100%!important;}img,video,iframe{max-width:100%!important;height:auto!important;}';"
                    + "document.head.appendChild(s);} "
                    + "}catch(e){}})();";
                view.evaluateJavascript(viewportJs, null);
                String saved = getSharedPreferences("fcm", MODE_PRIVATE).getString("token", null);
                if (saved != null) {
                    String js = "window.__FCM_TOKEN__ = '" + saved + "';"
                        + "if(window.onFcmToken) window.onFcmToken('" + saved + "');";
                    view.evaluateJavascript(js, null);
                }
            }
        });

        // Listen for new FCM tokens and push them into the WebView live
        androidx.localbroadcastmanager.content.LocalBroadcastManager.getInstance(this)
            .registerReceiver(new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context ctx, android.content.Intent intent) {
                    String token = intent.getStringExtra("token");
                    if (token != null && webView != null) {
                        String js = "window.__FCM_TOKEN__ = '" + token + "';"
                            + "if(window.onFcmToken) window.onFcmToken('" + token + "');";
                        runOnUiThread(() -> webView.evaluateJavascript(js, null));
                    }
                }
            }, new android.content.IntentFilter("FCM_TOKEN"));

        // pull-to-refresh disabled by request
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            String initialUrl = extractSafeUrl(getIntent());
            webView.loadUrl(initialUrl != null ? initialUrl : START_URL);
        }
    }

    /**
     * Cross-App Scripting hardening: validate any URL coming from an Intent
     * before loading it into the WebView. Only allow http(s) URLs whose host
     * matches the app's own origin (HOST or a subdomain of it). Rejects
     * javascript:, data:, file:, content:, and any third-party origin.
     */
    private String extractSafeUrl(Intent intent) {
        if (intent == null) return null;
        String candidate = intent.getStringExtra("open_url");
        if (candidate == null || candidate.isEmpty()) {
            Uri data = intent.getData();
            if (data != null) candidate = data.toString();
        }
        if (candidate == null || candidate.isEmpty()) return null;
        try {
            Uri uri = Uri.parse(candidate);
            String scheme = uri.getScheme();
            if (scheme == null) return null;
            scheme = scheme.toLowerCase(java.util.Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
            String host = uri.getHost();
            if (host == null) return null;
            host = host.toLowerCase(java.util.Locale.ROOT);
            String allowed = HOST.toLowerCase(java.util.Locale.ROOT);
            if (host.equals(allowed) || host.endsWith("." + allowed)) {
                return uri.toString();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void registerFileChooser() {
        fileChooserLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (fileChooserCallback == null) return;
                Uri[] uris = null;
                java.util.ArrayList<Uri> picked = new java.util.ArrayList<>();
                if (docPickerMode) {
                    // File picker result: a single Uri or a ClipData with several.
                    Intent data = result.getData();
                    if (result.getResultCode() == RESULT_OK && data != null) {
                        android.content.ClipData clip = data.getClipData();
                        if (clip != null) {
                            for (int i = 0; i < clip.getItemCount(); i++) {
                                Uri u = clip.getItemAt(i).getUri();
                                if (u != null) picked.add(u);
                            }
                        } else if (data.getData() != null) {
                            picked.add(data.getData());
                        }
                    }
                } else if (pickerContract != null && result.getResultCode() == RESULT_OK) {
                    Object parsed = pickerContract.parseResult(result.getResultCode(), result.getData());
                    if (parsed instanceof Uri) {
                        picked.add((Uri) parsed);
                    } else if (parsed instanceof java.util.List) {
                        for (Object o : (java.util.List<?>) parsed) {
                            if (o instanceof Uri) picked.add((Uri) o);
                        }
                    }
                }
                if (!picked.isEmpty()) uris = picked.toArray(new Uri[0]);
                fileChooserCallback.onReceiveValue(uris);
                fileChooserCallback = null;
                pickerContract = null;
                docPickerMode = false;
            }
        );
    }

    /**
     * If the page's accept types ask for documents (pdf, doc, docx, txt, ...), returns the list of
     * MIME types for the system file picker. Returns null when the page only wants photos/videos
     * (or doesn't say), so the Photo Picker is used as before.
     */
    private java.util.ArrayList<String> documentMimeTypesFor(String[] accept) {
        if (accept == null) return null;
        java.util.LinkedHashSet<String> mimes = new java.util.LinkedHashSet<>();
        boolean wantsDocument = false;
        for (String a : accept) {
            if (a == null) continue;
            String t = a.trim().toLowerCase(java.util.Locale.ROOT);
            if (t.isEmpty() || t.equals("*/*")) continue;
            if (t.startsWith("image/") || t.startsWith("video/")) { mimes.add(t); continue; }
            if (t.startsWith(".")) {
                String ext = t.substring(1);
                String m;
                switch (ext) {
                    case "pdf":  m = "application/pdf"; break;
                    case "doc":  m = "application/msword"; break;
                    case "docx": m = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"; break;
                    default:
                        m = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                }
                if (m != null) {
                    mimes.add(m);
                    if (m.startsWith("image/") || m.startsWith("video/")) continue;
                    wantsDocument = true;
                }
                continue;
            }
            // A MIME type that is not image/video (application/pdf, text/plain, ...)
            mimes.add(t);
            wantsDocument = true;
        }
        if (!wantsDocument || mimes.isEmpty()) return null;
        return new java.util.ArrayList<>(mimes);
    }

    /** Picks ImageOnly / VideoOnly / ImageAndVideo from the page's accept types. */
    private ActivityResultContracts.PickVisualMedia.VisualMediaType visualMediaTypeFor(String[] accept) {
        boolean image = false, video = false;
        if (accept != null) {
            for (String a : accept) {
                if (a == null) continue;
                String t = a.trim().toLowerCase(java.util.Locale.ROOT);
                if (t.startsWith("image/")) image = true;
                else if (t.startsWith("video/")) video = true;
            }
        }
        if (image && !video) return ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE;
        if (video && !image) return ActivityResultContracts.PickVisualMedia.VideoOnly.INSTANCE;
        return ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                getString(R.string.default_notification_channel_id),
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("Push notifications");
            channel.enableLights(true);
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 250, 250, 250});
            channel.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private void createDownloadNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                DOWNLOAD_CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("File download progress and completion");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private int nextDownloadNotifId() { return ++downloadNotifId; }

    private void notifyDownloadProgress(int notifId, String fileName) {
        try {
            androidx.core.app.NotificationCompat.Builder b = new androidx.core.app.NotificationCompat.Builder(this, DOWNLOAD_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading " + fileName)
                .setContentText("Saving to Downloads…")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(0, 0, true);
            NotificationManager nm = (NotificationManager) getSystemService(android.content.Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(notifId, b.build());
        } catch (Throwable ignored) {}
    }

    private void notifyDownloadComplete(int notifId, String fileName, boolean success, String errMsg) {
        try {
            androidx.core.app.NotificationCompat.Builder b = new androidx.core.app.NotificationCompat.Builder(this, DOWNLOAD_CHANNEL_ID)
                .setSmallIcon(success ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error)
                .setContentTitle(success ? "Download complete" : "Download failed")
                .setContentText(success ? (fileName + " saved to Downloads") : (fileName + ": " + (errMsg == null ? "error" : errMsg)))
                .setAutoCancel(true)
                .setOngoing(false)
                .setProgress(0, 0, false);
            NotificationManager nm = (NotificationManager) getSystemService(android.content.Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(notifId, b.build());
        } catch (Throwable ignored) {}
    }

    private void requestRuntimePermissions() {
        // Photos/videos are picked through the system Photo Picker, so no READ_MEDIA_* /
        // READ_EXTERNAL_STORAGE permission is requested here.
        java.util.ArrayList<String> needed = new java.util.ArrayList<>();
        String[] candidates = new String[] {
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        };
        for (String p : candidates) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) needed.add(p);
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    // ============================================================
    //  Downloads (with optional AdMob rewarded-ad gating)
    // ============================================================

    private void queueDownloadWithReward(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
        pendingDlUrl = url;
        pendingDlUserAgent = userAgent;
        pendingDlContentDisposition = contentDisposition;
        pendingDlMimeType = mimetype;
        pendingDlContentLength = contentLength;
        showRewardedAdThen(this::startPendingDownload);
    }

    private void queueBlobDownloadWithReward(String url, String mimetype, String contentDisposition) {
        final PendingBlob p = new PendingBlob(++blobSeq, nextDownloadNotifId());
        p.mime = mimetype;
        p.disposition = contentDisposition;
        p.sourceUrl = url;
        pendingBlobs.put(p.id, p);
        try {
            p.file = java.io.File.createTempFile("yfetch_dl_", ".tmp", getCacheDir());
            p.out = new java.io.BufferedOutputStream(new java.io.FileOutputStream(p.file), 65536);
        } catch (Throwable t) {
            p.error = "Cannot create temp file: " + t.getMessage();
        }

        // 1) Grab the bytes right now, while the blob still exists.
        if (url.startsWith("data:")) {
            loadDataUrlNow(p, url);
        } else {
            grabBlobNow(p, url);
        }

        // 2) Show the ad. When it is finished (reward earned) the save happens
        //    as soon as the bytes are in.
        showRewardedAdThen(() -> {
            synchronized (p) { p.adDone = true; }
            finishBlobIfReady(p);
        }, () -> { pendingBlobs.remove(p.id); p.discard(); });
    }

    /** Decode a data: URL natively (no JavaScript needed). */
    private void loadDataUrlNow(PendingBlob p, String url) {
        try {
            int comma = url.indexOf(',');
            if (comma < 0) throw new IllegalArgumentException("bad data url");
            String header = url.substring(5, comma);
            String payload = url.substring(comma + 1);
            byte[] bytes;
            if (header.endsWith(";base64")) {
                bytes = android.util.Base64.decode(payload, android.util.Base64.DEFAULT);
                header = header.substring(0, header.length() - 7);
            } else {
                bytes = Uri.decode(payload).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            int semi = header.indexOf(';');
            String m = semi >= 0 ? header.substring(0, semi) : header;
            if (m != null && !m.isEmpty()) p.mime = m;
            synchronized (p) {
                p.append(bytes, 0, bytes.length);
                p.closeOut();
                p.dataReady = true;
            }
        } catch (Throwable t) {
            synchronized (p) { p.error = String.valueOf(t.getMessage()); }
        }
    }

    /** Read the blob inside the page and stream it to native code in base64 chunks. */
    private void grabBlobNow(PendingBlob p, String url) {
        String quotedUrl = org.json.JSONObject.quote(url);
        String js =
            "(function(id,u){try{"
          + "fetch(u).then(function(r){return r.blob();}).then(function(b){"
          + "var CH=1048576,o=0;"                       // read 1 MB at a time: safe for big videos
          + "function next(){"
          + "if(o>=b.size){Git2AppDownload.blobDone(id,b.type||'');return;}"
          + "var rd=new FileReader();"
          + "rd.onloadend=function(){try{"
          + "var d=rd.result||'';var i=d.indexOf(',');"
          + "Git2AppDownload.blobChunk(id,i>=0?d.substring(i+1):d);"
          + "o+=CH;setTimeout(next,0);"
          + "}catch(e){Git2AppDownload.blobError(id,String(e));}};"
          + "rd.onerror=function(){Git2AppDownload.blobError(id,'read error');};"
          + "rd.readAsDataURL(b.slice(o,o+CH));"
          + "}"
          + "next();"
          + "}).catch(function(e){Git2AppDownload.blobError(id,String(e));});"
          + "}catch(e){Git2AppDownload.blobError(id,String(e));}})(" + p.id + "," + quotedUrl + ");";
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    /** Saves the file once the ad is finished AND the bytes have arrived. */
    private void finishBlobIfReady(final PendingBlob p) {
        synchronized (p) {
            if (p.finished) return;
            if (!p.adDone) return;
            if (!p.dataReady && p.error == null) return;
            p.finished = true;
        }
        pendingBlobs.remove(p.id);
        new Thread(() -> {
            String best = p.mime;
            String fileName = android.webkit.URLUtil.guessFileName(
                (p.sourceUrl == null || p.sourceUrl.isEmpty()) ? "download" : p.sourceUrl, p.disposition, best);
            if (p.error != null) {
                p.discard();
                notifyDownloadComplete(p.notifId, fileName, false, p.error);
                final String em = p.error;
                runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this, "Download failed: " + em, android.widget.Toast.LENGTH_LONG).show());
                return;
            }
            notifyDownloadProgress(p.notifId, fileName);
            p.closeOut();
            saveFile(p.file, fileName, best == null || best.isEmpty() ? "application/octet-stream" : best, p.notifId);
            p.discard();
        }).start();
    }

    private void showRewardedAdThen(final Runnable proceed) {
        showRewardedAdThen(proceed, null);
    }

    private void showRewardedAdThen(final Runnable proceed, final Runnable cancel) {
        if (rewardedAd != null) {
            final boolean[] rewarded = { false };
            rewardedAd.setFullScreenContentCallback(new com.google.android.gms.ads.FullScreenContentCallback() {
                @Override public void onAdDismissedFullScreenContent() {
                    rewardedAd = null;
                    loadRewardedAd();
                    if (rewarded[0]) {
                        // Ad fully watched — start the download now that the ad UI is gone.
                        proceed.run();
                    } else {
                        if (cancel != null) cancel.run();
                        android.widget.Toast.makeText(MainActivity.this, "Watch the ad to start your download", android.widget.Toast.LENGTH_SHORT).show();
                    }
                }
                @Override public void onAdFailedToShowFullScreenContent(com.google.android.gms.ads.AdError adError) {
                    rewardedAd = null;
                    loadRewardedAd();
                    proceed.run();
                }
            });
            rewardedAd.show(MainActivity.this, rewardItem -> {
                // Just record that the reward was earned; actual download runs on dismissal.
                rewarded[0] = true;
            });
        } else if (rewardedInterstitialAd != null) {
            // Rewarded ad not ready: fall back to the rewarded INTERSTITIAL.
            // Google policy: show an intro screen that lets the user opt out first.
            loadRewardedAd();
            showRewardedInterstitialThen(proceed, cancel);
        } else {
            // No ad ready yet — start loading and let the download proceed so the user isn't blocked.
            loadRewardedAd();
            loadRewardedInterstitialAd();
            proceed.run();
        }
    }

    private void showRewardedInterstitialThen(final Runnable proceed, final Runnable cancel) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Start your download")
            .setMessage("Watch a short ad to start your download.")
            .setCancelable(false)
            .setNegativeButton("No thanks", (d, w) -> { if (cancel != null) cancel.run(); })
            .setPositiveButton("Watch ad", (d, w) -> {
                final com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd ad = rewardedInterstitialAd;
                if (ad == null) { proceed.run(); return; }
                final boolean[] rewarded = { false };
                ad.setFullScreenContentCallback(new com.google.android.gms.ads.FullScreenContentCallback() {
                    @Override public void onAdDismissedFullScreenContent() {
                        rewardedInterstitialAd = null;
                        loadRewardedInterstitialAd();
                        if (rewarded[0]) {
                            proceed.run();
                        } else {
                            if (cancel != null) cancel.run();
                            android.widget.Toast.makeText(MainActivity.this, "Watch the ad to start your download", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }
                    @Override public void onAdFailedToShowFullScreenContent(com.google.android.gms.ads.AdError adError) {
                        rewardedInterstitialAd = null;
                        loadRewardedInterstitialAd();
                        proceed.run();
                    }
                });
                ad.show(MainActivity.this, rewardItem -> { rewarded[0] = true; });
            })
            .show();
    }

    private void loadRewardedInterstitialAd() {
        if (rewardedInterstitialAd != null || rewardedInterstitialLoading) return;
        rewardedInterstitialLoading = true;
        try {
            com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd.load(
                this,
                REWARDED_INTERSTITIAL_AD_UNIT_ID,
                new com.google.android.gms.ads.AdRequest.Builder().build(),
                new com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAdLoadCallback() {
                    @Override
                    public void onAdLoaded(com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd ad) {
                        rewardedInterstitialAd = ad;
                        rewardedInterstitialLoading = false;
                    }
                    @Override
                    public void onAdFailedToLoad(com.google.android.gms.ads.LoadAdError adError) {
                        rewardedInterstitialAd = null;
                        rewardedInterstitialLoading = false;
                    }
                }
            );
        } catch (Throwable t) {
            rewardedInterstitialLoading = false;
        }
    }

    private void loadRewardedAd() {
        if (rewardedAd != null || rewardedLoading) return;
        rewardedLoading = true;
        try {
            com.google.android.gms.ads.rewarded.RewardedAd.load(
                this,
                REWARDED_AD_UNIT_ID,
                new com.google.android.gms.ads.AdRequest.Builder().build(),
                new com.google.android.gms.ads.rewarded.RewardedAdLoadCallback() {
                    @Override
                    public void onAdLoaded(com.google.android.gms.ads.rewarded.RewardedAd ad) {
                        rewardedAd = ad;
                        rewardedLoading = false;
                    }
                    @Override
                    public void onAdFailedToLoad(com.google.android.gms.ads.LoadAdError adError) {
                        rewardedAd = null;
                        rewardedLoading = false;
                    }
                }
            );
        } catch (Throwable t) {
            rewardedLoading = false;
        }
    }

    private void loadNativeAd() {
        try {
            final android.widget.FrameLayout container = findViewById(R.id.nativeAdContainer);
            if (container == null) return;
            com.google.android.gms.ads.AdLoader loader = new com.google.android.gms.ads.AdLoader.Builder(this, NATIVE_AD_UNIT_ID)
                .forNativeAd(nativeAd -> {
                    if (isDestroyed() || isFinishing()) { nativeAd.destroy(); return; }
                    if (currentNativeAd != null) currentNativeAd.destroy();
                    currentNativeAd = nativeAd;
                    android.view.LayoutInflater inflater = android.view.LayoutInflater.from(MainActivity.this);
                    com.google.android.gms.ads.nativead.NativeAdView adView = (com.google.android.gms.ads.nativead.NativeAdView)
                        inflater.inflate(R.layout.native_ad, container, false);
                    populateNativeAdView(nativeAd, adView);
                    container.removeAllViews();
                    container.addView(adView);
                    container.setVisibility(View.VISIBLE);
                })
                .withAdListener(new com.google.android.gms.ads.AdListener() {
                    @Override public void onAdFailedToLoad(com.google.android.gms.ads.LoadAdError e) {
                        container.setVisibility(View.GONE);
                    }
                })
                .build();
            loader.loadAd(new com.google.android.gms.ads.AdRequest.Builder().build());
        } catch (Throwable ignored) {}
    }

    private void populateNativeAdView(com.google.android.gms.ads.nativead.NativeAd nativeAd, com.google.android.gms.ads.nativead.NativeAdView adView) {
        android.widget.TextView headline = adView.findViewById(R.id.ad_headline);
        android.widget.TextView body = adView.findViewById(R.id.ad_body);
        android.widget.Button cta = adView.findViewById(R.id.ad_call_to_action);
        android.widget.ImageView icon = adView.findViewById(R.id.ad_icon);
        com.google.android.gms.ads.nativead.MediaView media = adView.findViewById(R.id.ad_media);

        adView.setHeadlineView(headline);
        adView.setBodyView(body);
        adView.setCallToActionView(cta);
        adView.setIconView(icon);
        adView.setMediaView(media);

        headline.setText(nativeAd.getHeadline());
        if (nativeAd.getBody() == null) { body.setVisibility(View.GONE); } else { body.setVisibility(View.VISIBLE); body.setText(nativeAd.getBody()); }
        if (nativeAd.getCallToAction() == null) { cta.setVisibility(View.GONE); } else { cta.setVisibility(View.VISIBLE); cta.setText(nativeAd.getCallToAction()); }
        if (nativeAd.getIcon() == null) { icon.setVisibility(View.GONE); } else { icon.setVisibility(View.VISIBLE); icon.setImageDrawable(nativeAd.getIcon().getDrawable()); }
        if (nativeAd.getMediaContent() != null) media.setMediaContent(nativeAd.getMediaContent());
        adView.setNativeAd(nativeAd);
    }




    private void startPendingDownload() {
        if (pendingDlUrl == null) return;
        String url = pendingDlUrl;
        String userAgent = pendingDlUserAgent;
        String contentDisposition = pendingDlContentDisposition;
        String mimetype = pendingDlMimeType;
        pendingDlUrl = null;
        pendingDlUserAgent = null;
        pendingDlContentDisposition = null;
        pendingDlMimeType = null;
        pendingDlContentLength = 0;
        try {
            String fileName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype);
            android.app.DownloadManager.Request request = new android.app.DownloadManager.Request(Uri.parse(url));
            if (mimetype != null) request.setMimeType(mimetype);
            request.addRequestHeader("User-Agent", userAgent != null ? userAgent : webView.getSettings().getUserAgentString());
            String cookies = android.webkit.CookieManager.getInstance().getCookie(url);
            if (cookies != null) request.addRequestHeader("Cookie", cookies);
            String referer = webView.getUrl();
            if (referer != null) request.addRequestHeader("Referer", referer);
            request.setTitle(fileName);
            request.setDescription("Downloading " + fileName);
            request.setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            // System DownloadManager already posts a live progress notification and a
            // completed notification via the visibility flag above.
            request.allowScanningByMediaScanner();
            request.setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, fileName);
            android.app.DownloadManager dm = (android.app.DownloadManager) getSystemService(android.content.Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(request);
                android.widget.Toast.makeText(this, "Downloading " + fileName, android.widget.Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, "Download failed: " + t.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** Copies a cache file into the public Downloads folder and posts the completion notification. */
    private void saveFile(java.io.File src, String fileName, String safeMime, int notifId) {
        try {
            long length = src.length();
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                // Scoped storage: use MediaStore on Android 10+
                android.content.ContentValues values = new android.content.ContentValues();
                values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName);
                values.put(android.provider.MediaStore.Downloads.MIME_TYPE, safeMime);
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 1);

                android.content.ContentResolver resolver = getContentResolver();
                android.net.Uri uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new java.io.IOException("MediaStore insert returned null");

                java.io.OutputStream os = resolver.openOutputStream(uri);
                if (os == null) throw new java.io.IOException("Could not open output stream");
                try {
                    copyStream(src, os);
                } finally {
                    os.close();
                }

                android.content.ContentValues done = new android.content.ContentValues();
                done.put(android.provider.MediaStore.Downloads.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
            } else {
                // Pre-scoped-storage: direct file write + DownloadManager registration
                java.io.File dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                java.io.File out = new java.io.File(dir, fileName);
                java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                try {
                    copyStream(src, fos);
                } finally {
                    fos.close();
                }
                try {
                    android.app.DownloadManager dm = (android.app.DownloadManager) getSystemService(android.content.Context.DOWNLOAD_SERVICE);
                    if (dm != null) {
                        dm.addCompletedDownload(fileName, fileName, true, safeMime,
                            out.getAbsolutePath(), length, true);
                    }
                } catch (Throwable ignored) {}
            }

            final String fn = fileName;
            notifyDownloadComplete(notifId, fn, true, null);
            runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this, "Saved " + fn + " to Downloads", android.widget.Toast.LENGTH_LONG).show());
        } catch (Throwable t) {
            final String msg = t.getMessage();
            notifyDownloadComplete(notifId, fileName, false, msg);
            runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this, "Download failed: " + msg, android.widget.Toast.LENGTH_LONG).show());
        }
    }

    private static void copyStream(java.io.File src, java.io.OutputStream os) throws java.io.IOException {
        java.io.InputStream in = new java.io.FileInputStream(src);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
        } finally {
            in.close();
        }
    }

    public class Git2AppDownloadBridge {
        @android.webkit.JavascriptInterface
        public void blobChunk(int id, String base64Chunk) {
            PendingBlob p = pendingBlobs.get(id);
            if (p == null || base64Chunk == null) return;
            try {
                byte[] part = android.util.Base64.decode(base64Chunk, android.util.Base64.DEFAULT);
                synchronized (p) { p.append(part, 0, part.length); }
            } catch (Throwable t) {
                synchronized (p) { p.error = String.valueOf(t.getMessage()); }
            }
        }

        @android.webkit.JavascriptInterface
        public void blobDone(int id, String blobType) {
            PendingBlob p = pendingBlobs.get(id);
            if (p == null) return;
            synchronized (p) {
                if (blobType != null && !blobType.isEmpty()
                        && (p.mime == null || p.mime.isEmpty() || "application/octet-stream".equals(p.mime))) {
                    p.mime = blobType;
                }
                p.closeOut();
                p.dataReady = true;
            }
            finishBlobIfReady(p);
        }

        @android.webkit.JavascriptInterface
        public void blobError(int id, String message) {
            PendingBlob p = pendingBlobs.get(id);
            if (p == null) return;
            synchronized (p) { p.error = message == null ? "error" : message; }
            finishBlobIfReady(p);
        }
    }


    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onPause() {
        if (adView != null) adView.pause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adView != null) adView.resume();
    }

    @Override
    protected void onDestroy() {
        if (adView != null) adView.destroy();
        if (currentNativeAd != null) { currentNativeAd.destroy(); currentNativeAd = null; }
        super.onDestroy();
    }



    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String url = extractSafeUrl(intent);
        if (url != null && webView != null) {
            webView.loadUrl(url);
        }
    }
}
