package com.opsassistant.application;

import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.ServerMetricsSnapshot;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.infrastructure.sftp.LinuxServerMetricsParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Periodically polls lightweight read-only server status metrics (CPU, memory, disk, load, network, uptime)
 * whenever an SSH/SFTP server connection is active.
 * Uses an independent SSH exec channel so SFTP transfers and interactive shell sessions are never blocked.
 */
public class ServerMetricsMonitorService {
    private static final Logger log = LoggerFactory.getLogger(ServerMetricsMonitorService.class);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private static final long SECOND_SAMPLE_DELAY_MS = 1000L;
    private static final int MAX_BANDWIDTH_HISTORY = 30;

    public record BandwidthPoint(double rxBytesPerSec, double txBytesPerSec) {}

    public record MetricsUpdate(
            boolean connected,
            ServerProfile server,
            ServerMetricsSnapshot snapshot,
            List<BandwidthPoint> bandwidthHistory,
            boolean paused,
            String errorMessage
    ) {}

    private final ServerConnectionService connectionService;
    private final ScheduledExecutorService scheduler;
    private final List<Consumer<MetricsUpdate>> listeners = new CopyOnWriteArrayList<>();

    private final Object stateLock = new Object();
    private final AtomicLong sessionGeneration = new AtomicLong(0);
    private final AtomicBoolean pollInFlight = new AtomicBoolean(false);

    private volatile int pollIntervalSeconds = 3;
    private volatile boolean paused = false;
    private volatile ServerMetricsSnapshot latestSnapshot;
    private volatile String lastError;
    private final Deque<BandwidthPoint> bandwidthHistory = new ArrayDeque<>(MAX_BANDWIDTH_HISTORY);
    private LinuxServerMetricsParser.SampleState previousSampleState;
    private ScheduledFuture<?> scheduledTask;

    public ServerMetricsMonitorService(ServerConnectionService connectionService) {
        this.connectionService = connectionService;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "server-metrics-poller");
            t.setDaemon(true);
            return t;
        });

        this.connectionService.addStateListener(this::onConnectionStateChanged);
    }

    public void addListener(Consumer<MetricsUpdate> listener) {
        listeners.add(listener);
        listener.accept(currentUpdate());
    }

    public MetricsUpdate currentUpdate() {
        boolean connected = connectionService.isConnected();
        List<BandwidthPoint> historyCopy;
        synchronized (stateLock) {
            historyCopy = connected ? List.copyOf(bandwidthHistory) : List.of();
        }
        return new MetricsUpdate(
                connected,
                connectionService.getActiveServer(),
                connected ? latestSnapshot : null,
                historyCopy,
                paused,
                connected ? lastError : null
        );
    }

    public ServerMetricsSnapshot getLatestSnapshot() {
        return latestSnapshot;
    }

    public int getPollIntervalSeconds() {
        return pollIntervalSeconds;
    }

    public boolean isPaused() {
        return paused;
    }

    public void setPollIntervalSeconds(int seconds) {
        int clamped = Math.max(2, Math.min(30, seconds));
        this.pollIntervalSeconds = clamped;
        synchronized (stateLock) {
            if (!paused && connectionService.isConnected()) {
                scheduleNextLocked(sessionGeneration.get(), clamped * 1000L);
            }
        }
    }

    public void setPaused(boolean pause) {
        this.paused = pause;
        synchronized (stateLock) {
            if (pause) {
                cancelScheduledLocked();
            } else if (connectionService.isConnected()) {
                scheduleNextLocked(sessionGeneration.get(), 0L);
            }
        }
        notifyListeners();
    }

    public void refreshNow() {
        if (!connectionService.isConnected()) {
            return;
        }
        long gen = sessionGeneration.get();
        synchronized (stateLock) {
            scheduleNextLocked(gen, 0L);
        }
    }

    /**
     * Performs one synchronous probe sample against the active server (also handy for testing).
     */
    public ServerMetricsSnapshot sampleOnce() {
        long gen = sessionGeneration.get();
        String raw = connectionService.executeReadOnlyCommand(LinuxServerMetricsParser.PROBE_COMMAND, PROBE_TIMEOUT);
        long nowNanos = System.nanoTime();
        Instant now = Instant.now();

        LinuxServerMetricsParser.SampleState prev;
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                return null;
            }
            prev = this.previousSampleState;
        }

        LinuxServerMetricsParser.ParseResult parsed = LinuxServerMetricsParser.parse(raw, prev, nowNanos, now);
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                return null;
            }
            this.previousSampleState = parsed.nextState();
            this.latestSnapshot = parsed.snapshot();
            this.lastError = null;
            if (parsed.snapshot().hasNetworkRate()) {
                if (bandwidthHistory.size() >= MAX_BANDWIDTH_HISTORY) {
                    bandwidthHistory.removeFirst();
                }
                bandwidthHistory.addLast(new BandwidthPoint(
                        parsed.snapshot().netRxBytesPerSec(),
                        parsed.snapshot().netTxBytesPerSec()));
            }
        }
        notifyListeners();
        return parsed.snapshot();
    }

    private void onConnectionStateChanged(ServerProfile server, ConnectionState state) {
        if (state == ConnectionState.UNSTABLE) {
            // Keep existing metrics history visible during transient instability
            notifyListeners();
            return;
        }
        long newGen = sessionGeneration.incrementAndGet();
        synchronized (stateLock) {
            cancelScheduledLocked();
            this.previousSampleState = null;
            this.latestSnapshot = null;
            this.lastError = null;
            this.bandwidthHistory.clear();
            if (state == ConnectionState.CONNECTED) {
                this.paused = false;
                scheduleNextLocked(newGen, 0L);
            }
        }
        notifyListeners();
    }

    private void scheduleNextLocked(long expectedGen, long delayMs) {
        cancelScheduledLocked();
        if (scheduler.isShutdown()) return;
        scheduledTask = scheduler.schedule(() -> runScheduledPoll(expectedGen), Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    private void cancelScheduledLocked() {
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
            scheduledTask = null;
        }
    }

    private void runScheduledPoll(long expectedGen) {
        if (expectedGen != sessionGeneration.get() || !connectionService.isConnected()) {
            return;
        }
        if (!pollInFlight.compareAndSet(false, true)) {
            return;
        }
        boolean isFirstSampleWithoutDelta = false;
        try {
            ServerMetricsSnapshot snapshot = sampleOnce();
            if (snapshot != null && !snapshot.hasCpuPercent()) {
                isFirstSampleWithoutDelta = true;
            }
        } catch (Exception e) {
            if (expectedGen == sessionGeneration.get() && connectionService.isConnected()) {
                String msg = e.getMessage() != null && !e.getMessage().isBlank()
                        ? e.getMessage() : "状态采样失败";
                this.lastError = msg;
                log.debug("Server metrics sample failed: {}", msg);
                notifyListeners();
            }
        } finally {
            pollInFlight.set(false);
        }

        synchronized (stateLock) {
            if (expectedGen == sessionGeneration.get() && !paused && connectionService.isConnected()) {
                long nextDelayMs = isFirstSampleWithoutDelta
                        ? SECOND_SAMPLE_DELAY_MS
                        : pollIntervalSeconds * 1000L;
                scheduleNextLocked(expectedGen, nextDelayMs);
            }
        }
    }

    private void notifyListeners() {
        MetricsUpdate update = currentUpdate();
        for (Consumer<MetricsUpdate> listener : listeners) {
            try {
                listener.accept(update);
            } catch (Exception e) {
                log.debug("Metrics listener failed", e);
            }
        }
    }

    public void shutdown() {
        sessionGeneration.incrementAndGet();
        synchronized (stateLock) {
            cancelScheduledLocked();
        }
        scheduler.shutdownNow();
    }
}
