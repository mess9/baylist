package org.baylist.dto.todoist.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import lombok.Data;
import lombok.extern.jackson.Jacksonized;

import java.util.List;

/**
 * Только нужные боту поля. Даты, сроки и длительность намеренно не читаем: бот ими не пользуется,
 * а новый формат любого из них сломал бы весь список.
 */
@Data
@Jacksonized
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public class TaskResponse {

	private String id;
	@JsonProperty("project_id")
	private String projectId;
	@JsonProperty("section_id")
	private String sectionId;
	@JsonProperty("parent_id")
	private String parentId;
	@JsonProperty("child_order")
	private int order;
	private String content;
	private String description;
	@JsonProperty("checked")
	private boolean isCompleted;
	private List<String> labels;

}
