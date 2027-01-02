package org.baylist.api;

import feign.RetryableException;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.SyncResponse;
import org.baylist.exception.TodoistApiException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.baylist.util.convert.ToJson.getObjectMapper;

/**
 * Изменения в Todoist пачкой через /sync: один запрос вместо запроса на каждую задачу.
 */
@Component
@Slf4j
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class TodoistSync {

	public static final int MAX_COMMANDS = 100; // ограничение Todoist на один запрос

	TodoistFeignClient todoistApi;

	/**
	 * Выполняет команды по порядку. Ошибка одной команды не отменяет остальные.
	 *
	 * @return команды, которые Todoist отклонил
	 */
	public List<SyncCommand> execute(String token, List<SyncCommand> commands) {
		List<SyncCommand> rejected = new ArrayList<>();
		Map<String, String> realIds = new HashMap<>();
		for (int from = 0; from < commands.size(); from += MAX_COMMANDS) {
			List<SyncCommand> batch = commands.subList(from, Math.min(from + MAX_COMMANDS, commands.size())).stream()
					.map(c -> c.withRealIds(realIds))
					.toList();
			SyncResponse response = sendWithRetry(token, batch);
			if (response.tempIdMapping() != null) realIds.putAll(response.tempIdMapping());
			rejected.addAll(rejected(batch, response));
		}
		return rejected;
	}

	/**
	 * Один запрос без повторов, не больше {@link #MAX_COMMANDS} команд.
	 */
	public SyncResponse send(String token, List<SyncCommand> batch) {
		SyncResponse response = todoistApi.sync(token,
				Map.of("commands", getObjectMapper().writeValueAsString(batch)));
		if (response == null || response.syncStatus() == null) {
			throw new TodoistApiException("В ответе Todoist нет результата команд");
		}
		return response;
	}

	public static List<SyncCommand> rejected(List<SyncCommand> batch, SyncResponse response) {
		List<SyncCommand> rejected = batch.stream().filter(c -> !response.isOk(c)).toList();
		if (!rejected.isEmpty()) log.warn("Todoist отклонил команды {}: {}", rejected, response.syncStatus());
		return rejected;
	}

	// повтор безопасен: выполненные команды Todoist узнаёт по uuid и пропускает
	private SyncResponse sendWithRetry(String token, List<SyncCommand> batch) {
		try {
			return send(token, batch);
		} catch (RetryableException e) {
			log.warn("Todoist не ответил на пачку команд, повторяем", e);
			return send(token, batch);
		}
	}

}
