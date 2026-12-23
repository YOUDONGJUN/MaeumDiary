package com.maeum.diary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;

public class DiaryStoreTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private File dir;
    private DiaryStore store;

    @Before
    public void setUp() {
        dir = new File(folder.getRoot(), "diary");
        store = new DiaryStore(dir);
    }

    private static String photoData(String content) {
        return "data:image/jpeg;base64,"
                + Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String nameOf(String ref) {
        return ref.substring("photo:".length());
    }

    private int brokenFiles() {
        String[] names = dir.list((parent, name) -> name.startsWith("entries.broken-"));
        return names == null ? 0 : names.length;
    }

    @Test
    public void emptyBeforeFirstSave() throws IOException {
        assertEquals("", store.read(false));
        assertEquals("", store.read(true));
        assertEquals("", store.readSettings());
    }

    @Test
    public void keepsThePreviousSave() throws IOException {
        store.write("[1]");
        store.write("[2]");
        assertEquals("[2]", store.read(false));
        assertEquals("[1]", store.read(true));
    }

    @Test
    public void savesTheSamePhotoOnce() throws IOException {
        String ref = store.savePhoto(photoData("a"));
        assertEquals(ref, store.savePhoto(photoData("a")));
        assertNotNull(store.photo(nameOf(ref)));
        assertEquals(1, new File(dir, "photos").list().length);
    }

    @Test
    public void rejectsUnsupportedPhotosAndNames() throws IOException {
        store.write("[]");
        assertThrows(IOException.class, () -> store.savePhoto("data:image/svg+xml;base64,YQ=="));
        assertThrows(IOException.class, () -> store.savePhoto("data:image/jpeg;base64,"));
        assertThrows(IOException.class, () -> store.savePhoto("data:image/jpeg;base64,***"));
        assertNull(store.photo("../entries.json"));
        assertNull(store.photo(null));
    }

    @Test
    public void removesPhotosNoEntryUses() throws IOException {
        String used = store.savePhoto(photoData("used"));
        String unused = store.savePhoto(photoData("unused"));
        store.write("[]");
        store.keepOnlyPhotos("[\"" + used + "\"]");
        assertNotNull(store.photo(nameOf(used)));
        assertNull(store.photo(nameOf(unused)));
    }

    /** 손상된 글을 보관한 뒤 새 일기를 쓰고 앱을 다시 열어도, 예전 사진은 남아 있어야 합니다. */
    @Test
    public void keepsPhotosWhileABrokenFileIsKept() throws IOException {
        String old = store.savePhoto(photoData("old"));
        store.write("[{\"photos\":[\"" + old + "\"]");
        store.setAsideBroken();
        store.write("[{\"id\":\"new\",\"photos\":[]}]");

        new DiaryStore(dir).keepOnlyPhotos("[[]]");

        assertEquals(1, brokenFiles());
        assertNotNull(store.photo(nameOf(old)));
    }

    @Test
    public void exportsPhotosInsideTheBackup() throws IOException {
        String ref = store.savePhoto(photoData("a"));
        String missing = "photo:" + "0".repeat(32) + ".jpg";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        store.exportBackup("{\"photos\":[\"" + ref + "\",\"" + missing + "\"]}", out);
        assertEquals("{\"photos\":[\"" + photoData("a") + "\",\"\"]}", out.toString("UTF-8"));
    }

    @Test
    public void clearRemovesEverythingButSettings() throws IOException {
        String ref = store.savePhoto(photoData("a"));
        store.write("{broken");
        store.setAsideBroken();
        store.write("[1]");
        store.write("[2]");
        store.writeSettings("{\"pin\":1}");

        assertTrue(store.clear());

        assertEquals("", store.read(false));
        assertEquals("", store.read(true));
        assertEquals(0, brokenFiles());
        assertNull(store.photo(nameOf(ref)));
        assertEquals("{\"pin\":1}", store.readSettings());
        assertFalse(Files.exists(dir.toPath().resolve("writing.tmp")));
    }
}
