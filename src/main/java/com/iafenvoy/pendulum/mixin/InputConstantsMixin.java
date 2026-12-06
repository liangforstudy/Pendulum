package com.iafenvoy.pendulum.mixin;

import com.iafenvoy.pendulum.util.VirtualKeys;
import com.mojang.blaze3d.platform.InputConstants;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Makes keys held by Pendulum ({@link VirtualKeys}) count as down wherever Minecraft polls the
 * keyboard: Screen.hasShiftDown/hasControlDown/hasAltDown (Shift+click in inventories,
 * "hold Shift" tooltips), Forge/NeoForge key modifiers, and F3 debug combos.
 * Loaded from pendulum.input.mixins.json, which every loader uses (Forge included).
 */
@Mixin(InputConstants.class)
public class InputConstantsMixin {
    @Inject(method = "isKeyDown", at = @At("HEAD"), cancellable = true)
    private static void pendulum$virtualKeys(long window, int key, CallbackInfoReturnable<Boolean> cir) {
        if (VirtualKeys.isHeld(key)) cir.setReturnValue(true);
    }
}
