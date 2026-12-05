package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The decision trace behind {@link BlackBox}: one line per event, kept in memory for the dump and
 * appended to debug/trace.log for reading after the fact.
 *
 * The file is opened once and kept open; lines are buffered and flushed once a second by BlackBox
 * (and before every dump), so a trace line costs a string copy and nothing else on the tick thread.
 * At startup a file over MAX_FILE_BYTES is moved aside to trace.1.log -- one generation, the dumps
 * carrying their own copy of the recent lines.
 *
 * Every method may be called from any thread.
 */
final class BlackBoxTrace {
    static final int RING_LINES = 4000;
    private static final long MAX_FILE_BYTES = 50L * 1024 * 1024;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final Path file;
    private final ArrayDeque<String> ring = new ArrayDeque<>(RING_LINES);
    private long total;
    private BufferedWriter writer;
    private boolean fileFailed;

    BlackBoxTrace(Path file) {
        this.file = file;
        open();
    }

    private synchronized void open() {
        try {
            Files.createDirectories(file.getParent());

            if (Files.exists(file) && Files.size(file) > MAX_FILE_BYTES) {
                Files.move(file, file.resolveSibling("trace.1.log"), StandardCopyOption.REPLACE_EXISTING);
            }

            writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            fileFailed = false;
        } catch (IOException e) {
            fileFailed = true;
            writer = null;
            HighwayScanAddon.LOG.warn("BlackBox: trace file {} cannot be opened: {}", file, e.toString());
        }
    }

    /**
     * Records one line. kind is a short tag (CHAT, STATE, POS, TRIP ...), where the position prefix
     * BlackBox works out, text the message itself, its newlines flattened so one line stays one line.
     */
    synchronized void line(String kind, String where, String text) {
        String flat = text == null ? "" : text.replace('\r', ' ').replace('\n', ' ');
        String full = TIME.format(LocalDateTime.now()) + " " + where + " " + kind + " " + flat;

        if (ring.size() >= RING_LINES) ring.pollFirst();
        ring.addLast(full);
        total++;

        if (writer == null || fileFailed) return;

        try {
            writer.write(full);
            writer.newLine();
        } catch (IOException e) {
            fileFailed = true;
            HighwayScanAddon.LOG.warn("BlackBox: trace file write failed, giving the file up: {}", e.toString());
        }
    }

    synchronized void flush() {
        if (writer == null) return;

        try {
            writer.flush();
        } catch (IOException e) {
            fileFailed = true;
        }
    }

    /** The most recent lines, oldest first; everything held when n is larger than the ring. */
    synchronized List<String> recent(int n) {
        List<String> out = new ArrayList<>(Math.min(n, ring.size()));
        int skip = Math.max(0, ring.size() - n);
        int i = 0;

        for (String s : ring) {
            if (i++ < skip) continue;
            out.add(s);
        }

        return out;
    }

    /**
     * Whether any line recorded at or after the cursor (a value of total() taken earlier) contains
     * needle. The test machinery's own lines name the tests, and a test must not find itself.
     */
    synchronized boolean anyLineContains(String needle, long fromTotal) {
        long index = total - ring.size();

        for (String s : ring) {
            if (index++ < fromTotal) continue;
            if (s.contains(" TEST ")) continue;
            if (s.contains(needle)) return true;
        }

        return false;
    }

    /** How many lines have ever been added: a cursor for anyLineContains. */
    synchronized long total() {
        return total;
    }

    synchronized void close() {
        if (writer == null) return;

        try {
            writer.flush();
            writer.close();
        } catch (IOException ignored) {
        }

        writer = null;
    }
}
