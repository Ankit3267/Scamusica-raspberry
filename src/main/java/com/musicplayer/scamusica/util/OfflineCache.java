package com.musicplayer.scamusica.util;

import com.google.gson.*;
import com.musicplayer.scamusica.model.Ad;
import com.musicplayer.scamusica.model.PlaylistSequence;
import com.musicplayer.scamusica.model.PlaylistTrack;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Type;

public class OfflineCache {

    private static final String CACHE_DIR = System.getProperty("user.home")
            + File.separator + ".scamusica"
            + File.separator + "cache";

    private static final String TITLES_FILE = "playlist_titles.json";
    private static final String PLAYLIST_SEQUENCES_FILE = "playlist_sequences.json";
    private static final String TRACKS_PREFIX = "tracks_";
    private static final String SEQ_PREFIX = "download_seq_";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static File getCacheDir() {
        File dir = new File(CACHE_DIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private static String safeFileName(String genreName) {
        return genreName.replaceAll("[^a-zA-Z0-9_\\-]", "_");
    }

    public static void savePlaylistTitles(List<String> titles) {
        try {
            File file = new File(getCacheDir(), TITLES_FILE);
            String json = GSON.toJson(titles);
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            AppLogger.log("[OfflineCache] Playlist titles saved: " + titles.size());
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save titles: " + e.getMessage());
        }
    }

    public static List<String> loadPlaylistTitles() {
        try {
            File file = new File(getCacheDir(), TITLES_FILE);
            if (!file.exists()) {
                AppLogger.log("[OfflineCache] No cached titles found");
                return new ArrayList<>();
            }
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            List<String> titles = GSON.fromJson(json, List.class);
            AppLogger.log("[OfflineCache] Loaded cached titles: " + (titles != null ? titles.size() : 0));
            return titles != null ? titles : new ArrayList<>();
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load titles: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public static void saveTracks(String genreTitle, List<PlaylistTrack> tracks) {
        try {
            File file = new File(getCacheDir(), TRACKS_PREFIX + safeFileName(genreTitle) + ".json");
            String json = GSON.toJson(tracks);
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            AppLogger.log("[OfflineCache] Tracks saved for genre: " + genreTitle + " (" + tracks.size() + ")");
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save tracks: " + e.getMessage());
        }
    }

    public static List<PlaylistTrack> loadTracks(String genreTitle) {
        try {
            File file = new File(getCacheDir(), TRACKS_PREFIX + safeFileName(genreTitle) + ".json");
            if (!file.exists()) {
                AppLogger.log("[OfflineCache] No cached tracks for: " + genreTitle);
                return new ArrayList<>();
            }
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            PlaylistTrack[] arr = GSON.fromJson(json, PlaylistTrack[].class);
            List<PlaylistTrack> tracks = arr != null ? Arrays.asList(arr) : new ArrayList<>();
            AppLogger.log("[OfflineCache] Loaded cached tracks for: " + genreTitle + " (" + tracks.size() + ")");
            return new ArrayList<>(tracks);
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load tracks: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public static void saveDownloadSequence(String genreTitle, List<Integer> sequence) {
        try {
            File file = new File(getCacheDir(), SEQ_PREFIX + safeFileName(genreTitle) + ".json");
            String json = GSON.toJson(sequence);
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            AppLogger.log("[OfflineCache] Download sequence saved for: " + genreTitle);
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save sequence: " + e.getMessage());
        }
    }

    public static List<Integer> loadDownloadSequence(String genreTitle) {
        try {
            File file = new File(getCacheDir(), SEQ_PREFIX + safeFileName(genreTitle) + ".json");
            if (!file.exists()) {
                AppLogger.log("[OfflineCache] No cached sequence for: " + genreTitle);
                return new ArrayList<>();
            }
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            List list = GSON.fromJson(json, List.class);
            List<Integer> sequence = new ArrayList<>();
            if (list != null) {
                for (Object o : list) {
                    if (o instanceof Number) {
                        sequence.add(((Number) o).intValue());
                    }
                }
            }
            AppLogger.log("[OfflineCache] Loaded cached sequence for: " + genreTitle + " (" + sequence.size() + ")");
            return sequence;
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load sequence: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public static boolean isInternetAvailable() {
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName("8.8.8.8");
            return address.isReachable(2000);
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Internet check failed: " + e.getMessage());
            return false;
        }
    }

    public static boolean hasCachedData() {
        File file = new File(getCacheDir(), TITLES_FILE);
        return file.exists() && file.length() > 0;
    }

    public static void saveAdSchedule(List<Ad> ads) {
        try {
            File file = new File(getCacheDir(), "ad_schedule.json");
            Gson gson = new Gson();
            String json = gson.toJson(ads);
            try (FileWriter fw = new FileWriter(file)) {
                fw.write(json);
            }
            AppLogger.log("[OfflineCache] Ad schedule saved: " + ads.size() + " ads");
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save ad schedule: " + e.getMessage());
        }
    }

    public static List<Ad> loadAdSchedule() {
        try {
            File file = new File(getCacheDir(), "ad_schedule.json");
            if (!file.exists()) return new ArrayList<>();

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new FileReader(file))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }

            Gson gson = new Gson();
            Type type = new TypeToken<List<Ad>>(){}.getType();
            List<Ad> ads = gson.fromJson(sb.toString(), type);
            AppLogger.log("[OfflineCache] Ad schedule loaded: " + (ads != null ? ads.size() : 0) + " ads");
            return ads != null ? ads : new ArrayList<>();
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load ad schedule: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public static void saveVolumeSettings(com.musicplayer.scamusica.model.VolumeSettings settings) {
        try {
            File file = new File(getCacheDir(), "volume_settings.json");
            String json = GSON.toJson(settings);
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            AppLogger.log("[OfflineCache] Volume settings saved.");
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save volume settings: " + e.getMessage());
        }
    }

    public static com.musicplayer.scamusica.model.VolumeSettings loadVolumeSettings() {
        try {
            File file = new File(getCacheDir(), "volume_settings.json");
            if (!file.exists()) {
                AppLogger.log("[OfflineCache] No cached volume settings found.");
                return null;
            }
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            com.musicplayer.scamusica.model.VolumeSettings settings = GSON.fromJson(json, com.musicplayer.scamusica.model.VolumeSettings.class);
            AppLogger.log("[OfflineCache] Volume settings loaded.");
            return settings;
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load volume settings: " + e.getMessage());
            return null;
        }
    }

    public static void saveCrossfadeSettings(com.musicplayer.scamusica.model.CrossfadeSettings s) {
        try {
            File file = new File(getCacheDir(), "crossfade_settings.json");
            String json = GSON.toJson(s);
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            AppLogger.log("[OfflineCache] Crossfade settings saved.");
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save crossfade settings: " + e.getMessage());
        }
    }

    public static com.musicplayer.scamusica.model.CrossfadeSettings loadCrossfadeSettings() {
        try {
            File file = new File(getCacheDir(), "crossfade_settings.json");
            if (!file.exists()) {
                return null;
            }
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            com.musicplayer.scamusica.model.CrossfadeSettings s =
                    GSON.fromJson(json, com.musicplayer.scamusica.model.CrossfadeSettings.class);
            AppLogger.log("[OfflineCache] Crossfade settings loaded.");
            return s;
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load crossfade settings: " + e.getMessage());
            return null;
        }
    }

    /**
     * Removes cached tracks and download sequence JSON files for a given sequence.
     */
    public static void removeSequenceCache(String sequenceName) {
        try {
            String safeName = safeFileName(sequenceName);

            File tracksFile = new File(getCacheDir(), TRACKS_PREFIX + safeName + ".json");
            if (tracksFile.exists()) {
                tracksFile.delete();
                AppLogger.log("[OfflineCache] Removed cached tracks for: " + sequenceName);
            }

            File seqFile = new File(getCacheDir(), SEQ_PREFIX + safeName + ".json");
            if (seqFile.exists()) {
                seqFile.delete();
                AppLogger.log("[OfflineCache] Removed cached download sequence for: " + sequenceName);
            }
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to remove cache for: " + sequenceName + " - " + e.getMessage());
        }
    }
    
    public static void savePlayerName(String name) {
        try {
            File file = new File(getCacheDir(), "player_name.txt");
            Files.write(file.toPath(), name.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {}
    }

    public static String loadPlayerName() {
        try {
            File file = new File(getCacheDir(), "player_name.txt");
            if (file.exists()) {
                return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {}
        return "";
    }

    public static void savePlaylistSequences(List<PlaylistSequence> sequences) {
        try {
            File file = new File(getCacheDir(), PLAYLIST_SEQUENCES_FILE);
            String json = GSON.toJson(sequences);
            Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
            AppLogger.log("[OfflineCache] Playlist sequences saved: " + sequences.size());
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to save sequences: " + e.getMessage());
        }
    }

    public static List<PlaylistSequence> loadPlaylistSequences() {
        try {
            File file = new File(getCacheDir(), PLAYLIST_SEQUENCES_FILE);
            if (!file.exists()) {
                AppLogger.log("[OfflineCache] No cached sequences found");
                return new ArrayList<>();
            }
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Type type = new TypeToken<List<PlaylistSequence>>(){}.getType();
            List<PlaylistSequence> sequences = GSON.fromJson(json, type);
            AppLogger.log("[OfflineCache] Loaded cached sequences: " + (sequences != null ? sequences.size() : 0));
            return sequences != null ? sequences : new ArrayList<>();
        } catch (Exception e) {
            AppLogger.log("[OfflineCache] Failed to load sequences: " + e.getMessage());
            return new ArrayList<>();
        }
    }
}