package dev.EfraGroup.formulaRacing.Command;

import co.aikar.commands.BaseCommand;
import co.aikar.commands.annotation.CommandAlias;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Default;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import dev.EfraGroup.formulaRacing.Controllers.HeatDriverCommandService;
import dev.EfraGroup.formulaRacing.Controllers.RaceEventManager;
import dev.EfraGroup.formulaRacing.Database.DatabaseManager;
import dev.EfraGroup.formulaRacing.Event.Events;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Heat.CollisionMode;
import dev.EfraGroup.formulaRacing.Heat.GimmickConfig;
import dev.EfraGroup.formulaRacing.Heat.GimmickException;
import dev.EfraGroup.formulaRacing.Heat.GimmickManager;
import dev.EfraGroup.formulaRacing.Heat.GimmickSchedule;
import dev.EfraGroup.formulaRacing.Heat.HeatCodes;
import dev.EfraGroup.formulaRacing.Heat.HeatConfig;
import dev.EfraGroup.formulaRacing.Heat.DriverSwapHandler;
import dev.EfraGroup.formulaRacing.Heat.HeatState;
import dev.EfraGroup.formulaRacing.team.Team;
import dev.EfraGroup.formulaRacing.Heat.Heats;
import dev.EfraGroup.formulaRacing.Loneliness.DeltaGhostingController;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.Round.RoundType;
import dev.EfraGroup.formulaRacing.Round.Rounds;
import dev.EfraGroup.formulaRacing.Utils.ApiUtilities;
import dev.EfraGroup.formulaRacing.Utils.ClickableMessageUtil;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.Utils.SenderUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.ClickEvent.Action;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

@CommandAlias("heat")
public class HeatCommand extends BaseCommand {

    private final FormulaRacing plugin;
    private final RaceEventManager eventManager;
    private final DatabaseManager database;
    private final HeatDriverCommandService heatDriverService;

    public HeatCommand(FormulaRacing plugin) {
        this.plugin = plugin;
        this.eventManager = plugin.getRaceEventManager();
        this.database = plugin.getDatabaseManager();
        this.heatDriverService = new HeatDriverCommandService(plugin);
    }

    @Default
    @Description("Shows current heat info")
    public void onDefault(CommandSender sender) {
        Heats heat = this.resolveHeat(sender, (Heats) null);
        if (heat != null) {
            this.onInfo(sender, heat);
        } else {
            Events event = this.selectedEvent(sender).orElse(null);
            if (event != null) {
                Rounds round = event
                    .getSchedule()
                    .getCurrentRound()
                    .orElse(null);
                if (round != null) {
                    String var10001 = String.valueOf(ChatColor.YELLOW);
                    sender.sendMessage(
                        var10001 +
                            "No active heat in round " +
                            round.getDisplayName()
                    );
                } else {
                    String var5 = String.valueOf(ChatColor.RED);
                    sender.sendMessage(
                        var5 +
                            "✗ No active round in event " +
                            event.getDisplayName()
                    );
                }
            } else {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ No event selected!"
                );
            }
        }
    }

    private Heats resolveHeat(CommandSender sender, Heats argumentHeat) {
        if (argumentHeat != null) {
            return argumentHeat;
        } else {
            Player player = SenderUtils.player(sender);
            if (player == null) {
                return null;
            }
            Optional<Integer> selectedId = this.database.getPlayerSelectedHeat(
                player.getUniqueId()
            );
            if (selectedId.isPresent()) {
                Optional<Heats> heat = this.eventManager.getHeat(
                    selectedId.get()
                );
                if (heat.isPresent()) {
                    return heat.get();
                }
            }

            Events event = this.database.getPlayerSelectedEvent(
                player.getUniqueId()
            ).orElse(null);
            if (event != null) {
                Rounds round = event
                    .getSchedule()
                    .getCurrentRound()
                    .orElse(null);
                if (round != null) {
                    return round.getCurrentHeat().orElse(null);
                }
            }

            return null;
        }
    }

    /** Event selected by the player, or empty for the console. */
    private Optional<Events> selectedEvent(CommandSender sender) {
        Player player = SenderUtils.player(sender);
        return player != null
            ? this.database.getPlayerSelectedEvent(player.getUniqueId())
            : Optional.empty();
    }

    private Integer resolveHeatIdFromCode(String code, Events event) {
        return HeatCodes.resolve(event, code).map(Heats::getId).orElse(null);
    }

    @Subcommand("select")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Selects a specific heat to focus commands on")
    public void onSelect(CommandSender sender, String heatCodeOrId) {
        if (!SenderUtils.requirePlayer(sender)) {
            return;
        }
        Player player = SenderUtils.player(sender);
        if (
            !heatCodeOrId.equalsIgnoreCase("off") &&
            !heatCodeOrId.equalsIgnoreCase("none")
        ) {
            Integer heatId;
            try {
                heatId = Integer.parseInt(heatCodeOrId);
            } catch (NumberFormatException var6) {
                Events event = database
                    .getPlayerSelectedEvent(player.getUniqueId())
                    .orElse(null);
                if (event == null) {
                    sender.sendMessage(
                        String.valueOf(ChatColor.RED) +
                            "✗ Select an event first to use heat codes (ex: R1F1)."
                    );
                    return;
                }

                heatId = this.resolveHeatIdFromCode(heatCodeOrId, event);
            }

            if (heatId == null) {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Heat not found or invalid code."
                );
            } else {
                Optional<Heats> heat = this.eventManager.getHeat(heatId);
                if (heat.isEmpty()) {
                    String var7 = String.valueOf(ChatColor.RED);
                    sender.sendMessage(
                        var7 + "✗ Heat with ID " + heatId + " not found."
                    );
                } else {
                    this.database.setSelectedHeat(player.getUniqueId(), heatId);
                    String var10001 = String.valueOf(ChatColor.GREEN);
                    sender.sendMessage(
                        var10001 +
                            "✓ Heat selected: " +
                            String.valueOf(ChatColor.WHITE) +
                            ((Heats) heat.get()).getName() +
                            String.valueOf(ChatColor.GRAY) +
                            " (ID: " +
                            heatId +
                            ")"
                    );
                }
            }
        } else {
            this.database.setSelectedHeat(player.getUniqueId(), (Integer) null);
            sender.sendMessage(
                String.valueOf(ChatColor.YELLOW) +
                    "Heat selection disabled. Commands will use the active heat."
            );
        }
    }

    @Subcommand("create|new")
    @CommandCompletion("@round")
    @CommandPermission("formularacing.event.admin")
    @Description("Creates a new heat in the round")
    public void onCreate(
        CommandSender sender,
        @co.aikar.commands.annotation.Optional String roundOrHeatRef
    ) {
        Rounds round = this.resolveRoundReference(sender, roundOrHeatRef);

        if (round == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum round selecionado ou ativo!"
            );
            sender.sendMessage(
                String.valueOf(ChatColor.GRAY) +
                    "Use /heat create R1 ou /heat create R1Q1 (ou selecione um evento com round atual)."
            );
            return;
        }

        int nextNumber = round.getHeats().size() + 1;
        this.eventManager.createHeat(round, nextNumber).thenAccept(heat -> {
            if (heat != null) {
                String var10001 = String.valueOf(ChatColor.GREEN);
                sender.sendMessage(
                    var10001 +
                        "✓ Heat " +
                        nextNumber +
                        " criado com sucesso no " +
                        round.getDisplayName() +
                        "!"
                );
            } else {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Erro ao criar heat no banco de dados."
                );
            }
        });
    }

    private Rounds resolveRoundReference(CommandSender sender, String roundOrHeatRef) {
        Player player = SenderUtils.player(sender);
        Events selectedEvent = player != null
            ? this.database.getPlayerSelectedEvent(player.getUniqueId()).orElse(null)
            : null;

        if (roundOrHeatRef == null || roundOrHeatRef.isBlank()) {
            if (selectedEvent != null) {
                return selectedEvent
                    .getSchedule()
                    .getCurrentRound()
                    .orElse(null);
            }
            return null;
        }

        String ref = roundOrHeatRef.toUpperCase();

        if (ref.matches("R\\d+(?:SQ|S|P|Q|F|E|H)\\d+")) {
            int roundEnd = 1;
            while (roundEnd < ref.length() && Character.isDigit(ref.charAt(roundEnd))) {
                roundEnd++;
            }
            ref = ref.substring(0, roundEnd);
        }

        if (!ref.matches("R\\d+")) {
            return null;
        }

        int roundIdx;
        try {
            roundIdx = Integer.parseInt(ref.substring(1));
        } catch (NumberFormatException ex) {
            return null;
        }

        if (selectedEvent != null) {
            return selectedEvent.getSchedule().getRound(roundIdx).orElse(null);
        }

        return this.eventManager.getAllEvents()
            .stream()
            .filter(Events::isActive)
            .map(e -> e.getSchedule().getRound(roundIdx).orElse(null))
            .filter(r -> r != null)
            .findFirst()
            .orElse(null);
    }

    @Subcommand("info|view")
    @CommandCompletion("@heat")
    @Description("Mostra informações detalhadas de um heat")
    public void onInfo(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo! Use /heat select <id|code>"
            );
        } else {
            boolean isAdmin = sender.hasPermission("formularacing.event.admin");
            sender.sendMessage("");
            TextComponent header = new TextComponent("");
            header.addExtra(
                ClickableMessageUtil.getRefreshButton(
                    "/heat info " + heat.getName(),
                    "Atualizar"
                )
            );
            header.addExtra(new TextComponent(" "));
            TextComponent title = new TextComponent(
                heat.getName().toUpperCase()
            );
            title.setColor(ChatColor.GOLD);
            title.setBold(true);
            header.addExtra(title);
            String var10003 = String.valueOf(ChatColor.GRAY);
            header.addExtra(
                new TextComponent(
                    var10003 + " (" + heat.getHeatState().name() + ")"
                )
            );
            header.addExtra(new TextComponent(" "));
            header.addExtra(
                ClickableMessageUtil.getButton(
                    "Ver Round",
                    ChatColor.BLUE,
                    "/round info " + heat.getRound().getId(),
                    "Voltar ao Round",
                    Action.RUN_COMMAND
                )
            );
            sender.spigot().sendMessage(header);
            if (isAdmin) {
                TextComponent controls = new TextComponent("  ");
                controls.addExtra(
                    ClickableMessageUtil.getButton(
                        "CARREGAR",
                        ChatColor.YELLOW,
                        "/heat load " + heat.getName(),
                        "Carregar Grid e Pista",
                        Action.RUN_COMMAND
                    )
                );
                controls.addExtra(new TextComponent(" "));
                controls.addExtra(
                    ClickableMessageUtil.getButton(
                        "INICIAR",
                        ChatColor.GREEN,
                        "/heat start " + heat.getName(),
                        "Iniciar Contagem",
                        Action.RUN_COMMAND
                    )
                );
                controls.addExtra(new TextComponent(" "));
                controls.addExtra(
                    ClickableMessageUtil.getButton(
                        "FINALIZAR",
                        ChatColor.RED,
                        "/heat finish " + heat.getName(),
                        "Forçar Finalização",
                        Action.RUN_COMMAND
                    )
                );
                controls.addExtra(new TextComponent(" "));
                controls.addExtra(
                    ClickableMessageUtil.getButton(
                        "RESET",
                        ChatColor.GRAY,
                        "/heat reset " + heat.getName(),
                        "Resetar Heat",
                        Action.RUN_COMMAND
                    )
                );
                sender.spigot().sendMessage(controls);
                sender.sendMessage("");
            }

            TextComponent trackRow = new TextComponent(
                String.valueOf(ChatColor.YELLOW) + "  Pista: "
            );
            if (heat.getTrackNameWS() != null) {
                var10003 = String.valueOf(ChatColor.WHITE);
                trackRow.addExtra(
                    new TextComponent(var10003 + heat.getTrackNameWS())
                );
            } else {
                trackRow.addExtra(
                    new TextComponent(
                        String.valueOf(ChatColor.RED) + "Não definida"
                    )
                );
            }

            sender.spigot().sendMessage(trackRow);
            TextComponent configRow = new TextComponent("  ");
            var10003 = String.valueOf(heat.getTotalLaps());
            String var10004 = heat.getName();
            configRow.addExtra(
                this.formattedSetting(
                    "Voltas",
                    var10003,
                    "/heat set laps " + var10004 + " ",
                    isAdmin
                )
            );
            var10003 = String.valueOf(ChatColor.DARK_GRAY);
            configRow.addExtra(new TextComponent(var10003 + " | "));
            var10003 = String.valueOf(heat.getTotalPits());
            var10004 = heat.getName();
            configRow.addExtra(
                this.formattedSetting(
                    "Pits",
                    var10003,
                    "/heat set pits " + var10004 + " ",
                    isAdmin
                )
            );
            var10003 = String.valueOf(ChatColor.DARK_GRAY);
            configRow.addExtra(new TextComponent(var10003 + " | "));
            Integer var30 = heat.getTimeLimit();
            String var31 = var30 + "s";
            var10004 = heat.getName();
            configRow.addExtra(
                this.formattedSetting(
                    "Tempo",
                    var31,
                    "/heat set timelimit " + var10004 + " ",
                    isAdmin
                )
            );
            var31 = String.valueOf(ChatColor.DARK_GRAY);
            configRow.addExtra(new TextComponent(var31 + " | "));
            Integer var33 = heat.getStartDelay();
            String var34 = var33 + "s";
            var10004 = heat.getName();
            configRow.addExtra(
                this.formattedSetting(
                    "Delay",
                    var34,
                    "/heat set startdelay " + var10004 + " ",
                    isAdmin
                )
            );
            sender.spigot().sendMessage(configRow);
            TextComponent configRow2 = new TextComponent("  ");
            var34 = heat.getCollisionMode().name();
            var10004 = heat.getName();
            configRow2.addExtra(
                this.formattedSetting(
                    "Colisão",
                    var34,
                    "/heat set collision " + var10004 + " ",
                    isAdmin
                )
            );
            var34 = String.valueOf(ChatColor.DARK_GRAY);
            configRow2.addExtra(new TextComponent(var34 + " | "));
            var34 = String.valueOf(heat.getMaxDrivers());
            var10004 = heat.getName();
            configRow2.addExtra(
                this.formattedSetting(
                    "Max Pilotos",
                    var34,
                    "/heat set maxdrivers " + var10004 + " ",
                    isAdmin
                )
            );
            TextComponent configRow3 = new TextComponent("  ");
            var34 = heat.isDrsEnabled() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow3.addExtra(
                this.formattedSetting(
                    "DRS",
                    var34,
                    "/heat set drs " + var10004 + " ",
                    isAdmin
                )
            );
            var34 = String.valueOf(ChatColor.DARK_GRAY);
            configRow3.addExtra(new TextComponent(var34 + " | "));
            var34 = heat.isPushtopass() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow3.addExtra(
                this.formattedSetting(
                    "P2P",
                    var34,
                    "/heat set pushtopass " + var10004 + " ",
                    isAdmin
                )
            );
            var34 = String.valueOf(ChatColor.DARK_GRAY);
            configRow3.addExtra(new TextComponent(var34 + " | "));
            int var42 = heat.getDeltaGhosting();
            String var43 = var42 + "s";
            var10004 = heat.getName();
            configRow3.addExtra(
                this.formattedSetting(
                    "Ghost",
                    var43,
                    "/heat set ghosting " + var10004 + " ",
                    isAdmin
                )
            );
            var43 = String.valueOf(ChatColor.DARK_GRAY);
            configRow3.addExtra(new TextComponent(var43 + " | "));
            var43 = heat.getrealistc() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow3.addExtra(
                this.formattedSetting(
                    "Realista",
                    var43,
                    "/heat set realistic " + var10004 + " ",
                    isAdmin
                )
            );
            var43 = String.valueOf(ChatColor.DARK_GRAY);
            configRow3.addExtra(new TextComponent(var43 + " | "));
            var43 = heat.isErsEnabled() ? "ON" : "OFF";
            configRow3.addExtra(
                this.formattedSetting(
                    "ERS",
                    var43,
                    "/heat set ers " + heat.getName() + " ",
                    isAdmin
                )
            );
            TextComponent configRow4 = new TextComponent("  ");
            boolean hasP2P = heat.isPushtopass();
            boolean hasDRS = heat.isDrsEnabled();
            String var50;
            if (hasP2P) {
                double var46 = heat.getpushtopasspower();
                String var47 = var46 + "x";
                var10004 = heat.getName();
                configRow4.addExtra(
                    this.formattedSetting(
                        "P2P Pwr",
                        var47,
                        "/heat set p2ppower " + var10004 + " ",
                        isAdmin
                    )
                );
            }
            if (hasDRS) {
                var34 = String.valueOf(ChatColor.DARK_GRAY);
                configRow4.addExtra(new TextComponent(var34 + " | "));
                double var49 = heat.getDrsdownpower();
                var50 = var49 + "x";
                var10004 = heat.getName();
                configRow4.addExtra(
                    this.formattedSetting(
                        "DRS Pwr",
                        var50,
                        "/heat set drspower " + var10004 + " ",
                        isAdmin
                    )
                );
            }
            if (hasP2P || hasDRS) {
                var50 = String.valueOf(ChatColor.DARK_GRAY);
                configRow4.addExtra(new TextComponent(var50 + " | "));
            }
            var50 = heat.getDriverSwap() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow4.addExtra(
                this.formattedSetting(
                    "Swap",
                    var50,
                    "/heat set swap " + var10004 + " ",
                    isAdmin
                )
            );
            var50 = String.valueOf(ChatColor.DARK_GRAY);
            configRow4.addExtra(new TextComponent(var50 + " | "));
            configRow4.addExtra(
                this.formattedSetting(
                    "Grid Rev",
                    heat.isGridReversed() ? "ON" : "OFF",
                    "/heat set reversegrid " + heat.getName() + " ",
                    isAdmin
                )
            );
            HeatConfig heatCfg = heat.getHeatConfig();
            TextComponent configRow5 = new TextComponent("  ");
            var50 = heatCfg.isTimeBased() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow5.addExtra(
                this.formattedSetting(
                    "Endurance",
                    var50,
                    "/heat set timed " + var10004 + " ",
                    isAdmin
                )
            );
            var50 = String.valueOf(ChatColor.DARK_GRAY);
            configRow5.addExtra(new TextComponent(var50 + " | "));
            var50 = heatCfg.isFuelSystemEnabled() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow5.addExtra(
                this.formattedSetting(
                    "Combustível",
                    var50,
                    "/heat set fuel " + var10004 + " ",
                    isAdmin
                )
            );
            var50 = String.valueOf(ChatColor.DARK_GRAY);
            configRow5.addExtra(new TextComponent(var50 + " | "));
            var50 = heatCfg.isEnableCheckeredFlagFlow() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow5.addExtra(
                this.formattedSetting(
                    "Cheq Flag",
                    var50,
                    "/heat set checkeredflag " + var10004 + " ",
                    isAdmin
                )
            );
            var50 = String.valueOf(ChatColor.DARK_GRAY);
            configRow5.addExtra(new TextComponent(var50 + " | "));
            var50 = heatCfg.isF1StartEnabled() ? "ON" : "OFF";
            var10004 = heat.getName();
            configRow5.addExtra(
                this.formattedSetting(
                    "React Start",
                    var50,
                    "/heat set reactstart " + var10004 + " ",
                    isAdmin
                )
            );
            sender.spigot().sendMessage(configRow2);
            sender.spigot().sendMessage(configRow3);
            sender.spigot().sendMessage(configRow4);
            sender.spigot().sendMessage(configRow5);
            if (heat.getRound() != null && heat.getRound().getType() == RoundType.ELIMINATION) {
                TextComponent elimRow = new TextComponent("  ");
                String elimIntervalStr = heat.getEliminationIntervalSeconds() + "s";
                elimRow.addExtra(
                    this.formattedSetting(
                        "Elim Intervalo",
                        elimIntervalStr,
                        "/heat set eliminterval " + heat.getName() + " ",
                        isAdmin
                    )
                );
                elimRow.addExtra(new TextComponent(String.valueOf(ChatColor.DARK_GRAY) + " | "));
                String minDriversStr = String.valueOf(heat.getMinimumDrivers());
                elimRow.addExtra(
                    this.formattedSetting(
                        "Min Pilotos",
                        minDriversStr,
                        "/heat set mindrivers " + heat.getName() + " ",
                        isAdmin
                    )
                );
                sender.spigot().sendMessage(elimRow);
            }
            sender.sendMessage("");
            List<Driver> displayDrivers;
            String tableTitle;
            if (heat.getHeatState() == HeatState.FINISHED) {
                String var10000 = String.valueOf(ChatColor.GREEN);
                tableTitle =
                    var10000 +
                    String.valueOf(ChatColor.BOLD) +
                    "  \ud83c\udfc1 RESULTADO FINAL:";
                displayDrivers = new ArrayList(heat.getDrivers().values());
                displayDrivers.sort(
                    Comparator.comparingInt(Driver::getPosition)
                );
            } else if (heat.getHeatState() == HeatState.RACING) {
                String var23 = String.valueOf(ChatColor.AQUA);
                tableTitle =
                    var23 +
                    String.valueOf(ChatColor.BOLD) +
                    "  \ud83d\udcca CLASSIFICAÇÃO AO VIVO:";
                heat.updateLivePositions();
                displayDrivers = heat.getLivePositions();
            } else {
                String var24 = String.valueOf(ChatColor.YELLOW);
                tableTitle =
                    var24 +
                    String.valueOf(ChatColor.BOLD) +
                    "  \ud83d\udccb GRID DE LARGADA:";
                displayDrivers = new ArrayList(heat.getDrivers().values());
                displayDrivers.sort(
                    Comparator.comparingInt(Driver::getStartPosition)
                );
            }

            sender.sendMessage(tableTitle);
            if (displayDrivers.isEmpty()) {
                sender.sendMessage(
                    String.valueOf(ChatColor.GRAY) + "    (Nenhum piloto)"
                );
            } else {
                for (Driver driver : displayDrivers) {
                    String playerName = resolveDriverName(driver);

                    int pos = driver.getPosition();
                    if (
                        heat.getHeatState() != HeatState.FINISHED &&
                        heat.getHeatState() != HeatState.RACING
                    ) {
                        pos = driver.getStartPosition();
                    }

                    TextComponent line = new TextComponent("  ");
                    TextComponent posComp = new TextComponent(
                        String.format("#%02d ", pos)
                    );
                    posComp.setColor(ChatColor.GRAY);
                    line.addExtra(posComp);
                    TextComponent nameComp = new TextComponent(
                        String.format("%-14s", playerName)
                    );
                    nameComp.setColor(
                        driver.isDnf() ? ChatColor.RED : ChatColor.WHITE
                    );
                    line.addExtra(nameComp);
                    if (heat.getHeatState() == HeatState.FINISHED) {
                        if (driver.isDnf()) {
                            line.addExtra(
                                new TextComponent(
                                    String.valueOf(ChatColor.RED) + "DNF "
                                )
                            );
                        } else {
                            var50 = String.valueOf(ChatColor.WHITE);
                            line.addExtra(
                                new TextComponent(
                                    var50 +
                                        ApiUtilities.formatRaceTime(
                                            driver.getTotalTime()
                                        ) +
                                        " "
                                )
                            );
                        }
                    } else if (heat.getHeatState() == HeatState.RACING) {
                        var50 = String.valueOf(ChatColor.GRAY);
                        line.addExtra(
                            new TextComponent(
                                var50 + "V" + (driver.getLapCount() + 1) + " "
                            )
                        );
                    }

                    if (driver.getFastestLap() != null) {
                        var50 = String.valueOf(ChatColor.DARK_GRAY);
                        line.addExtra(
                            new TextComponent(
                                var50 +
                                    "[" +
                                    ApiUtilities.formatRaceTime(
                                        driver.getFastestLap().getLapTime()
                                    ) +
                                    "] "
                            )
                        );
                    }

                    if (isAdmin) {
                        line.addExtra(
                            ClickableMessageUtil.getButton(
                                "✖",
                                ChatColor.RED,
                                "/heat removedriver " +
                                    heat.getName() +
                                    " " +
                                    playerName,
                                "Remover piloto",
                                Action.SUGGEST_COMMAND
                            )
                        );
                        line.addExtra(new TextComponent(" "));
                        line.addExtra(
                            ClickableMessageUtil.getButton(
                                "↕",
                                ChatColor.YELLOW,
                                "/heat set driverposition " +
                                    heat.getName() +
                                    " " +
                                    playerName +
                                    " ",
                                "Mover grid pos",
                                Action.SUGGEST_COMMAND
                            )
                        );
                    }

                    sender.spigot().sendMessage(line);
                }
            }

            if (isAdmin && heat.getHeatState() == HeatState.SETUP) {
                sender.sendMessage("");
                TextComponent addBtns = new TextComponent("  Adicionar: ");
                addBtns.addExtra(
                    ClickableMessageUtil.getButton(
                        "Piloto",
                        ChatColor.GREEN,
                        "/heat adddriver " + heat.getName() + " ",
                        "Adicionar piloto",
                        Action.SUGGEST_COMMAND
                    )
                );
                addBtns.addExtra(new TextComponent(" "));
                addBtns.addExtra(
                    ClickableMessageUtil.getButton(
                        "Equipe",
                        ChatColor.AQUA,
                        "/heat addteam " + heat.getName() + " ",
                        "Adicionar equipe",
                        Action.SUGGEST_COMMAND
                    )
                );
                sender.spigot().sendMessage(addBtns);
            }

            sender.sendMessage("");
            String var10001 = String.valueOf(ChatColor.GOLD);
            sender.sendMessage(
                var10001 +
                    String.valueOf(ChatColor.BOLD) +
                    "═══════════════════════════════"
            );
        }
    }

    /**
     * Resolve o nome a mostrar de um piloto.
     *
     * <p>As IAs nunca são jogadores reais, por isso o Bukkit não sabe o nome delas e
     * {@code getOfflinePlayer(...).getName()} devolve null. O nome da IA vive no
     * customName do Driver (ver AIOpponentManager#createAIOpponent), tal como o
     * scoreboard já faz. Um jogador offline mantém o nome real, que o perfilMojang
     * consegue resolver a partir do UUID.
     */
    private String resolveDriverName(Driver driver) {
        if (driver.isAiControlled() && driver.getCustomName() != null
                && !driver.getCustomName().isEmpty()) {
            return driver.getCustomName();
        }
        String offlineName = Bukkit.getOfflinePlayer(driver.getUuid()).getName();
        return offlineName != null ? offlineName : "Unknown";
    }

    private TextComponent formattedSetting(
        String label,
        String value,
        String editCommand,
        boolean isAdmin
    ) {
        String var10002 = String.valueOf(ChatColor.YELLOW);
        TextComponent tc = new TextComponent(var10002 + label + ": ");
        if (isAdmin) {
            tc.addExtra(
                ClickableMessageUtil.getEditButton(
                    value,
                    editCommand,
                    "Clique para editar " + label
                )
            );
        } else {
            String var10003 = String.valueOf(ChatColor.WHITE);
            tc.addExtra(new TextComponent(var10003 + value));
        }

        return tc;
    }

    @Subcommand("set realistic")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    public void onSetRealistic(CommandSender sender, Heats heat, boolean val) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setrealistc(val);
        sender.sendMessage(
            "§a[Config] Modo Realista " +
                (val ? "§2ATIVADO" : "§cDESATIVADO") +
                " §apara o heat §f" +
                heat.getId()
        );
    }

    @Subcommand("set reversegrid")
    @CommandCompletion("@heat full|50%|75%|100%")
    @CommandPermission("formularacing.admin")
    public void onSetReverseGrid(CommandSender sender, Heats heat, String mode) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        if (heat.getHeatState() != HeatState.SETUP && heat.getHeatState() != HeatState.LOADED) {
            sender.sendMessage(ChatColor.RED + "O heat deve estar em SETUP ou LOADED para inverter o grid!");
            return;
        }

        if (mode == null || mode.isBlank()) {
            sender.sendMessage(ChatColor.RED + "Uso: /heat set reversegrid <full|porcentagem>");
            sender.sendMessage(ChatColor.GRAY + "Exemplos: full, 50%, 75%, 100%");
            return;
        }

        String lower = mode.toLowerCase().trim();

        if (lower.equals("full") || lower.equals("100%")) {
            heat.reverseFullGrid();
            sender.sendMessage(
                "§a[Config] Grid 100% invertido para o heat §f" + heat.getName()
            );
        } else if (lower.equals("restore") || lower.equals("off") || lower.equals("0%")) {
            heat.restoreOriginalGrid();
            sender.sendMessage(
                "§a[Config] Grid restaurado para ordem original no heat §f" + heat.getName()
            );
        } else {
            // Parse percentage like "75%"
            String numStr = lower.replace("%", "").trim();
            try {
                int percentage = Integer.parseInt(numStr);
                if (percentage < 1 || percentage > 100) {
                    sender.sendMessage(ChatColor.RED + "A porcentagem deve estar entre 1 e 100!");
                    return;
                }
                heat.reverseGrid(percentage);
                sender.sendMessage(
                    "§a[Config] Grid invertido em " + percentage + "% para o heat §f" + heat.getName()
                );
            } catch (NumberFormatException e) {
                sender.sendMessage(ChatColor.RED + "Valor inválido: " + mode);
                sender.sendMessage(ChatColor.GRAY + "Use: full, 50%, 75%, 100%, restore");
            }
        }
    }

    @Subcommand("set swap")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    public void onSetDriverSwap(CommandSender sender, Heats heat, boolean val) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setDriverSwap(val);
        sender.sendMessage(
            "§a[Config] Driver Swap " +
                (val ? "§2ATIVADO" : "§cDESATIVADO") +
                " §apara o heat §f" +
                heat.getId()
        );
    }

    @Subcommand("removeoffline")
    @CommandPermission("formularacing.admin")
    @Description("Marks offline drivers as DNF")
    public void onRemoveOffline(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }
        int count = 0;
        for (Driver drv : new java.util.ArrayList<>(heat.getDrivers().values())) {
            if (drv == null || drv.isFinished() || drv.isDnf()) continue;
            if (Bukkit.getPlayer(drv.getUuid()) != null) continue;
            drv.setDnf(true);
            count++;
        }
        sender.sendMessage(ChatColor.GREEN + "✓ " + count + " piloto(s) offline marcado(s) como DNF.");
        boolean allFinished = heat.getDrivers().values().stream().allMatch(d -> d.isFinished() || d.isDnf());
        if (allFinished && heat.getHeatState() == HeatState.RACING) {
            SchedulerHelper.runTask(this.plugin, (Runnable) heat::finishHeat);
        }
    }

    @Subcommand("set boatSwitching|boatswitching")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    public void onSetBoatSwitching(CommandSender sender, Heats heat, boolean val) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }
        if (heat.getHeatState() != HeatState.SETUP && heat.getHeatState() != HeatState.LOADED) {
            sender.sendMessage(ChatColor.RED + "✗ Boat switching só pode ser alterado em SETUP/LOADED.");
            return;
        }
        if (val && !heat.getTeamEntries().isEmpty()) {
            // already has teams; allow toggle on
        }
        heat.setBoatSwitching(val);
        sender.sendMessage("§a[Config] Boat Switching " + (val ? "§2ATIVADO" : "§cDESATIVADO") + " §apara o heat §f" + heat.getId());
    }

    @Subcommand("add team")
    @CommandCompletion("@heat @teams")
    @CommandPermission("formularacing.admin")
    public void onAddTeam(CommandSender sender, Heats heat, String teamName) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }
        if (!heat.isBoatSwitchingEnabled()) {
            sender.sendMessage(ChatColor.RED + "✗ Boat switching desativado neste heat. Use /heat set boatSwitching true.");
            return;
        }
        Team team = this.plugin.getTeamManager().getTeam(teamName);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "✗ Equipe não encontrada: " + teamName);
            return;
        }
        if (heat.addTeamToHeat(team, heat.getDrivers().size())) {
            sender.sendMessage(ChatColor.GREEN + "✓ Equipe '" + team.getName() + "' adicionada ao heat " + heat.getId() + ".");
        } else {
            sender.sendMessage(ChatColor.RED + "✗ Falha ao adicionar equipe (já presente ou sem membros online).");
        }
    }

    @Subcommand("delete team|remove team")
    @CommandCompletion("@heat @teams")
    @CommandPermission("formularacing.admin")
    public void onDeleteTeam(CommandSender sender, Heats heat, String teamName) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }
        Team team = this.plugin.getTeamManager().getTeam(teamName);
        if (team == null) {
            sender.sendMessage(ChatColor.RED + "✗ Equipe não encontrada: " + teamName);
            return;
        }
        if (heat.removeTeamFromHeat(team.getId())) {
            sender.sendMessage(ChatColor.GREEN + "✓ Equipe '" + team.getName() + "' removida do heat " + heat.getId() + ".");
        } else {
            sender.sendMessage(ChatColor.RED + "✗ Equipe não estava neste heat.");
        }
    }

    @Subcommand("swap")
    @Description("Offline driver replacement (boat switching)")
    @CommandPermission("formularacing.heat.driver.swap")
    public void onSwap(Player player) {
        if (DriverSwapHandler.handleOfflineReplacement(player)) {
            player.sendMessage(ChatColor.GREEN + "✓ Swap realizado.");
        } else {
            player.sendMessage(ChatColor.RED + "✗ Swap não disponível (verifique permissões/estado).");
        }
    }

    @Subcommand("set p2ppower")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    public void onSetP2PPower(CommandSender sender, Heats heat, double power) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setpushtopasspower(power);
        sender.sendMessage(
            "§a[Config] Poder do P2P definido para: §f" +
                power +
                "x §ano heat §f" +
                heat.getId()
        );
    }

    @Subcommand("set drspower")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    public void onSetDRSPower(CommandSender sender, Heats heat, double power) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setDrsdownpower(power);
        sender.sendMessage(
            "§a[Config] Poder do DRS definido para: §f" +
                power +
                "x §ano heat §f" +
                heat.getId()
        );
    }

    @Subcommand("set drsdowntime")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    public void onSetDRSTime(CommandSender sender, Heats heat, double seconds) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setDrsdowntime(seconds);
        sender.sendMessage(
            "§a[Config] Tempo de DRS definido para: §f" +
                seconds +
                "s §ano heat §f" +
                heat.getId() +
                " §7(0 = usa o padrão do config)"
        );
    }

    @Subcommand("set ers")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    public void onSetErs(CommandSender sender, Heats heat, boolean enabled) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                    ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setErsEnabled(enabled);
        sender.sendMessage(
                "§a[Config] ERS " +
                        (enabled ? "§2ATIVADO" : "§cDESATIVADO") +
                        " §ano heat §f" +
                        heat.getId()
        );
    }

    @Subcommand("set ersrecharge")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    public void onSetErsRecharge(CommandSender sender, Heats heat, double speed) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        heat.getHeatConfig().setErsRechargeSpeed(speed);
        sender.sendMessage("§a[Config] Velocidade de recarga ERS definida para: §f" + speed + " §ano heat §f" + heat.getId());
    }

    @Subcommand("set ersdrain")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    public void onSetErsDrain(CommandSender sender, Heats heat, double speed) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        heat.getHeatConfig().setErsDrainSpeed(speed);
        sender.sendMessage("§a[Config] Velocidade de gasto ERS definida para: §f" + speed + " §ano heat §f" + heat.getId());
    }

    @Subcommand("set erspower")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    public void onSetErsPower(CommandSender sender, Heats heat, double power) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        heat.getHeatConfig().setErsDeployPower(power);
        sender.sendMessage("§a[Config] Potência do ERS definida para: §f" + power + " §ano heat §f" + heat.getId());
    }

    @Subcommand("set deltaghosting")
    @CommandCompletion("@heat <seconds>")
    @CommandPermission("formularacing.admin")
    public void onSetGhosting(CommandSender sender, Heats heat, int seconds) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setDeltaghosting(seconds);
        if (seconds <= 0) {
            // Desligou o delta ghosting: limpa os pares e força a
            // reconciliação para reexibir quem estava oculto pelo delta.
            DeltaGhostingController.clearDeltaGhosts(heat);
            for (UUID uuid : heat.getDrivers().keySet()) {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null && player.isOnline()) {
                    this.plugin
                        .getLonelyController()
                        .updatePlayersVisibility(player);
                }
            }
        }
        sender.sendMessage(
            "§a[Config] Delta Ghosting definido para: §f" +
                seconds +
                "s §ano heat §f" +
                heat.getId()
        );
    }

    @Subcommand("set lapreset")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    @Description("Lap reset na qualificacao: ao completar a volta o piloto volta ao spawn e segue dando voltas (volta continua)")
    public void onSetLapReset(CommandSender sender, Heats heat, boolean lapReset) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setLapReset(lapReset);
        sender.sendMessage(
            "§a[Config] Lap Reset definido para: §f" +
                (lapReset ? "ATIVADO" : "DESATIVADO") +
                " §ano heat §f" +
                heat.getId()
        );
    }

    @Subcommand("set timed")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    @Description("Configura corrida endurance por tempo (usa o /heat set timelimit; volta final quando o tempo acaba)")
    public void onSetTimed(CommandSender sender, Heats heat, boolean enabled) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        HeatConfig config = heat.getHeatConfig();
        config.setTimeBased(enabled);
        if (enabled) {
            Integer timeLimit = heat.getTimeLimit();
            if (timeLimit == null || timeLimit <= 0) {
                sender.sendMessage(
                    "§a[Config] Endurance §fATIVADO §ano heat §f" + heat.getId() +
                    "§c, mas o heat não tem timelimit!"
                );
                sender.sendMessage(
                    ChatColor.GRAY + "Defina com: " + ChatColor.WHITE + "/heat set timelimit " + heat.getName() + " <segundos>"
                );
                sender.sendMessage(ChatColor.GRAY + "Sem timelimit, a corrida cai no modo normal de voltas.");
            } else {
                sender.sendMessage(
                    "§a[Config] Endurance §fATIVADO §ano heat §f" + heat.getId() +
                    "§a — limite de §f" + timeLimit + "s" +
                    " §7(o tempo acaba → todos fazem a volta final)"
                );
            }
        } else {
            sender.sendMessage("§a[Config] Endurance §fDESATIVADO §ano heat §f" + heat.getId());
        }
    }

    @Subcommand("set fuel")
    @CommandCompletion("@heat true|false 100 0.45")
    @CommandPermission("formularacing.admin")
    @Description("Configura sistema de combustível do heat")
    public void onSetFuel(CommandSender sender, Heats heat, boolean enabled,
                          @Default("100") Double startingFuel,
                          @Default("0.45") Double consumption) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        HeatConfig config = heat.getHeatConfig();
        config.setFuelSystemEnabled(enabled);
        if (startingFuel != null) config.setStartingFuel(startingFuel);
        if (consumption != null) config.setFuelConsumptionPerSecond(consumption);

        sender.sendMessage("§a[Config] Combustível " + (enabled ? "§fATIVADO" : "§fDESATIVADO") + " §ano heat §f" + heat.getId());
        if (enabled) {
            sender.sendMessage("§7  Carga inicial: §f" + config.getStartingFuel() + "% §8| §7Consumo/s: §f" + config.getFuelConsumptionPerSecond());
        }
    }

    @Subcommand("set checkeredflag")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.admin")
    @Description("Configura fluxo de bandeira quadriculada")
    public void onSetCheckeredFlag(CommandSender sender, Heats heat, boolean enabled) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        heat.getHeatConfig().setEnableCheckeredFlagFlow(enabled);
        sender.sendMessage("§a[Config] Checkered Flag Flow " + (enabled ? "§fATIVADO" : "§fDESATIVADO") + " §ano heat §f" + heat.getId());
    }

    @Subcommand("set reactstart")
    @CommandCompletion("@heat true|false 3")
    @CommandPermission("formularacing.admin")
    @Description("Configura largada por reação (hold aleatório + punição de largada antecipada)")
    public void onSetReactStart(CommandSender sender, Heats heat, boolean enabled, @Default("3") Integer penaltySeconds) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        HeatConfig config = heat.getHeatConfig();
        config.setF1StartEnabled(enabled);
        if (penaltySeconds != null) {
            config.setF1StartPenaltySeconds(penaltySeconds);
        }

        sender.sendMessage("§a[Config] React Start " + (enabled ? "§fATIVADA" : "§fDESATIVADA") + " §ano heat §f" + heat.getId());
        if (enabled) {
            sender.sendMessage("§7  Punição por largada antecipada: §f" + config.getF1StartPenaltySeconds() + "s");
        }
    }

    @Subcommand("set rowstartdelay")
    @CommandCompletion("@heat 0 50 100 200 500")
    @CommandPermission("formularacing.admin")
    @Description("Atraso de largada por linha do grid em ms (0 = desativado)")
    public void onSetRowStartDelay(CommandSender sender, Heats heat, @Default("0") Integer milliseconds) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        int value = Math.max(0, Math.min(10000, milliseconds));
        heat.setRowStartDelayMs(value);
        this.eventManager.getDatabaseManager().heatSet(
            heat.getId(),
            "rowStartDelay",
            String.valueOf(value)
        );

        if (value > 0) {
            sender.sendMessage("§a[Config] Atraso de largada por linha do heat §f" + heat.getId() + "§a: §f" + value + "ms");
            sender.sendMessage("§7  Cada linha do grid larga esse tempo depois da anterior.");
            sender.sendMessage("§7  Defina as linhas da pista com: §f/trackedit gridsperrow <n>");
        } else {
            sender.sendMessage("§a[Config] Atraso de largada por linha §fDESATIVADO §ano heat §f" + heat.getId());
        }
    }

    @Subcommand("gui")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    @Description("Abre a GUI de configuração do heat")
    public void onGui(Player player, @co.aikar.commands.annotation.Optional Heats heat) {
        heat = this.resolveHeat(player, heat);
        if (heat == null) {
            player.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        new dev.EfraGroup.formulaRacing.Gui.HeatConfigGui(this.plugin, player, heat).show(player);
    }

    @Subcommand("set reset")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.admin")
    @Description("Reseta a configuração avançada do heat (endurance, fuel, checkered flag, largada F1)")
    public void onSetReset(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        heat.getHeatConfig().reset();
        sender.sendMessage("§a[Config] Configuração avançada do heat §f" + heat.getId() + " §aresetada!");
        sender.sendMessage(ChatColor.GRAY + "Visualize tudo com: " + ChatColor.WHITE + "/heat info " + heat.getName());
    }

    @Subcommand("load")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Carrega um heat e inicia o evento (a largada do heat fica para /heat start)")
    public void onLoad(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }
        HeatState currentState = heat.getHeatState();
        if (currentState == HeatState.RACING || currentState == HeatState.STARTING) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ O heat " +
                    heat.getName() +
                    " já está em andamento (" +
                    currentState.name() +
                    ")! Use /heat reset " +
                    heat.getName() +
                    " antes de carregar novamente."
            );
            return;
        }
        Optional<Rounds> blockingRound = heat.getPreviousUnfinishedRound();
        if (blockingRound.isPresent()) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Não é possível carregar o heat " +
                    heat.getName() +
                    ": o round R" +
                    blockingRound.get().getRoundIndex() +
                    " ainda não foi finalizado!"
            );
            return;
        }
        if (heat.loadHeat(sender)) {
            String var10001 = String.valueOf(ChatColor.GREEN);
            sender.sendMessage(
                var10001 + "✓ Heat " + heat.getName() + " carregado!"
            );
            this.displaySortedDrivers(sender, heat);
            // Carregar inicia o EVENTO (fica RUNNING); a largada do heat continua
            // separada no /heat start — o load não dispara mais a contagem.
            if (heat.startEvent()) {
                sender.sendMessage(
                    String.valueOf(ChatColor.GREEN) + "✓ Evento iniciado!"
                );
            } else {
                sender.sendMessage(
                    String.valueOf(ChatColor.YELLOW) +
                        "⚠ Evento não iniciado (já finalizado, sem pista ou heat fora de um evento)."
                );
            }
        } else {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Falha ao carregar o heat (veja o motivo acima)."
            );
        }
    }

    private void displaySortedDrivers(CommandSender sender, Heats heat) {
        Rounds currentRound = heat.getRound();
        if (currentRound != null) {
            Events event = currentRound.getEvent();
            if (event != null) {
                RoundType currentType = currentRound.getType();
                RoundType targetType;
                if (currentType == RoundType.QUALIFICATION || currentType == RoundType.SPRINT_QUALIFICATION) {
                    targetType = RoundType.PRACTICE;
                } else if (currentType == RoundType.FINAL || currentType == RoundType.SPRINT_RACE) {
                    targetType = RoundType.QUALIFICATION;
                } else {
                    targetType = null;
                }

                if (targetType != null) {
                    Map<UUID, Long> bestLaps = new HashMap();
                    List<Rounds> targetRounds = event
                        .getSchedule()
                        .getRoundsList()
                        .stream()
                        .filter(r -> r.getType() == targetType)
                        .toList();

                    for (UUID driverUUID : heat.getDrivers().keySet()) {
                        long bestTime = Long.MAX_VALUE;

                        for (Rounds round : targetRounds) {
                            for (Heats h : round.getHeats().values()) {
                                Driver d = h.getDriver(driverUUID);
                                if (d != null && d.getFastestLap() != null) {
                                    long lapTime = d
                                        .getFastestLap()
                                        .getLapTime();
                                    if (lapTime < bestTime) {
                                        bestTime = lapTime;
                                    }
                                }
                            }
                        }

                        if (bestTime != Long.MAX_VALUE) {
                            bestLaps.put(driverUUID, bestTime);
                        }
                    }

                    if (!bestLaps.isEmpty()) {
                        List<UUID> sortedDrivers = new ArrayList(
                            heat.getDrivers().keySet()
                        );
                        sortedDrivers.sort((u1, u2) -> {
                            long t1 = (Long) bestLaps.getOrDefault(
                                u1,
                                Long.MAX_VALUE
                            );
                            long t2 = (Long) bestLaps.getOrDefault(
                                u2,
                                Long.MAX_VALUE
                            );
                            return Long.compare(t1, t2);
                        });
                        sender.sendMessage("");
                        String var10001 = String.valueOf(ChatColor.GOLD);
                        sender.sendMessage(
                            var10001 + "═══════════════════════════════"
                        );
                        String sessionName =
                            targetType == RoundType.PRACTICE
                                ? "TREINO LIVRE"
                                : "QUALIFICATÓRIA";
                        var10001 = String.valueOf(ChatColor.YELLOW);
                        sender.sendMessage(
                            var10001 +
                                "  ORDEM DE LARGADA (BASEADO EM " +
                                sessionName +
                                "):"
                        );
                        sender.sendMessage("");
                        int pos = 1;

                        for (UUID uuid : sortedDrivers) {
                            String name = Bukkit.getOfflinePlayer(
                                uuid
                            ).getName();
                            Long time = (Long) bestLaps.get(uuid);
                            String timeStr =
                                time != null
                                    ? ApiUtilities.formatRaceTime(time)
                                    : "---";
                            var10001 = String.valueOf(ChatColor.GRAY);
                            sender.sendMessage(
                                var10001 +
                                    "  " +
                                    pos +
                                    ". " +
                                    String.valueOf(ChatColor.WHITE) +
                                    name +
                                    String.valueOf(ChatColor.AQUA) +
                                    " - " +
                                    timeStr
                            );
                            ++pos;
                        }

                        sender.sendMessage(
                            String.valueOf(ChatColor.GOLD) +
                                "═══════════════════════════════"
                        );
                    }
                }
            }
        }
    }

    @Subcommand("start")
    @CommandCompletion("@heat 5 lights|normal")
    @CommandPermission("formularacing.event.admin")
    @Description("Inicia a contagem regressiva do heat (lights = largada F1, normal = padrão)")
    public void onStart(
        CommandSender sender,
        Heats heat,
        @Default("5") Integer seconds,
        @co.aikar.commands.annotation.Optional String mode
    ) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }
        Optional<Rounds> blockingRound = heat.getPreviousUnfinishedRound();
        if (blockingRound.isPresent()) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Não é possível iniciar o heat " +
                    heat.getName() +
                    ": o round R" +
                    blockingRound.get().getRoundIndex() +
                    " ainda não foi finalizado!"
            );
            return;
        }
        if (heat.getHeatState() != HeatState.LOADED) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ O heat " +
                    heat.getName() +
                    " precisa estar carregado antes de iniciar! " +
                    "Use /heat load " +
                    heat.getName() +
                    " primeiro."
            );
            return;
        }
        if (mode != null && mode.equalsIgnoreCase("force")) {
            // "/heat start <heat> <s> force" cai aqui quando o ACF resolve nesta
            // sobrecarga — mesmo comportamento do onStartForce.
            if (heat.startCountdown(seconds)) {
                this.plugin.getReadyCheckManager().stopReadyCheck(
                    heat.getId()
                );
                sender.sendMessage(
                    String.valueOf(ChatColor.GREEN) +
                        "✓ Contagem regressiva do heat " +
                        heat.getName() +
                        " iniciada (FORÇADO)!"
                );
            } else {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Falha ao iniciar contagem do heat."
                );
            }
        } else if (
            mode != null &&
            !mode.equalsIgnoreCase("lights") &&
            !mode.equalsIgnoreCase("normal")
        ) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Modo de largada inválido: " + mode
            );
            sender.sendMessage(
                String.valueOf(ChatColor.GRAY) +
                    "Uso: /heat start [heat] [segundos] [lights|normal]"
            );
        } else if (
            this.plugin.getReadyCheckManager().isReadyCheckActive(heat.getId())
        ) {
            sender.sendMessage(
                String.valueOf(ChatColor.YELLOW) +
                    "⚠ Há um Ready Check ativo para este heat!"
            );
            sender.sendMessage(
                String.valueOf(ChatColor.GRAY) +
                    "Use /heat readycheck para ver quem ainda não confirmou."
            );
            ClickableMessageUtil.sendClickableLine(
                sender,
                String.valueOf(ChatColor.GRAY) + "Deseja forçar o início? ",
                String.valueOf(ChatColor.RED) + "[FORÇAR INÍCIO]",
                "",
                "/heat start " + heat.getName() + " " + seconds + " force",
                "§cClique para ignorar o Ready Check e iniciar",
                false
            );
        } else {
            // Padrão = lights (largada F1). "normal" = contagem 100% numerica.
            // Respeita a configuração salva do heat quando nenhum modo é informado.
            boolean f1Start;
            if (mode == null) {
                f1Start = heat.getHeatConfig() != null && heat.getHeatConfig().isF1StartEnabled();
            } else {
                f1Start = mode.equalsIgnoreCase("lights");
                if (heat.getHeatConfig() != null) {
                    heat.getHeatConfig().setF1StartEnabled(f1Start);
                }
            }
            if (heat.startCountdown(seconds)) {
                sender.sendMessage(
                    String.valueOf(ChatColor.GREEN) +
                        "✓ Contagem regressiva de " +
                        seconds +
                        "s do heat " +
                        heat.getName() +
                        " iniciada!" +
                        (f1Start
                            ? " §7(Largada F1: hold aleatório + jump start)"
                            : "")
                );
            } else {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Falha ao iniciar contagem do heat."
                );
            }
        }
    }

    @Subcommand("start")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Inicia a contagem regressiva do heat (forçando)")
    public void onStartForce(
        CommandSender sender,
        Heats heat,
        Integer seconds,
        String force
    ) {
        if (force.equalsIgnoreCase("force")) {
            heat = this.resolveHeat(sender, heat);
            if (heat == null) {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Nenhum heat selecionado ou ativo!"
                );
            } else {
                Optional<Rounds> blockingRound = heat.getPreviousUnfinishedRound();
                if (blockingRound.isPresent()) {
                    sender.sendMessage(
                        String.valueOf(ChatColor.RED) +
                            "✗ Não é possível iniciar o heat " +
                            heat.getName() +
                            " (FORÇADO): o round R" +
                            blockingRound.get().getRoundIndex() +
                            " ainda não foi finalizado!"
                    );
                } else if (heat.getHeatState() != HeatState.LOADED) {
                    sender.sendMessage(
                        String.valueOf(ChatColor.RED) +
                            "✗ O heat " +
                            heat.getName() +
                            " precisa estar carregado antes de iniciar! " +
                            "Use /heat load " +
                            heat.getName() +
                            " primeiro."
                    );
                } else if (heat.startCountdown(seconds)) {
                    this.plugin.getReadyCheckManager().stopReadyCheck(
                        heat.getId()
                    );
                    String var10001 = String.valueOf(ChatColor.GREEN);
                    sender.sendMessage(
                        var10001 +
                            "✓ Contagem regressiva do heat " +
                            heat.getName() +
                            " iniciada (FORÇADO)!"
                    );
                } else {
                    sender.sendMessage(
                        String.valueOf(ChatColor.RED) +
                            "✗ Falha ao iniciar contagem do heat."
                    );
                }
            }
        }
    }

    @Subcommand("readycheck end")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Finaliza o Ready Check do heat")
    public void onReadyCheckEnd(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else {
            this.plugin.getReadyCheckManager().stopReadyCheck(heat.getId());
            String var10001 = String.valueOf(ChatColor.YELLOW);
            sender.sendMessage(
                var10001 +
                    "✓ Ready Check do heat " +
                    heat.getName() +
                    " finalizado."
            );
        }
    }

    @Subcommand("set timelimit")
    @CommandCompletion("@heat <h/m/s>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o limite de tempo do heat")
    public void onSetTimeLimit(CommandSender sender, Heats heat, String time) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else {
            Integer timeMillis = ApiUtilities.parseDurationToMillis(time);
            if (timeMillis == null) {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Formato de tempo inválido! Use algo como 5m, 10m..."
                );
            } else {
                int timeSeconds = timeMillis / 1000;
                heat.setTimeLimit(timeSeconds);
                this.eventManager.getDatabaseManager().heatSet(
                    heat.getId(),
                    "timeLimit",
                    String.valueOf(timeSeconds)
                );
                String var10001 = String.valueOf(ChatColor.GREEN);
                sender.sendMessage(
                    var10001 +
                        "✓ Limite de tempo do " +
                        String.valueOf(ChatColor.WHITE) +
                        heat.getName() +
                        String.valueOf(ChatColor.GREEN) +
                        " definido para " +
                        String.valueOf(ChatColor.WHITE) +
                        timeSeconds +
                        "s"
                );
            }
        }
    }

    @Subcommand("set collision")
    @CommandCompletion("@heat high|low|disabled")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o modo de colisão do heat")
    public void onSetCollision(CommandSender sender, Heats heat, String mode) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else {
            try {
                CollisionMode collisionMode = CollisionMode.valueOf(
                    mode.toUpperCase()
                );
                heat.setCollisionMode(collisionMode);
                this.eventManager.getDatabaseManager().heatSet(
                    heat.getId(),
                    "colisao",
                    collisionMode.name()
                );
                // The boat's collision flag is frozen when the boat spawns: reapply the
                // new mode to every driver already on the grid/track so the change
                // takes effect immediately (and not only after a re-load).
                for (Driver driver : heat.getDrivers().values()) {
                    Player online = Bukkit.getPlayer(driver.getUuid());
                    if (online != null && online.isOnline()) {
                        heat.applyCollisionModeToPlayer(online);
                    }
                }
                String var10001 = String.valueOf(ChatColor.GREEN);
                sender.sendMessage(
                    var10001 +
                        "✓ Modo de colisão do " +
                        String.valueOf(ChatColor.WHITE) +
                        heat.getName() +
                        String.valueOf(ChatColor.GREEN) +
                        " definido para " +
                        String.valueOf(ChatColor.WHITE) +
                        collisionMode.name()
                );
            } catch (IllegalArgumentException var5) {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Modo de colisão inválido! Use: high, low, disabled"
                );
            }
        }
    }

    @Subcommand("set startdelay")
    @CommandCompletion("@heat <h/m/s>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o delay antes do início da corrida")
    public void onSetStartDelay(CommandSender sender, Heats heat, String startDelay) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else {
            Integer delayMillis = ApiUtilities.parseDurationToMillis(
                startDelay
            );
            if (delayMillis == null) {
                sender.sendMessage(
                    String.valueOf(ChatColor.RED) +
                        "✗ Formato de tempo inválido! Use algo como 5s, 10s..."
                );
            } else {
                int delaySeconds = delayMillis / 1000;
                heat.setStartDelay(delaySeconds);
                this.eventManager.getDatabaseManager().heatSet(
                    heat.getId(),
                    "startDelay",
                    String.valueOf(delaySeconds)
                );
                String var10001 = String.valueOf(ChatColor.GREEN);
                sender.sendMessage(
                    var10001 +
                        "✓ Delay de início do " +
                        String.valueOf(ChatColor.WHITE) +
                        heat.getName() +
                        String.valueOf(ChatColor.GREEN) +
                        " definido para " +
                        String.valueOf(ChatColor.WHITE) +
                        delaySeconds +
                        "s"
                );
            }
        }
    }

    @Subcommand("sort")
    @CommandCompletion("@heat random|@heat")
    @CommandPermission("formularacing.event.admin")
    @Description(
        "Ordena as posições do grid com base em um heat anterior ou aleatoriamente"
    )
    public void onSort(CommandSender sender, Heats targetHeat, String source) {
        // Usa o método utilitário que criamos antes para resolver o heat atual se for nulo
        if (targetHeat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat de destino selecionado ou ativo!"
            );
            return;
        }

        List<UUID> sortedDrivers = new ArrayList<>(
            targetHeat.getDrivers().keySet()
        );
        String criteriaName;

        // 1. Lógica para Ordenação Aleatória
        if (source.equalsIgnoreCase("random")) {
            Collections.shuffle(sortedDrivers);
            criteriaName = "ALEATÓRIO";
        }
        // 2. Lógica para Ordenação baseada em outro Heat (Fonte)
        else {
            Heats sourceHeat = findSourceHeat(sender, targetHeat, source);

            if (sourceHeat == null) {
                sender.sendMessage(
                    ChatColor.RED +
                        "✗ Heat de origem '" +
                        source +
                        "' não encontrado!"
                );
                return;
            }

            // Determina se usa Posição (para Finais) ou Melhor Volta (Qualificação)
            boolean usePosition = (sourceHeat.getRound() != null &&
                (sourceHeat.getRound().getType() == RoundType.FINAL || sourceHeat.getRound().getType() == RoundType.SPRINT_RACE));

            sortedDrivers.sort((u1, u2) -> {
                Driver d1 = sourceHeat.getDriver(u1);
                Driver d2 = sourceHeat.getDriver(u2);

                if (usePosition) {
                    int p1 = (d1 != null) ? d1.getPosition() : 999;
                    int p2 = (d2 != null) ? d2.getPosition() : 999;
                    return Integer.compare(p1, p2);
                } else {
                    long t1 = (d1 != null && d1.getFastestLap() != null)
                        ? d1.getFastestLap().getLapTime()
                        : Long.MAX_VALUE;
                    long t2 = (d2 != null && d2.getFastestLap() != null)
                        ? d2.getFastestLap().getLapTime()
                        : Long.MAX_VALUE;
                    return Long.compare(t1, t2);
                }
            });

            String typeDesc = usePosition ? "POSIÇÃO FINAL" : "MELHOR VOLTA";
            criteriaName = source.toUpperCase() + " (" + typeDesc + ")";
        }

        // 3. Aplicação das novas posições
        int pos = 1;
        Map<UUID, Integer> newPositions = new HashMap<>();

        for (UUID uuid : sortedDrivers) {
            Driver d = targetHeat.getDriver(uuid);
            if (d != null) {
                d.setStartPosition(pos);
                d.setPosition(pos);
                newPositions.put(uuid, pos);
                pos++;
            }
        }

        // Atualiza Banco de Dados e informa o jogador
        this.eventManager.getDatabaseManager().updateHeatGridPositions(
            targetHeat.getId(),
            newPositions
        );

        sender.sendMessage(ChatColor.GOLD + "═══════════════════════════════");
        sender.sendMessage(
            ChatColor.YELLOW +
                "  GRID ORDENADO POR: " +
                ChatColor.WHITE +
                criteriaName
        );
        sender.sendMessage("");

        for (UUID uuid : sortedDrivers) {
            Driver d = targetHeat.getDriver(uuid);
            if (d != null) {
                sender.sendMessage(
                    ChatColor.GRAY +
                        "  " +
                        d.getStartPosition() +
                        ". " +
                        ChatColor.WHITE +
                        resolveDriverName(d)
                );
            }
        }

        sender.sendMessage(ChatColor.GOLD + "═══════════════════════════════");

        // 4. Se o Heat já estiver carregado, reordena fisicamente os barcos/jogadores
        if (
            targetHeat.getHeatState() == HeatState.LOADED ||
            targetHeat.getHeatState() == HeatState.STARTING
        ) {
            targetHeat.reorderGrid();
            sender.sendMessage(
                ChatColor.GREEN + "✓ Pilotos re-posicionados no grid!"
            );
        }
    }

    /**
     * Método auxiliar para encontrar o Heat de origem baseado na String (ID ou Formato R1Q1)
     */
    private Heats findSourceHeat(
        CommandSender sender,
        Heats targetHeat,
        String source
    ) {
        // Tenta formato R1Q1, R1F1, R1SQ1, etc.
        if (HeatCodes.parse(source).isPresent()) {
            Events event = (targetHeat != null && targetHeat.getRound() != null)
                ? targetHeat.getRound().getEvent()
                : null;
            Heats resolved = HeatCodes.resolve(event, source).orElse(null);
            if (resolved != null) {
                return resolved;
            }
        }

        // Tenta por ID numérico direto
        try {
            int heatId = Integer.parseInt(source);
            return eventManager.getHeat(heatId).orElse(null);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Subcommand("readycheck start")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Inicia um check de prontidão para os pilotos")
    public void onReadyCheck(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else {
            Player player = SenderUtils.player(sender);
            if (player == null) {
                sender.sendMessage(ChatColor.RED + "✗ Ready Check exige um jogador administrador.");
                return;
            }
            this.plugin.getReadyCheckManager().startReadyCheck(heat, player);
        }
    }

    @Subcommand("readycheck cancel|stop")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Cancela o check de prontidão atual")
    public void onReadyCheckCancel(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else if (
            !this.plugin.getReadyCheckManager().isReadyCheckActive(heat.getId())
        ) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Não há um Ready Check ativo para este heat."
            );
        } else {
            this.plugin.getReadyCheckManager().stopReadyCheck(heat.getId());
            String var10001 = String.valueOf(ChatColor.YELLOW);
            sender.sendMessage(
                var10001 +
                    "⚠ Ready Check cancelado para o heat " +
                    heat.getName()
            );
        }
    }

    @Subcommand("set drs")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.event.admin")
    public void onSetDrs(CommandSender sender, Heats heat, Boolean drs) {
        Player player = SenderUtils.player(sender);
        String lang = player != null
            ? this.database.getPlayerLanguage(player.getUniqueId())
            : "en_US";
        if (heat == null) {
            Events selected = this.selectedEvent(sender).orElse(null);
            if (selected == null) {
                sender.sendMessage(
                    "§c[!] Você precisa especificar um Heat ou selecionar um Evento primeiro."
                );
                return;
            }

            selected
                .getSchedule()
                .getRoundsCollection()
                .forEach(round ->
                    round
                        .getHeats()
                        .values()
                        .forEach(h -> h.setDrsEnabled(drs))
                );
            String var10001 = drs ? "§2LIGADO" : "§cDESLIGADO";
            sender.sendMessage(
                "§a[DRS] Status definido como " +
                    var10001 +
                    " §apara TODO o evento: §f" +
                    String.valueOf(selected)
            );
        } else {
            heat.setDrsEnabled(drs);
            String var6 = drs ? "§2LIGADO" : "§cDESLIGADO";
            sender.sendMessage(
                "§a[DRS] Status definido como " +
                    var6 +
                    " §apara o Heat: §f" +
                    heat.getHeatNumber()
            );
        }

        if (player != null) {
            player.playSound(
                player.getLocation(),
                Sound.BLOCK_NOTE_BLOCK_CHIME,
                1.0F,
                1.2F
            );
        }
    }

    @Subcommand("set pushtopass|set p2p")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.event.admin")
    public void onSetPushToPass(CommandSender sender, Heats heat, @co.aikar.commands.annotation.Optional Boolean enabled) {
        Player player = SenderUtils.player(sender);
        if (heat == null) {
            Events selected = this.selectedEvent(sender).orElse(null);
            if (selected == null) {
                sender.sendMessage(
                    "§c[!] Você precisa especificar um Heat ou selecionar um Evento primeiro."
                );
                return;
            }

            // Sem valor explícito: alterna a partir do estado do primeiro heat do evento.
            if (enabled == null) {
                for (Rounds round : selected.getSchedule().getRoundsCollection()) {
                    for (Heats h : round.getHeats().values()) {
                        enabled = !h.isPushtopass();
                        break;
                    }
                    if (enabled != null) break;
                }
                if (enabled == null) {
                    enabled = true;
                }
            }

            final boolean finalEnabled = enabled;
            selected
                .getSchedule()
                .getRoundsCollection()
                .forEach(round ->
                    round
                        .getHeats()
                        .values()
                        .forEach(h -> h.setPushtopass(finalEnabled))
                );
            String status = finalEnabled ? "§2LIGADO" : "§cDESLIGADO";
            sender.sendMessage(
                "§a[P2P] Status definido como " +
                    status +
                    " §apara TODO o evento: §f" +
                    selected
            );
        } else {
            boolean value = enabled != null ? enabled : !heat.isPushtopass();
            heat.setPushtopass(value);
            String status = value ? "§2LIGADO" : "§cDESLIGADO";
            sender.sendMessage(
                "§a[P2P] Status definido como " +
                    status +
                    " §apara o Heat: §f" +
                    heat.getHeatNumber()
            );
        }

        if (player != null) {
            player.playSound(
                player.getLocation(),
                Sound.BLOCK_NOTE_BLOCK_CHIME,
                1.0F,
                1.2F
            );
        }
    }

    @Subcommand("set driverposition")
    @CommandCompletion("@heat @players <[+/-]pos>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define a posição de largada de um piloto")
    public void onSetDriverPosition(
        CommandSender sender,
        Heats heat,
        String targetPlayerName,
        String positionStr
    ) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else {
            Player target = Bukkit.getPlayer(targetPlayerName);
            if (target == null) {
                String var14 = String.valueOf(ChatColor.RED);
                sender.sendMessage(
                    var14 + "✗ Jogador não encontrado: " + targetPlayerName
                );
            } else {
                Driver driver = heat.getDriver(target.getUniqueId());
                if (driver == null) {
                    String var13 = String.valueOf(ChatColor.RED);
                    sender.sendMessage(
                        var13 +
                            "✗ O jogador " +
                            target.getName() +
                            " não está no heat " +
                            heat.getName()
                    );
                } else if (
                    heat.getHeatState() != HeatState.RACING &&
                    heat.getHeatState() != HeatState.STARTING
                ) {
                    int newPos;
                    try {
                        if (positionStr.startsWith("+")) {
                            newPos =
                                driver.getStartPosition() +
                                Integer.parseInt(positionStr.substring(1));
                        } else if (positionStr.startsWith("-")) {
                            newPos =
                                driver.getStartPosition() -
                                Integer.parseInt(positionStr.substring(1));
                        } else {
                            newPos = Integer.parseInt(positionStr);
                        }
                    } catch (NumberFormatException var9) {
                        String var10001 = String.valueOf(ChatColor.RED);
                        sender.sendMessage(
                            var10001 + "✗ Posição inválida: " + positionStr
                        );
                        return;
                    }

                    if (heat.setDriverPosition(driver, newPos)) {
                        String var11 = String.valueOf(ChatColor.GREEN);
                        sender.sendMessage(
                            var11 +
                                "✓ Posição de " +
                                target.getName() +
                                " definida para P" +
                                newPos
                        );
                        if (heat.getHeatState() == HeatState.LOADED) {
                            sender.sendMessage(
                                String.valueOf(ChatColor.YELLOW) +
                                    "⚠ O grid foi atualizado. Pilotos re-teleportados."
                            );
                        }
                    } else {
                        String var12 = String.valueOf(ChatColor.RED);
                        sender.sendMessage(
                            var12 +
                                "✗ Falha ao definir posição. Verifique se o valor está entre 1 e " +
                                heat.getDrivers().size()
                        );
                    }
                } else {
                    sender.sendMessage(
                        String.valueOf(ChatColor.RED) +
                            "✗ Não é possível alterar a posição com o heat em andamento!"
                    );
                }
            }
        }
    }

    @Subcommand("set gimmick add")
    @CommandCompletion("@gimmicks <volta>")
    @CommandPermission("formularacing.event.admin")
    @Description("Agenda uma gimmick da pista do heat para uma volta que ainda vai acontecer")
    public void onSetGimmickAdd(CommandSender sender, String gimmickName, int lap) {
        Heats heat = this.resolveHeat(sender, null);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        GimmickManager gimmickManager = this.plugin.getGimmickManager();
        GimmickConfig gimmick = gimmickManager.findGimmick(
            heat.getTrackNameWS(),
            gimmickName
        );
        if (gimmick == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ A gimmick '" + gimmickName +
                    "' não existe na pista '" + heat.getTrackNameWS() +
                    "'. Crie com /gimmick save."
            );
            return;
        }

        try {
            GimmickSchedule schedule = gimmickManager.scheduleGimmick(
                heat,
                gimmick,
                lap
            );
            sender.sendMessage(
                ChatColor.GREEN + "✓ Gimmick '" + gimmick.getName() +
                    "' agendada para a volta " + schedule.getTriggerLap() +
                    " do heat " + heat.getName() + "."
            );
        } catch (GimmickException e) {
            sender.sendMessage(ChatColor.RED + "✗ " + e.getMessage());
        }
    }

    @Subcommand("set gimmick remove")
    @CommandCompletion("@gimmicks")
    @CommandPermission("formularacing.event.admin")
    @Description("Remove o agendamento de uma gimmick do heat")
    public void onSetGimmickRemove(CommandSender sender, String gimmickName) {
        Heats heat = this.resolveHeat(sender, null);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        GimmickManager gimmickManager = this.plugin.getGimmickManager();
        GimmickConfig gimmick = gimmickManager.findGimmick(
            heat.getTrackNameWS(),
            gimmickName
        );

        if (gimmick != null && gimmickManager.unscheduleGimmick(heat, gimmick)) {
            sender.sendMessage(
                ChatColor.GREEN + "✓ Gimmick '" + gimmick.getName() +
                    "' removida do heat " + heat.getName() + "."
            );
        } else {
            sender.sendMessage(
                ChatColor.RED + "✗ A gimmick '" + gimmickName +
                    "' não está agendada nesse heat."
            );
        }
    }

    @Subcommand("set gimmick clear")
    @CommandPermission("formularacing.event.admin")
    @Description("Remove todas as gimmicks agendadas no heat")
    public void onSetGimmickClear(CommandSender sender) {
        Heats heat = this.resolveHeat(sender, null);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        GimmickManager gimmickManager = this.plugin.getGimmickManager();
        int removed = gimmickManager.getSchedule(heat).size();
        gimmickManager.clearSchedule(heat);
        sender.sendMessage(
            ChatColor.GREEN + "✓ " + removed + " gimmick(s) removida(s) do heat " +
                heat.getName() + "."
        );
    }

    @Subcommand("set gimmick list")
    @CommandPermission("formularacing.event.admin")
    @Description("Lista as gimmicks agendadas no heat")
    public void onSetGimmickList(CommandSender sender) {
        Heats heat = this.resolveHeat(sender, null);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }

        List<GimmickSchedule> schedules = this.plugin
            .getGimmickManager()
            .getSchedule(heat);

        sender.sendMessage("");
        sender.sendMessage(ChatColor.GOLD + "═══════════════════════════════");
        sender.sendMessage(
            ChatColor.YELLOW + "  Gimmicks do heat " + heat.getName() + " (" +
                heat.getTrackNameWS() + ")"
        );
        sender.sendMessage("");

        if (schedules.isEmpty()) {
            sender.sendMessage(ChatColor.GRAY + "  Nenhuma gimmick agendada.");
        } else {
            for (GimmickSchedule schedule : schedules) {
                GimmickConfig gimmick = schedule.getGimmick();
                String status = schedule.isTriggered()
                    ? ChatColor.GRAY + "● "
                    : gimmick.isEnabled()
                        ? ChatColor.GREEN + "● "
                        : ChatColor.RED + "● ";
                sender.sendMessage(
                    status + ChatColor.WHITE + gimmick.getName() +
                        ChatColor.GRAY + " | volta " + schedule.getTriggerLap() +
                        (schedule.isTriggered() ? " (já colada)" : "")
                );
            }
        }

        sender.sendMessage(ChatColor.GOLD + "═══════════════════════════════");
    }

    @Subcommand("set laps")
    @CommandCompletion("@heat <laps>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o número de voltas do heat")
    public void onSetLaps(CommandSender sender, Heats heat, int laps) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else if (laps < 1) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ O número de voltas deve ser pelo menos 1."
            );
        } else {
            String trackName = heat.getTrackNameWS();
            if (
                trackName != null &&
                !this.database.isCircuit(trackName) &&
                laps > 1
            ) {
                sender.sendMessage(
                    "§e⚠️ A pista '" +
                        trackName +
                        "' não é um circuito fechado (Sprint/Parkour)."
                );
                sender.sendMessage("§e⚠️ Forçando 1 volta.");
                laps = 1;
            }

            heat.setTotalLaps(laps);
            String var10001 = String.valueOf(ChatColor.GREEN);
            sender.sendMessage(
                var10001 +
                    "✓ Voltas do heat " +
                    heat.getName() +
                    " definidas para " +
                    laps
            );
        }
    }

    @Subcommand("set pits")
    @CommandCompletion("@heat <pits>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o número de pit stops obrigatórios")
    public void onSetPits(CommandSender sender, Heats heat, int pits) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ Nenhum heat selecionado ou ativo!"
            );
        } else if (pits < 0) {
            sender.sendMessage(
                String.valueOf(ChatColor.RED) +
                    "✗ O número de pits não pode ser negativo."
            );
        } else {
            String trackName = heat.getTrackNameWS();
            if (
                trackName != null &&
                !this.database.isCircuit(trackName) &&
                pits > 0
            ) {
                sender.sendMessage(
                    "§e⚠️ A pista '" +
                        trackName +
                        "' não é um circuito fechado (Sprint/Parkour)."
                );
                sender.sendMessage("§e⚠️ Forçando 0 pits.");
                pits = 0;
            }

            heat.setTotalPits(pits);
            String var10001 = String.valueOf(ChatColor.GREEN);
            sender.sendMessage(
                var10001 +
                    "✓ Pit stops obrigatórios do heat " +
                    heat.getName() +
                    " definidos para " +
                    pits
            );
        }
    }

    @Subcommand("set maxdrivers")
    @CommandCompletion("@heat <max>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o número máximo de pilotos no heat")
    public void onSetMaxDrivers(CommandSender sender, Heats heat, int max) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        if (max < 1) {
            sender.sendMessage(
                ChatColor.RED + "✗ O máximo de pilotos deve ser pelo menos 1."
            );
            return;
        }

        heat.setMaxDrivers(max);
        sender.sendMessage(
            ChatColor.GREEN +
                "✓ Máximo de pilotos do heat " +
                heat.getName() +
                " definido para " +
                max
        );
    }

    @Subcommand("set eliminterval")
    @CommandCompletion("@heat <seconds>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o intervalo de eliminação em segundos (apenas heats de eliminação)")
    public void onSetElimInterval(CommandSender sender, Heats heat, int seconds) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }
        if (heat.getRound() == null || heat.getRound().getType() != RoundType.ELIMINATION) {
            sender.sendMessage(ChatColor.RED + "✗ Esta configuração só é válida para heats de eliminação!");
            return;
        }
        if (seconds < 5) {
            sender.sendMessage(ChatColor.RED + "✗ O intervalo mínimo é de 5 segundos.");
            return;
        }
        heat.setEliminationIntervalSeconds(seconds);
        this.eventManager.getDatabaseManager().heatSet(heat.getId(), "eliminationInterval", String.valueOf(seconds));
        sender.sendMessage(ChatColor.GREEN + "✓ Intervalo de eliminação do " + ChatColor.WHITE + heat.getName() + ChatColor.GREEN + " definido para " + ChatColor.WHITE + seconds + "s");
    }

    @Subcommand("set mindrivers")
    @CommandCompletion("@heat <minimum>")
    @CommandPermission("formularacing.event.admin")
    @Description("Define o número mínimo de pilotos antes de encerrar a eliminação")
    public void onSetMinDrivers(CommandSender sender, Heats heat, int minimum) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!");
            return;
        }
        if (heat.getRound() == null || heat.getRound().getType() != RoundType.ELIMINATION) {
            sender.sendMessage(ChatColor.RED + "✗ Esta configuração só é válida para heats de eliminação!");
            return;
        }
        if (minimum < 1) {
            sender.sendMessage(ChatColor.RED + "✗ O mínimo de pilotos deve ser pelo menos 1.");
            return;
        }
        heat.setMinimumDrivers(minimum);
        this.eventManager.getDatabaseManager().heatSet(heat.getId(), "minimumDrivers", String.valueOf(minimum));
        sender.sendMessage(ChatColor.GREEN + "✓ Mínimo de pilotos do " + ChatColor.WHITE + heat.getName() + ChatColor.GREEN + " definido para " + ChatColor.WHITE + minimum);
    }

    @Subcommand("set lonely")
    @CommandCompletion("@heat true|false")
    @CommandPermission("formularacing.event.admin")
    @Description("Ativa ou desativa o modo solitário (ghost) no heat")
    public void onSetLonely(CommandSender sender, Heats heat, boolean lonely) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.setLonely(lonely);
        sender.sendMessage(
            ChatColor.GREEN +
                "✓ Modo solitário do heat " +
                heat.getName() +
                " definido para " +
                (lonely ? "ATIVADO" : "DESATIVADO")
        );
    }

    @Subcommand("set reversegrid")
    @CommandCompletion("@heat @range:1-100")
    @CommandPermission("formularacing.event.admin")
    @Description("Inverte o grid de largada do heat")
    public void onReverseGrid(
        CommandSender sender,
        Heats heat,
        @Default("100") Integer percentage
    ) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.reverseGrid(percentage);
        sender.sendMessage(
            ChatColor.GREEN +
                "✓ Grid do heat " +
                heat.getName() +
                " invertido (" +
                percentage +
                "%)."
        );

        if (heat.getHeatState() == HeatState.LOADED) {
            sender.sendMessage(
                ChatColor.YELLOW +
                    "⚠ O grid foi atualizado. Pilotos re-teleportados."
            );
        }
    }

    @Subcommand("finish|stop")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Finaliza um heat")
    public void onFinish(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.finishHeat();
        sender.sendMessage(
            ChatColor.GREEN + "✓ Heat " + heat.getName() + " finalizado!"
        );
    }

    @Subcommand("reset")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    @Description("Reseta um heat IMEDIATAMENTE")
    public void onReset(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        heat.resetHeat();
        sender.sendMessage(
            ChatColor.YELLOW +
                "⚠ Heat " +
                heat.getName() +
                " RESETADO para estado inicial!"
        );
    }

    @Subcommand("delete|remove")
    @CommandCompletion("@heat")
    @CommandPermission("formularacing.event.admin")
    public void onDelete(CommandSender sender, Heats heat) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        if (this.eventManager.removeHeat(heat)) {
            sender.sendMessage(
                ChatColor.GREEN + "✓ Heat " + heat.getName() + " removido."
            );
        } else {
            sender.sendMessage(ChatColor.RED + "✗ Falha ao remover heat.");
        }
    }

    @Subcommand("adddriver|join")
    @CommandCompletion("@heat @players")
    @CommandPermission("formularacing.event.admin")
    public void onAddDriver(CommandSender sender, Heats heat, String targetName) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        final Heats resolvedHeat = heat;
        final Player onlineTarget = Bukkit.getPlayerExact(targetName);
        OfflinePlayer offlinePlayer =
            onlineTarget != null
                ? onlineTarget
                : Bukkit.getOfflinePlayer(targetName);
        UUID targetUuid = offlinePlayer.getUniqueId();
        final String resolvedTargetName =
            onlineTarget != null ? onlineTarget.getName() : targetName;

        this.heatDriverService.addDriver(
                resolvedHeat,
                targetUuid,
                resolvedTargetName,
                null
            )
            .thenAccept(result -> {
                SchedulerHelper.runTask(this.plugin, () -> {
                        if (
                            result.getStatus() ==
                            HeatDriverCommandService.DriverMutationStatus.SUCCESS
                        ) {
                            if (
                                onlineTarget != null && onlineTarget.isOnline()
                            ) {
                                resolvedHeat.handleLateJoin(onlineTarget);
                            }

                            sender.sendMessage(
                                ChatColor.GREEN +
                                    "✓ Piloto " +
                                    resolvedTargetName +
                                    " adicionado ao heat " +
                                    resolvedHeat.getName() +
                                    " na posição " +
                                    result.getFinalPosition()
                            );
                            return;
                        }

                        sender.sendMessage(
                            this.translateDriverMutationFailure(
                                result.getStatus(),
                                resolvedHeat,
                                resolvedTargetName
                            )
                        );
                    });
            })
            .exceptionally(exception -> {
                SchedulerHelper.runTask(this.plugin, () ->
                        sender.sendMessage(
                            ChatColor.RED +
                                "✗ Falha inesperada ao adicionar piloto."
                        )
                    );
                return null;
            });
    }

    @Subcommand("adddriver|join")
    @CommandCompletion("@heat @players @range:1-100")
    @CommandPermission("formularacing.event.admin")
    public void onAddDriverAtPosition(
        CommandSender sender,
        Heats heat,
        String targetName,
        Integer position
    ) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        final Heats resolvedHeat = heat;
        final Player onlineTarget = Bukkit.getPlayerExact(targetName);
        OfflinePlayer offlinePlayer =
            onlineTarget != null
                ? onlineTarget
                : Bukkit.getOfflinePlayer(targetName);
        UUID targetUuid = offlinePlayer.getUniqueId();
        final String resolvedTargetName =
            onlineTarget != null ? onlineTarget.getName() : targetName;
        final Integer targetPosition = position;

        this.heatDriverService.addDriver(
                resolvedHeat,
                targetUuid,
                resolvedTargetName,
                targetPosition
            )
            .thenAccept(result -> {
                SchedulerHelper.runTask(this.plugin, () -> {
                        if (
                            result.getStatus() ==
                            HeatDriverCommandService.DriverMutationStatus.SUCCESS
                        ) {
                            if (
                                onlineTarget != null && onlineTarget.isOnline()
                            ) {
                                resolvedHeat.handleLateJoin(onlineTarget);
                            }

                            sender.sendMessage(
                                ChatColor.GREEN +
                                    "✓ Piloto " +
                                    resolvedTargetName +
                                    " adicionado ao heat " +
                                    resolvedHeat.getName() +
                                    " na posição " +
                                    result.getFinalPosition()
                            );
                            return;
                        }

                        sender.sendMessage(
                            this.translateDriverMutationFailure(
                                result.getStatus(),
                                resolvedHeat,
                                resolvedTargetName
                            )
                        );
                    });
            })
            .exceptionally(exception -> {
                SchedulerHelper.runTask(this.plugin, () ->
                        sender.sendMessage(
                            ChatColor.RED +
                                "✗ Falha inesperada ao adicionar piloto."
                        )
                    );
                return null;
            });
    }

    @Subcommand("removedriver|leave")
    @CommandCompletion("@heat @players")
    @CommandPermission("formularacing.event.admin")
    public void onRemoveDriver(CommandSender sender, Heats heat, String targetName) {
        heat = this.resolveHeat(sender, heat);
        if (heat == null) {
            sender.sendMessage(
                ChatColor.RED + "✗ Nenhum heat selecionado ou ativo!"
            );
            return;
        }

        final Heats resolvedHeat = heat;
        final Player onlineTarget = Bukkit.getPlayerExact(targetName);
        OfflinePlayer offlinePlayer =
            onlineTarget != null
                ? onlineTarget
                : Bukkit.getOfflinePlayer(targetName);
        UUID targetUuid = offlinePlayer.getUniqueId();
        final String resolvedTargetName =
            onlineTarget != null ? onlineTarget.getName() : targetName;

        this.heatDriverService.removeDriver(
                resolvedHeat,
                targetUuid,
                resolvedTargetName
            )
            .thenAccept(result -> {
                SchedulerHelper.runTask(this.plugin, () -> {
                        if (
                            result.getStatus() ==
                            HeatDriverCommandService.DriverMutationStatus.SUCCESS
                        ) {
                            if (
                                onlineTarget != null && onlineTarget.isOnline()
                            ) {
                                resolvedHeat.handleLateLeave(onlineTarget);
                            }

                            sender.sendMessage(
                                ChatColor.GREEN +
                                    "✓ Piloto " +
                                    resolvedTargetName +
                                    " removido do heat " +
                                    resolvedHeat.getName()
                            );
                            return;
                        }

                        sender.sendMessage(
                            this.translateDriverMutationFailure(
                                result.getStatus(),
                                resolvedHeat,
                                resolvedTargetName
                            )
                        );
                    });
            })
            .exceptionally(exception -> {
                SchedulerHelper.runTask(this.plugin, () ->
                        sender.sendMessage(
                            ChatColor.RED +
                                "✗ Falha inesperada ao remover piloto."
                        )
                    );
                return null;
            });
    }

    private String translateDriverMutationFailure(
        HeatDriverCommandService.DriverMutationStatus status,
        Heats heat,
        String targetName
    ) {
        switch (status) {
            case INVALID_CONTEXT:
                return (
                    ChatColor.RED +
                    "✗ Contexto inválido para executar o comando."
                );
            case INVALID_HEAT_STATE:
                return (
                    ChatColor.RED +
                    "✗ Heat " +
                    heat.getName() +
                    " não está em estado editável."
                );
            case ALREADY_IN_HEAT:
                return (
                    ChatColor.RED +
                    "✗ Piloto " +
                    targetName +
                    " já está neste heat."
                );
            case ALREADY_IN_ROUND:
                return (
                    ChatColor.RED +
                    "✗ Piloto " +
                    targetName +
                    " já está em outro heat deste round."
                );
            case HEAT_FULL:
                return (
                    ChatColor.RED + "✗ Heat " + heat.getName() + " está lotado."
                );
            case INVALID_POSITION:
                return (
                    ChatColor.RED + "✗ Posição inválida para inserção no grid."
                );
            case NOT_IN_HEAT:
                return (
                    ChatColor.RED +
                    "✗ Piloto " +
                    targetName +
                    " não está no heat."
                );
            case CONFLICT:
                return (
                    ChatColor.YELLOW +
                    "⚠ Outro admin está editando este round agora. Tente novamente em instantes."
                );
            case PERSISTENCE_ERROR:
                return (
                    ChatColor.RED +
                    "✗ Falha ao persistir alteração no banco. Nenhuma mudança parcial foi confirmada."
                );
            case SYNC_ERROR:
                return (
                    ChatColor.RED +
                    "✗ Alteração persistida, mas falhou sincronização de runtime. Recarregue o heat e tente novamente."
                );
            case NOT_ONLINE:
                return (
                    ChatColor.RED +
                    "✗ Piloto " +
                    targetName +
                    " precisa estar online para entrar em quali/treino em andamento."
                );
            case SESSION_ENDED:
                return (
                    ChatColor.RED +
                    "✗ A sessão de quali/treino do heat " +
                    heat.getName() +
                    " já encerrou — não dá mais para adicionar pilotos."
                );
            default:
                return ChatColor.RED + "✗ Falha ao executar operação no heat.";
        }
    }
}
