package com.maeum.diary;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 일기를 앱 전용 폴더에 저장합니다. 글은 entries.json 하나에, 사진은 photos 폴더에 한 장씩 둡니다.
 * 글에는 사진 대신 "photo:파일이름"만 남습니다.
 * 안드로이드 API를 쓰지 않으므로 PC의 JVM에서도 그대로 테스트할 수 있습니다.
 */
final class DiaryStore {
    private static final String PHOTO_NAME = "[a-f0-9]{32}\\.(?:jpg|png|webp|gif)";
    private static final Pattern PHOTO_FILE = Pattern.compile(PHOTO_NAME);
    private static final Pattern PHOTO_REF = Pattern.compile("photo:(" + PHOTO_NAME + ")");
    private static final String BROKEN = "entries.broken-";
    private static final Pattern PHOTO_JSON = Pattern.compile("\"photo:(" + PHOTO_NAME + ")\"");

    private final File dir;
    private final File photos;
    private final File current;
    private final File previous;
    private final File settings;

    DiaryStore(File dir) {
        this.dir = dir;
        photos = new File(dir, "photos");
        current = new File(dir, "entries.json");
        previous = new File(dir, "entries.previous.json");
        settings = new File(dir, "settings.json");
    }

    /** 저장된 글을 읽습니다. 아직 없으면 빈 문자열입니다. */
    synchronized String read(boolean usePrevious) throws IOException {
        return readText(usePrevious ? previous : current);
    }

    /** 새 파일을 끝까지 쓴 뒤 한 번에 바꿔치기하므로, 도중에 꺼져도 기존 기록은 남습니다. */
    synchronized void write(String json) throws IOException {
        if (current.exists()) {
            Files.copy(current.toPath(), previous.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        replace(current, json.getBytes(StandardCharsets.UTF_8));
    }

    /** 앱 설정과 임시 저장한 글입니다. 아직 없으면 빈 문자열입니다. */
    synchronized String readSettings() throws IOException {
        return readText(settings);
    }

    synchronized void writeSettings(String json) throws IOException {
        replace(settings, json.getBytes(StandardCharsets.UTF_8));
    }

    /** 읽을 수 없게 된 파일을 지우지 않고 따로 보관합니다. */
    synchronized void setAsideBroken() throws IOException {
        if (!current.exists()) return;
        File kept = new File(dir, BROKEN + System.currentTimeMillis() + ".json");
        Files.move(current.toPath(), kept.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** data URL 사진을 저장하고 "photo:파일이름"을 돌려줍니다. 같은 사진은 한 번만 저장됩니다. */
    synchronized String savePhoto(String dataUrl) throws IOException {
        int comma = dataUrl.indexOf(',');
        String head = comma < 0 ? "" : dataUrl.substring(0, comma).toLowerCase(Locale.ROOT);
        String type;
        switch (head) {
            case "data:image/jpeg;base64":
            case "data:image/jpg;base64":
                type = "jpg";
                break;
            case "data:image/png;base64":
                type = "png";
                break;
            case "data:image/webp;base64":
                type = "webp";
                break;
            case "data:image/gif;base64":
                type = "gif";
                break;
            default:
                throw new IOException("지원하지 않는 사진 형식");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
        } catch (IllegalArgumentException e) {
            throw new IOException("사진 데이터가 손상됨", e);
        }
        if (bytes.length == 0) throw new IOException("빈 사진");
        String name = fingerprint(bytes) + "." + type;
        File file = new File(photos, name);
        if (file.length() != bytes.length) replace(file, bytes);
        return "photo:" + name;
    }

    /** 이름이 올바르고 실제로 있는 사진만 돌려줍니다. 없으면 null입니다. */
    File photo(String name) {
        if (name == null || !PHOTO_FILE.matcher(name).matches()) return null;
        File file = new File(photos, name);
        return file.isFile() ? file : null;
    }

    static String mimeType(String photoName) {
        String type = photoName.substring(photoName.lastIndexOf('.') + 1);
        return "image/" + ("jpg".equals(type) ? "jpeg" : type);
    }

    /**
     * refs에 적힌 사진만 남기고, 어느 기록에서도 쓰지 않는 사진을 지웁니다.
     * 손상된 글을 보관하고 있는 동안에는 그 글에 있던 사진일 수 있으므로 아무것도 지우지 않습니다.
     */
    synchronized void keepOnlyPhotos(String refs) {
        String[] broken = dir.list((folder, name) -> name.startsWith(BROKEN));
        if (broken == null || broken.length > 0) return;
        Set<String> used = new HashSet<>();
        Matcher matcher = PHOTO_REF.matcher(refs);
        while (matcher.find()) used.add(matcher.group(1));
        File[] files = photos.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!used.contains(file.getName())) file.delete();
        }
    }

    /** 백업 파일을 씁니다. 사진을 한 장씩 채워 넣으므로 사진이 많아도 메모리를 적게 씁니다. */
    void exportBackup(String json, OutputStream target) throws IOException {
        OutputStream out = new BufferedOutputStream(target, 1 << 16);
        Matcher matcher = PHOTO_JSON.matcher(json);
        int from = 0;
        while (matcher.find()) {
            out.write(json.substring(from, matcher.start()).getBytes(StandardCharsets.UTF_8));
            from = matcher.end();
            out.write('"');
            File file = photo(matcher.group(1));
            if (file != null) {
                String head = "data:" + mimeType(file.getName()) + ";base64,";
                out.write(head.getBytes(StandardCharsets.UTF_8));
                out.write(Base64.getEncoder().encode(Files.readAllBytes(file.toPath())));
            }
            out.write('"');
        }
        out.write(json.substring(from).getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** 글이 저장될 때마다 달라지는 값입니다. */
    String lastChange() {
        return current.lastModified() + ":" + current.length();
    }

    /** 글과 사진이 차지하는 용량(바이트)입니다. */
    synchronized long size() {
        long total = current.length();
        File[] files = photos.listFiles();
        if (files != null) for (File file : files) total += file.length();
        return total;
    }

    /** 글, 이전 저장본, 보관해 둔 손상 파일, 사진을 모두 지웁니다. PIN이 들어 있는 설정은 남깁니다. */
    synchronized boolean clear() {
        return deleteFiles(photos) & deleteFiles(dir);
    }

    private boolean deleteFiles(File folder) {
        File[] files = folder.listFiles();
        if (files == null) return true;
        boolean done = true;
        for (File file : files) {
            if (file.isFile() && !file.equals(settings)) done &= file.delete();
        }
        return done;
    }

    private static String readText(File file) throws IOException {
        if (!file.exists()) return "";
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** 임시 파일에 끝까지 쓴 뒤 이름을 바꿉니다. */
    private static void replace(File file, byte[] bytes) throws IOException {
        File next = new File(file.getParentFile(), "writing.tmp");
        Files.createDirectories(file.getParentFile().toPath());
        try (FileOutputStream out = new FileOutputStream(next)) {
            out.write(bytes);
            out.getFD().sync();
        } catch (IOException e) {
            next.delete();
            throw e;
        }
        Files.move(next.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String fingerprint(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 16; i++) hex.append(String.format(Locale.ROOT, "%02x", hash[i]));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
