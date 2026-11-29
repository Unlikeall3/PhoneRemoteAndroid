package com.phoneremote.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;

/**
 * Phone Remote как приложение: страница add-on'а в WebView на весь экран, с вибрацией, микрофоном (голосовое
 * управление), нормальным скачиванием файлов и логов и управлением громкостью ресивера боковыми кнопками.
 */
public class MainActivity extends Activity {
    private static final int REQ_FILE = 11;
    private static final int REQ_MIC_WEB = 12;
    private static final int REQ_MIC_SR = 13;
    private static final int REQ_NOTIF = 14;
    private static final String DL_CHANNEL = "downloads";

    private SharedPreferences prefs;
    private FrameLayout root;
    private WebView web;
    private String base = "";
    private String bridgeJs = "";

    private volatile boolean avrOn = false;
    private long lastVol = 0;
    private long lastVib = 0;
    private boolean errShown = false;
    private volatile String userAgent = "";

    private ValueCallback<Uri[]> fileCb;
    private PermissionRequest pendingWebPerm;

    private SpeechRecognizer recognizer;
    private String pendingLang = "ru-RU";
    private boolean srEnded = true;

    // сохранение «blob»-файлов (логи, скриншоты), которые страница собирает у себя в памяти
    private OutputStream saveOut;
    private Uri saveUri;
    private String saveName = "";
    private long saveBytes = 0;

    private int notifId = 100;

    // ------------------------------------------------------------------ жизненный цикл

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("pr", MODE_PRIVATE);
        base = prefs.getString("base", "");
        bridgeJs = readAsset("bridge.js");

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0F1115"));
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 30) {
            // клавиатура поднимает страницу (в полноэкранном режиме adjustResize сам по себе не работает)
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                int bottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
                v.setPadding(0, 0, 0, bottom);
                return insets;
            });
        }

        setupFullscreen();
        setupWebView();

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }

        if (base.isEmpty()) askAddress(true);
        else web.loadUrl(base);
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onPause() {
        // страница сама решает, что делать в фоне (звук, раздача); WebView не усыпляем намеренно
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try {
            if (recognizer != null) recognizer.destroy();
        } catch (Exception ignored) {
        }
        try {
            root.removeView(web);
            web.destroy();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) setupFullscreen();
    }

    private void setupFullscreen() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    // ------------------------------------------------------------------ WebView

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUserAgentString(s.getUserAgentString() + " PhoneRemoteApp/1.0");
        userAgent = s.getUserAgentString();
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setBackgroundColor(Color.parseColor("#0F1115"));
        web.addJavascriptInterface(new Bridge(), "PRApp");

        // скрипт моста выполняется ДО скриптов страницы (нужно, чтобы Web Speech API уже существовал)
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(web, bridgeJs, Collections.singleton("*"));
            }
        } catch (Throwable ignored) {
        }

        web.setDownloadListener((url, ua, cd, mime, len) -> {
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                evalJs("window.__prSaveBlob&&window.__prSaveBlob(" + JSONObject.quote(url) + ",'')");
            } else {
                startDownload(url, cd, mime, null);
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String sc = u.getScheme() == null ? "" : u.getScheme();
                if (sc.equals("http") || sc.equals("https")) {
                    if (sameHost(u)) return false;
                    openExternal(u);
                    return true;
                }
                if (sc.equals("blob") || sc.equals("data") || sc.equals("javascript") || sc.equals("about")) return false;
                openExternal(u);
                return true;
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap fav) {
                avrOn = false;
                errShown = false;
                injectBridge();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                injectBridge();
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) showLoadError(String.valueOf(e.getDescription()));
            }

            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                runOnUiThread(() -> {
                    try {
                        root.removeView(web);
                        web.destroy();
                    } catch (Exception ignored) {
                    }
                    web = new WebView(MainActivity.this);
                    root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                    setupWebView();
                    if (!base.isEmpty()) web.loadUrl(base);
                });
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    boolean wantsAudio = false;
                    for (String r : request.getResources()) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsAudio = true;
                    }
                    if (!wantsAudio) {
                        request.deny();
                        return;
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        pendingWebPerm = request;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC_WEB);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try {
                    startActivityForResult(params.createIntent(), REQ_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }

            @Override
            public boolean onCreateWindow(WebView v, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                // window.open / target=_blank → во внешний браузер
                WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    private boolean done = false;

                    private void go(String url) {
                        if (done || url == null || url.equals("about:blank")) return;
                        done = true;
                        openExternal(Uri.parse(url));
                        runOnUiThread(() -> {
                            try {
                                tmp.destroy();
                            } catch (Exception ignored) {
                            }
                        });
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView vv, WebResourceRequest r) {
                        go(r.getUrl().toString());
                        return true;
                    }

                    @Override
                    public void onPageStarted(WebView vv, String url, Bitmap fav) {
                        go(url);
                    }
                });
                WebView.WebViewTransport t = (WebView.WebViewTransport) resultMsg.obj;
                t.setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }

            // confirm()/alert()/prompt() в WebView по умолчанию не работают — показываем свои окна
            @Override
            public boolean onJsAlert(WebView v, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this).setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView v, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this).setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setNegativeButton("Отмена", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView v, String url, String message, String def, JsPromptResult result) {
                EditText et = new EditText(MainActivity.this);
                et.setText(def == null ? "" : def);
                new AlertDialog.Builder(MainActivity.this).setMessage(message).setView(et)
                        .setPositiveButton("OK", (d, w) -> result.confirm(et.getText().toString()))
                        .setNegativeButton("Отмена", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                return true;
            }
        });
    }

    private void injectBridge() {
        if (bridgeJs.isEmpty()) return;
        evalJs(bridgeJs);
    }

    private void evalJs(final String js) {
        runOnUiThread(() -> {
            try {
                web.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private boolean sameHost(Uri u) {
        try {
            Uri b = Uri.parse(base);
            return b.getHost() != null && b.getHost().equalsIgnoreCase(u.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    private void openExternal(Uri u) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, u);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("Не удалось открыть ссылку");
        }
    }

    // ------------------------------------------------------------------ адрес приставки

    private String normalize(String s) {
        s = s == null ? "" : s.trim();
        if (s.isEmpty()) return "";
        if (!s.contains("://")) s = "http://" + s;
        Uri u = Uri.parse(s);
        String host = u.getHost();
        if (host == null || host.isEmpty()) return "";
        int port = u.getPort();
        if (port == -1 && "http".equals(u.getScheme())) port = 8090;
        return u.getScheme() + "://" + host + (port > 0 ? ":" + port : "");
    }

    private void askAddress(final boolean first) {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setText(base.isEmpty() ? "http://" : base);
        et.setSelection(et.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("Адрес Phone Remote")
                .setMessage("Адрес приставки в вашей сети, например http://192.168.1.50:8090 (его показывает add-on и роутер).")
                .setView(et)
                .setCancelable(!first)
                .setPositiveButton("Подключить", (d, w) -> {
                    String n = normalize(et.getText().toString());
                    if (n.isEmpty()) {
                        toast("Введите адрес");
                        askAddress(first);
                        return;
                    }
                    base = n;
                    prefs.edit().putString("base", base).apply();
                    web.loadUrl(base);
                })
                .setNegativeButton(first ? "Выход" : "Отмена", (d, w) -> {
                    if (first) finish();
                })
                .show();
    }

    private void showLoadError(String desc) {
        if (errShown || isFinishing()) return;
        errShown = true;
        runOnUiThread(() -> new AlertDialog.Builder(this)
                .setTitle("Нет связи с приставкой")
                .setMessage(base + "\n\n" + desc + "\n\nПроверьте, что телефон в той же сети и Kodi запущен.")
                .setPositiveButton("Повторить", (d, w) -> {
                    errShown = false;
                    web.loadUrl(base);
                })
                .setNeutralButton("Сменить адрес", (d, w) -> {
                    errShown = false;
                    askAddress(false);
                })
                .setNegativeButton("Закрыть", null)
                .show());
    }

    // ------------------------------------------------------------------ кнопки

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && avrOn) {
            long now = SystemClock.uptimeMillis();
            if (now - lastVol >= 90) {
                lastVol = now;
                evalJs("window.__prVol&&window.__prVol('" + (keyCode == KeyEvent.KEYCODE_VOLUME_UP ? "up" : "down") + "')");
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && avrOn) return true;
        return super.onKeyUp(keyCode, event);
    }

    // ------------------------------------------------------------------ результаты запросов

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE) {
            if (fileCb != null) {
                Uri[] r = res == RESULT_OK ? WebChromeClient.FileChooserParams.parseResult(res, data) : null;
                fileCb.onReceiveValue(r);
                fileCb = null;
            }
            return;
        }
        super.onActivityResult(req, res, data);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (req == REQ_MIC_WEB && pendingWebPerm != null) {
            if (ok) pendingWebPerm.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingWebPerm.deny();
            pendingWebPerm = null;
        } else if (req == REQ_MIC_SR) {
            if (ok) startSpeechUi(pendingLang);
            else {
                speechJs("error", "not-allowed", false);
                speechJs("end", "", false);
            }
        }
    }

    // ------------------------------------------------------------------ распознавание речи

    private void speechJs(String type, String text, boolean fin) {
        evalJs("window.__prSpeech&&window.__prSpeech(" + JSONObject.quote(type) + "," + JSONObject.quote(text == null ? "" : text) + "," + fin + ")");
    }

    private void startSpeechUi(String lang) {
        pendingLang = lang;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC_SR);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            speechJs("error", "service-not-allowed", false);
            speechJs("end", "", false);
            return;
        }
        try {
            if (recognizer != null) recognizer.destroy();
        } catch (Exception ignored) {
        }
        srEnded = false;
        recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle p) {
                speechJs("start", "", false);
            }

            @Override
            public void onBeginningOfSpeech() {
            }

            @Override
            public void onRmsChanged(float v) {
            }

            @Override
            public void onBufferReceived(byte[] b) {
            }

            @Override
            public void onEndOfSpeech() {
            }

            @Override
            public void onError(int code) {
                if (srEnded) return;
                srEnded = true;
                String e;
                switch (code) {
                    case SpeechRecognizer.ERROR_NO_MATCH:
                    case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                        e = "no-speech";
                        break;
                    case SpeechRecognizer.ERROR_NETWORK:
                    case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                    case SpeechRecognizer.ERROR_SERVER:
                        e = "network";
                        break;
                    case SpeechRecognizer.ERROR_AUDIO:
                        e = "audio-capture";
                        break;
                    case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                        e = "not-allowed";
                        break;
                    default:
                        e = "aborted";
                }
                speechJs("error", e, false);
                speechJs("end", "", false);
            }

            @Override
            public void onResults(Bundle r) {
                if (srEnded) return;
                srEnded = true;
                ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                speechJs("result", l != null && !l.isEmpty() ? l.get(0) : "", true);
                speechJs("end", "", false);
            }

            @Override
            public void onPartialResults(Bundle r) {
                ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (l != null && !l.isEmpty()) speechJs("result", l.get(0), false);
            }

            @Override
            public void onEvent(int t, Bundle b) {
            }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        recognizer.startListening(i);
    }

    // ------------------------------------------------------------------ скачивание

    private void toast(final String m) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, m, Toast.LENGTH_LONG).show());
    }

    /** Имя файла из заголовка Content-Disposition (в том числе filename*=UTF-8''…), иначе из адреса. */
    static String nameFromHeader(String cd, String url, String mime) {
        if (cd != null) {
            try {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("filename\\*\\s*=\\s*(?:UTF-8|utf-8)?'[^']*'([^;]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(cd);
                if (m.find()) {
                    return URLDecoder.decode(m.group(1).trim().replace("+", "%2B"), "UTF-8");
                }
                m = java.util.regex.Pattern.compile("filename\\s*=\\s*\"([^\"]+)\"", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(cd);
                if (m.find()) return m.group(1).trim();
                m = java.util.regex.Pattern.compile("filename\\s*=\\s*([^;]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(cd);
                if (m.find()) return m.group(1).trim();
            } catch (Exception ignored) {
            }
        }
        try {
            String path = Uri.parse(url).getLastPathSegment();
            if (path != null && path.contains(".")) return URLDecoder.decode(path, "UTF-8");
        } catch (Exception ignored) {
        }
        String ext = mime == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.split(";")[0].trim());
        return "download" + (ext != null ? "." + ext : "");
    }

    static String cleanName(String n) {
        n = n == null ? "" : n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (n.isEmpty()) n = "download";
        return n;
    }

    /** MIME по расширению: если MediaStore получит несовпадающий тип, он дописывает к имени «.bin» и т. п. */
    static String mimeFor(String name) {
        int i = name.lastIndexOf('.');
        if (i >= 0 && i < name.length() - 1) {
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(i + 1).toLowerCase(Locale.ROOT));
            if (m != null) return m;
            String low = name.toLowerCase(Locale.ROOT);
            if (low.endsWith(".log") || low.endsWith(".txt")) return "text/plain";
        }
        return "application/octet-stream";
    }

    private Uri newDownloadUri(String name) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
        cv.put(MediaStore.Downloads.MIME_TYPE, mimeFor(name));
        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        cv.put(MediaStore.Downloads.IS_PENDING, 1);
        return getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
    }

    private void finishDownloadUri(Uri u) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Downloads.IS_PENDING, 0);
        getContentResolver().update(u, cv, null, null);
    }

    private String displayNameOf(Uri u, String fallback) {
        try (android.database.Cursor c = getContentResolver().query(u, new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private void notifyProgress(int id, String title, long done, long total, boolean finished) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(DL_CHANNEL) == null) {
                nm.createNotificationChannel(new NotificationChannel(DL_CHANNEL, "Загрузки", NotificationManager.IMPORTANCE_LOW));
            }
            Notification.Builder b = new Notification.Builder(this, DL_CHANNEL)
                    .setContentTitle(title)
                    .setSmallIcon(finished ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_sys_download)
                    .setOngoing(!finished)
                    .setOnlyAlertOnce(true);
            if (finished) b.setContentText("Сохранено в «Загрузки»");
            else if (total > 0) b.setProgress(100, (int) (done * 100 / total), false);
            else b.setProgress(0, 0, true);
            nm.notify(id, b.build());
        } catch (Exception ignored) {
        }
    }

    /** Скачивание по http: имя берём из заголовка ответа (или из страницы), файл кладём в «Загрузки». */
    private void startDownload(final String url, final String cd, final String mime, final String forcedName) {
        final int id = notifId++;
        final String cookie = CookieManager.getInstance().getCookie(url);
        final String ua = userAgent;
        new Thread(() -> {
            HttpURLConnection c = null;
            Uri out = null;
            String name = "download";
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", ua);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                int code = c.getResponseCode();
                if (code >= 400) throw new RuntimeException("HTTP " + code);
                String hdr = c.getHeaderField("Content-Disposition");
                name = cleanName(forcedName != null && !forcedName.isEmpty() ? forcedName
                        : nameFromHeader(hdr != null ? hdr : cd, url, c.getContentType() != null ? c.getContentType() : mime));
                long total = c.getContentLengthLong();
                out = newDownloadUri(name);
                if (out == null) throw new RuntimeException("нет доступа к «Загрузкам»");
                name = displayNameOf(out, name);
                toast("Скачивание: " + name);
                long done = 0, lastN = 0;
                try (InputStream in = c.getInputStream(); OutputStream os = getContentResolver().openOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        done += n;
                        long t = SystemClock.uptimeMillis();
                        if (t - lastN > 700) {
                            lastN = t;
                            notifyProgress(id, name, done, total, false);
                        }
                    }
                }
                finishDownloadUri(out);
                notifyProgress(id, name, done, total, true);
                toast("Сохранено в «Загрузки»: " + name);
            } catch (Exception e) {
                if (out != null) {
                    try {
                        getContentResolver().delete(out, null, null);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(id);
                } catch (Exception ignored) {
                }
                toast("Не удалось скачать " + name + ": " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    // ------------------------------------------------------------------ мост JS ↔ приложение

    public class Bridge {
        @JavascriptInterface
        public String version() {
            return "1.0";
        }

        @JavascriptInterface
        public void setAvr(boolean on) {
            avrOn = on;
        }

        @JavascriptInterface
        public void vibrate(String json) {
            long now = SystemClock.uptimeMillis();
            if (now - lastVib < 25) return;       // страница и приложение вибрируют на одно нажатие — оставляем один отклик
            lastVib = now;
            try {
                JSONArray a = new JSONArray(json);
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator() || a.length() == 0) return;
                if (a.length() == 1) {
                    long ms = Math.max(1, Math.min(500, a.optLong(0, 10)));
                    v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    long[] p = new long[a.length() + 1];
                    p[0] = 0;                       // у Android первым в шаблоне идёт пауза, у web — вибрация
                    for (int i = 0; i < a.length(); i++) p[i + 1] = Math.max(0, Math.min(1000, a.optLong(i, 0)));
                    v.vibrate(VibrationEffect.createWaveform(p, -1));
                }
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public String readClipboard() {
            final String[] r = {""};
            final Object lock = new Object();
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    ClipData d = cm.getPrimaryClip();
                    if (d != null && d.getItemCount() > 0) {
                        CharSequence t = d.getItemAt(0).coerceToText(MainActivity.this);
                        r[0] = t == null ? "" : t.toString();
                    }
                } catch (Exception ignored) {
                }
                synchronized (lock) {
                    lock.notifyAll();
                }
            });
            synchronized (lock) {
                try {
                    lock.wait(1500);
                } catch (InterruptedException ignored) {
                }
            }
            return r[0];
        }

        @JavascriptInterface
        public void writeClipboard(final String text) {
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("Phone Remote", text));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void toast(String m) {
            MainActivity.this.toast(m);
        }

        @JavascriptInterface
        public void changeAddress() {
            runOnUiThread(() -> askAddress(false));
        }

        @JavascriptInterface
        public void download(String url, String name) {
            startDownload(url, null, null, name);
        }

        @JavascriptInterface
        public void startSpeech(final String lang) {
            runOnUiThread(() -> startSpeechUi(lang == null || lang.isEmpty() ? "ru-RU" : lang));
        }

        @JavascriptInterface
        public void stopSpeech() {
            runOnUiThread(() -> {
                try {
                    if (recognizer != null) recognizer.stopListening();
                } catch (Exception ignored) {
                }
            });
        }

        // --- сохранение файла, собранного страницей в памяти (blob): присылается кусками в base64 ---
        @JavascriptInterface
        public synchronized void beginSave(String name, String mime) {
            abortSave();
            try {
                saveName = cleanName(name);
                saveUri = newDownloadUri(saveName);
                if (saveUri == null) throw new RuntimeException("нет доступа к «Загрузкам»");
                saveName = displayNameOf(saveUri, saveName);
                saveOut = getContentResolver().openOutputStream(saveUri);
                saveBytes = 0;
            } catch (Exception e) {
                saveOut = null;
                saveUri = null;
                MainActivity.this.toast("Не удалось сохранить: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public synchronized void appendSave(String b64) {
            if (saveOut == null) return;
            try {
                byte[] b = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                saveOut.write(b);
                saveBytes += b.length;
            } catch (Exception e) {
                abortSave();
            }
        }

        @JavascriptInterface
        public synchronized void endSave() {
            if (saveOut == null || saveUri == null) return;
            try {
                saveOut.close();
                finishDownloadUri(saveUri);
                MainActivity.this.toast("Сохранено в «Загрузки»: " + saveName);
            } catch (Exception e) {
                MainActivity.this.toast("Не удалось сохранить: " + e.getMessage());
            }
            saveOut = null;
            saveUri = null;
        }

        @JavascriptInterface
        public synchronized void abortSave() {
            try {
                if (saveOut != null) saveOut.close();
            } catch (Exception ignored) {
            }
            try {
                if (saveUri != null) getContentResolver().delete(saveUri, null, null);
            } catch (Exception ignored) {
            }
            saveOut = null;
            saveUri = null;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
