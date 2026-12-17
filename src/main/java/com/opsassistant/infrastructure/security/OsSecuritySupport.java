package com.opsassistant.infrastructure.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * OS-level protection utilities:
 * 1) Windows DPAPI (CurrentUser scope) via stdin/stdout (never passing key bytes on command line).
 * 2) Strict current-user-only file permissions (Windows NTFS ACL / POSIX 0600).
 */
public final class OsSecuritySupport {
    private static final Logger log = LoggerFactory.getLogger(OsSecuritySupport.class);
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static final String DPAPI_PROTECT_SCRIPT =
            "Add-Type -AssemblyName System.Security; "
            + "$in=[Console]::In.ReadToEnd().Trim(); "
            + "$raw=[Convert]::FromBase64String($in); "
            + "$ent=[Text.Encoding]::UTF8.GetBytes('OpsKnowledgeSftp-Vault-v2'); "
            + "$enc=[Security.Cryptography.ProtectedData]::Protect($raw,$ent,'CurrentUser'); "
            + "[Console]::Out.Write([Convert]::ToBase64String($enc))";

    private static final String DPAPI_UNPROTECT_SCRIPT =
            "Add-Type -AssemblyName System.Security; "
            + "$in=[Console]::In.ReadToEnd().Trim(); "
            + "$enc=[Convert]::FromBase64String($in); "
            + "$ent=[Text.Encoding]::UTF8.GetBytes('OpsKnowledgeSftp-Vault-v2'); "
            + "$raw=[Security.Cryptography.ProtectedData]::Unprotect($enc,$ent,'CurrentUser'); "
            + "[Console]::Out.Write([Convert]::ToBase64String($raw))";

    private OsSecuritySupport() {}

    public static boolean isWindows() {
        return IS_WINDOWS;
    }

    /**
     * Seals bytes with Windows DPAPI (CurrentUser scope). Returns null if unavailable.
     */
    public static byte[] dpapiProtect(byte[] plainBytes) {
        if (!IS_WINDOWS || plainBytes == null || plainBytes.length == 0) {
            return null;
        }
        return runDpapiScript(DPAPI_PROTECT_SCRIPT, plainBytes);
    }

    /**
     * Unseals Windows DPAPI (CurrentUser scope) bytes. Returns null if unavailable or decryption fails.
     */
    public static byte[] dpapiUnprotect(byte[] protectedBytes) {
        if (!IS_WINDOWS || protectedBytes == null || protectedBytes.length == 0) {
            return null;
        }
        return runDpapiScript(DPAPI_UNPROTECT_SCRIPT, protectedBytes);
    }

    /**
     * Restricts file access permissions to the current OS user only (NTFS ACL on Windows, 0600 on POSIX).
     */
    public static void restrictToCurrentUser(Path file) {
        if (file == null || !Files.exists(file)) return;
        try {
            AclFileAttributeView aclView = Files.getFileAttributeView(file, AclFileAttributeView.class);
            if (aclView != null) {
                UserPrincipal owner = aclView.getOwner();
                if (owner != null) {
                    AclEntry ownerAllow = AclEntry.newBuilder()
                            .setType(AclEntryType.ALLOW)
                            .setPrincipal(owner)
                            .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                            .build();
                    aclView.setAcl(List.of(ownerAllow));
                    return;
                }
            }
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException ignored) {
            // Filesystem does not support ACL/POSIX
        } catch (Exception e) {
            log.debug("Could not tighten permissions on {}: {}", file.getFileName(), e.getMessage());
        }
    }

    private static byte[] runDpapiScript(String script, byte[] inputBytes) {
        Process process = null;
        try {
            process = new ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-Command", script
            ).redirectErrorStream(false).start();

            String encodedIn = Base64.getEncoder().encodeToString(inputBytes);
            try (OutputStream os = process.getOutputStream()) {
                os.write(encodedIn.getBytes(StandardCharsets.US_ASCII));
                os.flush();
            }

            StringBuilder stdout = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stdout.append(line.trim());
                }
            }

            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("Windows DPAPI helper timed out");
                return null;
            }
            if (process.exitValue() != 0 || stdout.isEmpty()) {
                return null;
            }
            return Base64.getDecoder().decode(stdout.toString());
        } catch (Exception e) {
            log.debug("Windows DPAPI call unavailable: {}", e.getMessage());
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
