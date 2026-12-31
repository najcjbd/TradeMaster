package dev.trademaster.mixin;

import dev.trademaster.compat.VisibleTradersCompat;
import dev.trademaster.detection.DetectionHub;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.MenuType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Event detection channel, part 2: the merchant offers have been applied to
 * the open menu. Injection point deliberately differs from LPCTools'
 * WrapOperation on {@code setCanRestock} to avoid conflicts when both mods
 * are installed.
 */
@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {

	/** Bundled packets reach the vanilla handler directly (bypassing ConnectionMixin):
	 * suppress a merchant screen here too so PACKET-mode detection works through bundles. */
	@Inject(method = "handleOpenScreen", at = @At("HEAD"), cancellable = true)
	private void tradeMaster$onOpenScreen(ClientboundOpenScreenPacket packet, CallbackInfo ci) {
		if (packet.getType() != MenuType.MERCHANT) return;
		DetectionHub.ScreenInterception interception = DetectionHub.screenInterception();
		if (!interception.suppress()) return;
		int id = packet.getContainerId();
		DetectionHub.onMerchantScreenSuppressed(interception.hub(), id);
		((ClientPacketListener) (Object) this).send(new ServerboundContainerClosePacket(id));
		ci.cancel();
	}

	/** Bundled offers bypass ConnectionMixin's channelRead0; feed the PACKET channel here
	 * as well (DetectionHub ignores a duplicate feed via gotPacket). */
	@Inject(method = "handleMerchantOffers", at = @At("TAIL"))
	private void tradeMaster$onMerchantOffersHandled(ClientboundMerchantOffersPacket packet, CallbackInfo ci) {
		DetectionHub.onOffersPacket(packet.getOffers(), packet.getContainerId(), packet.getVillagerLevel());
		var client = Minecraft.getInstance();
		// vanilla discards packets whose containerId mismatches but still returns
		// normally, so the TAIL fires too: re-apply vanilla's own check, otherwise
		// a stale packet would deliver the trader's pre-reroll offers
		if (client.player != null && client.player.containerMenu instanceof MerchantMenu menu
				&& packet.getContainerId() == menu.containerId) {
			DetectionHub.onMerchantMenuOffersUpdated(menu);
		}
	}

	//? if >=1.20.5 {
	/** Bundled custom payloads bypass ConnectionMixin too: keep the VisibleTraders probe
	 * working when its marker arrives inside a bundle. */
	@Inject(method = "handleCustomPayload", at = @At("HEAD"))
	private void tradeMaster$onCustomPayload(net.minecraft.network.protocol.common.custom.CustomPacketPayload payload,
			CallbackInfo ci) {
		if (payload != null && payload.type() != null) {
			VisibleTradersCompat.onServerPayload(payload.type().id().toString());
		}
	}
	//?}
}
