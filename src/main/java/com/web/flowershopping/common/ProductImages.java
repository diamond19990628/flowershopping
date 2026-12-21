package com.web.flowershopping.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import com.web.flowershopping.common.Exception.CreateException;
import jakarta.annotation.PreDestroy;
import net.coobird.thumbnailator.Thumbnails;

@Component
public class ProductImages {
    private static final Logger log = LoggerFactory.getLogger(ProductImages.class);
    private static final int EDGE = 640;
    private final Path root;
    private final Path previews;
    // 只排队文件路径，不保留请求对象或图片字节。限制同时解码的图片数量。
    private final ThreadPoolExecutor thumbnails = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(128), task -> {
                Thread worker = new Thread(task, "product-thumbnails");
                worker.setDaemon(true);
                return worker;
            });
    private final Set<Path> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean rescan = new AtomicBoolean();

    public ProductImages(@Value("${upload.path}") String directory) {
        root = Path.of(directory).toAbsolutePath().normalize();
        previews = root.resolve("thumb-640");
    }

    public String save(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new CreateException("请选择商品图片");
        String suffix = extension(file.getOriginalFilename());
        if (!suffix.matches("jpg|jpeg|png|gif|webp|bmp|avif|heic|heif")) {
            throw new CreateException("不支持的图片扩展名");
        }
        Path original = root.resolve(UUID.randomUUID() + "." + suffix);
        Path temporary = original.resolveSibling(original.getFileName() + ".part");
        try {
            Files.createDirectories(root);
            try (var input = file.getInputStream()) {
                Files.copy(input, temporary);
            }
            pending.add(original);
            Files.move(temporary, original, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            pending.remove(original);
            cleanup(temporary);
            throw new CreateException("文件上传失败");
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) cleanup(original);
                    pending.remove(original);
                    if (status == STATUS_COMMITTED) enqueue(() -> generate(original));
                }
            });
        } else {
            pending.remove(original);
            enqueue(() -> generate(original));
        }
        return original.toString();
    }

    private static String extension(String name) {
        if (name == null || !name.contains(".")) return "";
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    public String previewOrOriginal(String path) {
        if (path == null || path.isBlank()) return path;
        Path original = root.resolve(path).normalize();
        if (!root.equals(original.getParent())) return path;
        Path preview = previews.resolve(original.getFileName());
        return Files.isRegularFile(preview) ? preview.toString() : path;
    }

    // 数据库回滚时仍需要旧图，提交成功后才能删除。
    public void deleteAfterCommit(String path) {
        if (path == null || path.isBlank()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) cleanup(root.resolve(path).normalize());
            }
        });
    }

    private void cleanup(Path original) {
        try {
            delete(original);
        } catch (IOException e) {
            log.warn("清理商品图片失败 {}", original, e);
        }
    }

    synchronized void delete(Path original) throws IOException {
        if (!root.equals(original.toAbsolutePath().normalize().getParent())) {
            throw new IOException("图片不在上传目录中");
        }
        Files.deleteIfExists(original);
        Files.deleteIfExists(previews.resolve(original.getFileName()));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        enqueue(this::scan);
    }

    private void enqueue(Runnable task) {
        try {
            thumbnails.execute(() -> {
                task.run();
                if (thumbnails.getQueue().isEmpty() && rescan.getAndSet(false)) scan();
            });
        } catch (RejectedExecutionException e) {
            // 队列满时稍后补扫，绝不在上传线程压缩。
            if (rescan.compareAndSet(false, true)) log.warn("缩略图队列已满或正在关闭，稍后补扫");
        }
    }

    private void scan() {
        if (!Files.isDirectory(root)) return;
        try (var entries = Files.list(root)) {
            entries.takeWhile(path -> !Thread.currentThread().isInterrupted()).filter(Files::isRegularFile).filter(path -> !pending.contains(path)).forEach(this::generate);
        } catch (IOException e) {
            log.warn("无法扫描商品图片目录", e);
        }
    }

    @PreDestroy
    void shutdown() {
        thumbnails.shutdown();
        try {
            if (!thumbnails.awaitTermination(5, TimeUnit.SECONDS)) thumbnails.shutdownNow();
        } catch (InterruptedException e) {
            thumbnails.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    void generate(Path original) {
        String format = extension(original.getFileName().toString());
        if (!format.matches("jpg|jpeg|png")) return;
        Path target = previews.resolve(original.getFileName());
        try {
            if (Files.exists(target) || !Files.isRegularFile(original) || Files.size(original) < 64 * 1024) return;
            try (var input = ImageIO.createImageInputStream(original.toFile())) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) return;
                var reader = readers.next();
                try {
                    reader.setInput(input);
                    int width = reader.getWidth(0);
                    int height = reader.getHeight(0);
                    if (Math.max(width, height) <= EDGE || (long) width * height > 25_000_000) return;
                } finally {
                    reader.dispose();
                }
            }
            Files.createDirectories(previews);
            Path temporary = previews.resolve(UUID.randomUUID() + ".part");
            try {
                try (var output = Files.newOutputStream(temporary)) {
                    Thumbnails.of(original.toFile()).size(EDGE, EDGE).useExifOrientation(true)
                            .outputFormat(format).outputQuality(0.82).toOutputStream(output);
                }
                // 只在发布成品时与删除互斥，换图无需等待解码和压缩。
                synchronized (this) {
                    if (Files.isRegularFile(original) && Files.size(temporary) < Files.size(original)) {
                        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                    }
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("缩略图生成失败，继续使用原图 {}", original, e);
        }
    }
}
