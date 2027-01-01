package org.baylist.service;

import jakarta.annotation.PreDestroy;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.api.TodoistFeignClient;
import org.baylist.db.entity.User;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.SyncResponse;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.baylist.util.convert.ToJson.getObjectMapper;

/**
 * Копит галочки из списка покупок и отправляет их в Todoist одним запросом, чтобы нажатия не ждали его ответа.
 * Живёт в памяти: при обычной остановке бота остаток отправляется, при аварийной - теряется.
 */
@Service
@Slf4j
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class MarksBuffer {

	public static final Duration QUIET = Duration.ofMinutes(1); // столько ждём после последнего нажатия
	public static final Duration MAX_WAIT = Duration.ofMinutes(5); // но не дольше этого после первого
	public static final int MAX_ATTEMPTS = 10;
	private static final int MAX_COMMANDS = 100; // ограничение Todoist на один запрос

	TodoistFeignClient todoistApi;
	TelegramClient telegramClient;
	Map<Long, Pending> pendingByOwner = new ConcurrentHashMap<>();

	/**
	 * @param chatId куда сообщить, если Todoist так и не примет отметку
	 */
	public void add(User owner, String taskId, boolean bought, long chatId) {
		pendingByOwner.computeIfAbsent(owner.userId(), id -> new Pending())
				.add(owner.bearerToken(), taskId, bought ? SyncCommand.CLOSE : SyncCommand.REOPEN, chatId);
	}

	/**
	 * Отправить при ближайшей проверке, не дожидаясь паузы в нажатиях.
	 */
	public void sendSoon(User owner) {
		Pending pending = pendingByOwner.get(owner.userId());
		if (pending != null) pending.sendSoon();
	}

	/**
	 * Отправить сейчас и дождаться ответа: нужно перед чтением задач, иначе купленное окажется в списке.
	 */
	public void flush(User owner) {
		Pending pending = pendingByOwner.get(owner.userId());
		if (pending != null) send(pending);
	}

	@Scheduled(fixedDelay = 5_000)
	public void sendDue() {
		sendDue(Instant.now());
	}

	public void sendDue(Instant now) {
		pendingByOwner.values().stream().filter(p -> p.isDue(now)).forEach(this::send);
	}

	@PreDestroy
	public void sendAll() {
		pendingByOwner.values().forEach(this::send);
	}

	private void send(Pending pending) {
		synchronized (pending.sending) {
			Batch batch;
			while (!(batch = pending.next()).commands().isEmpty()) {
				SyncResponse response;
				try {
					response = todoistApi.sync(batch.token(),
							Map.of("commands", getObjectMapper().writeValueAsString(batch.commands())));
				} catch (RuntimeException e) {
					log.warn("Todoist не принял отметки ({} шт.)", batch.commands().size(), e);
					int lost = pending.failed();
					if (lost > 0) tellAboutLost(batch.chatId(), lost);
					return;
				}
				pending.sent(batch.commands());
				List<SyncCommand> rejected = batch.commands().stream().filter(c -> !response.isOk(c)).toList();
				if (!rejected.isEmpty()) {
					log.warn("Todoist отклонил отметки {}: {}", rejected, response.syncStatus());
					tellAboutLost(batch.chatId(), rejected.size());
				}
			}
		}
	}

	private void tellAboutLost(long chatId, int count) {
		try {
			telegramClient.execute(SendMessage.builder().chatId(chatId)
					.text("Todoist не принял отметки из списка покупок: %d. Открой список заново и проверь его: /shop"
							.formatted(count))
					.build());
		} catch (TelegramApiException e) {
			log.error("не удалось сообщить о потерянных отметках", e);
		}
	}

	private record Batch(String token, long chatId, List<SyncCommand> commands) {
	}

	/**
	 * Неотправленные отметки в списке одного владельца.
	 */
	@FieldDefaults(level = AccessLevel.PRIVATE)
	private static class Pending {

		final Object sending = new Object(); // запросы идут по одному, а нажатия их не ждут
		final List<SyncCommand> commands = new ArrayList<>();
		int inFlight; // столько первых команд уже уходило в Todoist, их менять нельзя
		int attempts;
		String token;
		long chatId;
		Instant first;
		Instant sendAt;

		synchronized void add(String token, String taskId, String type, long chatId) {
			this.token = token;
			this.chatId = chatId;
			Instant now = Instant.now();
			if (commands.isEmpty()) first = now;
			Instant quiet = now.plus(QUIET);
			Instant limit = first.plus(MAX_WAIT);
			sendAt = quiet.isBefore(limit) ? quiet : limit;

			int last = commands.size() - 1;
			while (last >= 0 && !commands.get(last).taskId().equals(taskId)) last--;
			if (last >= 0 && commands.get(last).type().equals(type)) return; // двойное нажатие
			if (last >= inFlight) {
				commands.remove(last); // поставил и снял галочку: в Todoist ничего менять не нужно
			} else {
				commands.add(SyncCommand.forTask(type, taskId));
			}
		}

		synchronized void sendSoon() {
			sendAt = Instant.now();
		}

		synchronized boolean isDue(Instant now) {
			return !commands.isEmpty() && !now.isBefore(sendAt);
		}

		synchronized Batch next() {
			List<SyncCommand> batch = List.copyOf(commands.subList(0, Math.min(commands.size(), MAX_COMMANDS)));
			inFlight = Math.max(inFlight, batch.size());
			return new Batch(token, chatId, batch);
		}

		synchronized void sent(List<SyncCommand> batch) {
			commands.subList(0, batch.size()).clear();
			inFlight = 0;
			attempts = 0;
			first = Instant.now();
		}

		/**
		 * @return сколько отметок потеряно, потому что попытки кончились
		 */
		synchronized int failed() {
			first = Instant.now();
			sendAt = first.plus(QUIET);
			if (++attempts < MAX_ATTEMPTS) return 0;

			int lost = commands.size();
			commands.clear();
			inFlight = 0;
			attempts = 0;
			return lost;
		}
	}

}
