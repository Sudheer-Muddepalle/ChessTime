package com.example.chess;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * One chess room: two seats (white / black), the current game, and all the
 * rules about who may do what. It has no Spring dependency, so it can be
 * unit-tested with a fake {@link Client}.
 *
 * Seats are tied to a client-generated token (kept in the browser's
 * localStorage), NOT to the socket. That is what lets a phone that was
 * suspended in the background reconnect and take its old seat back.
 */
public class ChessRoom {

    /** A connected browser. The Spring layer wraps a WebSocketSession in this. */
    public interface Client {
        boolean isOpen();
        void send(String json) throws IOException;
        void close();
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Time each player gets for the whole game. Change this one number to change the time control. */
    public static final long DEFAULT_TIME_MS = 15L * 60 * 1000;

    private final String code;
    private ChessGame game = new ChessGame();
    private int gameNumber = 1;

    private String whiteToken, blackToken;
    private Client white, black;
    private volatile long lastActive = System.currentTimeMillis();

    // ---- chess clocks (the server is the only source of truth for time) ----
    private final long initialMs;
    private final LongSupplier now;
    private long whiteMs, blackMs;      // time left, as of the last time the clock was "charged"
    private long turnStartedAt = 0;     // when the side to move started thinking; 0 = clock stopped

    public ChessRoom(String code) {
        this(code, DEFAULT_TIME_MS, System::currentTimeMillis);
    }

    /** Package-private so tests can use a short time control and a fake clock. */
    ChessRoom(String code, long initialMs, LongSupplier now) {
        this.code = code;
        this.initialMs = initialMs;
        this.now = now;
        this.whiteMs = initialMs;
        this.blackMs = initialMs;
    }

    public long getLastActive() { return lastActive; }

    public synchronized boolean hasConnectedClients() {
        return (white != null && white.isOpen()) || (black != null && black.isOpen());
    }

    // ------------------------------------------------------------------
    //  Actions
    // ------------------------------------------------------------------

    /** Seats the client. Returns "w", "b", or null if the room is full. */
    public synchronized String join(String token, Client c) {
        touch();
        String colour;
        if (token.equals(whiteToken)) {
            takeOver(white, c);
            white = c;
            colour = "w";
        } else if (token.equals(blackToken)) {
            takeOver(black, c);
            black = c;
            colour = "b";
        } else if (whiteToken == null) {
            whiteToken = token;
            white = c;
            colour = "w";
        } else if (blackToken == null) {
            blackToken = token;
            black = c;
            colour = "b";
        } else {
            return null;
        }
        if (blackToken != null) startClock();   // both players are here: White's clock starts
        sendJoined(c, colour);
        broadcast();
        return colour;
    }

    public synchronized void move(Client c, int from, int to, String promo) {
        touch();
        String colour = colourOf(c);
        if (colour == null) { error(c, "You are not seated in this room"); return; }
        if (blackToken == null) { error(c, "Waiting for an opponent to join"); return; }
        if (game.getResult() != null) { error(c, "The game is over"); return; }
        if (game.isWhiteToMove() != colour.equals("w")) { error(c, "It is not your turn"); return; }
        if (from < 0 || from > 63 || to < 0 || to > 63) { error(c, "Illegal move"); return; }

        // Charge the mover for the time they just used. If that was more than they had, the move is too late.
        if (clockRunning()) {
            boolean moverIsWhite = game.isWhiteToMove();
            chargeCurrentPlayer();
            if ((moverIsWhite ? whiteMs : blackMs) <= 0) {
                loseOnTime(moverIsWhite);
                return;
            }
        }

        char p = (promo == null || promo.isEmpty()) ? 0 : promo.charAt(0);
        String err = game.makeMove(from, to, p);
        if (err != null) { error(c, err); return; }
        if (game.getResult() != null) turnStartedAt = 0;   // mate / draw: stop the clock
        broadcast();
    }

    public synchronized void resign(Client c) {
        touch();
        String colour = colourOf(c);
        if (colour == null) return;
        if (blackToken == null || game.getResult() != null) { error(c, "Nothing to resign"); return; }
        stopClock();
        game.resign(colour.equals("w"));
        broadcast();
    }

    /** Called about twice a second by the Spring layer: ends the game if the side to move has run out of time. */
    public synchronized void checkTimeout() {
        if (!clockRunning() || game.getResult() != null) return;
        boolean whiteToMove = game.isWhiteToMove();
        if (remaining(whiteToMove) > 0) return;
        loseOnTime(whiteToMove);
    }

    /** Starts the next game. Only allowed once the current one has finished; colours swap. */
    public synchronized void newGame(Client c) {
        touch();
        if (colourOf(c) == null) return;
        if (game.getResult() == null) { error(c, "The current game is not finished yet"); return; }

        game = new ChessGame();
        gameNumber++;
        whiteMs = initialMs;
        blackMs = initialMs;
        turnStartedAt = 0;

        String t = whiteToken; whiteToken = blackToken; blackToken = t;
        Client s = white; white = black; black = s;
        startClock();

        if (white != null) sendJoined(white, "w");
        if (black != null) sendJoined(black, "b");
        broadcast();
    }

    public synchronized void disconnect(Client c) {
        if (c == white) white = null;
        if (c == black) black = null;
        broadcast();   // tells the remaining player their opponent went offline
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    private void touch() { lastActive = System.currentTimeMillis(); }

    // ---- clock helpers (all called with the room lock held) ----

    private boolean clockRunning() { return turnStartedAt != 0; }

    /** Time left for a side right now, including the time they are currently using. */
    private long remaining(boolean forWhite) {
        long ms = forWhite ? whiteMs : blackMs;
        if (clockRunning() && game.isWhiteToMove() == forWhite) ms -= now.getAsLong() - turnStartedAt;
        return Math.max(ms, 0);
    }

    /** Takes the time used so far off the side to move, and restarts the stopwatch from now. */
    private void chargeCurrentPlayer() {
        long t = now.getAsLong();
        long used = t - turnStartedAt;
        if (game.isWhiteToMove()) whiteMs -= used; else blackMs -= used;
        turnStartedAt = t;
    }

    private void startClock() {
        if (!clockRunning() && game.getResult() == null) turnStartedAt = now.getAsLong();
    }

    private void stopClock() {
        if (!clockRunning()) return;
        chargeCurrentPlayer();
        turnStartedAt = 0;
        whiteMs = Math.max(whiteMs, 0);
        blackMs = Math.max(blackMs, 0);
    }

    private void loseOnTime(boolean whiteRanOut) {
        if (whiteRanOut) whiteMs = 0; else blackMs = 0;
        turnStartedAt = 0;
        game.flag(whiteRanOut);
        broadcast();
    }

    private String colourOf(Client c) {
        if (c == white) return "w";
        if (c == black) return "b";
        return null;
    }

    private void takeOver(Client old, Client fresh) {
        if (old != null && old != fresh && old.isOpen()) old.close();
    }

    private void sendJoined(Client c, String colour) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", "joined");
        n.put("colour", colour);
        n.put("room", code);
        n.put("game", gameNumber);
        safeSend(c, n);
    }

    private void error(Client c, String message) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", "error");
        n.put("message", message);
        safeSend(c, n);
    }

    private void broadcast() {
        if (white != null) safeSend(white, stateFor("w"));
        if (black != null) safeSend(black, stateFor("b"));
    }

    private void safeSend(Client c, ObjectNode node) {
        try {
            if (c.isOpen()) c.send(MAPPER.writeValueAsString(node));
        } catch (IOException | RuntimeException ignored) {
            // A dead socket must never break the other player's update.
        }
    }

    ObjectNode stateFor(String colour) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("type", "state");
        n.put("board", game.getBoardString());
        n.put("turn", game.isWhiteToMove() ? "w" : "b");
        n.put("game", gameNumber);
        n.put("result", game.getResult());
        n.put("reason", game.getReason());
        n.put("check", game.checkSquare());
        n.put("lastFrom", game.getLastFrom());
        n.put("lastTo", game.getLastTo());
        n.put("capW", game.getCapturedByWhite());
        n.put("capB", game.getCapturedByBlack());
        n.put("whiteOn", white != null && white.isOpen());
        n.put("blackOn", black != null && black.isOpen());
        n.put("started", blackToken != null);
        n.put("whiteMs", remaining(true));       // time left, as of this message
        n.put("blackMs", remaining(false));
        n.put("clockRunning", clockRunning());

        ArrayNode moves = n.putArray("moves");
        for (String m : game.getMoveList()) moves.add(m);

        // Legal targets are only sent to the player whose turn it is.
        ObjectNode legal = n.putObject("legal");
        boolean myTurn = blackToken != null && game.getResult() == null
                && game.isWhiteToMove() == colour.equals("w");
        if (myTurn) {
            for (int[] m : game.currentLegalMoves()) {
                ArrayNode targets = legal.withArray(String.valueOf(m[0]));
                boolean dup = false;
                for (int i = 0; i < targets.size(); i++) if (targets.get(i).asInt() == m[1]) dup = true;
                if (!dup) targets.add(m[1]);
            }
        }
        return n;
    }

    /** Exposed for tests. */
    List<String> moveList() { return game.getMoveList(); }
}
