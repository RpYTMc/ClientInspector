package rp.clientinspector.test.mixin;

import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * A dedicated server ends by shutting down the worker pools of the whole process. The test's server
 * runs inside the client, which still needs them for the singleplayer world that follows, so that
 * one call is left out. Nothing else about the server is changed.
 */
@Mixin(DedicatedServer.class)
public abstract class DedicatedServerMixin {
	@Redirect(method = "stopServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/Util;shutdownExecutors()V"))
	private void clientinspectortest$keepWorkerPools() {
	}
}
