package com.web.flowershopping.common;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class getImagePath {
    private final ProductImages images;
    private final String root;
    private final String prefix;

    public getImagePath(ProductImages images, @Value("${upload.path}") String directory,
            @Value("${url.path}") String domain, @Value("${image.path}") String imagePath) {
        this.images = images;
        root = Path.of(directory).toAbsolutePath().normalize() + "/";
        prefix = domain.replaceFirst("/+$", "") + "/" + imagePath.replaceAll("^/+|/+$", "") + "/";
    }

    public String previewUrl(String path) {
        return changeImagePath(images.previewOrOriginal(path));
    }

    public String changeImagePath(String path) {
        if (path == null || path.isBlank()) return path;
        String relative = path.startsWith(root) ? path.substring(root.length()) : path;
        return prefix + relative.replaceFirst("^/+", "");
    }
}
