package org.mvplugins.multiverse.inventories;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event.Result;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.plugin.Plugin;
import org.jvnet.hk2.annotations.Service;

/**
 * This is a simple patch that fixes a
 * <a href="https://github.com/Multiverse/Multiverse-Inventories/issues/161">reported item duping glitch</a>
 * , which allowed players to take items from creative to survival by exploiting a server bug.<br>
 * <br>
 * <b>The bug</b><br>
 * When the client sends a <a href="http://wiki.vg/Protocol#Creative_Inventory_Action">creative inventory packet</a>
 * at the right time between switching worlds, the packet is accepted while the player
 * is on a survival world. With proper timing this allowed the player to take items
 * from creative to survival, or with modded clients, gain any item.<br>
 * <br>
 * <b>The fix</b><br>
 * When the player is changing worlds, put the creative inventory packet on a 5-tick cooldown.
 * This is done by cancelling the Bukkit InventoryCreativeEvent.<br>
 * <br>
 * <b>Usage</b><br>
 * Create an instance of this Class in onEnable() of the plugin. In onDisable, disable the
 * patch again. Use {@link #enable(Plugin)} and {@link #disable()} for that.
 *
 * @author Irmo van den Berge (bergerkiller)
 * @version 1.0
 */
final class InventoriesDupingPatch {

    private static final int SLOT_TIMEOUT = 5;

    static InventoriesDupingPatch enableDupingPatch(Plugin plugin) {
        InventoriesDupingPatch patch = new InventoriesDupingPatch();
        patch.enable(plugin);
        return patch;
    }

    /** 当前自续期任务句柄，用于禁用时取消。 */
    private ScheduledTask updateTimeoutsTask;

    /** 冷却表由区域线程的事件写入、全局 tick 计时任务读写，必须使用并发容器。 */
    private final Map<UUID, Integer> timeouts = new ConcurrentHashMap<>();

    /** 是否已禁用，防止计时任务在取消边缘再次自续期。 */
    private volatile boolean disabled;

    private final Listener listener = new Listener() {
        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerJoin(PlayerJoinEvent event) {
            timeouts.remove(event.getPlayer().getUniqueId());
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerQuit(PlayerQuitEvent event) {
            timeouts.remove(event.getPlayer().getUniqueId());
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerWorldChange(PlayerChangedWorldEvent event) {
            if (!disabled) { // Only when enabled
                timeouts.put(event.getPlayer().getUniqueId(), SLOT_TIMEOUT);
            }
        }

        @EventHandler(priority = EventPriority.LOWEST)
        public void onCreativeSlotChange(InventoryCreativeEvent event) {
            if (timeouts.isEmpty()) {
                return; // Saves performance for most common case
            }
            InventoryHolder holder = event.getInventory().getHolder();
            if (holder instanceof Player player && timeouts.containsKey(player.getUniqueId())) {
                event.setResult(Result.DENY);
            }
        }
    };

    /**
     * Enables this patch, registering listeners and tasks using the plugin specified
     *
     * @param plugin to enable with
     */
    public void enable(Plugin plugin) {
        Bukkit.getPluginManager().registerEvents(this.listener, plugin);
        // CraftScheduler.runTaskTimer 在 Arbor-re 上无条件抛异常，改用全局区域调度器自续期。
        this.scheduleUpdateTimeouts(plugin);
    }

    /**
     * 在全局 tick 线程上安排一次冷却递减，完成后自行续期，等价原 runTaskTimer 每 1 tick 的周期。
     *
     * @param plugin 所属插件
     */
    private void scheduleUpdateTimeouts(Plugin plugin) {
        this.updateTimeoutsTask = Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> {
            this.updateTimeoutsTask = null;
            if (this.disabled) {
                return;
            }
            new UpdateTimeoutsTask().run();
            this.scheduleUpdateTimeouts(plugin);
        }, 1L);
    }

    /**
     * Disables this patch, cancelling any registered listeners and tasks
     */
    public void disable() {
        this.disabled = true;
        ScheduledTask task = this.updateTimeoutsTask;
        if (task != null) {
            task.cancel();
            this.updateTimeoutsTask = null;
        }
        this.timeouts.clear();
    }

    private final class UpdateTimeoutsTask implements Runnable {
        @Override
        public void run() {
            if (timeouts.isEmpty()) {
                return; // Saves performance for most common case
            }
            Iterator<Map.Entry<UUID, Integer>> iter = timeouts.entrySet().iterator();
            while (iter.hasNext()) {
                Map.Entry<UUID, Integer> e = iter.next();
                int value = e.getValue() - 1;
                if (value > 0) {
                    e.setValue(value);
                } else {
                    iter.remove();
                }
            }
        }
    }
}
