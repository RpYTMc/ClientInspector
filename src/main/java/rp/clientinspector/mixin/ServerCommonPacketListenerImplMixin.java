package rp.clientinspector.mixin;

import net.minecraft.network.Connection;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rp.clientinspector.ClientInspector;

/**
 * Vanilla throws the client brand away (the handler body is empty) and Fabric API keeps it only in
 * an internal class, so capture it here. The client sends it as the first custom payload of the
 * configuration phase, on the netty thread.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerCommonPacketListenerImplMixin {
	@Shadow
	@Final
	protected Connection connection;

	@Inject(method = "handleCustomPayload", at = @At("HEAD"))
	private void clientinspector$captureBrand(ServerboundCustomPayloadPacket packet, CallbackInfo ci) {
		if (packet.payload() instanceof BrandPayload brand) {
			ClientInspector.detector().onBrand(connection, brand.brand());
		}
	}
}
