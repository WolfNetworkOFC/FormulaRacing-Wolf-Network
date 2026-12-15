package dev.EfraGroup.formulaRacing.Listener;

import dev.EfraGroup.formulaRacing.Controllers.RaceEventManager;
import dev.EfraGroup.formulaRacing.Controllers.TrackIntegrationManager;
import dev.EfraGroup.formulaRacing.Database.DatabaseManager;
import dev.EfraGroup.formulaRacing.Event.Driver.DriverPassCheckpointEvent;
import dev.EfraGroup.formulaRacing.Event.EventAnnouncements;
import dev.EfraGroup.formulaRacing.Event.Events;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Heat.HeatState;
import dev.EfraGroup.formulaRacing.Heat.Heats;
import dev.EfraGroup.formulaRacing.Heat.Lap;
import dev.EfraGroup.formulaRacing.Loneliness.DeltaGhostingController;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.Participant.DriverLookup;
import dev.EfraGroup.formulaRacing.Utils.CheckpointSkipRule;
import dev.EfraGroup.formulaRacing.Utils.RegionMathUtils;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.Utils.TitleHelper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.vehicle.VehicleMoveEvent;

public class RaceCheckpointListener implements Listener {

    private final FormulaRacing plugin;
    private final RaceEventManager raceEventManager;
    private final TrackIntegrationManager trackManager;
    private final DriverLookup driverLookup;

    public RaceCheckpointListener(FormulaRacing plugin) {
        this.plugin = plugin;
        this.raceEventManager = plugin.getRaceEventManager();
        this.trackManager = plugin.getTrackIntegrationManager();
        this.driverLookup = plugin.getDriverLookup();
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicleMove(VehicleMoveEvent event) {
        Vehicle vehicle = event.getVehicle();
        if (!vehicle.getPassengers().isEmpty()) {
            Object var4 = vehicle.getPassengers().get(0);
            if (var4 instanceof Player) {
                Player player = (Player) var4;
                UUID playerUUID = player.getUniqueId();
                Heats currentHeat = this.driverLookup.getHeat(playerUUID);
                Driver driver =
                    currentHeat != null
                        ? this.driverLookup.getDriver(playerUUID)
                        : null;

                if (currentHeat != null && driver != null) {
                    HeatState heatState = currentHeat.getHeatState();
                    if (
                        heatState != HeatState.RACING &&
                        heatState != HeatState.PRACTICE &&
                        heatState != HeatState.QUALIFYING
                    ) {
                        return;
                    }
                    if (!driver.isFinished()) {
                        String trackNameWS = currentHeat.getTrackNameWS();
                        if (trackNameWS != null) {
                            Map<
                                Integer,
                                List<DatabaseManager.RegionData>
                            > checkpointsById =
                                this.trackManager.getCheckpointsById(
                                    trackNameWS
                                );
                            if (!checkpointsById.isEmpty()) {
                                int totalCheckpoints =
                                    this.trackManager.getCheckpointCount(
                                        trackNameWS
                                    );
                                Location from = event.getFrom();
                                Location to = event.getTo();
                                if (from.getBlockX() == to.getBlockX() && from.getBlockZ() == to.getBlockZ()) {
                                    return;
                                }
                                if (
                                    this.trackManager.hasLagStartRegion(
                                        trackNameWS
                                    ) &&
                                    !driver.hasPassedLagStart()
                                ) {
                                    List<
                                        DatabaseManager.RegionData
                                    > lagStartRegions =
                                        this.trackManager.getTrackRegionsByType(
                                            trackNameWS,
                                            "LAGSTART"
                                        );
                                    for (DatabaseManager.RegionData lagStartRegion : lagStartRegions) {
                                        if (
                                            RegionMathUtils.intersectsRegion(
                                                from,
                                                to,
                                                lagStartRegion
                                            )
                                        ) {
                                            driver.setLagStartPassed(true);
                                            this.plugin.getDebugManager().logRaceSystem(
                                                "§a[LAG] " +
                                                    player.getName() +
                                                    " passou LAGSTART"
                                            );
                                            break;
                                        }
                                    }
                                }
                                if (
                                    this.trackManager.hasLagEndRegion(
                                        trackNameWS
                                    ) &&
                                    !driver.hasPassedLagEnd()
                                ) {
                                    List<
                                        DatabaseManager.RegionData
                                    > lagEndRegions =
                                        this.trackManager.getTrackRegionsByType(
                                            trackNameWS,
                                            "LAGEND"
                                        );
                                    for (DatabaseManager.RegionData lagEndRegion : lagEndRegions) {
                                        if (
                                            RegionMathUtils.intersectsRegion(
                                                from,
                                                to,
                                                lagEndRegion
                                            )
                                        ) {
                                            driver.setLagEndPassed(true);
                                            this.plugin.getDebugManager().logRaceSystem(
                                                "§a[LAG] " +
                                                    player.getName() +
                                                    " passou LAGEND"
                                            );
                                            break;
                                        }
                                    }
                                }
                                // Capture whether a lap was ALREADY in progress
                                // BEFORE any auto-init: the skip gate below must
                                // know if the lap actually started (crossed
                                // START/END). Auto-initialising first would make
                                // the gate permanently true (dead code) — that
                                // was the "cross CP10 before timer starts ->
                                // reset to spawn" symptom.
                                boolean lapAlreadyStarted = driver.getCurrentLap() != null
                                    || driver.getCheckpointsReached() > 0;
                                if (driver.getCurrentLap() == null) {
                                    // Don't lose the checkpoint just because the first
                                    // START/END crossing hasn't initialised the lap yet
                                    // (player spawned past the line, fast start, etc.).
                                    // Initialise the lap now and keep detecting.
                                    driver.newLap();
                                    this.plugin.getDebugManager().logRaceSystem(
                                        "§e[CHECKPOINT] " + player.getName() + " currentLap was null - auto-initialised lap for checkpoint detection"
                                    );
                                }
                                int checkpointsReached =
                                    driver.getCheckpointsReached();
                                // Checkpoint ids can have GAPS (deleted/re-created
                                // checkpoints): map the lap ordinal to the REAL id
                                // of the next expected checkpoint. Assuming
                                // id == checkpointsReached (+1) breaks tracks
                                // whose ids are e.g. 1,3 — the 2nd checkpoint was
                                // then flagged as "skipped".
                                List<Integer> orderedCheckpointIds =
                                    this.trackManager.getOrderedCheckpointIds(
                                        trackNameWS
                                    );
                                Integer expectedCheckpointId =
                                    checkpointsReached < orderedCheckpointIds.size()
                                        ? orderedCheckpointIds.get(checkpointsReached)
                                        : null;

                                List<
                                    DatabaseManager.RegionData
                                > expectedRegions = new ArrayList<>();
                                if (expectedCheckpointId != null) {
                                    List<
                                        DatabaseManager.RegionData
                                    > expectedRegionsForId = checkpointsById.get(
                                        expectedCheckpointId
                                    );
                                    if (expectedRegionsForId != null) {
                                        expectedRegions.addAll(
                                            expectedRegionsForId
                                        );
                                    }
                                }

                                for (DatabaseManager.RegionData expectedRegion : expectedRegions) {
                                    if (
                                        RegionMathUtils.isEnteringRegion(
                                            from,
                                            to,
                                            expectedRegion
                                        )
                                    ) {
                                        int matchedCheckpointId =
                                            expectedRegion.getId();
                                        this.handleCheckpointReached(
                                            driver,
                                            currentHeat,
                                            matchedCheckpointId,
                                            totalCheckpoints,
                                            player,
                                            from,
                                            to,
                                            expectedRegion
                                        );
                                        return;
                                    }
                                }

                                // Skip-reset only applies to a lap that actually STARTED
                                // (crossed START/END). Before that, crossing a future
                                // checkpoint (spawn past the line, sighting lap, grid
                                // roll-out) must not reset the player. The old code
                                // ran the skip loop unconditionally, so any future-CP
                                // touch before the timer started teleported the player
                                // back to spawn. Gate on "lap in progress" — either a
                                // currentLap exists from the crossing flow, or the
                                // driver already reached >=1 checkpoint this lap.
                                if (!lapAlreadyStarted) {
                                    return;
                                }
                                // Re-crossing a checkpoint that was ALREADY
                                // passed this lap is free — driving back over
                                // the line is legal. Only a checkpoint AHEAD of
                                // the expected one counts as a skip. Without
                                // this, wide checkpoint regions re-trigger on
                                // every Y-axis bob, which used to be masked by a
                                // 2s cooldown that also swallowed real skips.
                                // See CheckpointSkipRule.
                                for (Map.Entry<
                                    Integer,
                                    List<DatabaseManager.RegionData>
                                > entry : checkpointsById.entrySet()) {
                                    int checkpointId = entry.getKey();
                                    if (
                                        !CheckpointSkipRule.isSkip(
                                            checkpointId,
                                            checkpointsReached,
                                            orderedCheckpointIds,
                                            expectedCheckpointId
                                        )
                                    ) {
                                        continue;
                                    }

                                    List<
                                        DatabaseManager.RegionData
                                    > skipRegions = entry.getValue();
                                    if (skipRegions == null) continue;

                                    for (DatabaseManager.RegionData skipRegion : skipRegions) {
                                        if (
                                            RegionMathUtils.isEnteringRegion(
                                                from,
                                                to,
                                                skipRegion
                                            )
                                        ) {
                                            this.handleCheckpointSkipped(
                                                driver,
                                                currentHeat,
                                                player,
                                                checkpointId,
                                                expectedCheckpointId
                                            );
                                            return;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private void handleCheckpointReached(
        Driver driver,
        Heats heat,
        int checkpointId,
        int totalCheckpoints,
        Player player,
        Location from,
        Location to,
        DatabaseManager.RegionData checkpointRegion
    ) {
        double proportion = RegionMathUtils.calculateRegionEntryProportion(
            from,
            to,
            checkpointRegion
        );
        long tickDurationMs = 50L;
        long adjustmentMs = (long) (((double) 1.0F - proportion) *
            (double) tickDurationMs);
        long preciseTimeMs = System.currentTimeMillis() - adjustmentMs;
        driver.incrementCheckpoint();
        this.plugin.getDebugManager().logRaceSystem(
            String.format(
                "§a[CHECKPOINT] %s passou por CP%d - Progresso: %d/%d (heatState=%s)",
                player.getName(),
                checkpointId,
                driver.getCheckpointsReached(),
                totalCheckpoints,
                heat.getHeatState()
            )
        );
        DriverPassCheckpointEvent event = new DriverPassCheckpointEvent(
            driver,
            heat,
            checkpointId,
            totalCheckpoints,
            checkpointRegion,
            from.clone(),
            to.clone(),
            preciseTimeMs
        );
        Bukkit.getPluginManager().callEvent(event);
        this.updateDelta(driver, player);
        heat.updateLivePositions();
        DeltaGhostingController.checkDeltas(this.plugin, heat, driver);
    }

    private void handleCheckpointSkipped(
        Driver driver,
        Heats heat,
        Player player,
        int detectedCheckpointId,
        int expectedCheckpointId
    ) {
        this.plugin.getDebugManager().logRaceSystem(
            String.format(
                "§c[CHECKPOINT SKIP] %s skipped CP%d (expected CP%d, reached=%d, orderedIds=%s) - Resetting",
                player.getName(),
                detectedCheckpointId,
                expectedCheckpointId,
                driver.getCheckpointsReached(),
                this.trackManager.getOrderedCheckpointIds(heat.getTrackNameWS())
            )
        );
        driver.resetLagFlags();
        if (
            this.trackManager.getNoResetOnFutureCheckpoint(
                heat.getTrackNameWS()
            )
        ) {
            this.plugin.sendMessage(
                player,
                "race_checkpoint_missed",
                new String[] {
                    "{expected}",
                    String.valueOf(expectedCheckpointId),
                }
            );
            return;
        }
        Map<Integer, List<DatabaseManager.RegionData>> checkpointsById =
            this.trackManager.getCheckpointsById(heat.getTrackNameWS());
        // Teleport target: the LAST PASSED checkpoint (by ordinal → real id),
        // or the track spawn when nothing was passed yet this lap. The old
        // "expectedCheckpointId - 1" math assumed sequential ids and could
        // teleport to a non-existent checkpoint.
        List<Integer> orderedIds = this.trackManager.getOrderedCheckpointIds(heat.getTrackNameWS());
        int passed = driver.getCheckpointsReached();
        Location targetLoc;
        if (passed <= 0) {
            targetLoc = this.trackManager.getTrackSpawn(heat.getTrackNameWS());
            if (targetLoc != null) {
                targetLoc = new Location(
                    targetLoc.getWorld(),
                    targetLoc.getX(),
                    targetLoc.getY(),
                    targetLoc.getZ(),
                    player.getLocation().getYaw(),
                    player.getLocation().getPitch()
                );
            }
        } else {
            Integer lastPassedId = passed - 1 < orderedIds.size() ? orderedIds.get(passed - 1) : null;
            List<DatabaseManager.RegionData> targetRegions =
                lastPassedId != null ? checkpointsById.get(lastPassedId) : null;
            if (targetRegions != null && !targetRegions.isEmpty()) {
                DatabaseManager.RegionData cp = targetRegions.get(0);
                double tpX = (cp.getMinX() + cp.getMaxX()) / 2.0;
                double tpZ = (cp.getMinZ() + cp.getMaxZ()) / 2.0;
                org.bukkit.World world = Bukkit.getWorld(cp.getWorld());
                int safeY =
                    world != null
                        ? world.getHighestBlockYAt((int) tpX, (int) tpZ) + 2
                        : (int) Math.max(cp.getMinY(), cp.getMaxY());
                double tpY = safeY;
                targetLoc = new Location(
                    world,
                    tpX,
                    tpY,
                    tpZ,
                    player.getLocation().getYaw(),
                    player.getLocation().getPitch()
                );
            } else {
                targetLoc = this.trackManager.getTrackSpawn(
                    heat.getTrackNameWS()
                );
                if (targetLoc != null) {
                    targetLoc = new Location(
                        targetLoc.getWorld(),
                        targetLoc.getX(),
                        targetLoc.getY(),
                        targetLoc.getZ(),
                        player.getLocation().getYaw(),
                        player.getLocation().getPitch()
                    );
                }
            }
        }
        if (targetLoc == null) {
            return;
        }
        final Location finalTargetLoc = targetLoc;
        final Player finalPlayer = player;
        SchedulerHelper.runTaskFor(plugin, player, () -> {
            if (finalPlayer.isOnline()) {
                this.plugin.getAPI().recoverPlayerBoatState(finalPlayer);
                // Folia: teleportAsync é assíncrono — spawnar o barco na posição atual
                // antes do teleport concluir faria o jogador montar de novo e o teleport
                // falhar (player dentro de veículo). Spawnamos só após concluir, no destino.
                SchedulerHelper.teleportAsync(finalPlayer, finalTargetLoc).thenAccept(success -> {
                    if (Boolean.TRUE.equals(success) && finalPlayer.isOnline()) {
                        finalPlayer.playSound(finalTargetLoc, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0F, 1.0F);
                        // Checkpoint perdido: mantém o modo de colisão do heat ativo para o
                        // piloto não continuar a corrida como fantasma (sem colisão).
                        this.plugin.getAPI().spawnBoatAt(
                            finalPlayer,
                            finalTargetLoc,
                            false,
                            false,
                            false,
                            this.plugin.getRaceEventManager() != null &&
                                this.plugin.getRaceEventManager().isBoatCollidableForPlayer(finalPlayer.getUniqueId())
                        );
                    }
                });
            }
        }, 1L);
        this.plugin.sendMessage(
            player,
            "race_checkpoint_missed",
            new String[] { "{expected}", String.valueOf(expectedCheckpointId) }
        );
    }

    private void updateDelta(Driver driver, Player player) {
        Map<Integer, Long> bestCheckpoints = driver.getBestLapCheckpointTimes();
        if (bestCheckpoints != null && !bestCheckpoints.isEmpty()) {
            Lap currentLap = driver.getCurrentLap();
            if (currentLap != null) {
                int lastCheckpointId = driver.getCheckpointsReached();
                if (lastCheckpointId > 0) {
                    if (
                        lastCheckpointId !=
                        driver.getLastProcessedCheckpointId()
                    ) {
                        driver.setLastProcessedCheckpointId(lastCheckpointId);
                        if (!bestCheckpoints.containsKey(lastCheckpointId)) {
                            driver.setCachedDelta("");
                        } else {
                            Long currentTime =
                                currentLap.getRelativeCheckpointTime(
                                    lastCheckpointId
                                );
                            Long bestTime = (Long) bestCheckpoints.get(
                                lastCheckpointId
                            );
                            if (currentTime != null && bestTime != null) {
                                double deltaSeconds =
                                    (double) (currentTime - bestTime) /
                                    (double) 1000.0F;
                                String deltaStr;
                                if (Math.abs(deltaSeconds) < 0.001) {
                                    deltaStr = " §e±0.000";
                                } else if (deltaSeconds < (double) 0.0F) {
                                    deltaStr = String.format(
                                        " §a%.3f",
                                        deltaSeconds
                                    );
                                } else {
                                    deltaStr = String.format(
                                        " §c+%.3f",
                                        deltaSeconds
                                    );
                                }

                                driver.setCachedDelta(deltaStr);
                            }
                        }
                    }
                }
            }
        } else {
            driver.setCachedDelta("");
        }
    }

    public void handleLapCompleted(Driver driver, Heats heat, Player player) {
        String driverName = player != null ? player.getName() : "AI:" + driver.getCustomName();
        Lap currentLap = driver.getCurrentLap();
        if (currentLap == null) {
            this.plugin.getDebugManager().logRaceSystem(
                    "§c[LAP ERROR] " +
                        driverName +
                        " completed lap but currentLap is null!"
            );
        } else if (driver.getLaps().isEmpty()) {
            this.plugin.getDebugManager().logRaceSystem(
                    "§c[LAP ERROR] " +
                        driverName +
                        " completed lap but laps list is empty!"
            );
        } else {
            Lap completedLap = (Lap) driver
                .getLaps()
                .get(driver.getLaps().size() - 1);
            if (heat.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .createLap(
                        driver.getUuid(),
                        heat.getId(),
                        heat.getTrackNameWS(),
                        completedLap.getStartTime(),
                        completedLap.getLapEnd(),
                        completedLap.isPitted()
                    );
            }

            // AI drivers have no Player to message/announce to, but lap STATE
            // progression (finish check, newLap) must still run — returning
            // here froze AI drivers on the same Lap object forever (re-adding
            // it to laps every crossing, never finishing by lap count).
            // Only the player-facing messaging below is skipped for AI.
            if (player != null) {
                this.checkFastestLap(driver, completedLap, heat, player);
            }
            String lapTime = this.formatTime(completedLap.getLapTime());
            int lapNumber = driver.getLapCount();
            String deltaStr = "";
            Lap personalBest = driver.getFastestLap();
            long comparisonTime = -1L;
            if (personalBest != null && personalBest.equals(completedLap)) {
                comparisonTime = driver
                    .getLaps()
                    .stream()
                    .filter(l -> l != completedLap && l.getLapEnd() > 0L)
                    .mapToLong(Lap::getLapTime)
                    .min()
                    .orElse(-1L);
            } else if (personalBest != null) {
                comparisonTime = personalBest.getLapTime();
            }

            if (comparisonTime > 0L) {
                long diff = completedLap.getLapTime() - comparisonTime;
                double diffSeconds = (double) diff / (double) 1000.0F;
                if (diffSeconds < (double) 0.0F) {
                    deltaStr = String.format("-%.3fs", Math.abs(diffSeconds));
                } else {
                    deltaStr = String.format("+%.3fs", diffSeconds);
                }
            }

            EventAnnouncements announcements =
                heat.getRound() != null && heat.getRound().getEvent() != null
                    ? heat.getRound().getEvent().getAnnouncements()
                    : this.plugin.getEventAnnouncements();
            announcements.broadcastLapTime(heat, driver, lapTime, deltaStr);
            if (
                heat.getHeatState() == HeatState.QUALIFYING ||
                heat.getHeatState() == HeatState.PRACTICE
            ) {
                boolean timeExpired = heat.getSessionTimeRemaining() <= 0L;
                boolean lapsComplete =
                    heat.getTotalLaps() != null &&
                    heat.getTotalLaps() > 0 &&
                    driver.getLapCount() >= heat.getTotalLaps();
                if (timeExpired || lapsComplete) {
                    if (player != null) {
                        if (timeExpired) {
                            this.plugin.sendMessage(
                                player,
                                "race_session_ended",
                                new String[0]
                            );
                        } else {
                            this.plugin.sendMessage(
                                player,
                                "race_laps_complete",
                                new String[0]
                            );
                        }
                    }

                    this.handleDriverFinished(driver, heat, player);
                    return;
                }
            }

            if (heat.getHeatState() == HeatState.RACING) {
                // Timed/endurance heats: NEVER finish by lap count — the clock +
                // leader-started final lap (Heats.handleEnduranceFinalLap) decide.
                // Laps/checkpoints/fastest-lap/delta above still run normally so
                // distance covered (the endurance essence) is fully tracked.
                boolean timedHeat = heat.getHeatConfig() != null
                    && heat.getHeatConfig().isTimeBased();
                int completedLaps = driver.getLaps().size();
                int totalLaps =
                    heat.getTotalLaps() != null ? heat.getTotalLaps() : 0;
                if (!timedHeat && totalLaps > 0 && completedLaps >= totalLaps) {
                    this.handleDriverFinished(driver, heat, player);
                    return;
                }
            }

            driver.newLap();
            if (
                player != null &&
                heat.getHeatState() == HeatState.RACING &&
                heat.getTotalPits() > 0
            ) {
                int pitsRemaining = heat.getTotalPits() - driver.getPitstops();
                if (pitsRemaining > 0) {
                    this.plugin.sendMessage(
                        player,
                        "race_pitstops_remaining",
                        new String[] {
                            "{count}",
                            String.valueOf(pitsRemaining),
                        }
                    );
                } else {
                    this.plugin.sendMessage(
                        player,
                        "race_pitstops_complete",
                        new String[0]
                    );
                }
            }

            this.plugin.getDebugManager().logRaceSystem(
                String.format(
                    "§a[LAP] %s completed lap %d in %s (laps.size=%d, heatState=%s)",
                    driverName,
                    lapNumber,
                    lapTime,
                    driver.getLaps().size(),
                    heat.getHeatState()
                )
            );
        }
    }

    private void checkFastestLap(
        Driver driver,
        Lap lap,
        Heats heat,
        Player player
    ) {
        Lap personalBest = driver.getFastestLap();
        if (
            personalBest != null &&
            lap.getLapTime() <= personalBest.getLapTime()
        ) {
            driver.setBestLapCheckpointTimes(lap.getRelativeCheckpointTimes());
            this.plugin.getDebugManager().logRaceSystem(
                player.getName() +
                    " atualizou checkpoints do PB para sistema de delta"
            );
        }

        UUID currentFastest = heat.getFastestLapUUID();
        EventAnnouncements announcements =
            heat.getRound() != null && heat.getRound().getEvent() != null
                ? heat.getRound().getEvent().getAnnouncements()
                : this.plugin.getEventAnnouncements();
        if (currentFastest == null) {
            heat.setFastestLapUUID(driver.getUuid());
            announcements.broadcastFastestLap(
                heat,
                driver,
                this.formatTime(lap.getLapTime())
            );
            if (heat.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateHeatFastestLap(heat.getId(), driver.getUuid());
            }
        } else {
            Driver fastestDriver = heat.getDriver(currentFastest);
            if (fastestDriver != null) {
                if (currentFastest.equals(driver.getUuid())) {
                    long secondBestTime = driver
                        .getLaps()
                        .stream()
                        .filter(l -> l != lap && l.getLapEnd() > 0L)
                        .mapToLong(Lap::getLapTime)
                        .min()
                        .orElse(Long.MAX_VALUE);
                    if (lap.getLapTime() < secondBestTime) {
                        announcements.broadcastFastestLap(
                            heat,
                            driver,
                            this.formatTime(lap.getLapTime())
                        );
                        if (heat.getId() > 0) {
                            this.plugin.getRaceEventManager()
                                .getDatabaseManager()
                                .updateHeatFastestLap(
                                    heat.getId(),
                                    driver.getUuid()
                                );
                        }
                    }
                } else {
                    Lap fastestLap = fastestDriver.getFastestLap();
                    if (fastestLap != null) {
                        if (lap.getLapTime() < fastestLap.getLapTime()) {
                            heat.setFastestLapUUID(driver.getUuid());
                            announcements.broadcastFastestLap(
                                heat,
                                driver,
                                this.formatTime(lap.getLapTime())
                            );
                            if (heat.getId() > 0) {
                                this.plugin.getRaceEventManager()
                                    .getDatabaseManager()
                                    .updateHeatFastestLap(
                                        heat.getId(),
                                        driver.getUuid()
                                    );
                            }
                        }
                    }
                }
            }
        }
    }

    private void handleDriverFinished(
        Driver driver,
        Heats heat,
        Player player
    ) {
        // player is null for AI-driven cars (RaceSession passes null). Every
        // player.* use below must be guarded — an unguarded getName()/isOnline()
        // NPE'd the finish of every AI driver, leaving the heat uncompletable.
        String driverName = player != null ? player.getName() : "AI:" + driver.getCustomName();
        long finishTime =
            driver.getCurrentLap() != null &&
            driver.getCurrentLap().getLapEnd() > 0L
                ? driver.getCurrentLap().getLapEnd()
                : System.currentTimeMillis();
        HeatState sessionState = heat.getHeatState();
        if (player != null && this.plugin.getPTP() != null) {
            this.plugin.getPTP().disablePTP(player, driver);
        } else {
            driver.setPtpActive(false);
            driver.setPtpEnergy((double) 0.0F);
        }

        String trackNameWS = heat.getTrackNameWS();
        if (
            this.trackManager.hasLagStartRegion(trackNameWS) &&
            !driver.hasPassedLagStart()
        ) {
            this.plugin.getDebugManager().logRaceSystem(
                "§c[LAG] " +
                    driverName +
                    " tentou finish sem passar LAGSTART - DNF"
            );
            driver.setDnf(true);
            driver.setFinished(false);
            driver.setEndTime(finishTime);
            EventAnnouncements announcements =
                heat.getRound() != null && heat.getRound().getEvent() != null
                    ? heat.getRound().getEvent().getAnnouncements()
                    : this.plugin.getEventAnnouncements();
            announcements.broadcastDNF(
                heat,
                driver,
                "Lag detection: LAGSTART not passed"
            );
            if (heat.getId() > 0 && driver.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateDriverTimes(
                        driver.getId(),
                        Instant.ofEpochMilli(driver.getStartTime()),
                        Instant.ofEpochMilli(finishTime)
                    );
            }
            if (player != null && player.isOnline()) {
                this.plugin.getRaceActionBarManager().removePlayer(player);
            }
            this.checkAllFinished(heat);
            return;
        }
        if (
            this.trackManager.hasLagEndRegion(trackNameWS) &&
            !driver.hasPassedLagEnd()
        ) {
            this.plugin.getDebugManager().logRaceSystem(
                "§c[LAG] " +
                    driverName +
                    " tentou finish sem passar LAGEND - DNF"
            );
            driver.setDnf(true);
            driver.setFinished(false);
            driver.setEndTime(finishTime);
            EventAnnouncements announcements =
                heat.getRound() != null && heat.getRound().getEvent() != null
                    ? heat.getRound().getEvent().getAnnouncements()
                    : this.plugin.getEventAnnouncements();
            announcements.broadcastDNF(
                heat,
                driver,
                "Lag detection: LAGEND not passed"
            );
            if (heat.getId() > 0 && driver.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateDriverTimes(
                        driver.getId(),
                        Instant.ofEpochMilli(driver.getStartTime()),
                        Instant.ofEpochMilli(finishTime)
                    );
            }
            if (player != null && player.isOnline()) {
                this.plugin.getRaceActionBarManager().removePlayer(player);
            }
            this.checkAllFinished(heat);
            return;
        }

        driver.setEndTime(finishTime);
        if (
            heat.getTotalPits() > 0 &&
            driver.getPitstops() < heat.getTotalPits()
        ) {
            driver.setDnf(true);
            driver.setFinished(false);
            EventAnnouncements announcements =
                heat.getRound() != null && heat.getRound().getEvent() != null
                    ? heat.getRound().getEvent().getAnnouncements()
                    : this.plugin.getEventAnnouncements();
            int var10000 = driver.getPitstops();
            String dnfReason =
                "Pit stops: " + var10000 + "/" + heat.getTotalPits();
            announcements.broadcastDNF(heat, driver, dnfReason);
            if (heat.getId() > 0 && driver.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateDriverTimes(
                        driver.getId(),
                        Instant.ofEpochMilli(driver.getStartTime()),
                        Instant.ofEpochMilli(finishTime)
                    );
            }

            if (player != null && player.isOnline()) {
                this.plugin.getRaceActionBarManager().removePlayer(player);
            }
            this.checkAllFinished(heat);
        } else {
            int position =
                (int) heat
                    .getDrivers()
                    .values()
                    .stream()
                    .filter(Driver::isFinished)
                    .filter(d -> !d.isDnf())
                    .count() +
                1;
            driver.setFinished(true);
            driver.setPosition(position);
            EventAnnouncements announcements =
                heat.getRound() != null && heat.getRound().getEvent() != null
                    ? heat.getRound().getEvent().getAnnouncements()
                    : this.plugin.getEventAnnouncements();
            announcements.broadcastFinish(
                heat,
                driver,
                this.formatTime(driver.getTotalTime())
            );
            if (heat.getId() > 0 && driver.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateDriverTimes(
                        driver.getId(),
                        Instant.ofEpochMilli(driver.getStartTime()),
                        Instant.ofEpochMilli(driver.getEndTime())
                    );
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateDriverPosition(driver.getId(), position);
            }

            if (player != null && player.isOnline()) {
                this.plugin.getRaceActionBarManager().removePlayer(player);
            }

            if (player != null && sessionState == HeatState.RACING) {
                // teleportToSpectatorArea ejects the player from the boat BEFORE
                // teleporting (Bukkit silently no-ops a teleport while the player
                // is inside a vehicle, which is why finish teleports silently failed).
                boolean teleported = this.teleportToSpectatorArea(player, heat);
                // Team heats: when the finishing driver's team wins the finish
                // teleport, pull EVERY online teammate to the same spot too
                // (reserves are spectating the event by then).
                if (teleported) {
                    this.teleportTeamToFinishArea(heat, player.getUniqueId());
                }
                // Only delete the boat when the player was actually teleported to a
                // podium/finish location. If no podium is configured, the player
                // stays on the boat and can exit voluntarily when ready.
                if (teleported) {
                    this.plugin.getAPI().recoverPlayerBoatState(player);
                }
                // Não reseta o OpenBoatUtils aqui: o jogador terminou a corrida e
                // deve manter o modo OBU ativo. Qualquer entrada em pista (tt, race,
                // grid) reaplica a config correta antes de iniciar, então não há
                // risco de física errada nas próximas corridas.
                if (this.plugin.getPacketSender() != null) {
                    boolean dbLonely = this.plugin.getDatabaseManager().getLonelyModePlayer(player.getUniqueId());
                    this.plugin.getLonelyController().setLonelyMode(player, dbLonely);
                }
                // Hide the finished player from active racers in the same heat
                this.plugin.getLonelyController().onDriverFinished(heat, player);
            }

            this.checkAllFinished(heat);
        }
    }

    private void checkAllFinished(Heats heat) {
        for (Driver driver : heat.getDrivers().values()) {
            if (!driver.isFinished() && !driver.isDnf()) {
                Player player = this.plugin.getServer().getPlayer(
                    driver.getUuid()
                );
                if (player == null || !player.isOnline()) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "Driver " +
                            String.valueOf(driver.getUuid()) +
                            " is offline - marking as DNF"
                    );
                    driver.setDnf(true);
                    driver.setPtpActive(false);
                    driver.setPtpEnergy((double) 0.0F);
                    Events event =
                        heat.getRound() != null
                            ? heat.getRound().getEvent()
                            : null;
                    EventAnnouncements announcements =
                        event != null
                            ? event.getAnnouncements()
                            : this.plugin.getEventAnnouncements();
                    announcements.broadcastDNF(heat, driver, "Disconnected");
                }
            }
        }

        boolean allFinished = heat
            .getDrivers()
            .values()
            .stream()
            .allMatch(driverx -> driverx.isFinished() || driverx.isDnf());
        if (allFinished) {
            this.plugin.getDebugManager().logRaceSystem(
                "All drivers finished or were marked as DNF in Heat " +
                    heat.getId()
            );
            SchedulerHelper.runTaskLater(
                this.plugin,
                () -> {
                    heat.finishHeat();
                    Events event =
                        heat.getRound() != null
                            ? heat.getRound().getEvent()
                            : null;
                    EventAnnouncements announcements =
                        event != null
                            ? event.getAnnouncements()
                            : this.plugin.getEventAnnouncements();
                    announcements.broadcastHeatComplete(heat);
                },
                100L
            );
        }
    }

    private String getPlayerName(UUID uuid) {
        Player player = this.plugin.getServer().getPlayer(uuid);
        return player != null
            ? player.getName()
            : this.plugin.getServer().getOfflinePlayer(uuid).getName();
    }

    private boolean teleportToSpectatorArea(Player player, Heats heat) {
        String trackNameWS = heat.getTrackNameWS();
        if (trackNameWS != null) {
            DatabaseManager db = this.plugin.getDatabaseManager();
            Driver driver = heat.getDriver(player.getUniqueId());
            Location target = null;
            if (driver != null) {
                target = db.getTrackFinishPos(trackNameWS, driver.getPosition());
            }
            if (target == null) {
                target = db.getTrackFinishAll(trackNameWS);
            }
            if (target != null) {
                // Eject from the boat FIRST: teleporting a player who is inside a
                // vehicle silently fails (the vehicle keeps the player in place).
                // recoverPlayerBoatState removes the boat + dismounts the player.
                this.plugin.getAPI().recoverPlayerBoatState(player);
                SchedulerHelper.teleport(player, target);
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0F, 1.0F);
                if (driver != null) {
                    String title = "§6§l#" + driver.getPosition() + " PLACE!";
                    TitleHelper.sendThemedTitle(
                        player,
                        "&s&lRACE FINISHED",
                        title,
                        10,
                        80,
                        20
                    );
                }
                this.plugin.sendMessage(player, "race_teleport_stand", new String[0]);
                return true;
            }
        }
        return false;
    }

    /**
     * Team heats: when a team's active driver finishes and was teleported to the
     * finish area, pull every other online teammate (reserves spectating the
     * event) to the SAME spot, so the whole team celebrates together.
     */
    private void teleportTeamToFinishArea(Heats heat, UUID finisherUuid) {
        try {
            dev.EfraGroup.formulaRacing.Heat.TeamHeatEntry entry = heat.getTeamEntryByPlayer(finisherUuid);
            if (entry == null) return;
            if (this.plugin.getTeamManager() == null) return;
            dev.EfraGroup.formulaRacing.team.Team team =
                this.plugin.getTeamManager().getTeam(entry.getTeamId());
            if (team == null) return;
            String trackNameWS = heat.getTrackNameWS();
            if (trackNameWS == null) return;
            DatabaseManager db = this.plugin.getDatabaseManager();
            Driver finisher = heat.getDriver(finisherUuid);
            Location target = null;
            if (finisher != null) {
                target = db.getTrackFinishPos(trackNameWS, finisher.getPosition());
            }
            if (target == null) {
                target = db.getTrackFinishAll(trackNameWS);
            }
            if (target == null) return;
            final Location dest = target.clone();
            for (UUID member : team.getPlayers()) {
                if (member.equals(finisherUuid)) continue;
                Player mp = this.plugin.getServer().getPlayer(member);
                if (mp == null || !mp.isOnline()) continue;
                // Eject from boat first (a reserve could still be in a boat).
                this.plugin.getAPI().recoverPlayerBoatState(mp);
                SchedulerHelper.runTaskFor(this.plugin, mp, () -> {
                    SchedulerHelper.teleport(mp, dest);
                    mp.playSound(mp.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0F, 1.0F);
                });
            }
        } catch (Exception ignored) {
        }
    }

    private String formatTime(long timeMs) {
        long minutes = timeMs / 60000L;
        long seconds = (timeMs % 60000L) / 1000L;
        long millis = timeMs % 1000L;
        return minutes > 0L
            ? String.format("%d:%02d.%03d", minutes, seconds, millis)
            : String.format("%d.%03d", seconds, millis);
    }
}

