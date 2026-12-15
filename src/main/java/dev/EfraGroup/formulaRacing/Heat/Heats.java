package dev.EfraGroup.formulaRacing.Heat;

import dev.EfraGroup.formulaRacing.Controllers.QuickRaceBossBarManager;
import dev.EfraGroup.formulaRacing.Controllers.QuickRaceManager;
import dev.EfraGroup.formulaRacing.Event.EventAnnouncements;
import dev.EfraGroup.formulaRacing.Event.EventState;
import dev.EfraGroup.formulaRacing.Event.Events;
import dev.EfraGroup.formulaRacing.Round.RoundState;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Heat.Logic.PracticeSession;
import dev.EfraGroup.formulaRacing.Heat.Logic.QualifyingSession;
import dev.EfraGroup.formulaRacing.Heat.Logic.RaceSession;
import dev.EfraGroup.formulaRacing.Loneliness.DeltaGhostingController;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.team.Team;
import dev.EfraGroup.formulaRacing.RegionBox;
import dev.EfraGroup.formulaRacing.Round.RoundType;
import dev.EfraGroup.formulaRacing.Round.Rounds;
import dev.EfraGroup.formulaRacing.Utils.DebugManager;
import dev.EfraGroup.formulaRacing.Utils.RaceActionBarManager;
import dev.EfraGroup.formulaRacing.Utils.RaceScoreboardService;
import java.lang.MatchException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import dev.EfraGroup.formulaRacing.Utils.FRTask;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.Utils.TitleHelper;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.boss.BossBar;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.entity.Player;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class Heats {

    private final FormulaRacing plugin;
    private int id;
    private int roundId;
    private Rounds round;
    private int heatNumber;
    private Instant startTime;
    private Instant endTime;
    private HeatState heatState;
    private HeatState previousState;
    private final Map<UUID, Driver> drivers;
    private List<Driver> startPositions;
    private List<Driver> livePositions;
    private UUID fastestLapUUID;
    private Integer timeLimit;
    private Integer totalLaps;
    private Integer totalPits;
    private Integer startDelay;
    private Integer maxDrivers = null; // null = limite é a quantidade de grids
    private CollisionMode collisionMode;
    private boolean canReset;
    private boolean lapReset;
    private boolean lonely;
    private String trackNameWS;
    private GridManager gridManager;
    private boolean drsEnabled;
    private List<DrsRegion> drsRegions = new ArrayList<>();
    private boolean pushtopass;
    private int deltaghosting;
    private boolean driverswap;
    // Boat switching (team sharing) mode
    private boolean boatSwitching = false;
    private final Map<Integer, TeamHeatEntry> teamEntries = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> playerToTeam = new ConcurrentHashMap<>();
    private double drsdowntime;
    private double drsdownpower;
    private boolean realistc;
    private boolean reversegrid;
    private int reversegridPercentage = 0;
    private double pushtopasspower;
    private FRTask sessionTask;
    private boolean configDirty = false;
    /** Countdown currently running for this heat (jump-start listener reaches it). */
    private volatile RaceCountdown activeCountdown;
    private final Object finalRaceBossbarLock = new Object();
    private final AtomicInteger finishedDriverCount = new AtomicInteger(0);
    private final AtomicInteger finalRaceRemainingSeconds = new AtomicInteger(120);
    private final Set<UUID> finalRaceBossbarRecipients = new HashSet<>();
    private volatile boolean finalRaceBossbarActive = false;
    private volatile FRTask finalRaceBossbarTask;
    private volatile BossBar finalRaceBossbar;
    private boolean onlyBedrock = false;
    private boolean ErsEnabled = false;
    private boolean gridReversed = false;
    private Map<Integer, Integer> originalPositions = new HashMap<>();
    private int eliminationIntervalSeconds = 30;
    private int minimumDrivers = 2;
    private boolean elimination = false;
    private int finalRaceTimeoutSeconds = 120;
    /**
     * Row-based start delay (ms): each grid row launches this long after the previous
     * one when the track defines gridsPerRow (parity with TimingSystem). 0 = off.
     */
    private int rowStartDelayMs = 0;

    public Heats(FormulaRacing plugin, int id, Rounds round, int heatNumber) {
        this.plugin = plugin;
        this.id = id;
        this.round = round;
        this.roundId = round != null ? round.getId() : 0;
        this.heatNumber = heatNumber;
        this.heatState = HeatState.SETUP;
        this.drivers = new ConcurrentHashMap<>();
        this.startPositions = new ArrayList();
        this.livePositions = new ArrayList();
        this.totalLaps = 3;
        this.totalPits = 0;
        this.startDelay = 5;
        this.maxDrivers = 1000;
        this.collisionMode = CollisionMode.HIGH;
        this.canReset = true;
        this.lapReset = false;
        this.lonely = false;
        this.trackNameWS = "";
        this.drsEnabled = false;
        this.pushtopass = true;
        this.driverswap = false;
        this.drsdowntime = 0.0F; // 0 = usa drs.duration do config
        this.drsdownpower = 0.052;
        this.realistc = false;
        this.pushtopasspower = 0.05;
        this.reversegrid = false;
        this.deltaghosting = 0;
        this.ErsEnabled = false;
        this.gridManager = new GridManager(plugin, this);
    }

    public FormulaRacing getPlugin() {
        return this.plugin;
    }

    public Heats() {
        this.plugin = null;
        this.drivers = new ConcurrentHashMap<>();
        this.startPositions = new ArrayList();
        this.livePositions = new ArrayList();
    }

    public void setOnlyBedrock(boolean onlyBedrock) {
        this.onlyBedrock = onlyBedrock;
        this.markConfigDirty();
    }

    public boolean getOnlyBedrock() {
        return this.onlyBedrock;
    }


    public boolean getrealistc() {
        return this.realistc;
    }

    public boolean getreversegrid() {
        return this.reversegrid;
    }

    public double getpushtopasspower() {
        return this.pushtopasspower;
    }

    public void markConfigDirty() {
        this.configDirty = true;
        this.saveConfigIfDirty();
    }

    public void saveConfigIfDirty() {
        if (!this.configDirty || !this.shouldSaveConfig()) {
            return;
        }
        this.plugin.getRaceEventManager()
            .getDatabaseManager()
            .updateHeatFullConfig(
                this.id,
                this.totalLaps,
                this.totalPits,
                this.timeLimit,
                this.startDelay,
                this.maxDrivers,
                this.lonely,
                this.canReset,
                this.lapReset,
                this.collisionMode,
                this.drsEnabled,
                this.driverswap,
                this.drsdowntime,
                this.drsdownpower,
                this.reversegrid,
                this.deltaghosting,
                this.pushtopass,
                this.pushtopasspower,
                this.realistc,
                this.eliminationIntervalSeconds,
                this.minimumDrivers,
                this.rowStartDelayMs,
                this.finalRaceTimeoutSeconds,
                this.ErsEnabled,
                this.heatConfig != null ? this.heatConfig.toJson() : null
            );
        this.configDirty = false;
    }

    private boolean shouldSaveConfig() {
        return this.id > 0
            && this.plugin != null
            && this.plugin.getRaceEventManager() != null;
    }

    public void setrealistc(boolean realistc) {
        this.realistc = realistc;
        this.markConfigDirty();
    }

    public void setreversegrid(boolean reversegrid) {
        this.reversegrid = reversegrid;
        this.markConfigDirty();
    }

    public int getReversegridPercentage() {
        return this.reversegridPercentage;
    }

    public void setReversegridPercentage(int reversegridPercentage) {
        this.reversegridPercentage = reversegridPercentage;
        this.markConfigDirty();
    }

    public void setpushtopasspower(double pushtopasspower) {
        this.pushtopasspower = pushtopasspower;
        this.markConfigDirty();
    }

    public double getDrsdowntime() {
        return this.drsdowntime;
    }

    public void setDrsdowntime(double drsdowntime) {
        this.drsdowntime = drsdowntime;
        this.markConfigDirty();
    }

    public double getDrsdownpower() {
        return this.drsdownpower;
    }

    public void setDrsdownpower(double drsdownpower) {
        this.drsdownpower = drsdownpower;
        this.markConfigDirty();
    }

    public boolean getDriverSwap() {
        // boatSwitching (teams) implies driver swap
        return this.driverswap || this.boatSwitching;
    }

    public void setDriverSwap(boolean driverswap) {
        this.driverswap = driverswap;
        this.markConfigDirty();
    }

    // ---- Boat switching / teams ----
    public boolean isBoatSwitchingEnabled() {
        return this.boatSwitching;
    }

    public void setBoatSwitching(boolean boatSwitching) {
        this.boatSwitching = boatSwitching;
        this.markConfigDirty();
    }

    public Map<Integer, TeamHeatEntry> getTeamEntries() {
        return this.teamEntries;
    }

    public TeamHeatEntry getTeamEntry(int teamId) {
        return this.teamEntries.get(teamId);
    }

    public TeamHeatEntry getTeamEntryByPlayer(UUID uuid) {
        if (uuid == null) return null;
        Integer teamId = this.playerToTeam.get(uuid);
        if (teamId == null) return null;
        return this.teamEntries.get(teamId);
    }

    public Integer getPlayerTeam(UUID uuid) {
        return this.playerToTeam.get(uuid);
    }

    public boolean addTeamToHeat(Team team, int startPosition) {
        if (team == null) return false;
        if (this.teamEntries.containsKey(team.getId())) return false;
        // pick first online member as active driver
        UUID active = null;
        for (UUID m : team.getPlayers()) {
            org.bukkit.entity.Player p = org.bukkit.Bukkit.getPlayer(m);
            if (p != null && p.isOnline()) { active = m; break; }
        }
        if (active == null && !team.getPlayers().isEmpty()) {
            active = team.getPlayers().get(0);
        }
        if (active == null) return false;
        TeamHeatEntry entry = new TeamHeatEntry(this, team.getId(), team.getName(), active, startPosition);
        this.teamEntries.put(team.getId(), entry);
        for (UUID m : team.getPlayers()) {
            this.playerToTeam.put(m, team.getId());
        }
        // create Driver row for active driver
        Driver driver = new Driver(active, this.id, startPosition);
        this.drivers.put(active, driver);
        if (this.plugin != null && this.plugin.getDriverLookup() != null) {
            this.plugin.getDriverLookup().register(driver, this);
        }
        if (this.plugin != null && this.id > 0 && this.plugin.getRaceEventManager() != null) {
            this.plugin.getRaceEventManager().getDatabaseManager().createDriver(driver);
        }
        // persist team heat entry
        try {
            if (this.plugin != null && this.id > 0) {
                int dbId = this.plugin.getDatabaseManager().createTeamHeatEntry(this.id, team.getId(), active, startPosition);
                entry.setDbId(dbId);
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    public boolean removeTeamFromHeat(int teamId) {
        TeamHeatEntry entry = this.teamEntries.remove(teamId);
        if (entry == null) return false;
        // remove active driver
        UUID active = entry.getActiveDriverUUID();
        if (active != null) {
            this.drivers.remove(active);
            if (this.plugin != null && this.plugin.getDriverLookup() != null) {
                this.plugin.getDriverLookup().unregister(active);
            }
        }
        // remove player->team mappings for that team's members
        // (best effort: remove any mapping pointing to teamId)
        List<UUID> toRemove = new ArrayList<>();
        for (Map.Entry<UUID, Integer> e : this.playerToTeam.entrySet()) {
            if (e.getValue() != null && e.getValue() == teamId) toRemove.add(e.getKey());
        }
        for (UUID u : toRemove) this.playerToTeam.remove(u);
        try {
            if (this.plugin != null && entry.getDbId() > 0) {
                this.plugin.getDatabaseManager().removeTeamHeatEntry(entry.getDbId());
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    public void swapTeamDriver(TeamHeatEntry entry, UUID newDriverUUID) {
        if (entry == null || newDriverUUID == null) return;
        entry.swapDriver(newDriverUUID);
    }

    public boolean isDrsEnabled() {
        return this.drsEnabled;
    }

    public boolean isPushtopass() {
        return this.pushtopass;
    }

    public void setPushtopass(boolean pushtopass) {
        this.pushtopass = pushtopass;
        this.markConfigDirty();
    }

    public int getDeltaGhosting() {
        return this.deltaghosting;
    }

    public void setDeltaghosting(int deltaghosting) {
        this.deltaghosting = deltaghosting;
        this.markConfigDirty();
    }

    public void setDrsEnabled(boolean drsEnabled) {
        this.drsEnabled = drsEnabled;
        this.markConfigDirty();
    }

    public int getEliminationIntervalSeconds() {
        return eliminationIntervalSeconds;
    }

    public void setEliminationIntervalSeconds(int seconds) {
        this.eliminationIntervalSeconds = seconds;
        this.markConfigDirty();
    }

    public int getMinimumDrivers() {
        return minimumDrivers;
    }

    public void setMinimumDrivers(int minimum) {
        this.minimumDrivers = minimum;
        this.markConfigDirty();
    }

    public boolean isElimination() {
        return this.elimination;
    }

    public void setElimination(boolean elimination) {
        this.elimination = elimination;
    }

    public int getFinalRaceTimeoutSeconds() {
        return this.finalRaceTimeoutSeconds;
    }

    public void setFinalRaceTimeoutSeconds(int seconds) {
        this.finalRaceTimeoutSeconds = Math.max(10, seconds);
        this.markConfigDirty();
    }

    public int getRowStartDelayMs() {
        return this.rowStartDelayMs;
    }

    public void setRowStartDelayMs(int milliseconds) {
        this.rowStartDelayMs = Math.max(0, Math.min(10000, milliseconds));
        this.markConfigDirty();
    }

    public List<Driver> getLivePositions() {
        return this.livePositions;
    }

    public void setCollisionMode(CollisionMode collisionMode) {
        this.collisionMode = collisionMode;
        this.markConfigDirty();
    }

    public CollisionMode getCollisionMode() {
        return this.collisionMode;
    }

    public void applyCollisionModeToPlayer(Player player) {
        // Server-side: o flag de colisão do barco (entidade NMS CollisionlessBoat) é
        // definido no spawn e depois fica congelado — nada mais o altera. Reafirma
        // o flag aqui (chamado no começo de cada sessão, no late join e ao trocar o
        // modo de colisão) para que um barco spawnado com collidable=false (reset de
        // região/checkpoint) ou um modo alterado depois do load não deixem o piloto
        // como fantasma na corrida. Para clientes Bedrock (sem o mod OBU) esse flag
        // é o único que decide a colisão, então é ele que precisa estar certo.
        //
        // Folia: resolver o handle NMS do barco (CraftBoat#getHandle) só pode rodar
        // na thread dona da região da entidade. O start das sessões
        // (RaceSession/PracticeSession/QualifyingSession) roda na thread global, então
        // empurramos o flip para a thread da região do jogador — caso contrário o
        // TickThread dispara "Accessing entity state off owning region's thread".
        boolean collisionsEnabled = this.collisionMode != CollisionMode.DISABLED;
        SchedulerHelper.runTaskFor(this.plugin, player, () -> {
            org.bukkit.entity.Entity vehicle = player.getVehicle();
            if (vehicle instanceof org.bukkit.entity.Boat) {
                dev.EfraGroup.formulaRacing.Collisionless.NMSHandlerImpl.setCollidable(
                    vehicle,
                    collisionsEnabled
                );
            }
        });
        if (this.plugin.getPacketSender() != null) {
            short modeValue;
            switch (this.collisionMode) {
                case HIGH:
                    modeValue = 0; // Vanilla — full collision (same as Frosthex)
                    break;
                case LOW:
                    modeValue = 0; // Vanilla — same as HIGH (no filtered system yet)
                    break;
                case DISABLED:
                    modeValue = 2; // No collision with anything (same as Frosthex)
                    break;
                default:
                    modeValue = 0; // Vanilla (fallback)
                    break;
            }

            this.plugin.getPacketSender().sendBoatSetting(
                player,
                27,
                new Object[] { modeValue }
            );
        }
    }

    public void onFirstPlayerCrossStartLine(Player player) {
        if (this.startTime == null) {
            this.startTime = Instant.now();
            this.plugin.getDebugManager().logRaceSystem(
                "[HEAT] Session timer started by " + player.getName()
            );
            if (
                this.plugin != null &&
                this.id > 0 &&
                this.plugin.getRaceEventManager() != null
            ) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateHeatTimes(this.id, this.startTime, (Instant) null);
            }
        }
    }

    public void setupDrs() {
        if (this.drsEnabled) {
            // Now getDrsRegionsList should return a List<DrsRegion>
            this.drsRegions = this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .getDrsRegionsList(this.trackNameWS);

            this.plugin.getLogger().info("§a[DRS] Loaded " + drsRegions.size() + " zones for " + this.trackNameWS);
        }
    }

    public List<DrsRegion> getDrsRegions() {
        return this.drsRegions;
    }
    public void reorderGrid() {
        this.startPositions = new ArrayList(this.drivers.values());
        this.startPositions.sort(
            Comparator.comparingInt(Driver::getStartPosition)
        );
        this.livePositions = new ArrayList(this.startPositions);
        if (
            this.heatState == HeatState.LOADED ||
            this.heatState == HeatState.STARTING
        ) {
            boolean isQuali =
                this.round != null &&
                (this.round.getRoundType() == RoundType.QUALIFICATION ||
                 this.round.getRoundType() == RoundType.SPRINT_QUALIFICATION);
            if (!isQuali) {
                this.gridManager.teleportDriversToGrid();
            }
        }
    }

    public boolean loadHeat() {
        return this.loadHeat(null);
    }

    /**
     * Loads the heat onto the grid. Grids are NEVER auto-generated from the
     * spawn: a track with no grid positions simply fails to load. When there
     * are fewer grid slots than drivers, the drivers that fit are loaded and
     * {@code feedback} (if present) is told how many slots are missing.
     *
     * @param feedback who ran the load command (receives the failure reason);
     *                 null for programmatic (round/session) callers.
     */
    public boolean loadHeat(org.bukkit.command.CommandSender feedback) {
        DebugManager var10000 = this.plugin.getDebugManager();
        int var10001 = this.id;
        var10000.logRaceSystem(
            "[LOAD DEBUG] Attempting to load heat " +
                var10001 +
                " (current state: " +
                String.valueOf(this.heatState) +
                ") - HeatObj: " +
                System.identityHashCode(this)
        );
        if (
            this.heatState != HeatState.SETUP &&
            this.heatState != HeatState.IDLE &&
            this.heatState != HeatState.LOADED
        ) {
            var10000 = this.plugin.getDebugManager();
            var10001 = this.id;
            var10000.logRaceSystem(
                "Heat " +
                    var10001 +
                    " is in state " +
                    String.valueOf(this.heatState) +
                    " - resetting automatically..."
            );
            // Salva config antes do reset
            HeatConfig savedConfig = this.getHeatConfig() != null ? this.getHeatConfig().copy() : null;
            Integer savedMaxDrivers = this.maxDrivers;
            this.resetHeat();
            // Restaura config após o reset
            if (savedConfig != null) {
                this.setHeatConfig(savedConfig);
            }
            this.maxDrivers = savedMaxDrivers;
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " reset, continuing load..."
            );
        }

        if (this.drivers.isEmpty()) {
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " has no drivers!"
            );
            if (feedback != null) {
                feedback.sendMessage("§c✗ Heat " + this.getName() + " não carregou: nenhum piloto inscrito.");
            }
            return false;
        } else {
            var10000 = this.plugin.getDebugManager();
            var10001 = this.id;
            var10000.logRaceSystem(
                "[LOAD DEBUG] Heat " +
                    var10001 +
                    " has " +
                    this.drivers.size() +
                    " drivers"
            );
            if (this.round != null && this.round.getEvent() != null) {
                String eventTrack = this.round.getEvent().getTrackNameWS();
                if (eventTrack == null || eventTrack.isEmpty()) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "Event does not have a track defined!"
                    );
                    if (feedback != null) {
                        feedback.sendMessage("§c✗ Heat " + this.getName() + " não carregou: o evento não tem pista definida.");
                    }
                    return false;
                }

                if (!eventTrack.equals(this.trackNameWS)) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "[LOAD DEBUG] Heat track updated: " +
                            this.trackNameWS +
                            " -> " +
                            eventTrack
                    );
                    this.trackNameWS = eventTrack;
                    this.gridManager.clear();
                }
            } else if (this.trackNameWS == null || this.trackNameWS.isEmpty()) {
                this.plugin.getDebugManager().logRaceSystem(
                    "Heat is not associated with a valid event and has no track defined!"
                );
                if (feedback != null) {
                    feedback.sendMessage("§c✗ Heat " + this.getName() + " não carregou: nenhuma pista definida.");
                }
                return false;
            }

            this.plugin.getDebugManager().logRaceSystem(
                "[LOAD DEBUG] Track configured: " + this.trackNameWS
            );
            this.startPositions = new ArrayList(this.drivers.values());
            this.startPositions.sort(
                Comparator.comparingInt(Driver::getStartPosition)
            );
            this.livePositions = new ArrayList(this.startPositions);
            this.plugin.getDebugManager().logRaceSystem(
                "[LOAD DEBUG] Starting grid positions organized"
            );
            boolean isQuali =
                this.round != null &&
                (this.round.getRoundType() == RoundType.QUALIFICATION ||
                 this.round.getRoundType() == RoundType.SPRINT_QUALIFICATION);
            if (isQuali) {
                List<Location> qualiGridPositions = this.plugin
                    .getTrackIntegrationManager()
                    .generateQualiGridPositions(this.trackNameWS, this.drivers.size());
                if (qualiGridPositions.isEmpty()) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "Quali load failed for Heat " + this.id +
                        ": track '" + this.trackNameWS + "' has no QUALIGRID positions defined."
                    );
                    if (feedback != null) {
                        feedback.sendMessage("§c✗ Heat " + this.getName() + " (Quali) não carregou: a pista §f" +
                            this.trackNameWS + "§c não tem QUALIGRIDs definidos (defina no /trackedit).");
                    }
                    return false;
                } else {
                    int missingSlots = this.drivers.size() - qualiGridPositions.size();
                    if (missingSlots > 0 && feedback != null) {
                        feedback.sendMessage("§e⚠ Qualigrids insuficientes em §f" + this.trackNameWS + "§e: " +
                            qualiGridPositions.size() + " posições para " + this.drivers.size() +
                            " pilotos — §c" + missingSlots + " piloto(s) ficaram FORA do grid§e.");
                    }
                    List<Driver> qualiDrivers = new ArrayList<>();
                    Map<UUID, Location> qualiSlots = new HashMap<>();
                    for (Driver driver : this.drivers.values()) {
                        Player player = Bukkit.getPlayer(driver.getUuid());
                        if (player != null && player.isOnline()) {
                            int gridIndex = driver.getStartPosition() - 1;
                            if (gridIndex >= 0 && gridIndex < qualiGridPositions.size()) {
                                qualiDrivers.add(driver);
                                qualiSlots.put(driver.getUuid(), qualiGridPositions.get(gridIndex));
                            } else if (player.isOnline()) {
                                player.sendMessage("§cSem qualigrid para sua posição (" + driver.getStartPosition() + ").");
                            }
                        }
                    }
                    // NOTE: the old boat must be removed INSIDE spawnQualiDriver, before
                    // the teleport. Scheduling recoverPlayerBoatState as a separate task
                    // here races with the teleport and left drivers who were already in a
                    // boat without a new one (see the race grid fix in GridManager).
                    // Placement runs in small per-tick batches to avoid a teleport/boat
                    // spawn spike on large quali grids (parity with the race grid path).
                    this.gridManager.placeDriversInBatches(qualiDrivers, driver -> {
                        Player online = Bukkit.getPlayer(driver.getUuid());
                        Location qualiLoc = qualiSlots.get(driver.getUuid());
                        if (online != null && online.isOnline() && qualiLoc != null) {
                            this.spawnQualiDriver(online, driver, qualiLoc);
                        }
                    });
                    this.plugin.getDebugManager().logRaceSystem(
                        "Drivers teleported to QUALIGRID for Qualifying."
                    );
                }
            } else {
                for (Driver driver : this.drivers.values()) {
                    Player player = Bukkit.getPlayer(driver.getUuid());
                    if (player != null && player.isOnline()) {
                        this.plugin.getLonelyController().updatePlayersVisibility(
                            player
                        );
                    }
                }

                if (!this.gridManager.generateGrid()) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "Failed to generate grid for Heat " + this.id
                    );
                    if (feedback != null) {
                        feedback.sendMessage("§c✗ Heat " + this.getName() + " não carregou: a pista §f" +
                            this.trackNameWS + "§c não tem GRIDs definidos (defina no /trackedit).");
                    }
                    return false;
                }

                this.plugin.getDebugManager().logRaceSystem(
                    "[LOAD DEBUG] Grid generated successfully"
                );
                int gridSlots = this.gridManager.getGridPositions().size();
                if (gridSlots < this.drivers.size() && feedback != null) {
                    feedback.sendMessage("§e⚠ Grids insuficientes em §f" + this.trackNameWS + "§e: " +
                        gridSlots + " posições para " + this.drivers.size() +
                        " pilotos — §c" + (this.drivers.size() - gridSlots) + " piloto(s) ficaram FORA do grid§e.");
                }
                int teleported = this.gridManager.teleportDriversToGrid();
                this.plugin.getDebugManager().logRaceSystem(
                    "Heat " +
                        this.id +
                        " loaded: " +
                        teleported +
                        "/" +
                        this.drivers.size() +
                        " drivers on grid"
                );
                if (teleported == 0) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "No drivers were teleported!"
                    );
                    if (feedback != null) {
                        feedback.sendMessage("§c✗ Heat " + this.getName() + " não carregou: nenhum piloto pôde ser teleportado (todos offline?).");
                    }
                    return false;
                }
            }

            for (Driver driver : this.drivers.values()) {
                Player player = Bukkit.getPlayer(driver.getUuid());
                if (player != null && player.isOnline()) {
                    this.stopTimeTrialTimer(player);
                    this.plugin.getRaceScoreboardManager().addPlayer(
                        player,
                        this
                    );
                    this.plugin.getRaceActionBarManager().addPlayer(
                        player,
                        this
                    );
                    this.plugin.getHotbarController().giveHeatHotbar(player, this);
                }
            }

            // Re-register all drivers in the lookup after reset+load
            if (this.plugin != null && this.plugin.getDriverLookup() != null) {
                for (Driver driver : this.drivers.values()) {
                    this.plugin.getDriverLookup().register(driver, this);
                }
            }

            this.setHeatState(HeatState.LOADED);

            // On load: start the event (so spectators see the countdown/live state)
            // and put every team member who is NOT the active driver into spectator
            // mode for this event. Active drivers keep racing normally. On a driver
            // swap, DriverSwapHandler flips this (outgoing → spectator, incoming →
            // stops spectating).
            if (this.round != null && this.round.getEvent() != null) {
                Events loadEvent = this.round.getEvent();
                loadEvent.ensureRunning(this.round);
                if (this.plugin.getSpectatorManager() != null) {
                    for (TeamHeatEntry entry : this.teamEntries.values()) {
                        dev.EfraGroup.formulaRacing.team.Team teamObj =
                            this.plugin.getTeamManager() != null ? this.plugin.getTeamManager().getTeam(entry.getTeamId()) : null;
                        if (teamObj == null) continue;
                        for (UUID member : teamObj.getPlayers()) {
                            if (member.equals(entry.getActiveDriverUUID())) continue;
                            Player memberPlayer = Bukkit.getPlayer(member);
                            if (memberPlayer != null && memberPlayer.isOnline()) {
                                this.plugin.getSpectatorManager().addSpectator(memberPlayer, loadEvent, true);
                            }
                        }
                    }
                }
            }

            // Spawn AI opponents as soon as the heat is loaded so they appear on the grid.
            if (this.plugin != null && this.plugin.getAIOpponentManager() != null) {
                this.plugin.getAIOpponentManager().startAIForHeat(this);
            }

            this.saveConfigIfDirty();
            var10000 = this.plugin.getDebugManager();
            var10001 = this.id;
            var10000.logRaceSystem(
                "✓ Heat " +
                    var10001 +
                    " loaded with " +
                    this.drivers.size() +
                    " drivers."
            );
            return true;
        }
    }

    public boolean startCountdown() {
        return this.startCountdown(
            this.startDelay != null ? this.startDelay : 5
        );
    }

    /**
     * Regra de progressão: um heat só pode iniciar se todos os rounds anteriores
     * do evento já estiverem FINISHED.
     */
    public Optional<Rounds> getPreviousUnfinishedRound() {
        if (this.round == null) {
            return Optional.empty();
        }
        Events event = this.round.getEvent();
        if (event == null || event.getSchedule() == null) {
            return Optional.empty();
        }
        int currentIndex = this.round.getRoundIndex();
        return event.getSchedule().getRoundsOrdered().stream()
            .filter(r -> r.getRoundIndex() < currentIndex)
            .filter(r -> r.getRoundState() != RoundState.FINISHED)
            .findFirst();
    }

    public boolean startCountdown(int seconds) {
        if (this.heatState != HeatState.LOADED) {
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " +
                    this.id +
                    " (" +
                    this.getName() +
                    ") must be LOADED to start! Current state: " +
                    String.valueOf(this.heatState)
            );
            return false;
        }
        Optional<Rounds> blockingRound = this.getPreviousUnfinishedRound();
        if (blockingRound.isPresent()) {
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " (" + this.getName() + ") não pode iniciar: o round anterior R" + blockingRound.get().getRoundIndex() + " (" + blockingRound.get().getRoundState() + ") ainda não foi finalizado."
            );
            return false;
        }
        if (this.round != null) {
            if (this.round.getRoundState() == RoundState.SETUP) {
                this.round.setRoundState(RoundState.RUNNING);
            }
        }
        DebugManager var10000 = this.plugin.getDebugManager();
        int var10001 = this.id;
        var10000.logRaceSystem(
            "[START DEBUG] Attempting to start countdown heat " +
                var10001 +
                " (current state: " +
                String.valueOf(this.heatState) +
                ") - HeatObj: " +
                System.identityHashCode(this)
        );
        if (this.heatState != HeatState.LOADED) {
            var10000 = this.plugin.getDebugManager();
            var10001 = this.id;
            var10000.logRaceSystem(
                "Heat " +
                    var10001 +
                    " must be LOADED to start! Current state: " +
                    String.valueOf(this.heatState)
            );
            return false;
        } else {
            this.plugin.getDebugManager().logRaceSystem(
                "Starting countdown for Heat " +
                    this.id +
                    " (" +
                    seconds +
                    "s)..."
            );
            if (
                this.id > 0 &&
                this.plugin != null &&
                this.plugin.getRaceEventManager() != null
            ) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateHeatFullConfig(
                        this.id,
                        this.totalLaps,
                        this.totalPits,
                        this.timeLimit,
                        this.startDelay,
                        this.maxDrivers,
                        this.lonely,
                        this.canReset,
                        this.lapReset,
                        this.collisionMode,
                        this.drsEnabled,
                        this.driverswap,
                        this.drsdowntime,
                        this.drsdownpower,
                        this.reversegrid,
                        this.deltaghosting,
                        this.pushtopass,
                        this.pushtopasspower,
                        this.realistc,
                        this.eliminationIntervalSeconds,
                        this.minimumDrivers,
                        this.rowStartDelayMs,
                        this.finalRaceTimeoutSeconds,
                        this.ErsEnabled,
                        this.heatConfig != null ? this.heatConfig.toJson() : null
                    );
                this.configDirty = false;
            }
            // A large grid may still be placing a few drivers per tick — flush the queue
            // so everybody is on the grid before the countdown starts.
            this.gridManager.placeRemainingDriversNow();
            this.setHeatState(HeatState.STARTING);
            this.gridManager.freezePlayers();
            Runnable startAction = this::startRace;
            if (this.round != null) {
                startAction = () -> this.round.getSessionLogic().start(this);
            }
            // Endurance/timed: only Final (Race) and Sprint Race rounds run the
            // clock — TimeBasedRaceSession owns the final-lap rule. Other round
            // types ignore isTimeBased entirely.
            if (this.heatConfig != null && this.heatConfig.isTimeBased()
                && this.round != null
                && (this.round.getRoundType() == RoundType.FINAL
                    || this.round.getRoundType() == RoundType.SPRINT_RACE)) {
                startAction = () -> (new dev.EfraGroup.formulaRacing.Heat.Logic.TimeBasedRaceSession(this.plugin)).start(this);
            }

            RaceCountdown countdown = new RaceCountdown(
                this.plugin,
                this,
                seconds,
                startAction
            );
            this.activeCountdown = countdown;
            countdown.start();
            return true;
        }
    }

    /**
     * Marca o evento deste heat como RUNNING sem iniciar a contagem do heat.
     * Usado pelo /heat load: carregar deve iniciar o EVENTO, não a largada — a
     * contagem fica para o /heat start.
     */
    public boolean startEvent() {
        if (this.round == null) {
            return false;
        }
        Events event = this.round.getEvent();
        return event != null && event.ensureRunning(this.round);
    }

    public void startPractice() {
        Optional<Rounds> blockingRound = this.getPreviousUnfinishedRound();
        if (blockingRound.isPresent()) {
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " (" + this.getName() + ") não pode iniciar a prática: o round anterior R" + blockingRound.get().getRoundIndex() + " (" + blockingRound.get().getRoundState() + ") ainda não foi finalizado."
            );
            return;
        }
        if (this.round != null) {
            if (this.round.getRoundState() == RoundState.SETUP) {
                this.round.setRoundState(RoundState.RUNNING);
            }
            Events ev = this.round.getEvent();
            if (ev != null && ev.getState() == EventState.SETUP) {
                ev.ensureRunning(this.round);
            }
        }
        (new PracticeSession()).start(this);
    }

    public void startQualifying() {
        (new QualifyingSession()).start(this);
    }

    public void startRace() {
        (new RaceSession(this.plugin)).start(this);
    }

    /** The countdown currently running for this heat, if any (used by the jump-start listener). */
    public RaceCountdown getActiveCountdown() {
        return this.activeCountdown;
    }

    public AtomicInteger getFinishedDriverCount() {
        return this.finishedDriverCount;
    }

    public void notifyDriverFinished(Driver driver) {
        if (driver == null) {
            return;
        }
        this.hideQuickRaceBossBar(driver.getUuid());

        int before = this.finishedDriverCount.incrementAndGet();
        this.plugin.getDebugManager().logRaceSystem(
            "[FINAL RACE] Driver finished check: " + before + "/" + this.drivers.size()
        );

        if (before == 1) {
            this.startFinalRaceBossbar();
        }

        if (before >= this.drivers.size()) {
            this.cancelFinalRaceBossbar();
            this.finishHeat();
        }
    }

    private void startFinalRaceBossbar() {
        if (this.plugin == null) {
            return;
        }

        if (!this.isDriverRaceSessionActive()) {
            return;
        }

        HeatConfig config = this.getHeatConfig();
        if (config != null && !config.isFinalRaceBossbarEnabled()) {
            return;
        }

        synchronized (this.finalRaceBossbarLock) {
            if (this.finalRaceBossbarActive) {
                return;
            }
            this.finalRaceBossbarActive = true;
        }

        int timeout = Math.max(10, this.getFinalRaceTimeoutSeconds());
        this.finalRaceRemainingSeconds.set(timeout);

        // Folia: create BossBar synchronously on main thread, then schedule updates.
        SchedulerHelper.runTask(this.plugin, () -> {
            synchronized (this.finalRaceBossbarLock) {
                if (!this.finalRaceBossbarActive) {
                    return;
                }

                List<Player> recipients = new ArrayList<>();
                for (UUID uuid : this.drivers.keySet()) {
                    Player player = Bukkit.getPlayer(uuid);
                    if (player != null && player.isOnline()) {
                        recipients.add(player);
                    }
                }

                this.finalRaceBossbar = Bukkit.createBossBar(
                    "Race will Finish in: " + timeout + "s",
                    BarColor.RED,
                    BarStyle.SOLID
                );
                this.finalRaceBossbar.setProgress(1.0);

                for (Player player : recipients) {
                    if (player != null && player.isOnline()) {
                        this.finalRaceBossbar.addPlayer(player);
                    }
                }

                Events event = (this.round != null) ? this.round.getEvent() : null;
                if (event != null && this.plugin.getSpectatorManager() != null) {
                    for (UUID specId : this.plugin.getSpectatorManager().getSpectatorsInEvent(event.getId())) {
                        Player specPlayer = Bukkit.getPlayer(specId);
                        if (specPlayer != null && specPlayer.isOnline()) {
                            this.finalRaceBossbar.addPlayer(specPlayer);
                            this.finalRaceBossbarRecipients.add(specId);
                        }
                    }
                }

                this.plugin.getDebugManager().logRaceSystem(
                    "[FINAL RACE] Bossbar created on main thread for heat id=" + this.id + " timeout=" + timeout
                );
            }

            // Schedule the countdown task. The handle MUST be stored: without
            // it the task leaked forever and, after a heat restart, the old
            // timer decremented the shared counter a second time per second
            // (bossbar at 2× speed, finishHeat firing early).
            this.finalRaceBossbarTask = SchedulerHelper.runTaskTimer(this.plugin, () -> {
                int remaining;
                synchronized (this.finalRaceBossbarLock) {
                    if (!this.finalRaceBossbarActive) {
                        return;
                    }

                    int current = this.finalRaceRemainingSeconds.get();
                    if (current <= 0) {
                        this.cancelFinalRaceBossbarLocked();
                        this.finishHeat();
                        return;
                    }

                    remaining = current - 1;
                    this.finalRaceRemainingSeconds.set(remaining);
                }

                String title = "Race will Finish in: " + remaining + "s";
                if (this.finalRaceBossbar != null) {
                    this.finalRaceBossbar.setTitle(title);
                    double progress = (double) (timeout - remaining) / (double) timeout;
                    this.finalRaceBossbar.setProgress(progress);
                }
            }, 20L, 20L);
        });

        this.plugin.getDebugManager().logRaceSystem(
            "[FINAL RACE] Bossbar start requested for heat id=" + this.id + " timeout=" + timeout
        );
    }

    private void cancelFinalRaceBossbar() {
        synchronized (this.finalRaceBossbarLock) {
            this.cancelFinalRaceBossbarLocked();
        }
    }

    private void cancelFinalRaceBossbarLocked() {
        if (!this.finalRaceBossbarActive) {
            return;
        }

        this.finalRaceBossbarActive = false;

        if (this.finalRaceBossbar != null) {
            this.finalRaceBossbar.removeAll();
            this.finalRaceBossbar = null;
        }

        if (this.finalRaceBossbarTask != null) {
            this.finalRaceBossbarTask.cancel();
            this.finalRaceBossbarTask = null;
        }

        this.finalRaceBossbarRecipients.clear();
    }

    private boolean isDriverRaceSessionActive() {
        return this.heatState == HeatState.RACING
            && this.drivers != null
            && !this.drivers.isEmpty();
    }

    public boolean passLap(Driver driver) {
        boolean result = this.round != null
            ? this.round.getSessionLogic().passLap(this, driver)
            : (new RaceSession(this.plugin)).passLap(this, driver);
        if (result) {
            DeltaGhostingController.checkDeltas(this.plugin, this, driver);
            this.handleEnduranceFinalLap(driver);
        }
        return result;
    }

    public boolean passLap(
        Driver driver,
        Location from,
        Location to,
        RegionBox region
    ) {
        boolean result = this.round != null
            ? this.round.getSessionLogic().passLap(
                  this,
                  driver,
                  from,
                  to,
                  region
              )
            : (new RaceSession(this.plugin)).passLap(
                  this,
                  driver,
                  from,
                  to,
                  region
              );
        if (result) {
            DeltaGhostingController.checkDeltas(this.plugin, this, driver);
            this.handleEnduranceFinalLap(driver);
        }
        return result;
    }

    /**
     * Endurance (timed) heats: after the time runs out, every driver completes
     * the lap they are on and then runs ONE more lap — the final lap. The first
     * line crossing after the flag marks the driver as being on the final lap;
     * the next crossing finishes them. The heat ends when the last active
     * driver crosses (or DNFs).
     */
    private void handleEnduranceFinalLap(Driver driver) {
        HeatConfig config = this.getHeatConfig();
        if (
            config == null ||
            !config.isTimeBased() ||
            !config.isLastLapTriggered() ||
            driver.isFinished() ||
            driver.isDnf()
        ) {
            return;
        }

        if (driver.isFinalLapActive() && !config.isRaceFinishedForAll()) {
            // Before the leader starts the final lap for everyone, a driver
            // crossing the line is NOT finishing his race — he's just completing
            // whatever lap he's on. (finalLapActive is only true in this window
            // if it was stale from a previous state; the normal flow sets it for
            // all simultaneously when the leader crosses.)
            return;
        }
        if (driver.isFinalLapActive()) {
            // This crossing completed the final lap — the driver is done.
            // (The leader's crossing that STARTS the final lap doesn't hit this
            // branch: finalLapActive is only set true by that very crossing, so
            // the leader finishes on their NEXT crossing, like everyone else.)
            // CRITICAL: notifyDriverFinished (inside finishDriver) is the SINGLE
            // authority that increments finishedDriverCount. Incrementing here too
            // double-counted every endurance finisher (heat ended at ~50% of the
            // field, positions 1,3,5...). Only assign the position here and let
            // finishDriver fail cleanly if mandatory pits are missing.
            driver.setFinalLapActive(false);
            int finishPos = this.finishedDriverCount.get() + 1;
            driver.setPosition(finishPos);
            boolean finished = DriverFinishUtils.finishDriver(driver, this, this.plugin);
            if (!finished) {
                // Mandatory pits missing: un-finish so the driver can recover
                // (cross again after pitting) instead of becoming a zombie.
                driver.setFinalLapActive(true);
                driver.setFinished(false);
                this.updateLivePositions();
                return;
            }
            this.updateLivePositions();
            if (this.drivers.values().stream().allMatch(d -> d.isFinished() || d.isDnf())) {
                this.finishHeat();
            }
        } else if (driver.getPosition() == 1) {
            // Only the LEADER crossing after the flag starts the final lap for
            // everyone (F1/timed-race rule): time hits 0:00 stuck, the leader
            // crosses the line, and only THEN the final lap begins for all.
            config.setRaceFinishedForAll(true);
            for (Driver d : this.drivers.values()) {
                if (d.isFinished() || d.isDnf()) continue;
                d.setFinalLapActive(true);
                Player p = Bukkit.getPlayer(d.getUuid());
                if (p != null && p.isOnline()) {
                    String langCode = this.plugin.getDatabaseManager().getPlayerLanguage(p.getUniqueId());
                    TitleHelper.sendThemedTitle(p,
                        this.plugin.getTranslation("endurance_final_lap_title", langCode, new String[0]),
                        this.plugin.getTranslation("endurance_final_lap_subtitle", langCode, new String[0]),
                        5, 40, 10);
                }
            }
            this.plugin.getDebugManager().logRaceSystem(
                "[TIME-BASED] Leader crossed after the flag — FINAL LAP started for all (Heat " + this.id + ")"
            );
        }
        // Non-leaders crossing after the flag (before the leader): nothing — they
        // keep racing normally until the leader's crossing starts the final lap.
    }

    public void finishHeat() {
        this.finishHeat(true);
    }

    public void finishHeat(boolean teleportToSpawn) {
        // Mark offline (never-reconnected) drivers as DNF so the race can finish
        if (this.heatState == HeatState.RACING) {
            for (Driver drv : new java.util.ArrayList<>(this.drivers.values())) {
                if (drv != null && !drv.isFinished() && !drv.isDnf() && org.bukkit.Bukkit.getPlayer(drv.getUuid()) == null) {
                    drv.setDnf(true);
                }
            }
        }
        // Delta ghosting: zera os pares registrados deste heat (os pilotos
        DeltaGhostingController.clearDeltaGhosts(this);
        // DRS: stop this heat's polling loop and restore/clear its state
        // (active boost, arming, boss bars) right away.
        if (this.plugin.getDRS() != null) {
            this.plugin.getDRS().stopDrsTask(this);
        }
        if (
            this.heatState != HeatState.RACING &&
            this.heatState != HeatState.PRACTICE &&
            this.heatState != HeatState.QUALIFYING
        ) {
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " is not in race, practice or quali!"
            );
        } else {
            java.util.List<java.util.UUID> driverUUIDs =
                new java.util.ArrayList<>(this.drivers.keySet());
            if (this.plugin.getRegionListener() != null) {
                this.plugin.getRegionListener().cleanupHeatPlayers(driverUUIDs);
            }
            this.plugin.getLonelyController().clearGhostForPlayers(
                this.drivers.keySet()
            );
            if (this.plugin != null && this.plugin.getDriverLookup() != null) {
                for (UUID uuid : driverUUIDs) {
                    this.plugin.getDriverLookup().unregister(uuid);
                }
            }
            if (this.plugin != null && this.plugin.getLightningRodListener() != null) {
                for (UUID uuid : driverUUIDs) {
                    this.plugin.getLightningRodListener().removeRodForPlayer(uuid);
                }
            }
            if (
                this.heatState == HeatState.RACING &&
                this.totalPits != null &&
                this.totalPits > 0
            ) {
                this.validateMandatoryPits();
            }

            this.setHeatState(HeatState.FINISHED);
            this.endTime = Instant.now();
            this.cancelFinalRaceBossbar();
            this.stopSessionTimer();
            this.updateLivePositions();
            if (this.plugin.getPitStopManager() != null) {
                this.plugin.getPitStopManager().clearForHeat(this.drivers.keySet());
            }

            this.gridManager.clear();
            // Despawn any AI-controlled boats so they don't leak after the heat ends.
            if (this.plugin.getAIOpponentManager() != null) {
                this.plugin.getAIOpponentManager().stopAIForHeat(this.id);
            }
            if (this.plugin.getPacketSender() != null) {
                long now = System.currentTimeMillis();
                for (Driver driver : this.drivers.values()) {
                    if (!driver.isFinished() && !driver.isDnf()) {
                        driver.setEndTime(now);
                        driver.setDnf(true);
                    }
                }

                SchedulerHelper.runAsync(this.plugin, () -> {
                    Map<UUID, Boolean> lonelyStates = new HashMap();

                    for (UUID uuid : driverUUIDs) {
                        boolean dbLonely =
                            this.plugin.getDatabaseManager().getLonelyModePlayer(
                                uuid
                            );
                        lonelyStates.put(uuid, dbLonely);
                    }

                    SchedulerHelper.runTask(this.plugin, () -> {
                        for (Map.Entry<
                            UUID,
                            Boolean
                        > entry : lonelyStates.entrySet()) {
                            Player p = Bukkit.getPlayer((UUID) entry.getKey());
                            if (p != null && p.isOnline()) {
                                this.plugin.getLonelyController().setLonelyMode(
                                    p,
                                    (Boolean) entry.getValue()
                                );
                            }
                        }
                    });
                });
            }

            for (Driver driver : this.drivers.values()) {
                Player player = Bukkit.getPlayer(driver.getUuid());
                if (player != null && player.isOnline()) {
                    if (this.plugin.getPTP() != null) {
                        this.plugin.getPTP().disablePTP(player, driver);
                    }
                    this.clearTimeTrialActionBar(player);
                }
            }

            SchedulerHelper.runTaskLater(
                this.plugin,
                () -> {
                    this.plugin.getRaceScoreboardManager().removeHeat(this);
                    this.plugin.getRaceActionBarManager().removeHeat(this);
                },
                60L
            );
            if (
                this.plugin != null &&
                this.id > 0 &&
                this.plugin.getRaceEventManager() != null
            ) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateHeatTimes(this.id, this.startTime, this.endTime);
            }

            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " finished!"
            );
            this.displayFinalStandings();

            if (this.round != null) {
                this.plugin.getDebugManager().logRaceSystem(
                    "Heat " + this.id + " finished (roundId=" + this.round.getId() + ") — no auto-advance; next heat awaits manual start."
                );
                this.round.onHeatFinished();

                // QuickRace (/race create and /voterace): when the single FINAL
                // round/heat ends, finish the round and event automatically.
                Events event = this.round.getEvent();
                if (event != null && event.getDisplayName() != null
                        && event.getDisplayName().startsWith("QuickRace_")) {
                    boolean allHeatsFinished = this.round.getHeats().values().stream()
                            .allMatch(h -> h.getHeatState() == HeatState.FINISHED);
                    boolean isLastRound = this.round.getRoundIndex() >= event.getEventSchedule().getRoundCount();
                    if (allHeatsFinished && isLastRound
                            && this.round.getRoundState() != RoundState.FINISHED) {
                        this.round.finishRound();
                    }
                    if (this.round.getRoundState() == RoundState.FINISHED) {
                        event.finish();
                    }
                }
            }
            // Per-driver finish teleport lives ONLY in
            // RaceCheckpointListener.teleportToSpectatorArea (finishPos → finishAll
            // → stay put). finishHeat must NOT teleport again — that yanked drivers
            // off their podium spot. Only unfinished online drivers (DNF'd by the
            // heat ending) get sent to the track spawn so they aren't stranded.
            if (teleportToSpawn) {
                Location targetLoc =
                    this.plugin.getTrackIntegrationManager().getTrackSpawn(
                        this.trackNameWS
                    );
                if (targetLoc != null) {
                    Location finalTargetLoc = targetLoc;
                    for (Driver d : this.drivers.values()) {
                        if (!d.isFinished()) {
                            Player p = Bukkit.getPlayer(d.getUuid());
                            if (p != null && p.isOnline()) {
                                SchedulerHelper.runTaskFor(this.plugin, p, () -> {
                                    this.plugin.getAPI().recoverPlayerBoatState(p);
                                    SchedulerHelper.teleportAsync(this.plugin, p, finalTargetLoc);
                                });
                            }
                        }
                    }
                }
            }
        }
    }

    private void displayFinalStandings() {
        List<Driver> results = new ArrayList(this.drivers.values());
        if (this.isElimination()) {
            results.sort((d1, d2) -> Long.compare(d2.getTotalTime(), d1.getTotalTime()));
        } else if (
            this.previousState != HeatState.QUALIFYING &&
            this.previousState != HeatState.PRACTICE
        ) {
            results.sort((d1, d2) -> {
                int g1 = this.getFinalRaceGroup(d1);
                int g2 = this.getFinalRaceGroup(d2);
                if (g1 != g2) {
                    return Integer.compare(g1, g2);
                }

                if (g1 == 0) {
                    return Integer.compare(d1.getPosition(), d2.getPosition());
                }

                int lapCompare = Integer.compare(
                    d2.getLapCount(),
                    d1.getLapCount()
                );
                if (lapCompare != 0) {
                    return lapCompare;
                }

                int cpCompare = Integer.compare(
                    d2.getCheckpointsReached(),
                    d1.getCheckpointsReached()
                );
                if (cpCompare != 0) {
                    return cpCompare;
                }

                Long time1 = d1.getAbsoluteTimeAtProgress(
                    d1.getLapCount(),
                    d1.getCheckpointsReached()
                );
                Long time2 = d2.getAbsoluteTimeAtProgress(
                    d2.getLapCount(),
                    d2.getCheckpointsReached()
                );
                if (time1 != null && time2 != null) {
                    int timeCompare = Long.compare(time1, time2);
                    if (timeCompare != 0) {
                        return timeCompare;
                    }
                }

                return Long.compare(d1.getTotalTime(), d2.getTotalTime());
            });
        } else {
            results.sort((d1, d2) -> {
                long t1 =
                    d1.getFastestLap() != null
                        ? d1.getFastestLap().getLapTime()
                        : Long.MAX_VALUE;
                long t2 =
                    d2.getFastestLap() != null
                        ? d2.getFastestLap().getLapTime()
                        : Long.MAX_VALUE;
                return Long.compare(t1, t2);
            });
        }

        for (int i = 0; i < results.size(); ++i) {
            ((Driver) results.get(i)).setPosition(i + 1);
        }

        EventAnnouncements announcements =
            this.round != null && this.round.getEvent() != null
                ? this.round.getEvent().getAnnouncements()
                : this.plugin.getEventAnnouncements();
        announcements.broadcastFinalStandings(
            this,
            results,
            this.previousState
        );

        for (Driver d : results) {
            if (this.plugin != null && d.getId() > 0) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .updateDriverPosition(d.getId(), d.getPosition());
            }
        }
    }

    public void resetHeat() {
        // Delta ghosting: zera os pares registrados deste heat.
        DeltaGhostingController.clearDeltaGhosts(this);
        // If it was running, force stop
        if (this.heatState != HeatState.SETUP &&
                this.heatState != HeatState.FINISHED &&
                this.heatState != HeatState.PRACTICE) {

            EventAnnouncements announcements =
                    this.round != null && this.round.getEvent() != null
                            ? this.round.getEvent().getAnnouncements()
                            : this.plugin.getEventAnnouncements();
            announcements.broadcastSessionCancelled(this);

            for (Driver driver : this.drivers.values()) {
                Player player = Bukkit.getPlayer(driver.getUuid());
                if (player != null && player.isOnline()) {
                    this.clearTimeTrialActionBar(player);
                }
            }
        } else {
            DebugManager var10000 = this.plugin.getDebugManager();
            int var10001 = this.id;
            var10000.logRaceSystem(
                    "Heat " + var10001 + " in progress (" + String.valueOf(this.heatState) +
                            ") - forcing stop before reset..."
            );
            if (this.heatState != HeatState.PRACTICE) {
                EventAnnouncements announcements =
                        this.round != null && this.round.getEvent() != null
                                ? this.round.getEvent().getAnnouncements()
                                : this.plugin.getEventAnnouncements();
                announcements.broadcastSessionCancelled(this);

                for (Driver driver : this.drivers.values()) {
                    Player player = Bukkit.getPlayer(driver.getUuid());
                    if (player != null && player.isOnline()) {
                        this.clearTimeTrialActionBar(player);
                    }
                }
            }

            this.forceFinishWithoutSave();
            if (this.heatState != HeatState.FINISHED) {
                this.setHeatStateForLoad(HeatState.FINISHED);
            }
        }

        // Clear timers and managers
        this.stopSessionTimer();
        if (this.plugin.getPitStopManager() != null) {
            this.plugin.getPitStopManager().clearForHeat(this.drivers.keySet());
        }
        this.gridManager.clear();
        this.plugin.getRaceActionBarManager().removeHeat(this);
        this.plugin.getRaceScoreboardManager().removeHeat(this);

        // Reset internal variables
        this.startTime = null;
        this.endTime = null;
        this.fastestLapUUID = null;
        this.finishedDriverCount.set(0);
        if (this.startPositions != null) this.startPositions.clear();
        if (this.livePositions != null) this.livePositions.clear();

        // Complete driver reset
        for (Driver driver : this.drivers.values()) {
            driver.reset();                // clears laps, pits, etc.
            driver.resetLagFlags();        // ensures lagStart/lagEnd are reset
            driver.setCheckpointsReached(0);
            driver.setFinished(false);
            driver.setDnf(false);
            driver.setFinalLapActive(false); // endurance: no stale final-lap state

            Player player = Bukkit.getPlayer(driver.getUuid());
            if (player != null && player.isOnline()) {
                boolean dbLonely =
                        this.plugin.getDatabaseManager().getLonelyModePlayer(player.getUniqueId());
                this.plugin.getLonelyController().setLonelyMode(player, dbLonely);
            }
        }

        // Limpa apenas os flags de runtime do HeatConfig: um heat que rodou (ou
        // abortou) uma sessão de endurance não pode manter lastLapTriggered=true,
        // senão a próxima largada encerra todos (IA inclusive) em duas passagens.
        // A config persistida (timed, fuel, ERS, F1 start, checkered flag...) é mantida.
        if (this.getHeatConfig() != null) {
            this.getHeatConfig().resetRuntimeState();
        }

        // Remove rods from players
        if (this.plugin != null && this.plugin.getLightningRodListener() != null) {
            for (UUID uuid : this.drivers.keySet()) {
                this.plugin.getLightningRodListener().removeRodForPlayer(uuid);
            }
        }

        // Clear lookup so it doesn't stay stuck to the old Heat
        if (this.plugin != null && this.plugin.getDriverLookup() != null) {
            for (UUID uuid : this.drivers.keySet()) {
                this.plugin.getDriverLookup().unregister(uuid);
            }
        }

        // Return to initial state
        if (this.heatState != HeatState.SETUP) {
            this.setHeatStateForLoad(HeatState.SETUP);
        }
        this.plugin.getDebugManager().logRaceSystem(
                "✓ Heat " + this.id + " reset to initial state."
        );
    }


    public long getSessionTimeRemaining() {
        if (this.startTime == null) {
            return this.timeLimit != null && this.timeLimit > 0
                ? (long) this.timeLimit * 1000L
                : -1L;
        } else if (this.timeLimit != null && this.timeLimit > 0) {
            long elapsed =
                System.currentTimeMillis() - this.startTime.toEpochMilli();
            long limitMs = (long) this.timeLimit * 1000L;
            return Math.max(0L, limitMs - elapsed);
        } else {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Per-driver session clock (TimingSystem parity): each driver gets the full
     * timeLimit measured from THEIR OWN startTime, not from the heat start.
     * Used for qualifying/endurance time checks per driver.
     *
     * @return remaining ms for this driver, Long.MAX_VALUE if no limit,
     *         -1 if the driver hasn't started yet (no startTime)
     */
    public long getDriverTimeRemaining(dev.EfraGroup.formulaRacing.Participant.Driver driver) {
        if (driver == null) return Long.MAX_VALUE;
        if (this.timeLimit == null || this.timeLimit <= 0) return Long.MAX_VALUE;
        Long start = driver.getStartTime();
        if (start == null) return -1L;
        long limitMs = (long) this.timeLimit * 1000L;
        long elapsed = System.currentTimeMillis() - start;
        return Math.max(0L, limitMs - elapsed);
    }

    /** True if this driver's personal clock has run out (TimingSystem's timeIsOver). */
    public boolean isDriverTimeOver(dev.EfraGroup.formulaRacing.Participant.Driver driver) {
        long remaining = getDriverTimeRemaining(driver);
        return remaining == 0L;
    }

    /** @deprecated */
    @Deprecated
    public long getPracticeTimeRemaining() {
        return this.getSessionTimeRemaining();
    }

    public void clearTimeTrialActionBar(Player player) {
        if (this.plugin.getTimeTrialDuelsAction() != null) {
            this.plugin.getTimeTrialDuelsAction().stopAll(player);
        }
    }

    public void stopTimeTrialTimer(Player player) {
        if (this.plugin.getTimerUtils() != null) {
            this.plugin.getTimerUtils().stopTimer(player);
            if (this.plugin.getWolfTimingService() != null) {
                this.plugin.getWolfTimingService().abort(player.getUniqueId(), true);
            }
            this.plugin.getDebugManager().logRaceSystem(
                "[RACE DEBUG] Time Trial timer stopped for " +
                    player.getName()
            );
        }
    }

    private void forceFinishWithoutSave() {
        this.gridManager.unfreezePlayers();

        for (Driver driver : this.drivers.values()) {
            Player player = Bukkit.getPlayer(driver.getUuid());
            if (player != null && player.isOnline()) {
                this.plugin.getRaceScoreboardManager().removePlayer(player);
                this.plugin.getRaceActionBarManager().removePlayer(player);
                if (this.plugin.getPacketSender() != null) {
                    this.plugin.getLonelyController().setLonelyMode(
                        player,
                        false
                    );
                }
            }
        }

        this.plugin.getDebugManager().logRaceSystem(
            "Heat " +
                this.id +
                " force finished (without saving results)"
        );
    }

    public boolean setDriverPosition(Driver driver, int newStartPosition) {
        if (
            this.heatState != HeatState.SETUP &&
            this.heatState != HeatState.LOADED
        ) {
            return false;
        } else if (
            newStartPosition >= 1 && newStartPosition <= this.drivers.size()
        ) {
            int prevPos = driver.getStartPosition();
            if (prevPos == newStartPosition) {
                return false;
            } else {
                for (Driver d : this.drivers.values()) {
                    int currentStart = d.getStartPosition();
                    if (newStartPosition < prevPos) {
                        if (
                            currentStart >= newStartPosition &&
                            currentStart < prevPos &&
                            !d.getUuid().equals(driver.getUuid())
                        ) {
                            d.setStartPosition(currentStart + 1);
                            d.setPosition(currentStart + 1);
                        }
                    } else if (
                        newStartPosition > prevPos &&
                        currentStart > prevPos &&
                        currentStart <= newStartPosition &&
                        !d.getUuid().equals(driver.getUuid())
                    ) {
                        d.setStartPosition(currentStart - 1);
                        d.setPosition(currentStart - 1);
                    }
                }

                driver.setStartPosition(newStartPosition);
                driver.setPosition(newStartPosition);
                this.reorderGrid();
                if (
                    this.plugin != null &&
                    this.id > 0 &&
                    this.plugin.getRaceEventManager() != null
                ) {
                    Map<UUID, Integer> positions = new HashMap();

                    for (Driver d : this.drivers.values()) {
                        positions.put(d.getUuid(), d.getStartPosition());
                    }

                    this.plugin.getRaceEventManager()
                        .getDatabaseManager()
                        .updateHeatGridPositions(this.id, positions);
                }

                return true;
            }
        } else {
            return false;
        }
    }

    private void spawnQualiDriver(Player player, Driver driver, Location gridLoc) {
        this.plugin.getLonelyController().updatePlayersVisibility(player);
        // Folia: all player-entity work must run on the player's region thread.
        // 1) Dismount and delete any boat the player is currently riding FIRST —
        //    teleporting a player who is still a passenger of a boat is unreliable
        //    (the rider keeps being synced back to the boat, while the old boat is
        //    deleted anyway), so a driver who arrived at the quali grid sitting in a
        //    boat ended up without the new one. This is the same ordering fix that
        //    GridManager#spawnBoatWithTrackConfig uses for race/sprint/final grids.
        // 2) Then teleport the (now boatless) player and WAIT for completion so the
        //    player is already in the quali grid region before the spawn runs. The old
        //    fire-and-forget teleport + immediate spawn ran on the player's OLD region
        //    thread and threw "Cannot add entity off-main thread" when the quali grid
        //    was in another region than the player.
        SchedulerHelper.runTaskFor(this.plugin, player, () -> {
            if (!player.isOnline()) {
                return;
            }
            this.plugin.getAPI().recoverPlayerBoatState(player);
            SchedulerHelper.teleportAsync(player, gridLoc).thenAccept(success -> {
                if (Boolean.TRUE.equals(success) && player.isOnline()) {
                    SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                        if (!player.isOnline()) {
                            return;
                        }
                        if (this.plugin.getPacketSender() != null) {
                            this.plugin.getPacketSender().resetBoatUtilsToVanilla(player);
                            this.plugin.getPacketSender().applyBoatUtilsToPlayer(player, this.trackNameWS);
                            this.applyCollisionModeToPlayer(player);
                        }
                        // Apply track game time (day/night cycle)
                        this.plugin.applyTrackGameTime(player, this.trackNameWS);
                        boolean collidable = this.collisionMode != CollisionMode.DISABLED;
                        this.plugin.getAPI().spawnBoatAt(player, gridLoc, false, true, false, collidable);
                        // updatePlayersVisibility ran before the boat existed, and addPassenger
                        // does NOT fire VehicleEnterEvent, so re-apply the visibility/collision
                        // policy now that the driver is actually seated (same as the race grid).
                        this.plugin.getLonelyController().updatePlayersVisibility(player);
                    });
                } else {
                    this.plugin.getDebugManager().logRaceSystem(
                        "[QUALI] Falha ao teleportar " + player.getName() + " para o quali grid — sem barco."
                    );
                }
            });
        });
    }

    public boolean addDriver(UUID uuid, int gridPosition) {
        if (this.drivers.containsKey(uuid)) {
            plugin.getLogger().info("[Heat] Cannot add driver " + uuid + " to heat " + this.id + ": already registered");
            return false;
        } else {
            int maxAllowed = this.getMaxDriversLimit();
            plugin.getLogger().info("[Heat] Adding driver " + uuid + " to heat " + this.id + " (current: " + this.drivers.size() + "/" + maxAllowed + ", maxDrivers: " + this.maxDrivers + ", grids: " + (this.trackNameWS != null ? plugin.getTrackIntegrationManager().getGridPositionCount(this.trackNameWS) : "null") + ")");
            if (this.drivers.size() >= maxAllowed) {
                plugin.getLogger().warning("[Heat] Cannot add driver " + uuid + " to heat " + this.id + ": heat is full (" + this.drivers.size() + "/" + maxAllowed + ")");
                return false;
            }
            if (this.round != null) {
                for (Heats heat : this.round.getHeats().values()) {
                    if (heat != this && heat.getDrivers().containsKey(uuid)) {
                        DebugManager var10000 = this.plugin.getDebugManager();
                        String var10001 = String.valueOf(uuid);
                        var10000.logRaceSystem(
                            "Attempt to add driver " +
                                var10001 +
                                " to multiple heats in round " +
                                this.round.getId()
                        );
                        return false;
                    }
                }
            }

            Driver driver = new Driver(uuid, this.id, gridPosition);
            this.drivers.put(uuid, driver);
            if (this.plugin != null && this.plugin.getDriverLookup() != null) {
                this.plugin.getDriverLookup().register(driver, this);
            }
            if (
                this.plugin != null &&
                this.id > 0 &&
                this.plugin.getRaceEventManager() != null
            ) {
                this.plugin.getRaceEventManager()
                    .getDatabaseManager()
                    .createDriver(driver);
            }

            return true;
        }
    }

    public void addDriverDirect(Driver driver) {
        this.drivers.put(driver.getUuid(), driver);
        if (this.plugin != null && this.plugin.getDriverLookup() != null) {
            this.plugin.getDriverLookup().register(driver, this);
        }
    }

    public boolean removeDriver(UUID uuid) {
        Driver removedDriver = this.drivers.remove(uuid);
        if (removedDriver != null) {
            DeltaGhostingController.removeHeatDriver(removedDriver);
        }
        this.plugin.getLonelyController().clearGhost(uuid);
        if (this.plugin != null && this.plugin.getDriverLookup() != null) {
            this.plugin.getDriverLookup().unregister(uuid);
        }
        return removedDriver != null;
    }

    private int getFinalRaceGroup(Driver driver) {
        if (driver.isDnf()) {
            return 2;
        }

        return driver.isFinished() ? 0 : 1;
    }

    public void handleLateJoin(Player player) {
        if (this.drivers.containsKey(player.getUniqueId())) {
            DebugManager var10000 = this.plugin.getDebugManager();
            String var10001 = player.getName();
            var10000.logRaceSystem(
                "Processing late join of " +
                    var10001 +
                    " to Heat " +
                    this.id
            );

            // Only add scoreboard if the heat is already loaded or in progress
            if (this.heatState != HeatState.IDLE && this.heatState != HeatState.SETUP) {
                this.plugin.getRaceScoreboardManager().addPlayer(player, this);
                this.plugin.getRaceActionBarManager().addPlayer(player, this);
            }

            this.stopTimeTrialTimer(player);
            this.plugin.getHotbarController().giveHeatHotbar(player, this);
            if (this.plugin.getPacketSender() != null) {
                this.plugin.getPacketSender().applyBoatUtilsToPlayer(
                    player,
                    this.trackNameWS
                );
                this.applyCollisionModeToPlayer(player);
            }

            if (
                this.heatState != HeatState.IDLE &&
                this.heatState != HeatState.SETUP &&
                this.heatState != HeatState.LOADED &&
                this.heatState != HeatState.FINISHED
            ) {
                if (
                    this.heatState != HeatState.RACING &&
                    this.heatState != HeatState.STARTING
                ) {
                    if (
                        !this.isLonely() &&
                        this.heatState != HeatState.PRACTICE &&
                        this.heatState != HeatState.QUALIFYING
                    ) {
                        Driver driver = (Driver) this.drivers.get(
                            player.getUniqueId()
                        );
                        if (driver != null) {
                            if (driver.getStartPosition() <= 0) {
                                driver.setStartPosition(this.drivers.size());
                            }

                            if (!this.startPositions.contains(driver)) {
                                this.startPositions.add(driver);
                                this.livePositions.add(driver);
                            }

                            this.gridManager.teleportDriver(driver);
                            // Apply track game time (day/night cycle) for grid teleport
                            this.plugin.applyTrackGameTime(player, this.trackNameWS);
                            var10000 = this.plugin.getDebugManager();
                            var10001 = player.getName();
                            var10000.logRaceSystem(
                                "Player " +
                                    var10001 +
                                    " teleported to GRID (P" +
                                    driver.getStartPosition() +
                                    ")."
                            );
                        }
                    } else {
                        Location spawnLoc =
                            this.plugin.getDatabaseManager().getTrackSpawn(
                                this.trackNameWS
                            );
                        if (spawnLoc != null) {
                            // Folia: wait for the teleport before spawning, so the boat is
                            // created on the spawn region's thread and at the right location.
                            SchedulerHelper.teleportAsync(this.plugin, player, spawnLoc).thenAccept(success -> {
                                if (Boolean.TRUE.equals(success) && player.isOnline()) {
                                    SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                                        if (!player.isOnline()) {
                                            return;
                                        }
                                        // Apply track game time (day/night cycle)
                                        this.plugin.applyTrackGameTime(player, this.trackNameWS);
                                        boolean collidable = this.collisionMode != CollisionMode.DISABLED;
                                        this.plugin.getAPI().spawnBoatAt(
                                            player,
                                            spawnLoc,
                                            false,
                                            false,
                                            false,
                                            collidable
                                        );
                                        this.plugin.getLonelyController().updatePlayersVisibility(
                                            player
                                        );
                                        this.plugin.getDebugManager().logRaceSystem(
                                            "Player " +
                                                player.getName() +
                                                " teleported to Practice/Quali spawn."
                                        );
                                    });
                                } else {
                                    this.plugin.getDebugManager().logRaceSystem(
                                        "[LATEJOIN] Falha ao teleportar " + player.getName() + " para o spawn — sem barco."
                                    );
                                }
                            });
                        }
                    }
                } else {
                    if (this.drivers.containsKey(player.getUniqueId())) {
                        // Reattach (rejoin) path for kept-offline drivers
                        Driver d = this.drivers.get(player.getUniqueId());
                        if (d != null) d.setOffline(false);
                        if (this.plugin.getRaceScoreboardManager() != null) {
                            this.plugin.getRaceScoreboardManager().addPlayer(player, this);
                        }
                        if (this.plugin.getRaceActionBarManager() != null) {
                            this.plugin.getRaceActionBarManager().addPlayer(player, this);
                        }
                        this.stopTimeTrialTimer(player);
                        this.plugin.getHotbarController().giveHeatHotbar(player, this);
                        if (this.plugin.getPacketSender() != null) {
                            this.plugin.getPacketSender().applyBoatUtilsToPlayer(player, this.trackNameWS);
                            this.applyCollisionModeToPlayer(player);
                        }
                        org.bukkit.Location tLoc = (d != null && d.getLastLocation() != null) ? d.getLastLocation() : this.plugin.getDatabaseManager().getTrackSpawn(this.trackNameWS);
                        if (tLoc != null) {
                            final org.bukkit.Location finalLoc = tLoc.clone();
                            SchedulerHelper.teleportAsync(this.plugin, player, finalLoc).thenAccept(success -> {
                                if (Boolean.TRUE.equals(success) && player.isOnline()) {
                                    SchedulerHelper.runTaskFor(this.plugin, player, () -> {
                                        if (!player.isOnline()) return;
                                        boolean collidable = this.collisionMode != CollisionMode.DISABLED;
                                        this.plugin.getAPI().spawnBoatAt(player, finalLoc, false, false, false, collidable);
                                        this.plugin.getLonelyController().updatePlayersVisibility(player);
                                    });
                                }
                            });
                        }
                        player.sendMessage(
                            String.valueOf(ChatColor.GREEN) +
                                "✓ Você reconectou à corrida!"
                        );
                    } else {
                        this.plugin.getDebugManager().logRaceSystem(
                            "Player " +
                                player.getName() +
                                " tried to join during RACING/STARTING. Blocked."
                        );
                        player.sendMessage(
                            String.valueOf(ChatColor.RED) +
                                "⚠ You cannot join a race that is already in progress!"
                        );
                    }
                }
            }
        }
    }

    public void handleLateLeave(Player player) {
        DebugManager var10000 = this.plugin.getDebugManager();
        String var10001 = player.getName();
        var10000.logRaceSystem(
            "Processing leave of " + var10001 + " from Heat " + this.id
        );
        SchedulerHelper.runTaskFor(this.plugin, player, () -> {
            this.plugin.getLonelyController().clearGhost(player.getUniqueId());
            this.plugin.getRaceScoreboardManager().removePlayer(player);
            this.plugin.getRaceActionBarManager().removePlayer(player);
            this.plugin.resetTrackGameTime(player);
            this.plugin.getAPI().recoverPlayerBoatState(player);
            if (this.plugin.getPacketSender() != null) {
                boolean dbLonely =
                    this.plugin.getDatabaseManager().getLonelyModePlayer(
                        player.getUniqueId()
                    );
                this.plugin.getLonelyController().setLonelyMode(player, dbLonely);
            }

            if (
                this.heatState != HeatState.IDLE &&
                this.heatState != HeatState.SETUP &&
                this.heatState != HeatState.FINISHED
            ) {
                Location spawnLoc = this.plugin.getDatabaseManager().getTrackSpawn(
                    this.trackNameWS
                );
                if (spawnLoc != null) {
                    SchedulerHelper.teleportAsync(this.plugin, player, spawnLoc);
                }
            }
        });
    }

    public int getFinishedCount() {
        return (int) this.drivers.values()
            .stream()
            .filter(Driver::isFinished)
            .count();
    }

    public void updateLivePositions() {
        if (this.isElimination()) {
            List<Driver> sorted = this.drivers.values().stream()
                .sorted((d1, d2) -> Long.compare(d2.getTotalTime(), d1.getTotalTime()))
                .toList();
            this.livePositions = new ArrayList(sorted);
            for (int i = 0; i < sorted.size(); ++i) {
                sorted.get(i).setPosition(i + 1);
            }
        } else if (
            this.heatState != HeatState.QUALIFYING &&
            this.heatState != HeatState.PRACTICE
        ) {
            List<Driver> racingDrivers = this.drivers.values()
                .stream()
                .filter(d -> !d.isFinished() && !d.isDnf())
                .sorted((d1, d2) -> {
                    int lapCompare = Integer.compare(
                        d2.getLapCount(),
                        d1.getLapCount()
                    );
                    if (lapCompare != 0) {
                        return lapCompare;
                    } else {
                        int cpCompare = Integer.compare(
                            d2.getCheckpointsReached(),
                            d1.getCheckpointsReached()
                        );
                        if (cpCompare != 0) {
                            return cpCompare;
                        } else {
                            int latestCP1 = d1.getCheckpointsReached();
                            int latestCP2 = d2.getCheckpointsReached();
                            int currentLapIdx1 = d1.getLapCount();
                            int currentLapIdx2 = d2.getLapCount();
                            Long time1 = d1.getAbsoluteTimeAtProgress(
                                currentLapIdx1,
                                latestCP1
                            );
                            Long time2 = d2.getAbsoluteTimeAtProgress(
                                currentLapIdx2,
                                latestCP2
                            );
                            if (time1 != null && time2 != null) {
                                int timeCompare = Long.compare(time1, time2);
                                if (timeCompare != 0) {
                                    return timeCompare;
                                }
                            }

                            return Long.compare(
                                d1.getTotalTime(),
                                d2.getTotalTime()
                            );
                        }
                    }
                })
                .toList();
            List<Driver> finishedDrivers = this.drivers.values()
                .stream()
                .filter(Driver::isFinished)
                .filter(d -> !d.isDnf())
                .sorted(Comparator.comparingInt(Driver::getPosition))
                .toList();
            this.livePositions = new ArrayList();
            this.livePositions.addAll(finishedDrivers);
            this.livePositions.addAll(racingDrivers);
            int nextPosition = finishedDrivers.size() + 1;

            for (Driver racingDriver : racingDrivers) {
                racingDriver.setPosition(nextPosition++);
            }
        } else {
            List<Driver> sortedDrivers = this.drivers.values()
                .stream()
                .sorted((d1, d2) -> {
                    long t1 =
                        d1.getFastestLap() != null
                            ? d1.getFastestLap().getLapTime()
                            : Long.MAX_VALUE;
                    long t2 =
                        d2.getFastestLap() != null
                            ? d2.getFastestLap().getLapTime()
                            : Long.MAX_VALUE;
                    return t1 == Long.MAX_VALUE && t2 == Long.MAX_VALUE
                        ? Integer.compare(
                              d1.getStartPosition(),
                              d2.getStartPosition()
                          )
                        : Long.compare(t1, t2);
                })
                .toList();
            this.livePositions = new ArrayList(sortedDrivers);

            for (int i = 0; i < sortedDrivers.size(); ++i) {
                ((Driver) sortedDrivers.get(i)).setPosition(i + 1);
            }
        }
    }

    public Driver getFastestLapDriver() {
        return this.fastestLapUUID == null
            ? null
            : (Driver) this.drivers.get(this.fastestLapUUID);
    }

    public boolean isPlayerInActiveHeat(UUID playerUUID) {
        if (this.drivers.containsKey(playerUUID)) {
            return (
                (this.heatState == HeatState.RACING ||
                    this.heatState == HeatState.STARTING ||
                    this.heatState == HeatState.LOADED ||
                    this.heatState == HeatState.PRACTICE)
            );
        }
        
        if (this.round != null && this.round.getEvent() != null) {
            Events event = this.round.getEvent();
            if (event.isSubscriber(playerUUID) || event.isReserve(playerUUID)) {
                return true;
            }
        }
        
        return false;
    }

    public boolean isPlayerActivelyRacing(UUID playerUUID) {
        Driver driver = (Driver) this.drivers.get(playerUUID);
        if (driver == null) {
            return false;
        } else {
            return (
                (this.heatState == HeatState.RACING ||
                    this.heatState == HeatState.STARTING ||
                    this.heatState == HeatState.LOADED) &&
                !driver.isFinished() &&
                !driver.isDnf()
            );
        }
    }

    public boolean isDriver(UUID uuid) {
        return this.drivers.containsKey(uuid);
    }

    public int getId() {
        return this.id;
    }

    public void setId(int id) {
        this.id = id;
    }

    public Rounds getRound() {
        return this.round;
    }

    public void setRound(Rounds round) {
        this.round = round;
        if (round != null) {
            this.roundId = round.getId();
        }
    }

    public int getRoundId() {
        return this.roundId;
    }

    public void setRoundId(int roundId) {
        this.roundId = roundId;
    }

    public Integer getHeatNumber() {
        return this.heatNumber;
    }

    public String getName() {
        if (this.round == null) {
            return "H" + this.heatNumber;
        } else {
            String roundNum = "R" + this.round.getRoundNumber();
            String var10000;
            switch (this.round.getType()) {
                case PRACTICE -> var10000 = "P";
                case QUALIFICATION -> var10000 = "Q";
                case SPRINT_QUALIFICATION -> var10000 = "SQ";
                case FINAL -> var10000 = "F";
                case ELIMINATION -> var10000 = "E";
                case SPRINT_RACE -> var10000 = "S";
                case PODIUM -> var10000 = "PD";
                default -> throw new MatchException(
                    (String) null,
                    (Throwable) null
                );
            }

            String typeCode = var10000;
            return roundNum + typeCode + this.heatNumber;
        }
    }

    public void setHeatNumber(Integer heatNumber) {
        this.heatNumber = heatNumber;
    }

    public Instant getStartTime() {
        return this.startTime;
    }

    public void setStartTime(Instant startTime) {
        this.startTime = startTime;
    }

    public Instant getEndTime() {
        return this.endTime;
    }

    public void setEndTime(Instant endTime) {
        this.endTime = endTime;
    }

    public HeatState getHeatState() {
        return this.heatState;
    }

    public void setHeatState(HeatState heatState) {
        HeatStateMachine.validateTransition(this.heatState, heatState);
        HeatState previous = this.heatState;
        this.previousState = this.heatState;
        this.heatState = heatState;
        if (
            this.plugin != null &&
            this.id > 0 &&
            this.plugin.getRaceEventManager() != null
        ) {
            this.plugin.getRaceEventManager()
                .getDatabaseManager()
                .updateHeatState(this.id, heatState);
        }

        // Render the AI racing line when a heat with AI drivers goes live.
        if (this.plugin != null && this.plugin.getAILineVisualizer() != null) {
            if (heatState == HeatState.RACING && previous != HeatState.RACING) {
                this.plugin.getAILineVisualizer().registerHeat(this);
            } else if (heatState == HeatState.FINISHED) {
                this.plugin.getAILineVisualizer().unregisterHeat(this.id);
            }
        }

        // Gimmicks: a new race (re)arms the scheduled laps, and when the heat ends
        // everything that was pasted goes back to the state it replaced.
        if (this.plugin != null) {
            if (heatState == HeatState.RACING && previous != HeatState.RACING) {
                this.plugin.getGimmickManager().onHeatRacing(this);
            } else if (heatState == HeatState.FINISHED) {
                this.plugin.getGimmickManager().onHeatFinished(this);
            }
        }

        this.syncQuickRaceBossBar(previous, heatState);
    }

    /**
     * Drops the "Race on &lt;track&gt;" bar for a single driver, when this heat is
     * the quick race's current one. No-op for other event types.
     */
    private void hideQuickRaceBossBar(UUID uuid) {
        if (this.plugin == null || uuid == null) {
            return;
        }
        QuickRaceManager quickRaceManager = this.plugin.getQuickRaceManager();
        QuickRaceBossBarManager bossBars = this.plugin.getQuickRaceBossBarManager();
        if (quickRaceManager == null || bossBars == null) {
            return;
        }
        if (quickRaceManager.getCurrentHeat().orElse(null) != this) {
            return;
        }
        Player player = Bukkit.getPlayer(uuid);
        if (player != null) {
            bossBars.hideFrom(player);
        } else {
            // Offline player: drop it from the map so a later join does not reuse it.
            bossBars.hideOffline(uuid);
        }
    }

    /**
     * Keeps the "Race on &lt;track&gt;" bar in sync with the heat lifecycle: shown
     * while the heat goes live, dropped once it ends (or a driver finishes/DNFs).
     */
    private void syncQuickRaceBossBar(HeatState previous, HeatState current) {
        if (this.plugin == null) {
            return;
        }
        QuickRaceManager quickRaceManager = this.plugin.getQuickRaceManager();
        if (quickRaceManager == null) {
            return;
        }
        // Only the quick race's own heat drives the bar; other events sharing
        // Heats must not claim it.
        if (quickRaceManager.getCurrentHeat().orElse(null) != this) {
            return;
        }
        QuickRaceBossBarManager bossBars = this.plugin.getQuickRaceBossBarManager();
        if (bossBars == null) {
            return;
        }
        // The bar appears as soon as the grid is loaded, and rides through the
        // countdown (STARTING) and the race itself (RACING) untouched.
        boolean nowOnGrid = current == HeatState.LOADED
            || current == HeatState.STARTING
            || current == HeatState.RACING;
        boolean wasOnGrid = previous == HeatState.LOADED
            || previous == HeatState.STARTING
            || previous == HeatState.RACING;
        if (nowOnGrid && !wasOnGrid) {
            for (UUID uuid : this.drivers.keySet()) {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null && player.isOnline()) {
                    bossBars.showFor(player, this.getTrackNameWS());
                }
            }
        } else if (current == HeatState.FINISHED) {
            bossBars.hideAll();
        }
    }

    public void setHeatStateForLoad(HeatState heatState) {
        HeatState previous = this.heatState;
        this.heatState = heatState;
        // resetHeat() cancels a session through this setter (bypassing
        // setHeatState), so the bar has to be dropped here too or it would
        // survive a cancelled quick race.
        if (previous != heatState && (heatState == HeatState.SETUP || heatState == HeatState.FINISHED)) {
            QuickRaceBossBarManager bossBars = this.plugin != null
                ? this.plugin.getQuickRaceBossBarManager()
                : null;
            if (bossBars != null) {
                bossBars.hideAll();
            }
        }
    }

    public void startSessionTimer() {
        this.stopSessionTimer();
        if (this.timeLimit != null && this.timeLimit > 0) {
            this.sessionTask = SchedulerHelper.runTaskTimer(
                this.plugin,
                () -> {
                    long remaining = this.getSessionTimeRemaining();
                    if (remaining > 0L) {
                        long seconds = remaining / 1000L;
                        if (
                            seconds == 60L ||
                            seconds == 30L ||
                            seconds == 10L ||
                            (seconds <= 5L && seconds > 0L)
                        ) {
                            EventAnnouncements announcements =
                                this.round != null &&
                                this.round.getEvent() != null
                                    ? this.round.getEvent().getAnnouncements()
                                    : this.plugin.getEventAnnouncements();
                            announcements.broadcastSessionWarning(
                                this,
                                seconds
                            );
                        }
                    }

                    if (remaining <= 0L) {
                        this.plugin.getDebugManager().logRaceSystem(
                            "Session time expired on Heat " + this.id
                        );
                        EventAnnouncements announcements =
                            this.round != null && this.round.getEvent() != null
                                ? this.round.getEvent().getAnnouncements()
                                : this.plugin.getEventAnnouncements();
                        if (
                            this.heatState != HeatState.QUALIFYING &&
                            this.heatState != HeatState.PRACTICE
                        ) {
                            this.finishHeat();
                        } else {
                            announcements.broadcastSessionExpired(this, true);
                            SchedulerHelper.runTaskLater(
                                this.plugin,
                                () -> {
                                    if (
                                        this.heatState ==
                                            HeatState.QUALIFYING ||
                                        this.heatState == HeatState.PRACTICE
                                    ) {
                                        this.finishHeat();
                                    }
                                },
                                3600L
                            );
                        }

                        this.stopSessionTimer();
                    }
                },
                20L,
                20L
            );
        } else {
            this.plugin.getDebugManager().logRaceSystem(
                "Heat " + this.id + " has no time limit set."
            );
        }
    }

    public void stopSessionTimer() {
        if (this.sessionTask != null) {
            this.sessionTask.cancel();
            this.sessionTask = null;
        }
    }

    public Map<UUID, Driver> getDrivers() {
        return this.drivers;
    }

    public Driver getDriver(UUID uuid) {
        return (Driver) this.drivers.get(uuid);
    }

    public List<Driver> getStartPositions() {
        return this.startPositions;
    }

    public UUID getFastestLapUUID() {
        return this.fastestLapUUID;
    }

    public void setFastestLapUUID(UUID fastestLapUUID) {
        this.fastestLapUUID = fastestLapUUID;
    }


    public boolean isErsEnabled() {
        return this.ErsEnabled;
    }

    public void setErsEnabled(boolean a) {
        this.ErsEnabled = a;
        this.markConfigDirty();
    }

    public Integer getTimeLimit() {
        return this.timeLimit;
    }

    public void setTimeLimit(Integer timeLimit) {
        this.timeLimit = timeLimit;
    }

    public Integer getTotalLaps() {
        return this.totalLaps;
    }

    public void setTotalLaps(Integer totalLaps) {
        this.totalLaps = totalLaps;
        this.updateDatabaseConfig();
    }

    /**
     * Sets totalLaps in MEMORY only (no DB write). Used by the endurance
     * session to disable lap-count finishes — the persisted value must keep
     * the admin's original setting for normal races.
     */
    public void setTotalLapsRuntime(int totalLaps) {
        this.totalLaps = totalLaps;
    }

    public Integer getTotalPits() {
        return this.totalPits;
    }

    public void setTotalPits(Integer totalPits) {
        this.totalPits = totalPits;
        this.updateDatabaseConfig();
    }

    public Integer getStartDelay() {
        return this.startDelay;
    }

    public void setStartDelay(Integer startDelay) {
        this.startDelay = startDelay;
        this.updateDatabaseConfig();
    }

    public Integer getMaxDrivers() {
        return this.maxDrivers;
    }

    /**
     * Retorna o limite efetivo de pilotos.
     * Se maxDrivers for null, retorna a quantidade de grids quando disponível.
     * Esse método nunca deve lançar NPE; retorna um limite conservador em caso de heat
     * mal-formado ou em estado transitório (ex.: heat ainda sem track pronta).
     */
    public int getMaxDriversLimit() {
        if (this.maxDrivers != null) {
            return this.maxDrivers;
        }

        // Se null, limite é a quantidade de grids quando possível
        try {
            String trackNameWS = this.getTrackNameWS();
            if (trackNameWS != null && !trackNameWS.isEmpty()) {
                int gridCount = this.plugin != null
                    ? this.plugin.getTrackIntegrationManager().getGridPositionCount(trackNameWS)
                    : 0;

                if (gridCount > 0) {
                    return gridCount;
                }
            }
        } catch (Exception ignored) {
            // Heat em estado ruidoso: não trava o servidor
        }

        // Fallback conservador: impede regressão para valores <=0 em contas de capacidade
        return Math.max(1, this.getDriverCount() + 4);
    }

    public void setMaxDrivers(Integer maxDrivers) {
        // Valida: não permite valor maior que a quantidade de grids nem negativo
        if (maxDrivers != null) {
            if (maxDrivers < 0) {
                maxDrivers = 0;
            }

            String trackNameWS = this.getTrackNameWS();
            if (trackNameWS != null && !trackNameWS.isEmpty() && this.plugin != null) {
                int gridCount = this.plugin.getTrackIntegrationManager().getGridPositionCount(trackNameWS);
                if (maxDrivers > gridCount) {
                    maxDrivers = gridCount;
                }
            }
        }
        this.maxDrivers = maxDrivers;
        this.updateDatabaseConfig();
    }

    private void updateDatabaseConfig() {
        if (
            this.plugin != null &&
            this.id > 0 &&
            this.plugin.getRaceEventManager() != null
        ) {
            // Usa valor padrao (1000) se maxDrivers for null
            int maxDriversValue = (this.maxDrivers != null) ? this.maxDrivers : 1000;
            this.plugin.getRaceEventManager()
                .getDatabaseManager()
                .updateHeatConfig(
                    this.id,
                    this.totalLaps,
                    this.totalPits,
                    maxDriversValue
                );
        }
    }

    public boolean isCanReset() {
        return this.canReset;
    }

    public void setCanReset(boolean canReset) {
        this.canReset = canReset;
    }

    public boolean isLapReset() {
        return this.lapReset;
    }

    public void setLapReset(boolean lapReset) {
        if (this.lapReset == lapReset) {
            return;
        }
        this.lapReset = lapReset;
        if (
            this.plugin != null &&
            this.id > 0 &&
            this.plugin.getRaceEventManager() != null
        ) {
            this.plugin.getRaceEventManager()
                .getDatabaseManager()
                .updateHeatLapReset(this.id, lapReset);
        }
    }

    public boolean isLonely() {
        return this.lonely;
    }

    public void setLonely(boolean lonely) {
        this.lonely = lonely;
        if (
            this.plugin != null &&
            this.id > 0 &&
            this.plugin.getRaceEventManager() != null
        ) {
            this.plugin.getRaceEventManager()
                .getDatabaseManager()
                .updateHeatLonely(this.id, lonely);
        }
    }

    public void reverseGrid(int percentage) {
        if (
            this.heatState != HeatState.SETUP &&
            this.heatState != HeatState.LOADED
        ) {
            return;
        }
        int clamped = Math.max(0, Math.min(100, percentage));
        int reverseSize = Math.min(
            (this.startPositions.size() * clamped) / 100,
            this.startPositions.size()
        );
        if (reverseSize == 0) {
            return;
        }
        this.reversegridPercentage = clamped;
        this.reversegrid = clamped > 0;
        this.markConfigDirty();
        for (Driver driver : new ArrayList<>(this.startPositions)) {
            int driverPos = driver.getStartPosition();
            if (driverPos > reverseSize) {
                break;
            }
            int newPos = reverseSize - (driverPos - 1);
            driver.setStartPosition(newPos);
            driver.setPosition(newPos);
        }
        this.startPositions.sort(Comparator.comparingInt(Driver::getStartPosition));
        if (this.livePositions != null) {
            this.livePositions.sort(Comparator.comparingInt(Driver::getPosition));
        }
        if (
            this.plugin != null &&
            this.id > 0 &&
            this.plugin.getRaceEventManager() != null
        ) {
            Map<UUID, Integer> positions = new HashMap<>();
            for (Driver d : this.drivers.values()) {
                positions.put(d.getUuid(), d.getStartPosition());
            }
            this.plugin.getRaceEventManager()
                .getDatabaseManager()
                .updateHeatGridPositions(this.id, positions);
        }
    }

    /** @deprecated Use reverseGrid(100). Kept for internal compat. */
    @Deprecated
    public void reverseFullGrid() {
        this.reverseGrid(100);
    }

    /** @deprecated Use reverseGrid(0) / re-apply a percentage. Kept for internal compat. */
    @Deprecated
    public void restoreOriginalGrid() {
        this.reversegrid = false;
        this.reversegridPercentage = 0;
        this.gridReversed = false;
        this.originalPositions.clear();
        this.markConfigDirty();
    }

    public boolean isGridReversed() {
        return this.gridReversed;
    }

    public void handleDriverDNF(Driver driver, String reason) {
        if (driver == null || driver.isDnf() || driver.isFinished()) {
            return;
        }
        driver.setDnf(true);
        driver.setEndTime(System.currentTimeMillis());
        driver.setPtpActive(false);
        driver.setPtpEnergy(0.0);
        this.hideQuickRaceBossBar(driver.getUuid());
        EventAnnouncements announcements = this.round != null && this.round.getEvent() != null
            ? this.round.getEvent().getAnnouncements()
            : this.plugin.getEventAnnouncements();
        announcements.broadcastDNF(this, driver, reason);
        boolean allFinished = this.drivers.values().stream().allMatch(d -> d.isFinished() || d.isDnf());
        if (allFinished) {
            SchedulerHelper.runTask(this.plugin, (Runnable) this::finishHeat);
        }
    }

    public String getTrackNameWS() {
        return this.trackNameWS;
    }

    public void setTrackNameWS(String trackNameWS) {
        this.trackNameWS = trackNameWS;
        // Só define maxDrivers se for null (não sobrescreve valor configurado)
        if (trackNameWS != null && !trackNameWS.isEmpty() && this.plugin != null && this.maxDrivers == null) {
            this.maxDrivers = this.plugin.getTrackIntegrationManager().getGridPositionCount(trackNameWS);
        }
    }

    public int getDriverCount() {
        return this.drivers.size();
    }

    public GridManager getGridManager() {
        return this.gridManager;
    }

    public RaceScoreboardService getScoreboardManager() {
        return this.plugin.getRaceScoreboardManager();
    }

    public RaceActionBarManager getActionBarManager() {
        return this.plugin.getRaceActionBarManager();
    }

    private void validateMandatoryPits() {
        if (this.totalPits != null && this.totalPits > 0) {
            for (Driver driver : this.drivers.values()) {
                if (!driver.hasCompletedMandatoryPits(this.totalPits)) {
                    int missingPits = this.totalPits - driver.getPitstops();
                    EventAnnouncements announcements =
                        this.round != null && this.round.getEvent() != null
                            ? this.round.getEvent().getAnnouncements()
                            : this.plugin.getEventAnnouncements();
                    announcements.broadcastPitStopPenalty(
                        this,
                        driver,
                        missingPits
                    );
                    DebugManager var7 = this.plugin.getDebugManager();
                    String var10001 = String.valueOf(driver.getUuid());
                    var7.logPitStopSystem(
                        "Driver " +
                            var10001 +
                            " penalized for missing pits: " +
                            missingPits
                    );
                    driver.setDnf(true);
                    driver.setPtpActive(false);
                    driver.setPtpEnergy((double) 0.0F);
                }
            }
        }
    }

    public String toString() {
        int var10000 = this.id;
        return (
            "Heats{id=" +
            var10000 +
            ", heatNumber=" +
            this.heatNumber +
            ", state=" +
            String.valueOf(this.heatState) +
            ", drivers=" +
            this.drivers.size() +
            ", totalLaps=" +
            this.totalLaps +
            "}"
        );
    }

    private HeatConfig heatConfig;

    public HeatConfig getHeatConfig() {
        if (heatConfig == null) {
            heatConfig = new HeatConfig();
            heatConfig.setDirtyCallback(this::markConfigDirty);
        }
        return heatConfig;
    }

    public void setHeatConfig(HeatConfig heatConfig) {
        this.heatConfig = heatConfig;
        if (heatConfig != null) {
            heatConfig.setDirtyCallback(this::markConfigDirty);
        }
    }

    public void markPositionsDirty() {
        // Flag to indicate that positions need to be recalculated
    }

    public static class DrsRegion {
        private final int id;
        private final String type;
        private final Location min;
        private final Location max;

        public DrsRegion(int id, String type, Location min, Location max) {
            this.id = id;
            this.type = type;
            this.min = min;
            this.max = max;
        }

        public int getId() { return id; }
        public String getType() { return type; }
        public Location getMin() { return min; }
        public Location getMax() { return max; }
    }

}
