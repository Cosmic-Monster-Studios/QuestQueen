package dev.aof.questqueen.client;

import dev.aof.questqueen.compat.Stages;
import dev.aof.questqueen.data.TileNames;
import dev.aof.questqueen.data.Chapter;
import dev.aof.questqueen.data.ChapterTree;
import dev.aof.questqueen.data.ForkText;
import dev.aof.questqueen.data.Gate;
import dev.aof.questqueen.data.GateCondition;
import dev.aof.questqueen.data.GateEvaluator;
import dev.aof.questqueen.data.GateOp;
import dev.aof.questqueen.data.Link;
import dev.aof.questqueen.data.QuestPack;
import dev.aof.questqueen.data.Scroll;
import dev.aof.questqueen.data.StartNodes;
import dev.aof.questqueen.data.Tile;
import dev.aof.questqueen.data.reward.StageReward;
import dev.aof.questqueen.data.task.Task;
import dev.aof.questqueen.data.task.TaskVerbs;
import dev.aof.questqueen.net.PinC2S;
import dev.aof.questqueen.net.QuestNetwork;
import dev.aof.questqueen.progress.ProgressSnapshot;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class ClientQuestState {
    public static QuestPack pack = QuestPack.empty();
    public static ProgressSnapshot progress = ProgressSnapshot.empty();
    /** Full GOTCHA modal at most twice per client session, then fade-lock. */
    public static final int GOTCHA_MODAL_CAP = 2;
    /** Increments only when the GOTCHA modal is shown. Survives book close/reopen. */
    public static int gotchaShowCount;
    /** Last locked cue: {@code modal}, {@code fade}, or empty. */
    public static String lastLockedCueKind = "";

    private static List<ChapterTree.Node> cachedChapterTree = List.of();
    private static QuestPack cachedChapterTreePack;

    private ClientQuestState() {
    }

    /**
     * Combined locked-tile / locked-chapter cue. Increments {@link #gotchaShowCount}
     * only when the full modal still has a slot.
     *
     * @return {@code true} to open GOTCHA, {@code false} to fade-lock
     */
    public static boolean takeGotchaModalSlot() {
        if (gotchaShowCount < GOTCHA_MODAL_CAP) {
            gotchaShowCount++;
            lastLockedCueKind = "modal";
            return true;
        }
        lastLockedCueKind = "fade";
        return false;
    }

    /** Drop everything learned from the server we are leaving. */
    public static void reset() {
        setPack(QuestPack.empty());
        setProgress(ProgressSnapshot.empty());
        // Game times from the world we are leaving mean nothing in the next one: a lower clock there kept
        // tiles flagged NEW for good.
        NEW_SINCE.clear();
    }

    public static void setPack(QuestPack next) {
        pack = next;
        cachedChapterTreePack = null;
        cachedChapterTree = List.of();
    }

    /** Cached parent→children tree; rebuilds only when the pack instance changes. */
    public static List<ChapterTree.Node> chapterTreeRoots() {
        if (cachedChapterTreePack != pack) {
            cachedChapterTree = ChapterTree.roots(pack.chapters());
            cachedChapterTreePack = pack;
        }
        return cachedChapterTree;
    }

    /**
     * An act intro is a parent chapter with no quests of its own. A parent that has quests keeps its board: a
     * child appearing (the Stage Wing loads only with ProgressiveStages) used to wipe the Feature Showcase board.
     */
    /** What each quest advancement is, from the server (title, lines, icon), for the task row's hover. */
    private static java.util.Map<net.minecraft.resources.ResourceLocation, dev.aof.questqueen.net.AdvancementInfoS2C.Entry> advancements = java.util.Map.of();

    public static void setAdvancements(List<dev.aof.questqueen.net.AdvancementInfoS2C.Entry> entries) {
        java.util.Map<net.minecraft.resources.ResourceLocation, dev.aof.questqueen.net.AdvancementInfoS2C.Entry> next = new java.util.HashMap<>();
        for (var entry : entries) {
            next.put(entry.id(), entry);
        }
        advancements = java.util.Map.copyOf(next);
    }

    public static Optional<dev.aof.questqueen.net.AdvancementInfoS2C.Entry> advancementInfo(net.minecraft.resources.ResourceLocation id) {
        return Optional.ofNullable(advancements.get(id));
    }

    public static boolean isIntroChapter(Chapter chapter) {
        return chapter != null && chapter.tiles().isEmpty() && ChapterTree.hasChildren(chapterTreeRoots(), chapter.id());
    }

    public static void setProgress(ProgressSnapshot next) {
        progress = next;
        clearDeadPinIfNeeded();
        QuestBookScreen.onProgressSynced();
    }

    /** Optimistic pin/unpin before the server snapshot arrives. */
    public static void setPinLocal(Optional<String> chapterId, Optional<String> tileId) {
        progress = progress.withPin(chapterId, tileId);
        QuestBookScreen.onPinLocalChanged();
    }

    public static boolean isPinned(Chapter chapter, Tile tile) {
        return progress.pinChapter().orElse("").equals(chapter.id().toString())
                && progress.pinTile().orElse("").equals(tile.id());
    }

    public static boolean hasPin() {
        return progress.pinChapter().isPresent() && progress.pinTile().isPresent();
    }

    /** Drop HUD pin when the pinned tile is already COMPLETED or FAILED. */
    public static void clearDeadPinIfNeeded() {
        if (progress.pinChapter().isEmpty() || progress.pinTile().isEmpty()) {
            return;
        }
        ResourceLocation chapterId;
        try {
            chapterId = ResourceLocation.parse(progress.pinChapter().get());
        } catch (Exception ignored) {
            return;
        }
        Optional<Chapter> chapterOpt = chapter(chapterId);
        if (chapterOpt.isEmpty()) {
            return;
        }
        Chapter ch = chapterOpt.get();
        Optional<Tile> tileOpt = ch.tile(progress.pinTile().get());
        if (tileOpt.isEmpty()) {
            return;
        }
        TileVisual visual = visual(ch, tileOpt.get());
        if (visual == TileVisual.COMPLETED || visual == TileVisual.FAILED) {
            QuestNetwork.sendToServer(new PinC2S(ch.id(), tileOpt.get().id(), true));
        }
    }

    private static ResourceLocation savedChapterId;

    public static Optional<Chapter> rememberedChapter() {
        if (savedChapterId == null) {
            return Optional.empty();
        }
        return chapter(savedChapterId).filter(ClientQuestState::isChapterAvailable);
    }

    public static void rememberChapter(ResourceLocation id) {
        if (id != null) {
            savedChapterId = id;
        }
    }

    /** Outcome of a network-driven chapter selection. One distinct value per log line — no silent returns. */
    public enum ChapterSelect {
        /** No chapter requested: the ordinary open, which must land on the remembered chapter. */
        NO_ID,
        /** The id was not a valid ResourceLocation. */
        MALFORMED,
        /** Valid id, but no such chapter is loaded on this client. */
        UNKNOWN,
        /** Chapter exists but this client does not consider it available. Never selected. */
        LOCKED,
        /** Already the displayed chapter. Accepted; nothing to rebuild. */
        ALREADY_CURRENT,
        /** Accepted: the displayed chapter changes. */
        SWITCHED
    }

    /**
     * Pure decision table for {@link #selectChapter(String)}, split out so it can be unit-tested without a
     * live pack. SWITCHED / ALREADY_CURRENT are returned only for a chapter this client considers available,
     * so the unlock gate is never bypassed, and a null Chapter is never handed to the predicate (Worf D-5).
     */
    public static ChapterSelect decideChapter(String chapterId, boolean idParsed, boolean chapterFound,
                                              boolean available, boolean alreadyCurrent) {
        if (chapterId == null || chapterId.isEmpty()) {
            return ChapterSelect.NO_ID;
        }
        if (!idParsed) {
            return ChapterSelect.MALFORMED;
        }
        if (!chapterFound) {
            return ChapterSelect.UNKNOWN;
        }
        if (!available) {
            return ChapterSelect.LOCKED;
        }
        return alreadyCurrent ? ChapterSelect.ALREADY_CURRENT : ChapterSelect.SWITCHED;
    }

    /**
     * Resolve an explicitly-requested chapter id and remember it if — and only if — it is accepted.
     * Uses {@code tryParse}, not {@code parse}: a malformed id must be a no-op, never a throw.
     */
    public static ChapterSelect selectChapter(String chapterId) {
        ResourceLocation id = (chapterId == null || chapterId.isEmpty())
                ? null
                : ResourceLocation.tryParse(chapterId);
        Optional<Chapter> found = id == null ? Optional.empty() : chapter(id);
        boolean available = found.filter(ClientQuestState::isChapterAvailable).isPresent();
        boolean alreadyCurrent = found
                .map(target -> rememberedChapter().map(shown -> shown.id().equals(target.id())).orElse(false))
                .orElse(false);
        ChapterSelect outcome = decideChapter(chapterId, id != null, found.isPresent(), available, alreadyCurrent);
        if (outcome == ChapterSelect.SWITCHED || outcome == ChapterSelect.ALREADY_CURRENT) {
            rememberChapter(id);
        }
        return outcome;
    }

    public static Optional<Chapter> chapter(ResourceLocation id) {
        return pack.chapters().stream().filter(chapter -> chapter.id().equals(id)).findFirst();
    }

    public static Chapter firstChapter() {
        if (pack.chapters().isEmpty()) {
            return Chapter.blank(ResourceLocation.parse("questqueen:blank"));
        }
        for (ChapterTree.Node node : ChapterTree.roots(pack.chapters())) {
            if (isChapterUnlocked(node.chapter())) {
                return node.chapter();
            }
        }
        for (Chapter chapter : ChapterTree.flatten(ChapterTree.roots(pack.chapters()))) {
            if (isChapterUnlocked(chapter)) {
                return chapter;
            }
        }
        for (Chapter chapter : ChapterTree.flatten(ChapterTree.roots(pack.chapters()))) {
            if (isChapterListed(chapter)) {
                return chapter;
            }
        }
        return pack.chapters().getFirst();
    }

    public static boolean isChapterUnlocked(Chapter chapter) {
        if (!progress.unlockedChapters().isEmpty()) {
            return progress.chapterUnlocked(chapter.id().toString());
        }
        // Fallback if an older snapshot omitted the set: treat empty unlock as open.
        return chapter.unlock().conditions().isEmpty() && chapter.parent().isEmpty();
    }

    /** Sidebar / log: hidden chapters stay off the list until unlocked. */
    public static boolean isChapterListed(Chapter chapter) {
        return isChapterUnlocked(chapter) || !chapter.hideUntilUnlocked();
    }

    public static List<Scroll> ownedScrolls() {
        List<Scroll> owned = new ArrayList<>();
        for (ResourceLocation id : progress.scrolls()) {
            pack.scrolls().stream().filter(scroll -> scroll.id().equals(id)).findFirst().ifPresent(owned::add);
        }
        return owned;
    }

    public static TileVisual visual(Chapter chapter, Tile tile) {
        if (progress.tileCompleted(chapter.id().toString(), tile.id())) {
            return TileVisual.COMPLETED;
        }
        // FAILED before XOR-closed so a failed sibling still shows FAILED chrome.
        if (isFailed(chapter, tile)) {
            return TileVisual.FAILED;
        }
        if (isXorClosed(chapter, tile)) {
            return TileVisual.CLOSED;
        }
        // Prefer gate/start logic over the revealed sync set so the book stays usable if progress is empty.
        boolean open = isUnlocked(chapter, tile) || progress.revealed(chapter.id().toString(), tile.id());
        if (!open) {
            return TileVisual.LOCKED;
        }
        if (isCurrent(chapter, tile)) {
            return TileVisual.CURRENT;
        }
        return TileVisual.NEW;
    }

    public static boolean isChapterAvailable(Chapter chapter) {
        return isChapterUnlocked(chapter);
    }

    public static boolean isUnlocked(Chapter chapter, Tile tile) {
        if (!isChapterAvailable(chapter)) {
            return false;
        }
        if (progress.revealed(chapter.id().toString(), tile.id())) {
            return true;
        }
        if (tile.requiredStage().isPresent() && !progress.hasStage(tile.requiredStage().get())) {
            return false;
        }
        Set<String> completed = tileIds(chapter, progress.completedTiles());
        return GateEvaluator.unlocked(chapter, tile.id(), completed, ClientQuestState::extraMet)
                || StartNodes.isStart(chapter, tile.id());
    }

    public static boolean isCurrent(Chapter chapter, Tile tile) {
        if (progress.tileCompleted(chapter.id().toString(), tile.id())) {
            return false;
        }
        if (progress.pinChapter().orElse("").equals(chapter.id().toString())
                && progress.pinTile().orElse("").equals(tile.id())) {
            return true;
        }
        if (!isUnlocked(chapter, tile)) {
            return false;
        }
        for (int i = 0; i < tile.tasks().size(); i++) {
            if (progress.value(chapter.id() + "/" + tile.id(), Integer.toString(i)) > 0
                    && !progress.taskCompleted(chapter.id() + "/" + tile.id(), Integer.toString(i))) {
                return true;
            }
        }
        return StartNodes.isStart(chapter, tile.id());
    }

    public static boolean isFailed(Chapter chapter, Tile tile) {
        return progress.taskCompleted(chapter.id() + "/" + tile.id(), "failed");
    }

    /** Sibling lost an XOR fork after another branch was completed. Shared rule — see GateEvaluator. */
    public static boolean isXorClosed(Chapter chapter, Tile tile) {
        if (progress.tileCompleted(chapter.id().toString(), tile.id())) {
            return false;
        }
        return GateEvaluator.xorSiblingCompleted(chapter, tile.id(), tileIds(chapter, progress.completedTiles()));
    }

    public static boolean hasXorBadge(Chapter chapter, Tile tile) {
        return chapter.links().stream().anyMatch(link ->
                (link.from().equals(tile.id()) || link.to().equals(tile.id())) && link.gate().op() == GateOp.XOR);
    }

    public static List<Link> incompleteParents(Chapter chapter, Tile tile) {
        List<Link> incomplete = new ArrayList<>();
        for (Link link : chapter.links()) {
            if (link.to().equals(tile.id()) && !progress.tileCompleted(chapter.id().toString(), link.from())) {
                incomplete.add(link);
            }
        }
        return incomplete;
    }

    /**
     * A quest that a locked one waits for. The title is blank when that quest is locked or hidden itself, since its own
     * board doesn't name it yet either. The chapter is blank for a quest on the same board, and for one in a chapter
     * that isn't listed yet.
     */
    public record LockReason(String title, String chapterTitle) {
    }

    /**
     * What a locked quest waits for: the unfinished quests before it, the quest that gives its stage, then the quests
     * behind conditions no arrow shows. Leaves out what no quest explains, such as a stage that only a script gives.
     */
    public static List<LockReason> lockReasons(Chapter chapter, Tile tile) {
        List<Link> inbound = inbound(chapter, tile);
        List<GateCondition> undrawn = tile.requires().map(Gate::conditions).orElse(List.of());
        GateOp join = inbound.isEmpty() ? tile.requires().map(Gate::op).orElse(GateOp.AND) : GateEvaluator.joinOp(inbound);
        List<Link> unfinished = incompleteParents(chapter, tile);
        List<LockReason> parents = unfinished.stream()
                .flatMap(link -> chapter.tile(link.from()).stream())
                .map(parent -> reason(chapter, chapter, parent))
                .toList();
        List<LockReason> others = unmetReasons(chapter, undrawn);

        Set<LockReason> reasons = new LinkedHashSet<>();
        if (join == GateOp.AND) {
            reasons.addAll(parents);
        } else if (join != GateOp.NOT && unfinished.size() == inbound.size() && undrawn.stream().noneMatch(ClientQuestState::extraMet)) {
            // Any one of them is enough, so they make one reason together.
            String names = Stream.concat(parents.stream(), others.stream())
                    .map(reason -> reason.title().isBlank() ? "ANOTHER QUEST" : reason.title())
                    .distinct().collect(Collectors.joining(" OR "));
            if (!names.isEmpty()) {
                reasons.add(new LockReason(names, ""));
            }
        }
        reasons.addAll(unmetReasons(chapter, tile.requiredStage().map(stage -> new GateCondition("stage", stage)).stream().toList()));
        reasons.addAll(unmetReasons(chapter, inbound.stream().flatMap(link -> link.gate().conditions().stream()).toList()));
        if (join == GateOp.AND) {
            reasons.addAll(others);
        }
        return List.copyOf(reasons);
    }

    private static final int LOCK_LINES = 3;

    /** {@link #lockReasons} the way the pop-up lists them: up to three, then how many more there are. */
    public static List<String> lockLines(List<LockReason> reasons) {
        List<String> lines = new ArrayList<>();
        for (LockReason reason : reasons.subList(0, Math.min(LOCK_LINES, reasons.size()))) {
            String in = reason.chapterTitle();
            String line = reason.title().isBlank()
                    ? in.isBlank() ? "another locked quest" : "a locked quest in " + in
                    : in.isBlank() ? reason.title() : reason.title() + " (" + in + ")";
            lines.add(line.toUpperCase(Locale.ROOT));
        }
        if (lines.size() == 1) {
            return List.of("LOCKED UNTIL: " + lines.getFirst());
        }
        if (!lines.isEmpty()) {
            lines.addFirst("LOCKED UNTIL:");
        }
        if (reasons.size() > LOCK_LINES) {
            lines.add("AND " + (reasons.size() - LOCK_LINES) + " MORE");
        }
        return lines;
    }

    /** Locked, although nothing before it on its own board is missing. */
    public static boolean waitsElsewhere(Chapter chapter, Tile tile) {
        List<Link> inbound = inbound(chapter, tile);
        return !isUnlocked(chapter, tile) && GateEvaluator.evaluate(GateEvaluator.joinOp(inbound), inbound.stream()
                .map(link -> progress.tileCompleted(chapter.id().toString(), link.from())).toList());
    }

    private static List<Link> inbound(Chapter chapter, Tile tile) {
        return chapter.links().stream().filter(link -> link.to().equals(tile.id())).toList();
    }

    private static List<LockReason> unmetReasons(Chapter from, List<GateCondition> conditions) {
        return conditions.stream().filter(condition -> !extraMet(condition)).flatMap(condition -> reason(from, condition).stream()).toList();
    }

    /** The quest behind a condition: the one it names, or the one that gives the stage. */
    private static Optional<LockReason> reason(Chapter from, GateCondition condition) {
        boolean stage = Stages.isStageType(condition.type());
        if (!stage && !"quest_complete".equals(condition.type())) {
            return Optional.empty();
        }
        for (Chapter chapter : pack.chapters()) {
            for (Tile tile : chapter.tiles()) {
                if (stage ? gives(tile, condition.id()) : condition.id().equals(chapter.id() + "/" + tile.id())) {
                    return Optional.of(reason(from, chapter, tile));
                }
            }
        }
        return Optional.empty();
    }

    private static LockReason reason(Chapter from, Chapter in, Tile tile) {
        boolean listed = isChapterListed(in);
        boolean named = listed && !isConcealed(in, tile) && visual(in, tile) != TileVisual.LOCKED;
        return new LockReason(named ? TileNames.text(tile) : "", listed && !in.id().equals(from.id()) ? in.title() : "");
    }

    private static boolean gives(Tile tile, String stage) {
        return tile.rewards().stream().anyMatch(reward -> reward instanceof StageReward given && given.stage().equals(stage));
    }

    /**
     * A quest that {@code from} leads to. {@code alsoNeeds} names the other unfinished quests an AND gate still
     * waits on, so it is empty when finishing {@code from} is enough; {@code open} is true once the quest is
     * already reachable.
     */
    public record Unlock(Tile tile, List<String> alsoNeeds, boolean open) {
    }

    /**
     * Quests {@code tile} unlocks, in link order. Hidden quests stay hidden, and a NOT child is left out because
     * finishing {@code tile} closes it instead of opening it.
     */
    public static List<Unlock> unlocks(Chapter chapter, Tile tile) {
        List<Unlock> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String chapterId = chapter.id().toString();
        for (Link link : chapter.links()) {
            if (!link.from().equals(tile.id()) || link.to().equals(tile.id()) || !seen.add(link.to())) {
                continue;
            }
            Optional<Tile> found = chapter.tile(link.to());
            if (found.isEmpty() || isConcealed(chapter, found.get())) {
                continue;
            }
            Tile child = found.get();
            // The child's first inbound edge carries its op, as GateEvaluator reads it.
            GateOp op = chapter.links().stream().filter(in -> in.to().equals(child.id())).findFirst()
                    .map(in -> in.gate().op()).orElse(GateOp.AND);
            if (op == GateOp.NOT) {
                continue;
            }
            List<String> alsoNeeds = new ArrayList<>();
            if (op == GateOp.AND) {
                Set<String> named = new HashSet<>();
                for (Link in : chapter.links()) {
                    if (!in.to().equals(child.id()) || in.from().equals(tile.id())
                            || progress.tileCompleted(chapterId, in.from()) || !named.add(in.from())) {
                        continue;
                    }
                    alsoNeeds.add(chapter.tile(in.from())
                            .map(parent -> isConcealed(chapter, parent) ? "a hidden quest"
                                    : parent.title().isBlank() ? parent.id() : parent.title())
                            .orElse(in.from()));
                }
            }
            out.add(new Unlock(child, List.copyOf(alsoNeeds), visual(chapter, child) != TileVisual.LOCKED));
        }
        return out;
    }

    public static boolean needsXorChoice(Chapter chapter, Tile tile) {
        if (!progress.tileCompleted(chapter.id().toString(), tile.id())) {
            return false;
        }
        List<Link> outs = xorOuts(chapter, tile);
        if (outs.size() < 2) {
            return false;
        }
        return outs.stream().noneMatch(link -> progress.tileCompleted(chapter.id().toString(), link.to()));
    }

    /** Completed XOR parents in this chapter that still have no chosen child. */
    public static List<String> unresolvedXorParents(Chapter chapter) {
        List<String> ids = new ArrayList<>();
        for (Tile tile : chapter.tiles()) {
            if (needsXorChoice(chapter, tile)) {
                ids.add(tile.id());
            }
        }
        return ids;
    }

    /** Pack-wide fork debt: chapterId/tileId for every unresolved XOR parent. */
    public static List<String> unresolvedXorKeys() {
        List<String> keys = new ArrayList<>();
        for (Chapter chapter : pack.chapters()) {
            for (String tileId : unresolvedXorParents(chapter)) {
                keys.add(chapter.id() + "/" + tileId);
            }
        }
        return keys;
    }

    public static boolean hasUnresolvedXor() {
        return !unresolvedXorKeys().isEmpty();
    }

    /** Open XOR child waiting for a path pick — not a commit, just the choose-path cue. */
    public static boolean isOpenXorBranch(Chapter chapter, Tile tile) {
        if (progress.tileCompleted(chapter.id().toString(), tile.id()) || isFailed(chapter, tile)) {
            return false;
        }
        for (Link link : chapter.links()) {
            if (!link.to().equals(tile.id()) || link.gate().op() != GateOp.XOR) {
                continue;
            }
            if (chapter.tile(link.from()).map(parent -> needsXorChoice(chapter, parent)).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    public static String xorKey(Chapter chapter, String tileId) {
        return chapter.id() + "/" + tileId;
    }

    /** What the pop-up says about the fork {@code tileId} leads to: the pack's own words, or the book's. */
    public static ForkText forkText(Chapter chapter, String tileId) {
        return Optional.ofNullable(chapter).flatMap(in -> in.tile(tileId)).flatMap(Tile::fork).orElse(ForkText.DEFAULT);
    }

    /** What the choose-path banner calls the fork behind an {@link #xorKey}: its quest's title. */
    public static String xorLabel(String key) {
        int slash = key.lastIndexOf('/');
        if (slash < 0) {
            return key;
        }
        String tileId = key.substring(slash + 1);
        return Optional.ofNullable(ResourceLocation.tryParse(key.substring(0, slash)))
                .flatMap(ClientQuestState::chapter)
                .flatMap(chapter -> chapter.tile(tileId))
                .map(TileNames::text)
                .orElse(tileId)
                .toUpperCase(Locale.ROOT);
    }

    private static List<Link> xorOuts(Chapter chapter, Tile tile) {
        return chapter.links().stream()
                .filter(link -> link.from().equals(tile.id()) && link.gate().op() == GateOp.XOR)
                .toList();
    }

    public static String taskVerb(Tile tile) {
        if (tile.tasks().isEmpty()) {
            return TileNames.text(tile);
        }
        return taskVerb(tile.tasks().getFirst(), tile);
    }

    /**
     * Verb for one specific task; {@code tile} is only consulted for the empty-task fallback.
     *
     * <p>The verbs now live in {@link TaskVerbs} as {@code questqueen.task.<type>} translation keys. They used
     * to be an inline switch here whose {@code default} branch uppercased the raw type id, which is why
     * {@code item_tag} and {@code xp_levels} rendered as {@code ITEM_TAG} / {@code XP_LEVELS} and why no pack
     * could correct them.
     */
    public static String taskVerb(Task task, Tile tile) {
        if (task == null) {
            return TileNames.text(tile);
        }
        // An advancement can say what it asks for; the word "Advancement" cannot. The pin already does this.
        return task.advancementId().flatMap(ClientQuestState::advancementInfo)
                .map(info -> info.title().getString()).filter(title -> !title.isBlank())
                .orElseGet(() -> TaskVerbs.verb(task));
    }

    /**
     * Progress label for a single task row. Index 0 keeps the tile-level wording so the CLAIMED state
     * still shows; later rows get their own verb and count.
     */
    public static String taskProgressLabel(Chapter chapter, Tile tile, int taskIndex) {
        if (taskIndex <= 0) {
            return taskProgressLabel(chapter, tile);
        }
        if (taskIndex >= tile.tasks().size()) {
            return "";
        }
        Task task = tile.tasks().get(taskIndex);
        int need = Math.max(1, task.required());
        int value = progress.value(chapter.id() + "/" + tile.id(), Integer.toString(taskIndex));
        String verb = taskVerb(task, tile);
        Optional<String> own = task.progressText(value);
        if (own.isPresent()) {
            return own.get().isBlank() ? verb : verb + " " + own.get();
        }
        if (need <= 1) {
            return verb;
        }
        return verb + " " + value + "/" + need;
    }

    /**
     * The count column of a task row on the quest card: {@code DONE} once the task (or its tile) is finished,
     * {@code value/need} while a counted task is open, and blank for an open one-shot task (nothing to count).
     */
    public static String taskCount(Chapter chapter, Tile tile, int taskIndex) {
        if (taskIndex < 0 || taskIndex >= tile.tasks().size()) {
            return "";
        }
        String questId = chapter.id() + "/" + tile.id();
        if (progress.tileCompleted(chapter.id().toString(), tile.id())
                || progress.taskCompleted(questId, Integer.toString(taskIndex))) {
            return "DONE";
        }
        Task task = tile.tasks().get(taskIndex);
        int need = Math.max(1, task.required());
        Optional<String> own = task.progressText(liveValue(chapter, tile, taskIndex));
        if (own.isPresent()) {
            return own.get();
        }
        if (need <= 1) {
            return "";
        }
        return liveValue(chapter, tile, taskIndex) + "/" + need;
    }

    /** Local player's XP level, for the count of an xp_levels task before it is submitted. Replaceable. */
    static java.util.function.IntSupplier playerLevel = () -> {
        var player = net.minecraft.client.Minecraft.getInstance().player;
        return player == null ? 0 : player.experienceLevel;
    };

    /**
     * Progress value to show for an open task, capped at its need. An xp_levels task only records progress when
     * it is submitted (the levels are spent then), so before that its count is the player's current level —
     * otherwise a player holding the levels read 0/2 next to a SUBMIT that would work.
     */
    static int liveValue(Chapter chapter, Tile tile, int taskIndex) {
        Task task = tile.tasks().get(taskIndex);
        int need = Math.max(1, task.required());
        int value = progress.value(chapter.id() + "/" + tile.id(), Integer.toString(taskIndex));
        if ("xp_levels".equals(task.type())) {
            value = Math.max(value, playerLevel.getAsInt());
        }
        return Math.max(0, Math.min(need, value));
    }

    /**
     * How far through its tasks a quest is, 0..1, for the board tile's progress bar. Each task weighs its own
     * {@code required} count, so a 16-log task outweighs a one-shot. A finished task (or tile) counts in full.
     */
    public static float taskFraction(Chapter chapter, Tile tile) {
        if (tile.tasks().isEmpty()) {
            return progress.tileCompleted(chapter.id().toString(), tile.id()) ? 1f : 0f;
        }
        String questId = chapter.id() + "/" + tile.id();
        boolean tileDone = progress.tileCompleted(chapter.id().toString(), tile.id());
        long have = 0;
        long need = 0;
        for (int i = 0; i < tile.tasks().size(); i++) {
            int required = Math.max(1, tile.tasks().get(i).required());
            need += required;
            if (tileDone || progress.taskCompleted(questId, Integer.toString(i))) {
                have += required;
            } else {
                have += liveValue(chapter, tile, i);
            }
        }
        return need <= 0 ? 0f : have / (float) need;
    }

    /** One task's progress, 0..1: {@code value/need}, full once the task or its tile is done. */
    public static float taskFraction(Chapter chapter, Tile tile, int taskIndex) {
        if (taskIndex < 0 || taskIndex >= tile.tasks().size()) {
            return 0f;
        }
        String questId = chapter.id() + "/" + tile.id();
        if (progress.tileCompleted(chapter.id().toString(), tile.id())
                || progress.taskCompleted(questId, Integer.toString(taskIndex))) {
            return 1f;
        }
        int need = Math.max(1, tile.tasks().get(taskIndex).required());
        return liveValue(chapter, tile, taskIndex) / (float) need;
    }

    /**
     * Count shown on a board tile: the one counted task's {@code value/need}, or tasks done over tasks for a
     * quest with several. Blank when there is nothing to count (a single one-shot task).
     */
    public static String tileCountText(Chapter chapter, Tile tile) {
        int tasks = tile.tasks().size();
        if (tasks == 0) {
            return "";
        }
        if (tasks == 1) {
            String count = taskCount(chapter, tile, 0);
            return "DONE".equals(count) ? "" : count;
        }
        String questId = chapter.id() + "/" + tile.id();
        boolean tileDone = progress.tileCompleted(chapter.id().toString(), tile.id());
        int done = 0;
        for (int i = 0; i < tasks; i++) {
            if (tileDone || progress.taskCompleted(questId, Integer.toString(i))) {
                done++;
            }
        }
        return done + "/" + tasks;
    }

    /**
     * Finished with rewards still waiting: CLAIM, or TAKE A / TAKE B on a choice quest. The same test the card's
     * footer makes, so a tile shows the claim cue exactly when its card shows the button.
     */
    public static boolean claimable(Chapter chapter, Tile tile) {
        if (!progress.tileCompleted(chapter.id().toString(), tile.id())) {
            return false;
        }
        if (tile.rewards().isEmpty() && tile.scrolls().isEmpty()) {
            return false;
        }
        String questId = chapter.id() + "/" + tile.id();
        boolean hasChoice = tile.rewards().stream()
                .anyMatch(reward -> reward instanceof dev.aof.questqueen.data.reward.ChoiceReward);
        if (hasChoice && !progress.taskCompleted(questId, "choice")) {
            return true;
        }
        return !hasChoice && !progress.taskCompleted(questId, "claimed");
    }

    /**
     * Sidebar numbers for one chapter.
     *
     * @param done      completed quests
     * @param total     quests the player can see (hidden-until quests stay out until revealed)
     * @param claimable completed quests with rewards still to claim
     */
    public record ChapterStats(int done, int total, int claimable) {
        public static final ChapterStats EMPTY = new ChapterStats(0, 0, 0);

        public float fraction() {
            return total <= 0 ? 0f : done / (float) total;
        }

        public boolean complete() {
            return total > 0 && done >= total;
        }
    }

    private static final java.util.Map<ResourceLocation, ChapterStats> STATS = new java.util.HashMap<>();
    private static ProgressSnapshot statsProgress;
    private static QuestPack statsPack;

    /** Cached per progress snapshot and pack: the sidebar asks for every row every frame. */
    public static ChapterStats chapterStats(Chapter chapter) {
        if (chapter == null) {
            return ChapterStats.EMPTY;
        }
        if (statsProgress != progress || statsPack != pack) {
            STATS.clear();
            statsProgress = progress;
            statsPack = pack;
        }
        return STATS.computeIfAbsent(chapter.id(), id -> computeStats(chapter));
    }

    private static ChapterStats computeStats(Chapter chapter) {
        int done = 0;
        int total = 0;
        int claimable = 0;
        Set<String> completed = tileIds(chapter, progress.completedTiles());
        for (Tile tile : chapter.tiles()) {
            // A closed fork branch or a NOT gate shut for good can never be done, so it is not part of the total:
            // counting it left a finished chapter at 5/7 forever.
            if (isConcealed(chapter, tile) || GateEvaluator.closed(chapter, tile.id(), completed)) {
                continue;
            }
            total++;
            if (progress.tileCompleted(chapter.id().toString(), tile.id())) {
                done++;
            }
            if (claimable(chapter, tile)) {
                claimable++;
            }
        }
        return new ChapterStats(done, total, claimable);
    }

    /** Book-wide numbers over the chapters the sidebar lists. */
    public static ChapterStats bookStats() {
        int done = 0;
        int total = 0;
        int claimable = 0;
        for (Chapter chapter : pack.chapters()) {
            if (!isChapterListed(chapter) || isIntroChapter(chapter)) {
                continue;
            }
            ChapterStats stats = chapterStats(chapter);
            done += stats.done();
            total += stats.total();
            claimable += stats.claimable();
        }
        return new ChapterStats(done, total, claimable);
    }

    public static boolean rewardsClaimed(Chapter chapter, Tile tile) {
        String questId = chapter.id() + "/" + tile.id();
        if (progress.taskCompleted(questId, "claimed")) {
            return true;
        }
        if (!tile.rewards().isEmpty()) {
            return false;
        }
        return "checkmark".equals(tile.tasks().isEmpty() ? "" : tile.tasks().getFirst().type())
                && (progress.taskCompleted(questId, "0") || progress.tileCompleted(chapter.id().toString(), tile.id()));
    }

    public static String taskProgressLabel(Chapter chapter, Tile tile) {
        if (tile.tasks().isEmpty()) {
            return taskVerb(tile);
        }
        Task task = tile.tasks().getFirst();
        int value = progress.value(chapter.id() + "/" + tile.id(), "0");
        int need = Math.max(1, task.required());
        String verb = taskVerb(tile);
        if ("CLAIM".equals(verb) && rewardsClaimed(chapter, tile)) {
            verb = "CLAIMED";
        }
        if (need <= 1 && ("checkmark".equals(task.type()) || "advancement".equals(task.type())
                || "visit_dimension".equals(task.type()) || "visit_biome".equals(task.type())
                || "visit_structure".equals(task.type()) || "location".equals(task.type())
                || "observation".equals(task.type()))) {
            return verb;
        }
        return verb + " " + value + "/" + need;
    }

    public static Set<String> pathHighlight(Chapter chapter) {
        Set<String> path = new HashSet<>();
        if (progress.pinChapter().isEmpty() || !progress.pinChapter().orElse("").equals(chapter.id().toString())) {
            return path;
        }
        String target = progress.pinTile().orElse("");
        if (target.isEmpty()) {
            return path;
        }
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(target);
        path.add(target);
        while (!queue.isEmpty()) {
            String node = queue.removeFirst();
            for (Link link : chapter.links()) {
                if (link.to().equals(node) && path.add(link.from())) {
                    queue.add(link.from());
                }
            }
        }
        return path;
    }

    public static int remainingOnPath(Chapter chapter) {
        int remaining = 0;
        // Once per call: this used to rebuild the whole path for every tile in the chapter.
        Set<String> path = pathHighlight(chapter);
        for (Tile tile : chapter.tiles()) {
            if (!path.contains(tile.id())) {
                continue;
            }
            for (int i = 0; i < tile.tasks().size(); i++) {
                if (!progress.taskCompleted(chapter.id() + "/" + tile.id(), Integer.toString(i))) {
                    remaining++;
                }
            }
        }
        return remaining;
    }

    public static boolean isConcealed(Chapter chapter, Tile tile) {
        if (progress.tileCompleted(chapter.id().toString(), tile.id())
                || progress.revealed(chapter.id().toString(), tile.id())) {
            return false;
        }
        return tile.hiddenUntil()
                .map(hidden -> !extraMet(new GateCondition(hidden.type(), hidden.id())))
                .orElse(false);
    }

    private static boolean extraMet(GateCondition condition) {
        return switch (condition.type()) {
            case "stage", "stagelock", "progression", "progressivestages" -> progress.hasStage(condition.id());
            case "quest_complete" -> progress.completedTiles().contains(condition.id());
            // The client cannot evaluate advancement / scoreboard / team_flag / chapter_complete / trigger
            // gates — those need live server state. Report them UNMET rather than satisfied: a permissive
            // default here drew the card, its descriptions and its buttons for quests the server still
            // locked. Legitimately open tiles still light up through the server's `revealed` set, which
            // `isUnlocked` consults first.
            default -> false;
        };
    }

    private static Set<String> tileIds(Chapter chapter, Set<String> completed) {
        Set<String> ids = new HashSet<>();
        String prefix = chapter.id() + "/";
        for (String key : completed) {
            if (key.startsWith(prefix)) {
                ids.add(key.substring(prefix.length()));
            }
        }
        return ids;
    }

    /** Tracks gameTime when a tile first appeared as NEW this session (client). */
    private static final java.util.Map<String, Long> NEW_SINCE = new java.util.concurrent.ConcurrentHashMap<>();

    public static boolean isNewStale(Chapter chapter, Tile tile, long ticks) {
        if (chapter == null || tile == null) {
            return false;
        }
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level == null) {
            return false;
        }
        String key = chapter.id() + "/" + tile.id();
        long now = mc.level.getGameTime();
        Long since = NEW_SINCE.putIfAbsent(key, now);
        if (since == null) {
            since = now;
        }
        return (now - since) >= ticks;
    }
}
