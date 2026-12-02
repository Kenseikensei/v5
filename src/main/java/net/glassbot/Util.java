package net.glassbot;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

final class Util {
    private Util() {}

    static int count(ClientPlayerEntity p, Item item) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isOf(item)) n += s.getCount();
        }
        return n;
    }

    static int freeSlots(ClientPlayerEntity p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isEmpty()) n++;
        return n;
    }

    /** How many more of this item fit in the main inventory + hotbar. */
    static int roomFor(ClientPlayerEntity p, Item item) {
        int room = freeSlots(p) * item.getMaxCount();
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isOf(item)) room += s.getMaxCount() - s.getCount();
        }
        return room;
    }

    /** Snap the camera onto a point (what a real player does before clicking something). */
    static void lookAt(ClientPlayerEntity p, Vec3d t) {
        double dx = t.x - p.getX(), dy = t.y - p.getEyeY(), dz = t.z - p.getZ();
        double flat = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f);
        p.setPitch((float) -(MathHelper.atan2(dy, flat) * 180.0 / Math.PI));
    }
}
