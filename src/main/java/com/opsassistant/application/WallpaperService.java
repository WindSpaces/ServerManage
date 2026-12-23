package com.opsassistant.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opsassistant.domain.wallpaper.AppearanceMode;
import com.opsassistant.domain.wallpaper.WallpaperConfig;
import com.opsassistant.domain.wallpaper.WallpaperItem;
import com.opsassistant.infrastructure.persistence.AppSettingRepository;
import com.opsassistant.infrastructure.wallpaper.WallpaperEngineScanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Manages Wallpaper Engine & custom local wallpaper selection, pkg slice caching,
 * Antigravity sync, and SQLite persistence.
 */
public class WallpaperService {
    private static final Logger log = LoggerFactory.getLogger(WallpaperService.class);
    private static final Set<String> VIDEO_EXTENSIONS = Set.of(".mp4", ".m4v", ".mov");

    public record ResolvedWallpaper(
            boolean active,
            String title,
            WallpaperItem.MediaKind mediaKind,
            Path playableFile,
            Path fallbackPreviewFile
    ) {
        public static ResolvedWallpaper none() {
            return new ResolvedWallpaper(false, "", null, null, null);
        }
    }

    private final AppSettingRepository settingRepository;
    private final ObjectMapper objectMapper;
    private final WallpaperEngineScanner scanner;
    private final Path cacheDir;
    private final List<Consumer<WallpaperConfig>> listeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<AppearanceMode>> modeListeners = new CopyOnWriteArrayList<>();

    private volatile WallpaperConfig currentConfig;
    private volatile AppearanceMode appearanceMode;

    public WallpaperService(AppSettingRepository settingRepository,
                            ObjectMapper objectMapper,
                            Path dataDir) {
        this.settingRepository = settingRepository;
        this.objectMapper = objectMapper;
        this.scanner = new WallpaperEngineScanner(objectMapper);
        this.cacheDir = dataDir.resolve("wallpaper-cache");
        this.currentConfig = loadConfig();
        this.appearanceMode = loadAppearanceMode(this.currentConfig);
    }

    public AppearanceMode getAppearanceMode() {
        return appearanceMode;
    }

    public boolean isFocusMode() {
        return appearanceMode == AppearanceMode.FOCUS;
    }

    public void addAppearanceModeListener(Consumer<AppearanceMode> listener) {
        modeListeners.add(listener);
    }

    public void setAppearanceMode(AppearanceMode mode) {
        AppearanceMode target = mode == null ? AppearanceMode.FOCUS : mode;
        this.appearanceMode = target;
        settingRepository.set(AppSettingRepository.KEY_UI_APPEARANCE_MODE, target.name());
        for (Consumer<AppearanceMode> listener : modeListeners) {
            try {
                listener.accept(target);
            } catch (Exception e) {
                log.debug("Appearance mode listener failed", e);
            }
        }
    }

    public AppearanceMode toggleAppearanceMode() {
        AppearanceMode next = isFocusMode() ? AppearanceMode.PERSONALIZED : AppearanceMode.FOCUS;
        setAppearanceMode(next);
        return next;
    }

    public WallpaperConfig getConfig() {
        return currentConfig.copy();
    }

    public void addListener(Consumer<WallpaperConfig> listener) {
        listeners.add(listener);
    }

    public void updateConfig(WallpaperConfig updated) {
        WallpaperConfig copy = updated == null ? new WallpaperConfig() : updated.copy();
        this.currentConfig = copy;
        persistConfig(copy);
        for (Consumer<WallpaperConfig> listener : listeners) {
            try {
                listener.accept(copy.copy());
            } catch (Exception e) {
                log.debug("Wallpaper config listener failed", e);
            }
        }
    }

    public WallpaperEngineScanner.ScanResult scanWorkshop(boolean forceRefresh) {
        return scanner.scan(currentConfig.getCustomWorkshopDir(), forceRefresh);
    }

    public Optional<WallpaperItem> findWorkshopItem(String workshopId) {
        if (workshopId == null || workshopId.isBlank()) return Optional.empty();
        WallpaperEngineScanner.ScanResult scan = scanWorkshop(false);
        return scan.items().stream()
                .filter(i -> workshopId.equals(i.id()))
                .findFirst();
    }

    public void selectWorkshopItem(WallpaperItem item) {
        if (item == null) return;
        WallpaperConfig cfg = getConfig();
        cfg.setEnabled(true);
        cfg.setSourceType(WallpaperConfig.SOURCE_WORKSHOP);
        cfg.setWorkshopId(item.id());
        cfg.setLocalFilePath("");
        cfg.setTitle(item.title());
        if (isFocusMode()) {
            setAppearanceMode(AppearanceMode.PERSONALIZED);
        }
        updateConfig(cfg);
    }

    public void selectLocalFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) return;
        WallpaperConfig cfg = getConfig();
        cfg.setEnabled(true);
        cfg.setSourceType(WallpaperConfig.SOURCE_LOCAL);
        cfg.setWorkshopId("");
        cfg.setLocalFilePath(file.toAbsolutePath().normalize().toString());
        cfg.setTitle(file.getFileName().toString());
        if (isFocusMode()) {
            setAppearanceMode(AppearanceMode.PERSONALIZED);
        }
        updateConfig(cfg);
    }

    public void disableWallpaper() {
        WallpaperConfig cfg = getConfig();
        cfg.setEnabled(false);
        updateConfig(cfg);
    }

    public Optional<WallpaperEngineScanner.AntigravityActiveWallpaper> detectAntigravityWallpaper() {
        return scanner.detectAntigravityActiveWallpaper();
    }

    public Optional<WallpaperItem> syncFromAntigravity() {
        Optional<WallpaperEngineScanner.AntigravityActiveWallpaper> agyOpt = detectAntigravityWallpaper();
        if (agyOpt.isEmpty()) return Optional.empty();
        WallpaperEngineScanner.AntigravityActiveWallpaper agy = agyOpt.get();
        Optional<WallpaperItem> itemOpt = findWorkshopItem(agy.workshopId());
        if (itemOpt.isEmpty()) {
            // Try forced rescan once in case it was just subscribed
            WallpaperEngineScanner.ScanResult rescan = scanWorkshop(true);
            itemOpt = rescan.items().stream()
                    .filter(i -> agy.workshopId().equals(i.id()))
                    .findFirst();
        }
        if (itemOpt.isEmpty()) {
            return Optional.empty();
        }
        WallpaperItem item = itemOpt.get();
        WallpaperConfig cfg = getConfig();
        cfg.setEnabled(true);
        cfg.setSourceType(WallpaperConfig.SOURCE_WORKSHOP);
        cfg.setWorkshopId(item.id());
        cfg.setLocalFilePath("");
        cfg.setTitle(item.title());
        cfg.setDimmingPercent(agy.dimming());
        cfg.setBlurRadius(Math.min(6, agy.glassBlur()));
        cfg.setAudioEnabled(agy.liveAudio());
        cfg.setEcoPauseOnBlur(agy.livePauseBlur());
        if (isFocusMode()) {
            setAppearanceMode(AppearanceMode.PERSONALIZED);
        }
        updateConfig(cfg);
        return Optional.of(item);
    }

    /**
     * Resolves the active wallpaper into a directly playable local video/image path.
     * For scene.pkg items, extracts the embedded slice to the local cache directory on demand.
     * Safe to run on a background thread.
     */
    public ResolvedWallpaper resolveActiveWallpaper(WallpaperConfig cfg) throws IOException {
        if (cfg == null || !cfg.hasActiveSource()) {
            return ResolvedWallpaper.none();
        }
        if (WallpaperConfig.SOURCE_LOCAL.equals(cfg.getSourceType())) {
            Path local = Path.of(cfg.getLocalFilePath());
            if (!Files.isRegularFile(local)) {
                return ResolvedWallpaper.none();
            }
            WallpaperItem.MediaKind kind = isVideoPath(local)
                    ? WallpaperItem.MediaKind.VIDEO
                    : WallpaperItem.MediaKind.IMAGE;
            return new ResolvedWallpaper(true, cfg.getTitle(), kind, local, null);
        }

        if (WallpaperConfig.SOURCE_WORKSHOP.equals(cfg.getSourceType())) {
            Optional<WallpaperItem> itemOpt = findWorkshopItem(cfg.getWorkshopId());
            if (itemOpt.isEmpty()) {
                return ResolvedWallpaper.none();
            }
            WallpaperItem item = itemOpt.get();
            Path playable = (item.pkgSlice() != null)
                    ? scanner.extractPkgSlice(item, cacheDir)
                    : item.mediaFile();
            if (playable == null || !Files.isRegularFile(playable)) {
                if (item.previewFile() != null && Files.isRegularFile(item.previewFile())) {
                    return new ResolvedWallpaper(true, item.title(), WallpaperItem.MediaKind.IMAGE, item.previewFile(), null);
                }
                return ResolvedWallpaper.none();
            }
            return new ResolvedWallpaper(true, item.title(), item.mediaKind(), playable, item.previewFile());
        }
        return ResolvedWallpaper.none();
    }

    private boolean isVideoPath(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String ext : VIDEO_EXTENSIONS) {
            if (name.endsWith(ext)) return true;
        }
        return false;
    }

    private AppearanceMode loadAppearanceMode(WallpaperConfig existingWallpaper) {
        Optional<String> saved = settingRepository.get(AppSettingRepository.KEY_UI_APPEARANCE_MODE);
        if (saved.isPresent()) {
            AppearanceMode parsed = AppearanceMode.fromStoredValue(saved.get());
            if (parsed != null) {
                return parsed;
            }
        }
        // Preserve existing users' personalized wallpaper preference upon upgrade;
        // default to FOCUS mode on clean fresh installations.
        if (existingWallpaper != null && existingWallpaper.hasActiveSource()) {
            return AppearanceMode.PERSONALIZED;
        }
        return AppearanceMode.FOCUS;
    }

    private WallpaperConfig loadConfig() {
        try {
            Optional<String> raw = settingRepository.get(AppSettingRepository.KEY_WALLPAPER_CONFIG);
            if (raw.isPresent() && !raw.get().isBlank()) {
                return objectMapper.readValue(raw.get(), WallpaperConfig.class);
            }
        } catch (Exception e) {
            log.warn("Failed to parse saved wallpaper_config, using defaults: {}", e.getMessage());
        }
        return new WallpaperConfig();
    }

    private void persistConfig(WallpaperConfig cfg) {
        try {
            String json = objectMapper.writeValueAsString(cfg);
            settingRepository.set(AppSettingRepository.KEY_WALLPAPER_CONFIG, json);
        } catch (Exception e) {
            log.warn("Failed to persist wallpaper_config: {}", e.getMessage());
        }
    }
}
