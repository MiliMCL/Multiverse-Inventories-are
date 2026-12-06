package org.mvplugins.multiverse.inventories;

import com.dumptruckman.minecraft.util.Logging;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.external.jakarta.inject.Inject;

/**
 * bStats 指标配置器。
 *
 * <p>Arbor-re（Folia 系）已禁用 CraftScheduler 的全部同步任务接口：bStats 的
 * {@code Metrics} 构造器内部会调用 {@code Bukkit.getScheduler().runTask(...)}，
 * 在本平台必然抛出 {@link UnsupportedOperationException}。因此这里不再初始化 bStats，
 * 直接留空并记录 finer 日志，避免无意义的严重异常堆栈。</p>
 *
 * <p>如果以后要恢复统计，需要替换为不依赖 Bukkit scheduler 的实现，例如等待核心提供
 * 基于全局 tick 调度器的 bStats 适配器。</p>
 */
@Service
final class BstatsMetricsConfigurator {

    /** bStats 上的插件 ID，保留以便将来恢复统计时使用。 */
    private static final int PLUGIN_ID = 7768;

    @Inject
    private BstatsMetricsConfigurator(MultiverseInventories plugin) {
        Logging.finer("bStats 统计已禁用：其 Metrics 构造器依赖 Arbor-re 不支持的 Bukkit 同步调度器（插件 ID %s）。",
                PLUGIN_ID);
    }
}
