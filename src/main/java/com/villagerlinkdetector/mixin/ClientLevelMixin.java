package com.villagerlinkdetector.mixin;

import com.villagerlinkdetector.VillagerLinkDetector;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public class ClientLevelMixin {
	@Inject(method = "setServerVerifiedBlockState", at = @At("TAIL"))
	private void vld$onServerBlockUpdate(BlockPos pos, BlockState state, int updateFlag, CallbackInfo ci) {
		VillagerLinkDetector.onBlockUpdate((ClientLevel) (Object) this, pos, state);
	}
}
