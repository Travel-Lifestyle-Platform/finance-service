package dev.lifestyle.finance;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** The fixed categories (Finance product), and a first guess from the words of a note. FIXED holds recurring costs only. */
enum Category {

	GROCERIES, EATING_OUT, GOING_OUT, TRANSPORT, TRAVEL, HOME, HEALTH, SHOPPING, FIXED, OTHER;

	// A word matches when it starts with one of these stems ("яйц" matches "яйца", "яйце"). Bulgarian and English.
	private static final Map<Category, List<String>> STEMS = Map.of(
		GROCERIES, List.of("хляб", "мляк", "яйц", "сирен", "кашкавал", "месо", "пиле", "кайм", "наден", "салам", "шунк", "плод",
			"зеленч", "домат", "краставиц", "картоф", "лук", "банан", "ябълк", "портокал", "лимон", "крекер", "бисквит", "шоколад",
			"вода", "сок", "олио", "брашн", "захар", "ориз", "макарон", "кисел", "масло", "риба", "бира", "вино", "лидл", "кауфланд",
			"била", "фантастико", "т-маркет", "супермаркет", "магазин", "пазар", "bread", "milk", "egg", "cheese", "meat",
			"chicken", "fruit", "vegetable", "tomato", "potato", "banana", "apple", "cracker", "water", "juice", "rice", "pasta",
			"butter", "lidl", "kaufland", "billa", "grocer", "supermarket"),
		EATING_OUT, List.of("ресторант", "механ", "обяд", "вечеря", "закуск", "пица", "бургер", "дюнер", "дейвър", "кафе", "кафене",
			"сладкарниц", "доставк", "restaurant", "lunch", "dinner", "breakfast", "pizza", "burger", "coffee", "cafe", "takeaway"),
		GOING_OUT, List.of("клуб", "бар", "кино", "концерт", "театър", "парти", "дискотек", "club", "bar", "cinema", "concert",
			"theatre", "theater", "party"),
		TRANSPORT, List.of("такси", "бензин", "гориво", "дизел", "метро", "автобус", "трамва", "градски", "паркинг", "винетк", "лизинг",
			"сервиз", "гум", "taxi", "uber", "bolt", "fuel", "petrol", "diesel", "metro", "bus", "tram", "parking", "toll", "leasing"),
		TRAVEL, List.of("хотел", "самолет", "полет", "билет", "ферибот", "квартир", "екскурз", "почивк", "hotel", "flight", "airbnb",
			"booking", "ferry", "trip", "hostel"),
		HOME, List.of("наем", "ток", "парно", "интернет", "телефон", "мобилен", "кабел", "сметк", "входн", "rent", "electricity",
			"heating", "internet", "phone", "utilities"),
		HEALTH, List.of("аптек", "лекар", "зъболекар", "лекарств", "витамин", "преглед", "болниц", "фитнес", "pharmacy", "doctor",
			"dentist", "medicine", "vitamin", "gym"),
		SHOPPING, List.of("дрех", "обувк", "техник", "подарък", "козмет", "клечк", "emag", "amazon", "clothes", "shoes", "gift",
			"cosmetic"));

	/** The category of the first word that matches a stem; {@code OTHER} when none does. */
	static Category guess(String note) {
		for (String word : note.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}-]+")) {
			if (word.length() < 3) {
				continue;
			}
			for (Category category : values()) {
				if (STEMS.getOrDefault(category, List.of()).stream().anyMatch(word::startsWith)) {
					return category;
				}
			}
		}
		return OTHER;
	}

	static Optional<Category> parse(String name) {
		try {
			return Optional.of(valueOf(name));
		}
		catch (IllegalArgumentException | NullPointerException e) {
			return Optional.empty();
		}
	}

	/** Same text, same key: "Крекери " and "крекери" remember the same choice. */
	static String key(String note) {
		return note.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
	}

}
