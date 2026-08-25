package dev.cgp.coppergolempatch.listener;

import dev.cgp.coppergolempatch.config.PluginConfig;
import dev.cgp.coppergolempatch.memory.ChestKey;
import dev.cgp.coppergolempatch.memory.ChestMemory;
import dev.cgp.coppergolempatch.memory.GolemMemoryCache;
import dev.cgp.coppergolempatch.memory.MemoryEntry;
import dev.cgp.coppergolempatch.memory.UnplaceableRegistry;
import io.papermc.paper.event.entity.ItemTransportingEntityValidateTargetEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.CopperGolem;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Learns chest contents from every candidate the vanilla search evaluates,
 * and uses that memory to skip chests already known to be wrong so the
 * golem doesn't waste a trip + 3s examine on them. A deposit chest matches
 * if it's empty OR contains the held item type ANYWHERE among its slots
 * (vanilla's own rule - not just whatever happens to occupy the first slot).
 * Also tracks, per golem, deposit candidates that rejected the item it's
 * currently carrying; once that search goes quiet (no new candidate for a
 * short while) the golem gives the item back to a copper chest and marks
 * that item type "unplaceable" (shared via gossip) so it and other golems
 * leave it alone until a spot opens up.
 */
public final class TargetValidationListener implements Listener {

    private static final long MIN_GIVE_UP_WINDOW_MILLIS = 1000L;
    private static final long GIVE_UP_QUIET_PERIOD_MILLIS = 1500L;
    private static final long PREFER_EMPTY_MAX_DEFERRAL_MILLIS = 2000L;
    private static final long PREFER_EMPTY_CARRY_MAX_DEFERRAL_MILLIS = 10000L;
    private static final long PREFER_EMPTY_FALLBACK = -1L;
    private static final int PREFER_HORIZONTAL_SEARCH_RADIUS = 32;
    private static final int PREFER_VERTICAL_SEARCH_RADIUS = 8;

    private final Plugin plugin;
    private final Supplier<PluginConfig> config;
    private final GolemMemoryCache cache;
    private final Map<UUID, CarrySession> sessions = new HashMap<>();

    public TargetValidationListener(Plugin plugin, Supplier<PluginConfig> config, GolemMemoryCache cache) {
        this.plugin = plugin;
        this.config = config;
        this.cache = cache;
    }

    @EventHandler
    public void onValidate(ItemTransportingEntityValidateTargetEvent event) {
        if (!config.get().enabled()) {
            return;
        }
        if (!(event.getEntity() instanceof CopperGolem golem)) {
            return;
        }

        Block block = event.getBlock();
        long now = System.currentTimeMillis();

        BlockState state = block.getState();
        if (!(state instanceof Container container)) {
            return;
        }
        ItemStack[] contents = container.getInventory().getContents();

        if (isCopperChest(block.getType())) {
            // Vanilla only ever picks up whatever occupies the first
            // non-empty slot. If that happens to be an item we've already
            // learned has nowhere to go, every other (possibly perfectly
            // sortable) item behind it would be stuck forever - so bump the
            // blocked stack out of the way for the first sortable one we find.
            UnplaceableRegistry unplaceableForReorder = cache.getUnplaceable(golem);
            promoteSortableItem(container, contents, unplaceableForReorder, now);
        }

        ObservedContents observed = observeContents(contents);

        ChestKey key = ChestKey.of(block);
        ChestMemory memory = cache.getMemory(golem);
        memory.recordObservation(key, observed.firstItemType(), observed.allItemTypes(), now, config.get().maxEntriesPerGolem());
        cache.markMemoryDirty(golem);

        if (observed.firstItemType() == Material.AIR && !isCopperChest(block.getType())) {
            // A previously-unviable item could now fit here - give every
            // give-up mark a fresh chance instead of waiting out its TTL.
            UnplaceableRegistry unplaceable = cache.getUnplaceable(golem);
            if (unplaceable.clearAll()) {
                cache.markUnplaceableDirty(golem);
            }
        }

        decide(event, golem, container, key, memory, now);
    }

    private void decide(ItemTransportingEntityValidateTargetEvent event, CopperGolem golem,
                        Container container, ChestKey key, ChestMemory memory, long now) {
        Optional<MemoryEntry> entryOpt = memory.get(key);
        if (entryOpt.isEmpty() || entryOpt.get().isStale(config.get().entryTtlSeconds(), now)) {
            return;
        }
        MemoryEntry entry = entryOpt.get();

        ItemStack heldItem = golem.getEquipment().getItemInMainHand();
        Material heldType = heldItem.getType();
        boolean depositPhase = heldType != Material.AIR;

        CarrySession session = sessions.computeIfAbsent(golem.getUniqueId(), id -> new CarrySession());
        if (!Objects.equals(session.heldItem, depositPhase ? heldType : null)) {
            session.heldItem = depositPhase ? heldType : null;
            resetGiveUpState(session);
            clearPreferenceState(session);
        }

        if (depositPhase) {
            boolean preferenceEnabled = config.get().preferNonEmptyChestEnabled();
            if (!preferenceEnabled) {
                // A config reload can disable the feature mid-carry. Do not
                // let stale preference state affect the old validation path.
                clearPreferenceState(session);
            }
            boolean preferenceDeferralActive = preferenceEnabled
                    && refreshPreferenceDeferral(golem, heldItem, session, now);
            boolean preferenceCarryActive = preferenceEnabled
                    && isPreferenceCarryActive(session, now);

            if (isCopperChest(event.getBlock().getType())) {
                return;
            }

            boolean matches;
            if (!preferenceEnabled) {
                // Keep the feature's disabled mode behavior-identical to the
                // old validation path. Capacity checks and vanilla-target
                // restrictions belong to the preference feature only.
                matches = entry.isEmpty() || entry.contains(heldType);
            } else if (!isVanillaDepositChest(event.getBlock().getType())) {
                // The preference feature only changes vanilla deposit chests.
                // Preserve the plugin's existing behavior for any custom
                // Container target another plugin may surface through this event.
                matches = entry.isEmpty() || entry.contains(heldType);
            } else {
                Inventory inventory = container.getInventory();
                boolean typeMatch = inventory.contains(heldType);
                boolean emptyMatch = inventory.isEmpty();
                boolean hasRoom = hasAnyRoom(inventory, heldItem);

                if (emptyMatch && hasRoom
                        && session.preferEmptyDeferralStartedAtEpochMillis != PREFER_EMPTY_FALLBACK) {
                    if (!preferenceDeferralActive
                            && session.preferEmptyDeferralStartedAtEpochMillis == 0L) {
                        Optional<PreferredTarget> preferred = findNearbyUsableNonEmptyMatch(
                                golem, heldItem, session.attemptedPreferredChests);
                        if (preferred.isPresent()) {
                            startPreferenceDeferral(golem, heldType, session, preferred.get(), now);
                            preferenceDeferralActive = true;
                        } else {
                            // A live scan found no fresh, currently usable
                            // started chest. Any previously timed-out targets
                            // have already had their chance this carry, so stop
                            // preference attempts and use the known-valid empty
                            // destination instead of retrying them for 10s.
                            giveUpPreferenceForCarry(session);
                            preferenceCarryActive = false;
                        }
                    }

                    if (preferenceDeferralActive) {
                        // A valid empty fallback is known to exist, but give
                        // vanilla a bounded chance to choose the already-started
                        // chest first. Rejections during this period are
                        // intentional and must not feed the give-up timer.
                        event.setAllowed(false);
                        return;
                    }
                }

                matches = hasRoom && (typeMatch || emptyMatch);
            }
            event.setAllowed(matches);

            if (matches) {
                // A real way out exists - drop any rejection streak so a
                // handful of wrong neighbours checked moments earlier can't
                // still trigger a give-up after this.
                resetRejectionHistory(session);
                if (preferenceEnabled) {
                    // An allowed candidate proves a real destination exists,
                    // so invalidate any next-tick give-up queued before this
                    // validation. Do NOT end the preference deferral here:
                    // this event only filters candidates; vanilla may keep
                    // scanning and evaluate an empty chest later in the same
                    // search before it actually chooses a target.
                    session.giveUpScheduled = false;
                }

                UnplaceableRegistry unplaceable = cache.getUnplaceable(golem);
                if (unplaceable.clear(heldType)) {
                    cache.markUnplaceableDirty(golem);
                }
            } else if (preferenceCarryActive) {
                // We already know a usable empty fallback exists and are still
                // inside the carry-wide preference window. Ignore wrong
                // candidates between individual preference attempts too,
                // otherwise give-up could race the retry cadence.
                return;
            } else if (!session.giveUpScheduled) {
                if (session.rejectedDeposits.isEmpty()) {
                    session.firstRejectionAtEpochMillis = now;
                }
                if (session.rejectedDeposits.add(key)) {
                    // A genuinely new candidate, not a re-check of one we
                    // already rejected - the search is still actively
                    // turning up ground to cover.
                    session.lastNewRejectionAtEpochMillis = now;
                }
                // Give up once the search has gone quiet (no new candidate
                // proposed for a while) rather than after a fixed count: a
                // fixed number either gives up before a legitimately farther
                // chest is ever reached, or - if sized to this golem's whole
                // memory - may never trigger when memory holds chests that
                // simply aren't reachable from here. "Gone quiet" adapts to
                // however many chests vanilla actually proposes here.
                boolean minWindowPassed = now - session.firstRejectionAtEpochMillis >= MIN_GIVE_UP_WINDOW_MILLIS;
                boolean searchWentQuiet = now - session.lastNewRejectionAtEpochMillis >= GIVE_UP_QUIET_PERIOD_MILLIS;
                boolean hitSafetyCap = session.rejectedDeposits.size() >= config.get().giveUpAfterRejections();
                if (minWindowPassed && (searchWentQuiet || hitSafetyCap)) {
                    session.giveUpScheduled = true;
                    // Defer: we're inside the same call stack as the golem's
                    // own AI deciding what to do with this exact item, so
                    // mutating its equipment/a chest's inventory right now
                    // can desync vanilla's in-progress decision. Run it on
                    // the next tick instead, fully outside that call.
                    Bukkit.getScheduler().runTask(plugin, () -> giveUp(golem, heldType));
                }
            }
        } else {
            if (!isCopperChest(event.getBlock().getType())) {
                return;
            }
            if (entry.isEmpty()) {
                event.setAllowed(false);
                return;
            }
            UnplaceableRegistry unplaceable = cache.getUnplaceable(golem);
            event.setAllowed(!isUnplaceable(unplaceable, entry.firstItemType(), now));
        }
    }

    /** Finds one fresh, currently usable matching chest from loaded chunk tile entities. */
    private Optional<PreferredTarget> findNearbyUsableNonEmptyMatch(CopperGolem golem, ItemStack heldItem,
                                                                     Set<ChestKey> attemptedPreferredChests) {
        World world = golem.getWorld();
        Location loc = golem.getLocation();
        int cx = loc.getBlockX();
        int cy = loc.getBlockY();
        int cz = loc.getBlockZ();
        int hr = PREFER_HORIZONTAL_SEARCH_RADIUS;
        int vr = PREFER_VERTICAL_SEARCH_RADIUS;

        int minChunkX = (cx - hr) >> 4;
        int maxChunkX = (cx + hr) >> 4;
        int minChunkZ = (cz - hr) >> 4;
        int maxChunkZ = (cz + hr) >> 4;

        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                if (!world.isChunkLoaded(chunkX, chunkZ)) {
                    continue;
                }
                Chunk chunk = world.getChunkAt(chunkX, chunkZ);
                for (BlockState state : chunk.getTileEntities(block -> isVanillaDepositChest(block.getType()), false)) {
                    Location stateLoc = state.getLocation();
                    if (Math.abs(stateLoc.getBlockX() - cx) > hr
                            || Math.abs(stateLoc.getBlockY() - cy) > vr
                            || Math.abs(stateLoc.getBlockZ() - cz) > hr) {
                        continue;
                    }
                    ChestKey candidateKey = ChestKey.of(state.getBlock());
                    ChestKey attemptKey = preferredAttemptKey(state, candidateKey);
                    if (attemptedPreferredChests.contains(attemptKey)) {
                        continue;
                    }
                    if (isUsablePreferredContainer(state, heldItem)) {
                        return Optional.of(new PreferredTarget(candidateKey, attemptKey));
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Returns a preference-only identity for this logical chest destination.
     * Both halves of a double chest map to the same stable key, while the
     * actual cached target remains a physical chest half for live revalidation.
     */
    private ChestKey preferredAttemptKey(BlockState state, ChestKey fallback) {
        if (!(state instanceof Chest chest)) {
            return fallback;
        }
        InventoryHolder holder = chest.getInventory().getHolder();
        if (!(holder instanceof DoubleChest doubleChest)) {
            return fallback;
        }

        ChestKey left = chestKeyOf(doubleChest.getLeftSide());
        ChestKey right = chestKeyOf(doubleChest.getRightSide());
        if (left == null) {
            return right != null ? right : fallback;
        }
        if (right == null) {
            return left;
        }
        return compareBlockPositions(left, right) <= 0 ? left : right;
    }

    private ChestKey chestKeyOf(InventoryHolder holder) {
        return holder instanceof Chest chest ? ChestKey.of(chest.getBlock()) : null;
    }

    private int compareBlockPositions(ChestKey a, ChestKey b) {
        int x = Integer.compare(a.x(), b.x());
        if (x != 0) {
            return x;
        }
        int y = Integer.compare(a.y(), b.y());
        return y != 0 ? y : Integer.compare(a.z(), b.z());
    }

    /** Cheaply rechecks the one destination cached when deferral started. */
    private boolean isUsableNonEmptyMatch(CopperGolem golem, ItemStack heldItem, ChestKey key) {
        if (key == null || !key.worldId().equals(golem.getWorld().getUID())) {
            return false;
        }

        Location loc = golem.getLocation();
        if (Math.abs(key.x() - loc.getBlockX()) > PREFER_HORIZONTAL_SEARCH_RADIUS
                || Math.abs(key.y() - loc.getBlockY()) > PREFER_VERTICAL_SEARCH_RADIUS
                || Math.abs(key.z() - loc.getBlockZ()) > PREFER_HORIZONTAL_SEARCH_RADIUS) {
            return false;
        }

        World world = golem.getWorld();
        int chunkX = key.x() >> 4;
        int chunkZ = key.z() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return false;
        }

        Block block = world.getBlockAt(key.x(), key.y(), key.z());
        if (!isVanillaDepositChest(block.getType())) {
            return false;
        }
        return isUsablePreferredContainer(block.getState(), heldItem);
    }

    /** Mirrors the cheap vanilla-usability checks available through Bukkit. */
    private boolean isUsablePreferredContainer(BlockState state, ItemStack heldItem) {
        if (!(state instanceof Container container) || container.isLocked()) {
            return false;
        }
        if (state instanceof Chest chest && chest.isBlocked()) {
            return false;
        }
        Inventory inventory = container.getInventory();
        return inventory.contains(heldItem.getType()) && hasAnyRoom(inventory, heldItem);
    }

    /** Returns true when the destination can accept at least one carried item. */
    private boolean hasAnyRoom(Inventory inventory, ItemStack heldItem) {
        int slotMax = Math.min(inventory.getMaxStackSize(), heldItem.getMaxStackSize());

        for (ItemStack stack : inventory.getContents()) {
            if (stack == null || stack.getType() == Material.AIR) {
                return true;
            }
            if (stack.isSimilar(heldItem) && stack.getAmount() < slotMax) {
                return true;
            }
        }
        return false;
    }

    /** Starts one bounded preference attempt and cancels competing give-up state. */
    private void startPreferenceDeferral(CopperGolem golem, Material heldType, CarrySession session,
                                         PreferredTarget preferred, long now) {
        if (session.preferEmptyCarryStartedAtEpochMillis == 0L) {
            session.preferEmptyCarryStartedAtEpochMillis = now;
            schedulePreferenceCarryExpiry(golem, heldType, session, now);
        }

        session.preferredNonEmptyChest = preferred.targetKey();
        session.preferredNonEmptyAttemptKey = preferred.attemptKey();
        session.preferEmptyDeferralStartedAtEpochMillis = now;
        long generation = ++session.preferenceDeferralGeneration;
        resetGiveUpState(session);

        // End only this attempt after two seconds. The carry-wide preference
        // window remains active, so a later empty-chest offer can live-scan
        // again instead of one lost vanilla search disabling preference for
        // the rest of the carried item.
        long delayTicks = Math.max(1L, (PREFER_EMPTY_MAX_DEFERRAL_MILLIS + 49L) / 50L);
        UUID golemId = golem.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            CarrySession current = sessions.get(golemId);
            if (current == null
                    || current.preferenceDeferralGeneration != generation
                    || current.heldItem != heldType
                    || current.preferEmptyDeferralStartedAtEpochMillis <= 0L) {
                return;
            }

            long taskNow = System.currentTimeMillis();
            if (isPreferenceCarryActive(current, taskNow)) {
                expirePreferenceAttempt(current);
            }
        }, delayTicks);
    }

    /**
     * Hard carry-wide ceiling, independent of any particular target being
     * re-offered. This is deliberately longer than an individual attempt so
     * vanilla gets multiple search opportunities, but preference can never
     * suppress empty fallback or give-up indefinitely.
     */
    private void schedulePreferenceCarryExpiry(CopperGolem golem, Material heldType,
                                               CarrySession session, long carryStartedAt) {
        long generation = ++session.preferenceCarryGeneration;
        long delayTicks = Math.max(1L, (PREFER_EMPTY_CARRY_MAX_DEFERRAL_MILLIS + 49L) / 50L);
        UUID golemId = golem.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            CarrySession current = sessions.get(golemId);
            if (current == null
                    || current.preferenceCarryGeneration != generation
                    || current.heldItem != heldType
                    || current.preferEmptyCarryStartedAtEpochMillis != carryStartedAt
                    || current.preferEmptyDeferralStartedAtEpochMillis == PREFER_EMPTY_FALLBACK) {
                return;
            }
            giveUpPreferenceForCarry(current);
        }, delayTicks);
    }

    /**
     * Revalidates the current preference attempt on every deposit event. A
     * timed-out target is remembered for this carry so the next scan tries a
     * different candidate. Live-state invalidation is retryable because the
     * same chest may become usable again; the carry-wide ceiling or exhaustion
     * of fresh candidates is terminal.
     */
    private boolean refreshPreferenceDeferral(CopperGolem golem, ItemStack heldItem,
                                               CarrySession session, long now) {
        if (!isPreferenceCarryActive(session, now)) {
            return false;
        }

        long startedAt = session.preferEmptyDeferralStartedAtEpochMillis;
        if (startedAt <= 0L) {
            return false;
        }
        if (now - startedAt >= PREFER_EMPTY_MAX_DEFERRAL_MILLIS) {
            expirePreferenceAttempt(session);
            return false;
        }
        if (!isUsableNonEmptyMatch(golem, heldItem, session.preferredNonEmptyChest)) {
            // Its live Bukkit state changed before the attempt timed out. Do
            // not blacklist it for the carry: if it becomes usable again, a
            // later scan may legitimately consider it again.
            resetPreferenceAttempt(session);
            return false;
        }
        return true;
    }

    /** True while this carry is still allowed to retry preference attempts. */
    private boolean isPreferenceCarryActive(CarrySession session, long now) {
        long startedAt = session.preferEmptyCarryStartedAtEpochMillis;
        if (startedAt <= 0L
                || session.preferEmptyDeferralStartedAtEpochMillis == PREFER_EMPTY_FALLBACK) {
            return false;
        }
        if (now - startedAt >= PREFER_EMPTY_CARRY_MAX_DEFERRAL_MILLIS) {
            giveUpPreferenceForCarry(session);
            return false;
        }
        return true;
    }

    /**
     * Ends a timed-out attempt and remembers that target for this carry so a
     * rescan cannot immediately rediscover the same vanilla-unselectable chest.
     */
    private void expirePreferenceAttempt(CarrySession session) {
        if (session.preferredNonEmptyAttemptKey != null) {
            session.attemptedPreferredChests.add(session.preferredNonEmptyAttemptKey);
        } else if (session.preferredNonEmptyChest != null) {
            // Defensive fallback for any session created before an attempt key
            // was populated. Normal preference attempts always set both keys.
            session.attemptedPreferredChests.add(session.preferredNonEmptyChest);
        }
        resetPreferenceAttempt(session);
    }

    /** Ends one attempt but keeps this carry eligible for a later rescan. */
    private void resetPreferenceAttempt(CarrySession session) {
        session.preferredNonEmptyChest = null;
        session.preferredNonEmptyAttemptKey = null;
        session.preferEmptyDeferralStartedAtEpochMillis = 0L;
        session.preferenceDeferralGeneration++;
    }

    /** Permanently allows empty chests for the remainder of this carried item. */
    private void giveUpPreferenceForCarry(CarrySession session) {
        session.preferredNonEmptyChest = null;
        session.preferredNonEmptyAttemptKey = null;
        session.attemptedPreferredChests.clear();
        session.preferEmptyDeferralStartedAtEpochMillis = PREFER_EMPTY_FALLBACK;
        session.preferEmptyCarryStartedAtEpochMillis = 0L;
        session.preferenceDeferralGeneration++;
    }

    private void clearPreferenceState(CarrySession session) {
        session.preferredNonEmptyChest = null;
        session.preferredNonEmptyAttemptKey = null;
        session.attemptedPreferredChests.clear();
        session.preferEmptyDeferralStartedAtEpochMillis = 0L;
        session.preferEmptyCarryStartedAtEpochMillis = 0L;
        session.preferenceDeferralGeneration++;
        session.preferenceCarryGeneration++;
    }

    private void resetRejectionHistory(CarrySession session) {
        session.rejectedDeposits.clear();
        session.firstRejectionAtEpochMillis = 0L;
        session.lastNewRejectionAtEpochMillis = 0L;
    }

    private void resetGiveUpState(CarrySession session) {
        resetRejectionHistory(session);
        session.giveUpScheduled = false;
    }

    private void giveUp(CopperGolem golem, Material itemType) {
        CarrySession session = sessions.get(golem.getUniqueId());
        if (session == null || !session.giveUpScheduled || session.heldItem != itemType) {
            // The target was accepted, a preference deferral started, or the
            // carry changed after this next-tick task was queued.
            return;
        }
        if (!golem.isValid()) {
            session.giveUpScheduled = false;
            return;
        }
        ItemStack currentlyHeld = golem.getEquipment().getItemInMainHand();
        if (currentlyHeld.getType() != itemType) {
            // Something else already resolved this (deposited, despawned, etc).
            session.giveUpScheduled = false;
            return;
        }

        long now = System.currentTimeMillis();
        if (config.get().preferNonEmptyChestEnabled()) {
            refreshPreferenceDeferral(golem, currentlyHeld, session, now);
            if (isPreferenceCarryActive(session, now)) {
                // A known-valid empty fallback exists and preference is still
                // inside its independently bounded carry-wide retry window.
                // Never mark this item unplaceable during that window.
                session.giveUpScheduled = false;
                return;
            }
        }

        ChestMemory memory = cache.getMemory(golem);
        Optional<Container> target = findCopperChestWithRoom(golem, memory);
        if (target.isPresent()) {
            target.get().getInventory().addItem(currentlyHeld.clone());
        } else {
            golem.getWorld().dropItemNaturally(golem.getLocation(), currentlyHeld.clone());
        }
        golem.getEquipment().setItemInMainHand(new ItemStack(Material.AIR));

        session.heldItem = null;
        resetGiveUpState(session);
        clearPreferenceState(session);

        UnplaceableRegistry unplaceable = cache.getUnplaceable(golem);
        unplaceable.markUnplaceable(itemType, now, config.get().maxEntriesPerGolem());
        cache.markUnplaceableDirty(golem);
    }

    private Optional<Container> findCopperChestWithRoom(CopperGolem golem, ChestMemory memory) {
        UUID worldId = golem.getWorld().getUID();
        return memory.asMap().keySet().stream()
                .filter(key -> key.worldId().equals(worldId))
                .map(key -> golem.getWorld().getBlockAt(key.x(), key.y(), key.z()))
                .filter(block -> isCopperChest(block.getType()))
                .map(Block::getState)
                .filter(Container.class::isInstance)
                .map(Container.class::cast)
                .filter(container -> container.getInventory().firstEmpty() != -1)
                .min(Comparator.comparingDouble(c -> c.getLocation().distanceSquared(golem.getLocation())));
    }

    /** Swaps the first slot's stack with the first later stack of a different,
     * not-currently-unplaceable type, so vanilla's "grab the first item"
     * pickup naturally lands on something the golem can actually deliver.
     * Mutates contents in lockstep with the live inventory so callers don't
     * need to re-fetch it to see the post-swap state. */
    private void promoteSortableItem(Container container, ItemStack[] contents, UnplaceableRegistry unplaceable, long now) {
        int firstIndex = -1;
        for (int i = 0; i < contents.length; i++) {
            if (contents[i] != null && contents[i].getType() != Material.AIR) {
                firstIndex = i;
                break;
            }
        }
        if (firstIndex == -1) {
            return;
        }
        Material firstType = contents[firstIndex].getType();
        if (!isUnplaceable(unplaceable, firstType, now)) {
            return;
        }

        for (int i = firstIndex + 1; i < contents.length; i++) {
            ItemStack candidate = contents[i];
            if (candidate == null || candidate.getType() == Material.AIR || candidate.getType() == firstType) {
                continue;
            }
            if (isUnplaceable(unplaceable, candidate.getType(), now)) {
                continue;
            }
            ItemStack blocked = contents[firstIndex];
            container.getInventory().setItem(firstIndex, candidate);
            container.getInventory().setItem(i, blocked);
            contents[firstIndex] = candidate;
            contents[i] = blocked;
            return;
        }
    }

    private boolean isUnplaceable(UnplaceableRegistry unplaceable, Material type, long now) {
        return unplaceable.get(type)
                .filter(mark -> !mark.isStale(config.get().unplaceableTtlSeconds(), now))
                .isPresent();
    }

    private boolean isCopperChest(Material material) {
        return material.name().endsWith("COPPER_CHEST");
    }

    private boolean isVanillaDepositChest(Material material) {
        return material == Material.CHEST || material == Material.TRAPPED_CHEST;
    }

    private ObservedContents observeContents(ItemStack[] contents) {
        Material first = Material.AIR;
        Set<Material> all = new LinkedHashSet<>();
        for (ItemStack item : contents) {
            if (item != null && item.getType() != Material.AIR) {
                if (first == Material.AIR) {
                    first = item.getType();
                }
                all.add(item.getType());
            }
        }
        return new ObservedContents(first, all);
    }

    private record ObservedContents(Material firstItemType, Set<Material> allItemTypes) {
    }

    private record PreferredTarget(ChestKey targetKey, ChestKey attemptKey) {
    }

    private static final class CarrySession {
        private Material heldItem;
        private final Set<ChestKey> rejectedDeposits = new HashSet<>();
        private long firstRejectionAtEpochMillis;
        private long lastNewRejectionAtEpochMillis;
        private boolean giveUpScheduled;
        private ChestKey preferredNonEmptyChest;
        private ChestKey preferredNonEmptyAttemptKey;
        private final Set<ChestKey> attemptedPreferredChests = new HashSet<>();
        private long preferEmptyDeferralStartedAtEpochMillis;
        private long preferEmptyCarryStartedAtEpochMillis;
        private long preferenceDeferralGeneration;
        private long preferenceCarryGeneration;
    }
}
