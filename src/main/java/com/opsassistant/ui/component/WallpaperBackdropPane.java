package com.opsassistant.ui.component;

import com.opsassistant.application.WallpaperService;
import com.opsassistant.domain.wallpaper.WallpaperConfig;
import com.opsassistant.domain.wallpaper.WallpaperItem;
import com.opsassistant.ui.ThemeManager;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.CacheHint;
import javafx.scene.effect.BoxBlur;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Full-bleed background wallpaper layer supporting live looping MP4 video (via JavaFX Media)
 * and static/animated images (PNG/JPG/GIF) with object-fit:cover scaling, dynamic dark/light
 * scrim dimming, optional blur, automatic minimize pause, and codec error fallback.
 */
public class WallpaperBackdropPane extends StackPane {
    private static final Logger log = LoggerFactory.getLogger(WallpaperBackdropPane.class);

    private final WallpaperService wallpaperService;
    private final ExecutorService backgroundExecutor;

    private final StackPane mediaHost = new StackPane();
    private final MediaView mediaView = new MediaView();
    private final ImageView imageView = new ImageView();
    private final Region scrimOverlay = new Region();

    private final AtomicLong loadGeneration = new AtomicLong(0);

    private MediaPlayer activePlayer;
    private Path currentMediaFile;
    private WallpaperItem.MediaKind currentMediaKind;
    private WallpaperConfig latestConfig = new WallpaperConfig();
    private boolean focusModeSuspended = false;
    private Stage boundStage;
    private Consumer<String> statusCallback;
    private Consumer<Boolean> activeStateCallback;

    public WallpaperBackdropPane(WallpaperService wallpaperService, ExecutorService backgroundExecutor) {
        this.wallpaperService = wallpaperService;
        this.backgroundExecutor = backgroundExecutor;

        setMouseTransparent(true);
        setAlignment(Pos.CENTER);

        mediaHost.setAlignment(Pos.CENTER);
        mediaHost.setMouseTransparent(true);

        mediaView.setVisible(false);
        mediaView.setManaged(false);
        mediaView.setSmooth(true);

        imageView.setVisible(false);
        imageView.setManaged(false);
        imageView.setSmooth(true);
        imageView.setCache(true);
        imageView.setCacheHint(CacheHint.SPEED);

        mediaHost.getChildren().addAll(imageView, mediaView);

        scrimOverlay.setMouseTransparent(true);
        scrimOverlay.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        getChildren().addAll(mediaHost, scrimOverlay);

        // Clip to exact container bounds so cover-scaled media never overflows
        Rectangle clip = new Rectangle();
        clip.widthProperty().bind(widthProperty());
        clip.heightProperty().bind(heightProperty());
        setClip(clip);

        widthProperty().addListener((obs, o, n) -> updateCoverLayout());
        heightProperty().addListener((obs, o, n) -> updateCoverLayout());

        ThemeManager.addListener(theme -> Platform.runLater(this::updateScrimStyle));

        setVisible(false);
        setManaged(false);
    }

    public void setStatusCallback(Consumer<String> statusCallback) {
        this.statusCallback = statusCallback;
    }

    public void setActiveStateCallback(Consumer<Boolean> activeStateCallback) {
        this.activeStateCallback = activeStateCallback;
    }

    public void attachToStage(Stage stage) {
        this.boundStage = stage;
        if (stage == null) return;
        stage.iconifiedProperty().addListener((obs, o, iconified) -> syncPlaybackState());
        stage.focusedProperty().addListener((obs, o, focused) -> syncPlaybackState());
    }

    /**
     * Suspends and disposes live wallpaper media in Focus Mode without erasing saved wallpaper preferences.
     */
    public void setFocusModeSuspended(boolean suspended) {
        this.focusModeSuspended = suspended;
        if (suspended) {
            loadGeneration.incrementAndGet();
            clearMedia();
            setVisible(false);
            setManaged(false);
            notifyActiveState(false);
        } else {
            applyConfig(this.latestConfig);
        }
    }

    public boolean isMediaActive() {
        return activePlayer != null || imageView.getImage() != null;
    }

    /**
     * Applies updated config. Fast-paths dimming/blur/audio/ecoPause tweaks without reloading video.
     */
    public void applyConfig(WallpaperConfig config) {
        WallpaperConfig cfg = config == null ? new WallpaperConfig() : config.copy();
        this.latestConfig = cfg;

        if (focusModeSuspended || !cfg.hasActiveSource()) {
            loadGeneration.incrementAndGet();
            clearMedia();
            setVisible(false);
            setManaged(false);
            notifyActiveState(false);
            return;
        }

        // Apply visual & playback knobs immediately
        updateScrimStyle();
        updateBlurEffect();
        syncAudioAndVolume();
        syncPlaybackState();

        long gen = loadGeneration.incrementAndGet();
        backgroundExecutor.submit(() -> {
            try {
                WallpaperService.ResolvedWallpaper resolved = wallpaperService.resolveActiveWallpaper(cfg);
                Platform.runLater(() -> {
                    if (gen != loadGeneration.get()) return;
                    if (!resolved.active() || resolved.playableFile() == null) {
                        clearMedia();
                        setVisible(false);
                        setManaged(false);
                        notifyActiveState(false);
                        notifyStatus("未找到已配置的壁纸文件，请重新选择。");
                        return;
                    }
                    setVisible(true);
                    setManaged(true);
                    notifyActiveState(true);

                    if (Objects.equals(currentMediaFile, resolved.playableFile())
                            && currentMediaKind == resolved.mediaKind()) {
                        updateCoverLayout();
                        syncPlaybackState();
                        return;
                    }
                    loadResolvedMedia(resolved, gen);
                });
            } catch (Exception e) {
                log.warn("Failed to resolve active wallpaper: {}", e.getMessage());
                Platform.runLater(() -> {
                    if (gen != loadGeneration.get()) return;
                    notifyStatus("加载壁纸失败：" + e.getMessage());
                });
            }
        });
    }

    private void loadResolvedMedia(WallpaperService.ResolvedWallpaper resolved, long gen) {
        clearMedia();
        this.currentMediaFile = resolved.playableFile();
        this.currentMediaKind = resolved.mediaKind();

        if (resolved.mediaKind() == WallpaperItem.MediaKind.VIDEO) {
            playVideo(resolved.playableFile(), resolved.fallbackPreviewFile(), gen);
        } else {
            showImage(resolved.playableFile());
        }
    }

    private void playVideo(Path videoFile, Path fallbackPreview, long gen) {
        try {
            String uri = videoFile.toUri().toString();
            Media media = new Media(uri);
            MediaPlayer player = new MediaPlayer(media);
            player.setCycleCount(MediaPlayer.INDEFINITE);
            player.setMute(!latestConfig.isAudioEnabled());
            player.setVolume(latestConfig.getVolume());

            Runnable fallbackHandler = () -> Platform.runLater(() -> {
                if (gen != loadGeneration.get()) return;
                log.warn("JavaFX Media failed to decode video {}, falling back to preview", videoFile.getFileName());
                disposePlayerOnly();
                if (fallbackPreview != null && Files.isRegularFile(fallbackPreview)) {
                    this.currentMediaKind = WallpaperItem.MediaKind.IMAGE;
                    showImage(fallbackPreview);
                    notifyStatus("该视频编码暂不支持内置解码，已自动使用动态预览图显示。");
                } else {
                    notifyStatus("视频播放失败：当前编码不受 JavaFX Media 支持（推荐使用 H.264 MP4）。");
                }
            });

            media.setOnError(fallbackHandler);
            player.setOnError(fallbackHandler);
            player.setOnReady(() -> {
                if (gen != loadGeneration.get()) {
                    try { player.dispose(); } catch (Exception ignored) {}
                    return;
                }
                mediaView.setMediaPlayer(player);
                mediaView.setVisible(true);
                mediaView.setManaged(true);
                imageView.setVisible(false);
                imageView.setManaged(false);
                updateCoverLayout();
                syncPlaybackState();
                notifyStatus("");
            });

            this.activePlayer = player;
        } catch (Exception e) {
            log.warn("Error initializing MediaPlayer for {}: {}", videoFile, e.getMessage());
            if (fallbackPreview != null && Files.isRegularFile(fallbackPreview)) {
                this.currentMediaKind = WallpaperItem.MediaKind.IMAGE;
                showImage(fallbackPreview);
                notifyStatus("视频初始化失败，已自动切换预览图。");
            } else {
                notifyStatus("无法加载该视频壁纸：" + e.getMessage());
            }
        }
    }

    private void showImage(Path imageFile) {
        disposePlayerOnly();
        try {
            Image img = new Image(imageFile.toUri().toString(), true);
            imageView.setImage(img);
            imageView.setVisible(true);
            imageView.setManaged(true);
            mediaView.setVisible(false);
            mediaView.setManaged(false);

            img.widthProperty().addListener((obs, o, n) -> updateCoverLayout());
            img.heightProperty().addListener((obs, o, n) -> updateCoverLayout());
            img.progressProperty().addListener((obs, o, p) -> {
                if (p.doubleValue() >= 1.0) {
                    updateCoverLayout();
                }
            });
            updateCoverLayout();
            notifyStatus("");
        } catch (Exception e) {
            log.warn("Error loading wallpaper image {}: {}", imageFile, e.getMessage());
            notifyStatus("加载壁纸图片失败：" + e.getMessage());
        }
    }

    private void updateCoverLayout() {
        double paneW = getWidth();
        double paneH = getHeight();
        if (paneW <= 1 || paneH <= 1) return;

        if (mediaView.isVisible() && activePlayer != null && activePlayer.getMedia() != null) {
            int mw = activePlayer.getMedia().getWidth();
            int mh = activePlayer.getMedia().getHeight();
            if (mw > 0 && mh > 0) {
                double scale = Math.max(paneW / mw, paneH / mh);
                mediaView.setPreserveRatio(false);
                mediaView.setFitWidth(Math.ceil(mw * scale));
                mediaView.setFitHeight(Math.ceil(mh * scale));
            } else {
                mediaView.setPreserveRatio(true);
                mediaView.setFitWidth(paneW);
                mediaView.setFitHeight(paneH);
            }
        }

        if (imageView.isVisible() && imageView.getImage() != null) {
            double iw = imageView.getImage().getWidth();
            double ih = imageView.getImage().getHeight();
            if (iw > 0 && ih > 0) {
                double scale = Math.max(paneW / iw, paneH / ih);
                imageView.setPreserveRatio(false);
                imageView.setFitWidth(Math.ceil(iw * scale));
                imageView.setFitHeight(Math.ceil(ih * scale));
            }
        }
    }

    private void updateScrimStyle() {
        double alpha = Math.max(0.05, Math.min(0.90, latestConfig.getDimmingPercent() / 100.0));
        if (ThemeManager.isDark()) {
            scrimOverlay.setStyle(String.format(Locale.ROOT,
                    "-fx-background-color: rgba(10, 12, 28, %.3f);", alpha));
        } else {
            // Light mode: keep a gentle, airy sky-white mist so the wallpaper remains crisp and colorful
            double lightAlpha = Math.max(0.02, Math.min(0.45, alpha * 0.40));
            scrimOverlay.setStyle(String.format(Locale.ROOT,
                    "-fx-background-color: rgba(240, 248, 255, %.3f);", lightAlpha));
        }
    }

    private void updateBlurEffect() {
        int r = latestConfig.getBlurRadius();
        if (r <= 0) {
            mediaHost.setEffect(null);
        } else {
            double boxSize = r * 1.6;
            mediaHost.setEffect(new BoxBlur(boxSize, boxSize, 1));
        }
    }

    private void syncAudioAndVolume() {
        MediaPlayer player = this.activePlayer;
        if (player != null) {
            player.setMute(!latestConfig.isAudioEnabled());
            player.setVolume(latestConfig.getVolume());
        }
    }

    private void syncPlaybackState() {
        MediaPlayer player = this.activePlayer;
        if (player == null) return;
        boolean iconified = boundStage != null && boundStage.isIconified();
        boolean unfocused = boundStage != null && !boundStage.isFocused();
        boolean shouldPause = iconified || (latestConfig.isEcoPauseOnBlur() && unfocused);
        if (shouldPause) {
            if (player.getStatus() == MediaPlayer.Status.PLAYING) {
                player.pause();
            }
        } else {
            if (player.getStatus() == MediaPlayer.Status.PAUSED
                    || player.getStatus() == MediaPlayer.Status.READY
                    || player.getStatus() == MediaPlayer.Status.STOPPED) {
                player.play();
            }
        }
    }

    private void disposePlayerOnly() {
        MediaPlayer p = this.activePlayer;
        this.activePlayer = null;
        mediaView.setMediaPlayer(null);
        mediaView.setVisible(false);
        mediaView.setManaged(false);
        if (p != null) {
            try { p.stop(); } catch (Exception ignored) {}
            try { p.dispose(); } catch (Exception ignored) {}
        }
    }

    private void clearMedia() {
        disposePlayerOnly();
        imageView.setImage(null);
        imageView.setVisible(false);
        imageView.setManaged(false);
        this.currentMediaFile = null;
        this.currentMediaKind = null;
    }

    private void notifyStatus(String msg) {
        if (statusCallback != null) {
            statusCallback.accept(msg == null ? "" : msg);
        }
    }

    private void notifyActiveState(boolean active) {
        if (activeStateCallback != null) {
            activeStateCallback.accept(active);
        }
    }

    public void dispose() {
        loadGeneration.incrementAndGet();
        clearMedia();
    }
}
