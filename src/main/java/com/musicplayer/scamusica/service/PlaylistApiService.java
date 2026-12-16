package com.musicplayer.scamusica.service;

import com.google.gson.*;
import com.musicplayer.scamusica.manager.SessionManager;
import com.musicplayer.scamusica.model.Ad;
import com.musicplayer.scamusica.model.PlaylistSequence;
import com.musicplayer.scamusica.model.PlaylistTrack;
import com.musicplayer.scamusica.util.ApiClient;
import com.musicplayer.scamusica.util.AppLogger;
import com.musicplayer.scamusica.util.OfflineCache;
import com.musicplayer.scamusica.util.Utility;

import java.util.*;

public class PlaylistApiService {

    private static final String SONGS_URL = Utility.BASE_URL.get() + Utility.API_SONGS_ENDPOINT.get();

    // Cache to prevent multiple identical requests during a sync cycle
    private static JsonObject cachedRootJson = null;
    private static long cacheTimestamp = 0;
    private static final long CACHE_TTL_MS = 30_000; // 30 seconds

    public void clearCache() {
        cachedRootJson = null;
        cacheTimestamp = 0;
    }

    // private JsonObject fetchRootJson() throws Exception {
    // String token = SessionManager.loadToken();
    //
    // if (token == null || token.trim().isEmpty()) {
    // System.err.println("[PlaylistApiService] Token is null or empty");
    // throw new IllegalStateException("Bearer token is missing");
    // }
    //
    // System.out.println("[PlaylistApiService] Using token: " + token);
    //
    // Map<String, String> headers = new HashMap<>();
    // headers.put("Authorization", "Bearer " + token);
    // headers.put("Accept", "application/json");
    //
    // String response = ApiClient.get(SONGS_URL, headers);
    // System.out.println("[PlaylistApiService] Raw response : " + response);
    //
    // if (response == null || response.isEmpty()) {
    // throw new IllegalStateException("Empty response from API");
    // }
    //
    // return JsonParser.parseString(response).getAsJsonObject();
    // }

    private JsonObject fetchRootJson() throws Exception {
        long now = System.currentTimeMillis();
        if (cachedRootJson != null && (now - cacheTimestamp) < CACHE_TTL_MS) {
            return cachedRootJson;
        }

        String token = SessionManager.loadToken();

        if (token == null || token.trim().isEmpty()) {
            throw new IllegalStateException("Bearer token is missing");
        }

        if (SessionManager.isTokenExpired(token)) {
            AppLogger.log("[PlaylistApiService] Token expired, clearing session");
            SessionManager.clearToken();
            throw new IllegalStateException("Bearer token is expired");
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + token);
        headers.put("Accept", "application/json");

        String response = ApiClient.get(SONGS_URL, headers);

        if (response == null || response.isEmpty()) {
            throw new IllegalStateException("Empty response from API");
        }

        JsonObject root = JsonParser.parseString(response).getAsJsonObject();
        
        // Save the player name for the UI header
        if (root.has("data") && root.get("data").isJsonObject()) {
            JsonObject dataObj = root.getAsJsonObject("data");
            if (dataObj.has("player") && dataObj.get("player").isJsonObject()) {
                JsonObject playerObj = dataObj.getAsJsonObject("player");
                if (playerObj.has("title") && !playerObj.get("title").isJsonNull()) {
                    OfflineCache.savePlayerName(playerObj.get("title").getAsString());
                }
            }
        }

        cachedRootJson = root;
        cacheTimestamp = now;
        return root;
    }

    public List<String> fetchPlaylistTitles() throws Exception {
        try {
            JsonObject root = fetchRootJson();
            List<String> titles = new ArrayList<>();

            if (!root.has("data") || root.get("data").isJsonNull() || !root.get("data").isJsonObject()) {
                return titles;
            }

            JsonObject dataObj = root.getAsJsonObject("data");

            if (!dataObj.has("sequences") || !dataObj.get("sequences").isJsonArray()) {
                return titles;
            }

            JsonArray sequences = dataObj.getAsJsonArray("sequences");

            for (JsonElement seqEl : sequences) {
                if (!seqEl.isJsonObject())
                    continue;
                JsonObject seqObj = seqEl.getAsJsonObject();
                if (seqObj.has("title") && !seqObj.get("title").isJsonNull()) {
                    String seqTitle = seqObj.get("title").getAsString();
                    if (seqTitle != null && !seqTitle.trim().isEmpty()) {
                        titles.add(seqTitle);
                    }
                }
            }

            System.out.println("[PlaylistApiService] Playlists from API: " + titles);

            // Always save to cache (including empty list) to reflect current server state
            OfflineCache.savePlaylistTitles(titles);

            return titles;

        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchPlaylistTitles failed, loading from cache: " + e.getMessage());
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "API Fetch Error", "fetchPlaylistTitles - " + e.getMessage());
            } catch (Exception logEx) {}
            List<String> cached = OfflineCache.loadPlaylistTitles();
            if (!cached.isEmpty()) {
                AppLogger.log("[PlaylistApiService] Using cached titles: " + cached.size());
                return cached;
            }
            throw e;
        }
    }

    public List<PlaylistSequence> fetchPlaylistSequences() throws Exception {
        try {
            JsonObject root = fetchRootJson();
            List<PlaylistSequence> result = new ArrayList<>();

            if (!root.has("data") || root.get("data").isJsonNull() || !root.get("data").isJsonObject()) {
                return result;
            }

            JsonObject dataObj = root.getAsJsonObject("data");

            if (!dataObj.has("sequences") || !dataObj.get("sequences").isJsonArray()) {
                return result;
            }

            JsonArray sequences = dataObj.getAsJsonArray("sequences");

            for (JsonElement seqEl : sequences) {
                if (!seqEl.isJsonObject()) continue;
                JsonObject seqObj = seqEl.getAsJsonObject();
                if (seqObj.has("title") && !seqObj.get("title").isJsonNull()) {
                    String seqTitle = seqObj.get("title").getAsString();
                    if (seqTitle != null && !seqTitle.trim().isEmpty()) {
                        Integer seqId = seqObj.has("id") && !seqObj.get("id").isJsonNull()
                                ? seqObj.get("id").getAsInt() : null;
                        String startTime = seqObj.has("start_time") && !seqObj.get("start_time").isJsonNull()
                                ? seqObj.get("start_time").getAsString() : null;
                        String endTime = seqObj.has("end_time") && !seqObj.get("end_time").isJsonNull()
                                ? seqObj.get("end_time").getAsString() : null;
                        String scheduleType = seqObj.has("schedule_type") && !seqObj.get("schedule_type").isJsonNull()
                                ? seqObj.get("schedule_type").getAsString()
                                : ((startTime != null && endTime != null) ? "scheduled" : "normal");
                        boolean isActiveNormal = seqObj.has("is_active_normal") && !seqObj.get("is_active_normal").isJsonNull()
                                && seqObj.get("is_active_normal").getAsBoolean();

                        result.add(new PlaylistSequence(seqId, seqTitle, startTime, endTime, scheduleType, isActiveNormal));
                    }
                }
            }

            OfflineCache.savePlaylistSequences(result);
            return result;

        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchPlaylistSequences failed, loading from cache: " + e.getMessage());
            List<PlaylistSequence> cached = OfflineCache.loadPlaylistSequences();
            if (!cached.isEmpty()) {
                AppLogger.log("[PlaylistApiService] Using cached sequences: " + cached.size());
                return cached;
            }
            throw e;
        }
    }

    public com.musicplayer.scamusica.model.VolumeSettings fetchVolumeSettings() throws Exception {
        try {
            JsonObject root = fetchRootJson();

            if (!root.has("data") || !root.get("data").isJsonObject()) {
                return null;
            }

            JsonObject dataObj = root.getAsJsonObject("data");

            if (!dataObj.has("volume") || !dataObj.get("volume").isJsonObject()) {
                return null;
            }

            JsonObject volumeObj = dataObj.getAsJsonObject("volume");
            Gson gson = new Gson();
            com.musicplayer.scamusica.model.VolumeSettings settings = gson.fromJson(volumeObj, com.musicplayer.scamusica.model.VolumeSettings.class);

            if (settings != null) {
                OfflineCache.saveVolumeSettings(settings);
            }

            return settings;
        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchVolumeSettings failed, loading from cache: " + e.getMessage());
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "API Fetch Error", "fetchVolumeSettings - " + e.getMessage());
            } catch (Exception logEx) {}
            return OfflineCache.loadVolumeSettings();
        }
    }

    public com.musicplayer.scamusica.model.CrossfadeSettings fetchCrossfadeSettings() throws Exception {
        try {
            JsonObject root = fetchRootJson();
            if (!root.has("data") || !root.get("data").isJsonObject()) {
                return null;
            }

            JsonObject dataObj = root.getAsJsonObject("data");
            if (!dataObj.has("crossfade") || !dataObj.get("crossfade").isJsonObject()) {
                return OfflineCache.loadCrossfadeSettings();
            }

            Gson gson = new Gson();
            com.musicplayer.scamusica.model.CrossfadeSettings s =
                    gson.fromJson(dataObj.get("crossfade"),
                            com.musicplayer.scamusica.model.CrossfadeSettings.class);
            if (s != null) {
                OfflineCache.saveCrossfadeSettings(s);
                AppLogger.log("[PlaylistApiService] Crossfade settings fetched: " + s);
            }
            return s;
        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchCrossfadeSettings failed: " + e.getMessage());
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "API Fetch Error", "fetchCrossfadeSettings - " + e.getMessage());
            } catch (Exception logEx) {}
            return OfflineCache.loadCrossfadeSettings();
        }
    }

    public List<PlaylistTrack> fetchTracksForGenre(String genreTitle) throws Exception {
        try {
            List<PlaylistTrack> result = new ArrayList<>();

            JsonObject root = fetchRootJson();

            if (!root.has("data") || root.get("data").isJsonNull() || !root.get("data").isJsonObject()) {
                System.out.println("[PlaylistApiService] 'data' field missing or not object in response");
                return result;
            }

            JsonObject dataObj = root.getAsJsonObject("data");

            if (!dataObj.has("sequences") || !dataObj.get("sequences").isJsonArray()) {
                System.out.println("[PlaylistApiService] 'sequences' missing or not array");
                return result;
            }

            JsonArray sequences = dataObj.getAsJsonArray("sequences");

            String commonPath = null;
            if (root.has("filePath") && !root.get("filePath").isJsonNull()) {
                commonPath = root.get("filePath").getAsString();
            }

            for (JsonElement seqEl : sequences) {
                if (!seqEl.isJsonObject())
                    continue;
                JsonObject seqObj = seqEl.getAsJsonObject();

                if (!seqObj.has("title") || seqObj.get("title").isJsonNull())
                    continue;
                String seqTitle = seqObj.get("title").getAsString();
                if (!genreTitle.equals(seqTitle))
                    continue;

                if (!seqObj.has("styles") || !seqObj.get("styles").isJsonArray())
                    continue;
                JsonArray styles = seqObj.getAsJsonArray("styles");

                List<List<PlaylistTrack>> stylesTracks = new ArrayList<>();
                for (JsonElement styleEl : styles) {
                    if (!styleEl.isJsonObject())
                        continue;
                    JsonObject styleObj = styleEl.getAsJsonObject();

                    String folderTitle = null;
                    if (styleObj.has("title") && !styleObj.get("title").isJsonNull()) {
                        folderTitle = styleObj.get("title").getAsString();
                    }

                    String albumImg = null;

                    if (styleObj.has("album_img")
                            && !styleObj.get("album_img").isJsonNull()) {

                        albumImg = styleObj.get("album_img").getAsString();

                        // AppLogger.log("[TRACK] Style album_img = " + albumImg);
                    }

                    if (!styleObj.has("songs") || !styleObj.get("songs").isJsonArray())
                        continue;
                    JsonArray songsArr = styleObj.getAsJsonArray("songs");

                    List<PlaylistTrack> folderTracks = new ArrayList<>();
                    for (JsonElement songEl : songsArr) {
                        if (!songEl.isJsonObject())
                            continue;
                        PlaylistTrack track = parseSongToTrack(songEl.getAsJsonObject(), commonPath, folderTitle,
                                albumImg);
                        if (track != null) {
                            folderTracks.add(track);
                        }
                    }

                    Collections.shuffle(folderTracks);
                    stylesTracks.add(folderTracks);
                }

                boolean added;
                do {
                    added = false;
                    for (List<PlaylistTrack> trackList : stylesTracks) {
                        if (!trackList.isEmpty()) {
                            result.add(trackList.remove(0));
                            added = true;
                        }
                    }
                } while (added);
                break;
            }

            System.out.println("[PlaylistApiService] Final Tracks with folder titles → " + result);

            if (!result.isEmpty()) {
                OfflineCache.saveTracks(genreTitle, result);
            }

            return result;

        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchTracksForGenre failed, loading from cache: " + e.getMessage());
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "API Fetch Error", "fetchTracksForGenre (" + genreTitle + ") - " + e.getMessage());
            } catch (Exception logEx) {}
            List<PlaylistTrack> cached = OfflineCache.loadTracks(genreTitle);
            if (!cached.isEmpty()) {
                AppLogger.log("[PlaylistApiService] Using cached tracks for: " + genreTitle);
                return cached;
            }
            return new ArrayList<>();
        }
    }

    public List<Integer> fetchDownloadSequenceForGenre(String genreTitle) throws Exception {
        try {
            List<Integer> downloadSequence = new ArrayList<>();

            JsonObject root = fetchRootJson();

            if (!root.has("data") || root.get("data").isJsonNull() || !root.get("data").isJsonObject()) {
                return downloadSequence;
            }

            JsonObject dataObj = root.getAsJsonObject("data");

            if (!dataObj.has("sequences") || !dataObj.get("sequences").isJsonArray()) {
                return downloadSequence;
            }

            JsonArray sequences = dataObj.getAsJsonArray("sequences");

            String commonPath = null;
            if (root.has("filePath") && !root.get("filePath").isJsonNull()) {
                commonPath = root.get("filePath").getAsString();
            }

            for (JsonElement seqEl : sequences) {
                if (!seqEl.isJsonObject())
                    continue;
                JsonObject seqObj = seqEl.getAsJsonObject();

                if (!seqObj.has("title") || seqObj.get("title").isJsonNull())
                    continue;
                String seqTitle = seqObj.get("title").getAsString();
                if (!genreTitle.equals(seqTitle))
                    continue;

                if (!seqObj.has("styles") || !seqObj.get("styles").isJsonArray())
                    continue;
                JsonArray styles = seqObj.getAsJsonArray("styles");

                List<List<Integer>> stylesDownloadTracks = new ArrayList<>();
                for (JsonElement styleEl : styles) {
                    if (!styleEl.isJsonObject())
                        continue;
                    JsonObject styleObj = styleEl.getAsJsonObject();

                    if (!styleObj.has("songs") || !styleObj.get("songs").isJsonArray())
                        continue;
                    JsonArray songsArr = styleObj.getAsJsonArray("songs");

                    String albumImg = null;

                    if (styleObj.has("album_img")
                            && !styleObj.get("album_img").isJsonNull()) {

                        albumImg = styleObj.get("album_img").getAsString();
                    }

                    List<PlaylistTrack> tracks = new ArrayList<>();
                    for (JsonElement songEl : songsArr) {
                        if (!songEl.isJsonObject())
                            continue;
                        PlaylistTrack track = parseSongToTrack(songEl.getAsJsonObject(), commonPath, null, albumImg);
                        if (track != null && track.getId() != null) {
                            tracks.add(track);
                        }
                    }

                    Collections.shuffle(tracks);
                    List<Integer> styleIds = new ArrayList<>();
                    for (PlaylistTrack t : tracks) {
                        if (t.getId() != null) {
                            styleIds.add(t.getId());
                        }
                    }
                    stylesDownloadTracks.add(styleIds);
                }

                class StyleQueue {
                    List<Integer> originalIds;
                    List<Integer> currentQueue;

                    StyleQueue(List<Integer> ids) {
                        this.originalIds = new ArrayList<>(ids);
                        this.currentQueue = new ArrayList<>(ids);
                    }

                    Integer next() {
                        if (originalIds.isEmpty()) return null;
                        if (currentQueue.isEmpty()) {
                            currentQueue = new ArrayList<>(originalIds);
                            Collections.shuffle(currentQueue);
                        }
                        return currentQueue.remove(0);
                    }
                }

                List<StyleQueue> styleQueues = new ArrayList<>();
                int maxSize = 0;
                for (List<Integer> styleIds : stylesDownloadTracks) {
                    if (!styleIds.isEmpty()) {
                        styleQueues.add(new StyleQueue(styleIds));
                        if (styleIds.size() > maxSize) {
                            maxSize = styleIds.size();
                        }
                    }
                }

                for (int i = 0; i < maxSize; i++) {
                    for (StyleQueue sq : styleQueues) {
                        Integer id = sq.next();
                        if (id != null) {
                            downloadSequence.add(id);
                        }
                    }
                }
                break;
            }

            System.out.println("[PlaylistApiService] Download sequence for '" + genreTitle + "': " + downloadSequence);

            if (!downloadSequence.isEmpty()) {
                OfflineCache.saveDownloadSequence(genreTitle, downloadSequence);
            }

            return downloadSequence;

        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchDownloadSequence failed, loading from cache: " + e.getMessage());
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "API Fetch Error", "fetchDownloadSequence (" + genreTitle + ") - " + e.getMessage());
            } catch (Exception logEx) {}
            List<Integer> cached = OfflineCache.loadDownloadSequence(genreTitle);
            AppLogger.log("[PlaylistApiService] Using cached sequence: " + cached.size() + " items");
            return cached;
        }
    }

    /**
     * Builds a deterministic structural signature for a sequence (ordered style slots +
     * sorted song IDs per style) so syncWithServer() only rebuilds playQueue when the
     * sequence composition actually changes, ignoring random shuffle order.
     */
    public String fetchSequenceSignature(String genreTitle) {
        if (genreTitle == null) return null;
        try {
            JsonObject root = fetchRootJson();
            if (!root.has("data") || root.get("data").isJsonNull() || !root.get("data").isJsonObject()) {
                return null;
            }
            JsonObject dataObj = root.getAsJsonObject("data");
            if (!dataObj.has("sequences") || !dataObj.get("sequences").isJsonArray()) {
                return null;
            }
            for (JsonElement seqEl : dataObj.getAsJsonArray("sequences")) {
                if (!seqEl.isJsonObject()) continue;
                JsonObject seqObj = seqEl.getAsJsonObject();
                if (!seqObj.has("title") || seqObj.get("title").isJsonNull()) continue;
                if (!genreTitle.equals(seqObj.get("title").getAsString())) continue;
                if (!seqObj.has("styles") || !seqObj.get("styles").isJsonArray()) return "";

                StringBuilder sb = new StringBuilder();
                for (JsonElement styleEl : seqObj.getAsJsonArray("styles")) {
                    if (!styleEl.isJsonObject()) continue;
                    JsonObject styleObj = styleEl.getAsJsonObject();
                    String styleId = styleObj.has("id") && !styleObj.get("id").isJsonNull()
                            ? styleObj.get("id").getAsString()
                            : (styleObj.has("title") && !styleObj.get("title").isJsonNull()
                                ? styleObj.get("title").getAsString() : "");
                    List<Integer> ids = new ArrayList<>();
                    if (styleObj.has("songs") && styleObj.get("songs").isJsonArray()) {
                        for (JsonElement songEl : styleObj.getAsJsonArray("songs")) {
                            if (songEl.isJsonObject() && songEl.getAsJsonObject().has("id")
                                    && !songEl.getAsJsonObject().get("id").isJsonNull()) {
                                ids.add(songEl.getAsJsonObject().get("id").getAsInt());
                            }
                        }
                    }
                    Collections.sort(ids);
                    sb.append(styleId).append(':').append(ids).append('|');
                }
                return sb.toString();
            }
        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchSequenceSignature failed: " + e.getMessage());
        }
        return null;
    }

    private PlaylistTrack parseSongToTrack(JsonObject songObj,
                                           String commonPath,
                                           String folderTitle,
                                           String albumImg) {
        if (!songObj.has("file")) {
            System.out.println("[PlaylistApiService] Song missing 'file' field, skipping.");
            return null;
        }

        Integer songId = null;
        if (songObj.has("id") && !songObj.get("id").isJsonNull()) {
            try {
                songId = songObj.get("id").getAsInt();
            } catch (Exception ignored) {
            }
        }

        String title;
        if (songObj.has("title") && !songObj.get("title").isJsonNull() && !songObj.get("title").getAsString().trim().isEmpty()) {
            title = songObj.get("title").getAsString();
        } else if (songObj.has("file") && !songObj.get("file").isJsonNull()) {
            String fileName = songObj.get("file").getAsString();
            title = fileName.endsWith(".mp3")
                    ? fileName.substring(0, fileName.length() - 4)
                    : fileName;
        } else {
            title = "Unknown Title";
        }

        if (songObj.has("artist") && !songObj.get("artist").isJsonNull() && !songObj.get("artist").getAsString().trim().isEmpty()) {
            title = title + " - " + songObj.get("artist").getAsString();
        } else if (songObj.has("artist_name") && !songObj.get("artist_name").isJsonNull() && !songObj.get("artist_name").getAsString().trim().isEmpty()) {
            title = title + " - " + songObj.get("artist_name").getAsString();
        }

        String filePath;
        if (songObj.has("filePath") && !songObj.get("filePath").isJsonNull()) {
            filePath = songObj.get("filePath").getAsString();
        } else {
            String fileName = songObj.get("file").getAsString();
            if (commonPath != null) {
                if (!commonPath.endsWith("/")) {
                    commonPath = commonPath + "/";
                }
                filePath = commonPath + fileName;
            } else {
                filePath = "/public/music/" + fileName;
            }
        }

        String fullUrl;
        if (filePath.startsWith("http://") || filePath.startsWith("https://")) {
            fullUrl = filePath;
        } else {
            fullUrl = Utility.FILEPATH_BASE_URL.get() + "/" + filePath.replaceFirst("^/", "");
        }

        int durationSeconds = 0;
        if (songObj.has("duration") && !songObj.get("duration").isJsonNull()) {
            try {
                String durationStr = songObj.get("duration").getAsString();
                String[] parts = durationStr.split(":");
                durationSeconds = Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
            } catch (Exception ignored) {
            }
        }

        // String albumImgPath = null;
        // if (songObj.has("album_img") && !songObj.get("album_img").isJsonNull()) {
        // albumImgPath = songObj.get("album_img").getAsString();
        // AppLogger.log("[TRACK] album_img raw = " + albumImgPath);
        // }
        // else {
        // AppLogger.log("[TRACK] album_img MISSING for song: " + songObj);
        // }

        String albumImgPath = albumImg;

        String fullAlbumImgUrl = null;
        if (albumImgPath != null && !albumImgPath.trim().isEmpty()) {
            if (albumImgPath.startsWith("http://") || albumImgPath.startsWith("https://")) {
                fullAlbumImgUrl = albumImgPath;
            } else {
                fullAlbumImgUrl = Utility.FILEPATH_BASE_URL.get()
                        + "/"
                        + albumImgPath.replaceFirst("^/", "");
            }
        }

        return new PlaylistTrack(songId, title, fullUrl, durationSeconds, folderTitle, fullAlbumImgUrl);
    }

    public List<Ad> fetchAds() throws Exception {
        try {
            JsonObject root = fetchRootJson();
            List<Ad> ads = new ArrayList<>();
            if (!root.has("data") || !root.get("data").isJsonObject()) {
                return ads;
            }

            JsonObject dataObj = root.getAsJsonObject("data");

            if (!dataObj.has("ads") || !dataObj.get("ads").isJsonArray()) {
                return ads;
            }

            JsonArray adsArray = dataObj.getAsJsonArray("ads");

            for (JsonElement adEl : adsArray) {
                if (!adEl.isJsonObject())
                    continue;
                JsonObject adObj = adEl.getAsJsonObject();

                Ad ad = new Ad();
                ad.setId(adObj.has("id") && !adObj.get("id").isJsonNull() ? adObj.get("id").getAsInt() : null);
                ad.setCampaignName(adObj.has("campaign_name") && !adObj.get("campaign_name").isJsonNull() ? adObj.get("campaign_name").getAsString() : "Unknown");
                ad.setScheduleType(adObj.has("schedule_type") && !adObj.get("schedule_type").isJsonNull() ? adObj.get("schedule_type").getAsString() : null);
                ad.setStartDate(adObj.has("start_date") && !adObj.get("start_date").isJsonNull() ? adObj.get("start_date").getAsString() : null);
                ad.setEndDate(adObj.has("end_date") && !adObj.get("end_date").isJsonNull() ? adObj.get("end_date").getAsString() : null);
                ad.setStatus(adObj.has("status") && !adObj.get("status").isJsonNull() ? adObj.get("status").getAsString() : "inactive");

                List<com.musicplayer.scamusica.model.AdAudio> adAudioList = new ArrayList<>();
                if (adObj.has("adAudios") && adObj.get("adAudios").isJsonArray()) {
                    JsonArray adAudiosArray = adObj.getAsJsonArray("adAudios");
                    for (JsonElement audioEl : adAudiosArray) {
                        if (!audioEl.isJsonObject()) continue;
                        JsonObject audioObj = audioEl.getAsJsonObject();
                        com.musicplayer.scamusica.model.AdAudio adAudio = new com.musicplayer.scamusica.model.AdAudio();
                        adAudio.setId(audioObj.has("id") && !audioObj.get("id").isJsonNull() ? audioObj.get("id").getAsInt() : null);
                        adAudio.setAdId(audioObj.has("ad_id") && !audioObj.get("ad_id").isJsonNull() ? audioObj.get("ad_id").getAsInt() : null);
                        adAudio.setAudioFile(audioObj.has("audio_file") && !audioObj.get("audio_file").isJsonNull() ? audioObj.get("audio_file").getAsString() : null);
                        adAudio.setAudioSource(audioObj.has("audio_source") && !audioObj.get("audio_source").isJsonNull() ? audioObj.get("audio_source").getAsString() : null);
                        adAudio.setSortOrder(audioObj.has("sort_order") && !audioObj.get("sort_order").isJsonNull() ? audioObj.get("sort_order").getAsInt() : 0);
                        adAudioList.add(adAudio);
                    }
                }

                adAudioList.sort(Comparator.comparingInt(a -> a.getSortOrder() != null ? a.getSortOrder() : 0));
                ad.setAdAudios(adAudioList);

                // Handle playTimes (can be array or number)
                if (adObj.has("play_times")) {
                    JsonElement ptEl = adObj.get("play_times");
                    if (ptEl.isJsonArray()) {
                        // Custom schedule
                        List<String> times = new ArrayList<>();
                        for (JsonElement t : ptEl.getAsJsonArray()) {
                            times.add(t.getAsString());
                        }
                        ad.setPlayTimes(times);
                    } else if (ptEl.isJsonPrimitive()) {
                        // Interval schedule
                        ad.setPlayTimes(ptEl.getAsInt());
                    }
                }

                // Handle activeDays
                if (adObj.has("active_days") && adObj.get("active_days").isJsonArray()) {
                    List<String> days = new ArrayList<>();
                    for (JsonElement day : adObj.getAsJsonArray("active_days")) {
                        days.add(day.getAsString());
                    }
                    ad.setActiveDays(days);
                }

                ads.add(ad);
            }

            System.out.println("[PlaylistApiService] Fetched " + ads.size() + " ads");

            // Cache ads if needed
            // OfflineCache.saveAds(ads);

            return ads;

        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchAds failed: " + e.getMessage());
            try {
                com.musicplayer.scamusica.service.LogSyncService.getInstance().addErrorLog(
                        "API Fetch Error", "fetchAds - " + e.getMessage());
            } catch (Exception logEx) {}
            // Try cache if available
            // List<Ad> cached = OfflineCache.loadAds();
            return new ArrayList<>();
        }
    }

    public Set<Integer> fetchDefaultSequenceSongIds() {
        Set<Integer> allIds = new HashSet<>();
        try {
            String token = SessionManager.loadToken();
            if (token == null || token.trim().isEmpty() || SessionManager.isTokenExpired(token)) {
                return allIds;
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + token);
            headers.put("Accept", "application/json");

            String endpoint = Utility.BASE_URL.get() + Utility.DEFAULT_SEQUENCE_ENDPOINT.get();
            String response = ApiClient.get(endpoint, headers);

            if (response == null || response.isEmpty()) {
                return allIds;
            }

            JsonObject root = JsonParser.parseString(response).getAsJsonObject();
            if (root.has("data") && root.get("data").isJsonObject()) {
                JsonObject dataObj = root.getAsJsonObject("data");
                if (dataObj.has("song_ids") && dataObj.get("song_ids").isJsonArray()) {
                    JsonArray idsArray = dataObj.getAsJsonArray("song_ids");
                    for (JsonElement idEl : idsArray) {
                        if (idEl.isJsonPrimitive()) {
                            try {
                                allIds.add(idEl.getAsInt());
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] fetchDefaultSequenceSongIds failed: " + e.getMessage());
        }
        return allIds;
    }

    public boolean activateNormalSequence(int sequenceId) {
        try {
            String token = SessionManager.loadToken();
            if (token == null || token.trim().isEmpty() || SessionManager.isTokenExpired(token)) {
                return false;
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + token);
            headers.put("Content-Type", "application/json");
            headers.put("Accept", "application/json");

            JsonObject body = new JsonObject();
            body.addProperty("sequence_id", sequenceId);

            String url = Utility.BASE_URL.get() + "/api/sequence/activate-normal";
            String response = ApiClient.post(url, body.toString(), headers);
            AppLogger.log("[PlaylistApiService] activateNormalSequence response: " + response);
            return response != null && response.contains("\"success\":true");
        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] activateNormalSequence failed: " + e.getMessage());
            return false;
        }
    }

    public boolean deactivateNormalSequence() {
        try {
            String token = SessionManager.loadToken();
            if (token == null || token.trim().isEmpty() || SessionManager.isTokenExpired(token)) {
                return false;
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + token);
            headers.put("Content-Type", "application/json");
            headers.put("Accept", "application/json");

            String url = Utility.BASE_URL.get() + "/api/sequence/deactivate-normal";
            String response = ApiClient.post(url, "{}", headers);
            AppLogger.log("[PlaylistApiService] deactivateNormalSequence response: " + response);
            return response != null && response.contains("\"success\":true");
        } catch (Exception e) {
            AppLogger.log("[PlaylistApiService] deactivateNormalSequence failed: " + e.getMessage());
            return false;
        }
    }
}