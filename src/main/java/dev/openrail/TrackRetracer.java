package dev.openrail;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;

/**
 * Orchestrates {@code /railmap retrace [force]}: iteratively async-loads chunks at UNLOADED trace frontiers
 * (with {@code gen = false} so no new terrain is generated), pins them with temporary plugin chunk tickets
 * until tracing finishes, resumes tracing on the main thread in batches, releases all temporary tickets,
 * persists {@code tracks.yml}, and reports results to the command sender.
 */
final class TrackRetracer {

    static final int DEFAULT_MAX_CHUNKS = 2000;
    static final long DEFAULT_TIMEOUT_MS = 60_000L;
    private static final int BATCH_SIZE = 16;
    private static final int MAX_SYNC_ROUNDS_PER_TICK = 32;

    private final Plugin plugin;
    private final TrackGraph graph;
    private final Runnable saveRegistries;
    private Runnable onComplete;

    private boolean running;
    private Session active;

    private record PendingChunk(BlockKey.ChunkKey key, CompletableFuture<Chunk> future) {
    }

    private static final class Session {
        final CommandSender sender;
        final boolean force;
        final long startTimeMs;
        final Set<BlockKey.ChunkKey> attempted = new HashSet<>();
        final Set<BlockKey.ChunkKey> unresolvable = new HashSet<>();
        final Set<BlockKey.ChunkKey> ticketed = new HashSet<>();
        int loadedChunks;

        Session(CommandSender sender, boolean force, long startTimeMs) {
            this.sender = sender;
            this.force = force;
            this.startTimeMs = startTimeMs;
        }
    }

    TrackRetracer(Plugin plugin, TrackGraph graph, Runnable saveRegistries) {
        this.plugin = plugin;
        this.graph = graph;
        this.saveRegistries = saveRegistries;
    }

    void setOnComplete(Runnable onComplete) {
        this.onComplete = onComplete;
    }

    boolean isRunning() {
        return running;
    }

    /**
     * Starts an asynchronous frontier-exploring retrace. Rejects concurrent runs with a Chinese notice.
     * Must be called on the main server thread.
     */
    boolean start(CommandSender sender, boolean force) {
        if (running) {
            sender.sendMessage(Component.text("已有 /railmap retrace 正在运行中，请等待当前任务完成后再试。",
                NamedTextColor.RED));
            return false;
        }
        running = true;
        Session session = new Session(sender, force, System.currentTimeMillis());
        active = session;

        if (force) {
            sender.sendMessage(Component.text("开始强制完整追踪并补全路网（不限区块数与超时）……",
                NamedTextColor.YELLOW));
        } else {
            sender.sendMessage(Component.text("开始重新追踪并补全路网（默认上限 " + DEFAULT_MAX_CHUNKS
                + " 个区块 / " + (DEFAULT_TIMEOUT_MS / 1000L) + " 秒）……", NamedTextColor.YELLOW));
        }

        graph.syncNodes();
        graph.retraceAll();
        graph.beginRetraceTracking();
        step(session);
        return true;
    }

    /** Releases all temporary chunk tickets and cancels any in-flight retrace on plugin disable. */
    void shutdown() {
        Session session = active;
        if (session != null) {
            abort(session);
        }
    }

    private void step(Session session) {
        if (!running || active != session || !plugin.isEnabled()) {
            abort(session);
            return;
        }

        // First, drain any frontier chunks that are already loaded (bounded per tick to avoid stalling).
        for (int round = 0; round < MAX_SYNC_ROUNDS_PER_TICK; round++) {
            graph.syncNodes();
            List<BlockKey.ChunkKey> frontier = graph.unloadedFrontierChunks();
            List<BlockKey.ChunkKey> readyNow = new ArrayList<>();
            for (BlockKey.ChunkKey ck : frontier) {
                if (session.unresolvable.contains(ck)) {
                    continue;
                }
                World world = Bukkit.getWorld(ck.world());
                if (world == null) {
                    session.unresolvable.add(ck);
                    continue;
                }
                if (world.isChunkLoaded(ck.x(), ck.z())) {
                    if (world.addPluginChunkTicket(ck.x(), ck.z(), plugin)) {
                        session.ticketed.add(ck);
                    }
                    readyNow.add(ck);
                }
            }
            if (readyNow.isEmpty()) {
                break;
            }
            graph.chunksLoaded(readyNow);
            Set<BlockKey.ChunkKey> stillBlocked = new HashSet<>(graph.unloadedFrontierChunks());
            for (BlockKey.ChunkKey ck : readyNow) {
                if (stillBlocked.contains(ck)) {
                    session.unresolvable.add(ck);
                }
            }
            if (round == MAX_SYNC_ROUNDS_PER_TICK - 1) {
                // Yield to the next tick before continuing so main thread stays responsive.
                scheduleOnMain(() -> step(session));
                return;
            }
        }

        // Collect remaining unloaded chunks at the frontier that have not yet been attempted.
        List<BlockKey.ChunkKey> frontier = graph.unloadedFrontierChunks();
        List<BlockKey.ChunkKey> toLoad = new ArrayList<>();
        for (BlockKey.ChunkKey ck : frontier) {
            if (session.attempted.contains(ck) || session.unresolvable.contains(ck)) {
                continue;
            }
            World world = Bukkit.getWorld(ck.world());
            if (world == null) {
                session.unresolvable.add(ck);
                continue;
            }
            toLoad.add(ck);
        }

        if (toLoad.isEmpty()) {
            finish(session, null);
            return;
        }

        if (!session.force) {
            long elapsed = System.currentTimeMillis() - session.startTimeMs;
            if (elapsed >= DEFAULT_TIMEOUT_MS) {
                finish(session, "达到超时上限（" + (DEFAULT_TIMEOUT_MS / 1000L) + " 秒）");
                return;
            }
            if (session.loadedChunks >= DEFAULT_MAX_CHUNKS) {
                finish(session, "达到单次加载区块上限（" + DEFAULT_MAX_CHUNKS + " 个）");
                return;
            }
        }

        int maxBatch = session.force
            ? BATCH_SIZE
            : Math.min(BATCH_SIZE, DEFAULT_MAX_CHUNKS - session.loadedChunks);
        int count = Math.min(maxBatch, toLoad.size());
        List<PendingChunk> batch = new ArrayList<>(count);
        CompletableFuture<?>[] futures = new CompletableFuture<?>[count];

        for (int i = 0; i < count; i++) {
            BlockKey.ChunkKey ck = toLoad.get(i);
            session.attempted.add(ck);
            World world = Bukkit.getWorld(ck.world());
            CompletableFuture<Chunk> future;
            if (world == null) {
                future = CompletableFuture.completedFuture(null);
            } else {
                future = world.getChunkAtAsync(ck.x(), ck.z(), false).handle((chunk, ex) -> {
                    if (ex != null) {
                        plugin.getLogger().log(Level.WARNING,
                            "Async chunk load failed during /railmap retrace for " + ck, ex);
                        return null;
                    }
                    return chunk;
                });
            }
            batch.add(new PendingChunk(ck, future));
            futures[i] = future;
        }

        CompletableFuture.allOf(futures).whenComplete((ignored, ex) ->
            scheduleOnMain(() -> onBatchLoaded(session, batch)));
    }

    private void onBatchLoaded(Session session, List<PendingChunk> batch) {
        if (!running || active != session || !plugin.isEnabled()) {
            abort(session);
            return;
        }
        List<BlockKey.ChunkKey> loaded = new ArrayList<>();
        for (PendingChunk pc : batch) {
            Chunk chunk = pc.future().getNow(null);
            if (chunk != null) {
                session.loadedChunks++;
                World world = chunk.getWorld();
                if (world.addPluginChunkTicket(pc.key().x(), pc.key().z(), plugin)) {
                    session.ticketed.add(pc.key());
                }
                loaded.add(pc.key());
            }
        }
        graph.syncNodes();
        if (!loaded.isEmpty()) {
            graph.chunksLoaded(loaded);
        }
        step(session);
    }

    private void finish(Session session, String stopReason) {
        int completed = graph.endRetraceTracking();
        int remaining = graph.unloadedTraceCount();
        int waitingNodes = graph.waitingNodeCount();
        int totalEdges = graph.edges().size();
        releaseTickets(session);

        running = false;
        active = null;

        // Persist newly discovered signs and the completed track network.
        if (saveRegistries != null) {
            saveRegistries.run();
        }
        if (onComplete != null) {
            onComplete.run();
        }
        graph.markDirty();
        Runnable writeTracks = graph.saveTask();
        if (writeTracks != null && plugin.isEnabled()) {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, writeTracks);
        }

        long elapsedMs = System.currentTimeMillis() - session.startTimeMs;
        String elapsedText = String.format(Locale.ROOT, "%.2f", elapsedMs / 1000.0);
        String waitingNote = waitingNodes > 0 ? "（另有 " + waitingNodes + " 个节点所在区块未加载）" : "";

        String summary;
        if (stopReason == null) {
            summary = "路网追踪完成（共 " + totalEdges + " 条边）：加载区块 " + session.loadedChunks
                + " 个，补全边/追踪 " + completed + " 条，剩余未通 " + remaining + " 条" + waitingNote
                + "，耗时 " + elapsedText + " 秒。";
        } else {
            summary = "路网追踪已提前停止（" + stopReason + "，当前共 " + totalEdges + " 条边）：加载区块 "
                + session.loadedChunks + " 个，补全边/追踪 " + completed + " 条，剩余未通 " + remaining + " 条"
                + waitingNote + "，耗时 " + elapsedText + " 秒。如需完整补全请使用 /railmap retrace force。";
        }

        NamedTextColor color = (stopReason == null && remaining == 0 && waitingNodes == 0)
            ? NamedTextColor.GREEN
            : NamedTextColor.YELLOW;
        if (!(session.sender instanceof Player player) || player.isOnline()) {
            session.sender.sendMessage(Component.text(summary, color));
        }
        plugin.getLogger().info("[railmap retrace] " + summary);
    }

    private void abort(Session session) {
        graph.endRetraceTracking();
        releaseTickets(session);
        if (active == session) {
            active = null;
            running = false;
        }
    }

    private void releaseTickets(Session session) {
        for (BlockKey.ChunkKey ck : session.ticketed) {
            World world = Bukkit.getWorld(ck.world());
            if (world != null) {
                world.removePluginChunkTicket(ck.x(), ck.z(), plugin);
            }
        }
        session.ticketed.clear();
    }

    private void scheduleOnMain(Runnable task) {
        if (!plugin.isEnabled()) {
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule.
        }
    }
}
