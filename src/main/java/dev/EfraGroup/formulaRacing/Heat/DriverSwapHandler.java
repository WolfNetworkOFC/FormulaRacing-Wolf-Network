package dev.EfraGroup.formulaRacing.Heat;

import dev.EfraGroup.formulaRacing.Event.DriverSwapEvent;
import dev.EfraGroup.formulaRacing.Event.Events;
import dev.EfraGroup.formulaRacing.Round.Rounds;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.team.TeamManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.util.Optional;
import java.util.UUID;

/**
 * Polished driver swap handler (parity with TimingSystem).
 * Supports right-click in-pit swaps and offline replacement (/heat swap).
 */
public class DriverSwapHandler {

    private static final double RESERVE_DISTANCE = 10.0;

    public enum SwapType {
        RIGHT_CLICK,
        OFFLINE_REPLACEMENT
    }

    /**
     * Right-click swap: clicker (reserve) takes over from currentDriver (active) in pit.
     */
    public static boolean handleRightClickSwap(Player clicker, Player target) {
        if (clicker == null || target == null) return false;
        if (clicker.equals(target)) return false;

        FormulaRacing plugin = FormulaRacing.getInstance();
        Heats heat = plugin.getDriverLookup().getHeat(target.getUniqueId());
        if (heat == null) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: heat null para target " + target.getName());
            return false;
        }
        // Serialize swaps per heat so two near-simultaneous clicks on the same
        // active driver can't both pass validation and double-transfer (100+
        // players in a crowded pit makes this a real race, not a corner case).
        TeamHeatEntry entryPeek = heat.getTeamEntryByPlayer(target.getUniqueId());
        Object lock = entryPeek != null ? entryPeek : heat;
        synchronized (lock) {
            return handleRightClickSwapLocked(clicker, target, plugin, heat);
        }
    }

    private static boolean handleRightClickSwapLocked(Player clicker, Player target, FormulaRacing plugin, Heats heat) {
        if (!heat.isBoatSwitchingEnabled()) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: boatSwitching desligado (heat " + heat.getId() + ")");
            return false;
        }
        if (!heat.getDriverSwap()) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: getDriverSwap false (heat " + heat.getId() + ")");
            return false;
        }
        if (heat.getHeatState() != HeatState.RACING) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: estado=" + heat.getHeatState() + " (esperado RACING)");
            return false;
        }

        TeamHeatEntry entry = heat.getTeamEntryByPlayer(target.getUniqueId());
        if (entry == null) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: sem TeamHeatEntry para " + target.getName() + " — você usou /heat add team?");
            return false;
        }
        if (!entry.getActiveDriverUUID().equals(target.getUniqueId())) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: " + target.getName() + " não é o piloto ativo (" + entry.getActiveDriverUUID() + ")");
            return false;
        }
        // clicker must be on same team
        if (!entry.isPlayerInTeam(clicker.getUniqueId())) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: " + clicker.getName() + " não está no time de " + target.getName());
            return false;
        }
        if (entry.hasSwappedThisLap()) {
            plugin.sendMessage(clicker, "driver_swap_already_swapped");
            return false;
        }

        Entity vehicle = target.getVehicle();
        if (vehicle == null || !(vehicle instanceof Boat)) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: " + target.getName() + " não está num barco (" + vehicle + ")");
            plugin.sendMessage(clicker, "driver_swap_not_in_boat");
            return false;
        }
        // pit gating: target must be inside the pit AREA (tracks only define
        // entry/area/exit — there is no per-driver PitBox). Accept any location
        // that is in a pit area OR in a pit box/start region.
        if (plugin.getPitStopManager().getPitBoxAt(vehicle.getLocation()) == null
                && plugin.getPitStopManager().getPitAreaAtLocation(vehicle.getLocation()) == null) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: barco fora do pit (" + vehicle.getLocation() + ")");
            plugin.sendMessage(clicker, "driver_swap_not_in_pit");
            return false;
        }

        Driver driver = heat.getDriver(target.getUniqueId());
        if (driver == null) return false;
        if (driver.isFinished() || driver.isDnf()) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] swap negado: " + target.getName() + " já terminou/DNF");
            return false;
        }
        int currentLap = driver.getLapCount();

        if (!plugin.getPitStopManager().isDriverEligibleForSwap(target.getUniqueId(), currentLap)) {
            plugin.sendMessage(clicker, "driver_swap_already_swapped");
            return false;
        }
        // NOTE: isPitStopCompleted gate removed — tracks only define entry/area/exit
        // (no minigame/start), so "completed" never becomes true and blocked every swap.
        // Eligibility (one swap per lap) above is enough.

        performTransfer(clicker.getUniqueId(), target.getUniqueId(), heat, entry, false, SwapType.RIGHT_CLICK, vehicle.getLocation().clone());
        return true;
    }

    /**
     * Offline replacement: requester takes over if current driver is offline.
     * Serialized on the team entry like the right-click path, and spawns a boat
     * for the replacement (previously teleported him in boatless, undetectable
     * by the region checker which only runs for players in boats).
     */
    public static boolean handleOfflineReplacement(Player requester) {
        if (requester == null) return false;
        FormulaRacing plugin = FormulaRacing.getInstance();
        Heats heat = plugin.getDriverLookup().getHeat(requester.getUniqueId());
        // requester may not be registered as driver; find heat via team membership
        if (heat == null) {
            for (Events ev : plugin.getRaceEventManager().getActiveEvents()) {
                if (ev == null || ev.getSchedule() == null) continue;
                for (Rounds r : ev.getSchedule().getRounds().values()) {
                    if (r == null) continue;
                    for (Heats h : r.getHeats().values()) {
                        TeamHeatEntry e = h.getTeamEntryByPlayer(requester.getUniqueId());
                        if (e != null) { heat = h; break; }
                    }
                    if (heat != null) break;
                }
                if (heat != null) break;
            }
        }
        if (heat == null) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: sem heat/time para " + requester.getName());
            return false;
        }
        TeamHeatEntry peek = heat.getTeamEntryByPlayer(requester.getUniqueId());
        Object lock = peek != null ? peek : heat;
        synchronized (lock) {
            return handleOfflineReplacementLocked(requester, plugin, heat);
        }
    }

    private static boolean handleOfflineReplacementLocked(Player requester, FormulaRacing plugin, Heats heat) {
        if (!heat.isBoatSwitchingEnabled()) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: boatSwitching desligado (heat " + heat.getId() + ")");
            return false;
        }
        if (heat.getHeatState() != HeatState.RACING) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: estado=" + heat.getHeatState() + " (esperado RACING)");
            return false;
        }

        TeamHeatEntry entry = heat.getTeamEntryByPlayer(requester.getUniqueId());
        if (entry == null) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: sem TeamHeatEntry para " + requester.getName());
            return false;
        }
        if (entry.isPlayerInTeam(requester.getUniqueId()) == false) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: " + requester.getName() + " não está no time");
            return false;
        }
        // requester must not be the active driver
        if (entry.getActiveDriverUUID() != null && entry.getActiveDriverUUID().equals(requester.getUniqueId())) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: " + requester.getName() + " já é o piloto ativo");
            return false;
        }

        UUID activeUUID = entry.getActiveDriverUUID();
        if (activeUUID == null) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: activeDriverUUID null");
            return false;
        }
        // active driver must be offline
        Player activePlayer = Bukkit.getPlayer(activeUUID);
        if (activePlayer != null && activePlayer.isOnline()) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: piloto ativo " + activePlayer.getName() + " está online");
            return false;
        }

        if (entry.hasSwappedThisLap()) {
            plugin.sendMessage(requester, "driver_swap_already_swapped");
            return false;
        }

        // permission check
        if (!requester.hasPermission("formularacing.heat.driver.swap")) {
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: sem permissão formularacing.heat.driver.swap para " + requester.getName());
            return false;
        }

        // teleport target location: last checkpoint / last known car position,
        // never the requester's current spot (that would teleport "progress").
        Location targetLoc = null;
        Driver oldDriverObj = heat.getDriver(activeUUID);
        if (oldDriverObj != null && oldDriverObj.getLastLocation() != null) {
            targetLoc = oldDriverObj.getLastLocation().clone();
        }
        if (targetLoc == null && entry.getLastCheckpointLocation() != null) {
            targetLoc = entry.getLastCheckpointLocation().clone();
        }
        if (targetLoc == null) {
            // No known car/checkpoint position: deny rather than teleporting
            // the reserve to wherever they're standing while inheriting the
            // car's lap/checkpoint progress (free progress exploit).
            plugin.getDebugManager().logRaceSystem("[DriverSwap] offline negado: sem posição conhecida do carro para " + requester.getName());
            requester.sendMessage(net.md_5.bungee.api.ChatColor.translateAlternateColorCodes('&',
                "&cTroca negada: posição do carro desconhecida (nenhum checkpoint registrado)."));  
            return false;
        }

        performTransfer(requester.getUniqueId(), activeUUID, heat, entry, true, SwapType.OFFLINE_REPLACEMENT, targetLoc);
        // teleport requester to last checkpoint location if available (best effort: start pos)
        return true;
    }

    private static void performTransfer(UUID newDriverUUID, UUID oldDriverUUID, Heats heat, TeamHeatEntry entry,
                                       boolean resetToCheckpoint, SwapType swapType, Location boatLocation) {
        FormulaRacing plugin = FormulaRacing.getInstance();
        Player newPlayer = Bukkit.getPlayer(newDriverUUID);
        Player oldPlayer = Bukkit.getPlayer(oldDriverUUID);

        Driver oldDriverObj = heat.getDriver(oldDriverUUID);
        int oldPosition = (oldDriverObj != null) ? oldDriverObj.getPosition() : 0;
        int oldStartPosition = (oldDriverObj != null) ? oldDriverObj.getStartPosition() : 0;
        int oldPits = (oldDriverObj != null) ? oldDriverObj.getPitstops() : 0;
        int oldLaps = (oldDriverObj != null) ? oldDriverObj.getLapCount() : 0;
        // Preserve the in-progress lap state: without currentLap + checkpointsReached
        // the new driver is invisible to checkpoint detection ("currentLap is null -
        // skipping detection") until the next START/END crossing re-initialises it.
        dev.EfraGroup.formulaRacing.Heat.Lap oldCurrentLap = (oldDriverObj != null) ? oldDriverObj.getCurrentLap() : null;
        int oldCheckpoints = (oldDriverObj != null) ? oldDriverObj.getCheckpointsReached() : 0;
        java.util.List<dev.EfraGroup.formulaRacing.Heat.Lap> oldLapList = (oldDriverObj != null)
                ? new java.util.ArrayList<>(oldDriverObj.getLaps()) : new java.util.ArrayList<>();
        dev.EfraGroup.formulaRacing.Participant.DriverState oldState = (oldDriverObj != null) ? oldDriverObj.getState() : null;

        // remove old driver from heat
        heat.getDrivers().remove(oldDriverUUID);
        if (plugin.getDriverLookup() != null) plugin.getDriverLookup().unregister(oldDriverUUID);
        if (oldDriverObj != null && oldDriverObj.getId() > 0) {
            // Close out the outgoing pilot's stint row (TimingSystem parity):
            // without this every swap orphans a fr_drivers row and result
            // queries double-count every endurance stint.
            try {
                plugin.getRaceEventManager().getDatabaseManager().markDriverRemoved(oldDriverObj.getId());
            } catch (Exception ignored) {}
        }
        // PTP transfer
        if (plugin.getPTP() != null) plugin.getPTP().transferPlayer(oldDriverUUID, newDriverUUID);

        // clear old scoreboard
        if (oldPlayer != null) {
            try { plugin.getRaceScoreboardManager().removePlayer(oldPlayer); } catch (Exception ignored) {}
        }

        // create new driver preserving state
        Driver newDriverObj = new Driver(newDriverUUID, heat.getId(), oldStartPosition);
        newDriverObj.setPosition(oldPosition);
        // A right-click swap in the pits COUNTS as a pitstop (team rule):
        // the pit crew changed the driver during the stop. Offline
        // replacement swaps do not count.
        newDriverObj.setPitstops(oldPits + (swapType == SwapType.RIGHT_CLICK ? 1 : 0));
        // Carry over the lap in progress + completed laps so checkpoint detection,
        // lap timing and the scoreboard keep working seamlessly after the swap.
        if (oldCurrentLap != null) newDriverObj.setCurrentLap(oldCurrentLap);
        newDriverObj.setCheckpointsReached(oldCheckpoints);
        for (dev.EfraGroup.formulaRacing.Heat.Lap l : oldLapList) newDriverObj.addLap(l);
        if (oldState != null) newDriverObj.setState(oldState);
        // Full state carry-over (everything else the new Driver would otherwise lose):
        if (oldDriverObj != null) {
            newDriverObj.setStartTime(oldDriverObj.getStartTime());
            newDriverObj.setEndTime(oldDriverObj.getEndTime());
            newDriverObj.setQualifyingTime(oldDriverObj.getQualifyingTime());
            newDriverObj.setDrsPermission(oldDriverObj.hasDrsPermission());
            // hasdrs (active DRS state) — re-applied via setter used by DRS logic
            newDriverObj.setDrsActive(oldDriverObj.isDrsActive());
            newDriverObj.setPtpEnergy(oldDriverObj.getPtpEnergy());
            newDriverObj.setPtpActive(oldDriverObj.isPtpActive());
            newDriverObj.setLastProcessedCheckpointId(oldDriverObj.getLastProcessedCheckpointId());
            newDriverObj.setLastCheckpointTime(oldDriverObj.getLastCheckpointTime());
            if (oldDriverObj.getBestLapCheckpointTimes() != null) {
                newDriverObj.setBestLapCheckpointTimes(new java.util.HashMap<>(oldDriverObj.getBestLapCheckpointTimes()));
            }
            newDriverObj.setResetCount(oldDriverObj.getResetCount());
            newDriverObj.setLagStartPassed(oldDriverObj.hasPassedLagStart());
            newDriverObj.setLagEndPassed(oldDriverObj.hasPassedLagEnd());
            newDriverObj.setErsMode(oldDriverObj.getErsMode());
            newDriverObj.setErsEnergy(oldDriverObj.getErsEnergy());
            newDriverObj.setTireCompound(oldDriverObj.getTireCompound());
            newDriverObj.setTireWear(oldDriverObj.getTireWear());
            newDriverObj.setCustomName(oldDriverObj.getCustomName());
            newDriverObj.setAiControlled(oldDriverObj.isAiControlled());
            newDriverObj.setFinalLapActive(oldDriverObj.isFinalLapActive());
            newDriverObj.setFuelLevel(oldDriverObj.getFuelLevel());
            newDriverObj.setFuelCapacity(oldDriverObj.getFuelCapacity());
            newDriverObj.setCachedDelta(oldDriverObj.getCachedDelta());
            // sessionCheckpointTimes is final with no setter: replay recorded splits
            // through setLastCheckpointTime is unsafe (it keys by checkpointsReached),
            // so copy via the package-visible map if accessible — it isn't; the map
            // rebuilds naturally as the new driver passes checkpoints. Delta/ghost
            // use bestLapCheckpointTimes (copied above) + currentLap (copied), which
            // are the durable sources.
        }
        heat.getDrivers().put(newDriverUUID, newDriverObj);
        if (plugin.getDriverLookup() != null) plugin.getDriverLookup().register(newDriverObj, heat);
        try {
            if (heat.getId() > 0) plugin.getRaceEventManager().getDatabaseManager().createDriver(newDriverObj);
        } catch (Exception ignored) {}

        // team entry swap
        entry.swapDriver(newDriverUUID);
        if (entry.getDbId() > 0) {
            try {
                plugin.getDatabaseManager().updateTeamHeatEntry(entry.getDbId(), newDriverUUID,
                        entry.getCurrentLap(), entry.getCurrentCheckpoint(), entry.getPits(), entry.getLaps(),
                        entry.isFinished(), entry.getLastSwapLap());
            } catch (Exception ignored) {}
        }

        // fastest lap transfer — HANDLES BOTH representations:
        //  (1) Driver.getFastestLap() is computed from the laps LIST, which we just
        //      copied over, so the per-driver fastest lap survives automatically.
        //  (2) Heats.fastestLapUUID (heat-wide record + DB) points at the old UUID;
        //      repoint it to the new driver AND persist, otherwise getFastestLapDriver()
        //      resolves to a driver that no longer exists (returns null / stale).
        if (heat.getFastestLapUUID() != null && heat.getFastestLapUUID().equals(oldDriverUUID)) {
            heat.setFastestLapUUID(newDriverUUID);
            try {
                if (heat.getId() > 0) {
                    plugin.getRaceEventManager().getDatabaseManager().updateHeatFastestLap(heat.getId(), newDriverUUID);
                }
            } catch (Exception ignored) {}
        }

        // placement: deliberately remove the OLD boat and spawn a FRESH one for the
        // new driver at the swap spot. Keeping the old boat breaks: OpenBoatUtils
        // ties physics/config to the boat ENTITY, and Folia's collisionless boat
        // subclass state doesn't survive a passenger hand-off cleanly — the boat
        // ends up invisible/broken. A fresh boat (same as the RESET respawn path
        // in RegionListener) is the reliable behaviour.
        if (newPlayer != null) {
            if (swapType == SwapType.RIGHT_CLICK && boatLocation != null) {
                Entity boat = null;
                if (oldPlayer != null && oldPlayer.getVehicle() instanceof Boat) boat = oldPlayer.getVehicle();
                if (boat != null) {
                    final Entity b = boat;
                    SchedulerHelper.runTaskFor(plugin, b, () -> {
                        if (b.getPassengers().contains(oldPlayer)) b.removePassenger(oldPlayer);
                        b.remove();
                    });
                }
                SchedulerHelper.teleport(newPlayer, boatLocation);
                SchedulerHelper.runTaskLater(plugin, () -> {
                    if (!newPlayer.isOnline()) return;
                    plugin.getAPI().spawnBoatAt(newPlayer, boatLocation, false, false, false,
                        plugin.getRaceEventManager() != null &&
                        plugin.getRaceEventManager().isBoatCollidableForPlayer(newPlayer.getUniqueId()));
                    if (plugin.getPacketSender() != null) {
                        plugin.getPacketSender().applyBoatUtilsToPlayer(newPlayer, heat.getTrackNameWS());
                    }
                }, 2L);
            } else {
                // Offline replacement: teleport AND spawn a boat. Teleport alone
                // leaves the replacement boatless and invisible to the region
                // checker (which only runs for players in boats).
                SchedulerHelper.teleport(newPlayer, boatLocation);
                SchedulerHelper.runTaskLater(plugin, () -> {
                    if (!newPlayer.isOnline()) return;
                    if (newPlayer.getVehicle() instanceof Boat) return;
                    plugin.getAPI().spawnBoatAt(newPlayer, boatLocation, false, false, false,
                        plugin.getRaceEventManager() != null &&
                        plugin.getRaceEventManager().isBoatCollidableForPlayer(newPlayer.getUniqueId()));
                    if (plugin.getPacketSender() != null) {
                        plugin.getPacketSender().applyBoatUtilsToPlayer(newPlayer, heat.getTrackNameWS());
                    }
                }, 2L);
            }
        }

        // pit swap marks + carry over "already pitted this lap" so the minigame
        // doesn't reopen for the new driver on the same lap.
        // NOTE: TeamHeatEntry.currentLap was never synced from the Driver (stale
        // 0 forever), which made the "once per lap" gate dead after lap 1
        // (unlimited swaps). Mark against the DRIVER's real lap count and sync
        // the entry so hasSwappedThisLap() works too.
        entry.updateRaceProgress(oldDriverObj != null ? oldDriverObj.getLapCount() : entry.getCurrentLap(),
                                 oldDriverObj != null ? oldDriverObj.getCheckpointsReached() : entry.getCurrentCheckpoint());
        plugin.getPitStopManager().markDriverSwapped(oldDriverUUID, entry.getCurrentLap());
        plugin.getPitStopManager().markDriverSwapped(newDriverUUID, entry.getCurrentLap());
        plugin.getPitStopManager().transferPitState(oldDriverUUID, newDriverUUID);

        // Spectator flip: the incoming driver stops spectating (he's driving now);
        // the outgoing driver starts spectating the event.
        try {
            if (plugin.getSpectatorManager() != null) {
                if (newPlayer != null) plugin.getSpectatorManager().removeSpectator(newPlayer);
                if (oldPlayer != null && heat.getRound() != null && heat.getRound().getEvent() != null) {
                    plugin.getSpectatorManager().addSpectator(oldPlayer, heat.getRound().getEvent(), true);
                }
            }
        } catch (Exception ignored) {}

        // messages
        String oldName = (oldPlayer != null) ? oldPlayer.getName() : oldDriverUUID.toString();
        String newName = (newPlayer != null) ? newPlayer.getName() : newDriverUUID.toString();
        if (oldPlayer != null) plugin.sendMessage(oldPlayer, "driver_swap_success", "{old}", oldName, "{new}", newName);
        if (newPlayer != null) plugin.sendMessage(newPlayer, "driver_swap_success", "{old}", oldName, "{new}", newName);

        // fire event
        try {
            DriverSwapEvent ev = new DriverSwapEvent(oldDriverUUID, newDriverUUID, heat,
                    (swapType == SwapType.RIGHT_CLICK) ? DriverSwapEvent.SwapType.RIGHT_CLICK : DriverSwapEvent.SwapType.OFFLINE_REPLACEMENT);
            Bukkit.getPluginManager().callEvent(ev);
        } catch (Exception ignored) {}

        plugin.getDebugManager().logRaceSystem("[DriverSwap] " + oldName + " -> " + newName + " no heat " + heat.getId() + " (" + swapType + ")");
    }

    public static Optional<Player> findReserveDriver(Player currentDriver, PitBoxRegion pitBox) {
        if (pitBox == null || currentDriver == null) return Optional.empty();
        Location center = pitBox.getCenter();
        if (center == null) return Optional.empty();
        Player closest = null;
        double closestDist = RESERVE_DISTANCE;
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.equals(currentDriver)) continue;
            if (!online.getWorld().equals(center.getWorld())) continue;
            double dist = online.getLocation().distance(center);
            if (dist < closestDist) {
                closest = online;
                closestDist = dist;
            }
        }
        return Optional.ofNullable(closest);
    }
}
