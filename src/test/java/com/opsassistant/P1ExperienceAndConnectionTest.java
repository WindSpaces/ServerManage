package com.opsassistant;

import com.opsassistant.app.AppContext;
import com.opsassistant.domain.server.AuthType;
import com.opsassistant.domain.server.ConnectionState;
import com.opsassistant.domain.server.HostKeyInfo;
import com.opsassistant.domain.server.ServerProfile;
import com.opsassistant.domain.wallpaper.AppearanceMode;
import com.opsassistant.domain.wallpaper.WallpaperConfig;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.sftp.HostKeyPromptCallback;
import com.opsassistant.infrastructure.sftp.MinaSftpGateway;
import com.opsassistant.infrastructure.sftp.SftpException;
import com.opsassistant.support.FaultInjectingSftpHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1 automated verification:
 * - P1-1: Focus Mode default on fresh install, upgrade preservation of existing wallpaper, and non-destructive toggle.
 * - P1-3: Fine-grained ConnectionState (AUTH_FAILED / HOST_KEY_MISMATCH / UNSTABLE / DISCONNECTED),
 *         lightweight health probe disconnect detection, and controlled auto-reconnect without auth loops.
 */
class P1ExperienceAndConnectionTest {

    @TempDir
    Path tempDir;

    @Test
    void p11_focusModeDefaultOnFreshInstallAndPreservesExistingUserWallpaperOnUpgrade() {
        // 1. Fresh install defaults to FOCUS mode
        Path freshDir = tempDir.resolve("fresh-install");
        AppContext fresh = new AppContext(freshDir);
        try {
            assertEquals(AppearanceMode.FOCUS, fresh.getWallpaperService().getAppearanceMode());
            assertTrue(fresh.getWallpaperService().isFocusMode());

            // Configure wallpaper preferences in PERSONALIZED mode
            WallpaperConfig wp = fresh.getWallpaperService().getConfig();
            wp.setEnabled(true);
            wp.setSourceType(WallpaperConfig.SOURCE_WORKSHOP);
            wp.setWorkshopId("3839246268");
            wp.setTitle("Gemini猫");
            wp.setDimmingPercent(40);
            wp.setBlurRadius(5);
            wp.setPanelOpacityPercent(62);
            fresh.getWallpaperService().updateConfig(wp);
            fresh.getWallpaperService().setAppearanceMode(AppearanceMode.PERSONALIZED);
            assertFalse(fresh.getWallpaperService().isFocusMode());

            // Toggling back to FOCUS MUST NOT wipe wallpaper settings
            fresh.getWallpaperService().setAppearanceMode(AppearanceMode.FOCUS);
            assertTrue(fresh.getWallpaperService().isFocusMode());
            WallpaperConfig preserved = fresh.getWallpaperService().getConfig();
            assertTrue(preserved.isEnabled());
            assertEquals("3839246268", preserved.getWorkshopId());
            assertEquals(40, preserved.getDimmingPercent());
            assertEquals(5, preserved.getBlurRadius());
            assertEquals(62, preserved.getPanelOpacityPercent());
        } finally {
            fresh.shutdown();
        }

        // 2. Simulate v1.1.0 -> v1.3.0 upgrade: wallpaper_config exists & enabled, NO ui_appearance_mode key yet
        Path upgradeDir = tempDir.resolve("upgrade-from-v110");
        AppContext oldApp = new AppContext(upgradeDir);
        try {
            WallpaperConfig legacyWp = new WallpaperConfig();
            legacyWp.setEnabled(true);
            legacyWp.setSourceType(WallpaperConfig.SOURCE_WORKSHOP);
            legacyWp.setWorkshopId("100001");
            legacyWp.setTitle("Legacy Wallpaper");
            oldApp.getWallpaperService().updateConfig(legacyWp);
            oldApp.getAppSettingRepository().delete(AppSettingRepository.KEY_UI_APPEARANCE_MODE);
        } finally {
            oldApp.shutdown();
        }

        AppContext upgraded = new AppContext(upgradeDir);
        try {
            assertEquals(AppearanceMode.PERSONALIZED, upgraded.getWallpaperService().getAppearanceMode(),
                    "Upgrade must preserve existing user's active wallpaper preference");
            assertEquals("100001", upgraded.getWallpaperService().getConfig().getWorkshopId());
        } finally {
            upgraded.shutdown();
        }
    }

    @Test
    void p13_connectionStatesHealthProbeDisconnectAndUnstableRecoveryWork() throws Exception {
        try (FaultInjectingSftpHarness harness = new FaultInjectingSftpHarness(tempDir)) {
            AppContext ctx = new AppContext(tempDir.resolve("conn-state-data"));
            try {
                List<ConnectionState> observed = Collections.synchronizedList(new ArrayList<>());
                ctx.getServerConnectionService().addStateListener((srv, st) -> observed.add(st));

                ServerProfile profile = new ServerProfile();
                profile.setName("p1-srv");
                profile.setHost("127.0.0.1");
                profile.setPort(harness.getPort());
                profile.setUsername("testuser");
                profile.setAuthType(AuthType.PASSWORD);
                ctx.getServerConnectionService().saveProfile(profile);

                HostKeyPromptCallback trustAll = new HostKeyPromptCallback() {
                    @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
                    @Override public void onHostKeyMismatch(HostKeyInfo info) {}
                    @Override public void onHostKeyAccepted(HostKeyInfo info) {}
                };

                // 1. Wrong password -> AUTH_FAILED state
                SftpException authErr = assertThrows(SftpException.class, () ->
                        ctx.getServerConnectionService().connect(profile, "wrong-pass", null, trustAll));
                assertEquals(SftpException.ErrorKind.AUTH_FAILED, authErr.getKind());
                assertEquals(ConnectionState.AUTH_FAILED, ctx.getServerConnectionService().getConnectionState());

                // 2. Host key mismatch -> HOST_KEY_MISMATCH state
                profile.setHostKeyFingerprint("SHA256:FakeMismatchedFingerprint");
                ctx.getServerConnectionService().saveProfile(profile);
                SftpException keyErr = assertThrows(SftpException.class, () ->
                        ctx.getServerConnectionService().connect(profile, "testpass", null, trustAll));
                assertEquals(SftpException.ErrorKind.HOST_KEY_MISMATCH, keyErr.getKind());
                assertEquals(ConnectionState.HOST_KEY_MISMATCH, ctx.getServerConnectionService().getConnectionState());

                // 3. Valid connect with simulated transient health failure -> UNSTABLE -> recovers to CONNECTED
                profile.setHostKeyFingerprint(null);
                ctx.getServerConnectionService().saveProfile(profile);

                AtomicBoolean failHealthProbe = new AtomicBoolean(false);
                ctx.getServerConnectionService().setGatewayFactory(() -> new MinaSftpGateway() {
                    @Override
                    public boolean checkHealth() {
                        if (failHealthProbe.get()) {
                            return false;
                        }
                        return super.checkHealth();
                    }
                });
                ctx.getServerConnectionService().connect(profile, "testpass", null, trustAll);
                assertEquals(ConnectionState.CONNECTED, ctx.getServerConnectionService().getConnectionState());

                failHealthProbe.set(true);
                assertFalse(ctx.getServerConnectionService().checkHealthOnce());
                assertEquals(ConnectionState.UNSTABLE, ctx.getServerConnectionService().getConnectionState(),
                        "Single transient probe failure should transition to UNSTABLE");

                failHealthProbe.set(false);
                assertTrue(ctx.getServerConnectionService().checkHealthOnce());
                assertEquals(ConnectionState.CONNECTED, ctx.getServerConnectionService().getConnectionState(),
                        "Recovered probe should return to CONNECTED");

                // 4. Server stops abruptly -> health probe detects dead session and updates state to DISCONNECTED
                harness.close();
                Thread.sleep(250);
                assertFalse(ctx.getServerConnectionService().checkHealthOnce());
                assertEquals(ConnectionState.DISCONNECTED, ctx.getServerConnectionService().getConnectionState(),
                        "Health probe must detect dropped SSH server and never stay CONNECTED");
                assertFalse(ctx.getServerConnectionService().isConnected());
            } finally {
                ctx.shutdown();
            }
        }
    }

    @Test
    void p13_autoReconnectNeverLoopsOnAuthFailure() throws Exception {
        try (FaultInjectingSftpHarness harness = new FaultInjectingSftpHarness(tempDir)) {
            AppContext ctx = new AppContext(tempDir.resolve("reconnect-data"));
            try {
                ctx.getServerConnectionService().setAutoReconnectEnabled(true);
                ServerProfile profile = new ServerProfile();
                profile.setName("reconnect-srv");
                profile.setHost("127.0.0.1");
                profile.setPort(harness.getPort());
                profile.setUsername("testuser");
                profile.setAuthType(AuthType.PASSWORD);
                ctx.getServerConnectionService().saveProfile(profile);

                HostKeyPromptCallback trustAll = new HostKeyPromptCallback() {
                    @Override public boolean confirmUnknownHostKey(HostKeyInfo info) { return true; }
                    @Override public void onHostKeyMismatch(HostKeyInfo info) {}
                    @Override public void onHostKeyAccepted(HostKeyInfo info) {}
                };

                AtomicInteger connectAttempts = new AtomicInteger(0);
                AtomicBoolean forceHealthDrop = new AtomicBoolean(false);
                ctx.getServerConnectionService().setGatewayFactory(() -> new MinaSftpGateway() {
                    @Override
                    public void connect(ServerProfile p, String pwd, String pass, HostKeyPromptCallback cb) {
                        connectAttempts.incrementAndGet();
                        super.connect(p, pwd, pass, cb);
                    }

                    @Override
                    public boolean checkHealth() {
                        return !forceHealthDrop.get() && super.checkHealth();
                    }
                });

                ctx.getServerConnectionService().connect(profile, "testpass", null, trustAll);
                assertEquals(1, connectAttempts.get());

                // Replace saved password with an invalid password before simulated drop
                ctx.getServerConnectionService().setSessionPassword(profile.getId(), "invalid-after-rotation");
                forceHealthDrop.set(true);
                ctx.getServerConnectionService().checkHealthOnce(); // 1 -> UNSTABLE
                ctx.getServerConnectionService().checkHealthOnce(); // 2 -> DISCONNECTED + triggers auto-reconnect

                // Wait for scheduled single auto-reconnect attempt
                Thread.sleep(3500);
                assertEquals(2, connectAttempts.get(),
                        "Auto-reconnect must abort immediately after first AUTH_FAILED and never loop");
                assertEquals(ConnectionState.AUTH_FAILED, ctx.getServerConnectionService().getConnectionState());
            } finally {
                ctx.shutdown();
            }
        }
    }
}
