package edu.bellevuecollege.cs450;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CS 450 Lab 2 — two-phase commit on PUT.
 *
 * The node that received the PUT is the coordinator. Everybody else, this node
 * included, is a participant.
 *
 * This node's own participant role is played by calling onPrepare / onCommit /
 * onAbort directly rather than over a socket: Peers.askAll goes to
 * membership.peers(), which leaves this node out, the same choice the lock
 * makes. So "every member" below is always "me, plus every peer".
 *
 * Timeouts: a peer that does not answer within PEER_TIMEOUT_MS (5 s in
 * docker-compose.yml) comes back as null from askAll and counts as a no vote.
 *
 * The Lamport clock is not touched here. None of PREPARE, VOTE_*, COMMIT,
 * ABORT or ACK carries a timestamp in the protocol, so there is nothing to
 * merge on receipt; the clock moves only on the messages that carry one
 * (PING/PONG and LOCK/RELEASE). The ordering 2PC needs comes from the lock.
 */
public final class TwoPhase {

    private final Store store;
    private final LockManager locks;
    private final Peers peers;
    private final String selfId;

    /**
     * Part of every txid, so ids stay unique across a restart of this node.
     * Without it a restarted coordinator would count from 1 again and could
     * reuse a txid that a peer still has sitting in its prepare log.
     */
    private final long bootId = System.currentTimeMillis();
    private final AtomicLong nextTxn = new AtomicLong();

    public TwoPhase(Store store, LockManager locks, Peers peers, String selfId) {
        this.store = store;
        this.locks = locks;
        this.peers = peers;
        this.selfId = selfId;
    }

    /**
     * Coordinator. Returns the line to send back to the client.
     *
     * The order is not arbitrary. Lock first, so two coordinators cannot run
     * overlapping transactions on one key. Then prepare, then decide, then
     * release -- releasing before the decision has reached everyone lets a
     * second write interleave with the first one's commit.
     */
    public String put(String key, String value) {
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            // PREPARE is one line on the wire and one line in the log.
            return "ERR value contains a line break";
        }
        if (!locks.acquire(key)) {
            return "ERR could not acquire lock for " + key;
        }
        try {
            String txid = newTxid();

            // Phase 1: collect a vote from every member, this node included.
            List<String> votes = new ArrayList<>();
            votes.add(onPrepare(txid, key, value));
            votes.addAll(peers.askAll("PREPARE " + txid + " " + key + " " + value));

            int noAnswer = 0;
            int voteAbort = 0;
            for (String vote : votes) {
                if (vote == null) noAnswer++;                               // timed out or unreachable
                else if (!vote.equals("VOTE_COMMIT " + txid)) voteAbort++;  // VOTE_ABORT or anything else
            }
            boolean allCommit = noAnswer == 0 && voteAbort == 0;

            // Phase 2: tell everyone the decision and wait for the ACKs.
            // Peers that voted abort or never answered get the ABORT too;
            // ABORT is harmless on a node that never prepared.
            String decision = allCommit ? "COMMIT" : "ABORT";
            List<String> acks = new ArrayList<>();
            acks.add(allCommit ? onCommit(txid) : onAbort(txid));
            acks.addAll(peers.askAll(decision + " " + txid));

            int missing = 0;
            for (String ack : acks) {
                if (!("ACK " + txid).equals(ack)) missing++;
            }

            if (!allCommit) {
                return "ERR aborted " + txid + ": " + voteAbort + " member(s) voted abort, "
                        + noAnswer + " did not answer";
            }
            if (missing > 0) {
                // The decision was COMMIT and cannot be taken back. A member
                // that missed it still has the value prepared and will not
                // apply it until it hears COMMIT, which nothing re-sends. So
                // this is not "committed everywhere", and the client is told.
                return "ERR committed " + txid + " but " + missing
                        + " member(s) did not acknowledge";
            }
            return "OK";
        } finally {
            locks.release(key);
        }
    }

    /** selfId.bootId.n -- unique per node, per boot, per transaction. */
    private String newTxid() {
        return selfId + "." + bootId + "." + nextTxn.incrementAndGet();
    }

    // ------------------------------------------------------- participant

    /**
     * Prepare, then vote. The value is on disk before VOTE_COMMIT is
     * returned (Store.prepare syncs the log), so the vote is a promise this
     * node can keep after a restart.
     *
     * Votes VOTE_ABORT if the write fails, or if this key already has a
     * different transaction prepared. The second case only happens when an
     * earlier coordinator died between PREPARE and its decision: that value
     * is still promised, and accepting a second write to the same key would
     * let the two land in either order.
     */
    public String onPrepare(String txid, String key, String value) {
        if (store.isPrepared(txid)) return "VOTE_COMMIT " + txid;   // repeated PREPARE

        Optional<String> pending = store.preparedTxidFor(key);
        if (pending.isPresent()) {
            System.err.println("vote abort " + txid + ": " + key
                    + " is still prepared under " + pending.get());
            return "VOTE_ABORT " + txid;
        }
        try {
            store.prepare(txid, key, value);
            return "VOTE_COMMIT " + txid;
        } catch (IOException e) {
            System.err.println("vote abort " + txid + ": could not log prepare: " + e.getMessage());
            return "VOTE_ABORT " + txid;
        }
    }

    /** Apply the promised value. ERR if this node never prepared the txid. */
    public String onCommit(String txid) {
        try {
            if (store.commit(txid)) return "ACK " + txid;
            return "ERR no prepared transaction " + txid;
        } catch (IOException e) {
            // The txid is still prepared, so a repeated COMMIT can succeed.
            return "ERR could not log commit " + txid + ": " + e.getMessage();
        }
    }

    /** Discard the promise. Acknowledged even if it was never prepared here. */
    public String onAbort(String txid) {
        try {
            store.abort(txid);
            return "ACK " + txid;
        } catch (IOException e) {
            return "ERR could not log abort " + txid + ": " + e.getMessage();
        }
    }
}
