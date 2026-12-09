package dev.EfraGroup.formulaRacing.Controllers;

import dev.EfraGroup.formulaRacing.Database.EventsDatabaseManager;
import dev.EfraGroup.formulaRacing.Event.EventAnnouncements;
import dev.EfraGroup.formulaRacing.Event.Events;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Heat.CollisionMode;
import dev.EfraGroup.formulaRacing.Heat.HeatState;
import dev.EfraGroup.formulaRacing.Heat.Heats;
import dev.EfraGroup.formulaRacing.Participant.Driver;
import dev.EfraGroup.formulaRacing.Round.EliminationRound;
import dev.EfraGroup.formulaRacing.Round.RoundType;
import dev.EfraGroup.formulaRacing.Round.Rounds;
import dev.EfraGroup.formulaRacing.Utils.DebugManager;
import dev.EfraGroup.formulaRacing.Utils.MinecraftVersion;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

public class RaceEventManager {

    private final FormulaRacing plugin;
    private final EventsDatabaseManager dbManager;
    private final QualificationManager qualificationManager;
    private final Map<Integer, Events> activeEvents;
    private final Map<String, Events> eventsByName;
    private final Map<UUID, Events> playerActiveEvent;

    public RaceEventManager(FormulaRacing plugin) {
        this.plugin = plugin;
        this.dbManager = new EventsDatabaseManager(plugin.dm, plugin);
        this.qualificationManager = new QualificationManager(plugin);
        this.activeEvents = new ConcurrentHashMap();
        this.eventsByName = new ConcurrentHashMap();
        this.playerActiveEvent = new ConcurrentHashMap();
    }

    public void loadActiveEventsFromDatabase() {
        List<Events> events = this.dbManager.loadActiveEvents();
        this.plugin.getDebugManager().logRaceSystem(
            "§6========== CARREGAMENTO DE EVENTOS =========="
        );
        this.plugin.getDebugManager().logRaceSystem(
            "§eLoaded " +
                events.size() +
                " events from database (SETUP/RUNNING/FINISHED)"
        );

        for (Events event : events) {
            this.activeEvents.put(event.getId(), event);
            this.eventsByName.put(event.getDisplayName().toLowerCase(), event);
            int roundCount = event.getEventSchedule().getRounds().size();
            DebugManager var10000 = this.plugin.getDebugManager();
            String var10001 = event.getDisplayName();
            var10000.logRaceSystem(
                "§a✓ Evento: " +
                    var10001 +
                    " (ID=" +
                    event.getId() +
                    ", Estado=" +
                    String.valueOf(event.getState()) +
                    ", Rounds=" +
                    roundCount +
                    ")"
            );

            for (Rounds round : event.getEventSchedule().getRounds().values()) {
                int heatCount = round.getHeats().size();
                var10000 = this.plugin.getDebugManager();
                int var9 = round.getRoundNumber();
                var10000.logRaceSystem(
                    "  §7- Round " +
                        var9 +
                        " (" +
                        String.valueOf(round.getType()) +
                        ", Heats=" +
                        heatCount +
                        ")"
                );
            }
        }

        this.plugin.getDebugManager().logRaceSystem(
            "§6============================================="
        );
    }

    public CompletableFuture<Object> createQuickRace(
        UUID creatorUUID,
        String eventName,
        String trackNameWS,
        int laps,
        int pits
    ) {
        TrackIntegrationManager trackManager =
            this.plugin.getTrackIntegrationManager();
        TrackIntegrationManager.TrackValidationResult validation =
            trackManager.validateTrack(trackNameWS);
        if (!validation.isValid()) {
            this.plugin.getDebugManager().logRaceSystem(
                "Failed to create QuickRace: " + validation.getMessage()
            );
            return CompletableFuture.completedFuture(null);
        } else {
            this.plugin.getDebugManager().logRaceSystem(
                "Track validated: " +
                    trackNameWS +
                    " (" +
                    validation.getTrackData().getTotalCheckpoints() +
                    " checkpoints)"
            );
            return this.dbManager.createEvent(
                creatorUUID,
                eventName,
                trackNameWS
            ).thenCompose(eventId -> {
                if (eventId == -1) {
                    this.plugin.getDebugManager().logRaceSystem(
                        "Failed to create event in database: " + eventName
                    );
                    return CompletableFuture.completedFuture((Object) null);
                } else {
                    Events event = new Events(
                        this.plugin,
                        this,
                        eventId,
                        creatorUUID,
                        eventName
                    );
                    event.setTrackNameWS(trackNameWS);
                    return this.dbManager.createRound(
                        eventId,
                        1,
                        RoundType.FINAL
                    ).thenCompose(roundId -> {
                        if (roundId == -1) {
                            this.plugin.getDebugManager().logRaceSystem(
                                "Failed to create round in database"
                            );
                            return CompletableFuture.completedFuture(event);
                        } else {
                            Rounds round = event
                                .getEventSchedule()
                                .createRound(1, RoundType.FINAL);
                            round.setId(roundId);
                            round.setEventId(eventId);
                            return this.dbManager.createHeat(
                                roundId,
                                1,
                                laps,
                                pits,
                                0,
                                5,
                                1000,
                                false,
                                true,
                                true,
                                false,
                                false,
                                "HIGH",
                                (double) 0.0F,
                                0.052,
                                false,
                                (double) 0.0F,
                                false,
                                (double) 0.0F,
                                false,
                                30,
                                2
                            ).thenApply(heatId -> {
                                if (heatId != -1) {
                                    Heats heat = round.createHeat(1);
                                    heat.setId(heatId);
                                    heat.setRoundId(roundId);
                                    heat.setTotalLaps(laps);
                                    heat.setTotalPits(pits);
                                    heat.setTrackNameWS(trackNameWS);
                                    heat.setDrsEnabled(true);
                                    heat.setPushtopass(false);
                                } else {
                                    this.plugin.getDebugManager().logRaceSystem(
                                        "Failed to create heat in database"
                                    );
                                }

                                this.activeEvents.put(eventId, event);
                                this.eventsByName.put(
                                    eventName.toLowerCase(),
                                    event
                                );
                                this.plugin.getDebugManager().logRaceSystem(
                                    "QuickRace created and saved: " +
                                        eventName +
                                        " (ID=" +
                                        eventId +
                                        ") na pista " +
                                        trackNameWS
                                );
                                return event;
                            });
                        }
                    });
                }
            });
        }
    }

    public CompletableFuture<Object> createDailyEvent(
        UUID creatorUUID,
        String eventName,
        String trackNameWS,
        int practiceTimeLimit,
        int qualLaps,
        int qualTimeLimit,
        int finalLaps,
        int pits
    ) {
        TrackIntegrationManager trackManager =
            this.plugin.getTrackIntegrationManager();
        TrackIntegrationManager.TrackValidationResult validation =
            trackManager.validateTrack(trackNameWS);
        if (!validation.isValid()) {
            this.plugin.getDebugManager().logRaceSystem(
                "Failed to create DailyEvent: " + validation.getMessage()
            );
            return CompletableFuture.completedFuture(null);
        } else {
            return this.dbManager.createEvent(
                creatorUUID,
                eventName,
                trackNameWS
            ).thenCompose(eventId -> {
                if (eventId == -1) {
                    return CompletableFuture.completedFuture((Object) null);
                } else {
                    Events event = new Events(
                        this.plugin,
                        this,
                        eventId,
                        creatorUUID,
                        eventName
                    );
                    event.setTrackNameWS(trackNameWS);
                    return this.dbManager.createRound(
                        eventId,
                        1,
                        RoundType.PRACTICE
                    ).thenCompose(practiceRoundId -> {
                        if (practiceRoundId == -1) {
                            return CompletableFuture.completedFuture(event);
                        } else {
                            Rounds practiceRound = event
                                .getEventSchedule()
                                .createRound(1, RoundType.PRACTICE);
                            practiceRound.setId(practiceRoundId);
                            practiceRound.setEventId(eventId);
                            return this.dbManager.createHeat(
                                practiceRoundId,
                                1,
                                0,
                                0,
                                practiceTimeLimit,
                                0,
                                -1,
                                true,
                                true,
                                false,
                                false,
                                false,
                                "DISABLED",
                                (double) 0.0F,
                                0.052,
                                false,
                                (double) 0.0F,
                                false,
                                (double) 0.0F,
                                false,
                                30,
                                2
                            ).thenCompose(practiceHeatId -> {
                                if (practiceHeatId != -1) {
                                    Heats practiceHeat =
                                        practiceRound.createHeat(1);
                                    practiceHeat.setId(practiceHeatId);
                                    practiceHeat.setRoundId(practiceRoundId);
                                    practiceHeat.setTotalLaps(0);
                                    practiceHeat.setTimeLimit(
                                        practiceTimeLimit
                                    );
                                    practiceHeat.setLonely(true);
                                    practiceHeat.setTrackNameWS(trackNameWS);
                                    practiceHeat.setCollisionMode(
                                        CollisionMode.DISABLED
                                    );
                                }

                                return this.dbManager.createRound(
                                    eventId,
                                    2,
                                    RoundType.QUALIFICATION
                                ).thenCompose(qualRoundId -> {
                                    if (qualRoundId == -1) {
                                        return CompletableFuture.completedFuture(
                                            event
                                        );
                                    } else {
                                        Rounds qualRound = event
                                            .getEventSchedule()
                                            .createRound(
                                                2,
                                                RoundType.QUALIFICATION
                                            );
                                        qualRound.setId(qualRoundId);
                                        qualRound.setEventId(eventId);
                                        return this.dbManager.createHeat(
                                            qualRoundId,
                                            1,
                                            0,
                                            0,
                                            qualTimeLimit,
                                            0,
                                            -1,
                                            true,
                                            false,
                                            true,
                                            false,
                                            false,
                                            "disabled",
                                            (double) 0.0F,
                                            0.052,
                                            false,
                                            (double) 0.0F,
                                            false,
                                            (double) 0.0F,
                                            false,
                                            30,
                                            2
                                        ).thenCompose(qualHeatId -> {
                                            if (qualHeatId != -1) {
                                                Heats qualHeat =
                                                    qualRound.createHeat(1);
                                                qualHeat.setId(qualHeatId);
                                                qualHeat.setRoundId(
                                                    qualRoundId
                                                );
                                                qualHeat.setTotalLaps(qualLaps);
                                                qualHeat.setTimeLimit(
                                                    qualTimeLimit
                                                );
                                                qualHeat.setLonely(true);
                                                qualHeat.setTrackNameWS(
                                                    trackNameWS
                                                );
                                            }

                                            return this.dbManager.createRound(
                                                eventId,
                                                3,
                                                RoundType.FINAL
                                            ).thenCompose(finalRoundId -> {
                                                if (finalRoundId == -1) {
                                                    return CompletableFuture.completedFuture(
                                                        event
                                                    );
                                                } else {
                                                    Rounds finalRound = event
                                                        .getEventSchedule()
                                                        .createRound(
                                                            3,
                                                            RoundType.FINAL
                                                        );
                                                    finalRound.setId(
                                                        finalRoundId
                                                    );
                                                    finalRound.setEventId(
                                                        eventId
                                                    );
                                                    return this.dbManager.createHeat(
                                                        finalRoundId,
                                                        1,
                                                        finalLaps,
                                                        pits,
                                                        0,
                                                        5,
                                                        1000,
                                                        false,
                                                        true,
                                                        true,
                                                        true,
                                                        false,
                                                        "HIGH",
                                                        (double) 0.0F,
                                                        0.052,
                                                        false,
                                                        (double) 0.0F,
                                                        false,
                                                        (double) 0.0F,
                                                        false,
                                                        30,
                                                        2
                                                    ).thenApply(finalHeatId -> {
                                                        if (finalHeatId != -1) {
                                                            Heats finalHeat =
                                                                finalRound.createHeat(
                                                                    1
                                                                );
                                                            finalHeat.setId(
                                                                finalHeatId
                                                            );
                                                            finalHeat.setRoundId(
                                                                finalRoundId
                                                            );
                                                            finalHeat.setTotalLaps(
                                                                finalLaps
                                                            );
                                                            finalHeat.setTotalPits(
                                                                pits
                                                            );
                                                            finalHeat.setTrackNameWS(
                                                                trackNameWS
                                                            );
                                                            finalHeat.setDrsEnabled(
                                                                true
                                                            );
                                                            finalHeat.setCollisionMode(
                                                                CollisionMode.HIGH
                                                            );
                                                        } else {
                                                            this.plugin.getDebugManager().logRaceSystem(
                                                                "Error: Failed to generate HeatID in database."
                                                            );
                                                        }

                                                        this.activeEvents.put(
                                                            eventId,
                                                            event
                                                        );
                                                        this.eventsByName.put(
                                                            eventName.toLowerCase(),
                                                            event
                                                        );
                                                        this.plugin.getDebugManager().logRaceSystem(
                                                            "QuickRace '" +
                                                                eventName +
                                                                "' (ID=" +
                                                                eventId +
                                                                 ") created successfully!"
                                                        );
                                                        return event;
                                                    });
                                                }
                                            });
                                        });
                                    }
                                });
                            });
                        }
                    });
                }
            });
        }
    }

    public CompletableFuture<Events> createFullEvent(
        UUID creatorUUID,
        String eventName,
        String trackNameWS,
        int practiceTimeLimit,
        int qualLaps,
        int qualTimeLimit,
        int finalLaps,
        int pits
    ) {
        TrackIntegrationManager trackManager =
            this.plugin.getTrackIntegrationManager();
        TrackIntegrationManager.TrackValidationResult validation =
            trackManager.validateTrack(trackNameWS);

        if (!validation.isValid()) {
            this.plugin.getDebugManager().logRaceSystem(
                "Failed to create FullEvent: " + validation.getMessage()
            );
            // Force generic type <Events> to avoid inference conflict
            return CompletableFuture.completedFuture(null);
        }

        this.plugin.getDebugManager().logRaceSystem(
            "Track validated: " + trackNameWS
        );

        return this.dbManager.createEvent(
            creatorUUID,
            eventName,
            trackNameWS
        ).thenCompose(eventId -> {
            if (eventId == -1) {
                this.plugin.getDebugManager().logDatabaseOperation(
                    "Failed to create event in database: " + eventName
                );
                return CompletableFuture.completedFuture(null);
            }

            final Events event = new Events(
                this.plugin,
                this,
                eventId,
                creatorUUID,
                eventName
            );
            event.setTrackNameWS(trackNameWS);
            AtomicInteger nextRoundIndex = new AtomicInteger(1);

            // --- PRACTICE CHAIN ---
            CompletableFuture<Void> practiceFuture =
                CompletableFuture.completedFuture(null);
            if (practiceTimeLimit > 0) {
                int pIndex = nextRoundIndex.getAndIncrement();
                practiceFuture = this.dbManager.createRound(
                    eventId,
                    pIndex,
                    RoundType.PRACTICE
                ).thenCompose(pRoundId -> {
                    if (
                        pRoundId == -1
                    ) return CompletableFuture.completedFuture(null);

                    Rounds pRound = event
                        .getEventSchedule()
                        .createRound(pIndex, RoundType.PRACTICE);
                    pRound.setId(pRoundId);
                    pRound.setEventId(eventId);

                    return this.dbManager.createHeat(
                        pRoundId,
                        1,
                        0,
                        0,
                        0,
                        5,
                        1000,
                        false,
                        true,
                        true,
                        true,
                        false,
                        "HIGH",
                        0.0,
                        0.052,
                        false,
                        0.0,
                        false,
                        0.0,
                        false,
                        30,
                        2
                    ).thenAccept(pHeatId -> {
                        if (pHeatId != -1) {
                            Heats heat = pRound.createHeat(1);
                            heat.setId(pHeatId);
                            heat.setRoundId(pRoundId);
                            heat.setTimeLimit(practiceTimeLimit);
                            heat.setLonely(true);
                            heat.setTrackNameWS(trackNameWS);
                        }
                    });
                });
            }

            // --- QUALY AND FINAL CHAIN ---
            return practiceFuture.thenCompose(v -> {
                int qIndex = nextRoundIndex.getAndIncrement();
                return this.dbManager.createRound(
                    eventId,
                    qIndex,
                    RoundType.QUALIFICATION
                ).thenCompose(qRoundId -> {
                    if (
                        qRoundId == -1
                    ) return CompletableFuture.completedFuture(event);

                    Rounds qRound = event
                        .getEventSchedule()
                        .createRound(qIndex, RoundType.QUALIFICATION);
                    qRound.setId(qRoundId);

                    return this.dbManager.createHeat(
                        qRoundId,
                        1,
                        qualLaps,
                        0,
                        0,
                        5,
                        1000,
                        false,
                        true,
                        true,
                        true,
                        false,
                        "HIGH",
                        0.0,
                        0.052,
                        false,
                        0.0,
                        false,
                        0.0,
                        false,
                        30,
                        2
                    ).thenCompose(qHeatId -> {
                        if (qHeatId != -1) {
                            Heats qHeat = qRound.createHeat(1);
                            qHeat.setId(qHeatId);
                            qHeat.setTotalLaps(qualLaps);
                            qHeat.setTimeLimit(qualTimeLimit);
                            qHeat.setLonely(true);
                            qHeat.setTrackNameWS(trackNameWS);
                        }

                        int fIndex = nextRoundIndex.getAndIncrement();
                        return this.dbManager.createRound(
                            eventId,
                            fIndex,
                            RoundType.FINAL
                        ).thenCompose(fRoundId -> {
                            if (
                                fRoundId == -1
                            ) return CompletableFuture.completedFuture(event);

                            Rounds fRound = event
                                .getEventSchedule()
                                .createRound(fIndex, RoundType.FINAL);
                            fRound.setId(fRoundId);

                            return this.dbManager.createHeat(
                                fRoundId,
                                1,
                                finalLaps,
                                pits,
                                0,
                                5,
                                -1,
                                false,
                                false,
                                false,
                                false,
                                false,
                                "HIGH",
                                0.0,
                                0.052,
                                false,
                                0.0,
                                false,
                                0.0,
                                false,
                                30,
                                2
                            ).thenApply(fHeatId -> {
                                if (fHeatId != -1) {
                                    Heats fHeat = fRound.createHeat(1);
                                    fHeat.setId(fHeatId);
                                    fHeat.setTotalLaps(finalLaps);
                                    fHeat.setTotalPits(pits);
                                    fHeat.setTrackNameWS(trackNameWS);
                                }

                                this.activeEvents.put(eventId, event);
                                this.eventsByName.put(
                                    eventName.toLowerCase(),
                                    event
                                );
                                return event;
                            });
                        });
                    });
                });
            });
        });
    }

    public Events loadEvent(int eventId) {
        if (this.activeEvents.containsKey(eventId)) {
            return (Events) this.activeEvents.get(eventId);
        } else {
            Events event = this.dbManager.loadEvent(eventId);
            if (event != null) {
                this.activeEvents.put(eventId, event);
                this.eventsByName.put(
                    event.getDisplayName().toLowerCase(),
                    event
                );
                DebugManager var10000 = this.plugin.getDebugManager();
                String var10001 = event.getDisplayName();
                var10000.logRaceSystem(
                    "Event loaded from database: " +
                        var10001 +
                        " (ID=" +
                        eventId +
                        ")"
                );
            }

            return event;
        }
    }

    public Map<Integer, Events> getActiveEvents() {
        return this.activeEvents;
    }

    public Optional<Events> getEventByName(String eventName) {
        return Optional.ofNullable(
            (Events) this.eventsByName.get(eventName.toLowerCase())
        );
    }

    public Optional<Heats> getHeat(int heatId) {
        for (Events event : this.activeEvents.values()) {
            for (Rounds round : event.getEventSchedule().getRounds().values()) {
                for (Heats heat : round.getHeats().values()) {
                    if (heat.getId() == heatId) {
                        return Optional.of(heat);
                    }
                }
            }
        }

        return Optional.empty();
    }

    public Optional<Events> getPlayerEvent(UUID playerUUID) {
        Events cached = (Events) this.playerActiveEvent.get(playerUUID);
        if (cached != null) {
            return Optional.of(cached);
        } else {
            for (Events event : this.activeEvents.values()) {
                if (event.isSubscriber(playerUUID)) {
                    this.playerActiveEvent.put(playerUUID, event);
                    return Optional.of(event);
                }
            }

            return Optional.empty();
        }
    }

    /**
     * Finds the heat the player is genuinely taking part in, i.e. a heat that is still in use.
     *
     * <p>A signup alone must never count: {@link Heats#isPlayerInActiveHeat} also returns true
     * for any heat of an event the player is merely subscribed/reserved in, and those signups are
     * persisted across restarts. Without the {@link HeatState#isInUse()} guard, every player with
     * a leftover signup in a set-up event was reported as racing right after the server booted,
     * which wrongly blocked TimeTrial, duels and quick races until they logged out (the quit
     * handler is what finally removes the signup).</p>
     */
    public Optional<Heats> getPlayerActiveHeat(UUID playerUUID) {
        Optional<Events> eventOpt = this.getPlayerEvent(playerUUID);
        if (eventOpt.isPresent()) {
            Events event = (Events) eventOpt.get();

            if (event.isSubscriber(playerUUID) || event.isReserve(playerUUID)) {
                for (Rounds round : event.getEventSchedule().getRounds().values()) {
                    for (Heats heat : round.getHeats().values()) {
                        if (heat.getHeatState().isInUse() && heat.isPlayerInActiveHeat(playerUUID)) {
                            return Optional.of(heat);
                        }
                    }
                }
            }
        }

        for (Events e : this.activeEvents.values()) {
            if (e.isSubscriber(playerUUID) || e.isReserve(playerUUID)) {
                for (Rounds round : e.getEventSchedule().getRounds().values()) {
                    for (Heats heat : round.getHeats().values()) {
                        if (heat.getHeatState().isInUse() && heat.isPlayerInActiveHeat(playerUUID)) {
                            this.playerActiveEvent.put(playerUUID, e);
                            return Optional.of(heat);
                        }
                    }
                }
            }
        }

        return Optional.empty();
    }

    /**
     * Whether the player's currently raced heat wants server-side boat collision.
     * Used by the reset/checkpoint respawn paths: a driver put back on the track
     * mid-race must keep the heat's collision mode instead of always getting a
     * collisionless (ghost) boat. Players with no active heat keep the previous
     * "collisionless" behavior.
     */
    public boolean isBoatCollidableForPlayer(UUID playerUUID) {
        return this.getPlayerActiveHeat(playerUUID)
            .map(heat -> heat.getCollisionMode() != CollisionMode.DISABLED)
            .orElse(true);
    }

    public boolean addPlayerToEvent(UUID playerUUID, int eventId) {
        Events event = (Events) this.activeEvents.get(eventId);
        if (event == null) {
            return false;
        } else {
            Player player = Bukkit.getPlayer(playerUUID);
            if (player != null && !this.plugin.getDatabaseManager().checkPlayerMcVersion(player, event.getTrackNameWS())) {
                this.plugin.sendMessage(player, "mc_version_warning", new String[]{"{track}", event.getTrackNameWS(), "{current}", MinecraftVersion.getName(player.getProtocolVersion()), "{required}", String.valueOf(this.plugin.getDatabaseManager().getTrackMinVersion(event.getTrackNameWS()))});
                return false;
            }

            if (player != null && this.plugin.getDatabaseManager().trackHaveBoatUtils(event.getTrackNameWS()) && !FormulaRacing.hasOpenBoatUtilsMod(player)) {
                this.plugin.sendMessage(player, "obu_mandatory_warning", new String[]{"{track}", event.getTrackNameWS()});
                return false;
            }

            if (event.addSubscriber(playerUUID)) {
                this.playerActiveEvent.put(playerUUID, event);
                return true;
            }

            return false;
        }
    }

    public boolean removePlayerFromEvent(UUID playerUUID) {
        Events event = (Events) this.playerActiveEvent.remove(playerUUID);
        if (event != null) {
            event.removeSubscriber(playerUUID);
            return true;
        } else {
            return false;
        }
    }

    public boolean leaveEvent(Player player) {
        return this.leaveEvent(player, true);
    }

    public boolean leaveEvent(Player player, boolean markDNF) {
        UUID uuid = player.getUniqueId();
        boolean keptOffline = false;
        this.plugin.getLonelyController().clearGhost(uuid);
        if (
            this.plugin.getQuickRaceManager() != null &&
            this.plugin.getQuickRaceManager().isPlayerInActiveRace(uuid)
        ) {
            return this.plugin.getQuickRaceManager().removePlayer(player);
        } else {
            Optional<Events> eventOpt = this.getPlayerEvent(uuid);
            if (!eventOpt.isPresent()) {
                return false;
            } else {
                Events event = (Events) eventOpt.get();
                Optional<Heats> heatOpt = this.getPlayerActiveHeat(uuid);
                if (heatOpt.isPresent()) {
                    Heats heat = (Heats) heatOpt.get();
                    Driver driver = heat.getDriver(uuid);
                    if (driver != null) {
                        boolean isRacing =
                            heat.getHeatState() == HeatState.RACING ||
                            heat.getHeatState() == HeatState.STARTING;
                        // Keep offline (parity with TimingSystem): don't remove the
                        // driver on a normal quit during an active race, so they can
                        // reconnect and continue.
                        boolean keepOffline = !markDNF && isRacing && !driver.isFinished() && !driver.isDnf();
                        if (isRacing && !driver.isFinished() && !driver.isDnf()) {
                            if (markDNF) {
                                driver.setDnf(true);
                                if (this.plugin.getPTP() != null) {
                                    this.plugin.getPTP().disablePTP(player, driver);
                                }
                                EventAnnouncements announcements =
                                    heat.getRound() != null &&
                                    heat.getRound().getEvent() != null
                                        ? heat
                                              .getRound()
                                              .getEvent()
                                              .getAnnouncements()
                                        : this.plugin.getEventAnnouncements();
                                announcements.broadcastDNF(
                                    heat,
                                    driver,
                                    "Left event"
                                );
                                heat.removeDriver(uuid);
                                player.sendMessage(
                                    "§e⚠ Você saiu da corrida e foi desqualificado."
                                );
                            } else if (keepOffline) {
                                driver.setOffline(true);
                                driver.setLastLocation(player.getLocation().clone());
                                keptOffline = true;
                                // keep driver in heat + DriverLookup; do not remove
                            } else {
                                heat.removeDriver(uuid);
                            }
                        } else if (!isRacing) {
                            heat.removeDriver(uuid);
                            player.sendMessage("§e⚠ Você saiu da corrida.");
                        }
                    }
                } else {
                    for (Rounds round : event
                        .getEventSchedule()
                        .getRounds()
                        .values()) {
                        for (Heats h : round.getHeats().values()) {
                            if (h.getDriver(uuid) != null) {
                                DebugManager var10000 =
                                    this.plugin.getDebugManager();
                                String var10001 = player.getName();
                                var10000.logRaceSystem(
                                    "Fallback: Removing ghost driver " +
                                        var10001 +
                                        " from Heat " +
                                        h.getId()
                                );
                                h.removeDriver(uuid);
                            }
                        }
                    }
                }

                if (this.plugin.getRaceActionBarManager() != null) {
                    this.plugin.getRaceActionBarManager().removePlayer(player);
                }

                if (this.plugin.getRaceScoreboardManager() != null) {
                    this.plugin.getRaceScoreboardManager().removePlayer(player);
                }

                if (this.plugin.getTimerUtils() != null) {
                    this.plugin.getTimerUtils().stopTimer(player);
                }
                
                // Reset player time back to world time
                this.plugin.resetTrackGameTime(player);

                if (this.plugin.getPacketSender() != null) {
                    this.plugin.getPacketSender().resetBoatUtilsToVanilla(
                        player
                    );
                    boolean dbLonely =
                        this.plugin.getDatabaseManager().getLonelyModePlayer(
                            uuid
                        );
                    this.plugin.getLonelyController().setLonelyMode(
                        player,
                        dbLonely
                    );
                }

                this.plugin.getAPI().recoverPlayerBoatState(player);
                // Entity work must run on the player's region thread (Folia).
                final Player leavePlayer = player;
                SchedulerHelper.runTaskFor(this.plugin, leavePlayer, () -> {
                    if (leavePlayer.getVehicle() != null) {
                        leavePlayer.getVehicle().remove();
                    }
                    Location respawn = leavePlayer.getWorld().getSpawnLocation();
                    SchedulerHelper.teleport(leavePlayer, respawn);
                    // Restore default hotbar after leaving event
                    if (this.plugin.getHotbarController() != null) {
                        this.plugin.getHotbarController().giveHotbarItems(leavePlayer);
                    }
                });
                if (!keptOffline) {
                    event.removeSubscriber(uuid);
                    this.playerActiveEvent.remove(uuid);
                }
                if (this.plugin.getDailyRaceManager() != null) {
                    this.plugin.getDailyRaceManager().notifyPlayerLeavePractice(uuid);
                }
                player.sendMessage(
                    "§e⚠ Você saiu do evento: §f" + event.getDisplayName()
                );
                return true;
            }
        }
    }

    public boolean removeEvent(int eventId) {
        Events event = (Events) this.activeEvents.get(eventId);
        if (event == null) {
            return false;
        }

        cleanupEventInMemory(event);

        this.activeEvents.remove(eventId);
        this.eventsByName.remove(event.getDisplayName().toLowerCase());
        this.playerActiveEvent.entrySet().removeIf(
            entry -> ((Events) entry.getValue()).getId() == eventId
        );

        this.dbManager.deleteEvent(eventId);
        this.plugin.getDebugManager().logRaceSystem(
                "Event removed: " + event.getDisplayName() + " (ID=" + eventId + ")"
        );
        return true;
    }

    private void cleanupEventInMemory(Events event) {
        event.getEventCountdown().stop();

        for (Rounds round : event.getEventSchedule().getRounds().values()) {
            for (Heats heat : round.getHeats().values()) {
                HeatState state = heat.getHeatState();

                // Deleting an event has to reset every heat that is still in use (loaded
                // on the grid, starting or running). Previously only RACING/PRACTICE/
                // QUALIFYING heats were ended and everything else was left as it was, so
                // drivers stayed locked on the grid anchors of an event that no longer
                // existed. resetHeat() releases the grid anchors/boats, stops the session
                // timers, drops the scoreboard/action bar and puts the heat back to SETUP.
                if (state.isInUse()) {
                    heat.resetHeat();
                }

                // The same cleanup the non-active branch always did, also applied to the
                // heats that were just reset, so nothing survives the deleted event.
                for (UUID uuid : heat.getDrivers().keySet()) {
                    this.plugin.getDriverLookup().unregister(uuid);
                }
                if (this.plugin.getRegionListener() != null) {
                    this.plugin.getRegionListener().cleanupHeatPlayers(heat.getDrivers().keySet());
                }
            }
            round.getHeats().clear();
        }
        event.getEventSchedule().getRounds().clear();

        if (this.plugin.getSpectatorManager() != null) {
            this.plugin.getSpectatorManager().removeEventSpectators(event);
        }
    }

    public EventsDatabaseManager getDatabaseManager() {
        return this.dbManager;
    }

    public Optional<Events> getEventById(int eventId) {
        return Optional.ofNullable((Events) this.activeEvents.get(eventId));
    }

    public QualificationManager getQualificationManager() {
        return this.qualificationManager;
    }

    public Collection<Events> getActiveEvents() {
        return this.activeEvents.values();
    }

    public Collection<Events> getAllEvents() {
        return this.getActiveEvents();
    }

    public CompletableFuture<Events> createEvent(
        UUID creatorUUID,
        String eventName,
        String track
    ) {
        return this.dbManager.createEvent(
            creatorUUID,
            eventName,
            track
        ).thenApply(eventId -> {
            if (eventId == -1) {
                this.plugin.getDebugManager().logDatabaseOperation(
                    "Failed to create event in database: " + eventName
                );
                return null;
            } else {
                Events event = new Events(
                    this.plugin,
                    this,
                    eventId,
                    creatorUUID,
                    eventName
                );
                event.setTrackNameWS(track);
                this.activeEvents.put(eventId, event);
                this.eventsByName.put(eventName.toLowerCase(), event);
                this.plugin.getDebugManager().logRaceSystem(
                    "Evento criado: " + eventName + " (ID=" + eventId + ")"
                );
                return event;
            }
        });
    }

    /**
     * Clones an existing event (structure only: rounds + heats + heat config).
     * Does NOT copy signups/drivers/results. Returns the new event.
     */
    public CompletableFuture<Events> cloneEvent(
        Events source,
        String newName,
        UUID creatorUUID
    ) {
        if (source == null || newName == null || newName.trim().isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        String trackNameWS = source.getTrackNameWS();

        return this.dbManager.createEvent(creatorUUID, newName, trackNameWS)
            .thenCompose(eventId -> {
                if (eventId == -1) {
                    this.plugin.getDebugManager().logDatabaseOperation(
                        "Failed to clone event: could not create event " + newName
                    );
                    return CompletableFuture.completedFuture(null);
                }

                final Events newEvent = new Events(
                    this.plugin,
                    this,
                    eventId,
                    creatorUUID,
                    newName
                );
                newEvent.setTrackNameWS(trackNameWS);
                if (source.isOpenSign() != newEvent.isOpenSign()) {
                    newEvent.setOpenSign(source.isOpenSign());
                    this.dbManager.updateEventOpenSign(eventId, source.isOpenSign());
                }

                List<Rounds> sourceRounds =
                    source.getEventSchedule().getRoundsOrdered();

                CompletableFuture<Void> roundChain =
                    CompletableFuture.completedFuture(null);

                for (Rounds srcRound : sourceRounds) {
                    roundChain = roundChain.thenCompose(v ->
                        this.dbManager.createRound(
                            eventId,
                            srcRound.getRoundIndex(),
                            srcRound.getRoundType()
                        ).thenCompose(roundId -> {
                            if (roundId == -1) {
                                this.plugin.getDebugManager().logDatabaseOperation(
                                    "Failed to clone round R" +
                                        srcRound.getRoundIndex()
                                );
                                return CompletableFuture.completedFuture(null);
                            }

                            Rounds newRound = newEvent
                                .getEventSchedule()
                                .createRound(
                                    srcRound.getRoundIndex(),
                                    srcRound.getRoundType()
                                );
                            newRound.setId(roundId);
                            newRound.setEventId(eventId);

                            List<Heats> srcHeats = srcRound.getHeats()
                                .values()
                                .stream()
                                .sorted(Comparator.comparingInt(Heats::getHeatNumber))
                                .toList();

                            CompletableFuture<Void> heatChain =
                                CompletableFuture.completedFuture(null);

                            for (Heats srcHeat : srcHeats) {
                                heatChain = heatChain.thenCompose(hv -> {
                                    int totalLaps = srcHeat.getTotalLaps() == null
                                        ? 0
                                        : srcHeat.getTotalLaps();
                                    int totalPits = srcHeat.getTotalPits() == null
                                        ? 0
                                        : srcHeat.getTotalPits();
                                    int timeLimit = srcHeat.getTimeLimit() == null
                                        ? 0
                                        : srcHeat.getTimeLimit();
                                    int startDelay = srcHeat.getStartDelay() == null
                                        ? 0
                                        : srcHeat.getStartDelay();
                                    int maxDrivers = srcHeat.getMaxDrivers() == null
                                        ? -1
                                        : srcHeat.getMaxDrivers();

                                    return this.dbManager.createHeat(
                                        roundId,
                                        srcHeat.getHeatNumber(),
                                        totalLaps,
                                        totalPits,
                                        timeLimit,
                                        startDelay,
                                        maxDrivers,
                                        srcHeat.isLonely(),
                                        srcHeat.isCanReset(),
                                        srcHeat.isLapReset(),
                                        srcHeat.isDrsEnabled(),
                                        srcHeat.getDriverSwap(),
                                        srcHeat.getCollisionMode().name(),
                                        srcHeat.getDrsdowntime(),
                                        srcHeat.getDrsdownpower(),
                                        srcHeat.getreversegrid(),
                                        srcHeat.getDeltaGhosting(),
                                        srcHeat.isPushtopass(),
                                        srcHeat.getpushtopasspower(),
                                        srcHeat.getrealistc(),
                                        srcHeat.getEliminationIntervalSeconds(),
                                        srcHeat.getMinimumDrivers()
                                    ).thenCompose(heatId -> {
                                        if (heatId == -1) {
                                            this.plugin.getDebugManager().logDatabaseOperation(
                                                "Failed to clone heat H" +
                                                    srcHeat.getHeatNumber()
                                            );
                                            return CompletableFuture.completedFuture(null);
                                        }

                                        Heats newHeat = newRound.createHeat(
                                            srcHeat.getHeatNumber()
                                        );
                                        newHeat.setId(heatId);
                                        newHeat.setRoundId(roundId);
                                        newHeat.setTimeLimit(srcHeat.getTimeLimit());
                                        newHeat.setTotalLaps(srcHeat.getTotalLaps());
                                        newHeat.setTotalPits(srcHeat.getTotalPits());
                                        newHeat.setStartDelay(srcHeat.getStartDelay());
                                        newHeat.setMaxDrivers(srcHeat.getMaxDrivers());
                                        newHeat.setCanReset(srcHeat.isCanReset());
                                        newHeat.setLonely(srcHeat.isLonely());
                                        newHeat.setLapReset(srcHeat.isLapReset());
                                        newHeat.setCollisionMode(srcHeat.getCollisionMode());
                                        newHeat.setDrsEnabled(srcHeat.isDrsEnabled());
                                        newHeat.setDriverSwap(srcHeat.getDriverSwap());
                                        newHeat.setDrsdowntime(srcHeat.getDrsdowntime());
                                        newHeat.setDrsdownpower(srcHeat.getDrsdownpower());
                                        newHeat.setreversegrid(srcHeat.getreversegrid());
                                        newHeat.setDeltaghosting(srcHeat.getDeltaGhosting());
                                        newHeat.setPushtopass(srcHeat.isPushtopass());
                                        newHeat.setpushtopasspower(srcHeat.getpushtopasspower());
                                        newHeat.setrealistc(srcHeat.getrealistc());
                                        newHeat.setEliminationIntervalSeconds(
                                            srcHeat.getEliminationIntervalSeconds()
                                        );
                                        newHeat.setMinimumDrivers(
                                            srcHeat.getMinimumDrivers()
                                        );
                                        newHeat.setElimination(srcHeat.isElimination());
                                        newHeat.setFinalRaceTimeoutSeconds(
                                            srcHeat.getFinalRaceTimeoutSeconds()
                                        );
                                        newHeat.setRowStartDelayMs(
                                            srcHeat.getRowStartDelayMs()
                                        );
                                        newHeat.setErsEnabled(srcHeat.isErsEnabled());
                                        newHeat.setOnlyBedrock(srcHeat.getOnlyBedrock());
                                        newHeat.setHeatConfig(srcHeat.getHeatConfig().copy());
                                        newHeat.setTrackNameWS(trackNameWS);

                                        // Persist full config (fields not in createHeat)
                                        this.dbManager.updateHeatFullConfig(
                                            heatId,
                                            srcHeat.getTotalLaps(),
                                            srcHeat.getTotalPits(),
                                            srcHeat.getTimeLimit(),
                                            srcHeat.getStartDelay(),
                                            srcHeat.getMaxDrivers(),
                                            srcHeat.isLonely(),
                                            srcHeat.isCanReset(),
                                            srcHeat.isLapReset(),
                                            srcHeat.getCollisionMode(),
                                            srcHeat.isDrsEnabled(),
                                            srcHeat.getDriverSwap(),
                                            srcHeat.getDrsdowntime(),
                                            srcHeat.getDrsdownpower(),
                                            srcHeat.getreversegrid(),
                                            srcHeat.getDeltaGhosting(),
                                            srcHeat.isPushtopass(),
                                            srcHeat.getpushtopasspower(),
                                            srcHeat.getrealistc(),
                                            srcHeat.getEliminationIntervalSeconds(),
                                            srcHeat.getMinimumDrivers(),
                                            srcHeat.getRowStartDelayMs(),
                                            srcHeat.getFinalRaceTimeoutSeconds(),
                                            srcHeat.isErsEnabled(),
                                            srcHeat.getHeatConfig().toJson()
                                        );

                                        return CompletableFuture.completedFuture(null);
                                    });
                                });
                            }

                            return heatChain;
                        })
                    );
                }

                return roundChain.thenApply(v -> {
                    this.activeEvents.put(eventId, newEvent);
                    this.eventsByName.put(newName.toLowerCase(), newEvent);
                    this.plugin.getDebugManager().logRaceSystem(
                        "Evento clonado: " + newName + " (ID=" + eventId + ")"
                    );
                    return newEvent;
                });
            });
    }
    public CompletableFuture<Rounds> createRound(
        Events event,
        RoundType roundType,
        int roundNumber
    ) {
        return this.dbManager.createRound(
            event.getId(),
            roundNumber,
            roundType
        ).thenApply(roundId -> {
            if (roundId == -1) {
                this.plugin.getDebugManager().logDatabaseOperation(
                    "Falha ao criar round no banco de dados"
                );
                return null;
            } else {
                Rounds round = event
                    .getEventSchedule()
                    .createRound(roundNumber, roundType);
                round.setId(roundId);
                round.setEventId(event.getId());
                this.plugin.getDebugManager().logRaceSystem(
                    "Round created: R" +
                        roundNumber +
                        " (" +
                        String.valueOf(roundType) +
                        ") no evento " +
                        event.getDisplayName()
                );
                return round;
            }
        });
    }

    public CompletableFuture<Heats> createHeat(Rounds round, int heatNumber) {
        int totalLaps;
        int totalPitstops = 0;
        int timeLimit;
        int startDelay;
        int maxDrivers = 1000;
        boolean lonely;
        boolean canReset = true;
        if (round.getType() == RoundType.PRACTICE) {
            totalLaps = 0;
            timeLimit = 15;
            lonely = true;
            startDelay = 0;
        } else if (round.getType() == RoundType.QUALIFICATION || round.getType() == RoundType.SPRINT_QUALIFICATION) {
            totalLaps = 0;
            timeLimit = 10;
            lonely = true;
            startDelay = 5;
        } else if (round.getType() == RoundType.PODIUM) {
            totalLaps = 0;
            timeLimit = 0;
            lonely = true;
            startDelay = 0;
        } else {
            lonely = false;
            startDelay = 5;
            totalLaps = 5;
            timeLimit = 0;
        }

        int eliminationIntervalSeconds = 30;
        int minimumDrivers = 2;
        if (round.getType() == RoundType.ELIMINATION && round instanceof EliminationRound) {
            eliminationIntervalSeconds = ((EliminationRound) round).getEliminationIntervalSeconds();
            minimumDrivers = ((EliminationRound) round).getMinimumDrivers();
        }

        return this.dbManager.createHeat(
            round.getId(),
            1,
            totalLaps,
            totalPitstops,
            0,
            0,
            -1,
            false,
            false,
            false,
            false,
            false,
            "HIGH",
            (double) 0.0F,
            0.052,
            false,
            (double) 0.0F,
            false,
            (double) 0.0F,
            false,
            eliminationIntervalSeconds,
            minimumDrivers
        ).thenApply(heatId -> {
            if (heatId == -1) {
                this.plugin.getDebugManager().logDatabaseOperation(
                    "Falha ao criar heat no banco de dados"
                );
                return null;
            } else {
                Heats heat = round.createHeat(heatNumber);
                heat.setId(heatId);
                heat.setRoundId(round.getId());
                heat.setTotalLaps(totalLaps);
                heat.setTotalPits(totalPitstops);
                heat.setTimeLimit(timeLimit);
                heat.setStartDelay(startDelay);
                heat.setMaxDrivers(maxDrivers);
                heat.setLonely(lonely);
                heat.setCanReset(canReset);
                if (
                    round.getEvent() != null &&
                    round.getEvent().getTrackNameWS() != null
                ) {
                    heat.setTrackNameWS(round.getEvent().getTrackNameWS());
                }

                this.plugin.getDebugManager().logRaceSystem(
                    "Heat created in round R" + round.getRoundNumber()
                );
                return heat;
            }
        });
    }

    public boolean removeRound(Rounds round) {
        Events event = round.getEvent();
        if (event == null) {
            return false;
        } else {
            if (round.getId() > 0) {
                this.dbManager.deleteRound(round.getId());
            }

            event.getEventSchedule().removeRound(round.getRoundNumber());
            this.plugin.getDebugManager().logRaceSystem(
                "Round removed: R" + round.getRoundNumber()
            );
            return true;
        }
    }

    public boolean removeHeat(Heats heat) {
        Rounds round = heat.getRound();
        if (round == null) {
            return false;
        } else {
            // A removed heat must not leave its gimmicks pasted in the world.
            this.plugin.getGimmickManager().cleanupHeat(heat.getId());

            if (heat.getId() > 0) {
                this.dbManager.deleteHeat(heat.getId());
            }

            round.removeHeat(heat.getHeatNumber());
            this.plugin.getDebugManager().logRaceSystem(
                "Heat removed from round R" + round.getRoundNumber()
            );
            return true;
        }
    }

    public void processQualification(Events event, Rounds qualificationRound) {
        this.qualificationManager.processQualificationResults(
            event,
            qualificationRound
        );
    }

    /**
     * Sends every heat that is still in use back to SETUP, so a server shutdown does not leave a
     * heat persisting as LOADED/STARTING/RACING/QUALIFYING/PRACTICE and coming back loaded on the
     * next start. Heats that already finished (and those that are already at rest) are untouched.
     *
     * <p>Call it while the database connection is still open. The write is synchronous on purpose:
     * async writes can be lost during shutdown.</p>
     *
     * <p>The in-memory heat states are deliberately left alone so the other managers' shutdown
     * logic keeps behaving exactly as before (QuickRaceManager#shutdown resets its own
     * loaded/starting/racing heat). Across a restart only the persisted state matters, and that
     * is what this updates.</p>
     */
    public void prepareForShutdown() {
        int reset = this.dbManager.resetInUseHeatStates();
        this.plugin.getDebugManager().logRaceSystem(
            reset < 0
                ? "Shutdown: failed to send the loaded/running heats back to SETUP"
                : "Shutdown: " + reset + " heat(s) that were loaded/running were sent back to SETUP"
        );
    }

    public void shutdown() {
        this.activeEvents.clear();
        this.eventsByName.clear();
        this.playerActiveEvent.clear();
        this.plugin.getDebugManager().logRaceSystem(
            "RaceEventManager shut down."
        );
    }
}
