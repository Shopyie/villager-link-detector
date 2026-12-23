package com.villagerlinkdetector.mixin;

import com.villagerlinkdetector.VillagerLinkDetector;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {
	@Inject(method = "handleSoundEvent", at = @At("TAIL"))
	private void vld$onSoundEvent(ClientboundSoundPacket packet, CallbackInfo ci) {
		VillagerLinkDetector.onSoundPacket(packet);
	}
}
