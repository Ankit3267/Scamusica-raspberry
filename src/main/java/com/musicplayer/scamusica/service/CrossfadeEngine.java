package com.musicplayer.scamusica.service;

import com.musicplayer.scamusica.model.CrossfadeSettings;
import com.musicplayer.scamusica.model.PlaylistTrack;
import com.musicplayer.scamusica.util.AppLogger;
import javafx.application.Platform;

import java.io.File;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CrossfadeEngine for Raspberry Pi player.
 * Uses two CvlcAudioPlayer instances (dual cvlc subprocesses).
 * Fade curve: equal-power (cos/sin), 100ms ticks.
 * Volume unit: raw VLC RC (0-256), headroom factor 0.85 → max 217.
 */
public class CrossfadeEngine {

    public interface CrossfadeListener {
        void onCrossfadeStarted(PlaylistTrack incomingTrack, File incomingTempFile);
        void onCrossfadeCompleted(CvlcAudioPlayer newActivePlayer,
                                  PlaylistTrack completedTrack,
                                  File outgoingTempFile);
        void onCrossfadeFailed(Exception e);
    }

    private static final double HEADROOM = 0.85;
    private static final int    MAX_VOL  = (int) Math.round(256.0 * HEADROOM); // 217

    private volatile CvlcAudioPlayer activePlayer;
    private volatile CvlcAudioPlayer standbyPlayer;

    // Config
    private volatile boolean crossfadeEnabled    = false;
    private volatile int     crossfadeDurationMs = CrossfadeSettings.DEFAULT_DURATION * 1000;
    private volatile int     targetUiVol         = 70;
    private volatile int     targetVlcVol        = computeVlcVol(70);

    // State
    private volatile boolean               isCrossfading = false;
    private final    ScheduledExecutorService fadeExecutor;
    private          ScheduledFuture<?>    fadeTask = null;

    // Prepared next track
    private volatile PlaylistTrack preparedTrack     = null;
    private volatile String        preparedMediaPath  = null;
    private volatile File          preparedTempFile   = null;
    private volatile File          activeTempFile     = null;

    private CrossfadeListener listener;

    public CrossfadeEngine() {
        this.activePlayer  = new CvlcAudioPlayer();
        this.standbyPlayer = new CvlcAudioPlayer();
        this.fadeExecutor  = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "CrossfadeEngine-Fade-Thread");
            t.setDaemon(true);
            return t;
        });
        AppLogger.log("[CrossfadeEngine] Initialized (Raspberry dual-CvlcAudioPlayer)");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static int computeVlcVol(int uiPct) {
        double c = Math.max(0, Math.min(100, uiPct)) / 100.0;
        return Math.min(MAX_VOL, (int) Math.round(c * c * 256.0));
    }

    // ── Public API ────────────────────────────────────────────────────────────

    public void setListener(CrossfadeListener l)      { this.listener = l; }
    public CvlcAudioPlayer getActivePlayer()           { return activePlayer; }
    public CvlcAudioPlayer getStandbyPlayer()          { return standbyPlayer; }
    public boolean         isCrossfadeEnabled()        { return crossfadeEnabled; }
    public boolean         isCrossfading()             { return isCrossfading; }

    public void setCrossfadeEnabled(boolean enabled) {
        this.crossfadeEnabled = enabled;
        AppLogger.log("[CrossfadeEngine] enabled=" + enabled);
    }

    public void setCrossfadeDuration(int seconds) {
        if (seconds <= 0) seconds = CrossfadeSettings.DEFAULT_DURATION;
        this.crossfadeDurationMs = seconds * 1000;
        AppLogger.log("[CrossfadeEngine] duration=" + seconds + "s");
    }

    public void setTargetVolume(int uiPct) {
        this.targetUiVol  = Math.max(0, Math.min(100, uiPct));
        this.targetVlcVol = computeVlcVol(this.targetUiVol);
        if (!isCrossfading && activePlayer != null) {
            try { activePlayer.setVolumeDirect(targetVlcVol); } catch (Exception ignored) {}
        }
    }

    public int  getTargetUiVolume()       { return targetUiVol; }
    public void setActiveTempFile(File f) { this.activeTempFile = f; }
    public File getActiveTempFile()       { return activeTempFile; }

    // ── Next Track Preparation ────────────────────────────────────────────────

    public synchronized void prepareNextTrack(PlaylistTrack track, String path, File tmpFile) {
        if (this.preparedTempFile != null
                && this.preparedTempFile.exists()
                && !this.preparedTempFile.equals(tmpFile)) {
            try { this.preparedTempFile.delete(); } catch (Exception ignored) {}
        }
        this.preparedTrack     = track;
        this.preparedMediaPath = path;
        this.preparedTempFile  = tmpFile;
        AppLogger.log("[CrossfadeEngine] Prepared: " + (track != null ? track.getTitle() : "null"));
    }

    public synchronized boolean hasPreparedTrack() {
        return preparedTrack != null && preparedMediaPath != null;
    }

    public PlaylistTrack getPreparedTrack()     { return preparedTrack; }
    public String        getPreparedMediaPath() { return preparedMediaPath; }
    public File          getPreparedTempFile()   { return preparedTempFile; }

    public synchronized void clearPreparedTrack(boolean deleteFile) {
        if (deleteFile && preparedTempFile != null && preparedTempFile.exists()) {
            try { preparedTempFile.delete(); } catch (Exception ignored) {}
        }
        preparedTrack = null; preparedMediaPath = null; preparedTempFile = null;
    }

    // ── Crossfade Trigger ─────────────────────────────────────────────────────

    /**
     * Called from onTimeChanged() every ~500ms.
     * Triggers crossfade when remaining time <= crossfadeDurationMs.
     */
    public boolean checkAndTriggerCrossfade(long currentMs, long totalMs) {
        if (!crossfadeEnabled || isCrossfading) return false;
        if (totalMs <= 0 || totalMs <= (long) crossfadeDurationMs * 2) return false;
        if (!hasPreparedTrack()) return false;
        long remaining = totalMs - currentMs;
        if (remaining <= crossfadeDurationMs && remaining > 0) {
            AppLogger.log("[CrossfadeEngine] Crossfade triggered! remaining=" + remaining + "ms");
            startCrossfade();
            return true;
        }
        return false;
    }

    // ── Crossfade Execution ───────────────────────────────────────────────────

    public synchronized void startCrossfade() {
        startCrossfade(this.crossfadeDurationMs);
    }

    public synchronized void startCrossfade(int durationMs) {
        if (isCrossfading || !hasPreparedTrack()) return;
        isCrossfading = true;

        final PlaylistTrack incoming    = this.preparedTrack;
        final String        mediaPath   = this.preparedMediaPath;
        final File          incomingTmp = this.preparedTempFile;
        final File          outgoingTmp = this.activeTempFile;
        this.preparedTrack = null; this.preparedMediaPath = null; this.preparedTempFile = null;

        final CvlcAudioPlayer outgoing = this.activePlayer;
        final CvlcAudioPlayer inPlayer = this.standbyPlayer;

        fadeExecutor.submit(() -> {
            try {
                // 1. Start incoming player at volume 0
                inPlayer.setVolumeDirect(0);
                inPlayer.play(mediaPath);
                try { Thread.sleep(150); } catch (Exception ignored) {}  // let cvlc spawn
                if (!isCrossfading) {
                    try { inPlayer.stop(); } catch (Exception ignored) {}
                    return;
                }
                inPlayer.setVolumeDirect(0);

                // 2. Notify listener → update UI
                if (listener != null) {
                    Platform.runLater(() -> {
                        try { listener.onCrossfadeStarted(incoming, incomingTmp); }
                        catch (Exception ex) { AppLogger.log("[CrossfadeEngine] onCrossfadeStarted err: " + ex.getMessage()); }
                    });
                }

                // 3. Run fade at 100ms ticks
                if (fadeTask != null && !fadeTask.isDone()) fadeTask.cancel(true);
                final int tickMs     = 100;
                final int effectiveDurationMs = Math.max(500, durationMs);
                final int totalSteps = Math.max(1, effectiveDurationMs / tickMs);
                final AtomicInteger step = new AtomicInteger(0);

                fadeTask = fadeExecutor.scheduleAtFixedRate(() -> {
                    try {
                        if (!isCrossfading) return;
                        int s = step.incrementAndGet();
                        if (s >= 5 && !inPlayer.isRunning()) {
                            AppLogger.log("[CrossfadeEngine] Incoming player exited prematurely at step " + s + ", aborting crossfade");
                            if (fadeTask != null) { fadeTask.cancel(false); fadeTask = null; }
                            isCrossfading = false;
                            if (outgoing.isRunning()) {
                                outgoing.setVolumeDirect(targetVlcVol);
                            }
                            if (incomingTmp != null && incomingTmp.exists()) {
                                try { incomingTmp.delete(); } catch (Exception ignored) {}
                            }
                            if (listener != null) {
                                Platform.runLater(() -> listener.onCrossfadeFailed(
                                        new RuntimeException("Incoming player exited prematurely during crossfade")));
                            }
                            return;
                        }
                        if (s >= totalSteps) {
                            completeCrossfade(outgoing, inPlayer, incoming, incomingTmp, outgoingTmp);
                            return;
                        }
                        float  prog    = (float) s / totalSteps;
                        double outFact = Math.cos(prog * (Math.PI / 2.0));
                        double inFact  = Math.sin(prog * (Math.PI / 2.0));
                        int outVol = Math.max(0, Math.min(targetVlcVol, (int) Math.round(targetVlcVol * outFact)));
                        int inVol  = Math.max(0, Math.min(targetVlcVol, (int) Math.round(targetVlcVol * inFact)));
                        outgoing.setVolumeDirect(outVol);
                        inPlayer.setVolumeDirect(inVol);
                    } catch (Exception ex) {
                        AppLogger.log("[CrossfadeEngine] fade step err: " + ex.getMessage());
                    }
                }, tickMs, tickMs, TimeUnit.MILLISECONDS);

            } catch (Exception e) {
                AppLogger.log("[CrossfadeEngine] startCrossfade failed: " + e.getMessage());
                isCrossfading = false;
                if (listener != null) Platform.runLater(() -> listener.onCrossfadeFailed(e));
            }
        });
    }

    private synchronized void completeCrossfade(CvlcAudioPlayer outgoing,
                                                CvlcAudioPlayer inPlayer,
                                                PlaylistTrack   incomingTrack,
                                                File            incomingTmp,
                                                File            outgoingTmp) {
        if (fadeTask != null) { fadeTask.cancel(false); fadeTask = null; }
        if (!isCrossfading) return;
        if (!inPlayer.isRunning()) {
            AppLogger.log("[CrossfadeEngine] Incoming player is not running at completion, aborting swap");
            isCrossfading = false;
            if (outgoing.isRunning()) {
                outgoing.setVolumeDirect(targetVlcVol);
            }
            if (incomingTmp != null && incomingTmp.exists()) {
                try { incomingTmp.delete(); } catch (Exception ignored) {}
            }
            if (listener != null) {
                Platform.runLater(() -> listener.onCrossfadeFailed(
                        new RuntimeException("Incoming player not running at crossfade completion")));
            }
            return;
        }
        try {
            outgoing.setVolumeDirect(0);
            inPlayer.setVolumeDirect(targetVlcVol);
            outgoing.setEventListener(null);
            outgoing.stop();                        // kill old cvlc process

            // Swap A/B roles
            CvlcAudioPlayer tmp = activePlayer;
            activePlayer  = standbyPlayer;
            standbyPlayer = tmp;

            activeTempFile = incomingTmp;
            isCrossfading  = false;
            AppLogger.log("[CrossfadeEngine] Complete — active player swapped");

            if (listener != null) {
                Platform.runLater(() -> {
                    try { listener.onCrossfadeCompleted(activePlayer, incomingTrack, outgoingTmp); }
                    catch (Exception e) { AppLogger.log("[CrossfadeEngine] onCrossfadeCompleted err: " + e.getMessage()); }
                });
            }
        } catch (Exception e) {
            AppLogger.log("[CrossfadeEngine] completeCrossfade err: " + e.getMessage());
            isCrossfading = false;
        }
    }

    // ── Cancel ────────────────────────────────────────────────────────────────

    public synchronized void cancelCrossfade() {
        cancelCrossfade(false);
    }

    public synchronized void cancelCrossfade(boolean clearPrepared) {
        if (fadeTask != null) { fadeTask.cancel(true); fadeTask = null; }
        if (isCrossfading) {
            isCrossfading = false;
            AppLogger.log("[CrossfadeEngine] Crossfade cancelled");
            try {
                if (standbyPlayer != null) {
                    standbyPlayer.setEventListener(null);
                    standbyPlayer.stop();
                    standbyPlayer.setVolumeDirect(0);
                }
            } catch (Exception ignored) {}
            try {
                if (activePlayer != null) {
                    activePlayer.setVolumeDirect(targetVlcVol);
                }
            } catch (Exception ignored) {}
        }
        if (clearPrepared) clearPreparedTrack(true);
    }

    // ── Stop / Release ────────────────────────────────────────────────────────

    public synchronized void stop() {
        cancelCrossfade(true);
        try { if (activePlayer  != null) activePlayer.stop();  } catch (Exception ignored) {}
        try { if (standbyPlayer != null) standbyPlayer.stop(); } catch (Exception ignored) {}
    }

    public synchronized void release() {
        stop();
        try { fadeExecutor.shutdownNow(); } catch (Exception ignored) {}
        AppLogger.log("[CrossfadeEngine] Released");
    }
}
