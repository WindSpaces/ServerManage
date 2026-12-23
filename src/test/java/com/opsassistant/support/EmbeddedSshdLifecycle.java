package com.opsassistant.support;

import org.apache.sshd.common.io.IoAcceptor;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.server.SshServer;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Deterministic graceful lifecycle helper for embedded Apache MINA SSHD servers in tests (R2-REQ-009).
 * Unbinds and closes the IoAcceptor BEFORE tearing down the NIO2 executor so Windows IOCP
 * AcceptTask completion callbacks drain cleanly without emitting uncaught
 * "IllegalStateException: Executor has been shut down".
 */
public final class EmbeddedSshdLifecycle {
    private EmbeddedSshdLifecycle() {}

    public static void stopGracefully(SshServer server) {
        if (server == null) {
            return;
        }
        try {
            // 1. Gracefully close any active server-side SSH sessions first
            for (Session session : new ArrayList<>(server.getActiveSessions())) {
                try {
                    session.close(false).await(2000L);
                } catch (Exception ignored) {}
            }

            // 2. Unbind & close the IoAcceptor while the server's NIO2 executor is still alive
            IoAcceptor acceptor = extractAcceptor(server);
            if (acceptor != null) {
                try {
                    acceptor.unbind();
                } catch (Exception ignored) {}
                try {
                    acceptor.close(false).await(2000L);
                } catch (Exception ignored) {}
                // Allow Windows IOCP completion threads to finish pending AcceptTask.failed callbacks
                // before SshServer.stop tears down its executor.
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            // 3. Gracefully stop SshServer (never immediate=true)
            server.stop(false);
        } catch (Exception ignored) {
            try {
                server.stop(false);
            } catch (Exception ignored2) {}
        }
    }

    private static IoAcceptor extractAcceptor(SshServer server) {
        try {
            Field f = SshServer.class.getDeclaredField("acceptor");
            f.setAccessible(true);
            Object val = f.get(server);
            return val instanceof IoAcceptor a ? a : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Captures any uncaught exceptions thrown on background threads during a test run.
     */
    public static final class UncaughtExceptionCapture implements AutoCloseable {
        private final Thread.UncaughtExceptionHandler previous;
        private final List<String> uncaught = new CopyOnWriteArrayList<>();

        public UncaughtExceptionCapture() {
            this.previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                uncaught.add("Thread [" + t.getName() + "]: " + e);
                if (previous != null) {
                    previous.uncaughtException(t, e);
                }
            });
        }

        public List<String> getUncaughtExceptions() {
            return List.copyOf(uncaught);
        }

        @Override
        public void close() {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }
}
