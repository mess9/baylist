package org.baylist.tests.unit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.baylist.dto.todoist.api.TaskRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.baylist.util.convert.ToJson.getObjectMapper;

// без Spring и базы: проверяем только тело запроса к Todoist
class TaskRequestJsonTest {

	private final ObjectMapper mapper = getObjectMapper();

	@Test
	void unsetPriorityAndOrderAreNotSent() {
		JsonNode json = mapper.valueToTree(TaskRequest.builder().content("хлеб").projectId("p").build());

		assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder("content", "project_id");
	}

	@Test
	void explicitPriorityAndOrderAreSent() {
		JsonNode json = mapper.valueToTree(TaskRequest.builder().content("хлеб").priority(4).order(2).build());

		assertThat(json.get("priority").asInt()).isEqualTo(4);
		assertThat(json.get("order").asInt()).isEqualTo(2);
	}
}
