package dev.EfraGroup.formulaRacing.Command;

import co.aikar.commands.BaseCommand;
import co.aikar.commands.annotation.CommandAlias;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.Default;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.team.Team;
import dev.EfraGroup.formulaRacing.team.TeamManager;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;

@CommandAlias("team")
@Description("Team management")
public class TeamCommand extends BaseCommand {

    private final FormulaRacing plugin;
    private final TeamManager teamManager;

    public TeamCommand(FormulaRacing plugin) {
        this.plugin = plugin;
        this.teamManager = plugin.getTeamManager();
    }

    @Default
    public void onDefault(CommandSender sender) {
        sender.sendMessage(ChatColor.YELLOW + "Uso: /team create <nome> | delete <time> | add <time> <player> | remove <time> <player> | start <time> <player> | info <time> | list");
    }

    @Subcommand("create|criar")
    @Syntax("<name>")
    @Description("Creates a team")
    public void onCreate(Player player, String name) {
        if (!Team.isValidTeamName(name)) {
            player.sendMessage(ChatColor.RED + "Nome de equipe inválido.");
            return;
        }
        if (!teamManager.isTeamNameAvailable(name)) {
            player.sendMessage(ChatColor.RED + "Equipe já existe.");
            return;
        }
        Team team = teamManager.createTeam(name, player.getUniqueId());
        if (team == null) {
            player.sendMessage(ChatColor.RED + "Falha ao criar equipe.");
            return;
        }
        player.sendMessage(ChatColor.GREEN + "Equipe '" + team.getName() + "' criada (id " + team.getId() + ").");
    }

    @Subcommand("delete|deletar")
    @CommandCompletion("@teams")
    @Syntax("<team>")
    @Description("Deletes a team")
    public void onDelete(CommandSender sender, String name) {
        Team team = teamManager.getTeam(name);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "Equipe não encontrada.");
            return;
        }
        if (teamManager.deleteTeam(team)) {
            sender.sendMessage(ChatColor.GREEN + "Equipe '" + name + "' removida.");
        } else {
            sender.sendMessage(ChatColor.RED + "Falha ao remover equipe.");
        }
    }

    @Subcommand("add|adicionar")
    @CommandCompletion("@teams @teamplayers")
    @Syntax("<team> <player>")
    @Description("Adds a player to a team")
    public void onAdd(CommandSender sender, String teamName, String playerName) {
        Team team = teamManager.getTeam(teamName);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "Equipe não encontrada.");
            return;
        }
        Player target = Bukkit.getPlayerExact(playerName);
        UUID uuid;
        if (target != null) {
            uuid = target.getUniqueId();
        } else {
            @SuppressWarnings("deprecation")
            org.bukkit.OfflinePlayer off = Bukkit.getOfflinePlayer(playerName);
            uuid = off.getUniqueId();
        }
        if (teamManager.addPlayerToTeam(team, uuid)) {
            sender.sendMessage(ChatColor.GREEN + playerName + " adicionado à equipe '" + team.getName() + "'.");
        } else {
            sender.sendMessage(ChatColor.RED + "Falha ao adicionar jogador.");
        }
    }

    @Subcommand("remove|remover")
    @CommandCompletion("@teams @teamplayers")
    @Syntax("<team> <player>")
    @Description("Removes a player from a team")
    public void onRemove(CommandSender sender, String teamName, String playerName) {
        Team team = teamManager.getTeam(teamName);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "Equipe não encontrada.");
            return;
        }
        Player target = Bukkit.getPlayerExact(playerName);
        UUID uuid;
        if (target != null) {
            uuid = target.getUniqueId();
        } else {
            @SuppressWarnings("deprecation")
            org.bukkit.OfflinePlayer off = Bukkit.getOfflinePlayer(playerName);
            uuid = off.getUniqueId();
        }
        if (teamManager.removePlayerFromTeam(team, uuid)) {
            sender.sendMessage(ChatColor.GREEN + playerName + " removido da equipe '" + team.getName() + "'.");
        } else {
            sender.sendMessage(ChatColor.RED + "Falha ao remover jogador.");
        }
    }

    @Subcommand("start|starter|titular")
    @CommandCompletion("@teams @teamplayers")
    @Syntax("<team> <player>")
    @Description("Sets which player starts the heat (moves to front of team list)")
    public void onStart(CommandSender sender, String teamName, String playerName) {
        Team team = teamManager.getTeam(teamName);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "Equipe não encontrada.");
            return;
        }
        Player target = Bukkit.getPlayerExact(playerName);
        UUID uuid;
        if (target != null) {
            uuid = target.getUniqueId();
        } else {
            @SuppressWarnings("deprecation")
            org.bukkit.OfflinePlayer off = Bukkit.getOfflinePlayer(playerName);
            uuid = off.getUniqueId();
        }
        if (!team.hasPlayer(uuid)) {
            sender.sendMessage(ChatColor.RED + playerName + " não está no time.");
            return;
        }
        team.setStartingPlayer(uuid);
        sender.sendMessage(ChatColor.GREEN + playerName + " agora é o piloto titular de '" + team.getName() + "'.");
    }

    @Subcommand("info")
    @CommandCompletion("@teams")
    @Syntax("<team>")
    @Description("Shows team info")
    public void onInfo(CommandSender sender, String teamName) {
        Team team = teamManager.getTeam(teamName);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "Equipe não encontrada.");
            return;
        }
        sender.sendMessage(ChatColor.YELLOW + "Equipe: " + ChatColor.WHITE + team.getName() + ChatColor.GRAY + " (id " + team.getId() + ")");
        sender.sendMessage(ChatColor.GRAY + "Criador: " + team.getCreator());
        sender.sendMessage(ChatColor.GRAY + "Membros (" + team.getPlayerCount() + "):");
        for (UUID u : team.getPlayers()) {
            org.bukkit.OfflinePlayer off = Bukkit.getOfflinePlayer(u);
            sender.sendMessage(ChatColor.WHITE + "  - " + (off.getName() != null ? off.getName() : u.toString()));
        }
    }

    @Subcommand("list|lista")
    @Description("Lists all teams")
    public void onList(CommandSender sender) {
        List<Team> teams = teamManager.getAllTeams();
        if (teams.isEmpty()) {
            sender.sendMessage(ChatColor.GRAY + "Nenhuma equipe cadastrada.");
            return;
        }
        sender.sendMessage(ChatColor.YELLOW + "Equipes (" + teams.size() + "):");
        for (Team t : teams) {
            sender.sendMessage(ChatColor.WHITE + "  - " + t.getName() + ChatColor.GRAY + " (" + t.getPlayerCount() + " membros)");
        }
    }
}
