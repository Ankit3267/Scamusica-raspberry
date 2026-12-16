package com.musicplayer.scamusica.controller;

import com.musicplayer.scamusica.manager.LanguageManager;
import com.musicplayer.scamusica.model.Ad;
import com.musicplayer.scamusica.model.CrossfadeSettings;
import com.musicplayer.scamusica.model.PlaylistSequence;
import com.musicplayer.scamusica.model.PlaylistTrack;
import com.musicplayer.scamusica.service.*;
import com.musicplayer.scamusica.ui.*;

import com.musicplayer.scamusica.util.AppLogger;
import com.musicplayer.scamusica.util.CryptoUtil;
import com.musicplayer.scamusica.util.PlaybackHistoryLogger;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.geometry.Pos;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import org.kordamp.ikonli.javafx.FontIcon;

import com.musicplayer.scamusica.service.CvlcAudioPlayer;

import javax.crypto.CipherInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.prefs.Preferences;
import java.util.stream.Collectors;

import com.musicplayer.scamusica.util.OfflineCache;

public class PlayerController extends Application {

    private Label globalAlbumHeading;
    private Label globalTitleLabel;

    private Slider globalProgressSlider;
    private HBox globalControlsWrapper;
    private HBox globalBottomBar;
    private Label globalDownloadLabel;
    private Label globalLeftTime;
    private Label globalRightTime;

    private volatile CvlcAudioPlayer audioPlayer;
    private volatile CrossfadeEngine crossfadeEngine;
    private volatile CrossfadeSettings currentCrossfadeSettings;
    private volatile boolean crossfadeJustCompleted = false; // stale onFinished guard
    private boolean vlcHandlersAttached = false;
    private boolean userPaused = false;

    private CvlcAudioPlayer.EventListener currentVlcListener = null;
    private File currentTempFile = null;
    private Thread queueWorkerThread = null;

    private final List<String> playlistMaster = new ArrayList<>();
    private final javafx.collections.ObservableList<String> playlistViewItems = FXCollections.observableArrayList();
    private final String[] playlistCurrent = new String[1];

    private final PlayerSidebar sidebarUtil = new PlayerSidebar();
    private final PlayerHeader headerUtil = new PlayerHeader();
    private final PlayerDropdown dropdownUtil = new PlayerDropdown();
    private final PlayerControls controlsUtil = new PlayerControls();
    private final PlayerAlbum albumUtil = new PlayerAlbum();

    private VBox playlistDropdownCard;
    private HBox playlistPill;

    private String currentPlaylistName;

    private static final String PREF_VOLUME = "player_volume";
    private static final String PREF_RESUME_PLAYLIST = "resume_playlist";
    private static final String PREF_RESUME_TRACK_ID = "resume_track_id";
    private static final String PREF_RESUME_TIME = "resume_time";
    private static final String SONGS_DIR = System.getProperty("user.home")
            + File.separator + ".scamusica"
            + File.separator + "songs";
    private final Preferences prefs = Preferences.userNodeForPackage(PlayerController.class);

    private final List<PlaylistTrack> playQueue = Collections.synchronizedList(new ArrayList<>());
    private int currentTrackIndex = 0;

    private volatile boolean isFirstTrackStarted = false;
    private int consecutiveErrorCount = 0;

    private ImageView albumImageView;
    private String currentAlbumImgUrl = null;
    private Image defaultAlbumImage = null;

    private Stage primaryStage;
    private Stage splashStage;

    public void startWithSplash(Stage primaryStage, Stage splashStage) {
        this.primaryStage = primaryStage;
        this.splashStage = splashStage;
        this.start(primaryStage);
    }

    private void showMainUI() {
        Platform.runLater(() -> {
            if (splashStage != null) {
                splashStage.close();
                splashStage = null;
            }
            if (primaryStage != null && !primaryStage.isShowing()) {
                primaryStage.show();
                // Force CSS and layout pass so .track nodes exist for slider fill setup
                primaryStage.getScene().getRoot().applyCss();
                primaryStage.getScene().getRoot().layout();
                
                if (globalProgressSlider != null) {
                    new PlayerControls().setupSliderFill(globalProgressSlider);
                }
                if (globalBottomBar != null) {
                    Slider volumeSlider = new PlayerControls().getVolumeSlider(globalBottomBar);
                    if (volumeSlider != null) {
                        new PlayerControls().setupVolumeSliderFill(volumeSlider);
                    }
                }
            }
            startBackgroundServices();
        });
    }

    private void setDefaultAlbumImage() {
        if (albumImageView != null) {
            Platform.runLater(() -> albumImageView.setImage(defaultAlbumImage));
        }
    }

    private final List<String> tempPlaylist = Arrays.asList(
            "Secuencias-Estilos-playlist",
            "Sequence 1",
            "Sequence 2",
            "Sequence 3",
            "Playlist Custom 1",
            "Playlist Custom 2",
            "Playlist Custom 3");

    private DownloadManager downloadManager;

    private final AtomicInteger totalDownloadedCounter = new AtomicInteger(0);

    private volatile int currentGenreTotalFiles = 0;
    private final AtomicInteger currentGenreDownloadedCount = new AtomicInteger(0);

    private final PlaylistApiService apiService = new PlaylistApiService();
    private volatile double currentFileProgressFraction = 0.0;

    private ScheduledExecutorService schedular;
    private BlockingQueue<Runnable> operationQueue = new LinkedBlockingQueue<>();
    private java.util.concurrent.ExecutorService asyncExecutor = java.util.concurrent.Executors.newFixedThreadPool(4,
            r -> {
                Thread t = new Thread(r, "AsyncExecutor-Thread");
                t.setDaemon(true);
                return t;
            });
    private volatile boolean running = true;
    private List<Integer> lastServerIds = new ArrayList<>();
    private volatile String lastSequenceSignature = null;
    private List<Integer> currentDownloadSequence = new ArrayList<>();
    private java.util.Map<Integer, String> idToStyleMap = new java.util.HashMap<>();
    private List<PlaylistSequence> currentSequences = new ArrayList<>();
    private volatile boolean isSequenceSwitching = false;
    private volatile String pendingSequenceAfterAd = null;

    private AdScheduler adScheduler;
    private AdPlayer adPlayer;
    private List<Ad> allAds = new ArrayList<>();

    private com.musicplayer.scamusica.model.VolumeSettings volumeSettings;
    private Integer currentScheduleId = null;
    private int currentAdVolume = 100;
    private boolean isFirstVolumeApply = true;

    private void migrateFromSequenceFolders() {
        try {
            File oldDownloadsDir = new File(System.getProperty("user.home") 
                + File.separator + ".scamusica" + File.separator + "downloads");
            File newSongsDir = new File(SONGS_DIR);
            
            if (!oldDownloadsDir.exists()) return;
            if (!newSongsDir.exists()) newSongsDir.mkdirs();
            
            File[] folders = oldDownloadsDir.listFiles();
            if (folders == null) return;
            
            int migratedCount = 0;
            for (File folder : folders) {
                if (!folder.isDirectory()) continue;
                File[] songs = folder.listFiles();
                if (songs == null) continue;
                for (File song : songs) {
                    if (song.getName().startsWith("song-") && song.getName().endsWith(".dat")) {
                        File target = new File(newSongsDir, song.getName());
                        if (!target.exists()) {
                            if (song.renameTo(target)) {
                                migratedCount++;
                            } else {
                                java.nio.file.Files.copy(song.toPath(), target.toPath());
                                song.delete();
                                migratedCount++;
                            }
                        } else {
                            song.delete();
                        }
                    }
                }
                folder.delete();
            }
            
            File[] remaining = oldDownloadsDir.listFiles();
            if (remaining == null || remaining.length == 0) {
                oldDownloadsDir.delete();
            }
            
            if (migratedCount > 0) {
                AppLogger.log("[MIGRATION] Migrated " + migratedCount + " songs to shared songs folder");
            }
        } catch (Exception e) {
            AppLogger.log("[MIGRATION] Error: " + e.getMessage());
        }
    }

    private boolean backgroundServicesStarted = false;

    private synchronized void startBackgroundServices() {
        if (backgroundServicesStarted) return;
        backgroundServicesStarted = true;
        
        asyncExecutor.submit(() -> {
            migrateFromSequenceFolders();
            // === TEMP CLEANUP ===
            try {
                File tempDir = new File(System.getProperty("user.home")
                        + File.separator + ".scamusica"
                        + File.separator + "temp");
                if (tempDir.exists() && tempDir.isDirectory()) {
                    File[] files = tempDir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f.getName().startsWith("play_") && f.getName().endsWith(".mp3")) {
                                f.delete();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            // === NETWORK MONITOR START ===
            NetworkMonitor.getInstance().start();
            AppLogger.log("[APP] Network monitor started");

            // Start heartbeat service
            com.musicplayer.scamusica.service.HeartbeatService.getInstance().start();
            com.musicplayer.scamusica.service.AutoUpdaterService.getInstance().start();

            // Start log sync service
            com.musicplayer.scamusica.service.LogSyncService.getInstance().start();

            // Start memory watchdog
            MemoryWatchdog.getInstance().start();
            
            initializeAdSystem();
        });
    }

    @Override
    public void start(Stage primaryStage) {

        AppLogger.init();
        AppLogger.log("[APP] Player starting...");

        crossfadeEngine = new CrossfadeEngine();
        audioPlayer     = crossfadeEngine.getActivePlayer();
        setupCrossfadeListener();

        Button headphonesButton = sidebarUtil.createIconButton("fas-headphones");
        List<Button> sidebarButtons = Arrays.asList(headphonesButton);
        sidebarUtil.addSidebarLogic(sidebarButtons, headphonesButton);
        VBox sidebarTop = sidebarUtil.createSidebarTop(headphonesButton);
        FontIcon settingsIcon = sidebarUtil.createSettingsIcon(primaryStage, () -> {
            shutdownApp();
        });
        VBox sidebar = sidebarUtil.createSidebar(sidebarTop, settingsIcon);

        HBox leftMeta = headerUtil.createLeftMeta();
        ImageView logoView = headerUtil.createLogoView(getClass());
        HBox rightMeta = headerUtil.createRightMeta();
        ComboBox<LangItem> languageBox = LanguageManager.createLanguageSelector();
        languageBox.getStyleClass().add("language-selector");
        rightMeta.getChildren().add(languageBox);
        BorderPane header = headerUtil.createHeader(leftMeta, logoView, rightMeta);

        globalAlbumHeading = albumUtil.createAlbumHeading();
        Label albumHeading = globalAlbumHeading;

        Label currentStyleLabel = new Label();
        currentStyleLabel.textProperty().bind(
                LanguageManager.createStringBinding("label.currentStyle"));

        currentStyleLabel.getStyleClass().add("section-heading-styles");

        ImageView img = albumUtil.createAlbumImage(getClass());
        albumImageView = img;
        defaultAlbumImage = img.getImage();
        albumUtil.applyClip(img);
        HBox songsBox = albumUtil.createSongsBox();

        VBox leftAlbumVBox = albumUtil.createLeftAlbumVBox(albumHeading, img, songsBox);
        leftAlbumVBox.getChildren().add(0, currentStyleLabel);

        MemoryWatchdog.getInstance().registerCleanupCallback(() -> {
            // Hint to JVM that large image buffers can be collected
            Platform.runLater(() -> {
                if (albumImageView != null && albumImageView.getImage() != null) {
                    albumImageView.getImage().cancel();
                }
            });
        });

        MemoryWatchdog.getInstance().registerPreRestartCallback(() -> {
            try {
                if (currentPlaylistName != null) {
                    prefs.put(PREF_RESUME_PLAYLIST, currentPlaylistName);
                }
                if (!playQueue.isEmpty() && currentTrackIndex < playQueue.size() && currentTrackIndex >= 0) {
                    prefs.putInt(PREF_RESUME_TRACK_ID, playQueue.get(currentTrackIndex).getId());
                } else {
                    prefs.remove(PREF_RESUME_TRACK_ID);
                }
                if (audioPlayer != null) {
                    long time = 0;
                    try {
                        time = audioPlayer.getTime();
                    } catch (Exception e) {
                    }
                    if (adPlayer != null && adPlayer.isPlayingAd()) {
                        time = adPlayer.getSavedSongTime();
                    }
                    prefs.putLong(PREF_RESUME_TIME, time);
                }
                prefs.flush();
                AppLogger.log("[PlayerController] Saved resume state: Playlist=" + currentPlaylistName + ", Time="
                        + prefs.getLong(PREF_RESUME_TIME, 0));
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Error saving resume state: " + e.getMessage());
            }
        });

        recomputeGlobalCountAndUpdateUI();

        List<PlaylistSequence> cachedSeqs = OfflineCache.loadPlaylistSequences();
        if (cachedSeqs != null && !cachedSeqs.isEmpty()) {
            currentSequences = new ArrayList<>(cachedSeqs);
        }
        dropdownUtil.setSequenceLookup(this::findSequenceByTitle);

        List<String> tempList = getSelectableDropdownTitles();
        if (tempList.isEmpty()) {
            tempList = OfflineCache.loadPlaylistTitles();
        }
        if (tempList.isEmpty()) {
            tempList = tempPlaylist;
            AppLogger.log("[PlayerController] No cache, using hardcoded fallback.");
        } else {
            AppLogger.log("[PlayerController] Using cached playlists: " + tempList.size());
        }

        // Fetch sequences in background to update later if needed
        asyncExecutor.submit(() -> {
            try {
                List<PlaylistSequence> apiSeqs = apiService.fetchPlaylistSequences();
                if (apiSeqs != null && !apiSeqs.isEmpty()) {
                    currentSequences = new ArrayList<>(apiSeqs);
                    List<String> selectable = getSelectableDropdownTitles();
                    String target = resolveTargetSequenceTitle();
                    Platform.runLater(() -> {
                        AppLogger.log("[PlayerController] Background sync: Updating selectable sequences.");
                        if (!selectable.isEmpty()) {
                            playlistMaster.clear();
                            playlistMaster.addAll(selectable);
                        }
                        if (target != null && !target.equals(currentPlaylistName)) {
                            switchToSequenceWithFade(target);
                        } else {
                            playlistViewItems.setAll(
                                    playlistMaster.stream()
                                            .filter(s -> !s.equals(playlistCurrent[0]))
                                            .collect(Collectors.toList()));
                            if (playlistPill != null && playlistCurrent[0] != null) {
                                dropdownUtil.updatePillVisual(playlistPill, playlistCurrent[0]);
                            }
                        }
                    });
                }
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Background playlist fetch failed: " + e.getMessage());
            }
        });

        playlistMaster.addAll(tempList);

        String initialTarget = resolveTargetSequenceTitle();
        String savedPlaylist = prefs.get(PREF_RESUME_PLAYLIST, null);
        if (initialTarget != null) {
            playlistCurrent[0] = initialTarget;
        } else if (savedPlaylist != null && playlistMaster.contains(savedPlaylist)) {
            playlistCurrent[0] = savedPlaylist;
        } else {
            playlistCurrent[0] = playlistMaster.get(0);
        }
        if (!playlistMaster.contains(playlistCurrent[0])) {
            playlistMaster.add(playlistCurrent[0]);
        }

        playlistViewItems.setAll(
                playlistMaster.stream()
                        .filter(s -> !s.equals(playlistCurrent[0]))
                        .collect(Collectors.toList()));

        playlistPill = dropdownUtil.createPlaylistPill(playlistCurrent[0]);
        dropdownUtil.updatePillVisual(playlistPill, playlistCurrent[0]);
        playlistDropdownCard = dropdownUtil.createDropdownCard(playlistViewItems, playlistCurrent, playlistMaster,
                playlistPill);

        HBox playlistHeaderBox = dropdownUtil.createPlaylistHeaderBox(playlistPill);

        // New Code
        Label sequencesLabel = new Label();
        sequencesLabel.textProperty().bind(
                LanguageManager.createStringBinding("label.sequencesTitle"));
        sequencesLabel.getStyleClass().add("section-heading-sequences");

        // New Code
        VBox rightColumn = new VBox(8);
        rightColumn.getChildren().addAll(sequencesLabel, playlistHeaderBox);

        HBox rightWrapper = new HBox(rightColumn);
        rightWrapper.setAlignment(Pos.TOP_RIGHT);

        globalTitleLabel = headerUtil.createPlayerTitle();
        Label titleCentered = globalTitleLabel;
        VBox centerContainer = headerUtil.createCenterContainer(titleCentered);
        HBox topRow = albumUtil.createTopRow(leftAlbumVBox, centerContainer, rightWrapper);

        Slider progressSlider = controlsUtil.createProgressSlider();
        globalProgressSlider = progressSlider;

        Label leftTime = controlsUtil.createTimeLabel(false);
        globalLeftTime = leftTime;
        Label rightTime = controlsUtil.createTimeLabel(true);
        globalRightTime = rightTime;
        HBox timesRow = controlsUtil.createTimesRow(leftTime, rightTime);
        HBox progressRow = controlsUtil.createProgressRow(progressSlider);
        VBox sliderContainer = controlsUtil.createSliderContainer(titleCentered, timesRow, progressRow);
        HBox controlsWrapper = controlsUtil.createControls(progressSlider, playlistPill);
        globalControlsWrapper = controlsWrapper;

        HBox bottomBar = controlsUtil.createBottomBar();
        globalBottomBar = bottomBar;

        Label downloadLabel = controlsUtil.getDownloadLabel(bottomBar);
        globalDownloadLabel = downloadLabel;

        if (downloadLabel != null) {
            bottomBar.getChildren().remove(downloadLabel);
            downloadLabel.setPadding(new javafx.geometry.Insets(6, 0, 0, 6));
            downloadLabel.getStyleClass().remove("download-label");
            downloadLabel.getStyleClass().add("download-label-left");
            leftAlbumVBox.getChildren().add(downloadLabel);
        }

        StackPane combinedBottom = new StackPane();
        bottomBar.setPickOnBounds(false);
        controlsWrapper.setPickOnBounds(false);
        combinedBottom.getChildren().addAll(bottomBar, controlsWrapper);
        StackPane.setAlignment(bottomBar, Pos.CENTER);

        VBox contentVBox = new VBox();
        contentVBox.setSpacing(0);
        contentVBox.getChildren().addAll(header, topRow, sliderContainer, combinedBottom);
        VBox.setVgrow(topRow, Priority.ALWAYS);

        BorderPane mainPane = new BorderPane();
        mainPane.getStyleClass().add("root");
        mainPane.setLeft(sidebar);
        mainPane.setCenter(contentVBox);

        Pane rootOverlay = new Pane();
        mainPane.setPrefSize(1200, 720);
        mainPane.prefWidthProperty().bind(rootOverlay.widthProperty());
        mainPane.prefHeightProperty().bind(rootOverlay.heightProperty());

        rootOverlay.getChildren().addAll(mainPane, playlistDropdownCard);

        Scene scene = new Scene(rootOverlay, 1200, 720);
        scene.getStylesheets().add(getClass().getResource("/styles/style.css").toExternalForm());
        playlistDropdownCard.getStylesheets().add(scene.getStylesheets().get(0));

        headerUtil.loadFonts(getClass());
        scene.getRoot().setStyle("-fx-font-family: 'Poppins', 'Noto Sans', 'Noto Sans JP', 'Noto Sans SC', 'Noto Sans" +
                " Arabic', 'Noto Sans Devanagari';");
        albumUtil.bindImageSize(img, scene, progressRow, titleCentered);

        dropdownUtil.setupDropdownHandlersWithValidation(
                playlistPill,
                playlistDropdownCard,
                playlistMaster,
                playlistViewItems,
                playlistCurrent,
                scene,
                rootOverlay,
                img,
                this::hideDropdown,
                selectedPlaylistName -> {
                    PlaylistSequence selectedSeq = findSequenceByTitle(selectedPlaylistName);
                    if (selectedSeq != null && (selectedSeq.isNormal() || selectedSeq.isDefault())) {
                        PlaylistSequence activeScheduled = getActiveScheduledSequence();
                        if (activeScheduled != null) {
                            Platform.runLater(() -> {
                                String lang = LanguageManager.getLangCode();
                                String alertTitle = "es".equals(lang) ? "Secuencia Programada Activa" : "Scheduled Sequence Active";
                                String alertHeader = "es".equals(lang) ? "No se puede activar la secuencia normal" : "Cannot activate normal sequence";
                                String alertMessage = "es".equals(lang)
                                        ? "La secuencia programada \"" + activeScheduled.getTitle() + "\" está activa actualmente.\nPara activar una secuencia normal, primero debe quitar la programación de la secuencia activa."
                                        : "The scheduled sequence \"" + activeScheduled.getTitle() + "\" is currently active.\nTo activate a normal sequence, you must first remove the schedule from the active sequence.";

                                Alert alert = new Alert(Alert.AlertType.WARNING);
                                alert.setTitle(alertTitle);
                                alert.setHeaderText(alertHeader);
                                alert.setContentText(alertMessage);
                                alert.showAndWait();
                            });
                            return false;
                        }

                        if (selectedSeq.isDefault()) {
                            asyncExecutor.submit(() -> apiService.deactivateNormalSequence());
                            for (PlaylistSequence s : currentSequences) {
                                s.setActiveNormal(false);
                            }
                        } else {
                            if (selectedSeq.getId() != null) {
                                final int sId = selectedSeq.getId();
                                asyncExecutor.submit(() -> apiService.activateNormalSequence(sId));
                            }
                            for (PlaylistSequence s : currentSequences) {
                                s.setActiveNormal(s == selectedSeq);
                            }
                        }
                    }

                    prefs.remove(PREF_RESUME_PLAYLIST);
                    prefs.remove(PREF_RESUME_TRACK_ID);
                    prefs.remove(PREF_RESUME_TIME);
                    switchToSequenceWithFade(selectedPlaylistName);
                    return true;
                });

        primaryStage.titleProperty().bind(
                LanguageManager.createStringBinding("app.title"));
        primaryStage.setScene(scene);
        primaryStage.setMinWidth(1150);
        primaryStage.setMinHeight(650);

        primaryStage.setOnCloseRequest(event -> {
            event.consume();
            String lang = com.musicplayer.scamusica.manager.LanguageManager.getLangCode();
            String title = "es".equals(lang) ? "¿Está seguro de cerrar la App?" : "Are you sure you want to close the App?";
            String subtitle = "es".equals(lang) ? "Se detendrá la reproducción de música" : "Music playback will stop";

            new LeavingPopup().show(primaryStage, title, subtitle, new LeavingPopup.Callback() {
                @Override
                public void onYes() {
                    shutdownApp();
                    javafx.application.Platform.exit();
                    System.exit(0);
                }

                @Override
                public void onNo() {
                }
            });
        });

        // REMOVED primaryStage.show() here to defer rendering until playlist is ready


        Platform.runLater(() -> {
            Slider volumeSlider = controlsUtil.getVolumeSlider(bottomBar);

            double savedVolume = prefs.getDouble(PREF_VOLUME, 70.0);
            volumeSlider.setValue(savedVolume);
            audioPlayer.setVolume((int) savedVolume);
            if (crossfadeEngine != null) {
                crossfadeEngine.setTargetVolume((int) savedVolume);
            }

            volumeSlider.valueProperty().addListener((obs, oldVal, newVal) -> {
                if (adPlayer != null && adPlayer.isPlayingAd()) {
                    audioPlayer.setVolume(newVal.intValue());
                    return;
                }
                prefs.putDouble(PREF_VOLUME, newVal.doubleValue());
                audioPlayer.setVolume(newVal.intValue());
                if (crossfadeEngine != null) {
                    crossfadeEngine.setTargetVolume(newVal.intValue());
                }
            });

            progressSlider.setOnMouseReleased(e -> {
                float pos = (float) (progressSlider.getValue() / 100.0);
                audioPlayer.seek((float) pos);
            });

            currentPlaylistName = playlistCurrent[0];
            try {
                loadPlaylistAndStart(
                        playlistCurrent[0],
                        albumHeading,
                        titleCentered,
                        progressSlider,
                        leftTime,
                        rightTime,
                        controlsWrapper,
                        bottomBar,
                        downloadLabel,
                        true);

                setupBigPlayBehaviour(
                        albumHeading,
                        titleCentered,
                        controlsWrapper,
                        progressSlider,
                        leftTime,
                        rightTime,
                        bottomBar,
                        downloadLabel);

            } catch (URISyntaxException e) {
                throw new RuntimeException(e);
            }

            Button forwardBtn = null;
            HBox forwardBox = null;
            try {
                forwardBox = (HBox) controlsWrapper.getChildren().get(2);
                forwardBtn = (Button) forwardBox.getChildren().get(0);
            } catch (Exception ex) {
                forwardBtn = (Button) controlsWrapper.lookup("#forwardButton");
            }

            if (forwardBtn != null) {
                final Button finalForwardBtn = forwardBtn;
                javafx.event.EventHandler<javafx.scene.input.MouseEvent> fwdHandler = e -> {
                    e.consume();
                    finalForwardBtn.getStyleClass().add("control-active");
                    Platform.runLater(() -> finalForwardBtn.getStyleClass().remove("control-active"));

                    try {
                        playNextTrack(
                                albumHeading,
                                titleCentered,
                                progressSlider,
                                leftTime,
                                rightTime,
                                controlsWrapper,
                                bottomBar,
                                downloadLabel);
                    } catch (Exception ex) {
                        ex.printStackTrace();
                    }
                };

                finalForwardBtn.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, fwdHandler);
                if (forwardBox != null) {
                    forwardBox.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, fwdHandler);
                }
            }
        });

        // 🔥 START QUEUE WORKER
        queueWorkerThread = new Thread(() -> {
            while (running) {
                try {
                    Runnable task = operationQueue.take();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        });

        queueWorkerThread.setDaemon(true);
        queueWorkerThread.start();

        // 🔥 START SCHEDULER
        schedular = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SyncScheduler");
            t.setDaemon(true);
            return t;
        });

        schedular.scheduleAtFixedRate(() -> {
            operationQueue.add(() -> {
                if (!NetworkMonitor.getInstance().isOnline()) {
                    AppLogger.log("[SYNC] Offline — skipping server sync");
                    return;
                }
                try {
                    syncWithServer();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
        }, 30, 300, java.util.concurrent.TimeUnit.SECONDS); // 300s = 5 minutes

        schedular.scheduleAtFixedRate(() -> {
            try {
                checkAndApplySequenceSchedule();
            } catch (Exception e) {
                AppLogger.log("[SequenceScheduler] Error: " + e.getMessage());
            }
        }, 15, 30, java.util.concurrent.TimeUnit.SECONDS);

        // Start WebSocket listener for real-time remote Normal Sequence commands
        try {
            WebSocketListener.getInstance().setMessageHandler(msg -> {
                try {
                    if (!msg.has("type")) return;
                    String type = msg.get("type").getAsString();
                    if ("ACTIVATE_NORMAL_SEQUENCE".equals(type) || "DEACTIVATE_NORMAL_SEQUENCE".equals(type)) {
                        Integer targetPlayerId = msg.has("playerId") && !msg.get("playerId").isJsonNull()
                                ? msg.get("playerId").getAsInt() : null;
                        Integer selfPlayerId = com.musicplayer.scamusica.manager.SessionManager.getUserId();
                        if (targetPlayerId != null && selfPlayerId != null && !targetPlayerId.equals(selfPlayerId)) {
                            return; // Event intended for a different player
                        }
                    }
                    if ("ACTIVATE_NORMAL_SEQUENCE".equals(type)) {
                        String targetTitle = msg.has("sequenceTitle") && !msg.get("sequenceTitle").isJsonNull()
                                ? msg.get("sequenceTitle").getAsString() : null;
                        if (targetTitle != null && !targetTitle.equals(currentPlaylistName)) {
                            PlaylistSequence activeScheduled = getActiveScheduledSequence();
                            if (activeScheduled == null) {
                                AppLogger.log("[WS] Received ACTIVATE_NORMAL_SEQUENCE: " + targetTitle);
                                apiService.clearCache();
                                if (currentSequences != null) {
                                    for (PlaylistSequence s : currentSequences) {
                                        s.setActiveNormal(targetTitle.equals(s.getTitle()));
                                    }
                                }
                                Platform.runLater(() -> switchToSequenceWithFade(targetTitle));
                            } else {
                                AppLogger.log("[WS] Blocked normal activation because scheduled sequence is active: " + activeScheduled.getTitle());
                            }
                        }
                    } else if ("DEACTIVATE_NORMAL_SEQUENCE".equals(type)) {
                        AppLogger.log("[WS] Received DEACTIVATE_NORMAL_SEQUENCE");
                        apiService.clearCache();
                        if (currentSequences != null) {
                            for (PlaylistSequence s : currentSequences) {
                                s.setActiveNormal(false);
                            }
                        }
                        String fallbackTitle = resolveTargetSequenceTitle();
                        if (fallbackTitle != null && !fallbackTitle.equals(currentPlaylistName)) {
                            Platform.runLater(() -> switchToSequenceWithFade(fallbackTitle));
                        }
                    }
                } catch (Exception e) {
                    AppLogger.log("[WS] Error handling message: " + e.getMessage());
                }
            });
            schedular.schedule(() -> WebSocketListener.getInstance().start(), 5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception wsEx) {
            AppLogger.log("[PlayerController] Failed to initialize WebSocketListener: " + wsEx.getMessage());
        }

        initVolumeScheduler();
    }

    private PlaylistSequence findSequenceByTitle(String title) {
        if (title == null || currentSequences == null) return null;
        for (PlaylistSequence seq : currentSequences) {
            if (title.equals(seq.getTitle())) {
                return seq;
            }
        }
        return null;
    }

    private PlaylistSequence getActiveScheduledSequence() {
        if (currentSequences == null || currentSequences.isEmpty()) return null;
        java.time.LocalTime now = java.time.LocalTime.now(java.time.ZoneId.of("UTC"));
        for (PlaylistSequence seq : currentSequences) {
            if (seq.isScheduled() && seq.getStartTime() != null && seq.getEndTime() != null) {
                try {
                    java.time.LocalTime start = java.time.LocalTime.parse(seq.getStartTime());
                    java.time.LocalTime end = java.time.LocalTime.parse(seq.getEndTime());
                    boolean isActive = start.isBefore(end)
                            ? (!now.isBefore(start) && now.isBefore(end))
                            : (!now.isBefore(start) || now.isBefore(end));
                    if (isActive) {
                        return seq;
                    }
                } catch (Exception e) {
                    AppLogger.log("[SequenceScheduler] Failed to parse sequence time: " + e.getMessage());
                }
            }
        }
        return null;
    }

    private PlaylistSequence getActiveNormalSequence() {
        if (currentSequences == null || currentSequences.isEmpty()) return null;
        for (PlaylistSequence seq : currentSequences) {
            if (seq.isNormal() && seq.isActiveNormal()) {
                return seq;
            }
        }
        return null;
    }

    private List<String> getSelectableDropdownTitles() {
        List<String> titles = new ArrayList<>();
        if (currentSequences == null || currentSequences.isEmpty()) return titles;

        PlaylistSequence activeScheduled = getActiveScheduledSequence();
        String activeScheduledTitle = (activeScheduled != null) ? activeScheduled.getTitle() : null;

        for (PlaylistSequence seq : currentSequences) {
            if (seq.getTitle() == null || seq.getTitle().trim().isEmpty()) continue;
            if (seq.isNormal() || seq.isDefault()) {
                if (!titles.contains(seq.getTitle())) {
                    titles.add(seq.getTitle());
                }
            } else if (seq.isScheduled() && activeScheduledTitle != null && activeScheduledTitle.equals(seq.getTitle())) {
                if (!titles.contains(seq.getTitle())) {
                    titles.add(seq.getTitle());
                }
            }
        }
        return titles;
    }

    private String resolveTargetSequenceTitle() {
        if (currentSequences == null || currentSequences.isEmpty()) return null;

        // 1. Active scheduled sequence takes highest priority
        PlaylistSequence activeScheduled = getActiveScheduledSequence();
        if (activeScheduled != null && activeScheduled.getTitle() != null) {
            return activeScheduled.getTitle();
        }

        // 2. Explicitly activated normal sequence
        PlaylistSequence activeNormal = getActiveNormalSequence();
        if (activeNormal != null && activeNormal.getTitle() != null) {
            return activeNormal.getTitle();
        }

        // 3. Default sequence fallback when nothing is scheduled or activated
        for (PlaylistSequence seq : currentSequences) {
            if (seq.isDefault() && seq.getTitle() != null) {
                return seq.getTitle();
            }
        }

        // 4. First non-scheduled sequence, or first sequence
        for (PlaylistSequence seq : currentSequences) {
            if (!seq.isScheduled() && seq.getTitle() != null) {
                return seq.getTitle();
            }
        }
        return currentSequences.get(0).getTitle();
    }

    private void checkAndApplySequenceSchedule() {
        if (currentSequences == null || currentSequences.isEmpty()) return;
        if (adPlayer != null && adPlayer.isPlayingAd()) return;

        PlaylistSequence activeScheduled = getActiveScheduledSequence();
        if (activeScheduled != null && activeScheduled.getTitle() != null) {
            if (!activeScheduled.getTitle().equals(currentPlaylistName)) {
                AppLogger.log("[SequenceScheduler] Scheduled time reached! Switching to sequence: " + activeScheduled.getTitle());
                Platform.runLater(() -> switchToSequenceWithFade(activeScheduled.getTitle()));
            }
        } else {
            PlaylistSequence currentSeq = findSequenceByTitle(currentPlaylistName);
            if (currentSeq != null && currentSeq.isScheduled()) {
                String fallback = resolveTargetSequenceTitle();
                if (fallback != null && !fallback.equals(currentPlaylistName)) {
                    AppLogger.log("[SequenceScheduler] Scheduled sequence ended. Switching to: " + fallback);
                    Platform.runLater(() -> switchToSequenceWithFade(fallback));
                }
            }
        }
    }

    private boolean isAdPlayingOrResuming() {
        return adPlayer != null && adPlayer.isPlayingAd();
    }

    private void switchToSequenceWithFade(String nextSequence) {
        if (nextSequence == null || nextSequence.equals(currentPlaylistName) || isSequenceSwitching) return;
        if (isAdPlayingOrResuming()) {
            pendingSequenceAfterAd = nextSequence;
            AppLogger.log("[SequenceSwitch] Ad is currently playing — deferring sequence switch until ad finishes: " + nextSequence);
            return;
        }
        isSequenceSwitching = true;

        CvlcAudioPlayer activeMp = (crossfadeEngine != null && crossfadeEngine.getActivePlayer() != null)
                ? crossfadeEngine.getActivePlayer()
                : audioPlayer;

        boolean isPlaying = false;
        try {
            isPlaying = activeMp != null && activeMp.isPlaying();
        } catch (Exception ignored) {}

        final boolean wasPlaying = isPlaying;

        Thread fadeThread = new Thread(() -> {
            try {
                List<PlaylistTrack> fetchedTracks = null;
                List<Integer> downloadSeq = null;
                String seqSig = null;
                try {
                    fetchedTracks = apiService.fetchTracksForGenre(nextSequence);
                    downloadSeq = apiService.fetchDownloadSequenceForGenre(nextSequence);
                    seqSig = apiService.fetchSequenceSignature(nextSequence);
                } catch (Exception ignored) {}
                final String finalSeqSig = seqSig;

                if (!wasPlaying || crossfadeEngine == null || fetchedTracks == null || fetchedTracks.isEmpty()) {
                    Platform.runLater(() -> {
                        try {
                            switchToSequence(nextSequence);
                        } finally {
                            isSequenceSwitching = false;
                        }
                    });
                    return;
                }

                if (downloadSeq == null) {
                    downloadSeq = new ArrayList<>();
                }

                final List<PlaylistTrack> reorderedTracks = new ArrayList<>(fetchedTracks);
                reorderTracksBySequence(reorderedTracks, downloadSeq);
                final PlaylistTrack firstTrack = reorderedTracks.get(0);
                final List<Integer> finalDownloadSeq = downloadSeq;

                String mediaPath = null;
                File tempFile = null;
                try {
                    File encryptedFile = new File(SONGS_DIR, "song-" + firstTrack.getId() + ".dat");
                    if (encryptedFile.exists() && encryptedFile.length() > 10_000) {
                        tempFile = decryptToTemp(encryptedFile);
                        mediaPath = tempFile.getAbsolutePath();
                    } else if (NetworkMonitor.getInstance().isOnline() && firstTrack.getUrl() != null) {
                        String safeUrl = encodeMediaUrl(firstTrack.getUrl());
                        if (!safeUrl.contains(".mp3")) {
                            safeUrl += "?ext=.mp3";
                        }
                        mediaPath = safeUrl;
                    }
                } catch (Exception ex) {
                    AppLogger.log("[SequenceCrossfade] Failed to prepare first track: " + ex.getMessage());
                }

                if (mediaPath == null) {
                    Platform.runLater(() -> {
                        try {
                            switchToSequence(nextSequence);
                        } finally {
                            isSequenceSwitching = false;
                        }
                    });
                    return;
                }

                final String finalMediaPath = mediaPath;
                final File finalTempFile = tempFile;
                final int targetUiVol = Math.max(0, Math.min(100, (int) prefs.getDouble(PREF_VOLUME, 70.0)));

                Platform.runLater(() -> {
                    try {
                        AppLogger.log("[SequenceCrossfade] Crossfading smoothly into sequence: " + nextSequence
                                + " (first track: " + firstTrack.getTitle() + ")");

                        crossfadeEngine.cancelCrossfade(true);

                        currentPlaylistName = nextSequence;
                        playlistCurrent[0] = nextSequence;

                        if (playlistPill != null) {
                            Label textLabel = (Label) playlistPill.getChildren().get(0);
                            textLabel.setText(nextSequence);
                            dropdownUtil.updatePillVisual(playlistPill, nextSequence);
                        }

                        List<String> selectable = getSelectableDropdownTitles();
                        if (!selectable.isEmpty()) {
                            playlistMaster.clear();
                            playlistMaster.addAll(selectable);
                        }
                        playlistViewItems.setAll(
                                playlistMaster.stream()
                                        .filter(s -> !s.equals(playlistCurrent[0]))
                                        .collect(Collectors.toList()));

                        if (downloadManager != null) {
                            downloadManager.stop();
                            downloadManager = null;
                        }

                        synchronized (playQueue) {
                            playQueue.clear();
                            playQueue.addAll(reorderedTracks);
                            currentTrackIndex = -1; // onCrossfadeStarted increments to 0
                        }
                        lastServerIds.clear();
                        lastSequenceSignature = finalSeqSig;
                        currentDownloadSequence = new ArrayList<>(finalDownloadSeq);

                        idToStyleMap.clear();
                        for (PlaylistTrack t : reorderedTracks) {
                            idToStyleMap.put(t.getId(), t.getFolderTitle());
                        }
                        recomputeGlobalCountAndUpdateUI();

                        Set<Integer> validIds = new HashSet<>(finalDownloadSeq);
                        currentGenreTotalFiles = validIds.size();
                        currentGenreDownloadedCount.set(countExistingSongFiles(validIds));
                        updateGenreDownloadLabel(globalDownloadLabel);

                        if (!finalDownloadSeq.isEmpty()) {
                            downloadManager = new DownloadManager(SONGS_DIR, new DownloadManager.DownloadListener() {
                                @Override public void onDownloadStarted(int songId, File outputFile) {
                                    currentFileProgressFraction = 0.0;
                                    updateGenreDownloadLabel(globalDownloadLabel);
                                }
                                @Override public void onDownloadProgress(int songId, long bytesDownloaded, long contentLength) {
                                    if (contentLength > 0) {
                                        currentFileProgressFraction = Math.min(1.0, (double) bytesDownloaded / contentLength);
                                        updateGenreDownloadLabel(globalDownloadLabel);
                                    }
                                }
                                @Override public void onDownloadCompleted(int songId, File outputFile) {
                                    asyncExecutor.submit(() -> {
                                        recomputeGlobalCountAndUpdateUI();
                                        currentGenreDownloadedCount.incrementAndGet();
                                        Platform.runLater(() -> {
                                            currentFileProgressFraction = 0.0;
                                            updateGenreDownloadLabel(globalDownloadLabel);
                                        });
                                    });
                                }
                                @Override public void onDownloadSkipped(int songId, File existingFile) {}
                                @Override public void onDownloadFailed(int songId, Exception ex) {}
                                @Override public void onAllDownloadsFinished() {}
                                @Override public void onCancelled() {}
                            });
                            downloadManager.start();
                            for (PlaylistTrack pt : reorderedTracks) {
                                if (pt != null && pt.getId() != null && pt.getUrl() != null) {
                                    downloadManager.registerFallbackUrl(pt.getId(), pt.getUrl());
                                }
                            }
                            for (Integer id : finalDownloadSeq) {
                                downloadManager.queueDownload(id);
                            }
                        }

                        crossfadeEngine.setTargetVolume(targetUiVol);
                        crossfadeEngine.prepareNextTrack(firstTrack, finalMediaPath, finalTempFile);
                        crossfadeEngine.startCrossfade(2500);
                    } catch (Exception e) {
                        AppLogger.log("[SequenceCrossfade] Crossfade error, falling back: " + e.getMessage());
                        switchToSequence(nextSequence);
                    } finally {
                        isSequenceSwitching = false;
                    }
                });
            } catch (Exception e) {
                isSequenceSwitching = false;
            }
        }, "Sequence-Fade-Thread");
        fadeThread.setDaemon(true);
        fadeThread.start();
    }

    private void switchToSequence(String nextSequence) {
        if (nextSequence == null || nextSequence.equals(currentPlaylistName)) return;
        if (isAdPlayingOrResuming()) {
            pendingSequenceAfterAd = nextSequence;
            AppLogger.log("[SequenceSwitch] Ad is currently playing — deferring sequence switch until ad finishes: " + nextSequence);
            return;
        }

        currentPlaylistName = nextSequence;
        playlistCurrent[0] = nextSequence;
        final String finalNextSeq = nextSequence;

        if (downloadManager != null) {
            downloadManager.stop();
            downloadManager = null;
        }

        Platform.runLater(() -> {
            try {
                if (playlistPill != null) {
                    Label textLabel = (Label) playlistPill.getChildren().get(0);
                    textLabel.setText(finalNextSeq);
                    dropdownUtil.updatePillVisual(playlistPill, finalNextSeq);
                }

                playQueue.clear();

                loadPlaylistAndStart(
                        finalNextSeq,
                        globalAlbumHeading,
                        globalTitleLabel,
                        globalProgressSlider,
                        globalLeftTime,
                        globalRightTime,
                        globalControlsWrapper,
                        globalBottomBar,
                        globalDownloadLabel,
                        true
                );

                List<String> selectable = getSelectableDropdownTitles();
                if (!selectable.isEmpty()) {
                    playlistMaster.clear();
                    playlistMaster.addAll(selectable);
                }
                playlistViewItems.setAll(
                        playlistMaster.stream()
                                .filter(s -> !s.equals(playlistCurrent[0]))
                                .collect(Collectors.toList()));
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    private void initVolumeScheduler() {
        asyncExecutor.submit(() -> {
            try {
                volumeSettings = apiService.fetchVolumeSettings();
                if (volumeSettings != null) {
                    currentAdVolume = volumeSettings.getAdVolume() != null ? volumeSettings.getAdVolume() : 100;
                }
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Failed to fetch initial volume settings: " + e.getMessage());
            }

            try {
                currentCrossfadeSettings = apiService.fetchCrossfadeSettings();
                if (currentCrossfadeSettings != null && crossfadeEngine != null) {
                    crossfadeEngine.setCrossfadeEnabled(currentCrossfadeSettings.isCrossfadeEnabled());
                    crossfadeEngine.setCrossfadeDuration(currentCrossfadeSettings.getCrossfadeDuration());
                    AppLogger.log("[PlayerController] Crossfade init: " + currentCrossfadeSettings);
                } else if (crossfadeEngine != null) {
                    crossfadeEngine.setCrossfadeEnabled(false);
                    crossfadeEngine.setCrossfadeDuration(
                            CrossfadeSettings.DEFAULT_DURATION);
                }
            } catch (Exception e) {
                AppLogger.log("[PlayerController] Failed to init crossfade settings: " + e.getMessage());
            }
        });

        Runnable volumeTask = () -> {
            try {
                if (volumeSettings == null)
                    return;

                java.time.LocalTime now = java.time.LocalTime.now(java.time.ZoneId.of("UTC"));
                com.musicplayer.scamusica.model.VolumeSchedule activeSchedule = null;

                if (volumeSettings.getSchedules() != null) {
                    for (com.musicplayer.scamusica.model.VolumeSchedule schedule : volumeSettings.getSchedules()) {
                        try {
                            java.time.LocalTime start = java.time.LocalTime.parse(schedule.getStartTime());
                            java.time.LocalTime end = java.time.LocalTime.parse(schedule.getEndTime());
                            
                            boolean isActive = false;
                            if (start.isBefore(end)) {
                                isActive = !now.isBefore(start) && now.isBefore(end);
                            } else {
                                isActive = !now.isBefore(start) || now.isBefore(end);
                            }
                            
                            if (isActive) {
                                activeSchedule = schedule;
                                break;
                            }
                        } catch (Exception ex) {
                            AppLogger.log("[VolumeScheduler] Failed to parse schedule time: " + ex.getMessage());
                        }
                    }
                }

                if (adPlayer != null && adPlayer.isPlayingAd()) {
                    return; // Skip applying volume adjustments during ad playback
                }

                Integer targetScheduleId = activeSchedule != null ? activeSchedule.getId() : null;

                final boolean isVolumeFromAdmin = volumeSettings.getMusicVolume() != null &&
                        volumeSettings.getVolumeSource() != null &&
                        ("admin".equalsIgnoreCase(volumeSettings.getVolumeSource()) || 
                         "group".equalsIgnoreCase(volumeSettings.getVolumeSource()) || 
                         "player".equalsIgnoreCase(volumeSettings.getVolumeSource()));
                final boolean isScheduleActive = activeSchedule != null;
                final boolean shouldDisableSlider = isVolumeFromAdmin || isScheduleActive;

                Platform.runLater(() -> {
                    try {
                        if (globalBottomBar != null) {
                            Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                            if (volumeSlider != null) {
                                volumeSlider.setDisable(shouldDisableSlider);
                            }
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });

                int newMusicVolume = activeSchedule != null && activeSchedule.getMusicVolume() != null
                        ? activeSchedule.getMusicVolume()
                        : (volumeSettings.getMusicVolume() != null ? volumeSettings.getMusicVolume() : 100);
                int newAdVolume = activeSchedule != null && activeSchedule.getAdVolume() != null
                        ? activeSchedule.getAdVolume()
                        : (volumeSettings.getAdVolume() != null ? volumeSettings.getAdVolume() : 100);
                
                currentAdVolume = newAdVolume;

                int currentSetVol = (int) prefs.getDouble(PREF_VOLUME, 100.0);
                
                int actualVlcVol = audioPlayer != null ? audioPlayer.getVolume() : -1;
                boolean vlcVolumeDrifted = (actualVlcVol >= 0 && Math.abs(actualVlcVol - newMusicVolume) > 2);
                boolean volumeNeedsUpdate = (newMusicVolume != currentSetVol) || vlcVolumeDrifted;
                
                boolean scheduleChanged = isFirstVolumeApply || !java.util.Objects.equals(currentScheduleId, targetScheduleId);

                if (scheduleChanged || (shouldDisableSlider && volumeNeedsUpdate)) {
                    currentScheduleId = targetScheduleId;
                    isFirstVolumeApply = false;

                    AppLogger.log("[VolumeScheduler] Applying new volume settings: Music=" + newMusicVolume + ", Ad="
                            + newAdVolume);
                    AppLogger.log("[VolumeScheduler] Song volume updated to: " + newMusicVolume);
                    AppLogger.log("[VolumeScheduler] Ad volume updated to: " + newAdVolume);

                    Platform.runLater(() -> {
                        prefs.putDouble(PREF_VOLUME, newMusicVolume);
                        if (audioPlayer != null) {
                            audioPlayer.setVolume(newMusicVolume);
                        }
                        if (crossfadeEngine != null) {
                            crossfadeEngine.setTargetVolume(newMusicVolume);
                        }
                        if (globalBottomBar != null) {
                            Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                            if (volumeSlider != null) {
                                volumeSlider.setValue(newMusicVolume);
                            }
                        }
                    });
                }

            } catch (Exception e) {
                AppLogger.log("[VolumeScheduler] Error in schedule loop: " + e.getMessage());
            }
        };

        long initialDelaySeconds = 60 - java.time.LocalTime.now(java.time.ZoneId.of("UTC")).getSecond();
        schedular.scheduleAtFixedRate(volumeTask, initialDelaySeconds, 60, java.util.concurrent.TimeUnit.SECONDS);
        // Also run it immediately once on startup
        schedular.schedule(volumeTask, 2, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void syncWithServer() {
        if (!running)
            return;

        PlaylistApiService apiService = null;
        try {
            apiService = new PlaylistApiService();

            if (!NetworkMonitor.getInstance().isOnline())
                return;

            try {
                syncAdsFromServer(apiService);
            } catch (Exception e) {
                AppLogger.log("[SYNC] syncAdsFromServer failed: " + e.getMessage());
            }

            // ✅ Playlist sequences sync with Auto-Switch (Scheduled -> Active Normal -> Default)
            try {
                apiService.clearCache();
                List<PlaylistSequence> fetchedSequences = apiService.fetchPlaylistSequences();
                List<PlaylistSequence> serverSequences;

                if (fetchedSequences == null) {
                    serverSequences = new ArrayList<>();
                    serverSequences.add(new PlaylistSequence(null, "Default", null, null, "default", false));
                    AppLogger.log("[SYNC] API returned null sequences, falling back to Default sequence.");
                } else if (fetchedSequences.isEmpty()) {
                    AppLogger.log("[SYNC] API returned empty sequences (No sequence assigned).");
                    serverSequences = new ArrayList<>();
                } else {
                    serverSequences = fetchedSequences;
                }

                this.currentSequences = new ArrayList<>(serverSequences);
                List<String> serverTitles = serverSequences.stream()
                        .map(PlaylistSequence::getTitle)
                        .collect(Collectors.toList());

                if (serverTitles != null) {
                    if (serverTitles.isEmpty()) {
                        AppLogger.log("[SYNC] No sequence assigned. Clearing player and downloads.");

                        final List<String> emptyList = new ArrayList<>();
                        asyncExecutor.submit(() -> {
                            try {
                                cleanupOrphanedSongs(emptyList);
                            } catch (Exception e) {
                                AppLogger.log("[SYNC] Orphaned sequence cleanup failed: " + e.getMessage());
                            }
                        });

                        Platform.runLater(() -> {
                            try {
                                if (downloadManager != null) {
                                    downloadManager.stop();
                                    downloadManager = null;
                                }

                                stopPlayback(globalProgressSlider, globalLeftTime, globalRightTime, globalControlsWrapper, globalDownloadLabel);
                                playQueue.clear();
                                lastServerIds.clear();
                                lastSequenceSignature = null;
                                playlistMaster.clear();
                                playlistViewItems.clear();
                                currentPlaylistName = null;

                                if (playlistPill != null) {
                                    Label textLabel = (Label) playlistPill.getChildren().get(0);
                                    textLabel.setText("No Sequence");
                                }

                                globalTitleLabel.setText("No Songs");
                                globalAlbumHeading.setText("No Sequence Assigned");
                                setDefaultAlbumImage();

                                albumUtil.setSongCount(0);
                                totalDownloadedCounter.set(0);
                                currentGenreDownloadedCount.set(0);
                                currentGenreTotalFiles = 0;
                                if (globalDownloadLabel != null) {
                                    updateGenreDownloadLabel(globalDownloadLabel);
                                }

                                prefs.remove(PREF_RESUME_PLAYLIST);
                                prefs.remove(PREF_RESUME_TRACK_ID);
                                prefs.remove(PREF_RESUME_TIME);
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                        });

                        return; // Stop further sync
                    }

                    List<String> selectableTitles = getSelectableDropdownTitles();
                    String targetSequenceTitle = resolveTargetSequenceTitle();

                    boolean sequenceSwitched = false;
                    String nextSequence = null;

                    if (currentPlaylistName == null || !serverTitles.contains(currentPlaylistName)) {
                        if (targetSequenceTitle != null) {
                            nextSequence = targetSequenceTitle;
                            AppLogger.log("[SYNC] Current sequence missing/null. Switching to target: " + nextSequence);
                            sequenceSwitched = true;
                        }
                    } else if (targetSequenceTitle != null && !targetSequenceTitle.equals(currentPlaylistName)) {
                        nextSequence = targetSequenceTitle;
                        AppLogger.log("[SYNC] Active sequence state changed on server. Switching to: " + nextSequence);
                        sequenceSwitched = true;
                    }

                    if (!selectableTitles.equals(playlistMaster)) {
                        final List<String> updatedMaster = new ArrayList<>(selectableTitles);
                        Platform.runLater(() -> {
                            playlistMaster.clear();
                            playlistMaster.addAll(updatedMaster);
                            playlistViewItems.setAll(
                                    playlistMaster.stream()
                                            .filter(s -> !s.equals(playlistCurrent[0]))
                                            .collect(Collectors.toList()));
                        });
                        AppLogger.log("[SYNC] Selectable dropdown titles updated: " + selectableTitles.size());
                    }

                    // ✅ Cleanup orphaned sequence folders (runs on background thread)
                    final List<String> titlesForCleanup = new ArrayList<>(serverTitles);
                    asyncExecutor.submit(() -> {
                        try {
                            cleanupOrphanedSongs(titlesForCleanup);
                        } catch (Exception e) {
                            AppLogger.log("[SYNC] Orphaned sequence cleanup failed: " + e.getMessage());
                        }
                    });

                    if (sequenceSwitched && nextSequence != null) {
                        final String finalNextSeq = nextSequence;
                        Platform.runLater(() -> switchToSequenceWithFade(finalNextSeq));
                        return; // Sequence switched, skip track sync for old sequence
                    }

                    Platform.runLater(() -> {
                        if (playlistPill != null && playlistCurrent[0] != null) {
                            dropdownUtil.updatePillVisual(playlistPill, playlistCurrent[0]);
                        }
                    });
                }
            } catch (Exception e) {
                AppLogger.log("[SYNC] Playlist title sync failed: " + e.getMessage());
            }

            // Guard track sync: skip if no playlist is active
            if (currentPlaylistName == null)
                return;

            // ✅ Volume settings sync
            try {
                com.musicplayer.scamusica.model.VolumeSettings newVolumeSettings = apiService.fetchVolumeSettings();
                if (newVolumeSettings != null) {
                    volumeSettings = newVolumeSettings;
                    AppLogger.log("[SYNC] Volume settings updated.");
                }
            } catch (Exception e) {
                AppLogger.log("[SYNC] Volume settings sync failed: " + e.getMessage());
            }

            // ✅ Crossfade settings sync
            try {
                CrossfadeSettings newCS = apiService.fetchCrossfadeSettings();
                if (newCS != null) {
                    currentCrossfadeSettings = newCS;
                    if (crossfadeEngine != null) {
                        crossfadeEngine.setCrossfadeEnabled(newCS.isCrossfadeEnabled());
                        crossfadeEngine.setCrossfadeDuration(newCS.getCrossfadeDuration());
                        AppLogger.log("[SYNC] Crossfade updated: " + newCS);
                    }
                }
            } catch (Exception e) {
                AppLogger.log("[SYNC] Crossfade sync failed: " + e.getMessage());
            }

            // ============================================
            // TRACK SYNC FOR CURRENT SEQUENCE
            // ============================================

            List<PlaylistTrack> serverTracks = apiService.fetchTracksForGenre(currentPlaylistName);
            AppLogger.log("[SYNC] Server tracks count: " + (serverTracks != null ? serverTracks.size() : 0));

            if (serverTracks == null)
                return;

            List<Integer> serverDownloadSeq = apiService.fetchDownloadSequenceForGenre(currentPlaylistName);
            if (serverDownloadSeq != null) {
                currentDownloadSequence = new ArrayList<>(serverDownloadSeq);
            }
            
            for (PlaylistTrack t : serverTracks) {
                idToStyleMap.put(t.getId(), t.getFolderTitle());
            }

            String baseDownloadDir = System.getProperty("user.home") + File.separator + ".scamusica" + File.separator + "downloads";
            String genreFolderPath = SONGS_DIR;

            List<Integer> serverIds = serverTracks.stream()
                    .map(PlaylistTrack::getId)
                    .collect(Collectors.toList());

            String serverSig = apiService.fetchSequenceSignature(currentPlaylistName);
            List<Integer> sortedUniqueServerIds = serverIds.stream()
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList());

            if (serverSig != null) {
                if (serverSig.equals(lastSequenceSignature)) {
                    AppLogger.log("[SYNC] No changes detected");
                    return; // no change
                }
                lastSequenceSignature = serverSig;
                lastServerIds = sortedUniqueServerIds;
            } else {
                if (sortedUniqueServerIds.equals(lastServerIds)) {
                    AppLogger.log("[SYNC] No changes detected");
                    return; // no change
                }
                lastServerIds = sortedUniqueServerIds;
            }

            List<Integer> localIds;
            synchronized (playQueue) {
                localIds = playQueue.stream()
                        .map(PlaylistTrack::getId)
                        .collect(Collectors.toList());
            }

            java.util.Set<Integer> toAdd = new java.util.HashSet<>(serverIds);
            toAdd.removeAll(localIds);

            java.util.Set<Integer> toDelete = new java.util.HashSet<>(localIds);
            toDelete.removeAll(serverIds);

            AppLogger.log("[SYNC] To Add: " + toAdd);
            AppLogger.log("[SYNC] To Delete: " + toDelete);

            // 🔥 FIX: If downloadManager is null (was never created because 0 songs at startup)
            // and new songs are now available, trigger a full playlist reload which will
            // create the DownloadManager, queue downloads, and start playback automatically.
            if (downloadManager == null && !toAdd.isEmpty()) {
                AppLogger.log("[SYNC] DownloadManager is null but " + toAdd.size()
                        + " new tracks detected. Triggering full playlist reload for: " + currentPlaylistName);

                final String reloadPlaylistName = currentPlaylistName;
                Platform.runLater(() -> {
                    try {
                        loadPlaylistAndStart(
                                reloadPlaylistName,
                                globalAlbumHeading,
                                globalTitleLabel,
                                globalProgressSlider,
                                globalLeftTime,
                                globalRightTime,
                                globalControlsWrapper,
                                globalBottomBar,
                                globalDownloadLabel,
                                true
                        );

                        // Update dropdown items in case playlist list changed
                        playlistViewItems.setAll(
                                playlistMaster.stream()
                                        .filter(s -> !s.equals(playlistCurrent[0]))
                                        .collect(Collectors.toList()));

                    } catch (Exception e) {
                        e.printStackTrace();
                        AppLogger.log("[SYNC] Full reload after null downloadManager failed: " + e.getMessage());
                    }
                });
                return; // Skip the rest of sync — loadPlaylistAndStart handles everything
            }

            // ✅ ADD - Queue downloads for new unique files
            for (PlaylistTrack t : serverTracks) {
                if (toAdd.contains(t.getId())) {
                    if (downloadManager != null) {
                        if (t != null && t.getId() != null && t.getUrl() != null) {
                            downloadManager.registerFallbackUrl(t.getId(), t.getUrl());
                        }
                        downloadManager.queueDownload(t.getId());
                    }
                }
            }

            // Remember the currently playing track before we rebuild
            PlaylistTrack playingTrack = null;
            synchronized (playQueue) {
                if (currentTrackIndex >= 0 && currentTrackIndex < playQueue.size()) {
                    playingTrack = playQueue.get(currentTrackIndex);
                }

                // ✅ UPDATE UI COUNTERS USING ALREADY-FETCHED DOWNLOAD SEQUENCE
                if (currentDownloadSequence != null && !currentDownloadSequence.isEmpty()) {
                    final int total = new java.util.HashSet<>(currentDownloadSequence).size();
                    Platform.runLater(() -> {
                        currentGenreTotalFiles = total;
                        if (globalDownloadLabel != null) {
                            updateGenreDownloadLabel(globalDownloadLabel);
                        }
                    });
                }

                // ✅ REBUILD play queue to perfectly match the new sequence
                playQueue.clear();
                playQueue.addAll(serverTracks);
                reorderTracksBySequence(playQueue, currentDownloadSequence);

                if (playingTrack != null) {
                    int newIndex = -1;
                    for (int i = 0; i < playQueue.size(); i++) {
                        if (Objects.equals(playQueue.get(i).getId(), playingTrack.getId())) {
                            newIndex = i;
                            break;
                        }
                    }
                    if (newIndex != -1) {
                        currentTrackIndex = newIndex;
                    } else {
                        // Current track was removed, will be handled by DELETE block
                        // Default to -1 so that playNextTrack will start at index 0
                        currentTrackIndex = -1;
                    }
                }
                AppLogger.log("[SYNC] Rebuilt play queue to match updated sequence. New size: " + playQueue.size());
            }

            // ✅ DELETE
            if (!toDelete.isEmpty() && downloadManager != null) {
                downloadManager.removeFromQueue(toDelete);
            }
            for (Integer id : toDelete) {



                playQueue.removeIf(track -> Objects.equals(track.getId(), id));

                deleteSongFile(id);

                if (playingTrack != null && Objects.equals(playingTrack.getId(), id)) {
                    Platform.runLater(() -> {
                        try {
                            playNextTrack(null, null, null, null, null, null, null, null);
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    });
                }
            }

            // Update Total files count for UI
            try {
                if (currentDownloadSequence != null && !currentDownloadSequence.isEmpty()) {
                    currentGenreTotalFiles = new java.util.HashSet<>(currentDownloadSequence).size();
                } else {
                    currentGenreTotalFiles = serverTracks.size();
                }

                java.util.Set<Integer> validIds = new java.util.HashSet<>();
                if (currentDownloadSequence != null) {
                    validIds.addAll(currentDownloadSequence);
                } else {
                    for (PlaylistTrack t : serverTracks) validIds.add(t.getId());
                }

                int existingInGenre = countExistingSongFiles(validIds);
                currentGenreDownloadedCount.set(existingInGenre);

                recomputeGlobalCountAndUpdateUI();

                if (globalDownloadLabel != null) {
                    Platform.runLater(() -> {
                        updateGenreDownloadLabel(globalDownloadLabel);
                    });
                }
            } catch (Exception e) {
                AppLogger.log("[SYNC] Failed to update download sequence count: " + e.getMessage());
            }

        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            if (apiService != null) {
                apiService.clearCache();
            }
        }
    }

    private void initializeAdSystem() {
        AppLogger.log("[PlayerController] Initializing Ad System");
        apiService.clearCache();

        // 1. Create AdPlayer with listeners
        adPlayer = new AdPlayer(audioPlayer, new AdPlayer.AdPlaybackListener() {
            @Override
            public void onAdPlaybackStarted(Ad ad, com.musicplayer.scamusica.model.AdAudio adAudio) {
                if (crossfadeEngine != null) {
                    crossfadeEngine.cancelCrossfade(true);
                    AppLogger.log("[ADS] Crossfade cancelled for ad playback");
                }

                AppLogger.log("[AdPlayer] Ad started: "
                        + ad.getCampaignName());

                try {
                    com.musicplayer.scamusica.service.LogSyncService.getInstance()
                            .addAdLog(ad.getId(), ad.getCampaignName(), adAudio != null ? adAudio.getAdTitle() : null, adAudio != null ? adAudio.getAudioFile() : null);
                } catch (Exception syncEx) {
                    AppLogger.log("[AdPlayer] Ad log sync failed: " + syncEx.getMessage());
                }

                Platform.runLater(() -> {
                    try {
                        globalTitleLabel.setText("ADVERTISEMENT");
                        globalAlbumHeading.setText(ad.getCampaignName());

                        if (globalProgressSlider != null) {
                            globalProgressSlider.setDisable(true);
                            globalProgressSlider.setMouseTransparent(true);
                        }
                        if (globalControlsWrapper != null) {
                            globalControlsWrapper.setDisable(true);
                        }

                        setGenreSwitchEnabled(false);

                        if (globalBottomBar != null) {
                            Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                            if (volumeSlider != null) {
                                volumeSlider.setValue(currentAdVolume);
                            }
                        }

                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void onAdPlaybackFinished(Ad ad) {

                AppLogger.log("[AdPlayer] Ad finished: "
                        + ad.getCampaignName());

                prepareNextTrackForCrossfade();

                Platform.runLater(() -> {
                    try {

                        if (!playQueue.isEmpty() && currentTrackIndex >= 0 && currentTrackIndex < playQueue.size()) {
                            PlaylistTrack track = playQueue.get(currentTrackIndex);
                            globalTitleLabel.setText(track.getTitle());
                            globalAlbumHeading.setText(currentPlaylistName);
                        }

                        if (globalProgressSlider != null) {
                            globalProgressSlider.setDisable(false);
                            globalProgressSlider.setMouseTransparent(false);
                        }
                        if (globalControlsWrapper != null) {
                            globalControlsWrapper.setDisable(false);
                        }

                        setGenreSwitchEnabled(true);

                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void onSongPaused(String reason) {
                AppLogger.log("[AdPlayer] Song paused: " + reason);
            }

            @Override
            public void onSongResumed() {
                AppLogger.log("[AdPlayer] Song resuming after ad");

                if (pendingSequenceAfterAd != null) {
                    final String deferredSeq = pendingSequenceAfterAd;
                    pendingSequenceAfterAd = null;
                    AppLogger.log("[AdPlayer] Executing deferred sequence switch after ad: " + deferredSeq);
                    Platform.runLater(() -> {
                        int originalVol = (int) prefs.getDouble(PREF_VOLUME, 85.0);
                        if (audioPlayer != null) {
                            audioPlayer.setVolume(originalVol);
                        }
                        if (crossfadeEngine != null) {
                            crossfadeEngine.setTargetVolume(originalVol);
                        }
                        if (globalBottomBar != null && controlsUtil != null) {
                            Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                            if (volumeSlider != null) {
                                volumeSlider.setValue(originalVol);
                            }
                        }
                        switchToSequence(deferredSeq);
                    });
                    return;
                }

                Platform.runLater(() -> {
                    try {
                        if (!playQueue.isEmpty() && currentTrackIndex >= 0 && currentTrackIndex < playQueue.size()) {
                            PlaylistTrack track = playQueue.get(currentTrackIndex);

                            File encryptedFile = new File(SONGS_DIR, "song-" + track.getId() + ".dat");

                            if (encryptedFile.exists()) {
                                AppLogger
                                        .log("[AdPlayer] Resuming from local file: " + encryptedFile.getAbsolutePath());
                                asyncExecutor.submit(() -> {
                                    try {
                                        File tempFile = decryptToTemp(encryptedFile);
                                        synchronized (PlayerController.this) {
                                            if (currentTempFile != null && currentTempFile.exists()) {
                                                currentTempFile.delete();
                                            }
                                            currentTempFile = tempFile;
                                        }
                                        Platform.runLater(() -> {
                                            int originalVol = (int) prefs.getDouble(PREF_VOLUME, 85.0);
                                            long savedTime = adPlayer.getSavedSongTime();
                                            String startTimeOpt = ":start-time=" + (savedTime / 1000.0f);

                                            audioPlayer.setVolume(0);
                                            asyncExecutor.submit(() -> {
                                                try {
                                                    for (int i = 0; i < 50; i++) {
                                                        Platform.runLater(() -> {
                                                            try {
                                                                audioPlayer.setVolume(0);
                                                            } catch (Exception ex) {
                                                            }
                                                        });
                                                        Thread.sleep(30);
                                                    }
                                                } catch (Exception e) {
                                                }
                                            });

                                            audioPlayer.play(tempFile.getAbsolutePath(), savedTime);
                                            if (crossfadeEngine != null) {
                                                crossfadeEngine.setActiveTempFile(tempFile);
                                            }
                                            prepareNextTrackForCrossfade();
                                            audioPlayer.setVolume(0);

                                            schedular.schedule(() -> {
                                                asyncExecutor.submit(() -> {
                                                    try {
                                                        Platform.runLater(() -> {
                                                            try {
                                                                audioPlayer.setVolume(0);
                                                            } catch (Exception ex) {
                                                            }
                                                        });
                                                        int steps = 20;
                                                        for (int i = 1; i <= steps; i++) {
                                                            int currentVol = (int) (originalVol * ((double) i / steps));
                                                            Platform.runLater(() -> {
                                                                try {
                                                                    audioPlayer.setVolume(currentVol);
                                                                } catch (Exception ex) {
                                                                }
                                                            });
                                                            Thread.sleep(100);
                                                        }
                                                        Platform.runLater(() -> {
                                                            try {
                                                                AppLogger.log(
                                                                        "[PlayerController] Song volume restored to: "
                                                                                + originalVol);
                                                                audioPlayer.setVolume(originalVol);
                                                                if (globalBottomBar != null) {
                                                                    Slider volumeSlider = controlsUtil
                                                                            .getVolumeSlider(globalBottomBar);
                                                                    if (volumeSlider != null) {
                                                                        volumeSlider.setValue(originalVol);
                                                                    }
                                                                }
                                                            } catch (Exception ex) {
                                                            }
                                                        });
                                                    } catch (Exception e) {
                                                    }
                                                });
                                            }, 1500, TimeUnit.MILLISECONDS);
                                        });
                                    } catch (Exception e) {
                                        e.printStackTrace();
                                    }
                                });
                            } else if (NetworkMonitor.getInstance().isOnline()) {
                                AppLogger.log("[AdPlayer] Resuming from URL: " + track.getUrl());
                                int originalVol = (int) prefs.getDouble(PREF_VOLUME, 85.0);
                                long savedTime = adPlayer.getSavedSongTime();
                                String startTimeOpt = ":start-time=" + (savedTime / 1000.0f);

                                audioPlayer.setVolume(0);
                                asyncExecutor.submit(() -> {
                                    try {
                                        for (int i = 0; i < 50; i++) {
                                            Platform.runLater(() -> {
                                                try {
                                                    audioPlayer.setVolume(0);
                                                } catch (Exception ex) {
                                                }
                                            });
                                            Thread.sleep(30);
                                        }
                                    } catch (Exception e) {
                                    }
                                });

                                audioPlayer.play(encodeMediaUrl(track.getUrl()), savedTime);
                                if (crossfadeEngine != null) {
                                    crossfadeEngine.setActiveTempFile(null);
                                }
                                prepareNextTrackForCrossfade();
                                audioPlayer.setVolume(0);

                                schedular.schedule(() -> {
                                    asyncExecutor.submit(() -> {
                                        try {
                                            Platform.runLater(() -> {
                                                try {
                                                    audioPlayer.setVolume(0);
                                                } catch (Exception ex) {
                                                }
                                            });
                                            int steps = 20;
                                            for (int i = 1; i <= steps; i++) {
                                                int currentVol = (int) (originalVol * ((double) i / steps));
                                                Platform.runLater(() -> {
                                                    try {
                                                        audioPlayer.setVolume(currentVol);
                                                    } catch (Exception ex) {
                                                    }
                                                });
                                                Thread.sleep(100);
                                            }
                                            Platform.runLater(() -> {
                                                try {
                                                    AppLogger.log("[PlayerController] Song volume restored to: "
                                                            + originalVol);
                                                    audioPlayer.setVolume(originalVol);
                                                    if (globalBottomBar != null) {
                                                        Slider volumeSlider = controlsUtil
                                                                .getVolumeSlider(globalBottomBar);
                                                        if (volumeSlider != null) {
                                                            volumeSlider.setValue(originalVol);
                                                        }
                                                    }
                                                } catch (Exception ex) {
                                                }
                                            });
                                        } catch (Exception e) {
                                        }
                                    });
                                }, 1500, TimeUnit.MILLISECONDS);
                            } else {
                                AppLogger.log("[AdPlayer] Cannot resume — offline and no local file. Playing next.");
                                int musicVol = (int) prefs.getDouble(PREF_VOLUME, 85.0);
                                AppLogger.log("[AdPlayer] Restoring music volume to: " + musicVol);
                                audioPlayer.setVolume(musicVol);
                                if (globalBottomBar != null) {
                                    Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                                    if (volumeSlider != null) {
                                        volumeSlider.setValue(musicVol);
                                    }
                                }
                                playNextTrack(globalAlbumHeading, globalTitleLabel,
                                        globalProgressSlider, null, null,
                                        globalControlsWrapper, globalBottomBar, null);
                            }
                        } else {
                            AppLogger.log("[AdPlayer] No track to resume. Playing next.");
                            int musicVol = (int) prefs.getDouble(PREF_VOLUME, 85.0);
                            AppLogger.log("[AdPlayer] Restoring music volume to: " + musicVol);
                            audioPlayer.setVolume(musicVol);
                            if (globalBottomBar != null) {
                                Slider volumeSlider = controlsUtil.getVolumeSlider(globalBottomBar);
                                if (volumeSlider != null) {
                                    volumeSlider.setValue(musicVol);
                                }
                            }
                            playNextTrack(globalAlbumHeading, globalTitleLabel,
                                    globalProgressSlider, null, null,
                                    globalControlsWrapper, globalBottomBar, null);
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }

            @Override
            public void onPlaybackError(Exception ex) {
                AppLogger.log("[AdPlayer] Playback error: " + ex.getMessage());
            }
        });

        adPlayer.setAdVolumeSupplier(() -> currentAdVolume);

        // 2. Fetch ads from server
        try {
            PlaylistApiService api = new PlaylistApiService();
            allAds = api.fetchAds();

            AppLogger.log("[PlayerController] Total ads = " + allAds.size());

            for (Ad ad : allAds) {
                AppLogger.log("==============");
                AppLogger.log("Campaign: " + ad.getCampaignName());
                AppLogger.log("ScheduleType: " + ad.getScheduleType());
                AppLogger.log("PlayTimes: " + ad.getPlayTimes());
                AppLogger.log("ActiveDays: " + ad.getActiveDays());
            }

            if (allAds != null && !allAds.isEmpty()) {
                OfflineCache.saveAdSchedule(allAds);
                AdDownloadManager.downloadAllAds(allAds);
            }

            if (allAds == null) {
                allAds = new ArrayList<>();
            }
            AppLogger.log("[AdSystem] Loaded " + allAds.size() + " ads");
        } catch (Exception e) {
            AppLogger.log("[AdSystem] Failed to load ads online, trying cache...");
            allAds = OfflineCache.loadAdSchedule();
            AppLogger.log("[AdSystem] Loaded " + allAds.size() + " ads from cache");
        }

        // 3. Create scheduler with listeners
        adScheduler = new AdScheduler(allAds, new AdScheduler.AdScheduleListener() {
            @Override
            public void onAdsReady(List<Ad> ads) {
                AppLogger.log("[AdScheduler] " + ads.size() + " ads due to play");
                // Queue them for playback
                if (adPlayer != null) {
                    adPlayer.queueAds(ads);
                }
            }

            @Override
            public void onScheduleError(Exception ex) {
                AppLogger.log("[AdScheduler] Error: " + ex.getMessage());
            }
        });

        // 4. Start the scheduler
        adScheduler.start();
    }

    private void syncAdsFromServer(PlaylistApiService api) throws Exception {

        if (!NetworkMonitor.getInstance().isOnline()) {
            AppLogger.log("[SYNC] Offline — skipping ad sync");
            return;
        }

        List<Ad> serverAds = api.fetchAds();

        if (serverAds != null) {
            allAds = new ArrayList<>(serverAds);
            if (adScheduler != null) {
                adScheduler.updateAds(allAds);
            }
            OfflineCache.saveAdSchedule(allAds);
            if (!allAds.isEmpty()) {
                AdDownloadManager.downloadAllAds(allAds);
            }
            AdDownloadManager.cleanupOrphanedAdFiles(allAds);
            AppLogger.log("[SYNC] Ads updated: " + allAds.size() + " ads");
        }
    }

    private void deleteSongFile(int id) {
        try {
            Set<Integer> defaultSequenceIds = apiService.fetchDefaultSequenceSongIds();
            if (defaultSequenceIds == null || defaultSequenceIds.isEmpty()) {
                AppLogger.log("[DELETE] Could not fetch default sequence IDs, skipping deletion for safety.");
                return;
            }
            if (defaultSequenceIds.contains(id)) {
                AppLogger.log("[DELETE] Song " + id + " is in default sequence, keeping file.");
                return;
            }
        } catch (Exception e) {
            AppLogger.log("[DELETE] Error checking default sequence: " + e.getMessage());
            return;
        }

        File file = new File(SONGS_DIR, "song-" + id + ".dat");
        if (file.exists()) {
            AppLogger.log("[DELETE] Removing file for ID: " + id);
            file.delete();
        }
    }

    private void hideDropdown(VBox dropdownCard) {
        dropdownCard.setVisible(false);
        dropdownCard.setManaged(false);
    }

    private int countExistingSongFiles(Set<Integer> validSongIds) {
        File dir = new File(SONGS_DIR);
        if (!dir.exists() || !dir.isDirectory())
            return 0;
        File[] files = dir.listFiles();
        if (files == null)
            return 0;
        int c = 0;
        for (File f : files) {
            if (!f.isDirectory() && f.getName().startsWith("song-") && f.getName().endsWith(".dat")) {
                if (f.length() > 10_000) {
                    if (validSongIds == null) {
                        c++;
                    } else {
                        try {
                            String idStr = f.getName().substring(5, f.getName().length() - 4);
                            int songId = Integer.parseInt(idStr);
                            if (validSongIds.contains(songId)) c++;
                        } catch (NumberFormatException ignored) {}
                    }
                } else {
                    AppLogger.log("[PlayerController] Deleting incomplete file: " + f.getName() + " (" + f.length() + " bytes)");
                    f.delete();
                }
            }
        }
        return c;
    }

    private void recomputeGlobalCountAndUpdateUI() {
        Platform.runLater(() -> {
            File baseDir = new File(SONGS_DIR);
            if (!baseDir.exists()) {
                boolean created = baseDir.mkdirs();
                AppLogger.log("[PlayerController] Base dir created: " + created);
            }

            // Mac installer permissions fix
            baseDir.setWritable(true, false);
            baseDir.setReadable(true, false);
            baseDir.setExecutable(true, false);

            int globalExisting = countExistingSongFiles(null);
            totalDownloadedCounter.set(globalExisting);
            albumUtil.setSongCount(globalExisting);
        });
    }

    private Button getBigPlayButton(HBox controlsWrapper) {
        try {
            return (Button) ((StackPane) controlsWrapper.getChildren().get(1)).getChildren().get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private void updatePlayButtonState(HBox controlsWrapper) {
        Button bigPlayBtn = getBigPlayButton(controlsWrapper);
        if (bigPlayBtn == null)
            return;

        // We now support streaming fallback, so the play button should always be
        // enabled
        Platform.runLater(() -> bigPlayBtn.setDisable(false));
    }

    private void setGenreSwitchEnabled(boolean enabled) {
        if (playlistPill != null) {
            Platform.runLater(() -> playlistPill.setDisable(!enabled));
        }
        if (playlistDropdownCard != null) {
            Platform.runLater(() -> playlistDropdownCard.setDisable(!enabled));
        }
    }

    private void reorderTracksBySequence(List<PlaylistTrack> tracksToReorder, List<Integer> sequence) {
        if (sequence == null || sequence.isEmpty()) {
            java.util.Collections.shuffle(tracksToReorder);
            return;
        }

        // 1. Map ID to Track
        java.util.Map<Integer, PlaylistTrack> idToTrack = new java.util.HashMap<>();
        for (PlaylistTrack t : tracksToReorder) {
            idToTrack.put(t.getId(), t);
        }

        // 2. Reconstruct queue exactly as sequence specifies (allowing duplicates)
        List<PlaylistTrack> reordered = new ArrayList<>();
        java.util.Set<Integer> handledIds = new java.util.HashSet<>();

        for (Integer id : sequence) {
            PlaylistTrack t = idToTrack.get(id);
            if (t != null) {
                reordered.add(t);
                handledIds.add(id);
            }
        }

        // 3. Add any leftovers (e.g. if sequence was missing something)
        for (PlaylistTrack t : tracksToReorder) {
            if (!handledIds.contains(t.getId())) {
                reordered.add(t);
            }
        }

        tracksToReorder.clear();
        tracksToReorder.addAll(reordered);
    }

    private void loadPlaylistAndStart(String playlistName,
            Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel,
            boolean autoPlay) throws URISyntaxException {

        stopPlayback(progressSlider, leftTime, rightTime, controlsWrapper, downloadLabel);

        playQueue.clear();
        lastServerIds.clear();
        lastSequenceSignature = null;
        currentTrackIndex = 0;
        isFirstTrackStarted = false;

        try {
            asyncExecutor.submit(() -> {
                try {
                    PlaylistApiService playlistApiService = new PlaylistApiService();

                    // ✅ STEP 1: Fetch both tracks AND download sequence
                    List<PlaylistTrack> fetchedTracks = playlistApiService.fetchTracksForGenre(playlistName);
                    List<Integer> downloadSeq = playlistApiService.fetchDownloadSequenceForGenre(playlistName);
                    lastSequenceSignature = playlistApiService.fetchSequenceSignature(playlistName);
                    if (fetchedTracks != null) {
                        lastServerIds = fetchedTracks.stream()
                                .map(PlaylistTrack::getId)
                                .distinct()
                                .sorted()
                                .collect(Collectors.toList());
                    }

                    if (downloadSeq == null)
                        downloadSeq = new ArrayList<>();

                    final List<Integer> finalDownloadSeq = downloadSeq;

                    Platform.runLater(() -> {
                        currentDownloadSequence = new ArrayList<>(finalDownloadSeq);

            // ✅ STEP 2: KEY FIX - Reorder playQueue to match downloadSequence
            // This ensures first songs in queue are the first ones being downloaded
            if (fetchedTracks != null && !fetchedTracks.isEmpty()) {
                for (PlaylistTrack t : fetchedTracks) {
                    idToStyleMap.put(t.getId(), t.getFolderTitle());
                }
                playQueue.addAll(fetchedTracks);
                reorderTracksBySequence(playQueue, currentDownloadSequence);
            }

            recomputeGlobalCountAndUpdateUI();

            if (downloadManager != null) {
                downloadManager.stop();
                downloadManager = null;
            }

            // Set first image AFTER reordering queue
            if (!playQueue.isEmpty() && albumImageView != null) {
                String firstImgUrl = playQueue.get(0).getAlbumImageUrl();
                if (firstImgUrl != null && !firstImgUrl.trim().isEmpty()) {
                    if (!firstImgUrl.equals(currentAlbumImgUrl)) {
                        currentAlbumImgUrl = firstImgUrl;
                        setDefaultAlbumImage();
                        asyncExecutor.submit(() -> {
                            try {
                                Image image = com.musicplayer.scamusica.util.ImageCache.getImage(firstImgUrl);
                                Platform.runLater(() -> albumImageView.setImage(image != null ? image : defaultAlbumImage));
                            } catch (Exception ignored) {
                            }
                        });
                    }
                } else {
                    currentAlbumImgUrl = null;
                    setDefaultAlbumImage();
                }
            }

            String genreFolderPath = SONGS_DIR;
            File genreDir = new File(genreFolderPath);
            if (!genreDir.exists()) {
                boolean created = genreDir.mkdirs();
                AppLogger.log("[PlayerController] Genre folder created: " + created + " at " + genreFolderPath);
            }
            Set<Integer> validIds = new HashSet<>(finalDownloadSeq);
            currentGenreTotalFiles = validIds.size();

            int existingInGenre = countExistingSongFiles(validIds);
            currentGenreDownloadedCount.set(existingInGenre);

            updateGenreDownloadLabel(downloadLabel);

            updatePlayButtonState(controlsWrapper);

            boolean needDownload = false;
            if (finalDownloadSeq.isEmpty()) {
                needDownload = false;
            } else {
                for (Integer id : finalDownloadSeq) {
                    File candidate = new File(genreFolderPath, "song-" + id + ".dat");
                    if (candidate.exists() && candidate.length() <= 10_000) {
                        AppLogger.log("[PlayerController] Deleting incomplete file during sequence check: " + candidate.getName() + " (" + candidate.length() + " bytes)");
                        candidate.delete();
                    }
                    if (!candidate.exists() || candidate.length() <= 10_000) {
                        needDownload = true;
                    }
                }
            }

            setGenreSwitchEnabled(true);

            if (!finalDownloadSeq.isEmpty()) {
                final Set<Integer> listenerValidIds = new HashSet<>(finalDownloadSeq);
                downloadManager = new DownloadManager(genreFolderPath,
                        new DownloadManager.DownloadListener() {
                            @Override
                            public void onDownloadStarted(int songId, File outputFile) {
                                currentFileProgressFraction = 0.0;

                                updatePlayButtonState(controlsWrapper);

                                if (downloadLabel != null) {
                                    Platform.runLater(() -> {
                                        try {
                                            downloadLabel.textProperty().unbind();
                                        } catch (Exception ignored) {
                                        }
                                        updateGenreDownloadLabel(downloadLabel);
                                    });
                                }
                            }

                            @Override
                            public void onDownloadProgress(int songId, long bytesDownloaded, long contentLength) {
                                double frac = 0.0;
                                if (contentLength > 0) {
                                    frac = ((double) bytesDownloaded) / ((double) contentLength);
                                    if (frac < 0.0)
                                        frac = 0.0;
                                    if (frac > 1.0)
                                        frac = 1.0;
                                } else {
                                    frac = Math.min(1.0, bytesDownloaded / (1024.0 * 200));
                                }
                                currentFileProgressFraction = frac;
                                updateGenreDownloadLabel(downloadLabel);
                            }

                            // @Override
                            // public void onDownloadCompleted(int songId, File outputFile) {
                            //
                            // recomputeGlobalCountAndUpdateUI();
                            //
                            // Platform.runLater(() -> {
                            //
                            // int newGenreCount = countExistingInGenreFolder(genreFolderPath);
                            // currentGenreDownloadedCount.set(newGenreCount);
                            //
                            // currentFileProgressFraction = 0.0;
                            //
                            // updateGenreDownloadLabel(downloadLabel);
                            // updatePlayButtonState(controlsWrapper);
                            // AppLogger.log("[AUTO-PLAY] Downloaded count: " + newGenreCount);
                            // if (newGenreCount >= 2) {
                            // if (!audioPlayer.isPlaying() && !userPaused) {
                            // try {
                            // AppLogger.log("[AutoPlay] 2 songs downloaded. Starting playback." +
                            // "..");
                            // playTrack(
                            // albumHeading,
                            // titleLabel,
                            // progressSlider,
                            // leftTime,
                            // rightTime,
                            // controlsWrapper,
                            // bottomBar,
                            // downloadLabel,
                            // true
                            // );
                            // } catch (URISyntaxException e) {
                            // e.printStackTrace();
                            // }
                            // }
                            // }
                            // });
                            // }

                            @Override
                            public void onDownloadCompleted(int songId, File outputFile) {
                                recomputeGlobalCountAndUpdateUI();

                                Platform.runLater(() -> {
                                    int newGenreCount = countExistingSongFiles(listenerValidIds);
                                    currentGenreDownloadedCount.set(newGenreCount);
                                    currentFileProgressFraction = 0.0;

                                    updateGenreDownloadLabel(downloadLabel);
                                    updatePlayButtonState(controlsWrapper);
                                    AppLogger.log(
                                            "[AUTO-PLAY] Downloaded: " + newGenreCount + "/" + currentGenreTotalFiles);

                                    // ✅ FIX: Start playback as soon as 1st song is downloaded
                                    if (newGenreCount >= 1
                                            && !isFirstTrackStarted
                                            && !audioPlayer.isPlaying()
                                            && !userPaused
                                            && (playQueue.isEmpty() || currentTrackIndex == 0)) {

                                        try {
                                            if (playQueue.isEmpty()) {
                                                return;
                                            }

                                            AppLogger.log("[AutoPlay] 2 songs ready. Starting playback...");
                                            playTrack(
                                                    albumHeading,
                                                    titleLabel,
                                                    progressSlider,
                                                    leftTime,
                                                    rightTime,
                                                    controlsWrapper,
                                                    bottomBar,
                                                    downloadLabel,
                                                    true);

                                            isFirstTrackStarted = true; // ← ← ← SET FLAG AFTER PLAY

                                        } catch (URISyntaxException e) {
                                            e.printStackTrace();
                                        }
                                    }
                                });
                            }

                            @Override
                            public void onDownloadSkipped(int songId, File existingFile) {
                                recomputeGlobalCountAndUpdateUI();

                                int newGenreCount = countExistingSongFiles(listenerValidIds);
                                currentGenreDownloadedCount.set(newGenreCount);

                                updateGenreDownloadLabel(downloadLabel);
                                updatePlayButtonState(controlsWrapper);
                            }

                            @Override
                            public void onDownloadFailed(int songId, Exception ex) {
                                AppLogger.log(
                                        "[PlayerController] Download failed id=" + songId + " -> " + ex.getMessage());
                                try {
                                    com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                                            "Download Error", "SongID: " + songId + " - " + ex.getMessage());
                                } catch (Exception logEx) {
                                }
                                currentFileProgressFraction = 0.0;
                                updateGenreDownloadLabel(downloadLabel);
                            }

                            @Override
                            public void onAllDownloadsFinished() {
                                AppLogger.log("[PlayerController] All downloads finished for genre: " + playlistName);
                                setGenreSwitchEnabled(true);

                                recomputeGlobalCountAndUpdateUI();
                                int newGenreCount = countExistingSongFiles(listenerValidIds);
                                currentGenreDownloadedCount.set(newGenreCount);

                                updatePlayButtonState(controlsWrapper);
                            }

                            @Override
                            public void onCancelled() {
                                AppLogger.log("[PlayerController] Downloads cancelled for genre: " + playlistName);
                                setGenreSwitchEnabled(true);
                                recomputeGlobalCountAndUpdateUI();
                                int newGenreCount = countExistingSongFiles(listenerValidIds);
                                currentGenreDownloadedCount.set(newGenreCount);
                                updatePlayButtonState(controlsWrapper);
                            }
                        });

                downloadManager.start();
                synchronized (playQueue) {
                    for (PlaylistTrack pt : playQueue) {
                        if (pt != null && pt.getId() != null && pt.getUrl() != null) {
                            downloadManager.registerFallbackUrl(pt.getId(), pt.getUrl());
                        }
                    }
                }
                for (Integer id : finalDownloadSeq) {
                    downloadManager.queueDownload(id);
                }
            } else {
                currentFileProgressFraction = 0.0;
                updateGenreDownloadLabel(downloadLabel);
                setGenreSwitchEnabled(true);
                updatePlayButtonState(controlsWrapper);
            }

            albumHeading.textProperty().bind(LanguageManager.createStringBinding("label.loading"));
            if (!playQueue.isEmpty()) {
                isFirstTrackStarted = true;

                int savedTrackId = prefs.getInt(PREF_RESUME_TRACK_ID, -1);
                if (savedTrackId != -1) {
                    for (int i = 0; i < playQueue.size(); i++) {
                        if (playQueue.get(i).getId() == savedTrackId) {
                            currentTrackIndex = i;
                            AppLogger.log("[PlayerController] Resuming from saved track index: " + currentTrackIndex);
                            break;
                        }
                    }
                    prefs.remove(PREF_RESUME_TRACK_ID);
                }

                try {
                    playTrack(
                            albumHeading,
                            titleLabel,
                            progressSlider,
                            leftTime,
                            rightTime,
                            controlsWrapper,
                            bottomBar,
                            downloadLabel,
                            autoPlay);
                } catch (java.net.URISyntaxException e) {
                    e.printStackTrace();
                }
            } else {
                albumHeading.textProperty().bind(LanguageManager.createStringBinding("label.noSong"));
            }
            showMainUI();

                    }); // Close Platform.runLater
                } catch (Exception e) {
                    e.printStackTrace();
                    Platform.runLater(() -> {
                        setGenreSwitchEnabled(true);
                        updatePlayButtonState(controlsWrapper);
                    });
                }
            }); // Close asyncExecutor
        } catch (Exception e) {
            e.printStackTrace();
            setGenreSwitchEnabled(true);
            updatePlayButtonState(controlsWrapper);
        }
    }

    private void updateGenreDownloadLabel(Label downloadLabel) {
        if (downloadLabel == null)
            return;

        double percent = 0.0;
        if (currentGenreTotalFiles <= 0) {
            percent = 100.0;
        } else {
            double completed = currentGenreDownloadedCount.get();
            double frac = currentFileProgressFraction;
            percent = ((completed + frac) / (double) currentGenreTotalFiles) * 100.0;
            if (percent < 0.0)
                percent = 0.0;
            if (percent > 100.0)
                percent = 100.0;
        }

        final String text = String.format("%.0f%% %s (%d/%d)", percent, LanguageManager.createStringBinding("label" +
                ".download").get(),
                currentGenreDownloadedCount.get(), currentGenreTotalFiles);

        boolean isDone = (currentGenreDownloadedCount.get() == currentGenreTotalFiles
                && currentGenreTotalFiles > 0);

        Platform.runLater(() -> {
            try {
                downloadLabel.textProperty().unbind();
            } catch (Exception ignored) {
            }
            downloadLabel.setText(text);

            if (isDone) {
                downloadLabel.setStyle("-fx-text-fill: #22c55e;"); // green
            } else {
                downloadLabel.setStyle("-fx-text-fill: #ef4444;"); // red
            }
        });
    }

    private void playTrack(Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel,
            boolean autoPlay) throws URISyntaxException {

        if (playQueue.isEmpty())
            return;

        if (currentTrackIndex < 0 || currentTrackIndex >= playQueue.size()) {
            stopPlayback(progressSlider, leftTime, rightTime, controlsWrapper, downloadLabel);
            return;
        }

        PlaylistTrack track = playQueue.get(currentTrackIndex);
        // New Code for generating the file
        PlaybackHistoryLogger.logSong(track);
        // New Code for generating the file
        AppLogger.log("[PLAYER][PLAY] " + track.getTitle() + " (ID: " + track.getId() + ")");

        // if (albumImageView != null) {
        // String albumImgUrl = track.getAlbumImageUrl();
        // if (albumImgUrl != null && !albumImgUrl.trim().isEmpty()) {
        // try {
        // albumImageView.setImage(new Image(albumImgUrl, true));
        // } catch (Exception ex) {
        // ex.printStackTrace();
        // }
        // }
        // }

        if (albumImageView != null) {
            String albumImgUrl = track.getAlbumImageUrl();
            if (albumImgUrl != null && !albumImgUrl.trim().isEmpty()) {
                if (!albumImgUrl.equals(currentAlbumImgUrl)) {
                    currentAlbumImgUrl = albumImgUrl;
                    setDefaultAlbumImage();
                    asyncExecutor.submit(() -> {
                        try {
                            Image image = com.musicplayer.scamusica.util.ImageCache.getImage(albumImgUrl);
                            Platform.runLater(() -> albumImageView.setImage(image != null ? image : defaultAlbumImage));
                        } catch (Exception ex) {
                            ex.printStackTrace();
                        }
                    });
                }
            } else {
                currentAlbumImgUrl = null;
                setDefaultAlbumImage();
            }
        }

        String folderTitle = track.getFolderTitle();
        if (folderTitle != null && !folderTitle.trim().isEmpty()) {
            albumHeading.textProperty().unbind();
            albumHeading.setText(folderTitle);
        } else {
            albumHeading.textProperty().bind(LanguageManager.createStringBinding("label.unknownFolder"));
        }

        titleLabel.setText(track.getTitle());

        if (audioPlayer != null && audioPlayer.isPlaying()) {
            try {
                audioPlayer.pause();
            } catch (Exception ignored) {
            }
        }

        String safeUrl = encodeMediaUrl(track.getUrl());

        if (!safeUrl.contains(".mp3")) {
            safeUrl += "?ext=.mp3";
        }

        AppLogger.log("FIXED MEDIA URL = " + safeUrl);

        try {
            File encryptedFile = new File(SONGS_DIR, "song-" + track.getId() + ".dat");

            AppLogger.log("Encrypted file path: " + encryptedFile.getAbsolutePath());
            AppLogger.log("File exists: " + encryptedFile.exists());

            if (!encryptedFile.exists() && !NetworkMonitor.getInstance().isOnline()) {
                AppLogger.log(
                        "[PLAYER] Offline and file doesn't exist for song-" + track.getId() + ", skipping to next.");
                
                consecutiveErrorCount++;
                if (consecutiveErrorCount > 3) {
                    AppLogger.log("[PLAYER] Too many offline skips. Stopping loop.");
                    return;
                }

                schedular.schedule(() -> {
                    Platform.runLater(() -> {
                        try {
                            playNextTrack(albumHeading, titleLabel, progressSlider,
                                    leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel);
                        } catch (Exception ex) {
                            ex.printStackTrace();
                        }
                    });
                }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
                return;
            }

            if (encryptedFile.exists() && encryptedFile.length() <= 10_000) {
                AppLogger.log("[PLAYER] Deleting corrupted/incomplete file before playback for song-" + track.getId() + " (" + encryptedFile.length() + " bytes)");
                encryptedFile.delete();
                if (downloadManager != null) {
                    if (track.getUrl() != null) {
                        downloadManager.registerFallbackUrl(track.getId(), track.getUrl());
                    }
                    downloadManager.queueDownload(track.getId());
                }
            }

            if (encryptedFile.exists() && encryptedFile.length() > 10_000) {
                AppLogger.log("[PLAYER] Playing from local file: " + encryptedFile.getAbsolutePath());
                final String fallbackUrl = safeUrl;
                asyncExecutor.submit(() -> {
                    int originalPriority = Thread.currentThread().getPriority();
                    Thread.currentThread().setPriority(Thread.MAX_PRIORITY);
                    try {
                        File tempFile = decryptToTemp(encryptedFile);
                        synchronized (PlayerController.this) {
                            if (currentTempFile != null && currentTempFile.exists()) {
                                currentTempFile.delete();
                            }
                            currentTempFile = tempFile;
                        }
                        String localUrl = tempFile.toURI().toString();

                        if (!localUrl.contains(".mp3")) {
                            localUrl += "?ext=.mp3";
                        }

                        final String finalUrl = localUrl;

                        Platform.runLater(() -> {

                            long savedTime = prefs.getLong(PREF_RESUME_TIME, 0);
                            if (savedTime > 0) {
                                AppLogger.log("[PLAYER] Resuming from saved time: " + savedTime);
                                prefs.remove(PREF_RESUME_TIME);
                                audioPlayer.play(tempFile.getAbsolutePath(), savedTime);
                            } else {
                                audioPlayer.play(tempFile.getAbsolutePath());
                            }

                            if (crossfadeEngine != null) {
                                crossfadeEngine.setActiveTempFile(tempFile);
                            }
                            prepareNextTrackForCrossfade();

                            if (!vlcHandlersAttached) {

                                attachVlcHandlers(
                                        albumHeading,
                                        titleLabel,
                                        progressSlider,
                                        leftTime,
                                        rightTime,
                                        controlsWrapper,
                                        bottomBar,
                                        downloadLabel,
                                        autoPlay);

                                vlcHandlersAttached = true;
                            }
                        });

                    } catch (Exception e) {
                        AppLogger.log("[PLAYER] Decryption failed for song-" + track.getId()
                                + ", file corrupted. Deleting and streaming from URL. Error: " + e.getMessage());
                        encryptedFile.delete();

                        if (NetworkMonitor.getInstance().isOnline()) {
                            Platform.runLater(() -> {
                                AppLogger.log("[PLAYER] Falling back to stream: " + fallbackUrl);
                                audioPlayer.play(fallbackUrl);
                                if (crossfadeEngine != null) {
                                    crossfadeEngine.setActiveTempFile(null);
                                }
                                prepareNextTrackForCrossfade();
                                if (!vlcHandlersAttached) {
                                    attachVlcHandlers(albumHeading, titleLabel, progressSlider,
                                            leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel, autoPlay);
                                    vlcHandlersAttached = true;
                                }
                            });
                        } else {
                            AppLogger.log("[PLAYER] Offline — cannot stream fallback for song-" + track.getId()
                                    + ", skipping to next.");
                            
                            consecutiveErrorCount++;
                            if (consecutiveErrorCount > 3) {
                                AppLogger.log("[PLAYER] Too many offline decryption skips. Stopping loop.");
                                return;
                            }

                            schedular.schedule(() -> {
                                Platform.runLater(() -> {
                                    try {
                                        playNextTrack(albumHeading, titleLabel, progressSlider,
                                                leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel);
                                    } catch (Exception ex) {
                                        ex.printStackTrace();
                                    }
                                });
                            }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
                        }
                    } finally {
                        Thread.currentThread().setPriority(originalPriority);
                    }
                });

                return;
            }

        } catch (Exception e) {
            e.printStackTrace();
        }

        AppLogger.log("[PLAYER] Streaming from URL: " + safeUrl);

        long savedTime = prefs.getLong(PREF_RESUME_TIME, 0);
        if (savedTime > 0) {
            AppLogger.log("[PLAYER] Resuming from saved time: " + savedTime);
            prefs.remove(PREF_RESUME_TIME);
            audioPlayer.play(safeUrl, savedTime);
        } else {
            audioPlayer.play(safeUrl);
        }

        if (crossfadeEngine != null) {
            crossfadeEngine.setActiveTempFile(null);
        }
        prepareNextTrackForCrossfade();

        if (!vlcHandlersAttached) {

            attachVlcHandlers(
                    albumHeading,
                    titleLabel,
                    progressSlider,
                    leftTime,
                    rightTime,
                    controlsWrapper,
                    bottomBar,
                    downloadLabel,
                    autoPlay);

            vlcHandlersAttached = true;
        }
    }

    private void attachVlcHandlers(
            Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel,
            boolean autoPlay) {

        if (currentVlcListener != null) {
            return;
        }

        currentVlcListener = new CvlcAudioPlayer.EventListener() {

            @Override
            public void onPlaying() {
                consecutiveErrorCount = 0;
                Platform.runLater(() -> {
                    FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
                    if (bigIcon != null) {
                        bigIcon.setIconLiteral("fas-pause");
                    }
                });
            }

            @Override
            public void onPaused() {
                Platform.runLater(() -> {
                    FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
                    if (bigIcon != null) {
                        bigIcon.setIconLiteral("fas-play");
                    }
                });
            }

            @Override
            public void onStopped() {
                Platform.runLater(() -> {
                    FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
                    if (bigIcon != null) {
                        bigIcon.setIconLiteral("fas-play");
                    }
                });
            }

            @Override
            public void onTimeChanged(long newTimeMs, long durationMs) {
                Platform.runLater(() -> {
                    if (durationMs > 0) {
                        double progress = (double) newTimeMs / durationMs;
                        progressSlider.setValue(progress * 100);
                        leftTime.setText(formatTime(newTimeMs / 1000));
                        rightTime.setText("-" + formatTime((durationMs - newTimeMs) / 1000));
                    }
                });

                // Crossfade trigger (only during regular song playback, never during ads)
                if (crossfadeEngine != null && (adPlayer == null || !adPlayer.isPlayingAd())) {
                    crossfadeEngine.checkAndTriggerCrossfade(newTimeMs, durationMs);
                }
            }

            @Override
            public void onError(Exception ex) {
                AppLogger.log("[PLAYER] Error from VLC: " + ex.getMessage() + " (skipped API DB log)");
                
                consecutiveErrorCount++;
                if (consecutiveErrorCount > 3) {
                    AppLogger.log("[PLAYER] Too many streaming errors. Stopping playback to wait for downloads.");
                    return;
                }
                
                schedular.schedule(() -> {
                    Platform.runLater(() -> {
                        try {
                            playNextTrack(albumHeading, titleLabel, progressSlider, leftTime, rightTime, controlsWrapper, bottomBar, downloadLabel);
                        } catch (Exception e) {}
                    });
                }, 2000, java.util.concurrent.TimeUnit.MILLISECONDS);
            }

            @Override
            public void onFinished() {
                // GUARD 1: Crossfade is handling this transition — ignore
                if (crossfadeEngine != null && crossfadeEngine.isCrossfading()) {
                    AppLogger.log("[PLAYER] onFinished during crossfade — skipping");
                    return;
                }

                // GUARD 2: Stale onFinished from the outgoing player after swap
                if (crossfadeJustCompleted) {
                    crossfadeJustCompleted = false;
                    AppLogger.log("[PLAYER] Stale onFinished after crossfade swap — skipping");
                    return;
                }

                if (adPlayer != null && adPlayer.isPlayingAd()) {
                    AppLogger.log("[PLAYER] Media finished but ad is active, ignoring");
                    return;
                }

                synchronized (PlayerController.this) {
                    if (currentTempFile != null) {
                        try {
                            if (currentTempFile.exists())
                                currentTempFile.delete();
                            AppLogger.log("[TEMP] Deleted on finish: " + currentTempFile.getName());
                        } catch (Exception ignored) {
                        }
                        currentTempFile = null;
                    }
                }

                Platform.runLater(() -> {
                    try {

                        AppLogger.log("[PLAYER] Song finished, playing next track");

                        playNextTrack(
                                albumHeading,
                                titleLabel,
                                progressSlider,
                                leftTime,
                                rightTime,
                                controlsWrapper,
                                bottomBar,
                                downloadLabel);

                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
            }
        };
        audioPlayer.setEventListener(currentVlcListener);
    }

    private void setupCrossfadeListener() {
        if (crossfadeEngine == null) return;
        crossfadeEngine.setListener(new CrossfadeEngine.CrossfadeListener() {

            @Override
            public void onCrossfadeStarted(PlaylistTrack incomingTrack, File incomingTempFile) {
                AppLogger.log("[CROSSFADE] Started → " + (incomingTrack != null ? incomingTrack.getTitle() : "?"));
                try {
                    synchronized (playQueue) {
                        if (!playQueue.isEmpty()) {
                            currentTrackIndex = (currentTrackIndex + 1) % playQueue.size();
                            if (currentTrackIndex == 0) {
                                AppLogger.log("[PlayerController] All tracks finished. Reordering sequence and looping...");
                                reorderTracksBySequence(playQueue, currentDownloadSequence);
                            }
                        }
                    }
                    if (incomingTrack != null) {
                        PlaybackHistoryLogger.logSong(incomingTrack);
                        String folder = incomingTrack.getFolderTitle();
                        if (folder != null && !folder.trim().isEmpty()) {
                            globalAlbumHeading.textProperty().unbind();
                            globalAlbumHeading.setText(folder);
                        } else {
                            globalAlbumHeading.textProperty().bind(
                                    LanguageManager.createStringBinding("label.unknownFolder"));
                        }
                        globalTitleLabel.setText(incomingTrack.getTitle());
                        if (albumImageView != null) {
                            String imgUrl = incomingTrack.getAlbumImageUrl();
                            if (imgUrl != null && !imgUrl.isEmpty() && !imgUrl.equals(currentAlbumImgUrl)) {
                                currentAlbumImgUrl = imgUrl;
                                setDefaultAlbumImage();
                                asyncExecutor.submit(() -> {
                                    try {
                                        javafx.scene.image.Image img =
                                                com.musicplayer.scamusica.util.ImageCache.getImage(imgUrl);
                                        Platform.runLater(() ->
                                            albumImageView.setImage(img != null ? img : defaultAlbumImage));
                                    } catch (Exception ignored) {}
                                });
                            }
                        }
                        if (globalProgressSlider != null) globalProgressSlider.setValue(0);
                    }
                } catch (Exception ex) {
                    AppLogger.log("[CROSSFADE] onCrossfadeStarted UI error: " + ex.getMessage());
                }
            }

            @Override
            public void onCrossfadeCompleted(CvlcAudioPlayer newActivePlayer,
                                             PlaylistTrack completedTrack,
                                             File outgoingTempFile) {
                AppLogger.log("[CROSSFADE] Completed → " + (completedTrack != null ? completedTrack.getTitle() : "?"));

                audioPlayer = newActivePlayer;              // ← update the main reference
                crossfadeJustCompleted = true;              // ← guard stale onFinished
                schedular.schedule(() -> crossfadeJustCompleted = false, 2, java.util.concurrent.TimeUnit.SECONDS);

                if (adPlayer != null)
                    adPlayer.setAudioPlayer(audioPlayer);  // ← update AdPlayer ref

                if (currentVlcListener != null)
                    audioPlayer.setEventListener(currentVlcListener); // ← re-attach listener

                synchronized (PlayerController.this) {
                    currentTempFile = crossfadeEngine != null ? crossfadeEngine.getActiveTempFile() : null;
                }

                if (outgoingTempFile != null && outgoingTempFile.exists()) {
                    try { outgoingTempFile.delete(); } catch (Exception ignored) {}
                }

                prepareNextTrackForCrossfade();
            }

            @Override
            public void onCrossfadeFailed(Exception e) {
                AppLogger.log("[CROSSFADE] Failed: " + e.getMessage());
                Platform.runLater(() -> {
                    try {
                        if (audioPlayer == null || !audioPlayer.isRunning()) {
                            AppLogger.log("[CROSSFADE] Active player not running after failure, advancing to next track");
                            playNextTrack(
                                    globalAlbumHeading,
                                    globalTitleLabel,
                                    globalProgressSlider,
                                    globalLeftTime,
                                    globalRightTime,
                                    globalControlsWrapper,
                                    globalBottomBar,
                                    globalDownloadLabel);
                        } else {
                            prepareNextTrackForCrossfade();
                        }
                    } catch (Exception ex) {
                        AppLogger.log("[CROSSFADE] Recovery after failure errored: " + ex.getMessage());
                    }
                });
            }
        });
    }

    private void prepareNextTrackForCrossfade() {
        if (crossfadeEngine == null || !crossfadeEngine.isCrossfadeEnabled()) return;

        asyncExecutor.submit(() -> {
            try {
                Thread.sleep(500); // Let currentTrackIndex settle

                PlaylistTrack nextTrack;
                synchronized (playQueue) {
                    if (playQueue.isEmpty()) return;
                    nextTrack = playQueue.get((currentTrackIndex + 1) % playQueue.size());
                }
                if (nextTrack == null) return;

                if (crossfadeEngine.hasPreparedTrack()
                        && crossfadeEngine.getPreparedTrack() != null
                        && Objects.equals(crossfadeEngine.getPreparedTrack().getId(), nextTrack.getId())) {
                    File prepTmp = crossfadeEngine.getPreparedTempFile();
                    if (prepTmp == null || prepTmp.exists()) {
                        return; // already prepared
                    }
                }

                File   encFile    = new File(SONGS_DIR, "song-" + nextTrack.getId() + ".dat");
                String mediaPath  = null;
                File   tempFile   = null;

                if (encFile.exists() && encFile.length() > 10_000) {
                    try {
                        tempFile  = decryptToTemp(encFile);
                        mediaPath = tempFile.getAbsolutePath();
                    } catch (Exception ex) {
                        AppLogger.log("[CROSSFADE] Decrypt next failed: " + ex.getMessage());
                    }
                }
                if (mediaPath == null && nextTrack.getUrl() != null && !nextTrack.getUrl().trim().isEmpty()) {
                    String safeUrl = encodeMediaUrl(nextTrack.getUrl());
                    if (!safeUrl.contains(".mp3")) safeUrl += "?ext=.mp3";
                    mediaPath = safeUrl;
                }
                if (mediaPath != null) {
                    crossfadeEngine.prepareNextTrack(nextTrack, mediaPath, tempFile);
                    AppLogger.log("[CROSSFADE] Next prepared: " + nextTrack.getTitle());
                }
            } catch (Exception e) {
                AppLogger.log("[CROSSFADE] prepareNextTrackForCrossfade error: " + e.getMessage());
            }
        });
    }

    private void playNextTrack(Label albumHeading,
            Label titleLabel,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            HBox bottomBar,
            Label downloadLabel) throws URISyntaxException {

        if (crossfadeEngine != null) {
            crossfadeEngine.cancelCrossfade(true);
        }

        currentTrackIndex++;
        AppLogger.log("[PLAYER] Next track index: " + currentTrackIndex);
        if (currentTrackIndex >= playQueue.size()) {
            AppLogger.log("[PlayerController] All tracks finished. Reordering sequence and looping...");
            reorderTracksBySequence(playQueue, currentDownloadSequence);
            currentTrackIndex = 0;
        }

        playTrack(
                albumHeading,
                titleLabel,
                progressSlider,
                leftTime,
                rightTime,
                controlsWrapper,
                bottomBar,
                downloadLabel,
                true);
    }

    private void setupBigPlayBehaviour(Label albumHeading,
            Label titleLabel,
            HBox controlsWrapper,
            Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox bottomBar,
            Label downloadLabel) {

        Button bigPlayBtn;
        StackPane playContainer;
        try {
            playContainer = (StackPane) controlsWrapper.getChildren().get(1);
            bigPlayBtn = (Button) playContainer.getChildren().get(0);
        } catch (Exception e) {
            return;
        }

        FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);

        if (bigPlayBtn == null || bigIcon == null) {
            return;
        }

        javafx.event.EventHandler<javafx.scene.input.MouseEvent> clickHandler = e -> {
            e.consume();
            if (playQueue.isEmpty()) {
                return;
            }

            if (audioPlayer == null || currentTrackIndex >= playQueue.size() || currentTrackIndex < 0) {
                currentTrackIndex = 0;
                try {
                    playTrack(
                            albumHeading,
                            titleLabel,
                            progressSlider,
                            leftTime,
                            rightTime,
                            controlsWrapper,
                            bottomBar,
                            downloadLabel,
                            true);
                } catch (URISyntaxException ex) {
                    throw new RuntimeException(ex);
                }
                return;
            }

            if (audioPlayer.isPlaying()) {
                if (crossfadeEngine != null && crossfadeEngine.isCrossfading()) {
                    crossfadeEngine.cancelCrossfade(false);
                }
                audioPlayer.pause();
                userPaused = true;
                bigIcon.setIconLiteral("fas-play");
                bigIcon.setIconColor(javafx.scene.paint.Color.WHITE);
            } else {
                if (audioPlayer.getState() == CvlcAudioPlayer.State.STOPPED
                        || audioPlayer.getState() == CvlcAudioPlayer.State.ENDED) {
                    try {
                        playTrack(
                                albumHeading,
                                titleLabel,
                                progressSlider,
                                leftTime,
                                rightTime,
                                controlsWrapper,
                                bottomBar,
                                downloadLabel,
                                true);
                    } catch (Exception ex) {
                        ex.printStackTrace();
                    }
                } else {
                    audioPlayer.resume();
                    userPaused = false;
                    bigIcon.setIconLiteral("fas-pause");
                    bigIcon.setIconColor(javafx.scene.paint.Color.WHITE);
                }
            }
        };

        bigPlayBtn.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, clickHandler);
        playContainer.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, clickHandler);
    }

    private void stopPlayback(Slider progressSlider,
            Label leftTime,
            Label rightTime,
            HBox controlsWrapper,
            Label downloadLabel) {

        if (crossfadeEngine != null) {
            crossfadeEngine.cancelCrossfade(true);
        }

        // Intentionally NOT removing VLC listener or setting vlcHandlersAttached to
        // false
        // to prevent JNA native callback memory leaks

        synchronized (PlayerController.this) {
            if (currentTempFile != null) {
                try {
                    if (currentTempFile.exists())
                        currentTempFile.delete();
                } catch (Exception ignored) {
                }
                currentTempFile = null;
            }
        }

        if (audioPlayer != null) {
            try {
                audioPlayer.stop();
            } catch (Exception ignored) {
            }
        }

        if (leftTime != null) {
            try {
                leftTime.textProperty().unbind();
            } catch (Exception ignored) {
            }
        }

        if (rightTime != null) {
            try {
                rightTime.textProperty().unbind();
            } catch (Exception ignored) {
            }
        }

        if (downloadLabel != null) {
            try {
                downloadLabel.textProperty().unbind();
            } catch (Exception ignored) {
            }
        }

        if (progressSlider != null) {
            try {
                progressSlider.valueProperty().unbind();
            } catch (Exception ignored) {
            }
            progressSlider.setValue(0);
        }

        if (leftTime != null) {
            leftTime.setText("0:00");
        }

        if (rightTime != null) {
            rightTime.setText("-0:00");
        }

        if (downloadLabel != null) {
            downloadLabel.textProperty().bind(Bindings.concat(
                    "0% ",
                    LanguageManager.createStringBinding("label.download")));
        }

        if (downloadManager != null) {
            downloadManager.stop();
            downloadManager = null;
        }

        FontIcon bigIcon = controlsUtil.getBigPlayIcon(controlsWrapper);
        if (bigIcon != null) {
            bigIcon.setIconLiteral("fas-play");
            bigIcon.setIconColor(javafx.scene.paint.Color.WHITE);
        }
    }

    private String encodeMediaUrl(String rawUrl) {
        try {
            URL url = new URL(rawUrl);
            String normalizedPath = Normalizer.normalize(url.getPath(), Normalizer.Form.NFC);

            String encodedPath = Arrays.stream(normalizedPath.split("/"))
                    .map(segment -> URLEncoder.encode(segment, StandardCharsets.UTF_8)
                            .replace("+", "%20"))
                    .collect(Collectors.joining("/"));

            String protocol = url.getProtocol();
            String host = url.getHost();
            int port = url.getPort();
            String portStr = (port == -1) ? "" : ":" + port;

            return protocol + "://" + host + portStr + encodedPath;

        } catch (Exception e) {
            System.err.println("URL Encoding Error: " + e.getMessage());
            return rawUrl;
        }
    }

    private File decryptToTemp(File encryptedFile) throws Exception {
        File tempDir = new File(System.getProperty("user.home")
                + File.separator + ".scamusica"
                + File.separator + "temp");
        tempDir.mkdirs();
        File tempFile = new File(tempDir, "play_" + System.currentTimeMillis() + ".mp3");

        try (FileInputStream fis = new FileInputStream(encryptedFile);
                CipherInputStream cis = CryptoUtil.decrypt(fis);
                FileOutputStream fos = new FileOutputStream(tempFile)) {

            byte[] buffer = new byte[65536];
            int read;

            while ((read = cis.read(buffer)) != -1) {
                fos.write(buffer, 0, read);
            }
        } catch (Exception e) {
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "Decryption Error", "File: " + encryptedFile.getName() + " - " + e.getMessage());
            } catch (Exception logEx) {
            }
            throw e;
        }

        return tempFile;
    }

    private String formatTime(long seconds) {
        long m = seconds / 60;
        long s = seconds % 60;
        return String.format("%d:%02d", m, s);
    }

    public static void main(String[] args) {
        launch(args);
    }
    private void cleanupOrphanedSongs(List<String> serverTitles) {
        try {
            Set<Integer> allValidIds = apiService.fetchDefaultSequenceSongIds();
            if (allValidIds == null || allValidIds.isEmpty()) {
                AppLogger.log("[CLEANUP] Could not fetch default sequence IDs, skipping deletion for safety.");
            } else {
                File songsDir = new File(SONGS_DIR);
                if (songsDir.exists() && songsDir.isDirectory()) {
                    File[] files = songsDir.listFiles();
                    if (files != null) {
                        int deletedCount = 0;
                        for (File f : files) {
                            if (f.getName().startsWith("song-") && f.getName().endsWith(".dat")) {
                                try {
                                    int id = Integer.parseInt(f.getName().substring(5, f.getName().length() - 4));
                                    if (!allValidIds.contains(id)) {
                                        if (f.delete()) {
                                            deletedCount++;
                                            AppLogger.log("[CLEANUP] Removed orphaned song: " + f.getName());
                                        }
                                    }
                                } catch (NumberFormatException ignored) {}
                            }
                        }
                        if (deletedCount > 0) {
                            AppLogger.log("[CLEANUP] Total orphaned songs deleted: " + deletedCount);
                        }
                    }
                }
            }

            // Clean up cache for sequences no longer in serverTitles
            List<String> cachedTitles = com.musicplayer.scamusica.util.OfflineCache.loadPlaylistTitles();
            for (String cachedTitle : cachedTitles) {
                if (!serverTitles.contains(cachedTitle)) {
                    AppLogger.log("[CLEANUP] Removing cache for unassigned sequence: " + cachedTitle);
                    com.musicplayer.scamusica.util.OfflineCache.removeSequenceCache(cachedTitle);
                }
            }

        } catch (Exception e) {
            AppLogger.log("[CLEANUP] Error during orphaned songs cleanup: " + e.getMessage());
        }
    }

    private void shutdownApp() {
        if (crossfadeEngine != null) {
            try {
                crossfadeEngine.release();
            } catch (Exception ignored) {
            }
        }

        AppLogger.log("[APP] Closing application");
        AppLogger.close();

        running = false;

        try {
            WebSocketListener.getInstance().stop();
        } catch (Exception ignored) {}

        if (queueWorkerThread != null) {
            queueWorkerThread.interrupt();
        }

        if (schedular != null) {
            schedular.shutdownNow();
        }

        if (audioPlayer != null) {
            try {
                audioPlayer.stop();
            } catch (Exception ignored) {
            }
        }

        if (downloadManager != null) {
            try {
                downloadManager.stop();
            } catch (Exception ignored) {
            }
        }

        if (adScheduler != null) {
            adScheduler.stop();
        }
        if (adPlayer != null) {
            adPlayer.stop();
        }

        NetworkMonitor.getInstance().stop();
        MemoryWatchdog.getInstance().stop();
        com.musicplayer.scamusica.service.HeartbeatService.getInstance().stop();
        com.musicplayer.scamusica.service.LogSyncService.getInstance().stop();
    }
}