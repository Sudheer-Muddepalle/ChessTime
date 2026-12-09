package com.example.chess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin Spring adapter: turns WebSocket frames into calls on {@link ChessRoom}.
 *
 * Client -> server (JSON):
 *   {"type":"join","room":"ABC","token":"<random id kept in the browser>"}
 *   {"type":"move","from":52,"to":36,"promo":"q"}      (promo only for pawn promotion)
 *   {"type":"resign"}
 *   {"type":"newgame"}
 */
@Component
public class ChessWebSocketHandler extends TextWebSocketHandler {

    private static final long ROOM_IDLE_MILLIS = 3L * 60 * 60 * 1000;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, ChessRoom> rooms = new ConcurrentHashMap<>();

    /** Wraps a WebSocketSession; sending is synchronized because sessions are not thread-safe. */
    private static final class SessionClient implements ChessRoom.Client {
        private final WebSocketSession session;
        SessionClient(WebSocketSession session) { this.session = session; }

        @Override public boolean isOpen() { return session.isOpen(); }

        @Override public void send(String json) throws IOException {
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
        }

        @Override public void close() {
            try { session.close(CloseStatus.NORMAL); } catch (IOException ignored) { }
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        JsonNode json = mapper.readTree(message.getPayload());
        String type = json.path("type").asText();
        SessionClient client = clientOf(session);

        if ("join".equals(type)) {
            String code = json.path("room").asText().trim().toUpperCase();
            String token = json.path("token").asText();
            if (code.isEmpty() || code.length() > 12 || token.isEmpty() || token.length() > 64) {
                client.send("{\"type\":\"error\",\"message\":\"Room code and token are required\"}");
                return;
            }
            ChessRoom room = rooms.computeIfAbsent(code, ChessRoom::new);
            if (room.join(token, client) == null) {
                client.send("{\"type\":\"error\",\"message\":\"Room is full\",\"fatal\":true}");
                return;
            }
            session.getAttributes().put("room", code);
            return;
        }

        Object code = session.getAttributes().get("room");
        ChessRoom room = code == null ? null : rooms.get((String) code);
        if (room == null) {
            client.send("{\"type\":\"error\",\"message\":\"Join a room first\"}");
            return;
        }

        switch (type) {
            case "move" -> room.move(client, json.path("from").asInt(-1), json.path("to").asInt(-1),
                    json.path("promo").asText(""));
            case "resign" -> room.resign(client);
            case "newgame" -> room.newGame(client);
            default -> client.send("{\"type\":\"error\",\"message\":\"Unknown message type\"}");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Object code = session.getAttributes().get("room");
        if (code == null) return;
        ChessRoom room = rooms.get((String) code);
        if (room != null) room.disconnect(clientOf(session));
    }

    /** One SessionClient per session, so identity comparisons inside ChessRoom work. */
    private SessionClient clientOf(WebSocketSession session) {
        return (SessionClient) session.getAttributes().computeIfAbsent("client", k -> new SessionClient(session));
    }

    /** Ends games where the side to move has run out of time, even if nobody sends a message. */
    @Scheduled(fixedDelay = 500)
    public void tickClocks() {
        for (ChessRoom room : rooms.values()) room.checkTimeout();
    }

    /** Drop rooms nobody is connected to and nobody has touched for a few hours. */
    @Scheduled(fixedDelay = 10 * 60 * 1000)
    public void cleanUpIdleRooms() {
        long now = System.currentTimeMillis();
        rooms.entrySet().removeIf(e -> !e.getValue().hasConnectedClients()
                && now - e.getValue().getLastActive() > ROOM_IDLE_MILLIS);
    }
}
