package com.highwayscan.mixin;

import com.highwayscan.modules.AdvancedStealer;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.render.BetterTooltips;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_MIDDLE;

/**
 * advanced-stealer in the inventory screens: the marked slots coloured, the Take and Put buttons above
 * the container's top right corner (inventory-tweaks' Steal and Dump sit at its top left) with the
 * auto-take switch right of them, and the middle click that takes (puts with shift held).
 */
@Mixin(HandledScreen.class)
public abstract class AdvancedStealerScreenMixin<T extends ScreenHandler> extends Screen {
    @Shadow
    protected int x;
    @Shadow
    protected int y;
    @Shadow
    protected int backgroundWidth;
    @Shadow
    protected Slot focusedSlot;

    @Shadow
    public abstract T getScreenHandler();

    protected AdvancedStealerScreenMixin(Text title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void highwayScan$stealerButtons(CallbackInfo ci) {
        AdvancedStealer stealer = AdvancedStealer.get();
        if (stealer == null || !stealer.showButtons(getScreenHandler())) return;

        addDrawableChild(ButtonWidget.builder(Text.literal("Take"), button -> stealer.take(getScreenHandler()))
            .dimensions(x + backgroundWidth - 82, y - 22, 40, 20)
            .build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Put"), button -> stealer.put(getScreenHandler()))
            .dimensions(x + backgroundWidth - 40, y - 22, 40, 20)
            .build());
        //right of Put, past the container's edge: left of Take is inventory-tweaks' Steal and Dump
        addDrawableChild(ButtonWidget.builder(highwayScan$autoTakeLabel(stealer), button -> {
                stealer.toggleAutoTake();
                button.setMessage(highwayScan$autoTakeLabel(stealer));
            })
            .dimensions(x + backgroundWidth + 2, y - 22, 80, 20)
            .build());
    }

    private static Text highwayScan$autoTakeLabel(AdvancedStealer stealer) {
        return Text.literal("Auto-take: " + (stealer.autoTakeOn() ? "on" : "off"));
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void highwayScan$stealerMiddleClick(Click click, boolean doubled, CallbackInfoReturnable<Boolean> cir) {
        if (click.button() != GLFW_MOUSE_BUTTON_MIDDLE) return;
        AdvancedStealer stealer = AdvancedStealer.get();
        if (stealer == null || !stealer.middleClickTakes(getScreenHandler())) return;

        //better-tooltips opens a shulker box's or ender chest's contents with its key: that click is its
        ItemStack hovered = focusedSlot == null ? ItemStack.EMPTY : focusedSlot.getStack();
        boolean container = hovered.contains(DataComponentTypes.CONTAINER) || hovered.isOf(Items.ENDER_CHEST);
        if (container && Modules.get().get(BetterTooltips.class).shouldOpenContents(click)) return;

        //with shift held it puts instead, as Put does
        if (click.hasShift()) stealer.put(getScreenHandler());
        else stealer.take(getScreenHandler());
        cir.setReturnValue(true);
    }

    @Inject(method = "drawSlot", at = @At("HEAD"))
    private void highwayScan$stealerHighlight(DrawContext context, Slot slot, int mouseX, int mouseY, CallbackInfo ci) {
        AdvancedStealer stealer = AdvancedStealer.get();
        int color = stealer == null ? 0 : stealer.highlightColor(slot.getStack());
        if (color != 0) context.fill(slot.x, slot.y, slot.x + 16, slot.y + 16, color);
    }
}
