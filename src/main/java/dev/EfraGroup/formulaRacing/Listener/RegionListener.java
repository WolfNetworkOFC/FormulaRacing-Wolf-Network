package dev.EfraGroup.formulaRacing.Listener;

import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.PacketSender;
import dev.EfraGroup.formulaRacing.RegionBox;
import dev.EfraGroup.formulaRacing.Database.DatabaseManager;
import dev.EfraGroup.formulaRacing.Controllers.TrackIntegrationManager;
import dev.EfraGroup.formulaRacing.Duels.TimeTrialDuels;
import dev.EfraGroup.formulaRacing.Event.Events;
import dev.EfraGroup.formulaRacing.Heat.HeatState;
import dev.EfraGroup.formulaRacing.Heat.Heats;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.Round.Rounds;
import dev.EfraGroup.formulaRacing.TimeTrial.Events.TimeTrialCheckpointEvent;
import dev.EfraGroup.formulaRacing.TimeTrial.Events.TimeTrialFinishEvent;
import dev.EfraGroup.formulaRacing.TimeTrial.Events.TimeTrialStartEvent;
import dev.EfraGroup.formulaRacing.TimeTrial.TimeTrialController;
import dev.EfraGroup.formulaRacing.TimeTrial.TimeTrialSession;
import dev.EfraGroup.formulaRacing.TimeTrial.Timing.OfficialTime;
import dev.EfraGroup.formulaRacing.TimeTrial.Timing.SoloTimingAttempt;
import dev.EfraGroup.formulaRacing.TimeTrial.Timing.WolfTimingService;
import dev.EfraGroup.formulaRacing.Utils.DebugManager;
import dev.EfraGroup.formulaRacing.Utils.FRTask;
import dev.EfraGroup.formulaRacing.Utils.RegionMathUtils;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.Utils.ScoreboardTimeTrialUtils;
import dev.EfraGroup.formulaRacing.Utils.TimeTrialDuelsAction;
import dev.EfraGroup.formulaRacing.Utils.TimerUtils;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.ChatColor;

import org.bukkit.Sound;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;

import org.geysermc.floodgate.api.FloodgateApi;

public class RegionListener implements Listener {
    private final FormulaRacing plugin;
    private final DatabaseManager database;
    private final TimerUtils timerUtils;
    private final PacketSender packetSender;
    private final ScoreboardTimeTrialUtils stt;
    private final TimeTrialDuelsAction DuelsTimer;
    private final TimeTrialDuels timeTrialDuels;
    private final TimeTrialController timeTrialController;
    private final WolfTimingService timingService;
    private final Map<UUID, String> playerRegion = new ConcurrentHashMap<>();
    private final Map<String, List<DatabaseManager.RegionData>> regions = new ConcurrentHashMap<>();
    /** world -> (chunkCell -> regions overlapping that chunk). Built in loadRegions. */
    private final Map<String, Map<Long, List<DatabaseManager.RegionData>>> regionIndex = new ConcurrentHashMap<>();
    /** Per-track checkpoint cache (avoids a DB hit every tick). Cleared on reload. */
    private final Map<String, List<DatabaseManager.RegionData>> checkpointCache = new ConcurrentHashMap<>();
    private final Set<String> warnedWorlds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<UUID, Location> lastLocation = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastLocationNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastStartEndCross = new ConcurrentHashMap<>();
    private static final long START_END_DEBOUNCE_MS = 1000L;
    private final Map<UUID, Long> lastDuelRegionCross = new ConcurrentHashMap<>();
    private static final long DUEL_REGION_DEBOUNCE_MS = 500L;
    private final Map<UUID, Long> lastTimeLimitLog = new ConcurrentHashMap<>();
    private static final long TIME_LIMIT_LOG_DEBOUNCE_MS = 2000L;
    private final Set<UUID> justTeleported = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<UUID, Long> lastTTDisabledWarning = new ConcurrentHashMap<>();
    private static final long TT_DISABLED_WARNING_COOLDOWN = 60000L;

    private static final double BEDROCK_REGION_Y_OFFSET = 0.25D;

    public void cleanupPlayer(UUID uuid) {
        this.playerRegion.remove(uuid);
        this.lastLocation.remove(uuid);
        this.lastLocationNanos.remove(uuid);
        this.lastStartEndCross.remove(uuid);
        this.lastDuelRegionCross.remove(uuid);
        this.lastTimeLimitLog.remove(uuid);
        this.justTeleported.remove(uuid);
        this.lastTTDisabledWarning.remove(uuid);
    }

    public void cleanupHeatPlayers(java.util.Collection<UUID> uuids) {
        for (UUID uuid : uuids) {
            this.lastLocation.remove(uuid);
        this.lastLocationNanos.remove(uuid);
            this.lastStartEndCross.remove(uuid);
            this.lastDuelRegionCross.remove(uuid);
            this.lastTimeLimitLog.remove(uuid);
            this.justTeleported.remove(uuid);
            this.lastTTDisabledWarning.remove(uuid);
        }
    }
    /**
     * Registra no log de debug o portão que bloqueou a subida do cronômetro.
     *
     * <p>A mensagem ao jogador ("TIMER NÃO INICIOU" + motivo) foi removida a
     * pedido; o reporte continua apenas no console via {@link DebugManager}.
     *
     * @param player jogador que cruzou a linha
     * @param gate identificador curto do portão que bloqueou (ex.: "NOT_BOAT")
     * @param reason descrição legível do bloqueio
     */
    private void reportTTBlocked(Player player, String gate, String reason) {
        if (player == null) {
            return;
        }
        this.plugin.getDebugManager().logTimeTrialSystem(
                "[TT-BLOCKED] " + player.getName() + " gate=" + gate + " reason=" + reason);
    }


    public RegionListener(FormulaRacing plugin, DatabaseManager database, TimerUtils timerUtils, PacketSender packetSender, ScoreboardTimeTrialUtils stt, TimeTrialDuelsAction DuelsTimer, TimeTrialDuels timeTrialDuels, TimeTrialController timeTrialController) {
        this(plugin, database, timerUtils, packetSender, stt, DuelsTimer, timeTrialDuels, timeTrialController, plugin.getWolfTimingService());
    }

    public RegionListener(
        FormulaRacing plugin,
        DatabaseManager database,
        TimerUtils timerUtils,
        PacketSender packetSender,
        ScoreboardTimeTrialUtils stt,
        TimeTrialDuelsAction DuelsTimer,
        TimeTrialDuels timeTrialDuels,
        TimeTrialController timeTrialController,
        WolfTimingService timingService
    ) {
        this.plugin = plugin;
        this.database = database;
        this.timerUtils = timerUtils;
        this.packetSender = packetSender;
        this.stt = stt;
        this.DuelsTimer = DuelsTimer;
        this.timeTrialDuels = timeTrialDuels;
        this.timeTrialController = timeTrialController;
        this.timingService = timingService;
        startRegionLoader();
        startRegionChecker();
    }

    private void markJustTeleported(Player player) {
        this.justTeleported.add(player.getUniqueId());
        SchedulerHelper.runTaskLater(this.plugin, () -> this.justTeleported.remove(player.getUniqueId()), 5L);
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        int activeDuelId = this.timeTrialDuels.getActiveDuelIdCached(player.getUniqueId());
        if (activeDuelId != -1) {
            if (event.getCause() != TeleportCause.PLUGIN && event.getCause() != TeleportCause.COMMAND) {
                if (TimeTrialDuels.isPlayerBeingLapReset(player.getUniqueId())) {
                    this.lastLocation.remove(player.getUniqueId());
                    this.markJustTeleported(player);
                } else {
                    event.setCancelled(true);
                    String langCode = this.database.getPlayerLanguage(player.getUniqueId());
                    player.sendMessage(this.plugin.getDirectTranslation("duel_cannot_teleport", langCode));
                    this.plugin.getDebugManager().logRegionDetection("§c[TELEPORT] Canceled by RegionListener (Duel Protection). Cause: " + String.valueOf(event.getCause()));
                }
            } else {
                this.lastLocation.remove(player.getUniqueId());
                this.markJustTeleported(player);
            }
        } else {
            this.lastLocation.remove(player.getUniqueId());
            this.markJustTeleported(player);
        }
    }

    private void loadRegions() {
        this.applyRegions(this.database.getAllRegions());
    }

    /** Single source of truth: rebuild the per-world lists AND the chunk index. */
    private void applyRegions(List<DatabaseManager.RegionData> allRegions) {
        Map<String, List<DatabaseManager.RegionData>> newRegions = new HashMap();
        if (allRegions != null) {
            for (DatabaseManager.RegionData r : allRegions) {
                String world = r.getWorld().toLowerCase();
                ((List) newRegions.computeIfAbsent(world, (k) -> new ArrayList())).add(r);
            }
        }

        // Build the per-chunk spatial index so the hot path only tests regions
        // whose chunk is under the player (previous/current), instead of every
        // region in the world.
        Map<String, Map<Long, List<DatabaseManager.RegionData>>> newIndex = new HashMap<>();
        for (Map.Entry<String, List<DatabaseManager.RegionData>> e : newRegions.entrySet()) {
            Map<Long, List<DatabaseManager.RegionData>> idx = new HashMap<>();
            for (DatabaseManager.RegionData r : e.getValue()) {
                int minCX = (int) Math.floor(Math.min(r.getMinX(), r.getMaxX()) / 16.0);
                int maxCX = (int) Math.floor(Math.max(r.getMinX(), r.getMaxX()) / 16.0);
                int minCZ = (int) Math.floor(Math.min(r.getMinZ(), r.getMaxZ()) / 16.0);
                int maxCZ = (int) Math.floor(Math.max(r.getMinZ(), r.getMaxZ()) / 16.0);
                for (int cx = minCX; cx <= maxCX; cx++) {
                    for (int cz = minCZ; cz <= maxCZ; cz++) {
                        idx.computeIfAbsent(cellKey(cx, cz), k -> new ArrayList<>()).add(r);
                    }
                }
            }
            newIndex.put(e.getKey(), idx);
        }

        this.regions.keySet().removeIf((key) -> !newRegions.containsKey(key));
        this.regions.putAll(newRegions);
        this.regionIndex.keySet().removeIf((key) -> !newIndex.containsKey(key));
        this.regionIndex.putAll(newIndex);
        this.checkpointCache.clear();
    }

    private static long cellKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) ^ (chunkZ & 0xffffffffL);
    }

    /** Regions registered in the chunk cells touched by the two locations (deduped). */
    private List<DatabaseManager.RegionData> nearbyRegions(String worldName, Location a, Location b) {
        Map<Long, List<DatabaseManager.RegionData>> idx = this.regionIndex.get(worldName);
        if (idx == null) return Collections.emptyList();
        List<DatabaseManager.RegionData> out = new ArrayList<>();
        Set<DatabaseManager.RegionData> seen =
            Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int pass = 0; pass < 2; pass++) {
            Location loc = pass == 0 ? a : b;
            if (loc == null) continue;
            List<DatabaseManager.RegionData> cell = idx.get(cellKey(loc.getBlockX() >> 4, loc.getBlockZ() >> 4));
            if (cell != null) {
                for (DatabaseManager.RegionData r : cell) {
                    if (seen.add(r)) out.add(r);
                }
            }
        }
        return out;
    }

    /** Cached checkpoint list per track (the DB is hit only on first use / reload). */
    private List<DatabaseManager.RegionData> getCheckpointsCached(String trackNameWS) {
        if (trackNameWS == null) return Collections.emptyList();
        return this.checkpointCache.computeIfAbsent(trackNameWS, k -> {
            List<DatabaseManager.RegionData> cps = this.database.getCheckpoints(k);
            return cps != null ? cps : Collections.emptyList();
        });
    }

    public void reloadRegions() {
        this.loadRegions();
        this.plugin.getDebugManager().logRegionDetection("§a[RegionListener] Regions reloaded manually");
    }
    public void debugListRegions(String worldFilter, String trackFilter) {
        this.plugin.getDebugManager().logRegionDetection("§6========== LOADED REGIONS ==========");

        this.regions.forEach((world, regionList) -> {
            // World filter
            if (worldFilter != null && !world.equalsIgnoreCase(worldFilter)) return;

            this.plugin.getDebugManager().logRegionDetection("§e[WORLD: " + world + "]");

            for (DatabaseManager.RegionData region : regionList) {
                String type = region.getType().toUpperCase();
                String trackName = region.getTrackName();

                // Type (START/END) and Track Name filter
                boolean matchesType = type.equals("START") || type.equals("END");
                boolean matchesTrack = trackFilter == null || trackName.toLowerCase().contains(trackFilter.toLowerCase());

                if (matchesType && matchesTrack) {
                    this.plugin.getDebugManager().logRegionDetection(String.format("  §b%s §7[%s] ID=%d", trackName, type, region.getId()));
                    this.plugin.getDebugManager().logRegionDetection(String.format("    Min: %.2f, %.2f, %.2f", region.getMinX(), region.getMinY(), region.getMinZ()));
                    this.plugin.getDebugManager().logRegionDetection(String.format("    Max: %.2f, %.2f, %.2f", region.getMaxX(), region.getMaxY(), region.getMaxZ()));

                    double width = region.getMaxX() - region.getMinX();
                    double height = region.getMaxY() - region.getMinY();
                    double depth = region.getMaxZ() - region.getMinZ();

                    this.plugin.getDebugManager().logRegionDetection(String.format("    Dimensões: %.2f x %.2f x %.2f", width, height, depth));

                    // Collision/detection alert
                    if (height < 3.0) {
                        this.plugin.getDebugManager().logRegionDetection("    §c⚠ REGION TOO THIN! Y height < 3 blocks may fail detection.");
                    }
                }
            }
        });

        this.plugin.getDebugManager().logRegionDetection("§6========================================");
    }

    private void checkPlayerRegions(Player player) {
        UUID uuid = player.getUniqueId();
        if (!this.justTeleported.contains(uuid)) {
            boolean bedrockBoatDetection = this.isBedrockPlayer(uuid) && player.isInsideVehicle() && player.getVehicle() instanceof Boat;
            Location currentRaw = this.getDetectionLocation(player);
            if (currentRaw == null) {
                return;
            }
            long currentNanos = System.nanoTime();
            Location previousRaw = this.lastLocation.get(uuid);
            long previousNanos = this.lastLocationNanos.getOrDefault(uuid, currentNanos);
            Location current = currentRaw;
            Location previous = previousRaw;

            // If Bedrock and in boat, use the boat's position
            if (bedrockBoatDetection) {
                current = this.normalizeRegionLocation(player.getVehicle().getLocation(), true);
                if (previous != null) {
                    previous = this.normalizeRegionLocation(previous, true);
                }

            }

            this.lastLocation.put(uuid, currentRaw);
            this.lastLocationNanos.put(uuid, currentNanos);
            if (previous == null || previous.getWorld() == null || current.getWorld() == null || previous.getWorld() != current.getWorld()) {
                previous = current;
            }



            double distSq = previous.distanceSquared(current);
            // Lower threshold: a slow-moving boat (dist < 0.1) must still be tested.
            // The swept test handles any segment length, so we don't drop small moves.
            if (!(distSq < 1.0e-6)) {
                if (distSq > 2500.0F) {
                    // Lag spike / desync: clamp the tested segment to <=49 blocks
                    // toward current so a crossing in between isn't lost, instead
                    // of discarding the whole segment.
                    double d = Math.sqrt(distSq);
                    double t = 49.0D / d;
                    previous = new Location(
                        current.getWorld(),
                        previous.getX() + (current.getX() - previous.getX()) * t,
                        previous.getY() + (current.getY() - previous.getY()) * t,
                        previous.getZ() + (current.getZ() - previous.getZ()) * t
                    );
                    this.lastLocation.put(uuid, currentRaw);
                }
                {
                    if (player.isInsideVehicle()) {
                        Entity vehicle = player.getVehicle();
                        if (vehicle instanceof Boat) {
                            List<Entity> passengers = vehicle.getPassengers();
                            if (!passengers.contains(player) && !bedrockBoatDetection) {
                                this.reportTTBlocked(player, "NOT_THE_DRIVER", "voce esta como carona, nao como piloto do barco");
                                return;
                            }
                        }
                    }

                    if (current.getWorld() == null) {
                        this.plugin.getDebugManager().logRegionDetection("[RegionListener] Mundo null detectado para jogador " + player.getName());
                    } else {
                        String worldName = current.getWorld().getName().toLowerCase();
                        // Spatial index over start/end/reset + lag regions. Checkpoints
                        // of the active track are tested separately in the checkpoint
                        // block below — do NOT include them here (they also live in
                        // fr_checkpoint, not fr_regions, so this index never had them).
                        List<DatabaseManager.RegionData> worldRegions = this.nearbyRegions(worldName, previous, current);

                        List<DatabaseManager.RegionData> hitRegions = java.util.Collections.emptyList();
                        if (worldRegions != null && !worldRegions.isEmpty()) {
                            // Multi-hit: process EVERY START/END/RESET region crossed this
                            // tick instead of returning the first and dropping the rest.
                            // The 1s START/END debounce downstream prevents a loop circuit
                            // (START == END) from double-firing.
                            hitRegions = this.getRegionsAtLine(player, previous, current, worldRegions);
                            for (DatabaseManager.RegionData hit : hitRegions) {
                                Location finalFrom = previous.clone();
                                Location finalTo = current.clone();
                                double crossingFraction = RegionMathUtils.calculateRegionEntryProportion(
                                    previous,
                                    current,
                                    hit
                                );
                                long crossingNanos = interpolateNanos(
                                    previousNanos,
                                    currentNanos,
                                    crossingFraction
                                );
                                final DatabaseManager.RegionData hitRegion = hit;
                                SchedulerHelper.runTaskFor(
                                    this.plugin,
                                    player,
                                    () -> this.handleRegion(
                                        player,
                                        hitRegion,
                                        finalFrom,
                                        finalTo,
                                        crossingNanos
                                    )
                                );
                            }
                            if (hitRegions.isEmpty()) {
                                this.reportIfStandingInStartLine(player, current, worldRegions);
                            }

                                // LAGSTART/LAGEND are polled on their own pass rather than
                                // competing for the single START/END result above. They sit on
                                // the finish line by design, so sharing that lookup would let
                                // one of the three shadow the others.
                                this.checkLagRegionCrossings(player, previous, current, worldRegions, previousNanos, currentNanos);
                        } else {
                            if (!this.warnedWorlds.contains(worldName)) {
                                this.warnedWorlds.add(worldName);
                                this.plugin.getDebugManager().logRegionDetection("[FormulaRacing] No regions registered for world " + worldName);
                            }
                        }

                            // Checkpoints and duels logic. This block must run even
                            // when the spatial index is empty for this chunk (and
                            // even when start/end had no hit) — checkpoints live in
                            // fr_checkpoint, not the indexed fr_regions.
                            String activeTrack = this.timerUtils.getActiveTrack(player);
                            int activeDuelId = this.timeTrialDuels.getActiveDuelIdCached(uuid);
                            boolean isInDuel = activeDuelId != -1;
                            if (activeTrack != null || isInDuel) {
                                String trackForCheckpoints = isInDuel ? this.timeTrialDuels.getDuelTrackNameCached(activeDuelId) : activeTrack;

                                if (!(player.getVehicle() instanceof Boat)) {
                                    return;
                                }
                                if (trackForCheckpoints == null) {
                                    return;
                                }

                                List<DatabaseManager.RegionData> checkpoints = this.getCheckpointsCached(trackForCheckpoints);


                                if (!isInDuel && activeTrack != null) {
                                    TimerUtils.PlayerTimerData data = this.timerUtils.getTimerData(player, activeTrack);
                                    if (data != null) {
                                        int nextExpectedIndex = data.getCheckpointsReached();
                                        if (nextExpectedIndex < checkpoints.size()) {
                                            DatabaseManager.RegionData nextCp = checkpoints.get(nextExpectedIndex);
                                            if (RegionMathUtils.intersectsRegion(previous, current, nextCp)) {
                                                double proportion = RegionMathUtils.calculateRegionEntryProportion(previous, current, nextCp);
                                                long tickDurationMs = 50L;
                                                long adjustmentMs = (long) ((1.0F - proportion) * tickDurationMs);
                                                long preciseTimeMs = System.currentTimeMillis() - adjustmentMs;
                                                TimeTrialSession session = this.timeTrialController.getSession(player);
                                                long splitTime = session != null ? preciseTimeMs - session.getStartTime().toEpochMilli() : 0L;

                                                if (session != null) {
                                                    session.addCheckpointTime(splitTime / 1000.0F);
                                                }

                                                int cpId = nextCp.getId();
                                                double elapsed = session != null ? splitTime / 1000.0F : this.timerUtils.getPlayerElapsedTime(player);
                                                // O incremento de checkpointsReached precisa acontecer AGORA, no
                                                // mesmo instante da detecção: ele é o índice usado para
                                                // escolher o próximo checkpoint no ciclo seguinte do
                                                // detector. Se ficasse dentro do runTask (1 tick depois),
                                                // uma região de checkpoint larga — cujo ponto de destino
                                                // ainda está dentro dela — seria detectada de novo antes
                                                // do índice avançar, contando o mesmo CP duas vezes e
                                                // dessincronizando session.checkpointTimes de
                                                // data.checkpointTimes. addCheckpoint/addTempCheckpoint
                                                // só tocam estado em memória; o som e o evento ficam no
                                                // runTask porque dependem da thread do jogador.
                                                this.timerUtils.addCheckpoint(player, cpId);
                                                this.timerUtils.addTempCheckpoint(uuid, cpId, elapsed, activeTrack);
                                                SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                                                    if (session != null) {
                                                        TimeTrialCheckpointEvent event = new TimeTrialCheckpointEvent(player, session, cpId, splitTime);
                                                        Bukkit.getPluginManager().callEvent(event);
                                                    }
                                                    player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6F, 1.5F);
                                                    this.plugin.getDebugManager().logRegionDetection(player.getName() + " collected checkpoint on track " + activeTrack);
                                                });
                                            }
                                        }
                                    }
                                } else if (isInDuel) {
                                    if (this.timeTrialDuels.isTimeLimitReached(activeDuelId)) {
                                        int currentLap = this.timeTrialDuels.getPlayerCurrentLap(uuid, activeDuelId);
                                        int lapWhenTimeLimitReached = this.timeTrialDuels.getLapWhenTimeLimitReached(uuid, activeDuelId);
                                        if (lapWhenTimeLimitReached >= 0 && currentLap > lapWhenTimeLimitReached) {
                                            long now = System.currentTimeMillis();
                                            Long lastLog = this.lastTimeLimitLog.get(uuid);
                                            if (lastLog == null || now - lastLog >= 2000L) {
                                                this.plugin.getDebugManager().logRegionDetection("§e[TIME LIMIT] " + player.getName() + " time limit exceeded.");
                                                this.lastTimeLimitLog.put(uuid, now);
                                            }
                                            return;
                                        }
                                    }
                                    Map<Integer, Double> collectedCheckpoints = this.database.getDuelCheckpointTimes(uuid, activeDuelId);
                                    int nextExpectedIndex = collectedCheckpoints.size();
                                    if (nextExpectedIndex < checkpoints.size()) {
                                        DatabaseManager.RegionData nextCp = checkpoints.get(nextExpectedIndex);
                                        if (RegionMathUtils.intersectsRegion(previous, current, nextCp)) {
                                            double elapsedTime = this.DuelsTimer.getPlayerLapElapsedSeconds(player);
                                            int cpId = nextCp.getId();
                                            SchedulerHelper.runTask(this.plugin, () -> {
                                                this.database.saveDuelCheckpointTime(uuid, activeDuelId, trackForCheckpoints, cpId, elapsedTime);
                                                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6F, 1.5F);
                                                DebugManager var10000 = this.plugin.getDebugManager();
                                                String var10001 = player.getName();
                                                var10000.logRegionDetection(var10001 + " coletou checkpoint no duelo #" + activeDuelId);
                                            });
                                        }
                                    }
                                }
                            }

                    }
                }
            }
        }
    }

    private static long interpolateNanos(long beforeNanos, long afterNanos, double fraction) {
        long span = afterNanos - beforeNanos;
        if (span <= 0L) {
            return afterNanos;
        }
        double clamped = Math.max(0.0, Math.min(1.0, fraction));
        long value = Math.round(beforeNanos + span * clamped);
        return Math.max(beforeNanos, Math.min(afterNanos, value));
    }

    /**
     * Diagnóstico do portão "nenhuma região detectada": quando o jogador está
     * fisicamente parado DENTRO de uma região START/END da pista que ele
     * pretende correr, mas o cruzamento por movimento não disparou.
     *
     * <p>Este é o cenário clássico de "chegou na linha mas o timer não sobe":
     * o jogador já está parado sobre a faixa, então {@code previous == current}
     * e o teste de interseção de segmento nunca casa. Só reporta quando o
     * jogador tem intenção de corrida declarada ({@code /tt} ou timer ativo),
     * para não poluir jogadores que só estão passeando pela pista.
     */
    private void reportIfStandingInStartLine(
        Player player,
        Location current,
        List<DatabaseManager.RegionData> worldRegions
    ) {
        if (player == null || current == null || current.getWorld() == null || worldRegions == null) {
            return;
        }
        String intendedTrack = this.resolveIntendedTrack(player);
        if (intendedTrack == null) {
            return;
        }
        String normalized = intendedTrack.replaceAll("\\s+", "").toLowerCase();
        for (DatabaseManager.RegionData r : worldRegions) {
            String type = r.getType().toUpperCase();
            if (!type.equals("START") && !type.equals("END") && !type.equals("RESET")) {
                continue;
            }
            if (!this.matchesNormalizedTrack(r, normalized)) {
                continue;
            }
            if (RegionMathUtils.intersectsRegion(current, current, r)) {
                this.reportTTBlocked(player, "STANDING_IN_LINE",
                    "voce esta parado dentro da regiao " + type + " - a deteccao exige movimento; cruze a linha pilotando");
                return;
            }
        }
    }

    private void handleRegion(
        Player player,
        DatabaseManager.RegionData region,
        Location from,
        Location to,
        long crossingNanos
    ) {
        UUID uuid = player.getUniqueId();
        String regionTrackDisplayName = region.getTrackName();
        String regionTrackWS = region.getTrackNameWS();
        String type = region.getType().toUpperCase();
        if (player.getVehicle() instanceof Boat) {
            this.database.getPlayerLanguage(uuid);
            if (type.equals("START") || type.equals("END") || type.equals("RESET")) {
                int activeDuelId = this.timeTrialDuels.getActiveDuelIdCached(uuid);
                boolean isRunningDuel = activeDuelId != -1;
                boolean isRunningSolo = this.timerUtils.isTimerRunning(player, regionTrackWS);
                boolean ttEnabled = this.database.getTimeTrialEnabled(uuid);
                this.plugin.getDebugManager().logTimeTrialSystem(String.format("[AUTO TT] %s - handleRegion: track=%s, trackWS=%s, type=%s, duelId=%d, runningSolo=%b, ttEnabled=%b", player.getName(), regionTrackDisplayName, regionTrackWS, type, activeDuelId, isRunningSolo, ttEnabled));
                if (type.equals("RESET")) {
                    Location targetLoc = null;
                    if (!isRunningDuel) {
                        Optional<Heats> heatOpt = this.plugin.getRaceEventManager().getPlayerActiveHeat(player.getUniqueId());
                        if (heatOpt.isPresent()) {
                            Heats heat = (Heats)heatOpt.get();
                            Driver driver = heat.getDriver(player.getUniqueId());
                            if (driver != null) {
                                regionTrackWS = heat.getTrackNameWS();
                                int checkpointsReached = driver.getCheckpointsReached();
                                // Last PASSED checkpoint by ordinal → real id
                                // (ids may have gaps; checkpointsReached-1 as an
                                // id only works by coincidence on clean tracks).
                                List<Integer> orderedIds = this.plugin.getTrackIntegrationManager().getOrderedCheckpointIds(regionTrackWS);
                                Integer lastPassedId = checkpointsReached > 0 && checkpointsReached - 1 < orderedIds.size()
                                        ? orderedIds.get(checkpointsReached - 1) : null;
                                List<DatabaseManager.RegionData> checkpointByIdList = lastPassedId != null
                                        ? this.plugin.getTrackIntegrationManager().getCheckpointById(regionTrackWS, lastPassedId) : null;
                                if (checkpointsReached > 0 && checkpointByIdList != null && !checkpointByIdList.isEmpty()) {
                                    DatabaseManager.RegionData cp = checkpointByIdList.get(0);
                                    targetLoc = new Location(Bukkit.getWorld(cp.getWorld()), (cp.getMinX() + cp.getMaxX()) / (double)2.0F, cp.getMaxY() - (double)0.5F, (cp.getMinZ() + cp.getMaxZ()) / (double)2.0F, player.getLocation().getYaw(), player.getLocation().getPitch());
                                    driver.incrementResetCount();
                                    DebugManager var10000 = this.plugin.getDebugManager();
                                    String var10001 = player.getName();
                                    var10000.logRaceSystem("[RESET-HEAT] " + var10001 + " -> CP " + checkpointsReached + " (resetCount=" + driver.getResetCount() + ")");
                                }
                            }
                        }

                        if (targetLoc == null) {
                            String activeTrackKey = this.timerUtils.getActiveTrack(player);
                            if (activeTrackKey != null) {
                                regionTrackWS = activeTrackKey;
                                targetLoc = this.plugin.getTrackIntegrationManager().getTrackSpawn(regionTrackWS);
                                // Parar o timer IMEDIATAMENTE no momento do reset (mesmo
                                // comportamento do /reset), em vez de só quando cruzar a
                                // linha START/END novamente. Fora do getTrackSpawn: sem
                                // alvo de teleporte o reset continua sendo um reset, e a
                                // tentativa de tempo abandonada precisa ser abortada assim
                                // mesmo, senão o startNanos dela sobrevive e vaza para o
                                // próximo tempo oficial.
                                this.timerUtils.stopTimer(player);
                                this.timeTrialController.endSession(player);
                                if (this.timingService != null) {
                                    this.timingService.abort(uuid, true);
                                }
                                // Cancelar a gravação de ghost para não acumular frames
                                // da volta abortada (memory leak no buffer de gravação).
                                if (this.plugin.getGhostManager() != null) {
                                    this.plugin.getGhostManager().cancelRecording(player);
                                    // Esconder as linhas de PB/medalha — só reaparecem
                                    // ao cruzar START/END de novo (startSoloTimer).
                                    this.plugin.getGhostManager().stopReplay(player);
                                }
                                this.plugin.getDebugManager().logTimeTrialSystem("[RESET-SOLO] " + player.getName() + " -> Track Spawn (full reset)");
                            }
                        }

                        if (targetLoc == null) {
                            targetLoc = this.plugin.getTrackIntegrationManager().getTrackSpawn(regionTrackWS);
                            if (targetLoc != null) {
                                this.plugin.getDebugManager().logTimeTrialSystem("[RESET-FALLBACK] " + player.getName() + " -> Track Spawn");
                            }
                        }
                    } else {
                        Map<Integer, Double> collected = this.database.getDuelCheckpointTimes(uuid, activeDuelId);
                        int maxId = -1;

                        for(Integer id : collected.keySet()) {
                            if (id > maxId) {
                                maxId = id;
                            }
                        }

                        String duelTrackWS = this.timeTrialDuels.getDuelTrackNameCached(activeDuelId);
                        if (regionTrackWS.equalsIgnoreCase(duelTrackWS)) {
                            if (maxId != -1) {
                                for(DatabaseManager.RegionData cp : this.getCheckpointsCached(duelTrackWS)) {
                                    if (cp.getId() == maxId) {
                                        double x = (cp.getMinX() + cp.getMaxX()) / (double)2.0F;
                                        double z = (cp.getMinZ() + cp.getMaxZ()) / (double)2.0F;
                                        double y = cp.getMaxY() - (double)0.5F;
                                        targetLoc = new Location(player.getWorld(), x, y, z, player.getLocation().getYaw(), player.getLocation().getPitch());
                                        break;
                                    }
                                }
                            }

                            if (targetLoc == null) {
                                DatabaseManager.TrackData td = this.database.getTrackData(duelTrackWS);
                                if (td != null) {
                                    targetLoc = td.getSpawnLocation();
                                }
                            }
                        }
                    }

                    if (targetLoc != null) {
                        this.plugin.getAPI().recoverPlayerBoatState(player);

                        DebugManager debug = this.plugin.getDebugManager();
                        String worldName = targetLoc.getWorld().getName();

// Log of the Reset scheduling
                        debug.logTimeTrialSystem(String.format("[RESET] Scheduled Teleport for %s to: World=%s, X=%d, Y=%d, Z=%d",
                                player.getName(), worldName, targetLoc.getBlockX(), targetLoc.getBlockY(), targetLoc.getBlockZ()));

// Executes teleport and boat spawn 1 tick later to avoid collision/NMS bugs
                        // Create final references so the Lambda can capture them without error
                        final DebugManager finalDebug = this.plugin.getDebugManager();
                        final Location finalTargetLoc = targetLoc;
                        final Player finalPlayer = player;
                        final String finalTrackWS = regionTrackWS;

                        SchedulerHelper.runTaskLater(this.plugin, () -> {
                            // Verificamos se o jogador ainda está online após o delay de 1 tick
                            if (finalPlayer.isOnline()) {
                                // Folia: teleportAsync é ASSÍNCRONO. Se spawnarmos o barco na
                                // posição atual antes do teleport concluir, o jogador monta no
                                // barco novo dentro da região de reset, o teleport falha (player
                                // dentro de veículo) e o processo se repete em loop até sair da
                                // região. Por isso spawnamos o barco SOMENTE depois do teleport,
                                // e no local de DESTINO.
                                SchedulerHelper.teleportAsync(finalPlayer, finalTargetLoc).thenAccept(success -> {
                                    if (Boolean.TRUE.equals(success) && finalPlayer.isOnline()) {
                                        finalPlayer.playSound(finalTargetLoc, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0F, 1.0F);
                                        // Respawn do reset: mantém o modo de colisão do heat ativo
                                        // (HIGH/LOW) para o piloto não virar fantasma no meio da corrida.
                                        this.plugin.getAPI().spawnBoatAt(
                                            finalPlayer,
                                            finalTargetLoc,
                                            false,
                                            false,
                                            false,
                                            this.plugin.getRaceEventManager() != null &&
                                                this.plugin.getRaceEventManager().isBoatCollidableForPlayer(finalPlayer.getUniqueId())
                                        );
                                        // O barco novo nasce com física vanilla: o mod OpenBoatUtils
                                        // perde a configuração da pista quando a entidade do barco
                                        // troca. Reenvia a config da pista (mesmo efeito do /tt e
                                        // do /reset — sem isso o barco ficava vanilla após cair em
                                        // uma região de reset).
                                        if (this.plugin.getPacketSender() != null) {
                                            this.plugin.getPacketSender().applyBoatUtilsToPlayer(finalPlayer, finalTrackWS);
                                        }
                                        finalDebug.logTimeTrialSystem("[RESET] " + finalPlayer.getName() + " -> API Spawn Boat executed (Delayed).");
                                    }
                                });
                            }
                        }, 1L);
                    }
                }

                if (isRunningDuel) {
                    String duelTrackWS = this.timeTrialDuels.getDuelTrackNameCached(activeDuelId);
                    if (regionTrackWS.equalsIgnoreCase(duelTrackWS)) {
                        long now = System.currentTimeMillis();
                        Long lastDuelCross = (Long)this.lastDuelRegionCross.get(uuid);
                        if (lastDuelCross != null && now - lastDuelCross < 500L) {
                            this.plugin.getDebugManager().logRegionDetection("§b[REGION DEBUG] Região ignorada por debounce (< 500ms) para " + player.getName() + " em duelo");
                            return;
                        }

                        this.lastDuelRegionCross.put(uuid, now);
                        int currentLap = this.timeTrialDuels.getPlayerCurrentLap(player, activeDuelId);
                        if (type.equals("END") && currentLap == 0) {
                            this.timeTrialDuels.onPlayerCrossStart(player, activeDuelId);
                        } else if (type.equals("END")) {
                            this.timeTrialDuels.onPlayerCrossStart(player, activeDuelId);
                        } else if (type.equals("START")) {
                            this.timeTrialDuels.onPlayerCrossStart(player, activeDuelId);
                        }
                    } else {
                        this.plugin.getDebugManager().logDuelSystemVerbose("[REGION] " + player.getName() + " em duelo #" + activeDuelId + " cruzou " + type + " de " + regionTrackDisplayName + " (WS: " + regionTrackWS + ") mas pista do duelo é " + duelTrackWS + " - IGNORADO");
                    }

                } else {
                    if (this.plugin.getRaceEventManager() != null) {
                        boolean foundInHeat = false;

                        label271:
                        for(Events event : this.plugin.getRaceEventManager().getAllEvents()) {
                            Map<Integer, Rounds> allRounds = event.getEventSchedule().getRounds();
                            Iterator lastWarning = allRounds.values().iterator();

                            while(true) {
                                if (lastWarning.hasNext()) {
                                    Rounds round = (Rounds)lastWarning.next();
                                    Optional<Heats> activeHeat = round.getActiveHeat();
                                    if (activeHeat.isEmpty()) {
                                        continue;
                                    }

                                    Heats heat = (Heats)activeHeat.get();
                                    HeatState heatState = heat.getHeatState();
                                    Driver driver = heat.getDriver(uuid);
                                    if (driver == null) {
                                        continue;
                                    }

                                    foundInHeat = true;
                                    if (!driver.isFinished() && !driver.isDnf() && (heatState == HeatState.RACING || heatState == HeatState.STARTING || heatState == HeatState.PRACTICE || heatState == HeatState.QUALIFYING)) {
                                        this.plugin.getDebugManager().logRaceSystem(String.format("[HEAT] %s - In race (Heat %s, State: %s, type=%s)", player.getName(), heat.getName(), heatState, type));
                                        if ((type.equals("START") || type.equals("END")) && (heatState == HeatState.RACING || heatState == HeatState.PRACTICE || heatState == HeatState.QUALIFYING)) {
                                            this.plugin.getDebugManager().logRaceSystem(String.format("[HEAT] %s - Chamando handleRaceLapCrossing", player.getName()));
                                            this.handleRaceLapCrossing(player, driver, heat, from, to, region);
                                        } else {
                                            this.plugin.getDebugManager().logRaceSystem(String.format("[HEAT] %s - Ignorado (type=%s, state=%s)", player.getName(), type, heatState));
                                        }

                                        return;
                                    }
                                }

                                if (foundInHeat) {
                                    break label271;
                                }
                                break;
                            }
                        }
                    }

                    String lastDuelTrack = this.plugin.getLastDuelTrack(uuid);
                    boolean justFinishedDuelOnThisTrack = lastDuelTrack != null && lastDuelTrack.equalsIgnoreCase(regionTrackDisplayName);
                    boolean shouldLoop = false;
                    if (type.equals("START")) {
                        shouldLoop = true;
                    } else if (type.equals("END")) {
                        DatabaseManager.RegionData startRegionOfTrack = null;

                        for(DatabaseManager.RegionData rd : this.database.getAllRegions()) {
                            if (rd.getTrackNameWS().equalsIgnoreCase(regionTrackWS) && rd.getType().equalsIgnoreCase("START")) {
                                startRegionOfTrack = rd;
                                break;
                            }
                        }

                        if (startRegionOfTrack != null) {
                            boolean sameLocation = startRegionOfTrack.getWorld().equals(region.getWorld()) && startRegionOfTrack.getMinX() == region.getMinX() && startRegionOfTrack.getMinY() == region.getMinY() && startRegionOfTrack.getMinZ() == region.getMinZ() && startRegionOfTrack.getMaxX() == region.getMaxX() && startRegionOfTrack.getMaxY() == region.getMaxY() && startRegionOfTrack.getMaxZ() == region.getMaxZ();
                            if (sameLocation) {
                                shouldLoop = true;
                                this.plugin.getDebugManager().logTimeTrialSystem("[LOOP] Circuito detectado (START == END). O timer será reiniciado.");
                            }
                        }
                    }

                    if (!isRunningDuel && ttEnabled && justFinishedDuelOnThisTrack) {
                        if (type.equals("START") || type.equals("END")) {
                            this.plugin.getDebugManager().logTimeTrialSystem("[AUTO TT] " + player.getName() + " - Auto-iniciando TT após duelo");
                            this.plugin.clearLastDuelTrack(uuid);
                            this.handleSoloTimeTrial(player, regionTrackDisplayName, regionTrackWS, type, from, to, region, shouldLoop, crossingNanos);
                        }
                    } else if (!isRunningDuel && ttEnabled) {
                        if (type.equals("START") || type.equals("END")) {
                            this.handleSoloTimeTrial(player, regionTrackDisplayName, regionTrackWS, type, from, to, region, shouldLoop, crossingNanos);
                        }
                    } else if (isRunningDuel) {
                        DebugManager var66 = this.plugin.getDebugManager();
                        String var69 = player.getName();
                        var66.logTimeTrialSystem(var69 + " is in duel #" + activeDuelId + ", solo time trial blocked");
                        this.reportTTBlocked(player, "IN_DUEL_REGION", "voce esta num duelo #" + activeDuelId);
                    } else if (!ttEnabled && justFinishedDuelOnThisTrack) {
                        this.plugin.getDebugManager().logTimeTrialSystem(player.getName() + " had TT disabled before duel, not auto-starting");
                        this.plugin.clearLastDuelTrack(uuid);
                    } else if (!ttEnabled) {
                        this.plugin.getDebugManager().logTimeTrialSystem(player.getName() + " does not have time trial enabled");
                        if (type.equals("START") || type.equals("END")) {
                            long now = System.currentTimeMillis();
                            Long lastWarning = (Long)this.lastTTDisabledWarning.get(uuid);
                            if (lastWarning == null || now - lastWarning > 60000L) {
                                this.lastTTDisabledWarning.put(uuid, now);
                                this.plugin.sendMessage(player, "region_tt_disabled", new String[]{"{track}", regionTrackDisplayName});
                                this.plugin.sendMessage(player, "region_tt_enable_hint", new String[0]);
                                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0F, 1.0F);
                            }
                        }
                    }

                }
            }
        }
    }

    private void handleSoloTimeTrial(
        Player player,
        String regionTrackDisplayName,
        String regionTrackWS,
        String type,
        Location from,
        Location to,
        DatabaseManager.RegionData region,
        boolean shouldLoop,
        long crossingNanos
    ) {
        UUID uuid = player.getUniqueId();

        if (this.plugin.getDriverLookup().isRacing(uuid)) {
            this.reportTTBlocked(player, "IN_HEAT", "voce esta num heat de campeonato");
            return;
        }
        if (this.plugin.getQuickRaceManager() != null && this.plugin.getQuickRaceManager().isPlayerInActiveRace(uuid)) {
            this.reportTTBlocked(player, "IN_QUICK_RACE", "voce esta numa Quick Race ativa");
            return;
        }
        if (this.timeTrialDuels.isPlayerInDuel(uuid)) {
            this.reportTTBlocked(player, "IN_DUEL", "voce esta num duelo");
            return;
        }

        String lang_code = this.database.getPlayerLanguage(uuid);
        long now = System.currentTimeMillis();
        Long lastCross = (Long)this.lastStartEndCross.get(uuid);
        if (lastCross != null && now - lastCross < START_END_DEBOUNCE_MS) {
            this.plugin.getDebugManager().logTimeTrialSystem("Ignorando cruz de " + type + " por debounce (< 2s) para " + player.getName());
            this.reportTTBlocked(player, "DEBOUNCE", "cruzamento ignorado por debounce (< 2s)");
        } else {
            this.lastStartEndCross.put(uuid, now);
            boolean isRunningSolo = this.timerUtils.isTimerRunning(player, regionTrackWS);
            this.plugin.getDebugManager().logTimeTrialSystem(String.format("[SOLO TT] %s - handleSoloTimeTrial: isRunning=%b, shouldLoop=%b", player.getName(), isRunningSolo, shouldLoop));
            if (!isRunningSolo) {
                if (shouldLoop) {
                    this.startSoloTimer(
                        player,
                        regionTrackDisplayName,
                        regionTrackWS,
                        type,
                        System.currentTimeMillis(),
                        crossingNanos
                    );
                }
            } else {
                TimerUtils.PlayerTimerData data = this.timerUtils.getTimerData(player, regionTrackWS);
                if (data != null) {
                    int checkpoints = data.getCheckpointsReached();
                    int totalCheckpoints = this.database.getCheckpointCount(regionTrackWS);
                    if (checkpoints >= totalCheckpoints) {
                        if (this.rejectIncoherentFinish(player, regionTrackWS)) {
                            this.timerUtils.stopTimer(player, regionTrackWS);
                            this.timeTrialController.endSession(player);
                            if (this.timingService != null) {
                                this.timingService.abort(uuid, true);
                            }
                            if (shouldLoop) {
                                this.startSoloTimer(
                                    player,
                                    regionTrackDisplayName,
                                    regionTrackWS,
                                    type,
                                    System.currentTimeMillis(),
                                    crossingNanos
                                );
                            }
                            return;
                        }
                        this.finishSoloTimeTrial(
                            player,
                            regionTrackDisplayName,
                            regionTrackWS,
                            checkpoints,
                            shouldLoop,
                            crossingNanos
                        );
                    } else {
                        if (totalCheckpoints > 0) {
                            this.plugin.sendMessage(player, "timetrial_incomplete_lap", new String[]{"{count}", String.valueOf(checkpoints), "{total}", String.valueOf(totalCheckpoints)});
                            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.5F, 1.0F);
                            this.timerUtils.stopTimer(player, regionTrackWS);
                            if (this.timingService != null) {
                                this.timingService.abort(uuid, true);
                            }
                            if (shouldLoop) {
                                this.startSoloTimer(
                                    player,
                                    regionTrackDisplayName,
                                    regionTrackWS,
                                    type,
                                    System.currentTimeMillis(),
                                    crossingNanos
                                );
                            }
                        }
                    }
                }
            }
        }
    }

    private boolean isDrivingBoat(Player player) {
        if (player == null) return false;
        try {
            // No Folia, o estado da entidade só pode ser lido na thread da região dela.
            // Fora dela, usa só isInsideVehicle (estado do player) em vez de tocar
            // no barco, e assume pilotando — o checkPlayerRegions já validou
            // na thread correta antes de chegar aqui.
            if (!Bukkit.isOwnedByCurrentRegion(player)) {
                return player.isInsideVehicle();
            }
            if (!player.isInsideVehicle()) {
                return false;
            }
            if (!(player.getVehicle() instanceof org.bukkit.entity.Boat)) {
                return false;
            }
            // O piloto é o primeiro passageiro; demais são caronas
            java.util.List<org.bukkit.entity.Entity> passengers = player.getVehicle().getPassengers();
            return !passengers.isEmpty() && passengers.get(0).equals(player);
        } catch (IllegalStateException e) {
            return safeInsideVehicle(player);
        }
    }

    private boolean safeInsideVehicle(Player player) {
        try {
            return player.isInsideVehicle();
        } catch (IllegalStateException e) {
            return true;
        }
    }

    private boolean isBoatVehicle(Player player) {
        try {
            return player.getVehicle() instanceof org.bukkit.entity.Boat;
        } catch (IllegalStateException e) {
            return true;
        }
    }

    private boolean isBedrockPlayer(UUID uuid) {
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("Floodgate") || Bukkit.getPluginManager().isPluginEnabled("floodgate")) {
                return FloodgateApi.getInstance().isFloodgatePlayer(uuid);
            }
        } catch (NoClassDefFoundError var3) {
        }

        Player player = Bukkit.getPlayer(uuid);
        return player != null && (player.getName().startsWith("*") || player.getName().startsWith("."));
    }

    private Location normalizeRegionLocation(Location location, boolean bedrockBoatDetection) {
        if (location == null || !bedrockBoatDetection) {
            return location;
        }

        Location adjusted = location.clone();
        adjusted.setY(adjusted.getY() - BEDROCK_REGION_Y_OFFSET);
        return adjusted;
    }

    private Location getDetectionLocation(Player player) {
        if (player == null) {
            return null;
        }

        UUID uuid = player.getUniqueId();
        if (this.isBedrockPlayer(uuid) && player.isInsideVehicle() && player.getVehicle() instanceof Boat) {
            Location boatLocation = player.getVehicle().getLocation();
            return boatLocation;
        }

        return player.getLocation();
    }

    private void startSoloTimer(
        Player player,
        String regionTrackDisplayName,
        String regionTrackWS,
        String type,
        long startTime,
        long startNanos
    ) {
        UUID uuid = player.getUniqueId();
        if (!isDrivingBoat(player)
            || this.plugin.getDriverLookup().isRacing(uuid)
            || (this.plugin.getQuickRaceManager() != null && this.plugin.getQuickRaceManager().isPlayerInActiveRace(uuid))
            || this.timeTrialDuels.isPlayerInDuel(uuid)) {
            String reason;
            String gate;
            if (!isDrivingBoat(player)) {
                gate = "NOT_DRIVING_BOAT";
                reason = "voce nao esta pilotando o barco (piloto = primeiro passageiro)";
            } else if (this.plugin.getDriverLookup().isRacing(uuid)) {
                gate = "IN_HEAT";
                reason = "voce esta num heat de campeonato";
            } else if (this.plugin.getQuickRaceManager() != null && this.plugin.getQuickRaceManager().isPlayerInActiveRace(uuid)) {
                gate = "IN_QUICK_RACE";
                reason = "voce esta numa Quick Race ativa";
            } else {
                gate = "IN_DUEL";
                reason = "voce esta num duelo";
            }
            this.reportTTBlocked(player, gate, reason);
            return;
        }

        SoloTimingAttempt timingAttempt = this.timingService != null
            ? this.timingService.getAttempt(uuid)
            : null;
        if (this.timingService != null && (timingAttempt == null || !timingAttempt.getTrackName().equalsIgnoreCase(regionTrackWS))) {
            timingAttempt = this.timingService.armForTrack(player, regionTrackWS);
        }
        if (this.timingService != null) {
            timingAttempt = this.timingService.onServerStart(uuid, startNanos);
        }
        UUID runId = timingAttempt != null ? timingAttempt.getRunId() : null;
        long wallStartTime = startTime > 0L
            ? startTime
            : System.currentTimeMillis() - Math.max(0L, System.nanoTime() - startNanos) / 1_000_000L;

        DatabaseManager.TrackData trackData = this.database.getTrackData(regionTrackWS);
        String ownerName = trackData == null ? null : trackData.getOwnerName();
        this.plugin.setLastTimeTrialTrack(uuid, regionTrackDisplayName);
        this.stt.setPlayerTrack(player, regionTrackDisplayName, ownerName);

        TimeTrialSession session = new TimeTrialSession(
            uuid,
            regionTrackWS,
            Instant.ofEpochMilli(wallStartTime),
            startNanos,
            runId == null ? UUID.randomUUID() : runId
        );
        TimeTrialStartEvent event = new TimeTrialStartEvent(player, session);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            this.reportTTBlocked(player, "EVENT_CANCELLED", "o evento TimeTrialStart foi cancelado por outro plugin");
            if (this.timingService != null && timingAttempt != null) {
                this.timingService.markAttemptFailed(player, timingAttempt);
            }
            return;
        }

        this.timerUtils.startTimerAtNanos(
            player,
            regionTrackWS,
            wallStartTime,
            startNanos,
            runId
        );
        this.timeTrialController.startSession(session);
        this.plugin.applyTrackGameTime(player, regionTrackDisplayName);
        if (this.plugin.getHotbarController() != null) {
            this.plugin.getHotbarController().giveTimeTrialHotbar(player);
        }
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1.0F, 1.2F);
        if (this.plugin.getLonelyController() != null) {
            this.plugin.getLonelyController().updatePlayersVisibility(player);
            this.plugin.getLonelyController().updatePlayerVisibility(player);
        }
        if (this.plugin.getGhostManager() != null) {
            this.plugin.getGhostManager().startRecording(player);
            if (!this.plugin.isBedrockPlayer(player)) {
                this.plugin.getGhostManager().loadGhostAsync(uuid, regionTrackWS, frames -> {
                    if (frames != null && !frames.isEmpty() && player.isOnline()) {
                        this.plugin.getGhostManager().startReplay(player, frames);
                    }
                });
            }
        }
        if (this.plugin.getMedalManager() != null && !this.plugin.isBedrockPlayer(player)) {
            this.plugin.getMedalManager().startMedalReplayIfBetter(player, regionTrackWS);
        }
    }

    private void finishSoloTimeTrial(
        Player player,
        String regionTrackDisplayName,
        String regionTrackWS,
        int checkpoints,
        boolean shouldLoop,
        long finishNanos
    ) {
        UUID uuid = player.getUniqueId();
        TimerUtils.PlayerTimerData timerData = this.timerUtils.getTimerData(player, regionTrackWS);
        if (timerData == null) {
            return;
        }
        TimeTrialSession session = this.timeTrialController.getSession(player);
        long startNanos = timerData.getStartNanoTime();
        List<dev.EfraGroup.formulaRacing.Ghost.GhostFrame> ghostFrames =
            this.plugin.getGhostManager() != null
                ? this.plugin.getGhostManager().stopRecording(player)
                : null;

        CompletableFuture<OfficialTime> resolution;
        if (this.timingService != null) {
            resolution = this.timingService.onServerFinish(player, startNanos, finishNanos);
        } else {
            long elapsedMillis = Math.max(0L, finishNanos - startNanos) / 1_000_000L;
            resolution = CompletableFuture.completedFuture(
                OfficialTime.fromServerMillis(elapsedMillis, null)
            );
        }

        resolution.thenAccept(officialTime -> SchedulerHelper.runAsync(
            this.plugin,
            () -> this.persistSoloTime(
                player,
                regionTrackDisplayName,
                regionTrackWS,
                session,
                checkpoints,
                shouldLoop,
                finishNanos,
                officialTime,
                ghostFrames
            )
        ));
    }

    private void persistSoloTime(
        Player player,
        String regionTrackDisplayName,
        String regionTrackWS,
        TimeTrialSession session,
        int checkpoints,
        boolean shouldLoop,
        long finishNanos,
        OfficialTime officialTime,
        List<dev.EfraGroup.formulaRacing.Ghost.GhostFrame> ghostFrames
    ) {
        UUID uuid = player.getUniqueId();
        OfficialTime previousBest = this.database.getPlayerBestOfficialTime(uuid, regionTrackWS);
        boolean isPersonalBest = officialTime.isBetterThan(previousBest);
        int oldRank = this.database.getPlayerRank(uuid, regionTrackWS);
        this.database.saveSoloFullTime(
            uuid,
            player.getName(),
            regionTrackWS,
            officialTime,
            checkpoints
        );
        int newRank = this.database.getPlayerRank(uuid, regionTrackWS);

        if (isPersonalBest && ghostFrames != null && !ghostFrames.isEmpty() && this.plugin.getGhostManager() != null) {
            this.plugin.getGhostManager().saveGhostAsync(uuid, regionTrackWS, ghostFrames);
        }
        if (this.plugin.getMedalManager() != null) {
            double displaySeconds = officialTime.getDisplaySeconds();
            this.plugin.getMedalManager().handleLapFinish(player, regionTrackWS, displaySeconds, ghostFrames);
            this.plugin.getMedalManager().checkMedalAchievement(player, regionTrackWS, displaySeconds);
        }

        String langCode = this.database.getPlayerLanguage(uuid);
        SchedulerHelper.runTaskFor(this.plugin, player, () -> {
            if (!player.isOnline()) {
                return;
            }
            TimeTrialFinishEvent event = new TimeTrialFinishEvent(
                player,
                session,
                officialTime.getOfficialMillis(),
                officialTime.displayMillis(),
                officialTime.officialTicks(),
                officialTime.runId(),
                officialTime.source(),
                isPersonalBest
            );
            Bukkit.getPluginManager().callEvent(event);
            player.sendMessage(this.plugin.getTranslation(
                "timetrial_completed",
                langCode,
                new String[]{"{time}", this.formatTime(officialTime.getDisplaySeconds())}
            ));
            if (isPersonalBest) {
                player.playSound(player.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0F, 1.2F);
                String rankMessage;
                if (oldRank == 0) {
                    rankMessage = this.plugin.getTranslation("timetrial_new_pb_new_rank", langCode, new String[]{"{rank}", String.valueOf(newRank)});
                } else if (newRank < oldRank) {
                    rankMessage = this.plugin.getTranslation("timetrial_new_pb_improved_rank", langCode, new String[]{"{old}", String.valueOf(oldRank), "{new}", String.valueOf(newRank)});
                } else {
                    rankMessage = this.plugin.getTranslation("timetrial_new_pb_same_rank", langCode, new String[]{"{rank}", String.valueOf(newRank)});
                }
                player.sendMessage(rankMessage);
            }

            this.timerUtils.stopTimer(player, regionTrackWS);
            if (this.plugin.getScoreboardTimeTrialUtils() != null) {
                this.plugin.getScoreboardTimeTrialUtils().recordFinish(player, officialTime.displayMillis());
            }
            this.timeTrialController.endSession(player);
            if (shouldLoop) {
                // Anchor the next lap on the crossing that ended the last one. Using "now"
                // here would add the async persistence latency to every looped lap and push
                // the server clock out of step with the mod's HUD and ghost.
                long wallStart = System.currentTimeMillis()
                        - Math.max(0L, System.nanoTime() - finishNanos) / 1_000_000L;
                this.startSoloTimer(
                    player,
                    regionTrackDisplayName,
                    regionTrackWS,
                    "START",
                    wallStart,
                    finishNanos
                );
            } else if (this.plugin.getScoreboardTimeTrialUtils() != null) {
                this.plugin.getScoreboardTimeTrialUtils().clearSession(player);
            }
        });
    }

    public double roundTime(double sec) {
        return (double)Math.round(sec * (double)100.0F) / (double)100.0F;
    }

    public String formatTime(double elapsed) {
        long totalMillis = Math.round(elapsed * (double)1000.0F);
        long minutes = totalMillis / 60000L;
        long seconds = totalMillis % 60000L / 1000L;
        long millis = totalMillis % 1000L;
        return minutes > 0L ? String.format("%02d:%02d.%03d", minutes, seconds, millis) : String.format("%02d.%03d", seconds, millis);
    }

    private List<DatabaseManager.RegionData> getRegionsAtLine(Player player, Location from, Location to, List<DatabaseManager.RegionData> worldRegions) {
        String intendedTrack = resolveIntendedTrack(player);
        // Normalize once per check (hot path: runs every 2 ticks per online player).
        String normalizedTrack = intendedTrack == null ? null
                : intendedTrack.replaceAll("\\s+", "").toLowerCase();
        List<DatabaseManager.RegionData> hits = new ArrayList<>();
        for(DatabaseManager.RegionData r : worldRegions) {
            String type = r.getType().toUpperCase();
            boolean isReset = type.equals("RESET");
            if (type.equals("START") || type.equals("END") || isReset) {
                // RESET uses a point-in-region test against the BOAT's location
                // (which sits on the ice surface), not the player's: a boat that is
                // merely passing OVER a reset slab must not trigger it. Treating the
                // region as a single-block slab on its bottom Y (see
                // isInsideRegionBlocks) means only a boat actually on that surface
                // fires, matching TimingSystem.
                Location boatLoc = (player.isInsideVehicle() && player.getVehicle() instanceof Boat)
                        ? player.getVehicle().getLocation()
                        : player.getLocation();
                boolean hit = isReset
                        ? RegionMathUtils.isInsideRegionBlocks(boatLoc, r)
                        : RegionMathUtils.intersectsRegion(from, to, r);
                if (!hit) {
                    continue;
                }
                // With an intended track selected, ignore regions from other tracks
                // (they may share the same position and would hijack the time trial).
                if (normalizedTrack != null && !matchesNormalizedTrack(r, normalizedTrack)) {
                    continue;
                }
                hits.add(r);
            }
        }
        return hits;
    }

    /**
     * The track the player intends to drive on, if any:
     * 1. The track of a running solo timer (time trial in progress);
     * 2. The track last selected via /tt (or the TT menu) — survives until the
     *    player crosses START/END on that track, so overlapping regions on other
     *    tracks cannot hijack the detection.
     * Returns null when the player has no time trial intent — free roam, race
     * heats or duels (whose region handling is track-aware on their own and must
     * keep unfiltered START/END detection, e.g. a heat running on track B while
     * lastTimeTrialTrack still points to a stale /tt track).
     */
    private String resolveIntendedTrack(Player player) {
        if (player == null) {
            return null;
        }
        String activeTrack = this.timerUtils.getActiveTrack(player);
        if (activeTrack != null) {
            return activeTrack;
        }
        // Do not let a stale /tt selection filter regions while the player is in
        // a heat or duel — those modes resolve their own track.
        if (this.plugin.getDriverLookup().isRacing(player.getUniqueId())
                || this.timeTrialDuels.isPlayerInDuel(player.getUniqueId())) {
            return null;
        }
        return this.plugin.getLastTimeTrialTrack(player.getUniqueId());
    }

    private boolean matchesNormalizedTrack(DatabaseManager.RegionData region, String normalizedTrack) {
        if (region == null || normalizedTrack == null) {
            return false;
        }
        if (region.getTrackNameWS() != null && region.getTrackNameWS().equalsIgnoreCase(normalizedTrack)) {
            return true;
        }
        return region.getTrackName() != null
                && region.getTrackName().replaceAll("\\s+", "").equalsIgnoreCase(normalizedTrack);
    }

    /**
     * Rejects a solo finish whose LAGSTART/LAGEND evidence does not hold.
     *
     * <p>Mirrors what the heat path already does in {@link #handleRaceLapCrossing}: when a track
     * declares either region, the player must have crossed it. LAGSTART/LAGEND flank the finish
     * line, so together they prove the player physically travelled across it instead of being
     * teleported onto it or arriving there on a dropped server tick.
     *
     * <p>Tracks without either region always pass — this adds no requirement to them.
     *
     * @return true when the finish must be discarded
     */
    private boolean rejectIncoherentFinish(Player player, String trackNameWS) {
        TrackIntegrationManager trackManager = this.plugin.getTrackIntegrationManager();
        if (trackManager == null) {
            return false;
        }
        boolean hasLagStart = trackManager.hasLagStartRegion(trackNameWS);
        boolean hasLagEnd = trackManager.hasLagEndRegion(trackNameWS);
        if (!hasLagStart && !hasLagEnd) {
            return false;
        }
        TimeTrialSession session = this.timeTrialController.getSession(player);
        if (session == null) {
            return false;
        }
        if (hasLagStart && !session.hasPassedLagStart()) {
            this.plugin.getDebugManager().logTimeTrialSystem(
                    "[LAG] " + player.getName() + " tentou fechar volta sem passar LAGSTART");
            this.plugin.sendMessage(player, "race_checkpoint_missed", new String[]{"{expected}", "LAGSTART"});
            return true;
        }
        if (hasLagEnd && !session.hasPassedLagEnd()) {
            this.plugin.getDebugManager().logTimeTrialSystem(
                    "[LAG] " + player.getName() + " tentou fechar volta sem passar LAGEND");
            this.plugin.sendMessage(player, "race_checkpoint_missed", new String[]{"{expected}", "LAGEND"});
            return true;
        }
        if (session.lagRegionsShareInstant()) {
            this.plugin.getDebugManager().logTimeTrialSystem(
                    "[LAG] " + player.getName() + " cruzou LAGSTART e LAGEND no mesmo instante");
            this.plugin.sendMessage(player, "race_checkpoint_missed", new String[]{"{expected}", "LAGSTART"});
            return true;
        }
        return false;
    }

    /**
     * Polls LAGSTART/LAGEND crossings independently of the START/END lookup.
     *
     * <p>These regions flank the finish line, so they overlap START and END by design. Folding
     * them into {@link #getRegionAtLine} would return only one of the three on a given tick and
     * silently drop the others, so they get their own swept test here.
     *
     * <p>Marking happens on the session rather than firing the full region pipeline: the only
     * effect is proving the player physically crossed the line, and running the solo/heat
     * dispatch again here would re-trigger lap logic.
     */
    private void checkLagRegionCrossings(
            Player player,
            Location previous,
            Location current,
            List<DatabaseManager.RegionData> worldRegions,
            long previousNanos,
            long currentNanos
    ) {
        TimeTrialSession session = this.timeTrialController.getSession(player);
        if (session == null) {
            return;
        }
        // Same normalisation resolveIntendedTrack applies, so the LAG regions are matched
        // against the running session's track on the same footing as START/END.
        String normalizedTrack = session.getTrackName() == null
                ? null
                : session.getTrackName().replaceAll("\\s+", "").toLowerCase();
        if (normalizedTrack == null) {
            return;
        }
        for (DatabaseManager.RegionData region : worldRegions) {
            String type = region.getType().toUpperCase();
            boolean isLagStart = type.equals("LAGSTART");
            if (!isLagStart && !type.equals("LAGEND")) {
                continue;
            }
            if (!matchesNormalizedTrack(region, normalizedTrack)) {
                continue;
            }
            if (isLagStart ? session.hasPassedLagStart() : session.hasPassedLagEnd()) {
                continue;
            }
            if (!RegionMathUtils.intersectsRegion(previous, current, region)) {
                continue;
            }
            double fraction = RegionMathUtils.calculateRegionEntryProportion(previous, current, region);
            long crossingNanos = interpolateNanos(previousNanos, currentNanos, fraction);
            if (isLagStart) {
                // Crossing LAGSTART at the exact instant the timer started means the
                // player was already on it when the run began — a teleport onto the
                // line. Sub-tick comparison keeps this precise without false-flagging
                // a LAGSTART drawn a few blocks after START.
                if (crossingNanos == session.getStartNanos()) {
                    this.resetLagViolation(player, session.getTrackName(), "LAGSTART");
                    return;
                }
                session.markLagStart(crossingNanos);
            } else {
                // Reaching the finish-line guard without the start-line guard is an
                // order violation: the boat cannot have skipped the approach.
                if (!session.hasPassedLagStart()) {
                    this.resetLagViolation(player, session.getTrackName(), "LAGEND");
                    return;
                }
                session.markLagEnd(crossingNanos);
                // Both guards at the same instant is the teleport-skip case: no boat
                // travels between two distinct regions in zero time.
                if (session.lagRegionsShareInstant()) {
                    this.resetLagViolation(player, session.getTrackName(), "LAGEND");
                    return;
                }
            }
            this.plugin.getDebugManager().logTimeTrialSystem(
                    "[LAG] " + player.getName() + " cruzou " + type
                            + " em " + session.getTrackName());
        }
    }

    /**
     * Kills a time trial the moment a LAG guard is crossed incoherently, instead of
     * waiting for the finish line to reject it.
     *
     * <p>Mirrors FrostHex's {@code playerResetMap()} on a LAG failure and the solo RESET
     * path here: the timer stops, the session ends, the timing attempt is aborted, ghost
     * recording is cancelled, and the player is sent back to the track spawn with a fresh
     * boat.
     *
     * <p>This runs on the player thread already ({@code checkPlayerRegions} is dispatched
     * through {@code runTaskFor}), so the cleanup is done synchronously. That matters: a
     * START/END finish for this same tick was already deferred to the next tick by
     * {@code handleRegion}, so killing the session here means that deferred finish finds
     * no timer and cannot land the time. Only the teleport is deferred, for the same
     * one-tick reason the RESET region does.
     */
    private void resetLagViolation(Player player, String trackWS, String regionType) {
        UUID uuid = player.getUniqueId();
        this.plugin.getDebugManager().logTimeTrialSystem(
                "[LAG] " + player.getName() + " violacao em " + regionType + " — reset imediato");
        this.plugin.sendMessage(player, "race_checkpoint_missed", new String[]{"{expected}", regionType});
        player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0F, 1.0F);

        this.timerUtils.stopTimer(player, trackWS);
        this.timeTrialController.endSession(player);
        if (this.timingService != null) {
            this.timingService.abort(uuid, true);
        }
        if (this.plugin.getGhostManager() != null) {
            this.plugin.getGhostManager().cancelRecording(player);
            this.plugin.getGhostManager().stopReplay(player);
        }
        this.teleportToTrackSpawn(player, trackWS);
    }

    /** Sends the player back to the track spawn with a fresh boat, as the RESET region does. */
    private void teleportToTrackSpawn(Player player, String trackWS) {
        TrackIntegrationManager trackManager = this.plugin.getTrackIntegrationManager();
        Location targetLoc = trackManager == null ? null : trackManager.getTrackSpawn(trackWS);
        if (targetLoc == null) {
            return;
        }
        this.plugin.getAPI().recoverPlayerBoatState(player);
        SchedulerHelper.runTaskLater(this.plugin, () -> {
            if (!player.isOnline()) {
                return;
            }
            // Boat is spawned only after the teleport completes and at the destination,
            // otherwise the player mounts it inside the reset region and the teleport
            // fails (player inside vehicle) and loops.
            SchedulerHelper.teleportAsync(player, targetLoc).thenAccept(success -> {
                if (Boolean.TRUE.equals(success) && player.isOnline()) {
                    player.playSound(targetLoc, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0F, 1.0F);
                    // TT/aberto spawna sem colisão; corrida mantém o modo do heat ativo.
                    this.plugin.getAPI().spawnBoatAt(
                        player,
                        targetLoc,
                        false,
                        false,
                        false,
                        this.plugin.getRaceEventManager() != null &&
                            this.plugin.getRaceEventManager().isBoatCollidableForPlayer(player.getUniqueId())
                    );
                    // The new boat loses the OpenBoatUtils track config, so reapply it.
                    if (this.plugin.getPacketSender() != null) {
                        this.plugin.getPacketSender().applyBoatUtilsToPlayer(player, trackWS);
                    }
                }
            });
        }, 1L);
    }

    private void handleRaceLapCrossing(Player player, Driver driver, Heats heat, Location from, Location to, DatabaseManager.RegionData regionData) {
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long lastCross = this.lastStartEndCross.get(uuid);
        if (lastCross == null || now - lastCross >= 2000L) {
            this.lastStartEndCross.put(uuid, now);
            if (!driver.isFinished() && !driver.isDnf()) {
                String trackNameWS = heat.getTrackNameWS();
                boolean hasLagStart = this.plugin.getTrackIntegrationManager().hasLagStartRegion(trackNameWS);
                boolean hasLagEnd = this.plugin.getTrackIntegrationManager().hasLagEndRegion(trackNameWS);
                if (hasLagStart && !driver.hasPassedLagStart()) {
                    this.plugin.getDebugManager().logRaceSystem(String.format("§c[LAP BLOCKED] %s tentou completar volta sem passar LAGSTART", player.getName()));
                    this.plugin.sendMessage(player, "race_checkpoint_missed", new String[]{"{expected}", "LAGSTART"});
                    return;
                }
                if (hasLagEnd && !driver.hasPassedLagEnd()) {
                    this.plugin.getDebugManager().logRaceSystem(String.format("§c[LAP BLOCKED] %s tentou completar volta sem passar LAGEND", player.getName()));
                    this.plugin.sendMessage(player, "race_checkpoint_missed", new String[]{"{expected}", "LAGEND"});
                    return;
                }
                driver.setResetCount(0);
                this.plugin.getDebugManager().logRaceSystem(String.format("[RACE LAP] %s cruzou START/END - Delegando para lógica do Heat logic...", player.getName()));
                Location min = new Location(from.getWorld(), regionData.getMinX(), regionData.getMinY(), regionData.getMinZ());
                Location max = new Location(from.getWorld(), regionData.getMaxX(), regionData.getMaxY(), regionData.getMaxZ());
                RegionBox regionBox = new RegionBox(min, max);
                heat.passLap(driver, from, to, regionBox);
            }
        }
    }

    // --- INITIALIZATION METHODS THAT WERE MISSING ---
    private FRTask regionLoaderTask;
    private FRTask regionCheckerTask;

    private void startRegionLoader() {
        this.regionLoaderTask = SchedulerHelper.runAsyncTimer(this.plugin, () -> {
            List<DatabaseManager.RegionData> allRegions = database.getAllRegions();
            SchedulerHelper.runTask(plugin, () -> this.applyRegions(allRegions));
        }, 0L, 1200L);
    }


    private void startRegionChecker() {
        this.regionCheckerTask = SchedulerHelper.runTaskTimer(this.plugin, scheduledTask -> {
            if (regions.isEmpty()) return;

            for (Player player : Bukkit.getOnlinePlayers()) {
                SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                    if (!player.isOnline()) return;
                    if (player.getVehicle() instanceof Boat) {
                        this.checkPlayerRegions(player);
                    }
                });
            }
        }, 0L, 1L);
    }

    public void shutdown() {
        if (regionLoaderTask != null && !regionLoaderTask.isCancelled()) {
            regionLoaderTask.cancel();
            regionLoaderTask = null;
        }
        if (regionCheckerTask != null && !regionCheckerTask.isCancelled()) {
            regionCheckerTask.cancel();
            regionCheckerTask = null;
        }
    }

}

