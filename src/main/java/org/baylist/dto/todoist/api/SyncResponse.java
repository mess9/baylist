package org.baylist.dto.todoist.api;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * @param syncStatus по uuid команды: "ok" или объект с описанием ошибки
 */
public record SyncResponse(@JsonProperty("sync_status") Map<String, Object> syncStatus) {

	public boolean isOk(SyncCommand command) {
		return syncStatus != null && "ok".equals(syncStatus.get(command.uuid()));
	}

}
