package net.glassbot;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The scheduler: each time it is idle it picks the highest-priority job. */
final class Bot {
    static final class VState { long next; boolean interrupted; int fails; }

    final MinecraftClient mc = MinecraftClient.getInstance();
    final Config cfg = Config.load();
    final Walker walker = new Walker(mc, this::log);
    final Map<UUID, VState> villagers = new HashMap<>();
    final Set<UUID> selected = new HashSet<>();
    final Deque<String> logLines = new ArrayDeque<>();

    boolean running, openGui, singleShot;
    Jobs.Job job;
    Vec3d home;
    String task = "idle";
    int idle, totalGlass, visits, hud;
    long depositBackoff, emeraldBackoff, craftBackoff, startMs;
    int[] cachedCounts = { 0, 0 };    // villagers {ready, on cooldown}
    BlockPos lastBlock;               // what you were looking at when you ran a command / opened the GUI
    VillagerEntity lastVillager;
    private String lastStatus = "";
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss");

    Bot() {
        if (cfg.selected == null) cfg.selected = new ArrayList<>();
        for (String s : cfg.selected) {
            try { selected.add(UUID.fromString(s)); } catch (Exception ignored) { }
        }
    }

    VState state(VillagerEntity v) { return villagers.computeIfAbsent(v.getUuid(), k -> new VState()); }

    // ------------------------------------------------------------ messages
    /** Goes to the GUI log only. */
    void log(String s) {
        logLines.addLast(clock.format(new Date()) + " " + s);
        while (logLines.size() > 60) logLines.removeFirst();
    }

    /** Goes to the GUI log and (if enabled) chat. */
    void say(String s) {
        log(s);
        if (cfg.chat && mc.player != null) mc.player.sendMessage(Text.literal("[GlassBot] " + s), false);
    }

    List<String> recentLog(int n) {
        List<String> all = new ArrayList<>(logLines);
        return all.subList(Math.max(0, all.size() - n), all.size());
    }

    void dumpLog() {
        if (mc.player == null) return;
        for (String l : recentLog(15)) mc.player.sendMessage(Text.literal("[GlassBot log] " + l), false);
    }

    private void status(String s) {
        task = s;
        if (!s.equals(lastStatus)) { lastStatus = s; say(s); }
    }

    // ------------------------------------------------------------ start / stop / test
    void start() {
        if (mc.player == null) return;
        if (running) { say("already running"); return; }
        if (cfg.onlySelected && selected.isEmpty()) {
            say("\"only selected\" is ON but no villagers are selected. Select some first or turn it off.");
            return;
        }
        home = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        if (cfg.glassChest == null) say("warning: glass chest not set");
        if (cfg.emeraldChest == null) say("warning: emerald chest not set");
        running = true;
        singleShot = false;
        idle = 0;
        depositBackoff = emeraldBackoff = craftBackoff = 0;
        lastStatus = "";
        startMs = System.currentTimeMillis();
        say("started. Area centre = your position, radius " + cfg.radius + ".");
    }

    void stop(String why) {
        boolean was = running;
        running = false;
        singleShot = false;
        if (job != null) job.abort();
        job = null;
        walker.stop();
        mc.options.useKey.setPressed(false);
        task = "idle";
        if (was) say("stopped (" + why + "). Glass bought this session: " + totalGlass);
    }

    void toggle() { if (running) stop("manual"); else start(); }

    /** Diagnostic: trade once with the villager you are looking at, logging every step. */
    void testVillager(boolean fresh) {
        if (mc.player == null) return;
        if (running) { say("stop the bot first"); return; }
        if (fresh) captureTargets();
        if (lastVillager == null) { say("look directly at a villager first"); return; }
        home = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        running = true;
        singleShot = true;
        idle = 0;
        task = "testing one villager";
        say("test: " + Util.count(mc.player, Items.EMERALD) + " emeralds, " + Util.freeSlots(mc.player) + " free slots");
        job = new Jobs.TradeJob(this, lastVillager);
    }

    /** Diagnostic: run one chest job (withdraw or deposit), logging every step. */
    void testChest(boolean emerald) {
        if (mc.player == null) return;
        if (running) { say("stop the bot first"); return; }
        BlockPos pos = Config.pos(emerald ? cfg.emeraldChest : cfg.glassChest);
        if (pos == null) { say((emerald ? "emerald" : "glass") + " chest is not set yet"); return; }
        home = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        running = true;
        singleShot = true;
        idle = 0;
        task = "testing the " + (emerald ? "emerald" : "glass") + " chest";
        job = emerald ? new Jobs.RestockJob(this, pos) : new Jobs.DepositJob(this, pos);
    }

    // ------------------------------------------------------------ chests
    void captureTargets() {
        lastBlock = null;
        lastVillager = null;
        HitResult h = mc.crosshairTarget;
        if (h instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK) lastBlock = b.getBlockPos();
        if (h instanceof EntityHitResult e && e.getEntity() instanceof VillagerEntity v) lastVillager = v;
    }

    /** fresh = use the live crosshair (commands); otherwise use what was captured when the GUI opened. */
    void setChest(boolean emerald, boolean fresh) {
        if (fresh) captureTargets();
        if (lastBlock == null) { say("look directly at the chest first"); return; }
        int[] a = { lastBlock.getX(), lastBlock.getY(), lastBlock.getZ() };
        if (emerald) cfg.emeraldChest = a; else cfg.glassChest = a;
        cfg.save();
        say((emerald ? "emerald" : "glass") + " chest set to " + a[0] + " " + a[1] + " " + a[2]);
    }

    // ------------------------------------------------------------ villager selection
    void saveSelection() {
        cfg.selected = new ArrayList<>();
        for (UUID u : selected) cfg.selected.add(u.toString());
        cfg.save();
    }

    void selectVillager(VillagerEntity v, boolean add) {
        if (v == null) { say("look directly at a villager first"); return; }
        if (add) selected.add(v.getUuid()); else selected.remove(v.getUuid());
        saveSelection();
        say((add ? "selected" : "unselected") + " villager (" + selected.size() + " selected)");
    }

    void selectLooked(boolean add) { captureTargets(); selectVillager(lastVillager, add); }

    void selectNear(int r) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        Box box = new Box(p.getX() - r, p.getY() - r, p.getZ() - r, p.getX() + r, p.getY() + r, p.getZ() + r);
        List<VillagerEntity> list = mc.world.getEntitiesByClass(VillagerEntity.class, box,
                v -> v.isAlive() && !v.isBaby() && matchesProfession(v));
        for (VillagerEntity v : list) selected.add(v.getUuid());
        saveSelection();
        say("selected " + list.size() + " villagers within " + r + " blocks (" + selected.size() + " total)");
    }

    void clearSelection() { selected.clear(); saveSelection(); say("selection cleared"); }

    /** Matches the profession name against the villager's data text, so it works regardless of API shape. */
    boolean matchesProfession(VillagerEntity v) {
        if (cfg.profession == null || cfg.profession.isEmpty()) return true;
        return v.getVillagerData().toString().toLowerCase().contains(cfg.profession.toLowerCase());
    }

    String describe() {
        return (running ? "running" : "stopped") + ", glass bought: " + totalGlass
                + ", emerald chest: " + (cfg.emeraldChest == null ? "unset" : "set")
                + ", glass chest: " + (cfg.glassChest == null ? "unset" : "set")
                + ", only selected: " + cfg.onlySelected + " (" + selected.size() + " selected)"
                + ", emerald blocks: " + cfg.useEmeraldBlocks
                + ", profession filter: " + (cfg.profession.isEmpty() ? "any" : cfg.profession);
    }

    int glassPerMin() {
        if (startMs == 0) return 0;
        double mins = Math.max(0.5, (System.currentTimeMillis() - startMs) / 60000.0);
        return (int) (totalGlass / mins);
    }

    // ------------------------------------------------------------ main loop
    void tick() {
        if (openGui && mc.currentScreen == null) { openGui = false; mc.setScreen(new BotScreen(this)); }
        if (!running) return;
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) { running = false; job = null; return; }
        if (p.isDead()) { stop("you died"); return; }

        if (++hud >= 20) {   // action-bar status line, once a second
            hud = 0;
            p.sendMessage(Text.literal("GlassBot: " + task + " | glass " + totalGlass + " (~" + glassPerMin() + "/min)"), true);
        }

        if (job != null) {
            Jobs.R r;
            try {
                r = job.tick();
            } catch (Exception e) {
                say("error: " + e);
                r = Jobs.R.FAILED;
                job.abort();
            }
            if (r != Jobs.R.RUNNING) {
                job = null;
                walker.stop();
                idle = 5;
                if (singleShot) stop("test finished - see the log in /glassbot gui");
            }
            return;
        }
        if (idle > 0) { idle--; return; }
        if (mc.currentScreen != null) return;     // you opened a menu yourself; don't fight it
        try { decide(p); } catch (Exception e) { say("error: " + e); idle = 100; }
    }

    private void decide(ClientPlayerEntity p) {
        long now = System.currentTimeMillis();
        int food = p.getHungerManager().getFoodLevel();

        // 1. hunger
        if (food <= cfg.eatBelow) {
            if (Jobs.EatJob.bestFood(p) >= 0) { task = "eating"; job = new Jobs.EatJob(this); return; }
            if (food <= 6) { status("out of food - paused. Put food in your inventory."); idle = 200; return; }
        }

        int glass = Util.count(p, Items.GLASS), em = Util.count(p, Items.EMERALD);
        int blocks = Util.count(p, Items.EMERALD_BLOCK);
        int equiv = em + 9 * blocks;
        BlockPos gc = Config.pos(cfg.glassChest), ec = Config.pos(cfg.emeraldChest);

        boolean wantRestock = ec != null && equiv < cfg.lowEmeralds && now > emeraldBackoff;
        boolean wantCraft = cfg.useEmeraldBlocks && blocks > 0 && em < cfg.lowEmeralds && now > craftBackoff;

        // 2. make room: nearly full -> glass chest (also before fetching/crafting emerald blocks, which need space)
        int depositAt = cfg.minFreeSlots;
        if (cfg.useEmeraldBlocks && (wantRestock || wantCraft)) depositAt = Math.max(depositAt, 11);
        if (gc != null && glass > 0 && Util.freeSlots(p) <= depositAt && now > depositBackoff) {
            task = "depositing glass";
            job = new Jobs.DepositJob(this, gc);
            return;
        }
        // 3. turn emerald blocks into emeralds
        if (wantCraft && Jobs.CraftJob.canCraft(p)) { task = "crafting emeralds"; job = new Jobs.CraftJob(this); return; }
        // 4. fetch more from the emerald chest
        if (wantRestock) { task = "getting emeralds"; job = new Jobs.RestockJob(this, ec); return; }

        if (em == 0) {
            status(blocks > 0 ? "emerald blocks need more free inventory space to craft - waiting" : "no emeralds - waiting");
            idle = 100;
            return;
        }
        if (Util.freeSlots(p) == 0) { status("inventory full - waiting for glass chest"); idle = 100; return; }

        // 5. trade with the nearest villager that is off cooldown
        VillagerEntity v = nextReady(now);
        if (v == null) {
            if (candidates().isEmpty()) status("no matching awake villagers loaded within radius " + cfg.radius
                    + " - check /glassbot profession any, the radius, or your selection");
            else status("all villagers on cooldown - waiting for restock");
            idle = 40;
            return;
        }
        lastStatus = "";
        task = "trading";
        job = new Jobs.TradeJob(this, v);
    }

    private Vec3d center() {
        if (home != null) return home;
        ClientPlayerEntity p = mc.player;
        return new Vec3d(p.getX(), p.getY(), p.getZ());
    }

    private List<VillagerEntity> candidates() {
        double r = cfg.radius;
        Vec3d c = center();
        Box box = new Box(c.add(-r, -r, -r), c.add(r, r, r));
        return mc.world.getEntitiesByClass(VillagerEntity.class, box, v -> v.isAlive() && !v.isBaby() && !v.isSleeping()
                && (cfg.onlySelected ? selected.contains(v.getUuid()) : matchesProfession(v)));
    }

    void refreshCounts() {
        if (mc.world == null || mc.player == null) { cachedCounts = new int[] { 0, 0 }; return; }
        long now = System.currentTimeMillis();
        int ready = 0, cooling = 0;
        for (VillagerEntity v : candidates()) { if (state(v).next <= now) ready++; else cooling++; }
        cachedCounts = new int[] { ready, cooling };
    }

    private Vec3d centerOf(VillagerEntity v) { return new Vec3d(v.getX(), v.getY() + v.getHeight() * 0.5, v.getZ()); }

    /** Picks among the 4 nearest ready villagers the one with the shortest walkable route; skips unreachable ones. */
    private VillagerEntity nextReady(long now) {
        ClientPlayerEntity p = mc.player;
        List<VillagerEntity> ready = candidates().stream()
                .filter(v -> state(v).next <= now)
                .sorted(Comparator.<VillagerEntity>comparingInt(v -> state(v).interrupted ? 0 : 1)
                        .thenComparingDouble(v -> v.squaredDistanceTo(p)))
                .limit(4)
                .toList();
        Vec3d from = new Vec3d(p.getX(), p.getY(), p.getZ());
        VillagerEntity best = null;
        double bestCost = Double.MAX_VALUE;
        for (VillagerEntity v : ready) {
            Pathfinder.Result r = walker.pathfinder().find(mc.world, p, from, centerOf(v), 3.8);
            if (!r.goal) continue;
            if (state(v).interrupted) return v;
            if (r.cost < bestCost) { bestCost = r.cost; best = v; }
        }
        if (best == null && !ready.isEmpty()) {
            for (VillagerEntity v : ready) state(v).next = now + 45_000;
            log("no walkable route to the nearest " + ready.size() + " villagers - skipping them for 45s");
        }
        return best;
    }
}
