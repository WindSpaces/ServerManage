package com.opsassistant.domain.transfer;

import java.nio.file.Path;
import java.util.List;

public record DirectoryUploadPlan(
        Path localSourceDir,
        String remoteBaseDir,
        String remoteTargetRootDir,
        List<String> remoteDirectoriesToCreate,
        List<PlannedFile> files,
        long totalBytes,
        int excludedItemsCount,
        int skippedSymlinksCount,
        List<String> exclusionRules
) {
    public record PlannedFile(
            Path localFile,
            String relativePosixPath,
            String remoteDirectory,
            String fileName,
            long sizeBytes
    ) {
        public String remoteFullPath() {
            return "/".equals(remoteDirectory)
                    ? "/" + fileName
                    : (remoteDirectory.endsWith("/") ? remoteDirectory + fileName : remoteDirectory + "/" + fileName);
        }
    }

    public DirectoryUploadPlan {
        remoteDirectoriesToCreate = remoteDirectoriesToCreate == null ? List.of() : List.copyOf(remoteDirectoriesToCreate);
        files = files == null ? List.of() : List.copyOf(files);
        exclusionRules = exclusionRules == null ? List.of() : List.copyOf(exclusionRules);
    }

    public int directoryCount() {
        return remoteDirectoriesToCreate.size();
    }

    public int fileCount() {
        return files.size();
    }
}
