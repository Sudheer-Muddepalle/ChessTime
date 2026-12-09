package com.example.chess;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A complete chess rules engine for ONE game: legal move generation, castling,
 * en passant, promotion, check / checkmate / stalemate, and the draw rules
 * (insufficient material, 50-move rule, threefold repetition).
 *
 * Board layout: index = row * 8 + col, row 0 = rank 8 (black's back rank),
 * col 0 = file a. So a8 = 0, h8 = 7, a1 = 56, h1 = 63.
 * Pieces: uppercase = white (KQRBNP), lowercase = black (kqrbnp), '.' = empty.
 */
public class ChessGame {

    public static final String START_FEN =
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";

    private static final int[][] KNIGHT = {{-2,-1},{-2,1},{-1,-2},{-1,2},{1,-2},{1,2},{2,-1},{2,1}};
    private static final int[][] KING = {{-1,-1},{-1,0},{-1,1},{0,-1},{0,1},{1,-1},{1,0},{1,1}};
    private static final int[][] ROOK = {{-1,0},{1,0},{0,-1},{0,1}};
    private static final int[][] BISHOP = {{-1,-1},{-1,1},{1,-1},{1,1}};
    private static final char[] PROMOTIONS = {'q', 'r', 'b', 'n'};

    // ---- position ----
    private final char[] b = new char[64];
    private boolean whiteToMove = true;
    private boolean wK, wQ, bK, bQ;      // castling rights
    private int ep = -1;                 // en passant target square, or -1
    private int halfmove = 0;            // for the 50-move rule
    private int fullmove = 1;

    // ---- game record ----
    private String result = null;        // "1-0", "0-1", "1/2-1/2" once finished
    private String reason = null;
    private int lastFrom = -1, lastTo = -1;
    private final Map<String, Integer> seen = new HashMap<>();
    private final List<String> moveList = new ArrayList<>();
    private final StringBuilder capturedByWhite = new StringBuilder();
    private final StringBuilder capturedByBlack = new StringBuilder();
    private List<int[]> cachedMoves = null;

    public ChessGame() {
        this(START_FEN);
    }

    public ChessGame(String fen) {
        loadFen(fen);
    }

    /** Lightweight copy used only for "is this move legal?" tests and perft. */
    private ChessGame(ChessGame o) {
        System.arraycopy(o.b, 0, b, 0, 64);
        whiteToMove = o.whiteToMove;
        wK = o.wK; wQ = o.wQ; bK = o.bK; bQ = o.bQ;
        ep = o.ep;
        halfmove = o.halfmove;
        fullmove = o.fullmove;
    }

    ChessGame copy() {
        return new ChessGame(this);
    }

    /** Raw move application without any bookkeeping; used by the perft tests only. */
    void applyForTest(int from, int to, char promo) {
        apply(from, to, promo);
    }

    private void loadFen(String fen) {
        String[] parts = fen.trim().split("\\s+");
        Arrays.fill(b, '.');
        String[] rows = parts[0].split("/");
        for (int r = 0; r < 8; r++) {
            int c = 0;
            for (char ch : rows[r].toCharArray()) {
                if (Character.isDigit(ch)) c += ch - '0';
                else b[r * 8 + c++] = ch;
            }
        }
        whiteToMove = parts[1].equals("w");
        String cs = parts.length > 2 ? parts[2] : "-";
        wK = cs.contains("K"); wQ = cs.contains("Q");
        bK = cs.contains("k"); bQ = cs.contains("q");
        ep = (parts.length > 3 && !parts[3].equals("-")) ? square(parts[3]) : -1;
        halfmove = parts.length > 4 ? Integer.parseInt(parts[4]) : 0;
        fullmove = parts.length > 5 ? Integer.parseInt(parts[5]) : 1;
        seen.clear();
        seen.put(positionKey(), 1);
    }

    // =====================================================================
    //  Public API used by the WebSocket layer
    // =====================================================================

    public boolean isWhiteToMove() { return whiteToMove; }
    public String getBoardString() { return new String(b); }
    public String getResult() { return result; }
    public String getReason() { return reason; }
    public int getLastFrom() { return lastFrom; }
    public int getLastTo() { return lastTo; }
    public List<String> getMoveList() { return Collections.unmodifiableList(moveList); }
    public int getMoveCount() { return moveList.size(); }
    public String getCapturedByWhite() { return capturedByWhite.toString(); }
    public String getCapturedByBlack() { return capturedByBlack.toString(); }

    /** Square of the king that is currently in check (side to move), or -1. */
    public int checkSquare() {
        if (!inCheck(whiteToMove)) return -1;
        return findKing(whiteToMove);
    }

    /** All legal moves for the side to move as {from, to, promo}. Empty once the game is over. */
    public List<int[]> currentLegalMoves() {
        if (result != null) return Collections.emptyList();
        if (cachedMoves == null) cachedMoves = legalMoves();
        return cachedMoves;
    }

    /**
     * Plays a move for the side to move.
     * @return null on success, otherwise a short error message.
     */
    public String makeMove(int from, int to, char promo) {
        if (result != null) return "The game is over";
        List<int[]> legal = currentLegalMoves();

        char want = promo == 0 ? 'q' : Character.toLowerCase(promo);
        boolean found = false;
        char chosenPromo = 0;
        for (int[] m : legal) {
            if (m[0] == from && m[1] == to) {
                if (m[2] == 0) { found = true; break; }
                if (m[2] == want) { found = true; chosenPromo = want; break; }
            }
        }
        if (!found) return "Illegal move";

        boolean mover = whiteToMove;
        String san = san(from, to, chosenPromo, legal);
        char captured = apply(from, to, chosenPromo);
        if (captured != '.') (mover ? capturedByWhite : capturedByBlack).append(captured);

        lastFrom = from;
        lastTo = to;
        cachedMoves = null;

        String key = positionKey();
        int count = seen.merge(key, 1, Integer::sum);
        updateStatus(mover, count);

        if ("Checkmate".equals(reason)) san += "#";
        else if (inCheck(whiteToMove)) san += "+";
        moveList.add(san);
        return null;
    }

    public void resign(boolean whiteResigns) {
        if (result != null) return;
        result = whiteResigns ? "0-1" : "1-0";
        reason = "Resignation";
        cachedMoves = null;
    }

    /**
     * The given side ran out of time. They lose, unless the opponent could never
     * deliver checkmate with the pieces they have left, in which case it is a draw.
     */
    public void flag(boolean whiteFlagged) {
        if (result != null) return;
        if (hasMatingMaterial(!whiteFlagged)) {
            result = whiteFlagged ? "0-1" : "1-0";
            reason = "Time out";
        } else {
            result = "1/2-1/2";
            reason = "Time out vs insufficient material";
        }
        cachedMoves = null;
    }

    /** Can this side ever checkmate? A pawn, rook, queen or two minor pieces can; a lone king or king + one minor cannot. */
    private boolean hasMatingMaterial(boolean white) {
        int minors = 0;
        for (int i = 0; i < 64; i++) {
            char ch = b[i];
            if (ch == '.' || Character.isUpperCase(ch) != white) continue;
            char l = Character.toLowerCase(ch);
            if (l == 'p' || l == 'r' || l == 'q') return true;
            if (l == 'n' || l == 'b') minors++;
        }
        return minors >= 2;
    }

    // =====================================================================
    //  Rules
    // =====================================================================

    private void updateStatus(boolean mover, int repetitionCount) {
        List<int[]> moves = legalMoves();
        cachedMoves = moves;
        boolean check = inCheck(whiteToMove);
        if (moves.isEmpty()) {
            if (check) {
                result = mover ? "1-0" : "0-1";
                reason = "Checkmate";
            } else {
                result = "1/2-1/2";
                reason = "Stalemate";
            }
        } else if (insufficientMaterial()) {
            result = "1/2-1/2";
            reason = "Insufficient material";
        } else if (halfmove >= 100) {
            result = "1/2-1/2";
            reason = "50-move rule";
        } else if (repetitionCount >= 3) {
            result = "1/2-1/2";
            reason = "Threefold repetition";
        }
    }

    List<int[]> legalMoves() {
        List<int[]> res = new ArrayList<>();
        boolean white = whiteToMove;
        for (int[] m : pseudoMoves()) {
            ChessGame g = copy();
            g.apply(m[0], m[1], (char) m[2]);
            if (!g.inCheck(white)) res.add(m);
        }
        return res;
    }

    /** Applies a move that is already known to be pseudo-legal. Returns the captured piece or '.'. */
    private char apply(int from, int to, char promo) {
        char p = b[from];
        boolean white = Character.isUpperCase(p);
        char lower = Character.toLowerCase(p);
        char captured = b[to];

        // en passant: pawn moves diagonally onto the empty ep square
        if (lower == 'p' && to == ep && captured == '.' && (from % 8) != (to % 8)) {
            int capSq = white ? to + 8 : to - 8;
            captured = b[capSq];
            b[capSq] = '.';
        }

        b[to] = p;
        b[from] = '.';

        // promotion
        if (lower == 'p' && (to / 8 == 0 || to / 8 == 7)) {
            char pc = promo == 0 ? 'q' : Character.toLowerCase(promo);
            b[to] = white ? Character.toUpperCase(pc) : pc;
        }

        // castling: also move the rook
        if (lower == 'k' && Math.abs(to - from) == 2) {
            if (to > from) { b[to - 1] = b[to + 1]; b[to + 1] = '.'; }   // king side
            else           { b[to + 1] = b[to - 2]; b[to - 2] = '.'; }   // queen side
        }

        ep = -1;
        if (lower == 'p' && Math.abs(to - from) == 16) ep = (from + to) / 2;

        if (p == 'K') { wK = false; wQ = false; }
        else if (p == 'k') { bK = false; bQ = false; }
        if (from == 63 || to == 63) wK = false;
        if (from == 56 || to == 56) wQ = false;
        if (from == 7 || to == 7) bK = false;
        if (from == 0 || to == 0) bQ = false;

        halfmove = (lower == 'p' || captured != '.') ? 0 : halfmove + 1;
        if (!white) fullmove++;
        whiteToMove = !white;
        return captured;
    }

    private List<int[]> pseudoMoves() {
        List<int[]> out = new ArrayList<>(64);
        boolean white = whiteToMove;
        for (int sq = 0; sq < 64; sq++) {
            char p = b[sq];
            if (p == '.' || Character.isUpperCase(p) != white) continue;
            int r = sq / 8, c = sq % 8;
            switch (Character.toLowerCase(p)) {
                case 'p' -> genPawn(out, sq, r, c, white);
                case 'n' -> { for (int[] d : KNIGHT) addStep(out, sq, r + d[0], c + d[1], white); }
                case 'k' -> {
                    for (int[] d : KING) addStep(out, sq, r + d[0], c + d[1], white);
                    genCastle(out, white);
                }
                case 'b' -> slide(out, sq, r, c, white, BISHOP);
                case 'r' -> slide(out, sq, r, c, white, ROOK);
                case 'q' -> { slide(out, sq, r, c, white, BISHOP); slide(out, sq, r, c, white, ROOK); }
                default -> { }
            }
        }
        return out;
    }

    private void addStep(List<int[]> out, int from, int nr, int nc, boolean white) {
        if (nr < 0 || nr > 7 || nc < 0 || nc > 7) return;
        int t = nr * 8 + nc;
        if (b[t] == '.' || Character.isUpperCase(b[t]) != white) out.add(new int[]{from, t, 0});
    }

    private void slide(List<int[]> out, int from, int r, int c, boolean white, int[][] dirs) {
        for (int[] d : dirs) {
            int nr = r + d[0], nc = c + d[1];
            while (nr >= 0 && nr < 8 && nc >= 0 && nc < 8) {
                int t = nr * 8 + nc;
                if (b[t] == '.') {
                    out.add(new int[]{from, t, 0});
                } else {
                    if (Character.isUpperCase(b[t]) != white) out.add(new int[]{from, t, 0});
                    break;
                }
                nr += d[0];
                nc += d[1];
            }
        }
    }

    private void genPawn(List<int[]> out, int sq, int r, int c, boolean white) {
        int dir = white ? -1 : 1;
        int startRow = white ? 6 : 1;
        int promoRow = white ? 0 : 7;
        int nr = r + dir;
        if (nr < 0 || nr > 7) return;

        int one = nr * 8 + c;
        if (b[one] == '.') {
            addPawnMove(out, sq, one, nr == promoRow);
            if (r == startRow && b[(nr + dir) * 8 + c] == '.') {
                out.add(new int[]{sq, (nr + dir) * 8 + c, 0});
            }
        }
        for (int dc = -1; dc <= 1; dc += 2) {
            int nc = c + dc;
            if (nc < 0 || nc > 7) continue;
            int t = nr * 8 + nc;
            if (b[t] != '.' && Character.isUpperCase(b[t]) != white) {
                addPawnMove(out, sq, t, nr == promoRow);
            } else if (b[t] == '.' && t == ep) {
                out.add(new int[]{sq, t, 0});
            }
        }
    }

    private void addPawnMove(List<int[]> out, int from, int to, boolean promotes) {
        if (promotes) {
            for (char pc : PROMOTIONS) out.add(new int[]{from, to, pc});
        } else {
            out.add(new int[]{from, to, 0});
        }
    }

    private void genCastle(List<int[]> out, boolean white) {
        if (white) {
            if (b[60] != 'K') return;
            if (wK && b[63] == 'R' && b[61] == '.' && b[62] == '.'
                    && !attacked(60, false) && !attacked(61, false) && !attacked(62, false)) {
                out.add(new int[]{60, 62, 0});
            }
            if (wQ && b[56] == 'R' && b[57] == '.' && b[58] == '.' && b[59] == '.'
                    && !attacked(60, false) && !attacked(59, false) && !attacked(58, false)) {
                out.add(new int[]{60, 58, 0});
            }
        } else {
            if (b[4] != 'k') return;
            if (bK && b[7] == 'r' && b[5] == '.' && b[6] == '.'
                    && !attacked(4, true) && !attacked(5, true) && !attacked(6, true)) {
                out.add(new int[]{4, 6, 0});
            }
            if (bQ && b[0] == 'r' && b[1] == '.' && b[2] == '.' && b[3] == '.'
                    && !attacked(4, true) && !attacked(3, true) && !attacked(2, true)) {
                out.add(new int[]{4, 2, 0});
            }
        }
    }

    /** Is square sq attacked by the given colour? */
    boolean attacked(int sq, boolean byWhite) {
        int r = sq / 8, c = sq % 8;

        int pr = byWhite ? r + 1 : r - 1;
        char pawn = byWhite ? 'P' : 'p';
        if (pr >= 0 && pr < 8) {
            if (c > 0 && b[pr * 8 + c - 1] == pawn) return true;
            if (c < 7 && b[pr * 8 + c + 1] == pawn) return true;
        }

        char kn = byWhite ? 'N' : 'n';
        for (int[] d : KNIGHT) {
            int nr = r + d[0], nc = c + d[1];
            if (nr >= 0 && nr < 8 && nc >= 0 && nc < 8 && b[nr * 8 + nc] == kn) return true;
        }

        char ki = byWhite ? 'K' : 'k';
        for (int[] d : KING) {
            int nr = r + d[0], nc = c + d[1];
            if (nr >= 0 && nr < 8 && nc >= 0 && nc < 8 && b[nr * 8 + nc] == ki) return true;
        }

        char rook = byWhite ? 'R' : 'r', bishop = byWhite ? 'B' : 'b', queen = byWhite ? 'Q' : 'q';
        if (rayHits(r, c, ROOK, rook, queen)) return true;
        return rayHits(r, c, BISHOP, bishop, queen);
    }

    private boolean rayHits(int r, int c, int[][] dirs, char a, char q) {
        for (int[] d : dirs) {
            int nr = r + d[0], nc = c + d[1];
            while (nr >= 0 && nr < 8 && nc >= 0 && nc < 8) {
                char ch = b[nr * 8 + nc];
                if (ch != '.') {
                    if (ch == a || ch == q) return true;
                    break;
                }
                nr += d[0];
                nc += d[1];
            }
        }
        return false;
    }

    private int findKing(boolean white) {
        char k = white ? 'K' : 'k';
        for (int i = 0; i < 64; i++) if (b[i] == k) return i;
        return -1;
    }

    boolean inCheck(boolean white) {
        int k = findKing(white);
        return k >= 0 && attacked(k, !white);
    }

    private boolean insufficientMaterial() {
        int knights = 0, bishops = 0;
        Set<Integer> bishopColours = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            char ch = Character.toLowerCase(b[i]);
            if (ch == '.' || ch == 'k') continue;
            if (ch == 'p' || ch == 'r' || ch == 'q') return false;
            if (ch == 'n') knights++;
            else { bishops++; bishopColours.add(((i / 8) + (i % 8)) % 2); }
        }
        if (knights + bishops <= 1) return true;                    // K v K, K+minor v K
        return knights == 0 && bishopColours.size() == 1;           // only same-coloured bishops
    }

    private boolean epCapturable() {
        if (ep < 0) return false;
        int r = ep / 8, c = ep % 8;
        char pawn = whiteToMove ? 'P' : 'p';
        int pr = whiteToMove ? r + 1 : r - 1;
        if (pr < 0 || pr > 7) return false;
        for (int dc = -1; dc <= 1; dc += 2) {
            int nc = c + dc;
            if (nc >= 0 && nc < 8 && b[pr * 8 + nc] == pawn) return true;
        }
        return false;
    }

    private String positionKey() {
        return new String(b) + (whiteToMove ? 'w' : 'b')
                + (wK ? 'K' : '-') + (wQ ? 'Q' : '-') + (bK ? 'k' : '-') + (bQ ? 'q' : '-')
                + (epCapturable() ? String.valueOf(ep) : "");
    }

    // =====================================================================
    //  Notation helpers
    // =====================================================================

    static int square(String name) {
        int file = name.charAt(0) - 'a';
        int rank = name.charAt(1) - '0';
        return (8 - rank) * 8 + file;
    }

    static String name(int sq) {
        return "" + (char) ('a' + sq % 8) + (char) ('0' + 8 - sq / 8);
    }

    /** Standard algebraic notation (without the + / # suffix, added later). */
    private String san(int from, int to, char promo, List<int[]> legal) {
        char p = b[from];
        char lower = Character.toLowerCase(p);
        if (lower == 'k' && Math.abs(to - from) == 2) return to > from ? "O-O" : "O-O-O";

        boolean capture = b[to] != '.' || (lower == 'p' && to == ep && from % 8 != to % 8);
        StringBuilder sb = new StringBuilder();
        if (lower == 'p') {
            if (capture) sb.append((char) ('a' + from % 8)).append('x');
            sb.append(name(to));
            if (promo != 0) sb.append('=').append(Character.toUpperCase(promo));
        } else {
            sb.append(Character.toUpperCase(p));
            boolean ambiguous = false, sameFile = false, sameRank = false;
            for (int[] m : legal) {
                if (m[1] == to && m[0] != from && b[m[0]] == p) {
                    ambiguous = true;
                    if (m[0] % 8 == from % 8) sameFile = true;
                    if (m[0] / 8 == from / 8) sameRank = true;
                }
            }
            if (ambiguous) {
                if (!sameFile) sb.append((char) ('a' + from % 8));
                else if (!sameRank) sb.append((char) ('0' + 8 - from / 8));
                else sb.append(name(from));
            }
            if (capture) sb.append('x');
            sb.append(name(to));
        }
        return sb.toString();
    }
}
