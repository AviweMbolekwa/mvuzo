package com.mvuzo.work;

import com.mvuzo.auth.Tokens;
import com.mvuzo.common.ApiException;
import com.mvuzo.config.MvuzoProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.springframework.stereotype.Component;

/**
 * Accepts a JPEG or PNG selfie sent as base64 and stores it by its SHA-256 hash.
 * Face matching is out of scope here: the hash lets us reject a photo that is sent twice.
 */
@Component
public class SelfieStore {
    static final int MIN_BYTES = 1_000;
    static final int MAX_BYTES = 2_000_000;

    public record Selfie(byte[] bytes, String sha256, String extension) {}

    private final Path dir;
    private final boolean keep;

    public SelfieStore(MvuzoProperties props) {
        this.dir = Path.of(props.storageDir()).toAbsolutePath();
        this.keep = props.keepSelfies();
    }

    public Selfie parse(String base64) {
        String data = base64.trim();
        int comma = data.indexOf(',');
        if (data.startsWith("data:") && comma > 0) {
            data = data.substring(comma + 1);
        }
        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_selfie", "Selfie must be a base64 JPEG or PNG");
        }
        if (bytes.length < MIN_BYTES || bytes.length > MAX_BYTES) {
            throw ApiException.badRequest("invalid_selfie", "Selfie must be between 1 KB and 2 MB");
        }
        String ext = isJpeg(bytes) ? "jpg" : isPng(bytes) ? "png" : null;
        if (ext == null) {
            throw ApiException.badRequest("invalid_selfie", "Selfie must be a JPEG or PNG photo");
        }
        return new Selfie(bytes, Tokens.sha256Hex(bytes), ext);
    }

    /** Stores the photo for the manager. The public demo keeps only its hash (for the reuse check), never the photo. */
    public void save(Selfie selfie) {
        if (!keep) return;
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve(selfie.sha256() + "." + selfie.extension());
            if (!Files.exists(file)) {
                Files.write(file, selfie.bytes());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isJpeg(byte[] b) {
        return (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
    }

    private static boolean isPng(byte[] b) {
        return (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
    }
}
