package com.villagerlinkdetector.mixin;

import com.villagerlinkdetector.VillagerLinkDetector;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Villager.class)
public class VillagerMixin {
	@Inject(method = "handleEntityEvent", at = @At("HEAD"))
	private void vld$onEntityEvent(byte id, CallbackInfo ci) {
		Villager self = (Villager) (Object) this;
		if (self.level().isClientSide()) {
			VillagerLinkDetector.onVillagerEntityEvent(self, id);
		}
	}
}
