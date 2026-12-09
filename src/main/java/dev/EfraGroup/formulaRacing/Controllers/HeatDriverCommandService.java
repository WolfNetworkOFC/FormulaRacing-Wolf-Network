package dev.EfraGroup.formulaRacing.Controllers;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Heat.HeatState;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.Heat.Heats;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.Round.Rounds;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

public class HeatDriverCommandService {
    private static final long LOCK_TIMEOUT_MS = 400L;
    private final FormulaRacing plugin;
    private final RaceEventManager eventManager;
    private final ConcurrentHashMap<String, ReentrantLock> roundLocks = new ConcurrentHashMap<>();

    public HeatDriverCommandService(FormulaRacing plugin) {
        this.plugin = plugin;
        this.eventManager = plugin.getRaceEventManager();
    }

    public CompletableFuture<DriverMutationResult> addDriver(Heats heat, UUID targetUuid, String targetName, Integer requestedPosition) {
        if (heat == null || targetUuid == null) {
            return CompletableFuture.completedFuture(DriverMutationResult.of(DriverMutationStatus.INVALID_CONTEXT));
        }

        return this.supplyAsync(() -> this.withRoundLock(heat, () -> this.addDriverLocked(heat, targetUuid, targetName, requestedPosition)));
    }

    public DriverMutationResult addDriverSync(Heats heat, UUID targetUuid, String targetName, Integer requestedPosition) {
        if (heat == null || targetUuid == null) {
            return DriverMutationResult.of(DriverMutationStatus.INVALID_CONTEXT);
        }

        return this.withRoundLock(heat, () -> this.addDriverLocked(heat, targetUuid, targetName, requestedPosition));
    }

    public CompletableFuture<DriverMutationResult> removeDriver(Heats heat, UUID targetUuid, String targetName) {
        if (heat == null || targetUuid == null) {
            return CompletableFuture.completedFuture(DriverMutationResult.of(DriverMutationStatus.INVALID_CONTEXT));
        }

        return this.supplyAsync(() -> this.withRoundLock(heat, () -> this.removeDriverLocked(heat, targetUuid, targetName)));
    }

    public DriverMutationResult removeDriverSync(Heats heat, UUID targetUuid, String targetName) {
        if (heat == null || targetUuid == null) {
            return DriverMutationResult.of(DriverMutationStatus.INVALID_CONTEXT);
        }

        return this.withRoundLock(heat, () -> this.removeDriverLocked(heat, targetUuid, targetName));
    }

    private DriverMutationResult addDriverLocked(Heats heat, UUID targetUuid, String targetName, Integer requestedPosition) {
        HeatState heatState = heat.getHeatState();
        boolean lateSessionJoin = heatState == HeatState.QUALIFYING || heatState == HeatState.PRACTICE;

        // TimingSystem parity: late joins are also allowed into a qualifying heat
        // that is already RACING (started), as long as we're still inside the
        // session time limit. (Our QUALIFYING/PRACTICE states already cover timed
        // sessions; this adds the RACING-qualifying case.)
        boolean lateQualifyingJoin = false;
        if (!lateSessionJoin && heatState == HeatState.RACING) {
            dev.EfraGroup.formulaRacing.Round.Rounds roundForType = heat.getRound();
            boolean isQualifyingRound = roundForType != null && (
                roundForType.getRoundType() == dev.EfraGroup.formulaRacing.Round.RoundType.QUALIFICATION
                || roundForType.getRoundType() == dev.EfraGroup.formulaRacing.Round.RoundType.SPRINT_QUALIFICATION
            );
            if (isQualifyingRound && heat.getStartTime() != null) {
                lateQualifyingJoin = true;
            }
        }
        boolean anyLateJoin = lateSessionJoin || lateQualifyingJoin;

        if (!this.isEditable(heatState) && !anyLateJoin) {
            return DriverMutationResult.of(DriverMutationStatus.INVALID_HEAT_STATE);
        }

        // Late joins into a qualifying or practice session that is already running (parity
        // with TimingSystem's mid-qualifying add): the driver has to be online and the
        // session still has to have time left on the clock.
        if (anyLateJoin) {
            if (heat.getTimeLimit() != null && heat.getTimeLimit() > 0 && heat.getSessionTimeRemaining() <= 0L) {
                return DriverMutationResult.of(DriverMutationStatus.SESSION_ENDED);
            }
            if (Bukkit.getPlayer(targetUuid) == null) {
                return DriverMutationResult.of(DriverMutationStatus.NOT_ONLINE);
            }
        }

        if (heat.getDrivers().containsKey(targetUuid)) {
            return DriverMutationResult.of(DriverMutationStatus.ALREADY_IN_HEAT);
        }

        Rounds round = heat.getRound();
        if (round != null) {
            for (Heats siblingHeat : round.getHeats().values()) {
                if (siblingHeat != heat && siblingHeat.getDrivers().containsKey(targetUuid)) {
                    return DriverMutationResult.of(DriverMutationStatus.ALREADY_IN_ROUND);
                }
            }
        }

        int currentSize = heat.getDrivers().size();
        int maxDrivers = heat.getMaxDriversLimit(); // Usa o método que trata null corretamente
        if (maxDrivers > 0 && currentSize >= maxDrivers) {
            return DriverMutationResult.of(DriverMutationStatus.HEAT_FULL);
        }

        int insertPosition = requestedPosition == null ? currentSize + 1 : requestedPosition;
        if (insertPosition < 1 || insertPosition > currentSize + 1) {
            return DriverMutationResult.of(DriverMutationStatus.INVALID_POSITION);
        }

        boolean persisted = this.eventManager.getDatabaseManager().addDriverToHeatWithShiftSync(targetUuid, heat.getId(), insertPosition);
        if (!persisted) {
            return DriverMutationResult.of(DriverMutationStatus.PERSISTENCE_ERROR);
        }

        if (anyLateJoin) {
            // A full sync would rebuild every Driver from the database and wipe the live
            // session state (laps, times, checkpoints) of the drivers already running.
            if (!this.registerLateSessionDriver(heat, targetUuid, insertPosition)) {
                return DriverMutationResult.of(DriverMutationStatus.SYNC_ERROR);
            }
            // Heats#handleLateJoin takes over from here: a late session join is sent to the
            // track spawn (with scoreboard/actionbar/hotbar and boat utils) instead of the grid.
            return DriverMutationResult.success(insertPosition, targetName);
        }

        if (!this.syncHeatDriversFromDatabase(heat)) {
            return DriverMutationResult.of(DriverMutationStatus.SYNC_ERROR);
        }

        // Teleport the newly added player to the grid
        Player onlinePlayer = Bukkit.getPlayer(targetUuid);
        if (onlinePlayer != null && onlinePlayer.isOnline()) {
            final Heats finalHeat = heat;
            final int finalPosition = insertPosition;
            SchedulerHelper.runTaskFor(plugin, onlinePlayer, () -> {
                // Get the grid location for the player's position
                List<org.bukkit.Location> gridPositions = finalHeat.getGridManager().getGridPositions();
                if (gridPositions != null && !gridPositions.isEmpty()) {
                    int gridIndex = Math.max(0, finalPosition - 1);
                    if (gridIndex < gridPositions.size()) {
                        org.bukkit.Location gridLoc = gridPositions.get(gridIndex);
                        SchedulerHelper.teleportAsync(onlinePlayer, gridLoc).thenRun(() -> {
                            this.plugin.getRaceScoreboardManager().addPlayer(onlinePlayer, finalHeat);
                            this.plugin.getRaceActionBarManager().addPlayer(onlinePlayer, finalHeat);
                            this.plugin.getHotbarController().giveHeatHotbar(onlinePlayer, finalHeat);
                        });
                    }
                }
            });
        }

        return DriverMutationResult.success(insertPosition, targetName);
    }

    private DriverMutationResult removeDriverLocked(Heats heat, UUID targetUuid, String targetName) {
        if (!this.isEditable(heat.getHeatState())) {
            return DriverMutationResult.of(DriverMutationStatus.INVALID_HEAT_STATE);
        }

        if (!heat.getDrivers().containsKey(targetUuid)) {
            return DriverMutationResult.of(DriverMutationStatus.NOT_IN_HEAT);
        }

        boolean persisted = this.eventManager.getDatabaseManager().removeDriverFromHeatWithShiftSync(targetUuid, heat.getId());
        if (!persisted) {
            return DriverMutationResult.of(DriverMutationStatus.PERSISTENCE_ERROR);
        }

        if (!this.syncHeatDriversFromDatabase(heat)) {
            return DriverMutationResult.of(DriverMutationStatus.SYNC_ERROR);
        }

        return DriverMutationResult.success(-1, targetName);
    }

    private boolean syncHeatDriversFromDatabase(Heats heat) {
        try {
            List<Driver> persisted = this.eventManager.getDatabaseManager().loadDriversByHeatId(heat.getId());
            persisted.sort(Comparator.comparingInt(Driver::getStartPosition));

            Map<UUID, Driver> inMemory = heat.getDrivers();
            inMemory.clear();
            List<Driver> startGrid = heat.getStartPositions();
            startGrid.clear();

            int position = 1;
            for (Driver driver : persisted) {
                driver.setStartPosition(position);
                driver.setPosition(position);
                inMemory.put(driver.getUuid(), driver);
                startGrid.add(driver);
                position++;
            }

            heat.reorderGrid();
            return true;
        } catch (Exception exception) {
            this.plugin.getDebugManager().logDatabaseOperation("[HeatDriverCommandService] Falha ao sincronizar heat " + heat.getId() + ": " + exception.getMessage());
            return false;
        }
    }

    /**
     * Registers a late join into a running qualifying or practice session without rebuilding the
     * whole heat: mirrors the position shift applied by addDriverToHeatWithShiftSync in memory and
     * attaches only the new driver, preserving the live session state (laps, times, checkpoints)
     * of everyone else.
     */
    private boolean registerLateSessionDriver(Heats heat, UUID targetUuid, int insertPosition) {
        try {
            // Same predicate as the SQL shift: rows with position >= insertPosition move one up.
            for (Driver existing : heat.getDrivers().values()) {
                if (existing.getPosition() >= insertPosition) {
                    existing.setPosition(existing.getPosition() + 1);
                    existing.setStartPosition(existing.getStartPosition() + 1);
                }
            }

            Driver lateDriver = null;
            for (Driver persistedDriver : this.eventManager.getDatabaseManager().loadDriversByHeatId(heat.getId())) {
                if (persistedDriver.getUuid().equals(targetUuid)) {
                    lateDriver = persistedDriver;
                    break;
                }
            }
            if (lateDriver == null) {
                return false;
            }

            heat.addDriverDirect(lateDriver); // registers in the drivers map and in the driver lookup
            heat.reorderGrid();
            return true;
        } catch (Exception exception) {
            this.plugin.getDebugManager().logDatabaseOperation(
                "[HeatDriverCommandService] Falha ao registrar late join de sessão no heat " + heat.getId() + ": " + exception.getMessage()
            );
            return false;
        }
    }

    private DriverMutationResult withRoundLock(Heats heat, Supplier<DriverMutationResult> operation) {
        Rounds round = heat.getRound();
        if (round == null) {
            return DriverMutationResult.of(DriverMutationStatus.INVALID_CONTEXT);
        }

        String lockKey = "round:" + round.getId();
        ReentrantLock lock = this.roundLocks.computeIfAbsent(lockKey, unused -> new ReentrantLock());
        boolean acquired = false;

        try {
            acquired = lock.tryLock(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!acquired) {
                return DriverMutationResult.of(DriverMutationStatus.CONFLICT);
            }

            return operation.get();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            return DriverMutationResult.of(DriverMutationStatus.CONFLICT);
        } finally {
            if (acquired) {
                lock.unlock();
            }
            if (!lock.isLocked() && !lock.hasQueuedThreads()) {
                this.roundLocks.remove(lockKey, lock);
            }
        }
    }

    private boolean isEditable(HeatState heatState) {
        return heatState == HeatState.SETUP || heatState == HeatState.LOADED || heatState == HeatState.IDLE;
    }

    private <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        SchedulerHelper.runAsync(this.plugin, () -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable throwable) {
                future.completeExceptionally(throwable);
            }
        });
        return future;
    }

    public enum DriverMutationStatus {
        SUCCESS,
        INVALID_CONTEXT,
        INVALID_HEAT_STATE,
        ALREADY_IN_HEAT,
        ALREADY_IN_ROUND,
        HEAT_FULL,
        INVALID_POSITION,
        NOT_IN_HEAT,
        CONFLICT,
        PERSISTENCE_ERROR,
        SYNC_ERROR,
        NOT_ONLINE,
        SESSION_ENDED
    }

    public static final class DriverMutationResult {
        private final DriverMutationStatus status;
        private final int finalPosition;
        private final String targetName;

        private DriverMutationResult(DriverMutationStatus status, int finalPosition, String targetName) {
            this.status = status;
            this.finalPosition = finalPosition;
            this.targetName = targetName;
        }

        public static DriverMutationResult of(DriverMutationStatus status) {
            return new DriverMutationResult(status, -1, null);
        }

        public static DriverMutationResult success(int finalPosition, String targetName) {
            return new DriverMutationResult(DriverMutationStatus.SUCCESS, finalPosition, targetName);
        }

        public DriverMutationStatus getStatus() {
            return this.status;
        }

        public int getFinalPosition() {
            return this.finalPosition;
        }

        public String getTargetName() {
            return this.targetName;
        }
    }
}
