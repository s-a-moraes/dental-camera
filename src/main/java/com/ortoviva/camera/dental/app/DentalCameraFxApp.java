package com.ortoviva.camera.dental.app;

import com.ortoviva.camera.dental.camera.EndoscopeCamera;
import com.ortoviva.camera.dental.camera.FrameSaver;
import com.ortoviva.camera.dental.camera.ImageEnhancer;
import com.ortoviva.camera.dental.device.UsbSupercamera;

import javafx.animation.AnimationTimer;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.stage.Screen;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Slider;
import javafx.scene.control.SplitPane;

import javafx.scene.effect.ColorAdjust;
import javafx.scene.layout.HBox;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.BorderPane;

import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import javafx.util.Duration;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.prefs.Preferences;
import java.util.stream.Stream;

public class DentalCameraFxApp extends Application {

    private static final int THUMB_WIDTH = 150;
    private static final String PREF_OUTPUT_DIR = "outputDir";
    private static final String PREF_BRIGHTNESS = "brightness";
    private static final String PREF_ENHANCEMENT = "enhancementEnabled";
    private volatile double brightness = 1.0;

    private double uiScale = 1.0;
    private int thumbWidth = THUMB_WIDTH;

    private EndoscopeCamera camera;
    private Thread spinThread;
    private Thread detectThread;
    private VBox waitOverlay;
    private volatile FrameSaver frameSaver;
    private Path currentOutputDir;
    private VBox thumbnailList;
    private ImageView imageView;
    private StackPane centerPane;
    private CheckBox enableFiltersCb;
    private Runnable applyFilters;
    private Label capturesHeader;
    private int captureCount;
    private Stage primaryStage;

    private final AtomicReference<Image> latestFrame = new AtomicReference<>(null);
    private final AtomicReference<BufferedImage> latestBufferedImage = new AtomicReference<>(null);
    private final Preferences prefs = Preferences.userNodeForPackage(DentalCameraFxApp.class);
    private volatile boolean showingCaptured = false;

    private final ColorAdjust brightnessEffect = new ColorAdjust();
    private WritableImage cachedFxImage;
    private int cachedW = -1, cachedH = -1;
    private int[][] pixelBuffers = new int[2][];
    private int pixelBufferIdx = 0;

    @Override
    public void start(Stage primaryStage) {
        Rectangle2D screenBounds = Screen.getPrimary().getBounds();
        if (screenBounds.getWidth() >= 3840) {
            uiScale = 2.5;
            thumbWidth = (int) Math.round(THUMB_WIDTH * uiScale);
        }

        imageView = new ImageView();
        imageView.setPreserveRatio(true);
        imageView.setEffect(brightnessEffect);

        centerPane = new StackPane(imageView);
        centerPane.setStyle("-fx-background-color: #2b2b2b;");

        waitOverlay = createWaitOverlay();
        centerPane.getChildren().add(waitOverlay);

        imageView.fitWidthProperty().bind(centerPane.widthProperty());
        imageView.fitHeightProperty().bind(centerPane.heightProperty());

        brightness = prefs.getDouble(PREF_BRIGHTNESS, 1.0);
        brightnessEffect.setBrightness(brightness - 1.0);

        VBox leftPanel = createControlPanel();
        VBox rightPanel = createThumbnailPanel();

        SplitPane splitPane = new SplitPane(centerPane, rightPanel);
        splitPane.setDividerPosition(0, 0.82);
        SplitPane.setResizableWithParent(rightPanel, Boolean.TRUE);

        BorderPane root = new BorderPane();
        root.setLeft(leftPanel);
        root.setCenter(splitPane);

        this.primaryStage = primaryStage;

        Scene scene = new Scene(root,
                prefs.getDouble("winWidth", 1280),
                prefs.getDouble("winHeight", 720));
        scene.getStylesheets().add("data:text/css,"
                + ".scroll-bar { -fx-background-color: #444; -fx-background-radius: 4; }"
                + ".scroll-bar .thumb { -fx-background-color: #666; -fx-background-radius: 4; }"
                + ".scroll-bar .increment-button, .scroll-bar .decrement-button "
                + "{ -fx-background-color: #444; -fx-background-radius: 4; }"
                + ".scroll-bar .increment-arrow, .scroll-bar .decrement-arrow "
                + "{ -fx-background-color: #aaa; }"
                + ".scroll-bar .track { -fx-background-color: #333; -fx-background-radius: 4; }"
                + ".split-pane { -fx-background-color: #2b2b2b; -fx-border-width: 0; }"
                + ".split-pane .split-pane-divider { -fx-background-color: #444; -fx-padding: 2; }");
        scene.getAccelerators().put(
                new KeyCodeCombination(KeyCode.SPACE), this::onCapture);
        scene.getAccelerators().put(
                new KeyCodeCombination(KeyCode.E, KeyCombination.CONTROL_DOWN), () -> {
                    if (enableFiltersCb != null)
                        enableFiltersCb.setSelected(!enableFiltersCb.isSelected());
                });
        scene.getAccelerators().put(
                new KeyCodeCombination(KeyCode.D, KeyCombination.CONTROL_DOWN), this::chooseOutputDir);
        primaryStage.setTitle("Dental Endoscope Camera");
        primaryStage.setScene(scene);
        primaryStage.setMinWidth(px(800));
        primaryStage.setMinHeight(px(480));

        double wx = prefs.getDouble("winX", Double.NaN);
        double wy = prefs.getDouble("winY", Double.NaN);
        if (!Double.isNaN(wx) && !Double.isNaN(wy)) {
            primaryStage.setX(wx);
            primaryStage.setY(wy);
        }

        primaryStage.show();

        AnimationTimer timer = new AnimationTimer() {
            private long lastRenderNanos = 0;
            private static final long MIN_FRAME_NS = 33_000_000L;
            @Override
            public void handle(long now) {
                if (showingCaptured) return;
                if (now - lastRenderNanos < MIN_FRAME_NS) return;
                Image freshFrame = latestFrame.getAndSet(null);
                if (freshFrame != null) {
                    imageView.setImage(freshFrame);
                    lastRenderNanos = now;
                }
            }
        };
        timer.start();

        imageView.setOnMouseClicked(e -> showingCaptured = false);

        // Called for every frame to store the capture buffer.  This is the
        // only sink invoked when enhancement is OFF (display goes through
        // guiJpegSink for native-codec quality).  When enhancement is ON,
        // enhancedDisplaySink handles the display while this still tracks the
        // enhanced image for captures.
        Consumer<BufferedImage> rawSink = bufImg -> {
            latestBufferedImage.set(bufImg);
        };

        Consumer<BufferedImage> enhancedDisplaySink = bufImg -> {
            int w = bufImg.getWidth();
            int h = bufImg.getHeight();
            final int fw = w, fh = h;

            int idx = pixelBufferIdx;
            int[] pixels = pixelBuffers[idx];
            if (pixels == null || pixels.length < w * h) {
                pixels = new int[w * h];
                pixelBuffers[idx] = pixels;
            }

            if (bufImg.getType() == BufferedImage.TYPE_3BYTE_BGR) {
                byte[] src = ((DataBufferByte) bufImg.getRaster().getDataBuffer()).getData();
                for (int i = 0, j = 0; i < src.length; i += 3, j++) {
                    int b = src[i] & 0xFF;
                    int g = src[i + 1] & 0xFF;
                    int r = src[i + 2] & 0xFF;
                    pixels[j] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            } else {
                bufImg.getRGB(0, 0, w, h, pixels, 0, w);
            }

            pixelBufferIdx = (idx + 1) % 2;
            final int[] px = pixels;

            Platform.runLater(() -> {
                if (cachedFxImage == null || cachedW != fw || cachedH != fh) {
                    cachedFxImage = new WritableImage(fw, fh);
                    cachedW = fw;
                    cachedH = fh;
                }
                cachedFxImage.getPixelWriter().setPixels(0, 0, fw, fh,
                        PixelFormat.getIntArgbInstance(), px, 0, fw);
                latestFrame.set(cachedFxImage);
            });
        };

        // Runs on the decoder worker thread when enhancement is OFF.
        // Uses JavaFX's native JPEG codec (same as the browser) for display,
        // avoiding ImageIO color shifts entirely.
        Consumer<byte[]> guiJpegSink = jpegBytes -> {
            Image fxImg = new Image(new ByteArrayInputStream(jpegBytes));
            Platform.runLater(() -> latestFrame.set(fxImg));
        };

        startDetection(rawSink, guiJpegSink, enhancedDisplaySink);
    }

    private int px(int v) { return (int) Math.round(v * uiScale); }

    private static BufferedImage applyBrightnessCopy(BufferedImage img, double b) {
        int w = img.getWidth();
        int h = img.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        java.awt.Graphics2D g = out.createGraphics();
        g.drawImage(img, 0, 0, null);
        g.dispose();
        byte[] dst = ((java.awt.image.DataBufferByte) out.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < dst.length; i++) {
            dst[i] = (byte) Math.min(255, Math.max(0, (int) ((dst[i] & 0xFF) * b)));
        }
        return out;
    }

    private VBox createControlPanel() {
        Button captureBtn = new Button("Capture");
        captureBtn.setStyle("-fx-background-color: #3a6ea5; -fx-text-fill: white; -fx-font-size: " + px(14) + "px;"
                + " -fx-font-weight: bold; -fx-padding: " + px(10) + "px " + px(16) + "px; -fx-background-radius: " + px(6) + "px; -fx-max-width: Infinity;");
        captureBtn.setOnAction(e -> onCapture());

        Button dirBtn = new Button("Set Dir...");
        dirBtn.setStyle("-fx-background-color: #555; -fx-text-fill: white; -fx-font-size: " + px(14) + "px;"
                + " -fx-font-weight: bold; -fx-padding: " + px(10) + "px " + px(16) + "px; -fx-background-radius: " + px(6) + "px; -fx-max-width: Infinity;");
        dirBtn.setOnAction(e -> chooseOutputDir());

        enableFiltersCb = new CheckBox("Enable Filters");
        enableFiltersCb.setStyle("-fx-text-fill: #ccc; -fx-font-size: " + px(12) + "px; -fx-font-weight: bold;");
        enableFiltersCb.setSelected(prefs.getBoolean(PREF_ENHANCEMENT, false));
        enableFiltersCb.selectedProperty().addListener((o, a, b) -> {
            prefs.putBoolean(PREF_ENHANCEMENT, b);
            if (camera != null) camera.setEnhancementEnabled(b);
        });

        int filterCbSize = px(12);
        CheckBox wbCb = new CheckBox("WB");
        CheckBox contrastCb = new CheckBox("Contrast");
        CheckBox sharpenCb = new CheckBox("Sharpen");
        CheckBox denoiseCb = new CheckBox("Denoise");
        CheckBox vignetteCb = new CheckBox("Vignette");
        CheckBox saturationCb = new CheckBox("Saturation");

        for (CheckBox cb : new CheckBox[]{wbCb, contrastCb, sharpenCb, denoiseCb, vignetteCb, saturationCb}) {
            cb.setStyle("-fx-text-fill: #ccc; -fx-font-size: " + filterCbSize + "px;");
            cb.setSelected(true);
        }

        Slider sharpenSlider = new Slider(0, 1, 0.5);
        Slider denoiseSlider = new Slider(0, 0.9, 0.3);
        Slider vignetteSlider = new Slider(0, 1, 0);
        Slider saturationSlider = new Slider(0.5, 2, 1.5);

        int sliderPrefWidth = px(100);
        for (Slider s : new Slider[]{sharpenSlider, denoiseSlider, vignetteSlider, saturationSlider}) {
            s.setStyle("-fx-pref-width: " + sliderPrefWidth + "px;");
            s.setShowTickLabels(false);
            s.setShowTickMarks(false);
        }

        Label sharpenVal = new Label("0.50");
        Label denoiseVal = new Label("0.30");
        Label vignetteVal = new Label("0.00");
        Label saturationVal = new Label("1.50");
        int valFontSize = px(11);
        int valMinWidth = px(32);
        for (Label l : new Label[]{sharpenVal, denoiseVal, vignetteVal, saturationVal}) {
            l.setStyle("-fx-text-fill: #aaa; -fx-font-size: " + valFontSize + "px; -fx-min-width: " + valMinWidth + "px;");
        }

        sharpenSlider.valueProperty().addListener((o, a, b) ->
                sharpenVal.setText(String.format("%.2f", b.floatValue())));
        denoiseSlider.valueProperty().addListener((o, a, b) ->
                denoiseVal.setText(String.format("%.2f", b.floatValue())));
        vignetteSlider.valueProperty().addListener((o, a, b) ->
                vignetteVal.setText(String.format("%.2f", b.floatValue())));
        saturationSlider.valueProperty().addListener((o, a, b) ->
                saturationVal.setText(String.format("%.2f", b.floatValue())));

        wbCb.setSelected(true);
        contrastCb.setSelected(true);
        sharpenCb.setSelected(true);
        denoiseCb.setSelected(true);
        vignetteCb.setSelected(false);  // off by default
        saturationCb.setSelected(true);

        Runnable applyFilters = () -> {
            if (camera == null) return;
            camera.setWbEnabled(wbCb.isSelected());
            camera.setContrastEnabled(contrastCb.isSelected());
            camera.setSharpenEnabled(sharpenCb.isSelected());
            camera.setDenoiseEnabled(denoiseCb.isSelected());
            camera.setSharpenStrength((float) sharpenSlider.getValue());
            camera.setDenoiseStrength((float) denoiseSlider.getValue());
            camera.setVignetteStrength((float) vignetteSlider.getValue());
            camera.setSaturationGain((float) saturationSlider.getValue());
        };

        int rowSpacing = px(6);
        for (CheckBox cb : new CheckBox[]{wbCb, contrastCb, sharpenCb, denoiseCb, vignetteCb, saturationCb}) {
            cb.selectedProperty().addListener((o, a, b) -> applyFilters.run());
        }
        for (Slider s : new Slider[]{sharpenSlider, denoiseSlider, vignetteSlider, saturationSlider}) {
            s.valueProperty().addListener((o, a, b) -> applyFilters.run());
        }

        this.applyFilters = applyFilters;

        HBox wbRow = new HBox(rowSpacing, wbCb);
        HBox contrastRow = new HBox(rowSpacing, contrastCb);
        VBox sharpenRow = vboxSliderRow(sharpenCb, sharpenSlider, sharpenVal);
        VBox denoiseRow = vboxSliderRow(denoiseCb, denoiseSlider, denoiseVal);
        VBox vignetteRow = vboxSliderRow(vignetteCb, vignetteSlider, vignetteVal);
        VBox saturationRow = vboxSliderRow(saturationCb, saturationSlider, saturationVal);

        Button defaultsBtn = new Button("Defaults");
        defaultsBtn.setStyle("-fx-background-color: #555; -fx-text-fill: white; -fx-font-size: " + px(12) + "px;"
                + " -fx-font-weight: bold; -fx-padding: " + px(4) + "px " + px(12) + "px; -fx-background-radius: " + px(4) + "px;"
                + " -fx-max-width: Infinity;");
        defaultsBtn.setOnAction(e -> {
            wbCb.setSelected(true);
            contrastCb.setSelected(true);
            sharpenCb.setSelected(true);
            sharpenSlider.setValue(0.5);
            denoiseCb.setSelected(true);
            denoiseSlider.setValue(0.3);
            vignetteCb.setSelected(false);
            vignetteSlider.setValue(0);
            saturationCb.setSelected(true);
            saturationSlider.setValue(1.5);
        });

        int subFilterPaddingTop = px(4);
        int subFilterPaddingLeft = px(12);
        VBox subFilters = new VBox(px(2), wbRow, contrastRow, sharpenRow, denoiseRow, vignetteRow, saturationRow, defaultsBtn);
        subFilters.setPadding(new Insets(subFilterPaddingTop, 0, 0, subFilterPaddingLeft));
        subFilters.disableProperty().bind(enableFiltersCb.selectedProperty().not());

        VBox filterGroup = new VBox(px(2), enableFiltersCb, subFilters);

        Button plus = new Button("+");
        plus.setStyle("-fx-text-fill: white; -fx-font-size: " + px(14) + "px; -fx-font-weight: bold;"
                + " -fx-background-color: #555; -fx-padding: " + px(4) + "px " + px(12) + "px; -fx-background-radius: " + px(4) + "px;");
        Button minus = new Button("−");
        minus.setStyle("-fx-text-fill: white; -fx-font-size: " + px(14) + "px; -fx-font-weight: bold;"
                + " -fx-background-color: #555; -fx-padding: " + px(4) + "px " + px(12) + "px; -fx-background-radius: " + px(4) + "px;");

        Label brightLabel = new Label(String.format("%.2f×", brightness));
        brightLabel.setStyle("-fx-text-fill: #ccc; -fx-font-size: " + px(13) + "px; -fx-font-weight: bold;");

        Slider brightSlider = new Slider(0.5, 1.5, brightness);
        brightSlider.setOrientation(javafx.geometry.Orientation.VERTICAL);
        brightSlider.setShowTickLabels(true);
        brightSlider.setShowTickMarks(true);
        brightSlider.setMajorTickUnit(0.25);
        brightSlider.setMinorTickCount(0);
        brightSlider.setPrefHeight(px(250));
        brightSlider.valueProperty().addListener((obs, old, val) -> {
            brightness = val.doubleValue();
            brightnessEffect.setBrightness(val.doubleValue() - 1.0);
            prefs.putDouble(PREF_BRIGHTNESS, brightness);
            brightLabel.setText(String.format("%.2f×", val.doubleValue()));
        });

        plus.setOnAction(e ->
                brightSlider.setValue(Math.min(1.5, brightSlider.getValue() + 0.1)));
        minus.setOnAction(e ->
                brightSlider.setValue(Math.max(0.5, brightSlider.getValue() - 0.1)));

        VBox sliderGroup = new VBox(px(4), plus, brightSlider, brightLabel, minus);
        sliderGroup.setAlignment(Pos.CENTER);

        Region spacer = new Region();
        VBox.setVgrow(spacer, Priority.ALWAYS);

        VBox panel = new VBox(px(10), captureBtn, dirBtn, filterGroup, spacer, sliderGroup);
        panel.setStyle("-fx-background-color: #2b2b2b; -fx-border-color: #444; -fx-border-width: 0 1 0 0;");
        panel.setPadding(new Insets(px(10)));
        panel.setPrefWidth(px(160));
        panel.setMinWidth(px(120));
        return panel;
    }

    private VBox vboxSliderRow(CheckBox cb, Slider slider, Label val) {
        HBox sliderLine = new HBox(px(6), slider, val);
        sliderLine.setPadding(new Insets(0, 0, 0, px(16)));
        return new VBox(0, new HBox(px(6), cb), sliderLine);
    }

    private VBox createThumbnailPanel() {
        capturesHeader = new Label("Captures");
        capturesHeader.setStyle("-fx-text-fill: white; -fx-font-size: " + px(16) + "px; -fx-font-weight: bold;");
        capturesHeader.setPadding(new Insets(px(10), px(10), 0, px(10)));

        thumbnailList = new VBox(px(8));
        thumbnailList.setPadding(new Insets(px(10)));

        ScrollPane scroll = new ScrollPane(thumbnailList);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background: #333; -fx-background-color: #333;");

        VBox panel = new VBox(px(10), capturesHeader, scroll);
        panel.setStyle("-fx-background-color: #2b2b2b; -fx-border-color: #444; -fx-border-width: 0 0 0 1;");
        panel.setPrefWidth(px(200));
        panel.setMinWidth(px(40));
        return panel;
    }

    private void chooseOutputDir() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Choose Capture Output Directory");
        File dir = chooser.showDialog(primaryStage);
        if (dir != null) {
            Path path = dir.toPath();
            prefs.put(PREF_OUTPUT_DIR, path.toString());
            currentOutputDir = path;
            FrameSaver saver = frameSaver;
            if (saver != null) saver.setOutputDir(path);
            thumbnailList.getChildren().clear();
            captureCount = 0;
            capturesHeader.setText("Captures");
            loadExistingThumbnails(path);
        }
    }

    private void onCapture() {
        BufferedImage img = latestBufferedImage.get();
        if (img == null) {
            byte[] jpeg = camera != null ? camera.getLastGoodJpeg() : null;
            if (jpeg == null) return;
            try {
                img = ImageIO.read(new ByteArrayInputStream(jpeg));
            } catch (IOException e) {
                return;
            }
            if (img == null) return;
        }

        String origBg = centerPane.getStyle();
        centerPane.setStyle("-fx-background-color: white;");
        PauseTransition flash = new PauseTransition(Duration.millis(80));
        flash.setOnFinished(e -> centerPane.setStyle(origBg));
        flash.play();

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss_SSS"));
        BufferedImage adjusted = (brightness != 1.0) ? applyBrightnessCopy(img, brightness) : img;
        addThumbnailEntry(adjusted, timestamp, null);
        saveCapture(adjusted);
    }

    private void addThumbnailEntry(BufferedImage img, String timestamp, Path filePath) {
        Image thumbnail = toFxThumbnail(img);
        ImageView thumbView = new ImageView(thumbnail);
        thumbView.setPreserveRatio(true);
        thumbView.setFitWidth(thumbWidth);

        if (filePath != null) {
            thumbView.setOnMouseClicked(e -> {
                try {
                    BufferedImage full = ImageIO.read(filePath.toFile());
                    if (full != null) {
                        showingCaptured = true;
                        imageView.setImage(toFxImage(full));
                    }
                } catch (IOException ex) {
                    // ignore
                }
            });
        } else {
            thumbView.setOnMouseClicked(e -> {
                showingCaptured = true;
                imageView.setImage(toFxImage(img));
            });
        }

        Label ts = new Label(timestamp);
        ts.setStyle("-fx-text-fill: #aaa; -fx-font-size: " + px(11) + "px;");

        VBox entry = new VBox(px(2), thumbView, ts);
        entry.setPadding(new Insets(px(5)));
        entry.setStyle("-fx-background-color: #3a3a3a; -fx-background-radius: " + px(4) + "px;");
        thumbnailList.getChildren().add(0, entry);
        captureCount++;
        capturesHeader.setText("Captures (" + captureCount + ")");
    }

    private void saveCapture(BufferedImage img) {
        FrameSaver saver = frameSaver;
        if (saver == null) return;
        byte[] jpeg = toJpeg(img);
        if (jpeg != null) saver.save(jpeg, "fx-cam");
    }

    private void loadExistingThumbnails(Path dir) {
        if (!Files.isDirectory(dir)) return;
        new Thread(() -> {
            try (Stream<Path> files = Files.list(dir)) {
                files.filter(f -> f.toString().toLowerCase().endsWith(".jpg"))
                        .sorted()
                        .forEach(f -> {
                            try {
                                BufferedImage full = ImageIO.read(f.toFile());
                                if (full == null) return;
                                String name = f.getFileName().toString();
                                String ts = name.replaceAll("\\.[^.]+$", "");
                                Platform.runLater(() ->
                                        addThumbnailEntry(full, ts, f));
                            } catch (IOException e) {
                                // skip unreadable files
                            }
                        });
            } catch (IOException e) {
                // dir not accessible, skip
            }
        }, "thumb-loader").start();
    }

    private static Image toFxImage(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        int[] pixels = new int[w * h];
        img.getRGB(0, 0, w, h, pixels, 0, w);
        WritableImage fx = new WritableImage(w, h);
        fx.getPixelWriter().setPixels(0, 0, w, h,
                PixelFormat.getIntArgbInstance(), pixels, 0, w);
        return fx;
    }

    private Image toFxThumbnail(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        double scale = (double) thumbWidth / w;
        int tw = thumbWidth;
        int th = Math.max(1, (int) (h * scale));
        java.awt.Image scaled = img.getScaledInstance(tw, th, java.awt.Image.SCALE_FAST);
        BufferedImage buf = new BufferedImage(tw, th, BufferedImage.TYPE_INT_ARGB);
        buf.getGraphics().drawImage(scaled, 0, 0, null);
        return toFxImage(buf);
    }

    private static byte[] toJpeg(BufferedImage img) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            ImageIO.write(img, "jpg", baos);
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private VBox createWaitOverlay() {
        Label label = new Label("Waiting for USB camera...\nPlease connect the device.");
        label.setStyle("-fx-text-fill: white; -fx-font-size: " + px(18) + "px; -fx-text-alignment: center;");
        ProgressIndicator spinner = new ProgressIndicator();
        spinner.setPrefSize(px(50), px(50));
        VBox overlay = new VBox(px(20), spinner, label);
        overlay.setAlignment(Pos.CENTER);
        overlay.setStyle("-fx-background-color: rgba(0, 0, 0, 0.85);");
        return overlay;
    }

    private void startDetection(Consumer<BufferedImage> rawSink, Consumer<byte[]> guiJpegSink,
                                Consumer<BufferedImage> enhancedDisplaySink) {
        String savedDir = prefs.get(PREF_OUTPUT_DIR, "captures");
        currentOutputDir = Paths.get(savedDir);

        detectThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                int[] dev = UsbSupercamera.waitForDevice(500);
                if (dev == null) break;

                frameSaver = new FrameSaver(currentOutputDir);

                Runnable captureCb = () -> {
                    BufferedImage latest = latestBufferedImage.get();
                    if (latest == null) {
                        byte[] jpeg = camera != null ? camera.getLastGoodJpeg() : null;
                        if (jpeg == null) return;
                        try {
                            latest = ImageIO.read(new ByteArrayInputStream(jpeg));
                        } catch (IOException e) {
                            return;
                        }
                        if (latest == null) return;
                    }
                    BufferedImage adjusted = (brightness != 1.0) ? applyBrightnessCopy(latest, brightness) : latest;
                    String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss_SSS"));
                    saveCapture(adjusted);
                    Platform.runLater(() -> addThumbnailEntry(adjusted, ts, null));
                };

                ImageEnhancer.Config enhanceConfig = prefs.getBoolean(PREF_ENHANCEMENT, false)
                        ? ImageEnhancer.Config.DEFAULT
                        : ImageEnhancer.Config.OFF;
                EndoscopeCamera cam = new EndoscopeCamera(
                        "fx-cam", 0, 0, rawSink, null, null,
                        enhanceConfig, captureCb, guiJpegSink,
                        enhancedDisplaySink);

                if (cam.isActive()) {
                    EndoscopeCamera started = cam;
                    Platform.runLater(() -> {
                        camera = started;
                        if (applyFilters != null) applyFilters.run();
                        waitOverlay.setVisible(false);
                        captureCount = 0;
                        capturesHeader.setText("Captures");
                        loadExistingThumbnails(currentOutputDir);
                        spinThread = new Thread(
                                () -> EndoscopeCamera.runSpinLoop(camera), "usb-spin-thread");
                        spinThread.setDaemon(true);
                        spinThread.start();
                    });
                    return;
                }

                cam.close();
                Platform.runLater(() -> waitOverlay.setVisible(true));
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "usb-detect");
        detectThread.setDaemon(true);
        detectThread.start();
    }

    @Override
    public void stop() {
        if (detectThread != null) detectThread.interrupt();
        if (spinThread != null) spinThread.interrupt();
        if (camera != null) camera.close();
        if (frameSaver != null) frameSaver.close();
        prefs.putDouble("winX", primaryStage.getX());
        prefs.putDouble("winY", primaryStage.getY());
        prefs.putDouble("winWidth", primaryStage.getWidth());
        prefs.putDouble("winHeight", primaryStage.getHeight());
    }

    public static void main(String[] args) {
        launch(args);
    }
}
