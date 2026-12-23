package com.maeum.diary;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int CREATE_BACKUP_REQUEST = 1002;
    private static final int DEVICE_OWNER_REQUEST = 1003;
    private static final int AUTO_BACKUP_REQUEST = 1004;
    private static final String PAGE = "file:///android_asset/www/index.html";
    /** 화면(index.html)의 PHOTO_HOST와 같아야 합니다. 실제로 접속하지 않는 주소입니다. */
    private static final String PHOTO_HOST = "photo.maeumdiary.invalid";
    /** 화면에서 쓰는 문법을 지원하는 가장 낮은 WebView 버전입니다. */
    private static final int MIN_WEBVIEW = 87;

    private DiaryStore store;
    private AutoBackup autoBackup;
    private FrameLayout root;
    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingBackupText;
    /** 이미 내용이 있어 덮어써도 되는지 묻고 있는 파일 */
    private Uri autoBackupToConfirm;

    static File diaryFolder(Context context) {
        return new File(context.getFilesDir(), "diary");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new DiaryStore(diaryFolder(this));
        autoBackup = new AutoBackup(this);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(255, 248, 246));
        root.setOnApplyWindowInsetsListener(MainActivity::fitInsideSystemBars);
        setContentView(root);

        PackageInfo webViewPackage = WebView.getCurrentWebViewPackage();
        if (webViewPackage == null || isTooOld(webViewPackage.versionName)) {
            askToUpdateWebView(webViewPackage == null ? "com.google.android.webview" : webViewPackage.packageName);
            return;
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.TRANSPARENT);
        root.addView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebViewClient(new DiaryPageClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, R.string.file_picker_failed, Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        autoBackup.onChange(() -> tellPage("onAndroidAutoBackupChanged", ""));
        autoBackup.scheduleIfChanged(false); // 지난번에 백업을 끝내지 못했다면 다시 합니다.
        webView.loadUrl(PAGE);
    }

    /** 상태 표시줄, 내비게이션 바, 키보드에 화면이 가려지지 않게 합니다. */
    @SuppressWarnings("deprecation") // Android 10 이하에서만 쓰는 이전 API
    private static WindowInsets fitInsideSystemBars(View view, WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            Insets area = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(area.left, area.top, area.right, area.bottom);
            return WindowInsets.CONSUMED;
        }
        view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
        return insets.consumeSystemWindowInsets();
    }

    private static boolean isTooOld(String version) {
        try {
            return version != null && Integer.parseInt(version.split("\\.")[0]) < MIN_WEBVIEW;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** WebView가 오래되었거나 꺼져 있으면 일기 화면을 띄울 수 없어, 스토어로 안내합니다. */
    private void askToUpdateWebView(String packageName) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.webview_old_title)
                .setMessage(R.string.webview_old_message)
                .setPositiveButton(R.string.webview_old_update, (dialog, which) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("market://details?id=" + packageName)));
                    } catch (Exception e) {
                        Toast.makeText(this, R.string.webview_old_message, Toast.LENGTH_LONG).show();
                    }
                })
                .setOnDismissListener(dialog -> finish())
                .show();
    }

    private final class DiaryPageClient extends WebViewClient {
        /** 사진 주소는 저장된 파일로 응답하고, 그 밖의 외부 주소는 모두 막습니다. */
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            if ("file".equals(url.getScheme()) || "data".equals(url.getScheme())) return null;
            File photo = PHOTO_HOST.equals(url.getHost()) ? store.photo(url.getLastPathSegment()) : null;
            if (photo != null) {
                try {
                    return new WebResourceResponse(DiaryStore.mimeType(photo.getName()), null,
                            new FileInputStream(photo));
                } catch (IOException ignored) {
                    // 아래의 빈 응답으로 처리합니다.
                }
            }
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                    new ByteArrayInputStream(new byte[0]));
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return true; // 일기 화면이 아닌 다른 페이지로는 이동하지 않습니다.
        }

        /** 메모리 부족으로 화면 프로세스가 종료되면 앱을 끄지 않고 화면만 다시 만듭니다. */
        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            recreate();
            return true;
        }
    }

    /** 화면(index.html)에서 부르는 기능입니다. UI 스레드가 아닌 곳에서 실행됩니다. */
    public class AndroidBridge {
        @JavascriptInterface
        public String loadEntries(boolean previous) {
            try {
                return store.read(previous);
            } catch (IOException e) {
                return "!"; // 파일은 있지만 읽지 못함: 화면에서 손상된 것으로 처리합니다.
            }
        }

        @JavascriptInterface
        public boolean saveEntries(String json) {
            try {
                store.write(json);
                autoBackup.scheduleIfChanged(false);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @JavascriptInterface
        public String loadSettings() {
            try {
                return store.readSettings();
            } catch (IOException e) {
                return ""; // 화면이 localStorage에 있는 값을 그대로 씁니다.
            }
        }

        @JavascriptInterface
        public boolean saveSettings(String json) {
            try {
                store.writeSettings(json);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @JavascriptInterface
        public void setAsideBrokenEntries() {
            try {
                store.setAsideBroken();
            } catch (IOException ignored) {
                // 옮기지 못해도 이전 저장본으로 계속 진행합니다.
            }
        }

        /** 저장한 사진의 "photo:파일이름"을 돌려줍니다. 실패하면 빈 문자열입니다. */
        @JavascriptInterface
        public String savePhoto(String dataUrl) {
            try {
                return store.savePhoto(dataUrl);
            } catch (IOException e) {
                return "";
            }
        }

        @JavascriptInterface
        public void keepOnlyPhotos(String refs) {
            store.keepOnlyPhotos(refs);
        }

        @JavascriptInterface
        public double storageBytes() {
            return store.size();
        }

        @JavascriptInterface
        public boolean deleteEverything() {
            autoBackup.turnOff(); // 빈 일기로 백업 파일을 덮어쓰지 않도록 먼저 끕니다.
            return store.clear();
        }

        @JavascriptInterface
        public void saveBackup(String filename, String jsonText) {
            runOnUiThread(() -> {
                pendingBackupText = jsonText;
                try {
                    startActivityForResult(newBackupFile(filename), CREATE_BACKUP_REQUEST);
                } catch (Exception e) {
                    pendingBackupText = null;
                    tellPage("onAndroidBackupResult", "failed");
                }
            });
        }

        @JavascriptInterface
        public String autoBackupStatus() {
            return autoBackup.status();
        }

        /** 자동 백업 파일을 저장할 곳을 고르게 합니다. 결과는 onAndroidAutoBackup으로 알립니다. */
        @JavascriptInterface
        public void chooseAutoBackupFile(String filename) {
            runOnUiThread(() -> {
                try {
                    startActivityForResult(newBackupFile(filename), AUTO_BACKUP_REQUEST);
                } catch (Exception e) {
                    tellPage("onAndroidAutoBackup", "unsupported");
                }
            });
        }

        /** 고른 파일에 이미 내용이 있을 때 사용자가 덮어쓰기로 했는지 알려 줍니다. */
        @JavascriptInterface
        public void overwriteAutoBackupFile(boolean overwrite) {
            runOnUiThread(() -> {
                Uri uri = autoBackupToConfirm;
                autoBackupToConfirm = null;
                if (overwrite && uri != null) startAutoBackup(uri, false);
            });
        }

        @JavascriptInterface
        public void runAutoBackup() {
            runOnUiThread(() -> startAutoBackup(null, false));
        }

        @JavascriptInterface
        public void turnOffAutoBackup() {
            autoBackup.turnOff();
        }

        /** PIN을 잊었을 때 휴대폰의 화면 잠금으로 본인인지 확인합니다. */
        @JavascriptInterface
        @SuppressWarnings("deprecation") // Android 8부터 모든 버전에서 같은 방식으로 동작하는 유일한 API
        public void confirmDeviceOwner(String title, String description) {
            runOnUiThread(() -> {
                Intent intent = getSystemService(KeyguardManager.class)
                        .createConfirmDeviceCredentialIntent(title, description);
                if (intent == null) {
                    tellPage("onAndroidDeviceOwner", "unavailable");
                    return;
                }
                try {
                    startActivityForResult(intent, DEVICE_OWNER_REQUEST);
                } catch (Exception e) {
                    tellPage("onAndroidDeviceOwner", "unavailable");
                }
            });
        }

        /** 앱 잠금을 켜면 최근 앱 목록에 일기 내용이 보이지 않게 합니다. */
        @JavascriptInterface
        public void hideFromRecents(boolean hide) {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    setRecentsScreenshotEnabled(!hide);
                } else if (hide) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                }
            });
        }
    }

    /** 결과를 화면의 함수에 알립니다. status는 이 파일에 적힌 고정 단어만 씁니다. */
    private void tellPage(String function, String status) {
        webView.evaluateJavascript("window." + function + "&&window." + function + "('" + status + "')", null);
    }

    private static Intent newBackupFile(String filename) {
        return new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json")
                .putExtra(Intent.EXTRA_TITLE, filename);
    }

    /** newFile을 자동 백업 파일로 정하고 바로 백업합니다. null이면 이미 정한 파일에 백업합니다. */
    private void startAutoBackup(Uri newFile, boolean justCreated) {
        tellPage("onAndroidAutoBackup", "saving");
        new Thread(() -> {
            String result;
            if (newFile == null || autoBackup.use(newFile)) {
                result = autoBackup.run(true);
            } else {
                result = "unsupported";
                if (justCreated) deleteQuietly(newFile);
            }
            runOnUiThread(() -> tellPage("onAndroidAutoBackup", result));
        }).start();
    }

    /** 자동 백업에 쓰지 못하는 위치에 방금 만든 빈 파일을 치웁니다. */
    private void deleteQuietly(Uri uri) {
        try {
            DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (Exception ignored) {
            // 빈 파일이 남을 뿐 일기에는 영향이 없습니다.
        }
    }

    private boolean writeBackup(Uri uri, String text) {
        try (OutputStream out = AutoBackup.openToReplace(getContentResolver(), uri)) {
            store.exportBackup(text, out);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQUEST) {
            if (fileCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
        } else if (requestCode == DEVICE_OWNER_REQUEST) {
            if (webView != null) tellPage("onAndroidDeviceOwner", resultCode == RESULT_OK ? "ok" : "cancelled");
        } else if (requestCode == AUTO_BACKUP_REQUEST) {
            if (webView == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                tellPage("onAndroidAutoBackup", "cancelled");
            } else if (AutoBackup.hasContent(getContentResolver(), data.getData())) {
                autoBackupToConfirm = data.getData();
                tellPage("onAndroidAutoBackup", "exists");
            } else {
                startAutoBackup(data.getData(), true);
            }
        } else if (requestCode == CREATE_BACKUP_REQUEST) {
            final String text = pendingBackupText;
            pendingBackupText = null;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                if (webView != null) tellPage("onAndroidBackupResult", "cancelled");
                return;
            }
            if (text == null) {
                // 저장 위치를 고르는 동안 시스템이 앱을 종료해 백업 내용이 사라진 경우
                Toast.makeText(this, R.string.backup_interrupted, Toast.LENGTH_LONG).show();
                return;
            }
            tellPage("onAndroidBackupResult", "saving");
            final Uri uri = data.getData();
            new Thread(() -> {
                final boolean saved = writeBackup(uri, text);
                runOnUiThread(() -> tellPage("onAndroidBackupResult", saved ? "saved" : "failed"));
            }).start();
        }
    }

    /** 열린 창이 있으면 그 창만 닫고, 없으면 앱을 뒤로 보냅니다. */
    private void goBack() {
        webView.evaluateJavascript("window.mindDiaryHandleBack?window.mindDiaryHandleBack():false", handled -> {
            if (!"true".equals(handled)) moveTaskToBack(true);
        });
    }

    /** Android 12 이하에서만 불립니다. 13부터는 onCreate에서 등록한 콜백이 처리합니다. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (webView == null) super.onBackPressed();
        else goBack();
    }

    /** 일기를 쓰고 앱에서 나가면 바로 자동 백업합니다. */
    @Override
    protected void onStop() {
        super.onStop();
        autoBackup.scheduleIfChanged(true);
    }

    @Override
    protected void onDestroy() {
        autoBackup.onChange(null);
        if (webView != null) {
            root.removeView(webView);
            webView.destroy();
        }
        super.onDestroy();
    }
}
