package dev.EfraGroup.formulaRacing.TimeTrial.Timing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.EfraGroup.formulaRacing.Database.DatabaseManager;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Ghost.GhostFrame;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.entity.Player;

public final class WolfTimingService {

    /**
     * Ceiling on frames accepted from a client upload. Matches the cap the client applies when
     * thinning, so a legitimate lap passes and a malformed one cannot exhaust memory.
     */
    private static final int MAX_GHOST_UPLOAD_FRAMES = 2000;

    private final FormulaRacing plugin;
    private final Map<UUID, ClientState> clients = new ConcurrentHashMap<>();
    private final Map<UUID, SoloTimingAttempt> attempts = new ConcurrentHashMap<>();
    private final AtomicLong pingSequence = new AtomicLong();
    private final int maxDeltaMillis;
    private final int maxRttMillis;
    private final int reportTimeoutMillis;
    /**
     * Windowed-proposal strikes: after this many out-of-window client reports the
     * session drops back to server-only timing (progressive anti-cheat, no ban).
     */
    private static final int MAX_PROPOSAL_VIOLATIONS = 3;
    private final Map<UUID, Integer> clientStrikes = new java.util.concurrent.ConcurrentHashMap<>();

    public WolfTimingService(FormulaRacing plugin) {
        this.plugin = plugin;
        this.maxDeltaMillis = Math.max(
            0,
            plugin.getConfig().getInt("time-trial.wolf-timing.max-client-server-delta-ms", 100)
        );
        this.maxRttMillis = Math.max(
            this.maxDeltaMillis,
            plugin.getConfig().getInt("time-trial.wolf-timing.max-rtt-ms", 750)
        );
        this.reportTimeoutMillis = Math.max(
            0,
            plugin.getConfig().getInt("time-trial.wolf-timing.report-timeout-ms", 100)
        );
    }

    public boolean isEnabled() {
        return this.plugin.getConfig().getBoolean("time-trial.wolf-timing.enabled", true);
    }

    public void onPlayerJoin(Player player) {
        if (!this.isEnabled() || player == null || !player.isOnline()) {
            return;
        }
        ClientState state = this.clients.computeIfAbsent(
            player.getUniqueId(),
            ignored -> new ClientState()
        );
        this.plugin.getWolfMod().sendConfig(
            player,
            WolfTimingProtocol.HELLO,
            WolfTimingProtocol.hello(this.maxDeltaMillis, this.maxRttMillis)
        );
        if (state.requestedTrack != null && state.capabilitiesAccepted) {
            this.armForTrack(player, state.requestedTrack);
        }
    }

    public void prepareTrack(Player player, String trackName) {
        if (!this.isEnabled() || player == null || trackName == null) {
            return;
        }
        String normalizedTrack = normalizeTrackName(trackName);
        ClientState state = this.clients.computeIfAbsent(
            player.getUniqueId(),
            ignored -> new ClientState()
        );
        state.requestedTrack = normalizedTrack;
        // Tell the client which track it is on: the geometry payload only carries the world
        // name, and the client needs the track id to key its local personal-best cache.
        this.plugin.getWolfMod().sendConfig(
                player,
                WolfTimingProtocol.TRACK,
                WolfTimingProtocol.track(normalizedTrack));
        // Reference lap for the live HUD delta (best lap that has checkpoint times saved).
        this.sendCompare(player, normalizedTrack);
        SoloTimingAttempt attempt = this.getAttempt(player.getUniqueId());
        if (attempt == null || !normalizedTrack.equalsIgnoreCase(attempt.getTrackName())) {
            this.armForTrack(player, normalizedTrack);
        } else if (state.capabilitiesAccepted) {
            this.sendGeometry(player, attempt.getRunId());
        }
    }

    public void handleIncoming(Player player, String key, String value) {
        if (
            !this.isEnabled()
                || player == null
                || !player.isOnline()
                || key == null
                || !key.startsWith("tt_v1_")
        ) {
            return;
        }
        JsonObject json = WolfTimingProtocol.parseObject(value);
        if (json == null) {
            return;
        }
        SchedulerHelper.runTaskFor(
            this.plugin,
            player,
            () -> this.handleIncomingOnPlayer(player, key, json)
        );
    }

    public SoloTimingAttempt armForTrack(Player player, String trackName) {
        if (!this.isEnabled() || player == null || trackName == null) {
            return null;
        }
        String normalizedTrack = normalizeTrackName(trackName);
        ClientState client = this.clients.computeIfAbsent(
            player.getUniqueId(),
            ignored -> new ClientState()
        );
        this.abort(player.getUniqueId(), false);
        SoloTimingAttempt attempt = new SoloTimingAttempt(
            UUID.randomUUID(),
            normalizedTrack
        );
        this.attempts.put(player.getUniqueId(), attempt);
        client.activeRunId = attempt.getRunId();
        this.sendGeometry(player, attempt.getRunId());
        return attempt;
    }

    public SoloTimingAttempt getAttempt(UUID uuid) {
        return uuid == null ? null : this.attempts.get(uuid);
    }

    public SoloTimingAttempt onServerStart(UUID uuid, long startNanos) {
        SoloTimingAttempt attempt = this.getAttempt(uuid);
        if (attempt == null) {
            return null;
        }
        if (attempt.getState() == SoloTimingAttempt.State.ARMED) {
            attempt.tryStart(startNanos);
        } else if (attempt.getState() == SoloTimingAttempt.State.RUNNING) {
            // A fresh timer started while the previous attempt was still marked RUNNING: its
            // startNanos belongs to the abandoned run, and trusting it would add the dead time
            // to the next official result. Re-base on the new start instead.
            attempt.tryRestart(startNanos);
        }
        return attempt.getState() == SoloTimingAttempt.State.RUNNING ? attempt : null;
    }

    public CompletableFuture<OfficialTime> onServerFinish(
        Player player,
        long startNanos,
        long finishNanos
    ) {
        if (player == null) {
            return CompletableFuture.completedFuture(
                OfficialTime.fromServerMillis(0L, null)
            );
        }
        SoloTimingAttempt attempt = this.getAttempt(player.getUniqueId());
        // The start handed in by the caller is authoritative: it comes from the live
        // PlayerTimerData of this run. Only fall back to the attempt when the caller has none,
        // never the other way round — an attempt left over from an abandoned run must not
        // extend the measured window backwards.
        long effectiveStart = startNanos > 0L
            ? startNanos
            : (attempt != null && attempt.getStartNanos() > 0L
                ? attempt.getStartNanos()
                : finishNanos);
        long observedMillis = Math.max(0L, finishNanos - effectiveStart) / 1_000_000L;
        // Server-observed evidence for the windowed-proposal check.
        if (attempt != null) {
            attempt.recordObservedCrossing("END", observedMillis);
            if (attempt.getStartNanos() > 0L) {
                attempt.recordObservedCrossing("START", 0L);
            }
        }
        if (attempt == null || attempt.getState() != SoloTimingAttempt.State.RUNNING) {
            return CompletableFuture.completedFuture(
                OfficialTime.fromServerMillis(observedMillis, attempt == null ? null : attempt.getRunId())
            );
        }

        if (!attempt.tryFinishPending(finishNanos)) {
            return attempt.getResolution();
        }

        ClientState client = this.clients.get(player.getUniqueId());
        if (client == null || !client.capabilitiesAccepted || !client.clientReady || !client.rttValidated) {
            return this.completeResolution(player, attempt, observedMillis);
        }

        if (attempt.getClientFinishNanos() != null && client.rttValidated) {
            return this.completeResolution(player, attempt, observedMillis);
        }

        if (this.reportTimeoutMillis <= 0) {
            return this.completeResolution(player, attempt, observedMillis);
        }
        int delayTicks = Math.max(1, (this.reportTimeoutMillis + 49) / 50);
        SchedulerHelper.runTaskFor(
            this.plugin,
            player,
            () -> this.completeResolution(player, attempt, observedMillis),
            delayTicks
        );
        return attempt.getResolution();
    }

    public void markAttemptFailed(Player player, SoloTimingAttempt expectedAttempt) {
        if (player == null || expectedAttempt == null) {
            return;
        }
        SoloTimingAttempt removed = this.attempts.remove(player.getUniqueId(), expectedAttempt)
            ? expectedAttempt
            : null;
        if (removed == null) {
            return;
        }
        removed.abort();
        removed.getResolution().completeExceptionally(
            new CancellationException("Timing attempt aborted")
        );
        ClientState client = this.clients.get(player.getUniqueId());
        if (client != null && expectedAttempt.getRunId().equals(client.activeRunId)) {
            this.sendDisarm(player, expectedAttempt.getRunId());
            client.activeRunId = null;
        }
    }

    public void abort(UUID uuid, boolean notifyClient) {
        if (uuid == null) {
            return;
        }
        SoloTimingAttempt attempt = this.attempts.remove(uuid);
        ClientState client = this.clients.get(uuid);
        if (client != null) {
            if (notifyClient && client.activeRunId != null) {
                Player player = this.plugin.getServer().getPlayer(uuid);
                if (player != null && player.isOnline()) {
                    this.sendDisarm(player, client.activeRunId);
                }
            }
            client.activeRunId = null;
            client.pingSentNanos = 0L;
            client.pingSequence = 0L;
        }
        if (attempt != null) {
            attempt.abort();
            attempt.getResolution().completeExceptionally(
                new CancellationException("Timing attempt aborted")
            );
        }
    }

    public void cleanupPlayer(UUID uuid) {
        this.abort(uuid, false);
        this.clients.remove(uuid);
        this.clientStrikes.remove(uuid);
    }

    /**
     * The player left the track (cancelled the TT, went to spawn, joined a race): drop the
     * attempt and tell the client to unload the geometry, the ghost and any run in progress.
     * Without this the client kept the track armed after a plain DISARM and could start a
     * local timer on a crossing the server is not timing.
     */
    public void clearTrack(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        ClientState client = this.clients.get(uuid);
        if (client != null) {
            client.activeRunId = null;
        }
        this.abort(uuid, false);
        this.plugin.getWolfMod().sendConfig(
            player,
            WolfTimingProtocol.TRACK_REMOVE,
            WolfTimingProtocol.trackRemove()
        );
    }

    public void shutdown() {
        for (UUID uuid : this.attempts.keySet()) {
            this.abort(uuid, false);
        }
        this.clients.clear();
    }

    public int getMaxDeltaMillis() {
        return this.maxDeltaMillis;
    }

    public int getMaxRttMillis() {
        return this.maxRttMillis;
    }

    public int getReportTimeoutMillis() {
        return this.reportTimeoutMillis;
    }

    private void handleIncomingOnPlayer(Player player, String key, JsonObject json) {
        if (!player.isOnline()) {
            return;
        }
        switch (key) {
            case WolfTimingProtocol.CAPABILITIES -> this.handleCapabilities(player, json);
            case WolfTimingProtocol.PING -> this.handlePing(player, json);
            case WolfTimingProtocol.PONG -> this.handlePong(player, json);
            case WolfTimingProtocol.REPORT -> this.handleReport(player, json);
            case WolfTimingProtocol.READY -> this.handleReady(player, json);
            default -> {
            }
        }
    }

    /**
     * Accepts a lap the client recorded itself, reassembled from its binary chunks.
     *
     * <p>Each frame is {@code [tick, x, y, z, yaw]}.
     *
     * <p>It is only ever a fallback: the server keeps its own recording as the canonical one
     * and only stores this when the server-side ghost is missing or too short to replay — for
     * instance when a lap ended outside the recording window, or the player arrived on a new
     * machine with no local copy. The client's time is never trusted; {@link OfficialTime}
     * remains the sole authority on lap time.
     */
    public void handleGhostUploadFrames(Player player, String trackName, List<double[]> frames) {
        if (this.plugin.getGhostManager() == null || player == null || trackName == null) {
            return;
        }
        if (frames == null || frames.size() < 2 || frames.size() > MAX_GHOST_UPLOAD_FRAMES) {
            return;
        }
        List<GhostFrame> recorded = new ArrayList<>(frames.size());
        for (double[] frame : frames) {
            if (frame == null || frame.length < 5) {
                continue;
            }
            recorded.add(new GhostFrame(frame[1], frame[2], frame[3], (float) frame[4]));
        }
        if (recorded.size() < 2) {
            return;
        }
        List<GhostFrame> upload = Collections.unmodifiableList(recorded);
        SchedulerHelper.runAsync(this.plugin, () ->
                this.plugin.getGhostManager().loadGhostAsync(
                        player.getUniqueId(),
                        trackName,
                        existing -> {
                            // Only fill a gap; never overwrite a usable server-side recording.
                            if (existing != null && existing.size() >= 2) {
                                return;
                            }
                            this.plugin.getGhostManager().saveGhostAsync(
                                    player.getUniqueId(), trackName, upload);
                        }));
    }

    private void handleCapabilities(Player player, JsonObject json) {
        if (
            !hasCapability(json, "TT_CLIENT_REPORT_V1")
                || !hasCapability(json, "TT_SWEPT_DETECT_V1")
        ) {
            return;
        }
        ClientState state = this.clients.computeIfAbsent(
            player.getUniqueId(),
            ignored -> new ClientState()
        );
        state.capabilitiesAccepted = true;
        state.protocol = json.get("protocol").getAsInt();
        this.plugin.getWolfMod().sendConfig(
            player,
            WolfTimingProtocol.READY,
            WolfTimingProtocol.ready(this.maxDeltaMillis)
        );
        this.sendPing(player, state);
        if (state.requestedTrack != null) {
            SoloTimingAttempt existingAttempt = this.getAttempt(player.getUniqueId());
            if (existingAttempt == null) {
                this.armForTrack(player, state.requestedTrack);
            } else {
                this.sendGeometry(player, existingAttempt.getRunId());
            }
        }
    }

    private void handleReady(Player player, JsonObject json) {
        ClientState state = this.clients.computeIfAbsent(
            player.getUniqueId(),
            ignored -> new ClientState()
        );
        if (!state.capabilitiesAccepted || json.get("protocol").getAsInt() != WolfTimingProtocol.VERSION) {
            return;
        }
        state.clientReady = true;
        if (state.requestedTrack != null && this.getAttempt(player.getUniqueId()) == null) {
            this.armForTrack(player, state.requestedTrack);
        }
    }

    private void handlePing(Player player, JsonObject json) {
        if (!json.has("sequence")) {
            return;
        }
        // Echo the server receive instant so the client can estimate the
        // server↔client clock offset and auto-calibrate its ghost offset
        // (RTT/2). nanoTime domains differ across JVMs — this is used only as
        // a RELATIVE offset estimate, never as an absolute time source.
        this.plugin.getWolfMod().sendConfig(
            player,
            WolfTimingProtocol.PONG,
            WolfTimingProtocol.pong(json.get("sequence").getAsLong(), System.nanoTime())
        );
    }

    private void handlePong(Player player, JsonObject json) {
        if (!json.has("sequence")) {
            return;
        }
        ClientState state = this.clients.get(player.getUniqueId());
        if (
            state == null
                || state.pingSentNanos == 0L
                || state.pingSequence != json.get("sequence").getAsLong()
        ) {
            return;
        }
        long sampleMillis = Math.max(0L, System.nanoTime() - state.pingSentNanos) / 1_000_000L;
        state.pingSentNanos = 0L;
        state.pingSequence = 0L;
        if (sampleMillis > this.maxRttMillis) {
            state.rttValidated = false;
            return;
        }
        state.rttMillis = state.rttMillis == 0L
            ? sampleMillis
            : Math.round((state.rttMillis * 3.0 + sampleMillis) / 4.0);
        state.rttValidated = true;
    }

    private void handleReport(Player player, JsonObject json) {
        if (
            !json.has("runId")
                || !json.has("role")
                || !json.has("sequence")
                || !json.has("atNanos")
                || !json.has("startNanos")
        ) {
            return;
        }
        UUID runId;
        try {
            runId = UUID.fromString(json.get("runId").getAsString());
        } catch (IllegalArgumentException exception) {
            return;
        }
        SoloTimingAttempt attempt = this.getAttempt(player.getUniqueId());
        ClientState client = this.clients.get(player.getUniqueId());
        if (
            attempt == null
                || client == null
                || !client.capabilitiesAccepted
                || !client.clientReady
                || !attempt.getRunId().equals(runId)
        ) {
            return;
        }
        String role = json.get("role").getAsString();
        long sequence = json.get("sequence").getAsLong();
        long startNanos = json.get("startNanos").getAsLong();
        long atNanos = json.get("atNanos").getAsLong();
        // Windowed proposal (BoatLabs-style, but server-validated): newer clients
        // also send the sub-tick refinement and the checkpoint index. The server
        // only honours the proposal when it lands inside the window the server
        // itself observed for that crossing (±1 tick). Older clients omit both
        // fields and keep the legacy whole-report behaviour.
        long proposalMillis = Math.max(0L, atNanos - startNanos) / 1_000_000L;
        int clientStrikesNow = this.clientStrikes.getOrDefault(player.getUniqueId(), 0);
        boolean clientTrusted = clientStrikesNow < MAX_PROPOSAL_VIOLATIONS;
        if ("START".equalsIgnoreCase(role)) {
            attempt.acceptClientStart(sequence, atNanos);
        } else if ("CHECKPOINT".equalsIgnoreCase(role)) {
            int index = json.has("index") ? json.get("index").getAsInt() : -1;
            boolean ok = clientTrusted
                && index >= 0
                && attempt.acceptCheckpointProposal(index, proposalMillis);
            if (!ok) {
                attempt.recordProposalViolation();
                this.clientStrikes.merge(player.getUniqueId(), 1, Integer::sum);
                this.plugin.getDebugManager().logTimeTrialSystem(
                    "[WOLF-TIMING] checkpoint proposal rejected (index=" + index
                    + ", millis=" + proposalMillis + ") for " + player.getName()
                );
            }
        } else if ("END".equalsIgnoreCase(role)) {
            boolean withinWindow = clientTrusted
                && attempt.isWithinObservedWindow("END", proposalMillis);
            if (!withinWindow && (json.has("tickDeltaMillis") || json.has("index"))) {
                // New-style proposal that missed the observed window: strike it,
                // do not let it become the official time.
                attempt.recordProposalViolation();
                this.clientStrikes.merge(player.getUniqueId(), 1, Integer::sum);
                this.plugin.getDebugManager().logTimeTrialSystem(
                    "[WOLF-TIMING] finish proposal outside observed window (proposed="
                    + proposalMillis + "ms, observed="
                    + attempt.getObservedCrossingMillis("END") + "ms) for " + player.getName()
                );
                return;
            }
            if (attempt.acceptClientFinish(sequence, startNanos, atNanos)
                && attempt.getState() == SoloTimingAttempt.State.FINISH_PENDING) {
                this.completeResolution(player, attempt, attempt.getServerElapsedMillis());
            }
        }
    }

    private CompletableFuture<OfficialTime> completeResolution(
        Player player,
        SoloTimingAttempt attempt,
        long observedMillis
    ) {
        if (!attempt.tryFinalize()) {
            return attempt.getResolution();
        }
        ClientState client = this.clients.get(player.getUniqueId());
        boolean clientRttValid = client != null
            && client.capabilitiesAccepted
            && client.clientReady
            && client.rttValidated;
        Long proposedDisplayMillis = null;
        boolean clientTrusted = client != null
            && this.clientStrikes.getOrDefault(player.getUniqueId(), 0) < MAX_PROPOSAL_VIOLATIONS;
        if (clientRttValid && clientTrusted
            && attempt.getClientStartNanos() != null
            && attempt.getClientFinishNanos() != null) {
            long candidate = Math.max(
                0L,
                (attempt.getClientFinishNanos() - attempt.getClientStartNanos()) / 1_000_000L
            );
            // Only honour the client refinement when it lands inside the window
            // the server itself observed for the finish (±1 tick). OfficialTime
            // .resolve then clamps to the server tick bucket and maxDelta as a
            // second backstop. Checkpoints only count when every sequential
            // proposal was accepted (index tracking returns to 0-based order).
            if (attempt.isWithinObservedWindow("END", candidate)) {
                proposedDisplayMillis = candidate;
            }
        }
        OfficialTime result = OfficialTime.resolve(
            observedMillis,
            proposedDisplayMillis,
            this.maxDeltaMillis,
            attempt.getRunId()
        );
        this.attempts.remove(player.getUniqueId(), attempt);
        if (client != null && attempt.getRunId().equals(client.activeRunId)) {
            client.activeRunId = null;
        }
        if (player.isOnline()) {
            this.plugin.getWolfMod().sendConfig(
                player,
                WolfTimingProtocol.RESULT,
                WolfTimingProtocol.result(attempt.getRunId(), result, "WOLF".equals(result.source()))
            );
            this.sendDisarm(player, attempt.getRunId());
        }
        attempt.getResolution().complete(result);
        return attempt.getResolution();
    }

    private void sendGeometry(Player player, UUID runId) {
        SoloTimingAttempt attempt = this.getAttempt(player.getUniqueId());
        // No capabilities gate here: the payload only says where the start/finish lines are,
        // and the client needs it before it can start a lap. Waiting for CAPABILITIES meant a
        // single lost client message left the HUD and the ghost dead for the whole session.
        // Clients without the v1 protocol just ignore the unknown key.
        if (attempt == null || !attempt.getRunId().equals(runId)) {
            return;
        }
        SchedulerHelper.runAsync(this.plugin, () -> {
            List<DatabaseManager.RegionData> startRegions = this.plugin.getTrackIntegrationManager()
                .getTrackRegionsByType(attempt.getTrackName(), "START");
            List<DatabaseManager.RegionData> endRegions = this.plugin.getTrackIntegrationManager()
                .getTrackRegionsByType(attempt.getTrackName(), "END");
            // Guard regions (LAGSTART/LAGEND) let the client show the finish approach the
            // way the server will actually judge it. Empty for most tracks.
            List<DatabaseManager.RegionData> guardRegions = new java.util.ArrayList<>();
            guardRegions.addAll(this.plugin.getTrackIntegrationManager()
                    .getTrackRegionsByType(attempt.getTrackName(), "LAGSTART"));
            guardRegions.addAll(this.plugin.getTrackIntegrationManager()
                    .getTrackRegionsByType(attempt.getTrackName(), "LAGEND"));
            // Checkpoint regions come from fr_checkpoint (ordered by checkpointId) and carry
            // their id as the index the client must follow.
            List<DatabaseManager.RegionData> checkpointRegions =
                    this.plugin.getDatabaseManager().getCheckpoints(attempt.getTrackName());
            SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                SoloTimingAttempt current = this.getAttempt(player.getUniqueId());
                if (
                    current == null
                        || !current.getRunId().equals(runId)
                        || !player.isOnline()
                ) {
                    return;
                }
                this.plugin.getWolfMod().sendConfig(
                    player,
                    WolfTimingProtocol.GEOMETRY,
                    WolfTimingProtocol.geometry(
                        runId,
                        startRegions.isEmpty() ? null : startRegions.get(0).getWorld(),
                        startRegions,
                        endRegions,
                        guardRegions,
                        checkpointRegions
                    )
                );
            });
        });
    }

    /**
     * Sends the reference lap the client compares against while timing: the player's best
     * finish that has checkpoint times recorded. The delta is purely client-side; the server
     * never uses it for the official result.
     */
    private void sendCompare(Player player, String trackName) {
        if (player == null || trackName == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        SchedulerHelper.runAsync(this.plugin, () -> {
            java.util.Map<Integer, Double> checkpointTimes;
            long lapMillis = 0L;
            try {
                checkpointTimes = this.plugin.getDatabaseManager()
                        .getCheckpointTimes(uuid, trackName);
                OfficialTime best = this.plugin.getDatabaseManager()
                        .getPlayerBestOfficialTime(uuid, trackName);
                if (best != null) {
                    lapMillis = best.getOfficialMillis();
                }
            } catch (RuntimeException ignored) {
                return;
            }
            if ((checkpointTimes == null || checkpointTimes.isEmpty()) && lapMillis <= 0L) {
                return;
            }
            String payload = WolfTimingProtocol.compare(lapMillis, checkpointTimes);
            SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                if (player.isOnline()) {
                    this.plugin.getWolfMod().sendConfig(
                            player, WolfTimingProtocol.COMPARE, payload);
                }
            });
        });
    }

    private void sendPing(Player player, ClientState state) {
        if (state.pingSentNanos != 0L || state.rttValidated) {
            return;
        }
        long sequence = this.pingSequence.incrementAndGet();
        state.pingSequence = sequence;
        state.pingSentNanos = System.nanoTime();
        JsonObject ping = new JsonObject();
        ping.addProperty("protocol", WolfTimingProtocol.VERSION);
        ping.addProperty("sequence", sequence);
        this.plugin.getWolfMod().sendConfig(player, WolfTimingProtocol.PING, ping.toString());
    }

    private void sendDisarm(Player player, UUID runId) {
        if (player.isOnline()) {
            this.plugin.getWolfMod().sendConfig(
                player,
                WolfTimingProtocol.DISARM,
                WolfTimingProtocol.disarm(runId)
            );
        }
    }

    private boolean isClientTimingReady(ClientState state) {
        return state != null && state.capabilitiesAccepted && state.clientReady && state.rttValidated;
    }

    private boolean hasCapability(JsonObject json, String capability) {
        if (!json.has("clientCapabilities") || !json.get("clientCapabilities").isJsonArray()) {
            return false;
        }
        JsonElement capabilities = json.get("clientCapabilities");
        for (JsonElement element : capabilities.getAsJsonArray()) {
            if (capability.equals(element.getAsString())) {
                return true;
            }
        }
        return false;
    }

    private String normalizeTrackName(String trackName) {
        return trackName.replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static final class ClientState {
        private volatile boolean capabilitiesAccepted;
        private volatile boolean clientReady;
        private volatile int protocol;
        private volatile long pingSentNanos;
        private volatile long pingSequence;
        private volatile long rttMillis;
        private volatile boolean rttValidated;
        private volatile String requestedTrack;
        private volatile UUID activeRunId;
    }
}
