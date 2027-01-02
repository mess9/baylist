package org.baylist.dto.todoist.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import lombok.Data;
import lombok.extern.jackson.Jacksonized;

/**
 * Только нужные боту поля: чем меньше читаем, тем меньше сломается при изменениях в Todoist.
 * Поля сверяет с контрактом TodoistContractTest.
 */
@Data
@Builder
@Jacksonized
@JsonIgnoreProperties(ignoreUnknown = true)
public class Project {

    private String id;
    @JsonProperty("parent_id")
    private String parentId;
    private String color;
    private String name;
    private String description;

}
