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
    // A real photo is at least 1 KB and we accept up to 2 MB
    static final int MIN_BYTES = 1_000;
    static final int MAX_BYTES = 2_000_000;

    // A checked photo: its bytes, its fingerprint, and "jpg" or "png"
    public record Selfie(byte[] bytes, String sha256, String extension) {}

    // The folder photos are saved in, and whether to save them at all
    private final Path dir;
    private final boolean keep;

    public SelfieStore(MvuzoProperties props) {
        this.dir = Path.of(props.storageDir()).toAbsolutePath();
        this.keep = props.keepSelfies();
    }

    // Read the photo the phone sent and check it really is a photo
    public Selfie parse(String base64) {
        String data = base64.trim();
        // Phones send "data:image/jpeg;base64,AAAA..."; keep only the part after the comma
        int comma = data.indexOf(',');
        if (data.startsWith("data:") && comma > 0) {
            data = data.substring(comma + 1);
        }
        // Turn the base64 text back into the photo's bytes
        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_selfie", "Selfie must be a base64 JPEG or PNG");
        }
        // Too small to be a photo, or too big to accept
        if (bytes.length < MIN_BYTES || bytes.length > MAX_BYTES) {
            throw ApiException.badRequest("invalid_selfie", "Selfie must be between 1 KB and 2 MB");
        }
        // Look at the first bytes to tell whether it's a JPEG or a PNG
        String ext = isJpeg(bytes) ? "jpg" : isPng(bytes) ? "png" : null;
        if (ext == null) {
            throw ApiException.badRequest("invalid_selfie", "Selfie must be a JPEG or PNG photo");
        }
        // Keep the photo together with its fingerprint
        return new Selfie(bytes, Tokens.sha256Hex(bytes), ext);
    }

    /** Stores the photo for the manager. The public demo keeps only its hash (for the reuse check), never the photo. */
    public void save(Selfie selfie) {
        // Saving switched off (the public website): do nothing
        if (!keep) return;
        try {
            // Make sure the folder exists
            Files.createDirectories(dir);
            // Name the file after its fingerprint, such as 3fa9....jpg
            Path file = dir.resolve(selfie.sha256() + "." + selfie.extension());
            // Write it only if we don't have it already
            if (!Files.exists(file)) {
                Files.write(file, selfie.bytes());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Every JPEG file starts with the bytes FF D8 FF
    private static boolean isJpeg(byte[] b) {
        return (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
    }

    // Every PNG file starts with the byte 89 followed by the letters P N G
    private static boolean isPng(byte[] b) {
        return (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
    }
}
