package com.funauction;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Type;
import java.text.DecimalFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class AuctionPlugin extends JavaPlugin implements CommandExecutor, Listener {

    private static final int PAGE_SIZE = 45;
    private static final long LOT_LIFETIME_MS = TimeUnit.HOURS.toMillis(48);
    private static final DecimalFormat MONEY_FORMAT = new DecimalFormat("#,###.##");

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private File dataFile;
    private List<AuctionLot> lots = new ArrayList<>();
    private Economy economy;

    // Кэш состояния игроков: сортировка и поиск
    private final Map<UUID, SortMode> sortModes = new HashMap<>();

    @Override
    public void onEnable() {
        if (!getDataFolder().exists()) {
            getDataFolder().mkdirs();
        }
        dataFile = new File(getDataFolder(), "auctions.json");
        loadLots();
        setupEconomy();

        Objects.requireNonNull(getCommand("ah")).setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);

        // Автоочистка истекших лотов в "Мои лоты" (флаг expired = true)
        Bukkit.getScheduler().runTaskTimer(this, this::checkExpiredLots, 20L * 60, 20L * 60);
        getLogger().info("FunAuction успешно запущен! Лотов загружено: " + lots.size());
    }

    @Override
    public void onDisable() {
        saveLots();
    }

    private void setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) {
            getLogger().warning("Vault не найден! Покупки будут недоступны без плагина экономики.");
            return;
        }
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp != null) {
            economy = rsp.getProvider();
        }
    }

    private void checkExpiredLots() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (AuctionLot lot : lots) {
            if (!lot.expired && now - lot.createdAt >= LOT_LIFETIME_MS) {
                lot.expired = true;
                changed = true;
            }
        }
        if (changed) saveLots();
    }

    // ==================== КОМАНДЫ ====================

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(color("&cКоманда доступна только игрокам."));
            return true;
        }

        if (args.length == 0) {
            openAuctionGui(player, 0, null, false);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("sell")) {
            if (args.length < 2) {
                player.sendMessage(color("&eИспользование: &f/ah sell <цена>"));
                return true;
            }
            double price;
            try {
                price = Double.parseDouble(args[1].replace(",", "."));
            } catch (NumberFormatException e) {
                player.sendMessage(color("&cУкажите корректное число!"));
                return true;
            }
            if (price <= 0 || price > 1_000_000_000) {
                player.sendMessage(color("&cЦена должна быть от 1 до 1,000,000,000."));
                return true;
            }

            ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand.getType() == Material.AIR || hand.getAmount() <= 0) {
                player.sendMessage(color("&cВозьмите предмет в основную руку!"));
                return true;
            }

            AuctionLot lot = new AuctionLot(
                    UUID.randomUUID().toString(),
                    player.getUniqueId().toString(),
                    player.getName(),
                    serializeItem(hand),
                    price,
                    System.currentTimeMillis(),
                    false
            );
            lots.add(0, lot);
            saveLots();

            player.getInventory().setItemInMainHand(new ItemStack(Material.AIR));
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
            player.sendMessage(color("&a✔ Предмет выставлен на аукцион за &e$" + MONEY_FORMAT.format(price)));
            return true;
        }

        if (sub.equals("search")) {
            if (args.length < 2) {
                player.sendMessage(color("&eИспользование: &f/ah search <название>"));
                return true;
            }
            String query = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
            openAuctionGui(player, 0, query, false);
            return true;
        }

        player.sendMessage(color("&6/ah &7— открыть аукцион"));
        player.sendMessage(color("&6/ah sell <цена> &7— выставить предмет в руке"));
        player.sendMessage(color("&6/ah search <запрос> &7— поиск по аукциону"));
        return true;
    }

    // ==================== GUI ====================

    private void openAuctionGui(Player player, int page, String searchQuery, boolean myLotsOnly) {
        checkExpiredLots();
        SortMode sort = sortModes.getOrDefault(player.getUniqueId(), SortMode.NEWEST);

        List<AuctionLot> filtered = lots.stream()
                .filter(lot -> myLotsOnly
                        ? lot.sellerUuid.equals(player.getUniqueId().toString())
                        : !lot.expired)
                .filter(lot -> {
                    if (searchQuery == null || searchQuery.isBlank()) return true;
                    ItemStack item = deserializeItem(lot.itemBase64);
                    if (item == null) return false;
                    String q = searchQuery.toLowerCase(Locale.ROOT);
                    String matName = item.getType().name().toLowerCase(Locale.ROOT).replace("_", " ");
                    String displayName = (item.hasItemMeta() && item.getItemMeta().hasDisplayName())
                            ? ChatColor.stripColor(item.getItemMeta().getDisplayName()).toLowerCase(Locale.ROOT)
                            : "";
                    return matName.contains(q) || displayName.contains(q) || lot.sellerName.toLowerCase(Locale.ROOT).contains(q);
                })
                .collect(Collectors.toList());

        switch (sort) {
            case CHEAPEST -> filtered.sort(Comparator.comparingDouble(l -> l.price));
            case EXPENSIVE -> filtered.sort(Comparator.comparingDouble((AuctionLot l) -> l.price).reversed());
            case NEWEST -> filtered.sort(Comparator.comparingLong((AuctionLot l) -> l.createdAt).reversed());
        }

        int maxPage = Math.max(0, (filtered.size() - 1) / PAGE_SIZE);
        int safePage = Math.max(0, Math.min(page, maxPage));

        String title = myLotsOnly
                ? color("&8Мои лоты &7(" + (safePage + 1) + "/" + (maxPage + 1) + ")")
                : color("&8Аукцион" + (searchQuery != null ? " • " + searchQuery : "") + " &7(" + (safePage + 1) + "/" + (maxPage + 1) + ")");

        AuctionHolder holder = new AuctionHolder(safePage, searchQuery, myLotsOnly);
        Inventory inv = Bukkit.createInventory(holder, 54, title);

        int start = safePage * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, filtered.size());

        for (int i = start; i < end; i++) {
            AuctionLot lot = filtered.get(i);
            ItemStack item = deserializeItem(lot.itemBase64);
            if (item == null) continue;

            ItemMeta meta = item.getItemMeta();
            List<String> lore = meta.hasLore() ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
            lore.add(color("&8&m────────────────────"));
            lore.add(color("&7Продавец: &f" + lot.sellerName));
            lore.add(color("&7Цена: &6$" + MONEY_FORMAT.format(lot.price)));
            if (lot.expired) {
                lore.add(color("&cСрок истёк! Нажмите, чтобы забрать"));
            } else {
                long leftMs = Math.max(0, LOT_LIFETIME_MS - (System.currentTimeMillis() - lot.createdAt));
                long hours = TimeUnit.MILLISECONDS.toHours(leftMs);
                long minutes = TimeUnit.MILLISECONDS.toMinutes(leftMs) % 60;
                lore.add(color("&7Истекает через: &f" + hours + "ч " + minutes + "м"));
                lore.add(lot.sellerUuid.equals(player.getUniqueId().toString())
                        ? color("&eНажмите, чтобы снять с продажи")
                        : color("&aНажмите, чтобы купить"));
            }
            meta.setLore(lore);
            item.setItemMeta(meta);

            int slot = i - start;
            inv.setItem(slot, item);
            holder.slotToLotId.put(slot, lot.id);
        }

        // Нижняя панель навигации
        ItemStack glass = makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", List.of());
        for (int i = 45; i < 54; i++) inv.setItem(i, glass);

        if (safePage > 0) {
            inv.setItem(45, makeItem(Material.ARROW, "&e« Предыдущая страница", List.of()));
        }
        if (safePage < maxPage) {
            inv.setItem(53, makeItem(Material.ARROW, "&eСледующая страница »", List.of()));
        }

        inv.setItem(47, makeItem(Material.CHEST, myLotsOnly ? "&a← Вернуться на аукцион" : "&6Мои лоты / Хранилище",
                List.of(myLotsOnly ? "&7Показать все активные товары" : "&7Ваши активные и истекшие лоты")));

        inv.setItem(49, makeItem(Material.NETHER_STAR, "&bОбновить", List.of("&7Обновить список товаров")));

        inv.setItem(51, makeItem(Material.HOPPER, "&eСортировка: &f" + sort.displayName,
                List.of("&7Нажмите, чтобы переключить:", "&f• Сначала новые", "&f• Сначала дешёвые", "&f• Сначала дорогие")));

        player.openInventory(inv);
    }

    private void openConfirmGui(Player player, AuctionLot lot) {
        ItemStack item = deserializeItem(lot.itemBase64);
        if (item == null) {
            player.sendMessage(color("&cПредмет повреждён."));
            return;
        }

        ConfirmHolder holder = new ConfirmHolder(lot.id);
        Inventory inv = Bukkit.createInventory(holder, 27, color("&8Подтверждение покупки"));

        ItemStack bg = makeItem(Material.BLACK_STAINED_GLASS_PANE, " ", List.of());
        for (int i = 0; i < 27; i++) inv.setItem(i, bg);

        inv.setItem(11, makeItem(Material.LIME_STAINED_GLASS_PANE, "&a&lКУПИТЬ",
                List.of("&7Цена: &6$" + MONEY_FORMAT.format(lot.price), "&7Продавец: &f" + lot.sellerName)));
        inv.setItem(13, item);
        inv.setItem(15, makeItem(Material.RED_STAINED_GLASS_PANE, "&c&lОТМЕНА",
                List.of("&7Вернуться назад")));

        player.openInventory(inv);
    }

    // ==================== ОБРАБОТКА КЛИКОВ ====================

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        InventoryHolder holder = event.getInventory().getHolder();

        if (holder instanceof AuctionHolder ah) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot < 0 || slot >= 54) return;

            if (slot == 45 && ah.page > 0) {
                openAuctionGui(player, ah.page - 1, ah.searchQuery, ah.myLotsOnly);
                return;
            }
            if (slot == 53) {
                openAuctionGui(player, ah.page + 1, ah.searchQuery, ah.myLotsOnly);
                return;
            }
            if (slot == 47) {
                openAuctionGui(player, 0, null, !ah.myLotsOnly);
                return;
            }
            if (slot == 49) {
                openAuctionGui(player, ah.page, ah.searchQuery, ah.myLotsOnly);
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.2f);
                return;
            }
            if (slot == 51) {
                SortMode current = sortModes.getOrDefault(player.getUniqueId(), SortMode.NEWEST);
                sortModes.put(player.getUniqueId(), current.next());
                openAuctionGui(player, 0, ah.searchQuery, ah.myLotsOnly);
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.0f);
                return;
            }

            String lotId = ah.slotToLotId.get(slot);
            if (lotId == null) return;

            AuctionLot lot = findLot(lotId);
            if (lot == null) {
                player.sendMessage(color("&cЭтот лот уже куплен или снят."));
                openAuctionGui(player, ah.page, ah.searchQuery, ah.myLotsOnly);
                return;
            }

            if (lot.sellerUuid.equals(player.getUniqueId().toString())) {
                // Снятие своего лота
                ItemStack item = deserializeItem(lot.itemBase64);
                lots.remove(lot);
                saveLots();
                giveOrDrop(player, item);
                player.sendMessage(color("&eВы сняли свой лот с аукциона."));
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 1f);
                openAuctionGui(player, ah.page, ah.searchQuery, ah.myLotsOnly);
            } else {
                openConfirmGui(player, lot);
            }
            return;
        }

        if (holder instanceof ConfirmHolder ch) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot == 15) {
                openAuctionGui(player, 0, null, false);
                return;
            }
            if (slot == 11) {
                AuctionLot lot = findLot(ch.lotId);
                if (lot == null || lot.expired) {
                    player.sendMessage(color("&cЭтот лот уже недоступен."));
                    openAuctionGui(player, 0, null, false);
                    return;
                }
                if (economy == null) {
                    player.sendMessage(color("&cЭкономика (Vault) не подключена на сервере."));
                    player.closeInventory();
                    return;
                }
                if (economy.getBalance(player) < lot.price) {
                    player.sendMessage(color("&cНедостаточно средств! Нужно: &6$" + MONEY_FORMAT.format(lot.price)));
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                    return;
                }

                ItemStack item = deserializeItem(lot.itemBase64);
                lots.remove(lot);
                saveLots();

                economy.withdrawPlayer(player, lot.price);
                economy.depositPlayer(Bukkit.getOfflinePlayer(UUID.fromString(lot.sellerUuid)), lot.price);

                giveOrDrop(player, item);
                player.sendMessage(color("&a✔ Вы успешно купили предмет за &6$" + MONEY_FORMAT.format(lot.price)));
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.4f);

                Player seller = Bukkit.getPlayer(UUID.fromString(lot.sellerUuid));
                if (seller != null && seller.isOnline()) {
                    seller.sendMessage(color("&a✔ Игрок &f" + player.getName() + " &aкупил ваш лот за &6$" + MONEY_FORMAT.format(lot.price)));
                    seller.playSound(seller.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.3f);
                }

                openAuctionGui(player, 0, null, false);
            }
        }
    }

    // ==================== УТИЛИТЫ ====================

    private AuctionLot findLot(String id) {
        return lots.stream().filter(l -> l.id.equals(id)).findFirst().orElse(null);
    }

    private void giveOrDrop(Player player, ItemStack item) {
        if (item == null) return;
        Map<Integer, ItemStack> left = player.getInventory().addItem(item);
        for (ItemStack drop : left.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), drop);
        }
    }

    private ItemStack makeItem(Material mat, String name, List<String> lore) {
        ItemStack stack = new ItemStack(mat);
        ItemMeta meta = stack.getItemMeta();
        meta.setDisplayName(color(name));
        meta.setLore(lore.stream().map(this::color).collect(Collectors.toList()));
        stack.setItemMeta(meta);
        return stack;
    }

    private String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text);
    }

    private String serializeItem(ItemStack item) {
        return Base64.getEncoder().encodeToString(item.serializeAsBytes());
    }

    private ItemStack deserializeItem(String base64) {
        try {
            return ItemStack.deserializeBytes(Base64.getDecoder().decode(base64));
        } catch (Exception e) {
            return null;
        }
    }

    private void loadLots() {
        if (!dataFile.exists()) return;
        try (FileReader reader = new FileReader(dataFile)) {
            Type listType = new TypeToken<ArrayList<AuctionLot>>() {}.getType();
            List<AuctionLot> loaded = gson.fromJson(reader, listType);
            if (loaded != null) {
                lots = loaded;
            }
        } catch (IOException e) {
            getLogger().severe("Ошибка загрузки auctions.json: " + e.getMessage());
        }
    }

    private void saveLots() {
        try (FileWriter writer = new FileWriter(dataFile)) {
            gson.toJson(lots, writer);
        } catch (IOException e) {
            getLogger().severe("Ошибка сохранения auctions.json: " + e.getMessage());
        }
    }

    // ==================== МОДЕЛИ ====================

    private static class AuctionLot {
        String id;
        String sellerUuid;
        String sellerName;
        String itemBase64;
        double price;
        long createdAt;
        boolean expired;

        AuctionLot(String id, String sellerUuid, String sellerName, String itemBase64, double price, long createdAt, boolean expired) {
            this.id = id;
            this.sellerUuid = sellerUuid;
            this.sellerName = sellerName;
            this.itemBase64 = itemBase64;
            this.price = price;
            this.createdAt = createdAt;
            this.expired = expired;
        }
    }

    private enum SortMode {
        NEWEST("Сначала новые"),
        CHEAPEST("Сначала дешёвые"),
        EXPENSIVE("Сначала дорогие");

        final String displayName;

        SortMode(String displayName) {
            this.displayName = displayName;
        }

        SortMode next() {
            return values()[(ordinal() + 1) % values().length];
        }
    }

    private static class AuctionHolder implements InventoryHolder {
        final int page;
        final String searchQuery;
        final boolean myLotsOnly;
        final Map<Integer, String> slotToLotId = new HashMap<>();

        AuctionHolder(int page, String searchQuery, boolean myLotsOnly) {
            this.page = page;
            this.searchQuery = searchQuery;
            this.myLotsOnly = myLotsOnly;
        }

        @Override
        public Inventory getInventory() {
            return null;
        }
    }

    private static class ConfirmHolder implements InventoryHolder {
        final String lotId;

        ConfirmHolder(String lotId) {
            this.lotId = lotId;
        }

        @Override
        public Inventory getInventory() {
            return null;
        }
    }
}
