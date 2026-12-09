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
        if (heat == null) return false;
        if (!heat.isBoatSwitchingEnabled()) return false;
        if (heat.getHeatState() != HeatState.RACING) return false;

        TeamHeatEntry entry = heat.getTeamEntryByPlayer(requester.getUniqueId());
        if (entry == null) return false;
        if (entry.isPlayerInTeam(requester.getUniqueId()) == false) return false;
        // requester must not be the active driver
        if (entry.getActiveDriverUUID() != null && entry.getActiveDriverUUID().equals(requester.getUniqueId())) return false;

        UUID activeUUID = entry.getActiveDriverUUID();
        if (activeUUID == null) return false;
        // active driver must be offline
        Player activePlayer = Bukkit.getPlayer(activeUUID);
        if (activePlayer != null && activePlayer.isOnline()) return false;

        if (entry.hasSwappedThisLap()) {
            plugin.sendMessage(requester, "driver_swap_already_swapped");
            return false;
        }

        // permission check
        if (!requester.hasPermission("formularacing.heat.driver.swap")) return false;

        // teleport target location: last checkpoint or start region
        Location targetLoc = null;
        Driver oldDriverObj = heat.getDriver(activeUUID);
        if (oldDriverObj != null) {
            // best effort: use start position location? fallback to requester loc
        }
        if (targetLoc == null) targetLoc = requester.getLocation().clone();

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

        // remove old driver from heat
        heat.getDrivers().remove(oldDriverUUID);
        if (plugin.getDriverLookup() != null) plugin.getDriverLookup().unregister(oldDriverUUID);
        if (oldDriverObj != null) {
            // best effort: mark removed in DB if supported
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
        newDriverObj.setPitstops(oldPits + (swapType == SwapType.RIGHT_CLICK ? 1 : 0));
        // laps preserved via heat entry; Driver lap list starts fresh for new driver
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

        // fastest lap transfer
        if (heat.getFastestLapUUID() != null && heat.getFastestLapUUID().equals(oldDriverUUID)) {
            heat.setFastestLapUUID(newDriverUUID);
        }

        // placement: transfer the EXISTING boat (never spawn a new one — spawning
        // a second boat and removing the old passenger makes the old boat look
        // "broken"/despawned). Sequence on the boat's own thread so Folia is safe:
        // 1) eject old driver  2) teleport new driver onto the boat spot
        // 3) mount new driver  4) re-apply BoatUtils config for the new driver.
        if (newPlayer != null) {
            if (swapType == SwapType.RIGHT_CLICK && boatLocation != null) {
                Entity boat = null;
                if (oldPlayer != null && oldPlayer.getVehicle() instanceof Boat) boat = oldPlayer.getVehicle();
                if (boat != null && boat.isValid()) {
                    final Entity b = boat;
                    final Player np = newPlayer;
                    final Player op = oldPlayer;
                    SchedulerHelper.runTaskFor(plugin, b, () -> {
                        if (op != null && b.getPassengers().contains(op)) b.removePassenger(op);
                    });
                    SchedulerHelper.teleport(np, boatLocation);
                    SchedulerHelper.runTaskLater(plugin, () -> {
                        SchedulerHelper.runTaskFor(plugin, b, () -> {
                            if (np.isOnline() && b.getPassengers().isEmpty()) b.addPassenger(np);
                        });
                        if (plugin.getPacketSender() != null) {
                            plugin.getPacketSender().applyBoatUtilsToPlayer(np, heat.getTrackNameWS());
                        }
                    }, 2L);
                } else {
                    // boat gone/invalid: fall back to respawning a fresh boat for the new driver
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
                }
            } else {
                SchedulerHelper.teleport(newPlayer, boatLocation);
            }
        }

        // pit swap marks
        plugin.getPitStopManager().markDriverSwapped(oldDriverUUID, entry.getCurrentLap());
        plugin.getPitStopManager().markDriverSwapped(newDriverUUID, entry.getCurrentLap());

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
