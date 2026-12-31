package dev.trademaster.compat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McNbtContainsTest {

	@Test
	void configuredFieldsMustBePresentButExtraFieldsAreAllowed() {
		var live = McNbt.parse("{display:{Name:'\"Excalibur\"',Lore:['a','b']},Custom:1}");
		var filter = McNbt.parse("{display:{Name:'\"Excalibur\"'}}");
		assertNotNull(live);
		assertNotNull(filter);
		assertTrue(McNbt.contains(live, filter));
		assertFalse(McNbt.contains(live, McNbt.parse("{display:{Name:'\"Other\"'}}")));
		assertFalse(McNbt.contains(live, McNbt.parse("{Missing:1}")));
	}

	@Test
	void listsMatchConfiguredElementsAndAllowExtras() {
		var live = McNbt.parse("{Enchantments:[{id:'minecraft:sharpness',lvl:5},{id:'minecraft:mending',lvl:1}]}");
		var filter = McNbt.parse("{Enchantments:[{id:'minecraft:sharpness',lvl:5}]}");
		assertNotNull(live);
		assertNotNull(filter);
		assertTrue(McNbt.contains(live, filter));
		assertFalse(McNbt.contains(live, McNbt.parse("{Enchantments:[{id:'minecraft:sharpness',lvl:6}]}")));
	}

	@Test
	void numericWidthsCompareByValue() {
		var live = McNbt.parse("{Damage:5s,Other:1b}");
		var filter = McNbt.parse("{Damage:5}");
		assertNotNull(live);
		assertNotNull(filter);
		assertTrue(McNbt.contains(live, filter));
		assertFalse(McNbt.contains(live, McNbt.parse("{Damage:6}")));
	}

	@Test
	void numericPrecisionZeroAndListMultiplicity() {
		assertNotNull(McNbt.parse("{Big:9007199254740993L}"));
		assertFalse(McNbt.contains(McNbt.parse("{Big:9007199254740992L}"),
				McNbt.parse("{Big:9007199254740993L}")));
		assertTrue(McNbt.contains(McNbt.parse("{Zero:-0.0d}"), McNbt.parse("{Zero:0.0d}")));
		assertFalse(McNbt.contains(McNbt.parse("{L:[1]}"), McNbt.parse("{L:[1,1]}")));
		assertTrue(McNbt.contains(McNbt.parse("{L:[1,2,3]}"), McNbt.parse("{L:[2,1]}")));
	}

	@Test
	void enchantmentComponentShapesMatchEitherEra() {
		// 1.20.5-1.21.4 wrap the map in levels; 1.21.5+ store it flat
		var wrapped = McNbt.parse("{'minecraft:enchantments':{levels:{'minecraft:sharpness':5},show_in_tooltip:1b}}");
		var flat = McNbt.parse("{'minecraft:enchantments':{'minecraft:sharpness':5}}");
		var flatFilter = McNbt.parse("{'minecraft:enchantments':{'minecraft:sharpness':5}}");
		var wrappedFilter = McNbt.parse("{'minecraft:enchantments':{levels:{'minecraft:sharpness':5}}}");
		assertNotNull(wrapped);
		assertNotNull(flat);
		assertTrue(McNbt.enchantmentShapes(wrapped).stream().anyMatch(shape -> McNbt.contains(shape, flatFilter)));
		assertTrue(McNbt.enchantmentShapes(flat).stream().anyMatch(shape -> McNbt.contains(shape, wrappedFilter)));
		assertTrue(McNbt.enchantmentShapes(McNbt.parse("{Custom:1}")).isEmpty());
	}

	@Test
	void blankAndInvalidTextBehaviour() {
		assertTrue(McNbt.valid(""));
		assertTrue(McNbt.valid("{Custom:1}"));
		assertFalse(McNbt.valid("{not a compound"));
		assertNull(McNbt.parse("{not a compound"));
	}
}
