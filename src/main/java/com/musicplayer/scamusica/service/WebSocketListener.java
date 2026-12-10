package com.musicplayer.scamusica.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.musicplayer.scamusica.util.AppLogger;
import com.musicplayer.scamusica.util.Utility;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * WebSocket client for real-time server push events (e.g., Normal Sequence activation/deactivation).
 */
public class WebSocketListener implements WebSocket.Listener {

    private static WebSocketListener instance;
    private WebSocket webSocket;
    private final ScheduledExecutorService reconnectScheduler;
    private Consumer<JsonObject> messageHandler;
    private volatile boolean running = true;
    private StringBuilder messageBuffer = new StringBuilder();

    private WebSocketListener() {
        this.reconnectScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "WebSocket-Reconnect");
            t.setDaemon(true);
            return t;
        });
    }

    public static synchronized WebSocketListener getInstance() {
        if (instance == null) {
            instance = new WebSocketListener();
        }
        return instance;
    }

    public void setMessageHandler(Consumer<JsonObject> messageHandler) {
        this.messageHandler = messageHandler;
    }

    public void start() {
        connect();
    }

    private synchronized void connect() {
        if (!running) return;

        try {
            String baseUrl = Utility.BASE_URL.get();
            String wsUrl;
            if (baseUrl.startsWith("https://")) {
                wsUrl = baseUrl.replace("https://", "wss://") + "/ws";
            } else if (baseUrl.startsWith("http://")) {
                wsUrl = baseUrl.replace("http://", "ws://") + "/ws";
            } else {
                wsUrl = "ws://" + baseUrl + "/ws";
            }

            AppLogger.log("[WebSocketListener] Connecting to " + wsUrl);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(URI.create(wsUrl), this)
                    .thenAccept(ws -> {
                        this.webSocket = ws;
                        AppLogger.log("[WebSocketListener] Connected successfully");
                    })
                    .exceptionally(ex -> {
                        AppLogger.log("[WebSocketListener] Connection failed: " + ex.getMessage());
                        scheduleReconnect();
                        return null;
                    });
        } catch (Exception e) {
            AppLogger.log("[WebSocketListener] Error initiating connection: " + e.getMessage());
            scheduleReconnect();
        }
    }

    private void scheduleReconnect() {
        if (!running) return;
        reconnectScheduler.schedule(this::connect, 15, TimeUnit.SECONDS);
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        AppLogger.log("[WebSocketListener] WebSocket session opened");
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        messageBuffer.append(data);
        if (last) {
            String fullMessage = messageBuffer.toString();
            messageBuffer = new StringBuilder();
            try {
                JsonObject json = JsonParser.parseString(fullMessage).getAsJsonObject();
                if (messageHandler != null) {
                    messageHandler.accept(json);
                }
            } catch (Exception e) {
                AppLogger.log("[WebSocketListener] Failed to parse message: " + e.getMessage());
            }
        }
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        AppLogger.log("[WebSocketListener] Closed: " + statusCode + ", reason: " + reason);
        scheduleReconnect();
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        AppLogger.log("[WebSocketListener] Error: " + error.getMessage());
        scheduleReconnect();
    }

    public void stop() {
        running = false;
        try {
            if (webSocket != null) {
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "App closing");
            }
        } catch (Exception ignored) {}
        try {
            reconnectScheduler.shutdownNow();
        } catch (Exception ignored) {}
    }
}
