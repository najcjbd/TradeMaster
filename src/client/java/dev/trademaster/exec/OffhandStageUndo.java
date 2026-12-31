package dev.trademaster.exec;

import dev.trademaster.core.Interactions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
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

	/** Drops every pending undo; called when a new run starts so a leftover entry from
	 * an aborted run cannot swap items or change the hotbar slot mid-pipeline. */
	public static void reset() {
		PENDING.clear();
	}

	public static void defer(LocalPlayer player, int slot, ItemStack book, ItemStack displaced,
			boolean allowPlainBook) {
		if (player == null || slot < 0 || book.isEmpty()) return;
		PENDING.removeIf(p -> p.player.equals(player.getUUID()) && p.slot == slot);
		PENDING.add(new Pending(player.getUUID(), slot, book.copy(), displaced.copy(), allowPlainBook));
	}

	/** Moves a plain grindstone result book out of the staged hotbar slot when the
	 * offhand still holds the displaced item, so restoring that item cannot push the
	 * result into the offhand. No-op (false) when no other free inventory slot exists. */
	static boolean relocatePlainResult(LocalPlayer player, int stagedHotbarSlot) {
		if (player == null || player.containerMenu != player.inventoryMenu) return false;
		int target = -1;
		for (int i = 0; i < 36; i++) {
			if (i != stagedHotbarSlot && player.getInventory().getItem(i).isEmpty()) {
				target = i;
				break;
			}
		}
		if (target < 0) return false;
		// SWAP-click semantics: the hotbar index is the button; for an empty hotbar
		// target click the staged hotbar slot, for an empty main slot click that slot
		int clickedSlot = target < 9 ? 36 + stagedHotbarSlot : target;
		int button = target < 9 ? target : stagedHotbarSlot;
		it.unimi.dsi.fastutil.ints.Int2ObjectMap<net.minecraft.network.HashedStack> changed =
				new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
		player.connection.send(new net.minecraft.network.protocol.game.ServerboundContainerClickPacket(
				player.containerMenu.containerId, player.containerMenu.getStateId(),
				(short) clickedSlot, (byte) button, net.minecraft.world.inventory.ContainerInput.SWAP,
				changed, net.minecraft.network.HashedStack.EMPTY));
		return true;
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
			if (!p.player.equals(player.getUUID())) {
				it.remove();
				continue;
			}
			if (player.containerMenu != player.inventoryMenu) continue;
			if (++p.ticks > 80) {
				it.remove();
				continue;
			}
			ItemStack inSlot = player.getInventory().getItem(p.slot);
			boolean stagedBookLanded = !p.book.isEmpty()
					&& ItemStack.isSameItemSameComponents(inSlot, p.book)
					&& inSlot.getCount() <= p.book.getCount();
			boolean plainResult = p.allowPlainBook && inSlot.is(Items.BOOK);
			boolean slotOk = inSlot.isEmpty() || stagedBookLanded || plainResult;
			if (!slotOk) continue;
			ItemStack off = player.getOffhandItem();
			if (p.displaced.isEmpty()) {
				if (!off.isEmpty()) continue;
				if (!stagedBookLanded) {
					it.remove();
					continue;
				}
			} else if (!ItemStack.isSameItemSameComponents(off, p.displaced)
					|| off.getCount() != p.displaced.getCount()) {
				continue;
			}
			if (plainResult && !p.displaced.isEmpty() && !relocatePlainResult(player, p.slot)) {
				continue; // wait (bounded by p.ticks) for a slot; never swap the result into offhand
			}
			int previousSelection = player.getInventory().getSelectedSlot();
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
