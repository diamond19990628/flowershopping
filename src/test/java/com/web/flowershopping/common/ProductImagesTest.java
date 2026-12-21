package com.web.flowershopping.common;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class ProductImagesTest {
    @TempDir Path root;
    private ProductImages images;

    @BeforeEach
    void start() {
        images = new ProductImages(root.toString());
    }

    @AfterEach
    void stop() {
        images.shutdown();
    }

    @Test
    void existingProductUsesSmallerImageAndKeepsOriginal() throws Exception {
        Path original = root.resolve("flower.jpg");
        BufferedImage photo = new BufferedImage(1600, 1200, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(12);
        for (int y = 0; y < photo.getHeight(); y++) {
            for (int x = 0; x < photo.getWidth(); x++) photo.setRGB(x, y, random.nextInt());
        }
        ImageIO.write(photo, "jpg", original.toFile());
        byte[] before = Files.readAllBytes(original);
        assertEquals(original.toString(), images.previewOrOriginal(original.toString()));
        images.backfill();
        images.shutdown();
        Path preview = Path.of(images.previewOrOriginal(original.toString()));
        assertTrue(Files.size(preview) < before.length);
        assertArrayEquals(before, Files.readAllBytes(original));
        BufferedImage small = ImageIO.read(preview.toFile());
        assertEquals(640, small.getWidth());
        assertEquals(480, small.getHeight());
        getImagePath urls = new getImagePath(images, root + "/", "https://img.example.com/", "/upload/");
        assertEquals("https://img.example.com/upload/thumb-640/flower.jpg", urls.previewUrl(original.toString()));
        assertEquals("https://img.example.com/upload/flower.jpg", urls.changeImagePath(original.toString()));
        var time = Files.getLastModifiedTime(preview);
        images.generate(original);
        assertEquals(time, Files.getLastModifiedTime(preview));
        images.delete(original);
        assertFalse(Files.exists(original));
        assertFalse(Files.exists(preview));
    }

    @Test
    void sameFilenameGetsFreshUrlsAndSmallFilesStayUnchanged() {
        var upload = new MockMultipartFile("file", "rose.JPG", "image/jpeg", new byte[1024]);
        String first = images.save(upload);
        assertNotEquals(first, images.save(upload));
        assertEquals(first, images.previewOrOriginal(first));
    }

    @Test
    void unreadableImageFallsBackToOriginal() {
        String original = images.save(new MockMultipartFile("file", "broken.png", "image/png", new byte[70000]));
        images.shutdown();
        assertEquals(original, images.previewOrOriginal(original));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replacementKeepsOnlyTheImageReferencedAfterTransaction(boolean commit) {
        var file = new MockMultipartFile("file", "flower.jpg", "image/jpeg", new byte[1024]);
        String previous = images.save(file);
        TransactionSynchronizationManager.initSynchronization();
        try {
            String replacement = images.save(file);
            images.deleteAfterCommit(previous);
            assertTrue(Files.exists(Path.of(previous)));
            assertTrue(Files.exists(Path.of(replacement)));
            int status = commit ? TransactionSynchronization.STATUS_COMMITTED
                    : TransactionSynchronization.STATUS_ROLLED_BACK;
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCompletion(status));
            assertEquals(!commit, Files.exists(Path.of(previous)));
            assertEquals(commit, Files.exists(Path.of(replacement)));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void uploadDoesNotWaitForWorkerAndOnlyCommittedImagesRun(boolean commit) throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        Thread caller = Thread.currentThread();
        images.shutdown();
        images = new ProductImages(root.toString()) {
            @Override void generate(Path original) {
                if (Thread.currentThread() == caller) fail("上传线程不应生成缩略图");
                runs.incrementAndGet();
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var file = new MockMultipartFile("file", "flower.jpg", "image/jpeg", new byte[70000]);
        TransactionSynchronizationManager.initSynchronization();
        try {
            String path = images.save(file);
            assertTrue(Files.exists(Path.of(path)));
            assertEquals(0, runs.get());
            int status = commit ? TransactionSynchronization.STATUS_COMMITTED
                    : TransactionSynchronization.STATUS_ROLLED_BACK;
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCompletion(status));
            assertEquals(commit, Files.exists(Path.of(path)));
            if (commit) {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                assertEquals(path, images.previewOrOriginal(path));
                images.delete(Path.of(path));
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            release.countDown();
            images.shutdown();
        }
        assertEquals(commit ? 1 : 0, runs.get());
    }
}
