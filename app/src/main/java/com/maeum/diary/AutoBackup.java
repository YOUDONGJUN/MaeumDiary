package com.maeum.diary;

import android.annotation.SuppressLint;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStatVfs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.time.Instant;

/**
 * 사용자가 한 번 고른 파일(구글 드라이브, 휴대폰 폴더 등)에 일기 전체를 자동으로 백업합니다.
 * 앱은 파일 내용만 넘기고 업로드는 드라이브 앱이 맡으므로, 이 앱에는 인터넷 권한이 필요 없습니다.
 */
@SuppressLint("ApplySharedPref") // 작업이 끝나면 프로세스가 바로 종료될 수 있어 상태를 그 자리에서 저장합니다.
final class AutoBackup {
    static final String SAVED = "saved";
    static final String FAILED = "failed";
    /** 고른 파일을 쓸 권한이 없어짐: 위치를 다시 골라야 합니다. */
    static final String LOST = "lost";
    /** 일기가 갑자기 크게 줄어듦: 멀쩡한 백업을 지킬 수 있도록 덮어쓰지 않습니다. */
    static final String HELD = "held";
    static final String EMPTY = "empty";
    static final String OFF = "off";

    private static final int JOB_ID = 1;
    private static final long AFTER_SAVE = 30_000;
    private static final int READ_WRITE =
            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    /** 예약된 백업과 "지금 백업"이 같은 파일을 동시에 쓰지 않게 합니다. */
    private static final Object WRITING = new Object();

    private final Context context;
    private final DiaryStore store;
    private final SharedPreferences prefs;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;

    AutoBackup(Context context) {
        this.context = context.getApplicationContext();
        store = new DiaryStore(MainActivity.diaryFolder(context));
        prefs = this.context.getSharedPreferences("auto_backup", Context.MODE_PRIVATE);
    }

    /** 이 파일을 자동 백업 파일로 정합니다. 앱을 껐다 켜면 쓸 수 없게 되는 위치라면 false입니다. */
    boolean use(Uri uri) {
        Uri old = uri();
        try {
            context.getContentResolver().takePersistableUriPermission(uri, READ_WRITE);
        } catch (SecurityException e) {
            return false;
        }
        if (old != null && !old.equals(uri)) release(old);
        prefs.edit().clear()
                .putString("uri", uri.toString())
                .putString("place", placeOf(uri))
                .putString("placeName", providerName(uri))
                .commit();
        return true;
    }

    void turnOff() {
        Uri uri = uri();
        context.getSystemService(JobScheduler.class).cancel(JOB_ID);
        prefs.edit().clear().commit();
        if (uri != null) release(uri);
    }

    /** 백업이 끝나거나 문제가 생길 때마다 UI 스레드에서 action을 실행합니다. null이면 그만둡니다. */
    void onChange(Runnable action) {
        if (listener != null) prefs.unregisterOnSharedPreferenceChangeListener(listener);
        listener = action == null ? null : (changed, key) -> {
            if ("savedAt".equals(key) || "problemAt".equals(key)) action.run();
        };
        if (listener != null) prefs.registerOnSharedPreferenceChangeListener(listener);
    }

    /** 화면에 보여 줄 상태입니다. */
    String status() {
        Uri uri = uri();
        String problem = uri != null && !canWrite(uri) ? LOST : prefs.getString("problem", "");
        try {
            return new JSONObject()
                    .put("on", uri != null)
                    .put("place", prefs.getString("place", ""))
                    .put("placeName", prefs.getString("placeName", ""))
                    .put("savedAt", prefs.getLong("savedAt", 0))
                    .put("savedCount", prefs.getInt("savedCount", 0))
                    .put("problem", problem)
                    .put("problemAt", prefs.getLong("problemAt", 0))
                    .toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 마지막 백업 뒤에 일기가 바뀌었으면 백업을 예약합니다. 앱이 꺼져도 시스템이 실행합니다.
     * 다시 부르면 앞의 예약을 대신하므로, 연달아 저장해도 백업은 한 번만 합니다.
     *
     * @param now 앱에서 나갈 때는 true로 바로 실행합니다. 저장할 때는 false로 예약만 해 두어,
     *            나가는 신호 없이 앱이 갑자기 종료돼도 나중에 백업되게 합니다.
     */
    void scheduleIfChanged(boolean now) {
        if (uri() == null || changeStamp().equals(prefs.getString("stamp", ""))) return;
        JobInfo.Builder job = new JobInfo.Builder(JOB_ID, new ComponentName(context, AutoBackupJob.class));
        if (now && Build.VERSION.SDK_INT >= 31) {
            job.setExpedited(true);
        } else {
            job.setMinimumLatency(now ? 0 : AFTER_SAVE);
            if (now) job.setOverrideDeadline(1_000);
        }
        context.getSystemService(JobScheduler.class).schedule(job.build());
    }

    /** 지금 백업합니다. force는 사용자가 직접 눌렀을 때이며, 바뀐 내용이 없거나 크게 줄었어도 씁니다. */
    String run(boolean force) {
        synchronized (WRITING) {
            Uri uri = uri();
            if (uri == null) return OFF;
            if (!canWrite(uri)) return problem(LOST);
            String stamp = changeStamp(); // 백업하는 사이에 바뀐 내용은 다음 백업에 들어갑니다.
            if (!force && stamp.equals(prefs.getString("stamp", ""))) return SAVED;

            File ready = new File(context.getCacheDir(), "auto-backup.tmp");
            try {
                String entries = store.read(false);
                int count = entries.isEmpty() ? 0 : new JSONArray(entries).length();
                if (count == 0) return EMPTY;
                int before = prefs.getInt("savedCount", 0);
                if (!force && before - count >= 5 && count * 2 < before) return problem(HELD);

                // 앱 안에서 끝까지 만든 다음 옮깁니다. 만들다 실패해도 이전 백업은 그대로 남습니다.
                try (OutputStream out = new FileOutputStream(ready)) {
                    store.exportBackup(withHeader(entries), out);
                }
                if (!hasRoom(uri, ready.length())) return problem(FAILED);
                // 여기부터는 이전 백업이 지워집니다. 다 쓰기 전에 앱이 종료되면 다음에 꼭 다시 쓰도록,
                // 백업을 마쳤다는 기록을 먼저 지웁니다.
                prefs.edit().remove("stamp").commit();
                try (OutputStream out = openToReplace(context.getContentResolver(), uri)) {
                    Files.copy(ready.toPath(), out);
                }
                prefs.edit()
                        .putLong("savedAt", System.currentTimeMillis())
                        .putInt("savedCount", count)
                        .putString("stamp", stamp)
                        .remove("problem").remove("problemAt")
                        .commit();
                return SAVED;
            } catch (Exception e) { // 저장 위치를 제공하는 앱마다 던지는 예외가 다릅니다.
                return problem(FAILED);
            } finally {
                ready.delete();
            }
        }
    }

    /**
     * 이전 백업을 비우기 전에 새 백업이 들어갈 자리가 있는지 봅니다.
     * 클라우드는 확인하려면 파일을 내려받아야 할 수 있어, 휴대폰과 SD 카드만 봅니다.
     */
    private boolean hasRoom(Uri uri, long size) {
        String place = prefs.getString("place", "");
        if (!"phone".equals(place) && !"card".equals(place)) return true;
        try (ParcelFileDescriptor file = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (file == null) return true;
            StructStatVfs disk = Os.fstatvfs(file.getFileDescriptor());
            return size <= disk.f_bavail * disk.f_frsize + Math.max(0, file.getStatSize());
        } catch (IOException | ErrnoException | RuntimeException e) {
            return true; // 알 수 없으면 그대로 써 보고, 실패하면 다시 시도합니다.
        }
    }

    /** 기존 내용을 비우고 새로 씁니다. "wt"를 받지 않는 저장 위치에서는 "rwt"로 다시 엽니다. */
    static OutputStream openToReplace(ContentResolver resolver, Uri uri) throws IOException {
        OutputStream out;
        try {
            out = resolver.openOutputStream(uri, "wt");
        } catch (FileNotFoundException | IllegalArgumentException | UnsupportedOperationException e) {
            out = resolver.openOutputStream(uri, "rwt");
        }
        if (out == null) throw new IOException("파일을 열 수 없음");
        return out;
    }

    /** 고른 파일에 이미 내용이 있는지 봅니다. 조회할 수 없으면 있는 것으로 보고 사용자에게 묻습니다. */
    static boolean hasContent(ContentResolver resolver, Uri uri) {
        String[] columns = {OpenableColumns.SIZE};
        try (Cursor cursor = resolver.query(uri, columns, null, null, null)) {
            // 크기 값이 비어 있으면 방금 만든 파일의 크기를 아직 알려 주지 않는 저장 위치로 봅니다.
            return cursor == null || !cursor.moveToFirst() || (!cursor.isNull(0) && cursor.getLong(0) > 0);
        } catch (RuntimeException e) {
            return true;
        }
    }

    private String withHeader(String entries) throws IOException, JSONException {
        String header = new JSONObject()
                .put("app", "MindDiary")
                .put("backupVersion", 3)
                .put("backupType", "auto")
                .put("exportedAt", Instant.now().toString())
                .put("categories", categories())
                .toString();
        return header.substring(0, header.length() - 1) + ",\"entries\":" + entries + "}";
    }

    /** 직접 만든 분류는 화면 설정 안에 JSON 문자열로 들어 있습니다. */
    private JSONArray categories() {
        try {
            return new JSONArray(new JSONObject(store.readSettings()).getString("mindDiaryCustomTagsV1"));
        } catch (IOException | JSONException e) {
            return new JSONArray(); // 아직 만든 분류가 없습니다.
        }
    }

    private String changeStamp() {
        return store.lastChange() + " " + categories();
    }

    private String problem(String kind) {
        SharedPreferences.Editor edit = prefs.edit().putString("problem", kind);
        // 같은 문제가 이어지는 동안에는 처음 생긴 시각을 유지해, 화면에서 한 번만 알리게 합니다.
        if (!kind.equals(prefs.getString("problem", ""))) edit.putLong("problemAt", System.currentTimeMillis());
        edit.commit();
        return kind;
    }

    private Uri uri() {
        String saved = prefs.getString("uri", null);
        return saved == null ? null : Uri.parse(saved);
    }

    private boolean canWrite(Uri uri) {
        for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (permission.isWritePermission() && permission.getUri().equals(uri)) return true;
        }
        return false;
    }

    private void release(Uri uri) {
        try {
            context.getContentResolver().releasePersistableUriPermission(uri, READ_WRITE);
        } catch (SecurityException ignored) {
            // 이미 사라진 권한입니다.
        }
    }

    private static String placeOf(Uri uri) {
        String authority = String.valueOf(uri.getAuthority());
        switch (authority) {
            case "com.google.android.apps.docs.storage":
                return "drive";
            case "com.android.externalstorage.documents":
                return DocumentsContract.getDocumentId(uri).startsWith("primary:") ? "phone" : "card";
            case "com.android.providers.downloads.documents":
            case "com.android.providers.media.documents":
                return "phone";
            default:
                return "other";
        }
    }

    private String providerName(Uri uri) {
        ProviderInfo info = context.getPackageManager().resolveContentProvider(String.valueOf(uri.getAuthority()), 0);
        return info == null ? "" : String.valueOf(info.loadLabel(context.getPackageManager()));
    }
}
