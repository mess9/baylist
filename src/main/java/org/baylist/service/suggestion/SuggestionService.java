package org.baylist.service.suggestion;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.service.DictionaryService;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.baylist.util.log.TgLog.outputLog;

/**
 * Предлагает разложить по категориям задачи, которых нет в словарике, и запоминает согласованное.
 */
@Service
@Slf4j
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class SuggestionService {

	public static final String YES = "yes";
	public static final String NO = "no";

	static final int MAX_TASKS = 35; // чтобы итог со всеми задачами поместился в одно сообщение
	static final int MAX_TASK_LENGTH = 100;
	private static final Duration DIALOG_TTL = Duration.ofDays(1);

	CategoryClassifier classifier;
	DictionaryService dictionaryService;
	TelegramClient telegramClient;
	Map<String, SuggestionDialog> dialogs = new ConcurrentHashMap<>();

	/**
	 * В модель уходят и задачи отправителя, и слова из словарика получателя, поэтому нужно согласие обоих.
	 */
	public boolean isAllowed(User sender, User recipient) {
		return classifier.isConfigured() && sender.suggestCategories() && recipient.suggestCategories();
	}

	/**
	 * Работает в фоне: задачи к этому моменту уже отправлены, и сбой модели на них не влияет.
	 */
	@Async
	public void suggest(long chatId, User sender, User recipient, Collection<String> tasks) {
		try {
			Map<String, Set<String>> dictionary = dictionaryService.getDict(recipient.userId());
			List<String> suitable = tasks.stream()
					.filter(t -> t.length() <= MAX_TASK_LENGTH)
					.limit(MAX_TASKS)
					.toList();
			if (dictionary == null || suitable.isEmpty()) return;

			Map<String, List<String>> tasksByCategory = classifier.classify(suitable, dictionary);
			if (tasksByCategory.isEmpty()) return;

			SuggestionDialog dialog = new SuggestionDialog(sender.userId(), recipient.userId(), tasksByCategory);
			save(dialog);
			telegramClient.execute(outputLog(SendMessage.builder()
					.chatId(chatId)
					.text(text(dialog))
					.replyMarkup(keyboard(dialog))
					.build()));
		} catch (Exception e) {
			log.warn("не удалось подсказать категории", e);
		}
	}

	public Optional<SuggestionDialog> findDialog(String id, long userId) {
		return Optional.ofNullable(dialogs.get(id)).filter(d -> d.getUserId() == userId);
	}

	/**
	 * Заносит выбранные задачи текущего шага в словарик получателя и переносит их в раздел категории в Todoist.
	 */
	public void accept(SuggestionDialog dialog, User recipient) {
		List<String> tasks = dialog.selectedTasks();
		Optional<Category> category = dictionaryService.getCategoriesByUserIdNoCache(recipient.userId()).stream()
				.filter(c -> c.name().equalsIgnoreCase(dialog.step().category()))
				.findAny();
		// категорию могли удалить, пока сообщение висело в чате
		if (tasks.isEmpty() || category.isEmpty()) {
			dialog.next();
			return;
		}
		dialog.accept(dictionaryService.learnVariants(recipient, category.get(), tasks));
	}

	public String text(SuggestionDialog dialog) {
		if (!dialog.isFinished()) {
			return """
					🤖 подсказка %d из %d
					
					добавить это в категорию «%s»?
					
					лишнее можно убрать, нажав на него""".formatted(
					dialog.getCurrent() + 1, dialog.getSteps().size(), dialog.step().category());
		}
		if (dialog.getAccepted().isEmpty()) {
			return "🤖 ок, ничего не добавляю, задачи остались без категории";
		}
		StringBuilder sb = new StringBuilder("🤖 запомнил и разложил по категориям\n");
		dialog.getAccepted().forEach((category, tasks) ->
				sb.append("\n«").append(category).append("»: ").append(String.join(", ", tasks)));
		return sb.toString();
	}

	/**
	 * @return null, если спрашивать больше не о чем
	 */
	public InlineKeyboardMarkup keyboard(SuggestionDialog dialog) {
		if (dialog.isFinished()) return null;

		List<InlineKeyboardRow> rows = new ArrayList<>();
		List<String> tasks = dialog.step().tasks();
		for (int i = 0; i < tasks.size(); i++) {
			String mark = dialog.getExcluded().contains(i) ? "▫️ " : "✅ ";
			rows.add(new InlineKeyboardRow(button(dialog, mark + tasks.get(i), String.valueOf(i))));
		}
		rows.add(new InlineKeyboardRow(button(dialog, "да", YES), button(dialog, "нет", NO)));
		return new InlineKeyboardMarkup(rows);
	}

	// в кнопке есть номер шага, чтобы повторное нажатие не засчиталось следующей категории
	private static InlineKeyboardButton button(SuggestionDialog dialog, String text, String action) {
		return InlineKeyboardButton.builder()
				.text(text)
				.callbackData(Callbacks.SUGGESTION.getCallbackData()
						+ dialog.getId() + ":" + dialog.getCurrent() + ":" + action)
				.build();
	}

	private void save(SuggestionDialog dialog) {
		Instant expired = Instant.now().minus(DIALOG_TTL);
		dialogs.values().removeIf(d -> d.getCreated().isBefore(expired));
		dialogs.put(dialog.getId(), dialog);
	}

}
