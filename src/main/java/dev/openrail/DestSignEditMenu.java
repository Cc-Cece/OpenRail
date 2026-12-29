package dev.openrail;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** Sneak-right-click chest menu for editing a {@code [dest]} sign in place. */
public final class DestSignEditMenu implements Listener {

    static final int SIZE = 54;
    static final int STATIONS_PER_PAGE = 27;
    static final List<Double> SPEED_PRESETS = List.of(5.0, 8.0, 15.0, 20.0, 30.0);

    private final StationRegistry stations;
    private final DestSignPermissions permissions;

    public DestSignEditMenu(StationRegistry stations, DestSignPermissions permissions) {
        this.stations = stations;
        this.permissions = permissions == null ? DestSignPermissions.defaults() : permissions;
    }

    static final class Holder implements InventoryHolder {
        final Location signLocation;
        final Side side;
        int page;
        Inventory inventory;

        Holder(Location signLocation, Side side) {
            this.signLocation = signLocation;
            this.side = side == Side.BACK ? Side.BACK : Side.FRONT;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    /** Distinct station display names, sorted, for the destination picker. */
    List<String> stationNames() {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (Station s : stations.all()) {
            byKey.putIfAbsent(DestinationStore.normalize(s.name()), s.name());
        }
        List<String> names = new ArrayList<>(byKey.values());
        names.sort(Comparator.naturalOrder());
        return names;
    }

    public void open(Player player, Block signBlock, DestSign.ReadResult read) {
        if (!permissions.canCreate(player, false)) {
            player.sendMessage(Component.text("你没有权限编辑 [dest] 购票牌。", NamedTextColor.RED));
            return;
        }
        Holder holder = new Holder(signBlock.getLocation(), read.signSide());
        Inventory inv = Bukkit.createInventory(holder, SIZE,
            Component.text("编辑购票牌", NamedTextColor.DARK_GREEN));
        holder.inventory = inv;
        render(player, holder);
        player.openInventory(inv);
    }

    private DestSign.ReadResult currentRead(Holder holder) {
        Block block = holder.signLocation.getBlock();
        return DestSign.readResult(block, holder.side);
    }

    private void render(Player player, Holder holder) {
        Inventory inv = holder.inventory;
        inv.clear();
        DestSign.ReadResult read = currentRead(holder);
        String dest = read.rawDestination();
        boolean free = read.rawFree();
        Double speed = read.rawBoundSpeedBps();
        RouteMode route = read.rawRouteMode();

        List<String> names = stationNames();
        int pages = Math.max(1, (names.size() + STATIONS_PER_PAGE - 1) / STATIONS_PER_PAGE);
        holder.page = Math.max(0, Math.min(holder.page, pages - 1));
        int from = holder.page * STATIONS_PER_PAGE;
        int to = Math.min(names.size(), from + STATIONS_PER_PAGE);
        for (int i = from; i < to; i++) {
            String name = names.get(i);
            boolean current = DestinationStore.normalize(name).equals(DestinationStore.normalize(dest));
            inv.setItem(i - from, item(Material.RAIL, "目的地：" + name, current,
                current ? "【当前】" : "点击设为目的地"));
        }
        if (names.isEmpty()) {
            inv.setItem(0, item(Material.BARRIER, "暂无已登记站点", false, "先放置 [station] 站牌登记站点"));
        }

        RouteMode[] modes = RouteMode.values();
        for (int i = 0; i < modes.length; i++) {
            RouteMode m = modes[i];
            inv.setItem(27 + i, item(Material.COMPASS,
                "路线：" + m.displayName() + "（" + m.id() + "）", m == route,
                m == route ? "【当前】" : "点击切换路线档位"));
        }
        boolean canFree = permissions.canCreate(player, true);
        inv.setItem(32, item(free ? Material.EMERALD : Material.IRON_INGOT,
            "免费牌：" + (free ? "开" : "关"), free,
            canFree ? "点击切换 free" : "无 free 权限，不可切换"));

        inv.setItem(36, item(Material.MINECART, "绑定速度：无（普通车）", speed == null,
            speed == null ? "【当前】" : "点击取消绑定速度"));
        for (int i = 0; i < SPEED_PRESETS.size(); i++) {
            double preset = SPEED_PRESETS.get(i);
            boolean current = speed != null && speed == preset;
            inv.setItem(37 + i, item(Material.POWERED_RAIL,
                "绑定速度：" + BoundMinecartItem.formatSpeed(preset) + " 格/秒", current,
                current ? "【当前】" : "点击设置绑定速度"));
        }
        if (speed != null && !SPEED_PRESETS.contains(speed)) {
            inv.setItem(42, item(Material.POWERED_RAIL,
                "绑定速度：" + BoundMinecartItem.formatSpeed(speed) + " 格/秒", true, "【当前】自定义速度"));
        }

        if (holder.page > 0) {
            inv.setItem(45, item(Material.ARROW, "上一页站点", false, "第 " + holder.page + " 页"));
        }
        inv.setItem(49, item(Material.OAK_SIGN, "当前牌面", false,
            "[dest] / " + (dest.isEmpty() ? "（未选目的地）" : dest) + " / "
                + DestSign.formatOptionsLine(free, speed) + " / " + route.id()));
        if (holder.page < pages - 1) {
            inv.setItem(53, item(Material.ARROW, "下一页站点", false, "第 " + (holder.page + 2) + " 页"));
        }
    }

    private static ItemStack item(Material material, String name, boolean current, String lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(name, current ? NamedTextColor.GREEN : NamedTextColor.WHITE)
            .decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(Component.text(lore, NamedTextColor.GRAY)
            .decoration(TextDecoration.ITALIC, false)));
        if (current) {
            meta.addEnchant(Enchantment.UNBREAKING, 1, true);
            meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
        }
        stack.setItemMeta(meta);
        return stack;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof Holder holder)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (event.getClickedInventory() != event.getInventory()) {
            return;
        }
        int slot = event.getSlot();
        DestSign.ReadResult read = currentRead(holder);
        if (!read.isDestSign()) {
            player.sendMessage(Component.text("购票牌已不存在，编辑结束。", NamedTextColor.RED));
            player.closeInventory();
            return;
        }
        if (!permissions.canCreate(player, false)) {
            player.sendMessage(Component.text("你没有权限编辑 [dest] 购票牌。", NamedTextColor.RED));
            player.closeInventory();
            return;
        }
        String dest = read.rawDestination();
        boolean free = read.rawFree();
        Double speed = read.rawBoundSpeedBps();
        RouteMode route = read.rawRouteMode();
        boolean changed = false;

        List<String> names = stationNames();
        if (slot >= 0 && slot < STATIONS_PER_PAGE) {
            int idx = holder.page * STATIONS_PER_PAGE + slot;
            if (idx < names.size()) {
                dest = names.get(idx);
                changed = true;
            }
        } else if (slot >= 27 && slot < 27 + RouteMode.values().length) {
            route = RouteMode.values()[slot - 27];
            changed = true;
        } else if (slot == 32) {
            if (!permissions.canCreate(player, true)) {
                player.sendMessage(Component.text("你没有权限切换免费牌（free）。", NamedTextColor.RED));
                return;
            }
            free = !free;
            changed = true;
        } else if (slot == 36) {
            speed = null;
            changed = true;
        } else if (slot >= 37 && slot < 37 + SPEED_PRESETS.size()) {
            speed = SPEED_PRESETS.get(slot - 37);
            changed = true;
        } else if (slot == 45 && holder.page > 0) {
            holder.page--;
            render(player, holder);
            return;
        } else if (slot == 53) {
            holder.page++;
            render(player, holder);
            return;
        }
        if (!changed) {
            return;
        }
        if (dest == null || dest.isEmpty()) {
            player.sendMessage(Component.text("请先在菜单上方选择目的地站名。", NamedTextColor.YELLOW));
            render(player, holder);
            return;
        }
        Block block = holder.signLocation.getBlock();
        if (!(block.getState(false) instanceof Sign sign)
            || !DestSign.writeToSign(sign, holder.side, dest, free, speed, route)) {
            player.sendMessage(Component.text("购票牌写入失败，可能已被拆除。", NamedTextColor.RED));
            player.closeInventory();
            return;
        }
        player.sendMessage(Component.text("购票牌已更新：前往「" + dest + "」"
            + (free ? "（免费）" : "")
            + (speed != null ? "（速度 " + BoundMinecartItem.formatSpeed(speed) + " 格/秒）" : "")
            + "（路线：" + route.displayName() + "）。", NamedTextColor.GREEN));
        render(player, holder);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof Holder) {
            event.setCancelled(true);
        }
    }
}
