package dev.trademaster.gui;

import dev.trademaster.compat.McEditBox;
import dev.trademaster.compat.McNbt;
import dev.trademaster.config.GoodSpec;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.config.TradeOfferSpec;
import dev.trademaster.exec.EnchantmentNamer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * The offers tab: how each target's trade is expected to look, plus the custom goods
 * the player wants to reroll for.
 *
 * <p><b>Enchantment rows</b> carry the two vanilla cost slots — the item of slot 1
 * (the price slot: its amount is that enchantment's own price, set on the enchantments
 * tab) and the item + amount of slot 2. <b>Good rows</b> add the result amount, the
 * good's price cap, an enable toggle and a remove button. A good is identified by its
 * result item, so that cannot be edited in place: remove the row and add it again.
 *
 * <p>An empty item means "this slot is not required"; an amount is {@code -1} for "no
 * limit", {@code 0} for "not required" and {@code n} for a cap. Extra cost slots a
 * modded trade object may carry (slot 3 and beyond) are config-file only, and are
 * preserved verbatim when a row is saved.
 *
 * <p>The fixed header holds the shared "air item" list: an item named there is not a
 * cost on either side. Drafts commit on focus loss / screen close, like every other
 * tab; every field width shrinks with the row, so a narrow screen cannot overflow.
 */
public class OffersListWidget extends AbstractSelectionList<OffersListWidget.Row> implements ClickableList {

	static final int FIELD_GAP = 4;
	static final int MIN_FIELD = 22;
	static final int NUM_WIDTH = 26;
	/** Header band: the air list lives here, above the column labels. */
	private static final int AIR_Y = 28;

	private final EditBox airField;
	/** Asked for a rebuild after a good is added/removed/toggled (the row list changed). */
	private final Runnable rebuild;
	/** A click on a partially clipped row makes the list auto-scroll it into view
	 * (setSelected -> scrollToEntry); that scroll must not blur the field the click just
	 * focused. Mirrors the Settings/Alias widgets. */
	private boolean suppressFocusClear = false;

	public OffersListWidget(Minecraft client, int width, int height, int top, int itemHeight, Runnable rebuild) {

		super(client, width, height, top, itemHeight);
		this.rebuild = rebuild;

		// leave room for the "Air items" caption at x=8, but never let the field leave
		// the list on very narrow screens
		int captionWidth = client.font.width(Component.translatable("trademaster.column.air_items"));
		int airFieldX = Math.min(8 + captionWidth + 4, Math.max(8, this.width - 40));
		int airFieldWidth = Math.max(30, this.width - 5 - airFieldX);
		if (airFieldWidth > this.width - airFieldX - 140) {
			airFieldWidth = Math.max(30, this.width - airFieldX - 140);
		}
		this.airField = new EditBox(client.font, airFieldX, AIR_Y,
				airFieldWidth, 14, Component.literal("air items"));
		// size the cap from the stored list: a big hand-edited list must not be
		// silently truncated when the field is seeded (or on the next commit)
		String joinedAir = String.join(", ", TradeMasterConfig.INSTANCE.airItems);
		this.airField.setMaxLength(1_000_000);
		McEditBox.setValue(this.airField, joinedAir);
		for (var entry : TradeMasterConfig.INSTANCE.enchantments.entrySet()) {
			this.addEntry(new OfferRow(entry.getKey()));
		}
		this.addEntry(new SectionHeaderRow("trademaster.offers.goods_header"));
		for (GoodSpec good : TradeMasterConfig.INSTANCE.goods) {
			this.addEntry(new GoodRow(good, this.rebuild));
			this.addEntry(new GoodFilterRow(good.id(), GoodFilterRow.Kind.RESULT, this::refreshGoodRows));
			this.addEntry(new GoodFilterRow(good.id(), GoodFilterRow.Kind.NAME, this::refreshGoodRows));
			this.addEntry(new GoodFilterRow(good.id(), GoodFilterRow.Kind.ENCHANTMENTS, this::refreshGoodRows));
			this.addEntry(new GoodFilterRow(good.id(), GoodFilterRow.Kind.NBT, this::refreshGoodRows));
			this.addEntry(new GoodFilterRow(good.id(), GoodFilterRow.Kind.NBT_EXCLUDE, this::refreshGoodRows));
		}
		this.addEntry(new AddGoodRow(this.rebuild));
	}

	/** Item field width for the enchantment rows at this row width. */
	static int costWidthFor(int entryWidth) {
		return Math.max(MIN_FIELD, (entryWidth - NUM_WIDTH - FIELD_GAP * 3 - 70) / 2);
	}

	@Override
	protected void extractListBackground(GuiGraphicsExtractor context) {
		this.setSelected(null);
		Font font = Minecraft.getInstance().font;
		context.fill(5, AIR_Y - 1, this.width - 5, AIR_Y + 15, 0x1AC7C0C0);
		Component airCaption = Component.translatable("trademaster.column.air_items");
		if (this.airField.getX() >= 8 + font.width(airCaption) + 4) {
			context.text(font, airCaption, 8, AIR_Y + 4, 0xFF202020);
		}
		int hintX = this.airField.getX() + this.airField.getWidth() + 6;
		int hintWidth = this.width - hintX - 4;
		if (hintWidth >= 8) {
			String hint = Component.translatable("trademaster.air.hint").getString();
			context.text(font, Component.literal(Row.fit(font, hint, hintWidth)), hintX, AIR_Y + 4, 0xFF606060);
		}
		this.airField.extractRenderState(context, 0, 0, 0.0f);

		// the labels line up with the enchantment rows' three fields
		int right = this.getRowLeft() + this.getRowWidth() - 2;
		int costWidth = costWidthFor(this.getRowWidth());
		context.text(font, Component.translatable("trademaster.column.cost_a"),
				right - NUM_WIDTH - FIELD_GAP - costWidth * 2 - FIELD_GAP * 2 + 2, 48, 0xFF202020);
		context.text(font, Component.translatable("trademaster.column.cost_b"),
				right - NUM_WIDTH - FIELD_GAP - costWidth + 2, 48, 0xFF202020);
		context.text(font, Component.translatable("trademaster.column.cost_count"),
				right - NUM_WIDTH + 2, 48, 0xFF202020);
	}

	@Override
	protected void extractListSeparators(GuiGraphicsExtractor context) {
	}

	@Override
	protected void updateWidgetNarration(NarrationElementOutput builder) {
	}

	@Override
	public int getRowWidth() {
		return this.width - 12;
	}

	@Override
	protected int scrollBarX() {
		return this.width;
	}

	@Override
	public boolean isMouseOver(double x, double y) {
		// the scrollbar sits on the widget's right edge, outside the bounds the Screen
		// uses to route mouse events: claim it explicitly. The air-item header band is
		// drawn ABOVE the widget's top (its rows start below it), so it must be claimed
		// too, or the Screen never routes a click there and the field can never focus.
		return super.isMouseOver(x, y) || this.isOverScrollbar(x, y)
				|| (x >= this.getX() && x < this.getX() + this.width
						&& y >= AIR_Y - 1 && y <= AIR_Y + 15);
	}

	@Override
	public int getRowTop(int index) {
		return this.getY() + 2 - (int) this.scrollAmount() + index * this.defaultEntryHeight;
	}

	@Override
	public int getRowLeft() {
		return this.getX() + this.width / 2 - this.getRowWidth() / 2 - 1;
	}

	/** Commits the air list plus every row's in-flight draft. */
	public void flushEdits() {
		applyAirField();
		for (Row row : this.children()) row.flushEdits();
	}

	/** Writes the comma separated air list back, dropping tokens that are not item ids
	 * (the field is re-synced so an unusable token cannot linger). */
	private void applyAirField() {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		List<String> items = new ArrayList<>();
		boolean rejected = false;
		for (String token : this.airField.getValue().split("[,\\s]+")) {
			if (token.isBlank()) continue;
			// ids are lowercase: "AIR" must become minecraft:air instead of being dropped
			Identifier id = Identifier.tryParse(token.trim().toLowerCase(java.util.Locale.ROOT));
			if (id == null) continue;
			// a RESULT id must not become "not charged": the same list also gates the
			// target/good result checks and would silently disable them
			if (id.equals(dev.trademaster.config.TradeOfferSpec.ENCHANTED_BOOK)
					|| !config.goodsForResult(id).isEmpty()) {
				rejected = true;
				continue;
			}
			if (!items.contains(id.toString())) items.add(id.toString());
		}
		String airSentinel = "minecraft:air";
		if (!items.contains(airSentinel)) items.add(0, airSentinel);
		// refuse instead of writing a list the loader would truncate on the next
		// start (which would silently delete the overflow)
		if (items.size() > TradeMasterConfig.MAX_AIR_ITEMS) {
			message(Component.translatable("trademaster.offers.air_too_many",
					TradeMasterConfig.MAX_AIR_ITEMS).withStyle(net.minecraft.ChatFormatting.RED));
			String stored = String.join(", ", config.airItems);
			if (!this.airField.getValue().equals(stored)) McEditBox.setValue(this.airField, stored);
			return;
		}
		// only write when the model actually changes: this runs on every left click
		if (!items.equals(config.airItems)) {
			config.airItems.clear();
			config.airItems.addAll(items);
			config.save();
		}
		String joined = String.join(", ", config.airItems);
		this.airField.setMaxLength(1_000_000);
		// do not reset the caret/selection when the text is already current
		if (!this.airField.getValue().equals(joined)) McEditBox.setValue(this.airField, joined);
		if (rejected) {
			message(Component.translatable("trademaster.offers.air_rejected")
					.withStyle(net.minecraft.ChatFormatting.RED));
		}
	}

	/** A chat notice (visible after this screen closes). */
	private static void message(net.minecraft.network.chat.Component component) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) mc.player.sendSystemMessage(component);
	}

	/** Refreshes labels/error markers in place after an in-row filter commit: a full
	 * rebuild recreates every widget and drops the field the click just focused. */
	private void refreshGoodRows() {
		for (Row row : this.children()) {
			if (row instanceof GoodRow goodRow) {
				goodRow.invalidateLabel();
			} else if (row instanceof GoodFilterRow filterRow) {
				filterRow.refreshEnchantError();
			}
		}
	}

	private List<EditBox> allFields() {
		List<EditBox> fields = new ArrayList<>();
		for (Row row : this.children()) {
			for (EditBox field : row.fields()) fields.add(field);
		}
		return fields;
	}

	@Override
	public boolean keyPressed(KeyEvent input) {
		if (this.airField.isFocused()) return this.airField.keyPressed(input) || super.keyPressed(input);
		for (EditBox field : allFields()) {
			if (field.isFocused()) return field.keyPressed(input);
		}
		return super.keyPressed(input);
	}

	@Override
	public boolean keyReleased(KeyEvent input) {
		if (this.airField.isFocused()) this.airField.keyReleased(input);
		for (EditBox field : allFields()) {
			if (field.isFocused()) field.keyReleased(input);
		}
		return super.keyReleased(input);
	}

	@Override
	public boolean charTyped(CharacterEvent input) {
		if (this.airField.isFocused()) return this.airField.charTyped(input) || super.charTyped(input);
		if (!input.isAllowedChatCharacter()) return false;
		boolean consumed = false;
		for (EditBox field : allFields()) {
			consumed |= field.charTyped(input);
		}
		// consuming matters: the screen falls back to the list and would deliver the
		// same character a second time
		return consumed || super.charTyped(input);
	}

	/** IME preedit for the field being edited (see EnchantmentsListWidget). */
	@Override
	public boolean preeditUpdated(net.minecraft.client.input.PreeditEvent input) {
		if (this.airField.isFocused()) return this.airField.preeditUpdated(input);
		for (EditBox field : allFields()) {
			if (field.isFocused()) return field.preeditUpdated(input);
		}
		return false;
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
		// right-click is not an edit gesture: do not reconcile/blur/commit drafts
		if (click.button() != 0) return super.mouseClicked(click, doubled);
		// the air field lives in the fixed header, outside the rows, so this list owns
		// its clicks (an EditBox does not take focus on its own). Handle the air field
		// FIRST: its band can overlap a stale row rect (rows are drawn by last-frame
		// geometry), which used to leave that row's field focused as well (two focuses).
		if (this.airField.isMouseOver(click.x(), click.y())) {
			// a deliberate focus change commits the drafts the air-field click leaves
			for (Row row : this.children()) {
				for (EditBox field : row.fields()) field.setFocused(false);
				row.commit();
			}
			this.airField.setFocused(true);
			return this.airField.mouseClicked(click, doubled);
		}
		// a field the pointer is NOT on commits its draft — judged by the FIELD rect, not
		// the row rect, or a click on a row's empty area would blur without committing
		for (Row row : this.children()) {
			boolean onField = false;
			for (EditBox field : row.fields()) {
				if (field.isMouseOver(click.x(), click.y())) onField = true;
				else field.setFocused(false);
			}
			if (!onField) row.commit();
		}
		// clicking elsewhere deliberately leaves the air field: commit it BEFORE the
		// row action runs (AddGood validates against the live air list)
		this.applyAirField();
		this.airField.setFocused(false);
		this.suppressFocusClear = true;
		try {
			return super.mouseClicked(click, doubled);
		} finally {
			this.suppressFocusClear = false;
		}
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent drag, double mouseX, double mouseY) {
		if (this.airField.isFocused()) return this.airField.mouseDragged(drag, mouseX, mouseY);
		return super.mouseDragged(drag, mouseX, mouseY);
	}

	@Override
	public void setScrollAmount(double amount) {
		double before = this.scrollAmount();
		super.setScrollAmount(amount);
		if (this.scrollAmount() == before || this.suppressFocusClear) return;
		// drop focus WITHOUT committing: an involuntary scroll must not write a
		// half-typed offer/good draft (it still commits at the documented points:
		// a deliberate focus change, a save, or screen close)
		for (Row row : this.children()) {
			EditBox focused = row.focusedField();
			if (focused != null) focused.setFocused(false);
		}
	}

	/** Base type so the list can hold rows of several kinds. */
	public abstract static class Row extends AbstractSelectionList.Entry<Row> {
		protected int x, y, entryWidth, entryHeight;

		public EditBox[] fields() {
			return new EditBox[0];
		}

		/** The screen's flush chains call this; the rows write through commit(). */
		void flushEdits() {
			commit();
		}

		/** Writes the row's draft; a no-op for rows without editable state. */
		void commit() {}

		/** Whether the click landed on this row (used to skip committing it). */
		boolean clickedIn(MouseButtonEvent click) {
			return click.x() > this.x && click.x() < this.x + this.entryWidth
					&& click.y() > this.y && click.y() < this.y + this.entryHeight - 4;
		}

		@Nullable
		EditBox focusedField() {
			for (EditBox field : fields()) {
				if (field.isFocused()) return field;
			}
			return null;
		}

		protected void prepare(GuiGraphicsExtractor context) {
			this.x = this.getX();
			this.y = this.getY();
			this.entryWidth = this.getWidth();
			this.entryHeight = this.getHeight();
			context.fill(this.x, this.y, this.x + this.entryWidth, this.y + this.entryHeight - 4, 0x1AC7C0C0);
		}

		protected void place(GuiGraphicsExtractor context, EditBox field, int x, int width,
				int mouseX, int mouseY, float deltaTicks) {
			// the layout is the only authority on the width: re-raising it to MIN_FIELD
			// here undid the narrow-row clamp and made the fields overlap
			field.setWidth(Math.max(1, width));
			field.setX(x);
			field.setY(this.y + 3);
			context.pose().pushMatrix();
			field.extractRenderState(context, mouseX, mouseY, deltaTicks);
			context.pose().popMatrix();
		}

		protected static String fit(Font font, String text, int width) {
			if (font.width(text) <= width) return text;
			String result = text;
			while (!result.isEmpty() && font.width(result + "…") > width) {
				result = result.substring(0, result.length() - 1);
			}
			return result + "…";
		}

		protected static @Nullable Identifier parseItem(String text) {
			if (text == null || text.isBlank()) return null;
			String value = text.trim().toLowerCase(java.util.Locale.ROOT);
			// a namespaceless "book" means minecraft:book, like everywhere else
			return value.indexOf(':') >= 0
					? Identifier.tryParse(value)
					: Identifier.tryParse("minecraft:" + value);
		}

		protected static boolean knownItem(Identifier id) {
			return net.minecraft.core.registries.BuiltInRegistries.ITEM.get(id).isPresent();
		}

		/** The good's result amount: 1..64 (a stack). Deliberately NOT the cost-count
		 * range: the model caps resultCount at 64, and a larger value makes the good
		 * unmatchable (a trade can never yield that many). */
		protected static @Nullable Integer parseResultAmount(String text) {
			if (text == null) return null;
			try {
				int value = Integer.parseInt(text.trim());
				if (value < 1 || value > 64) return null;
				return value;
			} catch (NumberFormatException e) {
				return null;
			}
		}

		/** The good's price cap: 0..64 (vanilla clamps trade prices at 64). */
		protected static @Nullable Integer parsePriceCap(String text) {
			if (text == null) return null;
			try {
				int value = Integer.parseInt(text.trim());
				if (value < 0 || value > 64) return null;
				return value;
			} catch (NumberFormatException e) {
				return null;
			}
		}

		/** -1 (no limit), 0 (not required) or 1..{@link TradeOfferSpec#UNLIMITED_CAP}; null
		 * when the text is not usable. The upper bound matches the model's own cap: a
		 * modded trade may charge far more than a vanilla stack, and refusing to EDIT a
		 * hand-written large count would block every commit of that row. */
		protected static @Nullable Integer parseCount(String text) {
			if (text == null || text.isBlank()) return TradeOfferSpec.UNLIMITED;
			try {
				int value = Integer.parseInt(text.trim());
				if (value < TradeOfferSpec.UNLIMITED || value > TradeOfferSpec.UNLIMITED_CAP) return null;
				return value;
			} catch (NumberFormatException e) {
				return null;
			}
		}

		protected static EditBox field(String name, String value) {
			EditBox box = new EditBox(Minecraft.getInstance().font, 0, 0, 40, 14, Component.literal(name));
			box.setMaxLength(Math.max(128, value == null ? 0 : value.length()));
			McEditBox.setValue(box, value);
			box.setResponder(text -> {});
			return box;
		}

		@Override
		public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
			for (EditBox field : fields()) {
				if (field.isMouseOver(click.x(), click.y()) && field.mouseClicked(click, doubled)) {
					field.setFocused(true);
					return true;
				}
			}
			return false;
		}

		@Override
		public boolean mouseDragged(MouseButtonEvent drag, double mouseX, double mouseY) {
			for (EditBox field : fields()) {
				if (field.isFocused() && field.mouseDragged(drag, mouseX, mouseY)) return true;
			}
			return false;
		}
	}

	/** A plain band with a label: separates the enchantment rows from the goods. */
	private static class SectionHeaderRow extends Row {
		private final String labelKey;

		SectionHeaderRow(String labelKey) {
			this.labelKey = labelKey;
		}

		@Override
		public void extractContent(GuiGraphicsExtractor context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			String label = Component.translatable(this.labelKey).getString();
			context.text(font, Component.literal(fit(font, label, Math.max(0, this.entryWidth - 8))),
					this.x + 4, this.y + 6, 0xFF404040);
		}
	}

	/** One enchantment: the Cost A item, the Cost B item and its amount. */
	public static class OfferRow extends Row {

		private final Identifier id;
		/** Per-frame cache: the name only changes when the row is rebuilt, and fit()
		 * cuts character by character (see SettingsListWidget's caches). */
		private @Nullable String nameCache = null;
		private int nameCacheWidth = -1;
		private Component nameText = Component.empty();
		private final EditBox costAField;
		private final EditBox costBField;
		private final EditBox countField;
		private @Nullable String errorKey = null;

		public OfferRow(Identifier id) {
			this.id = id;
			TradeOfferSpec spec = TradeMasterConfig.INSTANCE.specFor(id);
			TradeOfferSpec.TradeCost a = spec.costAt(0);
			TradeOfferSpec.TradeCost b = spec.costAt(1);
			this.costAField = field("costA", a == null ? "" : a.item().toString());
			this.costBField = field("costB", b == null ? "" : b.item().toString());
			this.countField = field("count", b == null ? "-1" : String.valueOf(b.count()));
		}

		@Override
		public EditBox[] fields() {
			return new EditBox[]{this.costAField, this.costBField, this.countField};
		}

		@Override
		void commit() {
			TradeMasterConfig config = TradeMasterConfig.INSTANCE;
			Identifier itemA = parseItem(this.costAField.getValue());
			Identifier itemB = parseItem(this.costBField.getValue());
			Integer count = parseCount(this.countField.getValue());
			boolean badItem = (!this.costAField.getValue().isBlank() && itemA == null)
					|| (!this.costBField.getValue().isBlank() && itemB == null);
			if (badItem) {
				this.errorKey = "trademaster.offer.invalid_item";
				return;
			}
			if ((itemA != null && !knownItem(itemA) && !config.isAirItem(itemA))
					|| (itemB != null && !knownItem(itemB) && !config.isAirItem(itemB))) {
				this.errorKey = "trademaster.offer.unknown_item";
				return;
			}
			if (count == null) {
				this.errorKey = "trademaster.offer.invalid_count";
				return;
			}
			this.errorKey = null;
			TradeOfferSpec existing = config.tradeSpecs.get(this.id);
			// slot 1's stored amount is ignored (it is the enchantment's price); slot 2
			// carries the entered cap. Anything the file declares beyond slot 2 is kept
			// as it is, so a hand-written slot 3+ is never lost or shifted
			List<TradeOfferSpec.TradeCost> costs = new ArrayList<>();
			costs.add(new TradeOfferSpec.TradeCost(itemA == null ? TradeOfferSpec.AIR : itemA, 0));
			costs.add(new TradeOfferSpec.TradeCost(itemB == null ? TradeOfferSpec.AIR : itemB, count));
			if (existing != null) {
				List<TradeOfferSpec.TradeCost> declared = existing.costs();
				for (int slot = 2; slot < declared.size(); slot++) {
					costs.add(declared.get(slot));
				}
			}
			TradeOfferSpec updated = new TradeOfferSpec(List.copyOf(costs),
					existing == null ? TradeOfferSpec.ENCHANTED_BOOK : existing.result());
			// compare with the EFFECTIVE spec: a fresh target already equals the defaults
			if (updated.equals(config.specFor(this.id))) return;
			config.tradeSpecs.put(this.id, updated);
			// changing Cost A to emeralds raises this target's effective minimum: a cap
			// below it would be pruned by the next rebuild with no visible warning
			dev.trademaster.config.EnchantmentTarget target = config.enchantments.get(this.id);
			if (target != null) {
				int floor = Math.min(64, config.minimumEditablePrice(this.id, target.level()));
				if (target.maxPrice() < floor) {
					config.enchantments.put(this.id, target.withMaxPrice(floor));
				}
			}
			config.save();
		}

		@Override
		public void extractContent(GuiGraphicsExtractor context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			int costWidth = costWidthFor(this.entryWidth);
			int countX = this.x + this.entryWidth - 2 - NUM_WIDTH;
			int costBX = countX - FIELD_GAP - costWidth;
			int costAX = costBX - FIELD_GAP - costWidth;
			int nameWidth = Math.max(20, costAX - FIELD_GAP - (this.x + 4));
			if (this.nameCache == null) this.nameCache = EnchantmentNamer.demandDisplayName(this.id);
			if (nameWidth != this.nameCacheWidth) {
				this.nameCacheWidth = nameWidth;
				this.nameText = Component.literal(fit(font, this.nameCache, nameWidth));
			}
			context.text(font, this.nameText, this.x + 4, this.y + 6, 0xFFFFFFFF);
			if (this.errorKey != null) {
				context.text(font, Component.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
			place(context, this.costAField, costAX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.costBField, costBX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.countField, countX, NUM_WIDTH, mouseX, mouseY, deltaTicks);
		}
	}

	/** Drops a custom good and every key-addressed naming/history reference to it, so
	 * reusing the generated id later cannot inherit stale alias or villager-name state. */
	private static void removeGood(TradeMasterConfig config, Identifier id) {
		if (id == null) return;
		config.noteGoodKey(id);
		config.goods.removeIf(good -> good != null && id.equals(good.id()));
		config.customEnchantNames.remove(id);
		config.aliasChoices.entrySet().removeIf(entry -> id.equals(entry.getValue()));
		config.nameHistory.entrySet().removeIf(entry -> id.equals(entry.getValue()));
		for (TradeMasterConfig.PendingUnproven entry : config.pendingUnproven) {
			entry.targets.remove(id);
		}
		config.pendingUnproven.removeIf(entry -> entry.targets.isEmpty());
	}

	/** One custom good. The result item is the good's identity, so it is shown as a
	 * label; the row edits its amount, its price cap and its cost slots, and carries an
	 * enable toggle plus a remove button on the right. */
	public static class GoodRow extends Row {

		private final Identifier id;
		private final @Nullable Runnable rebuild;
		/** See OfferRow's note: the fitted name is cached per width. */
		private @Nullable String nameCache = null;
		private int nameCacheWidth = -1;
		private Component nameText = Component.empty();
		private final EditBox resultCountField;
		private final EditBox priceField;
		private final EditBox costAField;
		private final EditBox costBField;
		private final EditBox countField;
		private @Nullable String errorKey = null;

		public GoodRow(GoodSpec good, @Nullable Runnable rebuild) {
			this.id = good.id();
			this.rebuild = rebuild;
			TradeOfferSpec.TradeCost a = good.spec().costAt(0);
			TradeOfferSpec.TradeCost b = good.spec().costAt(1);
			this.resultCountField = field("amount", String.valueOf(good.resultCount()));
			this.priceField = field("price", String.valueOf(good.maxPrice()));
			this.costAField = field("costA", a == null ? "" : a.item().toString());
			this.costBField = field("costB", b == null ? "" : b.item().toString());
			this.countField = field("count", b == null ? "-1" : String.valueOf(b.count()));
		}

		/** Drops the cached fitted label after a result/name filter edit. */
		void invalidateLabel() {
			this.nameCache = null;
			this.nameCacheWidth = -1;
		}

		@Override
		public EditBox[] fields() {
			return new EditBox[]{this.resultCountField, this.priceField,
					this.costAField, this.costBField, this.countField};
		}

		@Override
		void commit() {
			TradeMasterConfig config = TradeMasterConfig.INSTANCE;
			Integer amount = parseResultAmount(this.resultCountField.getValue());
			Integer price = parsePriceCap(this.priceField.getValue());
			Identifier itemA = parseItem(this.costAField.getValue());
			Identifier itemB = parseItem(this.costBField.getValue());
			Integer count = parseCount(this.countField.getValue());
			boolean badItem = (!this.costAField.getValue().isBlank() && itemA == null)
					|| (!this.costBField.getValue().isBlank() && itemB == null);
			if (badItem) {
				this.errorKey = "trademaster.offer.invalid_item";
				return;
			}
			if ((itemA != null && !knownItem(itemA) && !config.isAirItem(itemA))
					|| (itemB != null && !knownItem(itemB) && !config.isAirItem(itemB))) {
				this.errorKey = "trademaster.offer.unknown_item";
				return;
			}
			// name the FIELD that is out of range: the old single "count" message blamed
			// the wrong box for an out-of-range amount or price cap
			if (amount == null) {
				this.errorKey = "trademaster.offer.invalid_amount";
				return;
			}
			if (price == null) {
				this.errorKey = "trademaster.offer.invalid_price";
				return;
			}
			if (count == null) {
				this.errorKey = "trademaster.offer.invalid_count";
				return;
			}
			this.errorKey = null;
			GoodSpec existing = config.goodFor(this.id);
			if (existing == null) return;
			List<TradeOfferSpec.TradeCost> costs = new ArrayList<>();
			costs.add(new TradeOfferSpec.TradeCost(itemA == null ? TradeOfferSpec.AIR : itemA, 0));
			costs.add(new TradeOfferSpec.TradeCost(itemB == null ? TradeOfferSpec.AIR : itemB, count));
			// slots 3+ are config-file only and must survive a save
			List<TradeOfferSpec.TradeCost> declared = existing.costs();
			for (int slot = 2; slot < declared.size(); slot++) {
				costs.add(declared.get(slot));
			}
			GoodSpec updated = existing.withTrade(amount, price, List.copyOf(costs));
			if (updated.equals(existing)) return;
			if (existing.enabled()
					&& !dev.trademaster.matching.TradeMatcher.goodMatchable(existing)
					&& dev.trademaster.matching.TradeMatcher.goodMatchable(updated)) {
				String conflict = AliasListWidget.enableConflict(updated);
				if (conflict != null) {
					this.errorKey = conflict;
					return;
				}
			}
			config.goods.set(config.goods.indexOf(existing), updated);
			config.save();
		}

		@Override
		public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
			if (click.button() != 0) return false;
			if (super.mouseClicked(click, doubled)) return true;
			if (click.y() <= this.y || click.y() >= this.y + this.entryHeight - 4) return false;
			int[] layout = this.layout();
			int removeX = layout[0];
			int toggleX = layout[1];
			TradeMasterConfig config = TradeMasterConfig.INSTANCE;
			GoodSpec existing = config.goodFor(this.id);
			if (existing == null) return false;
			if (click.x() >= removeX && click.x() < removeX + 16) {
				removeGood(config, existing.id());
				config.save();
				if (this.rebuild != null) this.rebuild.run();
				return true;
			}
			if (click.x() >= toggleX && click.x() < toggleX + 14) {
				boolean enable = !existing.enabled();
				if (enable) {
					// same enable-time collision gate as the enchantments tab
					String conflict = AliasListWidget.enableConflict(existing);
					if (conflict != null) {
						message(Component.translatable(conflict).withStyle(net.minecraft.ChatFormatting.RED));
						return true;
					}
				}
				config.goods.set(config.goods.indexOf(existing), existing.withEnabled(enable));
				config.save();
				return true;
			}
			return false;
		}

		/** Lays out the five fields and two icons inside the row; see MV counterpart. */
		private int[] layout() {
			int left = this.x + 4;
			int right = this.x + this.entryWidth - 2;
			int removeX = Math.max(this.x + 2, right - 16);
			int toggleX = Math.max(this.x + 2, removeX - 2 - 14);
			int countX = toggleX - FIELD_GAP - NUM_WIDTH;
			int priceX = countX - FIELD_GAP - NUM_WIDTH;
			int amountX = priceX - FIELD_GAP - NUM_WIDTH;
			int costWidth = Math.max(MIN_FIELD, (amountX - FIELD_GAP - left - 56) / 3);
			int costBX = amountX - FIELD_GAP - costWidth;
			int costAX = costBX - FIELD_GAP - costWidth;
			if (costAX < left) {
				costWidth = Math.max(10, (amountX - FIELD_GAP - left - FIELD_GAP * 2) / 2);
				costBX = amountX - FIELD_GAP - costWidth;
				costAX = costBX - FIELD_GAP - costWidth;
			}
			if (costAX < left || amountX < left) {
				int available = Math.max(0, (toggleX - FIELD_GAP) - left);
				int gapTotal = 4 * FIELD_GAP;
				int labelWidth;
				int fieldWidth;
				int minField = 10;
				if (available - 56 - FIELD_GAP - gapTotal >= 5 * minField) {
					labelWidth = 56;
					fieldWidth = (available - labelWidth - FIELD_GAP - gapTotal) / 5;
				} else if (available - FIELD_GAP - gapTotal >= 5 * minField) {
					fieldWidth = (available - FIELD_GAP - gapTotal) / 5;
					labelWidth = Math.max(0, available - FIELD_GAP - gapTotal - 5 * fieldWidth);
				} else {
					labelWidth = 0;
					fieldWidth = Math.max(0, (available - FIELD_GAP - gapTotal) / 5);
				}
				costWidth = fieldWidth;
				costAX = left + labelWidth + FIELD_GAP;
				costBX = costAX + fieldWidth + FIELD_GAP;
				amountX = costBX + fieldWidth + FIELD_GAP;
				priceX = amountX + fieldWidth + FIELD_GAP;
				countX = priceX + fieldWidth + FIELD_GAP;
				return new int[]{removeX, toggleX, costAX, costBX, amountX, priceX, countX,
						costWidth, fieldWidth, labelWidth};
			}
			int nameWidth = Math.max(0, costAX - FIELD_GAP - left);
			return new int[]{removeX, toggleX, costAX, costBX, amountX, priceX, countX,
					costWidth, NUM_WIDTH, nameWidth};
		}

		@Override
		public void extractContent(GuiGraphicsExtractor context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(this.id);
			boolean enabled = good == null || good.enabled();
			int[] layout = this.layout();
			int removeX = layout[0];
			int toggleX = layout[1];
			int costAX = layout[2];
			int costBX = layout[3];
			int amountX = layout[4];
			int priceX = layout[5];
			int countX = layout[6];
			int costWidth = layout[7];
			int numWidth = layout[8];
			int nameWidth = layout[9];

			if (nameWidth >= 8) {
				if (this.nameCache == null) this.nameCache = EnchantmentNamer.demandDisplayName(this.id);
				if (nameWidth != this.nameCacheWidth) {
					this.nameCacheWidth = nameWidth;
					this.nameText = Component.literal(fit(font, this.nameCache, nameWidth));
				}
				context.text(font, this.nameText, this.x + 4, this.y + 6,
						enabled ? 0xFFFFFFFF : 0xFF808080);
			}
			if (this.errorKey != null) {
				context.text(font, Component.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
			context.text(font, Component.literal(enabled ? "\u25A3" : "\u25A2"), toggleX + 2, this.y + 6,
					enabled ? 0xFF00C000 : 0xFF808080);
			context.text(font, Component.literal("\u2715"), removeX + 4, this.y + 6, 0xFFFF5555);
			place(context, this.costAField, costAX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.costBField, costBX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.resultCountField, amountX, numWidth, mouseX, mouseY, deltaTicks);
			place(context, this.priceField, priceX, numWidth, mouseX, mouseY, deltaTicks);
			place(context, this.countField, countX, numWidth, mouseX, mouseY, deltaTicks);
		}
	}

	/** One filter field of a custom good: item custom name, structured enchantments,
	 * or raw component NBT. Edits keep the stable key and trade shape. */
	public static class GoodFilterRow extends Row {
		public enum Kind {
			RESULT("trademaster.offer.filter_result"),
			NAME("trademaster.offer.filter_name"),
			ENCHANTMENTS("trademaster.offer.filter_enchant"),
			NBT("trademaster.offer.filter_nbt"),
			NBT_EXCLUDE("trademaster.offer.filter_nbt_exclude");

			final String labelKey;
			Kind(String labelKey) { this.labelKey = labelKey; }
		}

		private final Identifier id;
		private final Kind kind;
		private final @Nullable Runnable refreshRows;
		private final EditBox field;
		private @Nullable String errorKey = null;
		/** Last value the config accepted: flushEdits commits every row on a tab
		 * switch/ESC, so an UNEDITED row must not write its displayed subset back
		 * (that used to erase an invalid raw filter and re-arm the good). */
		private String committed;
		private boolean dirty = false;

		public GoodFilterRow(Identifier id, Kind kind, @Nullable Runnable refreshRows) {
			this.id = id;
			this.kind = kind;
			this.refreshRows = refreshRows;
			GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(id);
			this.committed = good == null ? "" : currentValue(good, kind);
			// set the CAP before the value: EditBox.setValue truncates to the CURRENT
			// max, so seeding first and raising the cap later showed a cut-off filter
			// and committed that cut text on the first keystroke
			this.field = field(kind.labelKey, "");
			int cap = kind == Kind.NBT || kind == Kind.NBT_EXCLUDE ? 4096
					: kind == Kind.ENCHANTMENTS ? 1024 : 128;
			this.field.setMaxLength(Math.max(cap, this.committed.length()));
			McEditBox.setValue(this.field, this.committed);
			this.field.setResponder(text -> {
				this.errorKey = null;
				this.dirty = !text.trim().equals(this.committed.trim());
			});
			if (good != null && kind == Kind.ENCHANTMENTS && !good.filterValid()
					&& McNbt.valid(good.filterNbt()) && McNbt.valid(good.filterNbtExclude())) {
				// the field shows only the tokens that parsed; the raw text stays on disk
				this.errorKey = "trademaster.offer.invalid_enchant";
			} else if (good != null && kind == Kind.ENCHANTMENTS
					&& !dev.trademaster.matching.TradeMatcher.unknownGoodEnchantIds(good).isEmpty()) {
				this.errorKey = "trademaster.offer.invalid_enchant_unknown";
			}
			if (good != null && kind == Kind.NBT && !McNbt.valid(good.filterNbt())) {
				this.errorKey = "trademaster.offer.invalid_nbt";
			}
			if (good != null && kind == Kind.NBT_EXCLUDE && !McNbt.valid(good.filterNbtExclude())) {
				this.errorKey = "trademaster.offer.invalid_nbt";
			}
		}

		/** Re-evaluates the enchant filter error marker after another row's NBT repair. */
		void refreshEnchantError() {
			if (this.kind != Kind.ENCHANTMENTS) return;
			GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(this.id);
			if (good == null) return;
			if (!good.filterValid() && McNbt.valid(good.filterNbt())
					&& McNbt.valid(good.filterNbtExclude())) {
				this.errorKey = "trademaster.offer.invalid_enchant";
			} else if (!dev.trademaster.matching.TradeMatcher.unknownGoodEnchantIds(good).isEmpty()) {
				this.errorKey = "trademaster.offer.invalid_enchant_unknown";
			} else if ("trademaster.offer.invalid_enchant".equals(this.errorKey)
					|| "trademaster.offer.invalid_enchant_unknown".equals(this.errorKey)) {
				this.errorKey = null;
			}
		}

		private static String currentValue(GoodSpec good, Kind kind) {
			return switch (kind) {
				case RESULT -> good.result().toString();
				case NAME -> good.filterName();
				case ENCHANTMENTS -> formatGoodEnchants(good.filterEnchantments(),
						good.excludedEnchantments(), good.rawIncludeEnchants(),
						good.rawExcludeEnchants());
				case NBT -> good.filterNbt();
				case NBT_EXCLUDE -> good.filterNbtExclude();
			};
		}

		@Override
		public EditBox[] fields() {
			return new EditBox[]{this.field};
		}

		@Override
		void commit() {
			if (!this.dirty) return;
			TradeMasterConfig config = TradeMasterConfig.INSTANCE;
			GoodSpec existing = config.goodFor(this.id);
			if (existing == null) return;
			String value = this.field.getValue().trim();
			GoodSpec updated;
			switch (this.kind) {
				case RESULT -> {
					Identifier result = parseItem(value);
					if (result == null || result.equals(TradeOfferSpec.AIR)
							|| result.equals(TradeOfferSpec.ENCHANTED_BOOK)
							|| config.isAirItem(result)
							|| net.minecraft.core.registries.BuiltInRegistries.ITEM.get(result).isEmpty()) {
						this.errorKey = "trademaster.offer.invalid_item";
						return;
					}
					updated = existing.withResult(result);
				}
				case NAME -> updated = existing.withFilter(value,
						existing.filterEnchantments(), existing.filterNbt(),
						existing.excludedEnchantments(), existing.filterNbtExclude());
				case ENCHANTMENTS -> {
					var enchants = parseGoodEnchants(value);
					if (enchants == null) {
						this.errorKey = "trademaster.offer.invalid_enchant";
						return;
					}
					updated = existing.withFilter(existing.filterName(), enchants.include(),
							existing.filterNbt(), enchants.exclude(), existing.filterNbtExclude())
							.withFilterInvalid(false);
					if (!dev.trademaster.matching.TradeMatcher.unknownGoodEnchantIds(updated).isEmpty()) {
						this.errorKey = "trademaster.offer.invalid_enchant_unknown";
						return;
					}
					// a good whose filter was invalid never entered the deduction index when
					// it was enabled, so THIS is the transition that needs the collision check
					if (existing.enabled()) {
						String conflict = AliasListWidget.enableConflict(updated);
						if (conflict != null) {
							this.errorKey = conflict;
							return;
						}
					}
				}
				case NBT -> {
					if (!McNbt.valid(value)) {
						this.errorKey = "trademaster.offer.invalid_nbt";
						return;
					}
					updated = existing.withFilter(existing.filterName(),
							existing.filterEnchantments(), value,
							existing.excludedEnchantments(), existing.filterNbtExclude());
				}
				case NBT_EXCLUDE -> {
					if (!McNbt.valid(value)) {
						this.errorKey = "trademaster.offer.invalid_nbt";
						return;
					}
					updated = existing.withFilter(existing.filterName(),
							existing.filterEnchantments(), existing.filterNbt(),
							existing.excludedEnchantments(), value);
				}
				default -> {
					return;
				}
			}
			// a disabled good adds no deduction-index key, so renaming/retargeting it
			// cannot create a collision; the enable toggle re-checks before it goes live
			if (existing.enabled() && (this.kind == Kind.NAME || this.kind == Kind.RESULT)) {
				String conflict = AliasListWidget.enableConflict(updated);
				if (conflict != null) {
					this.errorKey = conflict;
					return;
				}
			}
			this.errorKey = null;
			if (updated.equals(existing)) {
				// an edit that normalises back to the stored value is committed
				this.committed = this.field.getValue().trim();
				this.dirty = false;
				return;
			}
			// an edit that makes a previously unusable good matchable (NBT repair,
			// cleared invalid token) must re-check the deduction-name collisions
			if (existing.enabled() && !existing.filterValid() && updated.filterValid()) {
				String conflict = AliasListWidget.enableConflict(updated);
				if (conflict != null) {
					this.errorKey = conflict;
					return;
				}
			}
			config.goods.set(config.goods.indexOf(existing), updated);
			config.save();
			this.committed = this.field.getValue().trim();
			this.dirty = false;
			// refresh the good-row label and the ENCHANT error marker in place: a full
			// rebuild would recreate the list and drop the click's newly focused field
			if (this.refreshRows != null) this.refreshRows.run();
		}

		@Override
		public void extractContent(GuiGraphicsExtractor context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			drawRow(context, mouseX, mouseY, hovered, deltaTicks);
		}

		public void drawRow(GuiGraphicsExtractor context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			Component label = Component.translatable(this.kind.labelKey);
			int labelWidth = Math.min(96, font.width(label));
			int fieldX = this.x + 4 + labelWidth + 6;
			int fieldWidth = Math.max(20, this.x + this.entryWidth - 6 - fieldX);
			context.text(font, label, this.x + 4, this.y + 6, 0xFFE0E000);
			place(context, this.field, fieldX, fieldWidth, mouseX, mouseY, deltaTicks);
			if (this.errorKey != null) {
				context.text(font, Component.translatable(this.errorKey),
						this.x + 4, this.y + 16, 0xFFFF5555);
			}
		}
	}

	static String formatGoodEnchants(List<GoodSpec.GoodEnchant> enchantments,
			List<GoodSpec.GoodEnchant> excluded,
			@Nullable String rawInclude, @Nullable String rawExclude) {
		if (rawInclude == null && rawExclude == null) {
			return dev.trademaster.config.GoodEnchantFilter.format(enchantments, excluded);
		}
		// the reader could not parse these fields: show the original text so the
		// player can repair it here (a valid rewrite clears the raw form on commit)
		List<String> chunks = new ArrayList<>();
		if (rawInclude != null) {
			chunks.add(rawEnchantText(rawInclude, false));
		} else if (!enchantments.isEmpty()) {
			chunks.add(dev.trademaster.config.GoodEnchantFilter.format(enchantments, List.of()));
		}
		if (rawExclude != null) {
			chunks.add(rawEnchantText(rawExclude, true));
		} else if (!excluded.isEmpty()) {
			chunks.add(dev.trademaster.config.GoodEnchantFilter.format(List.of(), excluded));
		}
		return String.join(", ", chunks);
	}

	private static String rawEnchantText(String rawJson, boolean exclude) {
		com.google.gson.JsonElement element;
		try {
			element = com.google.gson.JsonParser.parseString(rawJson);
		} catch (RuntimeException ex) {
			return rawJson;
		}
		List<String> parts = new ArrayList<>();
		if (element.isJsonArray()) {
			for (com.google.gson.JsonElement part : element.getAsJsonArray()) {
				parts.add(enchantPart(part, exclude));
			}
		} else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
			parts.add(enchantPart(element, exclude));
		} else {
			parts.add(exclude ? "!" + rawJson : rawJson);
		}
		return String.join(", ", parts);
	}

	private static String enchantPart(com.google.gson.JsonElement element, boolean exclude) {
		String text = element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
				? element.getAsString() : element.toString();
		return exclude && !text.startsWith("!") ? "!" + text : text;
	}

	static @Nullable dev.trademaster.config.GoodEnchantFilter.Parsed parseGoodEnchants(String raw) {
		return dev.trademaster.config.GoodEnchantFilter.parse(raw);
	}

	/** Adds a good: type the result item id and click the plus. */
	public static class AddGoodRow extends Row {
		private final EditBox resultField;
		private @Nullable String errorKey = null;

		private final @Nullable Runnable rebuild;

		public AddGoodRow(@Nullable Runnable rebuild) {
			this.rebuild = rebuild;
			this.resultField = field("result", "");
			this.resultField.setResponder(text -> this.errorKey = null);
		}

		@Override
		public EditBox[] fields() {
			return new EditBox[]{this.resultField};
		}

		@Override
		public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
			if (click.button() != 0) return false;
			if (super.mouseClicked(click, doubled)) return true;
			int plusX = this.x + this.entryWidth - 2 - 14;
			if (click.y() > this.y && click.y() < this.y + this.entryHeight - 4
					&& click.x() >= plusX && click.x() < plusX + 14) {
				return this.add();
			}
			return false;
		}

		/** Creates the good, refusing an unusable or already used result item. */
		private boolean add() {
			Identifier result = parseItem(this.resultField.getValue());
			TradeMasterConfig config = TradeMasterConfig.INSTANCE;
			if (result == null || result.equals(TradeOfferSpec.AIR)
					|| result.equals(TradeOfferSpec.ENCHANTED_BOOK)
					// an item the user listed as an "air item" is not a good either: the
					// loader skips such a good and the matcher would never match it
					|| config.isAirItem(result)) {
				// enchanted books are the enchantment tab's business: a good with that
				// result would never match anything
				this.errorKey = "trademaster.offer.invalid_item";
				return true;
			}
			if (config.goods.size() >= TradeMasterConfig.MAX_GOODS) {
				// the loader caps this list too: adding more would be silently lost
				this.errorKey = "trademaster.offer.goods_full";
				return true;
			}
			if (resultItemMissing(result)) {
				this.errorKey = "trademaster.offer.unknown_item";
				return true;
			}
			// a stable key per variant; several NBT variants of one result item may be
			// configured, and the result item itself is only the offer match
			GoodSpec spec = new GoodSpec(config.nextGoodKey(), result, 1, true, 64,
					TradeOfferSpec.defaultGoodCosts(), "", List.of(), "", List.of(), "");
			// it is added ENABLED, so the same enable-time collision gate applies as
			// for the row's own toggle (a colliding name would break deduction for both)
			String conflict = AliasListWidget.enableConflict(spec);
			if (conflict != null) {
				this.errorKey = conflict;
				return true;
			}
			config.goods.add(spec);
			McEditBox.setValue(this.resultField, "");
			this.errorKey = null;
			config.save();
			// the new row only appears after a rebuild
			if (this.rebuild != null) this.rebuild.run();
			return true;
		}

		/** Whether the id names no item at all (the registry is up once a screen is open). */
		private static boolean resultItemMissing(Identifier id) {
			return net.minecraft.core.registries.BuiltInRegistries.ITEM.get(id).isEmpty();
		}

		@Override
		public void extractContent(GuiGraphicsExtractor context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			int plusX = this.x + this.entryWidth - 2 - 14;
			int fieldWidth = Math.max(40, Math.min(100, plusX - FIELD_GAP - (this.x + 4) - 60));
			int fieldX = plusX - FIELD_GAP - fieldWidth;
			String label = Component.translatable("trademaster.offers.add_good").getString();
			context.text(font, Component.literal(fit(font, label, Math.max(0, fieldX - FIELD_GAP - (this.x + 4)))),
					this.x + 4, this.y + 6, 0xFFE0E000);
			context.text(font, Component.literal("+"), plusX + 4, this.y + 6, 0xFF00C000);
			if (this.errorKey != null) {
				context.text(font, Component.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
			place(context, this.resultField, fieldX, fieldWidth, mouseX, mouseY, deltaTicks);
		}
	}

	@Override
	public boolean activateAt(net.minecraft.client.input.MouseButtonEvent event, boolean doubled) {
		if (!this.isMouseOver(event.x(), event.y())) return false;
		blurFieldsOutside(event.x(), event.y());
		if (this.airField.isMouseOver(event.x(), event.y())) {
			this.airField.setFocused(true);
			return this.airField.mouseClicked(event, doubled);
		}
		this.suppressFocusClear = true;
		try {
			for (Row entry : this.children()) {
				if (entry.isMouseOver(event.x(), event.y()) && entry.mouseClicked(event, doubled)) {
					this.setFocused(entry);
					this.setDragging(true);
					return true;
				}
			}
			return false;
		} finally {
			this.suppressFocusClear = false;
		}
	}

	@Override
	public void blurFieldsOutside(double mouseX, double mouseY) {
		if (this.airField.isMouseOver(mouseX, mouseY)) {
			for (Row row : this.children()) {
				for (EditBox field : row.fields()) field.setFocused(false);
				row.commit();
			}
			return;
		}
		for (Row row : this.children()) {
			boolean onField = false;
			for (EditBox field : row.fields()) {
				if (field.isMouseOver(mouseX, mouseY)) onField = true;
				else field.setFocused(false);
			}
			if (!onField) row.commit();
		}
		this.applyAirField();
		this.airField.setFocused(false);
	}
}
