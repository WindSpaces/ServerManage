package com.opsassistant.infrastructure.sftp;

import com.opsassistant.domain.transfer.DirectoryUploadPlan;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Safely scans a local directory tree for recursive SFTP upload:
 * - Strictly NEVER follows symbolic links (Files.walkFileTree without FOLLOW_LINKS + explicit isSymbolicLink guard).
 * - Applies configurable exclusion rules (.git, node_modules, __pycache__, *.log, etc.).
 * - Normalizes relative paths into POSIX remote paths and blocks ".." or absolute path escapes.
 */
public final class DirectoryUploadPlanner {
    private DirectoryUploadPlanner() {}

    public static DirectoryUploadPlan plan(Path localRootDir,
                                           String remoteBaseDir,
                                           List<String> exclusionRules) throws IOException {
        if (localRootDir == null) {
            throw new IllegalArgumentException("本地目录不能为空。");
        }
        Path normalizedRoot = localRootDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalizedRoot)) {
            throw new IllegalArgumentException("出于安全原因，不支持直接上传符号链接目录：" + normalizedRoot);
        }
        if (!Files.exists(normalizedRoot) || !Files.isDirectory(normalizedRoot)) {
            throw new IllegalArgumentException("本地目录不存在或不是文件夹：" + normalizedRoot);
        }

        String rootFolderName = normalizedRoot.getFileName() == null ? "" : normalizedRoot.getFileName().toString();
        validatePathSegment(rootFolderName);

        String cleanRemoteBase = normalizeRemoteDir(remoteBaseDir);
        String remoteTargetRoot = joinRemote(cleanRemoteBase, rootFolderName);

        DirectoryExclusionMatcher matcher = new DirectoryExclusionMatcher(exclusionRules);
        Set<String> dirsToCreate = new LinkedHashSet<>();
        dirsToCreate.add(remoteTargetRoot);

        List<DirectoryUploadPlan.PlannedFile> plannedFiles = new ArrayList<>();
        AtomicLong totalBytes = new AtomicLong(0L);
        AtomicInteger excludedCount = new AtomicInteger(0);
        AtomicInteger skippedSymlinks = new AtomicInteger(0);

        // Strictly EnumSet.noneOf(FileVisitOption.class) -> NEVER follow symbolic links!
        Files.walkFileTree(normalizedRoot, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (dir.equals(normalizedRoot)) {
                            return FileVisitResult.CONTINUE;
                        }
                        if (Files.isSymbolicLink(dir) || (attrs != null && attrs.isSymbolicLink())) {
                            skippedSymlinks.incrementAndGet();
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        Path rel = normalizedRoot.relativize(dir);
                        String relPosix = toValidatedRelativePosix(rel);
                        String dirName = dir.getFileName().toString();
                        if (matcher.isExcluded(dirName, relPosix)) {
                            excludedCount.incrementAndGet();
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        String remoteDirPath = resolveSafeRemoteSubPath(remoteTargetRoot, relPosix);
                        dirsToCreate.add(remoteDirPath);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (Files.isSymbolicLink(file) || (attrs != null && attrs.isSymbolicLink())) {
                            skippedSymlinks.incrementAndGet();
                            return FileVisitResult.CONTINUE;
                        }
                        if (attrs != null && !attrs.isRegularFile()) {
                            excludedCount.incrementAndGet();
                            return FileVisitResult.CONTINUE;
                        }
                        Path rel = normalizedRoot.relativize(file);
                        String relPosix = toValidatedRelativePosix(rel);
                        String fileName = file.getFileName().toString();
                        if (matcher.isExcluded(fileName, relPosix)) {
                            excludedCount.incrementAndGet();
                            return FileVisitResult.CONTINUE;
                        }
                        String remoteFullPath = resolveSafeRemoteSubPath(remoteTargetRoot, relPosix);
                        String remoteDir = RemoteTempBackupNaming.parentRemoteDir(remoteFullPath);
                        long size = attrs != null ? Math.max(0L, attrs.size()) : 0L;
                        totalBytes.addAndGet(size);
                        plannedFiles.add(new DirectoryUploadPlan.PlannedFile(
                                file, relPosix, remoteDir, fileName, size));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        if (Files.isSymbolicLink(file)) {
                            skippedSymlinks.incrementAndGet();
                            return FileVisitResult.CONTINUE;
                        }
                        excludedCount.incrementAndGet();
                        return FileVisitResult.CONTINUE;
                    }
                });

        return new DirectoryUploadPlan(
                normalizedRoot,
                cleanRemoteBase,
                remoteTargetRoot,
                new ArrayList<>(dirsToCreate),
                plannedFiles,
                totalBytes.get(),
                excludedCount.get(),
                skippedSymlinks.get(),
                matcher.getRules()
        );
    }

    /**
     * Validates a relative POSIX path and joins it safely under remoteRootDir, rejecting any ".."
     * or absolute-path escape attempts.
     */
    public static String resolveSafeRemoteSubPath(String remoteRootDir, String relativePosixPath) {
        String root = normalizeRemoteDir(remoteRootDir);
        if (relativePosixPath == null || relativePosixPath.isBlank()) {
            throw new IllegalArgumentException("相对路径不能为空。");
        }
        String raw = relativePosixPath.replace('\\', '/');
        if (raw.startsWith("/") || raw.contains(":")) {
            throw new SecurityException("禁止绝对路径或盘符路径逃逸目标目录：" + relativePosixPath);
        }
        String[] segments = raw.split("/");
        StringBuilder acc = new StringBuilder(root);
        for (String seg : segments) {
            validatePathSegment(seg);
            if (!"/".equals(acc.toString())) {
                acc.append('/');
            }
            acc.append(seg);
        }
        String resolved = acc.toString();
        String expectedPrefix = "/".equals(root) ? "/" : root + "/";
        if (!resolved.startsWith(expectedPrefix)) {
            throw new SecurityException("路径越界：目标路径逃逸了允许的远程根目录：" + resolved);
        }
        return resolved;
    }

    private static String toValidatedRelativePosix(Path relativePath) {
        if (relativePath == null || relativePath.isAbsolute()) {
            throw new SecurityException("检测到非法绝对路径：" + relativePath);
        }
        StringBuilder sb = new StringBuilder();
        for (Path part : relativePath) {
            String seg = part.toString();
            validatePathSegment(seg);
            if (!sb.isEmpty()) {
                sb.append('/');
            }
            sb.append(seg);
        }
        if (sb.isEmpty()) {
            throw new SecurityException("空相对路径");
        }
        return sb.toString();
    }

    public static void validatePathSegment(String segment) {
        if (segment == null || segment.isBlank()
                || ".".equals(segment) || "..".equals(segment)
                || segment.contains("/") || segment.contains("\\")
                || segment.indexOf('\0') >= 0 || segment.contains(":")) {
            throw new SecurityException("检测到非法路径段（阻止路径逃逸）：" + segment);
        }
    }

    public static String normalizeRemoteDir(String raw) {
        if (raw == null || raw.isBlank()) return "/";
        String p = raw.trim().replace('\\', '/');
        if (!p.startsWith("/")) p = "/" + p;
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static String joinRemote(String dir, String child) {
        return "/".equals(dir) ? "/" + child : dir + "/" + child;
    }
}
