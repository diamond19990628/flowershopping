package com.web.flowershopping.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;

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
import net.coobird.thumbnailator.Thumbnails;

@Component
public class ProductImages {
    private static final Logger log = LoggerFactory.getLogger(ProductImages.class);
    private static final int EDGE = 640;
    private final Path root;
    private final Path previews;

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
        try {
            Files.createDirectories(root);
            try (var input = file.getInputStream()) {
                Files.copy(input, original);
            }
        } catch (IOException e) {
            cleanup(original);
            throw new CreateException("文件上传失败");
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            cleanupOnCompletion(original, TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        generate(original);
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
        cleanupOnCompletion(root.resolve(path).normalize(), TransactionSynchronization.STATUS_COMMITTED);
    }

    private void cleanupOnCompletion(Path original, int expectedStatus) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == expectedStatus) cleanup(original);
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
        Files.deleteIfExists(previews.resolve(original.getFileName()));
        Files.deleteIfExists(original);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        Thread worker = new Thread(() -> {
            if (!Files.isDirectory(root)) return;
            try (var entries = Files.list(root)) {
                entries.filter(Files::isRegularFile).forEach(this::generate);
            } catch (IOException e) {
                log.warn("无法扫描商品图片目录", e);
            }
        }, "product-thumbnails");
        worker.setDaemon(true);
        worker.start();
    }

    // Serialize decoding to bound peak memory, and publish only complete images to Nginx.
    synchronized void generate(Path original) {
        String format = extension(original.getFileName().toString());
        if (!format.matches("jpg|jpeg|png")) return;
        Path target = previews.resolve(original.getFileName());
        try {
            if (Files.exists(target) || Files.size(original) < 64 * 1024) return;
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
                if (Files.size(temporary) < Files.size(original)) {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("缩略图生成失败，继续使用原图 {}", original, e);
        }
    }
}
