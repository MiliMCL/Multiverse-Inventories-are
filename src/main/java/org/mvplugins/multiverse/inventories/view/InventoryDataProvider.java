package org.mvplugins.multiverse.inventories.view;

import com.dumptruckman.minecraft.util.Logging;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.ApiStatus;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.core.utils.Schedulers;
import org.mvplugins.multiverse.external.jakarta.inject.Inject;
import org.mvplugins.multiverse.external.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.external.jetbrains.annotations.Nullable;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.handleshare.SingleShareReader;
import org.mvplugins.multiverse.inventories.handleshare.SingleShareWriter;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainer;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStoreProvider;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Provides methods for asynchronously loading player inventory data.
 * This class encapsulates the business logic for fetching inventory, armor, and off-hand contents.
 *
 * @since 5.2
 */
@ApiStatus.Experimental
@ApiStatus.AvailableSince("5.2")
@Service
public final class InventoryDataProvider {

    private final ProfileDataSource profileDataSource;
    private final ProfileContainerStoreProvider profileContainerStoreProvider;
    private final MultiverseInventories inventories;
    private final InventoriesConfig inventoriesConfig;

    @Inject
    InventoryDataProvider(
            @NotNull ProfileDataSource profileDataSource,
            @NotNull ProfileContainerStoreProvider profileContainerStoreProvider,
            @NotNull MultiverseInventories inventories,
            @NotNull InventoriesConfig inventoriesConfig
    ) {
        this.profileDataSource = profileDataSource;
        this.profileContainerStoreProvider = profileContainerStoreProvider;
        this.inventories = inventories;
        this.inventoriesConfig = inventoriesConfig;
    }

    /**
     * Asynchronously loads a player's inventory data.
     * If the player is online AND in the specified world, it attempts to get their live inventory.
     * Otherwise (offline or online in a different world), it loads from Multiverse-Inventories' stored profiles.
     *
     * @param targetPlayer The OfflinePlayer whose inventory data to load.
     * @param worldName The name of the world to load the inventory from (either live or stored).
     * @return A CompletableFuture that will complete with PlayerInventoryData or an exception.
     *
     * @since 5.2
     */
    @ApiStatus.AvailableSince("5.2")
    public CompletableFuture<PlayerInventoryData> loadPlayerInventoryData(
            @NotNull OfflinePlayer targetPlayer,
            @NotNull String worldName
    ) {
        // If the player is online, prioritize getting their live inventory
        if (!targetPlayer.isOnline()) {
            return loadInventoryDataFromProfileStorage(targetPlayer, worldName);
        }

        Player onlineTarget = targetPlayer.getPlayer();
        if (onlineTarget == null) {
            Logging.warning("Player " + targetPlayer.getName() + " is online but getPlayer() returned null. Falling back to stored data.");
            return loadInventoryDataFromProfileStorage(targetPlayer, worldName);
        }

        // 实时背包、血量、位置等属于实体状态，命令线程（全局 tick）不能直接读取。
        // 先切到目标玩家的实体线程再决定取实时数据还是回退到档案数据。
        CompletableFuture<PlayerInventoryData> result = new CompletableFuture<>();
        boolean scheduled = Schedulers.onEntity(onlineTarget, () -> {
            try {
                if (!onlineTarget.isOnline()) {
                    loadStoredData(targetPlayer, worldName, result);
                    return;
                }
                if (onlineTarget.getWorld().getName().equalsIgnoreCase(worldName)) {
                    loadInventoryDataFromPlayer(onlineTarget, worldName)
                            .whenComplete((data, error) -> completeResult(result, data, error));
                    return;
                }
                Logging.fine("Player " + targetPlayer.getName() + " is online but in world "
                        + onlineTarget.getWorld().getName() + ". Loading stored data for " + worldName + ".");
                loadStoredData(targetPlayer, worldName, result);
            } catch (Throwable throwable) {
                result.completeExceptionally(throwable);
            }
        });
        if (!scheduled) {
            // 玩家实体已失效，按离线回退到档案数据
            return loadInventoryDataFromProfileStorage(targetPlayer, worldName);
        }
        return result;
    }

    /**
     * 以异步方式把档案数据载入给定结果 future，避免在实体线程上阻塞等待文件 IO。
     *
     * @param targetPlayer 目标玩家
     * @param worldName    世界名
     * @param result       承载结果的 future
     */
    private void loadStoredData(
            OfflinePlayer targetPlayer,
            String worldName,
            CompletableFuture<PlayerInventoryData> result
    ) {
        loadInventoryDataFromProfileStorage(targetPlayer, worldName)
                .whenComplete((data, error) -> completeResult(result, data, error));
    }

    /**
     * 用异步结果完成给定的 future。
     *
     * @param result 目标 future
     * @param data   成功时的数据
     * @param error  失败原因
     * @param <T>    数据类型
     */
    private static <T> void completeResult(CompletableFuture<T> result, T data, Throwable error) {
        if (error != null) {
            result.completeExceptionally(error);
        } else {
            result.complete(data);
        }
    }

    private CompletableFuture<PlayerInventoryData> loadInventoryDataFromPlayer(
            @NotNull Player onlineTarget,
            @NotNull String worldName
    ) {
        // Get the actual ProfileType for the online player
        ProfileType profileType = ProfileTypes.forPlayer(onlineTarget);
        // Return immediately with live data
        return CompletableFuture.completedFuture(new PlayerInventoryData(
                onlineTarget.getInventory().getContents(),
                onlineTarget.getInventory().getArmorContents(),
                onlineTarget.getInventory().getItemInOffHand(),
                InventoryStatus.LIVE_INVENTORY,
                profileType,
                onlineTarget.getHealth(),
                onlineTarget.getMaxHealth(), //todo: Use attributes instead of this deprecated method
                onlineTarget.getLevel(),
                onlineTarget.getExp(),
                onlineTarget.getFoodLevel(),
                onlineTarget.getSaturation(),
                String.format("%s (%.1f, %.1f, %.1f)",
                        onlineTarget.getWorld().getName(),
                        onlineTarget.getLocation().getX(),
                        onlineTarget.getLocation().getY(),
                        onlineTarget.getLocation().getZ())
        ));
    }

    private CompletableFuture<PlayerInventoryData> loadInventoryDataFromProfileStorage(
            @NotNull OfflinePlayer targetPlayer,
            @NotNull String worldName
    ) {
        return CompletableFuture.supplyAsync(() -> {
            ProfileContainer container = profileContainerStoreProvider.getStore(ContainerType.WORLD)
                    .getContainer(worldName);
            if (container == null) {
                throw new IllegalStateException("Could not load profile container for world: " + worldName);
            }

            PlayerProfile tempProfile = loadMVInvPlayerProfile(container, targetPlayer);
            if (tempProfile == null) {
                throw new IllegalStateException(InventoryStatus.NO_DATA_FOUND.getFormattedMessage(targetPlayer.getName(), worldName));
            }
            ProfileType profileTypeToUse = tempProfile.getProfileType();
            try {
                ItemStack[] contents = SingleShareReader.of(inventories, targetPlayer, worldName, profileTypeToUse, Sharables.INVENTORY).read().join();
                ItemStack[] armor = SingleShareReader.of(inventories, targetPlayer, worldName, profileTypeToUse, Sharables.ARMOR).read().join();
                ItemStack offHand = SingleShareReader.of(inventories, targetPlayer, worldName, profileTypeToUse, Sharables.OFF_HAND).read().join();

                // Non-inventory data
                Double storedHealth = getSharableValue(Sharables.HEALTH, targetPlayer, worldName, profileTypeToUse);
                Double storedMaxHealth = getSharableValue(Sharables.MAX_HEALTH, targetPlayer, worldName, profileTypeToUse);
                Integer storedLevel = getSharableValue(Sharables.LEVEL, targetPlayer, worldName, profileTypeToUse);
                Float storedExp = getSharableValue(Sharables.EXPERIENCE, targetPlayer, worldName, profileTypeToUse);
                Integer storedFoodLevel = getSharableValue(Sharables.FOOD_LEVEL, targetPlayer, worldName, profileTypeToUse);
                Float storedSaturationLevel = getSharableValue(Sharables.SATURATION, targetPlayer, worldName, profileTypeToUse);
                String storedLastLocation;

                // Check if LAST_LOCATION is enabled in config
                if (!inventoriesConfig.getActiveOptionalShares().contains(Sharables.LAST_LOCATION)) {
                    storedLastLocation = ChatColor.RED + "Disabled in Config";
                } else { // if the location is null or the world is null
                    Location storedLocationObject = SingleShareReader.of(inventories, targetPlayer, worldName, profileTypeToUse, Sharables.LAST_LOCATION).read().join();
                    if (storedLocationObject == null || storedLocationObject.getWorld() == null) {
                        storedLastLocation = "N/A (No Location Data)";
                    } else { // if the location is valid, print the coordinates and the world
                        storedLastLocation = String.format("%s (%.1f, %.1f, %.1f)",
                                storedLocationObject.getWorld().getName(),
                                storedLocationObject.getX(),
                                storedLocationObject.getY(),
                                storedLocationObject.getZ());
                    }
                }

                return new PlayerInventoryData(
                        contents,
                        armor,
                        offHand,
                        InventoryStatus.STORED_INVENTORY,
                        profileTypeToUse,
                        storedHealth,
                        storedMaxHealth,
                        storedLevel,
                        storedExp,
                        storedFoodLevel,
                        storedSaturationLevel,
                        storedLastLocation
                );
            } catch (CompletionException e) {
                // Unwrap CompletionException to get the actual cause
                throw new IllegalStateException("Error loading inventory data: " + e.getCause().getMessage(), e.getCause());
            }
        });
    }

    @Nullable
    private PlayerProfile loadMVInvPlayerProfile(ProfileContainer container, OfflinePlayer targetPlayer) {
        PlayerProfile survivalProfile = container.getPlayerProfileNow(ProfileTypes.SURVIVAL, targetPlayer);
        if (survivalProfile != null) {
            return survivalProfile;
        }
        for (ProfileType type : ProfileTypes.getTypes()) {
            if (type.equals(ProfileTypes.SURVIVAL)) continue;
            PlayerProfile profile = container.getPlayerProfileNow(type, targetPlayer);
            if (profile != null) {
                return profile;
            }
        }
        return null;
    }

    /**
     * Helper method to safely read a sharable value, returning a default if disabled or not found.
     * @param sharable The Sharable to read.
     * @param targetPlayer The OfflinePlayer.
     * @param worldName The world name.
     * @param profileType The profile type.
     * @param <T> The type of the sharable value.
     * @return The sharable value or the default value.
     */
    private <T> T getSharableValue(@NotNull Sharable<T> sharable,
                                            @NotNull OfflinePlayer targetPlayer,
                                            @NotNull String worldName,
                                            @NotNull ProfileType profileType) {
        try {
            T value = SingleShareReader.of(inventories, targetPlayer, worldName, profileType, sharable).read().join();
            return value;
        } catch (CompletionException e) {
            Logging.warning("Failed to read sharable '" + sharable.getNames()[0] + "' for player " + targetPlayer.getName() + " in world " + worldName + ": " + e.getCause().getMessage());
            return null;
        }
    }

    /**
     * Asynchronously saves a player's inventory data to their Multiverse-Inventories profile.
     * If the player is online and in the target world, their live inventory is also updated.
     *
     * @param targetPlayer The OfflinePlayer whose inventory data to save.
     * @param worldName The name of the world the inventory belongs to.
     * @param profileType The ProfileType (e.g., SURVIVAL) associated with this inventory data.
     * @param newContents The new main inventory contents (slots 0-35).
     * @param newArmor The new armor contents (helmet, chestplate, leggings, boots).
     * @param newOffHand The new off-hand item.
     * @return A CompletableFuture that completes when saving is done, or an exception occurs.
     *
     * @since 5.2
     */
    @ApiStatus.AvailableSince("5.2")
    public CompletableFuture<Void> savePlayerInventoryData(
            @NotNull OfflinePlayer targetPlayer,
            @NotNull String worldName,
            @NotNull ProfileType profileType,
            @NotNull ItemStack[] newContents,
            @NotNull ItemStack[] newArmor,
            @Nullable ItemStack newOffHand
    ) {
        // Save the updated inventory, armor, and off-hand contents asynchronously
        CompletableFuture<Void> saveFuture = writeInventoryDataToProfile(
                targetPlayer,
                worldName,
                profileType,
                newContents,
                newArmor,
                newOffHand
        );

        return saveFuture.thenRun(() -> {
            Logging.info("Inventory for player " + targetPlayer.getName() + " in world " + worldName + " has been modified and saved.");
            updateOnlinePlayerInventoryData(targetPlayer, worldName, newContents, newArmor, newOffHand);
        }).exceptionally(throwable -> {
            Logging.severe("Failed to save inventory for " + targetPlayer.getName() + " in world " + worldName + ": " + throwable.getMessage());
            throwable.printStackTrace();
            return null;
        });
    }

    private void updateOnlinePlayerInventoryData(
            OfflinePlayer targetPlayer,
            String worldName,
            @NotNull ItemStack[] newContents,
            @NotNull ItemStack[] newArmor,
            ItemStack newOffHand
    ) {
        Player onlinePlayer = targetPlayer.getPlayer();
        if (onlinePlayer == null) {
            // 离线玩家：标记为登录时重新加载背包
            markLoadOnLogin(targetPlayer);
            return;
        }

        // 文件 IO 回调可能位于异步线程，实体的 isOnline/getWorld/背包读写必须回到该玩家的实体线程；
        // 否则会触碰区域线程校验或读到过期状态。
        Schedulers.onEntity(onlinePlayer, () -> {
            if (!onlinePlayer.isOnline()) {
                markLoadOnLogin(targetPlayer);
                return;
            }

            // Check if the online player is in the world whose inventory was modified
            // This is important to avoid overwriting their current inventory if they are in a different world
            if (!onlinePlayer.getWorld().getName().equalsIgnoreCase(worldName)) {
                Logging.info("Player " + onlinePlayer.getName() + " is online but in a different world (" + onlinePlayer.getWorld().getName() + "), not updating live inventory.");
                return;
            }

            onlinePlayer.getInventory().setContents(newContents);
            onlinePlayer.getInventory().setArmorContents(newArmor);
            onlinePlayer.getInventory().setItemInOffHand(newOffHand);
            onlinePlayer.updateInventory(); // Ensure client sees changes
            Logging.info("Updated live inventory for online player " + onlinePlayer.getName() + " in world " + worldName);
        });
    }

    /**
     * 标记目标玩家登录时重新加载背包数据。
     *
     * @param targetPlayer 目标玩家
     */
    private void markLoadOnLogin(OfflinePlayer targetPlayer) {
        // force apply inv data on join
        profileDataSource.getGlobalProfile(GlobalProfileKey.of(targetPlayer))
                .thenAccept(globalProfile -> globalProfile.setLoadOnLogin(true));
    }

    private CompletableFuture<Void> writeInventoryDataToProfile(
            @NotNull OfflinePlayer targetPlayer,
            @NotNull String worldName,
            @NotNull ProfileType profileType,
            @NotNull ItemStack[] newContents,
            @NotNull ItemStack[] newArmor,
            @Nullable ItemStack newOffHand
    ) {
        // Save the updated inventory, armor, and off-hand contents asynchronously
        return CompletableFuture.allOf(
                SingleShareWriter.of(inventories, targetPlayer, worldName, profileType, Sharables.INVENTORY)
                        .write(newContents, true) // true to update if player is online
                        .thenRun(() -> Logging.fine("Saved inventory for " + targetPlayer.getName() + " in " + worldName)),
                SingleShareWriter.of(inventories, targetPlayer, worldName, profileType, Sharables.ARMOR)
                        .write(newArmor, true)
                        .thenRun(() -> Logging.fine("Saved armor for " + targetPlayer.getName() + " in " + worldName)),
                SingleShareWriter.of(inventories, targetPlayer, worldName, profileType, Sharables.OFF_HAND)
                        .write(newOffHand, true)
                        .thenRun(() -> Logging.fine("Saved off-hand for " + targetPlayer.getName() + " in " + worldName))
        );
    }
}
