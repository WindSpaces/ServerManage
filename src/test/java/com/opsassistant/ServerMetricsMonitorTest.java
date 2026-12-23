package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.application.ServerMetricsMonitorService;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.ServerMetricsSnapshot;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.LinuxServerMetricsParser;
import com.opsassistant.support.EmbeddedSshdLifecycle;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ServerMetricsMonitorTest {

    @TempDir
    Path tempDir;

    private SshServer sshServer;
    private AppContext ctx;

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) ctx.shutdown();
        EmbeddedSshdLifecycle.stopGracefully(sshServer);
    }

    @Test
    void parserComputesCpuMemoryDiskNetworkAndLegacyFallbackAccurately() {
        String sample1 = """
                ===HOST===
                HOST:prod-web-01
                KERNEL:Linux 6.1.0-18-amd64
                ===CPU===
                cpu  1000 100 400 8000 500 0 0 0 50 0
                CORES:4
                ===LOAD===
                0.42 0.38 0.31 2/245 12345
                ===UPTIME===
                90061.50 350000.00
                ===MEM===
                MemTotal:       8388608 kB
                MemFree:        1048576 kB
                MemAvailable:   3145728 kB
                Buffers:         262144 kB
                Cached:         1572864 kB
                SwapTotal:      2097152 kB
                SwapFree:       1572864 kB
                ===DISK===
                /dev/sda1 52428800 20971520 31457280 40% /
                ===NET===
                IFACE:ens4
                SPEED:1000
                Inter-|   Receive                                                |  Transmit
                 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                    lo: 99999999     100    0    0    0     0          0         0 99999999     100    0    0    0     0       0          0
               docker0: 55555555     100    0    0    0     0          0         0 55555555     100    0    0    0     0       0          0
                  ens4: 10000000    1000    0    0    0     0          0         0  5000000     800    0    0    0     0       0          0
                """;

        // Second sample 2.0 seconds later:
        // CPU delta: user +200, sys +50, idle +700, iowait +50 => deltaTotal=1000, deltaIdle=750 => 25.0%
        // Net delta on eth0: rx +204800 B in 2s = 102400 B/s (100 KB/s), tx +102400 B in 2s = 51200 B/s (50 KB/s)
        // Legacy /proc/meminfo without MemAvailable: avail = 1048576 + 262144 + 1572864 + 262144 = 3145728 kB
        String sample2 = """
                ===HOST===
                HOST:prod-web-01
                KERNEL:Linux 6.1.0-18-amd64
                ===CPU===
                cpu  1200 100 450 8700 550 0 0 0 60 0
                CORES:4
                ===LOAD===
                0.85 0.50 0.35 3/250 12399
                ===UPTIME===
                90063.50 350006.00
                ===MEM===
                MemTotal:       8388608 kB
                MemFree:        1048576 kB
                Buffers:         262144 kB
                Cached:         1572864 kB
                SReclaimable:    262144 kB
                SwapTotal:      2097152 kB
                SwapFree:       1572864 kB
                ===DISK===
                /dev/sda1 52428800 20971520 31457280 40% /
                ===NET===
                IFACE:ens4
                SPEED:1000
                Inter-|   Receive                                                |  Transmit
                 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                    lo: 999999999    200    0    0    0     0          0         0 999999999    200    0    0    0     0       0          0
               docker0: 888888888    200    0    0    0     0          0         0 888888888    200    0    0    0     0       0          0
                  ens4: 10204800    1200    0    0    0     0          0         0  5102400     900    0    0    0     0       0          0
                """;

        long t1 = 1_000_000_000L;
        long t2 = 3_000_000_000L; // +2.0 seconds
        LinuxServerMetricsParser.ParseResult r1 = LinuxServerMetricsParser.parse(sample1, null, t1, Instant.now());
        ServerMetricsSnapshot s1 = r1.snapshot();
        assertEquals("prod-web-01", s1.hostname());
        assertEquals("Linux 6.1.0-18-amd64", s1.kernel());
        assertEquals(4, s1.cpuCores());
        assertFalse(s1.hasCpuPercent(), "First sample has no delta CPU yet");
        assertFalse(s1.hasNetworkRate(), "First sample has no delta network rate yet");
        assertEquals(0.42, s1.load1(), 0.001);
        assertEquals(62.5, s1.memUsagePercent(), 0.01);
        assertEquals(40.0, s1.diskUsagePercent(), 0.01);
        assertEquals(90061L, s1.uptimeSeconds());
        assertEquals("1天 1小时 1分", ServerMetricsSnapshot.formatUptime(s1.uptimeSeconds()));

        LinuxServerMetricsParser.ParseResult r2 = LinuxServerMetricsParser.parse(sample2, r1.nextState(), t2, Instant.now());
        ServerMetricsSnapshot s2 = r2.snapshot();
        assertTrue(s2.hasCpuPercent());
        assertEquals(25.0, s2.cpuUsagePercent(), 0.01);
        assertEquals(62.5, s2.memUsagePercent(), 0.01, "Legacy MemInfo fallback should match MemAvailable");
        assertTrue(s2.hasNetworkRate());
        assertEquals(102400.0, s2.netRxBytesPerSec(), 1.0);
        assertEquals(51200.0, s2.netTxBytesPerSec(), 1.0);
        assertEquals("100.0 KB/s", ServerMetricsSnapshot.formatRate(s2.netRxBytesPerSec()));
        assertEquals("819.2 Kbps", ServerMetricsSnapshot.formatBandwidth(s2.netRxBytesPerSec()));
        assertEquals("10.00 Mbps", ServerMetricsSnapshot.formatBandwidth(1_250_000.0));
        assertEquals("ens4", s2.netInterface());
        assertEquals(1000, s2.netLinkSpeedMbps());
        assertEquals("1 Gbps", ServerMetricsSnapshot.formatLinkSpeed(s2.netLinkSpeedMbps()));
        assertEquals(204800L, s2.netSessionRxBytes());
        assertEquals(102400L, s2.netSessionTxBytes());
        assertTrue(s2.bandwidthUtilizationPercent() > 0.0 && s2.bandwidthUtilizationPercent() < 1.0);
        assertEquals("8.00 GB", ServerMetricsSnapshot.formatBytes(s2.memTotalBytes()));
    }

    @Test
    void monitorServicePollsOverSshExecOnConnectAndStopsOnDisconnect() throws Exception {
        Path sftpRoot = tempDir.resolve("sftp-root");
        Files.createDirectories(sftpRoot);
        Path keyFile = tempDir.resolve("hostkey.ser");

        AtomicInteger probeCalls = new AtomicInteger(0);
        sshServer = SshServer.setUpDefaultServer();
        sshServer.setHost("127.0.0.1");
        sshServer.setPort(0);
        sshServer.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(keyFile));
        sshServer.setPasswordAuthenticator((u, p, s) -> "ops".equals(u) && "secret".equals(p));
        sshServer.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        sshServer.setFileSystemFactory(new VirtualFileSystemFactory(sftpRoot));
        sshServer.setCommandFactory((channel, command) -> new MockMetricsExecCommand(probeCalls));
        sshServer.start();

        ctx = new AppContext(tempDir.resolve("app-data"));
        ServerProfile profile = new ServerProfile();
        profile.setName("metrics-srv");
        profile.setHost("127.0.0.1");
        profile.setPort(sshServer.getPort());
        profile.setUsername("ops");
        profile.setAuthType(AuthType.PASSWORD);
        ctx.getServerConnectionService().saveProfile(profile);

        CountDownLatch liveCpuLatch = new CountDownLatch(1);
        AtomicReference<ServerMetricsMonitorService.MetricsUpdate> latestLiveUpdate = new AtomicReference<>();
        ctx.getServerMetricsMonitorService().addListener(update -> {
            if (update.connected() && update.snapshot() != null && update.snapshot().hasCpuPercent()) {
                latestLiveUpdate.set(update);
                liveCpuLatch.countDown();
            }
        });

        ctx.getServerConnectionService().connect(profile, "secret", null, new HostKeyPromptCallback() {
            @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
            @Override public void onHostKeyMismatch(HostKeyInfo info) {}
            @Override public void onHostKeyAccepted(HostKeyInfo info) {}
        });

        assertTrue(liveCpuLatch.await(8, TimeUnit.SECONDS),
                "Monitor should automatically collect baseline + delta sample after connect");
        ServerMetricsMonitorService.MetricsUpdate liveUpdate = latestLiveUpdate.get();
        ServerMetricsSnapshot snap = liveUpdate.snapshot();
        assertNotNull(snap);
        assertEquals("mock-linux", snap.hostname());
        assertEquals("eth0", snap.netInterface());
        assertTrue(snap.cpuUsagePercent() > 29.0 && snap.cpuUsagePercent() < 31.0,
                "Expected ~30% CPU usage, got " + snap.cpuUsagePercent());
        assertEquals(50.0, snap.memUsagePercent(), 0.1);
        assertTrue(snap.hasNetworkRate());
        assertFalse(liveUpdate.bandwidthHistory().isEmpty(), "Bandwidth sparkline history should be recorded");
        assertTrue(snap.netSessionRxBytes() > 0, "Cumulative session RX bytes should be tracked");

        // Disconnect clears cached snapshot, history, and stops polling
        ctx.getServerConnectionService().disconnect();
        ServerMetricsMonitorService.MetricsUpdate afterDisconnect = ctx.getServerMetricsMonitorService().currentUpdate();
        assertFalse(afterDisconnect.connected());
        assertNull(afterDisconnect.snapshot());
        assertTrue(afterDisconnect.bandwidthHistory().isEmpty());
    }

    private static final class MockMetricsExecCommand implements Command {
        private final AtomicInteger counter;
        private OutputStream out;
        private ExitCallback exitCallback;

        MockMetricsExecCommand(AtomicInteger counter) {
            this.counter = counter;
        }

        @Override public void setInputStream(InputStream in) {}
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) {}
        @Override public void setExitCallback(ExitCallback callback) { this.exitCallback = callback; }

        @Override
        public void start(ChannelSession channel, Environment env) {
            int n = counter.incrementAndGet();
            long user = 1000L + (n - 1) * 300L;
            long idle = 9000L + (n - 1) * 700L; // 300 busy / 1000 total => 30.0%
            long rx = 1_000_000L + (n - 1) * 512_000L;
            long tx = 500_000L + (n - 1) * 128_000L;
            String payload = "===HOST===\n"
                    + "HOST:mock-linux\n"
                    + "KERNEL:Linux 6.6.0\n"
                    + "===CPU===\n"
                    + "cpu  " + user + " 0 0 " + idle + " 0 0 0 0\n"
                    + "CORES:8\n"
                    + "===LOAD===\n"
                    + "1.20 0.90 0.75 1/120 999\n"
                    + "===UPTIME===\n"
                    + "7200.00 50000.00\n"
                    + "===MEM===\n"
                    + "MemTotal:       16777216 kB\n"
                    + "MemAvailable:    8388608 kB\n"
                    + "SwapTotal:       4194304 kB\n"
                    + "SwapFree:        4194304 kB\n"
                    + "===DISK===\n"
                    + "/dev/vda1 104857600 52428800 52428800 50% /\n"
                    + "===NET===\n"
                    + "IFACE:eth0\n"
                    + "SPEED:1000\n"
                    + "  eth0: " + rx + " 100 0 0 0 0 0 0 " + tx + " 100 0 0 0 0 0 0\n";
            try {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception ignored) {
            } finally {
                if (exitCallback != null) exitCallback.onExit(0);
            }
        }

        @Override
        public void destroy(ChannelSession channel) {}
    }
}
