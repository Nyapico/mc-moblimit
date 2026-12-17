package net.domcraft.moblimit;

import org.bukkit.configuration.file.FileConfiguration;
import java.util.Set;

public record Settings(boolean enabled, boolean dryRun, Set<String> worlds, int limit,
                       int interval, int chunksPerTick, int removalsPerTick, long budgetNanos,
                       int maxPending, int warningThreshold, long warningSustained,
                       long warningCooldown, long noticeCooldown) {
    public static Settings read(FileConfiguration c) {
        Set<String> worlds = Set.copyOf(c.getStringList("worlds"));
        if (worlds.isEmpty() || worlds.stream().anyMatch(String::isBlank))
            throw new IllegalArgumentException("worlds must not be empty");
        double budget = c.getDouble("work-budget-millis", 2);
        if (!Double.isFinite(budget) || budget < .1 || budget > 20)
            throw new IllegalArgumentException("work-budget-millis must be 0.1..20");
        return new Settings(c.getBoolean("enabled", true), c.getBoolean("dry-run", false), worlds,
            positive(c,"limit",100,10000), positive(c,"check-interval-ticks",100,1200),
            positive(c,"max-chunks-per-tick",8,100), positive(c,"max-removals-per-tick",10,100),
            (long)(budget*1_000_000), positive(c,"archive.max-pending",20,100),
            positive(c,"protected-warning.threshold",100,10000),
            1000L*positive(c,"protected-warning.sustained-seconds",60,86400),
            1000L*positive(c,"protected-warning.cooldown-seconds",600,86400),
            1000L*positive(c,"player-notice-cooldown-seconds",30,86400));
    }
    private static int positive(FileConfiguration c,String key,int fallback,int max) {
        int v=c.getInt(key,fallback);
        if(v<1 || v>max) throw new IllegalArgumentException(key+" must be 1.."+max);
        return v;
    }
}
