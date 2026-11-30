package com.utilmod.hovertotem;

import com.google.gson.JsonObject;
import com.utilmod.mixin.AbstractContainerScreenAccessor;
import com.utilmod.module.Module;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Hover Totem.
 * - Opening the inventory selects hotbar slot 9 (config: selectSlotOnOpen).
 * - Hovering a totem performs exactly ONE transfer into ONE empty hand:
 *     offhand has no totem                      -> hovered totem goes to the offhand,
 *     else mainhand (selected slot) has no totem -> hovered totem goes to the mainhand,
 *     else (both hands have totems)              -> nothing.
 * A single totem is never moved into both hands. After a transfer, further transfers wait a couple of ticks
 * and re-read the real inventory state first, so repeated hover detection cannot cause duplicate actions.
 * All moves are vanilla SWAP clicks through MultiPlayerGameMode, so the server gets normal container-click packets.
 */
public final class HoverTotemModule extends Module {
    public static final String ID = "hover_totem";

    private static final int HOTBAR_FIRST_MENU_SLOT = 36; // menu slots 36..44 = hotbar 1..9
    private static final int OFFHAND_MENU_SLOT = 45;
    private static final int OFFHAND_BUTTON = 40;
    /** Ticks to wait after a transfer before the next one (lets the server confirm / correct the state). */
    private static final int TRANSFER_COOLDOWN_TICKS = 2;

    private boolean selectSlotOnOpen = true;
    private boolean inventoryWasOpen;
    private int tickCounter;
    private int lastTransferTick = -100;

    public HoverTotemModule() {
        super(ID, "Hover Totem",
                "Hover a totem in your inventory to move it to an empty hand (offhand first, then mainhand).", true);
    }

    @Override
    protected void onDisable() {
        inventoryWasOpen = false;
    }

    @Override
    public void loadConfig(JsonObject section) {
        if (section.has("selectSlotOnOpen") && section.get("selectSlotOnOpen").isJsonPrimitive()) {
            selectSlotOnOpen = section.get("selectSlotOnOpen").getAsBoolean();
        }
    }

    @Override
    public void saveConfig(JsonObject section) {
        section.addProperty("selectSlotOnOpen", selectSlotOnOpen);
    }

    @Override
    public void onTick(Minecraft mc) {
        tickCounter++;

        LocalPlayer player = mc.player;
        if (player == null || mc.gameMode == null || !(mc.screen instanceof InventoryScreen screen)) {
            inventoryWasOpen = false;
            return;
        }

        if (!inventoryWasOpen) {
            inventoryWasOpen = true;
            lastTransferTick = -100;
            if (selectSlotOnOpen) {
                Inventory inventory = player.getInventory();
                if (inventory.getSelectedSlot() != 8) {
                    inventory.setSelectedSlot(8); // synced by the game's normal per-tick slot sync
                }
            }
        }

        if (tickCounter - lastTransferTick < TRANSFER_COOLDOWN_TICKS) return;

        Slot hovered = ((AbstractContainerScreenAccessor) screen).utilmod$getHoveredSlot();
        if (hovered == null || !isTotem(hovered.getItem())) return;

        int index = hovered.index;
        if (index < 9 || index > 44) return; // main inventory + hotbar only

        // Re-read the real inventory state right now (never a cached value).
        InventoryMenu menu = player.inventoryMenu;
        int selected = player.getInventory().getSelectedSlot();
        int mainhandMenuSlot = HOTBAR_FIRST_MENU_SLOT + selected;
        boolean offhandHasTotem = isTotem(menu.getSlot(OFFHAND_MENU_SLOT).getItem());
        boolean mainhandHasTotem = isTotem(menu.getSlot(mainhandMenuSlot).getItem());

        if (!offhandHasTotem) {
            transfer(mc, player, menu, index, OFFHAND_BUTTON);          // offhand first
        } else if (!mainhandHasTotem) {
            transfer(mc, player, menu, index, selected);                // then mainhand (selected hotbar slot)
        }
        // both hands already hold totems: do nothing
    }

    /** Exactly one vanilla swap click; marks the cooldown so the next transfer re-reads the real state. */
    private void transfer(Minecraft mc, LocalPlayer player, InventoryMenu menu, int menuSlot, int button) {
        mc.gameMode.handleContainerInput(menu.containerId, menuSlot, button, ContainerInput.SWAP, player);
        lastTransferTick = tickCounter;
    }

    private static boolean isTotem(ItemStack stack) {
        return stack.is(Items.TOTEM_OF_UNDYING);
    }
}
