package rp.clientinspector.mixin;

import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.network.protocol.game.ServerboundSignUpdatePacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rp.clientinspector.ClientInspector;

/**
 * Two play-phase hooks. (1) The play handler overrides handleCustomPayload with its own empty body, so
 * the common-handler mixin never sees play-phase payloads; some clients re-send their brand after
 * joining, record those too. (2) The probe's sign reply arrives as an ordinary sign update for a
 * position that has no sign server-side; consume it before vanilla looks for one.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerImplMixin {
	@Inject(method = "handleCustomPayload", at = @At("HEAD"))
	private void clientinspector$capturePlayBrand(ServerboundCustomPayloadPacket packet, CallbackInfo ci) {
		if (packet.payload() instanceof BrandPayload brand) {
			ClientInspector.detector().onBrand(((ServerCommonPacketListenerImplAccessor) this).clientinspector$getConnection(), brand.brand());
		}
	}

	@Inject(method = "handleSignUpdate", at = @At("HEAD"), cancellable = true)
	private void clientinspector$captureProbeReply(ServerboundSignUpdatePacket packet, CallbackInfo ci) {
		if (ClientInspector.detector().probe().onSignUpdate((ServerGamePacketListenerImpl) (Object) this, packet)) {
			ci.cancel();
		}
	}
}
