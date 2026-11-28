package dev.godmace;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Allay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareGrindstoneEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * GodMace: булава растёт с каждым убийством игрока (ударом самой булавы)
 * от 1-го до 9-го уровня. 9-й уровень - Булава бога.
 *
 * Правила:
 *  - каждый игрок получает свою булаву один раз при первом заходе (или позже, если инвентарь полон);
 *  - после смерти булава возвращается на 1-й уровень и не выпадает;
 *  - булаву нельзя выбросить, передать, положить в сундук и т.п. - она остаётся в инвентаре игрока;
 *  - все обычные булавы (не из плагина) удаляются из игры.
 */
public final class GodMacePlugin extends JavaPlugin implements Listener {

    private static final int MAX_LEVEL = 9;
    private static final int NO_FALL_LEVEL = 7;

    /** Параметры одного уровня. Для эффектов 0 = эффекта нет, иначе его "номер" (1 = I, 2 = II). */
    private record LevelData(int wind, int density, int breach,
                             int strength, int speed, int regen,
                             boolean fireRes, boolean noFall) {}

    // Индекс = номер уровня (0 не используется, нулевого уровня нет).
    private static final LevelData[] LEVELS = new LevelData[MAX_LEVEL + 1];

    static {
        //                            wind dens breach str spd reg  fire   noFall
        LEVELS[1] = new LevelData(0, 0, 0, 0, 0, 0, false, false);
        LEVELS[2] = new LevelData(0, 1, 0, 0, 0, 0, false, false);
        LEVELS[3] = new LevelData(0, 2, 1, 0, 1, 0, false, false);
        LEVELS[4] = new LevelData(1, 3, 2, 0, 1, 0, true, false);
        LEVELS[5] = new LevelData(2, 4, 3, 1, 1, 0, true, false);
        LEVELS[6] = new LevelData(2, 5, 4, 2, 1, 0, true, false);
        LEVELS[7] = new LevelData(3, 5, 4, 2, 1, 0, true, true);
        LEVELS[8] = new LevelData(3, 5, 4, 2, 1, 1, true, true);
        LEVELS[9] = new LevelData(3, 6, 5, 2, 1, 1, true, true);
    }

    private NamespacedKey levelKey;

    /** Игроки, которые уже получили свою первую булаву (хранится в given.yml). */
    private final Set<UUID> given = new HashSet<>();
    private File givenFile;

    /** Игроки, которым надо вернуть булаву 1-го уровня после смерти. */
    private final Set<UUID> pendingMace = new HashSet<>();

    /** Какие эффекты мы сейчас держим на игроке, чтобы снять их, когда булава убрана из руки. */
    private final Map<UUID, Set<PotionEffectType>> appliedEffects = new HashMap<>();

    @Override
    public void onEnable() {
        levelKey = new NamespacedKey(this, "mace_level");
        givenFile = new File(getDataFolder(), "given.yml");
        loadGiven();
        Bukkit.getPluginManager().registerEvents(this, this);

        // Раз в секунду: выдача булавы, удаление чужих булав, обновление бафов.
        // Длительность бафов 3 секунды, так что они не пропадают между обновлениями.
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        getLogger().info("GodMace включён.");
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            clearBuffs(p);
        }
    }

    // ------------------------------------------------------------------
    // Сохранение: кто уже получил булаву
    // ------------------------------------------------------------------

    private void loadGiven() {
        if (!givenFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(givenFile);
        for (String s : cfg.getStringList("given")) {
            try {
                given.add(UUID.fromString(s));
            } catch (IllegalArgumentException ignored) {
                // повреждённая строка - пропускаем
            }
        }
    }

    private void saveGiven() {
        YamlConfiguration cfg = new YamlConfiguration();
        List<String> ids = new ArrayList<>();
        for (UUID u : given) ids.add(u.toString());
        cfg.set("given", ids);
        try {
            getDataFolder().mkdirs();
            cfg.save(givenFile);
        } catch (IOException ex) {
            getLogger().severe("Не удалось сохранить given.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Предмет
    // ------------------------------------------------------------------

    private ItemStack createMace(int level) {
        ItemStack item = new ItemStack(Material.MACE);
        applyLevel(item, level);
        return item;
    }

    private boolean isGodMace(ItemStack item) {
        if (item == null || item.getType() != Material.MACE || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(levelKey, PersistentDataType.INTEGER);
    }

    /** Обычная булава, не из плагина. */
    private boolean isForeignMace(ItemStack item) {
        return item != null && item.getType() == Material.MACE && !isGodMace(item);
    }

    private int getLevel(ItemStack item) {
        if (!isGodMace(item)) return 0;
        Integer lvl = item.getItemMeta().getPersistentDataContainer().get(levelKey, PersistentDataType.INTEGER);
        if (lvl == null) return 0;
        return Math.max(1, Math.min(MAX_LEVEL, lvl));
    }

    /** Записывает уровень в предмет: зачарования, название, описание. */
    private void applyLevel(ItemStack item, int level) {
        level = Math.max(1, Math.min(MAX_LEVEL, level));
        LevelData d = LEVELS[level];
        ItemMeta meta = item.getItemMeta();

        meta.getPersistentDataContainer().set(levelKey, PersistentDataType.INTEGER, level);

        meta.removeEnchant(Enchantment.WIND_BURST);
        meta.removeEnchant(Enchantment.DENSITY);
        meta.removeEnchant(Enchantment.BREACH);
        // true = разрешить уровни выше обычного максимума (плотность 6, пробитие 5).
        if (d.wind() > 0) meta.addEnchant(Enchantment.WIND_BURST, d.wind(), true);
        if (d.density() > 0) meta.addEnchant(Enchantment.DENSITY, d.density(), true);
        if (d.breach() > 0) meta.addEnchant(Enchantment.BREACH, d.breach(), true);

        if (level == MAX_LEVEL) {
            meta.displayName(plain("Булава бога", NamedTextColor.GOLD).decoration(TextDecoration.BOLD, true));
        } else {
            meta.displayName(plain("Булава, уровень " + level, NamedTextColor.WHITE));
        }

        List<Component> lore = new ArrayList<>();
        lore.add(plain("Уровень: " + level + " / " + MAX_LEVEL, NamedTextColor.GRAY));
        if (d.strength() > 0) lore.add(plain("Сила " + roman(d.strength()) + " (в руке)", NamedTextColor.RED));
        if (d.speed() > 0) lore.add(plain("Скорость " + roman(d.speed()) + " (в руке)", NamedTextColor.AQUA));
        if (d.regen() > 0) lore.add(plain("Регенерация " + roman(d.regen()) + " (в руке)", NamedTextColor.LIGHT_PURPLE));
        if (d.fireRes()) lore.add(plain("Сопротивление огню (в руке)", NamedTextColor.GOLD));
        if (d.noFall()) lore.add(plain("Нет урона от падения (в руке)", NamedTextColor.GREEN));
        lore.add(Component.empty());
        lore.add(plain("Привязана к игроку: нельзя выбросить или передать", NamedTextColor.DARK_GRAY));
        if (level < MAX_LEVEL) {
            lore.add(plain("Убей игрока этой булавой, чтобы стать сильнее", NamedTextColor.DARK_GRAY));
        }
        meta.lore(lore);

        item.setItemMeta(meta);
    }

    private static Component plain(String text, TextColor color) {
        return Component.text(text, color).decoration(TextDecoration.ITALIC, false);
    }

    private static String roman(int n) {
        return switch (n) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            default -> String.valueOf(n);
        };
    }

    // ------------------------------------------------------------------
    // Выдача булавы (один раз при первом заходе, и после смерти)
    // ------------------------------------------------------------------

    private boolean hasGodMace(Player p) {
        for (ItemStack it : p.getInventory().getContents()) {
            if (isGodMace(it)) return true;
        }
        return isGodMace(p.getItemOnCursor());
    }

    /**
     * Пытается выдать булаву, если она положена. Если инвентарь полон, ничего не делает,
     * а при следующем вызове (раз в секунду) пробует снова, пока не освободится место.
     */
    private void deliver(Player p) {
        if (!p.isOnline() || p.isDead()) return;
        UUID id = p.getUniqueId();

        if (pendingMace.contains(id)) {
            if (p.getInventory().firstEmpty() != -1) {
                p.getInventory().addItem(createMace(1));
                pendingMace.remove(id);
            }
            return;
        }

        if (!given.contains(id)) {
            if (hasGodMace(p)) {
                // Уже есть булава плагина (например, выдана командой раньше) - новую не даём.
                given.add(id);
                saveGiven();
            } else if (p.getInventory().firstEmpty() != -1) {
                p.getInventory().addItem(createMace(1));
                given.add(id);
                saveGiven();
                p.sendMessage(plain("Ты получил свою булаву. Убивай игроков ею, чтобы прокачать её до Булавы бога!",
                        NamedTextColor.GREEN));
            }
        }
    }

    /** Убирает у игрока все обычные булавы (не из плагина). */
    private void purgeForeignMaces(Player p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            if (isForeignMace(inv.getItem(i))) inv.setItem(i, null);
        }
        if (isForeignMace(p.getItemOnCursor())) p.setItemOnCursor(null);
    }

    // ------------------------------------------------------------------
    // Убийства и смерть
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        Player killer = victim.getKiller();

        // 1) Повышаем уровень убийце, но только если он убил ударом самой булавы.
        if (killer != null && !killer.equals(victim)) {
            EntityDamageEvent last = victim.getLastDamageCause();
            boolean directHit = last instanceof EntityDamageByEntityEvent byEntity
                    && byEntity.getDamager().equals(killer);
            ItemStack hand = killer.getInventory().getItemInMainHand();
            if (directHit && isGodMace(hand)) {
                int level = getLevel(hand);
                if (level < MAX_LEVEL) {
                    applyLevel(hand, level + 1);
                    killer.getInventory().setItemInMainHand(hand);
                    killer.sendActionBar(level + 1 == MAX_LEVEL
                            ? plain("Ты получил Булаву бога!", NamedTextColor.GOLD)
                            : plain("Булава: уровень " + (level + 1) + " / " + MAX_LEVEL, NamedTextColor.GREEN));
                }
            }
        }

        // 2) Булава погибшего откатывается на 1-й уровень и не выпадает.
        if (e.getKeepInventory()) {
            for (ItemStack it : victim.getInventory().getContents()) {
                if (isGodMace(it)) applyLevel(it, 1);
            }
        } else {
            boolean hadMace = e.getDrops().removeIf(this::isGodMace);
            if (hadMace) pendingMace.add(victim.getUniqueId());
        }
        clearBuffs(victim);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> deliver(p));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            purgeForeignMaces(p);
            deliver(p);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        clearBuffs(e.getPlayer());
    }

    // ------------------------------------------------------------------
    // Булаву нельзя выбросить, передать, положить в сундук и т.п.
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrop(PlayerDropItemEvent e) {
        if (isGodMace(e.getItemDrop().getItemStack())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Inventory top = e.getView().getTopInventory();
        Inventory clicked = e.getClickedInventory();
        ItemStack cursor = e.getCursor();
        ItemStack current = e.getCurrentItem();
        ClickType click = e.getClick();

        // Выброс из инвентаря: клик за пределами окна с булавой на курсоре, клавиша Q над булавой.
        if (clicked == null && isGodMace(cursor)) {
            e.setCancelled(true);
            return;
        }
        if ((click == ClickType.DROP || click == ClickType.CONTROL_DROP) && isGodMace(current)) {
            e.setCancelled(true);
            return;
        }

        // Положить булаву курсором в верхний инвентарь (сундук, бочка, верстак, сетка крафта и т.д.).
        if (clicked != null && clicked.equals(top) && isGodMace(cursor)) {
            e.setCancelled(true);
            return;
        }

        // Shift-клик: переносит в верхний инвентарь, если он открыт (сундук и т.п.).
        // В обычном окне инвентаря (сверху сетка крафта) shift-клик разрешён - он двигает булаву внутри инвентаря.
        if (e.isShiftClick() && top.getType() != InventoryType.CRAFTING
                && clicked != null && !clicked.equals(top) && isGodMace(current)) {
            e.setCancelled(true);
            return;
        }

        // Цифровые клавиши и клавиша обмена с левой рукой: меняют предмет в верхнем инвентаре на предмет из хотбара.
        if (click == ClickType.NUMBER_KEY && clicked != null && clicked.equals(top)) {
            int button = e.getHotbarButton();
            if (button >= 0 && isGodMace(p.getInventory().getItem(button))) {
                e.setCancelled(true);
                return;
            }
        }
        if (click == ClickType.SWAP_OFFHAND && clicked != null && clicked.equals(top)
                && isGodMace(p.getInventory().getItemInOffHand())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent e) {
        if (!isGodMace(e.getOldCursor())) return;
        int topSize = e.getView().getTopInventory().getSize();
        for (int raw : e.getRawSlots()) {
            if (raw < topSize) {
                e.setCancelled(true);
                return;
            }
        }
    }

    /** Булаву нельзя вставить в рамку, отдать Алле или поставить на стойку для брони. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteractEntity(PlayerInteractEntityEvent e) {
        Entity target = e.getRightClicked();
        if (!(target instanceof ItemFrame) && !(target instanceof Allay)) return;
        ItemStack held = e.getPlayer().getInventory().getItem(e.getHand());
        if (isGodMace(held)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) {
        if (isGodMace(e.getPlayerItem())) e.setCancelled(true);
    }

    /** Булаву нельзя вставить в декоративный горшок. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteractBlock(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        if (e.getClickedBlock().getType() != Material.DECORATED_POT) return;
        if (isGodMace(e.getItem())) {
            e.setUseItemInHand(Event.Result.DENY);
            e.setUseInteractedBlock(Event.Result.DENY);
        }
    }

    // ------------------------------------------------------------------
    // Все обычные булавы удаляются из игры
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onItemSpawn(ItemSpawnEvent e) {
        ItemStack stack = e.getEntity().getItemStack();
        if (isForeignMace(stack) || isGodMace(stack)) e.setCancelled(true);
    }

    @EventHandler
    public void onLoot(LootGenerateEvent e) {
        e.getLoot().removeIf(this::isForeignMace);
    }

    @EventHandler
    public void onOpen(InventoryOpenEvent e) {
        Inventory inv = e.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            // В сундуках и т.п. не должно быть ни обычных булав, ни булав игроков.
            if (isForeignMace(it) || isGodMace(it)) inv.setItem(i, null);
        }
    }

    @EventHandler
    public void onPrepareCraft(PrepareItemCraftEvent e) {
        if (e.getRecipe() != null && e.getRecipe().getResult().getType() == Material.MACE) {
            e.getInventory().setResult(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCraft(CraftItemEvent e) {
        if (e.getRecipe().getResult().getType() == Material.MACE) e.setCancelled(true);
    }

    // ------------------------------------------------------------------
    // Игроки не могут зачаровывать булаву
    // ------------------------------------------------------------------

    @EventHandler
    public void onPrepareEnchant(PrepareItemEnchantEvent e) {
        if (isGodMace(e.getItem())) e.setCancelled(true);
    }

    @EventHandler
    public void onEnchant(EnchantItemEvent e) {
        if (isGodMace(e.getItem())) e.setCancelled(true);
    }

    @EventHandler
    public void onAnvil(PrepareAnvilEvent e) {
        ItemStack first = e.getInventory().getFirstItem();
        ItemStack second = e.getInventory().getSecondItem();
        ItemStack result = e.getResult();
        if (result == null) return;
        if (isGodMace(first) || isGodMace(second)) {
            // Починка и переименование не трогают зачарования; всё остальное блокируем.
            boolean sameEnchants = first != null
                    && result.getEnchantments().equals(first.getEnchantments());
            if (!sameEnchants) e.setResult(null);
        }
    }

    @EventHandler
    public void onGrindstone(PrepareGrindstoneEvent e) {
        if (isGodMace(e.getInventory().getUpperItem()) || isGodMace(e.getInventory().getLowerItem())) {
            e.setResult(null);
        }
    }

    // ------------------------------------------------------------------
    // Раз в секунду: выдача, чистка чужих булав, бафы
    // ------------------------------------------------------------------

    private void tick() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            purgeForeignMaces(p);
            deliver(p);
            refreshBuffs(p);
        }
    }

    private void refreshBuffs(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        int level = getLevel(hand);
        Set<PotionEffectType> desired = new HashSet<>();

        if (level > 0) {
            LevelData d = LEVELS[level];
            addEffect(p, desired, PotionEffectType.STRENGTH, d.strength());
            addEffect(p, desired, PotionEffectType.SPEED, d.speed());
            addEffect(p, desired, PotionEffectType.REGENERATION, d.regen());
            if (d.fireRes()) addEffect(p, desired, PotionEffectType.FIRE_RESISTANCE, 1);
        }

        // Снимаем то, что мы выдавали раньше, а сейчас уже не положено.
        Set<PotionEffectType> old = appliedEffects.get(p.getUniqueId());
        if (old != null) {
            for (PotionEffectType t : old) {
                if (!desired.contains(t)) p.removePotionEffect(t);
            }
        }
        if (desired.isEmpty()) appliedEffects.remove(p.getUniqueId());
        else appliedEffects.put(p.getUniqueId(), desired);
    }

    private void addEffect(Player p, Set<PotionEffectType> desired, PotionEffectType type, int power) {
        if (power <= 0) return;
        // Сила "1" в игре - это amplifier 0.
        p.addPotionEffect(new PotionEffect(type, 60, power - 1, true, false, true));
        desired.add(type);
    }

    private void clearBuffs(Player p) {
        Set<PotionEffectType> old = appliedEffects.remove(p.getUniqueId());
        if (old != null) {
            for (PotionEffectType t : old) p.removePotionEffect(t);
        }
    }

    // ------------------------------------------------------------------
    // Урон от падения с 7 уровня
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFall(EntityDamageEvent e) {
        if (e.getCause() != EntityDamageEvent.DamageCause.FALL) return;
        if (!(e.getEntity() instanceof Player p)) return;
        int level = getLevel(p.getInventory().getItemInMainHand());
        if (level >= NO_FALL_LEVEL) e.setCancelled(true);
    }

    // ------------------------------------------------------------------
    // Команды для админов
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Только для игроков.");
            return true;
        }
        if (args.length == 0) {
            p.sendMessage("Использование: /mace give | /mace setlevel <1-" + MAX_LEVEL + ">");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "give" -> {
                p.getInventory().addItem(createMace(1));
                p.sendMessage("Ты получил булаву (уровень 1).");
            }
            case "setlevel" -> {
                ItemStack hand = p.getInventory().getItemInMainHand();
                if (!isGodMace(hand)) {
                    p.sendMessage("Возьми булаву в основную руку.");
                    return true;
                }
                int lvl;
                try {
                    lvl = Integer.parseInt(args.length > 1 ? args[1] : "");
                } catch (NumberFormatException ex) {
                    p.sendMessage("Укажи число от 1 до " + MAX_LEVEL + ".");
                    return true;
                }
                if (lvl < 1 || lvl > MAX_LEVEL) {
                    p.sendMessage("Укажи число от 1 до " + MAX_LEVEL + ".");
                    return true;
                }
                applyLevel(hand, lvl);
                p.getInventory().setItemInMainHand(hand);
                p.sendMessage("Уровень булавы: " + lvl + ".");
            }
            default -> p.sendMessage("Использование: /mace give | /mace setlevel <1-" + MAX_LEVEL + ">");
        }
        return true;
    }
}
