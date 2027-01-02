package org.baylist.dto.todoist.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * @param syncStatus    по uuid команды: "ok" или объект с описанием ошибки
 * @param tempIdMapping настоящие id созданных объектов по временным
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SyncResponse(@JsonProperty("sync_status") Map<String, Object> syncStatus,
                           @JsonProperty("temp_id_mapping") Map<String, String> tempIdMapping) {

	public boolean isOk(SyncCommand command) {
		return "ok".equals(syncStatus.get(command.uuid()));
	}

}
