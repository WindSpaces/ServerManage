package com.opsassistant.infrastructure.sftp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local SHA-256 computation and fixed read-only remote checksum command template builder.
 * Remote hash commands are strictly application-hardcoded with POSIX single-quote escaping
 * and NEVER derived from AI output.
 */
public final class LocalDigestUtil {
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final Pattern HEX64_PATTERN = Pattern.compile("(?m)^\\s*([0-9a-fA-F]{64})(?:\\s|$)");

    private LocalDigestUtil() {}

    public static String sha256Hex(Path localFile, AtomicBoolean cancelFlag) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", e);
        }
        byte[] buf = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(localFile)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if ((cancelFlag != null && cancelFlag.get()) || Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("校验计算已取消");
                }
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public static String toLowerHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        return HexFormat.of().formatHex(bytes).toLowerCase(Locale.ROOT);
    }

    /**
     * Escapes a remote POSIX path safely inside single quotes so shell metacharacters cannot execute.
     */
    public static String posixSingleQuote(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            throw new IllegalArgumentException("Remote path must not be blank");
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Remote path contains NUL character");
        }
        return "'" + rawPath.replace("'", "'\\''") + "'";
    }

    /**
     * Fixed read-only remote SHA-256 command template for verified temp files only.
     */
    public static String buildReadOnlySha256Command(String remoteTempPath) {
        String quoted = posixSingleQuote(remoteTempPath);
        return "if command -v sha256sum >/dev/null 2>&1; then sha256sum -- " + quoted
                + "; elif command -v shasum >/dev/null 2>&1; then shasum -a 256 -- " + quoted
                + "; elif command -v openssl >/dev/null 2>&1; then openssl dgst -sha256 -r " + quoted
                + "; fi";
    }

    public static Optional<String> parseHexSha256FromOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return Optional.empty();
        }
        Matcher m = HEX64_PATTERN.matcher(stdout);
        if (m.find()) {
            return Optional.of(m.group(1).toLowerCase(Locale.ROOT));
        }
        return Optional.empty();
    }
}
