package org.baylist.telegram;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Правит сообщение один раз, когда нажатия в нём закончились. Пока Telegram проигрывает анимацию правки,
 * он выбрасывает нажатия на это сообщение, поэтому править его после каждого нельзя.
 */
@Slf4j
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
class DelayedEdits implements AutoCloseable {

	Duration pause;
	Consumer<EditMessageText> sender;
	Map<String, EditMessageText> waiting = new HashMap<>();
	ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
			Thread.ofPlatform().name("delayed-edits").daemon().factory());

	/**
	 * Каждая новая правка того же сообщения заменяет предыдущую и начинает ожидание заново.
	 */
	synchronized void later(EditMessageText edit) {
		waiting.put(key(edit), edit);
		executor.schedule(() -> sendIfLatest(edit), pause.toMillis(), TimeUnit.MILLISECONDS);
	}

	/**
	 * Отложенная правка этого сообщения уже устарела и не должна прийти следом.
	 */
	synchronized void now(EditMessageText edit) {
		waiting.remove(key(edit));
		sender.accept(edit);
	}

	private synchronized void sendIfLatest(EditMessageText edit) {
		if (waiting.get(key(edit)) != edit) return;
		waiting.remove(key(edit));
		try {
			sender.accept(edit);
		} catch (RuntimeException e) {
			log.error("не удалось обновить сообщение", e);
		}
	}

	// то, что ещё ждёт, успевает отправиться
	@Override
	public void close() {
		executor.close();
	}

	private static String key(EditMessageText edit) {
		return edit.getChatId() + ":" + edit.getMessageId();
	}

}
