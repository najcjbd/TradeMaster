package dev.trademaster.gui;

import dev.trademaster.compat.McEditBox;
import dev.trademaster.compat.McInput;
import dev.trademaster.compat.McPlayer;
import dev.trademaster.compat.McRegistry;
import dev.trademaster.compat.McRender;
import dev.trademaster.compat.McSound;
import dev.trademaster.compat.McGraphics;
import dev.trademaster.compat.McWidget;
import dev.trademaster.compat.McText;
import dev.trademaster.config.EnchantmentTarget;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.exec.EnchantmentNamer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
//? if >=1.20 {
import net.minecraft.client.gui.GuiGraphics;
//?}
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
//? if >=26.1 {
/*import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;*/
//?}
import net.minecraft.core.Registry;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.enchantment.Enchantment;

public class EnchantmentEntry extends AbstractSelectionList.Entry<EnchantmentEntry> {

	public final ResourceLocation id;
	public final Enchantment enchantment;
	public final String translationKey;
	public final EditBox maxPriceField;
	public final EditBox levelField;
	/** Keystroke flags for B4: parsed, clamped and persisted once on focus loss. */
	private boolean priceDirty = false;
	private boolean levelDirty = false;
	/** Set by the scroll path: the fields were blurred INVOLUNTARILY, so the render
	 * commit must hold off until a deliberate interaction (or flushEdits at close).
	 * The draft is kept (levelDirty/priceDirty stay true), so a scroll cannot write a
	 * half-typed value and cannot lose it either. */
	private boolean deferCommit = false;
	private int x, y, entryWidth, entryHeight;
	/** Redraw cache: extractContent runs for every visible row on every frame, so the
	 * marked-name literal and its width are rebuilt only when the enable flag flips. */
	private @Nullable Boolean cachedMarked = null;
	private Component markedName = McText.empty();
	private int markedWidth = 0;
	/** Constant for the row's whole life: its id string, never changes. */
	private final Component idText;
	/** "Max <roman>" is constant for the row's life, but it is resolved lazily on the
	 * first frame: building it in the constructor could read a not-yet-loaded registry. */
	private @Nullable Component maxLevelText;
	private String maxLevelRaw = "";
	private @Nullable Integer cachedMinLevel = null;
	private Component minPriceText = McText.empty();
	private String minPriceRaw = "";

	public EnchantmentEntry(ResourceLocation id) {
		this.id = id;
		this.idText = McText.literal(id.toString());
		Registry<Enchantment> registry = enchantmentRegistry();
		this.enchantment = registry == null ? null : McRegistry.value(registry, id);
		this.translationKey = "enchantment." + id.getNamespace() + "." + id.getPath();

		EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(id);
		int level = target == null ? editableMaxLevel() : target.level();
		int maxPrice = target == null ? 64 : target.maxPrice();

		this.maxPriceField = new EditBox(Minecraft.getInstance().font, 0, 0, 24, 14, McText.literal("price"));
		this.maxPriceField.setMaxLength(2);
		McEditBox.setValue(this.maxPriceField, String.valueOf(maxPrice));
		// keystrokes only mark the field dirty; commit happens once on focus
		// loss in extractContent, instead of saving the config per keystroke
		this.maxPriceField.setResponder(text -> this.priceDirty = true);

		this.levelField = new EditBox(Minecraft.getInstance().font, 0, 0, 14, 14, McText.literal("level"));
		// 2 chars: stored levels >= 10 (datapack/mod enchantments) must display
		// fully, or the focus-loss reconciliation loops with a save every frame
		this.levelField.setMaxLength(2);
		McEditBox.setValue(this.levelField, String.valueOf(level));
		this.levelField.setResponder(text -> this.levelDirty = true);
	}

	private static Registry<Enchantment> enchantmentRegistry() {
		Minecraft client = Minecraft.getInstance();
		if (client.level == null) return null;
		return McRegistry.enchantments(client.level);
	}

	private int maxLevel() {
		return this.enchantment == null ? 1 : this.enchantment.getMaxLevel();
	}

	/** The level field holds 2 digits; anything higher truncates the display and
	 * spins the focus-loss reconciliation forever, so bound stored values at 99. */
	private int editableMaxLevel() {
		return Math.min(maxLevel(), 99);
	}

	private boolean enabled() {
		EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(this.id);
		return target != null && target.enabled();
	}

	public boolean setEnabled(boolean enabled) {
		// Select All and repeated clicks: no state change, no guard/message/save
		if (enabled() == enabled) return false;
		EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(this.id);
		if (target == null) {
			if (this.enchantment == null) return false; // no registry: cannot build a sane default
			target = new EnchantmentTarget(this.id, false, editableMaxLevel(), 64);
		}
		if (enabled) {
			// enabling can introduce a name/alias that the deduction index cannot
			// attribute (it drops every name shared by two ids): refuse instead of
			// silently breaking named-villager deduction for both sides
			String conflict = AliasListWidget.enableConflict(target);
			if (conflict != null) {
				Minecraft mc = Minecraft.getInstance();
				if (mc.player != null) {
					McPlayer.sendSystemMessage(mc.player, McText.literal("[Trade Master] ")
							.append(McText.translatable(conflict)
									.withStyle(net.minecraft.ChatFormatting.RED)));
				}
				return false;
			}
			// AFTER the gate (a refused enable must not persist a raised cap): a cap
			// lowered below the effective minimum while the charged-price basis was on
			// is unmatchable now, so lift it on enable
			int floor = Math.min(64, TradeMasterConfig.INSTANCE.minimumEditablePrice(this.id, target.level()));
			if (target.maxPrice() < floor) {
				target = target.withMaxPrice(floor);
				McEditBox.setValue(this.maxPriceField, String.valueOf(floor));
			}
		}
		if (!enabled) {
			// hidden fields must not keep focus: charTyped only checks isFocused,
			// so a focused invisible field would silently accept keystrokes
			this.maxPriceField.setFocused(false);
			this.levelField.setFocused(false);
		}
		TradeMasterConfig.INSTANCE.enchantments.put(this.id, target.withEnabled(enabled));
		TradeMasterConfig.INSTANCE.save();
		return true;
	}

	public void resetToDefault() {
		if (this.enchantment == null) return; // registry unavailable: reset would store level 1
		TradeMasterConfig.INSTANCE.enchantments.put(this.id,
				new EnchantmentTarget(this.id, false, editableMaxLevel(), 64));
		McEditBox.setValue(this.maxPriceField, "64");
		McEditBox.setValue(this.levelField, String.valueOf(editableMaxLevel()));
		TradeMasterConfig.INSTANCE.save();
	}

	private static Integer parseIntSafe(String value) {
		if (value == null || value.isEmpty()) return null;
		try {
			return Integer.parseInt(value);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/** Commits in-flight field edits to the config (R20-2). extractContent commits
	 * on focus loss, but the close paths (ESC, Save/Start/Stop buttons, tab
	 * switch) tear the widgets down without another render pass — call this
	 * first or the keystrokes are silently discarded. */
	public void flushEdits() {
		if (!this.priceDirty && !this.levelDirty) return;
		EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(this.id);
		if (target == null) {
			this.priceDirty = false;
			this.levelDirty = false;
			return;
		}
		if (this.levelDirty) {
			target = commitLevel(target);
			this.levelDirty = false;
		}
		if (this.priceDirty) {
			commitPrice(target);
			this.priceDirty = false;
		}
	}

	/** Drops both fields' focus when the entry scrolls off-screen: an invisible
	 * focused field would keep swallowing keyboard input. The draft is neither
	 * committed (a scroll must not write a half-typed value) nor discarded (it still
	 * lands at a deliberate interaction or flushEdits at close) — the render commit
	 * holds off while {@link #deferCommit} is set. */
	void clearFieldFocus() {
		this.levelField.setFocused(false);
		this.maxPriceField.setFocused(false);
		this.deferCommit = true;
	}

	/** A deliberate click outside this entry's fields drops their focus. Unlike
	 * {@link #clearFieldFocus()} this does NOT set deferCommit: the draft is
	 * committed by the next render pass, as for any normal focus change. */
	void blurForClick() {
		this.levelField.setFocused(false);
		this.maxPriceField.setFocused(false);
	}

	/** A deliberate interaction (a click in the list) ends the scroll-deferral, so the
	 * render commit may apply the draft again. */
	void clearDeferCommit() {
		this.deferCommit = false;
	}

	private EnchantmentTarget commitLevel(EnchantmentTarget target) {
		Integer levelValue = parseIntSafe(this.levelField.getValue());
		// registry unavailable (e.g. main menu): committing would silently
		// downgrade a stored level >= maxLevel() and persist it
		if (levelValue != null && this.enchantment != null) {
			int newLevel = Mth.clamp(levelValue, 1, editableMaxLevel());
			// raising the level raises the effective minimum price (only when the
			// price slot charges emeralds and discounted pricing is off): lift the
			// stored price with it, otherwise the target can never match
			int newPrice = Math.min(64, Math.max(target.maxPrice(), minEditablePrice(newLevel)));
			if (newLevel != target.level() || newPrice != target.maxPrice()) {
				target = target.withLevel(newLevel).withMaxPrice(newPrice);
				TradeMasterConfig.INSTANCE.enchantments.put(this.id, target);
				TradeMasterConfig.INSTANCE.save();
			}
		}
		return target;
	}

	private EnchantmentTarget commitPrice(EnchantmentTarget target) {
		Integer price = parseIntSafe(this.maxPriceField.getValue());
		if (price != null) {
			// the effective minimum can exceed 64 for high-level treasures; Mth.clamp
			// with min>max would then return min and store >64
			int clamped = Mth.clamp(price, Math.min(minEditablePrice(target.level()), 64), 64);
			if (clamped != target.maxPrice()) {
				target = target.withMaxPrice(clamped);
				TradeMasterConfig.INSTANCE.enchantments.put(this.id, target);
				TradeMasterConfig.INSTANCE.save();
			}
		}
		return target;
	}

	/** Lowest max price the user may enter (see TradeMasterConfig.minimumEditablePrice):
	 * 1 for a non-emerald price slot or charged-price matching, the vanilla formula
	 * otherwise. */
	private int minEditablePrice(int level) {
		return TradeMasterConfig.INSTANCE.minimumEditablePrice(this.id, level);
	}

	// 26.1 replaced Entry.render(GuiGraphics,int,int,int,int,int,int,int,boolean,float) with
	// Entry.extractContent(...): the row geometry is passed as render() arguments on
	// <=1.21.11 but read from the entry on 26.1+. Both stash it into this.x/y/entryWidth/
	// entryHeight and delegate to drawRow.
	//? if >=26.1 {
	/*@Override
	public void extractContent(GuiGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
		this.x = this.getX();
		this.y = this.getY();
		this.entryWidth = this.getWidth();
		this.entryHeight = this.getHeight();
		drawRow(new McGraphics(context), mouseX, mouseY, deltaTicks);
	}*/
	//?} elif >=1.20 {
	@Override
	public void render(GuiGraphics context, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
		this.x = left;
		this.y = top;
		this.entryWidth = width;
		this.entryHeight = height + 4;
		drawRow(new McGraphics(context), mouseX, mouseY, deltaTicks);
	}
	//?} else {
	/*@Override
	public void render(com.mojang.blaze3d.vertex.PoseStack context, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
		this.x = left;
		this.y = top;
		this.entryWidth = width;
		this.entryHeight = height + 4;
		drawRow(new McGraphics(context), mouseX, mouseY, deltaTicks);
		}*/
	//?}

	private void drawRow(McGraphics context, int mouseX, int mouseY, float deltaTicks) {
		Font font = Minecraft.getInstance().font;
		boolean enabled = enabled();

		EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(this.id);
		if (target == null) {
			// registry entry vanished and nothing is stored: keep the row readable
			// instead of a blank strip that silently swallows every interaction
			if (this.enchantment == null) {
				context.fill(this.x, this.y, this.x + this.entryWidth, this.y + this.entryHeight - 4, 0x1AC7C0C0);
				context.drawString(font, McText.literal("[ ] " + EnchantmentNamer.displayName(this.id, this.translationKey)
								+ " (" + McText.translatable("trademaster.settings.enchantment_unavailable").getString() + ")"),
						this.x + 4, this.y + 4, 0xFF808080);
				context.drawString(font, McText.literal(this.id.toString()), this.x + 4, this.y + 12, 0xFF808080);
			}
			return;
		}

		// Commit once on focus loss (B4): while focused, keystrokes only edit the
		// text. Not dirty means no keystroke since the last pass, so the config is
		// authoritative (e.g. a mouse scroll changed it under a focused field).
		// deferCommit holds it off after an INVOLUNTARY (scroll) blur.
		if (!this.levelField.isFocused() && !this.deferCommit) {
			if (this.levelDirty) target = commitLevel(target);
			if (!this.levelField.getValue().equals(String.valueOf(target.level()))) {
				McEditBox.setValue(this.levelField, String.valueOf(target.level()));
			}
			this.levelDirty = false;
		}
		if (!this.maxPriceField.isFocused() && !this.deferCommit) {
			// reassign: the commit may clamp the price, and the stale target
			// would make the field reset to the pre-clamp value for one frame
			if (this.priceDirty) target = commitPrice(target);
			if (!this.maxPriceField.getValue().equals(String.valueOf(target.maxPrice()))) {
				McEditBox.setValue(this.maxPriceField, String.valueOf(target.maxPrice()));
			}
			this.priceDirty = false;
		}

		int color = enabled ? 0x3F00FF00 : 0x1AC7C0C0;
		context.fill(this.x, this.y, this.x + this.entryWidth, this.y + this.entryHeight - 4, color);

		// cached: this runs for every visible row on every frame
		if (this.cachedMarked == null || this.cachedMarked != enabled) {
			this.cachedMarked = enabled;
			String name = EnchantmentNamer.displayName(this.id, this.translationKey);
			this.markedName = McText.literal((enabled ? "[x] " : "[ ] ") + name);
			this.markedWidth = font.width(this.markedName);
		}
		context.drawString(font, this.markedName, this.x + 4, this.y + 4, 0xFFFFFFFF);
		context.drawString(font, this.idText, this.x + 4, this.y + 12, 0xFF808080);

		int right = this.x + this.entryWidth;
		int minPrice = minEditablePrice(target.level());
		// level-dependent, so cached against the level the row last drew with
		if (this.cachedMinLevel == null || this.cachedMinLevel != minPrice) {
			this.cachedMinLevel = minPrice;
			this.minPriceRaw = "Min $" + minPrice;
			this.minPriceText = McText.literal(this.minPriceRaw);
		}
		if (this.maxLevelText == null) {
			this.maxLevelRaw = "Max " + EnchantmentNamer.romanNumerals(maxLevel());
			this.maxLevelText = McText.literal(this.maxLevelRaw);
		}
		String minPriceText = this.minPriceRaw;
		String maxLevelText = this.maxLevelRaw;
		// Anchored to the field block instead of the old fixed right-200/-140: those
		// spilled past the row's left edge on a narrow (Android/FCL) screen. Drawn
		// only when they clear the name, so the two never overlap.
		int fieldsLeft = right - 78;
		int minPriceX = fieldsLeft - font.width(minPriceText);
		int maxLevelX = minPriceX - 6 - font.width(maxLevelText);
		int nameRight = this.x + 4 + this.markedWidth;
		if (maxLevelX >= nameRight + 4) {
			context.drawString(font, this.maxLevelText, maxLevelX, this.y + 6, 0xFFC0C0C0);
			// effective minimum above the 64 emerald cap: the target can never match
			context.drawString(font, this.minPriceText, minPriceX, this.y + 6,
					minPrice > 64 ? 0xFFFF5555 : 0xFFC0C0C0);
		}

		this.maxPriceField.setVisible(enabled);
		this.levelField.setVisible(enabled);
		if (!enabled) {
			// an invisible field must not keep focus: the list routes keys by
			// isFocused() only, so a row disabled mid-session (autoDisableAfterLock)
			// would otherwise keep editing a hidden value that flushEdits persists
			if (this.maxPriceField.isFocused()) this.maxPriceField.setFocused(false);
			if (this.levelField.isFocused()) this.levelField.setFocused(false);
		}
		if (enabled) {
			McRender.pushPose(context);
			int maxPriceX = right - 28;
			int levelX = maxPriceX - 34;
			context.drawString(font, McText.literal("L:"), levelX - 10, this.y + 4, 0xFFFFFFFF);
			context.drawString(font, McText.literal("$:"), maxPriceX - 10, this.y + 4, 0xFFFFFFFF);
			this.levelField.setX(levelX);
			McWidget.setY(this.levelField, this.y + 1);
			context.renderWidget(this.levelField, mouseX, mouseY, deltaTicks);
			this.maxPriceField.setX(maxPriceX);
			McWidget.setY(this.maxPriceField, this.y + 1);
			context.renderWidget(this.maxPriceField, mouseX, mouseY, deltaTicks);
			McRender.popPose(context);
		}
	}

	//? if >=26.1 {
	/*@Override
	public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
		if (click.button() != McInput.primaryClickButton()) return false;
		return handleMouseClicked(click.x(), click.y());
	}*/
	//?} else {
	@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		if (button != McInput.primaryClickButton()) return false;
		return handleMouseClicked(mouseX, mouseY);
	}
	//?}

	private boolean handleMouseClicked(double mouseX, double mouseY) {
		boolean inRowY = mouseY > this.y && mouseY < this.y + this.entryHeight - 4;
		int right = this.x + this.entryWidth;
		// touch halo around the tiny level/price boxes (14x14 / 24x14): a tap
		// drifting a few pixels used to fall into the toggle zone 2px left of
		// the level box and silently disable the enchantment. Halos butt
		// against each other and the toggle zone so no pixel is a dead zone.
		if (inRowY && enabled()) {
			if (mouseX >= right - 66 && mouseX <= right - 44) {
				focusField(this.levelField);
				return true;
			}
			if (mouseX > right - 44 && mouseX <= right) {
				focusField(this.maxPriceField);
				return true;
			}
		}
		// toggle zone ends exactly where the level halo starts: overlapping it
		// let one tap focus the field AND toggle the entry off
		if (mouseX > this.x && mouseX < right - 66 && inRowY) {
			// registry gone, nothing stored: there is nothing to toggle — no sound
			if (this.enchantment == null && TradeMasterConfig.INSTANCE.enchantments.get(this.id) == null) {
				return false;
			}
			if (setEnabled(!enabled())) McSound.playButtonClick();
			return true;
		}
		return false;
	}

	private void focusField(EditBox field) {
		this.maxPriceField.setFocused(field == this.maxPriceField);
		this.levelField.setFocused(field == this.levelField);
	}

	@Override
	public void mouseMoved(double mouseX, double mouseY) {
		this.maxPriceField.mouseMoved(mouseX, mouseY);
		this.levelField.mouseMoved(mouseX, mouseY);
	}

	//? if >=26.1 {
	/*@Override
	public boolean mouseReleased(MouseButtonEvent click) {
		return this.maxPriceField.mouseReleased(click) || this.levelField.mouseReleased(click);
	}*/
	//?} else {
	@Override
	public boolean mouseReleased(double mouseX, double mouseY, int button) {
		return McInput.mouseReleased(this.maxPriceField, mouseX, mouseY, button)
				|| McInput.mouseReleased(this.levelField, mouseX, mouseY, button);
	}
	//?}

	//? if >=26.1 {
	/*@Override
	public boolean mouseDragged(MouseButtonEvent drag, double mouseX, double mouseY) {
		if (this.maxPriceField.isFocused()) return this.maxPriceField.mouseDragged(drag, mouseX, mouseY);
		if (this.levelField.isFocused()) return this.levelField.mouseDragged(drag, mouseX, mouseY);
		return false;
	}*/
	//?} else {
	@Override
	public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
		return handleMouseDragged(mouseX, mouseY, button, dragX, dragY);
	}
	//?}

	private boolean handleMouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
		// vanilla delivers the drag to this entry (the list's focused child after
		// the press) but not to the nested field: without forwarding, EditBox's
		// onDrag selection never runs and drag-select is dead
		if (this.maxPriceField.isFocused()) return McInput.mouseDragged(this.maxPriceField, mouseX, mouseY, button, dragX, dragY);
		if (this.levelField.isFocused()) return McInput.mouseDragged(this.levelField, mouseX, mouseY, button, dragX, dragY);
		return false;
	}

	// 1.20.1's mouseScrolled has no horizontalAmount; gate the signature and share the body.
	//? if >=1.21 {
	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
		return handleMouseScrolled(mouseX, mouseY, verticalAmount);
	}
	//?} else {
	/*@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double verticalAmount) {
		return handleMouseScrolled(mouseX, mouseY, verticalAmount);
	}*/
	//?}

	public boolean handleMouseScrolled(double mouseX, double mouseY, double verticalAmount) {
		EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(this.id);
		if (target == null || !target.enabled()) return false;
		if (this.maxPriceField.isMouseOver(mouseX, mouseY)) {
			// a focused field is mid-input: scrolling would silently clobber the
			// value being typed (let the list scroll instead)
			if (this.maxPriceField.isFocused()) return false;
			// the field may hold a draft blurred by a scroll: adjust FROM it, not from the
			// stored value, or the wheel would discard what was typed
			int base = target.maxPrice();
			if (this.priceDirty) {
				Integer typed = parseIntSafe(this.maxPriceField.getValue());
				if (typed != null) base = typed;
			}
			int price = Mth.clamp((int) (base + verticalAmount), Math.min(minEditablePrice(target.level()), 64), 64);
			TradeMasterConfig.INSTANCE.enchantments.put(this.id, target.withMaxPrice(price));
			McEditBox.setValue(this.maxPriceField, String.valueOf(price));
			// the wheel wrote the value itself: the draft is settled, not pending
			this.priceDirty = false;
			this.deferCommit = false;
			TradeMasterConfig.INSTANCE.save();
			return true;
		} else if (this.levelField.isMouseOver(mouseX, mouseY)) {
			if (this.levelField.isFocused()) return false;
			// no registry entry: the level cannot be bounded — let the list scroll
			// instead of swallowing the event with no visible effect
			if (this.enchantment == null) return false;
			int baseLevel = target.level();
			if (this.levelDirty) {
				Integer typed = parseIntSafe(this.levelField.getValue());
				if (typed != null) baseLevel = typed;
			}
			int level = Mth.clamp((int) (baseLevel + verticalAmount), 1, editableMaxLevel());
			int price = Math.min(64, Math.max(target.maxPrice(), minEditablePrice(level)));
			TradeMasterConfig.INSTANCE.enchantments.put(this.id, target.withLevel(level).withMaxPrice(price));
			McEditBox.setValue(this.levelField, String.valueOf(level));
			// never clobber partial input: the price field may be focused mid-typing
			if (price != target.maxPrice() && !this.maxPriceField.isFocused()) {
				McEditBox.setValue(this.maxPriceField, String.valueOf(price));
				this.priceDirty = false;
			}
			this.levelDirty = false;
			this.deferCommit = false;
			TradeMasterConfig.INSTANCE.save();
			return true;
		}
		return false;
	}
}
