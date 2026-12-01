package edu.bellevuecollege.cs450;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CS 450 Lab 2 — the store, with a staging area.
 *
 * The Lab 1 half is already here and working. What Lab 2 adds is the middle
 * state a two-phase commit needs: a value that has been promised but not yet
 * applied, and that survives a restart.
 */
public final class Store {

    private final Map<String, String> data = new ConcurrentHashMap<>();
    private final Map<String, String[]> prepared = new ConcurrentHashMap<>(); // txid -> {key,value}
    private final Path log;

    public Store(Path log) {
        this.log = log;
        recover();
    }

    // ------------------------------------------------- Lab 1, already working

    public void put(String key, String value) { data.put(key, value); }

    public Optional<String> get(String key) { return Optional.ofNullable(data.get(key)); }

    /**
     * Lab 1's DEL, still local to this node. It is logged because recovery
     * now rebuilds 'data' from committed transactions, and an unlogged delete
     * would bring the key back after a restart.
     */
    public synchronized boolean delete(String key) {
        if (!data.containsKey(key)) return false;
        try {
            append(DEL + " " + key);
        } catch (IOException e) {
            throw new UncheckedIOException("could not log DEL " + key, e);
        }
        return data.remove(key) != null;
    }

    public List<String> keys() { return new ArrayList<>(data.keySet()); }

    public int size() { return data.size(); }

    // --------------------------------------------------------------- CP5
    //
    // The log is one record per line, appended and synced before the call
    // that wrote it returns:
    //
    //   PREPARE <txid> <key> <value>    we voted to commit this; value is last
    //   COMMIT <txid>                   the promise was applied
    //   ABORT <txid>                    the promise was discarded
    //   DEL <key>                       Lab 1's local delete
    //
    // Replaying it in order rebuilds both maps: committed values land in
    // 'data', and a PREPARE with no COMMIT or ABORT after it comes back in
    // 'prepared'. That second case is the participant that voted and then
    // never heard the decision.

    private static final String PREPARE = "PREPARE";
    private static final String COMMIT = "COMMIT";
    private static final String ABORT = "ABORT";
    private static final String DEL = "DEL";

    /**
     * Promise to be able to commit this value later.
     *
     * The record is on disk before this returns, so a VOTE_COMMIT sent after
     * it is a promise that survives a restart. If the write fails, the
     * IOException reaches the caller and the vote must be VOTE_ABORT.
     */
    public synchronized void prepare(String txid, String key, String value) throws IOException {
        append(PREPARE + " " + txid + " " + key + " " + value);
        prepared.put(txid, new String[] {key, value});
    }

    /**
     * Apply a promise. False if we never prepared this txid.
     *
     * The COMMIT record goes to disk first. If we crash after writing it,
     * recovery applies the value; if we crash before, the txid comes back as
     * prepared, which is still a promise we can keep.
     */
    public synchronized boolean commit(String txid) throws IOException {
        String[] kv = prepared.get(txid);
        if (kv == null) return false;
        append(COMMIT + " " + txid);
        data.put(kv[0], kv[1]);
        prepared.remove(txid);
        return true;
    }

    /** Discard a promise. Harmless if we never prepared it. */
    public synchronized boolean abort(String txid) throws IOException {
        if (!prepared.containsKey(txid)) return false;
        append(ABORT + " " + txid);
        prepared.remove(txid);
        return true;
    }

    public boolean isPrepared(String txid) { return prepared.containsKey(txid); }

    public int preparedCount() { return prepared.size(); }

    /** The txid of a pending promise on this key, if there is one. */
    public Optional<String> preparedTxidFor(String key) {
        for (Map.Entry<String, String[]> e : prepared.entrySet()) {
            if (e.getValue()[0].equals(key)) return Optional.of(e.getKey());
        }
        return Optional.empty();
    }

    /** Append one line to the log and flush it to disk. Given to you. */
    private synchronized void append(String line) throws IOException {
        if (log == null) return;
        Files.createDirectories(log.toAbsolutePath().getParent());
        Files.writeString(log, line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                StandardOpenOption.SYNC);
    }

    /**
     * Replay the log at startup.
     *
     * A txid that was prepared and never resolved comes back as still
     * prepared, on purpose: this node voted to commit and has not been told
     * the outcome, so it is not allowed to forget the value or to apply it on
     * its own. It stays in 'prepared' until a COMMIT or ABORT for it arrives.
     * Nothing in this lab sends one after a restart, so such a txid stays
     * pending, and TwoPhase.onPrepare refuses new writes to that key.
     *
     * A line that does not parse (for example a record cut short by a crash
     * mid-write) is skipped and reported, not fatal.
     */
    private void recover() {
        if (log == null || !Files.exists(log)) return;
        List<String> lines;
        try {
            lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("could not read " + log + ": " + e.getMessage());
            return;
        }
        for (String line : lines) {
            if (line.isBlank()) continue;
            String[] parts = line.split(" ", 4);   // the value is last and may contain spaces
            switch (parts[0]) {
                case PREPARE -> {
                    if (parts.length == 4) prepared.put(parts[1], new String[] {parts[2], parts[3]});
                    else System.err.println("skipping malformed log line: " + line);
                }
                case COMMIT -> {
                    String[] kv = parts.length >= 2 ? prepared.remove(parts[1]) : null;
                    if (kv != null) data.put(kv[0], kv[1]);
                }
                case ABORT -> {
                    if (parts.length >= 2) prepared.remove(parts[1]);
                }
                case DEL -> {
                    if (parts.length >= 2) data.remove(parts[1]);
                }
                default -> System.err.println("skipping unknown log line: " + line);
            }
        }
        System.out.println("recovered " + data.size() + " key(s), "
                + prepared.size() + " transaction(s) still prepared: " + prepared.keySet());
    }
}
