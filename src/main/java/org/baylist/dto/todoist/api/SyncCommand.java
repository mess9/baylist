package org.baylist.dto.todoist.api;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Команда пакетного запроса. Повторную команду с тем же uuid Todoist второй раз не выполняет.
 *
 * @param tempId временный id создаваемого объекта: на него могут ссылаться следующие команды
 */
public record SyncCommand(String type, String uuid, @JsonProperty("temp_id") String tempId, Map<String, String> args) {

	public static final String CLOSE = "item_close";
	public static final String REOPEN = "item_uncomplete";
	public static final String DELETE = "item_delete";
	public static final String MOVE = "item_move";
	public static final String ADD_TASK = "item_add";
	public static final String ADD_SECTION = "section_add";

	/**
	 * Закрыть, вернуть или удалить задачу.
	 */
	public static SyncCommand forTask(String type, String taskId) {
		return new SyncCommand(type, UUID.randomUUID().toString(), null, Map.of("id", taskId));
	}

	public static SyncCommand moveTask(String taskId, String sectionId) {
		return new SyncCommand(MOVE, UUID.randomUUID().toString(), null, Map.of("id", taskId, "section_id", sectionId));
	}

	/**
	 * @param sectionId null, если задача без раздела
	 */
	public static SyncCommand addTask(String content, String projectId, String sectionId) {
		Map<String, String> args = new LinkedHashMap<>(Map.of("content", content, "project_id", projectId));
		if (sectionId != null) args.put("section_id", sectionId);
		return new SyncCommand(ADD_TASK, UUID.randomUUID().toString(), UUID.randomUUID().toString(), args);
	}

	public static SyncCommand addSection(String name, String projectId) {
		return new SyncCommand(ADD_SECTION, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
				Map.of("name", name, "project_id", projectId));
	}

	/**
	 * Временный id действует только внутри одного запроса, в следующем нужен уже настоящий.
	 */
	public SyncCommand withRealIds(Map<String, String> realIds) {
		if (args.values().stream().noneMatch(realIds::containsKey)) return this;
		Map<String, String> real = new LinkedHashMap<>(args);
		real.replaceAll((name, value) -> name.equals("id") || name.endsWith("_id")
				? realIds.getOrDefault(value, value) : value);
		return new SyncCommand(type, uuid, tempId, real);
	}

	public String taskId() {
		return args.get("id");
	}

}
