package dev.trademaster.compat;

import dev.trademaster.compat.McPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/**
 * Version-gated player/inventory accessors.
 *
 * <p>26.1 renamed the hotbar selection API on {@code Inventory} ({@code selected} /
 * {@code getSelected()} / {@code setSelectedHotbarSlot} became {@code getSelectedSlot()} /
 * {@code getSelectedItem()} / {@code setSelectedSlot()}), renamed the chat line
 * ({@code displayClientMessage} -&gt; {@code sendSystemMessage}) and added
 * {@code isWithinBlockInteractionRange}. All are hidden here.
 */
public final class McPlayer {

	/** The selected hotbar slot (0-8). */
	public static int selectedSlot(Player player) {
		//? if >=1.21.5 {
		/*return player.getInventory().getSelectedSlot();*/
		//?} else {
		return player.getInventory().selected;
		//?}
	}

	/** Selects a hotbar slot (0-8). */
	public static void setSelectedSlot(Player player, int slot) {
		//? if >=1.21.5 {
		/*player.getInventory().setSelectedSlot(slot);*/
		//?} else {
		player.getInventory().selected = slot;
		//?}
	}

	/** The stack in the selected hotbar slot. */
	public static ItemStack selectedItem(Player player) {
		//? if >=1.21.5 {
		/*return player.getInventory().getSelectedItem();*/
		//?} else {
		return player.getInventory().getSelected();
		//?}
	}

	/** Sends a chat/action-bar line to the player (client-side). */
	public static void sendSystemMessage(Player player, Component message) {
		//? if >=26.1 {
		/*player.sendSystemMessage(message);*/
		//?} else {
		player.displayClientMessage(message, false);
		//?}
	}

	/** Whether {@code pos} is within the player's block reach. 26.1 renamed
	 * {@code canInteractWithBlock}; 1.21+ checks the eye-to-block shape with a range
	 * buffer. 1.19-1.20's server allows eye-to-center <= 6 blocks, while 1.18.2's
	 * server uses (feet + 1.5) to center <= 6; reproduce those exact server limits so
	 * a pre-click gate never permits an interaction the server will reject. */
	public static boolean withinBlockInteractionRange(Player player, BlockPos pos, double range) {
		//? if >=26.1 {
		/*return player.isWithinBlockInteractionRange(pos, range);*/
		//?} elif >=1.21 {
		return player.canInteractWithBlock(pos, range);
		//?} elif >=1.19 {
		/*net.minecraft.world.phys.Vec3 center = net.minecraft.world.phys.Vec3.atCenterOf(pos);
		return player.getEyePosition().distanceToSqr(center) <= 36.0;*/
		//?} else {
		/*net.minecraft.world.phys.Vec3 center = net.minecraft.world.phys.Vec3.atCenterOf(pos);
		net.minecraft.world.phys.Vec3 legacyEye = new net.minecraft.world.phys.Vec3(
				player.getX(), player.getY() + 1.5, player.getZ());
		return legacyEye.distanceToSqr(center) <= 36.0;*/
		//?}
	}

	/** Whether the player has infinite building materials (creative). 1.20.5 renamed
	 * {@code isCreative} to {@code hasInfiniteMaterials}. */
	public static boolean hasInfiniteMaterials(Player player) {
		//? if >=1.20.5 {
		return player.hasInfiniteMaterials();
		//?} else {
		/*return player.isCreative();*/
		//?}
	}

	private McPlayer() {}
}
