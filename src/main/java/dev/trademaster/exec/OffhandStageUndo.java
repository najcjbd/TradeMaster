package dev.trademaster.exec;

import dev.trademaster.core.Interactions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import dev.trademaster.compat.McItem;
import dev.trademaster.compat.McPlayer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/** Finishes the reverse of a raw offhand staging swap that was still in flight when the
 * depositor or grindstone recycler aborted. The swap packet has no client prediction: the
 * aborting code still sees the pre-swap state, so it cannot send the undo yet. This queue
 * watches for the server sync (staged book in the hotbar slot / displaced item in the
 * offhand) and swaps the displaced item back once it lands. */
public final class OffhandStageUndo {

	private static final class Pending {
		final UUID player;
		final int slot;
		final ItemStack book;
		final ItemStack displaced;
		final boolean allowPlainBook;
		int ticks = 0;

		Pending(UUID player, int slot, ItemStack book, ItemStack displaced, boolean allowPlainBook) {
			this.player = player;
			this.slot = slot;
			this.book = book;
			this.displaced = displaced;
			this.allowPlainBook = allowPlainBook;
		}
	}

	private static final List<Pending> PENDING = new ArrayList<>();

	public static void defer(LocalPlayer player, int slot, ItemStack book, ItemStack displaced,
			boolean allowPlainBook) {
		if (player == null || slot < 0 || book.isEmpty() || displaced.isEmpty()) return;
		PENDING.removeIf(p -> p.player.equals(player.getUUID()) && p.slot == slot);
		PENDING.add(new Pending(player.getUUID(), slot, book.copy(), displaced.copy(), allowPlainBook));
	}

	/** Drives deferred undos; called every client tick (also while the pipeline is idle). */
	public static void tick(Minecraft mc) {
		if (PENDING.isEmpty()) return;
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null) {
			PENDING.clear();
			return;
		}
		Iterator<Pending> it = PENDING.iterator();
		while (it.hasNext()) {
			Pending p = it.next();
			if (!p.player.equals(player.getUUID()) || ++p.ticks > 80) {
				it.remove();
				continue;
			}
			if (player.containerMenu != player.inventoryMenu) continue;
			ItemStack inSlot = player.getInventory().getItem(p.slot);
			boolean slotOk = inSlot.isEmpty()
					|| (McItem.sameItemSameComponents(inSlot, p.book) && inSlot.getCount() <= p.book.getCount())
					|| (p.allowPlainBook && inSlot.is(Items.BOOK));
			ItemStack off = player.getOffhandItem();
			boolean offOk = McItem.sameItemSameComponents(off, p.displaced) && off.getCount() == p.displaced.getCount();
			if (!slotOk || !offOk) continue;
			int previousSelection = McPlayer.selectedSlot(player);
			if (previousSelection != p.slot) Interactions.selectHotbarSlot(player, p.slot);
			player.connection.send(new ServerboundPlayerActionPacket(
					ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
					BlockPos.ZERO, Direction.DOWN));
			if (previousSelection != p.slot) Interactions.selectHotbarSlot(player, previousSelection);
			it.remove();
		}
	}

	private OffhandStageUndo() {}
}
