package org.baylist.service;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.todoist.ProjectDto;
import org.baylist.dto.todoist.SectionDto;
import org.baylist.dto.todoist.api.TaskResponse;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.baylist.util.Util.getName;

/**
 * Список покупок, где каждый товар - это кнопка с галочкой.
 * Всё состояние списка хранится в самих кнопках, поэтому он переживает перезапуск бота.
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
	public static final String NOTHING = "nothing"; // заголовки: нажать можно, но ничего не произойдёт

	static final int MAX_BUTTONS = 70; // Telegram принимает не больше 100 кнопок и ограничивает их общий размер
	static final int MAX_NAME_LENGTH = 40;
	static final int SHORT_NAME_LENGTH = 14; // такие названия помещаются по два в ряд

	private static final String TO_BUY = "⬜ ";
	private static final String BOUGHT = "✅ ";

	TodoistService todoistService;
	MarksBuffer marksBuffer;

	/**
	 * @return null, если в Todoist нет проекта со списком покупок
	 */
	public InlineKeyboardMarkup load(User owner) {
		ProjectDto project = todoistService.getBuylistProjectDto(owner);
		return project.getProject() == null ? null : keyboard(owner.userId(), project);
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

	/**
	 * @return та же клавиатура, где у товара стоит или снята галочка
	 */
	public InlineKeyboardMarkup mark(InlineKeyboardMarkup keyboard, long ownerId, String taskId, boolean bought) {
		String toBuyData = data(ownerId, BUY, taskId);
		String boughtData = data(ownerId, RETURN, taskId);
		return new InlineKeyboardMarkup(keyboard.getKeyboard().stream()
				.map(row -> new InlineKeyboardRow(row.stream()
						.map(b -> b.getCallbackData().equals(toBuyData) || b.getCallbackData().equals(boughtData)
								? button((bought ? BOUGHT : TO_BUY) + name(b), bought ? boughtData : toBuyData)
								: b)
						.toList()))
				.toList());
	}

	public String text(InlineKeyboardMarkup keyboard, User owner, User viewer) {
		int bought = names(keyboard, RETURN).size();
		int total = bought + names(keyboard, BUY).size();
		String progress;
		if (total == 0) {
			progress = "открытых задач нет, покупать нечего";
		} else if (bought == total) {
			progress = "всё куплено 🎉";
		} else {
			progress = "куплено %d из %d".formatted(bought, total);
		}
		return title(owner, viewer) + "\n" + progress;
	}

	public String finalText(InlineKeyboardMarkup keyboard, User owner, User viewer) {
		List<String> left = names(keyboard, BUY);
		String text = text(keyboard, owner, viewer);
		return left.isEmpty()
				? text
				: text + "\n\nосталось:\n" + left.stream().map(n -> " - " + n).collect(Collectors.joining("\n"));
	}

	public InlineKeyboardMarkup ownersKeyboard(List<User> owners) {
		return new InlineKeyboardMarkup(owners.stream()
				.map(o -> new InlineKeyboardRow(button(getName(o), data(o.userId(), OPEN))))
				.toList());
	}

	public static InlineKeyboardButton openButton(long ownerId) {
		return button("🛒 в магазин", data(ownerId, OPEN));
	}

	private static InlineKeyboardMarkup keyboard(long ownerId, ProjectDto project) {
		List<InlineKeyboardRow> rows = new ArrayList<>();
		int buttons = 0;
		int hidden = 0;
		for (Group group : groups(project)) {
			// заголовок без единого товара не нужен
			int free = Math.max(0, MAX_BUTTONS - buttons - 1);
			List<TaskResponse> shown = group.tasks().stream().limit(free).toList();
			hidden += group.tasks().size() - shown.size();
			if (shown.isEmpty()) continue;

			rows.add(new InlineKeyboardRow(button("— " + cut(group.name()) + " —", data(ownerId, NOTHING))));
			addTasks(rows, shown, ownerId);
			buttons += shown.size() + 1;
		}
		if (hidden > 0) {
			rows.add(new InlineKeyboardRow(button("ещё %d, появятся после «обновить»".formatted(hidden),
					data(ownerId, NOTHING))));
		}
		rows.add(new InlineKeyboardRow(
				button("🔄 обновить", data(ownerId, REFRESH)),
				button("🏁 готово", data(ownerId, DONE))));
		return new InlineKeyboardMarkup(rows);
	}

	private static List<Group> groups(ProjectDto project) {
		List<Group> groups = new ArrayList<>();
		groups.add(new Group("без категории", project.getTasksWithoutSection()));
		for (SectionDto section : project.getSections()) {
			groups.add(new Group(section.getSection().getName(), section.getTasks()));
		}
		return groups;
	}

	private static void addTasks(List<InlineKeyboardRow> rows, List<TaskResponse> tasks, long ownerId) {
		InlineKeyboardRow halfRow = null; // ряд, где есть место для ещё одного короткого названия
		for (TaskResponse task : tasks) {
			InlineKeyboardButton button = button(TO_BUY + cut(task.getContent()), data(ownerId, BUY, task.getId()));
			boolean isShort = task.getContent().length() <= SHORT_NAME_LENGTH;
			if (isShort && halfRow != null) {
				halfRow.add(button);
				halfRow = null;
			} else {
				InlineKeyboardRow row = new InlineKeyboardRow(button);
				rows.add(row);
				halfRow = isShort ? row : null;
			}
		}
	}

	private static List<String> names(InlineKeyboardMarkup keyboard, String action) {
		return keyboard.getKeyboard().stream()
				.flatMap(List::stream)
				.filter(b -> b.getCallbackData().contains(":" + action + ":"))
				.map(ShopService::name)
				.toList();
	}

	private static String name(InlineKeyboardButton button) {
		return button.getText().substring(TO_BUY.length()); // обе отметки одной длины
	}

	private static String title(User owner, User viewer) {
		return owner.userId().equals(viewer.userId()) ? "🛒 список покупок" : "🛒 список покупок: " + getName(owner);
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

	private record Group(String name, List<TaskResponse> tasks) {
	}

}
