package com.opsassistant.infrastructure.sftp;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Abstraction for local atomic temp-file writes and safe replacement so tests can deterministically
 * inject Windows NTFS lock/disk-full/atomic-move-unsupported conditions without modifying real filesystems.
 */
public interface LocalAtomicFileOps {
    void createDirectories(Path dir) throws IOException;

    OutputStream openNewTempFile(Path tempFile) throws IOException;

    boolean exists(Path path);

    boolean isRegularFile(Path path);

    long size(Path path) throws IOException;

    void deleteIfExists(Path path) throws IOException;

    void atomicReplace(Path source, Path target) throws IOException;

    void moveReplace(Path source, Path target) throws IOException;

    static LocalAtomicFileOps defaultOps() {
        return DefaultLocalAtomicFileOps.INSTANCE;
    }

    enum DefaultLocalAtomicFileOps implements LocalAtomicFileOps {
        INSTANCE;

        private static final int WINDOWS_LOCK_RETRIES = 3;
        private static final long WINDOWS_RETRY_SLEEP_MS = 50L;

        @Override
        public void createDirectories(Path dir) throws IOException {
            if (dir != null) {
                Files.createDirectories(dir);
            }
        }

        @Override
        public OutputStream openNewTempFile(Path tempFile) throws IOException {
            return Files.newOutputStream(tempFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }

        @Override
        public boolean exists(Path path) {
            return Files.exists(path);
        }

        @Override
        public boolean isRegularFile(Path path) {
            return Files.isRegularFile(path);
        }

        @Override
        public long size(Path path) throws IOException {
            return Files.size(path);
        }

        @Override
        public void deleteIfExists(Path path) throws IOException {
            if (path != null) {
                Files.deleteIfExists(path);
            }
        }

        @Override
        public void atomicReplace(Path source, Path target) throws IOException {
            IOException lastAccessErr = null;
            for (int attempt = 0; attempt < WINDOWS_LOCK_RETRIES; attempt++) {
                try {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    return;
                } catch (AtomicMoveNotSupportedException e) {
                    throw e;
                } catch (AccessDeniedException e) {
                    lastAccessErr = e;
                    sleepBriefly();
                }
            }
            if (lastAccessErr != null) {
                throw lastAccessErr;
            }
        }

        @Override
        public void moveReplace(Path source, Path target) throws IOException {
            IOException lastAccessErr = null;
            for (int attempt = 0; attempt < WINDOWS_LOCK_RETRIES; attempt++) {
                try {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                    return;
                } catch (AccessDeniedException e) {
                    lastAccessErr = e;
                    sleepBriefly();
                }
            }
            if (lastAccessErr != null) {
                throw lastAccessErr;
            }
        }

        private static void sleepBriefly() {
            try {
                Thread.sleep(WINDOWS_RETRY_SLEEP_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
