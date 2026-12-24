package dev.aof.questqueen.progress;

import dev.aof.questqueen.QuestQueen;
import dev.aof.questqueen.compat.FtbTeamsCompat;
import net.minecraft.server.level.ServerPlayer;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which team's progress a player plays with. Teams come from FTB Teams when it is installed ({@code ftb:<uuid>}:
 * the player's party, else their personal team). Without it every player is their own team ({@code solo:<uuid>}).
 *
 * <p>Quest Queen used to keep its own teams in the {@code team_members} table. {@link #migrate} moves that
 * progress, once per player, to where the player now plays: their FTB personal team, or their solo team.
 */
public final class TeamService {
    public static final String SOLO_PREFIX = "solo:";
    /** The number of a claim that was not made in the team: a member brought it along. */
    private static final int BROUGHT_ALONG = 0;
    /** The number every claim had before 1.1.236. {@link #numberClaim} starts above it. */
    private static final int BEFORE_NUMBERS = 1;
    /** Copies rows of the second team into the first, up to the condition that says which ones. {@link #MERGE} ends it. */
    private static final String CARRY = "INSERT INTO progress(team_id, quest_id, task_id, value, completed) " +
            "SELECT ?, quest_id, task_id, CASE task_id WHEN 'claimed' THEN " + BROUGHT_ALONG + " ELSE value END, completed " +
            "FROM progress WHERE team_id = ? AND ";
    private static final String MERGE = " ON CONFLICT(team_id, quest_id, task_id) DO UPDATE SET " +
            "value = MAX(value, excluded.value), completed = MAX(completed, excluded.completed) WHERE task_id != 'choice'";
    /** Players whose legacy progress has been looked at this server session. */
    private static final Set<UUID> MIGRATED = ConcurrentHashMap.newKeySet();
    /** The FTB team each player was last seen on: the {@code player_team} table, as far as it was read this session. */
    private static final Map<UUID, String> LAST_TEAM = new ConcurrentHashMap<>();
    /** Members of a party that was just given somebody's quests. Their book and stages wait for the next team poll. */
    private static final Set<UUID> GREW = ConcurrentHashMap.newKeySet();

    /**
     * The team a player was last seen on, the number of its newest claim when they came, and the number of the last one
     * made while they were on it.
     */
    private record Seat(String team, int claimsSeen, int claimsLast) {
    }

    private TeamService() {
    }

    /** A new world or server: migration state belongs to the database that was just opened. */
    public static void resetSession() {
        MIGRATED.clear();
        LAST_TEAM.clear();
        GREW.clear();
    }

    public static String current(ServerPlayer player) {
        return current(player.getUUID());
    }

    public static String current(UUID player) {
        migrate(player);
        Optional<FtbTeamsCompat.FtbTeam> team = FtbTeamsCompat.currentTeam(player);
        if (team.isEmpty()) {
            return soloId(player);
        }
        follow(player, team.get());
        return team.get().id();
    }

    /** Whether the player's party was given quests since the last call. The team poll asks this once per player. */
    static boolean takeGrew(UUID player) {
        return GREW.remove(player);
    }

    static String soloId(UUID player) {
        return SOLO_PREFIX + player;
    }

    /** Every player whose progress lives under {@code teamId}, online or not. */
    public static List<UUID> members(String teamId) {
        if (teamId == null) {
            return List.of();
        }
        if (teamId.startsWith(SOLO_PREFIX)) {
            try {
                return List.of(UUID.fromString(teamId.substring(SOLO_PREFIX.length())));
            } catch (IllegalArgumentException exception) {
                return List.of();
            }
        }
        return FtbTeamsCompat.members(teamId).map(set -> (List<UUID>) new ArrayList<>(set)).orElse(List.of());
    }

    /**
     * Everyone who shares {@code player}'s progress, online or not, with {@code player} always first. Just the
     * player when they have no team.
     */
    public static List<UUID> membersOf(ServerPlayer player) {
        List<UUID> out = new ArrayList<>();
        out.add(player.getUUID());
        for (UUID member : members(current(player))) {
            if (!out.contains(member)) {
                out.add(member);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Moves a player's progress from where Quest Queen used to keep it to where they play now, once. Sources, in
     * order: the legacy {@code team_members} team, then {@code solo:<uuid>}. The first source with progress moves,
     * and only into a target that has none, so nothing is merged or overwritten. A legacy team shared by several
     * players therefore goes to whichever member logs in first.
     *
     * <p>With FTB Teams the target is the personal team even while the player is in a party, the same place FTB
     * Quests keeps a player's own progress. If FTB Teams has not created that team yet, this waits for a later call.
     */
    private static void migrate(UUID player) {
        if (MIGRATED.contains(player)) {
            return;
        }
        String target;
        if (FtbTeamsCompat.present()) {
            Optional<FtbTeamsCompat.FtbTeam> personal = FtbTeamsCompat.personalTeam(player);
            if (personal.isEmpty()) {
                return;
            }
            target = personal.get().id();
        } else {
            target = soloId(player);
        }
        MIGRATED.add(player);
        try {
            List<String> sources = new ArrayList<>();
            // A guest invited the old way sits in solo:<host>; that progress is the host's, never the guest's.
            legacyTeam(player).filter(team -> !team.startsWith(SOLO_PREFIX)).ifPresent(sources::add);
            sources.add(soloId(player));
            for (String source : sources) {
                if (source.equals(target) || !hasProgress(source)) {
                    continue;
                }
                if (hasProgress(target)) {
                    QuestQueen.LOGGER.warn("Quest progress for {} under {} not moved: {} already has progress",
                            player, source, target);
                    break;
                }
                move(source, target);
                QuestQueen.LOGGER.info("Moved quest progress for {} from {} to {}", player, source, target);
                break;
            }
            deleteLegacyMembership(player);
        } catch (SQLException exception) {
            MIGRATED.remove(player);
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Quests go along when a player's FTB team changes, as they do in FTB Quests. Before 1.1.236 a new party began with
     * an empty book, and everything done so far could be done and claimed again in it.
     *
     * <ul>
     * <li>Starting or joining a party puts the player's own book into the party's: finished and claimed count once
     * either side has them, the higher count wins, and a pick the party has made stays.</li>
     * <li>Leaving brings back the book the player had before. Rewards the party claimed while they were in it are
     * marked as claimed there, so nothing is paid twice; older ones are still theirs to earn, and so are those claimed
     * after they were removed while away. The last one out takes the party's whole book home: the party is gone and
     * nobody else can use it.</li>
     * </ul>
     *
     * <p>This runs when the new team is first asked for, so progress never reaches a party that is still missing what
     * its member brought. The team is stored, which also covers a change while the player was away and parties from
     * before 1.1.236.
     */
    private static void follow(UUID player, FtbTeamsCompat.FtbTeam team) {
        if (team.id().equals(LAST_TEAM.get(player))) {
            return;
        }
        Optional<String> own = FtbTeamsCompat.personalTeam(player).map(FtbTeamsCompat.FtbTeam::id);
        if (own.isEmpty()) {
            return;
        }
        String home = own.get();
        try {
            Optional<Seat> before = lastSeat(player);
            String last = before.map(Seat::team).orElse(home);
            if (!last.equals(team.id())) {
                if (!last.equals(home)) {
                    // A claim made without them means they were not the last one out.
                    if (members(last).isEmpty() && before.get().claimsLast() == newestClaim(last)) {
                        carryBook(last, home);
                    } else {
                        carryClaims(before.get(), home);
                    }
                }
                if (!team.id().equals(home)) {
                    carryBook(home, team.id());
                    GREW.addAll(team.members());
                }
                QuestQueen.LOGGER.info("Quests of {} followed them from {} to {}", player, last, team.id());
            }
            if (before.isEmpty() || !last.equals(team.id())) {
                int newest = newestClaim(team.id());
                // A member nobody wrote down was here before 1.1.236, so every claim so far is theirs too.
                rememberSeat(player, new Seat(team.id(), before.isPresent() ? newest : BROUGHT_ALONG, newest));
            }
            LAST_TEAM.put(player, team.id());
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Numbers a claim made now. A team's claims are numbered as they happen, and each one is written down for whoever is
     * a member at that moment. So when somebody leaves it is known which ones were made while they were there, even if
     * they were removed while away and only find out at their next login.
     */
    static int numberClaim(String teamId) {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "UPDATE player_team SET claims_last = ? WHERE player_uuid = ? AND team_id = ?")) {
            int number = newestClaim(teamId) + 1;
            for (UUID member : members(teamId)) {
                statement.setInt(1, number);
                statement.setString(2, member.toString());
                statement.setString(3, teamId);
                statement.executeUpdate();
            }
            return number;
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** The team's claims were wiped and are numbered from the start again: every one from here on is seen by its members. */
    static void restartClaims(String teamId) {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "UPDATE player_team SET claims_seen = ?, claims_last = ? WHERE team_id = ?")) {
            statement.setInt(1, BEFORE_NUMBERS);
            statement.setInt(2, BEFORE_NUMBERS);
            statement.setString(3, teamId);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static int newestClaim(String teamId) throws SQLException {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "SELECT MAX(value) FROM progress WHERE team_id = ? AND task_id = 'claimed'")) {
            statement.setString(1, teamId);
            try (ResultSet result = statement.executeQuery()) {
                return Math.max(BEFORE_NUMBERS, result.next() ? result.getInt(1) : 0);
            }
        }
    }

    /** Adds one team's whole book to another's. A failed quest is an operator's mark on one team and stays there. */
    private static void carryBook(String source, String target) throws SQLException {
        try (PreparedStatement progress = ProgressDatabase.get().prepareStatement(CARRY + "task_id != 'failed'" + MERGE);
             PreparedStatement flags = ProgressDatabase.get().prepareStatement(
                     "INSERT OR IGNORE INTO team_flags(team_id, flag) SELECT ?, flag FROM team_flags WHERE team_id = ?")) {
            progress.setString(1, target);
            progress.setString(2, source);
            progress.executeUpdate();
            flags.setString(1, target);
            flags.setString(2, source);
            flags.executeUpdate();
        }
    }

    /** Marks in one team's book what another claimed while the player sat there, with the picks made in that time. */
    private static void carryClaims(Seat seat, String target) throws SQLException {
        try (PreparedStatement claims = ProgressDatabase.get().prepareStatement(CARRY +
                "task_id IN ('claimed', 'choice') AND quest_id IN (SELECT quest_id FROM progress " +
                "WHERE team_id = ? AND task_id = 'claimed' AND value > ? AND value <= ?)" + MERGE)) {
            claims.setString(1, target);
            claims.setString(2, seat.team());
            claims.setString(3, seat.team());
            claims.setInt(4, seat.claimsSeen());
            claims.setInt(5, seat.claimsLast());
            claims.executeUpdate();
        }
    }

    private static Optional<Seat> lastSeat(UUID player) throws SQLException {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "SELECT team_id, claims_seen, claims_last FROM player_team WHERE player_uuid = ?")) {
            statement.setString(1, player.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(new Seat(result.getString(1), result.getInt(2), result.getInt(3)))
                        : Optional.empty();
            }
        }
    }

    private static void rememberSeat(UUID player, Seat seat) throws SQLException {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "INSERT INTO player_team(player_uuid, team_id, claims_seen, claims_last) VALUES(?, ?, ?, ?) " +
                        "ON CONFLICT(player_uuid) DO UPDATE SET team_id = excluded.team_id, " +
                        "claims_seen = excluded.claims_seen, claims_last = excluded.claims_last")) {
            statement.setString(1, player.toString());
            statement.setString(2, seat.team());
            statement.setInt(3, seat.claimsSeen());
            statement.setInt(4, seat.claimsLast());
            statement.executeUpdate();
        }
    }

    private static Optional<String> legacyTeam(UUID player) throws SQLException {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "SELECT team_id FROM team_members WHERE player_uuid = ?")) {
            statement.setString(1, player.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(result.getString(1)) : Optional.empty();
            }
        }
    }

    private static boolean hasProgress(String teamId) throws SQLException {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "SELECT 1 FROM progress WHERE team_id = ? LIMIT 1")) {
            statement.setString(1, teamId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static void move(String source, String target) throws SQLException {
        try (PreparedStatement progress = ProgressDatabase.get().prepareStatement(
                "UPDATE progress SET team_id = ? WHERE team_id = ?");
             PreparedStatement flags = ProgressDatabase.get().prepareStatement(
                     "UPDATE OR IGNORE team_flags SET team_id = ? WHERE team_id = ?");
             PreparedStatement leftover = ProgressDatabase.get().prepareStatement(
                     "DELETE FROM team_flags WHERE team_id = ?")) {
            progress.setString(1, target);
            progress.setString(2, source);
            progress.executeUpdate();
            flags.setString(1, target);
            flags.setString(2, source);
            flags.executeUpdate();
            leftover.setString(1, source);
            leftover.executeUpdate();
        }
    }

    private static void deleteLegacyMembership(UUID player) throws SQLException {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "DELETE FROM team_members WHERE player_uuid = ?")) {
            statement.setString(1, player.toString());
            statement.executeUpdate();
        }
    }

    public static boolean setFlag(String teamId, String flag) {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "INSERT OR IGNORE INTO team_flags(team_id, flag) VALUES(?, ?)")) {
            statement.setString(1, teamId);
            statement.setString(2, flag);
            return statement.executeUpdate() > 0;
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Drop every team flag. Flags back {@code trigger} gates (see {@code ProgressService.extra}),
     * so anything that resets a team's progress must clear them too or the quest stays unlocked.
     */
    public static void clearFlags(String teamId) {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "DELETE FROM team_flags WHERE team_id = ?")) {
            statement.setString(1, teamId);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public static boolean hasFlag(String teamId, String flag) {
        try (PreparedStatement statement = ProgressDatabase.get().prepareStatement(
                "SELECT 1 FROM team_flags WHERE team_id = ? AND flag = ?")) {
            statement.setString(1, teamId);
            statement.setString(2, flag);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        } catch (SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
