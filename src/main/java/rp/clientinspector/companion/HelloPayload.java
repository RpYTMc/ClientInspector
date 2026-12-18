package rp.clientinspector.companion;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import rp.clientinspector.ClientInspector;

import java.util.UUID;

/**
 * Server to client, configuration phase: "this server runs Client Inspector, send me your mod list".
 * Only sent to clients that registered this channel, i.e. clients with the jar installed.
 *
 * @param protocol    {@link CompanionProtocol#VERSION} of the server
 * @param nonce       random per connection; the report must echo it
 * @param mode        the server's companion.mode (off, optional, required), informational
 * @param downloadUrl where players get the jar, informational
 */
public record HelloPayload(int protocol, UUID nonce, String mode, String downloadUrl) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<HelloPayload> ID = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(ClientInspector.MOD_ID, "hello"));
	public static final StreamCodec<FriendlyByteBuf, HelloPayload> CODEC = StreamCodec.ofMember(HelloPayload::write, HelloPayload::read);

	public HelloPayload {
		mode = CompanionProtocol.clip(mode, CompanionProtocol.MAX_MODE_LENGTH);
		downloadUrl = CompanionProtocol.clip(downloadUrl, CompanionProtocol.MAX_URL_LENGTH);
	}

	private void write(FriendlyByteBuf buf) {
		buf.writeVarInt(protocol);
		buf.writeUUID(nonce);
		buf.writeUtf(mode, CompanionProtocol.MAX_MODE_LENGTH);
		buf.writeUtf(downloadUrl, CompanionProtocol.MAX_URL_LENGTH);
	}

	private static HelloPayload read(FriendlyByteBuf buf) {
		return new HelloPayload(buf.readVarInt(), buf.readUUID(), buf.readUtf(CompanionProtocol.MAX_MODE_LENGTH),
				buf.readUtf(CompanionProtocol.MAX_URL_LENGTH));
	}

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return ID;
	}
}
