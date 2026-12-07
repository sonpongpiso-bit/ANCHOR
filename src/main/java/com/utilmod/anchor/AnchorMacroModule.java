package com.utilmod.anchor;

import com.google.gson.JsonObject;
import com.utilmod.UtilityMod;
import com.utilmod.crystal.CrystalModule;
import com.utilmod.mixin.MinecraftAccessor;
import com.utilmod.module.Module;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;

/**
 * Anchor Macro.
 *
 * ONE right-click press runs the whole sequence (you do not have to keep holding):
 *  - Looking at an existing respawn anchor (any held item): [charge if uncharged] -> detonate (slot 9).
 *  - Holding an anchor and looking at a block: place -> charge -> detonate (slot 9).
 * Place and charge go out in the same tick (in order), the detonation follows exactly 1 tick (50 ms) later.
 * Holding right-click never repeats the sequence; a new click is required for the next one.
 *
 * Scheduling: the press and every step are checked every rendered frame (and every tick as a fallback
 * when the HUD is hidden), with real-time deadlines, so nothing waits for a tick boundary.
 *
 * Safety: nothing is activated (and a running sequence is cancelled) while you are eating/drinking or
 * blocking with a shield, or while YOU are doing crystal work (the Crystal module is running, or you are
 * holding an end crystal as you press right-click). End crystals merely existing nearby never block it.
 *
 * All actions go through the vanilla interaction path (MultiPlayerGameMode#useItemOn): one slot sync and
 * one use-item-on packet per action, nothing extra.
 */
public final class AnchorMacroModule extends Module {
    public static final String ID = "anchor_macro";

    private enum Step { PLACE, CHARGE, DETONATE }

    private static final long TICK_NANOS = 50_000_000L;
    /** Each displayed hotbar slot stays up about one frame, so the display finishes with the real switching. */
    private static final long ANIM_HOLD_NANOS = 20_000_000L;

    // ---- config ----
    private int detonateSlot = 8;           // hotbar index (config value 9 = index 8)
    private boolean hotbarAnimation = true; // visual-only display of every real slot switch
    private boolean swingHand = true;       // vanilla sends an arm swing per successful interaction
    private int chargeDelayTicks = 0;       // place -> charge (0 = same tick, still in order)
    private int detonateDelayTicks = 1;     // charge -> detonate (1 = 50 ms)

    // ---- state ----
    private boolean wasDown;                // right-click state last time we looked (edge detection)
    private boolean holdTriggered;          // this hold already started a sequence
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private long nextStepNanos;
    private int anchorSlot = -1;            // PLACE only
    private BlockHitResult placeHit;        // PLACE only
    private BlockPos anchorPos;
    private BlockHitResult anchorHit;
    private boolean requireAim;             // existing-anchor flow: abort if the crosshair leaves the anchor

    public AnchorMacroModule() {
        super(ID, "Anchor Macro",
                "Place, charge and detonate a respawn anchor with one right-click.", true);
        // Per-frame hook (draws nothing): removes the wait for the next tick boundary.
        HudElementRegistry.attachElementBefore(VanillaHudElements.HOTBAR,
                Identifier.fromNamespaceAndPath("utilmod", "anchor_macro_frame"),
                (graphics, deltaTracker) -> {
                    if (isEnabled()) update(Minecraft.getInstance());
                });
    }

    @Override
    protected void onDisable() {
        reset();
        holdTriggered = false;
    }

    @Override
    public void loadConfig(JsonObject section) {
        if (section.has("detonateSlot") && section.get("detonateSlot").isJsonPrimitive()) {
            int slot = section.get("detonateSlot").getAsInt();
            detonateSlot = Math.max(1, Math.min(9, slot)) - 1;
        }
        if (section.has("hotbarAnimation") && section.get("hotbarAnimation").isJsonPrimitive()) {
            hotbarAnimation = section.get("hotbarAnimation").getAsBoolean();
        }
        if (section.has("swingHand") && section.get("swingHand").isJsonPrimitive()) {
            swingHand = section.get("swingHand").getAsBoolean();
        }
        // New key names on purpose: old saved tick values from earlier versions cannot override these.
        if (section.has("chargeDelayTicks") && section.get("chargeDelayTicks").isJsonPrimitive()) {
            chargeDelayTicks = Math.max(0, Math.min(10, section.get("chargeDelayTicks").getAsInt()));
        }
        if (section.has("detonateDelayTicks") && section.get("detonateDelayTicks").isJsonPrimitive()) {
            detonateDelayTicks = Math.max(0, Math.min(10, section.get("detonateDelayTicks").getAsInt()));
        }
    }

    @Override
    public void saveConfig(JsonObject section) {
        section.addProperty("detonateSlot", detonateSlot + 1);
        section.addProperty("hotbarAnimation", hotbarAnimation);
        section.addProperty("swingHand", swingHand);
        section.addProperty("chargeDelayTicks", chargeDelayTicks);
        section.addProperty("detonateDelayTicks", detonateDelayTicks);
    }

    @Override
    public void onTick(Minecraft mc) {
        update(mc); // fallback path (also the only one while the HUD is hidden)
    }

    /** Safe to call any number of times per tick / frame: press detection is edge-latched. */
    private void update(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        boolean down = mc.options.keyUse.isDown();

        if (player == null || level == null || mc.gameMode == null || mc.screen != null) {
            reset();
            wasDown = down; // avoid a phantom "press" when a screen closes while the button is held
            if (!down) holdTriggered = false;
            return;
        }

        boolean pressed = down && !wasDown;
        wasDown = down;
        if (!down) holdTriggered = false;

        if (pressed && steps.isEmpty()) {
            tryStart(mc, player, level);
        }
        if (holdTriggered && down) {
            suppressVanillaUse(mc); // held button must not let vanilla place/click more
        }
        advance(mc, player, level);
    }

    private void tryStart(Minecraft mc, LocalPlayer player, ClientLevel level) {
        // Sneaking turns block interactions into item placement, which would break charging.
        if (player.isShiftKeyDown()) return;
        if (isBusy(player, true)) return; // eating / shielding / your own crystal work: leave vanilla alone

        if (!(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;

        Inventory inventory = player.getInventory();
        BlockPos pos = hit.getBlockPos();
        BlockState state = level.getBlockState(pos);

        if (state.is(Blocks.RESPAWN_ANCHOR)) {
            // Existing anchors always take priority over placement.
            startExistingAnchor(mc, player, level, inventory, state, pos, hit);
        } else if (player.getMainHandItem().is(Items.RESPAWN_ANCHOR)) {
            startPlacement(mc, player, level, inventory, hit);
        }
    }

    /**
     * Eating/drinking, blocking with a shield, or the player's own crystal activity.
     * Checked at the start (with the held-item checks) and again before every step.
     */
    private boolean isBusy(LocalPlayer player, boolean checkHeldItems) {
        if (player.isUsingItem() || player.isBlocking()) return true; // actually eating / blocking right now

        if (checkHeldItems) {
            ItemStack main = player.getMainHandItem();
            if (main.is(Items.SHIELD) || main.has(DataComponents.CONSUMABLE)) return true; // right-click would block / eat
            if (main.is(Items.END_CRYSTAL)) return true; // right-click with a crystal in hand = crystal action
        }
        return crystalModuleActive();
    }

    /** True only while the Crystal module is actually running because of the player's own input. */
    private static boolean crystalModuleActive() {
        if (UtilityMod.modules() == null) return false;
        return UtilityMod.modules().get(CrystalModule.ID) instanceof CrystalModule crystal && crystal.isActive();
    }

    private void startExistingAnchor(Minecraft mc, LocalPlayer player, ClientLevel level, Inventory inventory,
                                     BlockState state, BlockPos pos, BlockHitResult hit) {
        boolean needsCharge = state.getValue(RespawnAnchorBlock.CHARGE) == 0;
        if (needsCharge && findInHotbar(inventory, Items.GLOWSTONE) < 0) return; // cannot charge: leave vanilla alone
        if (!detonatorUsable(inventory)) return;

        steps.clear();
        if (needsCharge) steps.add(Step.CHARGE);
        steps.add(Step.DETONATE);
        anchorPos = pos.immutable();
        anchorHit = hit;
        placeHit = null;
        anchorSlot = -1;
        requireAim = true;
        begin(mc, player, level, inventory);
    }

    private void startPlacement(Minecraft mc, LocalPlayer player, ClientLevel level, Inventory inventory,
                                BlockHitResult hit) {
        int slot = inventory.getSelectedSlot();
        if (findInHotbar(inventory, Items.GLOWSTONE) < 0 || !detonatorUsable(inventory)) return;

        ItemStack anchorStack = inventory.getItem(slot);
        BlockPlaceContext context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, anchorStack, hit);
        if (!context.canPlace()) return;
        BlockPos placedPos = context.getClickedPos();

        // Click the anchor on the same side we place against, like a real player would.
        Direction face = hit.getDirection();
        Vec3 location = Vec3.atCenterOf(placedPos)
                .add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);

        steps.clear();
        steps.add(Step.PLACE);
        steps.add(Step.CHARGE);
        steps.add(Step.DETONATE);
        anchorSlot = slot;
        placeHit = hit;
        anchorPos = placedPos.immutable();
        anchorHit = new BlockHitResult(location, face, anchorPos, false);
        requireAim = false;
        begin(mc, player, level, inventory);
    }

    private void begin(Minecraft mc, LocalPlayer player, ClientLevel level, Inventory inventory) {
        holdTriggered = true; // exactly one sequence for this click
        suppressVanillaUse(mc);
        nextStepNanos = 0L;
        runNextStep(mc, player, level, inventory);
    }

    /** Runs the next step if its deadline has passed. */
    private void advance(Minecraft mc, LocalPlayer player, ClientLevel level) {
        if (steps.isEmpty() || System.nanoTime() < nextStepNanos) return;
        runNextStep(mc, player, level, player.getInventory());
    }

    private void runNextStep(Minecraft mc, LocalPlayer player, ClientLevel level, Inventory inventory) {
        Step step = steps.pollFirst();
        if (step == null) return;

        // Validity checks before every action; any failure ends this sequence (a new click starts a new one).
        // Held items are only checked at the start: mid-sequence the hand is meant to hold anchor/glowstone.
        if (player.isShiftKeyDown() || isBusy(player, false)) { steps.clear(); return; }
        if (step != Step.PLACE) {
            if (!level.getBlockState(anchorPos).is(Blocks.RESPAWN_ANCHOR)) { steps.clear(); return; }
            if (requireAim && !(mc.hitResult instanceof BlockHitResult aim
                    && aim.getType() == HitResult.Type.BLOCK && aim.getBlockPos().equals(anchorPos))) {
                steps.clear();
                return;
            }
        }

        boolean ok = true;
        switch (step) {
            case PLACE -> {
                if (!inventory.getItem(anchorSlot).is(Items.RESPAWN_ANCHOR)) {
                    ok = false;
                } else {
                    useOnBlock(mc, player, inventory, anchorSlot, placeHit);
                    // Local rejection (e.g. entity in the way): do not send any further clicks.
                    ok = level.getBlockState(anchorPos).is(Blocks.RESPAWN_ANCHOR);
                }
            }
            case CHARGE -> {
                int glowstoneSlot = findInHotbar(inventory, Items.GLOWSTONE);
                if (glowstoneSlot < 0) {
                    ok = false;
                } else {
                    useOnBlock(mc, player, inventory, glowstoneSlot, anchorHit);
                }
            }
            case DETONATE -> {
                if (!detonatorUsable(inventory)) {
                    ok = false;
                } else {
                    useOnBlock(mc, player, inventory, detonateSlot, anchorHit);
                }
            }
        }

        if (!ok) {
            steps.clear();
            return;
        }

        int delay = step == Step.PLACE ? chargeDelayTicks : detonateDelayTicks;
        if (delay == 0 && !steps.isEmpty()) {
            runNextStep(mc, player, level, inventory); // same tick, strictly in order
        } else {
            nextStepNanos = System.nanoTime() + delay * TICK_NANOS;
        }
    }

    /**
     * Selects the slot locally and right-clicks the block through the vanilla path.
     * MultiPlayerGameMode#useItemOn syncs the selected slot (set-carried-item packet) first and then
     * sends the use-item-on packet, so the server sees the exact vanilla sequence.
     */
    private void useOnBlock(Minecraft mc, LocalPlayer player, Inventory inventory, int slot, BlockHitResult hit) {
        selectSlot(inventory, slot);
        InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        if (swingHand && result.consumesAction()) {
            player.swing(InteractionHand.MAIN_HAND);
        }
    }

    /** The single place where this module changes the real slot; every change is recorded for the display. */
    private void selectSlot(Inventory inventory, int slot) {
        int previous = inventory.getSelectedSlot();
        if (previous == slot) return;
        inventory.setSelectedSlot(slot);
        if (hotbarAnimation) {
            HotbarAnimation.recordSwitch(previous, slot, ANIM_HOLD_NANOS);
        }
    }

    /** Stops vanilla from also handling this right-click (which would double place/click). */
    private void suppressVanillaUse(Minecraft mc) {
        while (mc.options.keyUse.consumeClick()) {
            // drain queued clicks
        }
        ((MinecraftAccessor) mc).utilmod$setRightClickDelay(4);
    }

    private boolean detonatorUsable(Inventory inventory) {
        // Right-clicking with glowstone would charge instead of detonating.
        return !inventory.getItem(detonateSlot).is(Items.GLOWSTONE);
    }

    private static int findInHotbar(Inventory inventory, Item item) {
        for (int i = 0; i < 9; i++) {
            if (inventory.getItem(i).is(item)) return i;
        }
        return -1;
    }

    private void reset() {
        steps.clear();
        anchorSlot = -1;
        placeHit = null;
        anchorPos = null;
        anchorHit = null;
        requireAim = false;
    }
}
