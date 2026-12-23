package com.opsassistant.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.opsassistant.application.AiProviderService;
import com.opsassistant.application.FileDownloadService;
import com.opsassistant.application.FileUploadService;
import com.opsassistant.application.KnowledgeBackupService;
import com.opsassistant.application.KnowledgeService;
import com.opsassistant.application.RagService;
import com.opsassistant.application.ServerConnectionService;
import com.opsassistant.application.ServerDirectoryDiscoveryService;
import com.opsassistant.application.ServerMetricsMonitorService;
import com.opsassistant.application.UpgradeTaskService;
import com.opsassistant.application.WallpaperService;
import com.opsassistant.infrastructure.ai.AiClient;
import com.opsassistant.infrastructure.ai.OpenAiCompatibleAiClient;
import com.opsassistant.infrastructure.browser.ChromeAppLauncher;
import com.opsassistant.infrastructure.persistence.AiProviderRepository;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.persistence.DatabaseManager;
import com.opsassistant.infrastructure.persistence.KnowledgeRepository;
import com.opsassistant.infrastructure.persistence.KnowledgeRevisionRepository;
import com.opsassistant.infrastructure.persistence.RagFeedbackRepository;
import com.opsassistant.infrastructure.persistence.ServerProfileRepository;
import com.opsassistant.infrastructure.persistence.UpgradeTaskRepository;
import com.opsassistant.infrastructure.persistence.UploadJobRepository;
import com.opsassistant.infrastructure.rag.ChineseKeywordScorer;
import com.opsassistant.infrastructure.rag.MarkdownChunker;
import com.opsassistant.infrastructure.security.LocalSecretVault;
import com.opsassistant.infrastructure.security.SessionSecretStore;
import com.opsassistant.infrastructure.sftp.MinaSftpGateway;

import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class AppContext {
    private final Path dataDir;
    private final DatabaseManager databaseManager;
    private final LocalSecretVault secretVault;
    private final SessionSecretStore secretStore;
    private final ObjectMapper objectMapper;
    private final ServerProfileRepository serverProfileRepository;
    private final AiProviderRepository aiProviderRepository;
    private final KnowledgeRepository knowledgeRepository;
    private final KnowledgeRevisionRepository knowledgeRevisionRepository;
    private final UpgradeTaskRepository upgradeTaskRepository;
    private final RagFeedbackRepository ragFeedbackRepository;
    private final AppSettingRepository appSettingRepository;
    private final UploadJobRepository uploadJobRepository;
    private final AiClient aiClient;
    private final ServerConnectionService serverConnectionService;
    private final ServerMetricsMonitorService serverMetricsMonitorService;
    private final FileUploadService fileUploadService;
    private final FileDownloadService fileDownloadService;
    private final AiProviderService aiProviderService;
    private final KnowledgeService knowledgeService;
    private final KnowledgeBackupService knowledgeBackupService;
    private final UpgradeTaskService upgradeTaskService;
    private final RagService ragService;
    private final ServerDirectoryDiscoveryService serverDirectoryDiscoveryService;
    private final WallpaperService wallpaperService;
    private final ChromeAppLauncher chromeAppLauncher;
    private final ExecutorService backgroundExecutor;

    public AppContext(Path dataDir) {
        this.dataDir = dataDir;
        this.objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        this.secretVault = new LocalSecretVault(dataDir.resolve("secrets.vault"), objectMapper);
        this.secretStore = new SessionSecretStore(secretVault);
        this.databaseManager = new DatabaseManager(AppPaths.resolveDatabaseFile(dataDir));
        this.databaseManager.initialize();

        this.serverProfileRepository = new ServerProfileRepository(databaseManager);
        this.aiProviderRepository = new AiProviderRepository(databaseManager, objectMapper);
        this.knowledgeRepository = new KnowledgeRepository(databaseManager, objectMapper);
        this.knowledgeRevisionRepository = new KnowledgeRevisionRepository(databaseManager, objectMapper);
        this.upgradeTaskRepository = new UpgradeTaskRepository(databaseManager, objectMapper);
        this.ragFeedbackRepository = new RagFeedbackRepository(databaseManager);
        this.appSettingRepository = new AppSettingRepository(databaseManager);
        this.uploadJobRepository = new UploadJobRepository(databaseManager);

        this.aiClient = new OpenAiCompatibleAiClient(objectMapper);
        this.serverConnectionService = new ServerConnectionService(
                serverProfileRepository, appSettingRepository, secretStore, MinaSftpGateway::new);
        this.serverMetricsMonitorService = new ServerMetricsMonitorService(serverConnectionService);
        this.fileUploadService = new FileUploadService(serverConnectionService, appSettingRepository, uploadJobRepository);
        this.fileDownloadService = new FileDownloadService(serverConnectionService);
        this.aiProviderService = new AiProviderService(
                aiProviderRepository, appSettingRepository, secretStore, aiClient);
        this.aiProviderService.ensureDefaultPresetsIfEmpty();

        MarkdownChunker chunker = new MarkdownChunker();
        this.knowledgeService = new KnowledgeService(
                knowledgeRepository, knowledgeRevisionRepository, aiProviderService, aiClient, chunker);
        this.knowledgeBackupService = new KnowledgeBackupService(
                databaseManager, knowledgeRepository, knowledgeRevisionRepository, appSettingRepository, chunker, objectMapper);
        this.upgradeTaskService = new UpgradeTaskService(
                upgradeTaskRepository, knowledgeRepository, knowledgeService, uploadJobRepository);
        this.ragService = new RagService(
                knowledgeRepository, ragFeedbackRepository, aiProviderService, aiClient, new ChineseKeywordScorer());
        this.serverDirectoryDiscoveryService = new ServerDirectoryDiscoveryService(
                serverConnectionService, aiProviderService, aiClient, knowledgeService);
        this.wallpaperService = new WallpaperService(appSettingRepository, objectMapper, dataDir);
        this.chromeAppLauncher = new ChromeAppLauncher();

        this.backgroundExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "app-bg-worker");
            t.setDaemon(true);
            return t;
        });
    }

    public Path getDataDir() { return dataDir; }
    public DatabaseManager getDatabaseManager() { return databaseManager; }
    public AppSettingRepository getAppSettingRepository() { return appSettingRepository; }
    public UploadJobRepository getUploadJobRepository() { return uploadJobRepository; }
    public LocalSecretVault getSecretVault() { return secretVault; }
    public SessionSecretStore getSecretStore() { return secretStore; }
    public ServerConnectionService getServerConnectionService() { return serverConnectionService; }
    public ServerMetricsMonitorService getServerMetricsMonitorService() { return serverMetricsMonitorService; }
    public FileUploadService getFileUploadService() { return fileUploadService; }
    public FileDownloadService getFileDownloadService() { return fileDownloadService; }
    public AiProviderService getAiProviderService() { return aiProviderService; }
    public KnowledgeService getKnowledgeService() { return knowledgeService; }
    public KnowledgeBackupService getKnowledgeBackupService() { return knowledgeBackupService; }
    public UpgradeTaskService getUpgradeTaskService() { return upgradeTaskService; }
    public RagService getRagService() { return ragService; }
    public RagFeedbackRepository getRagFeedbackRepository() { return ragFeedbackRepository; }
    public ServerDirectoryDiscoveryService getServerDirectoryDiscoveryService() { return serverDirectoryDiscoveryService; }
    public WallpaperService getWallpaperService() { return wallpaperService; }
    public ChromeAppLauncher getChromeAppLauncher() { return chromeAppLauncher; }
    public ExecutorService getBackgroundExecutor() { return backgroundExecutor; }

    public void wipeAllLocalData() {
        fileUploadService.cancelAll();
        fileDownloadService.cancelAll();
        serverConnectionService.disconnect();
        secretStore.clearAndWipeVault();
        databaseManager.wipeAllData();
        aiProviderService.ensureDefaultPresetsIfEmpty();
    }

    public void shutdown() {
        serverMetricsMonitorService.shutdown();
        fileUploadService.shutdown();
        fileDownloadService.shutdown();
        serverConnectionService.shutdown();
        secretStore.clearAll();
        backgroundExecutor.shutdownNow();
    }
}
