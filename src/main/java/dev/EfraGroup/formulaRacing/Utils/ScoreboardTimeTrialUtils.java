package dev.EfraGroup.formulaRacing.Utils;

import dev.EfraGroup.formulaRacing.Database.DatabaseManager;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.TimeTrial.Timing.OfficialTime;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import dev.EfraGroup.formulaRacing.Utils.scoreboard.ScoreboardOwnershipCoordinator;
import dev.EfraGroup.formulaRacing.Utils.scoreboard.style.TimingScoreboardStyle;
import dev.EfraGroup.formulaRacing.Utils.scoreboard.v2.provider.ScoreboardAdapter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.md_5.bungee.api.ChatColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

public class ScoreboardTimeTrialUtils {

    private static final int MAX_LINES = 15;

    /** Which TT board a player is currently viewing. */
    private enum BoardMode { NORMAL, SESSION }

    private final Map<UUID, BoardMode> boardModes = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerTracks = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerTrackOwners =
        new ConcurrentHashMap<>();
    private final DatabaseManager mysql;
    private final ScoreboardAdapter adapter;
    private final ScoreboardOwnershipCoordinator ownershipCoordinator;
    private boolean running = false;
    private final Map<String, CachedLeaderboard> leaderboardCache =
        new ConcurrentHashMap<>();
    private final Map<String, String> trackOwnerCache =
        new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> enabledCache = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEnabledCheck = new ConcurrentHashMap<>();
    private final Map<UUID, List<Long>> sessionFinishes = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> sessionAttempts = new ConcurrentHashMap<>();

    public void recordAttempt(Player player) {
        if (player == null) return;
        this.sessionAttempts.merge(player.getUniqueId(), 1, Integer::sum);
        this.sessionFinishes.putIfAbsent(player.getUniqueId(), java.util.Collections.synchronizedList(new ArrayList<>()));
    }

    public void recordFinish(Player player, long timeMillis) {
        if (player == null) return;
        this.sessionFinishes
            .computeIfAbsent(player.getUniqueId(), k -> java.util.Collections.synchronizedList(new ArrayList<>()))
            .add(timeMillis);
    }

    public void clearSession(Player player) {
        if (player == null) return;
        this.sessionFinishes.remove(player.getUniqueId());
        this.sessionAttempts.remove(player.getUniqueId());
    }

    public List<Long> getSessionFinishes(Player player) {
        if (player == null) return new ArrayList<>();
        return new ArrayList<>(this.sessionFinishes.getOrDefault(player.getUniqueId(), new ArrayList<>()));
    }

    public int getSessionAttempts(Player player) {
        if (player == null) return 0;
        return this.sessionAttempts.getOrDefault(player.getUniqueId(), 0);
    }
    private final Map<UUID, Long> lastCompactCheck = new ConcurrentHashMap<>();
    private static final long SETTINGS_TTL = 5000L;

    public ScoreboardTimeTrialUtils(
        FormulaRacing plugin,
        DatabaseManager mysql,
        ScoreboardAdapter adapter,
        ScoreboardOwnershipCoordinator ownershipCoordinator
    ) {
        this.mysql = mysql;
        this.adapter = adapter;
        this.ownershipCoordinator = ownershipCoordinator;
    }

    public void startAutoUpdate() {
        if (this.running) {
            return;
        }
        this.running = true;
        SchedulerHelper.runTaskTimer(FormulaRacing.getInstance(), () -> {
            for (Player player : Bukkit.getOnlinePlayers()) {
                String trackName =
                    ScoreboardTimeTrialUtils.this.playerTracks.get(
                        player.getUniqueId()
                    );
                if (trackName == null) {
                    continue;
                }
                ScoreboardTimeTrialUtils.this.show(player, trackName);
            }
        }, 0L, 20L);
    }

    /** Keeps the player's current board mode (used by region/menu/reset callers). */
    public void setPlayerTrack(Player player, String trackName, String ownerName) {
        BoardMode mode = this.boardModes.getOrDefault(player.getUniqueId(), BoardMode.NORMAL);
        setPlayerTrack(player, trackName, ownerName, mode);
    }

    /** Explicitly selects the classic leaderboard board. */
    public void setNormalTrack(Player player, String trackName, String ownerName) {
        setPlayerTrack(player, trackName, ownerName, BoardMode.NORMAL);
    }

    /** Explicitly selects the session-stats board (/t session). */
    public void setSessionTrack(Player player, String trackName, String ownerName) {
        setPlayerTrack(player, trackName, ownerName, BoardMode.SESSION);
    }

    private void setPlayerTrack(
        Player player,
        String trackName,
        String ownerName,
        BoardMode mode
    ) {
        UUID uuid = player.getUniqueId();
        String lastTrack = this.playerTracks.get(uuid);
        BoardMode lastMode = this.boardModes.get(uuid);
        boolean changed = lastTrack == null
            || !lastTrack.equalsIgnoreCase(trackName)
            || lastMode != mode;
        if (changed) {
            this.clearSession(player);
        }
        this.boardModes.put(uuid, mode);
        this.playerTracks.put(uuid, trackName);
        if (ownerName != null) {
            this.playerTrackOwners.put(uuid, ownerName);
        }
        if (mode == BoardMode.SESSION) {
            this.recordAttempt(player);
        }
        this.show(player, trackName);
    }

    public void clearPlayerTrack(Player player) {
        this.playerTracks.remove(player.getUniqueId());
        this.playerTrackOwners.remove(player.getUniqueId());
        this.ownershipCoordinator.release(
            player.getUniqueId(),
            ScoreboardOwnershipCoordinator.Mode.TIME_TRIAL
        );
        this.adapter.delete(player);
    }

    public boolean show(Player player, String trackName) {
        if (player == null || !player.isOnline()) {
            return false;
        }
        if (
            FormulaRacing.getInstance().getTimeTrialDuels() != null &&
            FormulaRacing.getInstance()
                .getTimeTrialDuels()
                .isPlayerInActiveDuelCached(player.getUniqueId())
        ) {
            return false;
        }

        long now = System.currentTimeMillis();
        boolean enabled;
        if (
            this.enabledCache.containsKey(player.getUniqueId()) &&
            now - this.lastEnabledCheck.getOrDefault(player.getUniqueId(), 0L) <
            SETTINGS_TTL
        ) {
            enabled = this.enabledCache.get(player.getUniqueId());
        } else {
            enabled = this.mysql.getTimeTrialScoreboard(player.getUniqueId());
            this.enabledCache.put(player.getUniqueId(), enabled);
            this.lastEnabledCheck.put(player.getUniqueId(), now);
        }

        if (!enabled) {
            this.ownershipCoordinator.release(
                player.getUniqueId(),
                ScoreboardOwnershipCoordinator.Mode.TIME_TRIAL
            );
            this.adapter.delete(player);
            return false;
        }

        if (
            !this.ownershipCoordinator.acquire(
                player.getUniqueId(),
                ScoreboardOwnershipCoordinator.Mode.TIME_TRIAL
            )
        ) {
            return false;
        }
        if (
            !this.ownershipCoordinator.isOwner(
                player.getUniqueId(),
                ScoreboardOwnershipCoordinator.Mode.TIME_TRIAL
            )
        ) {
            return false;
        }

        this.adapter.create(player);
        try {
            this.updateBoard(player, trackName);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private void updateBoard(Player player, String trackName) {
        BoardMode mode = this.boardModes.getOrDefault(player.getUniqueId(), BoardMode.NORMAL);
        if (mode == BoardMode.SESSION) {
            updateSessionBoard(player, trackName);
        } else {
            updateLeaderboardBoard(player, trackName);
        }
    }

    private void updateSessionBoard(Player player, String trackName) {
        TranslationUtil tu = FormulaRacing.getInstance().getTranslationUtil();
        this.adapter.updateTitle(
            player,
            this.boldTitle(tu.getTranslated(player, "scoreboard_tt_title"))
        );

        List<Long> finishes = this.getSessionFinishes(player);
        int attempts = this.getSessionAttempts(player);
        if (attempts == 0) {
            attempts = finishes.size();
        }

        long totalFinishes = finishes.size();
        long totalTime = 0L;
        long bestTime = -1L;
        long slowestTime = -1L;
        for (long t : finishes) {
            totalTime += t;
            if (bestTime == -1L || t < bestTime) bestTime = t;
            if (slowestTime == -1L || t > slowestTime) slowestTime = t;
        }
        long averageTime = (totalFinishes > 0) ? (totalTime / totalFinishes) : -1L;
        long percentage = (attempts > 0) ? (totalFinishes * 100 / attempts) : 0L;

        String finishColor = "&c";
        if (percentage > 67) finishColor = "&a";
        else if (percentage > 33) finishColor = "&e";

        List<String> lines = new ArrayList<>();
        lines.add(
            "&f&l" +
                tu.getTranslated(player, "scoreboard_tt_track", "{track}", trackName)
        );

        String creator = this.playerTrackOwners.getOrDefault(
            player.getUniqueId(),
            this.trackOwnerCache.get(trackName)
        );
        if (creator == null) {
            creator = this.mysql.getTrackOwner(trackName);
            if (creator != null) {
                this.trackOwnerCache.put(trackName, creator);
            }
        }
        if (creator != null) {
            lines.add("&f&l" + tu.getTranslated(player, "scoreboard_tt_by", "{creator}", creator));
        }

        lines.add("");
        lines.add("&e" + "Finishes: " + finishColor + totalFinishes + "/" + attempts + " (" + percentage + "%)");
        lines.add("&e" + "Average: " + (averageTime != -1L ? formatMs(averageTime) : "(-)"));
        lines.add("&a" + "Best: " + (bestTime != -1L ? formatMs(bestTime) : "(-)"));

        lines.add("");
        int count = finishes.size();
        int limit = Math.max(0, count - 10);
        if (count != 0) {
            for (int i = count; i > limit; i--) {
                long time = finishes.get(i - 1);
                String lineColor = "&7";
                if (time == bestTime) lineColor = "&a";
                else if (time == slowestTime) lineColor = "&c";
                lines.add("&f" + i + ". " + lineColor + formatMs(time));
            }
        }

        lines.add("");
        lines.add("&ewolfnetwork.com.br");
        this.adapter.updateLines(player, lines);
    }

    /** Classic TT board: track leaderboard around the viewer's position. */
    private void updateLeaderboardBoard(Player player, String trackName) {
        List<DatabaseManager.TrackRecord> allRecords;
        CachedLeaderboard cached = this.leaderboardCache.get(trackName);

        if (cached == null || cached.isExpired(10000L)) {
            allRecords = this.mysql.getTopTimes(trackName);
            if (allRecords == null) {
                allRecords = new ArrayList<>();
            }
            allRecords.sort(ScoreboardTimeTrialUtils::compareBoardRecords);
            this.leaderboardCache.put(trackName, new CachedLeaderboard(allRecords));
        } else {
            allRecords = cached.records;
        }

        int myPos = -1;
        for (int i = 0; i < allRecords.size(); i++) {
            if (allRecords.get(i).getPlayerName().equals(player.getName())) {
                myPos = i;
                break;
            }
        }

        TranslationUtil tu = FormulaRacing.getInstance().getTranslationUtil();
        this.adapter.updateTitle(
            player,
            this.boldTitle(tu.getTranslated(player, "scoreboard_tt_title"))
        );

        boolean compact = this.mysql.getPlayerCompactMode(player.getUniqueId());
        String footer = "&ewolfnetwork.com.br";

        List<String> lines = new ArrayList<>();
        lines.add("&f&l" + tu.getTranslated(player, "scoreboard_tt_track", "{track}", trackName));

        String creator = this.playerTrackOwners.getOrDefault(
            player.getUniqueId(),
            this.trackOwnerCache.get(trackName)
        );
        if (creator == null) {
            creator = this.mysql.getTrackOwner(trackName);
            if (creator != null) {
                this.trackOwnerCache.put(trackName, creator);
            }
        }
        if (creator != null) {
            lines.add("&f&l" + tu.getTranslated(player, "scoreboard_tt_by", "{creator}", creator));
        }

        lines.add("");
        lines.add(this.boldTitle("&e" + tu.getTranslated(player, "scoreboard_tt_leaderboard")));

        List<Integer> neighborIndexes = new ArrayList<>();
        DatabaseManager.TrackRecord firstPlace = null;
        boolean includeSeparator = false;
        int footerLines = 3;
        int availableForEntries = Math.max(3, MAX_LINES - lines.size() - footerLines);

        if (myPos == -1 || myPos < 5) {
            int limit = Math.min(allRecords.size(), availableForEntries);
            for (int i = 0; i < limit; i++) {
                neighborIndexes.add(i);
            }
        } else {
            boolean canShowLeaderAndStillCenter = availableForEntries >= 7;
            int neighborsLimit = availableForEntries;
            int minIndex = 0;
            if (canShowLeaderAndStillCenter) {
                firstPlace = allRecords.get(0);
                includeSeparator = true;
                neighborsLimit -= 2;
                minIndex = 1;
            }
            int start = Math.max(minIndex, myPos - neighborsLimit / 2);
            int end = Math.min(allRecords.size() - 1, start + neighborsLimit - 1);
            start = Math.max(minIndex, end - neighborsLimit + 1);
            for (int i = start; i <= end; i++) {
                if (canShowLeaderAndStillCenter && i == 0) {
                    continue;
                }
                neighborIndexes.add(i);
            }
        }

        if (firstPlace != null) {
            lines.add(formatRecordLine(firstPlace, 1, player.getName(), player, compact));
        }
        if (includeSeparator) {
            lines.add("");
        }
        for (int index : neighborIndexes) {
            lines.add(formatRecordLine(allRecords.get(index), index + 1, player.getName(), player, compact));
        }

        lines.add("");
        lines.add(footer);
        this.adapter.updateLines(player, lines);
    }

    private static String formatMs(long ms) {
        long minutes = ms / 60000L;
        long seconds = (ms % 60000L) / 1000L;
        long millis = ms % 1000L;
        if (minutes > 0) {
            return String.format("%02d:%02d.%03d", minutes, seconds, millis);
        }
        return String.format("%02d.%03d", seconds, millis);
    }

    /**
     * Reproduces the board order of {@link DatabaseManager#getTopTimes(String)}:
     * finished runs first, then checkpoints reached — but only among unfinished
     * runs — and finally official ticks as the primary key with display millis
     * and bestTime as fallbacks.
     *
     * <p>Implemented as a single comparison method on purpose. Building this out of
     * {@code Comparator.thenComparing(...)} with a conditional lambda that returns 0
     * for finished runs produces an inconsistent comparator, which can make TimSort
     * fail with "Comparison method violates its general contract!".
     */
    private static int compareBoardRecords(
        DatabaseManager.TrackRecord a,
        DatabaseManager.TrackRecord b
    ) {
        if (a.isFinished() != b.isFinished()) {
            return a.isFinished() ? -1 : 1;
        }
        if (!a.isFinished()) {
            int checkpoints = Integer.compare(
                b.getCheckpointsReached(),
                a.getCheckpointsReached()
            );
            if (checkpoints != 0) {
                return checkpoints;
            }
        }
        int ticks = Integer.compare(officialTicksOf(a), officialTicksOf(b));
        if (ticks != 0) {
            return ticks;
        }
        int millis = Integer.compare(displayMillisOf(a), displayMillisOf(b));
        if (millis != 0) {
            return millis;
        }
        int bestTime = Double.compare(a.getTime(), b.getTime());
        return bestTime != 0
            ? bestTime
            : Long.compare(a.getTimeCreated(), b.getTimeCreated());
    }

    /** Official tick count, falling back to bestTime for legacy rows. */
    private static int officialTicksOf(DatabaseManager.TrackRecord tr) {
        OfficialTime official = tr.getOfficialTime();
        return official != null
            ? official.officialTicks()
            : (int) Math.max(0L, Math.round(tr.getTime() * 20.0));
    }

    /** Display milliseconds, falling back to bestTime for legacy rows. */
    private static int displayMillisOf(DatabaseManager.TrackRecord tr) {
        OfficialTime official = tr.getOfficialTime();
        return official != null
            ? official.displayMillis()
            : (int) Math.max(0L, Math.round(tr.getTime() * 1000.0));
    }

    private String formatRecordLine(
        DatabaseManager.TrackRecord tr,
        int pos,
        String observerName,
        Player viewer,
        boolean compact
    ) {
        boolean isMe = tr.getPlayerName().equals(observerName);
        String color;
        if (isMe) {
            color = "&f";
        } else if (pos >= 4 && pos <= 9) {
            color = "&7";
        } else {
            switch (pos) {
                case 1 -> color = "&e";
                case 2 -> color = "&7";
                case 3 -> color = "&c";
                default -> color = "&f";
            }
        }

        String timeRaw = tr.isFinished()
            ? this.formatTime(tr.getTime())
            : tr.getCheckpointsReached() +
              "CP (" +
              this.formatTime(tr.getTime()) +
              ")";
        String timeDisplay = isMe
            ? "&f&l" + TimingScoreboardStyle.padRight(timeRaw, 12) + "&r"
            : "&f" + TimingScoreboardStyle.padRight(timeRaw, 12);
        String configured = FormulaRacing.getInstance()
            .getConfig()
            .getString("scoreboard.style.accent-marker", "┃");
        String accent = TimingScoreboardStyle.normalizeAccentMarker(configured);
        String nameBase = isMe
            ? ChatColor.stripColor(
                  FormulaRacing.getInstance()
                      .getTranslationUtil()
                      .getTranslated(viewer, "scoreboard_tt_you")
              )
            : tr.getPlayerName();
        // Compact mode: player names shrink to their first 3 letters (Joka_10 →
        // Jok) so the board gets narrower. The "you" label is kept as-is.
        if (compact && !isMe && nameBase != null && nameBase.length() > 3) {
            nameBase = nameBase.substring(0, 3);
        }
        String nameColor = isMe ? "&f&l" : "&f&r";
        String nameDisplay =
            nameColor +
                TimingScoreboardStyle.padRight(nameBase, compact ? 3 : 14) +
                "&r";
        // The viewer's own row is highlighted by bold weight rather than colour, so the
        // time column stays readable in the same white as everyone else's. The &r after
        // the number stops the bold from leaking into the time column.
        String rank = (isMe ? color + "&l" : color) + ordinal(pos) + (isMe ? "&r" : "");

        // Separator bars (||): first bar uses the player's chosen primary colour
        // (color1), second bar uses their accent colour (color2), both bold+italic.
        UUID recordUuid = this.resolvePlayerUuid(tr.getPlayerName());
        String bar1Color = recordUuid != null
            ? hexToMinecraft(this.mysql.getPlayerColor1(recordUuid))
            : color;
        String bar2Color = recordUuid != null
            ? hexToMinecraft(this.mysql.getPlayerColor2(recordUuid))
            : color;
        String marker = bar1Color + "&o&l" + accent + "&r" + bar2Color + "&o&l" + accent + "&r";

        return rank + " " + timeDisplay + " " + marker + " " + nameDisplay;
    }

    /** English ordinal: 1st, 2nd, 3rd, 4th... (11th/12th/13th are the teens exception). */
    private static String ordinal(int n) {
        int mod100 = Math.abs(n) % 100;
        if (mod100 >= 11 && mod100 <= 13) {
            return n + "th";
        }
        return switch (Math.abs(n) % 10) {
            case 1 -> n + "st";
            case 2 -> n + "nd";
            case 3 -> n + "rd";
            default -> n + "th";
        };
    }

    private UUID resolvePlayerUuid(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return null;
        }
        // Prefer the database lookup so stored records (whose colour is persisted by
        // uuid) resolve reliably — not just players the server already knows about.
        UUID fromDb = this.mysql.getPlayerUUIDByName(playerName);
        if (fromDb != null) {
            return fromDb;
        }
        Player online = Bukkit.getPlayerExact(playerName);
        if (online != null) {
            return online.getUniqueId();
        }
        OfflinePlayer offline = Bukkit.getOfflinePlayer(playerName);
        return (offline != null && offline.hasPlayedBefore()) ? offline.getUniqueId() : null;
    }

    private static String hexToMinecraft(String hex) {
        if (hex == null || hex.isBlank()) {
            return "&f";
        }
        String clean = hex.startsWith("#") ? hex.substring(1) : hex;
        if (clean.length() != 6) {
            return "&f";
        }
        return "&#" + clean.toLowerCase();
    }

    public String formatTime(double timeInSeconds) {
        long minutes = (long) (timeInSeconds / 60.0);
        long seconds = (long) (timeInSeconds % 60.0);
        long millis = (long) ((timeInSeconds - Math.floor(timeInSeconds)) *
            1000.0);
        if (minutes > 0L) {
            return String.format("%d:%02d.%03d", minutes, seconds, millis);
        }
        return String.format("%d.%03d", seconds, millis);
    }

    private String boldTitle(String title) {
        if (title == null || title.isEmpty()) {
            return "&l";
        }
        if (title.length() >= 2 && title.charAt(0) == '&') {
            return title.substring(0, 2) + "&l" + title.substring(2);
        }
        return "&l" + title;
    }

    public void clearAll() {
        for (UUID uuid : this.playerTracks.keySet()) {
            this.ownershipCoordinator.release(
                uuid,
                ScoreboardOwnershipCoordinator.Mode.TIME_TRIAL
            );
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) {
                this.adapter.delete(player);
            }
        }
        this.playerTracks.clear();
        this.playerTrackOwners.clear();
    }

    /**
     * Invalida os caches por pista (melhores tempos e dono da pista). Usado quando
     * uma pista é renomeada para o scoreboard não mostrar dados do nome antigo.
     */
    public void clearTrackCaches() {
        this.leaderboardCache.clear();
        this.trackOwnerCache.clear();
    }

    private static class CachedLeaderboard {

        final List<DatabaseManager.TrackRecord> records;
        final long timestamp;

        CachedLeaderboard(List<DatabaseManager.TrackRecord> records) {
            this.records = records;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired(long ttl) {
            return System.currentTimeMillis() - this.timestamp > ttl;
        }
    }
}
