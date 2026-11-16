package dev.nac.mending;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.event.entity.VillagerAcquireTradeEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.*;
import org.bukkit.persistence.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.ChatColor;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public final class NaCMending extends JavaPlugin implements Listener, CommandExecutor {
    private NamespacedKey managedKey, ownerKey, lastTalkKey;
    private final Map<UUID, Record> records = new HashMap<>();
    private final Map<UUID, Long> nextAttempt = new HashMap<>();
    private BukkitTask ticker;
    private boolean customSpawn = false;
    private int ticksSinceSave = 0;
    private record Record(UUID owner, long lastTalk) {}

    @Override public void onEnable() {
        saveDefaultConfig();
        managedKey = new NamespacedKey(this, "managed");
        ownerKey = new NamespacedKey(this, "owner");
        lastTalkKey = new NamespacedKey(this, "last_talk");
        loadRecords();
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("nacmending")).setExecutor(this);
        for (World world : Bukkit.getWorlds()) for (WanderingTrader trader : world.getEntitiesByClass(WanderingTrader.class)) prepareTrader(trader);
        for (Player player : Bukkit.getOnlinePlayers()) schedulePlayer(player);
        ticker = Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L * 10, 20L * 30);
        getLogger().info("NaCMending enabled. Natural trader control=" + getConfig().getBoolean("replace-natural-wandering-traders"));
    }

    @Override public void onDisable() {
        if (ticker != null) ticker.cancel();
        saveRecords();
    }

    private long interval() { return Math.max(1, getConfig().getLong("spawn-interval-minutes", 60)) * 60_000L; }
    private long timeout() { return Math.max(1, getConfig().getLong("inactivity-minutes", 180)) * 60_000L; }
    private long now() { return System.currentTimeMillis(); }
    private void schedulePlayer(Player player) { nextAttempt.putIfAbsent(player.getUniqueId(), now() + interval()); }

    @EventHandler public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) { schedulePlayer(e.getPlayer()); }
    @EventHandler public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) { nextAttempt.remove(e.getPlayer().getUniqueId()); }

    private void tick() {
        long time = now();
        // Records are persisted even when entities/chunks are unloaded. Expired records stop consuming slots.
        records.entrySet().removeIf(entry -> time - entry.getValue().lastTalk() >= timeout());
        for (World world : Bukkit.getWorlds()) {
            for (WanderingTrader trader : world.getEntitiesByClass(WanderingTrader.class)) {
                if (isManaged(trader)) {
                    Long last = trader.getPersistentDataContainer().get(lastTalkKey, PersistentDataType.LONG);
                    if (last != null && time - last >= timeout()) { records.remove(trader.getUniqueId()); trader.remove(); }
                }
            }
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            schedulePlayer(player);
            long due = nextAttempt.get(player.getUniqueId());
            if (time < due) continue;
            nextAttempt.put(player.getUniqueId(), time + interval());
            if (player.getWorld().getEnvironment() != World.Environment.NORMAL || player.getGameMode() == GameMode.SPECTATOR) continue;
            if (activeCount(player.getUniqueId()) >= Math.max(1, getConfig().getInt("max-active-per-player", 1))) continue;
            spawnNear(player);
        }
        if (++ticksSinceSave >= 10) { saveRecords(); ticksSinceSave = 0; }
    }

    private int activeCount(UUID owner) {
        int count = 0;
        for (Record record : records.values()) if (record.owner().equals(owner)) count++;
        return count;
    }

    private boolean spawnNear(Player player) {
        World world = player.getWorld();
        int min = Math.max(8, getConfig().getInt("spawn-min-distance", 24));
        int max = Math.max(min, getConfig().getInt("spawn-max-distance", 48));
        int attempts = Math.max(1, getConfig().getInt("spawn-location-attempts", 30));
        for (int i = 0; i < attempts; i++) {
            double theta = ThreadLocalRandom.current().nextDouble(Math.PI * 2);
            double radius = Math.sqrt(ThreadLocalRandom.current().nextDouble(min * min, max * max + 1.0));
            int x = player.getLocation().getBlockX() + (int) Math.round(Math.cos(theta) * radius);
            int z = player.getLocation().getBlockZ() + (int) Math.round(Math.sin(theta) * radius);
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue; // Never generate chunks for spawns.
            Block ground = world.getHighestBlockAt(x, z);
            Location location = ground.getLocation().add(0.5, 1.0, 0.5);
            if (!ground.getType().isSolid() || ground.isLiquid() || location.getBlock().getType().isSolid()
                || location.clone().add(0, 1, 0).getBlock().getType().isSolid()) continue;
            if (location.getBlockY() < world.getMinHeight() + 1 || location.getBlockY() > world.getMaxHeight() - 3) continue;
            if (location.distanceSquared(player.getLocation()) < min * min || location.distanceSquared(player.getLocation()) > (max + 2) * (max + 2)) continue;
            try {
                customSpawn = true;
                WanderingTrader trader = world.spawn(location, WanderingTrader.class);
                markManaged(trader, player.getUniqueId());
                prepareTrader(trader);
                announce(trader.getLocation());
                return true;
            } catch (RuntimeException ex) {
                getLogger().warning("Could not spawn trader: " + ex.getMessage());
            } finally { customSpawn = false; }
        }
        return false;
    }

    private void announce(Location location) {
        int radius = Math.max(1, getConfig().getInt("announcement-radius-blocks", 64));
        String message = ChatColor.translateAlternateColorCodes('&', getConfig().getString("announcement", "&6[Merchant] &eA Wandering Trader has appeared nearby!"));
        for (Player player : location.getWorld().getPlayers()) if (player.getLocation().distanceSquared(location) <= radius * radius) player.sendMessage(message);
    }

    private boolean isManaged(WanderingTrader trader) { return trader.getPersistentDataContainer().has(managedKey, PersistentDataType.BYTE); }
    private void markManaged(WanderingTrader trader, UUID owner) {
        long timestamp = now();
        PersistentDataContainer data = trader.getPersistentDataContainer();
        data.set(managedKey, PersistentDataType.BYTE, (byte) 1);
        data.set(ownerKey, PersistentDataType.STRING, owner.toString());
        data.set(lastTalkKey, PersistentDataType.LONG, timestamp);
        records.put(trader.getUniqueId(), new Record(owner, timestamp));
    }

    private void prepareTrader(WanderingTrader trader) {
        if (isManaged(trader)) {
            Long last = trader.getPersistentDataContainer().get(lastTalkKey, PersistentDataType.LONG);
            if (last != null && now() - last >= timeout()) { records.remove(trader.getUniqueId()); trader.remove(); return; }
            String owner = trader.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
            if (owner != null && last != null) {
                try { records.put(trader.getUniqueId(), new Record(UUID.fromString(owner), last)); }
                catch (IllegalArgumentException ignored) { }
            }
            // Disable vanilla despawn for managed traders; inactivity timeout is authoritative.
            trader.setDespawnDelay(Integer.MAX_VALUE);
        }
        normalizeTraderTrades(trader);
    }

    private MerchantRecipe newMendingRecipe() {
        ItemStack enchanted = new ItemStack(Material.ENCHANTED_BOOK);
        EnchantmentStorageMeta meta = (EnchantmentStorageMeta) enchanted.getItemMeta();
        meta.addStoredEnchant(Enchantment.MENDING, 1, true);
        enchanted.setItemMeta(meta);
        MerchantRecipe recipe = new MerchantRecipe(enchanted, Math.max(1, getConfig().getInt("mending-stock", 3)));
        recipe.addIngredient(new ItemStack(Material.DIAMOND, Math.max(1, Math.min(64, getConfig().getInt("mending-diamonds", 3)))));
        recipe.addIngredient(new ItemStack(Material.BOOK, Math.max(1, Math.min(64, getConfig().getInt("mending-books", 1)))));
        recipe.setExperienceReward(false);
        recipe.setPriceMultiplier(0);
        recipe.setDemand(0);
        recipe.setSpecialPrice(0);
        return recipe;
    }

    private boolean hasMending(ItemStack item) {
        if (item == null || item.getType().isAir()) return false;
        if (item.containsEnchantment(Enchantment.MENDING)) return true;
        if (item.getItemMeta() instanceof EnchantmentStorageMeta meta) return meta.hasStoredEnchant(Enchantment.MENDING);
        return false;
    }

    private void stripMending(ItemStack item) {
        if (item == null) return;
        item.removeEnchantment(Enchantment.MENDING);
        if (item.getItemMeta() instanceof EnchantmentStorageMeta meta && meta.hasStoredEnchant(Enchantment.MENDING)) {
            meta.removeStoredEnchant(Enchantment.MENDING);
            item.setItemMeta(meta);
        }
    }

    private void normalizeTraderTrades(WanderingTrader trader) {
        List<MerchantRecipe> list = new ArrayList<>();
        MerchantRecipe existing = null;
        for (MerchantRecipe recipe : trader.getRecipes()) {
            if (!hasMending(recipe.getResult())) list.add(recipe);
            else if (existing == null && isOurRecipe(recipe)) existing = recipe;
        }
        MerchantRecipe offer = newMendingRecipe();
        if (existing != null) offer.setUses(Math.min(existing.getUses(), offer.getMaxUses()));
        list.add(offer);
        trader.setRecipes(list);
    }

    private boolean isOurRecipe(MerchantRecipe recipe) {
        List<ItemStack> ingredients = recipe.getIngredients();
        return ingredients.size() == 2 && ingredients.get(0).getType() == Material.DIAMOND
            && ingredients.get(1).getType() == Material.BOOK && hasMending(recipe.getResult());
    }

    private void removeLibrarianMending(Villager villager) {
        if (villager.getProfession() != Villager.Profession.LIBRARIAN) return;
        List<MerchantRecipe> list = new ArrayList<>();
        for (MerchantRecipe recipe : villager.getRecipes()) if (!hasMending(recipe.getResult())) list.add(recipe);
        if (list.size() != villager.getRecipes().size()) villager.setRecipes(list);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        if (event.getEntity() instanceof WanderingTrader && !customSpawn && getConfig().getBoolean("replace-natural-wandering-traders", true)
            && event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntitySpawn(EntitySpawnEvent event) {
        if (event.getEntity() instanceof WanderingTrader trader) Bukkit.getScheduler().runTask(this, () -> { if (trader.isValid()) prepareTrader(trader); });
        if (event.getEntity() instanceof Villager villager) Bukkit.getScheduler().runTask(this, () -> { if (villager.isValid()) removeLibrarianMending(villager); });
    }

    @EventHandler public void onChunkLoad(ChunkLoadEvent event) {
        Bukkit.getScheduler().runTask(this, () -> {
            for (Entity entity : event.getChunk().getEntities()) {
                if (entity instanceof WanderingTrader trader) prepareTrader(trader);
                else if (entity instanceof Villager villager) removeLibrarianMending(villager);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAcquireTrade(VillagerAcquireTradeEvent event) {
        if (event.getEntity() instanceof Villager villager
        && villager.getProfession() == Villager.Profession.LIBRARIAN
        && hasMending(event.getRecipe().getResult())) {
    event.setCancelled(true);
}
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMerchantOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player)) return;
        if (event.getInventory() instanceof MerchantInventory inventory) {
            Merchant merchant = inventory.getMerchant();
            if (merchant instanceof Villager villager) removeLibrarianMending(villager);
            if (merchant instanceof WanderingTrader trader) {
                prepareTrader(trader);
                touch(trader);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEntityEvent event) {
        if (event.getRightClicked() instanceof WanderingTrader trader && isManaged(trader)) touch(trader);
    }

    private void touch(WanderingTrader trader) {
        if (!isManaged(trader)) return;
        long time = now();
        trader.getPersistentDataContainer().set(lastTalkKey, PersistentDataType.LONG, time);
        String owner = trader.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
        if (owner != null) {
            try { records.put(trader.getUniqueId(), new Record(UUID.fromString(owner), time)); }
            catch (IllegalArgumentException ignored) { }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLoot(LootGenerateEvent event) {
        if (!getConfig().getBoolean("strip-mending-from-generated-loot", true)) return;
        for (ItemStack item : event.getLoot()) stripMending(item);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFish(PlayerFishEvent event) {
        if (event.getCaught() instanceof Item item) {
            ItemStack stack = item.getItemStack();
            if (hasMending(stack)) { stripMending(stack); item.setItemStack(stack); }
        }
    }

    @EventHandler public void onDeath(EntityDeathEvent event) {
        if (event.getEntity() instanceof WanderingTrader trader && isManaged(trader)) records.remove(trader.getUniqueId());
        for (ItemStack drop : event.getDrops()) stripMending(drop);
    }

    private void loadRecords() {
        records.clear();
        ConfigurationSection section = getConfig().getConfigurationSection("active-traders");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                UUID id = UUID.fromString(key);
                UUID owner = UUID.fromString(section.getString(key + ".owner", ""));
                long last = section.getLong(key + ".last-talk", 0L);
                if (last > 0 && now() - last < timeout()) records.put(id, new Record(owner, last));
            } catch (IllegalArgumentException ignored) { }
        }
    }

    private void saveRecords() {
        getConfig().set("active-traders", null);
        for (Map.Entry<UUID, Record> entry : records.entrySet()) {
            String key = "active-traders." + entry.getKey();
            getConfig().set(key + ".owner", entry.getValue().owner().toString());
            getConfig().set(key + ".last-talk", entry.getValue().lastTalk());
        }
        saveConfig();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            sender.sendMessage("§6NaCMending§7: " + records.size() + " active custom traders; interval " + getConfig().getLong("spawn-interval-minutes") + "m.");
            return true;
        }
        if (args[0].equalsIgnoreCase("reload")) {
            saveRecords(); reloadConfig(); loadRecords(); sender.sendMessage("§aNaCMending reloaded."); return true;
        }
        if (args[0].equalsIgnoreCase("spawn")) {
            if (!(sender instanceof Player player)) { sender.sendMessage("Only a player can use /nacmending spawn."); return true; }
            if (player.getWorld().getEnvironment() != World.Environment.NORMAL) { sender.sendMessage("§cOnly in the Overworld."); return true; }
            sender.sendMessage(spawnNear(player) ? "§aTrader spawned." : "§cNo safe loaded spawn location found."); return true;
        }
        sender.sendMessage("§e/nacmending <status|spawn|reload>"); return true;
    }
}
