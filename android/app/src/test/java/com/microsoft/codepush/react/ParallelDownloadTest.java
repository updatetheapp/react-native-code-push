package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// The app reloads during a download. The old download goes on, and the new JavaScript starts one of its own.
public class ParallelDownloadTest {
    private static final String BUNDLE = "index.android.bundle";
    private static final int IMAGES = 1500;

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private ServerSocket server;
    private CodePushUpdateManager manager;
    private byte[] body;
    private String hash;

    // Sends half of the update, and the rest when the test says so.
    private class Download {
        private final Socket socket;
        private final Future<?> result;

        Download(String hash) throws Exception {
            result = pool.submit(() -> {
                manager.downloadPackage(new JSONObject(Map.of("packageHash", hash,
                        "downloadUrl", "http://localhost:" + server.getLocalPort() + "/")), BUNDLE, progress -> { }, null);
                return null;
            });
            socket = server.accept();
            socket.getInputStream().read(new byte[4096]);
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes());
            out.write(body, 0, body.length / 2);
            out.flush();
        }

        void sendTheRest() throws IOException {
            socket.getOutputStream().write(body, body.length / 2, body.length - body.length / 2);
            socket.close();
        }

        void breakOff() throws Exception {
            socket.close();
            assertFalse(failure() instanceof CodePushInvalidUpdateException);
        }

        Throwable failure() {
            return assertThrows(ExecutionException.class, this::await).getCause();
        }

        void await() throws Exception {
            result.get(20, TimeUnit.SECONDS);
        }
    }

    @Before
    public void startTheServer() throws Exception {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        manager = new CodePushUpdateManager(files.getRoot().getPath());
        createUpdate(IMAGES);
    }

    @After
    public void stopTheServer() throws IOException {
        pool.shutdownNow();
        server.close();
    }

    @Test
    public void aBrokenDownloadDoesNotStopAnotherOne() throws Exception {
        for (String secondHash : new String[]{hash, "other"}) {
            Download first = new Download(hash);
            Download second = new Download(secondHash);

            first.breakOff();
            second.sendTheRest();
            second.await();

            assertComplete(secondHash);
            assertNoLeftovers();
        }
    }

    @Test
    public void aBrokenDownloadDoesNotTakeFilesOfAnotherOne() throws Exception {
        breakOneDownloadWhileAnotherIsUnzipped();
    }

    // A file that is missing would block the good update here.
    @Test
    public void aBrokenDownloadDoesNotBlockAnotherOneWithTheHashCheck() throws Exception {
        manager.setVerifyUpdateHash(true);

        breakOneDownloadWhileAnotherIsUnzipped();
    }

    private void breakOneDownloadWhileAnotherIsUnzipped() throws Exception {
        Download first = new Download(hash);
        Download second = new Download(hash);
        second.sendTheRest();
        waitForUnzippedFiles();

        first.breakOff();
        second.await();

        assertComplete(hash);
        assertNoLeftovers();
    }

    @Test
    public void twoCompleteDownloadsLeaveCompleteUpdates() throws Exception {
        for (boolean verify : new boolean[]{false, true}) {
            manager.setVerifyUpdateHash(verify);
            for (String secondHash : verify ? new String[]{hash} : new String[]{hash, "other"}) {
                Download first = new Download(hash);
                Download second = new Download(secondHash);

                first.sendTheRest();
                second.sendTheRest();
                first.await();
                second.await();

                assertComplete(hash);
                assertComplete(secondHash);
                assertNoLeftovers();
            }
        }
    }

    // The app can restart into an update while a second download of it ends.
    @Test
    public void anInstalledUpdateIsAlwaysThereWhileDownloadsReplaceIt() throws Exception {
        createUpdate(1);
        Download installed = new Download(hash);
        installed.sendTheRest();
        installed.await();
        CountDownLatch end = new CountDownLatch(1);
        Future<Integer> missing = pool.submit(() -> {
            int count = 0;
            while (end.getCount() > 0) {
                count += manager.getPackage(hash) == null ? 1 : 0;
            }
            return count;
        });

        for (int i = 0; i < 100; i++) {
            Download first = new Download(hash);
            Download second = new Download(hash);
            first.sendTheRest();
            second.sendTheRest();
            first.await();
            second.await();
        }
        end.countDown();

        assertEquals(0, (int) missing.get(20, TimeUnit.SECONDS));
    }

    // For example a process for push messages. It has its own static fields.
    @Test
    public void theStartOfAnotherProcessDoesNotStopADownload() throws Exception {
        Download download = new Download(hash);

        startAnotherProcess();
        download.sendTheRest();
        download.await();

        assertComplete(hash);
    }

    @Test
    public void theStartOfAnotherProcessDoesNotTakeFilesOfADownload() throws Exception {
        startAnotherProcessWhileADownloadIsUnzipped();
    }

    @Test
    public void theStartOfAnotherProcessDoesNotBlockADownloadWithTheHashCheck() throws Exception {
        manager.setVerifyUpdateHash(true);

        startAnotherProcessWhileADownloadIsUnzipped();
    }

    private void startAnotherProcessWhileADownloadIsUnzipped() throws Exception {
        Download download = new Download(hash);
        download.sendTheRest();
        waitForUnzippedFiles();

        startAnotherProcess();
        download.await();

        assertComplete(hash);
        assertNoLeftovers();
    }

    private void startAnotherProcess() throws Exception {
        Object otherProcess = managerOfAnotherProcess();
        Method start = otherProcess.getClass().getDeclaredMethod("deleteLeftoversOfEarlierProcess");
        start.setAccessible(true);
        start.invoke(otherProcess);
    }

    // Two processes do not share the lock of this class.
    @Test
    public void twoProcessesCanReplaceTheSameUpdate() throws Exception {
        Object[] processes = {manager, managerOfAnotherProcess()};
        File update = new File(files.getRoot(), "one");
        for (int i = 0; i < 300; i++) {
            List<Future<?>> swaps = new ArrayList<>();
            for (Object process : processes) {
                File workingFolder = files.newFolder();
                assertTrue(new File(workingFolder, "update/complete").mkdirs());
                assertTrue(new File(workingFolder, "in-use").createNewFile());
                Method replace = process.getClass().getDeclaredMethod("replaceUpdateFolder", File.class, String.class);
                replace.setAccessible(true);
                swaps.add(pool.submit(() -> replace.invoke(process, workingFolder, update.getPath())));
            }
            for (Future<?> swap : swaps) {
                swap.get(20, TimeUnit.SECONDS);
            }
            assertTrue(new File(update, "complete").exists());
        }
    }

    @Test
    public void theStartRemovesAFolderWithoutAWriteForOneHour() throws Exception {
        File old = leftover("old");
        setAllTimes(old, minutesAgo(61));
        File young = leftover("young");
        setAllTimes(young, minutesAgo(59));
        // A file that is written into does not change the time of its folder.
        File written = leftover("written");
        File download = new File(written, "download.zip");
        assertTrue(download.createNewFile());
        setAllTimes(written, minutesAgo(61));
        assertTrue(download.setLastModified(minutesAgo(1)));

        manager.deleteLeftoversOfEarlierProcess();

        assertFalse(old.exists());
        assertTrue(young.exists());
        assertTrue(written.exists());
    }

    // The clock of the phone can be set back, and a time that cannot be read is 0.
    @Test
    public void theStartRemovesAFolderWithATimeThatSaysNothing() throws Exception {
        File future = leftover("future");
        setAllTimes(future, minutesAgo(-61));
        File unreadable = leftover("unreadable");
        setAllTimes(unreadable, 0);
        File almostNow = leftover("almost now");
        setAllTimes(almostNow, minutesAgo(-1));

        manager.deleteLeftoversOfEarlierProcess();

        assertFalse(future.exists());
        assertFalse(unreadable.exists());
        assertTrue(almostNow.exists());
    }

    // React Native can build a new instance of the library while a download waits, for example in a frozen app.
    @Test
    public void theStartNeverRemovesAFolderThatThisProcessUses() throws Exception {
        Download download = new Download(hash);
        File unzipped = new File(files.getRoot(), "CodePush/unzipped");
        long end = System.currentTimeMillis() + 10000;
        while (!unzipped.isDirectory() || countFiles(unzipped) == 0) {
            assertTrue("The download did not start", System.currentTimeMillis() < end);
        }
        Thread.sleep(200);
        setAllTimes(unzipped, minutesAgo(61));

        new CodePushUpdateManager(files.getRoot().getPath()).deleteLeftoversOfEarlierProcess();
        download.sendTheRest();
        download.await();

        assertComplete(hash);
        assertNoLeftovers();
    }

    // The system froze this process for more than an hour in the middle of the work, and another process of the app
    // started in that time. This process goes on as if nothing happened.
    @Test
    public void anUpdateWhoseFolderWasRemovedInTheMiddleIsNotInstalled() throws Exception {
        removeTheFolderOfADownloadInTheMiddle();
    }

    // The check finds the missing files first. They say nothing about the update.
    @Test
    public void anUpdateWhoseFolderWasRemovedInTheMiddleIsNotBlockedByTheHashCheck() throws Exception {
        manager.setVerifyUpdateHash(true);

        removeTheFolderOfADownloadInTheMiddle();
    }

    private void removeTheFolderOfADownloadInTheMiddle() throws Exception {
        Object otherProcess = managerOfAnotherProcess();
        Method remove = otherProcess.getClass().getDeclaredMethod("deleteWorkingFolder", File.class);
        remove.setAccessible(true);
        File unzipped = new File(files.getRoot(), "CodePush/unzipped");
        int failed = 0;
        for (int i = 0; i < 15; i++) {
            FileUtils.deleteDirectoryAtPath(new File(files.getRoot(), "CodePush").getPath());
            Download download = new Download(hash);
            download.sendTheRest();
            while (countFiles(unzipped) < 50 + i * 60 && !download.result.isDone()) {
                Thread.yield();
            }
            File[] folders = unzipped.listFiles();
            for (File folder : folders == null ? new File[0] : folders) {
                remove.invoke(otherProcess, folder);
            }
            failed += endsCompleteOrNotBlocked(download) ? 0 : 1;
        }
        assertTrue("The folder was never removed in time", failed > 0);
    }

    // For example an app that changes its deployment while an update is unpacked.
    @Test
    public void clearUpdatesDuringADownloadDoesNotBlockTheUpdate() throws Exception {
        manager.setVerifyUpdateHash(true);
        File unzipped = new File(files.getRoot(), "CodePush/unzipped");
        int failed = 0;
        for (int i = 0; i < 10; i++) {
            Download download = new Download(hash);
            download.sendTheRest();
            while (countFiles(unzipped) < 50 + i * 120 && !download.result.isDone()) {
                Thread.yield();
            }
            manager.clearUpdates();
            failed += endsCompleteOrNotBlocked(download) ? 0 : 1;
        }
        assertTrue("The update was never removed in time", failed > 0);
    }

    // The download has passed its checks and is about to move the update when clearUpdates() starts.
    @Test
    public void clearUpdatesNeverLeavesHalfOfAnUpdate() throws Exception {
        File workingFolder = workingFolderWithFiles("working", IMAGES);
        File newUpdate = new File(workingFolder, "update");
        File update = new File(files.getRoot(), "CodePush/one");
        Field field = CodePushUpdateManager.class.getDeclaredField("sReplaceLock");
        field.setAccessible(true);
        Method replace = CodePushUpdateManager.class.getDeclaredMethod("replaceUpdateFolder", File.class, String.class);
        replace.setAccessible(true);
        Thread download = new Thread(() -> {
            try {
                replace.invoke(manager, workingFolder, update.getPath());
            } catch (ReflectiveOperationException e) {
                // Allowed when clearUpdates() was first.
            }
        });
        Thread clear = new Thread(() -> manager.clearUpdates());

        boolean isDeletedInBetween;
        synchronized (field.get(null)) {
            download.start();
            waitUntil(() -> download.getState() == Thread.State.BLOCKED);
            clear.start();
            waitUntil(() -> clear.getState() == Thread.State.BLOCKED || countFiles(newUpdate) < IMAGES);
            isDeletedInBetween = countFiles(newUpdate) < IMAGES;
        }
        download.join(20000);
        clear.join(20000);

        assertEquals("Files of a half update", 0, countFiles(update));
        assertFalse("clearUpdates() did not wait for the move", isDeletedInBetween);
    }

    // A download that still has its marker takes a missing file for a wrong update.
    @Test
    public void clearUpdatesRemovesTheMarkersOfAllDownloadsBeforeAnyFile() throws Exception {
        List<File> workingFolders = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            workingFolders.add(workingFolderWithFiles("working" + i, 100));
        }
        Future<?> clear = pool.submit(() -> manager.clearUpdates());

        // A marker never comes back. So one that is there after the first file is gone was deleted too late.
        waitUntil(() -> {
            for (File folder : workingFolders) {
                if (countFiles(new File(folder, "update")) < 100) {
                    return true;
                }
            }
            return false;
        });
        int markers = 0;
        for (File folder : workingFolders) {
            markers += new File(folder, "in-use").exists() ? 1 : 0;
        }
        clear.get(20, TimeUnit.SECONDS);

        assertEquals(0, markers);
    }

    private File workingFolderWithFiles(String name, int count) throws IOException {
        File folder = new File(files.getRoot(), "CodePush/unzipped/" + name);
        assertTrue(new File(folder, "update").mkdirs());
        assertTrue(new File(folder, "in-use").createNewFile());
        for (int i = 0; i < count; i++) {
            assertTrue(new File(folder, "update/" + i).createNewFile());
        }
        return folder;
    }

    private static void waitUntil(BooleanSupplier condition) {
        long end = System.currentTimeMillis() + 10000;
        while (!condition.getAsBoolean()) {
            assertTrue("Waited too long", System.currentTimeMillis() < end);
            Thread.yield();
        }
    }

    private boolean endsCompleteOrNotBlocked(Download download) throws Exception {
        boolean isComplete = true;
        try {
            download.await();
            if (manager.getPackage(hash) != null) {
                assertComplete(hash);
            }
        } catch (ExecutionException e) {
            isComplete = false;
            // The next check downloads it again.
            assertFalse(e.toString(), e.getCause() instanceof CodePushInvalidUpdateException);
            assertNull(manager.getPackage(hash));
        }
        assertNoLeftovers();
        return isComplete;
    }

    private static long minutesAgo(int minutes) {
        return System.currentTimeMillis() - minutes * 60 * 1000L;
    }

    private static void setAllTimes(File file, long time) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                setAllTimes(child, time);
            }
        }
        assertTrue(file.setLastModified(time));
    }

    private File leftover(String name) {
        File folder = new File(files.getRoot(), "CodePush/unzipped/" + name);
        assertTrue(new File(folder, "content").mkdirs());
        return folder;
    }

    private Object managerOfAnotherProcess() throws Exception {
        ClassLoader parent = getClass().getClassLoader();
        String manager = CodePushUpdateManager.class.getName();
        ClassLoader process = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(manager)) {
                    return super.loadClass(name, resolve);
                }
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    return loaded;
                }
                try (InputStream in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                    byte[] bytes = in.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        };
        return process.loadClass(manager).getConstructor(String.class).newInstance(files.getRoot().getPath());
    }

    // The first files are there and most are still missing.
    private void waitForUnzippedFiles() throws Exception {
        long end = System.currentTimeMillis() + 10000;
        while (countFiles(new File(files.getRoot(), "CodePush/unzipped")) < 50) {
            assertTrue("Nothing was unzipped", System.currentTimeMillis() < end);
        }
    }

    private void assertComplete(String hash) {
        // With its app.json.
        assertEquals(IMAGES + 2, countFiles(new File(files.getRoot(), "CodePush/" + hash)));
        assertTrue(new File(files.getRoot(), "CodePush/" + hash + "/" + BUNDLE).exists());
        assertNotNull(manager.getPackage(hash));
    }

    private void assertNoLeftovers() {
        assertNull(new File(files.getRoot(), "CodePush/unzipped").listFiles());
        assertFalse(new File(files.getRoot(), "CodePush/download.zip").exists());
    }

    private static int countFiles(File file) {
        File[] children = file.listFiles();
        if (children == null) {
            return file.exists() ? 1 : 0;
        }
        int count = 0;
        for (File child : children) {
            count += countFiles(child);
        }
        return count;
    }

    // Sets the zip and the hash that the CLI gives it.
    private void createUpdate(int images) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<String> manifest = new ArrayList<>();
        Random random = new Random(1);
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i <= images; i++) {
                String name = i == images ? BUNDLE : "assets/" + i + ".png";
                byte[] content = new byte[1500];
                random.nextBytes(content);
                zip.putNextEntry(new ZipEntry(name));
                zip.write(content);
                manifest.add(name + ":" + sha256(content));
            }
        }
        Collections.sort(manifest);
        body = bytes.toByteArray();
        hash = sha256(new JSONArray(manifest).toString().replace("\\/", "/").getBytes());
    }

    private static String sha256(byte[] content) throws Exception {
        return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(content)));
    }
}
