package com.highwayscan.modules;

import com.highwayscan.HighwayScanAddon;
import com.highwayscan.utils.NewItems;
import meteordevelopment.meteorclient.events.packets.InventoryEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.EnchantmentListSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.ScreenHandlerListSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.slot.Slot;

import it.unimi.dsi.fastutil.objects.Object2IntArrayMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Marks items and shulker boxes in inventories and moves the marked ones: out of the opened container
 * (the Take button, a middle click, or on its own a moment after the container opens) or into it from
 * the player's inventory (the Put button). The moving is inventory-tweaks' steal and dump, done on the
 * client thread one shift-click at a time with the same delays, and only for marked stacks.
 *
 * An item (with single-items on) is marked when it is on the items list and has the enchantments (with OR one of them, with
 * AND all; enchanted books count by what they store); an empty list leaves that part out, and with both
 * empty no item is marked. A shulker box is marked by what it holds: the stacks
 * of the shulker items (every item when that list is empty) fill it to between fill-min-percent and
 * fill-max-percent, counted together, each stack as its share of a full stack; with OR at least one of
 * them is in it, with AND every one of them. With shulker enchantments only the stacks that have them
 * (any or all) count at all. same-item wants one of the counted items alone to fill
 * same-item-percent of the box. invert-filter, last, marks the boxes all that does not mark. The 1.19-items switches add every item that came after 1.12.2 to the lists.
 */
public class AdvancedStealer extends Module {
    public enum Combination { AND, OR }

    private enum Direction { TAKE, PUT }

    //a shulker box's slots, what its fill is counted against
    private static final int SHULKER_SLOTS = 27;
    //a client tick: moves that fell behind while the game was busy catch up by at most this much
    private static final long TICK_MS = 50;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgItems = settings.createGroup("Items");
    private final SettingGroup sgShulkers = settings.createGroup("Shulkers");
    private final SettingGroup sgHighlight = settings.createGroup("Highlight");
    private final SettingGroup sgMove = settings.createGroup("Take and Put");

    private final Setting<List<ScreenHandlerType<?>>> screens = sgGeneral.add(new ScreenHandlerListSetting.Builder()
        .name("screens")
        .description("The containers that get the Take and Put buttons, the middle click and the auto-take.")
        .defaultValue(List.of(ScreenHandlerType.GENERIC_9X3, ScreenHandlerType.GENERIC_9X6, ScreenHandlerType.SHULKER_BOX))
        .build()
    );

    private final Setting<Boolean> singleItems = sgItems.add(new BoolSetting.Builder()
        .name("single-items")
        .description("Marks single items (anything but shulker boxes) by the items and enchantments lists. Off: only shulker boxes are marked.")
        .defaultValue(true)
        .build()
    );

    private final Setting<List<Item>> items = sgItems.add(new ItemListSetting.Builder()
        .name("items")
        .description("Items that are marked. Empty: any item with the enchantments. Shulker boxes are marked by the Shulkers group instead.")
        .visible(singleItems::get)
        .build()
    );

    private final Setting<Boolean> newItems = sgItems.add(new BoolSetting.Builder()
        .name("1.19-items")
        .description("Adds every item that came after 1.12.2 (1.13 and later) to the items list.")
        .defaultValue(false)
        .visible(singleItems::get)
        .build()
    );

    private final Setting<Set<RegistryKey<Enchantment>>> enchantments = sgItems.add(new EnchantmentListSetting.Builder()
        .name("enchantments")
        .description("Enchantments an item has to have to be marked, on top of being on the items list. Enchanted books count by what they store. Empty: no enchantment needed.")
        .defaultValue()
        .visible(singleItems::get)
        .build()
    );

    private final Setting<Combination> enchantmentCombination = sgItems.add(new EnumSetting.Builder<Combination>()
        .name("enchantment-combination")
        .description("OR: an item with any of the enchantments is marked. AND: it has to have every one of them.")
        .defaultValue(Combination.OR)
        .visible(singleItems::get)
        .build()
    );

    private final Setting<Boolean> shulkers = sgShulkers.add(new BoolSetting.Builder()
        .name("shulkers")
        .description("Marks shulker boxes by what they hold.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> fillMinPercent = sgShulkers.add(new IntSetting.Builder()
        .name("fill-min-percent")
        .description("How full of the shulker items a shulker box has to be at least, a full stack in each of its 27 slots being 100.")
        .defaultValue(0)
        .range(0, 100)
        .sliderRange(0, 100)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Integer> fillMaxPercent = sgShulkers.add(new IntSetting.Builder()
        .name("fill-max-percent")
        .description("How full of the shulker items a shulker box may be at most.")
        .defaultValue(100)
        .range(0, 100)
        .sliderRange(0, 100)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Boolean> sameItem = sgShulkers.add(new BoolSetting.Builder()
        .name("same-item")
        .description("Marks a shulker box only when one item of those counting towards its fill fills same-item-percent of it on its own.")
        .defaultValue(false)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Integer> sameItemPercent = sgShulkers.add(new IntSetting.Builder()
        .name("same-item-percent")
        .description("How full of one and the same item a shulker box has to be at least, a full stack in each of its 27 slots being 100.")
        .defaultValue(50)
        .range(0, 100)
        .sliderRange(0, 100)
        .visible(() -> shulkers.get() && sameItem.get())
        .build()
    );

    private final Setting<List<Item>> shulkerItems = sgShulkers.add(new ItemListSetting.Builder()
        .name("shulker-items")
        .description("The items a shulker box is looked at for. They count together towards the fill. Empty: every item counts, and any shulker box in the fill range is marked.")
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Boolean> shulkerNewItems = sgShulkers.add(new BoolSetting.Builder()
        .name("shulker-1.19-items")
        .description("Adds every item that came after 1.12.2 (1.13 and later) to the shulker items list.")
        .defaultValue(false)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Boolean> invertFilter = sgShulkers.add(new BoolSetting.Builder()
        .name("invert-filter")
        .description("Turns the shulker filter round at the very end: the shulker boxes the other shulker settings would mark are not marked, and every other one is. With fill 60 to 100: every box less than 60% full of the shulker items, one with none of them included.")
        .defaultValue(false)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Combination> combination = sgShulkers.add(new EnumSetting.Builder<Combination>()
        .name("combination")
        .description("OR: a shulker box holding any of the shulker items is marked. AND: it has to hold every one of them.")
        .defaultValue(Combination.OR)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Set<RegistryKey<Enchantment>>> shulkerEnchantments = sgShulkers.add(new EnchantmentListSetting.Builder()
        .name("shulker-enchantments")
        .description("Enchantments a stack in a shulker box has to have to count towards its fill and the shulker items. Enchanted books count by what they store. Empty: no enchantment needed.")
        .defaultValue()
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Combination> shulkerEnchantmentCombination = sgShulkers.add(new EnumSetting.Builder<Combination>()
        .name("shulker-enchantment-combination")
        .description("OR: a stack with any of the shulker enchantments counts. AND: it has to have every one of them.")
        .defaultValue(Combination.OR)
        .visible(shulkers::get)
        .build()
    );

    private final Setting<Boolean> highlight = sgHighlight.add(new BoolSetting.Builder()
        .name("highlight")
        .description("Colours the slots of marked stacks, in every inventory screen.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> itemColor = sgHighlight.add(new ColorSetting.Builder()
        .name("item-color")
        .description("The colour of a marked item's slot.")
        .defaultValue(new SettingColor(255, 170, 0, 110))
        .visible(highlight::get)
        .build()
    );

    private final Setting<SettingColor> shulkerColor = sgHighlight.add(new ColorSetting.Builder()
        .name("shulker-color")
        .description("The colour of a marked shulker box's slot.")
        .defaultValue(new SettingColor(170, 0, 255, 110))
        .visible(highlight::get)
        .build()
    );

    private final Setting<Boolean> buttons = sgMove.add(new BoolSetting.Builder()
        .name("buttons")
        .description("Shows Take and Put buttons above the container: Take moves the marked stacks out of it, Put moves the marked stacks of the player's inventory into it.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> middleClick = sgMove.add(new BoolSetting.Builder()
        .name("middle-click")
        .description("A middle click in the container takes the marked stacks, as Take does; with shift held it puts them, as Put does. Over a shulker box or ender chest it is left to better-tooltips when that opens contents with it.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> autoTake = sgMove.add(new BoolSetting.Builder()
        .name("auto-take")
        .description("Takes the marked stacks on its own when a container opens.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> autoTakeDelay = sgMove.add(new IntSetting.Builder()
        .name("auto-take-delay")
        .description("How long after the container opened the auto-take starts, in milliseconds.")
        .defaultValue(250)
        .min(0)
        .sliderMax(2000)
        .visible(autoTake::get)
        .build()
    );

    private final Setting<Integer> delay = sgMove.add(new IntSetting.Builder()
        .name("delay")
        .description("The time between moving two stacks, in milliseconds.")
        .defaultValue(20)
        .min(0)
        .sliderMax(1000)
        .build()
    );

    private final Setting<Integer> randomDelay = sgMove.add(new IntSetting.Builder()
        .name("random-delay")
        .description("Adds a random time of up to this many milliseconds to each delay.")
        .defaultValue(50)
        .min(0)
        .sliderMax(1000)
        .build()
    );

    private final Setting<Integer> maxTake = sgMove.add(new IntSetting.Builder()
        .name("max-take")
        .description("Take moves no more shulker boxes once the player's inventory holds this many, counting every shulker box in it.")
        .defaultValue(36)
        .min(0)
        .sliderMax(36)
        .build()
    );

    //the move under way: which way, in which screen, the next slot to look at and when
    private Direction moving = null;
    private int movingSync = -1;
    private int cursor = 0;
    private long nextAt = 0;
    //the shulker boxes Take may still move: max-take less those the player's inventory held when it started,
    //counted down per click, as the inventory itself lags behind the clicks
    private int shulkersLeft = 0;
    //the container the auto-take ran for, so a resync of its contents does not start it again
    private int autoTakenSync = -1;

    public AdvancedStealer() {
        super(HighwayScanAddon.CATEGORY, "advanced-stealer", "Marks items and shulker boxes in inventories by filters and takes them out of containers or puts them in.");
    }

    public static AdvancedStealer get() {
        return Modules.get() == null ? null : Modules.get().get(AdvancedStealer.class);
    }

    @Override
    public void onActivate() {
        moving = null;
        autoTakenSync = -1;
    }

    @Override
    public void onDeactivate() {
        moving = null;
    }

    // marks

    /** The colour a slot holding this stack is drawn in, 0 for none. */
    public int highlightColor(ItemStack stack) {
        if (!isActive() || !highlight.get() || stack.isEmpty()) return 0;
        if (Utils.isShulker(stack.getItem())) return shulkerMarked(stack) ? shulkerColor.get().getPacked() : 0;
        return itemMarked(stack) ? itemColor.get().getPacked() : 0;
    }

    public boolean marked(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (Utils.isShulker(stack.getItem())) return shulkerMarked(stack);
        return itemMarked(stack);
    }

    private boolean itemMarked(ItemStack stack) {
        if (!singleItems.get()) return false;
        List<Item> wantedItems = items.get();
        boolean withNew = newItems.get();
        Set<RegistryKey<Enchantment>> wantedEnchantments = enchantments.get();
        boolean noItems = wantedItems.isEmpty() && !withNew;
        if (noItems && wantedEnchantments.isEmpty()) return false;
        if (!noItems && !listed(wantedItems, withNew, stack.getItem())) return false;
        return enchanted(stack, wantedEnchantments, enchantmentCombination.get());
    }

    //whether an item is on a list, or among the items that came after 1.12.2 when those are added to it
    private static boolean listed(List<Item> list, boolean withNew, Item item) {
        return list.contains(item) || withNew && NewItems.get().contains(item);
    }

    //whether a stack has the enchantments, any or all of them; none wanted is always true
    private static boolean enchanted(ItemStack stack, Set<RegistryKey<Enchantment>> wantedEnchantments, Combination combination) {
        if (wantedEnchantments.isEmpty()) return true;

        Object2IntMap<RegistryEntry<Enchantment>> has = new Object2IntArrayMap<>();
        Utils.getEnchantments(stack, has);
        int found = 0;
        for (RegistryKey<Enchantment> wanted : wantedEnchantments) {
            for (RegistryEntry<Enchantment> enchantment : has.keySet()) {
                if (enchantment.matchesKey(wanted)) {
                    found++;
                    break;
                }
            }
        }
        return combination == Combination.AND ? found == wantedEnchantments.size() : found > 0;
    }

    private boolean shulkerMarked(ItemStack stack) {
        if (!shulkers.get()) return false;
        //invert-filter turns the whole verdict round, last
        return shulkerFits(stack) != invertFilter.get();
    }

    //whether a shulker box fits the filters: the fill range, same-item and the shulker items
    private boolean shulkerFits(ItemStack stack) {

        List<Item> wanted = shulkerItems.get();
        boolean withNew = shulkerNewItems.get();
        boolean noItems = wanted.isEmpty() && !withNew;
        Set<RegistryKey<Enchantment>> wantedEnchantments = shulkerEnchantments.get();
        //the fill of each item that counts, in full stacks
        Map<Item, Double> present = new HashMap<>();
        double fullStacks = 0;
        ContainerComponent contents = stack.get(DataComponentTypes.CONTAINER);
        if (contents != null) {
            for (ItemStack inside : contents.iterateNonEmpty()) {
                boolean fits = (noItems || listed(wanted, withNew, inside.getItem()))
                    && enchanted(inside, wantedEnchantments, shulkerEnchantmentCombination.get());
                if (!fits) continue;
                double share = (double) inside.getCount() / inside.getMaxCount();
                present.merge(inside.getItem(), share, Double::sum);
                fullStacks += share;
            }
        }

        double percent = fullStacks * 100 / SHULKER_SLOTS;
        if (percent < fillMinPercent.get() || percent > fillMaxPercent.get()) return false;
        if (sameItem.get()) {
            double most = present.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
            if (most * 100 / SHULKER_SLOTS < sameItemPercent.get()) return false;
        }
        //no filter at all: the fill alone; enchantments alone: at least one stack that has them
        if (noItems) return wantedEnchantments.isEmpty() || !present.isEmpty();
        if (combination.get() == Combination.OR) return !present.isEmpty();
        return present.keySet().containsAll(wanted) && (!withNew || present.keySet().containsAll(NewItems.get()));
    }

    // where it works

    public boolean worksIn(ScreenHandler handler) {
        if (!isActive() || handler == null) return false;
        try {
            return screens.get().contains(handler.getType());
        } catch (UnsupportedOperationException e) {
            //the player's own inventory has no type
            return false;
        }
    }

    public boolean showButtons(ScreenHandler handler) {
        return buttons.get() && worksIn(handler);
    }

    public boolean middleClickTakes(ScreenHandler handler) {
        return middleClick.get() && worksIn(handler);
    }

    // moving

    public void take(ScreenHandler handler) {
        start(handler, Direction.TAKE, 0);
    }

    public void put(ScreenHandler handler) {
        start(handler, Direction.PUT, 0);
    }

    private void start(ScreenHandler handler, Direction direction, long wait) {
        if (!worksIn(handler)) return;
        moving = direction;
        movingSync = handler.syncId;
        cursor = 0;
        nextAt = System.currentTimeMillis() + wait;
        shulkersLeft = maxTake.get() - shulkersHeld();
    }

    @EventHandler
    private void onInventory(InventoryEvent event) {
        if (!autoTake.get() || mc.player == null) return;
        ScreenHandler handler = mc.player.currentScreenHandler;
        if (event.packet.syncId() != handler.syncId || handler.syncId == autoTakenSync || !worksIn(handler)) return;
        autoTakenSync = handler.syncId;
        start(handler, Direction.TAKE, autoTakeDelay.get());
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (moving == null) return;

        //the container closed or another one opened: the move ends with it
        ScreenHandler handler = mc.player == null ? null : mc.player.currentScreenHandler;
        if (handler == null || handler.syncId != movingSync || !(mc.currentScreen instanceof HandledScreen<?>)) {
            moving = null;
            return;
        }

        long now = System.currentTimeMillis();
        nextAt = Math.max(nextAt, now - TICK_MS);
        while (moving != null && now >= nextAt) {
            Slot slot = nextMarked(handler);
            if (slot == null) {
                moving = null;
                break;
            }
            if (Utils.isShulker(slot.getStack().getItem())) shulkersLeft -= slot.getStack().getCount();
            InvUtils.shiftClick().slotId(slot.id);
            cursor = slot.id + 1;
            nextAt += sleep();
        }
    }

    //the next slot from the cursor on with a marked stack on the side being moved from: Take empties the
    //container's slots, Put the player's
    private Slot nextMarked(ScreenHandler handler) {
        for (int i = cursor; i < handler.slots.size(); i++) {
            Slot slot = handler.slots.get(i);
            boolean playerSide = slot.inventory instanceof PlayerInventory;
            if (playerSide != (moving == Direction.PUT)) continue;
            if (!slot.hasStack() || !marked(slot.getStack())) continue;
            if (moving == Direction.TAKE && Utils.isShulker(slot.getStack().getItem()) && shulkersLeft <= 0) continue;
            return slot;
        }
        return null;
    }

    //the shulker boxes in the player's inventory, hotbar, armour and offhand slots included
    private int shulkersHeld() {
        PlayerInventory inventory = mc.player.getInventory();
        int held = 0;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (Utils.isShulker(stack.getItem())) held += stack.getCount();
        }
        return held;
    }

    private long sleep() {
        int random = randomDelay.get();
        return delay.get() + (random > 0 ? ThreadLocalRandom.current().nextInt(0, random + 1) : 0);
    }
}
