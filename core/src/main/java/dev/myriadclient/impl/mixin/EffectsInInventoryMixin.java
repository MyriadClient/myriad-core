package dev.myriadclient.impl.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.myriadclient.impl.ui.ThemedScreens;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** An effect's card in the inventory's effect list, drawn in the theme (see ThemedScreens). */
@Mixin(targets = "net.minecraft.client.gui.screens.inventory.EffectsInInventory")
public abstract class EffectsInInventoryMixin {
	/**
	 * How far apart the cards are: 33, or less once there are more than five, when vanilla lets them overlap (fine for
	 * its flat sprites, layered-looking for the theme's bordered cards, which then fit the gap instead).
	 */
	@Inject(method = "extractEffects", at = @At("HEAD"))
	private void myriad$step(GuiGraphicsExtractor graphics, java.util.Collection<?> effects, int x, int step, int a, int b, int c, CallbackInfo ci) {
		ThemedScreens.effectStep = step;
	}

	@Inject(method = "extractEffects", at = @At("TAIL"))
	private void myriad$stepDone(GuiGraphicsExtractor graphics, java.util.Collection<?> effects, int x, int step, int a, int b, int c, CallbackInfo ci) {
		ThemedScreens.effectStep = 0;
	}

	@WrapOperation(method = "extractBackground", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V"))
	private void myriad$sprite(GuiGraphicsExtractor graphics, RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, Operation<Void> original) {
		if (!ThemedScreens.sprite(graphics, sprite, x, y, w, h)) original.call(graphics, pipeline, sprite, x, y, w, h);
	}
}
