package net.glassbot;

import net.minecraft.block.BarrelBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.FoodComponent;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;

import java.util.Set;

/** One Job = one self-contained task (eat, deposit, restock, craft, visit a villager). Ticked once per client tick. */
final class Jobs {
    private Jobs() {}

    enum R { RUNNING, DONE, FAILED }

    static abstract class Job {
        final Bot bot;
        final MinecraftClient mc;
        Job(Bot bot) { this.bot = bot; this.mc = bot.mc; }
        abstract R tick();
        void abort() { bot.walker.stop(); }
    }

    // ---------------------------------------------------------------- eating
    static final class EatJob extends Job {
        static final Set<String> NEVER = Set.of("rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish",
                "chicken", "golden_apple", "enchanted_golden_apple", "chorus_fruit", "golden_carrot", "suspicious_stew");
        private int phase, t;

        EatJob(Bot bot) { super(bot); }

        static int bestFood(ClientPlayerEntity p) {
            int best = -1;
            float bestSat = -1;
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getStack(i);
                FoodComponent f = s.get(DataComponentTypes.FOOD);
                if (f == null || NEVER.contains(Registries.ITEM.getId(s.getItem()).getPath())) continue;
                if (f.saturation() > bestSat) { bestSat = f.saturation(); best = i; }
            }
            return best;
        }

        @Override R tick() {
            ClientPlayerEntity p = mc.player;
            switch (phase) {
                case 0 -> {
                    int best = bestFood(p);
                    if (best < 0) return R.FAILED;
                    int hotbar = best < 9 ? best : 8;
                    if (best >= 9) mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, best, 8, SlotActionType.SWAP, p);
                    p.getInventory().setSelectedSlot(hotbar);
                    p.setPitch(-90f);   // look at the sky so holding "use" can't click a villager or chest
                    phase = 1;
                }
                case 1 -> { if (++t >= 3) { mc.options.useKey.setPressed(true); phase = 2; t = 0; } }
                case 2 -> { if (++t >= 45) { mc.options.useKey.setPressed(false); return R.DONE; } }
                default -> { }
            }
            return R.RUNNING;
        }

        @Override void abort() { mc.options.useKey.setPressed(false); }
    }

    // ---------------------------------------------------------------- shared walk / open / work / close logic
    static abstract class ScreenJob extends Job {
        private int phase, wait, tries, cooldown, total;
        boolean failed;
        String failReason = "";
        String abortReason;      // set by open() to stop the job immediately

        ScreenJob(Bot bot) { super(bot); bot.walker.reset(); }

        abstract Vec3d target();
        abstract double reach();
        abstract void open();
        abstract boolean screenOpen();
        /** @return 0 = keep going, 1 = finished, -1 = failed (set failReason) */
        abstract int work();
        abstract void onFinish(boolean ok);
        void face() { }
        /** Called when we can't get close enough; return true if a more relaxed target was set. */
        boolean relax() { return false; }

        private R fail(String why) {
            failed = true;
            failReason = why;
            bot.log(getClass().getSimpleName() + " failed: " + why);
            if (mc.player != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
            finish(false);
            return R.FAILED;
        }

        @Override R tick() {
            if (++total > 1500) return fail("timed out");   // ~75 s safety net
            switch (phase) {
                case 0 -> {
                    if (bot.walker.step(target(), reach())) phase = 1;
                    else if (bot.walker.hopeless()) {
                        if (relax()) bot.walker.reset();
                        else return fail("no walkable route to it (blocked?)");
                    }
                }
                case 1 -> {
                    if (cooldown > 0) cooldown--;
                    else if (tries >= 4) return fail("window did not open (4 attempts)");
                    else {
                        tries++;
                        mc.options.sneakKey.setPressed(false);
                        face();            // the new rotation is only sent to the server next tick, so wait before clicking
                        phase = 6;
                        wait = 3;
                    }
                }
                case 6 -> {
                    if (--wait <= 0) {
                        bot.log("opening (attempt " + tries + ")");
                        open();
                        if (abortReason != null) return fail(abortReason);
                        phase = 2;
                        wait = 0;
                    }
                }
                case 2 -> {
                    if (screenOpen()) { phase = 3; cooldown = 3; bot.log("window opened"); }
                    else if (++wait > 25) { phase = 1; cooldown = 4; }
                }
                case 3 -> {
                    if (cooldown > 0) cooldown--;
                    else {
                        int r = work();
                        cooldown = bot.cfg.clickDelayTicks;
                        if (r != 0) { failed = r < 0; phase = 4; }
                    }
                }
                case 4 -> { mc.player.closeHandledScreen(); phase = 5; wait = 4; }
                case 5 -> {
                    if (--wait <= 0) { finish(!failed); return failed ? R.FAILED : R.DONE; }
                }
                default -> { }
            }
            return R.RUNNING;
        }

        private void finish(boolean ok) { bot.walker.stop(); onFinish(ok); }

        @Override void abort() {
            super.abort();
            if (mc.player != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
        }
    }

    // ---------------------------------------------------------------- chest jobs
    static abstract class ChestJob extends ScreenJob {
        final BlockPos pos;
        int lastSlot = -1, lastCount, stagnant;
        ChestJob(Bot bot, BlockPos pos) { super(bot); this.pos = pos; }
        @Override Vec3d target() { return Vec3d.ofCenter(pos); }
        private double reachDist = 4.2;
        @Override double reach() { return reachDist; }
        @Override boolean relax() {
            if (reachDist >= 5.0) return false;
            reachDist = 5.0;
            bot.log("can't get closer to the chest - trying from here");
            return true;
        }
        @Override void face() { Util.lookAt(mc.player, Vec3d.ofCenter(pos)); }
        @Override void open() {
            ClientPlayerEntity p = mc.player;
            BlockState st = mc.world.getBlockState(pos);
            if (!(st.getBlock() instanceof ChestBlock) && !(st.getBlock() instanceof BarrelBlock)) {
                abortReason = "no chest at " + pos.toShortString() + " (found " + st.getBlock().getName().getString()
                        + ") - set the chest again with /glassbot emeraldchest or /glassbot glasschest";
                return;
            }
            BlockPos above = pos.up();
            boolean blockedAbove = !mc.world.getBlockState(above).getCollisionShape(mc.world, above).isEmpty();
            double dist = new Vec3d(p.getX(), p.getEyeY(), p.getZ()).distanceTo(Vec3d.ofCenter(pos));
            bot.log(String.format("chest %s: distance %.1f, solid block above it: %b", pos.toShortString(), dist, blockedAbove));
            var r = mc.interactionManager.interactBlock(p, Hand.MAIN_HAND,
                    new BlockHitResult(Vec3d.ofCenter(pos).add(0, 0.5, 0), Direction.UP, pos, false));
            bot.log("interact result: " + r);
        }
        @Override boolean screenOpen() { return mc.player.currentScreenHandler instanceof GenericContainerScreenHandler; }

        /** Shift-click this slot; returns true if clicking isn't doing anything any more (destination full). */
        boolean clickSlot(ScreenHandler h, int i) {
            int count = h.getSlot(i).getStack().getCount();
            boolean same = i == lastSlot && count == lastCount;
            stagnant = same ? stagnant + 1 : 0;
            if (stagnant >= 3) return true;
            lastSlot = i;
            lastCount = count;
            mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, mc.player);
            return false;
        }
    }

    static final class DepositJob extends ChestJob {
        private final int startGlass;
        private boolean full;
        DepositJob(Bot bot, BlockPos pos) { super(bot, pos); startGlass = Util.count(mc.player, Items.GLASS); }

        @Override int work() {
            ScreenHandler h = mc.player.currentScreenHandler;
            int containerSize = h.slots.size() - 36;
            for (int i = containerSize; i < h.slots.size(); i++) {
                if (!h.getSlot(i).getStack().isOf(Items.GLASS)) continue;   // ONLY glass is ever deposited
                if (clickSlot(h, i)) { full = true; return 1; }
                return 0;
            }
            return 1;
        }

        @Override void onFinish(boolean ok) {
            bot.say("deposited " + (startGlass - Util.count(mc.player, Items.GLASS)) + " glass");
            if (full) bot.say("glass chest looks full - will retry later");
            if (full || !ok) bot.depositBackoff = System.currentTimeMillis() + 120_000;
        }
    }

    static final class RestockJob extends ChestJob {
        private final int startEquiv;
        RestockJob(Bot bot, BlockPos pos) { super(bot, pos); startEquiv = equiv(); }

        private int equiv() { return Util.count(mc.player, Items.EMERALD) + 9 * Util.count(mc.player, Items.EMERALD_BLOCK); }

        @Override int work() {
            ClientPlayerEntity p = mc.player;
            if (equiv() >= bot.cfg.withdrawAmount) return 1;
            ScreenHandler h = p.currentScreenHandler;
            int containerSize = h.slots.size() - 36;

            if (bot.cfg.useEmeraldBlocks) {   // blocks first (compact), only if there's room for them once crafted
                for (int i = 0; i < containerSize; i++) {
                    ItemStack s = h.getSlot(i).getStack();
                    if (!s.isOf(Items.EMERALD_BLOCK)) continue;
                    int needSlots = (int) Math.ceil(s.getCount() * 9 / 64.0);
                    if (Util.freeSlots(p) - 1 < needSlots) continue;
                    if (clickSlot(h, i)) return 1;
                    return 0;
                }
            }
            if (Util.roomFor(p, Items.EMERALD) <= 0) return 1;
            for (int i = 0; i < containerSize; i++) {
                if (!h.getSlot(i).getStack().isOf(Items.EMERALD)) continue;
                if (clickSlot(h, i)) return 1;
                return 0;
            }
            return 1;
        }

        @Override void onFinish(boolean ok) {
            int got = equiv() - startEquiv;
            bot.say("withdrew emeralds worth " + got + " (blocks count as 9)");
            if (got <= 0 || !ok) {
                bot.emeraldBackoff = System.currentTimeMillis() + 120_000;
                if (got <= 0) bot.say("emerald chest has nothing usable - will retry later");
            }
        }
    }

    // ---------------------------------------------------------------- crafting blocks -> emeralds
    /** Uses the 2x2 crafting grid in your inventory (works without opening it). */
    static final class CraftJob extends Job {
        private int phase, wait, tries;
        private final int startEm;

        CraftJob(Bot bot) { super(bot); startEm = Util.count(mc.player, Items.EMERALD); }

        static int blockSlot(ClientPlayerEntity p) {
            for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isOf(Items.EMERALD_BLOCK)) return i;
            return -1;
        }

        static boolean canCraft(ClientPlayerEntity p) {
            int i = blockSlot(p);
            return i >= 0 && Util.roomFor(p, Items.EMERALD) >= 9 * p.getInventory().getStack(i).getCount();
        }

        private static int slotId(int idx) { return idx < 9 ? 36 + idx : idx; }

        private R fail(String why) {
            bot.say("crafting failed (" + why + ") - will retry later");
            bot.craftBackoff = System.currentTimeMillis() + 120_000;
            return R.FAILED;
        }

        @Override R tick() {
            if (wait > 0) { wait--; return R.RUNNING; }
            ClientPlayerEntity p = mc.player;
            if (mc.currentScreen != null || p.currentScreenHandler != p.playerScreenHandler) return fail("a menu is open");
            PlayerScreenHandler h = p.playerScreenHandler;
            int d = bot.cfg.clickDelayTicks;

            switch (phase) {
                case 0 -> {
                    for (int s = 1; s <= 4; s++) {
                        if (!h.getSlot(s).getStack().isEmpty()) {
                            mc.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.QUICK_MOVE, p);
                            wait = d;
                            return R.RUNNING;
                        }
                    }
                    if (!h.getCursorStack().isEmpty()) return fail("something is on your cursor");
                    phase = 1;
                }
                case 1 -> {
                    int i = blockSlot(p);
                    if (i < 0) return fail("no emerald blocks");
                    mc.interactionManager.clickSlot(h.syncId, slotId(i), 0, SlotActionType.PICKUP, p);
                    phase = 2;
                    wait = d;
                }
                case 2 -> {
                    mc.interactionManager.clickSlot(h.syncId, 1, 0, SlotActionType.PICKUP, p);
                    phase = 3;
                    wait = d;
                    tries = 0;
                }
                case 3 -> {
                    if (h.getSlot(0).getStack().isOf(Items.EMERALD)) phase = 4;
                    else if (++tries > 20) return fail("no crafting result");
                }
                case 4 -> {
                    mc.interactionManager.clickSlot(h.syncId, 0, 0, SlotActionType.QUICK_MOVE, p);
                    phase = 5;
                    wait = d + 4;
                }
                case 5 -> {
                    if (!h.getSlot(1).getStack().isEmpty()) {
                        mc.interactionManager.clickSlot(h.syncId, 1, 0, SlotActionType.QUICK_MOVE, p);
                        wait = d + 2;
                    }
                    phase = 6;
                }
                case 6 -> {
                    int gained = Util.count(p, Items.EMERALD) - startEm;
                    if (gained <= 0) return fail("no emeralds received");
                    bot.say("crafted " + gained + " emeralds from blocks");
                    return R.DONE;
                }
                default -> { }
            }
            return R.RUNNING;
        }
    }

    // ---------------------------------------------------------------- villager trading
    static final class TradeJob extends ScreenJob {
        private final VillagerEntity villager;
        private final Bot.VState state;
        private final int startGlass;
        private int idx = -1, emptyWaits, emptyOut, reselects;
        private boolean selected, traded, listed;
        private String outcome = "";

        TradeJob(Bot bot, VillagerEntity v) {
            super(bot);
            this.villager = v;
            this.state = bot.state(v);
            this.startGlass = Util.count(mc.player, Items.GLASS);
        }

        // Entity interaction only checks distance (not walls), so a generous reach lets the bot trade through glass/pods.
        @Override Vec3d target() { return new Vec3d(villager.getX(), villager.getY() + villager.getHeight() * 0.5, villager.getZ()); }
        private double reachDist = 2.6;   // start close like a real player; fall back to 3.8 if blocked
        @Override double reach() { return reachDist; }
        @Override boolean relax() {
            if (reachDist >= 3.8) return false;
            reachDist = 3.8;
            bot.log("can't get closer - trying from here");
            return true;
        }
        @Override void face() { Util.lookAt(mc.player, target()); }

        /** Same two-step interaction the vanilla client does on right-click (interact-at, then interact). */
        @Override void open() {
            ClientPlayerEntity p = mc.player;
            Vec3d hit = new Vec3d(villager.getX(), villager.getY() + villager.getHeight() * 0.6, villager.getZ());
            double dist = new Vec3d(p.getX(), p.getEyeY(), p.getZ()).distanceTo(hit);
            bot.log(String.format("distance %.1f, sneaking %b, asleep %b, baby %b, holding %s, data %s", dist,
                    p.isSneaking(), villager.isSleeping(), villager.isBaby(),
                    p.getMainHandStack().getName().getString(), villager.getVillagerData()));
            var r1 = mc.interactionManager.interactEntityAtLocation(p, villager, new EntityHitResult(villager, hit), Hand.MAIN_HAND);
            var r2 = r1.isAccepted() ? r1 : mc.interactionManager.interactEntity(p, villager, Hand.MAIN_HAND);
            bot.log("interact results: " + r1 + " / " + r2);
        }
        @Override boolean screenOpen() { return mc.player.currentScreenHandler instanceof MerchantScreenHandler; }

        private void listOffers(TradeOfferList offers) {
            StringBuilder sb = new StringBuilder("offers: ");
            for (int i = 0; i < Math.min(offers.size(), 8); i++) {
                TradeOffer t = offers.get(i);
                ItemStack in = t.getDisplayedFirstBuyItem(), out = t.getSellItem();
                sb.append(in.getCount()).append("x ").append(in.getName().getString())
                  .append(" -> ").append(out.getCount()).append("x ").append(out.getName().getString())
                  .append(t.isDisabled() ? " (sold out)" : "").append("; ");
            }
            bot.log(sb.toString());
        }

        @Override int work() {
            ClientPlayerEntity p = mc.player;
            MerchantScreenHandler h = (MerchantScreenHandler) p.currentScreenHandler;
            TradeOfferList offers = h.getRecipes();
            if (offers.isEmpty()) {                      // offers arrive a moment after the window opens
                if (++emptyWaits > 20) { outcome = "NO_TRADE"; bot.log("this villager has no trades"); return 1; }
                return 0;
            }
            if (!listed) { listed = true; listOffers(offers); }
            if (idx < 0) {
                for (int i = 0; i < offers.size(); i++) {
                    TradeOffer o = offers.get(i);
                    if (o.getSellItem().isOf(Items.GLASS) && o.getDisplayedFirstBuyItem().isOf(Items.EMERALD)
                            && o.getDisplayedSecondBuyItem().isEmpty()) { idx = i; break; }
                }
                if (idx < 0) { outcome = "NO_TRADE"; bot.log("no emerald -> glass trade here (skipping for 6 hours)"); return 1; }
            }
            TradeOffer o = offers.get(idx);
            if (o.isDisabled()) { outcome = "SOLD_OUT"; return 1; }
            if (Util.count(p, Items.EMERALD) < o.getDisplayedFirstBuyItem().getCount()) { outcome = "NEED_EMERALDS"; return 1; }
            if (Util.roomFor(p, Items.GLASS) < o.getSellItem().getCount()) { outcome = "FULL"; return 1; }

            if (!selected) {
                h.setRecipeIndex(idx);
                h.switchTo(idx);
                mc.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(idx));
                selected = true;
                emptyOut = 0;
                return 0;
            }
            if (h.getSlot(2).getStack().isEmpty()) {     // no result in the output slot
                if (++emptyOut > 10) {
                    emptyOut = 0;
                    if (traded) { outcome = "SOLD_OUT"; return 1; }   // we bought, and now nothing is left to buy
                    selected = false;
                    if (++reselects > 3) { failReason = "trade result never appeared"; return -1; }
                    bot.log("result slot empty - selecting the trade again (" + reselects + ")");
                }
                return 0;
            }
            // Shift-click on the result buys repeatedly until stock, emeralds or space run out.
            mc.interactionManager.clickSlot(h.syncId, 2, 0, SlotActionType.QUICK_MOVE, p);
            traded = true;
            emptyOut = 0;
            return 0;
        }

        @Override void onFinish(boolean ok) {
            long now = System.currentTimeMillis();
            int gained = Math.max(0, Util.count(mc.player, Items.GLASS) - startGlass);
            bot.totalGlass += gained;
            bot.visits++;
            if (gained > 0) bot.say("bought " + gained + " glass (total " + bot.totalGlass + ")");
            if (!ok) {
                state.fails++;
                boolean unreachable = failReason.contains("route");
                state.next = now + (unreachable ? 120_000L : Math.min(30 * 60_000L, 30_000L << Math.min(state.fails, 6)));
                bot.say("skipped a villager: " + failReason);
                return;
            }
            state.fails = 0;
            switch (outcome) {
                case "SOLD_OUT" -> { state.next = now + (traded ? bot.cfg.restockMinutes * 60_000L : 60_000L); state.interrupted = false; }
                case "NO_TRADE" -> { state.next = now + 6 * 60 * 60_000L; state.interrupted = false; }
                default -> { state.next = now; state.interrupted = true; }   // NEED_EMERALDS / FULL: come back first
            }
            bot.log("villager done: " + outcome + ", bought " + gained);
        }
    }
}
