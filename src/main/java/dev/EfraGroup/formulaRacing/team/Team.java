package dev.EfraGroup.formulaRacing.team;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Represents a team (equipe) of players that can share a car in boat-switching heats.
 * Mirrors TimingSystem's team.Team, adapted to FormulaRacing conventions.
 */
public class Team implements Comparable<Team> {

    private final int id;
    private volatile String name;
    private final UUID creator;
    private final long dateCreated;
    // CopyOnWriteArrayList: membership is edited rarely (command thread) but
    // iterated from region threads without locks — no CME, no lost updates
    // for the small roster sizes teams have.
    private final List<UUID> players = new java.util.concurrent.CopyOnWriteArrayList<>();
    private String tuningJson; // optional, reserved for future TeamTuning

    public Team(int id, String name, UUID creator, long dateCreated) {
        this.id = id;
        this.name = name;
        this.creator = creator;
        this.dateCreated = dateCreated;
    }

    public int getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public UUID getCreator() {
        return creator;
    }

    public long getDateCreated() {
        return dateCreated;
    }

    public List<UUID> getPlayers() {
        return players;
    }

    public boolean hasPlayer(UUID uuid) {
        return players.contains(uuid);
    }

    public void addPlayer(UUID uuid) {
        if (!players.contains(uuid)) {
            players.add(uuid);
        }
    }

    /** Moves the given player to the front of the list (becomes the starting/active driver when added to a heat). */
    public void setStartingPlayer(UUID uuid) {
        players.remove(uuid);
        players.add(0, uuid);
    }

    public void removePlayer(UUID uuid) {
        players.remove(uuid);
    }

    public int getPlayerCount() {
        return players.size();
    }

    public boolean isEmpty() {
        return players.isEmpty();
    }

    public String getTuningJson() {
        return tuningJson;
    }

    public void setTuningJson(String tuningJson) {
        this.tuningJson = tuningJson;
    }

    /** Snapshot copy of the roster (safe to iterate off-thread). */
    public List<UUID> playersSnapshot() {
        return new ArrayList<>(players);
    }

    public static boolean isValidTeamName(String name) {
        if (name == null) return false;
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 32) return false;
        // alphanumeric + underscore + hyphen
        return trimmed.matches("[A-Za-z0-9_\\-]+");
    }

    @Override
    public int compareTo(Team other) {
        if (other == null) return 1;
        return this.name.compareToIgnoreCase(other.name);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Team)) return false;
        return id == ((Team) o).id;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(id);
    }
}
