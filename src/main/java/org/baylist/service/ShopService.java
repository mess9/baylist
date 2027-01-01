package org.baylist.service;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ShopList;
import org.baylist.dto.telegram.ShopList.Group;
import org.baylist.dto.telegram.ShopList.Item;
import org.baylist.dto.todoist.ProjectDto;
import org.baylist.dto.todoist.SectionDto;
import org.baylist.dto.todoist.api.TaskResponse;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.api.objects.richblock.RichBlock;
import org.telegram.telegrambots.meta.api.objects.richblock.RichBlockButtons;
import org.telegram.telegrambots.meta.api.objects.richblock.RichBlockFooter;
import org.telegram.telegrambots.meta.api.objects.richblock.RichBlockSectionHeading;
import org.telegram.telegrambots.meta.api.objects.richtext.RichMessage;
import org.telegram.telegrambots.meta.api.objects.richtext.RichMessageButton;
import org.telegram.telegrambots.meta.api.objects.richtext.RichText;
import org.telegram.telegrambots.meta.api.objects.richtext.RichTextConcat;
import org.telegram.telegrambots.meta.api.objects.richtext.RichTextPlain;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.baylist.util.Util.escapeHtml;
import static org.baylist.util.Util.getName;

/**
 * Список покупок, где каждый товар - это кнопка прямо в тексте сообщения (Rich Message).
 * Обычные кнопки под сообщением не подходят: их текст нельзя прижать к левому краю.
 * Всё состояние списка читается из самого сообщения, поэтому он переживает перезапуск бота.
 */
@Service
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class ShopService {

	public static final String OPEN = "open";
	public static final String BUY = "buy";
	public static final String RETURN = "return";
	public static final String REFRESH = "refresh";
	public static final String DONE = "done";
	public static final String NOTHING = "nothing"; // заголовки в списках старого вида, которые ещё висят в чатах

	static final int MAX_TASKS = 100; // Telegram принимает до 500 блоков, а предел числа кнопок не называет
	static final int MAX_NAME_LENGTH = 40;

	private static final String TO_BUY = "○ ";
	private static final String BOUGHT = "✅ ";
	private static final String STRIKE = "\u0336"; // теги в тексте кнопки запрещены, поэтому зачёркивает сам символ

	TodoistService todoistService;
	MarksBuffer marksBuffer;

	/**
	 * @return пусто, если в Todoist нет проекта со списком покупок
	 */
	public Optional<ShopList> load(User owner) {
		ProjectDto project = todoistService.getBuylistProjectDto(owner);
		return project.getProject() == null ? Optional.empty() : Optional.of(shopList(project));
	}

	/**
	 * Галочка попадёт в Todoist чуть позже, вместе с остальными.
	 */
	public void setBought(User owner, String taskId, boolean bought, long chatId) {
		marksBuffer.add(owner, taskId, bought, chatId);
	}

	public void finish(User owner) {
		marksBuffer.sendSoon(owner);
	}

	public String html(ShopList list, User owner, User viewer) {
		return header(list, owner, viewer)
				+ groupsHtml(list, item -> taskButton(owner.userId(), item))
				+ (list.notice() == null ? "" : "<footer>" + escapeHtml(list.notice()) + "</footer>");
	}

	public String toast(ShopList list, String taskId) {
		return list.find(taskId)
				.map(i -> (i.bought() ? BOUGHT : "вернул в список: ") + i.name()
						+ " · куплено %d из %d".formatted(list.bought(), list.total()))
				.orElse(null);
	}

	/**
	 * Итог похода: нажимать больше нечего, остались только некупленные товары.
	 */
	public String finalHtml(ShopList list, User owner, User viewer) {
		ShopList left = list.left();
		return header(list, owner, viewer)
				+ (left.groups().isEmpty() ? "" : "<p>осталось:</p>")
				+ groupsHtml(left, item -> "<p>" + TO_BUY + escapeHtml(item.name()) + "</p>");
	}

	/**
	 * Обратное к {@link #html}: восстанавливает список из сообщения, которое прислал Telegram.
	 */
	public static ShopList parse(RichMessage message) {
		List<Group> groups = new ArrayList<>();
		String notice = null;
		for (RichBlock block : message.getBlocks()) {
			switch (block) {
				case RichBlockSectionHeading heading -> groups.add(new Group(plain(heading.getText()), new ArrayList<>()));
				case RichBlockButtons buttons when !groups.isEmpty() ->
						buttons.getButtons().forEach(b -> groups.getLast().items().add(item(b)));
				case RichBlockFooter footer -> notice = plain(footer.getText());
				default -> { // заголовок с прогрессом собирается заново
				}
			}
		}
		return new ShopList(groups.stream().filter(g -> !g.items().isEmpty()).toList(), notice);
	}

	public InlineKeyboardMarkup listKeyboard(User owner) {
		return new InlineKeyboardMarkup(List.of(new InlineKeyboardRow(
				button("🔄 обновить", data(owner.userId(), REFRESH)),
				button("🏁 готово", data(owner.userId(), DONE)))));
	}

	public InlineKeyboardMarkup ownersKeyboard(List<User> owners) {
		return new InlineKeyboardMarkup(owners.stream()
				.map(o -> new InlineKeyboardRow(button(getName(o), data(o.userId(), OPEN))))
				.toList());
	}

	public static InlineKeyboardButton openButton(long ownerId) {
		return button("🛒 в магазин", data(ownerId, OPEN));
	}

	private static ShopList shopList(ProjectDto project) {
		List<Group> groups = new ArrayList<>();
		addGroup(groups, "Без категории", project.getTasksWithoutSection());
		for (SectionDto section : project.getSections()) {
			addGroup(groups, section.getSection().getName(), section.getTasks());
		}
		int free = MAX_TASKS;
		int hidden = 0;
		List<Group> shown = new ArrayList<>();
		for (Group group : groups) {
			List<Item> items = group.items().stream().limit(free).toList();
			free -= items.size();
			hidden += group.items().size() - items.size();
			if (!items.isEmpty()) shown.add(new Group(group.name(), items));
		}
		return new ShopList(shown, hidden == 0 ? null : "ещё %d, появятся после «обновить»".formatted(hidden));
	}

	private static void addGroup(List<Group> groups, String name, List<TaskResponse> tasks) {
		groups.add(new Group(capitalize(cut(name)), tasks.stream()
				.map(t -> new Item(t.getId(), cut(t.getContent()), false))
				.toList()));
	}

	private static String header(ShopList list, User owner, User viewer) {
		String title = owner.userId().equals(viewer.userId()) ? "" : ": " + getName(owner);
		String progress;
		if (list.total() == 0) {
			progress = "открытых задач нет, покупать нечего";
		} else if (list.bought() == list.total()) {
			progress = "всё куплено 🎉";
		} else {
			progress = "куплено %d из %d".formatted(list.bought(), list.total());
		}
		return "<h3>🛒 Список покупок" + escapeHtml(title) + "</h3><p>" + progress + "</p>";
	}

	private static String groupsHtml(ShopList list, Function<Item, String> itemHtml) {
		return list.groups().stream()
				.map(g -> "<hr/><h4>" + escapeHtml(g.name()) + "</h4>"
						+ g.items().stream().map(itemHtml).collect(Collectors.joining()))
				.collect(Collectors.joining());
	}

	private static String taskButton(long ownerId, Item item) {
		return "<tg-button-row align=\"left\"><tg-button type=\"callback_data\" style=\"link\" data=\"%s\">%s</tg-button></tg-button-row>"
				.formatted(data(ownerId, item.bought() ? RETURN : BUY, item.taskId()),
						escapeHtml(item.bought() ? BOUGHT + strike(item.name()) : TO_BUY + item.name()));
	}

	private static Item item(RichMessageButton button) {
		String[] parts = button.getCallbackData().split(":"); // shop:владелец:действие:задача
		return new Item(parts[3], plain(button.getText()).substring(TO_BUY.length()).replace(STRIKE, ""), // обе отметки одной длины
				parts[2].equals(RETURN));
	}

	private static String plain(RichText text) {
		return switch (text) {
			case RichTextPlain p -> p.getText();
			case RichTextConcat c -> c.getTexts().stream().map(ShopService::plain).collect(Collectors.joining());
			default -> "";
		};
	}

	// эмодзи и составные символы не трогаем: от лишнего знака внутри они распадаются
	private static String strike(String name) {
		return name.codePoints()
				.mapToObj(c -> Character.toString(c) + (Character.isLetterOrDigit(c) || c < 128 ? STRIKE : ""))
				.collect(Collectors.joining());
	}

	private static String capitalize(String name) {
		return name.isEmpty() ? name : name.substring(0, 1).toUpperCase() + name.substring(1);
	}

	private static String cut(String name) {
		return name.length() <= MAX_NAME_LENGTH ? name : name.substring(0, MAX_NAME_LENGTH - 1) + "…";
	}

	private static String data(long ownerId, String... parts) {
		return Callbacks.SHOP.getCallbackData() + ownerId + ":" + String.join(":", parts);
	}

	private static InlineKeyboardButton button(String text, String data) {
		return InlineKeyboardButton.builder().text(text).callbackData(data).build();
	}

}
