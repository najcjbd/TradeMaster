package dev.trademaster.gui;

import dev.trademaster.compat.McEditBox;
//? if >=26.1 {
/*import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;*/
//?}
import dev.trademaster.compat.McList;
import dev.trademaster.compat.McInput;
import dev.trademaster.compat.McRender;
import dev.trademaster.compat.McIds;
import dev.trademaster.compat.McRegistry;
import dev.trademaster.compat.McGraphics;
import dev.trademaster.compat.McBuiltIn;
import dev.trademaster.compat.McNbt;
import dev.trademaster.compat.McWidget;
import dev.trademaster.compat.McText;

import dev.trademaster.config.GoodSpec;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.config.TradeOfferSpec;
import dev.trademaster.exec.EnchantmentNamer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
//? if >=1.20 {
import net.minecraft.client.gui.GuiGraphics;
//?}
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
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

	//? if >=26.1 {
	/*@Override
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
	}*/
	//?} else {
	@Override
	public boolean activateAt(double mouseX, double mouseY, int button) {
		if (!this.isMouseOver(mouseX, mouseY)) return false;
		blurFieldsOutside(mouseX, mouseY);
		if (this.airField.isMouseOver(mouseX, mouseY)) {
			this.airField.setFocused(true);
			return McInput.mouseClicked(this.airField, mouseX, mouseY, button, false);
		}
		this.suppressFocusClear = true;
		try {
			for (Row entry : this.children()) {
				if (entry.isMouseOver(mouseX, mouseY) && entry.mouseClicked(mouseX, mouseY, button)) {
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
	//?}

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


	/** The list's left edge: 1.20.1 exposes protected x0/y0; 1.20.2+ inherits
	 * AbstractContainerWidget's getX/getY. */
	private int listLeft() {
		//? if >=1.20.2 {
		return this.getX();
		//?} else {
		/*return this.x0;*/
		//?}
	}

	private int listTop() {
		//? if >=1.20.2 {
		return this.getY();
		//?} else {
		/*return this.y0;*/
		//?}
	}

	/** Row height: 26.1 renamed AbstractSelectionList.itemHeight to defaultEntryHeight. */
	private int entryRowHeight() {
		//? if >=26.1 {
		/*return this.defaultEntryHeight;*/
		//?} else {
		return this.itemHeight;
		//?}
	}

	/** Claims the scrollbar area for mouse routing. 26.1 exposes a hit helper; earlier
	 * versions draw the bar inside the list bounds, so the base isMouseOver covers it. */
	private boolean overScrollbar(double x, double y) {
		//? if >=26.1 {
		/*return this.isOverScrollbar(x, y);*/
		//?} else {
		// the bar is drawn at the widget's right edge (scrollBarX), outside the
		// bounds the Screen uses to route clicks: claim that 6px strip explicitly,
		// or a scrollbar click never reaches this widget (the wheel still works)
		if (!McList.scrollable(this)) return false;
		int barX = this.scrollBarPosition();
		return x >= barX && x <= barX + 6
				&& y >= this.listTop() && y < this.listTop() + this.height;
		//?}
	}

	/** The scrollbar's x position under this version's API name. */
	private int scrollBarPosition() {
		//? if >=1.21.2 {
		return this.scrollBarX();
		//?} else {
		/*return this.getScrollbarPosition();*/
		//?}
	}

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
		//? if >=1.20.2 {
		super(client, width, height, top, itemHeight);
		//?} else {
		/*super(client, width, height, top, top + height, itemHeight);*/
		//?}
		// the base list paints its own top/bottom strips AFTER earlier screen children
		// with depthFunc ALWAYS on old versions, hiding the tab row/header drawn above
		// it; our rows draw their own backgrounds
		//? if <1.21 {
		/*this.setRenderTopAndBottom(false);*/
		//?}
		this.rebuild = rebuild;

		// leave room for the "Air items" caption at x=8 (the field used to cover it),
		// but never let the field leave the list on very narrow screens
		int captionWidth = client.font.width(McText.translatable("trademaster.column.air_items"));
		int airFieldX = Math.min(8 + captionWidth + 4, Math.max(8, this.width - 40));
		int airFieldWidth = Math.max(30, this.width - 5 - airFieldX);
		if (airFieldWidth > this.width - airFieldX - 140) {
			airFieldWidth = Math.max(30, this.width - airFieldX - 140);
		}
		this.airField = new EditBox(client.font, airFieldX, AIR_Y,
				airFieldWidth, 14, McText.literal("air items"));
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

		//? if >=1.20.2 {
	@Override
	protected void renderListBackground(GuiGraphics context) { drawListBackground(new McGraphics(context)); }
	//?} elif >=1.20 {
	/*@Override
	protected void renderBackground(GuiGraphics context) { drawListBackground(new McGraphics(context)); }*/
	//?} else {
	/*@Override
	protected void renderBackground(com.mojang.blaze3d.vertex.PoseStack context) { drawListBackground(new McGraphics(context)); }*/
	//?}

	private void drawListBackground(McGraphics context) {
		this.setSelected(null);
		Font font = Minecraft.getInstance().font;
		context.fill(5, AIR_Y - 1, this.width - 5, AIR_Y + 15, 0x1AC7C0C0);
		Component airCaption = McText.translatable("trademaster.column.air_items");
		if (McWidget.getX(this.airField) >= 8 + font.width(airCaption) + 4) {
			context.drawString(font, airCaption, 8, AIR_Y + 4, 0xFF202020);
		}
		int hintX = McWidget.getX(this.airField) + this.airField.getWidth() + 6;
		int hintWidth = this.width - hintX - 4;
		if (hintWidth >= 8) {
			String hint = McText.translatable("trademaster.air.hint").getString();
			context.drawString(font, McText.literal(Row.fit(font, hint, hintWidth)), hintX, AIR_Y + 4, 0xFF606060);
		}
		context.renderWidget(this.airField, 0, 0, 0.0f);

		// the labels line up with the enchantment rows' three fields
		int right = this.getRowLeft() + this.getRowWidth() - 2;
		int costWidth = costWidthFor(this.getRowWidth());
		context.drawString(font, McText.translatable("trademaster.column.cost_a"),
				right - NUM_WIDTH - FIELD_GAP - costWidth * 2 - FIELD_GAP * 2 + 2, 48, 0xFF202020);
		context.drawString(font, McText.translatable("trademaster.column.cost_b"),
				right - NUM_WIDTH - FIELD_GAP - costWidth + 2, 48, 0xFF202020);
		context.drawString(font, McText.translatable("trademaster.column.cost_count"),
				right - NUM_WIDTH + 2, 48, 0xFF202020);
		}


	//? if >=1.20.2 {
	@Override
	protected void renderListSeparators(GuiGraphics context) {
	}
	//?}

	//? if >=1.20.2 {
	@Override
	protected void updateWidgetNarration(NarrationElementOutput builder) {
	}
	//?} else {
	/*@Override
	public void updateNarration(NarrationElementOutput builder) {
	}*/
	//?}

	@Override
	public int getRowWidth() {
		return this.width - 12;
	}

	//? if >=1.21.2 {
	@Override
	protected int scrollBarX() {
		return this.width;
	}
	//?} else {
	/*@Override
	protected int getScrollbarPosition() {
		return this.width;
	}*/
	//?}

	@Override
	public boolean isMouseOver(double x, double y) {
		// the scrollbar sits on the widget's right edge, outside the bounds the Screen
		// uses to route mouse events: claim it explicitly. The air-item header band is
		// drawn ABOVE the widget's top (its rows start below it), so it must be claimed
		// too, or the Screen never routes a click there and the field can never focus.
		return super.isMouseOver(x, y) || this.overScrollbar(x, y)
				|| (x >= this.listLeft() && x < this.listLeft() + this.width
						&& y >= AIR_Y - 1 && y <= AIR_Y + 15);
	}

	/** First row's offset from the widget top: 26.1 places entries at getY()+2, while
	 * earlier lists' own getRowTop adds a 4px padding (header height is 0 here). */
	private int firstEntryOffset() {
		//? if >=26.1 {
		/*return 2;*/
		//?} else {
		return 4;
		//?}
	}

	@Override
	public int getRowTop(int index) {
		return this.listTop() + this.firstEntryOffset() - (int) McList.scrollAmount(this) + index * this.entryRowHeight();
	}

	@Override
	public int getRowLeft() {
		return this.listLeft() + this.width / 2 - this.getRowWidth() / 2 - 1;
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
			ResourceLocation id = McIds.tryParse(token.trim().toLowerCase(java.util.Locale.ROOT));
			if (id == null) continue;
			// a RESULT id must not become "not charged": the same list also gates the
			// target/good result checks, so this would silently disable them
			if (id.equals(dev.trademaster.config.TradeOfferSpec.ENCHANTED_BOOK)
					|| !config.goodsForResult(id).isEmpty()) {
				rejected = true;
				continue;
			}
			if (!items.contains(id.toString())) items.add(id.toString());
		}
		// the sentinel is structural (specs write it): never let clearing the field drop it
		String airSentinel = McIds.mc("air").toString();
		if (!items.contains(airSentinel)) items.add(0, airSentinel);
		// refuse instead of writing a list the loader would truncate on the next
		// start (which would silently delete the overflow)
		if (items.size() > TradeMasterConfig.MAX_AIR_ITEMS) {
			message(McText.translatable("trademaster.offers.air_too_many",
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
		// a huge cap: the field must stay editable for big hand-edited lists, not
		// leave only one spare character (which would truncate a paste)
		this.airField.setMaxLength(1_000_000);
		// do not reset the caret/selection when the text is already current
		if (!this.airField.getValue().equals(joined)) McEditBox.setValue(this.airField, joined);
		if (rejected) {
			message(McText.translatable("trademaster.offers.air_rejected").withStyle(net.minecraft.ChatFormatting.RED));
		}
	}

	/** A chat notice (visible after this screen closes). */
	private static void message(net.minecraft.network.chat.Component component) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) dev.trademaster.compat.McPlayer.sendSystemMessage(mc.player, component);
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

	//? if >=26.1 {
	/*@Override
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
		if (click.button() != McInput.primaryClickButton()) return super.mouseClicked(click, doubled);
		if (this.airField.isMouseOver(click.x(), click.y())) {
			// a deliberate focus change commits the drafts the air-field click leaves
			for (Row row : this.children()) {
				for (EditBox field : row.fields()) field.setFocused(false);
				row.commit();
			}
			this.airField.setFocused(true);
			return this.airField.mouseClicked(click, doubled);
		}
		for (Row row : this.children()) {
			boolean onField = false;
			for (EditBox field : row.fields()) {
				if (field.isMouseOver(click.x(), click.y())) onField = true;
				else field.setFocused(false);
			}
			if (!onField) row.commit();
		}
		// a click anywhere else deliberately leaves the air field: commit it BEFORE the
		// row action runs (AddGood validates against the live air list)
		this.applyAirField();
		this.airField.setFocused(false);
		this.suppressFocusClear = true;
		try {
			return super.mouseClicked(click, doubled);
		} finally {
			this.suppressFocusClear = false;
		}
	}*/
	//?} else {
	@Override
	public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
		if (this.airField.isFocused()) return McInput.keyPressed(this.airField, keyCode, scanCode, modifiers) || super.keyPressed(keyCode, scanCode, modifiers);
		for (EditBox field : allFields()) {
			if (field.isFocused()) return McInput.keyPressed(field, keyCode, scanCode, modifiers);
		}
		return super.keyPressed(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
		if (this.airField.isFocused()) McInput.keyReleased(this.airField, keyCode, scanCode, modifiers);
		for (EditBox field : allFields()) {
			if (field.isFocused()) McInput.keyReleased(field, keyCode, scanCode, modifiers);
		}
		return super.keyReleased(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean charTyped(char c, int modifiers) {
		if (this.airField.isFocused()) return McInput.charTyped(this.airField, c, modifiers) || super.charTyped(c, modifiers);
		if (!McInput.isAllowedChatCharacter(c)) return false;
		boolean consumed = false;
		for (EditBox field : allFields()) {
			consumed |= McInput.charTyped(field, c, modifiers);
		}
		// consuming matters: the screen falls back to the list and would deliver the
		// same character a second time
		return consumed || super.charTyped(c, modifiers);
	}

	@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		// right-click is not an edit gesture: do not reconcile/blur/commit drafts
		if (button != McInput.primaryClickButton()) return super.mouseClicked(mouseX, mouseY, button);
		// the air field lives in the fixed header, outside the rows, so this list owns
		// its clicks (an EditBox does not take focus on its own). Handle the air field
		// FIRST: its band can overlap a stale row rect (rows are drawn by last-frame
		// geometry), which used to leave that row's field focused as well (two focuses).
		if (this.airField.isMouseOver(mouseX, mouseY)) {
			// a deliberate focus change commits the drafts the air-field click leaves
			for (Row row : this.children()) {
				for (EditBox field : row.fields()) field.setFocused(false);
				row.commit();
			}
			this.airField.setFocused(true);
			return McInput.mouseClicked(this.airField, mouseX, mouseY, button, false);
		}
		// a field the pointer is NOT on commits its draft — judged by the FIELD rect, not
		// the row rect, or a click on a row's empty area would blur without committing
		for (Row row : this.children()) {
			boolean onField = false;
			for (EditBox field : row.fields()) {
				if (field.isMouseOver(mouseX, mouseY)) onField = true;
				else field.setFocused(false);
			}
			if (!onField) row.commit();
		}
		// a click elsewhere deliberately leaves the air field: commit it BEFORE the
		// row action runs (AddGood validates against the live air list)
		this.applyAirField();
		this.airField.setFocused(false);
		this.suppressFocusClear = true;
		try {
			return super.mouseClicked(mouseX, mouseY, button);
		} finally {
			this.suppressFocusClear = false;
		}
	}
	//?}

	//? if >=26.1 {
	/*@Override
	public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent drag, double mouseX, double mouseY) {
		if (this.airField.isFocused()) return this.airField.mouseDragged(drag, mouseX, mouseY);
		return super.mouseDragged(drag, mouseX, mouseY);
	}*/
	//?} else {
	@Override
	public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
		if (this.airField.isFocused()) return McInput.mouseDragged(this.airField, mouseX, mouseY, button, dragX, dragY);
		return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
	}
	//?}

	@Override
	public void setScrollAmount(double amount) {
		double before = McList.scrollAmount(this);
		super.setScrollAmount(amount);
		if (McList.scrollAmount(this) == before || this.suppressFocusClear) return;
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

		// 26.1 replaced Entry.render(GuiGraphics,int,int,int,int,int,int,int,boolean,float) with
		// Entry.extractContent(...): the row geometry is passed as render() arguments on
		// <=1.21.11 but read from the entry on 26.1+. Both stash it and delegate to drawRow.
		//? if >=26.1 {
		/*@Override
		public void extractContent(GuiGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			this.x = this.getX();
			this.y = this.getY();
			this.entryWidth = this.getWidth();
			this.entryHeight = this.getHeight();
			drawRow(new McGraphics(context), mouseX, mouseY, hovered, deltaTicks);
		}*/
		//?} elif >=1.20 {
		@Override
		public void render(GuiGraphics context, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			this.x = left;
			this.y = top;
			this.entryWidth = width;
			this.entryHeight = height + 4;
			drawRow(new McGraphics(context), mouseX, mouseY, hovered, deltaTicks);
		}
		//?} else {
		/*@Override
		public void render(com.mojang.blaze3d.vertex.PoseStack context, int index, int top, int left, int width, int height, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			this.x = left;
			this.y = top;
			this.entryWidth = width;
			this.entryHeight = height + 4;
			drawRow(new McGraphics(context), mouseX, mouseY, hovered, deltaTicks);
				}*/
		//?}

		protected abstract void drawRow(McGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks);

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
		//? if >=26.1 {
		/*boolean clickedIn(MouseButtonEvent click) {
			return click.x() > this.x && click.x() < this.x + this.entryWidth
					&& click.y() > this.y && click.y() < this.y + this.entryHeight - 4;
		}*/
		//?} else {
		boolean clickedIn(double mouseX, double mouseY) {
			return mouseX > this.x && mouseX < this.x + this.entryWidth
					&& mouseY > this.y && mouseY < this.y + this.entryHeight - 4;
		}
		//?}

		@Nullable
		EditBox focusedField() {
			for (EditBox field : fields()) {
				if (field.isFocused()) return field;
			}
			return null;
		}

		protected void prepare(McGraphics context) {
			context.fill(this.x, this.y, this.x + this.entryWidth, this.y + this.entryHeight - 4, 0x1AC7C0C0);
		}

		protected void place(McGraphics context, EditBox field, int x, int width,
				int mouseX, int mouseY, float deltaTicks) {
			// the layout is the only authority on the width: re-raising it to MIN_FIELD
			// here undid the narrow-row clamp and made the fields overlap
			field.setWidth(Math.max(1, width));
			field.setX(x);
			McWidget.setY(field, this.y + 3);
			McRender.pushPose(context);
			context.renderWidget(field, mouseX, mouseY, deltaTicks);
			McRender.popPose(context);
		}

		protected static String fit(Font font, String text, int width) {
			if (font.width(text) <= width) return text;
			String result = text;
			while (!result.isEmpty() && font.width(result + "…") > width) {
				result = result.substring(0, result.length() - 1);
			}
			return result + "…";
		}

		protected static @Nullable ResourceLocation parseItem(String text) {
			if (text == null || text.isBlank()) return null;
			String value = text.trim().toLowerCase(java.util.Locale.ROOT);
			// a namespaceless "book" means minecraft:book, like everywhere else
			return value.indexOf(':') >= 0
					? McIds.tryParse(value)
					: McIds.tryParse("minecraft:" + value);
		}

		protected static boolean knownItem(ResourceLocation id) {
			return McRegistry.value(McBuiltIn.items(), id) != null;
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
			EditBox box = new EditBox(Minecraft.getInstance().font, 0, 0, 40, 14, McText.literal(name));
			box.setMaxLength(Math.max(128, value == null ? 0 : value.length()));
			McEditBox.setValue(box, value);
			box.setResponder(text -> {});
			return box;
		}

		//? if >=26.1 {
		/*@Override
		public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
			if (click.button() != McInput.primaryClickButton()) return false;
			for (EditBox field : fields()) {
				if (field.isMouseOver(click.x(), click.y()) && field.mouseClicked(click, doubled)) {
					field.setFocused(true);
					return true;
				}
			}
			return false;
		}*/
		//?} else {
		@Override
		public boolean mouseClicked(double mouseX, double mouseY, int button) {
			if (button != McInput.primaryClickButton()) return false;
			return handleMouseClicked(mouseX, mouseY, button, false);
		}
		//?}

		private boolean handleMouseClicked(double mouseX, double mouseY, int button, boolean doubled) {
			for (EditBox field : fields()) {
				if (field.isMouseOver(mouseX, mouseY) && McInput.mouseClicked(field, mouseX, mouseY, button, doubled)) {
					field.setFocused(true);
					return true;
				}
			}
			return false;
		}

		//? if >=26.1 {
		/*@Override
		public boolean mouseDragged(MouseButtonEvent drag, double mouseX, double mouseY) {
			for (EditBox field : fields()) {
				if (field.isFocused() && field.mouseDragged(drag, mouseX, mouseY)) return true;
			}
			return false;
		}*/
		//?} else {
		@Override
		public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
			return handleMouseDragged(mouseX, mouseY, button, dragX, dragY);
		}
		//?}

		private boolean handleMouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
			for (EditBox field : fields()) {
				if (field.isFocused() && McInput.mouseDragged(field, mouseX, mouseY, button, dragX, dragY)) return true;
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

		public void drawRow(McGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			String label = McText.translatable(this.labelKey).getString();
			context.drawString(font, McText.literal(fit(font, label, Math.max(0, this.entryWidth - 8))),
					this.x + 4, this.y + 6, 0xFF404040);
		}
	}

	/** One enchantment: the Cost A item, the Cost B item and its amount. */
	public static class OfferRow extends Row {

		private final ResourceLocation id;
		/** Per-frame cache: the name only changes when the row is rebuilt, and fit()
		 * cuts character by character (see SettingsListWidget's caches). */
		private @Nullable String nameCache = null;
		private int nameCacheWidth = -1;
		private Component nameText = McText.empty();
		private final EditBox costAField;
		private final EditBox costBField;
		private final EditBox countField;
		private @Nullable String errorKey = null;

		public OfferRow(ResourceLocation id) {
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
			ResourceLocation itemA = parseItem(this.costAField.getValue());
			ResourceLocation itemB = parseItem(this.costBField.getValue());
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
			// compare with the EFFECTIVE spec: a fresh target has no map entry but
			// already EQUALS the defaults, so materialising it on every click/close
			// would rewrite the file once per enchantment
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

		public void drawRow(McGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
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
				this.nameText = McText.literal(fit(font, this.nameCache, nameWidth));
			}
			context.drawString(font, this.nameText, this.x + 4, this.y + 6, 0xFFFFFFFF);
			if (this.errorKey != null) {
				context.drawString(font, McText.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
			place(context, this.costAField, costAX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.costBField, costBX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.countField, countX, NUM_WIDTH, mouseX, mouseY, deltaTicks);
		}
	}

	/** Drops a custom good and every key-addressed naming/history reference to it, so
	 * reusing the generated id later cannot inherit stale alias or villager-name state. */
	private static void removeGood(TradeMasterConfig config, ResourceLocation id) {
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

	/** One custom good. Its stable key is the identity; the result item and the three
	 * filter rows below describe which offers it accepts. */
	public static class GoodRow extends Row {

		private final ResourceLocation id;
		private final @Nullable Runnable rebuild;
		/** See OfferRow's note: the fitted name is cached per width. */
		private @Nullable String nameCache = null;
		private int nameCacheWidth = -1;
		private Component nameText = McText.empty();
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
			ResourceLocation itemA = parseItem(this.costAField.getValue());
			ResourceLocation itemB = parseItem(this.costBField.getValue());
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

		//? if >=26.1 {
		/*@Override
		public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
			if (click.button() != McInput.primaryClickButton()) return false;
			return super.mouseClicked(click, doubled) || handleMouseClicked(click.x(), click.y());
		}*/
		//?} else {
		@Override
		public boolean mouseClicked(double mouseX, double mouseY, int button) {
			if (button != McInput.primaryClickButton()) return false;
			return super.mouseClicked(mouseX, mouseY, button) || handleMouseClicked(mouseX, mouseY);
		}
		//?}

		private boolean handleMouseClicked(double mouseX, double mouseY) {
			if (mouseY <= this.y || mouseY >= this.y + this.entryHeight - 4) return false;
			int[] layout = this.layout();
			int removeX = layout[0];
			int toggleX = layout[1];
			TradeMasterConfig config = TradeMasterConfig.INSTANCE;
			GoodSpec existing = config.goodFor(this.id);
			if (existing == null) return false;
			if (mouseX >= removeX && mouseX < removeX + 16) {
				removeGood(config, existing.id());
				config.save();
				if (this.rebuild != null) this.rebuild.run();
				return true;
			}
			if (mouseX >= toggleX && mouseX < toggleX + 14) {
				boolean enable = !existing.enabled();
				if (enable) {
					// same enable-time collision gate as the enchantments tab
					String conflict = AliasListWidget.enableConflict(existing);
					if (conflict != null) {
						message(McText.translatable(conflict).withStyle(net.minecraft.ChatFormatting.RED));
						return true;
					}
				}
				config.goods.set(config.goods.indexOf(existing), existing.withEnabled(enable));
				config.save();
				return true;
			}
			return false;
		}

		/** Lays out the five fields and the two icon buttons inside the row; returns
		 * {removeX, toggleX, costAX, costBX, amountX, priceX, countX, costWidth, numWidth, nameWidth}.
		 * Wide rows keep the historical geometry; narrow rows compress the fields (and
		 * finally the label) instead of pushing any control left of the row. */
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
				// compressed narrow layout: icons stay clamped inside the row, the label
				// shrinks to zero first, and all five fields share the remaining width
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

		public void drawRow(McGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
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
					this.nameText = McText.literal(fit(font, this.nameCache, nameWidth));
				}
				context.drawString(font, this.nameText, this.x + 4, this.y + 6,
						enabled ? 0xFFFFFFFF : 0xFF808080);
			}
			if (this.errorKey != null) {
				context.drawString(font, McText.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
			context.drawString(font, McText.literal(enabled ? "\u25A3" : "\u25A2"), toggleX + 2, this.y + 6,
					enabled ? 0xFF00C000 : 0xFF808080);
			context.drawString(font, McText.literal("\u2715"), removeX + 4, this.y + 6, 0xFFFF5555);
			place(context, this.costAField, costAX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.costBField, costBX, costWidth, mouseX, mouseY, deltaTicks);
			place(context, this.resultCountField, amountX, numWidth, mouseX, mouseY, deltaTicks);
			place(context, this.priceField, priceX, numWidth, mouseX, mouseY, deltaTicks);
			place(context, this.countField, countX, numWidth, mouseX, mouseY, deltaTicks);
		}
	}

	/** One filter field of a custom good: the item custom name, the structured
	 * enchantment list, or the raw NBT subset. Edits commit on blur like every other
	 * field and keep the good's stable key and trade shape. */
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

		private final ResourceLocation id;
		private final Kind kind;
		private final @Nullable Runnable refreshRows;
		private final EditBox field;
		private @Nullable String errorKey = null;
		/** Last value the config accepted: flushEdits commits every row on a tab
		 * switch/ESC, so an UNEDITED row must not write its displayed subset back
		 * (that used to erase an invalid raw filter and re-arm the good). */
		private String committed;
		private boolean dirty = false;

		public GoodFilterRow(ResourceLocation id, Kind kind, @Nullable Runnable refreshRows) {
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
					ResourceLocation result = parseItem(value);
					if (result == null || result.equals(TradeOfferSpec.AIR)
							|| result.equals(TradeOfferSpec.ENCHANTED_BOOK)
							|| config.isAirItem(result)
							|| McRegistry.value(McBuiltIn.items(), result) == null) {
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

		public void drawRow(McGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			Component label = McText.translatable(this.kind.labelKey);
			int labelWidth = Math.min(96, font.width(label));
			int fieldX = this.x + 4 + labelWidth + 6;
			int fieldWidth = Math.max(20, this.x + this.entryWidth - 6 - fieldX);
			context.drawString(font, label, this.x + 4, this.y + 6, 0xFFE0E000);
			place(context, this.field, fieldX, fieldWidth, mouseX, mouseY, deltaTicks);
			if (this.errorKey != null) {
				context.drawString(font, McText.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
		}
	}

	/** Formats a good's include and exclude enchantment filters as editable text. */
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

		//? if >=26.1 {
		/*@Override
		public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
			if (click.button() != McInput.primaryClickButton()) return false;
			return super.mouseClicked(click, doubled) || handleMouseClicked(click.x(), click.y());
		}*/
		//?} else {
		@Override
		public boolean mouseClicked(double mouseX, double mouseY, int button) {
			if (button != McInput.primaryClickButton()) return false;
			return super.mouseClicked(mouseX, mouseY, button) || handleMouseClicked(mouseX, mouseY);
		}
		//?}

		private boolean handleMouseClicked(double mouseX, double mouseY) {
			int plusX = this.x + this.entryWidth - 2 - 14;
			if (mouseY > this.y && mouseY < this.y + this.entryHeight - 4
					&& mouseX >= plusX && mouseX < plusX + 14) {
				return this.add();
			}
			return false;
		}

		/** Creates a good variant with a fresh stable key. */
		private boolean add() {
			ResourceLocation result = parseItem(this.resultField.getValue());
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
			// a good pays the price slot in emeralds by default and requires no second
			// cost until one is entered; the stable key is its identity, so several
			// NBT variants of one result item may be added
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
		private static boolean resultItemMissing(ResourceLocation id) {
			return McRegistry.value(McBuiltIn.items(), id) == null;
		}

		public void drawRow(McGraphics context, int mouseX, int mouseY, boolean hovered, float deltaTicks) {
			prepare(context);
			Font font = Minecraft.getInstance().font;
			int plusX = this.x + this.entryWidth - 2 - 14;
			int fieldWidth = Math.max(40, Math.min(100, plusX - FIELD_GAP - (this.x + 4) - 60));
			int fieldX = plusX - FIELD_GAP - fieldWidth;
			String label = McText.translatable("trademaster.offers.add_good").getString();
			context.drawString(font, McText.literal(fit(font, label, Math.max(0, fieldX - FIELD_GAP - (this.x + 4)))),
					this.x + 4, this.y + 6, 0xFFE0E000);
			context.drawString(font, McText.literal("+"), plusX + 4, this.y + 6, 0xFF00C000);
			if (this.errorKey != null) {
				context.drawString(font, McText.translatable(this.errorKey), this.x + 4, this.y + 16, 0xFFFF5555);
			}
			place(context, this.resultField, fieldX, fieldWidth, mouseX, mouseY, deltaTicks);
		}
	}
}
