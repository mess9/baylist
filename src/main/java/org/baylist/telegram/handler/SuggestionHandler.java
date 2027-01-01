package org.baylist.telegram.handler;

import feign.FeignException;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.TodoistService;
import org.baylist.service.suggestion.SuggestionDialog;
import org.baylist.service.suggestion.SuggestionService;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Кнопки под подсказками категорий. Подсказка приходит сама и может висеть в чате сколько угодно,
 * поэтому её кнопки работают в любом {@link org.baylist.dto.telegram.State} и его не меняют.
 */
@Component
@Slf4j
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class SuggestionHandler implements DialogHandler {

	SuggestionService suggestionService;
	TodoistService todoistService;

	public static boolean isSuggestion(ChatValue chatValue) {
		return chatValue.isCallback() && chatValue.getCallbackData().startsWith(Callbacks.SUGGESTION.getCallbackData());
	}

	@Override
	public void handle(ChatValue chatValue) {
		String[] data = chatValue.getCallbackData()
				.substring(Callbacks.SUGGESTION.getCallbackData().length())
				.split(":");
		Optional<SuggestionDialog> found = suggestionService.findDialog(data[0], chatValue.getUserId());
		if (found.isEmpty()) {
			chatValue.setEditText("🤖 эта подсказка устарела, задачи остались как есть");
			return;
		}

		SuggestionDialog dialog = found.get();
		String warning = "";
		if (!dialog.isFinished() && dialog.getCurrent() == Integer.parseInt(data[1])) {
			warning = apply(chatValue, dialog, data[2]);
		}
		chatValue.setEditText(warning + suggestionService.text(dialog));
		chatValue.setEditReplyKeyboard(suggestionService.keyboard(dialog));
	}

	private String apply(ChatValue chatValue, SuggestionDialog dialog, String action) {
		switch (action) {
			case SuggestionService.YES -> {
				return accept(chatValue, dialog);
			}
			case SuggestionService.NO -> dialog.next();
			default -> dialog.toggle(Integer.parseInt(action));
		}
		return "";
	}

	private String accept(ChatValue chatValue, SuggestionDialog dialog) {
		// получатель мог за это время удалить отправителя из друзей
		Optional<User> recipient = todoistService.checkRecipients(chatValue).stream()
				.filter(u -> u.userId() == dialog.getRecipientId())
				.findAny();
		if (recipient.isEmpty()) {
			dialog.next();
			return "этому другу больше нельзя отправлять задачи\n\n";
		}
		try {
			suggestionService.accept(dialog, recipient.get());
			return "";
		} catch (TodoistApiException | FeignException e) {
			log.error("Todoist не дал разложить задачи по подсказке", e);
			return "⚠️ Todoist не ответил, нажми «да» ещё раз чуть позже\n\n";
		}
	}

}
