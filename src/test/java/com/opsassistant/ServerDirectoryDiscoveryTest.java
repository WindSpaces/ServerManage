package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.ServerDirectoryDiscoveryService;
import com.opsassistant.domain.ai.AiProviderProfile;
import com.opsassistant.domain.ai.AiProviderType;
import com.opsassistant.domain.ai.RagAnswer;
import com.opsassistant.domain.ai.RagQueryRequest;
import com.opsassistant.domain.ai.RagSearchMode;
import com.opsassistant.domain.knowledge.KnowledgeEntry;
import com.opsassistant.domain.knowledge.KnowledgeSource;
import com.opsassistant.domain.knowledge.KnowledgeStatus;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.support.EmbeddedSshdLifecycle;
import com.sun.net.httpserver.HttpServer;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ServerDirectoryDiscoveryTest {

    @TempDir
    Path tempDir;

    private SshServer sshServer;
    private HttpServer mockAiServer;
    private AppContext ctx;
    private Path sftpRoot;
    private final AtomicReference<String> capturedAiPrompt = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        sftpRoot = tempDir.resolve("sftp-root");
        Files.createDirectories(sftpRoot.resolve("opt/order-service/releases"));
        Files.createDirectories(sftpRoot.resolve("opt/order-service/config"));
        Files.createDirectories(sftpRoot.resolve("opt/order-service/logs"));
        Files.createDirectories(sftpRoot.resolve("proc/1"));
        Files.writeString(sftpRoot.resolve("opt/order-service/releases/app-2.4.0.jar"), "jar-data", StandardCharsets.UTF_8);
        Files.writeString(sftpRoot.resolve("opt/order-service/config/application.yml"), "secret: MUST_NOT_BE_READ", StandardCharsets.UTF_8);
        Files.writeString(sftpRoot.resolve("opt/order-service/logs/app.log"), "started", StandardCharsets.UTF_8);
        Files.writeString(sftpRoot.resolve("proc/1/status"), "should-be-skipped", StandardCharsets.UTF_8);

        sshServer = SshServer.setUpDefaultServer();
        sshServer.setHost("127.0.0.1");
        sshServer.setPort(0);
        sshServer.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve("hostkey.ser")));
        sshServer.setPasswordAuthenticator((u, p, s) -> "deploy".equals(u) && "pass123".equals(p));
        sshServer.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        sshServer.setFileSystemFactory(new VirtualFileSystemFactory(sftpRoot));
        sshServer.start();

        mockAiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockAiServer.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedAiPrompt.set(reqBody);
            String reply;
            if (reqBody.contains("<knowledge_chunk")) {
                reply = "## 1. 简短结论\\n根据本机手册 [REF-1]，order-service 的配置位于 /opt/order-service/config，日志位于 /opt/order-service/logs。";
            } else {
                reply = "## 1. 服务器与扫描概览\\n服务器 gcp-prod-01 部署了 order-service。\\n\\n"
                        + "## 2. 核心目录作用说明\\n"
                        + "| 目录路径 | 主要作用 | 关键特征文件 |\\n| --- | --- | --- |\\n"
                        + "| /opt/order-service/releases | 应用发布包存放目录 | app-2.4.0.jar |\\n"
                        + "| /opt/order-service/config | 订单服务配置文件目录 | application.yml |\\n"
                        + "| /opt/order-service/logs | 运行日志目录 | app.log |";
            }
            byte[] bytes = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + reply + "\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockAiServer.start();

        ctx = new AppContext(tempDir.resolve("app-data"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) ctx.shutdown();
        EmbeddedSshdLifecycle.stopGracefully(sshServer);
        if (mockAiServer != null) mockAiServer.stop(0);
    }

    @Test
    void scansConnectedServerOrganizesDirectoryPurposesSavesWithServerTagAndEnablesRagQuery() {
        // Connect to embedded SFTP server
        ServerProfile server = new ServerProfile();
        server.setName("gcp-prod-01");
        server.setHost("127.0.0.1");
        server.setPort(sshServer.getPort());
        server.setUsername("deploy");
        server.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(server);
        ctx.getServerConnectionService().connect(server, "pass123", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });

        // Configure mock chat AI (disable embedding so test runs cleanly in keyword mode)
        String aiUrl = "http://127.0.0.1:" + mockAiServer.getAddress().getPort() + "/v1";
        AiProviderProfile ai = ctx.getAiProviderService().createPreset(AiProviderType.DEEPSEEK);
        ai.setChatBaseUrl(aiUrl);
        ai.setChatModel("deepseek-chat");
        ai.setEmbeddingEnabled(false);
        ctx.getAiProviderService().saveProvider(ai, "test-key");
        ctx.getAiProviderService().setActiveChatProvider(ai.getId());
        ctx.getAiProviderService().setActiveEmbeddingProvider(null);

        // Execute scan + organize + auto-save (depth 4 reaches /opt/order-service/releases/app-2.4.0.jar)
        var req = new ServerDirectoryDiscoveryService.ScanRequest("/", 4, 30, 200, "服务器目录总览", true);
        var result = ctx.getServerDirectoryDiscoveryService().scanAndOrganize(req, new AtomicBoolean(false), msg -> {});

        // 1. Verify SFTP tree captured real directories, skipped /proc, and NEVER read file contents
        String tree = result.snapshot().directoryTreeText();
        assertTrue(tree.contains("order-service/"));
        assertTrue(tree.contains("app-2.4.0.jar"));
        assertTrue(tree.contains("application.yml"));
        assertFalse(tree.contains("should-be-skipped"));
        assertFalse(capturedAiPrompt.get().contains("MUST_NOT_BE_READ"), "Must NEVER read or send file contents to AI");

        // 2. Verify saved into knowledge base with the exact server tag
        assertTrue(result.savedToKnowledgeBase());
        assertNotNull(result.savedEntry());
        assertEquals(List.of("gcp-prod-01"), result.savedEntry().getServerTags());
        assertEquals(KnowledgeStatus.DRAFT, result.savedEntry().getStatus());
        assertEquals(KnowledgeSource.AI_REFINED, result.savedEntry().getSource());
        assertTrue(result.chunkCount() >= 2);

        // 3. P0-3 contract: DRAFT created by server discovery must NOT be returned as verified knowledge by default
        RagAnswer defaultQuery = ctx.getRagService().ask(new RagQueryRequest(
                "order-service 的配置文件和日志在哪个目录？",
                null,
                "gcp-prod-01",
                null,
                false
        ));
        assertEquals(RagSearchMode.NO_KNOWLEDGE, defaultQuery.searchMode());
        assertFalse(defaultQuery.verifiedKnowledgeUsed(), "Auto-scanned DRAFT must NEVER be treated as verified by default");
        assertTrue(defaultQuery.citations().isEmpty());
        assertFalse(defaultQuery.hiddenDraftCandidates().isEmpty(), "Should inform user about matching hidden draft");
        assertEquals(result.savedEntry().getId(), defaultQuery.hiddenDraftCandidates().get(0).entryId());

        // 4. Explicit opt-in includeDrafts=true can reference the draft, but verifiedKnowledgeUsed MUST remain false
        RagAnswer draftOptIn = ctx.getRagService().ask(new RagQueryRequest(
                "order-service 的配置文件和日志在哪个目录？",
                null,
                "gcp-prod-01",
                null,
                false,
                true,
                false
        ));
        assertFalse(draftOptIn.citations().isEmpty());
        assertEquals(result.savedEntry().getId(), draftOptIn.citations().get(0).entryId());
        assertFalse(draftOptIn.verifiedKnowledgeUsed(), "Answer based on DRAFT must NEVER claim verifiedKnowledgeUsed=true");
        assertTrue(draftOptIn.includesDraftKnowledge());

        // 5. After manual verification (DRAFT -> VERIFIED), default RAG returns verifiedKnowledgeUsed=true
        KnowledgeEntry verifiedEntry = result.savedEntry();
        verifiedEntry.setStatus(KnowledgeStatus.VERIFIED);
        ctx.getKnowledgeService().saveEntry(verifiedEntry);

        RagAnswer afterVerify = ctx.getRagService().ask(new RagQueryRequest(
                "order-service 的配置文件和日志在哪个目录？",
                null,
                "gcp-prod-01",
                null,
                false
        ));
        assertTrue(afterVerify.verifiedKnowledgeUsed());
        assertFalse(afterVerify.citations().isEmpty());
        assertEquals(verifiedEntry.getId(), afterVerify.citations().get(0).entryId());
    }
}
