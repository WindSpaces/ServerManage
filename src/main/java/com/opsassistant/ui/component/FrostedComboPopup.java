package com.opsassistant.ui.component;

import com.opsassistant.ui.ThemeManager;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Rectangle2D;
import javafx.scene.CacheHint;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.SnapshotParameters;
import javafx.scene.control.ComboBox;
import javafx.scene.control.skin.ComboBoxListViewSkin;
import javafx.scene.effect.GaussianBlur;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;

/**
 * Enhances JavaFX ComboBox dropdown popups with a real frosted-glass blurred backdrop
 * captured once on open (zero scroll lag), keeping dropdown text crisp and legible
 * over live wallpapers and translucent glass panels.
 */
public final class FrostedComboPopup {
    private static final String BACKDROP_PROP = "ops.frosted.backdrop";
    private static final double BLUR_RADIUS = 20.0;
    private static final double CORNER_ARC = 18.0; // sits neatly inside CSS 10px border radius

    private FrostedComboPopup() {}

    public static void install(ComboBox<?> combo) {
        if (combo == null) return;

        combo.addEventHandler(ComboBox.ON_SHOWN, e -> Platform.runLater(() -> applyFrostedBackdrop(combo)));
        combo.addEventHandler(ComboBox.ON_HIDDEN, e -> clearFrostedBackdrop(combo));
    }

    private static void applyFrostedBackdrop(ComboBox<?> combo) {
        if (!combo.isShowing()) return;
        if (!(combo.getSkin() instanceof ComboBoxListViewSkin<?> skin)) return;

        Node popupContent = skin.getPopupContent();
        if (popupContent == null || !(popupContent.getParent() instanceof Pane popupRoot)) {
            return;
        }

        Scene ownerScene = combo.getScene();
        if (ownerScene == null) return;
        Parent ownerRoot = ownerScene.getRoot();
        if (ownerRoot == null) return;

        // IMPORTANT: Use getLayoutBounds() (NOT getBoundsInLocal()) so the ListView's DropShadow
        // effect padding is excluded and the blurred backdrop never overhangs past the border.
        Bounds layoutBounds = popupContent.getLayoutBounds();
        Bounds contentScreen = popupContent.localToScreen(layoutBounds);
        Bounds ownerScreen = ownerRoot.localToScreen(ownerRoot.getLayoutBounds());
        if (contentScreen == null || ownerScreen == null) return;

        double w = layoutBounds.getWidth();
        double h = layoutBounds.getHeight();
        if (w < 8 || h < 8) return;

        // Inset by 1px so the blurred layer stays strictly inside the 1.2px rounded popup border
        double inset = 1.0;
        double innerW = Math.max(4.0, w - inset * 2.0);
        double innerH = Math.max(4.0, h - inset * 2.0);

        // Capture a slightly padded region behind the popup so GaussianBlur edges stay clean
        double pad = 20.0;
        double cropX = contentScreen.getMinX() - ownerScreen.getMinX() + inset - pad;
        double cropY = contentScreen.getMinY() - ownerScreen.getMinY() + inset - pad;
        double snapW = innerW + pad * 2.0;
        double snapH = innerH + pad * 2.0;

        WritableImage snapped;
        try {
            SnapshotParameters params = new SnapshotParameters();
            params.setViewport(new Rectangle2D(cropX, cropY, snapW, snapH));
            params.setFill(ThemeManager.isDark() ? Color.web("#141836") : Color.web("#eaf6ff"));
            snapped = ownerRoot.snapshot(params, null);
        } catch (Exception ignored) {
            return;
        }
        if (snapped == null) return;

        BackdropHolder holder = (BackdropHolder) popupRoot.getProperties().get(BACKDROP_PROP);
        if (holder == null) {
            holder = new BackdropHolder();
            popupRoot.getProperties().put(BACKDROP_PROP, holder);
            popupRoot.getChildren().add(0, holder.container);
        } else if (!popupRoot.getChildren().contains(holder.container)) {
            popupRoot.getChildren().add(0, holder.container);
        } else {
            holder.container.toBack();
        }

        holder.imageView.setImage(snapped);
        holder.imageView.setFitWidth(snapW);
        holder.imageView.setFitHeight(snapH);
        holder.imageView.setLayoutX(-pad);
        holder.imageView.setLayoutY(-pad);

        double lx = popupContent.getLayoutX() + inset;
        double ly = popupContent.getLayoutY() + inset;
        holder.container.resizeRelocate(lx, ly, innerW, innerH);
        holder.clip.setWidth(innerW);
        holder.clip.setHeight(innerH);
        holder.container.setVisible(true);

        if (!popupContent.getStyleClass().contains("frosted-popup-list")) {
            popupContent.getStyleClass().add("frosted-popup-list");
        }
    }

    private static void clearFrostedBackdrop(ComboBox<?> combo) {
        if (!(combo.getSkin() instanceof ComboBoxListViewSkin<?> skin)) return;
        Node popupContent = skin.getPopupContent();
        if (popupContent == null || !(popupContent.getParent() instanceof Pane popupRoot)) {
            return;
        }
        BackdropHolder holder = (BackdropHolder) popupRoot.getProperties().get(BACKDROP_PROP);
        if (holder != null) {
            holder.imageView.setImage(null);
            holder.container.setVisible(false);
        }
    }

    private static final class BackdropHolder {
        final Pane container = new Pane();
        final ImageView imageView = new ImageView();
        final Rectangle clip = new Rectangle();

        BackdropHolder() {
            container.setManaged(false);
            container.setMouseTransparent(true);

            imageView.setManaged(false);
            imageView.setPreserveRatio(false);
            imageView.setSmooth(true);
            imageView.setEffect(new GaussianBlur(BLUR_RADIUS));
            imageView.setCache(true);
            imageView.setCacheHint(CacheHint.SPEED);

            clip.setArcWidth(CORNER_ARC);
            clip.setArcHeight(CORNER_ARC);
            container.setClip(clip);
            container.getChildren().add(imageView);
            container.setVisible(false);
        }
    }
}
