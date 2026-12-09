# Comparação: TimingSystem (FrostHex) vs FormulaRacing

## O que o TimingSystem tem e o FormulaRacing NÃO tem (ou é inferior)

1. ✅ Sistema de driver swap completo e polido — UI right-click em pit, offline replacement, /heat swap, TeamHeatEntry, transferência de estado, evento DriverSwapEvent. (IMPLEMENTADO — ver PR #12)
2. ✅ Sistema de equipes (Teams) — Team, TeamHeatEntry, múltiplos pilotos por carro, scoreboard team. (IMPLEMENTADO — ver PR #12)
3. Regiões poligonais (Poly) com Polygonal2DRegion nativo do WorldEdit. (FormulaRacing tem poly via points string, menos robusto)
4. Spawn location por região — TrackRegion carrega spawnLocation; RESET_TO_RESET_REGION_SPAWN teleporta para o spawn da região. (FormulaRacing não armazena spawn por região de reset)
5. Opções de reset configuráveis — RESET_TO_LATEST_CHECKPOINT, RESET_TO_RESET_REGION_SPAWN, RESET_TO_TRACK_SPAWN. (FormulaRacing sempre vai para track spawn ou último checkpoint)
6. LAGSTART/LAGEND guards — já temos, mas TimingSystem tem playerResetMap() integrado e verificação de lag mais madura.
7. Driver state machine — DriverState (LOADED, STARTING, RUNNING, RESET, LAPRESET) com transições claras. (FormulaRacing tem DriverState mas menos usado)
8. Endurance/timed heats — time limit, final lap, timed races. (FormulaRacing tem TimeBasedRaceSession mas menos integrado)
9. Pit regions — TimingSystem tem região PIT dedicada e gating de swap por pit. (FormulaRacing não tem pit regions)
10. ✅ Push-to-Pass / DRS — ambos têm, mas TimingSystem tem PushToPass transfer entre drivers no swap. (IMPLEMENTADO — PTP transfer no swap, PR #12)
11. ✅ Scoreboard team-aware — TimingSystem atualiza scoreboard por equipe. (IMPLEMENTADO — BuilderSupport team-aware, PR #12)
12. Event database — EventDatabase com getHeats, getDriverFromRunningHeat. (FormulaRacing tem RaceEventManager)
13. API pública rica — TimingSystemAPI, QuickRaceAPI, events (DriverSwapEvent). (FormulaRacing tem APIFormulaRacing mas menos endpoints)
14. Boat utils mode — CustomBoatUtilsMode com edição. (FormulaRacing tem OpenBoatUtilsCommand)
15. Track options — TrackOption enum (NO_SOUL_SPEED, RESET_TO_*, etc.) com hasOption. (FormulaRacing tem HeatConfig mas menos granular)
16. Ghost/PB line — FormulaRacing tem (melhorado recentemente)

## O que o FormulaRacing tem e o TimingSystem NÃO tem (ou é inferior)

1. Compatibilidade Bedrock/Geyser — scoreboards adaptados, forms, detecção Floodgate. (TimingSystem parece Java-only)
2. Folia support — scheduler regionalizado. (TimingSystem usa Bukkit scheduler)
3. Scoreboard v2 com Adventure Components — Megavex adapter, temas (FRTheme), hex colors. (TimingSystem usa scoreboards tradicionais)
4. WolfTiming (mod timer) — integração com mod de timing preciso.
5. Ghosts com replay — gravação/replay de voltas, PB line em DUST.
6. Medalhas e conquistas — MedalManager.
7. ELO/Ranking — DatabaseManager.
8. Ligas/Campeonatos — League system completo.
9. Fantasmas (ghosts) com PB line.
10. Duelos — TimeTrialDuels.
11. Time Trial completo com checkpoints na geometria, delta de referência.
12. Dashboard web (live-map.html).
13. Hologramas (DecentHolograms/HolographicDisplays).
14. Multi-idioma — 30+ idiomas.
15. Compact mode no scoreboard.
16. Cores personalizadas (color1/color2 por jogador nos pipes).

## Resumo
TimingSystem é mais maduro em endurance/teams/driver swap e regiões poligonais.
FormulaRacing é mais maduro em Bedrock, Folia, scoreboard v2, fantasmas, ligas, duelos, multi-idioma. (Itens 1, 2, 10 e 11 implementados — PR #12; rejoin/continue após desconexão — PR #13.)
