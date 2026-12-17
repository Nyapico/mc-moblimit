package net.domcraft.moblimit;

import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Tameable;

/** Display, armor stand and players never implement Mob. */
public final class MobPolicy {
    private MobPolicy() {}
    public static boolean protectedMob(Entity entity) {
        return entity instanceof Mob && (entity.getCustomName() != null
            || entity instanceof AbstractVillager
            || entity instanceof Tameable tameable && tameable.isTamed());
    }
    public static boolean counted(Entity entity) {
        return entity instanceof Mob && !protectedMob(entity);
    }
}
