package dev.trademaster.compat;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
//? if >=26.3 {
/*import net.minecraft.network.protocol.game.ServerboundPunchPacket;*/
//?} else {
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
//?}
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;

/** Version-gated raw packet sends. */
public final class McPackets {

	/** Sends a position-only move packet. 1.21.2 added the trailing
	 * {@code horizontalCollision} flag to {@code Pos}. */
	public static void sendMovePlayerPos(ClientPacketListener connection, double x, double y, double z,
			boolean onGround, boolean horizontalCollision) {
		//? if >=1.21.2 {
		connection.send(new ServerboundMovePlayerPacket.Pos(x, y, z, onGround, horizontalCollision));
		//?} else {
		/*connection.send(new ServerboundMovePlayerPacket.Pos(x, y, z, onGround));*/
		//?}
	}

	/** Swings visibly. 26.3 removed {@code ServerboundSwingPacket}; the client now
	 * announces a main-hand swing with {@code ServerboundPunchPacket} (the only hand the
	 * server's handlePunch animates) while the local animation goes through
	 * {@code swing(hand, animation, true)}. Off-hand swings are not representable by that
	 * packet and are left to the server's use-item response. */
	public static void swing(LocalPlayer player, InteractionHand hand) {
		//? if >=26.3 {
		/*player.swing(hand, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		if (hand == InteractionHand.MAIN_HAND) {
			player.connection.send(ServerboundPunchPacket.INSTANCE);
		}*/
		//?} else {
		player.swing(hand, true);
		player.connection.send(new ServerboundSwingPacket(hand));
		//?}
	}

	/** Swings visibly WITHOUT the explicit swing packet (the pre-26.3 code path that only
	 * called swing(hand, true)). */
	public static void swingOnly(LocalPlayer player, InteractionHand hand) {
		//? if >=26.3 {
		/*player.swing(hand, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);*/
		//?} else {
		player.swing(hand, true);
		//?}
	}

	/** Sends only the swing packet. On 26.3 the main-hand equivalent is
	 * {@code ServerboundPunchPacket}; off-hand has no equivalent packet. */
	public static void sendSwingPacket(LocalPlayer player, InteractionHand hand) {
		//? if >=26.3 {
		/*if (hand == InteractionHand.MAIN_HAND) {
			player.connection.send(ServerboundPunchPacket.INSTANCE);
		}*/
		//?} else {
		player.connection.send(new ServerboundSwingPacket(hand));
		//?}
	}

	private McPackets() {}
}
