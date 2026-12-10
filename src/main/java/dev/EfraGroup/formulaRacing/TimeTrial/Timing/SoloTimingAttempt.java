package dev.EfraGroup.formulaRacing.TimeTrial.Timing;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

public final class SoloTimingAttempt {

    public enum State {
        ARMED,
        RUNNING,
        FINISH_PENDING,
        FINALIZED,
        ABORTED
    }

    private static final long MAX_DURATION_NANOS = 86_400_000_000_000L;

    private final UUID runId;
    private final String trackName;
    private State state;
    private long lastSequence = -1L;
    private Long clientStartNanos;
    private Long clientFinishNanos;
    private long startNanos;
    private long finishNanos;
    /** Server-observed crossing instants (millis since attempt start) per region key. */
    private final Map<String, Long> observedCrossingMillis = new ConcurrentHashMap<>();
    /** How many client reports violated the observed window (progressive strike). */
    private volatile int proposalViolations;
    /** Highest checkpoint index accepted from the client so far (-1 = none). */
    private volatile int lastAcceptedCheckpointIndex = -1;
    private final CompletableFuture<OfficialTime> resolution = new CompletableFuture<>();

    public SoloTimingAttempt(UUID runId, String trackName) {
        this.runId = runId;
        this.trackName = trackName;
        this.state = State.ARMED;
    }

    public synchronized UUID getRunId() {
        return this.runId;
    }

    public synchronized String getTrackName() {
        return this.trackName;
    }

    public synchronized State getState() {
        return this.state;
    }

    public synchronized long getLastSequence() {
        return this.lastSequence;
    }

    public synchronized Long getClientStartNanos() {
        return this.clientStartNanos;
    }

    public synchronized Long getClientFinishNanos() {
        return this.clientFinishNanos;
    }

    public synchronized long getStartNanos() {
        return this.startNanos;
    }

    public synchronized long getFinishNanos() {
        return this.finishNanos;
    }

    public synchronized long getServerElapsedMillis() {
        return this.startNanos <= 0L
            ? 0L
            : Math.max(0L, this.finishNanos - this.startNanos) / 1_000_000L;
    }

    public synchronized CompletableFuture<OfficialTime> getResolution() {
        return this.resolution;
    }

    public synchronized boolean isActive() {
        return this.state == State.ARMED || this.state == State.RUNNING || this.state == State.FINISH_PENDING;
    }

    public synchronized boolean tryStart(long startNanos) {
        if (this.state != State.ARMED) {
            return false;
        }
        this.startNanos = startNanos;
        this.state = State.RUNNING;
        return true;
    }

    /**
     * Re-bases a tentativa no início de um novo timer quando ela ficou presa em RUNNING de uma
     * corrida anterior (o caminho de reset nãoabortou a tentativa).
     *
     * <p>Só avança quando o novo start é estritamente mais recente, então nunca mexe numa
     * tentativa sã: se o {@code startNanos} recebido for anterior ou igual ao já gravado
     * (mesma corrida, ou um pacote fora de ordem), a tentativa é mantida intacta.</p>
     *
     * <p>Os dados do cliente (sequence, start/finish de rede) são descartados junto: eles
     * descrevem a corrida velha e reaproveitá-los contaminaria a resolução.</p>
     */
    public synchronized boolean tryRestart(long startNanos) {
        if (this.state != State.RUNNING || startNanos <= 0L || startNanos <= this.startNanos) {
            return false;
        }
        this.startNanos = startNanos;
        this.lastSequence = -1L;
        this.clientStartNanos = null;
        this.clientFinishNanos = null;
        this.finishNanos = 0L;
        return true;
    }

    public synchronized boolean acceptClientStart(long sequence, long startNanos) {
        if (
            (this.state != State.ARMED && this.state != State.RUNNING)
                || sequence <= this.lastSequence
                || startNanos <= 0L
        ) {
            return false;
        }
        this.lastSequence = sequence;
        this.clientStartNanos = startNanos;
        return true;
    }

    public synchronized boolean acceptClientFinish(
        long sequence,
        long startNanos,
        long finishNanos
    ) {
        if (
            (this.state != State.ARMED
                && this.state != State.RUNNING
                && this.state != State.FINISH_PENDING)
                || this.clientStartNanos == null
                || sequence <= this.lastSequence
                || startNanos <= 0L
                || finishNanos <= startNanos
                || finishNanos - startNanos > MAX_DURATION_NANOS
        ) {
            return false;
        }
        if (this.clientStartNanos != null && Math.abs(this.clientStartNanos - startNanos) > 1_000_000L) {
            return false;
        }
        this.lastSequence = sequence;
        this.clientStartNanos = startNanos;
        this.clientFinishNanos = finishNanos;
        return true;
    }

    public synchronized boolean tryFinishPending(long finishNanos) {
        if (this.state != State.RUNNING) {
            return false;
        }
        this.finishNanos = finishNanos;
        this.state = State.FINISH_PENDING;
        return true;
    }

    public synchronized boolean tryFinalize() {
        if (this.state != State.FINISH_PENDING) {
            return false;
        }
        this.state = State.FINALIZED;
        return true;
    }

    public synchronized void abort() {
        if (this.state != State.FINALIZED) {
            this.state = State.ABORTED;
        }
    }

    // ---- Server-observed crossing evidence (windowed client proposal) ----

    /** Records when the SERVER saw this attempt cross {@code key} (e.g. "START", "END", "CHECKPOINT:12"). */
    public synchronized void recordObservedCrossing(String key, long millisSinceStart) {
        if (key != null && millisSinceStart >= 0L) {
            this.observedCrossingMillis.put(key, millisSinceStart);
        }
    }

    public synchronized Long getObservedCrossingMillis(String key) {
        return key == null ? null : this.observedCrossingMillis.get(key);
    }

    /**
     * True when the client-proposed elapsed fits inside the window the server
     * itself observed for this crossing, widened by ±1 tick (50 ms) for network
     * jitter. A proposal outside the window is a lie (or a desync) and must not
     * be used as the official time — the server falls back to its own observed value.
     */
    public synchronized boolean isWithinObservedWindow(String key, long proposedMillis) {
        Long observed = key == null ? null : this.observedCrossingMillis.get(key);
        if (observed == null) {
            return false;
        }
        return Math.abs(proposedMillis - observed) <= 50L;
    }

    public synchronized void recordProposalViolation() {
        this.proposalViolations++;
    }

    public synchronized int getProposalViolations() {
        return this.proposalViolations;
    }

    /**
     * Accepts a client checkpoint proposal iff it is the NEXT expected index.
     * Returns false (and the caller should strike the proposal) otherwise.
     */
    public synchronized boolean acceptCheckpointProposal(int index, long proposedMillis) {
        if (index != this.lastAcceptedCheckpointIndex + 1) {
            return false;
        }
        if (!this.isWithinObservedWindow("CHECKPOINT:" + index, proposedMillis)) {
            return false;
        }
        this.lastAcceptedCheckpointIndex = index;
        return true;
    }

    public synchronized int getLastAcceptedCheckpointIndex() {
        return this.lastAcceptedCheckpointIndex;
    }
}
