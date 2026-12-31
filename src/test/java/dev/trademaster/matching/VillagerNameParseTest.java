package dev.trademaster.matching;

import net.minecraft.resources.ResourceLocation;
import dev.trademaster.compat.McIds;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VillagerNameParseTest {

	private static final ResourceLocation SHARP = McIds.of("trademaster", "legacy_parse_sharp");
	private static final ResourceLocation MEND = McIds.of("trademaster", "legacy_parse_mend");
	private static final Map<String, ResourceLocation> NAMES = Map.of("Sharpness", SHARP, "Mending", MEND);

	@Test
	void legacyBareDecimalLevelIsParsedWithThePriceToken() {
		var books = TradeMatcher.parseVillagerBooks("Sharpness 4000 10", NAMES);
		assertEquals(1, books.size());
		assertEquals(10, books.get(0).price());
		assertEquals(1, books.get(0).parts().size());
		assertEquals("Sharpness", books.get(0).parts().get(0).name());
		assertEquals(4000, books.get(0).parts().get(0).level());
	}

	@Test
	void legacyDecimalComboAndFollowingBookStillParse() {
		var combo = TradeMatcher.parseVillagerBooks("Sharpness 4000+Mending 1 10", NAMES);
		assertEquals(1, combo.size());
		assertEquals(10, combo.get(0).price());
		assertEquals(2, combo.get(0).parts().size());
		assertEquals(4000, combo.get(0).parts().get(0).level());
		assertEquals(1, combo.get(0).parts().get(1).level());

		var two = TradeMatcher.parseVillagerBooks("Sharpness I 10 Mending 4000 12", NAMES);
		assertEquals(2, two.size());
		assertEquals(10, two.get(0).price());
		assertEquals(1, two.get(0).parts().get(0).level());
		assertEquals(12, two.get(1).price());
		assertEquals(4000, two.get(1).parts().get(0).level());
	}
}
