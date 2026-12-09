package dev.EfraGroup.formulaRacing.team;

import dev.EfraGroup.formulaRacing.Database.DatabaseManager;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages teams: in-memory cache + persistence via DatabaseManager.
 * Mirrors TimingSystem's team.TeamManager, adapted to FormulaRacing.
 */
public class TeamManager {

    private final FormulaRacing plugin;
    private final DatabaseManager dm;

    private final Map<Integer, Team> teamCache = new ConcurrentHashMap<>();
    private final Map<String, Integer> nameToIdCache = new ConcurrentHashMap<>();

    public TeamManager(FormulaRacing plugin) {
        this.plugin = plugin;
        this.dm = plugin.getDatabaseManager();
    }

    public void initialize() {
        teamCache.clear();
        nameToIdCache.clear();
        try {
            List<Team> teams = dm.getAllTeams();
            for (Team t : teams) {
                teamCache.put(t.getId(), t);
                nameToIdCache.put(t.getName().toLowerCase(), t.getId());
                // load players
                List<UUID> players = dm.getTeamPlayers(t.getId());
                for (UUID u : players) {
                    t.addPlayer(u);
                }
            }
            plugin.getLogger().info("[TeamManager] Loaded " + teamCache.size() + " teams.");
        } catch (Exception e) {
            plugin.getLogger().warning("[TeamManager] Failed to load teams: " + e.getMessage());
        }
    }

    public void unload() {
        teamCache.clear();
        nameToIdCache.clear();
    }

    public boolean isTeamNameAvailable(String name) {
        if (name == null) return false;
        return !nameToIdCache.containsKey(name.toLowerCase());
    }

    public Team createTeam(String name, UUID creator) {
        if (!Team.isValidTeamName(name)) return null;
        if (!isTeamNameAvailable(name)) return null;
        try {
            int id = dm.createTeam(name, creator);
            if (id <= 0) return null;
            Team team = new Team(id, name, creator, System.currentTimeMillis());
            teamCache.put(id, team);
            nameToIdCache.put(name.toLowerCase(), id);
            return team;
        } catch (Exception e) {
            plugin.getLogger().warning("[TeamManager] createTeam failed: " + e.getMessage());
            return null;
        }
    }

    public boolean deleteTeam(Team team) {
        if (team == null) return false;
        try {
            dm.deleteTeam(team.getId());
            teamCache.remove(team.getId());
            nameToIdCache.remove(team.getName().toLowerCase());
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("[TeamManager] deleteTeam failed: " + e.getMessage());
            return false;
        }
    }

    public Team getTeam(String name) {
        if (name == null) return null;
        Integer id = nameToIdCache.get(name.toLowerCase());
        if (id == null) return null;
        return teamCache.get(id);
    }

    public Team getTeam(int id) {
        return teamCache.get(id);
    }

    public List<Team> getAllTeams() {
        return new ArrayList<>(teamCache.values());
    }

    public boolean canAddPlayerToTeam(Team team, UUID player) {
        if (team == null || player == null) return false;
        // a player can be in multiple teams? TimingSystem allows multiple. Keep simple: allow.
        return true;
    }

    public boolean addPlayerToTeam(Team team, UUID player) {
        if (team == null || player == null) return false;
        if (!canAddPlayerToTeam(team, player)) return false;
        try {
            dm.addPlayerToTeam(team.getId(), player);
            team.addPlayer(player);
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("[TeamManager] addPlayerToTeam failed: " + e.getMessage());
            return false;
        }
    }

    public boolean removePlayerFromTeam(Team team, UUID player) {
        if (team == null || player == null) return false;
        try {
            dm.removePlayerFromTeam(team.getId(), player);
            team.removePlayer(player);
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("[TeamManager] removePlayerFromTeam failed: " + e.getMessage());
            return false;
        }
    }

    public List<Team> getPlayerTeams(UUID player) {
        List<Team> result = new ArrayList<>();
        if (player == null) return result;
        for (Team t : teamCache.values()) {
            if (t.hasPlayer(player)) result.add(t);
        }
        return result;
    }
}
