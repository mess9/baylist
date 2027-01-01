package org.baylist.dto.todoist.api;

import java.util.Map;
import java.util.UUID;

/**
 * Команда пакетного запроса. Повторную команду с тем же uuid Todoist второй раз не выполняет.
 */
public record SyncCommand(String type, String uuid, Map<String, String> args) {

	public static final String CLOSE = "item_close";
	public static final String REOPEN = "item_uncomplete";

	public static SyncCommand forTask(String type, String taskId) {
		return new SyncCommand(type, UUID.randomUUID().toString(), Map.of("id", taskId));
	}

	public String taskId() {
		return args.get("id");
	}

}
