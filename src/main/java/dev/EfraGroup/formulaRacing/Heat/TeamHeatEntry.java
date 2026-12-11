package dev.EfraGroup.formulaRacing.Heat;

import dev.EfraGroup.formulaRacing.team.Team;
import java.util.UUID;
import org.bukkit.Location;

/**
 * Represents one team's shared car/entry in a boat-switching heat.
 * Mirrors TimingSystem's heat.TeamHeatEntry.
 */
public class TeamHeatEntry {

    private final Heats heat;
    private final int teamId;
    private String teamName;

    private UUID activeDriverUUID;
    private int currentLap;
    private int currentCheckpoint;
    private int startPosition;
    private int position;
    private int pits;
    private int laps;
    private boolean finished;
    private int lastSwapLap;

    private long startTime;
    private long endTime;

    private int dbId; // fr_team_heat_entries.id

    /** Last known car position of the active driver (for offline replacement). */
    private Location lastCheckpointLocation;

    public TeamHeatEntry(Heats heat, int teamId, String teamName, UUID activeDriverUUID, int startPosition) {
        this.heat = heat;
        this.teamId = teamId;
        this.teamName = teamName;
        this.activeDriverUUID = activeDriverUUID;
        this.startPosition = startPosition;
        this.position = startPosition;
        this.currentLap = 0;
        this.currentCheckpoint = 0;
        this.pits = 0;
        this.laps = 0;
        this.finished = false;
        this.lastSwapLap = -1;
        this.startTime = 0;
        this.endTime = 0;
    }

    public Heats getHeat() {
        return heat;
    }

    public int getTeamId() {
        return teamId;
    }

    public String getTeamName() {
        return teamName;
    }

    public void setTeamName(String teamName) {
        this.teamName = teamName;
    }

    public UUID getActiveDriverUUID() {
        return activeDriverUUID;
    }

    public void setActiveDriver(UUID activeDriverUUID) {
        this.activeDriverUUID = activeDriverUUID;
    }

    public int getCurrentLap() {
        return currentLap;
    }

    public int getCurrentCheckpoint() {
        return currentCheckpoint;
    }

    public void updateRaceProgress(int lap, int checkpoint) {
        this.currentLap = lap;
        this.currentCheckpoint = checkpoint;
    }

    public Location getLastCheckpointLocation() {
        return lastCheckpointLocation;
    }

    public void setLastCheckpointLocation(Location lastCheckpointLocation) {
        this.lastCheckpointLocation = lastCheckpointLocation;
    }

    public int getStartPosition() {
        return startPosition;
    }

    public void setStartPosition(int startPosition) {
        this.startPosition = startPosition;
    }

    public int getPosition() {
        return position;
    }

    public void setPosition(int position) {
        this.position = position;
    }

    public int getPits() {
        return pits;
    }

    public void setPits(int pits) {
        this.pits = pits;
    }

    public void incrementPits() {
        this.pits++;
    }

    public int getLaps() {
        return laps;
    }

    public void setLaps(int laps) {
        this.laps = laps;
    }

    public boolean isFinished() {
        return finished;
    }

    public void setFinished(boolean finished) {
        this.finished = finished;
    }

    public int getLastSwapLap() {
        return lastSwapLap;
    }

    public void setLastSwapLap(int lastSwapLap) {
        this.lastSwapLap = lastSwapLap;
    }

    public boolean hasSwappedThisLap() {
        return lastSwapLap == currentLap && currentLap > 0;
    }

    public void swapDriver(UUID newDriverUUID) {
        this.activeDriverUUID = newDriverUUID;
        this.lastSwapLap = this.currentLap;
    }

    public long getStartTime() {
        return startTime;
    }

    public void setStartTime(long startTime) {
        this.startTime = startTime;
    }

    public long getEndTime() {
        return endTime;
    }

    public void setEndTime(long endTime) {
        this.endTime = endTime;
    }

    public int getDbId() {
        return dbId;
    }

    public void setDbId(int dbId) {
        this.dbId = dbId;
    }

    public boolean isPlayerInTeam(UUID uuid) {
        if (uuid == null) return false;
        Heats heat = this.heat;
        if (heat == null) return false;
        Integer teamId = heat.getPlayerTeam(uuid);
        return teamId != null && teamId == this.teamId;
    }
}
